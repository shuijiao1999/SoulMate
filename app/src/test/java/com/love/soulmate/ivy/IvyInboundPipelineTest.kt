package com.love.soulmate.ivy

import com.love.soulmate.engine.Features
import com.love.soulmate.ivy.IvyConversationList.Candidate
import com.love.soulmate.ivy.IvyInboundComposer.Conversation
import com.love.soulmate.ivy.IvyInboundPolicy.Decision
import com.love.soulmate.ivy.IvyInboundPolicy.Reason
import com.love.soulmate.ivy.IvyInboundPolicy.Side
import com.love.soulmate.ivy.IvyInboundPipeline.Result
import com.love.soulmate.ivy.IvyInboundPipeline.Snapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

/**
 * [IvyInboundPipeline] 的纯 JVM 用例。
 *
 * ── 数据从哪来 ──
 *   **全部合成**：没有一份真实 dump、没有真实昵称、没有真实聊天正文。
 *   结构形状照 `IVY-DEVICE-STRUCTURE.md` 里那条真机证据摆
 *   （和 `IvyChatDetailTest` / `IvyConversationListTest` 同一套形态），
 *   宽度用真机的 1079、对方头像 x1 用实测的 36、己方头像 x1 用实测的 930；
 *   底部输入区的 rid（`send_et` / `extension_or_send_va` 等）和 bounds 也用 2026-11-28
 *   平板实测值 —— 因为 [Snapshot] 的**默认值就是它们**，这里必须和默认值对齐，
 *   否则「默认值能不能用真机那一屏跑通」这件事就没人钉住了。
 *
 * ── 这组测试想钉住的东西 ──
 *   ① 十一步里**每一步单独失败**都退化成 Skip，且 reason 是那一步的原因；
 *   ② 全部通过才是 [Result.DryLog]，而且它只是记录、不是发送；
 *   ③ 管线级三个新原因（not_replyable / draft_empty / voice_lint）各自可达；
 *   ④ 策略/组合层的拒绝**原样透传**（夜间静音、额度、重复、联系方式…）；
 *   ⑤ 输出通道不含聊天原文（[Result.DryLog.toString] / [Result.Skip.detail]）；
 *   ⑥ 这个类**没有任何发送相关的方法**（反射钉死）。
 */
class IvyInboundPipelineTest {

    private val ivy = IvyChatDetail.PKG // com.wepie.ivy

    /** 真机平板宽度 */
    private val w = 1079

    /** 白天（不在 02:00–08:00 的免打扰窗口里） */
    private val noon: LocalDateTime = LocalDateTime.of(2026, 11, 28, 12, 0)

    /** 默认会话名（不含「小纸条」这类会被列表层判掉的标记词） */
    private val name = "林小满"

    // =====================================================================
    //  合成 XML —— 会话页（结构照 IvyChatDetailTest）
    // =====================================================================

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
            sb.append(" resource-id=\"").append(pkg ?: ivy).append(":id/").append(rid).append('"')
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
     * 一条消息 item：`head_icon_view` 的 x1 决定方向（左半边=她，右半边=我）。
     *
     * ★ [Side.UNKNOWN] 只能靠「头像正好压在中线上」，而真机宽度 1079 是奇数、
     *   不存在整数中线。所以 UNKNOWN 的用例**必须**用另一套偶数宽度，
     *   见 `unknown sided last message is not inbound` 里的手搭 XML；
     *   这里给它一个会判成 HER 的值只是为了让 when 穷尽，不要用它造 UNKNOWN。
     */
    private fun item(side: Side, text: String, top: Int = 400): String {
        val headX = when (side) {
            Side.HER -> 36
            Side.ME -> 930
            Side.UNKNOWN -> 36
        }
        return itemWithHeadX(headX, text, top)
    }

    private fun itemWithHeadX(headX: Int, text: String, top: Int = 400): String {
        val bubble = listOf(
            node(
                rid = "head_icon_view",
                cls = "android.widget.ImageView",
                bounds = "[$headX,${top + 20}][${headX + 100},${top + 120}]",
            ),
            node(
                rid = null,
                cls = "android.widget.TextView",
                text = text,
                bounds = "[204,${top + 20}][${w - 60},${top + 140}]",
            ),
        )
        return node(
            rid = null,
            cls = "android.widget.LinearLayout",
            bounds = "[0,$top][$w,${top + 200}]",
            children = listOf(
                node(
                    rid = "chat_message_ll",
                    cls = "android.widget.LinearLayout",
                    bounds = "[0,${top + 20}][$w,${top + 190}]",
                    children = bubble,
                )
            ),
        )
    }

    private fun titleBar(title: String = name, count: Int = 1): String {
        val kids = ArrayList<String>()
        kids.add(node(rid = "back_press", cls = "android.widget.ImageView", bounds = "[0,0][100,120]"))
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

    /**
     * 底部：真机实测的输入区结构（`IVY-DEVICE-STRUCTURE.md`「输入区结构（已验证）」）。
     *
     * 形状照抄真机那一屏，rid / bounds / class 都是实测值，因为 [Snapshot] 的默认
     * `inputRids` / `sendRids` 就是 `send_et` / `extension_or_send_va` —— 默认值必须
     * 能在这棵树上跑通。
     *
     * ★ `extension_or_send_va` 是 **ViewAnimator**（不是常驻按钮）：这一帧里它显示的是
     *   `chat_extension_iv`（加号），输入文字后才切成发送按钮。这里把两种子节点都摆进去，
     *   就是为了让「发送位不是发送键」这件事在测试里也长得跟真机一样。
     */
    private fun footer(extraInputs: Int = 0): String {
        val inputs = ArrayList<String>()
        repeat(1 + extraInputs) {
            inputs.add(
                node(
                    rid = "send_et",
                    cls = "android.widget.EditText",
                    bounds = "[144,2193][840,2300]",
                )
            )
        }
        val inputArea = node(
            rid = "input_area_ll",
            cls = "android.widget.LinearLayout",
            bounds = "[0,2166][$w,2328]",
            children = listOf(
                node(
                    rid = "voice_switch_btn",
                    cls = "android.widget.ImageView",
                    bounds = "[36,2208][114,2286]",
                ),
                node(
                    rid = "layout_content_et",
                    cls = "android.widget.LinearLayout",
                    bounds = "[144,2193][840,2300]",
                    children = inputs,
                ),
                node(
                    rid = "chat_expression_or_keyboard_iv",
                    cls = "android.widget.ImageView",
                    bounds = "[870,2214][942,2286]",
                ),
                node(
                    rid = "extension_or_send_va",
                    cls = "android.widget.ViewAnimator",
                    bounds = "[972,2214][1044,2301]",
                    children = listOf(
                        node(
                            rid = "chat_extension_iv",
                            cls = "android.widget.ImageView",
                            bounds = "[972,2214][1044,2301]",
                        )
                    ),
                ),
            ),
        )
        return node(
            rid = "chat_status_va",
            cls = "android.view.ViewAnimator",
            bounds = "[0,2166][$w,2328]",
            children = listOf(
                node(
                    rid = "send_view",
                    cls = "android.widget.FrameLayout",
                    bounds = "[0,2166][$w,2328]",
                    children = listOf(
                        node(
                            rid = "send_view_content_ll",
                            cls = "android.widget.LinearLayout",
                            bounds = "[0,2166][$w,2328]",
                            children = listOf(inputArea),
                        )
                    ),
                )
            ),
        )
    }

    /** 输入框正上方的快捷操作条（真机形态）—— 不是消息，解析时必须排除 */
    private fun quickView(): String = node(
        rid = "chat_bottom_quick_view",
        cls = "android.widget.LinearLayout",
        bounds = "[0,2034][$w,2166]",
        children = (0 until 3).map {
            node(
                rid = null,
                cls = "android.widget.TextView",
                text = "快捷$it",
                bounds = "[${60 + it * 300},2050][${300 + it * 300},2150]",
            )
        },
    )

    /** 底部：不可回复（真机形态：contact_us_tv + community_rule_tv） */
    private fun noInputFooter(): String = node(
        rid = "chat_status_va",
        cls = "android.view.ViewGroup",
        bounds = "[0,2200][$w,2300]",
        children = listOf(
            node(rid = "contact_us_tv", text = "联系我们", bounds = "[0,2200][538,2300]"),
            node(rid = "community_rule_tv", text = "社区公约", bounds = "[541,2200][$w,2300]"),
        ),
    )

    /**
     * 一屏完整会话页 dump。
     *
     * @param withFooter false = 底部没有输入区（模拟「这个会话回不了」）
     * @param extraInputs 故意的重复输入框（歧义 → replyable=false）
     */
    private fun detailPage(
        msgs: List<String>,
        title: String? = name,
        titleCount: Int = 1,
        recyclerCount: Int = 1,
        withFooter: Boolean = true,
        extraInputs: Int = 0,
    ): String {
        val kids = ArrayList<String>()
        if (titleCount > 0) kids.add(titleBar(title ?: name, titleCount))
        repeat(recyclerCount) {
            kids.add(
                node(
                    rid = "recycler_view",
                    cls = "androidx.recyclerview.widget.RecyclerView",
                    bounds = "[0,300][$w,2100]",
                    children = msgs,
                )
            )
        }
        if (withFooter) {
            // 真机上快捷操作条就在输入框正上方；它不是消息，解析时按「recycler 之外」排除
            kids.add(quickView())
            kids.add(footer(extraInputs))
        } else {
            kids.add(noInputFooter())
        }
        return "<hierarchy rotation=\"0\">" + node(
            rid = null,
            cls = "android.widget.FrameLayout",
            pkg = null,
            bounds = "[0,0][$w,2399]",
            children = kids,
        ) + "</hierarchy>"
    }

    /** 默认会话页：她说了一句（→ inbound） */
    private fun herSays(text: String = "刚下班，好累"): String =
        detailPage(listOf(item(Side.HER, text)))

    // =====================================================================
    //  合成 XML —— 列表页（结构照 IvyConversationListTest）
    // =====================================================================

    private fun listNode(
        rid: String? = null,
        cls: String = "android.widget.TextView",
        pkg: String? = ivy,
        text: String? = null,
        clickable: Boolean = false,
        bounds: String = "[0,0][100,100]",
        children: List<String> = emptyList(),
    ): String {
        val sb = StringBuilder("<node")
        sb.append(" class=\"").append(cls).append('"')
        if (pkg != null) sb.append(" package=\"").append(pkg).append('"')
        if (rid != null) {
            sb.append(" resource-id=\"").append(pkg ?: ivy).append(":id/").append(rid).append('"')
        }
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

    private fun listRow(
        rowName: String,
        official: Boolean = false,
        top: Int = 300,
    ): String {
        val block1Kids = ArrayList<String>()
        block1Kids.add(listNode(rid = "nickname_tv", text = rowName))
        if (official) block1Kids.add(listNode(rid = "user_status_tv", text = "官方"))
        block1Kids.add(listNode(rid = "timestamp_tv", text = "11:11"))
        return listNode(
            rid = null,
            cls = "android.widget.LinearLayout",
            clickable = true,
            bounds = "[0,$top][$w,${top + 200}]",
            children = listOf(
                listNode(
                    rid = "conversation_info_block1",
                    cls = "android.widget.LinearLayout",
                    bounds = "[294,$top][1000,${top + 120}]",
                    children = block1Kids,
                ),
                listNode(
                    rid = "conversation_info_block2",
                    cls = "android.widget.LinearLayout",
                    bounds = "[294,$top][1000,${top + 120}]",
                    children = listOf(listNode(rid = "content_tv", text = "脱敏预览")),
                ),
            ),
        )
    }

    private fun listPage(rows: List<String>): String = "<hierarchy rotation=\"0\">" + listNode(
        rid = null,
        cls = "android.widget.FrameLayout",
        pkg = null,
        bounds = "[0,0][$w,2399]",
        children = listOf(
            listNode(
                rid = "conversation_rv",
                cls = "androidx.recyclerview.widget.RecyclerView",
                bounds = "[0,300][$w,2100]",
                children = rows,
            )
        ),
    ) + "</hierarchy>"

    /** 列表页解析结果：默认只有 [name] 一行，且这一行是可回候选 */
    private fun parsedList(rows: List<String> = listOf(listRow(name))): IvyConversationList.Result {
        val r = IvyConversationList.parse(listPage(rows))
        assertTrue("这份合成列表本该整页可用", r.pageUsable)
        return r
    }

    /** 直接构造一个候选列表（用来造「同名两行」这种解析器本身不会产出的形态） */
    private fun twoSameName(): IvyConversationList.Result = IvyConversationList.Result(
        pageReject = null,
        candidates = listOf(
            Candidate(0, name),
            Candidate(1, name),
        ),
        rejected = emptyList(),
    )

    // =====================================================================
    //  调用封装
    // =====================================================================

    /**
     * 组装一帧。默认值刻意**原样重复** [Snapshot] 的真机默认值
     * （`send_et` / `extension_or_send_va`），这样这里的用例跑的就是默认口径。
     *
     * ★ 想触发 [Reason.NOT_REPLYABLE] 必须**显式**传 `emptySet()`：
     *   [Snapshot] 的默认值已经非空，不传就等于「真机上这条会话能回」。
     */
    private fun snap(
        listPage: IvyConversationList.Result? = parsedList(),
        openedRowName: String? = name,
        rowHadUnread: Boolean = false,
        detailXml: String = herSays(),
        inputRids: Set<String> = setOf("send_et"),
        sendRids: Set<String> = setOf("extension_or_send_va"),
        quotaLeft: Int = 5,
        alreadyReplied: Boolean = false,
    ): Snapshot = Snapshot(
        listPage = listPage,
        openedRowName = openedRowName,
        rowHadUnread = rowHadUnread,
        detailXml = detailXml,
        inputRids = inputRids,
        sendRids = sendRids,
        quotaLeft = quotaLeft,
        alreadyRepliedThisMsg = alreadyReplied,
    )

    /** 默认起草：一句**硬性规则干净**的短句 */
    private fun draftOk(): (Conversation) -> String? = { "刚下班啊" }

    private fun run(
        snapshot: Snapshot = snap(),
        features: Features = Features(),
        now: LocalDateTime = noon,
        draft: (Conversation) -> String? = draftOk(),
    ): Result = IvyInboundPipeline.run(snapshot, features, now, draft)

    /** 断言是 Skip 且原因是 [reason] */
    private fun assertSkip(reason: Reason, result: Result) {
        assertTrue("本该是 Skip，实际 $result", result is Result.Skip)
        assertEquals(reason, (result as Result.Skip).reason)
    }

    private fun dryLog(result: Result): Result.DryLog {
        assertTrue("本该是 DryLog，实际 $result", result is Result.DryLog)
        return result as Result.DryLog
    }

    // =====================================================================
    //  基线：全部通过 → DryLog
    // =====================================================================

    @Test
    fun `clean snapshot produces a dry log and never a send`() {
        val r = dryLog(run())
        assertEquals("刚下班啊", r.candidate)
        assertEquals(name, r.conversationName)
    }

    @Test
    fun `result has exactly two shapes and neither can send`() {
        // 只有这两种产物：Skip 和 DryLog（DryLog 只有一个文本 + 一个会话名）
        val shapes: List<Result> = listOf(
            Result.Skip(Reason.IDENTITY_UNKNOWN),
            Result.DryLog("x", "y"),
        )
        assertEquals(2, shapes.size)
        // 决策枚举依然没有 SEND（管线不引入新决策）
        assertEquals(setOf(Decision.SKIP, Decision.DRY_LOG_ONLY), Decision.values().toSet())
    }

    @Test
    fun `dry log toString hides the candidate text`() {
        val r = dryLog(run(draft = { "刚下班啊刚下班啊" }))
        val s = r.toString()
        assertTrue("会话名应该保留", s.contains(name))
        assertFalse("候选原文不能出现在 toString 里", s.contains("刚下班啊刚下班啊"))
        assertTrue(s.contains("已隐去"))
    }

    // =====================================================================
    //  步骤 1：列表页缺失（细分原因 list_missing）
    // =====================================================================

    @Test
    fun `null list page is list missing`() {
        assertSkip(Reason.LIST_MISSING, run(snap(listPage = null)))
    }

    @Test
    fun `page-level rejected list is list missing`() {
        // 空 XML → 列表解析器整页拒（BLANK_INPUT）；这一帧等于没有列表
        val bad = IvyConversationList.parse("")
        assertFalse(bad.pageUsable)
        assertSkip(Reason.LIST_MISSING, run(snap(listPage = bad)))
    }

    @Test
    fun `blank detail xml is detail unparsable`() {
        assertSkip(Reason.DETAIL_UNPARSABLE, run(snap(detailXml = "")))
    }

    @Test
    fun `unsafe xml with doctype is detail unparsable`() {
        val bad = "<?xml version=\"1.0\"?><!DOCTYPE hierarchy [<!ENTITY x \"y\">]><hierarchy/>"
        assertSkip(Reason.DETAIL_UNPARSABLE, run(snap(detailXml = bad)))
    }

    @Test
    fun `root that is not hierarchy is detail unparsable`() {
        assertSkip(
            Reason.DETAIL_UNPARSABLE,
            run(snap(detailXml = "<root><node /></root>")),
        )
    }

    @Test
    fun `two recycler views are detail unparsable`() {
        assertSkip(
            Reason.DETAIL_UNPARSABLE,
            run(snap(detailXml = detailPage(listOf(item(Side.HER, "在吗")), recyclerCount = 2))),
        )
    }

    // =====================================================================
    //  步骤 2：身份
    // =====================================================================

    @Test
    fun `null opened row name is identity unknown`() {
        assertSkip(Reason.IDENTITY_UNKNOWN, run(snap(openedRowName = null)))
    }

    @Test
    fun `blank opened row name is identity unknown`() {
        assertSkip(Reason.IDENTITY_UNKNOWN, run(snap(openedRowName = "   ")))
    }

    @Test
    fun `row name not present in the list is identity unknown`() {
        assertSkip(Reason.IDENTITY_UNKNOWN, run(snap(openedRowName = "别人")))
    }

    @Test
    fun `two rows sharing the name are identity unknown`() {
        assertSkip(
            Reason.IDENTITY_UNKNOWN,
            run(snap(listPage = twoSameName())),
        )
    }

    @Test
    fun `name matched only on a rejected row is identity unknown`() {
        // 官方号那一行会被列表层判掉（OFFICIAL_ROW），候选里没有它
        val page = parsedList(listOf(listRow(name, official = true)))
        assertTrue(page.candidates.isEmpty())
        assertSkip(Reason.IDENTITY_UNKNOWN, run(snap(listPage = page)))
    }

    @Test
    fun `name matching is exact - prefix of a longer name does not match`() {
        val page = parsedList(listOf(listRow("$name 的猫")))
        assertEquals(1, page.candidates.size)
        assertSkip(Reason.IDENTITY_UNKNOWN, run(snap(listPage = page)))
    }

    @Test
    fun `identity is checked before the detail page is even looked at`() {
        // 身份不成立时，给一个**根本解析不了**的会话页也还是 IDENTITY_UNKNOWN
        assertSkip(
            Reason.IDENTITY_UNKNOWN,
            run(snap(openedRowName = "别人", detailXml = "")),
        )
    }

    // =====================================================================
    //  步骤 4.5：点击后的身份核对（会话页标题 == 进入的行名）
    //
    //  ★ F1（2026-11-28）：点击坐标来自**点击前**的列表 dump，列表在两次 dump 之间
    //    会重排，所以「列表里查到过这一行」不能证明「点开的就是它」。
    //    唯一证据是会话页自己的标题。下面四条把「匹配 / 不匹配 / null / 空白」钉死。
    // =====================================================================

    @Test
    fun `matching detail title keeps identity ok and reaches dry log`() {
        // 标题 == 进入行名 → 身份成立，继续走完后面所有步骤
        val r = dryLog(run(snap(detailXml = herSays())))
        assertEquals(name, r.conversationName)
    }

    @Test
    fun `detail title that differs from the opened row is identity unknown`() {
        // 列表里确实有「林小满」这一行，但点开后会话页标题是别人 —— 这就是点错行了
        assertSkip(
            Reason.IDENTITY_UNKNOWN,
            run(snap(detailXml = detailPage(listOf(item(Side.HER, "在吗")), title = "别人"))),
        )
    }

    @Test
    fun `null detail title is identity unknown`() {
        assertSkip(
            Reason.IDENTITY_UNKNOWN,
            run(snap(detailXml = detailPage(listOf(item(Side.HER, "在吗")), titleCount = 0))),
        )
    }

    @Test
    fun `blank detail title is identity unknown`() {
        assertSkip(
            Reason.IDENTITY_UNKNOWN,
            run(snap(detailXml = detailPage(listOf(item(Side.HER, "在吗")), title = ""))),
        )
    }

    @Test
    fun `title comparison is exact - a suffixed title does not match`() {
        // ★ 刻意**不做模糊匹配**：真机上标题可能带状态后缀（如「她 在线」），
        //   但放宽成包含/前缀就等于允许「小满」匹配「小满的猫」。
        //   真机验证确认存在固定后缀后，再单独加一条「剥后缀」规则 + 单测。
        assertSkip(
            Reason.IDENTITY_UNKNOWN,
            run(snap(detailXml = detailPage(listOf(item(Side.HER, "在吗")), title = "$name 在线"))),
        )
    }

    @Test
    fun `title mismatch is reported before history trust or replyability`() {
        // 标题对不上 + 历史不可信 + 不可回复 → 先报身份（步骤 4.5 在 5/6 之前）
        assertSkip(
            Reason.IDENTITY_UNKNOWN,
            run(
                snap(
                    detailXml = detailPage(
                        emptyList(),
                        title = "别人",
                        withFooter = false,
                    )
                )
            ),
        )
    }

    @Test
    fun `identityOk handed to the draft callback comes from the title check`() {
        // identityOk 不再是硬编码 true：它由标题比对得出（走到回调时必为 true）。
        var seen: Conversation? = null
        run(draft = { c ->
            seen = c
            "刚下班啊"
        })
        assertTrue(requireNotNull(seen).identityOk)
    }

    // =====================================================================
    //  步骤 3：未读
    // =====================================================================

    @Test
    fun `unread row before entering is open unconfirmed`() {
        assertSkip(Reason.OPEN_UNCONFIRMED, run(snap(rowHadUnread = true)))
    }

    @Test
    fun `unread wins over a broken detail page`() {
        assertSkip(
            Reason.OPEN_UNCONFIRMED,
            run(snap(rowHadUnread = true, detailXml = "")),
        )
    }

    // =====================================================================
    //  步骤 5：历史不可信
    // =====================================================================

    @Test
    fun `missing title means the title is unknown so identity is unknown`() {
        // ★ 2026-11-28 起：标题缺失在「身份核对」那一步就被拦下（identity_unknown），
        //   不再落到「历史不可信」。理由：标题是「点开的确实是它」的唯一证据，
        //   没有它连身份都没确认，比「历史不可信」更靠前、也更准确。
        assertSkip(
            Reason.IDENTITY_UNKNOWN,
            run(snap(detailXml = detailPage(listOf(item(Side.HER, "在吗")), titleCount = 0))),
        )
    }

    @Test
    fun `duplicate title means the title is unknown so identity is unknown`() {
        assertSkip(
            Reason.IDENTITY_UNKNOWN,
            run(snap(detailXml = detailPage(listOf(item(Side.HER, "在吗")), titleCount = 2))),
        )
    }

    @Test
    fun `empty message list makes the history untrusted`() {
        assertSkip(Reason.HISTORY_UNTRUSTED, run(snap(detailXml = detailPage(emptyList()))))
    }

    // =====================================================================
    //  步骤 6：不可回复（管线级新原因 ①）
    // =====================================================================

    @Test
    fun `missing input and send rids is not replyable`() {
        assertSkip(
            Reason.NOT_REPLYABLE,
            run(snap(inputRids = emptySet(), sendRids = emptySet())),
        )
    }

    @Test
    fun `input rid without send rid is not replyable`() {
        // ★ 两个集合都显式写出来：[Snapshot] 的默认值已经非空（真机实测值），
        //   「只缺一边」这种形态必须自己摆，不能靠默认值凑。
        assertSkip(
            Reason.NOT_REPLYABLE,
            run(snap(inputRids = setOf("send_et"), sendRids = emptySet())),
        )
    }

    @Test
    fun `send rid without input rid is not replyable`() {
        assertSkip(
            Reason.NOT_REPLYABLE,
            run(snap(inputRids = emptySet(), sendRids = setOf("extension_or_send_va"))),
        )
    }

    @Test
    fun `snapshot defaults are the real device rids and still produce a dry log`() {
        // 不传任何 rid，直接用 Snapshot 的默认值（send_et / extension_or_send_va）：
        // 真机那一屏的底部结构必须能跑通，否则默认值就是错的。
        val r = dryLog(
            run(
                Snapshot(
                    listPage = parsedList(),
                    openedRowName = name,
                    rowHadUnread = false,
                    detailXml = herSays(),
                    quotaLeft = 5,
                )
            )
        )
        assertEquals("刚下班啊", r.candidate)
    }

    @Test
    fun `footer without an input box is not replyable`() {
        assertSkip(
            Reason.NOT_REPLYABLE,
            run(snap(detailXml = detailPage(listOf(item(Side.HER, "在吗")), withFooter = false))),
        )
    }

    @Test
    fun `ambiguous input boxes are not replyable`() {
        assertSkip(
            Reason.NOT_REPLYABLE,
            run(snap(detailXml = detailPage(listOf(item(Side.HER, "在吗")), extraInputs = 1))),
        )
    }

    @Test
    fun `not replyable is checked after the history is trusted`() {
        // 历史不可信 + 不可回复 → 先报历史（步骤 5 在 6 之前）
        assertSkip(
            Reason.HISTORY_UNTRUSTED,
            run(snap(detailXml = detailPage(emptyList(), withFooter = false))),
        )
    }

    // =====================================================================
    //  步骤 10：起草（管线级新原因 ②）
    // =====================================================================

    @Test
    fun `draft returning null is draft empty`() {
        assertSkip(Reason.DRAFT_EMPTY, run(draft = { null }))
    }

    @Test
    fun `draft returning blank is draft empty`() {
        assertSkip(Reason.DRAFT_EMPTY, run(draft = { "   \n  " }))
    }

    @Test
    fun `draft returning empty string is draft empty`() {
        assertSkip(Reason.DRAFT_EMPTY, run(draft = { "" }))
    }

    @Test
    fun `draft throwing is draft empty`() {
        assertSkip(Reason.DRAFT_EMPTY, run(draft = { throw IllegalStateException("模型没回") }))
    }

    @Test
    fun `draft result is trimmed before being logged`() {
        val r = dryLog(run(draft = { "  刚下班啊  " }))
        assertEquals("刚下班啊", r.candidate)
    }

    // =====================================================================
    //  步骤 11：VoiceLint（管线级新原因 ③）
    // =====================================================================

    @Test
    fun `candidate with a full stop is rejected by voice lint`() {
        val r = run(draft = { "刚下班。" })
        assertSkip(Reason.VOICE_LINT, r)
        val skip = r as Result.Skip
        // detail 只写规则编号，不写候选原文
        assertFalse(skip.detail.contains("刚下班"))
        assertTrue(skip.detail.contains("R3"))
    }

    @Test
    fun `candidate that is too long is rejected by voice lint`() {
        val long = "好".repeat(30)
        assertSkip(Reason.VOICE_LINT, run(draft = { long }))
    }

    @Test
    fun `candidate with an emoji is rejected by voice lint`() {
        assertSkip(Reason.VOICE_LINT, run(draft = { "刚下班啊\uD83D\uDE05" }))
    }

    @Test
    fun `candidate with a question mark is rejected by voice lint`() {
        assertSkip(Reason.VOICE_LINT, run(draft = { "下班了吗?" }))
    }

    @Test
    fun `soft violations alone still produce a dry log`() {
        // R19（连续两条以疑问收尾）是 SOFT：VoiceLint 的设计里它**不单独否决**一条回复，
        // 只用于多候选挑最好。所以这里必须仍然是 DryLog。
        val detail = detailPage(
            listOf(
                item(Side.ME, "今天忙吗", top = 400),
                item(Side.HER, "刚下班，好累", top = 700),
            )
        )
        val r = dryLog(run(snap(detailXml = detail), draft = { "哦是吗那挺好的吧" }))
        assertEquals("哦是吗那挺好的吧", r.candidate)
    }

    @Test
    fun `restating her words is rejected by voice lint`() {
        // R13：与她最后一条连续 ≥6 字重合
        val her = "今天下班特别晚好累啊"
        val detail = detailPage(listOf(item(Side.HER, her)))
        assertSkip(Reason.VOICE_LINT, run(snap(detailXml = detail), draft = { her }))
    }

    // =====================================================================
    //  步骤 8/9：组合层与策略的原因透传
    // =====================================================================

    @Test
    fun `last message from me is not inbound`() {
        val detail = detailPage(
            listOf(
                item(Side.HER, "在吗", top = 400),
                item(Side.ME, "在的", top = 700),
            )
        )
        assertSkip(Reason.NOT_INBOUND, run(snap(detailXml = detail)))
    }

    @Test
    fun `unknown sided last message is not inbound`() {
        // 「压在中线上」要求 2*x1 == 宽度。真机 1079 是奇数、不存在整数中线，
        // 所以这一例用偶数宽度 1080：x1 = 540 → 2*540 == 1080 → UNKNOWN。
        // ★ 宽度是 [IvyChatDetail.parse] 从**整份 dump 的 bounds 最大值**推出来的，
        //   所以这里把根的 x2 做成 1080（比 footer 的 1079 宽），推断宽度才会是偶数 1080。
        val xml = "<hierarchy rotation=\"0\">" + node(
            rid = null,
            cls = "android.widget.FrameLayout",
            pkg = null,
            bounds = "[0,0][1080,2399]",
            children = listOf(
                titleBar(),
                node(
                    rid = "recycler_view",
                    cls = "androidx.recyclerview.widget.RecyclerView",
                    bounds = "[0,300][1080,2100]",
                    children = listOf(itemWithHeadX(540, "说不清谁说的")),
                ),
                footer(),
            ),
        ) + "</hierarchy>"
        assertSkip(Reason.NOT_INBOUND, run(snap(detailXml = xml)))
    }

    @Test
    fun `night muted is passed through from the composer`() {
        // 03:00 落在默认窗口 02:00–08:00 内
        val night = LocalDateTime.of(2026, 11, 28, 3, 0)
        assertSkip(Reason.NIGHT_MUTED, run(now = night))
    }

    @Test
    fun `night mute does not fire when the switch is off`() {
        val night = LocalDateTime.of(2026, 11, 28, 3, 0)
        dryLog(run(features = Features(nightMute = false), now = night))
    }

    @Test
    fun `quota zero is passed through`() {
        assertSkip(Reason.QUOTA, run(snap(quotaLeft = 0)))
    }

    @Test
    fun `negative quota is passed through`() {
        assertSkip(Reason.QUOTA, run(snap(quotaLeft = -1)))
    }

    @Test
    fun `already replied this message is passed through as dup`() {
        assertSkip(Reason.DUP, run(snap(alreadyReplied = true)))
    }

    @Test
    fun `her history mentioning wechat is contact requested`() {
        val detail = detailPage(
            listOf(
                item(Side.HER, "加个微信吧", top = 400),
                item(Side.HER, "你人呢", top = 700),
            )
        )
        assertSkip(Reason.CONTACT_REQUESTED, run(snap(detailXml = detail)))
    }

    @Test
    fun `my own wechat mention in history does not trigger contact requested`() {
        val detail = detailPage(
            listOf(
                item(Side.ME, "我微信号是 someone9527", top = 400),
                item(Side.HER, "刚下班，好累", top = 700),
            )
        )
        dryLog(run(snap(detailXml = detail)))
    }

    @Test
    fun `contact requested wins over night mute`() {
        val night = LocalDateTime.of(2026, 11, 28, 3, 0)
        val detail = detailPage(listOf(item(Side.HER, "加个微信吧")))
        assertSkip(Reason.CONTACT_REQUESTED, run(snap(detailXml = detail), now = night))
    }

    // =====================================================================
    //  步骤 7：映射给组合层的会话
    // =====================================================================

    @Test
    fun `conversation handed to the draft callback is fully confirmed`() {
        var seen: Conversation? = null
        run(draft = { c ->
            seen = c
            "刚下班啊"
        })
        val c = requireNotNull(seen)
        assertEquals(name, c.rowName)
        assertTrue(c.identityOk)
        assertTrue(c.opened)
        assertTrue(c.historyTrusted)
        assertFalse(c.nightMuted)
        assertEquals(5, c.quotaLeft)
        assertFalse(c.alreadyRepliedThisMsg)
        assertEquals(listOf(Side.HER), c.entries.map { it.side })
        assertEquals(listOf("刚下班，好累"), c.entries.map { it.text })
    }

    @Test
    fun `entries keep screen order and both sides`() {
        val detail = detailPage(
            listOf(
                item(Side.ME, "今天忙吗", top = 400),
                item(Side.HER, "刚下班，好累", top = 700),
            )
        )
        var seen: Conversation? = null
        run(snap(detailXml = detail), draft = { c ->
            seen = c
            "刚下班啊"
        })
        val c = requireNotNull(seen)
        assertEquals(listOf(Side.ME, Side.HER), c.entries.map { it.side })
        assertEquals(listOf("今天忙吗", "刚下班，好累"), c.entries.map { it.text })
    }

    @Test
    fun `quota and dup flags come from the snapshot not from the pipeline`() {
        // 同一条会话：quota=2 且未处理 → DryLog；只把 alreadyReplied 打开 → DUP。
        // 说明这两个值确实是 Snapshot 喂进去的，管线自己没有另判一套。
        dryLog(run(snap(quotaLeft = 2, alreadyReplied = false)))
        assertSkip(Reason.DUP, run(snap(quotaLeft = 2, alreadyReplied = true)))
    }

    // =====================================================================
    //  isNightMuted（纯函数，和 QuietWindow 同口径）
    // =====================================================================

    @Test
    fun `isNightMuted table for the default window`() {
        val f = Features()   // nightMute=true, 02:00–08:00
        fun at(h: Int, m: Int) = LocalDateTime.of(2026, 11, 28, h, m)
        assertFalse("00:00 窗口外", IvyInboundPipeline.isNightMuted(f, at(0, 0)))
        assertFalse("01:59 窗口前一分钟", IvyInboundPipeline.isNightMuted(f, at(1, 59)))
        assertTrue("02:00 左闭", IvyInboundPipeline.isNightMuted(f, at(2, 0)))
        assertTrue("05:00", IvyInboundPipeline.isNightMuted(f, at(5, 0)))
        assertTrue("07:59", IvyInboundPipeline.isNightMuted(f, at(7, 59)))
        assertFalse("08:00 右开", IvyInboundPipeline.isNightMuted(f, at(8, 0)))
        assertFalse("12:00", IvyInboundPipeline.isNightMuted(f, at(12, 0)))
    }

    @Test
    fun `isNightMuted respects a cross midnight window`() {
        val f = Features(nightStart = 23 * 60, nightEnd = 6 * 60)
        fun at(h: Int, m: Int) = LocalDateTime.of(2026, 11, 28, h, m)
        assertTrue("23:30 跨午夜", IvyInboundPipeline.isNightMuted(f, at(23, 30)))
        assertTrue("03:00 跨午夜", IvyInboundPipeline.isNightMuted(f, at(3, 0)))
        assertFalse("12:00 白天", IvyInboundPipeline.isNightMuted(f, at(12, 0)))
    }

    @Test
    fun `isNightMuted is always false when nightMute is off`() {
        val f = Features(nightMute = false)
        assertFalse(IvyInboundPipeline.isNightMuted(f, LocalDateTime.of(2026, 11, 28, 3, 0)))
    }

    @Test
    fun `empty window is never night`() {
        val f = Features(nightStart = 120, nightEnd = 120)
        assertFalse(IvyInboundPipeline.isNightMuted(f, LocalDateTime.of(2026, 11, 28, 3, 0)))
    }

    // =====================================================================
    //  原因码的稳定性与「没有发送出口」
    // =====================================================================

    @Test
    fun `existing reason codes keep their order and the appended ones follow`() {
        val codes = Reason.values().map { it.code }
        assertEquals(
            listOf(
                "identity_unknown", "open_unconfirmed", "history_missing", "not_inbound",
                "contact_requested", "night_muted", "quota", "dup", "dry_run_only",
            ),
            codes.take(9),
        )
        assertEquals(
            listOf(
                "not_replyable", "draft_empty", "voice_lint",
                // ★ F8（2026-11-28）：history_missing 的三个细分，追加在最后。
                //   HISTORY_MISSING 本身保留（上面第 3 位），只是管线不再返回它。
                "list_missing", "detail_unparsable", "history_untrusted",
            ),
            codes.drop(9),
        )
        // 「history_missing」这个 code 仍然在枚举里（日志 grep 兼容）
        assertTrue(codes.contains("history_missing"))
    }

    @Test
    fun `the pipeline exposes no send click or input method`() {
        val names = IvyInboundPipeline::class.java.declaredMethods
            .filter { !it.isSynthetic }
            .map { it.name.lowercase() }
        val forbidden = listOf("send", "click", "input", "tap", "type", "press", "slid", "swipe")
        for (bad in forbidden) {
            assertTrue(
                "不允许出现含「$bad」的方法：$names",
                names.none { it.contains(bad) },
            )
        }
    }

    @Test
    fun `skip detail never carries chat text`() {
        // 各条 SKIP 的 detail 都是固定说明；用几条真实可达的路径核对一遍
        val cases = listOf(
            run(snap(listPage = null)),
            run(snap(rowHadUnread = true)),
            run(snap(detailXml = "")),
            run(snap(inputRids = emptySet())),
            run(draft = { null }),
            run(draft = { "刚下班。" }),
        )
        for (r in cases) {
            val d = (r as Result.Skip).detail
            assertFalse("detail 里出现了聊天原文：$d", d.contains("刚下班，好累"))
        }
    }
}
