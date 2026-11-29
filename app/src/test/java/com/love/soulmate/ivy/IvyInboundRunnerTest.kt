package com.love.soulmate.ivy

import com.love.soulmate.core.StopSignal
import com.love.soulmate.engine.Features
import com.love.soulmate.engine.Orchestrator
import com.love.soulmate.ivy.IvyConversationList.Candidate
// ★ 两个 Reason 枚举同名，必须分开：
//   Reason      = 策略/管线的拒绝原因（Skip.reason，也是 Outcome.reasons 的键）
//   ListReason  = 列表层整页/行级的拒绝原因（pageReject）
import com.love.soulmate.ivy.IvyConversationList.Reason as ListReason
import com.love.soulmate.ivy.IvyInboundPipeline.Result
import com.love.soulmate.ivy.IvyInboundPolicy.Reason
import com.love.soulmate.ivy.IvyInboundRunner.Drafter
import com.love.soulmate.ivy.IvyInboundRunner.DetailProvider
import com.love.soulmate.ivy.IvyInboundRunner.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * [IvyInboundRunner] 的纯 JVM 用例。
 *
 * ── 为什么测的是 plan / account 而不是 runOnce 本身 ──
 *   `runOnce` 的第一句设备交互是 [com.love.soulmate.core.Ui.dumpHierarchy]，那是
 *   Android 依赖（u2 + shell），JVM 上跑不了、也不该 mock（mock 了就测不到真东西）。
 *   所以把「从解析结果到要扫哪些行」抽成 [IvyInboundRunner.plan]、
 *   把「结论怎么记账」抽成 [IvyInboundRunner.account]，在这里逐条钉死；
 *   `runOnce` 只留一层薄壳，用反射钉住它**没有发送能力**。
 *
 * ── 数据从哪来 ──
 *   **全部合成**：没有真实 dump、没有真实昵称、没有真实聊天正文。
 *   结构形状照 `IVY-DEVICE-STRUCTURE.md` 和 `IvyConversationListTest` 同一套形态。
 *
 * ── 这组测试想钉住的东西 ──
 *   ① 列表层就读不到时「一行不扫」，但结果上能看出 `HISTORY_MISSING`；
 *   ② 候选顺序原样保留、不重排、不去重；
 *   ③ **未读行不扫**：`Candidate.unread == true` 的行在 plan 阶段就被滤掉
 *      （管线快照里的 `rowHadUnread = false` 因此是事实）；
 *   ④ 记账正确（Skip / DryLog 各自加什么，DryLog 不碰 reasons）；
 *   ⑤ 停止优先：`stopCheck=true` 时第一句就抛 [StopSignal]，不碰屏幕；
 *   ⑥ 这个 object 里**没有** send / click / tap / input / pressKey / swipe 之类的成员，
 *      源码里也不出现这些调用（反射 + 源码扫描两道）。
 */
class IvyInboundRunnerTest {

    private val ivy = IvyConversationList.PKG // com.wepie.ivy

    /** 候选正文的独特串：用来断言「日志/toString 里不能出现候选原文」 */
    private val DRY_CANDIDATE = "候A选B文C"

    // =====================================================================
    //  合成 XML
    // =====================================================================

    private fun node(
        rid: String? = null,
        cls: String = "android.widget.TextView",
        text: String? = null,
        clickable: Boolean = false,
        bounds: String = "[0,0][100,100]",
        children: List<String> = emptyList(),
    ): String {
        val sb = StringBuilder("<node")
        sb.append(" class=\"").append(cls).append('"')
        sb.append(" package=\"").append(ivy).append('"')
        if (rid != null) sb.append(" resource-id=\"").append(ivy).append(":id/").append(rid).append('"')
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
     * 一个通过列表层的真人会话行。
     *
     * @param unreadBadge 非 null 时，行内挂一个 `badge_view_num` 且 text 就是它 ——
     *   纯数字（如 `"7"`）→ 列表层判未读。
     */
    private fun row(name: String, top: Int = 600, unreadBadge: String? = null): String = node(
        cls = "android.view.ViewGroup",
        clickable = true,
        bounds = "[0,$top][1080,${top + 266}]",
        children = listOfNotNull(
            node(
                rid = "conversation_info_block1",
                cls = "android.widget.LinearLayout",
                bounds = "[294,${top + 50}][1000,${top + 120}]",
                children = listOf(
                    node(rid = "nickname_tv", text = name, bounds = "[294,${top + 50}][500,${top + 120}]"),
                    node(rid = "timestamp_tv", text = "11:11", bounds = "[900,${top + 55}][1000,${top + 110}]"),
                ),
            ),
            node(
                rid = "conversation_info_block2",
                cls = "android.view.ViewGroup",
                bounds = "[294,${top + 130}][1000,${top + 200}]",
                children = listOf(
                    node(rid = "content_tv", text = "脱敏预览", bounds = "[294,${top + 130}][1000,${top + 200}]"),
                ),
            ),
            unreadBadge?.let {
                node(
                    rid = "badge_view_num",
                    text = it,
                    bounds = "[990,${top + 40}][1050,${top + 100}]",
                )
            },
        ),
    )

    /** 一行官方号（会在列表层被拒，不进候选） */
    private fun officialRow(name: String, top: Int = 900): String = node(
        cls = "android.view.ViewGroup",
        clickable = true,
        bounds = "[0,$top][1080,${top + 266}]",
        children = listOf(
            node(
                rid = "conversation_info_block1",
                cls = "android.widget.LinearLayout",
                bounds = "[294,${top + 50}][1000,${top + 120}]",
                children = listOf(
                    node(rid = "nickname_tv", text = name, bounds = "[294,${top + 50}][500,${top + 120}]"),
                    node(rid = "user_status_tv", text = "官方", bounds = "[520,${top + 55}][620,${top + 110}]"),
                    node(rid = "timestamp_tv", text = "11:11", bounds = "[900,${top + 55}][1000,${top + 110}]"),
                ),
            ),
            node(
                rid = "conversation_info_block2",
                cls = "android.view.ViewGroup",
                bounds = "[294,${top + 130}][1000,${top + 200}]",
                children = listOf(
                    node(rid = "content_tv", text = "脱敏预览", bounds = "[294,${top + 130}][1000,${top + 200}]"),
                ),
            ),
        ),
    )

    private fun page(vararg rows: String, lists: Int = 1): String {
        val rv = node(
            rid = "conversation_rv",
            cls = "androidx.recyclerview.widget.RecyclerView",
            bounds = "[0,300][1080,1700]",
            children = rows.toList(),
        )
        val body = buildString {
            repeat(lists) { append(rv) }
        }
        return "<hierarchy>$body</hierarchy>"
    }

    private fun skip(reason: IvyInboundPolicy.Reason): Result =
        Result.Skip(reason, "测试用")

    /**
     * 一条 dry-log 结论。
     *
     * 候选正文用一个**可搜索的独特串**（[DRY_CANDIDATE]），这样「日志/toString 里
     * 不能出现候选原文」那条断言才有意义 —— 不能用 "xxxx" 之类会互相包含的填充。
     */
    private fun dry(len: Int): Result =
        Result.DryLog(candidate = DRY_CANDIDATE.take(len), conversationName = "测试行")

    // =====================================================================
    //  ① 列表层就读不到：一行不扫，但原因要留痕
    // =====================================================================

    @Test
    fun `null parsed result plans no rows and ends with history missing`() {
        val p = IvyInboundRunner.plan(null)
        assertTrue("不该有行", p.rows.isEmpty())
        val ended = p.ended
        assertNotNull("必须给出结束原因", ended)
        val o = ended!!
        assertEquals(0, o.scanned)
        assertEquals(0, o.skipped)
        assertEquals(0, o.dryLogged)
        // ★ 关键：扫了 0 行，但 reasons 里要有 HISTORY_MISSING，
        //   否则「列表页不可用」和「列表里一行都没有」在结果上分不开
        assertEquals(mapOf(Reason.HISTORY_MISSING to 1), o.reasons)
    }

    @Test
    fun `blank xml page ends the round as history missing`() {
        val parsed = IvyConversationList.parse("")
        assertTrue("前提：空 XML 整页被拒", !parsed.pageUsable)
        val p = IvyInboundRunner.plan(parsed)
        assertTrue(p.rows.isEmpty())
        val ended = p.ended
        assertNotNull("必须给出结束原因", ended)
        assertEquals(mapOf(Reason.HISTORY_MISSING to 1), ended!!.reasons)
    }

    @Test
    fun `two conversation lists end the round instead of guessing one`() {
        val parsed = IvyConversationList.parse(page(row("甲"), lists = 2))
        assertEquals(ListReason.MULTIPLE_CONVERSATION_LIST, parsed.pageReject)
        val p = IvyInboundRunner.plan(parsed)
        assertTrue(p.rows.isEmpty())
        val ended = p.ended
        assertNotNull("必须给出结束原因", ended)
        assertEquals(0, ended!!.scanned)
        assertEquals(mapOf(Reason.HISTORY_MISSING to 1), ended.reasons)
    }

    @Test
    fun `hand built result with a page reject ignores its candidates`() {
        // 防御性：整页被拒时即使 candidates 被手搭成非空，也一行都不扫。
        // （解析器保证这两者不会同时成立，但本层不该依赖那个隐含前提。）
        val impossible = IvyConversationList.Result(
            pageReject = ListReason.NO_CONVERSATION_LIST,
            candidates = listOf(Candidate(0, "甲")),
        )
        val p = IvyInboundRunner.plan(impossible)
        assertTrue("整页被拒时不能扫行", p.rows.isEmpty())
        assertNotNull(p.ended)
    }

    // =====================================================================
    //  ② 顺序 / 不重排 / 不去重
    // =====================================================================

    @Test
    fun `parseable page plans every real row in document order`() {
        val parsed = IvyConversationList.parse(page(row("甲", 600), row("乙", 900), row("丙", 1200)))
        assertEquals("前提：三行都是有效候选", 3, parsed.candidates.size)
        val p = IvyInboundRunner.plan(parsed)
        assertNull("这一轮不该结束", p.ended)
        assertEquals(listOf("甲", "乙", "丙"), p.rows.map { it.name })
    }

    @Test
    fun `plan keeps the row indices produced by the parser`() {
        // rowIndex 只对产出它的那份 dump 有意义，本层不得改写它
        val parsed = IvyConversationList.parse(page(row("甲", 600), row("乙", 900)))
        val p = IvyInboundRunner.plan(parsed)
        assertEquals(parsed.candidates.map { it.rowIndex }, p.rows.map { it.rowIndex })
    }

    @Test
    fun `rejected rows never reach the plan`() {
        val parsed = IvyConversationList.parse(page(row("甲", 600), officialRow("官方号", 900)))
        assertEquals("前提：官方号被列表层拒掉", 1, parsed.candidates.size)
        val p = IvyInboundRunner.plan(parsed)
        assertEquals(listOf("甲"), p.rows.map { it.name })
    }

    @Test
    fun `empty candidate list yields an empty plan without ending the round`() {
        val parsed = IvyConversationList.parse(page(officialRow("官方号", 600)))
        assertTrue("前提：没有有效候选", parsed.candidates.isEmpty())
        assertTrue("前提：整页是可用的", parsed.pageUsable)
        val p = IvyInboundRunner.plan(parsed)
        assertTrue(p.rows.isEmpty())
        // 页面本身是好的：不算「列表页不可用」，不该伪造一条 HISTORY_MISSING
        assertNull(p.ended)
    }

    @Test
    fun `plan does not dedupe identical rows`() {
        // 本层不做去重：重名在列表层已经整批判掉了，这里再按名字去重
        // 等于悄悄改掉解析器的结论（而且会掩盖「解析器漏了重名」这种 bug）
        val hand = IvyConversationList.Result(
            pageReject = null,
            candidates = listOf(Candidate(0, "同名"), Candidate(1, "同名")),
        )
        val p = IvyInboundRunner.plan(hand)
        assertEquals(2, p.rows.size)
    }

    // =====================================================================
    //  ③ 未读：已读行才扫（未读行在 plan 阶段滤掉）
    // =====================================================================

    @Test
    fun `plan drops unread rows entirely`() {
        // 未读行的正确行为是**跳过、不扫**：拿未读行去开聊就是在「对方还有没看的消息」时插话。
        // 所以 plan 里 unread == true 的行直接出局，其余行原样保留、顺序不变。
        val hand = IvyConversationList.Result(
            pageReject = null,
            candidates = listOf(
                Candidate(0, "甲", unread = false),
                Candidate(1, "乙", unread = true),
                Candidate(2, "丙", unread = false),
            ),
        )
        val p = IvyInboundRunner.plan(hand)
        assertNull(p.ended)
        assertEquals(listOf("甲", "丙"), p.rows.map { it.name })
        // rowIndex 仍是列表层给的值：滤掉未读行**不等于**重新编号
        assertEquals(listOf(0, 2), p.rows.map { it.rowIndex })
    }

    @Test
    fun `plan drops unread rows evidence-backed by a digit badge`() {
        // 端到端一点点：badge_view_num 纯数字 → 列表层 unread=true → 本层不扫。
        val parsed = IvyConversationList.parse(
            page(row("甲", 600), row("乙", 900, unreadBadge = "7"), row("丙", 1200)),
        )
        assertEquals("前提：三行都是有效候选", 3, parsed.candidates.size)
        assertEquals(listOf(false, true, false), parsed.candidates.map { it.unread })
        val p = IvyInboundRunner.plan(parsed)
        assertEquals(listOf("甲", "丙"), p.rows.map { it.name })
    }

    @Test
    fun `plan keeps every row when all candidates are read`() {
        val hand = IvyConversationList.Result(
            pageReject = null,
            candidates = listOf(
                Candidate(0, "甲"),
                Candidate(1, "乙"),
                Candidate(2, "丙"),
            ),
        )
        val p = IvyInboundRunner.plan(hand)
        assertNull(p.ended)
        assertEquals(3, p.rows.size)
        assertEquals(listOf("甲", "乙", "丙"), p.rows.map { it.name })
    }

    @Test
    fun `all rows unread yields an empty plan without ending the round`() {
        // 整屏都未读：一行不扫，但页面本身是好的 —— 不该伪造 HISTORY_MISSING。
        val hand = IvyConversationList.Result(
            pageReject = null,
            candidates = listOf(Candidate(0, "甲", unread = true), Candidate(1, "乙", unread = true)),
        )
        val p = IvyInboundRunner.plan(hand)
        assertTrue(p.rows.isEmpty())
        assertNull("页面可用，不该整轮结束", p.ended)
    }

    @Test
    fun `unread flag defaults to false so old call sites keep working`() {
        // 默认值 = false 是**兼容承诺**：现有构造点（只有前 4 个参数）不必改。
        assertTrue("Candidate 的 unread 必须有默认值 false", !Candidate(0, "甲").unread)
    }

    // =====================================================================
    //  ③.5 未读双保险真的存在（F7，2026-11-28）
    //
    //  早先 `runOnce` 里写的是 `rowHadUnread = false`，于是管线里那条
    //  「进入前仍有未读 → OPEN_UNCONFIRMED」在运行路径上**永远不会触发**，
    //  它只是注释里的承诺。现在改成如实转交 `row.unread`。
    //
    //  ★ 为什么这里不直接调 runOnce 来验：它的第一句设备交互就是 `Ui.dumpHierarchy`，
    //    JVM 上跑不了（和本文件开头说明的取舍一致）。所以分两半钉：
    //    ① 源码扫描：确实转交了 row.unread（不是又写死 false）；
    //    ② 行为验证：手搭一个 unread=true 的 Candidate **绕过 plan**，
    //       把它的 unread 原样塞进 Snapshot → 管线必须给出 OPEN_UNCONFIRMED。
    // =====================================================================

    @Test
    fun `runOnce passes the row unread flag into the snapshot`() {
        val src = findSource("app/src/main/java/com/love/soulmate/ivy/IvyInboundRunner.kt")
            ?: findSource("src/main/java/com/love/soulmate/ivy/IvyInboundRunner.kt")
        assumeTrue("找不到 IvyInboundRunner.kt 源码，跳过源码扫描", src != null)
        val text = src!!.readText()
        assertTrue(
            "未读必须如实转交（rowHadUnread = row.unread），不能写死 false",
            text.contains("rowHadUnread = row.unread"),
        )
        assertTrue(
            "不该再出现写死的 rowHadUnread = false",
            !text.contains("rowHadUnread = false"),
        )
    }

    @Test
    fun `unread candidate that bypasses plan still ends as open unconfirmed`() {
        // 端到端一点点：badge_view_num 纯数字 → 列表层 unread=true。
        // plan 会把它滤掉；这里刻意**绕过 plan**，模拟「有人直接把这一行喂进管线」，
        // 证明双保险真的在（而不是被 plan 挡住就假装安全）。
        val parsed = IvyConversationList.parse(page(row("甲", 600, unreadBadge = "3")))
        val unreadRow = parsed.candidates.single()
        assertTrue("前提：这一行被判未读", unreadRow.unread)
        assertTrue("前提：plan 会把它滤掉", IvyInboundRunner.plan(parsed).rows.isEmpty())

        val result = IvyInboundPipeline.run(
            IvyInboundPipeline.Snapshot(
                listPage = parsed,
                openedRowName = unreadRow.name,
                rowHadUnread = unreadRow.unread,
                detailXml = "",
                quotaLeft = 5,
            ),
            Features(),
            java.time.LocalDateTime.of(2026, 11, 28, 12, 0),
        ) { "刚下班啊" }
        assertTrue("本该是 Skip，实际 $result", result is Result.Skip)
        assertEquals(Reason.OPEN_UNCONFIRMED, (result as Result.Skip).reason)
    }

    @Test
    fun `candidate carries no text preview field either`() {
        // 本层不往日志里写正文/昵称以外的东西，而 Candidate 本身也没有预览字段；
        // 这里钉住「行里没有正文可泄漏」。
        // ★ 2026-11-28 起多了 unread（真机实测 badge_view_num 可用），
        //   它仍然不是正文，所以这条断言的用意不变：字段集合里不许出现预览。
        val fields = Candidate::class.java.declaredFields
            .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .map { it.name.lowercase() }
        assertEquals(setOf("rowindex", "name", "rowtop", "rowbottom", "unread"), fields.toSet())
    }

    // =====================================================================
    //  ④ 记账
    // =====================================================================

    @Test
    fun `account counts a single skip`() {
        val o = IvyInboundRunner.account(Outcome(), skip(IvyInboundPolicy.Reason.HISTORY_MISSING))
        assertEquals(1, o.scanned)
        assertEquals(1, o.skipped)
        assertEquals(0, o.dryLogged)
        assertEquals(mapOf(Reason.HISTORY_MISSING to 1), o.reasons)
    }

    @Test
    fun `account accumulates the same reason twice`() {
        var o = Outcome()
        o = IvyInboundRunner.account(o, skip(IvyInboundPolicy.Reason.HISTORY_MISSING))
        o = IvyInboundRunner.account(o, skip(IvyInboundPolicy.Reason.HISTORY_MISSING))
        assertEquals(2, o.scanned)
        assertEquals(2, o.skipped)
        assertEquals(mapOf(Reason.HISTORY_MISSING to 2), o.reasons)
    }

    @Test
    fun `account keeps distinct reasons separate`() {
        var o = Outcome()
        o = IvyInboundRunner.account(o, skip(IvyInboundPolicy.Reason.HISTORY_MISSING))
        o = IvyInboundRunner.account(o, skip(IvyInboundPolicy.Reason.NOT_REPLYABLE))
        o = IvyInboundRunner.account(o, skip(IvyInboundPolicy.Reason.HISTORY_MISSING))
        assertEquals(3, o.scanned)
        assertEquals(3, o.skipped)
        assertEquals(2, o.reasons[Reason.HISTORY_MISSING])
        assertEquals(1, o.reasons[Reason.NOT_REPLYABLE])
        assertEquals(2, o.reasons.size)
    }

    @Test
    fun `dry log counts as scanned and dry logged but not as a reason`() {
        val o = IvyInboundRunner.account(Outcome(), dry(7))
        assertEquals(1, o.scanned)
        assertEquals(0, o.skipped)
        assertEquals(1, o.dryLogged)
        // ★ DryLog 没有 reason，绝不能往 reasons 里塞一个假的
        assertTrue("DryLog 不该产生 reason 计数：${o.reasons}", o.reasons.isEmpty())
    }

    @Test
    fun `mixed round accounts skip and dry log side by side`() {
        var o = Outcome()
        o = IvyInboundRunner.account(o, skip(IvyInboundPolicy.Reason.HISTORY_MISSING))
        o = IvyInboundRunner.account(o, dry(4))
        o = IvyInboundRunner.account(o, skip(IvyInboundPolicy.Reason.NIGHT_MUTED))
        assertEquals(3, o.scanned)
        assertEquals(2, o.skipped)
        assertEquals(1, o.dryLogged)
        assertEquals(2, o.reasons.size)
    }

    @Test
    fun `account never mutates the previous outcome`() {
        val before = IvyInboundRunner.account(Outcome(), skip(IvyInboundPolicy.Reason.DUP))
        val snapshot = before.copy(reasons = LinkedHashMap(before.reasons))
        val after = IvyInboundRunner.account(before, dry(3))
        // 入参必须原样不动（纯函数语义，否则调用方循环里会拿到错位的计数）
        assertEquals(1, before.scanned)
        assertEquals(0, before.dryLogged)
        assertEquals(snapshot.reasons, before.reasons)
        assertEquals(2, after.scanned)
        assertEquals(1, after.dryLogged)
        assertEquals(1, after.skipped)
    }

    @Test
    fun `outcome defaults are all zero`() {
        val o = Outcome()
        assertEquals(0, o.scanned)
        assertEquals(0, o.skipped)
        assertEquals(0, o.dryLogged)
        assertTrue(o.reasons.isEmpty())
    }

    @Test
    fun `outcome to string carries counts only`() {
        var o = Outcome()
        o = IvyInboundRunner.account(o, dry(DRY_CANDIDATE.length))
        val s = o.toString()
        assertTrue(s, s.contains("scanned=1"))
        assertTrue(s, s.contains("dryLogged=1"))
        // 只允许枚举 code 与计数，不允许任何行名/候选原文
        assertTrue("Outcome.toString 不该含行名：$s", !s.contains("测试行"))
        assertTrue("Outcome.toString 不该含候选原文：$s", !s.contains(DRY_CANDIDATE))
        assertTrue("Outcome.toString 不该含候选片段：$s", !s.contains("候A选"))
    }

    @Test
    fun `dry log result itself hides the candidate text`() {
        // 本层虽然只打印字数，但管线的 DryLog 也自带 toString 保护；
        // 两层都不漏，才算「候选原文不进日志」这条真的成立。
        val r = dry(DRY_CANDIDATE.length)
        val s = r.toString()
        assertTrue("DryLog.toString 不该含候选原文：$s", !s.contains(DRY_CANDIDATE))
        assertTrue("DryLog.toString 应保留会话名以便核对是谁：$s", s.contains("测试行"))
    }

    // =====================================================================
    //  ⑤ 停止优先
    // =====================================================================

    @Test
    fun `stop check true throws stop signal before touching the screen`() {
        // ★ 这条能在 JVM 上跑，正说明「停止」分支发生在 Ui.dumpHierarchy 之前：
        //   如果顺序反了，这里会先撞上 Android 依赖而抛别的异常（不是 StopSignal）。
        // features 显式传入：默认参数在**调用点**求值，显式传可以避开那条
        // 「从 Context 读配置」的路径，让这条用例只考「停止优先」这一件事。
        try {
            IvyInboundRunner.runOnce(
                stopCheck = { true },
                detail = DetailProvider { "" },
                drafter = Drafter { null },
                features = Features(),
            )
            fail("stopCheck=true 时必须抛 StopSignal")
        } catch (s: StopSignal) {
            // 通过
        }
    }

    @Test
    fun `non stop exceptions are swallowed and never escape runOnce`() {
        // stopCheck 自己抛（不是 StopSignal）也必须在 runOnce 里被吞掉，
        // 否则一个坏回调就能把整轮编排打断。
        val o = IvyInboundRunner.runOnce(
            stopCheck = { error("stopCheck 自己炸了") },
            detail = DetailProvider { "" },
            drafter = Drafter { null },
            features = Features(),
        )
        assertEquals(0, o.scanned)
        assertTrue(o.reasons.isEmpty())
    }

    @Test
    fun `detail stub returning empty string is the dry run default shape`() {
        // dry-run 阶段注入的就是这个形状：恒返回空串 → 管线给 HISTORY_MISSING。
        // 这里不跑管线（那要 Android），只钉住契约：只有一个抽象方法、返回 String。
        val stub = DetailProvider { "" }
        assertEquals("", stub.detail("任意行名"))
        val abstracts = DetailProvider::class.java.declaredMethods
            .filter { java.lang.reflect.Modifier.isAbstract(it.modifiers) }
        assertEquals("DetailProvider 应只有一个抽象方法", 1, abstracts.size)
        assertEquals(String::class.java, abstracts.single().returnType)
    }

    @Test
    fun `drafter stub returning null is the dry run default shape`() {
        val stub = Drafter { null }
        val conv = IvyInboundComposer.Conversation(rowName = "甲")
        assertNull(stub.draft(conv))
        val abstracts = Drafter::class.java.declaredMethods
            .filter { java.lang.reflect.Modifier.isAbstract(it.modifiers) }
        assertEquals("Drafter 应只有一个抽象方法", 1, abstracts.size)
    }

    // =====================================================================
    //  ⑥ 零发送：反射 + 源码扫描
    // =====================================================================

    @Test
    fun `runner exposes no send click tap input press or swipe member`() {
        val banned = listOf(
            "click", "tap", "input", "sendkey", "presskey", "swipe", "back",
            "shell", "keyevent", "longpress", "paste", "clipboard",
        )

        fun check(label: String, names: List<String>) {
            val bad = names.filter { n -> banned.any { b -> n.lowercase().contains(b) } }
            assertTrue("$label 出现可疑成员：$bad", bad.isEmpty())
        }

        check("IvyInboundRunner", IvyInboundRunner::class.java.declaredMethods.map { it.name })
        check("Outcome", Outcome::class.java.declaredMethods.map { it.name })
        check("Plan", IvyInboundRunner.Plan::class.java.declaredMethods.map { it.name })

        // 字段层面：不许有 Shell / U2 / Ui 这类能操作设备的成员
        val fieldTypes = IvyInboundRunner::class.java.declaredFields
            .map { it.type.simpleName }
        assertTrue(
            "IvyInboundRunner 不该持有设备操作对象：$fieldTypes",
            fieldTypes.none { it == "Shell" || it == "U2" || it == "Ui" },
        )
    }

    @Test
    fun `runner source contains no sending primitives`() {
        val src = findSource("app/src/main/java/com/love/soulmate/ivy/IvyInboundRunner.kt")
            ?: findSource("src/main/java/com/love/soulmate/ivy/IvyInboundRunner.kt")
        // 找不到源码就跳过（不同构建的工作目录不一样），但绝不假装通过
        assumeTrue("找不到 IvyInboundRunner.kt 源码，跳过源码扫描", src != null)

        val text = src!!.readText()
        val forbidden = listOf(
            "Ui.tap", "Ui.tapRel", "Ui.longPress", "Ui.swipe", "Ui.swipeRel",
            "Ui.back(", "Ui.inputText", "Ui.clearInput", "Ui.ensureAdbIme",
            "U2.click", "U2.inputText", "U2.clearInput", "U2.pressKey",
            "Shell.run(", "Shell.exec(", "input tap", "input swipe", "input text",
            "input keyevent", "sendKeys", "pressKey",
            "import com.love.soulmate.core.Shell",
            "import com.love.soulmate.core.U2",
        )
        for (token in forbidden) {
            assertTrue("源码里出现了禁止的发送/操作原语：$token", !text.contains(token))
        }

        // 反过来：唯一允许碰设备的就是这一次只读 dump，而且必须存在
        assertTrue("本层必须用 Ui.dumpHierarchy 读一帧", text.contains("Ui.dumpHierarchy()"))
        // 日志 tag / 前缀口径
        assertTrue(text.contains("\"SoulMate\""))
        assertTrue(text.contains("\"IvyInboundRunner: \""))
        // 停止必须走 StopSignal（和 IvyBot 一致）
        assertTrue(text.contains("StopSignal()"))
    }

    /**
     * 从当前工作目录往上找 [relative]。
     *
     * Android 模块的单测工作目录通常是 `app/` 或仓库根，两种都覆盖。
     */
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

    /** 找 ivy 包目录（里面的 .kt 都要能被扫到） */
    private fun ivySourceDir(): File? {
        for (rel in listOf(
            "app/src/main/java/com/love/soulmate/ivy",
            "src/main/java/com/love/soulmate/ivy",
        )) {
            var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
            repeat(5) {
                val d = dir ?: return null
                val f = File(d, rel)
                if (f.isDirectory) return f
                dir = d.parentFile
            }
        }
        return null
    }

    // =====================================================================
    //  ⑦ Provider 注入点的源码扫描（F3，2026-11-28）
    //
    //  DetailProvider / Drafter 的**实现类**目前没有任何检查能阻止有人在里面做 UI 动作
    //  （比如 `U2.click(1044, 2257)`）。契约只写在注释里，这一条把它变成会失败的测试。
    //
    //  ★ 排除 `IvyThreadNavigator.kt`：它实现了 DetailProvider，而且**合法地**含
    //    `U2.click` 一类原语（它的职责就是「进一个会话 → dump → 退回来」）。
    //    它有一套**更严格**的专属扫描（`IvyThreadNavigatorTest` 里的 shell 白名单），
    //    所以这里只管其他实现，避免两条规则互相打架。
    //  ★ 怎么认「这是实现」：文件里出现接口名 **且** 出现 `override fun detail(`
    //    或 `override fun draft(`（这两个 SAM 方法只有实现才会 override）。
    //    刻意**不**只按「出现了 `: DetailProvider`」判：接口的**声明处**
    //    （`IvyInboundRunner.kt` 自己）和**参数类型处**（`detail: DetailProvider`）
    //    也都长这样，但它们不是实现 —— 按那个口径判会把接口宿主文件自己误抓。
    // =====================================================================

    /** 实现标记：接口名（可带 `IvyInboundRunner.` 前缀） */
    private val providerImplMarkers = listOf(
        "IvyInboundRunner.DetailProvider",
        "IvyInboundRunner.Drafter",
        ": DetailProvider",
        ": Drafter",
    )

    /** 两个 SAM 方法的 override 形态（实现必然有其中之一） */
    private val providerImplOverrides = listOf(
        "override fun detail(",
        "override fun draft(",
    )

    private val forbiddenProviderPrimitives = listOf(
        "U2.click", "U2.pressKey", "Shell.run", "Shell.exec",
        "Ui.tap", "send_et", "extension_or_send_va", "input text",
    )

    /** 这个文件是不是 DetailProvider / Drafter 的实现（有 override 的 SAM 方法 + 有接口名） */
    private fun isProviderImplementation(text: String): Boolean =
        providerImplOverrides.any { text.contains(it) } &&
            providerImplMarkers.any { text.contains(it) }

    /**
     * ivy 包里实现了 DetailProvider / Drafter 的 .kt 文件。
     *
     * 排除两个文件：
     *   · `IvyThreadNavigator.kt` —— 合法地做 UI 动作，有更严格的专属扫描；
     *   · `IvyInboundRunner.kt`  —— 它是两个接口的**声明处**，doc 里必然出现
     *     `send_et` / `U2.click` 这类词，而它自己不是实现。
     *
     * 拆成「给一个目录」的纯函数，好处是扫描器本身能用临时目录自检
     * （证明它既真的能认出实现、也真的能抓到违禁原语，而不是永远返回空）。
     */
    private fun providerImplementationFiles(dir: File): List<File> =
        dir.listFiles { f -> f.isFile && f.name.endsWith(".kt") }
            ?.filter { f -> f.name != "IvyThreadNavigator.kt" && f.name != "IvyInboundRunner.kt" }
            ?.filter { f -> isProviderImplementation(f.readText()) }
            ?.sortedBy { it.name }
            ?: emptyList()

    /** 一个文件里出现的违禁原语（空 = 干净） */
    private fun providerViolations(f: File): List<String> {
        val text = f.readText()
        return forbiddenProviderPrimitives.filter { text.contains(it) }.map { "${f.name}: $it" }
    }

    @Test
    fun `provider implementations contain no ui or shell primitives`() {
        val dir = ivySourceDir()
        assumeTrue("找不到 ivy 源码目录，跳过源码扫描", dir != null)
        val offenders = providerImplementationFiles(dir!!).flatMap { providerViolations(it) }
        assertTrue(
            "DetailProvider/Drafter 的实现里不许出现 UI/shell 原语：$offenders",
            offenders.isEmpty(),
        )
    }

    @Test
    fun `provider scan recognises implementations and catches primitives`() {
        // 用临时目录自检扫描器：它必须能认出实现、也必须在出现违禁原语时失败。
        // 不在源码目录里造文件（那会干扰真实构建），扫的是同一份逻辑。
        val tmp = File(System.getProperty("java.io.tmpdir"), "ivy-provider-scan-${System.nanoTime()}")
        assertTrue("临时目录要能建出来", tmp.mkdirs())
        try {
            val clean = File(tmp, "CleanImpl.kt")
            clean.writeText(
                "class CleanImpl : IvyInboundRunner.DetailProvider {\n" +
                    "    override fun detail(rowName: String): String = \"\"\n" +
                    "}\n"
            )
            // 跨行声明 + 违禁原语：既证明跨行也能认出来，也证明原语会被抓到
            val dirty = File(tmp, "DirtyImpl.kt")
            dirty.writeText(
                "object DirtyImpl(\n    private val x: Int,\n) : IvyInboundRunner.Drafter {\n" +
                    "    override fun draft(conv: IvyInboundComposer.Conversation): String? {\n" +
                    "        U2.click(1044, 2257)\n" +
                    "        return null\n" +
                    "    }\n" +
                    "}\n"
            )
            // 只「把接口当参数类型」的文件必须**不**被当成实现
            val user = File(tmp, "UsesAsParam.kt")
            user.writeText(
                "object UsesAsParam {\n" +
                    "    fun runOnce(detail: IvyInboundRunner.DetailProvider) = \"\"\n" +
                    "}\n"
            )
            // 导航器：即使它是实现，也必须因文件名被排除
            val navigator = File(tmp, "IvyThreadNavigator.kt")
            navigator.writeText(
                "open class IvyThreadNavigator(\n) : IvyInboundRunner.DetailProvider {\n" +
                    "    override fun detail(rowName: String): String = \"\"\n" +
                    "}\n"
            )
            // 接口宿主本身：也是「有接口名 + 有 override fun detail」，必须排除
            val host = File(tmp, "IvyInboundRunner.kt")
            host.writeText(
                "object IvyInboundRunner {\n" +
                    "    fun interface DetailProvider { fun detail(rowName: String): String }\n" +
                    "    fun runOnce(detail: DetailProvider) = \"\"\n" +
                    "    // 文档里会出现 send_et / U2.click 这类词，但这不是实现\n" +
                    "    override fun toString(): String = \"\"\n" +
                    "}\n"
            )

            val found = providerImplementationFiles(tmp).map { it.name }
            assertEquals(
                "只应认出真正的实现（跨行声明也算），且排除导航器",
                listOf("CleanImpl.kt", "DirtyImpl.kt"),
                found,
            )
            assertTrue("干净实现不该报问题", providerViolations(clean).isEmpty())
            assertTrue("违禁原语必须被抓到", providerViolations(dirty).isNotEmpty())
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `thread navigator is excluded from the provider scan`() {
        // IvyThreadNavigator 实现了 DetailProvider 且合法地含 U2.click 一类原语，
        // 所以它**必须**被排除；否则这条扫描会和它的专属白名单测试互相矛盾。
        val dir = ivySourceDir()
        assumeTrue("找不到 ivy 源码目录，跳过", dir != null)
        assertTrue(
            "IvyThreadNavigator.kt 必须被排除在 provider 扫描之外",
            providerImplementationFiles(dir!!).none { it.name == "IvyThreadNavigator.kt" },
        )
        // 而它确实是一个实现（证明「排除」这件事有意义，不是空转）
        val nav = findSource("app/src/main/java/com/love/soulmate/ivy/IvyThreadNavigator.kt")
            ?: findSource("src/main/java/com/love/soulmate/ivy/IvyThreadNavigator.kt")
        assumeTrue("找不到 IvyThreadNavigator.kt，跳过", nav != null)
        assertTrue(
            "前提：IvyThreadNavigator 确实实现了 DetailProvider（否则「排除」毫无意义）",
            isProviderImplementation(nav!!.readText()),
        )
        assertTrue(
            "前提：它确实含被禁原语（所以必须排除）",
            forbiddenProviderPrimitives.any { nav.readText().contains(it) },
        )
    }
}
