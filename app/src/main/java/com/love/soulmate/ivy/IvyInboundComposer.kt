package com.love.soulmate.ivy

import com.love.soulmate.ivy.IvyInboundPolicy.Decision
import com.love.soulmate.ivy.IvyInboundPolicy.IvyInboundInput
import com.love.soulmate.ivy.IvyInboundPolicy.IvyInboundVerdict
import com.love.soulmate.ivy.IvyInboundPolicy.Reason
import com.love.soulmate.ivy.IvyInboundPolicy.Side

/**
 * [IvyContactGuard] 与 [IvyInboundPolicy] 的**只读组合入口**。
 *
 * ── 为什么需要这一层（而不是让调用方自己拼两行）──
 *   两个模块各自都对，但「怎么拼」本身有四个容易做错的地方，
 *   一错就是「拿我自己的话当她的信号」或者「历史里她早就提过微信却放行」：
 *
 *   1. **只检查对方已验证的消息**：联系方式信号只从 [Entry.side] == [Side.HER]
 *      的条目里扫。我方消息一律不扫 —— 我自己说过「我微信是 xxx」，
 *      不代表这一条该被拦；反过来，拿自己的文本去触发 contact 是纯粹的误判。
 *   2. **覆盖本会话对方历史，而不只是最后一条**：
 *      [IvyInboundPolicy] 的 `contactSignal` 只有调用方喂进来的那一个布尔，
 *      这里用 [IvyContactGuard.scanAll] 扫「她在这段会话里说过的所有话」，
 *      再整体覆盖进去。她三句前提过「加个微信」、最后一句只说「嗯」，
 *      照样是 `contact_requested` —— 信号不会因为不在最新一条就漏掉。
 *   3. **最后一条必须是她的、且文本读到了**：最后一条是空白（UI 读失败）时
 *      由策略原有的 `history_missing` 拒绝；这里是显式的「缺最后来信文本就不判」。
 *   4. **历史不可信时拒绝**：会话里的条目来源/条数只要调用方说不可信
 *      （比如只 dump 到半屏、来源列混了系统提示），
 *      即使策略算出来是「全部合规」，也降级成 `SKIP / history_missing`。
 *      宁可漏一条，不要基于半截历史去判断一个人。
 *
 * ── 硬约束（和两个被组合的模块一致）──
 *   · 纯 Kotlin，**不 import 任何 Android 类**，不读文件/SharedPreferences/网络/时钟。
 *   · 输出只可能是 [Decision.SKIP] 或 [Decision.DRY_LOG_ONLY]，
 *     决策值**直接复用** [IvyInboundPolicy.Decision]，本文件没有、也不允许有 SEND。
 *   · **不改动** [IvyContactGuard] / [IvyInboundPolicy] 一行：
 *     这里只调用它们的 public 函数、只用它们的 public 类型。
 *   · **不接任何运行入口**（不被 IvyBot / Platform / Orchestrator / Features 引用），
 *     也没有 main。将来要接，必须由调用方显式调用 [decide] 并逐条 review。
 *
 * ── 优先级 ──
 *   完全继承 [IvyInboundPolicy]：identity_unknown → open_unconfirmed → history_missing
 *   → not_inbound → contact_requested → night_muted → quota → dup → dry_run_only。
 *   本文件只做两件事：把「她的历史里的联系方式信号」算准后交给策略，
 *   以及在策略给出 `DRY_LOG_ONLY` 时用「历史是否可信」做最后一道否决。
 *   其余 reason 一律原样透传 —— 不重新排序，免得两处规则漂移。
 */
object IvyInboundComposer {

    /**
     * 会话里的一条消息。**最小接口**：只有「谁说的」和「正文」。
     *
     * 刻意不带坐标/rid/时间戳：判断不需要它们，
     * 而带上任何一个都会诱使这里去做 UI 相关的事。
     */
    data class Entry(
        /** 来源；读不出来源时填 [Side.UNKNOWN]（会被当成「不是她」，不会触发 inbound） */
        val side: Side,
        /** 正文原文；空白视为没读到 */
        val text: String = "",
    ) {
        /**
         * ★ 和 [IvyChatMessage.toString] 同一套理由：正文是整条链路里最不该外泄的
         *   东西，而 data class 默认 toString 会把它原样打出去（日志 / 崩溃上报 /
         *   顺手一个 `Log.d` 就泄漏了）。这里换成长度，方向照旧可读。
         */
        override fun toString(): String =
            "Entry(side=$side, text=<已隐去 ${text.length} 字>)"
    }

    /**
     * 一次判断需要的会话快照。字段和 [IvyInboundInput] 一一对应，
     * 只是把「最后一条是谁说的 + 文本」换成了按时间顺序的 [entries]，
     * 因为组合层需要看到**她的历史**才能补上联系方式信号。
     *
     * @param historyTrusted 这段历史是否可信（来源列完整、没有被截断、
     *   没混进系统提示）。**默认 false**：调用方必须显式声明可信，
     *   否则即使规则全部满足也不会放行 —— 安全默认值，不靠自觉。
     */
    data class Conversation(
        val rowName: String = "",
        val identityOk: Boolean = false,
        val opened: Boolean = false,
        /** 按时间顺序；最后一项 = 当前最后一条 */
        val entries: List<Entry> = emptyList(),
        val historyTrusted: Boolean = false,
        val nightMuted: Boolean = false,
        val quotaLeft: Int = 0,
        val alreadyRepliedThisMsg: Boolean = false,
    ) {
        /**
         * ★ [Conversation] 是 [decide] 的唯一入参，也是将来 `Drafter` 的唯一入参 ——
         *   data class 默认 toString 会把**整段聊天正文**打出来。所以这里只输出
         *   「结构事实」：身份/打开/可信三个布尔 + 条数，**一个字的 entries 内容都没有**。
         *   `rowName` 也隐去：昵称是真人身份信息（和日志口径一致）。
         */
        override fun toString(): String =
            "Conversation(rowName=<隐去>, identityOk=$identityOk, opened=$opened, " +
                "entries=<${entries.size} 条>, historyTrusted=$historyTrusted)"
    }

    /**
     * 组合结论。
     *
     * 只包了策略结论 + 只读的接触信号明细，**没有任何发送/改写语义的字段**。
     * [contact] 里的 [IvyContactGuard.Verdict.blocked] 天然就是
     * 喂给策略的那个 `contactSignal`，这里把明细留下来只是为了让 dry-run 日志
     * 能写清「命中在哪个渠道、来自哪几条」。
     */
    data class IvyInboundComposedVerdict(
        val decision: Decision,
        val reason: Reason,
        val note: String = "",
        /** 她这段会话里的联系方式信号（只读明细；不含 SEND 之类字段） */
        val contact: IvyContactGuard.Verdict = IvyContactGuard.Verdict(),
        /** 实际被扫过的「她的非空消息」条数，排查时确认没漏扫 */
        val checkedHerTexts: Int = 0,
    ) {
        /** 是否只是「记账」，即本次绝不发送 */
        val isDryRunOnly: Boolean get() = decision == Decision.DRY_LOG_ONLY
    }

    /**
     * 唯一入口。纯函数。
     */
    fun decide(c: Conversation): IvyInboundComposedVerdict {
        val last = c.entries.lastOrNull()

        // ① 只扫「她的、且读到了文本」的条目：我方消息永不参与接触信号判断。
        val herTexts = c.entries
            .asSequence()
            .filter { it.side == Side.HER && it.text.isNotBlank() }
            .map { it.text }
            .toList()

        // ② 覆盖整段历史：scanAll 按渠道去重合并，不只是最后一条。
        val contact = IvyContactGuard.scanAll(herTexts)

        // ③ 交给既有策略。historyCount 用条目数；缺最后一条时 lastSide 走 UNKNOWN、
        //    lastText 走空，策略会给出 history_missing / not_inbound，规则不在这里复制。
        val base: IvyInboundVerdict = IvyInboundPolicy.decide(
            IvyInboundInput(
                rowName = c.rowName,
                identityOk = c.identityOk,
                opened = c.opened,
                lastSide = last?.side ?: Side.UNKNOWN,
                lastText = last?.text ?: "",
                historyCount = c.entries.size,
                contactSignal = contact.blocked,
                nightMuted = c.nightMuted,
                quotaLeft = c.quotaLeft,
                alreadyRepliedThisMsg = c.alreadyRepliedThisMsg,
            )
        )

        // ④ 历史不可信 → 把「本可以记账」降级成 SKIP。
        //    只动 DRY_LOG_ONLY，不覆盖策略已经给出的任何拒绝原因，
        //    这样 identity_unknown / open_unconfirmed 的优先级完全保持。
        if (base.decision == Decision.DRY_LOG_ONLY && !c.historyTrusted) {
            return IvyInboundComposedVerdict(
                decision = Decision.SKIP,
                reason = Reason.HISTORY_MISSING,
                note = "历史不可信（来源/条数未确认），拒绝据此判断",
                contact = contact,
                checkedHerTexts = herTexts.size,
            )
        }

        return IvyInboundComposedVerdict(
            decision = base.decision,
            reason = base.reason,
            note = base.note,
            contact = contact,
            checkedHerTexts = herTexts.size,
        )
    }

    /**
     * 便捷重载：只想问「这一条能不能记账」。
     * 返回值同样只有 SKIP / DRY_LOG_ONLY 两种可能。
     */
    fun decide(
        rowName: String,
        identityOk: Boolean,
        opened: Boolean,
        entries: List<Entry>,
        historyTrusted: Boolean,
        nightMuted: Boolean = false,
        quotaLeft: Int = 1,
        alreadyRepliedThisMsg: Boolean = false,
    ): IvyInboundComposedVerdict = decide(
        Conversation(
            rowName = rowName,
            identityOk = identityOk,
            opened = opened,
            entries = entries,
            historyTrusted = historyTrusted,
            nightMuted = nightMuted,
            quotaLeft = quotaLeft,
            alreadyRepliedThisMsg = alreadyRepliedThisMsg,
        )
    )
}
