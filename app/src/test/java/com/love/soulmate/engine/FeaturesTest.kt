package com.love.soulmate.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [Features] companion 里纯函数的测试：
 * [Features.sanitizeTypeAge]、[Features.sanitizeTypeHeight]、[Features.clampTypePass]。
 *
 * 这些都是 `fun`（不是 `@JvmStatic`，但 Kotlin 侧直接 `Features.xxx` 调用即可），
 * 不读 Context、不读写 SharedPreferences，只做区间夹值和 min<=max 修正。
 */
class FeaturesTest {

    // ---------- sanitizeTypeAge：18–60 ----------

    @Test
    fun `sanitizeTypeAge keeps a legal range`() {
        assertEquals(22 to 27, Features.sanitizeTypeAge(22, 27))
        assertEquals(18 to 60, Features.sanitizeTypeAge(18, 60))
    }

    @Test
    fun `sanitizeTypeAge clamps both ends into 18 to 60`() {
        // 下限过小 → 18，上限过大 → 60
        assertEquals(18 to 60, Features.sanitizeTypeAge(0, 200))
        assertEquals(18 to 60, Features.sanitizeTypeAge(-5, 999))
    }

    @Test
    fun `sanitizeTypeAge collapses min greater than max`() {
        // min > max → max 被设成 min（和面板「选下限自动抬上限」同一套规则）
        assertEquals(30 to 30, Features.sanitizeTypeAge(30, 20))
        // 夹值之后再比：max=10 → 18，min=30 → 30，仍然是 min > max
        assertEquals(30 to 30, Features.sanitizeTypeAge(30, 10))
        // 两边都越界且 min 仍更大
        assertEquals(60 to 60, Features.sanitizeTypeAge(99, 1))
    }

    @Test
    fun `sanitizeTypeAge treats equal bounds as a single age`() {
        assertEquals(25 to 25, Features.sanitizeTypeAge(25, 25))
    }

    // ---------- sanitizeTypeHeight：120–220 ----------

    @Test
    fun `sanitizeTypeHeight keeps a legal range`() {
        assertEquals(155 to 170, Features.sanitizeTypeHeight(155, 170))
        assertEquals(120 to 220, Features.sanitizeTypeHeight(120, 220))
    }

    @Test
    fun `sanitizeTypeHeight clamps both ends into 120 to 220`() {
        assertEquals(120 to 220, Features.sanitizeTypeHeight(0, 300))
        assertEquals(120 to 220, Features.sanitizeTypeHeight(-180, 9_999))
    }

    @Test
    fun `sanitizeTypeHeight collapses min greater than max`() {
        assertEquals(180 to 180, Features.sanitizeTypeHeight(180, 150))
        // 夹值后再比：max=100 → 120，min=200 → 200
        assertEquals(200 to 200, Features.sanitizeTypeHeight(200, 100))
        assertEquals(220 to 220, Features.sanitizeTypeHeight(400, 50))
    }

    @Test
    fun `sanitizeTypeHeight treats equal bounds as a single height`() {
        assertEquals(165 to 165, Features.sanitizeTypeHeight(165, 165))
    }

    // ---------- clampTypePass：0–100 ----------

    @Test
    fun `clampTypePass keeps in-range values`() {
        assertEquals(60, Features.clampTypePass(60))
        assertEquals(0, Features.clampTypePass(0))
        assertEquals(100, Features.clampTypePass(100))
    }

    @Test
    fun `clampTypePass clamps below zero and above hundred`() {
        assertEquals(0, Features.clampTypePass(-1))
        assertEquals(0, Features.clampTypePass(-1_000))
        assertEquals(100, Features.clampTypePass(101))
        assertEquals(100, Features.clampTypePass(Int.MAX_VALUE))
        assertEquals(0, Features.clampTypePass(Int.MIN_VALUE))
    }

    // ---------- 单值夹值 + 区间保护的一致性 ----------

    @Test
    fun `single value clamps agree with range sanitize`() {
        assertEquals(Features.clampTypeAge(10), Features.sanitizeTypeAge(10, 30).first)
        assertEquals(Features.clampTypeAge(90), Features.sanitizeTypeAge(10, 90).second)
        assertEquals(Features.clampTypeHeight(100), Features.sanitizeTypeHeight(100, 180).first)
        assertEquals(Features.clampTypeHeight(300), Features.sanitizeTypeHeight(150, 300).second)
    }

    @Test
    fun `range bounds constants are the documented ones`() {
        assertEquals(18, Features.TYPE_AGE_LO)
        assertEquals(60, Features.TYPE_AGE_HI)
        assertEquals(120, Features.TYPE_HEIGHT_LO)
        assertEquals(220, Features.TYPE_HEIGHT_HI)
        assertEquals(0, Features.TYPE_PASS_LO)
        assertEquals(100, Features.TYPE_PASS_HI)
    }

    /** 默认值本身必须是合法的（15x–17x 落在 120–220，22–27 落在 18–60）。 */
    @Test
    fun `default type values survive sanitize untouched`() {
        assertEquals(
            Features.TYPE_HEIGHT_DEFAULT_MIN to Features.TYPE_HEIGHT_DEFAULT_MAX,
            Features.sanitizeTypeHeight(
                Features.TYPE_HEIGHT_DEFAULT_MIN,
                Features.TYPE_HEIGHT_DEFAULT_MAX,
            ),
        )
        assertTrue(Features.sanitizeTypeAge(22, 27).first <= Features.sanitizeTypeAge(22, 27).second)
    }
}
