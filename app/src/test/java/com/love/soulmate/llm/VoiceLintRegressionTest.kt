package com.love.soulmate.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [VoiceLint] 的回归用例 —— **只覆盖 R16（全局重复）与 R17（「我/刚」开头）及其边界**。
 *
 * ── 为什么是这两条 ──
 * 审计与三轮复测（`reply-audit2.md` / `reply-compare.md`）里改动最多、最容易回退的
 * 就是这两条：
 *   · R16 在第二轮被拆成「同一个人 7 天」和「24h 群发」两路，第三轮又去掉了
 *     跨 peer 的编辑距离（否则「你做什么工作」这类事实性回答会被当重复拦掉）；
 *   · R17 在第三轮把「刚」并进「我」，且判定范围是「最近 3 条里 ≥2 条」。
 * 这些阈值只要有人改，判定结果就会悄悄变，所以这里把口径钉死。
 *
 * ── 测试的边界（刻意保持窄）──
 * 只调 [VoiceLint] 的公开纯函数：不碰 Context、不碰 SharedPreferences、不读系统时钟
 * （`now` 一律传固定常量 [T0]）、不连手机、不请求模型、不写文件、不构建。
 * 所有文本都是**机械合成的短串**（「周末去爬山」这类无主占位句），
 * 不含任何真实聊天内容或个人信息。
 */
class VoiceLintRegressionTest {

    // ---------- 固定时钟与合成语料 ----------

    private companion object {
        /** 固定时钟（约 2025-10-09T08:53:20Z）。**绝不取系统时间**，见文件头说明 */
        const val T0 = 1_760_000_000_000L

        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR

        /** 当前会话的对方（R16 的「同一个人」用它比对） */
        const val PEER = "peer-me"

        /** 合成候选文本，5 字、无标点、无空格，除被测规则外不触发任何规则 */
        const val TEXT = "周末去爬山"

        /** 以「我」开头的合成候选，6 字，避开 R12 的解释句首与 R15 的近似 */
        const val MINE_TEXT = "我这边有点事"

        /** 以「刚」开头的合成候选，4 字；「刚看到」才是 R12 的解释句首，这里不是 */
        const val GANG_TEXT = "刚想起来"
    }

    /** 一条「已发记录」，用**相对现在多久以前**描述，避免在用例里手写时间戳 */
    private fun sent(peer: String, text: String, ageMs: Long) =
        VoiceLint.SentRecord(peer = peer, text = text, at = T0 - ageMs)

    /** 上下文：R16/R17 只需要 peer / mine / recentSent 三项，其余保持默认空 */
    private fun contextOf(
        peer: String = PEER,
        mine: List<String> = emptyList(),
        recentSent: List<VoiceLint.SentRecord> = emptyList(),
    ) = VoiceLint.Ctx(peer = peer, mine = mine, recentSent = recentSent)

    /** 跑一次判定：固定时钟，默认按「回复」口径（strictStructure = true） */
    private fun lint(
        text: String,
        ctx: VoiceLint.Ctx,
        strictStructure: Boolean = true,
    ): List<VoiceLint.Violation> =
        VoiceLint.checkReply(text = text, ctx = ctx, now = T0, strictStructure = strictStructure)

    private fun ids(vs: List<VoiceLint.Violation>): List<String> = vs.map { it.id }

    /** 断言「只命中这一条规则」，并核对它的级别 */
    private fun assertOnly(id: String, level: VoiceLint.Level, vs: List<VoiceLint.Violation>) {
        assertEquals("应只命中 $id（实际命中 ${ids(vs)}）", listOf(id), ids(vs))
        assertEquals("$id 的级别", level, vs.first().level)
    }

    // ================================================================
    // ⓪ 阈值口径：这些数字就是规则本身，改一个就等于改规则
    // ================================================================

    @Test
    fun `thresholds are pinned`() {
        assertEquals("归一化后编辑距离 ≤2 算高度相似", 2, VoiceLint.SIMILAR_DISTANCE)

        // 同一个人：7 天
        assertEquals(7 * DAY, VoiceLint.DUP_SAME_PEER_MS)
        assertEquals(604_800_000L, VoiceLint.DUP_SAME_PEER_MS)

        // 群发：24 小时
        assertEquals(24 * HOUR, VoiceLint.DUP_ANY_PEER_MS)
        assertEquals(86_400_000L, VoiceLint.DUP_ANY_PEER_MS)

        // 群发门槛：24h 内一字不差发给 ≥3 个「其他人」
        assertEquals(3, VoiceLint.MASS_SEND_MIN_PEERS)

        // R17：最近 3 条里 ≥2 条以「我/刚」开头
        assertEquals(3, VoiceLint.HEAD_LOOKBACK)
        assertEquals(2, VoiceLint.HEAD_REPEAT)
    }

    // ================================================================
    // ① R16 同一个人的 7 天窗口
    // ================================================================

    /** 7 天内给她发过一字不差的一句 → 拦，且是硬性。 */
    @Test
    fun `same peer exact text within 7 days is R16 hard`() {
        val vs = lint(TEXT, contextOf(recentSent = listOf(sent(PEER, TEXT, HOUR))))
        assertOnly("R16", VoiceLint.Level.HARD, vs)
        assertTrue(
            "提示语应指明是「同一个人 7 天内」（实际：${vs.first().label}）",
            vs.first().label.contains("7 天内已经发给过她了"),
        )
    }

    /** 窗口是**闭**的：正好 7 天整仍算重复（`age > DUP_SAME_PEER_MS` 才跳过）。 */
    @Test
    fun `same peer is a hit at exactly 7 days`() {
        val vs = lint(TEXT, contextOf(recentSent = listOf(sent(PEER, TEXT, 7 * DAY))))
        assertOnly("R16", VoiceLint.Level.HARD, vs)
    }

    /** 超过 7 天 1 毫秒就出窗口 → 放行。 */
    @Test
    fun `same peer is clean at 7 days plus one milli`() {
        val vs = lint(TEXT, contextOf(recentSent = listOf(sent(PEER, TEXT, 7 * DAY + 1))))
        assertTrue("7 天 1 毫秒前的记录应已出窗（实际命中 ${ids(vs)}）", vs.isEmpty())
    }

    /** 7 天内**近似**（编辑距离 ≤2）也算重复：换两个字仍拦。 */
    @Test
    fun `same peer near duplicate within distance 2 is R16`() {
        // "周末去游泳" 与 "周末去爬山" 距离恰为 2（爬→游、山→泳）
        val vs = lint(TEXT, contextOf(recentSent = listOf(sent(PEER, "周末去游泳", HOUR))))
        assertOnly("R16", VoiceLint.Level.HARD, vs)
    }

    /** 超过距离 2 就**不算**重复：同一人的 7 天窗口只到 2。 */
    @Test
    fun `same peer beyond distance 2 is clean`() {
        // "今天去看电影" 与 "周末去爬山" 距离 5，远在阈值外
        val vs = lint(TEXT, contextOf(recentSent = listOf(sent(PEER, "今天去看电影", HOUR))))
        assertTrue("距离 5 不应算重复（实际命中 ${ids(vs)}）", vs.isEmpty())
    }

    /** 比对走 [VoiceLint.norm]：空格和标点不影响「同一句」的认定。 */
    @Test
    fun `same peer comparison ignores spaces and punctuation`() {
        val vs = lint(TEXT, contextOf(recentSent = listOf(sent(PEER, "周末 去爬山~", HOUR))))
        assertOnly("R16", VoiceLint.Level.HARD, vs)
    }

    /** 当前 peer 为空时不做「同一个人」判定（生产里 peer 一定有值，这里是防御口径）。 */
    @Test
    fun `same peer check needs a non blank peer`() {
        val vs = lint(TEXT, contextOf(peer = "", recentSent = listOf(sent("", TEXT, HOUR))))
        assertTrue("peer 为空不应判 R16（实际命中 ${ids(vs)}）", vs.isEmpty())
    }

    // ================================================================
    // ② R16 24h 群发：只认「一字不差」，且要 ≥3 个其他人
    // ================================================================

    /** 24h 内同一句发给 3 个不同的人 → 拦。 */
    @Test
    fun `three distinct peers within 24h is R16`() {
        val recent = listOf(
            sent("peer-a", TEXT, 1 * HOUR),
            sent("peer-b", TEXT, 2 * HOUR),
            sent("peer-c", TEXT, 3 * HOUR),
        )
        val vs = lint(TEXT, contextOf(recentSent = recent))
        assertOnly("R16", VoiceLint.Level.HARD, vs)
        assertTrue(
            "提示语应指明是 24h 内群发 3 个人（实际：${vs.first().label}）",
            vs.first().label.contains("24 小时内已经一字不差地发给 3 个人"),
        )
    }

    /** 只有 2 个其他人 → 不到 `MASS_SEND_MIN_PEERS`，放行。 */
    @Test
    fun `two distinct peers is not mass send`() {
        val recent = listOf(
            sent("peer-a", TEXT, 1 * HOUR),
            sent("peer-b", TEXT, 2 * HOUR),
        )
        val vs = lint(TEXT, contextOf(recentSent = recent))
        assertTrue("2 个人不到群发门槛（实际命中 ${ids(vs)}）", vs.isEmpty())
    }

    /** 第 3 个人在 25 小时前：出 24h 群发窗口，只剩 2 个 → 放行。 */
    @Test
    fun `third peer outside 24h is not counted`() {
        val recent = listOf(
            sent("peer-a", TEXT, 1 * HOUR),
            sent("peer-b", TEXT, 2 * HOUR),
            sent("peer-c", TEXT, 25 * HOUR),   // 仍在 7 天内，但出了 24h 群发窗口
        )
        val vs = lint(TEXT, contextOf(recentSent = recent))
        assertTrue("24h 外的记录不计入群发（实际命中 ${ids(vs)}）", vs.isEmpty())
    }

    /** 群发窗口也是**闭**的：正好 24 小时整仍然计入（`age <= DUP_ANY_PEER_MS`）。 */
    @Test
    fun `peer at exactly 24h is counted`() {
        val recent = listOf(
            sent("peer-a", TEXT, 1 * HOUR),
            sent("peer-b", TEXT, 2 * HOUR),
            sent("peer-c", TEXT, 24 * HOUR),
        )
        val vs = lint(TEXT, contextOf(recentSent = recent))
        assertOnly("R16", VoiceLint.Level.HARD, vs)
    }

    /** 24 小时 1 毫秒前就出窗 → 只剩 2 个 → 放行。 */
    @Test
    fun `peer at 24h plus one milli is not counted`() {
        val recent = listOf(
            sent("peer-a", TEXT, 1 * HOUR),
            sent("peer-b", TEXT, 2 * HOUR),
            sent("peer-c", TEXT, 24 * HOUR + 1),
        )
        val vs = lint(TEXT, contextOf(recentSent = recent))
        assertTrue("24h 1 毫秒前不算群发（实际命中 ${ids(vs)}）", vs.isEmpty())
    }

    /**
     * 跨 peer 只认**一字不差**（第三轮改动）：3 个人收到的是加了「呀」的近似句，
     * 候选是标准句 → 不构成群发。若有人把编辑距离加回跨 peer 分支，这条会红。
     */
    @Test
    fun `cross peer needs identical text not a near duplicate`() {
        val recent = listOf(
            sent("peer-a", "周末去爬山呀", 1 * HOUR),
            sent("peer-b", "周末去爬山呀", 2 * HOUR),
            sent("peer-c", "周末去爬山呀", 3 * HOUR),
        )
        val vs = lint(TEXT, contextOf(recentSent = recent))
        assertTrue("跨 peer 不接受近似匹配（实际命中 ${ids(vs)}）", vs.isEmpty())
    }

    /** peer 名为空的记录不参与计数：2 个真人 + 3 条空名 ≠ 群发。 */
    @Test
    fun `blank peer records are not counted as mass send`() {
        val recent = listOf(
            sent("peer-a", TEXT, 1 * HOUR),
            sent("peer-b", TEXT, 2 * HOUR),
            sent("", TEXT, 3 * HOUR),
            sent("", TEXT, 4 * HOUR),
            sent("", TEXT, 5 * HOUR),
        )
        val vs = lint(TEXT, contextOf(recentSent = recent))
        assertTrue("空 peer 的记录不计入群发（实际命中 ${ids(vs)}）", vs.isEmpty())
    }

    /** 未来时间戳（`age < 0`）一律跳过：3 个未来记录也拦不住。 */
    @Test
    fun `future timestamps are ignored`() {
        val future = T0 + 1
        val recent = listOf(
            VoiceLint.SentRecord("peer-a", TEXT, future),
            VoiceLint.SentRecord("peer-b", TEXT, future),
            VoiceLint.SentRecord("peer-c", TEXT, future),
        )
        val vs = lint(TEXT, contextOf(recentSent = recent))
        assertTrue("未来时间戳不应参与判定（实际命中 ${ids(vs)}）", vs.isEmpty())
    }

    /** 同一个人命中 + 群发命中同时成立时，只产出**一条** R16，且优先报「同一个人」。 */
    @Test
    fun `same peer and mass send together yield a single violation`() {
        val recent = listOf(
            sent(PEER, TEXT, 1 * HOUR),        // 同一个人：先出现，先定位
            sent("peer-a", TEXT, 1 * HOUR),
            sent("peer-b", TEXT, 2 * HOUR),
            sent("peer-c", TEXT, 3 * HOUR),
        )
        val vs = lint(TEXT, contextOf(recentSent = recent))
        assertOnly("R16", VoiceLint.Level.HARD, vs)
        assertTrue(
            "两条都成立时应报「同一个人」（实际：${vs.first().label}）",
            vs.first().label.contains("7 天内已经发给过她了"),
        )
    }

    /** 记录顺序换了（群发记录在前、同一个人在后）也只出一条 R16，不会重复计数。 */
    @Test
    fun `record order never produces two violations`() {
        val recent = listOf(
            sent("peer-a", TEXT, 1 * HOUR),
            sent("peer-b", TEXT, 2 * HOUR),
            sent("peer-c", TEXT, 3 * HOUR),
            sent(PEER, TEXT, 4 * HOUR),
        )
        val vs = lint(TEXT, contextOf(recentSent = recent))
        assertEquals("R16 最多一条（实际命中 ${ids(vs)}）", listOf("R16"), ids(vs))
        assertEquals(VoiceLint.Level.HARD, vs.first().level)
    }

    /**
     * R16 是**硬性**规则，且在 `strictStructure = false`（评论）分支之前判定
     * —— 评论不会因为放宽了结构类规则就漏掉重复检查。
     */
    @Test
    fun `R16 also applies in comment mode`() {
        val ctx = contextOf(recentSent = listOf(sent(PEER, TEXT, HOUR)))
        val vs = lint(TEXT, ctx, strictStructure = false)
        assertOnly("R16", VoiceLint.Level.HARD, vs)
    }

    /** 空串在 R1 就短路，不会走到 R16/R17。 */
    @Test
    fun `empty text short circuits to R1`() {
        val vs = lint("", contextOf(recentSent = listOf(sent(PEER, "", HOUR))))
        assertOnly("R1", VoiceLint.Level.HARD, vs)
    }

    // ================================================================
    // ③ R17「我/刚」开头：最近 3 条里 ≥2 条，且只提示不否决
    // ================================================================

    /** 最近 3 条里 2 条以「我」开头 + 这条又想以「我」开头 → 软性提示。 */
    @Test
    fun `two of the last three wo heads yields soft R17`() {
        val ctx = contextOf(mine = listOf("我先忙了", "我刚到家", "回头说"))
        val vs = lint(MINE_TEXT, ctx)
        assertOnly("R17", VoiceLint.Level.SOFT, vs)
        assertTrue(
            "提示语应带出「最近 3 条里 2 条」（实际：${vs.first().label}）",
            vs.first().label.contains("你最近 3 条里已经有 2 条"),
        )
    }

    /** 只有 1 条 → 不到 `HEAD_REPEAT`，不提示。 */
    @Test
    fun `one of the last three is not enough`() {
        val ctx = contextOf(mine = listOf("我先忙了", "回头说", "晚点聊"))
        val vs = lint(MINE_TEXT, ctx)
        assertTrue("1 条不到门槛（实际命中 ${ids(vs)}）", vs.isEmpty())
    }

    /** 3 条全是 → 仍然只提示一条，而且提示里的计数跟着走。 */
    @Test
    fun `three of the last three also yields R17`() {
        val ctx = contextOf(mine = listOf("我先忙了", "我刚到家", "我刚吃完"))
        val vs = lint(MINE_TEXT, ctx)
        assertOnly("R17", VoiceLint.Level.SOFT, vs)
        assertTrue(
            "提示语应带出「3 条」（实际：${vs.first().label}）",
            vs.first().label.contains("你最近 3 条里已经有 3 条"),
        )
    }

    /** 这条不以「我/刚」开头 → 即使前面全是「我」开头也不提示。 */
    @Test
    fun `candidate not starting with wo or gang is clean`() {
        val ctx = contextOf(mine = listOf("我先忙了", "我刚到家", "回头说"))
        val vs = lint("这边有点忙", ctx)
        assertTrue("开头不是「我/刚」就不该提示（实际命中 ${ids(vs)}）", vs.isEmpty())
    }

    /** 「刚」和「我」一起算：两条「刚」开头同样触发。 */
    @Test
    fun `gang counts the same as wo`() {
        val ctx = contextOf(mine = listOf("刚到家", "我刚吃完", "回头说"))
        val vs = lint(GANG_TEXT, ctx)
        assertOnly("R17", VoiceLint.Level.SOFT, vs)
    }

    /** 往回只看 3 条：更早的「我/刚」开头不进窗口。 */
    @Test
    fun `heads older than the last three do not count`() {
        // 前两条刻意选得和候选差别足够大，免得顺带命中 R15 的「太像了」而干扰断言
        val ctx = contextOf(mine = listOf("我早上出门了", "我先忙了", "回头说", "晚点聊", "明儿说"))
        // takeLast(3) = ["回头说", "晚点聊", "明儿说"] → 0 条「我/刚」开头
        val vs = lint(MINE_TEXT, ctx)
        assertTrue("窗口外的开头不计入（实际命中 ${ids(vs)}）", vs.isEmpty())
    }

    /** 没有历史（新会话）→ 不可能提示。 */
    @Test
    fun `empty mine never yields R17`() {
        val vs = lint(MINE_TEXT, contextOf(mine = emptyList()))
        assertTrue("无历史不应提示（实际命中 ${ids(vs)}）", vs.isEmpty())
    }

    /** 评论口径（strictStructure = false）不跑 R17：软性结构类规则只服务于回复候选。 */
    @Test
    fun `comment mode suppresses R17`() {
        val ctx = contextOf(mine = listOf("我先忙了", "我刚到家", "回头说"))
        val vs = lint(MINE_TEXT, ctx, strictStructure = false)
        assertTrue("评论口径不该跑 R17（实际命中 ${ids(vs)}）", vs.isEmpty())
    }

    // ================================================================
    // ④ 级别（severity）与公开 API 的一致性
    // ================================================================

    /** [VoiceLint.Violation] 默认就是硬性：只有显式写 SOFT 的才是软性。 */
    @Test
    fun `violation level defaults to hard`() {
        assertEquals(VoiceLint.Level.HARD, VoiceLint.Violation("R9", "书面语").level)

        // 真实的硬性命中（R9「非常」）也必须是 HARD
        val vs = lint("非常开心", contextOf())
        assertOnly("R9", VoiceLint.Level.HARD, vs)
    }

    /** 编号与级别的映射只有一处（`SOFT_IDS`），R16 硬、R17 软。 */
    @Test
    fun `soft and hard rule ids are consistent`() {
        assertTrue(VoiceLint.isSoft("R17"))
        assertTrue(VoiceLint.isSoft("R18"))
        assertTrue(VoiceLint.isSoft("R19"))
        assertFalse("R16 是硬性规则", VoiceLint.isSoft("R16"))
        assertFalse(VoiceLint.isSoft("R1"))

        assertEquals(listOf("R17", "R18", "R19"), VoiceLint.SOFT_RULE_IDS)
        assertEquals(20, VoiceLint.RULE_IDS.size)
        assertEquals("17 硬 + 3 软", 17, VoiceLint.HARD_RULE_IDS.size)
        assertTrue(VoiceLint.HARD_RULE_IDS.contains("R16"))
        assertFalse(VoiceLint.HARD_RULE_IDS.contains("R17"))
    }

    /** [VoiceLint.hardOf] / [VoiceLint.softOf] 能正确切开一条 R17。 */
    @Test
    fun `hardOf and softOf split the R17 violation`() {
        val ctx = contextOf(mine = listOf("我先忙了", "我刚到家", "回头说"))
        val vs = lint(MINE_TEXT, ctx)
        assertTrue("R17 不算硬性违规", VoiceLint.hardOf(vs).isEmpty())
        assertEquals(1, VoiceLint.softOf(vs).size)
    }

    /**
     * 级别差的后果：[VoiceLint.bestOf] 会为了「没有硬性违规」而接受一条软性提示。
     * —— 一条撞了 R16 的候选，永远输给一条只撞 R17 的候选。
     */
    @Test
    fun `bestOf prefers the soft-only candidate over a hard violation`() {
        val hardCase = TEXT to lint(TEXT, contextOf(recentSent = listOf(sent(PEER, TEXT, HOUR))))
        val softCase = MINE_TEXT to lint(
            MINE_TEXT,
            contextOf(mine = listOf("我先忙了", "我刚到家", "回头说")),
        )

        assertEquals(listOf("R16"), ids(hardCase.second))
        assertEquals(listOf("R17"), ids(softCase.second))

        val best = VoiceLint.bestOf(listOf(hardCase, softCase))
        assertNotNull(best)
        assertEquals("应选软性那条", MINE_TEXT, best!!.first)
        assertTrue(VoiceLint.hardOf(best.second).isEmpty())
    }

    /**
     * [VoiceLint.duplicateReason] 与 R16 是同一套口径（发送前的最后一道闸），
     * 这里只核对它在同样的输入下结论一致、且不返回 Violation（因此没有级别）。
     */
    @Test
    fun `duplicateReason agrees with R16 on the same peer window`() {
        val inWindow = listOf(sent(PEER, TEXT, HOUR))
        val r1 = VoiceLint.duplicateReason(PEER, TEXT, inWindow, T0)
        assertNotNull("7 天内应判重复", r1)
        assertTrue("原因应指明同一个人（实际：$r1）", r1!!.contains("7 天内已经发给过她了"))

        // 闭区间：正好 7 天仍算重复
        assertNotNull(VoiceLint.duplicateReason(PEER, TEXT, listOf(sent(PEER, TEXT, 7 * DAY)), T0))
        // 7 天 1 毫秒 → null
        assertNull(
            "出窗后应放行",
            VoiceLint.duplicateReason(PEER, TEXT, listOf(sent(PEER, TEXT, 7 * DAY + 1)), T0),
        )
        // peer 为空 → 不判
        assertNull(VoiceLint.duplicateReason("", TEXT, listOf(sent("", TEXT, HOUR)), T0))
    }

    /** 群发口径同样一致：≥3 个其他人才有原因，2 个人没有。 */
    @Test
    fun `duplicateReason agrees with R16 on mass send`() {
        val three = listOf(
            sent("peer-a", TEXT, 1 * HOUR),
            sent("peer-b", TEXT, 2 * HOUR),
            sent("peer-c", TEXT, 3 * HOUR),
        )
        val r = VoiceLint.duplicateReason(PEER, TEXT, three, T0)
        assertNotNull("3 个人应判群发", r)
        assertTrue("原因应指明群发人数（实际：$r）", r!!.contains("一字不差地发给 3 个人"))

        assertNull(
            "2 个人不到门槛",
            VoiceLint.duplicateReason(PEER, TEXT, three.take(2), T0),
        )
        assertNull(
            "空文本不判重复",
            VoiceLint.duplicateReason(PEER, "  ", three, T0),
        )
    }
}
