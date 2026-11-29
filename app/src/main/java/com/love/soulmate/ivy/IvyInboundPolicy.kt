package com.love.soulmate.ivy

/**
 * 青藤「收到她的消息之后该怎么办」的**纯逻辑安全策略**。
 *
 * ── 为什么单独抽一个文件 ──
 *   2026-11-28 的决定：先用一台机器、一个账号、只读地把「谁给我发了消息」这件事
 *   稳定地判出来，**不发任何消息**。判断本身的规则（身份、会话是否真的打开、
 *   历史有没有、最后一句是谁说的、是不是要微信、夜间静音、额度、有没有重复处理）
 *   全是布尔/整数的组合，和 Android、无障碍、UI dump、模型都无关。
 *   把它做成一个无副作用的纯函数，就能在 JVM 上把「优先级」这条最容易回归的东西锁死。
 *
 * ── 硬约束（写进类型，不靠自觉）──
 *   1. 本文件**不 import 任何 Android 类**，不读文件、不读 SharedPreferences、不联网。
 *   2. 输出只有 [Decision.SKIP] 和 [Decision.DRY_LOG_ONLY]。
 *      `SEND` 这个值**故意不存在**：本期任何输入都不可能让策略返回「去发消息」，
 *      将来要发消息必须新增枚举值并改所有 when，编译器会逼着逐条 review。
 *   3. 所有判断输入都由调用方显式传进来（[IvyInboundInput]），
 *      不在策略里「顺便读一下当前页面」。这样测试不需要模拟屏幕。
 *
 * ── 优先级（从高到低，前面的命中就返回，后面的不再看）──
 *   1. identity_unknown    身份未知 / 昵称为空  → 没有可信的「她」是谁，后面全免谈
 *   2. open_unconfirmed    会话未确认打开        → 读到的东西可能还是上一个页面
 *   3. history_missing     历史缺失 / 最后一句为空 → 没上下文，谈不上「回不回」
 *   4. not_inbound         最后一句不是她说的     → 不是「她找我」，是「我在等她」
 *   5. contact_requested   有要联系方式信号       → 这一类**不自动处理**，留给人
 *   6. night_muted         夜间静音              → 用户明确不想半夜动
 *   7. quota               额度已用尽（<= 0）     → 今天不再处理任何一条
 *   8. dup                 这条已经处理过         → 幂等，重复跑同一屏不出双份
 *   9. dry_run_only        以上全部合规           → 只记一条 dry-run 日志
 *
 *   注意顺序不是随便排的：
 *     · 1/2/3 是「我们连事实都没拿到」，比业务规则更靠前；
 *     · 4 在 5/6/7/8 之前，因为「不是她发的」是**事实层面**的排除，
 *       而静音/额度/重复是**策略层面**的拦截；先判事实能少记一堆误导性 reason。
 *     · 微信联系人（contactSignal）排在静音/额度之前：它表示「这条不该被自动化碰」，
 *       跟今天还剩多少额度无关，先标出来更有用。
 */
object IvyInboundPolicy {

    /** 最后一条消息是谁发的 */
    enum class Side {
        /** 她发的 → 这是「inbound」 */
        HER,

        /** 我发的 / 系统提示 / 读不出来源 → 都不算 inbound */
        ME,

        /** 读出来源不明（未知字段、占了位但没文本）→ 按「不是她」处理，宁可漏不可错 */
        UNKNOWN,
    }

    /** 策略结论。★ 本期没有 SEND，且不允许有。 */
    enum class Decision {
        /** 直接跳过，不进 dry-run 日志（避免同一批脏数据刷屏） */
        SKIP,

        /** 合规，只写一条「本来会回」的 dry-run 日志，**不发** */
        DRY_LOG_ONLY,
    }

    /**
     * 拒绝/放行的原因码。字符串和用户/日志里约定的一致，别随手改名，
     * 脚本和排查习惯都按这个 grep。
     */
    enum class Reason(val code: String) {
        IDENTITY_UNKNOWN("identity_unknown"),
        OPEN_UNCONFIRMED("open_unconfirmed"),
        HISTORY_MISSING("history_missing"),
        NOT_INBOUND("not_inbound"),
        CONTACT_REQUESTED("contact_requested"),
        NIGHT_MUTED("night_muted"),
        QUOTA("quota"),
        DUP("dup"),
        DRY_RUN_ONLY("dry_run_only"),

        // ── 以下三条是**管线级**原因（2026-11-28 追加）──
        // 它们在 [IvyInboundPolicy] 里永远不会被别人返回：策略看不到「这一屏有没有
        // 输入框」「起草结果是什么」「文本自检过不过」这三件事。
        // 追加在末尾、不改任何已有值的顺序与 code，是为了让日志 grep 与既有测试不变。

        /** 会话页没有可用的输入框/发送按钮（真机实测「部分会话根本回不了」） */
        NOT_REPLYABLE("not_replyable"),

        /** 起草回调返回 null / 空白：拿不到候选文本 */
        DRAFT_EMPTY("draft_empty"),

        /** 候选文本没过 [com.love.soulmate.llm.VoiceLint] 的硬性规则 */
        VOICE_LINT("voice_lint"),

        // ── 以下三条是**history_missing 的细分**（2026-11-28 追加）──
        // ★ [HISTORY_MISSING] 本身**保留不删**：日志 / 排查脚本还在 grep 它，
        //   删掉会让历史日志里的这个 code 变成「查不到的枚举」。
        //   [IvyInboundPipeline] 不再返回它，但枚举值与 code 保持不变。
        // ★ 三者仍然追加在末尾，任何已有值的顺序与 code 都没有改动。

        /** 这一帧**根本没有列表**（没有解析结果 / 整页被拒） */
        LIST_MISSING("list_missing"),

        /** 会话页**整页解析不出来**（空 XML / 不安全 XML / 根不是 hierarchy / recycler 不唯一） */
        DETAIL_UNPARSABLE("detail_unparsable"),

        /** 会话页解析出来了，但**这段历史不可信**（结构歧义 / 标题缺失 / 一条消息都没有） */
        HISTORY_UNTRUSTED("history_untrusted"),
    }

    /**
     * 一次判断的全部输入。
     *
     * 字段口径（调用方负责填，策略只信这些值）：
     *   rowName             聊天列表里读到的会话名原文（昵称/备注）；读不到就是 ""
     *   identityOk          这一次的身份是否可信（比如详情页昵称和列表行名对上了）
     *   opened              会话是否**已确认**打开（当前页确实是和这个人的聊天页）
     *   lastSide            最后一条是谁说的；读不出来源时填 [Side.UNKNOWN]
     *   lastText            最后一条的正文原文；空白等于「没读到」
     *   historyCount        这次读到的历史条数（含最后一条）；< 0 视为读失败
     *   contactSignal       这条消息里有没有「加微信 / 留联系方式」之类的信号
     *   nightMuted          当前是否处于用户设置的夜间静音时段
     *   quotaLeft           今天还剩多少条处理额度；<= 0 视为用尽
     *   alreadyRepliedThisMsg 这一条是否已经处理过（幂等标记）
     */
    data class IvyInboundInput(
        val rowName: String = "",
        val identityOk: Boolean = false,
        val opened: Boolean = false,
        val lastSide: Side = Side.UNKNOWN,
        val lastText: String = "",
        val historyCount: Int = 0,
        val contactSignal: Boolean = false,
        val nightMuted: Boolean = false,
        val quotaLeft: Int = 0,
        val alreadyRepliedThisMsg: Boolean = false,
    )

    /**
     * 判断结果。除了 [decision] / [reason]，再带一句给人看的中文 [note]，
     * 方便 dry-run 日志直接拼字符串而不用再翻译一遍 reason。
     */
    data class IvyInboundVerdict(
        val decision: Decision,
        val reason: Reason,
        /** 中文说明，写日志用；测试不断言它的具体措辞 */
        val note: String = "",
    ) {
        /** 是否只是「记账」，即本次绝不发送 */
        val isDryRunOnly: Boolean get() = decision == Decision.DRY_LOG_ONLY
    }

    /**
     * 唯一入口。纯函数：同样的输入永远同样的输出，没有全局状态、没有副作用。
     */
    fun decide(input: IvyInboundInput): IvyInboundVerdict {
        // ① 身份未知 / 空名：不知道对方是谁，后面所有判断都没有意义
        if (!input.identityOk || input.rowName.isBlank()) {
            return verdict(
                Reason.IDENTITY_UNKNOWN,
                if (input.rowName.isBlank()) "会话名为空" else "身份未确认",
            )
        }

        // ② 会话没确认打开：这时候读到的 lastText 可能还是上一屏的残留
        if (!input.opened) {
            return verdict(Reason.OPEN_UNCONFIRMED, "会话未确认打开")
        }

        // ③ 历史缺失 / 最后一句为空：没有可判的上下文
        if (input.historyCount <= 0 || input.lastText.isBlank()) {
            return verdict(
                Reason.HISTORY_MISSING,
                if (input.historyCount <= 0) "历史条数 ${input.historyCount}" else "最后一条为空",
            )
        }

        // ④ 最后一句不是她说的（我发的 / 来源不明）→ 不是 inbound
        if (input.lastSide != Side.HER) {
            return verdict(Reason.NOT_INBOUND, "最后一条来源=${input.lastSide}")
        }

        // ⑤ 要联系方式（含微信联系人）→ 交给人，自动化不碰
        if (input.contactSignal) {
            return verdict(Reason.CONTACT_REQUESTED, "消息里有联系方式信号")
        }

        // ⑥ 夜间静音
        if (input.nightMuted) {
            return verdict(Reason.NIGHT_MUTED, "夜间静音中")
        }

        // ⑦ 今日额度用尽
        if (input.quotaLeft <= 0) {
            return verdict(Reason.QUOTA, "额度剩余 ${input.quotaLeft}")
        }

        // ⑧ 这条已经处理过（幂等）
        if (input.alreadyRepliedThisMsg) {
            return verdict(Reason.DUP, "这条已处理过")
        }

        // ⑨ 全部合规 —— 也只是「记一笔」，不发
        return IvyInboundVerdict(
            decision = Decision.DRY_LOG_ONLY,
            reason = Reason.DRY_RUN_ONLY,
            note = "本来会回，本期只记 dry-run 日志",
        )
    }

    /** 前 8 条拦截都是 SKIP，只有第 9 条是 DRY_LOG_ONLY，这里统一构造免得写串 */
    private fun verdict(reason: Reason, note: String): IvyInboundVerdict =
        IvyInboundVerdict(Decision.SKIP, reason, note)
}
