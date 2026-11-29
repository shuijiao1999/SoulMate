package com.love.soulmate.ivy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [IvyPortrait.parsePortraitJson] 的纯 JVM 用例（P3，2026-11-28）。
 *
 * ── 这组测试守的是哪一条 ──
 *   「**模型没说**」和「**模型说不是人像**」是两件完全不同的事，而旧代码把它们
 *   变成了同一件：`o.optBoolean("isPortrait", false)` —— 字段缺失时默认 false。
 *   于是一次截断、一次字段名打错、一次模型只回个 `{}`，都会静默变成
 *   `Score(isPortrait=false)`，上游一票淘汰，日志写着「不是人像」。
 *
 *   现在分成三种返回值：
 *     · true  → 有分
 *     · false → 模型**明确**判了没人像（该拒就拒）
 *     · null  → 不知道（缺字段 / 截断 / 垃圾 / 空串）→ 上游报「没有人像分」
 *
 *   [missingIsPortraitYieldsNullNotFalse] 就是这条修复的护栏：谁把
 *   `has("isPortrait")` 那道判断删掉、退回 `optBoolean(..., false)`，这里立刻红。
 *
 * ── 为什么能纯 JVM 跑 ──
 *   [IvyPortrait.parsePortraitJson] 只吃字符串、只用 `org.json`（jvm 依赖，不是 Android
 *   的 stub），不碰 Bitmap / Context / Screenshot。
 */
class IvyPortraitParseTest {

    /** 一份「模型正常答了」的 JSON（和 prompt 里给的样子一致） */
    private fun full(
        isPortrait: String = "true",
        reason: String = "\"清爽自然\"",
    ) = """
        {"isPortrait":$isPortrait,"slim":8,"natural":5,"cute":7,
         "anime":3,"petite":6,"ageGuess":25,"reason":$reason}
    """.trimIndent()

    // ---------- ① 正常 true：要有分，且分是算出来的 ----------

    @Test
    fun `normal true answer yields a scored portrait`() {
        val s = IvyPortrait.parsePortraitJson(full())
        requireNotNull(s)
        assertTrue(s.isPortrait)
        assertEquals(8, s.slim)
        assertEquals(5, s.natural)
        assertEquals(7, s.cute)
        assertEquals(3, s.anime)
        assertEquals(6, s.petite)
        assertEquals(25, s.ageGuess)
        assertEquals("清爽自然", s.reason)
        // 总分必须真的算过（0 说明 computeTotalIvy 没被调用）
        assertEquals(IvyPortrait.computeTotalIvy(8, 5, 7, 3, 6), s.total)
        assertTrue(s.total > 0)
    }

    // ---------- ② 正常 false：模型明确拒绝，保持现状 ----------

    @Test
    fun `explicit false answer is kept as a rejection`() {
        val s = IvyPortrait.parsePortraitJson(
            """{"isPortrait":false,"slim":0,"natural":0,"cute":0,"reason":"纯风景"}"""
        )
        requireNotNull(s)
        assertFalse(s.isPortrait)
        assertEquals("纯风景", s.reason)
        assertEquals(0, s.total)
    }

    @Test
    fun `explicit false with blank reason gets the default wording`() {
        // 模型判了 false 但没写理由 → 补一句给人看的「不是人像」（这一支行为没变）
        val s = IvyPortrait.parsePortraitJson("""{"isPortrait":false,"reason":""}""")
        requireNotNull(s)
        assertFalse(s.isPortrait)
        assertEquals("不是人像", s.reason)
    }

    // ---------- ③ ★ 缺字段：必须是 null，不能是 false ----------

    @Test
    fun `missing isPortrait yields null not false`() {
        // ★ 本组最要紧的一条。旧实现这里会返回 Score(isPortrait=false) → 误杀。
        val s = IvyPortrait.parsePortraitJson(
            """{"slim":8,"natural":5,"cute":7,"reason":"看起来挺瘦"}"""
        )
        assertNull(s)
    }

    @Test
    fun `empty object yields null`() {
        assertNull(IvyPortrait.parsePortraitJson("{}"))
    }

    @Test
    fun `null isPortrait value yields null`() {
        // 模型偶尔真的吐 null
        assertNull(IvyPortrait.parsePortraitJson("""{"isPortrait":null,"reason":"看不清"}"""))
    }

    // ---------- ④ JSON 截断 / 垃圾：null ----------

    @Test
    fun `truncated json yields null`() {
        // 输出被 max_tokens 截断，右括号都没了 → 抠不出 JSON
        assertNull(IvyPortrait.parsePortraitJson("""{"isPortrait":true,"slim":8,"natural":"""))
    }

    @Test
    fun `garbage yields null`() {
        assertNull(IvyPortrait.parsePortraitJson("抱歉，我无法判断这张图。"))
        assertNull(IvyPortrait.parsePortraitJson(""))
        assertNull(IvyPortrait.parsePortraitJson("   "))
    }

    // ---------- ⑤ reason 缺失：仍然有分，reason 是空串 ----------

    @Test
    fun `missing reason still yields a score with blank reason`() {
        val s = IvyPortrait.parsePortraitJson("""{"isPortrait":true,"slim":6,"cute":4}""")
        requireNotNull(s)
        assertTrue(s.isPortrait)
        assertEquals("", s.reason)   // ★ 不是「不是人像」—— 那会误导日志
        assertEquals(6, s.slim)
        assertEquals(4, s.cute)
        assertEquals(0, s.natural)   // 缺的维度按 0，不编
    }

    // ---------- ⑥ 容错：包在 ```json 里 / isPortrait 是字符串 ----------

    @Test
    fun `json wrapped in a fenced code block is still parsed`() {
        val s = IvyPortrait.parsePortraitJson(
            "```json\n" + full() + "\n```"
        )
        requireNotNull(s)
        assertTrue(s.isPortrait)
    }

    @Test
    fun `string boolean is tolerated`() {
        // 有些模型把布尔写成字符串
        val t = IvyPortrait.parsePortraitJson("""{"isPortrait":"true","slim":7}""")
        requireNotNull(t)
        assertTrue(t.isPortrait)

        val f = IvyPortrait.parsePortraitJson("""{"isPortrait":"false","reason":"没人"}""")
        requireNotNull(f)
        assertFalse(f.isPortrait)
    }

    @Test
    fun `scores are clamped into 0 to 10 and absurd age is dropped`() {
        val s = IvyPortrait.parsePortraitJson(
            """{"isPortrait":true,"slim":99,"natural":-3,"cute":10,"ageGuess":200}"""
        )
        requireNotNull(s)
        assertEquals(10, s.slim)
        assertEquals(0, s.natural)
        assertEquals(10, s.cute)
        assertEquals(0, s.ageGuess)   // 200 不在 1..99，按「没猜」
    }

    // ---------- ⑦ 公开入口 parseScoreIvy 必须和它一致 ----------

    @Test
    fun `public parseScoreIvy delegates to parsePortraitJson`() {
        // ★ 防止两条路走偏：parseScoreIvy 是既有公开 API，
        //   本次修复把逻辑搬到 parsePortraitJson，两者必须给出同一结论。
        assertNull(IvyPortrait.parseScoreIvy("""{"slim":8}"""))
        val a = IvyPortrait.parseScoreIvy(full())
        val b = IvyPortrait.parsePortraitJson(full())
        requireNotNull(a)
        requireNotNull(b)
        assertEquals(b, a)
    }
}
