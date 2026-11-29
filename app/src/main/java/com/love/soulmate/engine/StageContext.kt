package com.love.soulmate.engine

import android.content.Context
import com.love.soulmate.llm.VoiceLint

/**
 * 「阶段引擎」能向 Orchestrator 索要的最小能力集合（波 1，2026-11-29）。
 *
 * ── 为什么需要它 ──
 *   青藤三个阶段（村口评论 / 私信 dry-run / 清理喜欢）本来是 [Orchestrator] 的
 *   私有成员函数，直接读 `this` 上的日志流、配置、限流计数、停止标志。
 *   把它们物理搬进 `ivy/IvyEngine` 之后，这些状态仍然只有 Orchestrator 一份
 *   （日志流要进同一个 UI 列表、限流计数要和 Soul/小红书共用同一份 send_log），
 *   所以不能复制，只能由 Orchestrator 通过本接口**注入**。
 *
 * ── 设计约束（写实现的人必须守住）──
 *   ① 本接口**只读**多数状态。唯一的写入口是 [setPhase]、[recordSend]、
 *      [recordSentText] —— 和搬走之前那三处写入一一对应，不多不少。
 *   ② 所有方法语义**逐字等于** Orchestrator 里同名私有成员的现状，
 *      接口不做任何"顺手改进"（例如不要在 [canSendNow] 里加缓存）。
 *   ③ 方法名带后缀的（[accountKey] / [stageLog]）是故意的：
 *      避免在 Orchestrator 里写 `override fun accKey() = accKey()` 造成自递归。
 */
interface StageContext {

    /** 应用 Context。用来取 SharedPreferences、给 Pusher 上报、读 packageName。 */
    val appContext: Context

    /** 当前功能开关。**每次访问都要读最新的**（Orchestrator 侧是 @Volatile，阶段运行中可能被改）。 */
    val features: Features

    /**
     * 写一条日志（进同一个 UI 日志流 + logcat）。
     * 语义 == `Orchestrator.log(text, level)`。
     */
    fun stageLog(text: String, level: String = "info")

    /** 用户是否点了「停止」。语义 == 读 `Orchestrator.stopRequested`。 */
    fun stopRequested(): Boolean

    /** 停止检查：要停就抛 [com.love.soulmate.core.StopSignal]。语义 == `Orchestrator.checkStop()`。 */
    fun checkStop()

    /** 改阶段显示。语义 == `_state.value = _state.value.copy(phase = phase)`。 */
    fun setPhase(phase: String)

    /** 当前账号 key（写库/写 prefs 分区用）。语义 == `Orchestrator.accKey()`。 */
    fun accountKey(): String

    /** 今天的日期串（yyyy-MM-dd）。语义 == `Orchestrator.todayKey()`。 */
    fun todayKey(): String

    /**
     * 发送前的风控检查（同人冷却 / 全局冷却 / 小时上限 / 日上限）。
     * @return null = 现在可以发；非 null = 不能发，字符串是给日志看的原因。
     * 语义 == `Orchestrator.checkRate(user, name)`。
     */
    fun checkRate(user: Int, name: String): String?

    /** 记一条发送（写 send_log JSON）。语义 == `Orchestrator.recordSend(user, name)`。 */
    fun recordSend(user: Int, name: String)

    /** 记一条已发文本（写 sent_text 表，供查重）。语义 == `Orchestrator.recordSentText(peer, text)`。 */
    fun recordSentText(peer: String, text: String)

    /** 最近 7 天跨账号发过的全部文本。语义 == `Orchestrator.recentSentForLint()`。 */
    fun recentSentForLint(): List<VoiceLint.SentRecord>

    /** 查重：命中返回原因，未命中 null。语义 == `Orchestrator.dupReasonOrNull(peer, text, recent)`。 */
    fun dupReasonOrNull(peer: String, text: String, recent: List<VoiceLint.SentRecord>): String?

    /** 任意两条发送之间的最小间隔（毫秒）。语义 == Orchestrator companion 里的 `GLOBAL_GAP`（20000）。 */
    fun globalGapMs(): Long

    /** 电量守护：低电量时返回 false（并且已经记过日志）。语义 == `Orchestrator.batteryAllowsRun(where)`。 */
    fun batteryAllowsRun(where: String): Boolean

    /** 现在能不能对外发言（夜间免打扰）。语义 == `Orchestrator.canSendNow()`。 */
    fun canSendNow(): Boolean

    /** 把 App 压到后台。语义 == `moveToBack?.invoke()`（没注入回调时什么也不做）。 */
    fun moveToBackNow()
}
