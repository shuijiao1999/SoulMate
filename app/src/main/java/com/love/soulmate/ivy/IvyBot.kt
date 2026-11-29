package com.love.soulmate.ivy

import com.love.soulmate.core.Screen
import com.love.soulmate.core.Shell
import com.love.soulmate.core.StopSignal
import com.love.soulmate.core.Ui
import com.love.soulmate.core.UiNode
import com.love.soulmate.platform.SendResult

/**
 * 青藤之恋（com.wepie.ivy）「村口」链路自动化。
 *
 * ── 范围（任务 Q1，2026-11-27）──
 *   导航到村口·同城 → 读帖子列表 → 进详情 → 读帖子+评论 → 发一条评论 → 退回列表。
 *   **不做**：过滤、调模型、生成话术、私信、关注（Q2/Q3 才做）。
 *   也刻意不实现 ChatPlatform —— 村口是「帖子+评论」语义，套 ChatPlatform
 *   会把 ChatRow/ChatDetail 撑变形，等 Q3 定了接口再适配。
 *
 * ── 实测环境（MEIZU 21 Pro / Android 16 / 1368x3192 / 青藤 5.64.5）──
 *   资源 id 全是明文（不像小红书被混淆成 0_resource_name_obfuscated），
 *   所以整条链路**全部按 rid 定位**，不写任何坐标。
 *
 * ── 三个必须记住的坑（这台设备专属，照做即可）──
 *   ① u2 的 press back 在 Android 16 上不生效（预测性返回只弹一个预览动画，
 *      页面不动）。所有返回必须走 shell 的 `input keyevent 4` → 见 [backKey]。
 *      ★ 这个坑最阴的地方是「看起来按下去了」：u2 返回 true，页面却停在原地，
 *        于是上层的「返回列表」永远失败，日志还一片正常。
 *   ② 这台机器上 QQ 等会偶尔抢前台，dump 出来的是**整个屏幕**的树。
 *      所以每次读节点都过一遍 [own] 按包名过滤，否则会把别人的节点当成帖子。
 *   ③ 屏幕正中有时被悬浮层吃掉手势，滑动一律走左侧 x=22% 屏宽（≈300px）。
 */
object IvyBot {

    const val PKG = "com.wepie.ivy"
    const val MAIN_ACT = "$PKG/.module.start.MainActivity"

    private const val TAG = "SoulMate"

    /** 村口页顶部的三个主分段（都是 ViewGroup clickable，内含 TextView rid=ivy_tab） */
    private const val SEG_FOLLOW = "follow_tab"
    private const val SEG_CITY = "one_city_tab"
    private const val SEG_DISCOVER = "recommend_tab"

    /** 停止标志，由 Orchestrator 注入（和 XhsBot / SoulBot 一致） */
    @Volatile
    var stopCheck: (() -> Boolean)? = null

    fun throwIfStop() {
        if (stopCheck?.invoke() == true) {
            throw StopSignal()
        }
    }

    /**
     * 只保留青藤自己的节点（坑 ②）。
     *
     * `pkg` 为空也放行：有些 ROM 的子节点不带 package 属性，
     * 一律滤掉会让整棵树变空（小红书那边踩过）。
     */
    private fun own(ns: List<UiNode>): List<UiNode> =
        ns.filter { it.pkg.isEmpty() || it.pkg == PKG }

    /**
     * 系统返回（坑 ①）。
     *
     * ★ 为什么不用 `Ui.back()` / `u2.pressBack()`：
     *   u2 的 pressKey("back") 在这台 Android 16 上只触发预测性返回的预览，
     *   页面不动（返回值还是 true，骗人）。
     *   `input keyevent 4` 走的是真正的输入事件，实测每次都生效。
     *
     * 固定等 1200ms 让转场动画走完，再交给调用方校验页面。
     */
    private fun backKey() {
        Shell.run("input keyevent 4")
        Thread.sleep(1200)
    }

    private fun log(msg: String) {
        android.util.Log.i(TAG, "IvyBot: $msg")
    }

    private fun warn(msg: String) {
        android.util.Log.w(TAG, "IvyBot: $msg")
    }

    // ---------- 轮询 ----------

    /**
     * 轮询界面直到 [f] 返回非 null。
     *
     * 规格要求「所有等待用轮询到节点出现，不要死等」：
     * 每 500ms dump 一次，最多 8 次（≈4 秒）。
     *
     * @return f 的返回值；超时返回 null
     */
    private fun <T> poll(tries: Int = 8, gapMs: Long = 500, f: (List<UiNode>) -> T?): T? {
        repeat(tries) { i ->
            throwIfStop()
            val got = f(own(Ui.snap()))
            if (got != null) return got
            if (i < tries - 1) Thread.sleep(gapMs)
        }
        return null
    }

    // ---------- 页面识别 ----------

    /** 村口列表的 RecyclerView 在不在（在 = 已经在村口页） */
    private fun hasMomentRv(ns: List<UiNode>): Boolean = ns.any { it.rid == "moment_rv" }

    /**
     * 「可见头像」的最小高度（像素，**绝对像素，不用比例**）★ F5，2026-11-28 平板实测。
     *
     * ── 为什么是绝对像素 ──
     *   实测完整行的 `head_icon` 是 126px 高（平板 1079×2399 [48,836][174,962]，
     *   魅族 1368×3192 上也是 126px —— 头像用 dp 排的，两台机器一样大）。
     *   被底部 tab 栏切掉的残行是 **3px**。
     *   30px 落在「3px 残片」和「126px 真头像」中间，两边都有 ≥4 倍余量；
     *   换成比例反而随屏幕高度漂移（30px 在 2399 上是 1.25%，在 3192 上是 0.94%），
     *   而这里要表达的是「这个头像在屏幕上还剩多少可见高度」，那是像素语义，不是比例语义。
     */
    internal const val HEAD_MIN_H = 30

    /**
     * 这个 `head_icon` 节点能不能当成「一条帖子行的起点」（★ F5）。
     *
     * ── 三条件 ──
     *   ① 宽 > 0（有的 ROM 残片 dump 出 0 宽）
     *   ② `y2 > y1`（bounds 反向 = dump 异常，不是一条真的行）
     *   ③ 高 ≥ [HEAD_MIN_H]（被 tab 栏切成几像素的末行不算）
     *
     * ── 为什么要这条 ──
     *   平板上列表末行被底部 tab 栏切到只剩 3px，但仍然 dump 出
     *   `head_icon [48,2175][174,2178]`（h=3）和 text 非空的 `nickname`。
     *   旧判据 `w > 0 && h > 0` 放行它，而 `parseMoments` 的 30px 去重
     *   （那是**两个真头像之间**的去重）也拦不住它 →
     *   产出一个 `commentBounds` 全 0 的假 Moment → `openMoment` 点 (0,0)：
     *   在别人帖子/空白处乱点一下，白跑一轮还可能点到别的东西。
     *
     * 纯函数，JVM 直测（见 IvyMomentFeedTest）。
     */
    internal fun headUsable(n: UiNode): Boolean =
        n.w > 0 && n.y2 > n.y1 && n.h >= HEAD_MIN_H

    /**
     * 这个 bounds 能不能点（★ F5 / 与 `openMoment` 同一个口径）。
     *
     * 全 0 / 反向 / 退化成一维的矩形都不能点：点它就是点 (0,0) 或屏幕边缘。
     * 判据和 `openMoment` 里的 `usable()` 完全一致，抽出来是为了让
     * 「parseMoments 丢掉不能点的条目」和「openMoment 拒绝不能点的条目」
     * 不会各写一份、将来改一处漏一处。
     */
    internal fun boundsUsable(b: IntArray): Boolean =
        b.size >= 4 && b[2] > b[0] && b[3] > b[1]

    /**
     * 一条帖子的**点击目标**：优先评论按钮，评论按钮不可用时退回**正文中心**
     * （★ F10，2026-11-29）。
     *
     * ── 为什么不能「评论按钮不可用就丢弃整条」──
     *   真机（同城 feed 第 4–6 屏）日志是这样的：
     *     `parseMoments: «月月月» 的评论按钮矩形不可用（[0, 0, 0, 0]），丢弃`
     *   但**同一帧里 `nickname` / `content` / `head_icon` 全都读到了**——
     *   `comment_click` 不是 rid 读不到（平板实测平板/魅族两个版本都在，
     *   见 takeover-tmp/ui-notes/青藤村口-平板.md §4.4），而是那一行虽然渲染出了
     *   头像与文字、`moment_ops`（评论按钮的父容器）却还在屏外/未完成布局：
     *   u2 dump 会把这种节点整条丢掉（日志里 `AccessibilityNodeInfoDumper: Skipping
     *   invisible child: … moment_ops … boundsInScreen: Rect(198, 2600 - 1032, 2178)`，
     *   注意右边比左边小 —— 那是被 rv 底边裁掉的负数高度），
     *   于是 `parseMoments` 在 band 里找不到 `comment_click`，落到 `IntArray(4)`。
     *
     *   这种情况下整条**是真人真帖子**，丢掉它等于同城 feed 后半段的人一个都不评
     *   —— 那正是要修的边界。
     *
     * ── 为什么兜底目标从「头像中心」改成「正文中心」（★ F10 根因）──
     *   F9 曾把兜底设成 `head_icon` 的中心，`openMoment` 6 轮 12 次复现：
     *   点头像/昵称进的是 `UserDetailActivityV2`（**她的主页**），不是帖子详情页。
     *   主页上没有 `comment_title` / 评论列表，`inDetail` 判 false →
     *   `openMoment` 白点两次后返回 false，整轮 backToList，评不到人。
     *   正文 `content` 点在 item 内部空白处，tap 会向上派发到 `clickable=true`
     *   的 item 根（`moment_feed_item`）→ 进详情页。
     *   **头像是完全不同的语义（进主页），所以彻底不作为候选**。
     *
     * ── 退回顺序 ──
     *   ① `commentBounds` 可用 → 原样用它（进详情的主入口，语义最准）
     *   ② 否则 `contentBounds` 可用 → 用正文矩形的**中心 1px 小矩形**
     *      （不直接返回正文矩形：`openMoment` 的 tapIt 取中心点，
     *       返回小矩形只是让「点击目标」和「真正被点的那个点」日志上一致）
     *   ③ 两者都不可用 → null（真·假条目，调用方丢弃）
     *
     * 纯函数，JVM 直测（见 IvyMomentFeedTest）。
     */
    internal fun pickClickTarget(commentBounds: IntArray?, contentBounds: IntArray?): IntArray? {
        if (commentBounds != null && boundsUsable(commentBounds)) return commentBounds
        if (contentBounds != null && boundsUsable(contentBounds)) {
            val cx = (contentBounds[0] + contentBounds[2]) / 2
            val cy = (contentBounds[1] + contentBounds[3]) / 2
            // 1px 见方的极小矩形：openMoment 取中心点 = (cx, cy) 本身
            return intArrayOf(cx, cy, cx + 1, cy + 1)
        }
        return null
    }

    /** 列表里有没有真的条目（有**可见**头像才算渲染出来了；空列表 / 还在转圈时返回 false） */
    private fun hasPostHeads(ns: List<UiNode>): Boolean =
        ns.any { it.rid == "head_icon" && headUsable(it) }

    /** 是否在帖子详情页（MomentDetailActivityV2）
     *
     * ★ F10（2026-11-29）：**第一行**先排除主页。`openMoment` 的兜底点击目标曾经是
     *   头像中心，点下去进的是 `UserDetailActivityV2`（她的主页），而主页上恰好也可能
     *   出现 `back` + `thumps_up_click` 这类同 rid 的节点，于是下面的兜底判据会把它
     *   误判成「详情页」→ 上层拿主页当详情读，评错人。主页判据优先，先排除。
     */
    internal fun inDetail(ns: List<UiNode>): Boolean {
        if (inProfile(ns)) return false
        if (ns.any { it.rid == "comment_title" }) return true
        // 兜底：有返回箭头、没有列表 rv、并且有详情页独有的底部工具栏
        return ns.any { it.rid == "back" } &&
            ns.none { it.rid == "moment_rv" } &&
            ns.any { it.rid == "edit_hint" || it.rid == "comment_rv" || it.rid == "thumps_up_click" }
    }

    /**
     * 村口页顶部分段节点。
     *
     * 只认目标分段（同城 / 发现）。找不到就返回 null 并按当前分段继续 ——
     * **绝不乱点 follow_tab / recommend_tab 之外的未知分段**，
     * 因为点了「关注」那种 tab 会把列表换成完全不同的内容（还带关注语义）。
     */
    private fun segmentNode(ns: List<UiNode>, city: Boolean): UiNode? {
        val preferRid = if (city) SEG_CITY else SEG_DISCOVER
        val preferLabel = if (city) "同城" else "发现"     // 「发现」= 页面上的 recommend_tab
        ns.firstOrNull { it.rid == preferRid }?.let { return it }
        ns.firstOrNull { it.rid == "ivy_tab" && it.text.trim() == preferLabel }?.let { return it }
        val any = ns.firstOrNull {
            it.rid == SEG_CITY || it.rid == SEG_DISCOVER || it.rid == SEG_FOLLOW
        }
        if (any != null) {
            warn("分段 rid 认不出（只找到 ${any.rid}/«${any.text}»），不点，按当前分段继续")
        }
        return null
    }

    /**
     * 村口顶部分段的文字标签。`ivy_tab` 是分段里那个 TextView 的 rid，
     * rid 认不出时（ROM 换了 id）只能靠它认页面身份。
     */
    private val SEG_LABELS = listOf("关注", "同城", "发现")

    /**
     * **页面身份判据**：当前这一屏算不算「村口的帖子流」（★ F2，2026-11-28）。
     *
     * ── 为什么光有 moment_rv 不够 ──
     *   原来就位条件只有 `moment_rv 在 && (segTapped || 分段不存在)`。
     *   平板实测分段 rid 变了 → `segTapped` 恒 false、`segVisible` 也恒 false，
     *   于是「(segTapped || !segVisible)」恒真 ——
     *   **任何带 moment_rv 的页面**（寻觅/推荐/别人主页的动态流）都被判成就位，
     *   然后在错的 feed 上评。评错 feed 不会报错，只会安静地评错人。
     *
     * ── 三条必须同时成立 ──
     *   ① `moment_rv` 存在且**唯一**（两个 = 页面在转场/叠层，空间关系不可信）
     *   ② 底部 `bottom_moment_tab` 在（证明这是村口一级 tab，不是二级 feed）
     *   ③ 顶部分段至少一个可见：`follow_tab` / `one_city_tab` / `recommend_tab` 任一，
     *      **或** `ivy_tab` 的文字含「关注/同城/发现」
     *
     * 纯函数（不读屏幕、不点、不睡），所以可以 JVM 直测 —— 见 IvyMomentFeedTest。
     *
     * ★ 关于 [segTapped]：**它不会放宽任何一条判据**。
     *   刻意不允许「点过分段就免检 ③」：底部 `bottom_moment_tab` 在寻觅/我的这些
     *   一级 tab 上也都在，一旦免检 ③，从别的 tab 误进村口时又会把「有 moment_rv
     *   的任意页」当成就位 —— 那正是这个函数要堵的漏洞。
     *   参数保留是因为调用方（[ensureMomentTab] 的轮询）本身有这个状态，
     *   传进来便于日志/将来判定，判据本身与它无关。
     */
    @Suppress("UNUSED_PARAMETER")
    internal fun isOnMomentFeed(nodes: List<UiNode>, segTapped: Boolean): Boolean {
        // ① moment_rv 存在且唯一（两个 = 转场/叠层，空间关系不可信）
        val rvs = nodes.filter { it.rid == "moment_rv" }
        if (rvs.size != 1) return false

        // ② 底部村口 tab 在（证明这是村口一级 tab，不是二级 feed）
        if (nodes.none { it.rid == "bottom_moment_tab" }) return false

        // ③ 顶部分段至少一个可见；rid 认不出时按分段文字认
        val segRidVisible = nodes.any {
            it.rid == SEG_FOLLOW || it.rid == SEG_CITY || it.rid == SEG_DISCOVER
        }
        if (segRidVisible) return true
        val segTextVisible = nodes.any {
            it.rid == "ivy_tab" && SEG_LABELS.any { l -> it.text.contains(l) }
        }
        if (segTextVisible) return true

        return false
    }

    /** 底部「村口」tab（rid=bottom_moment_tab） */
    private fun bottomMomentTab(ns: List<UiNode>): UiNode? {
        val bottom = Screen.py(0.85)
        ns.firstOrNull { it.rid == "bottom_moment_tab" && it.y1 >= bottom }?.let { return it }
        ns.firstOrNull { it.rid == "bottom_moment_tab" }?.let { return it }
        // 兜底：rid 变了的 ROM 版本按文字找（「村口」）
        return ns.firstOrNull {
            it.y1 >= bottom && (it.text.trim() == "村口" || it.desc.contains("村口"))
        }
    }

    // ---------- 导航 ----------

    /**
     * 拉起青藤并进到村口·同城。
     *
     * @param city true = 同城（one_city_tab）；false = 发现（recommend_tab）
     * @return null = 成功；否则是失败原因（需要人介入）
     */
    fun ensureMomentTab(city: Boolean = true): String? {
        if (!Ui.isForeground(PKG)) {
            // ★ 不能用 `am start -n`：青藤的 MainActivity 没有 exported=true，
            //   Android 16 的 shell 去拉会报 SecurityException "not exported from uid"
            //   （实测 2026-11-27 魅族 21 Pro）。走 launcher intent（monkey）不受这个限制，
            //   对 Soul/小红书那种 exported 的也一样能用。
            //
            // ★ monkey 要点两次（实测）：第一次只是把进程拉起来，Activity 还没 resume，
            //   前台还停在别的 App（魅族上夸克浏览器/QQ 会抢前台）；
            //   等 6 秒还没到前台就再点一次，第二次才真正把界面带到前面。
            //   最多 3 次，每次之间都等，不是连点。
            var attempts = 0
            while (attempts < 3 && !Ui.isForeground(PKG)) {
                attempts++
                Shell.run("monkey -p $PKG -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1")
                var waited = 0
                while (waited < 8 && !Ui.isForeground(PKG)) {
                    Thread.sleep(1000)
                    waited++
                }
            }
            if (!Ui.isForeground(PKG)) return "拉不起青藤之恋（monkey 试了 $attempts 次，前台仍是 ${Ui.currentPackage()}）"
            Thread.sleep(2500)
        }
        Ui.waitFocusReady(6000)

        var segTapped = false
        var bottomTapped = 0
        var settled = 0

        repeat(10) {
            throwIfStop()
            val ns = own(Ui.snap())
            if (ns.isEmpty()) {
                Thread.sleep(1200)
                return@repeat
            }

            // ① 已经在村口：先把主分段切到目标（切错分段会让整轮读到别人城市的帖子）
            //
            // ★ 必须先切分段再认「就位」（2026-11-27 魅族实测）：
            //   刚进村口那一刻顶部分段还没渲染出来（只看到 recommend_tab 或一个都没有），
            //   但 moment_rv 已经在了 —— 原来这时就 return null，结果是按「推荐」读的帖子
            //   （一屏里 10 个 20-22 岁的），根本不是同城。
            //   现在：分段 tab 没出现 / 没切过 → 继续等，最多 10 轮。
            val seg = segmentNode(ns, city)
            val segVisible = ns.any { it.rid == SEG_CITY || it.rid == SEG_DISCOVER || it.rid == SEG_FOLLOW }
            if (seg != null && !segTapped) {
                log("点顶部分段：${if (city) "同城" else "发现"}")
                Ui.tap(seg.cx, seg.cy)
                segTapped = true
                Thread.sleep(2500)
                return@repeat
            }
            if (!segTapped && !segVisible && hasMomentRv(ns)) {
                // 列表在、分段还没画出来：再等一帧
                Thread.sleep(800)
                return@repeat
            }

            // ② 村口列表已就位
            //
            // ★ F2（2026-11-28 平板实测）：就位判据从「有 moment_rv」升级成
            //   [isOnMomentFeed] 的三条与。旧判据 `hasMomentRv && (segTapped || !segVisible)`
            //   在分段 rid 变了的 ROM 上恒真 —— 寻觅/推荐/别人主页的动态流都有 moment_rv，
            //   全会被判成就位，然后在**错的 feed** 上评（评错人，最严重的那类事故）。
            //   现在：三条任一不满足就继续等，10 轮耗尽报「页面身份不符」。
            if (isOnMomentFeed(ns, segTapped)) {
                if (!hasPostHeads(ns)) Thread.sleep(900)   // 再给一帧渲染时间（空列表也不会卡）
                // 切完分段后列表会刷新一次，等它稳定（连续两帧头像数一样）
                settled++
                if (settled < 2) { Thread.sleep(700); return@repeat }
                return null
            }

            // ③ 底部 tab 切到「村口」（最多点 3 次，避免死循环反复刷新）
            val tab = bottomMomentTab(ns)
            if (tab != null && bottomTapped < 3) {
                log("点底部 tab「村口」")
                Ui.tap(tab.cx, tab.cy)
                bottomTapped++
                Thread.sleep(2800)
                return@repeat
            }

            // ④ 都不认识：可能停在别人的详情页/弹窗上，按返回退一层
            backKey()
        }

        val ns = own(Ui.snap())
        if (isOnMomentFeed(ns, segTapped)) return null
        // 10 轮耗尽还没就位：区分「根本没到村口」和「到了但页面身份不符」
        // （后者几乎都是分段 rid / 底部 tab rid 变了，需要人看一眼 dump 改 rid 表）
        val looksLikeFeed = ns.any { it.rid == "moment_rv" }
        return if (city) {
            if (looksLikeFeed) "进不到村口·同城（页面身份不符）" else "进不到村口·同城"
        } else {
            if (looksLikeFeed) "进不到村口·发现（页面身份不符）" else "进不到村口·发现"
        }
    }

    // ---------- 列表 ----------

    /**
     * 读当前屏的帖子列表。
     *
     * 条目切分（规格指定的办法）：
     *   每条帖子左上都有一个 `head_icon`，**「这一条的头像 y」到「下一条头像 y」就是一条的区间**。
     *   比按容器 bounds 切稳得多 —— 帖子高度随正文/配图变化，没有固定高度可用。
     *
     * 只在 moment_rv 的可见范围内切；读不到 rv 就用整屏（Q2 可能会在滑动中途调用）。
     */
    fun readMoments(): List<Moment> = parseMoments(own(Ui.snap()))

    private fun parseMoments(ns: List<UiNode>): List<Moment> {
        if (ns.isEmpty()) return emptyList()

        val rv = ns.firstOrNull { it.rid == "moment_rv" }
        val topLimit = (rv?.y1 ?: 0) - 40
        val bottomLimit = rv?.y2 ?: Screen.height()

        // 头像锚点：小尺寸、靠左。同一条目里偶尔会 dump 出两个 head_icon（重绘），
        // 按 y 相差 < 30px 去重，否则会被切成两条帖子。
        //
        // ★ F5（2026-11-28 平板实测）：这里必须再加一道「可见高度」过滤。
        //   平板列表末行被底部 tab 栏切到只剩 3px，但仍 dump 出
        //   `head_icon [48,2175][174,2178]`（h=3）+ text 非空的 nickname。
        //   旧的 `w>0 && h>0` 放行它，而下面的 30px 去重是「两个真头像之间」的
        //   去重，对它无效 → 产出一条 commentBounds 全 0 的假 Moment，
        //   然后在 openMoment 里点 (0,0)。判据统一走 [headUsable]。
        val heads = ArrayList<UiNode>()
        for (n in ns.filter { it.rid == "head_icon" }.sortedBy { it.y1 }) {
            if (n.y1 < topLimit || n.y1 > bottomLimit) continue
            if (!headUsable(n)) continue
            if (heads.isNotEmpty() && n.y1 - heads.last().y1 < 30) continue
            heads.add(n)
        }
        if (heads.isEmpty()) return emptyList()

        val out = ArrayList<Moment>(heads.size)
        for ((i, h) in heads.withIndex()) {
            throwIfStop()

            val top = h.y1 - 40                       // 昵称可能比头像顶高一点点
            val bottom = heads.getOrNull(i + 1)?.y1 ?: (bottomLimit + 40)
            val band = ns.filter { it.y1 >= top && it.y1 < bottom }

            fun node(rid: String): UiNode? =
                band.filter { it.rid == rid && it.text.isNotBlank() }.minByOrNull { it.y1 }

            val nick = node("nickname")?.text?.trim() ?: ""
            val info = node("user_other_info")?.text?.trim() ?: ""
            val content = node("content")?.text?.trim() ?: ""

            // 一条帖子都没读到文字：说明这个 head_icon 不是帖子（比如某个卡片里的头像）
            if (nick.isBlank() && content.isBlank()) continue

            // 评论按钮：优先可点的 comment_click 容器，退而求其次用 comment_text 的位置
            val clickNode = band.filter { it.rid == "comment_click" && it.clickable }.minByOrNull { it.y1 }
                ?: band.filter { it.rid == "comment_click" }.minByOrNull { it.y1 }
                ?: node("comment_text")
            val commentBounds = clickNode?.let { intArrayOf(it.x1, it.y1, it.x2, it.y2) } ?: IntArray(4)

            // ★ F5（2026-11-28）：评论按钮矩形不可用 = 这条进不去详情页。
            //   没有可点的矩形时 openMoment 只会 warn 后返回 false，然后整轮 backToList ——
            //   与其产出一个「看起来是帖子但点不了」的 Moment 让上层白跑一趟，
            //   不如在这里就丢掉（假 Moment 的典型形态就是 commentBounds 全 0）。
            //
            // ★ F9（2026-11-29）**放宽**：只有「评论按钮 和 头像都不可用」才丢。
            //   根因不是 rid 改名（平板/魅族 5.64.x 都还有 comment_click，见
            //   takeover-tmp/ui-notes/青藤村口-平板.md §4.4），而是后半段条目里
            //   `moment_ops`（comment_click 的父容器）被 rv 底边裁到屏外/未完成布局，
            //   u2 dump 直接跳过它（日志可见 `Skipping invisible child: … moment_ops …
            //   boundsInScreen: Rect(198, 2600 - 1032, 2178)`），而同一帧里
            //   `head_icon` / `nickname` / `content` 全都读到了。这类条目是真人真帖子，
            //   ★ F10（2026-11-29）兜底**改成正文中心**：头像是「进她的主页」的语义，
            //   点下去到 `UserDetailActivityV2`，`inDetail` 判 false，openMoment 白跑
            //   （真机 6 轮 12 次复现）。正文点在 item 内部，tap 向上派发到
            //   `clickable=true` 的 item 根 → 进详情页。
            //
            // 正文矩形：进详情时优先点它（见 Moment.contentBounds 的说明），
            // 也是评论按钮缺失时的兜底点击目标 —— 所以必须先算好再传给 pickClickTarget。
            val contentBounds = band.filter { it.rid == "content" && it.text.isNotBlank() }
                .minByOrNull { it.y1 }?.let { intArrayOf(it.x1, it.y1, it.x2, it.y2) } ?: IntArray(4)
            val headBounds = intArrayOf(h.x1, h.y1, h.x2, h.y2)
            val clickTarget = pickClickTarget(commentBounds, contentBounds)
            if (clickTarget == null) {
                warn("parseMoments: «${nick.ifBlank { "(无昵称)" }}» 评论按钮与正文都不可点（评论=${commentBounds.toList()}，正文=${contentBounds.toList()}），丢弃")
                continue
            }
            if (!boundsUsable(commentBounds)) {
                log("parseMoments: «${nick.ifBlank { "(无昵称)" }}» 评论按钮不可用，改用正文中心 ${clickTarget.toList()}")
            }

            // 配图：条目里的「大图」ImageView。头像(147px 宽)和性别小图标都不算。
            // ★ 只能算启发式（配图也可能被渲染成带背景的 View），Q2 做视觉时以 headBounds 裁图为准。
            val bigW = Screen.px(0.25)
            val bigH = Screen.px(0.08)
            val hasImage = band.any {
                it.cls == "ImageView" && it.rid != "head_icon" && it.rid != "gender" &&
                    it.w >= bigW && it.h >= bigH
            }

            val (age, cityName) = splitInfo(info)
            out.add(
                Moment(
                    nickname = nick,
                    info = info,
                    age = age,
                    city = cityName,
                    content = content,
                    hasImage = hasImage,
                    headBounds = headBounds,
                    commentBounds = clickTarget,
                    contentBounds = contentBounds,
                    commentText = node("comment_text")?.text?.trim() ?: "",
                )
            )
        }
        return out
    }

    /**
     * 把 `user_other_info` 切成（年龄, 城市）。
     *
     * 实测格式：`01年 · 上海 · 同行业 · 年薪20w+` / `01年 · 上海 · 新加入嘉宾`
     * 规格明确「第一段年龄、第二段城市」，所以按 ` · ` 切完直接取前两段，**不猜**：
     * 切不出第二段就把城市留空（让 Q2 自己决定要不要用）。
     */
    private fun splitInfo(info: String): Pair<String, String> {
        if (info.isBlank()) return "" to ""
        val parts = info.split(Regex("[·・•]")).map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return "" to ""
        val age = parts[0]
        val city = parts.getOrNull(1) ?: ""
        return age to city
    }

    /**
     * 滑动后等新一屏布局稳定：**基线 1500ms**，再轮询到「新的顶头像 y 变了」为止（★ F9）。
     *
     * ── 为什么原来 1200ms 不够 ──
     *   真机第 4–6 屏的日志形态是：头像/昵称/正文都 dump 出来了，
     *   但 `moment_ops`（`comment_click` 的父容器）还是屏外状态
     *   （u2 侧 `Skipping invisible child: … moment_ops … boundsInScreen: Rect(198, 2600 - 1032, 2178)`）——
     *   也就是说**这一屏的 item 还在布局/预取（prefetch）过程中**就被 dump 了。
     *   一个「滑动惯性走完」的固定 sleep 猜不准布局何时结束，所以再补一层轮询：
     *   等到「新的最靠上头像的 y 和滑动前那一帧不同」才返回。
     */
    private const val SCROLL_SETTLE_MS = 1500L

    /**
     * 往下翻一屏。
     *
     * ★ 必须走左侧 x=22% 屏宽（≈300px）：这台机器屏幕正中/右侧有悬浮层会吃掉手势，
     *   走中间的话列表纹丝不动（小红书那边同一个坑，踩过一整轮）。
     *
     * ★ F9（2026-11-29）：滑完先等 [SCROLL_SETTLE_MS]，再轮询确认「列表真的动了」。
     *   只加 sleep 是猜；只轮询会在「惯性还在滑、坐标每帧都变」时立刻误判成功。
     *   两者叠加才是「新一屏已经落定」。
     */
    fun scrollMoments() {
        // 滑动前的基线：最靠上那个**可用**头像的 y（没有就退化成「只 sleep」）
        val beforeY = own(Ui.snap())
            .filter { it.rid == "head_icon" && headUsable(it) }
            .minOfOrNull { it.y1 }

        val x = Screen.px(0.22)
        Ui.swipe(x, Screen.py(0.78), x, Screen.py(0.32), 520)
        Thread.sleep(SCROLL_SETTLE_MS)

        if (beforeY == null) return   // 读不到基线（空屏/还在转圈），固定 sleep 已经是全部能做的
        val moved = poll(tries = 4, gapMs = 400) { ns ->
            val afterY = ns.filter { it.rid == "head_icon" && headUsable(it) }.minOfOrNull { it.y1 }
            if (afterY != null && afterY != beforeY) ns else null
        }
        if (moved == null) {
            warn("scrollMoments: 滑完等了 ${SCROLL_SETTLE_MS}ms + 轮询，顶头像 y 仍是 $beforeY（可能已到底/滑不动），继续按当前屏读")
        }
    }

    /**
     * 打开某条帖子的详情：点 [Moment.commentBounds]（= 评论按钮，或评论按钮不可用时的**正文中心**）。
     *
     * ★ F9（2026-11-29）：点击目标由 `parseMoments` 里的 [pickClickTarget] 决定，
     *   这里只负责「点它 + 验证进没进详情」。
     *
     * ★ F10（2026-11-29）：兜底目标从头像中心改成正文中心（点头像进的是**她的主页**
     *   `UserDetailActivityV2`，不是详情页）。另外这里加了一道安全退回：poll 一发现
     *   「进的是主页」就立刻 `backKey()` 并返回 false，不再点第二次。
     *
     * 确认方式：轮询到「comment_title 或 back + 详情页工具栏」出现。
     * @return 是否真的进了详情页
     */
    fun openMoment(m: Moment): Boolean {
        // ★ 只点评论按钮/正文（2026-11-27 魅族实测：点评论按钮之外的空档没反应；
        //   F10 起兜底是正文中心，正文点下去会向上派发到 item 根进详情）。
        //   comment_click 落进底部手势区时把点击点往上挪，不换目标。
        //
        // ★ 点两次（实测同一个按钮第一下没反应、第二下就进了 —— 列表刚滚完还在惯性滑动时
        //   坐标会偏一点）。第二次之前重新读一遍屏幕找最新的 comment_click 位置，不复用旧坐标。
        fun usable(b: IntArray) = boundsUsable(b)
        val b = m.commentBounds
        if (!usable(b)) {
            warn("openMoment: «${m.nickname}» 没有可点的矩形（评论按钮/正文都不可用），不点")
            return false
        }
        throwIfStop()

        fun tapIt(bounds: IntArray) {
            val ty = ((bounds[1] + bounds[3]) / 2).coerceAtMost(Screen.py(0.86).toInt())
            Ui.tap((bounds[0] + bounds[2]) / 2, ty)
        }
        fun freshBounds(): IntArray? {
            val ns = own(Ui.snap())
            val rv = ns.firstOrNull { it.rid == "moment_rv" }
            val nick = ns.firstOrNull { it.rid == "nickname" && it.text.trim() == m.nickname }
                ?: return null
            val top = nick.y1 - 60
            val bottom = (ns.filter { it.rid == "head_icon" && it.y1 > nick.y1 }.minOfOrNull { it.y1 })
                ?: (rv?.y2 ?: Screen.height())
            val c = ns.filter { it.rid == "comment_click" && it.y1 in top..bottom }.minByOrNull { it.y1 }
                ?: return null
            return intArrayOf(c.x1, c.y1, c.x2, c.y2)
        }

        log("进详情：「${m.nickname}」 评论按钮=${b.toList()}")
        tapIt(b)
        var lastDump = -1
        // ★ F10（2026-11-29）：点到她的主页时必须**立刻**退，不能再点第二次 ——
        //   第二次会用同一落点再进一次主页，越退越乱（真机 6 轮 12 次复现的就是这个形态）。
        var landedOnProfile = false
        val hit = poll { ns ->
            lastDump = ns.size
            // dump 失败（空列表）≠「没进详情」：u2 偶发返回空帧，直接当没进会让
            // 这里白等满 4 秒才重点一次。补一次短 sleep 再重试同一轮。
            if (ns.isEmpty()) {
                Thread.sleep(500)
                return@poll null
            }
            if (inProfile(ns)) {
                warn("openMoment: 点到主页了（不是帖子详情），按 back 退回")
                backKey()
                landedOnProfile = true
                return@poll emptyList<UiNode>()   // 非 null → 结束 poll，由外层判 landedOnProfile
            }
            if (inDetail(ns)) ns else null
        }
        if (landedOnProfile) return false
        if (hit != null) return true
        warn("openMoment: 第一下没进（poll 期间节点数 $lastDump，focus=${Ui.currentActivity()}）")

        val b2 = freshBounds()
        if (b2 != null && usable(b2)) {
            log("openMoment: 第一下没进，重读坐标再点一次 ${b2.toList()}")
            tapIt(b2)
            if (poll { ns -> if (inDetail(ns)) ns else null } != null) return true
        }
        warn("openMoment: 点了点击目标但没进详情页")
        return false
    }

    // ---------- 详情 ----------

    /**
     * 读详情页：帖子本体 + 评论列表。
     *
     * 分区办法：
     *   · 帖子本体 = `comment_title`（「评论 1」）**和** `comment_rv` 两者顶点以上的区域，
     *     取更靠上的那个当分界线（有的帖子没有评论，comment_rv 不存在）。
     *   · 评论 = comment_rv 范围内的 `comment_content_text`，每条往上找最近的
     *     nickname / user_other_info，往下（找不到就往上）找最近的 time。
     *
     * ★ 名字/资料的搜索下界卡在 comment_rv 顶部，否则**第一条评论的昵称会抓到
     *   帖子作者本人**（帖子 nickname 就在上面）。
     */
    fun readMomentDetail(): MomentDetail {
        val ns = own(Ui.snap())
        if (ns.isEmpty()) return MomentDetail()

        val commentTitle = ns.filter { it.rid == "comment_title" }.minByOrNull { it.y1 }
        val rv = ns.firstOrNull { it.rid == "comment_rv" }

        // ★ 帖子本体不能按「comment_rv 顶点以上」切（2026-11-27 魅族实测）：
        //   青藤把帖子本体放在 comment_rv 的**第一项**里（moment_feed_item），
        //   rv.y1=326 而正文 content.y1=361 → 按 y 切会把正文整个切掉，读到 0 字。
        //   正确做法：昵称/资料取顶栏的；正文取**最靠上**的那个 rid=content
        //   （评论用的是 comment_content_text，不同 rid，不会混）。
        //
        // ★ F6（2026-11-28）：顶栏下界从写死的 `y < 400` 改成屏幕高度的 14%。
        //   400px 在 1080×2400 上占 16.7%、在 1368×3192 上只占 12.5% ——
        //   同一段「顶部栏」在两种屏上取到的带不一样宽，平板容易把评论区第一条的
        //   昵称也圈进来（于是 detail.nickname 取到评论者，评错人闸门误杀）。
        //   14% 在两个设备上分别 = 336 / 447，都落在顶部栏之内，且都够不到评论区。
        val topY = Screen.py(0.14)
        val top = ns.filter { it.y1 < topY }
        val nickNode = top.filter { it.rid == "nickname" && it.text.isNotBlank() }
            .minByOrNull { it.y1 }
        val nick = nickNode?.text?.trim() ?: ""
        val info = top.filter { it.rid == "user_other_info" && it.text.isNotBlank() }
            .minByOrNull { it.y1 }?.text?.trim() ?: ""
        val content = ns.filter { it.rid == "content" && it.text.isNotBlank() }
            .minByOrNull { it.y1 }?.text?.trim() ?: ""
        // 正文以下、评论区以上：帖子本体可能带的配图
        val contentY = ns.filter { it.rid == "content" && it.text.isNotBlank() }
            .minByOrNull { it.y1 }?.y2 ?: 0
        val body = ns.filter { it.y1 >= contentY && it.y1 < (commentTitle?.y1 ?: Screen.height()) }

        val bigW = Screen.px(0.25)
        val bigH = Screen.px(0.08)
        val hasImage = body.any {
            it.cls == "ImageView" && it.rid != "head_icon" && it.rid != "gender" &&
                it.w >= bigW && it.h >= bigH
        }

        // 「评论 1」→ 1；没有数字就 -1（= 不知道，不是 0）
        val count = commentTitle?.text?.let { t ->
            Regex("\\d+").find(t)?.value?.toIntOrNull() ?: -1
        } ?: -1

        val comments = ArrayList<MomentComment>()
        val rvTop = rv?.y1 ?: (commentTitle?.y1 ?: Screen.py(0.40).toInt())
        val rvBottom = rv?.y2 ?: Screen.py(0.88).toInt()
        // ★ V5（2026-11-28）：排掉**占位节点**，否则读回验证会拿占位当评论。
        //
        //   真机 dump（takeover-tmp/q_comments.xml，1368×3192）：
        //     comment_title        「评论 1」  [0,967][1368,1075]
        //     comment_content_text 「展开说说」[210,1289][406,1355]   ← 在 rv 矩形内！
        //   这个「展开说说」是**被折叠评论的展开按钮**（`comment_content` 容器里的
        //   TextView，和真评论同一个 rid），它落在 comment_rv 的矩形里、y 也够低，
        //   所以旧代码的 y 过滤完全拦不住它 —— 于是「视口最下方那条评论」读出来
        //   永远是「展开说说」，任何内容都对不上，必然 verify_failed。
        //
        //   两条排除规则：
        //     ① 文本就是「展开说说」（折叠展开按钮 / 输入区提示语）
        //     ② y1 在 comment_title **之上** 的 comment_content_text
        //        （那是输入区那行占位「走心，说点好听的…」，不是评论）
        //
        //   ★ ② 只在**这一帧真的有 comment_title** 时生效：comment_title 是
        //     comment_rv 里的一项，往下滚过之后它会滚出屏幕。那时若把「标题不存在」
        //     当成 y=+∞，就会把所有真评论全滤掉 —— 读回永远为空，比原来更糟。
        val titleY = commentTitle?.y1
        val texts = ns.filter {
            it.rid == "comment_content_text" && it.text.isNotBlank() &&
                it.y1 >= rvTop - 4 && it.y1 <= rvBottom + 4 &&
                it.text.trim() != "展开说说" &&
                (titleY == null || it.y1 >= titleY)
        }.sortedBy { it.y1 }

        for (t in texts) {
            throwIfStop()
            // 同一条评论里昵称/资料在正文上方，窗口 420px；下界卡在 rvTop，
            // 防止抓到帖子作者的昵称。
            val lo = maxOf(rvTop - 4, t.y1 - 420)
            val cNick = ns.filter {
                it.rid == "nickname" && it.text.isNotBlank() &&
                    it.y1 >= lo && it.y2 <= t.y1
            }.maxByOrNull { it.y1 }?.text?.trim() ?: ""
            val cInfo = ns.filter {
                it.rid == "user_other_info" && it.text.isNotBlank() &&
                    it.y1 >= lo && it.y1 <= t.y1
            }.maxByOrNull { it.y1 }?.text?.trim() ?: ""
            // 时间：优先正文下方 320px 内最近的，退而求其次往上 300px 内最近的
            val tBelow = ns.filter {
                it.rid == "time" && it.text.isNotBlank() &&
                    it.y1 >= t.y2 - 20 && it.y1 <= t.y2 + 320
            }.minByOrNull { it.y1 }
            val tAbove = ns.filter {
                it.rid == "time" && it.text.isNotBlank() &&
                    it.y2 <= t.y1 && it.y1 >= t.y1 - 300
            }.maxByOrNull { it.y1 }
            comments.add(
                MomentComment(
                    nickname = cNick,
                    info = cInfo,
                    text = t.text.trim(),
                    time = (tBelow ?: tAbove)?.text?.trim() ?: "",
                    y = t.y1,
                )
            )
        }

        if (ns.none { it.rid == "back" } && nick.isBlank() && content.isBlank() && comments.isEmpty()) {
            warn("readMomentDetail: 不像详情页（没有 back / 帖子 / 评论）")
        }

        return MomentDetail(
            nickname = nick,
            info = info,
            content = content,
            hasImage = hasImage,
            commentCount = count,
            comments = comments,
            nicknameY = nickNode?.y1 ?: 0,
        )
    }

    // ---------- 主页（资料 + 相册大图） ----------

    /** 是否在**她的主页**（UserDetailActivityV2）。
     *
     * 判据：`user_detail`（主页根容器，★ F10 2026-11-29 新增）、
     * `age_and_school`（「25岁 · 郑州西亚斯学院」）或 `about_me` 容器出现。
     * 这些节点是主页独有的，详情页/列表页都没有；`user_detail` 在全部 7 份
     * 主页 dump 里都在、全部详情 dump 里都没有，是三者中最稳的一条。
     */
    internal fun inProfile(ns: List<UiNode>): Boolean =
        ns.any { it.rid == "user_detail" } ||
            ns.any { it.rid == "age_and_school" } ||
            ns.any { it.rid == "about_me" }

    /**
     * 详情页顶部的帖主昵称。
     *
     * ★ 只认顶栏里的那个（lead 真机验证：详情页顶部昵称贴在最上面）。
     *   为什么要卡 y：详情页的**评论**里也有 rid=nickname，取「第一个」可能取到评论者，
     *   点进去就是别人的主页 —— 评给错的人，整条链路白跑。
     *   真找不到（换机型 y 变了）才退回「最靠上的那个」并打 warn，绝不静默。
     *
     * ★ F6（2026-11-28）：下界从写死的 `y < 400` 改成 `y < Screen.py(0.14)`。
     *   400px 在 1080×2400 平板上是 16.7%、在 1368×3192 魅族上只有 12.5%，
     *   同一段「顶部栏」两台机器切出来的带宽度不一样。14% = 336 / 447，
     *   两端都落在顶部栏内，且都够不到评论区（见 [readMomentDetail] 同一处的说明）。
     */
    private fun topNickname(ns: List<UiNode>): UiNode? {
        val topY = Screen.py(0.14)
        val all = ns.filter { it.rid == "nickname" && it.text.isNotBlank() }.sortedBy { it.y1 }
        all.firstOrNull { it.y1 < topY }?.let { return it }
        val fallback = all.firstOrNull()
        if (fallback != null) {
            warn("readProfile: 顶部没有 y<$topY 的 nickname，退回最靠上的那个（y=${fallback.y1}）")
        }
        return fallback
    }

    /** `photo2`（相册大图）的矩形；没有 / 尺寸异常 → null */
    private fun photoBoundsOf(ns: List<UiNode>): IntArray? {
        val n = ns.filter { it.rid == "photo2" && it.w > 0 && it.h > 0 }
            .maxByOrNull { it.w.toLong() * it.h }
            ?: return null
        // 太小的不是相册大图（真机实测占满屏宽、高 ~1270px）
        if (n.w < Screen.px(0.40) || n.h < Screen.py(0.08)) {
            warn("readProfile: photo2 尺寸异常（${n.w}x${n.h}），当作没有")
            return null
        }
        return intArrayOf(n.x1, n.y1, n.x2, n.y2)
    }

    /**
     * 自我介绍全文。
     *
     * 结构是 `about_me`（容器）→ `content`（TextView，可能多段）。
     * ★ 为什么要在容器里过滤，而不是直接取第一个 content：
     *   主页上「标签区」「资料卡」里也可能有 rid=content 的 TextView，
     *   取错了就把别人的字段当成自我介绍丢给模型。
     *   容器读不到时退回「age_and_school 之下的 content」并打 warn（换版本时的兜底）。
     */
    private fun aboutText(ns: List<UiNode>): String {
        val contents = ns.filter { it.rid == "content" && it.text.isNotBlank() }
        if (contents.isEmpty()) return ""

        val box = ns.filter { it.rid == "about_me" }.maxByOrNull { it.w.toLong() * it.h }
        if (box != null) {
            val inside = contents.filter {
                it.cx in box.x1..box.x2 && it.cy in box.y1..box.y2
            }
            if (inside.isEmpty()) {
                warn("readProfile: about_me 容器里没读到 content")
                return ""
            }
            return inside.sortedBy { it.y1 }.joinToString("\n") { it.text.trim() }
        }

        val top = ns.filter { it.rid == "age_and_school" }.maxByOrNull { it.y2 }?.y2 ?: 0
        val below = contents.filter { it.y1 >= top }
        if (below.isNotEmpty()) {
            warn("readProfile: 没读到 about_me 容器，按 age_and_school 之下的 content 兜底")
        }
        return below.sortedBy { it.y1 }.joinToString("\n") { it.text.trim() }
    }

    /** 读当前屏的主页字段（photo2 单独由 [photoBoundsOf] 读，因为要滚一屏才出现） */
    private fun parseProfile(ns: List<UiNode>): IvyProfile {
        if (ns.isEmpty()) return IvyProfile()
        val nick = ns.filter { it.rid == "nickname" && it.text.isNotBlank() }
            .minByOrNull { it.y1 }?.text?.trim() ?: ""
        val age = ns.filter { it.rid == "age_and_school" && it.text.isNotBlank() }
            .minByOrNull { it.y1 }?.text?.trim() ?: ""
        val avatar = ns.filter { it.rid == "user_avatar" && it.w > 0 && it.h > 0 }
            .maxByOrNull { it.w.toLong() * it.h }
            ?.let { intArrayOf(it.x1, it.y1, it.x2, it.y2) }
        val tags = ns.filter { it.rid == "tag_tv" && it.text.isNotBlank() }
            .sortedBy { it.y1 }.map { it.text.trim() }.distinct()
        return IvyProfile(
            nickname = nick,
            ageAndSchool = age,
            about = aboutText(ns),
            tags = tags,
            photoBounds = photoBoundsOf(ns),
            avatarBounds = avatar,
        )
    }

    /**
     * 合并「滚屏前」「滚屏后」两次读到的主页字段。
     *
     * 滚一屏是为了让 photo2 出现，但滚完 age/about/tags 可能已经滑出屏幕。
     * 所以**文字字段**逐字段取「先有的那份」，两个都空就留空 —— **绝不拼一段假资料**。
     *
     * ★ bounds 不一样（P1，2026-11-28）：**坐标必须和 onPage 那一刻的截图同帧**，
     *   所以头像走 [chooseAvatarBounds] 而不是「先有的优先」。
     *   原来这一行是 `a.avatarBounds ?: b.avatarBounds`，滚过屏之后取到的
     *   是首帧那张「已经滑出屏幕」的头像坐标 → 裁到文字区 → 模型答「不是人像」。
     *
     * @param scrolled 是否已经滚过一屏（决定头像坐标取哪一帧，见 [chooseAvatarBounds]）
     */
    private fun mergeProfile(a: IvyProfile, b: IvyProfile, scrolled: Boolean): IvyProfile = IvyProfile(
        nickname = a.nickname.ifBlank { b.nickname },
        ageAndSchool = a.ageAndSchool.ifBlank { b.ageAndSchool },
        // about 两份都有时取更长的：滚屏后可能读到后面几段
        about = if (b.about.length > a.about.length) b.about else a.about,
        tags = if (a.tags.isNotEmpty()) a.tags else b.tags,
        photoBounds = a.photoBounds ?: b.photoBounds,
        avatarBounds = chooseAvatarBounds(a.avatarBounds, b.avatarBounds, scrolled),
    )

    /**
     * 头像该用哪一帧的坐标（P1，2026-11-28）。
     *
     * ── 不变量 ──
     *   返回值必须能和 **onPage 被调用那一刻的截图**对上。`evaluateRegionIvy`
     *   在那个回调里现拍一帧、按这个坐标去裁 —— 坐标差一帧，裁到的就是另一块区域。
     *
     * ── 三种情况 ──
     *   · [scrolled] = false → 首帧就是当前帧，用 [firstFrame]；
     *   · [scrolled] = true  → 只信 [currentFrame]（滚完屏那一帧）；
     *   · 滚了屏但 [currentFrame] = null → **返回 null，绝不退回 [firstFrame]**。
     *     宁可这一轮不打分（上游 [com.love.soulmate.ivy.IvyFilter.checkProfile]
     *     会报「没有人像分（没图或识别失败）」），也不拿一张过期坐标去裁一块文字，
     *     让模型误判成「不是人像」—— 那等于凭一段文字否掉一个真人。
     *
     * ── 为什么参数是 IntArray 而不是 android.graphics.Rect ──
     *   `Rect` 是 Android 框架类，在纯 JVM 单测里构造会抛 "Stub!"（没有
     *   `returnDefaultValues`），这个函数就测不了。本文件其余 bounds（
     *   [photoBoundsOf]、[parseProfile]）本来就统一用 `[x1,y1,x2,y2]` 的 IntArray，
     *   这里跟着用，测试可以只喂数组。
     *
     * ── 为什么选方案 A（滚完屏再 dump 一帧）而不是方案 B（滚之前就回调）──
     *   编排方 [com.love.soulmate.engine.Orchestrator] 第 ⑥ 步是
     *   `p.photoBounds ?: p.avatarBounds` —— 它要的正是「相册大图优先」。
     *   方案 B 要在滚屏前回调，那时 photo2 还没出现，回调里只能拿到头像，
     *   等 readProfile 滚完才发现有 photo2，就得再回调一次 → 打分逻辑被调两次、
     *   代价是两次视觉调用，还可能一人两次判分。方案 A 只多一次 dump（约 0.5s，纯本地），
     *   对调用方的契约一个字不变，且照片/头像**都在同一帧里读出来**。
     */
    internal fun chooseAvatarBounds(
        firstFrame: IntArray?,
        currentFrame: IntArray?,
        scrolled: Boolean,
    ): IntArray? = if (!scrolled) firstFrame else currentFrame

    /** 详情页的标志节点在不在（`edit_hint` 输入框提示 / `comment_title`「评论 1」） */
    private fun inDetailMarked(ns: List<UiNode>): Boolean =
        ns.any { it.rid == "edit_hint" } || ns.any { it.rid == "comment_title" }

    /** 从主页退回详情页：先一次 back，确认不到再补一次 */
    private fun backToDetail(): Boolean {
        backKey()
        if (poll(tries = 5) { ns -> if (inDetailMarked(ns)) ns else null } != null) return true
        warn("readProfile: 一次 back 没回详情页，再按一次")
        backKey()
        return poll(tries = 5) { ns -> if (inDetailMarked(ns)) ns else null } != null
    }

    /**
     * 进她的主页读资料 + 相册大图（Q3，2026-11-27）。
     *
     * ── 调用前提 ──
     *   **当前必须在帖子详情页**（MomentDetailActivityV2）。
     *   为什么不在列表页点昵称：列表里点昵称可能点到相邻条目的别人
     *   （条目区间靠 head_icon 切，昵称节点略有粘连），详情页顶部那个昵称一定是帖主。
     *
     * ── 为什么带一个回调 [onPage] ──
     *   `photoBounds` 是**屏幕绝对坐标**，只有人还停在主页上截屏才有意义。
     *   如果读完就退出去、再由编排方截图，截到的是详情页 —— 评的是错的图。
     *   所以本函数在「滚完屏、资料读全、还没按返回」的那一刻回调一次，
     *   编排方在回调里调 `Portrait.evaluateRegionIvy(...)` 打分。
     *   **评分逻辑不在这里**（IvyBot 不依赖 llm/Portrait，保持纯 UI 层）。
     *
     * ── 流程 ──
     *   ① 确认在详情页 → ② 点顶部 nickname → ③ 轮询 age_and_school/about_me
     *   确认进了主页（没进去直接返回 null，**不按 back**：按了会把详情页也退掉）
     *   ④ 读首屏字段 → ⑤ 没有 photo2 就左侧滚一屏再读
     *   ⑥ 回调 onPage（此刻还在主页，可截图）
     *   ⑦ backKey 回详情页（确认不到 edit_hint/comment_title 就再按一次）
     *
     * ── ★ 不变量（2026-11-28 修 P1）：onPage 回调时「bounds 与截图同帧」──
     *   **onPage 被调用时，[IvyProfile] 里的每个 bounds 都必须是「当前这一帧」的坐标。**
     *   因为截图发生在 [onPage] 里面（`Portrait.evaluateRegionIvy` 现拍一帧，再按这个
     *   bounds 去裁），坐标只要早一帧，裁到的就是**别的东西**。
     *
     *   为什么之前会差一帧：首帧读到的 `avatarBounds`（`user_avatar`）在滚屏之后就
     *   失效了 —— 头像已滑出屏幕，原坐标落在**文字区**。旧代码 `mergeProfile` 优先
     *   取首帧那份，于是裁出一块文字丢给视觉模型，模型很忠实地答「不是人像」，
     *   4/4 全被拒。问题不在模型，在坐标。
     *
     *   怎么保证的（**方案 A**：滚完屏再 dump 一帧，用新帧的头像覆盖）：
     *     · 没滚屏 → 首帧就是当前帧，用首帧的 `avatarBounds`；
     *     · 滚了屏 → 用**第二帧**（与 onPage 时的画面同一帧）的 `user_avatar`；
     *       第二帧里读不到头像（真的滚走了）→ **置 null，绝不退回首帧那份**；
     *     · `photoBounds` 本来就是第二帧读出来的（photo2 只在滚屏后出现），天然同帧。
     *   取舍见 [chooseAvatarBounds] 的 KDoc（多一次 dump 约 0.5s，换掉一整类评错人）。
     *
     * @return 读到的资料；没进主页 / 没退回详情页 / 异常 → null
     */
    fun readProfile(onPage: ((IvyProfile) -> Unit)? = null): IvyProfile? {
        try {
            throwIfStop()
            val ns0 = own(Ui.snap())
            if (ns0.isEmpty()) {
                warn("readProfile: 读不到界面树")
                return null
            }
            if (!inDetail(ns0)) {
                warn("readProfile: 当前不在帖子详情页，不进主页（列表页点昵称可能点到别人）")
                return null
            }
            val nick = topNickname(ns0)
            if (nick == null) {
                warn("readProfile: 详情页顶部找不到 nickname，进不去主页")
                return null
            }
            log("进主页：「${nick.text.trim()}」 昵称=(${nick.x1},${nick.y1})")
            throwIfStop()
            Ui.tap(nick.cx, nick.cy)

            // ★ 确认真的进了主页才继续：点空/点偏了页面根本没动，
            //   这时候按 back 会把详情页退掉，后面全错位。
            val entered = poll { ns -> if (inProfile(ns)) ns else null }
            if (entered == null) {
                warn("readProfile: 点了昵称但没进主页（没等到 user_detail / age_and_school / about_me），不按 back")
                return null
            }
            Thread.sleep(700)   // 首屏头像/图片解码

            var prof = parseProfile(own(Ui.snap()))

            if (prof.photoBounds == null) {
                // 相册大图在首屏下面一屏才出现（真机 y≈473..1746）。
                // ★ 只滚一屏、走左侧 x=22%：滚太多会到「性格测试」甚至到底部，
                //   photo2 反而被滑过去；走中间会被悬浮层吃掉手势（见文件头的坑 ③）。
                log("readProfile: 首屏没有 photo2，往下滚一屏再看")
                val x = Screen.px(0.22)
                Ui.swipe(x, Screen.py(0.70), x, Screen.py(0.35), 450)
                Thread.sleep(1300)
                // ★ P1（关键）：这一帧既是读 photo2 的帧，也是 onPage 时要被裁的那一帧。
                //   头像坐标必须从**这里**取 —— 首帧那份已经被滚到屏幕外了。
                //   mergeProfile(..., scrolled = true) 内部就只认这一帧的头像。
                prof = mergeProfile(prof, parseProfile(own(Ui.snap())), scrolled = true)
                if (prof.photoBounds == null) {
                    log("readProfile: 滚过一屏仍然没有 photo2（她大概没发过照片），用头像兜底")
                }
                if (prof.avatarBounds == null) {
                    warn(
                        "readProfile: 滚过一屏后读不到 user_avatar（头像已滑出屏幕），" +
                            "本轮不按首帧坐标兜底 —— 那会裁到文字区，模型只会答「不是人像」"
                    )
                }
            }
            // ★ 没滚屏时 prof 就是首帧那份，[chooseAvatarBounds] 在 scrolled=false 分支
            //   返回的也正是它。**别在这里加「补回首帧头像」的逻辑** ——
            //   滚过屏还用首帧坐标，正是 P1 要修的那个 bug。

            log("readProfile: 「${prof.nickname}」 ${prof.brief()}" +
                " 标签=${prof.tags.joinToString("/")} 自我介绍 ${prof.about.length} 字")

            // ★ 还停在主页上：把截图时机交给编排方（评分要用这一屏）。
            //   不变量：此刻 prof 里的 bounds 与这一帧截图**同帧**（见上面的 KDoc）。
            onPage?.invoke(prof)

            throwIfStop()
            if (!backToDetail()) {
                warn("readProfile: 没能退回详情页（资料读到了，但页面位置不对）")
                return null
            }
            return prof
        } catch (s: StopSignal) {
            throw s
        } catch (t: Throwable) {
            warn("readProfile: 异常 ${t.javaClass.simpleName} ${t.message}")
            return null
        }
    }

    // ---------- 发评论 ----------

    private fun findEditHint(ns: List<UiNode>): UiNode? =
        ns.filter { it.rid == "edit_hint" }.minByOrNull { it.y1 }
            // 兜底：rid 变了按提示语找（「走心，说点好听的…」）
            ?: ns.firstOrNull { it.cls == "TextView" && it.text.contains("走心") }

    private fun findEditContent(ns: List<UiNode>): UiNode? =
        ns.firstOrNull { it.rid == "edit_content" }
            ?: ns.firstOrNull { it.cls == "EditText" && it.y1 > Screen.py(0.55) }

    /**
     * 找「发送」按钮（★ F4，2026-11-28）。
     *
     * ── 两级查找 ──
     *   ① `rid == "submit"` 且 `enabled == true`   ← 首选，稳定 rid
     *   ② 退回文字匹配（`findSendButton` 的旧逻辑）——只在**整屏没有 submit 节点**时用
     *
     * ── 为什么 submit 存在但 disabled 时**不退回文字** ──
     *   归档 dump（q_comment_input.xml）证实：同一块输入区里
     *   `submit` 空输入时 `enabled=false`、有字才 true。
     *   所以 submit 存在且 disabled == **输入没进去**。
     *   这时候退回文字匹配再点一下，点到的还是同一个 disabled 控件：
     *   表面「点了发送」，实际是一次空放，评论没发、读回验证必然失败，
     *   整条被记成 verify_failed —— 把「没发出去」误报成「发了但没生效」，
     *   是最难查的那种日志。返回 null 让 [sendComment] 走 no_send + 清空草稿。
     *
     * ── enabled 缺失按 false 处理 ──
     *   ROM 不吐 enabled 属性时无法证明它可点，按不可用处理（宁可漏发，不要空放）。
     */
    internal fun findSubmitButton(nodes: List<UiNode>): UiNode? {
        val submits = nodes.filter { it.rid == "submit" }
        if (submits.isNotEmpty()) {
            // 有 submit 就以它为准：可用才返回，不可用返回 null（不退回文字）
            return submits.firstOrNull { it.enabled }
        }
        return findSendButton(nodes)
    }

    /**
     * 「发送」按钮（文字匹配的旧路径，只在没有 `rid=submit` 时用）。
     *
     * 它是底部工具栏里的 `TextView text=="发送"`，在 edit_content 右边、同一行；
     * 有内容时才可点（所以 clickable=false 时也返回，点了看结果）。
     *
     * ★ 不能按屏幕 y 比例过滤：键盘弹起来之后整个工具栏被顶到屏幕中部，
     *   按「y > 85%」找会永远找不到（小红书那边的发送按钮也踩过类似的坑）。
     */
    private fun findSendButton(ns: List<UiNode>): UiNode? {
        val cands = ns.filter { it.text.trim() == "发送" }
        if (cands.isEmpty()) return null
        val ed = findEditContent(ns)
        if (ed != null) {
            return cands.filter { it.x1 >= ed.x1 - 40 && Math.abs(it.cy - ed.cy) < 220 }
                .minByOrNull { Math.abs(it.cy - ed.cy) }
                ?: cands.minByOrNull { Math.abs(it.cy - ed.cy) }
        }
        return cands.firstOrNull { it.clickable } ?: cands.first()
    }

    /** 读回验证用的比较改为 [commentMatches]（V1/V4，2026-11-28 抽成 IvyModels 的顶层 internal 函数） */

    /**
     * 清空输入框并收键盘（发送失败时兜底）。
     *
     * ★ 必须确认「真的清空了」：clearInputText 对青藤的 EditText 偶尔不生效，
     *   所以清完再看一眼 edit_content 的 text，还是非空就退一层 back 把整个输入面板关掉
     *   （关面板 = 青藤自己丢掉草稿）。
     *   两次 back 之间都校验页面：第二次 back 只在「输入面板还在」时才按，绝不连按。
     */
    private fun clearInputSafely() {
        try {
            val ed = findEditContent(own(Ui.snap())) ?: return
            Ui.tap(ed.cx, ed.cy)
            Thread.sleep(400)
            Ui.clearInput()
            Thread.sleep(500)
            val left = findEditContent(own(Ui.snap()))?.text?.trim() ?: ""
            if (left.isNotEmpty()) {
                warn("clearInputSafely: 没清干净，残留「${left.take(20)}」，关掉输入面板")
                backKey()
                if (findEditContent(own(Ui.snap())) != null) backKey()
            } else {
                // 清空了，只收键盘（不退出详情页）
                if (findEditContent(own(Ui.snap())) != null) backKey()
            }
            val after = findEditContent(own(Ui.snap()))?.text?.trim() ?: ""
            if (after.isNotEmpty()) warn("clearInputSafely: 面板还开着，残留「${after.take(20)}」")
        } catch (s: StopSignal) {
            throw s
        } catch (t: Throwable) {
            warn("clearInputSafely: 异常 ${t.message}")
        }
    }

    // ---------- 读回验证（V1–V4，2026-11-28） ----------

    /** 下滚循环的最大次数（V3）：每次 1 屏 + 600ms + 读一次 */
    private const val VERIFY_SCROLL_TRIES = 6

    /** 等「列表变化」：最多 10 次 × 600ms ≈ 6 秒 */
    private const val VERIFY_WAIT_TRIES = 10
    private const val VERIFY_WAIT_GAP_MS = 600L

    /** 一帧里的评论文本（保持顺序，和 [sameCommentSet] / 变化判据同一个口径） */
    private fun commentTexts(d: MomentDetail): List<String> = d.comments.map { it.text.trim() }

    /**
     * 这一帧和「发前那一帧」比，评论列表动过没有（V2 的等待条件）。
     *
     * 两种信号任一条成立就算动过：
     *   · `commentCount`（「评论 N」里的 N）变了 —— 最强信号，
     *     青藤发完评论会把标题从「评论 3」刷成「评论 4」
     *   · 可见评论的文本集合变了 —— 数量没进视口、但新评论已经渲染出来时靠它
     *
     * ★ 「两边都是空」不算动过：空集合既可能是真没评论，也可能是 dump 到半截树，
     *   把它当变化会让等待立刻返回，等于又变成死等（见 [sameCommentSet] 同一段说明）。
     */
    private fun commentListChanged(before: MomentDetail, now: MomentDetail): Boolean {
        if (now.commentCount != before.commentCount) return true
        val a = commentTexts(before).map(::normCommentText).filter { it.isNotEmpty() }.toSet()
        val b = commentTexts(now).map(::normCommentText).filter { it.isNotEmpty() }.toSet()
        if (a.isEmpty() && b.isEmpty()) return false
        return a != b
    }

    /**
     * 点完发送后**等列表变化**，取代原来的死等 2500ms（V2）。
     *
     * 最多 [VERIFY_WAIT_TRIES] 次、每次间隔 [VERIFY_WAIT_GAP_MS]（≈6 秒），
     * 第一次发现变化就返回那一帧；一直没变化就把最后一帧返回（交给调用方继续
     * 走滚动 / 回顶，**不在这里判失败**）。
     *
     * ★ 为什么不能等到「看到我要的那条」才返回：
     *   新评论不落在视口里时，条件永远不成立 —— 那就退化成死等 6 秒，
     *   后面还得靠滚动去找。所以这里只等「列表动过」，找字交给 [verifyComment]。
     */
    private fun waitCommentListChanged(before: MomentDetail): MomentDetail {
        var last = before
        repeat(VERIFY_WAIT_TRIES) { i ->
            throwIfStop()
            Thread.sleep(VERIFY_WAIT_GAP_MS)
            last = readMomentDetail()
            if (commentListChanged(before, last)) {
                log(
                    "verifyComment: 第 ${i + 1} 次读回发现列表变化" +
                        "（发前评论数=${before.commentCount} 发后=${last.commentCount}）"
                )
                return last
            }
        }
        return last
    }

    /**
     * 发完后读回验证（V1–V3）。
     *
     * ── 相对旧实现改了什么 ──
     *   旧：死等 2500ms → 读「视口最下方那条」→ 比 3 轮、每轮划 1 屏 sleep 1300。
     *       真机上评论**发出去了**，但「最下方那条」永远不是它（新评论插在
     *       「评论 N」标题正下方、或被键盘挡着），于是稳定误判 verify_failed。
     *
     *   新：① 等列表变化（最多 6 秒）；
     *       ② 拿到的那一帧**先判一次**：可见区**任一条**匹配就算成功；
     *       ③ 有界下滚最多 6 次，**每滚一步立刻判一次**，命中即返回；
     *          停止条件 = 命中 / 6 次用完 / 连续两次读到同一批评论（到底了）；
     *       ④ 滚完还没命中 → 往回划、逐步判到顶（新评论可能插在「评论 N」标题正下方）；
     *       ⑤ 都没命中才返回 false → 调用方仍然返回 `verify_failed`，**绝不重发**。
     *
     * @param before 发之前那一帧（[sendComment] 在点发送前记下），提供 commentCount 基线
     */
    private fun verifyComment(want: String, before: MomentDetail): Boolean {
        // ① + ② 等变化后的第一帧（不滚）先判
        val first = waitCommentListChanged(before)
        log(
            "发前评论数=${before.commentCount} 发后=${first.commentCount}" +
                "（视口内可见 ${first.comments.size} 条）"
        )
        if (first.hasComment(want)) {
            log("verifyComment: 不滚就读到了，命中")
            return true
        }

        // ③ 有界下滚，每滚一步立刻判
        var prev = commentTexts(first)
        var scrolled = 0
        while (scrolled < VERIFY_SCROLL_TRIES) {
            throwIfStop()
            scrollCommentsDown()
            Thread.sleep(600)
            scrolled++
            val d = readMomentDetail()
            if (d.hasComment(want)) {
                log("verifyComment: 下滚 $scrolled 次后读到，命中")
                return true
            }
            val cur = commentTexts(d)
            if (sameCommentSet(prev, cur)) {
                log("verifyComment: 连续两次读到同一批评论（${cur.size} 条），已经到底，停止下滚")
                break
            }
            prev = cur
        }

        // ④ 回顶部再看一次（新评论最可能插在「评论 N」标题正下方）
        log("verifyComment: 下滚 $scrolled 次仍未命中，往回到顶部再看")
        if (verifyWhileScrollingUp(want)) {
            log("verifyComment: 回顶过程中读到，命中")
            return true
        }
        return false
    }

    /**
     * 往回划到顶部，**每划一步就判一次**（V3 的第 ④ 步）。
     *
     * ★ 为什么不是「反着划一次就读」：
     *   上面最多下滚了 [VERIFY_SCROLL_TRIES] 屏，反着划一次只回一屏 ——
     *   而新评论正好插在「评论 N」标题**正下方**，也就是最开始那一屏。
     *   只划一次的话这一趟回顶根本到不了它，等于白做。
     *   所以这里同样有界（最多 [VERIFY_SCROLL_TRIES] 次）、每步都判，
     *   沿途任一条命中就返回，划到「连续两次同一批评论」（到顶了）就停。
     *
     * 只读不写：**绝不重发**。没命中就返回 false，由调用方判 verify_failed。
     */
    private fun verifyWhileScrollingUp(want: String): Boolean {
        var prev = commentTexts(readMomentDetail())
        var ups = 0
        while (ups < VERIFY_SCROLL_TRIES) {
            throwIfStop()
            scrollCommentsUp()
            Thread.sleep(600)
            ups++
            val d = readMomentDetail()
            if (d.hasComment(want)) return true
            val cur = commentTexts(d)
            if (sameCommentSet(prev, cur)) {
                log("verifyComment: 回顶划 $ups 次后连续两次同一批评论（${cur.size} 条），已到顶")
                break
            }
            prev = cur
        }
        return false
    }

    /** 在 comment_rv 内往下翻一屏（只看不点）；rv 读不到就退回左侧比例滑动 */
    private fun scrollCommentsDown() {
        val ns = own(Ui.snap())
        val rv = ns.firstOrNull { it.rid == "comment_rv" && it.h > 200 }
        val x = Screen.px(0.22)
        if (rv != null) {
            Ui.swipe(x, rv.y2 - 60, x, rv.y1 + 60, 520)
        } else {
            Ui.swipe(x, Screen.py(0.75), x, Screen.py(0.40), 520)
        }
    }

    /**
     * 在 comment_rv 内往上翻一屏（回顶部用；V3）。
     *
     * ★ 为什么反着划一次而不是连划 6 次：刷过的距离最多 6 屏，但新评论更可能就插在
     *   「评论 N」标题正下方 —— 回顶部一屏通常就到。真没到也不影响结论（多读一次而已），
     *   所以这里只划一次，不引入「回顶到底要几次」这种新的不确定循环。
     */
    private fun scrollCommentsUp() {
        val ns = own(Ui.snap())
        val rv = ns.firstOrNull { it.rid == "comment_rv" && it.h > 200 }
        val x = Screen.px(0.22)
        if (rv != null) {
            Ui.swipe(x, rv.y1 + 60, x, rv.y2 - 60, 520)
        } else {
            Ui.swipe(x, Screen.py(0.40), x, Screen.py(0.75), 520)
        }
    }

    /**
     * 发一条评论。
     *
     * 流程（照 XhsBot.send + prepare 的骨架）：
     *   点 edit_hint（「走心，说点好听的…」）→ 轮询等 edit_content 出现
     *   → 清空 + inputText（u2 剪贴板，中文安全）→ 找「发送」
     *   → 记发前基线 → 点发送 → 等列表变化 + 有界滚动读回（见 [verifyComment]）。
     *
     * ★ 2026-11-28（V1–V4）：去掉了「点完死等 2500ms 再读视口最下方那条」。
     *   真机上评论其实发出去了，但那个锚点（`lastCommentText`）和「划两屏」
     *   的翻页策略都找不到它 → 稳定误判 verify_failed，接着 Orchestrator 按
     *   「宁可漏也不要重发」记账，这个人以后都不会再被评。
     *   现在改成「可见区任一条匹配 + 等列表变化 + 有界下滚逐步判 + 回顶再判」。
     *   **闸门没弱化**：都没命中照样返回 `verify_failed`，仍然不重发。
     *
     * 错误码：
     *   no_edit        点了 edit_hint 但 edit_content 没出现（键盘没弹/选择器失效）
     *   input_failed   输入框出来了但文字没进去（剪贴板/粘贴失败）
     *   no_send        输入框有字但找不到「发送」按钮
     *   verify_failed  点了发送，但读回（含回顶）在可见区里没找到这条评论 —— **不重发**
     *                  （返回值语义不变：Orchestrator 的记账逻辑一个字没动）
     */
    fun sendComment(text: String): SendResult {
        if (text.isBlank()) return SendResult(false, "empty_text")
        throwIfStop()

        val hint = findEditHint(own(Ui.snap()))
        if (hint == null) {
            warn("sendComment: 找不到 edit_hint（不在详情页？）")
            return SendResult(false, "no_edit")
        }
        Ui.tap(hint.cx, hint.cy)

        // 点完这一下会弹键盘，edit_content 是这时候才出现的 —— 必须轮询，不能死等
        val ed = poll { ns -> findEditContent(ns) }
        if (ed == null) {
            warn("sendComment: 点了 edit_hint 但 edit_content 没出现")
            return SendResult(false, "no_edit")
        }

        throwIfStop()
        Ui.tap(ed.cx, ed.cy)
        Thread.sleep(600)
        Ui.clearInput()
        Thread.sleep(400)

        if (!Ui.inputText(text)) {
            warn("sendComment: inputText 失败")
            return SendResult(false, "input_failed")
        }
        Thread.sleep(1200)

        val typed = findEditContent(own(Ui.snap()))?.text?.trim() ?: ""
        if (typed.isBlank()) {
            warn("sendComment: 输入框还是空的（文字没进去）")
            return SendResult(false, "input_failed")
        }

        val btn = poll { ns -> findSubmitButton(ns) }
        if (btn == null) {
            warn("sendComment: 输入框有字但找不到可用的「发送」（rid=submit 可能还 disabled）")
            // ★ 文字已经进了输入框，必须清掉 —— 否则留在那儿，用户手一点就发出去了
            //   （小红书那边留草稿踩过一整轮）。清完再把键盘收回去。
            clearInputSafely()
            return SendResult(false, "no_send")
        }

        throwIfStop()
        // ★ V2（2026-11-28）：点发送**之前**记一帧基线（commentCount + 可见评论文本集合），
        //   后面靠「列表有没有变化」判断发没发出去，比死等 2.5 秒可靠得多。
        //   这一帧同时打印到日志里：发前评论数=N 发后=M 是定性「到底发没发」的最强信号。
        val before = readMomentDetail()
        log(
            "发前评论数=${before.commentCount}（视口内可见 ${before.comments.size} 条）" +
                " 准备点发送：«${typed.take(20)}»"
        )
        Ui.tap(btn.cx, btn.cy)

        return if (verifyComment(text.trim(), before)) {
            log("评论已发出并读回验证通过：«${text.trim().take(20)}»")
            SendResult(true)
        } else {
            warn("评论读回验证失败（不重发）：«${text.trim().take(20)}»")
            SendResult(false, "verify_failed")
        }
    }

    // ---------- 返回 ----------

    /**
     * 退回村口列表：backKey 一次，确认 moment_rv 在。
     *
     * ★ 一次 back 不够的唯一情况是「键盘还弹着」（发评论时键盘一直开着，
     *   keyevent 4 第一次是收键盘）。所以只在这种情况下再补一次，
     *   并且每次都重新看页面 —— 绝不无脑连按（连按会把 App 退到后台）。
     */
    fun backToList(): Boolean {
        backKey()
        if (poll(tries = 4) { ns -> if (hasMomentRv(ns)) ns else null } != null) return true

        // 还在详情页 = 刚才那一下只是收了键盘，再退一层。
        // ★ 只在**确认还在详情页**时才补按（有 comment_title / edit_hint / comment_rv 这类
        //   详情页独有的节点），否则「已经在列表但渲染慢」会被误判成详情页，
        //   多按一次就会退出村口 tab（一路退到别的页面，整轮跑废）。
        val ns = own(Ui.snap())
        val stillDetail = !hasMomentRv(ns) && ns.any {
            it.rid == "comment_title" || it.rid == "edit_hint" ||
                it.rid == "edit_content" || it.rid == "comment_rv"
        }
        if (stillDetail) {
            backKey()
            if (poll(tries = 6) { n2 -> if (hasMomentRv(n2)) n2 else null } != null) return true
        }
        warn("backToList: 没能回到村口列表")
        return false
    }
}
