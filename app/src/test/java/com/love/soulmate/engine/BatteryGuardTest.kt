package com.love.soulmate.engine

import com.love.soulmate.engine.BatteryGuard.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BatteryGuard.decide] / [BatteryGuard.sanitize] 的纯 JVM 测试。
 *
 * 只喂数字、只看返回值：不碰 Context、不碰 SharedPreferences、不连手机、不请求模型。
 * 默认口径 pauseBelow = 20、resumeAt = 80（用户原话「低于 20 停，到 80 继续」）。
 *
 * 两条铁律：
 *   ① 滞回：20–79 之间保持原状态，不来回抖；
 *   ② 恢复必须**确认**：已暂停时读到 80 才继续，读不到电量不算确认（维持暂停）。
 */
class BatteryGuardTest {

    private val pb = BatteryGuard.DEFAULT_PAUSE_BELOW // 20
    private val ra = BatteryGuard.DEFAULT_RESUME_AT   // 80

    // ---------- 暂停侧：低于 20 才停 ----------

    @Test
    fun `19 percent while running pauses`() {
        val d = BatteryGuard.decide(19, paused = false, pauseBelow = pb, resumeAt = ra)
        assertEquals(Decision(run = false, paused = true, percent = 19, readable = true), d)
    }

    @Test
    fun `0 percent while running pauses`() {
        val d = BatteryGuard.decide(0, paused = false, pauseBelow = pb, resumeAt = ra)
        assertFalse(d.run)
        assertTrue(d.paused)
        assertEquals(0, d.percent)
        assertTrue(d.readable)
    }

    /** 边界：正好 20% 不算「低于 20」，不暂停。 */
    @Test
    fun `20 percent is not below threshold so it keeps running`() {
        val d = BatteryGuard.decide(20, paused = false, pauseBelow = pb, resumeAt = ra)
        assertTrue(d.run)
        assertFalse(d.paused)
        assertEquals(20, d.percent)
        assertTrue(d.readable)
    }

    // ---------- 滞回：中间 20–79 保持原状态 ----------

    /** 已暂停时 20% 不恢复（单阈值写法会在这里抖）。 */
    @Test
    fun `20 percent while paused stays paused`() {
        val d = BatteryGuard.decide(20, paused = true, pauseBelow = pb, resumeAt = ra)
        assertFalse(d.run)
        assertTrue(d.paused)
        assertEquals(20, d.percent)
        assertTrue(d.readable)
    }

    @Test
    fun `50 percent while paused stays paused`() {
        val d = BatteryGuard.decide(50, paused = true, pauseBelow = pb, resumeAt = ra)
        assertFalse(d.run)
        assertTrue(d.paused)
    }

    @Test
    fun `50 percent while running keeps running`() {
        val d = BatteryGuard.decide(50, paused = false, pauseBelow = pb, resumeAt = ra)
        assertTrue(d.run)
        assertFalse(d.paused)
    }

    /** 夹在中间的最上沿：79% 仍然不恢复。 */
    @Test
    fun `79 percent while paused keeps paused`() {
        val d = BatteryGuard.decide(79, paused = true, pauseBelow = pb, resumeAt = ra)
        assertFalse(d.run)
        assertTrue(d.paused)
        assertEquals(79, d.percent)
        assertTrue(d.readable)
    }

    // ---------- 恢复侧：达到 80 才继续 ----------

    @Test
    fun `80 percent while paused resumes`() {
        val d = BatteryGuard.decide(80, paused = true, pauseBelow = pb, resumeAt = ra)
        assertTrue(d.run)
        assertFalse(d.paused)
        assertEquals(80, d.percent)
        assertTrue(d.readable)
    }

    @Test
    fun `100 percent while paused resumes`() {
        val d = BatteryGuard.decide(100, paused = true, pauseBelow = pb, resumeAt = ra)
        assertTrue(d.run)
        assertFalse(d.paused)
        assertEquals(100, d.percent)
    }

    // ---------- 读不到电量 ----------
    // 未暂停过 → run = true（沿用「读不到就当正常」）
    // 已暂停   → run = false（用户要求「确认达到 80% 才继续」，读不到不算确认）
    // 两种情况下 paused 都原样保留，绝不因为一次读失败把暂停语义抹掉。

    @Test
    fun `unknown battery -1 runs when never paused`() {
        val running = BatteryGuard.decide(-1, paused = false, pauseBelow = pb, resumeAt = ra)
        assertEquals(Decision(run = true, paused = false, percent = -1, readable = false), running)
    }

    @Test
    fun `unknown battery -1 while paused keeps paused and blocks run`() {
        // 关键：读不到 ≠ 充到 80%，不能因为一次读失败就把暂停放行
        val paused = BatteryGuard.decide(-1, paused = true, pauseBelow = pb, resumeAt = ra)
        assertEquals(Decision(run = false, paused = true, percent = -1, readable = false), paused)
    }

    @Test
    fun `out of range percent is treated as unknown`() {
        val tooHigh = BatteryGuard.decide(101, paused = false, pauseBelow = pb, resumeAt = ra)
        assertTrue(tooHigh.run)
        assertFalse(tooHigh.paused)
        assertFalse(tooHigh.readable)
        assertEquals(-1, tooHigh.percent)

        val tooLowRunning = BatteryGuard.decide(-42, paused = false, pauseBelow = pb, resumeAt = ra)
        assertTrue(tooLowRunning.run) // 从未暂停：读不到仍当正常跑
        assertFalse(tooLowRunning.readable)
        assertEquals(-1, tooLowRunning.percent)

        val tooLowPaused = BatteryGuard.decide(-42, paused = true, pauseBelow = pb, resumeAt = ra)
        assertFalse(tooLowPaused.run)  // 已暂停：读不到维持暂停
        assertTrue(tooLowPaused.paused) // 原样保留
        assertFalse(tooLowPaused.readable)
        assertEquals(-1, tooLowPaused.percent)
    }

    /**
     * 未知 → 79 → 80 的完整序列：中间那次读失败不能把暂停放行，
     * 也不能把 paused 标记清掉，直到真的读到 80% 才恢复。
     */
    @Test
    fun `paused survives unknown then 79 then resumes at 80`() {
        // ① 先因为低电量进入暂停
        val low = BatteryGuard.decide(19, paused = false, pauseBelow = pb, resumeAt = ra)
        assertEquals(Decision(run = false, paused = true, percent = 19, readable = true), low)

        // ② 充电过程中电量突然读不到：维持暂停，标记不变
        val unknown = BatteryGuard.decide(-1, paused = low.paused, pauseBelow = pb, resumeAt = ra)
        assertEquals(Decision(run = false, paused = true, percent = -1, readable = false), unknown)

        // ③ 读得到 79%：仍不够，维持暂停
        val seventyNine = BatteryGuard.decide(79, paused = unknown.paused, pauseBelow = pb, resumeAt = ra)
        assertEquals(Decision(run = false, paused = true, percent = 79, readable = true), seventyNine)

        // ④ 真的到 80% 才恢复
        val recovered = BatteryGuard.decide(80, paused = seventyNine.paused, pauseBelow = pb, resumeAt = ra)
        assertEquals(Decision(run = true, paused = false, percent = 80, readable = true), recovered)
    }

    /** 未暂停时遇到未知，之后 79 仍然正常运行、到 80 也没问题（不误伤原行为）。 */
    @Test
    fun `running survives unknown without pausing`() {
        val unknown = BatteryGuard.decide(-1, paused = false, pauseBelow = pb, resumeAt = ra)
        assertTrue(unknown.run)
        assertFalse(unknown.paused)

        val seventyNine = BatteryGuard.decide(79, paused = unknown.paused, pauseBelow = pb, resumeAt = ra)
        assertTrue(seventyNine.run) // 79 ≥ 20，运行中不暂停
        assertFalse(seventyNine.paused)
    }

    // ---------- 阈值本身非法时的取值保护 ----------

    @Test
    fun `sanitize keeps legal thresholds untouched`() {
        assertEquals(20 to 80, BatteryGuard.sanitize(20, 80))
        assertEquals(5 to 15, BatteryGuard.sanitize(5, 15))
        assertEquals(50 to 60, BatteryGuard.sanitize(50, 60))
    }

    @Test
    fun `sanitize clamps pauseBelow into 5 to 50`() {
        // 太小 / 负数 → 5
        assertEquals(5, BatteryGuard.sanitize(0, 80).first)
        assertEquals(5, BatteryGuard.sanitize(-100, 80).first)
        // 太大 → 50
        assertEquals(50, BatteryGuard.sanitize(90, 80).first)
        assertEquals(50, BatteryGuard.sanitize(Int.MAX_VALUE, 80).first)
    }

    @Test
    fun `sanitize clamps resumeAt into gap to 100`() {
        // 恢复阈值必须比暂停阈值高至少 RESUME_GAP(10)，否则退化成单阈值
        assertEquals(30, BatteryGuard.sanitize(20, 10).second)
        assertEquals(30, BatteryGuard.sanitize(20, 21).second)
        assertEquals(30, BatteryGuard.sanitize(20, -1).second)
        // 超过 100 → 100
        assertEquals(100, BatteryGuard.sanitize(20, 200).second)
        // 50 + 10 = 60 仍 ≤ 100，不会被夹成非法区间
        assertEquals(60, BatteryGuard.sanitize(50, 0).second)
        assertEquals(100, BatteryGuard.sanitize(50, 100).second)
    }

    /** 老配置 / 手改 prefs 出来的「pauseBelow=90, resumeAt=10」不会变成「一直暂停」。 */
    @Test
    fun `decide applies sanitize to illegal thresholds`() {
        // 90→50、10→60：19% < 50 → 暂停
        assertEquals(
            Decision(run = false, paused = true, percent = 19, readable = true),
            BatteryGuard.decide(19, paused = false, pauseBelow = 90, resumeAt = 10),
        )
        // 80% 现在能恢复（若按原值 90/10 会把 80 判成「低于 90 → 暂停」）
        assertEquals(
            Decision(run = true, paused = false, percent = 80, readable = true),
            BatteryGuard.decide(80, paused = true, pauseBelow = 90, resumeAt = 10),
        )
        // 60% 在保护后的区间里（50–59 之外，60 = resumeAt）→ 恢复
        assertEquals(
            Decision(run = true, paused = false, percent = 60, readable = true),
            BatteryGuard.decide(60, paused = true, pauseBelow = 90, resumeAt = 10),
        )
    }

    // ---------- 常量口径 ----------

    @Test
    fun `defaults match the user requirement`() {
        assertEquals(20, BatteryGuard.DEFAULT_PAUSE_BELOW)
        assertEquals(80, BatteryGuard.DEFAULT_RESUME_AT)
        assertEquals(5, BatteryGuard.PAUSE_MIN)
        assertEquals(50, BatteryGuard.PAUSE_MAX)
        assertEquals(10, BatteryGuard.RESUME_GAP)
    }
}
