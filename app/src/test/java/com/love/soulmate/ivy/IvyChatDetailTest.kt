package com.love.soulmate.ivy

import com.love.soulmate.ivy.IvyInboundPolicy.Side
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [IvyChatDetail] 的纯 JVM 测试。
 *
 * ── 数据从哪来 ──
 *   **全部合成**。没有任何一份真实 dump 的原文、真实昵称或真实聊天正文。
 *   结构形状严格照 `IVY-DEVICE-STRUCTURE.md` 里那条真机证据摆：
 *     hierarchy → node
 *       ├ title_bar_root → back_press / avatar_iv / title_tv / user_status_tv
 *       ├ recycler_view → item → chat_time_tv + chat_message_ll → head_icon_view + TextView
 *       └ chat_status_va → contact_us_tv / community_rule_tv（无输入框时）
 *   屏幕宽度用真机那个 **1079**，对方头像 x1 用实测的 **36**；
 *   己方头像的真机坐标**没人见过**（见文档「待验证」），所以这里只用「右半边」这个
 *   已经由实现定义的性质去造，不假装知道真实像素。
 *   输入框 / 发送按钮的 rid 真机**也没观察到**，这里用的 `chat_input_et` /
 *   `chat_send_btn` 纯属虚构 —— 正因为不知道，解析器才只认调用方传进来的集合。
 *
 * ── 这组测试想钉住的东西 ──
 *   ① 未知就拒绝：`recycler_view` 不唯一 / 根不是 `<hierarchy>` / 带 DOCTYPE → null。
 *   ② 单条 item 的失败只丢那一条，但一定把 `trustedHistory` 拖成 false
 *      （「少一条就当完整历史」是这层最危险的错误）。
 *   ③ 一个 item 内同类节点多个 → **绝不取首个**，整条 UNKNOWN 且不可信。
 *   ④ 方向只由 `head_icon_view` 的 x1 和「宽度」比，宽度不写死（可传、可从 bounds 推）。
 *   ⑤ 输入框/发送按钮一个 rid 都不猜：只认调用方给的集合，且歧义/不可见都不算数。
 *   ⑥ 正文不泄漏：toString 里没有原文。
 */
class IvyChatDetailTest {

    private val ivy = IvyChatDetail.PKG // com.wepie.ivy
    private val other = "com.example.other"

    /** 真机平板宽度 */
    private val w = 1079

    /**
     * 成功路径专用：解析不出对象就是测试失败。
     *
     * ★ 为什么单独一个 helper 而不是 `requireNotNull(IvyChatDetail.parse(...))`：
     *   后者作为**语句**调用时 Kotlin 不会对局部 val 做 smart cast，
     *   后面的 `d.messages` 依旧编译不过。helper 直接把非空类型返回，最省事。
     */
    private fun ok(
        xml: String,
        inputRids: Set<String> = emptySet(),
        sendRids: Set<String> = emptySet(),
        widthPx: Int? = null,
    ): IvyChatDetail {
        val d = IvyChatDetail.parse(xml, inputRids, sendRids, widthPx)
        assertNotNull("这一屏本该解析成功", d)
        return requireNotNull(d)
    }

    // =====================================================================
    //  合成 XML
    // =====================================================================

    /** pkg = null 时**不写** package 属性（用来测「缺 package 的容错」） */
    private fun node(
        rid: String? = null,
        cls: String = "android.widget.TextView",
        pkg: String? = ivy,
        text: String? = null,
        bounds: String = "[0,0][100,100]",
        children: List<String> = emptyList(),
        visible: Boolean = true,
    ): String {
        val sb = StringBuilder("<node")
        sb.append(" class=\"").append(cls).append('"')
        if (pkg != null) sb.append(" package=\"").append(pkg).append('"')
        if (rid != null) {
            sb.append(" resource-id=\"")
                .append(pkg ?: ivy).append(":id/").append(rid).append('"')
        }
        if (text != null) sb.append(" text=\"").append(text).append('"')
        if (!visible) sb.append(" visible=\"false\"")
        sb.append(" clickable=\"false\"")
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
     * 一条消息 item。
     *
     * @param headX 头像左边界。默认 36 = 真机实测的「对方」位置。
     * @param text  气泡正文；null = 这一条**没有**无 rid 的 TextView（残缺 item）
     * @param time  chat_time_tv 文案；null = 这一条不带时间戳（正常形态）
     * @param extraHeads / @param extraTexts / @param extraTimes 故意造的重复节点
     * @param itemWidth item 的右边界（决定「自动推断的宽度」）
     * @param withHead false = 这一条没有头像（残缺 item）
     */
    private fun item(
        headX: Int = 36,
        text: String? = "脱敏正文",
        time: String? = null,
        top: Int = 600,
        height: Int = 200,
        extraHeads: Int = 0,
        extraTexts: Int = 0,
        extraTimes: Int = 0,
        itemWidth: Int = w,
        withHead: Boolean = true,
    ): String {
        val inner = ArrayList<String>()
        if (time != null) {
            inner.add(
                node(
                    rid = "chat_time_tv",
                    text = time,
                    bounds = "[392,${top + 10}][687,${top + 60}]",
                )
            )
        }
        repeat(extraTimes) {
            inner.add(
                node(
                    rid = "chat_time_tv",
                    text = "12:00",
                    bounds = "[392,${top + 10}][687,${top + 60}]",
                )
            )
        }

        val bubble = ArrayList<String>()
        if (withHead) {
            bubble.add(head(headX, top))
        }
        repeat(extraHeads) {
            bubble.add(head(headX, top))
        }
        if (text != null) {
            bubble.add(
                node(
                    rid = null,
                    cls = "android.widget.TextView",
                    text = text,
                    bounds = "[204,${top + 20}][${itemWidth - 60},${top + 140}]",
                )
            )
        }
        repeat(extraTexts) {
            bubble.add(
                node(
                    rid = null,
                    cls = "android.widget.TextView",
                    text = "第二段",
                    bounds = "[204,${top + 150}][${itemWidth - 60},${top + 190}]",
                )
            )
        }

        inner.add(
            node(
                rid = "chat_message_ll",
                cls = "android.widget.LinearLayout",
                bounds = "[0,${top + 20}][$itemWidth,${top + 190}]",
                children = bubble,
            )
        )

        return node(
            rid = null,
            cls = "android.widget.LinearLayout",
            bounds = "[0,$top][$itemWidth,${top + height}]",
            children = inner,
        )
    }

    private fun head(x: Int, top: Int): String = node(
        rid = "head_icon_view",
        cls = "android.widget.ImageView",
        bounds = "[$x,${top + 20}][${x + 100},${top + 120}]",
    )

    /** 底部「不可回复」状态条（真机形态：contact_us_tv + community_rule_tv） */
    private fun noInputFooter(): String = node(
        rid = "chat_status_va",
        cls = "android.view.ViewGroup",
        bounds = "[0,2200][$w,2300]",
        children = listOf(
            node(rid = "contact_us_tv", text = "联系我们", bounds = "[0,2200][538,2300]"),
            node(rid = "community_rule_tv", text = "社区公约", bounds = "[541,2200][$w,2300]"),
        ),
    )

    /** 底部有输入框 + 发送按钮（rid 是**这里编的**，真机还没观察到） */
    private fun inputFooter(
        inputRid: String = "chat_input_et",
        sendRid: String = "chat_send_btn",
        extraInputs: Int = 0,
        inputVisible: Boolean = true,
    ): String {
        val kids = ArrayList<String>()
        kids.add(
            node(
                rid = inputRid,
                cls = "android.widget.EditText",
                bounds = "[0,2200][900,2300]",
                visible = inputVisible,
            )
        )
        repeat(extraInputs) {
            kids.add(
                node(
                    rid = inputRid,
                    cls = "android.widget.EditText",
                    bounds = "[0,2200][900,2300]",
                )
            )
        }
        kids.add(
            node(
                rid = sendRid,
                cls = "android.widget.Button",
                text = "发送",
                bounds = "[950,2200][$w,2300]",
            )
        )
        return node(
            rid = "chat_status_va",
            cls = "android.view.ViewGroup",
            bounds = "[0,2200][$w,2300]",
            children = kids,
        )
    }

    private fun titleBar(title: String?, count: Int = 1): String {
        val kids = ArrayList<String>()
        kids.add(
            node(rid = "back_press", cls = "android.widget.ImageView", bounds = "[0,0][100,120]")
        )
        kids.add(
            node(rid = "avatar_iv", cls = "android.widget.ImageView", bounds = "[100,0][220,120]")
        )
        repeat(count) {
            kids.add(node(rid = "title_tv", text = title, bounds = "[220,0][700,120]"))
        }
        return node(
            rid = "title_bar_root",
            cls = "android.widget.LinearLayout",
            bounds = "[0,0][$w,120]",
            children = kids,
        )
    }

    /** 一屏完整 dump：标题栏 + recycler_view + 底部区 */
    private fun page(
        items: List<String>,
        title: String? = "脱敏标题",
        titleCount: Int = 1,
        recyclerCount: Int = 1,
        footer: String? = null,
        topLevelExtra: List<String> = emptyList(),
    ): String {
        val kids = ArrayList<String>()
        if (titleCount > 0) kids.add(titleBar(title, titleCount))
        repeat(recyclerCount) {
            kids.add(
                node(
                    rid = "recycler_view",
                    cls = "androidx.recyclerview.widget.RecyclerView",
                    bounds = "[0,300][$w,2100]",
                    children = items,
                )
            )
        }
        if (footer != null) kids.add(footer)
        kids.addAll(topLevelExtra)
        return "<hierarchy rotation=\"0\">" + node(
            rid = null,
            cls = "android.widget.FrameLayout",
            pkg = null,
            bounds = "[0,0][$w,2399]",
            children = kids,
        ) + "</hierarchy>"
    }

    // =====================================================================
    //  正常形态
    // =====================================================================

    @Test
    fun `normal both sides - sides order and title`() {
        val d = ok(
            page(
                listOf(
                    item(headX = 36, text = "她说的", time = "10:00", top = 400),
                    item(headX = 920, text = "我说的", top = 700),
                )
            )
        )
        assertEquals("脱敏标题", d.title)
        assertEquals(2, d.messages.size)
        assertEquals(listOf(Side.HER, Side.ME), d.messages.map { it.side })
        assertEquals(listOf("她说的", "我说的"), d.messages.map { it.text })
        assertEquals(listOf(0, 1), d.messages.map { it.order })
        assertTrue(d.trustedHistory)
    }

    @Test
    fun `all her - every message is HER`() {
        val d = ok(
            page(
                listOf(
                    item(headX = 36, top = 400),
                    item(headX = 36, top = 620),
                    item(headX = 40, top = 840),
                )
            )
        )
        assertEquals(3, d.messages.size)
        assertTrue(d.messages.all { it.side == Side.HER })
        assertEquals(Side.HER, d.lastMessage?.side)
        assertTrue(d.lastFromHer)
        assertTrue(d.trustedHistory)
    }

    @Test
    fun `all me - no message is HER`() {
        val d = ok(
            page(
                listOf(
                    item(headX = 900, top = 400),
                    item(headX = 950, top = 620),
                )
            )
        )
        assertTrue(d.messages.all { it.side == Side.ME })
        assertFalse(d.lastFromHer)
        assertTrue(d.trustedHistory)
    }

    @Test
    fun `exactly one her message among mine - last is me`() {
        val d = ok(
            page(
                listOf(
                    item(headX = 920, top = 400),
                    item(headX = 36, top = 620),
                    item(headX = 920, top = 840),
                )
            )
        )
        assertEquals(listOf(Side.ME, Side.HER, Side.ME), d.messages.map { it.side })
        assertEquals(Side.ME, d.lastMessage?.side)
        assertFalse(d.lastFromHer)
    }

    // =====================================================================
    //  方向 / 边界
    // =====================================================================

    @Test
    fun `head exactly on the midline is UNKNOWN`() {
        // 显式把宽度定成 1080（偶数、能整除）：x1=540 → 2*540 == 1080 → 正好压在中线上
        val d = ok(
            page(
                listOf(
                    item(headX = 539, top = 400, itemWidth = 1080),
                    item(headX = 540, top = 620, itemWidth = 1080),
                    item(headX = 541, top = 840, itemWidth = 1080),
                )
            ),
            widthPx = 1080,
        )
        assertEquals(
            listOf(Side.HER, Side.UNKNOWN, Side.ME),
            d.messages.map { it.side },
        )
        // 中线是「明确的观测」，不是结构歧义 → 不拖累 trustedHistory
        assertTrue(d.trustedHistory)
    }

    @Test
    fun `odd width 1079 has no exact midline so both sides resolve`() {
        // 1079 是奇数，中点是 539.5：x1=539 → 1078 < 1079 → HER；x1=540 → 1080 > 1079 → ME
        val d = ok(
            page(listOf(item(headX = 539, top = 400), item(headX = 540, top = 620)))
        )
        assertEquals(listOf(Side.HER, Side.ME), d.messages.map { it.side })
    }

    @Test
    fun `unknown side when head bounds are unreadable`() {
        val badItem = node(
            rid = null,
            cls = "android.widget.LinearLayout",
            bounds = "[0,400][$w,600]",
            children = listOf(
                node(
                    rid = "chat_message_ll",
                    cls = "android.widget.LinearLayout",
                    bounds = "[0,400][$w,600]",
                    children = listOf(
                        node(
                            rid = "head_icon_view",
                            cls = "android.widget.ImageView",
                            bounds = "not-bounds",
                        ),
                        node(
                            rid = null,
                            cls = "android.widget.TextView",
                            text = "正文",
                            bounds = "[204,420][900,560]",
                        ),
                    ),
                )
            ),
        )
        val d = ok(page(listOf(badItem)))
        assertEquals(Side.UNKNOWN, d.messages.single().side)
    }

    @Test
    fun `width is inferred from bounds not hardcoded`() {
        // 「窄屏」dump：最大 x2 只有 800 → 430 已在右半边
        val xml = "<hierarchy>" + node(
            rid = null,
            cls = "android.widget.FrameLayout",
            pkg = null,
            bounds = "[0,0][800,1000]",
            children = listOf(
                node(
                    rid = "title_bar_root",
                    cls = "android.widget.LinearLayout",
                    bounds = "[0,0][800,120]",
                    children = listOf(node(rid = "title_tv", text = "窄屏标题")),
                ),
                node(
                    rid = "recycler_view",
                    cls = "androidx.recyclerview.widget.RecyclerView",
                    bounds = "[0,300][800,900]",
                    children = listOf(item(headX = 430, top = 400, itemWidth = 800)),
                ),
            ),
        ) + "</hierarchy>"
        val d = ok(xml)
        // 2*430 = 860 > 800 → ME（若把宽度写死成 1079，这里会被错判成 HER）
        assertEquals(Side.ME, d.messages.single().side)
    }

    @Test
    fun `explicit widthPx overrides the inferred width`() {
        val xml = page(listOf(item(headX = 560, top = 400)))
        // 自动推断：2*560 = 1120 > 1079 → ME
        assertEquals(Side.ME, IvyChatDetail.parse(xml)?.messages?.single()?.side)
        // 调用方说屏幕其实是 1200：1120 < 1200 → HER
        assertEquals(
            Side.HER,
            IvyChatDetail.parse(xml, widthPx = 1200)?.messages?.single()?.side,
        )
    }

    @Test
    fun `invalid explicit width falls back to inference`() {
        val xml = page(listOf(item(headX = 36, top = 400)))
        assertEquals(Side.HER, IvyChatDetail.parse(xml, widthPx = 0)?.messages?.single()?.side)
        assertEquals(Side.HER, IvyChatDetail.parse(xml, widthPx = -5)?.messages?.single()?.side)
    }

    // =====================================================================
    //  顺序
    // =====================================================================

    @Test
    fun `messages are sorted by y1 not by document order`() {
        val d = ok(
            page(
                listOf(
                    item(headX = 920, text = "第三", top = 1200),
                    item(headX = 36, text = "第一", top = 400),
                    item(headX = 36, text = "第二", top = 800),
                )
            )
        )
        assertEquals(listOf("第一", "第二", "第三"), d.messages.map { it.text })
        assertEquals(listOf(0, 1, 2), d.messages.map { it.order })
        assertTrue(d.trustedHistory)
    }

    @Test
    fun `same y1 falls back to document order and is stable`() {
        val xml = page(
            listOf(
                item(headX = 36, text = "A", top = 400),
                item(headX = 920, text = "B", top = 400),
            )
        )
        val d = ok(xml)
        assertEquals(listOf("A", "B"), d.messages.map { it.text })
        // 同样输入两次 → 同样输出（纯函数）
        assertEquals(d.messages, IvyChatDetail.parse(xml)?.messages)
    }

    @Test
    fun `order is renumbered from zero even when items are skipped`() {
        // 中间那条缺 TextView（残缺）→ 被跳过，剩下两条重编号成 0/1
        val d = ok(
            page(
                listOf(
                    item(headX = 36, text = "甲", top = 400),
                    item(headX = 36, text = null, top = 620),
                    item(headX = 920, text = "乙", top = 840),
                )
            )
        )
        assertEquals(listOf("甲", "乙"), d.messages.map { it.text })
        assertEquals(listOf(0, 1), d.messages.map { it.order })
        // 少了中间一条 → 这段历史不再是「完整」的
        assertFalse(d.trustedHistory)
    }

    // =====================================================================
    //  时间
    // =====================================================================

    @Test
    fun `time text is carried through and may be absent`() {
        val d = ok(
            page(
                listOf(
                    item(headX = 36, time = "10:00", top = 400),
                    item(headX = 36, time = null, top = 620),
                )
            )
        )
        assertEquals("10:00", d.messages[0].timeText)
        assertNull(d.messages[1].timeText)
        // 没有时间戳是正常形态，不影响可信度
        assertTrue(d.trustedHistory)
    }

    @Test
    fun `empty time text becomes null`() {
        val d = ok(page(listOf(item(headX = 36, time = "", top = 400))))
        assertNull(d.messages.single().timeText)
    }

    @Test
    fun `two time nodes in one item means null and untrusted`() {
        val d = ok(
            page(listOf(item(headX = 36, time = "10:00", extraTimes = 1, top = 400)))
        )
        assertNull(d.messages.single().timeText)
        assertFalse(d.trustedHistory)
    }

    // =====================================================================
    //  重复节点 → 整条 UNKNOWN，绝不取首个
    // =====================================================================

    @Test
    fun `two head icons in one item - side UNKNOWN and untrusted`() {
        val d = ok(page(listOf(item(headX = 36, extraHeads = 1, top = 400))))
        assertEquals(1, d.messages.size)
        assertEquals(Side.UNKNOWN, d.messages.single().side)
        assertFalse(d.trustedHistory)
    }

    @Test
    fun `two bubble textviews in one item - text dropped and untrusted`() {
        val d = ok(page(listOf(item(headX = 36, extraTexts = 1, top = 400))))
        assertEquals(1, d.messages.size)
        // ★ 一个字都不给：既不取第一个，也不拼接
        assertEquals("", d.messages.single().text)
        assertEquals(Side.UNKNOWN, d.messages.single().side)
        assertFalse(d.trustedHistory)
    }

    @Test
    fun `duplicate node only poisons its own item`() {
        val d = ok(
            page(
                listOf(
                    item(headX = 36, text = "正常", top = 400),
                    item(headX = 36, text = "坏的", extraHeads = 1, top = 620),
                )
            )
        )
        assertEquals(listOf("正常", "坏的"), d.messages.map { it.text })
        assertEquals(listOf(Side.HER, Side.UNKNOWN), d.messages.map { it.side })
        assertFalse(d.trustedHistory)
    }

    // =====================================================================
    //  item 级残缺
    // =====================================================================

    @Test
    fun `item without head is skipped and untrusted`() {
        val d = ok(
            page(
                listOf(
                    item(headX = 36, text = "有头像", top = 400),
                    item(text = "没头像", withHead = false, top = 620),
                )
            )
        )
        assertEquals(listOf("有头像"), d.messages.map { it.text })
        assertFalse(d.trustedHistory)
    }

    @Test
    fun `item without text is skipped and untrusted`() {
        val d = ok(page(listOf(item(headX = 36, text = null, top = 400))))
        assertTrue(d.messages.isEmpty())
        assertFalse(d.trustedHistory)
    }

    @Test
    fun `one broken item does not stop the others`() {
        val d = ok(
            page(
                listOf(
                    item(headX = 36, text = "一", top = 400),
                    item(headX = 36, text = null, top = 620),
                    item(headX = 920, text = "三", top = 840),
                )
            )
        )
        assertEquals(listOf("一", "三"), d.messages.map { it.text })
        assertFalse(d.trustedHistory)
    }

    // =====================================================================
    //  标题
    // =====================================================================

    @Test
    fun `missing title means null and untrusted`() {
        val d = ok(page(listOf(item(headX = 36, top = 400)), titleCount = 0))
        assertNull(d.title)
        assertFalse(d.trustedHistory)
        // 消息本身照样读出来（结构事实不因为标题缺失就丢）
        assertEquals(1, d.messages.size)
    }

    @Test
    fun `empty title means null and untrusted`() {
        val d = ok(page(listOf(item(headX = 36, top = 400)), title = ""))
        assertNull(d.title)
        assertFalse(d.trustedHistory)
    }

    @Test
    fun `two titles means null and untrusted`() {
        val d = ok(page(listOf(item(headX = 36, top = 400)), titleCount = 2))
        assertNull(d.title)
        assertFalse(d.trustedHistory)
    }

    // =====================================================================
    //  整页拒绝 → null
    // =====================================================================

    @Test
    fun `blank input is null`() {
        assertNull(IvyChatDetail.parse(""))
        assertNull(IvyChatDetail.parse("   \n\t "))
    }

    @Test
    fun `doctype is rejected before parsing`() {
        val xml = page(listOf(item(headX = 36, top = 400)))
        assertNull(IvyChatDetail.parse("<!DOCTYPE hierarchy [<!ENTITY x \"y\">]>$xml"))
        assertNull(IvyChatDetail.parse("<!doctype hierarchy>$xml"))
    }

    @Test
    fun `entity declaration is rejected`() {
        val xml = page(listOf(item(headX = 36, top = 400)))
        assertNull(IvyChatDetail.parse("<!ENTITY lol \"lol\">$xml"))
    }

    @Test
    fun `non hierarchy root is null`() {
        assertNull(IvyChatDetail.parse("<nodes><node package=\"$ivy\" /></nodes>"))
    }

    @Test
    fun `malformed xml is null`() {
        assertNull(IvyChatDetail.parse("<hierarchy><node package=\"$ivy\"></hierarchy>"))
        assertNull(IvyChatDetail.parse("this is definitely not xml at all"))
    }

    @Test
    fun `no recycler view is null`() {
        assertNull(IvyChatDetail.parse(page(listOf(item(headX = 36, top = 400)), recyclerCount = 0)))
    }

    @Test
    fun `two recycler views is null - structure not trusted`() {
        assertNull(IvyChatDetail.parse(page(listOf(item(headX = 36, top = 400)), recyclerCount = 2)))
    }

    @Test
    fun `recycler owned by another package is null`() {
        val xml = "<hierarchy>" + node(
            rid = null,
            cls = "android.widget.FrameLayout",
            pkg = null,
            bounds = "[0,0][$w,2399]",
            children = listOf(
                node(
                    rid = "recycler_view",
                    cls = "androidx.recyclerview.widget.RecyclerView",
                    pkg = other,
                    bounds = "[0,300][$w,2100]",
                    children = listOf(item(headX = 36, top = 400)),
                )
            ),
        ) + "</hierarchy>"
        assertNull(IvyChatDetail.parse(xml))
    }

    // =====================================================================
    //  空会话
    // =====================================================================

    @Test
    fun `empty recycler yields no messages and untrusted`() {
        val d = ok(page(emptyList()))
        assertTrue(d.messages.isEmpty())
        assertNull(d.lastMessage)
        assertFalse(d.lastFromHer)
        assertFalse(d.trustedHistory)
        assertEquals("脱敏标题", d.title)
    }

    @Test
    fun `empty bubble text still counts as a message`() {
        val d = ok(page(listOf(item(headX = 36, text = "", top = 400))))
        assertEquals("", d.messages.single().text)
        assertEquals(Side.HER, d.messages.single().side)
        // 「渲染了但正文为空」是读了，不是没读 → 仍算完整
        assertTrue(d.trustedHistory)
    }

    // =====================================================================
    //  包名容错
    // =====================================================================

    @Test
    fun `foreign node inside recycler is not a message and makes page untrusted`() {
        val foreign = node(
            rid = null,
            cls = "android.view.ViewGroup",
            pkg = other,
            bounds = "[0,900][$w,1100]",
            children = listOf(item(headX = 36, text = "外来正文", top = 900)),
        )
        val d = ok(
            page(listOf(item(headX = 36, text = "真的", top = 400), foreign))
        )
        assertEquals(listOf("真的"), d.messages.map { it.text })
        assertFalse(d.trustedHistory)
    }

    @Test
    fun `node without package attribute is treated as foreign`() {
        // 和 IvyConversationList 同一套容错：缺 package = 不是青藤 → 不认
        val noPkgItem = node(
            rid = null,
            cls = "android.widget.LinearLayout",
            pkg = null,
            bounds = "[0,900][$w,1100]",
            children = listOf(
                node(
                    rid = "chat_message_ll",
                    cls = "android.widget.LinearLayout",
                    pkg = null,
                    bounds = "[0,900][$w,1100]",
                    children = listOf(
                        node(
                            rid = "head_icon_view",
                            cls = "android.widget.ImageView",
                            pkg = null,
                            bounds = "[36,920][136,1020]",
                        ),
                        node(
                            rid = null,
                            cls = "android.widget.TextView",
                            pkg = null,
                            text = "缺包正文",
                            bounds = "[204,920][900,1060]",
                        ),
                    ),
                )
            ),
        )
        val d = ok(
            page(listOf(item(headX = 36, text = "真的", top = 400), noPkgItem))
        )
        assertEquals(listOf("真的"), d.messages.map { it.text })
        assertFalse(d.trustedHistory)
    }

    // =====================================================================
    //  输入框 / 发送按钮
    // =====================================================================

    @Test
    fun `no input area means not replyable`() {
        val d = ok(
            page(listOf(item(headX = 36, top = 400)), footer = noInputFooter()),
            // 即使调用方给了 rid，页面上没有就是没有
            inputRids = setOf("chat_input_et"),
            sendRids = setOf("chat_send_btn"),
        )
        assertFalse(d.replyable)
        assertNull(d.inputRid)
        assertNull(d.sendRid)
        // 不可回复不影响「历史是否可信」
        assertTrue(d.trustedHistory)
    }

    @Test
    fun `input and send present means replyable and rids are returned`() {
        val d = ok(
            page(listOf(item(headX = 36, top = 400)), footer = inputFooter()),
            inputRids = setOf("chat_input_et"),
            sendRids = setOf("chat_send_btn"),
        )
        assertTrue(d.replyable)
        assertEquals("$ivy:id/chat_input_et", d.inputRid)
        assertEquals("$ivy:id/chat_send_btn", d.sendRid)
    }

    @Test
    fun `full qualified rid in the caller set also matches`() {
        val d = ok(
            page(listOf(item(headX = 36, top = 400)), footer = inputFooter()),
            inputRids = setOf("$ivy:id/chat_input_et"),
            sendRids = setOf("$ivy:id/chat_send_btn"),
        )
        assertTrue(d.replyable)
    }

    @Test
    fun `caller passes no ridds means never replyable`() {
        // rid 没观察到就不要猜：默认空集合 → replyable 恒 false
        val d = ok(page(listOf(item(headX = 36, top = 400)), footer = inputFooter()))
        assertFalse(d.replyable)
        assertNull(d.inputRid)
        assertNull(d.sendRid)
    }

    @Test
    fun `input present but send missing means not replyable`() {
        val footer = node(
            rid = "chat_status_va",
            cls = "android.view.ViewGroup",
            bounds = "[0,2200][$w,2300]",
            children = listOf(
                node(
                    rid = "chat_input_et",
                    cls = "android.widget.EditText",
                    bounds = "[0,2200][900,2300]",
                )
            ),
        )
        val d = ok(
            page(listOf(item(headX = 36, top = 400)), footer = footer),
            inputRids = setOf("chat_input_et"),
            sendRids = setOf("chat_send_btn"),
        )
        assertFalse(d.replyable)
        assertEquals("$ivy:id/chat_input_et", d.inputRid)
        assertNull(d.sendRid)
    }

    @Test
    fun `invisible input is not usable`() {
        val d = ok(
            page(
                listOf(item(headX = 36, top = 400)),
                footer = inputFooter(inputVisible = false),
            ),
            inputRids = setOf("chat_input_et"),
            sendRids = setOf("chat_send_btn"),
        )
        assertFalse(d.replyable)
        assertNull(d.inputRid)
    }

    @Test
    fun `zero sized input is not usable`() {
        val footer = node(
            rid = "chat_status_va",
            cls = "android.view.ViewGroup",
            bounds = "[0,2200][$w,2300]",
            children = listOf(
                node(
                    rid = "chat_input_et",
                    cls = "android.widget.EditText",
                    bounds = "[10,2200][10,2300]",
                ),
                node(
                    rid = "chat_send_btn",
                    cls = "android.widget.Button",
                    bounds = "[950,2200][$w,2300]",
                ),
            ),
        )
        val d = ok(
            page(listOf(item(headX = 36, top = 400)), footer = footer),
            inputRids = setOf("chat_input_et"),
            sendRids = setOf("chat_send_btn"),
        )
        assertFalse(d.replyable)
    }

    @Test
    fun `two matching inputs are ambiguous so not replyable`() {
        val d = ok(
            page(
                listOf(item(headX = 36, top = 400)),
                footer = inputFooter(extraInputs = 1),
            ),
            inputRids = setOf("chat_input_et"),
            sendRids = setOf("chat_send_btn"),
        )
        // 歧义不猜（和 item 内同类节点多个的处理原则一致）
        assertNull(d.inputRid)
        assertFalse(d.replyable)
    }

    @Test
    fun `foreign app input rid is ignored`() {
        val footer = node(
            rid = "chat_status_va",
            cls = "android.view.ViewGroup",
            bounds = "[0,2200][$w,2300]",
            children = listOf(
                node(
                    rid = "chat_input_et",
                    cls = "android.widget.EditText",
                    pkg = other,
                    bounds = "[0,2200][900,2300]",
                ),
                node(
                    rid = "chat_send_btn",
                    cls = "android.widget.Button",
                    pkg = other,
                    bounds = "[950,2200][$w,2300]",
                ),
            ),
        )
        val d = ok(
            page(listOf(item(headX = 36, top = 400)), footer = footer),
            inputRids = setOf("chat_input_et"),
            sendRids = setOf("chat_send_btn"),
        )
        assertFalse(d.replyable)
    }

    // =====================================================================
    //  不泄漏正文
    // =====================================================================

    @Test
    fun `toString never contains the bubble text`() {
        val secret = "这是一句绝对不该出现在日志里的原文ZZZ"
        val d = ok(page(listOf(item(headX = 36, text = secret, top = 400))))
        val msg = d.messages.single()
        assertEquals(secret, msg.text) // 数据本身当然还在（调用方要用）
        assertFalse(msg.toString().contains("ZZZ"))
        assertTrue(msg.toString().contains("已隐去"))
        // 结构信息仍然可读，排查不受影响
        assertTrue(msg.toString().contains("HER"))
        assertTrue(msg.toString().contains("order=0"))
    }

    @Test
    fun `detail toString hides the title and the message list`() {
        val secret = "正文不该外泄QQQ"
        val d = ok(page(listOf(item(headX = 36, text = secret, top = 400))))
        val s = d.toString()
        // ★ F4（2026-11-28）：标题是昵称原文（真人身份信息），消息是聊天正文，
        //   两者都不许出现在 toString 里。
        assertFalse("不该含正文：$s", s.contains("QQQ"))
        assertFalse("不该含昵称原文：$s", s.contains("脱敏标题"))
        // 结构事实照旧可读
        assertTrue("要能看出有没有标题", s.contains("title=<有>"))
        assertTrue("只报条数", s.contains("messages=<1 条>"))
    }

    @Test
    fun `detail toString reports a missing title as absent`() {
        val d = ok(page(listOf(item(headX = 36, top = 400)), titleCount = 0))
        assertNull(d.title)
        assertTrue(d.toString().contains("title=<无>"))
    }

    // =====================================================================
    //  宽度推断：只算青藤节点（F6）
    // =====================================================================

    @Test
    fun `foreign floating node does not widen the screen`() {
        // ★ F6（2026-11-28）：本项目自己的「停止」悬浮按钮实测挂在 x≈1098..1220。
        //   早先 maxX2 遍历全树 → 宽度被抬到 1220，中线右移约 70px → 左右方向判错。
        //   这一例把那条悬浮节点摆进去，宽度必须仍是青藤自己的 1079。
        val floating = node(
            rid = null,
            cls = "android.view.ViewGroup",
            pkg = other,
            bounds = "[1098,2000][1220,2100]",
        )
        val d = ok(
            page(
                listOf(item(headX = 560, top = 400)),
                topLevelExtra = listOf(floating),
            )
        )
        // 2*560 = 1120 > 1079 → ME（若宽度被带偏到 1220，会错判成 HER）
        assertEquals(Side.ME, d.messages.single().side)
    }

    @Test
    fun `all ivy floats still widen the screen`() {
        // 反向：如果是**青藤自己**的节点更靠右，宽度就该跟着它变大（不是一律取 1079）
        val wide = node(
            rid = null,
            cls = "android.view.ViewGroup",
            bounds = "[0,2000][1200,2100]",
        )
        val d = ok(
            page(
                listOf(item(headX = 560, top = 400)),
                topLevelExtra = listOf(wide),
            )
        )
        // 2*560 = 1120 < 1200 → HER
        assertEquals(Side.HER, d.messages.single().side)
    }

    // =====================================================================
    //  纯函数 / 组合语义
    // =====================================================================

    @Test
    fun `parse is pure - same input same output`() {
        val xml = page(
            listOf(
                item(headX = 36, text = "甲", time = "10:00", top = 400),
                item(headX = 920, text = "乙", top = 620),
            )
        )
        val a = IvyChatDetail.parse(xml, setOf("x"), setOf("y"))
        val b = IvyChatDetail.parse(xml, setOf("x"), setOf("y"))
        assertNotNull(a)
        assertEquals(a, b)
    }

    @Test
    fun `trusted history feeds the composer without contradiction`() {
        // 本文件只负责「这段历史是不是可信的」；能不能发由下游策略决定，
        // 这里确认「可信 + 她最后一句」在下游不会变成 SEND（本期不存在 SEND）。
        val d = ok(
            page(
                listOf(
                    item(headX = 920, text = "在吗", top = 400),
                    item(headX = 36, text = "在的", top = 620),
                )
            )
        )
        assertTrue(d.trustedHistory)
        assertTrue(d.lastFromHer)

        val verdict = IvyInboundComposer.decide(
            rowName = d.title ?: "",
            identityOk = true,
            opened = true,
            entries = d.messages.map {
                IvyInboundComposer.Entry(side = it.side, text = it.text)
            },
            historyTrusted = d.trustedHistory,
            quotaLeft = 1,
        )
        assertEquals(IvyInboundPolicy.Decision.DRY_LOG_ONLY, verdict.decision)
        assertTrue(verdict.isDryRunOnly)
    }

    @Test
    fun `untrusted history downgrades the composer to skip`() {
        // 最后一句确实是她的、正文也读到了，但这一段里有一条 item 结构不明
        // （同一 item 里两个 chat_time_tv）→ trustedHistory=false
        // → 下游必须把「本来会记账」降级成 SKIP，而不是照常记账。
        val d = ok(
            page(
                listOf(
                    item(headX = 920, text = "在吗", top = 400),
                    item(headX = 36, text = "在的", time = "10:00", extraTimes = 1, top = 620),
                )
            )
        )
        assertFalse(d.trustedHistory)
        assertTrue(d.lastFromHer) // 事实层面：她说最后一句
        assertEquals("在的", d.lastMessage?.text)

        val verdict = IvyInboundComposer.decide(
            rowName = d.title ?: "",
            identityOk = true,
            opened = true,
            entries = d.messages.map {
                IvyInboundComposer.Entry(side = it.side, text = it.text)
            },
            historyTrusted = d.trustedHistory,
            quotaLeft = 1,
        )
        assertEquals(IvyInboundPolicy.Decision.SKIP, verdict.decision)
        assertEquals(IvyInboundPolicy.Reason.HISTORY_MISSING, verdict.reason)
    }

    @Test
    fun `text bubble may be a TextView subclass without rid`() {
        // 真机即使渲染成 AppCompatTextView 也无所谓：本文件按「类名以 TextView 结尾」认，
        // 关键是「没有 resource-id」。
        val customItem = node(
            rid = null,
            cls = "android.widget.LinearLayout",
            bounds = "[0,400][$w,600]",
            children = listOf(
                node(
                    rid = "chat_message_ll",
                    cls = "android.widget.LinearLayout",
                    bounds = "[0,400][$w,600]",
                    children = listOf(
                        node(
                            rid = "head_icon_view",
                            cls = "android.widget.ImageView",
                            bounds = "[36,420][136,520]",
                        ),
                        node(
                            rid = null,
                            cls = "androidx.appcompat.widget.AppCompatTextView",
                            text = "正文",
                            bounds = "[204,420][900,560]",
                        ),
                    ),
                )
            ),
        )
        val d = ok(page(listOf(customItem)))
        assertEquals("正文", d.messages.single().text)
        assertEquals(Side.HER, d.messages.single().side)
        assertTrue(d.trustedHistory)
    }

    @Test
    fun `a rid carrying textview is not treated as the bubble`() {
        // 气泡正文的判据是「没有 resource-id」。带 rid 的 TextView 是别的控件
        // （例如底部提示），不能当正文 —— 否则会把界面文字当成她的话。
        // 只有带 rid 的 TextView → 这条 item 缺正文 → 跳过。
        val weirdItem = node(
            rid = null,
            cls = "android.widget.LinearLayout",
            bounds = "[0,400][$w,600]",
            children = listOf(
                node(
                    rid = "chat_message_ll",
                    cls = "android.widget.LinearLayout",
                    bounds = "[0,400][$w,600]",
                    children = listOf(
                        node(
                            rid = "head_icon_view",
                            cls = "android.widget.ImageView",
                            bounds = "[36,420][136,520]",
                        ),
                        node(
                            rid = "some_label_tv",
                            cls = "android.widget.TextView",
                            text = "界面文字",
                            bounds = "[204,420][900,560]",
                        ),
                    ),
                )
            ),
        )
        val d = ok(page(listOf(weirdItem)))
        assertTrue(d.messages.isEmpty())
        assertFalse(d.trustedHistory)
    }
}
