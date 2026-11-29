package com.love.soulmate.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [QuietWindow.inNight] 的纯 JVM 测试。
 *
 * 测的就是生产里 [Orchestrator.canSendNow] 用的那条区间判定
 * （2026-11-28 从该函数内联的 `when` 原样提出的）。
 * 只喂分钟数、只看返回值：不碰 Context、不碰 SharedPreferences、不读系统时钟、
 * 不连手机、不请求模型。
 *
 * 默认口径（[Features.NIGHT_START_MIN] / [Features.NIGHT_END_MIN]）：
 * 02:00–08:00，即 start = 120、end = 480，左闭右开。
 */
class QuietWindowTest {

    // ---------- 默认窗口 02:00–08:00 ----------

    /** 表驱动：默认配置下每个关键时刻能不能发。 */
    @Test
    fun `default window 02 to 08 table`() {
        val start = Features.NIGHT_START_MIN   // 120
        val end = Features.NIGHT_END_MIN       // 480

        // minuteOfDay, 期望是否落在夜里, 说明
        val table = listOf(
            Triple(0, false, "00:00 窗口外（推开到 02:00 后可回复）"),
            Triple(59, false, "00:59 仍可回复"),
            Triple(119, false, "01:59 窗口前一分钟，可回复"),
            Triple(120, true, "02:00 窗口起点，左闭 → 免打扰"),
            Triple(121, true, "02:01"),
            Triple(300, true, "05:00 窗口内"),
            Triple(479, true, "07:59 窗口最后一分钟"),
            Triple(480, false, "08:00 窗口终点，左闭右开 → 可发"),
            Triple(481, false, "08:01"),
            Triple(720, false, "12:00"),
            Triple(1410, false, "23:30 旧起点，现在不在窗口里"),
            Triple(1439, false, "23:59 当天最后一分钟"),
        )

        for ((minuteOfDay, expected, why) in table) {
            assertEquals(
                "minuteOfDay=$minuteOfDay（$why）",
                expected,
                QuietWindow.inNight(minuteOfDay, start, end),
            )
        }
    }

    /** 默认值本身的口径固定住：02:00 = 120、08:00 = 480。 */
    @Test
    fun `default constants are 120 and 480`() {
        assertEquals(120, Features.NIGHT_START_MIN)
        assertEquals(480, Features.NIGHT_END_MIN)
    }

    // ---------- 边界：左闭右开 ----------

    @Test
    fun `start is inside and end is outside`() {
        assertTrue(QuietWindow.inNight(120, 120, 480))
        assertFalse(QuietWindow.inNight(480, 120, 480))
    }

    @Test
    fun `one minute before start and one minute before end`() {
        assertFalse(QuietWindow.inNight(119, 120, 480))
        assertTrue(QuietWindow.inNight(479, 120, 480))
    }

    // ---------- 跨午夜 ----------

    /** 23:30–08:00 这类配置：起点在夜里、终点在上午，走 `>= start || < end`。 */
    @Test
    fun `cross midnight window 23 30 to 08 table`() {
        val start = 23 * 60 + 30   // 1410
        val end = 8 * 60           // 480

        val table = listOf(
            Triple(0, true, "00:00 跨午夜分支 → 夜里"),
            Triple(59, true, "00:59"),
            Triple(479, true, "07:59 终点前一分钟"),
            Triple(120, true, "02:00 凌晨仍在窗口内（< 08:00）"),
            Triple(480, false, "08:00 终点，开区间 → 可发"),
            Triple(720, false, "12:00 白天"),
            Triple(1409, false, "23:29 起点前一分钟，可发"),
            Triple(1410, true, "23:30 起点，闭 → 夜里"),
            Triple(1439, true, "23:59 当天最后一分钟"),
        )

        for ((minuteOfDay, expected, why) in table) {
            assertEquals(
                "minuteOfDay=$minuteOfDay（$why）",
                expected,
                QuietWindow.inNight(minuteOfDay, start, end),
            )
        }
    }

    /** 跨午夜时 start/end 两端同样左闭右开。 */
    @Test
    fun `cross midnight keeps half open on both ends`() {
        assertTrue(QuietWindow.inNight(1410, 1410, 480))
        assertFalse(QuietWindow.inNight(1409, 1410, 480))
        assertTrue(QuietWindow.inNight(479, 1410, 480))
        assertFalse(QuietWindow.inNight(480, 1410, 480))
    }

    /** 只差一分钟的跨午夜（如 23:59–00:00）。 */
    @Test
    fun `one minute cross midnight window`() {
        assertTrue(QuietWindow.inNight(1439, 1439, 0))
        assertFalse(QuietWindow.inNight(0, 1439, 0))
    }

    // ---------- 相等 = 空窗口（关掉） ----------

    @Test
    fun `equal bounds never mute`() {
        for (m in listOf(0, 1, 120, 480, 720, 1439)) {
            assertFalse("start == end == 120 时 $m 不该免打扰", QuietWindow.inNight(m, 120, 120))
            assertFalse("start == end == 0 时 $m 不该免打扰", QuietWindow.inNight(m, 0, 0))
            assertFalse(
                "start == end == 1439 时 $m 不该免打扰",
                QuietWindow.inNight(m, 1439, 1439),
            )
        }
    }

    // ---------- 全覆盖一致性：一天 1440 分钟逐一核对 ----------

    /**
     * 同一天区间 `[start, end)` 的判定必须和「逐分钟朴素判断」完全一致。
     * 覆盖整点、半点等非特殊点也一并过一遍，防止边界只对示例成立。
     */
    @Test
    fun `same day window matches naive predicate for every minute`() {
        val start = 120
        val end = 480
        for (m in 0 until QuietWindow.MINUTES_PER_DAY) {
            val naive = m >= start && m < end
            assertEquals("m=$m", naive, QuietWindow.inNight(m, start, end))
        }
    }

    /** 跨午夜窗口的全天一致性。 */
    @Test
    fun `cross midnight window matches naive predicate for every minute`() {
        val start = 1410
        val end = 480
        for (m in 0 until QuietWindow.MINUTES_PER_DAY) {
            val naive = m >= start || m < end
            assertEquals("m=$m", naive, QuietWindow.inNight(m, start, end))
        }
    }

    /** 默认窗口一天里被免打扰的分钟数正好是 end - start = 360（6 小时）。 */
    @Test
    fun `default window covers exactly 360 minutes`() {
        val muted = (0 until QuietWindow.MINUTES_PER_DAY)
            .count { QuietWindow.inNight(it, Features.NIGHT_START_MIN, Features.NIGHT_END_MIN) }
        assertEquals(360, muted)
    }

    /** 跨午夜 23:30–08:00 = 8.5 小时 = 510 分钟。 */
    @Test
    fun `cross midnight window covers exactly 510 minutes`() {
        val muted = (0 until QuietWindow.MINUTES_PER_DAY)
            .count { QuietWindow.inNight(it, 1410, 480) }
        assertEquals(510, muted)
    }

    @Test
    fun `minutes per day constant is 1440`() {
        assertEquals(1440, QuietWindow.MINUTES_PER_DAY)
    }
}
