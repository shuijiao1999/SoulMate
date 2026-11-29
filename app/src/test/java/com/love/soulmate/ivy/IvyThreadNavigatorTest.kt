package com.love.soulmate.ivy

import com.love.soulmate.core.StopSignal
import com.love.soulmate.engine.Orchestrator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * [IvyThreadNavigator] 的纯 JVM 用例（**不碰设备、也不需要 u2 在跑**）。
 *
 * ── 为什么这条路径能在 JVM 上整条跑 ──
 *   `stopCheck` / `click` / `back` / `dump` / `foregroundPkg` 全是构造参数里的 lambda，
 *   类本身不持有任何设备对象（`Shell` 只在 companion 的两个真机默认实现里用到，
 *   而它们只被 [IvyThreadNavigator.forDevice] 装上）。所以这里能把「进一个会话」的
 *   十三个步骤、以及每一个停止条件逐条摆出来验。
 *   编译期唯一还存在的 Android 依赖是 `android.util.Log`（本类已包 try 兜住）和
 *   [com.love.soulmate.core.Ui] 的**静态** `parse`（纯 XML，不碰设备）。
 *
 * ── 数据从哪来 ──
 *   **全部合成**。没有真实 dump、没有真实昵称、没有真实聊天正文；行名用「甲/乙/丙」，
 *   坐标用真机量到的形态（行全宽、行高 228、屏宽 1080），会话页形状照
 *   `IVY-DEVICE-STRUCTURE.md`：`recycler_view` > item > `head_icon_view` + 气泡 TextView。
 *
 * ── 这组测试想钉住的东西 ──
 *   ① 正常路径真的「进 → dump → 退」，交出去的正是会话页那一帧；
 *   ② 每个停止条件单独触发都抛 [StopSignal]，**且抛之前没有继续操作**；
 *   ③ 一轮上限、`resetRound`、`back()` 返回 false 不算失败（判据是列表回没回来）；
 *   ④ 一次性钉死「这个文件没有输入 / 发送 / 滑动 / 长按 / 其它 shell 命令」：
 *      反射查成员名 + 源码扫描查字面量 + 抽取全部 shell 命令比对白名单，三道；
 *   ⑤ 日志里不许出现行名（昵称是真人身份信息）。
 */
class IvyThreadNavigatorTest {

    private val ivy = IvyConversationList.PKG // com.wepie.ivy
    private val other = "com.example.other"

    /** 真机屏宽量级（平板 1079 / 魅族 1368 都有；这里取 1080 让 x=屏宽/2 是整数） */
    private val screenW = 1080

    // =====================================================================
    //  合成 XML
    // =====================================================================

    private fun node(
        rid: String? = null,
        cls: String = "android.widget.TextView",
        pkg: String = ivy,
        text: String? = null,
        clickable: Boolean = false,
        bounds: String = "[0,0][100,100]",
        children: List<String> = emptyList(),
    ): String {
        val sb = StringBuilder("<node")
        sb.append(" class=\"").append(cls).append('"')
        sb.append(" package=\"").append(pkg).append('"')
        if (rid != null) sb.append(" resource-id=\"").append(pkg).append(":id/").append(rid).append('"')
        if (text != null) sb.append(" text=\"").append(text).append('"')
        sb.append(" clickable=\"").append(clickable).append('"')
        sb.append(" bounds=\"").append(bounds).append('"')
        return if (children.isEmpty()) {
            sb.append(" />").toString()
        } else {
            sb.append('>')
            children.forEach { sb.append(it) }
            sb.append("</node>")
            sb.toString()
        }
    }

    /**
     * 列表页的一行。
     *
     * 行高 228 是真机实测值；[top] 是上边界（真机某一行正好是 585 → 中心 699）。
     * [unread] = true 时行内会有一个 `text` 是纯数字的 `badge_view_num`（唯一未读证据）。
     */
    private fun row(
        name: String,
        top: Int,
        unread: Boolean = false,
        width: Int = screenW,
    ): String = node(
        rid = null,
        cls = "android.view.ViewGroup",
        clickable = true,
        bounds = "[0,$top][$width,${top + 228}]",
        children = listOf(
            node(rid = "head_icon_view", cls = "android.widget.ImageView", bounds = "[48,$top][228,${top + 180}]"),
            node(
                rid = "conversation_info_block1",
                cls = "android.view.ViewGroup",
                bounds = "[264,$top][1000,${top + 90}]",
                children = listOf(
                    node(rid = "nickname_tv", text = name, bounds = "[264,$top][600,${top + 90}]"),
                    node(rid = "timestamp_tv", text = "11:11", bounds = "[900,$top][1000,${top + 90}]"),
                ),
            ),
            node(
                rid = "conversation_info_block2",
                cls = "android.view.ViewGroup",
                bounds = "[264,${top + 92}][1000,${top + 200}]",
                children = listOf(
                    node(rid = "content_tv", text = "脱敏预览", bounds = "[264,${top + 92}][1000,${top + 200}]"),
                ),
            ),
        ) + if (!unread) {
            emptyList()
        } else {
            listOf(node(rid = "badge_view_num", text = "3", bounds = "[990,${top + 20}][1050,${top + 80}]"))
        },
    )

    /** 一屏会话列表（`conversation_rv` 下挂若干行） */
    private fun listPage(vararg rows: String, width: Int = screenW): String {
        val rv = node(
            rid = "conversation_rv",
            cls = "androidx.recyclerview.widget.RecyclerView",
            bounds = "[0,400][$width,2000]",
            children = rows.toList(),
        )
        return header() + node(
            cls = "android.widget.FrameLayout",
            bounds = "[0,0][$width,2400]",
            children = listOf(rv),
        ) + footer()
    }

    /**
     * 一屏会话页（`FriendChatActivity` 的形态）：
     * `title_bar_root` + `recycler_view` > item > `head_icon_view` + 气泡 TextView。
     *
     * @param withInput 底部有没有输入区。**故意用无 rid 的 EditText**：
     *   导航层不认识任何输入框 rid，这条用例证明「有没有输入区不影响导航判定」。
     * @param recyclers `recycler_view` 的个数（2 = 结构不可信）
     */
    private fun chatPage(withInput: Boolean = true, recyclers: Int = 1): String {
        val item = node(
            rid = null,
            cls = "android.view.ViewGroup",
            bounds = "[0,600][$screenW,800]",
            children = listOf(
                node(rid = "head_icon_view", cls = "android.widget.ImageView", bounds = "[36,620][120,700]"),
                node(cls = "android.widget.TextView", text = "脱敏气泡", bounds = "[140,620][900,700]"),
            ),
        )
        val recycler = node(
            rid = "recycler_view",
            cls = "androidx.recyclerview.widget.RecyclerView",
            bounds = "[0,500][$screenW,2100]",
            children = listOf(item),
        )
        return header() + node(
            cls = "android.widget.FrameLayout",
            bounds = "[0,0][$screenW,2400]",
            children = buildList {
                add(
                    node(
                        rid = "title_bar_root",
                        cls = "android.view.ViewGroup",
                        bounds = "[0,0][$screenW,300]",
                        children = listOf(node(rid = "title_tv", text = "脱敏标题", bounds = "[400,100][700,200]")),
                    )
                )
                repeat(recyclers) { add(recycler) }
                if (withInput) {
                    add(node(cls = "android.widget.EditText", bounds = "[144,2193][840,2300]"))
                }
            },
        ) + footer()
    }

    private fun header() = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><hierarchy rotation=\"0\">"

    private fun footer() = "</hierarchy>"

    // =====================================================================
    //  夹具：把设备换成脚本
    // =====================================================================

    /**
     * 一个可编排的夹具。
     *
     * [dumps] 是「按调用顺序返回的 dump 剧本」；剧本用完还继续 dump 就返回空串。
     * 这是刻意的：一个用例如果把 dump 次数算错了，会以「停止」的形式暴露出来，
     * 而不是静默通过。
     *
     * [nav] 是 [IvyThreadNavigator] 的匿名子类，**只**把 [IvyThreadNavigator.pause] 换成记账：
     * 真机上那 1.5s + 1.2s 的转场等待必须真的睡（页面没转完 dump 出来是半截树），
     * 但二十多个用例每个都睡 2.7 秒要跑一分多钟，没人会愿意改这层代码。
     * 睡眠时长本身仍是常量，能被换掉的只有「睡不睡」—— 语义没有被配置化。
     */
    private inner class Harness(private val maxThreads: Int? = null) {

        val dumps = ArrayDeque<String>()
        val clicked = ArrayList<Pair<Int, Int>>()
        val pauses = ArrayList<Long>()

        var clickResult = true
        var backResult = true
        var backCalls = 0
        var fore: String? = ivy
        var foreCalls = 0

        /** 第 N 次问 stopCheck 时返回 true（-1 = 永远不停） */
        var stopAtCall = -1
        var stopChecks = 0

        private val stop: () -> Boolean = {
            stopChecks++
            stopChecks == stopAtCall
        }
        private val onDump: () -> String = { dumps.removeFirstOrNull() ?: "" }
        private val onFore: () -> String? = {
            foreCalls++
            fore
        }

        val nav: IvyThreadNavigator = if (maxThreads == null) {
            // 不传上限 → 走构造默认值（顺便钉住「默认 3」）
            object : IvyThreadNavigator(
                stopCheck = stop,
                click = { x, y -> clicked.add(x to y); clickResult },
                back = { backCalls++; backResult },
                dump = onDump,
                foregroundPkg = onFore,
            ) {
                override fun pause(ms: Long) {
                    pauses.add(ms)
                }
            }
        } else {
            object : IvyThreadNavigator(
                stopCheck = stop,
                click = { x, y -> clicked.add(x to y); clickResult },
                back = { backCalls++; backResult },
                dump = onDump,
                foregroundPkg = onFore,
                maxThreadsPerRound = maxThreads,
            ) {
                override fun pause(ms: Long) {
                    pauses.add(ms)
                }
            }
        }

        /** 一段「正常进入一行」的三帧剧本：列表 → 会话页 → 退回后的列表 */
        fun scriptHappyPath(name: String, vararg extraRows: String) {
            val page = listPage(row(name, 585), *extraRows)
            dumps.addLast(page)
            dumps.addLast(chatPage())
            dumps.addLast(page)
        }
    }

    private fun expectStop(block: () -> Unit) {
        try {
            block()
        } catch (_: StopSignal) {
            return
        }
        fail("必须抛 StopSignal")
    }

    /** 跑一段并把它抛出的 [StopSignal] 取回来（用来检查 reason） */
    private fun stopSignalOf(block: () -> Unit): StopSignal {
        try {
            block()
        } catch (s: StopSignal) {
            return s
        }
        fail("必须抛 StopSignal")
        throw AssertionError("unreachable")
    }

    // =====================================================================
    //  ① 正常路径
    // =====================================================================

    @Test
    fun `happy path enters dumps and returns the chat page xml`() {
        val h = Harness()
        val chat = chatPage()
        h.dumps.addLast(listPage(row("甲", 585)))
        h.dumps.addLast(chat)
        h.dumps.addLast(listPage(row("甲", 585)))

        val got = h.nav.detail("甲")

        // 交出去的必须**正是会话页那一帧**（不改写、不裁剪、不二次解析后的重构）
        assertEquals(chat, got)
        assertEquals("只该点一次", 1, h.clicked.size)
        assertEquals("只该退一次", 1, h.backCalls)
        assertEquals(1, h.nav.entered)
    }

    @Test
    fun `row center is screen width over two and row vertical midpoint`() {
        // 真机量到的行：top=585 / bottom=813 → y=(585+813)/2=699；屏宽 1080 → x=540
        val h = Harness()
        h.scriptHappyPath("甲")
        h.nav.detail("甲")
        assertEquals(listOf(540 to 699), h.clicked)
    }

    @Test
    fun `center x comes from the dump width not from a constant`() {
        // 换一台宽屏：dump 里节点最大 x2 = 1440 → x 必须是 720，不是写死的 540
        val h = Harness()
        val page = listPage(row("甲", 585, width = 1440), width = 1440)
        h.dumps.addLast(page)
        h.dumps.addLast(chatPage())
        h.dumps.addLast(page)
        h.nav.detail("甲")
        assertEquals(listOf(720 to 699), h.clicked)
    }

    @Test
    fun `transition pauses happen after click then after back`() {
        val h = Harness()
        h.scriptHappyPath("甲")
        h.nav.detail("甲")
        assertEquals(listOf(1500L, 1200L), h.pauses)
    }

    @Test
    fun `chat page without any input area still counts as a chat page`() {
        // ★ 导航层**不看输入框**：真机会话 A 本来就没有输入区。
        //   能不能回是管线的事，不该把这种页面判成「不是会话页」。
        val h = Harness()
        h.dumps.addLast(listPage(row("甲", 585)))
        h.dumps.addLast(chatPage(withInput = false))
        h.dumps.addLast(listPage(row("甲", 585)))
        assertTrue(h.nav.detail("甲").contains("recycler_view"))
        assertEquals(1, h.nav.entered)
    }

    @Test
    fun `only the row whose name matches is clicked`() {
        val h = Harness()
        h.dumps.addLast(listPage(row("甲", 30), row("乙", 585), row("丙", 1100)))
        h.dumps.addLast(chatPage())
        h.dumps.addLast(listPage(row("甲", 30), row("乙", 585), row("丙", 1100)))
        h.nav.detail("乙")
        // 乙 的 top=585 → 仍应是 699；点到第一行会是 144，点到最后一行会是 1214
        assertEquals(listOf(540 to 699), h.clicked)
    }

    @Test
    fun `detail satisfies the runner DetailProvider contract`() {
        val h = Harness()
        h.scriptHappyPath("甲")
        val provider: IvyInboundRunner.DetailProvider = h.nav
        assertTrue(provider.detail("甲").isNotBlank())
        assertEquals(1, h.nav.entered)
    }

    // =====================================================================
    //  ② 每个停止条件单独触发
    // =====================================================================

    @Test
    fun `stop check at entry stops before any dump or click`() {
        val h = Harness()
        h.stopAtCall = 1
        h.dumps.addLast(listPage(row("甲", 585)))
        expectStop { h.nav.detail("甲") }
        assertEquals("停止时一下都不该点", 0, h.clicked.size)
        assertEquals(0, h.backCalls)
        assertEquals("剧本一帧都不该被取走", 1, h.dumps.size)
    }

    @Test
    fun `stop check before click stops without clicking`() {
        val h = Harness()
        h.stopAtCall = 2 // 第 2 次问 stop = 点之前那一次
        h.dumps.addLast(listPage(row("甲", 585)))
        expectStop { h.nav.detail("甲") }
        assertEquals(0, h.clicked.size)
        assertTrue("已经读过列表", h.dumps.isEmpty())
    }

    @Test
    fun `stop check before back stops after having entered the chat`() {
        val h = Harness()
        h.stopAtCall = 3 // 第 3 次 = 进会话页之后、按返回之前
        h.dumps.addLast(listPage(row("甲", 585)))
        h.dumps.addLast(chatPage())
        expectStop { h.nav.detail("甲") }
        assertEquals("已经点进去了", 1, h.clicked.size)
        assertEquals("但绝不该再按返回", 0, h.backCalls)
        assertEquals("没退回来就不算进过一个会话", 0, h.nav.entered)
    }

    @Test
    fun `empty list dump stops`() {
        val h = Harness()
        h.dumps.addLast("")
        expectStop { h.nav.detail("甲") }
        assertEquals(0, h.clicked.size)
    }

    @Test
    fun `list page without conversation list stops`() {
        val h = Harness()
        h.dumps.addLast(chatPage()) // 有节点，但没有 conversation_rv → 不是消息页
        expectStop { h.nav.detail("甲") }
        assertEquals(0, h.clicked.size)
    }

    @Test
    fun `row not present stops`() {
        val h = Harness()
        h.dumps.addLast(listPage(row("甲", 585)))
        expectStop { h.nav.detail("乙") }
        assertEquals(0, h.clicked.size)
    }

    @Test
    fun `duplicate name stops instead of picking one`() {
        val h = Harness()
        // 同名两行：列表解析器把同名行都判掉（DUPLICATE_NAME）→ 候选为空 → 找不到
        h.dumps.addLast(listPage(row("甲", 30), row("甲", 585)))
        expectStop { h.nav.detail("甲") }
        assertEquals("同名绝不挑一个去点", 0, h.clicked.size)
    }

    @Test
    fun `unread row stops as a second safety net`() {
        val h = Harness()
        h.dumps.addLast(listPage(row("甲", 585, unread = true)))
        expectStop { h.nav.detail("甲") }
        assertEquals("未读行绝不点", 0, h.clicked.size)
    }

    @Test
    fun `click returning false stops`() {
        val h = Harness()
        h.clickResult = false
        h.dumps.addLast(listPage(row("甲", 585)))
        expectStop { h.nav.detail("甲") }
        assertEquals(1, h.clicked.size)
        assertEquals("点失败就不该再按返回", 0, h.backCalls)
        assertEquals(0, h.nav.entered)
    }

    @Test
    fun `empty dump after click stops`() {
        val h = Harness()
        h.dumps.addLast(listPage(row("甲", 585)))
        h.dumps.addLast("")
        expectStop { h.nav.detail("甲") }
        assertEquals(0, h.backCalls)
        assertEquals(0, h.nav.entered)
    }

    @Test
    fun `foreground package other than ivy stops`() {
        val h = Harness()
        h.fore = other
        h.dumps.addLast(listPage(row("甲", 585)))
        h.dumps.addLast(chatPage())
        expectStop { h.nav.detail("甲") }
        assertEquals("前台不是青藤就不能按返回", 0, h.backCalls)
        assertEquals(0, h.nav.entered)
    }

    @Test
    fun `null foreground stops`() {
        // 拿不到前台包名 = 不知道现在在哪一页 → 一律当「不是青藤」
        val h = Harness()
        h.fore = null
        h.dumps.addLast(listPage(row("甲", 585)))
        h.dumps.addLast(chatPage())
        expectStop { h.nav.detail("甲") }
        assertEquals(0, h.backCalls)
    }

    @Test
    fun `page without chat features stops`() {
        // 点了但页面没动：dump 出来还是列表页（有 conversation_rv）→ 判成「不是会话页」
        val h = Harness()
        h.dumps.addLast(listPage(row("甲", 585)))
        h.dumps.addLast(listPage(row("甲", 585)))
        expectStop { h.nav.detail("甲") }
        assertEquals(0, h.backCalls)
        assertEquals(0, h.nav.entered)
    }

    @Test
    fun `page with two recycler views stops as untrustworthy`() {
        val h = Harness()
        h.dumps.addLast(listPage(row("甲", 585)))
        h.dumps.addLast(chatPage(recyclers = 2))
        expectStop { h.nav.detail("甲") }
        assertEquals(0, h.backCalls)
    }

    @Test
    fun `empty dump after back stops`() {
        val h = Harness()
        h.dumps.addLast(listPage(row("甲", 585)))
        h.dumps.addLast(chatPage())
        h.dumps.addLast("")
        expectStop { h.nav.detail("甲") }
        assertEquals("退回来读不到就不算成功", 0, h.nav.entered)
    }

    @Test
    fun `missing conversation list after back stops`() {
        // 退是退了，但退到了别的地方（没有 conversation_rv）
        val h = Harness()
        h.dumps.addLast(listPage(row("甲", 585)))
        h.dumps.addLast(chatPage())
        h.dumps.addLast(chatPage())
        expectStop { h.nav.detail("甲") }
        assertEquals(0, h.nav.entered)
    }

    @Test
    fun `row with degenerate bounds stops before clicking`() {        // 行 bounds 退化成 0 高（up = down）→ 算不出中心 → 不敢点
        val broken = listPage(
            node(
                rid = null,
                cls = "android.view.ViewGroup",
                clickable = true,
                bounds = "[0,0][$screenW,0]",
                children = listOf(
                    node(
                        rid = "conversation_info_block1",
                        cls = "android.view.ViewGroup",
                        children = listOf(
                            node(rid = "nickname_tv", text = "甲"),
                            node(rid = "timestamp_tv", text = "11:11"),
                        ),
                    ),
                    node(
                        rid = "conversation_info_block2",
                        cls = "android.view.ViewGroup",
                        children = listOf(node(rid = "content_tv", text = "预览")),
                    ),
                ),
            )
        )
        val h = Harness()
        h.dumps.addLast(broken)
        expectStop { h.nav.detail("甲") }
        assertEquals(0, h.clicked.size)
    }

    // =====================================================================
    //  ③ 上限 / resetRound / back 失败 / 记账
    // =====================================================================

    @Test
    fun `fourth thread in one round stops`() {
        val h = Harness() // 构造默认上限 = 3
        repeat(3) {
            h.scriptHappyPath("甲")
            h.nav.detail("甲")
        }
        assertEquals(3, h.nav.entered)

        val clicksBefore = h.clicked.size
        h.dumps.addLast(listPage(row("甲", 585)))
        expectStop { h.nav.detail("甲") }
        assertEquals("第 4 次一下都不许点", clicksBefore, h.clicked.size)
    }

    @Test
    fun `round limit of one allows exactly one thread`() {
        val h = Harness(maxThreads = 1)
        h.scriptHappyPath("甲")
        h.nav.detail("甲")
        assertEquals(1, h.nav.entered)

        val clicksBefore = h.clicked.size
        h.dumps.addLast(listPage(row("甲", 585)))
        expectStop { h.nav.detail("甲") }
        assertEquals(clicksBefore, h.clicked.size)
    }

    @Test
    fun `reset round makes the counter start over`() {
        val h = Harness(maxThreads = 1)
        h.scriptHappyPath("甲")
        h.nav.detail("甲")
        assertEquals(1, h.nav.entered)

        // 上限是 1：这一次在 dump 之前就该停，所以**不吃任何剧本帧**
        expectStop { h.nav.detail("甲") }
        assertEquals("上限触发时不该再读列表", 0, h.dumps.size)
        assertEquals(1, h.nav.entered)

        h.nav.resetRound()
        assertEquals(0, h.nav.entered)

        h.scriptHappyPath("甲")
        h.nav.detail("甲")
        assertEquals("重置后能重新进一个", 1, h.nav.entered)
    }

    @Test
    fun `back returning false is not a failure when the list is back`() {
        // ★ 真机实测返回键的返回值不可靠。真正的判据是「退回来之后列表在不在」。
        val h = Harness()
        h.backResult = false
        h.scriptHappyPath("甲")
        assertTrue(h.nav.detail("甲").contains("recycler_view"))
        assertEquals("back 说失败但列表在 → 算成功", 1, h.nav.entered)
    }

    @Test
    fun `two successful round trips account two threads and four pauses`() {
        val h = Harness()
        repeat(2) {
            h.scriptHappyPath("甲", row("乙", 900))
            h.nav.detail("甲")
        }
        assertEquals(2, h.nav.entered)
        assertEquals(2, h.clicked.size)
        assertEquals(2, h.backCalls)
        assertEquals(4, h.pauses.size)
    }

    @Test
    fun `foreground is queried exactly once per successful entry`() {
        val h = Harness()
        h.scriptHappyPath("甲")
        h.nav.detail("甲")
        assertEquals(1, h.foreCalls)
    }

    // =====================================================================
    //  ②.5 点击前必须完整在屏内（F5）
    // =====================================================================

    @Test
    fun `row scrolled above the screen stops without clicking`() {
        // top 为负 = 这一行上半截已经被滚出屏幕顶部。中心点会算在屏幕外/标题栏上。
        val h = Harness()
        h.dumps.addLast(listPage(row("甲", -200)))
        expectStop { h.nav.detail("甲") }
        assertEquals("半滚出屏的行绝不能点", 0, h.clicked.size)
    }

    @Test
    fun `row whose bottom overflows the screen stops without clicking`() {
        // 行下边界越过屏幕底部（screenHeight 2400）
        val h = Harness()
        h.dumps.addLast(listPage(row("甲", 2300)))
        expectStop { h.nav.detail("甲") }
        assertEquals(0, h.clicked.size)
    }

    @Test
    fun `row center outside the list container stops without clicking`() {
        // 行本身在屏内，但中心点不在 conversation_rv 的 [400,2000) 里 ——
        // 那样点击会落在标题栏 / 底部区域，被别的控件吃掉。
        val h = Harness()
        h.dumps.addLast(listPage(row("甲", 200)))   // 中心 314 < 400
        expectStop { h.nav.detail("甲") }
        assertEquals(0, h.clicked.size)
    }

    @Test
    fun `a fully visible row still clicks its center`() {
        // 反向：正常在屏内、中心点落在列表容器里的行，行为不变
        val h = Harness()
        h.scriptHappyPath("甲")
        h.nav.detail("甲")
        assertEquals(listOf(540 to 699), h.clicked)
        assertEquals(1, h.nav.entered)
    }

    // =====================================================================
    //  ②.6 停止原因带进 StopSignal（F9）
    // =====================================================================

    @Test
    fun `automatic halt carries its reason code in the stop signal`() {
        val h = Harness()
        h.dumps.addLast("")   // 列表 dump 为空 → LIST_DUMP_EMPTY
        val s = stopSignalOf { h.nav.detail("甲") }
        assertEquals("list_dump_empty", s.reason)
    }

    @Test
    fun `user requested stop carries a null reason`() {
        val h = Harness()
        h.stopAtCall = 1
        val s = stopSignalOf { h.nav.detail("甲") }
        // null = 「用户按的停止」，编排层据此仍打印「已按你的要求停止」
        assertEquals(null, s.reason)
    }

    @Test
    fun `stop signal reason is a fixed code never a name`() {
        // 原因码只可能是枚举里的固定值，不含任何昵称/原文
        val h = Harness()
        h.dumps.addLast(listPage(row("甲", -200)))
        val s = stopSignalOf { h.nav.detail("甲") }
        assertEquals(IvyThreadNavigator.Reason.ROW_BOUNDS_INVALID.code, s.reason)
        assertFalse("原因码里不许出现行名", s.reason?.contains("甲") == true)
    }

    // =====================================================================
    //  ②.7 返回失败重试一次（F10）
    // =====================================================================

    @Test
    fun `back failing once is retried and then succeeds`() {
        // 第一次返回后 dump 出来仍是会话页（列表没回来）→ 重试一次 back + dump，
        // 第二次拿到列表 → 算成功，entered+1。
        val h = Harness()
        h.dumps.addLast(listPage(row("甲", 585)))
        h.dumps.addLast(chatPage())
        h.dumps.addLast(chatPage())                      // 第一次返回后：列表不在
        h.dumps.addLast(listPage(row("甲", 585)))        // 重试后：列表回来了
        assertTrue(h.nav.detail("甲").contains("recycler_view"))
        assertEquals("必须重试一次返回", 2, h.backCalls)
        assertEquals("重试成功就该算进过一个会话", 1, h.nav.entered)
    }

    @Test
    fun `back failing twice still stops`() {
        val h = Harness()
        h.dumps.addLast(listPage(row("甲", 585)))
        h.dumps.addLast(chatPage())
        h.dumps.addLast(chatPage())   // 第一次返回后：列表不在
        h.dumps.addLast(chatPage())   // 重试后：还是不在
        expectStop { h.nav.detail("甲") }
        assertEquals("只重试一次，不该无限按返回", 2, h.backCalls)
        assertEquals(0, h.nav.entered)
    }

    @Test
    fun `empty dump after back is retried too`() {
        val h = Harness()
        h.dumps.addLast(listPage(row("甲", 585)))
        h.dumps.addLast(chatPage())
        h.dumps.addLast("")                            // 第一次返回后 dump 读不到
        h.dumps.addLast(listPage(row("甲", 585)))      // 重试后拿到列表
        assertTrue(h.nav.detail("甲").isNotBlank())
        assertEquals(2, h.backCalls)
        assertEquals(1, h.nav.entered)
    }

    // =====================================================================
    //  ④ 安全边界：反射 + 源码扫描
    // =====================================================================

    @Test
    fun `navigator exposes no input send swipe or key member`() {
        val banned = listOf(
            "input", "send", "swipe", "longpress", "long_click", "keyevent",
            "presskey", "tap", "paste", "clipboard", "text",
        )
        val names = IvyThreadNavigator::class.java.declaredMethods.map { it.name.lowercase() }
        val bad = names.filter { n -> banned.any { n.contains(it) } }
        assertTrue("IvyThreadNavigator 出现可疑成员：$bad（全部：$names）", bad.isEmpty())
    }

    @Test
    fun `navigator holds no device or parse object field`() {
        // 字段只能是注入的 lambda / 计数器：不许出现 Shell / U2 / Ui / UiNode
        val types = IvyThreadNavigator::class.java.declaredFields.map { it.type.simpleName }
        assertTrue("不该持有设备操作对象：$types", types.none { it == "Shell" || it == "U2" || it == "Ui" })
        assertTrue("不该持有解析对象：$types", types.none { it == "UiNode" || it == "Element" })
    }

    @Test
    fun `navigator source contains no sending or input primitives`() {
        val text = navigatorSource()
        val forbidden = listOf(
            "send_et", "extension_or_send_va", "chat_status_va", "layout_content_et",
            "input text", "input tap", "input swipe",
            "sendKeys", "U2.inputText", "U2.clearInput", "U2.click", "U2.pressBack",
            "Ui.inputText", "Ui.clearInput", "Ui.tap", "Ui.tapRel",
            "Ui.swipe", "Ui.swipeRel", "Ui.longPress", "Ui.back(",
            "pressKey", "longPress", "swipe(", "clearInput",
        )
        for (token in forbidden) {
            assertTrue("源码里出现了禁止的原语：$token", !text.contains(token))
        }

        // 反向：两件必需的事必须在
        assertTrue("必须用 Ui.dumpHierarchy 读一帧", text.contains("Ui.dumpHierarchy()"))
        assertTrue("必须能读前台包名", text.contains("dumpsys window | grep mCurrentFocus"))
        // ★ F9（2026-11-28）：halt 现在带原因码，所以是 `StopSignal(reason = …)`
        //   而不是无参构造。这里只要求「确实是这个异常类型」，不锁死参数写法。
        assertTrue("停止必须走 StopSignal", text.contains("StopSignal("))
        assertTrue(
            "自动停止必须把原因码带进异常（F9）",
            text.contains("reason = if (reason == Reason.STOP_REQUESTED) null else reason.code"),
        )
        assertTrue("日志前缀口径", text.contains("\"IvyThreadNavigator: \""))
    }

    @Test
    fun `every shell command in the source is on the allow list`() {
        val text = navigatorSource()
        // 抽出所有 shell 调用的命令字面量，逐个比对白名单。
        // ★ 比「不含某些字符串」更强：新加任何 shell 命令都会在这里失败，
        //   哪怕它是「只读」的也别想悄悄溜过 review。
        val cmds = Regex("""Shell\.(?:run|exec)\("([^"]*)"\)""")
            .findAll(text).map { it.groupValues[1] }.toList()
        assertEquals("只允许两条 shell 命令：$cmds", 2, cmds.size)
        assertTrue("返回键必须是 input keyevent 4：$cmds", cmds.any { it == "input keyevent 4" })
        assertTrue(
            "前台判定必须是 dumpsys window：$cmds",
            cmds.any { it == "dumpsys window | grep mCurrentFocus" },
        )
        // 再确认没有第三种 Shell 用法（比如拼了变量、或换了方法名）
        assertEquals("Shell. 只该出现这两次调用：$cmds", 2, Regex("""Shell\.""").findAll(text).count())
    }

    @Test
    fun `navigator logs never include the row name`() {
        val text = navigatorSource()
        // 日志只允许三种口径：「进入会话 #N」「返回列表」「停止：<原因码>」。
        // 行名（昵称）是真人身份信息，绝不能被拼进日志。
        val logCalls = Regex("""\blog\(""")
            .findAll(text)
            .map { text.substring(it.range.first, minOf(text.length, it.range.first + 80)) }
            .toList()
        assertTrue("必须真的有日志调用", logCalls.isNotEmpty())
        assertTrue("log(…) 里不许出现 rowName：$logCalls", logCalls.none { it.contains("rowName") })
        assertTrue("log(…) 里不许出现 row.name：$logCalls", logCalls.none { it.contains("row.name") })
        assertTrue("log(…) 里不许插值 \$name：$logCalls", logCalls.none { it.contains("\$name") })
        // 三种口径本身也钉住（改了措辞要有人知道）
        assertTrue(text.contains("进入会话 #"))
        assertTrue(text.contains("返回列表"))
        assertTrue(text.contains("停止："))
    }

    // =====================================================================
    //  ⑤ API 形状
    // =====================================================================

    @Test
    fun `api shape matches the documented contract`() {
        val detail = IvyThreadNavigator::class.java.declaredMethods
            .filter { !it.isSynthetic && !it.isBridge }
            .single { it.name == "detail" }
        assertEquals(String::class.java, detail.returnType)
        assertEquals(1, detail.parameterTypes.size)
        assertEquals(String::class.java, detail.parameterTypes[0])

        val reset = IvyThreadNavigator::class.java.declaredMethods
            .filter { !it.isSynthetic && !it.isBridge }
            .single { it.name == "resetRound" }
        assertEquals(Void.TYPE, reset.returnType)

        val entered = IvyThreadNavigator::class.java.declaredMethods
            .filter { !it.isSynthetic && !it.isBridge }
            .single { it.name == "getEntered" }
        assertEquals(Integer.TYPE, entered.returnType)

        // ★ 这里**不**再逐个断言构造参数的顺序与类型。
        //   那种断言「改实现就红、改行为不一定红」：把 click 换个 lambda 顺序、
        //   或者把一个依赖换个注入方式，它立刻失败，可导航行为一点没变；
        //   反过来它又抓不住「点错了行」「退不回去」这类真问题。
        //   真正需要钉死的两条（成员里没有输入/发送/滑动、字段里没有设备对象）
        //   由上面 `navigator exposes no …` / `navigator holds no …` 负责。
    }

    // =====================================================================
    //  ⑤.5 前台包名解析（parseFocusPkg，表驱动）
    //
    //  这条判定是 FOREGROUND_NOT_IVY 的唯一证据，误判的后果是「在别人的页面上
    //  点坐标」。它原来嵌在 `Shell.exec(...)` 里，JVM 上一个用例都写不了；
    //  抽成纯函数后，下面这张表把「认得出 / 认不出」两种边界都钉住。
    // =====================================================================

    @Test
    fun `parseFocusPkg table`() {
        // 单行真实形态：Window{... u0 包名/Activity}
        val single = "  mCurrentFocus=Window{1a2b3c u0 com.wepie.ivy/com.wepie.ivy.chat.FriendChatActivity}"
        // 多行（本项目踩过的坑）：某些设备会输出多条，取**最后一行**（dumpsys 越靠后越靠上层）
        val multi = buildString {
            appendLine("  mCurrentFocus=Window{aaa u0 com.wepie.ivy/com.wepie.ivy.MainActivity}")
            appendLine("  mCurrentFocus=Window{bbb u0 com.example.other/com.example.other.Launcher}")
            append("  mCurrentFocus=Window{ccc u0 com.wepie.ivy/com.wepie.ivy.chat.FriendChatActivity}")
        }
        // 有 mCurrentFocus 但格式对不上（缺 Activity 段 / 缺斜杠）
        val brokenNoSlash = "  mCurrentFocus=Window{1a2b3c u0 com.wepie.ivy}"
        val brokenNoPkg = "  mCurrentFocus=Window{1a2b3c u0}"
        // 前缀有/无：`u0 ` 是这个格式的一部分，没有它就认不出（宁可 null 也不要猜）
        val noUPrefix = "  mCurrentFocus=Window{1a2b3c com.wepie.ivy/com.wepie.ivy.chat.FriendChatActivity}"
        // 别的 uN 前缀：正则只要求 u<数字>，不锁死 u0
        val u3 = "  mCurrentFocus=Window{1a2b3c u3 com.wepie.ivy/com.wepie.ivy.chat.FriendChatActivity}"

        val cases: List<Triple<String, String, String?>> = listOf(
            Triple("单行 mCurrentFocus", single, ivy),
            Triple("多行取最后一个", multi, ivy),
            Triple("没有任何 mCurrentFocus", "  mCurrentFocus=null\n  mFocusedApp=null", null),
            Triple("空输入", "", null),
            Triple("只有空白", "   \n\t\n", null),
            Triple("格式异常（缺 Activity 段）", brokenNoSlash, null),
            Triple("格式异常（只有 u0）", brokenNoPkg, null),
            Triple("缺 u0 前缀", noUPrefix, null),
            Triple("非 u0 前缀 u3", u3, ivy),
            Triple("其他包名", "  mCurrentFocus=Window{1a2b3c u0 $other/$other.MainActivity}", other),
        )

        for ((label, input, expected) in cases) {
            assertEquals(label, expected, IvyThreadNavigator.parseFocusPkg(input))
        }
    }

    @Test
    fun `parseFocusPkg never returns a window title or an activity name`() {
        // 多行里最后一行的**包名**才是结论；Activity 段和 Window 的 hash 都不许混进返回值
        val out = buildString {
            appendLine("  mCurrentFocus=Window{aaa u0 com.wepie.ivy/com.wepie.ivy.MainActivity}")
            append("  mCurrentFocus=Window{bbb u0 com.example.other/com.example.other.chat.XActivity}")
        }
        val pkg = IvyThreadNavigator.parseFocusPkg(out)
        assertEquals(other, pkg)
        assertFalse("返回值里不许带 Activity：$pkg", pkg!!.contains("Activity"))
        assertFalse("返回值里不许带 Window hash：$pkg", pkg.contains("bbb"))
    }

    @Test
    fun `detail provider contract is still a single abstract method`() {
        val abstracts = IvyInboundRunner.DetailProvider::class.java.declaredMethods
            .filter { java.lang.reflect.Modifier.isAbstract(it.modifiers) }
        assertEquals(1, abstracts.size)
        assertEquals("detail", abstracts.single().name)
        assertEquals(String::class.java, abstracts.single().returnType)
    }

    @Test
    fun `chat dump whose nodes belong to another package stops`() {
        // 点了以后前台虽然是青藤，但 dump 出来的树里**一个青藤节点都没有**
        // （被别的 App 的悬浮层整屏盖住）→ 判成「不是会话页」，不按返回。
        val h = Harness()
        val foreign = chatPage().replace("package=\"$ivy\"", "package=\"$other\"")
        h.dumps.addLast(listPage(row("甲", 585)))
        h.dumps.addLast(foreign)
        expectStop { h.nav.detail("甲") }
        assertEquals(0, h.backCalls)
        assertEquals(0, h.nav.entered)
    }

    // =====================================================================
    //  工具
    // =====================================================================

    private fun navigatorSource(): String {
        val src = findSource("app/src/main/java/com/love/soulmate/ivy/IvyThreadNavigator.kt")
            ?: findSource("src/main/java/com/love/soulmate/ivy/IvyThreadNavigator.kt")
        // 找不到源码就跳过（不同构建的工作目录不一样），但**绝不假装通过**
        assumeTrue("找不到 IvyThreadNavigator.kt 源码，跳过源码扫描", src != null)
        return src!!.readText()
    }

    private fun findSource(relative: String): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(5) {
            val d = dir ?: return null
            val f = File(d, relative)
            if (f.isFile) return f
            dir = d.parentFile
        }
        return null
    }
}
