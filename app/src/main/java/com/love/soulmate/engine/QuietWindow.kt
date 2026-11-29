package com.love.soulmate.engine

/**
 * 夜间免打扰窗口的**纯分钟区间判定**。
 *
 * 从 [Orchestrator.canSendNow] 里原样提出来的：那里原来是一段内联的 `when`，
 * 只在「当天第几分钟」上做区间比较，不读时钟、不写日志、不碰配置。
 * 提出来的唯一目的是让这条可执行的生产条件能被纯 JVM 单测覆盖
 * （见 `app/src/test/java/com/love/soulmate/engine/QuietWindowTest.kt`）。
 * **判定结果与提取前逐位一致**——[Orchestrator] 的时钟、日志、
 * 现有行为与配置都没有任何变化（`nightMute` 开关的早退仍留在原函数里）。
 *
 * ── 口径（以 [Orchestrator.canSendNow] 的实际代码为准）──
 * 入参都是「当天第几分钟」：0 = 00:00，1439 = 23:59。
 *
 *   · `start == end`：空窗口，**任何时候都不算夜里**（等于关掉）
 *   · `start <  end`：同一天区间，左闭右开 `[start, end)`
 *   · `start >  end`：跨午夜，`[start, 1440) ∪ [0, end)`
 *
 * 区间是**左闭右开**的：默认 02:00–08:00 时，
 * 01:59（119）可以发、02:00（120）不能发、07:59（479）不能发、08:00（480）可以发。
 *
 * 没有做任何夹值：调用方传什么就按什么比。取值合法性由
 * [Features.NIGHT_START_MIN] / [Features.NIGHT_END_MIN] 的默认值与迁移逻辑保证。
 */
object QuietWindow {

    /** 一天有多少分钟。1439（23:59）是最后一分钟。 */
    const val MINUTES_PER_DAY: Int = 24 * 60

    /**
     * [minuteOfDay] 是否落在 `[start, end)` 这个夜间窗口里。
     *
     * @param minuteOfDay 当天第几分钟（0..1439）
     * @param start       窗口起点（当天第几分钟）
     * @param end         窗口终点（当天第几分钟）；小于 [start] 表示跨午夜
     * @return true = 在免打扰时段内（只读不发）
     */
    fun inNight(minuteOfDay: Int, start: Int, end: Int): Boolean = when {
        start == end -> false            // 首尾相同 = 空窗口
        start < end -> minuteOfDay in start until end
        else -> minuteOfDay >= start || minuteOfDay < end   // 跨午夜
    }
}
