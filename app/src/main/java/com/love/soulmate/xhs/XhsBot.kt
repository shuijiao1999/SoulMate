package com.love.soulmate.xhs

import com.love.soulmate.core.Screen
import com.love.soulmate.core.Shell
import com.love.soulmate.core.StopSignal
import com.love.soulmate.core.Ui
import com.love.soulmate.core.UiNode
import com.love.soulmate.platform.ChatDetail
import com.love.soulmate.platform.ChatPlatform
import com.love.soulmate.platform.ChatRow
import com.love.soulmate.platform.Msg
import com.love.soulmate.platform.Profile
import com.love.soulmate.platform.SendResult

/**
 * 小红书（com.xingin.xhs）界面自动化 —— 只做「回已有会话」这一条链路。
 *
 * ── 实测环境（2026-11-27，Redmi 1220x2712，小红书 9.33.4）──
 * 资源 id 全是 `0_resource_name_obfuscated`，只能按 text / content-desc / 结构定位。
 *
 * ── 消息列表（底部 tab「消息」之后）──
 *   行容器   bounds=(0,y)-(1220,y+216)  clickable=true
 *            content-desc = "昵称，，，最后一句，时间"
 *   昵称     TextView  x1≈228   y≈行顶+45   （系统行无头像，x1≈192）
 *   预览     TextView  x1≈192   y≈行顶+88
 *   时间     TextView  x1≈1064  y≈行顶+22
 *
 * ── 聊天页 ──
 *   标题        TextView  x≈249  y≈143
 *   消息区      RecyclerView (0,238)-(1220,2412)
 *   气泡        TextView  x1≈180（她，左）/ x1 明显大于 427（我，右）
 *   输入框      EditText  text/hint="发消息…"  (180,2562)-(926,2682)
 *   发送按钮    TextView  text="发送"  (1046,2574)-(1160,2670)
 *               ★ 只有「输入框有内容 + 键盘已收起」时才出现
 *
 * ── 六个必须处理的坑（每一个都单独让链路挂过，按发现顺序）──
 *   ① 本 App 的悬浮「■ 停止」按钮（x≈1098..1220）会混进节点树，
 *      按 x1 判左右时被当成「我发的消息」→ 永远不回。→ 按 pkg 过滤
 *   ② 底部快捷短语按钮（hello/谢谢宝/呃/在干嘛/喜欢）也是 TextView。
 *      ★ 气泡和按钮**都**被 clickable 容器包着，所以不能只看 inClickable
 *        （第一版这么写，把唯一的真消息也滤掉了）。
 *        真正的差别是容器宽度：气泡 860~1220，按钮 ~200。→ 容器宽 < 85% 屏宽 = 按钮
 *   ③ 列表底部有「打开通知」横幅，整块可点，点了跳系统通知设置页（整轮跑废）。
 *      只有最右边的小 ImageView 是关闭「×」。→ 只点它，且被它盖住的行不点
 *   ④ 「陌生人消息」是聚合页（里面混了很多人），不能当会话。→ 名字黑名单
 *   ⑤ 屏幕正中的滑动手势会被「RustDesk Input」悬浮层（右侧 x≈1076..1220）吃掉，
 *      列表纹丝不动 → 连环「打不开」。→ 所有滑动走左侧 x≈25% 屏宽
 *   ⑥ 输入框里有草稿时，小红书一打开这条会话就自动弹键盘，
 *      聊天页被压扁、气泡容器变形 → 读不到消息。→ 读之前先把键盘收掉
 */
object XhsBot : ChatPlatform {

    const val PKG = "com.xingin.xhs"
    const val MAIN_ACT = "$PKG/.index.v2.IndexActivityV2"

    /** 停止标志，由 Orchestrator 注入 */
    @Volatile
    var stopCheck: (() -> Boolean)? = null

    fun throwIfStop() {
        if (stopCheck?.invoke() == true) {
            throw StopSignal()
        }
    }

    /** 只保留小红书自己的节点（坑 ①） */
    private fun own(ns: List<UiNode>): List<UiNode> =
        ns.filter { it.pkg.isEmpty() || it.pkg == PKG }

    /** 系统行 / 聚合行，不当作真人会话（坑 ④） */
    private val SKIP_NAMES = listOf(
        "活动消息", "系统消息", "陌生人消息", "赞和收藏", "新增关注", "评论和@",
        "通知", "官方", "小红书", "薯管家", "薯队长", "未登录",
    )

    /** 列表底部悬浮横幅（不是会话预览） */
    private val BANNER_TEXT = listOf("打开通知", "不再错过互动消息", "开启")

    /**
     * 「关系」标签白名单（2026-11-27 新增，任务 B）。
     *
     * 会话列表行 / 聊天页顶部可能出现的关系标签，是唯一零成本的「关系素材」：
     * 回复时知道是「互相关注」还是「关注你」，话术尺度完全不同。
     *
     * ★ 只认**精确相等**（trim 后 ==），不用 contains：
     *   列表预览里本来就会出现「关注了你的笔记」这类文字，
     *   用 contains 会把预览当成标签，等于凭空造素材。
     *
     * ★ 读不到就是空的 —— 小红书列表行里可能根本没有这个 TextView，
     *   绝不为了凑数据放宽条件。
     */
    private val REL_TAGS = listOf(
        "互相关注", "已关注", "关注你", "粉丝", "新粉丝", "互粉", "好友",
    )

    /**
     * 主页上的 IP 属地（2026-11-27，任务 B）。
     *
     * 实测写法（未验证，先按最宽松的三种收）：「IP属地上海」「IP属地：上海」「上海 · IP属地」。
     * 只认「IP属地」这个前缀关键词 + 后面 2-8 个汉字。
     *
     * ★ 刻意**不**用「整段是 2-6 个汉字就当城市」那条路：
     *   那需要一张城市/省名表，而任务书明确禁止硬编码城市表
     *   （认错了会把「上海」写成「刚才」这种，比没有更糟）。
     *   认不出就留空，Replier 那边会显示「未知」，不影响对话。
     */
    private val IP_RE = Regex("IP\\s*属地[:：\\s]*([\\u4e00-\\u9fa5]{2,8})")

    /**
     * 主页上不属于「简介」的计数词（2026-11-27，任务 B）。
     *
     * 主页顶部是「关注 123  粉丝 45  获赞 678」这种计数行，
     * 长度也落在 8-120 里，不排除掉就会被当成简介塞给模型当素材。
     */
    private val PROFILE_COUNT_WORDS = listOf("关注", "粉丝", "获赞", "收藏")

    /**
     * 消息区里的「时间分隔线」。
     *
     * 实测形态（2026-11-27）：
     *   星期一 下午11:20      ← 日期 + 时刻，中间有空格
     *   11-20 上午10:25       ← 月-日 + 时刻
     *   昨天 下午3:07
     *   04月14号 / 2025年11月24号
     *   下午2:27 / 12:30
     * 原来的正则只认「开头是日期」或「开头是时刻」，碰到「星期一 下午11:20」
     * 这种两段式的就漏了 —— 于是它被当成一条消息，还判成了「我发的」。
     */
    private val TIME_RE = Regex(
        "^(今天是|昨天|前天|星期[一二三四五六日天]|周[一二三四五六日天])|" +
            "^\\d{1,2}月\\d{1,2}[日号]|^\\d{4}年|" +
            "^\\d{2}-\\d{2}(\\s|$)|" +
            "^(上午|下午|晚上|凌晨|中午)|" +
            "^\\d{1,2}:\\d{2}"
    )

    /** 聊天区里明确不是消息的文字（兜底，主要靠 inClickable 结构判断） */
    private val NOISE = setOf(
        "回复", "删除", "发送", "切换输入法", "剪贴板和常用语",
        "发消息…", "发消息", "账号被封禁",
    )

    // ---------- ChatPlatform 接口 ----------
    //
    // 全部是薄包装：真正干活的还是下面那些原有函数（Orchestrator 的其它调用
    // 和排查脚本都还在直接调它们，所以一个都不改名、不删）。

    override val pkg: String get() = PKG

    override fun ensureChatList(): String? = ensureMessageList()

    override fun collectChats(): List<ChatRow> = collectAllChats()

    override fun openChat(name: String): Boolean = openByName(name)

    // ---------- 导航 ----------

    /** 登录墙 / 掉线弹窗的特征文字，空串表示正常 */
    fun loginWallReason(ns: List<UiNode>): String {
        val all = ns.joinToString(" ") { "${it.text} ${it.desc}" }
        return when {
            all.contains("账号下线通知") -> "账号下线通知（已在其他设备登录）"
            all.contains("登录后查看消息") -> "登录后查看消息（未登录）"
            else -> ""
        }
    }

    /**
     * 关掉「允许通知」横幅。
     *
     * 实测结构（2026-11-27）——它浮在列表最底部，盖住最后一行会话：
     *   [ 48,2397][1172,2529]  整块可点   ← 点了直接跳系统通知设置页（整轮跑废）
     *   [156,2397][ 947,2529]  文字「打开通知，不再错过互动消息」
     *   [947,2403][1172,2523]  LinearLayout（「开启」按钮 + 关闭）
     *   [947,2439][1031,2487]  TextView「开启」          ← 点了也跳设置
     *   [1052,2403][1172,2523] ImageView                ← ★ 这才是关闭「×」
     *
     * 所以**绝不能点横幅本体**，只点最右边那个小 ImageView。
     * 原来的写法按「横幅右边缘往里 3%」估算，恰好落进关闭按钮，属于蒙对；
     * 一旦横幅宽度变了就会点到「开启」。现在直接按结构找那个 ImageView。
     *
     * @return 是否点到了关闭按钮
     */
    private fun dismissBanner(ns: List<UiNode>): Boolean {
        // 有横幅文字才算有横幅
        val hasBanner = ns.any {
            BANNER_TEXT.any { b -> "${it.text} ${it.desc}".contains(b) } &&
                it.y1 > Screen.py(0.80)
        }
        if (!hasBanner) return false

        // 关闭「×」：在横幅那一条水平带里、靠右、可点、不带文字的小图标
        val band = Screen.py(0.86)..Screen.py(0.96)
        val closeBtn = ns.filter {
            it.clickable && it.cls == "ImageView" &&
                it.y1 in band && it.x1 > Screen.px(0.80) &&
                it.w < Screen.px(0.20)
        }.maxByOrNull { it.x1 }

        if (closeBtn != null) {
            Ui.tap(closeBtn.cx, closeBtn.cy)
            Thread.sleep(1200)
            return true
        }

        // 找不到关闭按钮就不动它：宁可这轮少处理一个人，
        // 也不能冒险跳进系统设置（那会把整轮搞废）
        android.util.Log.w("SoulMate", "XhsBot: 有通知横幅但没找到关闭按钮，跳过不点")
        return false
    }

    /**
     * 确保小红书在前台、并停在消息列表。
     * @return null = 成功；否则是失败原因（需要人介入）
     */
    fun ensureMessageList(): String? {
        if (!Ui.isForeground(PKG)) {
            Shell.run("am start --user 0 -n $MAIN_ACT")
            var waited = 0
            while (waited < 25 && !Ui.isForeground(PKG)) {
                Thread.sleep(1000); waited++
            }
            if (!Ui.isForeground(PKG)) return "拉不起小红书"
            Thread.sleep(2500)
        }
        Ui.waitFocusReady(6000)

        for (i in 0 until 8) {
            throwIfStop()
            val ns = own(Ui.snap())
            if (ns.isEmpty()) { Thread.sleep(1500); continue }

            val wall = loginWallReason(ns)
            if (wall.isNotEmpty()) return wall

            // 已经在消息列表
            if (readRows(ns).isNotEmpty()) {
                dismissBanner(ns)      // 有横幅就顺手关掉，避免它吃掉点击
                return null
            }

            // 先关横幅
            if (dismissBanner(ns)) continue

            // 点底部「消息」tab
            val tab = ns.firstOrNull {
                it.y1 >= Screen.py(0.90) &&
                    (it.desc.contains("消息") || it.text.trim() == "消息")
            }
            if (tab != null) {
                Ui.tap(tab.cx, tab.cy)
                Thread.sleep(3000)
                continue
            }
            Ui.back()
            Thread.sleep(1800)
        }

        val ns = own(Ui.snap())
        val wall = loginWallReason(ns)
        if (wall.isNotEmpty()) return wall
        return if (readRows(ns).isNotEmpty()) null else "读不到小红书消息列表"
    }

    // ---------- 列表 ----------

    /**
     * 是不是群聊 / 非 1v1 会话。
     *   ① 名字里带「群」：「上海二手闲置5群」「XX 脱单群」
     *   ② 预览带条数前缀：「[35条] 某人: 内容」
     *   ③ 预览里有加入/退出群聊提示
     */
    private fun isGroupRow(name: String, preview: String): Boolean {
        if (name.contains("群")) return true
        if (Regex("^\\[\\d+条]").containsMatchIn(preview)) return true
        if (preview.contains("加入了群聊") || preview.contains("退出了群聊")) return true
        return false
    }

    /** 从当前屏幕读会话行（按行内子节点结构解析） */
    private fun readRows(ns: List<UiNode>): List<ChatRow> {
        val w = Screen.width()
        val out = ArrayList<ChatRow>()

        val roots = ns.filter {
            it.clickable && it.x1 <= 4 && it.x2 >= w - 4 &&
                it.h in 120..280 && it.y1 in 200..Screen.py(0.95).toInt()
        }.sortedBy { it.y1 }

        for (r in roots) {
            throwIfStop()
            val top = r.y1
            val bottom = r.y2
            // 排除横幅本身
            if (BANNER_TEXT.any { "${r.text} ${r.desc}".contains(it) }) continue

            val inside = ns.filter { it.y1 in top..bottom }

            val name = inside.filter {
                it.cls == "TextView" && it.text.isNotBlank() &&
                    it.x1 in Screen.px(0.14)..Screen.px(0.45) &&
                    it.y1 <= top + 80
            }.minByOrNull { it.y1 }?.text?.trim() ?: continue

            if (SKIP_NAMES.any { name.contains(it) } || name == "我") continue

            val preview = inside.filter {
                it.cls == "TextView" && it.text.isNotBlank() &&
                    it.y1 > top + 55 && it.x1 < Screen.px(0.90) &&
                    !it.text.trim().all { c -> c.isDigit() } &&
                    BANNER_TEXT.none { b -> it.text.contains(b) }
            }.minByOrNull { it.y1 }?.text?.trim() ?: ""

            if (isGroupRow(name, preview)) continue

            val time = inside.filter {
                it.text.isNotBlank() && it.x1 > Screen.px(0.75) && it.y1 <= top + 80
            }.minByOrNull { it.y1 }?.text?.trim() ?: ""

            // 关系标签（2026-11-27，任务 B）。
            // 只认白名单里的精确文字，并且**排除昵称本身**：
            // 有人昵称就叫「粉丝」，不排除的话会把昵称当关系标签。
            val tag = inside.filter {
                it.cls == "TextView" && it.text.isNotBlank() &&
                    it.text.trim() in REL_TAGS && it.text.trim() != name
            }.minByOrNull { it.y1 }?.text?.trim() ?: ""

            out.add(ChatRow(name, preview, time, tag = tag))
        }
        return out
    }

    /**
     * 滑动列表。
     *
     * ★ 必须在屏幕**左侧**滑（2026-11-27 实测踩坑，影响整个驱动）：
     *   这台设备上有个远程控制工具的悬浮层「RustDesk Input」，
     *   位置在右侧 x≈1076..1220、y≈1283..1427。
     *   原来所有滑动都走屏幕正中（x=610），手指从下往上划，路径正好穿过它，
     *   手势被它吃掉 → 列表纹丝不动 → 表现为「回不到顶部」「连环打不开」。
     *   换到 x≈0.25 屏宽后立刻正常。
     *
     * @param down true = 内容往下走（回顶部）；false = 内容往上走（往下翻）
     */
    private fun scrollList(down: Boolean, ms: Int = 420) {
        val x = Screen.px(0.25)
        val top = Screen.py(0.28)
        val bottom = Screen.py(0.80)
        if (down) {
            Ui.swipe(x, top, x, bottom, ms)      // 手指往下 → 看到更早/更上面的
        } else {
            Ui.swipe(x, bottom, x, top, ms)      // 手指往上 → 看到更下面的
        }
        Thread.sleep(150)
    }

    /** 扫完整消息列表（先回顶部，往下翻，再回顶部用最新数据覆盖） */
    fun collectAllChats(maxScreens: Int = 8): List<ChatRow> {
        if (ensureMessageList() != null) return emptyList()

        fun backToTop() {
            // 多滑几次确保到头；到底之后多滑是空操作，没有副作用
            repeat(10) { scrollList(down = true, ms = 160) }
            Thread.sleep(600)
        }

        backToTop()
        val seen = LinkedHashMap<String, ChatRow>()
        var zeroStreak = 0

        for (i in 0 until maxScreens) {
            throwIfStop()
            val rows = readRows(own(Ui.snap()))
            var added = 0
            for (r in rows) {
                if (!seen.containsKey(r.name)) { seen[r.name] = r; added++ }
            }
            if (added == 0) {
                zeroStreak++
                if (zeroStreak >= 2) break
            } else {
                zeroStreak = 0
            }
            scrollList(down = false)
            Thread.sleep(1000)
        }

        backToTop()
        for (r in readRows(own(Ui.snap()))) seen[r.name] = r
        return seen.values.toList()
    }

    /**
     * 聊天页标题节点。
     *
     * 原来这套条件内联在 [chatTitle] 里，任务 B 又要在三个地方用同一套判定
     * （chatTitle / chatHeaderTags / readPeerProfile 点标题进主页），
     * 抽出来之后三处判定一定一致，也避免同一个屏幕 dump 两遍。
     */
    private fun titleNode(ns: List<UiNode>): UiNode? = ns.firstOrNull {
        it.cls == "TextView" && it.text.isNotBlank() &&
            it.y1 in 110..Screen.py(0.09).toInt() &&
            it.x1 > Screen.px(0.15) && it.x1 < Screen.px(0.60) &&
            !TIME_RE.matches(it.text.trim()) && it.text.trim() !in NOISE
    }

    /** 聊天页顶部标题（读不到说明不在聊天页） */
    fun chatTitle(): String = titleNode(own(Ui.snap()))?.text?.trim() ?: ""

    /**
     * 聊天页顶部的资料：标题右边的标签（互相关注/已关注等）。读不到返回空列表。
     *
     * ── 为什么只读不点（任务 B）──
     *   这个信息是**零成本素材**：知道是「互相关注」还是「关注你」，
     *   回复的尺度完全不同。但它只是锦上添花，绝不能为了读它去点任何东西
     *   （点了就可能跳页，把当前会话搞丢）。
     *
     * ── 条件（和 [chatTitle] 同一水平带，标题右侧，排除标题自己）──
     *   · TextView、文字非空
     *   · y1 in 110..py(0.09)
     *   · x1 > px(0.45)                ← 标题自己的 x1 落在 0.15..0.60，所以必须排除标题本体
     *   · text 精确命中 [REL_TAGS] 白名单
     *
     * 小红书聊天页顶部很可能根本没有这个标签 —— 那就返回空列表。
     * **不放宽条件去凑**：宁可没有素材，也不要凭空造一条「关系」给模型。
     */
    fun chatHeaderTags(): List<String> {
        val ns = own(Ui.snap())
        // 不在聊天页就什么都不返回：此时这个「标签白名单」可能命中的是别的页面
        // （比如主页上的「关注」按钮区），当成关系素材会误导模型。
        val title = titleNode(ns)?.text?.trim() ?: return emptyList()
        return ns.filter {
            it.cls == "TextView" && it.text.isNotBlank() &&
                it.y1 in 110..Screen.py(0.09).toInt() &&
                it.x1 > Screen.px(0.45) &&
                it.text.trim() != title &&
                it.text.trim() in REL_TAGS
        }.map { it.text.trim() }.distinct()
    }

    /**
     * 进她的主页，读简介 / IP 属地 / 话题标签，再退回聊天页。
     *
     * ── 为什么是「可选、默认关」（任务 B）──
     *   每次要点两下、多等 3-5 秒，而且小红书的主页结构**没摸过**。
     *   所以这里的设计原则是「失败零影响」：
     *     · 读不到 → 空 Profile（回复逻辑照旧，只是没素材）
     *     · 进不去 → 空 Profile，**不按 back**（此时 back 会把会话退掉）
     *     · 退不回 → 返回已读到的部分 + Log.w，由调用方兜底
     *
     * ── 读法：全部按 text 匹配，不碰 resource-id（★ 小红书资源 id 全是混淆的）──
     *   IP 属地  正则 [IP_RE]，如「IP属地上海」「IP属地：上海」
     *   简介      长度 8-120、不含计数词（关注/粉丝/获赞/收藏）、
     *             不在顶部标题带（y1 > py(0.12)）的**最靠上**一块文字，取前 60 字
     *   标签      以 # 开头、长度 2-20，最多 5 个
     *
     * ★ 刻意不做的事：
     *   · 不猜城市（不硬编码城市表，认不出就不填 ip）
     *   · 不点主页上的任何按钮（关注/私信），只读
     */
    fun readPeerProfile(): Profile {
        try {
            val name = chatTitle()
            if (name.isBlank()) {
                android.util.Log.w("SoulMate", "XhsBot.readPeerProfile: 不在聊天页（标题为空），不读")
                return Profile()
            }
            val title = titleNode(own(Ui.snap()))
            if (title == null) {
                android.util.Log.w("SoulMate", "XhsBot.readPeerProfile: 找不到标题节点（«$name»），不读")
                return Profile()
            }

            // ① 点标题进主页
            Ui.tap(title.cx, title.cy)
            Thread.sleep(2000)
            throwIfStop()

            val page = own(Ui.snap())

            // ★ 安全闸：确认**真的离开了聊天页**。
            //   如果还停在聊天页（标题还是她 + 底部还有输入框），说明这一下没点进去，
            //   那就直接返回空 Profile —— 此时绝不能按 back 退，一按会话就没了。
            //   判「输入框在底部」而不是「页面里有 EditText」：
            //   主页上也可能有搜索框之类的 EditText，但**不会有底部输入框**，
            //   用后者才不会把「确实进了主页」误判成「还在聊天页」。
            val stillChat = titleNode(page)?.text?.trim() == name &&
                page.any { it.cls == "EditText" && it.y1 >= Screen.py(0.88) }
            if (stillChat) {
                android.util.Log.w(
                    "SoulMate",
                    "XhsBot.readPeerProfile: 点标题没进主页（«$name» 还在聊天页），返回空资料"
                )
                return Profile()
            }

            // ② 读资料
            val raw = ArrayList<String>()
            var ip = ""

            for (n in page) {
                if (n.cls != "TextView") continue
                val t = n.text.trim()
                if (t.isBlank()) continue
                if (ip.isBlank() && t.replace(" ", "").contains("IP属地")) {
                    IP_RE.find(t)?.groupValues?.getOrNull(1)?.let { ip = it }
                }
            }

            // 简介：最靠上的一块「像正文」的文字
            val intro = page.filter {
                it.cls == "TextView" && it.text.isNotBlank() &&
                    it.y1 > Screen.py(0.12) &&
                    it.text.trim().length in 8..120 &&
                    PROFILE_COUNT_WORDS.none { w -> it.text.contains(w) }
            }.minByOrNull { it.y1 }?.text?.trim()

            if (intro != null) raw.add("简介:" + intro.take(60))
            // 标签 / 话题
            page.filter {
                it.cls == "TextView" &&
                    it.text.trim().startsWith("#") &&
                    it.text.trim().length in 2..20
            }.map { it.text.trim().removePrefix("#") }
                .distinct().take(5).forEach { raw.add("标签:" + it) }

            // ③ 退回聊天页
            //
            // ★ 判定条件用「标题 == 她的名字」而不是任务书写的「标题非空」（偏离，说明见下）：
            //   主页顶部也有一行昵称，正好落在 chatTitle() 的判定带里（y≈110..py(0.09)）
            //   → 只看「非空」时，主页上的昵称会被当成「已经回到聊天页」，
            //     于是少按一次 back、停在主页上，后面 readChat() 读到的是主页内容。
            //   比名字是更强的信号，也仍然能在「退不回来」时正确报 Log.w。
            Ui.back()
            Thread.sleep(1500)
            if (chatTitle() != name) {
                Ui.back()
                Thread.sleep(1500)
                if (chatTitle() != name) {
                    android.util.Log.w("SoulMate", "XhsBot.readPeerProfile: 退不回聊天页（«$name»）")
                }
            }

            if (raw.isEmpty() && ip.isBlank()) {
                android.util.Log.i("SoulMate", "XhsBot.readPeerProfile: «$name» 主页没读到可用资料")
            }
            // ★ 保证「简介:」/「标签:」一定在 raw 里 —— Replier 靠这两个前缀
            //   判断「这是小红书来的资料」，进而加上小红书语境那条规则。
            //   主页结构没摸过，两个都没读到也不奇怪；但这时如果不放占位，
            //   开关开了、也进了主页，模型却仍然按 Soul 的语境生成（会提引力签/星球）。
            //   用空值占位，代价只是一行 prompt 文字。
            if (raw.none { it.startsWith("简介:") || it.startsWith("标签:") }) {
                raw.add("简介:")
            }
            return Profile(ip = ip, raw = raw)
        } catch (stop: StopSignal) {
            // ★ 用户按了停止 —— 必须原样抛出，不能被下面的 Exception 兜住。
            //   （StopSignal 本身就是 RuntimeException，不加这一层会被静默吞掉，
            //     表现是「按了停止还在继续进主页」。）
            throw stop
        } catch (e: Exception) {
            android.util.Log.w("SoulMate", "XhsBot.readPeerProfile: 读资料异常 ${e.message}")
            return Profile()
        }
    }

    /**
     * 打开指定昵称的会话；用聊天页标题确认真的进去了。
     *
     * ★ 踩坑（2026-11-27）：这个函数失败后**列表停在被翻过的位置**。
     *   上一个版本每找一个人就从「当前位置」往下翻，找不到就停在那里，
     *   于是下一个人也从那个位置开始找 → 连环「打不开」
     *   （实测一次连续 8 个人打不开，全是这个原因）。
     *   现在每次进来**先回顶部**，再从上往下找，每次调用都是确定性的。
     *
     * 最多翻 [maxScroll] 屏；超过了就认为列表里没有这个人。
     */
    fun openByName(name: String, maxScroll: Int = 16): Boolean {
        // 每次都先回顶部：让「找第 N 个人」的起点是确定的
        repeat(5) { scrollList(down = true, ms = 160) }
        Thread.sleep(500)

        var firstScreenRows: List<String> = emptyList()
        for (i in 0 until maxScroll) {
            throwIfStop()
            val ns = own(Ui.snap())
            if (dismissBanner(ns)) continue

            val candidates = ns.filter {
                it.clickable && it.x1 <= 4 && it.y1 in 200..Screen.py(0.95).toInt()
            }
            if (i == 0) {
                firstScreenRows = candidates.map { it.desc.take(24) }
            }

            // ★ 横幅盖住的那一行不能点（点了 = 跳进系统通知设置）。
            //   没关掉横幅时，把被它盖住的行排除掉，翻到下一屏再找。
            val bannerTop = ns.firstOrNull {
                BANNER_TEXT.any { b -> "${it.text} ${it.desc}".contains(b) } && it.y1 > Screen.py(0.80)
            }?.y1 ?: Int.MAX_VALUE

            val row = candidates.filter {
                it.y2 < bannerTop && (rowMatches(it, name) || hasNameChild(ns, it, name))
            }.minByOrNull { it.y1 }

            if (row != null) {
                Ui.tap(row.cx, row.cy)
                Thread.sleep(2600)
                if (chatTitle() == name) return true
                Thread.sleep(1500)
                if (chatTitle() == name) return true
                // 点进去了但标题对不上（可能点到聚合行）→ 退出来继续找
                Ui.back()
                Thread.sleep(1500)
            }
            scrollListPartial()
            Thread.sleep(800)
        }
        android.util.Log.w(
            "SoulMate",
            "XhsBot.openByName: 列表里翻 $maxScroll 屏没找到「$name」（第一屏 ${firstScreenRows.size} 行）"
        )
        return false
    }

    /**
     * 往下翻，但只翻约 60% 屏。
     *
     * 为什么不整屏翻：底部有通知横幅时会盖住最后一行，那一行不能点。
     * 整屏翻会让它直接滑出屏幕，这个人就永远找不到；
     * 只翻 60% 的话，它下一屏会往上挪、离开横幅区域，就能点到了。
     */
    private fun scrollListPartial() {
        val x = Screen.px(0.25)
        val from = Screen.py(0.78)
        val to = Screen.py(0.78) - (Screen.py(0.78) - Screen.py(0.28)) * 0.6f
        Ui.swipe(x, from, x, to.toInt(), 420)
        Thread.sleep(150)
    }

    /** 整行 desc / text 以昵称开头才算这个人（聚合行里也会出现人名） */
    private fun rowMatches(n: UiNode, name: String): Boolean {
        val d = n.desc.trim()
        val t = n.text.trim()
        if (d.startsWith(name + "，") || d == name) return true
        return t == name
    }

    private fun hasNameChild(ns: List<UiNode>, row: UiNode, name: String): Boolean =
        ns.any {
            it.cls == "TextView" && it.text.trim() == name &&
                it.y1 in row.y1..row.y2 &&
                it.x1 in Screen.px(0.14)..Screen.px(0.45)
        }

    // ---------- 读对话 ----------

    /**
     * 进对话页后等布局稳定（消息列表自动滚到底，动画中间态坐标不准）。
     *
     * 原签名是 `settleChatPage(quietMs: Long = 1800)`；实现 ChatPlatform 之后
     * 按接口的无参签名改了，原来那个默认值 1800 直接内联进来，行为不变。
     */
    override fun settleChatPage() {
        Thread.sleep(1800)
        var stable = 0
        var lastCount = -1
        val deadline = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < deadline && stable < 2) {
            val n = own(Ui.snap()).size
            if (n == lastCount && n > 0) stable++ else { stable = 0; lastCount = n }
            Thread.sleep(300)
        }
    }

    /**
     * 读当前会话。
     *
     * 消息的判定（缺一不可）：
     *   · 是 TextView 且有文字
     *   · 落在消息区（标题以下、输入框以上）
     *   · **不在可点击容器里**（inClickable）
     *   · 不是时间分隔符 / 系统提示 / [表情][图片]
     *
     * ★ 这里有一处和直觉相反，踩过（2026-11-27 对照实验）：
     *   小红书的**真消息气泡本身就是 clickable=true**（点一下会弹出回复/复制菜单），
     *   而底部快捷短语按钮的文字是「自己不可点、外面套一层可点容器」= inClickable。
     *   所以正确的区分是 **只滤 inClickable，绝不能滤 clickable**。
     *   我第一版多写了一句 `if (n.clickable) continue`，把唯一的真消息也滤掉了，
     *   表现就是每个会话都「读不到消息」。
     *
     * 左右由 x1 决定（复用 Screen.sideOf：阈值 0.35*屏宽，她 180 vs 我 >427）。
     * 「发送」按钮文字是 clickable 且在输入框那一行，用 NOISE 文字表 + 位置一起排掉。
     */
    override fun readChat(): ChatDetail {
        // ★ 先把键盘收掉再读：键盘弹着时整个聊天页被顶上去，
        //   气泡外面会多一层可点击容器，真消息会被当成按钮文字滤掉。
        ensureKeyboardDown()
        val ns = own(Ui.snap())
        val topLimit = Screen.py(0.09).toInt()
        val inputTop = ns.firstOrNull { it.cls == "EditText" }?.y1 ?: Screen.py(0.88).toInt()
        val bottomLimit = inputTop - 1

        val who = ns.firstOrNull {
            it.cls == "TextView" && it.text.isNotBlank() &&
                it.y1 in 110..topLimit &&
                it.x1 > Screen.px(0.15) && it.x1 < Screen.px(0.60) &&
                !TIME_RE.matches(it.text.trim()) && it.text.trim() !in NOISE
        }?.text?.trim() ?: ""

        val msgs = ArrayList<Msg>()
        // ★ 怎么区分「真消息气泡」和「底部快捷短语按钮」（2026-11-27 用日志量出来的）：
        //
        //   真消息 «老师，99年的…»  外层可点容器 = 1220 / 860 宽  ← 整行宽
        //   快捷短语 «hello»       外层可点容器 =  201 宽        ← 按钮大小
        //   时间戳 «星期一 下午…»   外层可点容器 = 1220 宽        ← 也是整行宽（靠 TIME_RE 排掉）
        //
        // 两者**都**在可点击容器里，所以「在不在容器里」区分不了它们
        // （第一版就是用 inClickable 一刀切，把真消息也滤掉了）。
        // 稳定的差别是容器的**宽度**：消息行撑满整行，按钮只有两百来像素。
        // 用「容器宽 ≥ 85% 屏宽」判断，换机型也成立。
        val wide = Screen.px(0.85)
        var dropped = 0
        for (n in ns) {
            if (n.cls != "TextView") continue
            if (n.y1 < topLimit || n.y1 > bottomLimit) continue
            val t = n.text.trim()
            if (t.isBlank()) continue

            // 恰好包住它的最小可点击容器
            val box = ns.filter {
                it.clickable && it.x1 <= n.x1 && it.y1 <= n.y1 && it.x2 >= n.x2 && it.y2 >= n.y2
            }.minByOrNull { it.w.toLong() * it.h }
            val boxW = box?.w ?: 0

            val isButton = n.inClickable && boxW < wide
            if (isButton || TIME_RE.matches(t) || t in NOISE ||
                (t.startsWith("[") && t.endsWith("]"))
            ) {
                dropped++
                continue
            }
            msgs.add(Msg(Screen.sideOf(n.x1), t, n.y1))
        }
        if (msgs.isEmpty()) {
            // 读不到消息时把候选打出来，方便排查是选择器失效还是会话真的空
            val cands = ns.filter {
                it.cls == "TextView" && it.text.isNotBlank() &&
                    it.y1 in topLimit..bottomLimit
            }.joinToString(" ") { "«${it.text.take(12)}»" }
            android.util.Log.i(
                "SoulMate", "XhsBot.readChat: «$who» 读到 0 条（滤掉 $dropped 个）候选：$cands"
            )
        }
        msgs.sortBy { it.y }
        return ChatDetail(who, msgs)
    }

    /** 回消息列表；返回是否成功 */
    override fun backToChatList(): Boolean {
        repeat(3) {
            Ui.back()
            Thread.sleep(1500)
            if (ensureMessageList() == null) return true
        }
        return false
    }

    // ---------- 发送 ----------

    private fun findInput(): UiNode? =
        own(Ui.snap()).firstOrNull { it.cls == "EditText" && it.y1 >= Screen.py(0.88) }

    private fun findSendButton(): UiNode? =
        own(Ui.snap()).firstOrNull { it.text.trim() == "发送" && it.clickable }

    /**
     * 把文字填进输入框并让「发送」出现（不点发送）。
     * @return 发送按钮节点；失败返回 null
     */
    private fun prepare(text: String): UiNode? {
        val ed = findInput() ?: return null
        Ui.tap(ed.cx, ed.cy)
        Thread.sleep(900)
        Ui.clearInput()
        Thread.sleep(400)
        if (!Ui.inputText(text)) return null
        Thread.sleep(1300)

        // 收键盘：「发送」按钮被输入法挡住时节点根本不存在。
        // 最多按 3 次 back，每次按完都确认键盘真的下去了才停 ——
        // 键盘已经收起时再按 back 会退出聊天页，所以必须边按边看。
        var btn = findSendButton()
        var tries = 0
        while (btn == null && keyboardUp() && tries < 3) {
            Ui.back()
            Thread.sleep(1000)
            btn = findSendButton()
            tries++
        }
        return btn
    }

    /**
     * 清空输入框并收键盘（发送失败收尾用）。
     *
     * ★ 必须确认「真的清空了」（2026-11-27 踩坑，一条完整的因果链）：
     *   生成的回复被填进输入框 → 这里没清干净 →
     *   小红书把它存成 [草稿] → 下次一打开这条会话就**自动聚焦输入框、弹出键盘**
     *   → 聊天页被压扁、气泡多出一层可点容器 → 真消息全被 inClickable 滤掉 →
     *   表现为「连环读不到消息」。
     *   更糟的是草稿里躺着一句 AI 生成的话，用户手动点发送就发出去了。
     *
     * 所以这里用「输入框文字 == 提示语」来确认，而不是按几下就当清掉了。
     */
    private fun clearAndTuck(): Boolean {
        val titleBefore = chatTitle()
        repeat(4) {
            val ed = findInput() ?: return true
            val typed = ed.text.trim()
            val isEmpty = typed.isBlank() || typed.contains("发消息")

            if (!isEmpty) {
                Ui.tap(ed.cx, ed.cy)
                Thread.sleep(600)
                Ui.clearInput()
                Thread.sleep(600)
                val still = findInput()?.text?.trim() ?: ""
                val nowEmpty = still.isBlank() || still.contains("发消息")
                if (!nowEmpty) {
                    // 有草稿时 clearInputText 有时不生效：先把草稿选中再删
                    Shell.run("input keyevent KEYCODE_MOVE_END")
                    Thread.sleep(150)
                    // Ctrl+A 再 Delete（系统级全选，不依赖输入法）
                    Shell.run("input keyevent --longpress KEYCODE_A 2>/dev/null; input keyevent 67")
                    Thread.sleep(500)
                }
            }
            if (keyboardUp()) {
                Ui.back()
                Thread.sleep(900)
                // 和 ensureKeyboardDown 一样：back 把页面退掉了就停手
                val t = chatTitle()
                if (t.isBlank() || (titleBefore.isNotBlank() && t != titleBefore)) {
                    android.util.Log.w("SoulMate", "XhsBot: 清输入框时退出了聊天页（title=«$titleBefore»）")
                    return false
                }
            }
        }
        val left = findInput()?.text?.trim() ?: ""
        val clean = left.isBlank() || left.contains("发消息")
        if (!clean) {
            android.util.Log.w("SoulMate", "XhsBot: 输入框没清干净，残留「${left.take(30)}」")
        }
        return clean
    }

    /** 键盘当前是否弹着（输入框被顶离屏幕底部就是弹着） */
    fun keyboardUp(): Boolean {
        val ed = findInput() ?: return false
        return ed.y1 < Screen.py(0.75)
    }

    /**
     * 确保键盘是收起的。进聊天页后先调一次 —— 焦点残留会让键盘自动弹出来，
     * 把消息区压扁，读消息就不准了（见 [clearAndTuck] 的说明）。
     *
     * ★ 注意：带草稿的会话小红书会**一打开就自动聚焦弹键盘**，
     *   而且 back 第一次可能只是收输入法工具条，所以多试几次，
     *   每次都重新看输入框位置，不靠次数猜。
     */
    fun ensureKeyboardDown() {
        val titleBefore = chatTitle()
        repeat(4) {
            if (!keyboardUp()) return
            Ui.back()
            Thread.sleep(900)
            // ★ 保险：万一 back 把聊天页也退掉了，立刻认出来，
            //   别在这里继续按（再按就一路退到首页了）。由调用方决定怎么恢复。
            if (chatTitle().isBlank() || (titleBefore.isNotBlank() && chatTitle() != titleBefore)) {
                android.util.Log.w("SoulMate", "XhsBot: 收键盘时退出了聊天页（title=«$titleBefore»）")
                return
            }
        }
        if (keyboardUp()) {
            android.util.Log.w("SoulMate", "XhsBot: 键盘收不下去（输入框 y=${findInput()?.y1}）")
        }
    }

    /**
     * 发一条消息。
     *
     * 验证方式：发完后读一次聊天，最后一条「我」的气泡要等于刚发的内容。
     * 不依赖接口返回值（接口不告诉你成没成）。
     */
    override fun send(text: String): SendResult {
        val btn = prepare(text) ?: run {
            // 没找到发送按钮：文字可能已经进了输入框，必须清掉，
            // 否则会被存成草稿（见 clearAndTuck 的说明）
            clearAndTuck()
            return SendResult(false, "no_send_button")
        }

        val typed = findInput()?.text?.trim() ?: ""
        if (typed.isBlank() || typed.contains("发消息")) {
            clearAndTuck()
            return SendResult(false, "nothing_entered")
        }

        Ui.tap(btn.cx, btn.cy)
        Thread.sleep(2600)

        val after = readChat()
        val mine = after.messages.lastOrNull { it.side == "me" }
        val ok = mine != null &&
            (mine.text == text || (text.contains(mine.text) && mine.text.length >= 4))
        return if (ok) SendResult(true) else SendResult(false, "verify_failed")
    }
}
