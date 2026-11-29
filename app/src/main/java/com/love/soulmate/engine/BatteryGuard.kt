package com.love.soulmate.engine

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager

/**
 * 电量守护（用户要求 2026-11-28）。
 *
 * ── 用户原话 ──
 * 「手机电量低于 20 后就停止 soulmate，等手机电量到了 80 之后继续；这个也加个配置」
 *
 * ── 为什么是**滞回**（两个阈值）而不是一个阈值 ──
 * 只用一个阈值（比如「低于 20 停、高于 20 继续」）的话，电量在 20% 上下浮动时
 * 会不停地「停 → 跑 → 停 → 跑」，每跑一轮都是几十分钟的重流程，反而更耗电。
 * 所以：**低于** [Features.batteryPauseBelow] 才停，要等**达到**
 * [Features.batteryResumeAt] 才继续；中间那段（20–80）保持原状态，不来回抖。
 *
 * ── 「停止」的含义（重要，别理解成「掐断正在做的事」）──
 *   · **不开始新的轮次**（[Orchestrator.runOnce] 开头就挡）
 *   · **不在轮次中途开新的阶段**（每个阶段之前挡一次）
 *   · 已经在执行的阶段**让它做完**：打字、长按、发送这类动作中途打断
 *     只会把界面留在半截状态，反而要人工救。每个阶段自己会把界面退回主页。
 *
 * ── 暂停状态要持久化 ──
 * 用户明确的场景：「进程被杀后重启，哪怕电量是 50% 也不能自己恢复运行」。
 * 50% 介于两个阈值之间，按 [decide] 的规则本来就不该恢复 —— 但前提是
 * 「已暂停」这个事实还在。所以暂停状态写进 SharedPreferences（"battery_guard"），
 * 不放在内存里。
 *
 * ── 读不到电量怎么办 ──
 * **分两种情况**（用户要求「确认达到 80% 才继续」，所以这里不能一律放行）：
 *   · 从来没暂停过：**当作正常运行**，只记一条日志。读电量只是「省钱」的优化，
 *     不是功能正确性的前提；有些机器（改过 ROM、模拟器）BatteryManager
 *     和粘性广播都拿不到，不能因为这个把整条流程停掉。
 *   · 已经处于暂停中：**维持暂停**。读不到不等于「充到 80% 了」，
 *     没有确认达到 [Features.batteryResumeAt] 就不该重新开跑 —— 否则一次读失败
 *     就能让低电量的机器悄悄恢复干活，正是用户要求避免的情况。
 *     暂停标记同样原样保留，等电量重新读得到时再按滞回规则判定。
 */
object BatteryGuard {

    /** [Features.batteryPauseBelow] 的下限（%）：再低就没意义了（5% 直接关机） */
    const val PAUSE_MIN: Int = 5

    /** [Features.batteryPauseBelow] 的上限（%）：再高就成了「只有满电才干活」 */
    const val PAUSE_MAX: Int = 50

    /** 恢复阈值至少要比暂停阈值高这么多，否则两个阈值撞在一起就退化成单阈值 */
    const val RESUME_GAP: Int = 10

    const val DEFAULT_PAUSE_BELOW: Int = 20
    const val DEFAULT_RESUME_AT: Int = 80

    private const val PREF = "battery_guard"
    private const val KEY_PAUSED = "paused"

    /**
     * 一次判断的结果。
     *
     * @param run      现在能不能干活（true = 照常跑）
     * @param paused   判断之后的「是否处于暂停状态」（调用方负责持久化）
     * @param percent  当前电量；[readable] = false 时是 -1
     * @param readable 电量读到了没有（false 且 paused = true 时 run 必为 false）
     */
    data class Decision(
        val run: Boolean,
        val paused: Boolean,
        val percent: Int,
        val readable: Boolean,
    )

    /**
     * 状态机（**纯函数**，不碰 Android API、不碰 SharedPreferences）。
     *
     * 单独拆出来是为了能直接用输入输出核对，不用上真机：
     *
     * ```
     * 运行中 —— 电量 < pauseBelow ——→ 暂停
     * 暂停中 —— 电量 >= resumeAt  ——→ 运行
     * 两个阈值之间：保持原状态（滞回，不抖）
     * 读不到电量 + 运行中（从未暂停）：run = true（当正常跑），paused 保持 false
     * 读不到电量 + 已暂停　　　　　：run = false（维持暂停），paused 保持 true
     * ```
     *
     * ── 读不到为什么要区分是不是「已暂停」──
     * 用户的规则是「确认达到 80% 才继续」。已经暂停时读不到电量，说明**没有确认到**
     * 恢复阈值，这时放行就等于让低电量的机器绕过 80% 直接把活干起来。
     * 所以已暂停遇未知一律维持暂停（run = false、paused 原样保留），
     * 只有从未暂停过的那种「读不到」才延续原来的「当正常跑」。
     *
     * ── 读不到为什么两种情况下都不动持久化的暂停标记 ──
     * 「读不到」是对**这一次判断**的处理，不是「之前暂停过这件事没发生」。
     * 如果顺手把持久化的暂停清掉，那么一次读失败就永久丢掉了暂停语义；
     * 反过来保留它，等电量重新读得到时（比如 50%），滞回规则会照旧生效。
     *
     * @param percent    当前电量（0-100）；< 0 或 > 100 都算「读不到」
     * @param paused     当前是否已暂停（来自持久化）
     * @param pauseBelow 低于这个值就暂停（20 = 低于 20%）
     * @param resumeAt   达到这个值就恢复（80 = 到 80%）
     */
    fun decide(percent: Int, paused: Boolean, pauseBelow: Int, resumeAt: Int): Decision {
        // 读不到电量，分两种情况：
        //   · 已暂停 → 维持暂停。用户要求「确认达到 resumeAt 才继续」，
        //     读不到就是没确认，不能放行（否则低电量会被悄悄恢复运行）。
        //   · 从未暂停 → 当作正常运行，不要因为读不到把功能停掉。
        // 两种情况都原样保留 paused，不抹掉持久化的暂停语义。
        if (percent < 0 || percent > 100) {
            return Decision(run = !paused, paused = paused, percent = -1, readable = false)
        }
        // 阈值先过一遍保护（持久化里可能是老版本/手改出来的非法值）
        val (pb, ra) = sanitize(pauseBelow, resumeAt)

        return if (paused) {
            if (percent >= ra) {
                Decision(run = true, paused = false, percent = percent, readable = true)
            } else {
                // 还没充回去：保持暂停（中间的 20–79 一律不恢复，避免来回抖）
                Decision(run = false, paused = true, percent = percent, readable = true)
            }
        } else {
            if (percent < pb) {
                Decision(run = false, paused = true, percent = percent, readable = true)
            } else {
                Decision(run = true, paused = false, percent = percent, readable = true)
            }
        }
    }

    /**
     * 两个阈值的取值保护（纯函数）：
     *   · pauseBelow 夹到 [PAUSE_MIN]（5）– [PAUSE_MAX]（50）
     *   · resumeAt 夹到 pauseBelow + [RESUME_GAP]（+10）– 100
     *
     * 边界：pauseBelow = 50 时下限是 60，仍然 ≤ 100，所以不会被夹成非法区间。
     */
    fun sanitize(pauseBelow: Int, resumeAt: Int): Pair<Int, Int> {
        val p = pauseBelow.coerceIn(PAUSE_MIN, PAUSE_MAX)
        val lo = p + RESUME_GAP
        val r = if (lo >= 100) 100 else resumeAt.coerceIn(lo, 100)
        return p to r
    }

    // ---------- 读电量 ----------

    /**
     * 读当前电量（%，0-100）；读不到返回 -1。
     *
     * 两条路，按用户指定的顺序：
     *   ① `BatteryManager.getIntProperty(BATTERY_PROPERTY_CAPACITY)`
     *      —— 最直接，但它**可能返回 Integer.MIN_VALUE**（机型差异 / 部分 ROM），
     *         所以必须验范围，不能拿到数字就用。
     *   ② `ACTION_BATTERY_CHANGED` 粘性广播里的 level / scale
     *      —— 传 null 的 receiver 就是读粘性广播，不需要注册监听、没有泄漏。
     *
     * 两条都拿不到 → -1（调用方按 [decide] 的「未知电量」分支处理：
     * 未暂停过就当正常跑，已暂停则维持暂停）。
     */
    fun readPercent(ctx: Context): Int {
        // ① BatteryManager
        try {
            val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            val v = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                ?: Int.MIN_VALUE
            // Integer.MIN_VALUE / 负数 / 超 100 都是非法值，落到第 ② 条
            if (v in 0..100) return v
        } catch (_: Throwable) {
        }

        // ② 粘性广播
        try {
            val it: Intent? = ctx.registerReceiver(
                null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            )
            if (it != null) {
                val level = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = it.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                if (level >= 0 && scale > 0) {
                    // 整数**向下取整**：宁可比真实电量低一个点，也不要在 79.x% 时
                    // 被判成 80% 而提前恢复（提前恢复 = 电量还没充够就又开跑）。
                    val pct = level * 100 / scale
                    if (pct in 0..100) return pct
                }
            }
        } catch (_: Throwable) {
        }

        return -1
    }

    // ---------- 暂停状态的持久化 ----------

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    /** 是否处于暂停状态（进程重启也还在，用户要求） */
    fun loadPaused(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_PAUSED, false)

    fun savePaused(ctx: Context, paused: Boolean) {
        if (loadPaused(ctx) == paused) return
        prefs(ctx).edit().putBoolean(KEY_PAUSED, paused).apply()
    }

    // ---------- 面板文案 ----------

    /**
     * 界面上一行状态，例如：
     *   「电量 65% · 已暂停，到 80% 恢复」
     *   「电量 100% · 运行中」
     *
     * 只读，不写任何状态（UI 每 15 秒刷一次，不能顺手改持久化）。
     *
     * 文案与实际判定**必须一致**：显示的永远是 [Decision.paused] 的结论，
     * 不是「读不到就当运行中」。特别是「已暂停 + 读不到电量」时，
     * [decide] 维持暂停（run = false），这里也必须显示「已暂停」，
     * 不能显示「运行中（读不到就当正常）」—— 那会和闸门实际拦住的行为自相矛盾。
     *
     * 守护关掉时不显示暂停 —— 那种情况下 [Orchestrator.batteryAllowsRun]
     * 已经把闸门放开了，面板再显示「已暂停」会自相矛盾。
     */
    fun statusText(ctx: Context, features: Features): String {
        val p = readPercent(ctx)
        val pctText = if (p < 0) "电量读不到" else "电量 $p%"
        if (!features.batteryGuard) return "$pctText · 运行中（电量守护已关）"

        val d = decide(p, loadPaused(ctx), features.batteryPauseBelow, features.batteryResumeAt)
        val ra = sanitize(features.batteryPauseBelow, features.batteryResumeAt).second
        return when {
            // 先看 paused：已暂停时无论电量读不读到都维持暂停（见 [decide]），
            // 文案必须跟着判定走，不能说成「运行中」。
            d.paused -> "$pctText · 已暂停，到 $ra% 恢复"
            !d.readable -> "$pctText · 运行中（读不到就当正常）"
            else -> "$pctText · 运行中"
        }
    }
}
