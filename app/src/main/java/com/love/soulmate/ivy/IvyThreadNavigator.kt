package com.love.soulmate.ivy

import com.love.soulmate.core.Shell
import com.love.soulmate.core.StopSignal
import com.love.soulmate.core.Ui
import com.love.soulmate.core.UiNode

/**
 * 一轮最多进几个会话。
 *
 * ★ 放在**文件顶层**而不是 companion 里，是为了让主构造器的默认值
 *   `maxThreadsPerRound: Int = DEFAULT_MAX_THREADS` 引用一个**顶层 const**，
 *   而不是「类内 companion 的成员」—— 后者会依赖 companion 的初始化顺序，
 *   默认参数在**调用点**求值，那种依赖不值得冒。
 */
private const val DEFAULT_MAX_THREADS = 3

/**
 * 青藤私信：**受控会话导航**（2026-11-28）—— [IvyInboundRunner.DetailProvider] 的真实实现。
 *
 * ── 它是什么 / 不是什么 ──
 *   是：把「进一个已读会话 → 读一帧 → 退回列表」这件事做成一个**有严格出口**的动作。
 *       全项目**第一次**引入设备点击，所以本文件的所有写法都围绕一件事：
 *       **失败必须变成「停下来」，绝不能变成「点到了别的地方」。**
 *   不是：不是发送器、不是草稿器、不是列表解析器、不是编排器。
 *       本文件**不判断**这一行该不该回、**不判断**能不能回（有没有输入框是
 *       [IvyInboundPipeline] 的事）、**不拼**任何文本、**不调**模型。
 *
 * ── 允许的设备操作，只有 3 种（多一种都不行）──
 *   ① [click]  —— 只点「列表里那个已读行的中心」
 *   ② [back]   —— 只从会话页退回列表
 *   ③ [dump]   —— 只读界面树
 *   外加一个只读的前台查询 [foregroundPkg]（默认 `dumpsys window`）。
 *   **本文件里不存在**输入文字、点输入框、点发送位、滑动、长按的能力，
 *   连字符串都不出现（见 `IvyThreadNavigatorTest` 的源码扫描，它直接抽取
 *   本文件里所有 shell 调用的命令字面量并逐个比对白名单）。
 *
 * ── 为什么全部依赖都是注入的 ──
 *   `click` / `back` / `dump` / `foregroundPkg` 四个 lambda 把设备挡在类外面。
 *   这样整条路径（包括每一个停止条件）都能在 JVM 上跑，不需要真机、不需要 mock 框架。
 *   [forDevice] 是唯一把「真机默认实现」装进来的地方：真机上必须是它，测试里必须是假的。
 *
 * ── 为什么默认返回是 `input keyevent 4` 而不是 u2 的返回键 ──
 *   魅族 Android 16 实测：u2 的返回键**只弹一个预测性返回的预览动画，页面不动**，
 *   而且返回值还是 true（骗人）。`input keyevent 4` 走真正的输入事件，实测每次都生效。
 *   ★ 但平板 Android 13 **没有验证过**这条，所以返回被做成可注入策略：
 *     换机型发现不对，只需要换 [forDevice] 里的那个 lambda，本文件其余逻辑一行不改。
 *
 * ── 前台判定：选了 `dumpsys window`，不是「dump 树里有没有青藤节点」──
 *   两种做法都能写，这里选 `dumpsys window | grep mCurrentFocus`（见 [Companion.defaultForegroundPkg]），
 *   理由写在那个函数上面。核心一条：**树里有青藤节点 ≠ 青藤在前台**
 *   （别的 App 的悬浮层盖上来时，u2 dump 出来的仍是整个屏幕，青藤节点还在树里），
 *   而 `mCurrentFocus` 才是「谁在最上层」的直接证据。这条在真机上验证过。
 *   ★ 这个判断是**注入**的，所以 JVM 测试完全不碰 shell（[foregroundPkg] 换成 lambda）。
 *
 * ── 停止条件（任一触发 → 抛 [StopSignal]）──
 *   每一条都会先记一行 `停止：<原因码>`，然后抛。原因码见 [Reason]。
 *   设计原则：**所有未知都往「停」偏**。读不到 → 停；读到了但认不出 → 停；
 *   点完了不像会话页 → 停；退回来了但列表不在 → 停。宁可这一轮少读一个会话，
 *   也不能在「不知道现在在哪一页」的状态下继续点。
 *
 * ── 日志口径（和 IvyBot / IvyInboundRunner 同一套）──
 *   只写三种：「进入会话 #N」「返回列表」「停止：<原因码>」。
 *   **不写行名 / 昵称 / 任何 XML 片段**：日志会被复制粘贴去排查，昵称是真人身份信息，
 *   而这一层的产物是「进了几次、为什么停」，不是「进了谁」。
 *
 * ── 一轮上限 ──
 *   [maxThreadsPerRound]（默认 3）是**这一轮最多进几个会话**的硬闸。它防的不是
 *   「聊太多」，而是「导航失控」：一次点击偏了、一次返回没退成功，如果每一行都
 *   接着点下去，错误会累积到看不清的地方。3 个足够验证链路，也足够在出事时
 *   只丢一轮。调用方每轮开始前必须调 [resetRound]。
 */
open class IvyThreadNavigator(
    /** 停止标志（和 `IvyBot.throwIfStop` / [IvyInboundRunner] 同一个口径），每次点/退之前都问一次 */
    private val stopCheck: () -> Boolean,
    /** 点屏。注入 `U2::click`（真机上是 [forDevice] 里那条） */
    private val click: (x: Int, y: Int) -> Boolean,
    /** 返回。注入，真机默认走 `input keyevent 4`（见类注释） */
    private val back: () -> Boolean,
    /** 读一帧。注入 `Ui::dumpHierarchy` */
    private val dump: () -> String,
    /** 当前前台包名；拿不到返回 null（null 一律当「不是青藤」→ 停） */
    private val foregroundPkg: () -> String?,
    /**
     * 一轮最多进几个会话，默认 3。
     *
     * ★ 计数口径是**成功进出**的那几条（[detail] 走完「进 → 读 → 退」才 +1）。
     *   中途任何一个停止条件都会让整轮**直接终止**（抛 [StopSignal]，
     *   由编排层收场），所以这里不存在「换下一行再试一次」这回事 ——
     *   这个阈值实际是「成功进出几条」，**没有「尝试次数」这个维度**。
     */
    private val maxThreadsPerRound: Int = DEFAULT_MAX_THREADS,
) : IvyInboundRunner.DetailProvider {

    // =====================================================================
    //  公开状态
    // =====================================================================

    private var enteredCount: Int = 0

    /** 本轮已进入几个会话（[detail] 成功「进 → 读 → 退」一次才 +1） */
    val entered: Int get() = enteredCount

    /** 必须在每轮开始前调，重置 [entered] 计数 */
    fun resetRound() {
        enteredCount = 0
    }

    // =====================================================================
    //  主流程
    // =====================================================================

    /**
     * 进入**一个已读会话**，dump，返回。任何停止条件 → 抛 [StopSignal]。
     *
     * **调用方保证当前在会话列表页。** 本文件不切 tab、不滚列表、不判断「列表里
     * 要扫哪几行」，那些是 [IvyInboundRunner] 的事。
     *
     * 步骤（顺序即语义，不要调整）：
     *   1. [stopCheck]
     *   2. [entered] 已达 [maxThreadsPerRound] → 停
     *   3. dump 列表 → 解析 → 找 `name == rowName` 的**唯一**候选（找不到 / 未读 /
     *      整页不可用 → 停）
     *   4. 算中心：`x = 屏宽/2`（屏宽取这份 dump 里青藤节点的最大 x2），
     *      `y = (rowTop + rowBottom)/2`
     *   5. [stopCheck] → [click] 返回 false → 停
     *   6. 等 1500ms（转场）
     *   7. dump → 空 → 停
     *   8. [foregroundPkg] 不是青藤 → 停
     *   9. 页面没有会话特征 → 停
     *   10. 记「进入会话 #N」
     *   11. [stopCheck] → [back]（返回 false **不**抛，见下）→ 等 1200ms
     *   12. dump → 空 → 停；列表不在 → 停
     *   13. 记「返回列表」，`entered++`，返回第 7 步那份 dump
     *
     * ★ **不检查输入框是否存在**：能不能回是管线的事。本文件只负责
     *   「打开这一页、把这一页交出去」，任何关于「这条会话能不能回」的判断
     *   都不该混进导航层 —— 混进来就会有人顺手在这里点输入框。
     * ★ **[back] 返回 false 不抛**：返回键的返回值在这台机器上本来就不可靠
     *   （见类注释），真正的判据是**退回之后列表在不在**（第 12 步）。
     *   列表在 = 退成功了，哪怕 [back] 说自己失败；列表不在 = 没退成功，抛。
     *
     * @throws StopSignal 触发任何一个停止条件
     */
    override fun detail(rowName: String): String {
        // ① 停止优先：连 dump 都不做
        checkStop()

        // ② 一轮上限：已经进够了就不再点
        if (enteredCount >= maxThreadsPerRound) halt(Reason.ROUND_LIMIT)

        // ③ 列表页
        val listXml = dump()
        if (listXml.isBlank()) halt(Reason.LIST_DUMP_EMPTY)

        val parsed = IvyConversationList.parse(listXml)
        if (!parsed.pageUsable) halt(Reason.LIST_PAGE_UNUSABLE)

        // 同名多行 = 身份不可判定，绝不挑一个。列表解析器本身已经把重名行拒了，
        // 这里再挡一次：万一将来解析器的口径变了，本层也不会「取首个」去点。
        val hits = parsed.candidates.filter { it.name == rowName }
        if (hits.isEmpty()) halt(Reason.ROW_NOT_FOUND)
        if (hits.size > 1) halt(Reason.ROW_AMBIGUOUS)
        val row = hits[0]

        // 未读双保险：调用方传进来的行本来就该是已读的（[IvyInboundRunner.plan] 已滤过）。
        // 这一层再挡一次，是因为「点开未读会话」等于替用户读了消息 —— 不可逆。
        if (row.unread) halt(Reason.ROW_UNREAD)

        // ④ 中心点
        if (row.rowBottom <= row.rowTop) halt(Reason.ROW_BOUNDS_INVALID)

        // ④.5 点击前必须确认这一行**完整在屏内**（2026-11-28 加）
        //
        // 为什么必须有这一步：点击坐标来自**点击前**那份 dump，而列表在两次 dump
        // 之间是会重排的（新消息进来、列表自动滚动、动画未收敛）。
        // 半滚出屏的行，它的 rowTop/rowBottom 是**真实 bounds**，算出来的中心点可能
        // 落在屏幕外或落在别的行上 —— 那就不是「点错一点」，而是「点了别的会话」。
        //
        // 四个条件一起看，任一不满足就停（宁可少进一个会话，也不点一个不确定的坐标）：
        //   ① rowTop >= 0：上边界没有被滚出屏幕顶部；
        //   ② rowBottom <= screenHeight：下边界没有越过屏幕底部；
        //   ③ 行**整个**落在列表容器 [top, bottom) 内：半截在滚动区外 = 这一行只画了一半；
        //   ④ 中心 y 也在这个矩形里：中心点确实在**滚动区里**，而不是压在标题栏 /
        //      底部 tab 上（那两个区域点击会被别的控件吃掉）。
        // ★ screenHeight 与列表容器 bounds 都取自**同一份** dump —— 混用两份 dump
        //   就会拿「A 帧的行」去和「B 帧的屏幕」比较，这正是要防的那类错。
        // ★ 列表页的滚动容器是 `conversation_rv`（会话页才有 `recycler_view`）。
        // ★ 为什么条件 ③ 不能只靠 ②：屏高是从**同一份 dump 的节点**推出来的，
        //   而那一行自己也是节点；一个「大半截在屏幕外」的行会把推断出的屏高一起撑大。
        //   容器内判定不依赖这个推断，所以它才是底部溢出的可靠那道闸。
        val screenH = screenHeight(listXml)
        if (screenH <= 0) halt(Reason.ROW_BOUNDS_INVALID)
        val listRect = listContainerRect(listXml) ?: halt(Reason.ROW_BOUNDS_INVALID)
        val midY = (row.rowTop + row.rowBottom) / 2
        if (row.rowTop < 0 || row.rowBottom > screenH) halt(Reason.ROW_BOUNDS_INVALID)
        if (row.rowTop < listRect.y1 || row.rowBottom > listRect.y2) {
            halt(Reason.ROW_BOUNDS_INVALID)
        }
        if (midY < listRect.y1 || midY >= listRect.y2) halt(Reason.ROW_BOUNDS_INVALID)

        val width = screenWidth(listXml)
        if (width <= 0) halt(Reason.SCREEN_WIDTH_UNKNOWN)
        val x = width / 2
        val y = midY

        // ⑤ 点
        checkStop()
        if (!click(x, y)) halt(Reason.CLICK_FAILED)

        // ⑥ 转场
        pause(AFTER_CLICK_MS)

        // ⑦ 会话页 dump
        val detailXml = dump()
        if (detailXml.isBlank()) halt(Reason.DETAIL_DUMP_EMPTY)

        // ⑧ 前台必须还是青藤（null = 拿不到 = 当不是 → 停）
        if (foregroundPkg() != IvyConversationList.PKG) halt(Reason.FOREGROUND_NOT_IVY)

        // ⑨ 页面得真的像会话页
        if (!looksLikeChatPage(detailXml)) halt(Reason.NO_CHAT_PAGE)

        // ⑩ 到这里才算「进了一个会话」
        log("进入会话 #${enteredCount + 1}")

        // ⑪ 退回去（返回值不用，判据在第 ⑫ 步）
        checkStop()
        back()
        pause(AFTER_BACK_MS)

        // ⑫ 必须真的回到列表页。
        //    ★ 2026-11-28：**重试一次**再判死。真机上「按了返回但页面没动」是偶发的
        //      （返回事件被动画/输入法吞掉），一次失败就 halt 会让一整轮无谓归零。
        //      重试仍然只做「再按一次返回 + 等转场 + 再 dump 一帧」这三件事，
        //      **不多做任何事**（不滑动、不点、不猜「现在在哪」）。
        //      两次都拿不到列表 → 停：那说明真的不在列表页，继续点就是失控。
        var backXml = dump()
        var listBack = backXml.isNotBlank() && IvyConversationList.parse(backXml).pageUsable
        if (!listBack) {
            log("返回后列表不在，重试一次")
            checkStop()
            back()
            pause(AFTER_BACK_MS)
            backXml = dump()
            listBack = backXml.isNotBlank() && IvyConversationList.parse(backXml).pageUsable
        }
        if (backXml.isBlank()) halt(Reason.BACK_LIST_DUMP_EMPTY)
        if (!listBack) halt(Reason.BACK_LIST_MISSING)

        // ⑬ 记账
        enteredCount++
        log("返回列表")
        return detailXml
    }

    // =====================================================================
    //  页面判定
    // =====================================================================

    /**
     * 这一帧是不是**会话页**。
     *
     * 真机事实（`IVY-DEVICE-STRUCTURE.md`）：会话页是
     * `com.wepie.ivy.chat.FriendChatActivity`，`recycler_view` 下是
     * `chat_message_ll` > `head_icon_view` + 气泡。
     *
     * 三条一起看才算数，且**每一条都往「不是」偏**：
     *   · `recycler_view` **恰好一个**（0 个 = 不是会话页；≥2 个 = 结构不可信，同样不算）；
     *   · 至少一个 `head_icon_view`（会话页的消息头像；列表页也有这个 rid，
     *     所以它单独不够，必须和下面一条同时成立）；
     *   · **一个 `conversation_rv` 都没有** —— 列表页才有它。这条专治
     *     「点了但页面没动」：那时 dump 出来的还是列表页，必须判成「不是会话页」。
     *
     * ★ 为什么不检查底部输入框在不在：那是管线的职责（有些会话天然没有输入区，
     *   而「没有输入框」不等于「这一页不是会话页」）。本文件连那个 rid 都不认识。
     * ★ 为什么不做「`head_icon_view` 必须在 `recycler_view` 子树里」这种严格的
     *   层级校验：[Ui.parse] 给的是**扁平节点表**，没有父子关系；为了一个层级判据
     *   在这里再写一套 DOM 解析不值得（而且会成为第二份会漂移的解析逻辑）。
     *   上面三条已经能把「列表页 / 别的页 / 结构不明」全部挡在外面，剩下的
     *   极端情况（青藤某个陌生页面恰好也有一个 recycler_view 和一个 head_icon_view，
     *   且没有 conversation_rv）交到管线会得到 `HISTORY_MISSING` —— 不会发出去。
     */
    private fun looksLikeChatPage(xml: String): Boolean {
        val ivy = Ui.parse(xml).filter { it.pkg == IvyConversationList.PKG }
        if (ivy.isEmpty()) return false
        if (ivy.any { it.rid == RID_LIST }) return false
        if (ivy.count { it.rid == RID_RECYCLER } != 1) return false
        return ivy.any { it.rid == RID_HEAD }
    }

    /**
     * 屏高：这份 dump 里**青藤自己的节点**的最大 y2。
     *
     * ★ 和 [screenWidth] 完全同一套口径（只算青藤节点），因为别的 App 的悬浮层
     *   可能挂在屏幕外面或盖在下方，把它算进来会让「行是不是在屏内」判错。
     */
    private fun screenHeight(xml: String): Int =
        Ui.parse(xml)
            .filter { it.pkg == IvyConversationList.PKG }
            .maxOfOrNull { it.y2 }
            ?: 0

    /**
     * 列表**滚动容器**（`conversation_rv`）的矩形；找不到 / 多个 / 退化 → null。
     *
     * 点击行的中心点必须落在这个矩形里：落在标题栏或底部 tab 上的点击会被那些控件
     * 吃掉，落在容器外则说明「这一行其实不在可滚动区里」——两种都不点。
     * ★ 多个 `conversation_rv` 一律返回 null（结构不可信，不挑一个用）。
     */
    private fun listContainerRect(xml: String): UiNode? {
        val all = Ui.parse(xml)
            .filter { it.pkg == IvyConversationList.PKG && it.rid == RID_LIST }
        if (all.size != 1) return null
        val r = all[0]
        return if (r.y2 > r.y1) r else null
    }

    /**
     * 屏宽：这份 dump 里**青藤自己的节点**的最大 x2。
     *
     * ★ 为什么不用常量 / DisplayMetrics：换机型就错，本文件也拿不到 Context。
     * ★ 为什么只算青藤节点：别的 App 的悬浮层可能超出屏幕右侧（本项目自己的
     *   停止悬浮按钮实测在 x≈1098..1220），把它算进来会让 x 偏到屏幕外。
     */
    private fun screenWidth(xml: String): Int =
        Ui.parse(xml)
            .filter { it.pkg == IvyConversationList.PKG }
            .maxOfOrNull { it.x2 }
            ?: 0

    // =====================================================================
    //  停止 / 等待 / 日志
    // =====================================================================

    /** stop 口径和 `IvyBot.throwIfStop` 一致；只借风格，不调它的任何方法 */
    private fun checkStop() {
        if (stopCheck()) halt(Reason.STOP_REQUESTED)
    }

    /**
     * 先记原因码，再抛。返回类型 Nothing 让调用点后面不用再兜「可能没停」。
     *
     * ★ 2026-11-28：把原因码带进 [StopSignal.reason]，
     *   让编排层最外层那一行日志能区分「用户按的停止」和「自动停下」。
     *   ★ [Reason.STOP_REQUESTED] 例外：那是用户自己按的，`reason` 传 null，
     *   日志仍是那句「已按你的要求停止」。
     */
    private fun halt(reason: Reason): Nothing {
        log("停止：${reason.code}")
        throw StopSignal(
            reason = if (reason == Reason.STOP_REQUESTED) null else reason.code
        )
    }

    /**
     * 转场等待。
     *
     * ★ 写成 `protected open` 的唯一目的：**JVM 单测要能跳过这 1.5+1.2 秒**。
     *   真机上这个等待是必要的（页面转场没走完，dump 出来是半截树）；
     *   测试里每个成功路径都真睡 2.7 秒，二十来个用例就是一分多钟，
     *   那会让人不敢改这层代码。所以睡眠时长本身仍是常量（[AFTER_CLICK_MS] /
     *   [AFTER_BACK_MS]），只有「睡不睡」可以被子类换掉 —— 语义没有被配置化。
     */
    protected open fun pause(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            // 被中断 = 上层要收工，恢复标志位让它自己决定，这里不吞掉这个事实
            Thread.currentThread().interrupt()
        }
    }

    private fun log(msg: String) {
        // ★ 包一层 try：`android.util.Log` 在纯 JVM 单测里是 "not mocked" 会抛。
        //   日志写不出去不该让导航失败（真机上它不会失败）。
        try {
            android.util.Log.i(TAG, PREFIX + msg)
        } catch (_: Throwable) {
        }
    }

    // =====================================================================
    //  停止原因（只用于日志，不含任何身份信息）
    // =====================================================================

    /**
     * 停止原因码。
     *
     * ★ 刻意做成**枚举而不是字符串**：日志里只允许出现这里列出的固定几个 code，
     *   任何「拼进去的原文」都无处可放。
     */
    enum class Reason(val code: String) {
        /** [stopCheck] 为 true（用户按了停止） */
        STOP_REQUESTED("stop_requested"),

        /** 一轮已进满 [maxThreadsPerRound] 个会话 */
        ROUND_LIMIT("round_limit"),

        /** 点之前读列表：dump 为空 */
        LIST_DUMP_EMPTY("list_dump_empty"),

        /** 点之前读列表：整页不可用（不是消息页 / 结构不可信 / 没有 conversation_rv） */
        LIST_PAGE_UNUSABLE("list_page_unusable"),

        /** 列表里找不到这个行名的候选 */
        ROW_NOT_FOUND("row_not_found"),

        /** 列表里有多个同名候选 —— 身份不可判定 */
        ROW_AMBIGUOUS("row_ambiguous"),

        /** 目标行是未读（双保险，调用方本不该传进来） */
        ROW_UNREAD("row_unread"),

        /** 行的 bounds 读不到 / 退化成 0 高，算不出中心点 */
        ROW_BOUNDS_INVALID("row_bounds_invalid"),

        /** 推不出屏宽（dump 里没有青藤节点），不敢点 */
        SCREEN_WIDTH_UNKNOWN("screen_width_unknown"),

        /** 点击本身失败 */
        CLICK_FAILED("click_failed"),

        /** 点之后 dump 为空 */
        DETAIL_DUMP_EMPTY("detail_dump_empty"),

        /** 点之后前台不是青藤（含拿不到前台包名） */
        FOREGROUND_NOT_IVY("foreground_not_ivy"),

        /** 点之后页面没有会话特征（多半是页面没动，还停在列表页） */
        NO_CHAT_PAGE("no_chat_page"),

        /** 返回之后 dump 为空 */
        BACK_LIST_DUMP_EMPTY("back_list_dump_empty"),

        /** 返回之后列表不在（没退成功 / 退到了别的地方） */
        BACK_LIST_MISSING("back_list_missing"),
    }

    // =====================================================================
    //  真机默认实现（唯一把设备装进来的地方）
    // =====================================================================

    companion object {

        private const val TAG = "SoulMate"

        private const val PREFIX = "IvyThreadNavigator: "

        /** 会话列表容器（真机唯一；和 [IvyConversationList] 同一个 rid） */
        private const val RID_LIST = "conversation_rv"

        /** 会话页的消息容器（真机唯一） */
        private const val RID_RECYCLER = "recycler_view"

        /** 会话页消息里的头像（判会话特征用，配合 [RID_RECYCLER]） */
        private const val RID_HEAD = "head_icon_view"

        /** 点击后等转场 */
        private const val AFTER_CLICK_MS = 1500L

        /** 返回后等转场 */
        private const val AFTER_BACK_MS = 1200L

        /**
         * 真机上把自己装好的导航器。
         *
         * 唯一需要人递进来的还是**停止标志**和**点击**（点击是最敏感的那个动作，
         * 刻意不给默认值 —— 谁想开这个能力，就得在调用点显式写一次 `U2::click`）。
         * 其余三个用真机默认实现：
         *   · 返回  → [defaultBack]（`input keyevent 4`）
         *   · dump  → [defaultDump]（[Ui.dumpHierarchy]，只读）
         *   · 前台  → [defaultForegroundPkg]（`dumpsys window`）
         */
        fun forDevice(
            stopCheck: () -> Boolean,
            click: (x: Int, y: Int) -> Boolean,
            maxThreadsPerRound: Int = DEFAULT_MAX_THREADS,
        ): IvyThreadNavigator = IvyThreadNavigator(
            stopCheck = stopCheck,
            click = click,
            back = { defaultBack() },
            dump = { defaultDump() },
            foregroundPkg = { defaultForegroundPkg() },
            maxThreadsPerRound = maxThreadsPerRound,
        )

        /**
         * 真机默认的「返回」：`input keyevent 4`。
         *
         * ★ 为什么不是 u2 的返回键：魅族 Android 16 上它只弹预测性返回的预览动画，
         *   页面不动，返回值还是 true（`IVY-DEVICE-STRUCTURE.md` / `IvyBot.backKey` 同一个坑）。
         * ★ 为什么平板 Android 13 也先用它：平板上根本没验证过哪条可用，
         *   而 `input keyevent 4` 是最不依赖设备特性的那条；**未验证**这件事
         *   由第 ⑫ 步兜住（退不回来就停），不会静默跑偏。
         * ★ 返回值：shell 命令没有退出码可读，所以这里恒 true。返回 true 不代表成功，
         *   真正的判据是「退回之后列表在不在」—— 这正是 [back] 的返回值**不**致命的原因。
         */
        fun defaultBack(): Boolean {
            Shell.run("input keyevent 4")
            return true
        }

        /** 真机默认的 dump：[Ui.dumpHierarchy]（u2 优先，系统 dump 兜底；只读） */
        fun defaultDump(): String = Ui.dumpHierarchy()

        /**
         * 真机默认的前台判定：`dumpsys window | grep mCurrentFocus`，取最后一行的包名。
         *
         * ── 为什么不用「dump 的树里有没有青藤节点」──
         *   树里有青藤节点 **不等于** 青藤在前台：别的 App 的悬浮层盖上来时，
         *   u2 dump 出来的仍是整个屏幕，青藤节点照样在树里 —— 于是「树里有节点」
         *   会把这个状态判成「在青藤」，然后我们就会对着一个被遮住的页面点坐标。
         *   `mCurrentFocus` 才是「谁在最上层」的直接证据，这条路在真机上验证过。
         *
         * ── 为什么不自己写正则去认 Activity ──
         *   只要包名。会话页的 Activity 名（`...FriendChatActivity`）虽然也是稳定的，
         *   但那是**额外**的收紧，不是这条停止条件的必要部分；能不能加严留给
         *   「真机观察过 ChatActivity 有几种」之后再定，现在不预设。
         *
         * ── 多行输出 ──
         *   某些设备 `mCurrentFocus` 会输出多行（`Ui.focusLines` 的注释里记了这个坑）。
         *   取**最后一行**：dumpsys 里越靠后越靠上层。
         *
         * @return 包名；读不到 / 没有焦点窗口 → null（调用方一律当「不是青藤」→ 停）
         */
        fun defaultForegroundPkg(): String? =
            parseFocusPkg(Shell.exec("dumpsys window | grep mCurrentFocus"))

        /**
         * 从 `dumpsys window | grep mCurrentFocus` 的原始输出里取包名；取不到 → null。
         *
         * 抽成**纯函数**（不碰 Shell）的唯一目的是让它可单测：这条判定是
         * [Reason.FOREGROUND_NOT_IVY] 的唯一证据，误判的后果是「在别人的页面上点坐标」，
         * 而它原来的形态嵌在 shell 调用里，JVM 上一个用例都写不了。
         *
         * 规则（每一条都比「看起来能用」更保守）：
         *   · 只认 `u<数字> <包名>/<Activity>` 这种段，别的一概不算命中；
         *   · 多行输出（[Ui.focusLines] 的注释里记了某些设备会这样）取**最后一条**命中
         *     —— dumpsys 里越靠后越靠上层；
         *   · 一行都没有 / 空输入 / 格式对不上 → null。**null 是「不知道」，不是「不是青藤」**，
         *     只是调用方把两者按同一个方向处理（都停）。
         */
        internal fun parseFocusPkg(out: String): String? =
            FOCUS_RE.findAll(out).map { it.groupValues[2] }.lastOrNull()

        /** `u0 com.wepie.ivy/com.wepie.ivy.chat.FriendChatActivity` 里的包名段 */
        private val FOCUS_RE = Regex("""u(\d+)\s+([\w.]+)/([\w.$]+)""")
    }
}
