package com.love.soulmate.ivy

import com.love.soulmate.ivy.IvyInboundPolicy.Decision
import com.love.soulmate.ivy.IvyInboundPolicy.IvyInboundInput
import com.love.soulmate.ivy.IvyInboundPolicy.Reason
import com.love.soulmate.ivy.IvyInboundPolicy.Side
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [IvyInboundPolicy] 的 JVM 用例。全部是纯函数调用：
 * 不连手机、不开无障碍、不请求模型、不写文件。
 *
 * 覆盖三类东西：
 *   1. 每一条 reason 单独命中（含优先级互相冲突时的先后）；
 *   2. 微信 / 联系方式信号这一类「不能自动化碰」的分支；
 *   3. 未知字段（空名、来源不明、历史读失败、额度负数）不会被误放行，
 *      以及「全部合规」也只能拿到 DRY_LOG_ONLY —— 本期绝不允许 SEND。
 */
class IvyInboundPolicyTest {

    /** 一条「全部合规」的基准输入，各用例只改自己关心的那一项 */
    private fun ok(
        rowName: String = "林小满",
        identityOk: Boolean = true,
        opened: Boolean = true,
        lastSide: Side = Side.HER,
        lastText: String = "刚下班，好累",
        historyCount: Int = 12,
        contactSignal: Boolean = false,
        nightMuted: Boolean = false,
        quotaLeft: Int = 5,
        alreadyRepliedThisMsg: Boolean = false,
    ) = IvyInboundInput(
        rowName = rowName,
        identityOk = identityOk,
        opened = opened,
        lastSide = lastSide,
        lastText = lastText,
        historyCount = historyCount,
        contactSignal = contactSignal,
        nightMuted = nightMuted,
        quotaLeft = quotaLeft,
        alreadyRepliedThisMsg = alreadyRepliedThisMsg,
    )

    private fun assertSkip(reason: Reason, input: IvyInboundInput) {
        val v = IvyInboundPolicy.decide(input)
        assertEquals("reason 应为 $reason（实际 ${v.reason}）", reason, v.reason)
        assertEquals(Decision.SKIP, v.decision)
        assertTrue("SKIP 不能是 dry-run", !v.isDryRunOnly)
    }

    // ---------- ① 全合规：只能 dry-run ----------

    @Test
    fun `all conditions met yields DRY_LOG_ONLY and never sends`() {
        val v = IvyInboundPolicy.decide(ok())
        assertEquals(Decision.DRY_LOG_ONLY, v.decision)
        assertEquals(Reason.DRY_RUN_ONLY, v.reason)
        assertTrue(v.isDryRunOnly)
        // 本期枚举里根本没有 SEND：任何 Decision 只可能是这两个值之一。
        assertEquals(
            setOf(Decision.SKIP, Decision.DRY_LOG_ONLY),
            Decision.values().toSet(),
        )
    }

    // ---------- ② 身份未知 / 空名 ----------

    @Test
    fun `identity_unknown when identity flag is false`() {
        assertSkip(Reason.IDENTITY_UNKNOWN, ok(identityOk = false))
    }

    @Test
    fun `identity_unknown when row name is blank`() {
        assertSkip(Reason.IDENTITY_UNKNOWN, ok(rowName = ""))
        assertSkip(Reason.IDENTITY_UNKNOWN, ok(rowName = "   "))
    }

    /** 身份和「没打开」同时不满足 → 身份优先（先判事实层） */
    @Test
    fun `identity_unknown outranks open_unconfirmed`() {
        assertSkip(Reason.IDENTITY_UNKNOWN, ok(identityOk = false, opened = false))
    }

    // ---------- ③ 会话未确认打开 ----------

    @Test
    fun `open_unconfirmed when session is not confirmed open`() {
        assertSkip(Reason.OPEN_UNCONFIRMED, ok(opened = false))
    }

    /** 没打开 + 历史也没有 → 仍然是 open_unconfirmed 优先 */
    @Test
    fun `open_unconfirmed outranks history_missing`() {
        assertSkip(Reason.OPEN_UNCONFIRMED, ok(opened = false, historyCount = 0, lastText = ""))
    }

    // ---------- ④ 历史缺失 / lastText 空 ----------

    @Test
    fun `history_missing when history count is zero or negative`() {
        assertSkip(Reason.HISTORY_MISSING, ok(historyCount = 0))
        assertSkip(Reason.HISTORY_MISSING, ok(historyCount = -1))
    }

    @Test
    fun `history_missing when last text is blank`() {
        assertSkip(Reason.HISTORY_MISSING, ok(lastText = ""))
        assertSkip(Reason.HISTORY_MISSING, ok(lastText = "  \n "))
    }

    // ---------- ⑤ lastSide 非 her → not_inbound ----------

    @Test
    fun `not_inbound when last message is mine`() {
        assertSkip(Reason.NOT_INBOUND, ok(lastSide = Side.ME))
    }

    /** 来源读不出来（未知字段）→ 按「不是她」处理，宁可漏不可错 */
    @Test
    fun `unknown side is treated as not_inbound rather than inbound`() {
        assertSkip(Reason.NOT_INBOUND, ok(lastSide = Side.UNKNOWN))
    }

    /** 「我发的」比夜间静音/额度更早判：事实层先排除，不该报静音 */
    @Test
    fun `not_inbound outranks night_muted and quota`() {
        assertSkip(Reason.NOT_INBOUND, ok(lastSide = Side.ME, nightMuted = true, quotaLeft = 0))
    }

    // ---------- ⑥ 联系信号 / 微信 ----------

    @Test
    fun `contact_requested for a generic contact signal`() {
        assertSkip(Reason.CONTACT_REQUESTED, ok(contactSignal = true))
    }

    /** 微信场景：她要加微信 → 不自动处理，交给人 */
    @Test
    fun `wechat contact request is skipped for human handling`() {
        assertSkip(
            Reason.CONTACT_REQUESTED,
            ok(lastText = "加个微信吧 my_wechat_id", contactSignal = true),
        )
    }

    /** 联系信号比静音/额度/重复都优先 */
    @Test
    fun `contact_requested outranks night_muted quota and dup`() {
        assertSkip(
            Reason.CONTACT_REQUESTED,
            ok(contactSignal = true, nightMuted = true, quotaLeft = 0, alreadyRepliedThisMsg = true),
        )
    }

    // ---------- ⑦ 夜间静音 ----------

    @Test
    fun `night_muted when muted`() {
        assertSkip(Reason.NIGHT_MUTED, ok(nightMuted = true))
    }

    @Test
    fun `night_muted outranks quota and dup`() {
        assertSkip(
            Reason.NIGHT_MUTED,
            ok(nightMuted = true, quotaLeft = 0, alreadyRepliedThisMsg = true),
        )
    }

    // ---------- ⑧ 额度 ----------

    @Test
    fun `quota when quota is zero or negative`() {
        assertSkip(Reason.QUOTA, ok(quotaLeft = 0))
        assertSkip(Reason.QUOTA, ok(quotaLeft = -3))
    }

    @Test
    fun `quota outranks dup`() {
        assertSkip(Reason.QUOTA, ok(quotaLeft = 0, alreadyRepliedThisMsg = true))
    }

    // ---------- ⑨ 重复 ----------

    @Test
    fun `dup when this message was already handled`() {
        assertSkip(Reason.DUP, ok(alreadyRepliedThisMsg = true))
    }

    // ---------- 未知字段 / 边界 ----------

    /** 默认 Input 全是「什么都没读到」→ 必须 SKIP，不能被当成合规放行 */
    @Test
    fun `default input is never dry-run`() {
        val v = IvyInboundPolicy.decide(IvyInboundInput())
        assertEquals(Decision.SKIP, v.decision)
        assertEquals(Reason.IDENTITY_UNKNOWN, v.reason)
    }

    /** 只有额度 > 0 这一项「看起来够」不够，其它缺一项都不行 */
    @Test
    fun `quota alone does not make it eligible`() {
        assertSkip(Reason.IDENTITY_UNKNOWN, IvyInboundInput(quotaLeft = 99))
    }

    /** 合规判定必须逐项敏感：任意一项拦住它，就不能是 DRY_LOG_ONLY */
    @Test
    fun `every policy field can independently block dry run`() {
        val blockers = listOf(
            ok(identityOk = false),
            ok(rowName = ""),
            ok(opened = false),
            ok(lastSide = Side.ME),
            ok(lastSide = Side.UNKNOWN),
            ok(historyCount = 0),
            ok(lastText = ""),
            ok(contactSignal = true),
            ok(nightMuted = true),
            ok(quotaLeft = 0),
            ok(alreadyRepliedThisMsg = true),
        )
        blockers.forEach { input ->
            val v = IvyInboundPolicy.decide(input)
            assertEquals("不该放行：$input", Decision.SKIP, v.decision)
            assertNotEquals(Reason.DRY_RUN_ONLY, v.reason)
        }
    }

    /** 纯函数：同样的输入调两次结果一样（不依赖时间/顺序/全局状态） */
    @Test
    fun `decide is pure and repeatable`() {
        val input = ok()
        val a = IvyInboundPolicy.decide(input)
        val b = IvyInboundPolicy.decide(input)
        assertEquals(a, b)
        // 结论对象本身也不带「已发送」这种可变语义字段
        assertEquals(a.decision, b.decision)
    }

    /** reason 码就是日志里约定的字符串，别改 */
    @Test
    fun `reason codes are the documented ones`() {
        assertEquals("identity_unknown", Reason.IDENTITY_UNKNOWN.code)
        assertEquals("open_unconfirmed", Reason.OPEN_UNCONFIRMED.code)
        assertEquals("history_missing", Reason.HISTORY_MISSING.code)
        assertEquals("not_inbound", Reason.NOT_INBOUND.code)
        assertEquals("contact_requested", Reason.CONTACT_REQUESTED.code)
        assertEquals("night_muted", Reason.NIGHT_MUTED.code)
        assertEquals("quota", Reason.QUOTA.code)
        assertEquals("dup", Reason.DUP.code)
        assertEquals("dry_run_only", Reason.DRY_RUN_ONLY.code)
        // 管线级三条
        assertEquals("not_replyable", Reason.NOT_REPLYABLE.code)
        assertEquals("draft_empty", Reason.DRAFT_EMPTY.code)
        assertEquals("voice_lint", Reason.VOICE_LINT.code)
        // ★ F8（2026-11-28）：history_missing 的三个细分
        assertEquals("list_missing", Reason.LIST_MISSING.code)
        assertEquals("detail_unparsable", Reason.DETAIL_UNPARSABLE.code)
        assertEquals("history_untrusted", Reason.HISTORY_UNTRUSTED.code)
    }

    /**
     * 枚举顺序：已有值的顺序**一位都不能动**（日志 grep 与既有排查习惯都按它），
     * 新增值只能追加在末尾。
     */
    @Test
    fun `reason enum order is append only`() {
        val codes = Reason.values().map { it.code }
        assertEquals(
            listOf(
                "identity_unknown", "open_unconfirmed", "history_missing", "not_inbound",
                "contact_requested", "night_muted", "quota", "dup", "dry_run_only",
                "not_replyable", "draft_empty", "voice_lint",
                "list_missing", "detail_unparsable", "history_untrusted",
            ),
            codes,
        )
        // history_missing 本身仍然存在（不删，兼容历史日志）
        assertTrue(codes.contains("history_missing"))
    }

    /** 策略自己只用前面那 9 个：三个细分是**管线级**结论，策略永远不会返回 */
    @Test
    fun `policy never returns the pipeline-only reasons`() {
        val pipelineOnly = setOf(
            Reason.NOT_REPLYABLE, Reason.DRAFT_EMPTY, Reason.VOICE_LINT,
            Reason.LIST_MISSING, Reason.DETAIL_UNPARSABLE, Reason.HISTORY_UNTRUSTED,
        )
        val inputs = listOf(
            ok(),
            ok(identityOk = false), ok(opened = false), ok(historyCount = 0),
            ok(lastText = ""), ok(lastSide = Side.ME), ok(contactSignal = true),
            ok(nightMuted = true), ok(quotaLeft = 0), ok(alreadyRepliedThisMsg = true),
        )
        for (input in inputs) {
            assertTrue(
                "策略不该返回管线级 reason：${IvyInboundPolicy.decide(input)}",
                IvyInboundPolicy.decide(input).reason !in pipelineOnly,
            )
        }
    }
}
