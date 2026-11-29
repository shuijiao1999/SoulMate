package com.love.soulmate.ivy

import com.love.soulmate.engine.Features
import com.love.soulmate.engine.QuietWindow
import com.love.soulmate.ivy.IvyInboundComposer.Entry
import com.love.soulmate.ivy.IvyInboundPolicy.Decision
import com.love.soulmate.ivy.IvyInboundPolicy.Reason
import com.love.soulmate.ivy.IvyInboundPolicy.Side
import com.love.soulmate.llm.VoiceLint
import java.time.LocalDateTime

/**
 * 青藤私信的**零发送 dry-run 管线**：把已经解析好的「一帧数据」串成一次完整的只读判断。
 *
 * ── 它是什么 / 不是什么 ──
 *   是：把 [IvyConversationList] / [IvyChatDetail] / [IvyInboundComposer] /
 *       [VoiceLint] 这四层按**固定顺序**串起来，任何一层不成立就退化成 [Result.Skip]。
 *   不是：不做任何 UI 动作。本文件里**没有** send / click / input / tap / ui / shell
 *       之类的成员，也不 import `core.U2` / `core.Ui` / `core.Shell`。输出只有两种：
 *         · [Result.Skip]   —— 这一帧不处理，附一个固定说明
 *         · [Result.DryLog] —— 「如果上线，会发这段文本」的**记录**，不是发送
 *       将来要真的发送，必须由调用方另开一个函数并逐条 review；本文件不应被改造成发送器。
 *
 * ── 为什么要有这一层（而不是让调用方自己拼）──
 *   下面这些顺序一旦拼错，错的不是「少回一条」，而是「用错误的历史去回一个人」：
 *     ① 列表 → ② 打开确认（未读）→ ③ 身份 → ④ 会话页可解析 → ④.5 **标题核对**
 *     → ⑤ 历史可信 → ⑥ 可回复 → ⑦ 组会话 → ⑧ 组合层判定 → ⑨/⑩/⑪ 起草与自检
 *   ② 与 ③ 的次序是 2026-11-28 之后的：**未读是事实**（行内一个角标），比
 *   「名字与列表内容匹配」更早能否决这一帧，先判它就不必白算一次匹配。
 *   ④.5 是 2026-11-28 补上的一步：点击坐标来自点击前的列表 dump，而列表在两次
 *   dump 之间会重排。**会话页标题**是「点开的确实是它」的唯一证据，所以身份不能
 *   靠「列表里查到过」来假定（早先这里是 `identityOk = true` 硬编码）。
 *   把它写成一个纯函数，才能在 JVM 上把「每一步单独失败都退化成 Skip」整条钉死
 *   （见 `IvyInboundPipelineTest.kt`）。
 *
 * ── 输入为什么是「已解析的一帧」，而不是 XML ──
 *   [Snapshot] 里除了 [Snapshot.detailXml] 之外全是**结构化事实**。列表页那部分
 *   刻意不在这里再解析一遍：列表解析器有它自己的整页/行级拒绝语义，重复解析只会
 *   让两处规则漂移。会话页仍然交回 [IvyChatDetail.parse]，因为会话页的字段
 *   （方向/可信度/可回复）只有它自己那一份实测证据。
 *
 * ── 硬约束（写进代码，不靠自觉）──
 *   1. **绝对不发送**：没有发送/点击/输入的出口，[Result] 里也没有这种字段。
 *   2. **纯 JVM**：不 import 任何 Android 类（[Features] 只是数据类，
 *      构造它不碰 Context；[QuietWindow] 是纯分钟区间判定）。
 *   3. **不信任任何一层**：四层解析 + 组合 + 起草 + 自检，任一处 null/异常/不合规
 *      都退化为 [Result.Skip]，**不吞掉、也不猜**。
 *   4. **不把聊天原文放进任何输出通道**：没有 print / Log / println；
 *      [Result.Skip.detail] 是固定说明；[Result.DryLog.toString] 隐去候选文本
 *      （和 [IvyChatMessage.toString] 同一套理由）。
 *
 * ── 三个只在本层成立的拒绝原因 ──
 *   [Reason.NOT_REPLYABLE] / [Reason.DRAFT_EMPTY] / [Reason.VOICE_LINT]
 *   是**管线级**结论，[IvyInboundPolicy] 自己永远不会返回它们
 *   （策略看不到「有没有输入框」「起草结果」「文本自检」这三件事）。
 *   它们只被追加在 [Reason] 枚举末尾，没有改动任何已有值的顺序或 code。
 */
object IvyInboundPipeline {

    // =====================================================================
    //  输出
    // =====================================================================

    /**
     * 一次 dry-run 的结论。**只有这两种**，而且都不是「发送」。
     */
    sealed class Result {

        /**
         * 这一帧不处理。
         *
         * @param reason 拒绝原因（策略的 + 管线自己的三个）
         * @param detail 固定说明，**不含聊天原文**（只说明「哪一步不成立」）
         */
        data class Skip(val reason: Reason, val detail: String = "") : Result()

        /**
         * 「如果上线，会发这段文本」的记录 —— 只是记录。
         *
         * ★ [toString] 刻意隐去 [candidate]：这是整条链路里最不该被顺手打进日志的东西
         *   （和 [IvyChatMessage.toString] 同一个理由）。会话名保留，便于核对是谁。
         */
        data class DryLog(
            val candidate: String,
            val conversationName: String,
        ) : Result() {
            override fun toString(): String =
                "DryLog(conversationName=$conversationName, " +
                    "candidate=<已隐去 ${candidate.length} 字>)"
        }
    }

    // =====================================================================
    //  输入
    // =====================================================================

    /**
     * 调用方给的一帧数据。
     *
     * @param listPage 列表页**解析结果**（[IvyConversationList.parse] 的产物）。
     *   null = 这一帧没有列表（或没解析成功）→ [Reason.LIST_MISSING]。
     *   ★ 类型是 `IvyConversationList.Result` 而不是 `IvyConversationList`：
     *     后者是单例 object，不可能是「一次解析的结果」。这里按后者的意图取前者。
     * @param openedRowName 实际进入的那一行名（调用方从**点击的那一行**取，不是从标题猜）
     * @param rowHadUnread 进入前该行是否带未读。
     *   ★ 为什么由调用方给：本层拿到的只是一个 `Boolean`，**不重新解析 XML 去数角标**
     *     —— 未读的解析规则只活在列表层一处，两处规则必然漂移。
     *     真机上未读的唯一证据是行内 `badge_view_num.text` 是纯数字
     *     （`IVY-DEVICE-STRUCTURE.md`「未读判定」），列表解析器已把它折成
     *     [IvyConversationList.Candidate.unread]（2026-11-28 起列表层有未读了）；
     *     调用方从这里取真值再传进来即可。
     *     默认 false = 调用方声明「进会话前是已读」。
     * @param detailXml 会话页 XML（本层会再交回 [IvyChatDetail.parse]）
     * @param inputRids 已知的输入框 rid 集合。**默认 `setOf("send_et")`**。
     *   这是 2026-11-28 平板实测值：`send_et` 是 `layout_content_et` 下的 `EditText`
     *   （bounds `[144,2193][840,2300]`，clickable），挂在 `input_area_ll` 里，
     *   是整条输入区中**唯一稳定的锚点**。会话页没有它 → 这条会话回不了。
     *   传 `emptySet()` = 调用方主动声明「不要按 rid 判断可回复性」
     *   （此时 [IvyChatDetail.replyable] 恒为 false）。
     * @param sendRids  已知的发送按钮 rid 集合。**默认 `setOf("extension_or_send_va")`**。
     *   ★ 这里**不是**一个常驻按钮：`extension_or_send_va` 是 `ViewAnimator`
     *   （bounds `[972,2214][1044,2301]`），当前显示态是 `chat_extension_iv`（加号），
     *   **输入文字之后才切换成发送按钮**。所以发送键没有常驻 rid，
     *   默认值只能落在「发送位」这个容器上。
     *   **真实发送前必须重新核对 `extension_or_send_va` 当前显示的是不是发送态**
     *   （把加号当成发送键点下去的后果不可撤销）。**本文件不会去点它**。
     * @param quotaLeft 今日剩余处理额度（<=0 由策略给出 [Reason.QUOTA]）
     * @param alreadyRepliedThisMsg 这一条是否已处理过（幂等）
     */
    data class Snapshot(
        val listPage: IvyConversationList.Result? = null,
        val openedRowName: String? = null,
        val rowHadUnread: Boolean = false,
        val detailXml: String = "",
        val inputRids: Set<String> = setOf("send_et"),
        val sendRids: Set<String> = setOf("extension_or_send_va"),
        val quotaLeft: Int = 1,
        val alreadyRepliedThisMsg: Boolean = false,
    )

    // =====================================================================
    //  入口
    // =====================================================================

    /**
     * 跑一次 dry-run。纯函数：同样的输入永远同样的输出，不读时钟、不写文件、不联网。
     *
     * **永不抛异常**：任何一层失败（包括调用方的 [draft] 抛异常）都退化成 [Result.Skip]。
     *
     * @param draft 起草回调：给一个 [IvyInboundComposer.Conversation]，返回候选文本。
     *   返回 null / 空白 → [Reason.DRAFT_EMPTY]。
     *   ★ 它是**回调**而不是「本文件调模型」：模型调用、提示词、上下文都在外面，
     *     这一层只负责「起草出来的东西能不能进入 dry-run 记录」。
     */
    fun run(
        snapshot: Snapshot,
        features: Features,
        now: LocalDateTime,
        draft: (IvyInboundComposer.Conversation) -> String?,
    ): Result {
        // ① 列表页：没有列表就没有「这一行存在」的依据
        val listPage = snapshot.listPage
            ?: return skip(Reason.LIST_MISSING, "没有列表页解析结果")

        //    整页被拒（空 XML / 不安全 XML / 不是 hierarchy / conversation_rv 不唯一）
        //    等于「这一帧根本没有可信的列表」，和 null 是同一件事 —— 不在候选上空转。
        if (!listPage.pageUsable) {
            return skip(Reason.LIST_MISSING, "列表页整页不可用（${listPage.pageReject}）")
        }

        // ② 打开确认：进会话前就该是已读；还有未读说明这一帧的状态已经变了
        //    （可能进错了会话，或者她在这期间又发了新消息 —— 两种都不该按这份快照判断）
        //    ★ 排在身份之前：未读是**事实**（行内一个角标），比「名字与列表内容匹配」
        //      更早能否决这一帧，也就不必为它白算一次匹配。
        if (snapshot.rowHadUnread) {
            return skip(Reason.OPEN_UNCONFIRMED, "进入前该行仍有未读，状态已变")
        }

        // ③ 身份：进入行名必须在列表里**恰好**命中一行
        val name = snapshot.openedRowName?.trim().orEmpty()
        if (name.isEmpty()) return skip(Reason.IDENTITY_UNKNOWN, "进入行的名字为空")

        //    精确匹配 nickname。为什么不额外查 rejected：列表解析器已经按「同屏重名」
        //    把**所有**同名行都判掉了（[IvyConversationList.Reason.DUPLICATE_NAME]），
        //    所以一个候选存在 ⇒ 这一屏没有第二行叫这个名字。
        //    这里仍然要求 `size == 1`，是为了不依赖那个隐含前提（候选列表也可能被手搭出来）。
        val matched = listPage.candidates.filter { it.name == name }
        if (matched.size != 1) {
            return skip(
                Reason.IDENTITY_UNKNOWN,
                if (matched.isEmpty()) "列表里没有这一行" else "列表里同名行 ${matched.size} 个",
            )
        }

        // ④ 会话页可解析：null = 空 XML / 不安全 XML / 根不是 hierarchy / recycler 不唯一
        val detail = IvyChatDetail.parse(snapshot.detailXml, snapshot.inputRids, snapshot.sendRids)
            ?: return skip(Reason.DETAIL_UNPARSABLE, "会话页无法解析")

        // ④.5 **点击后的身份核对**（2026-11-28 加，整条链路最关键的一步）
        //
        // 为什么必须在这里：点击坐标来自**点击前**的列表 dump，而列表在两次 dump
        // 之间会重排（新消息进来 / 自动滚动 / 动画未收敛）。那意味着「我们点的那一行」
        // 和「打开的这个会话」不一定同一个人 —— 后面所有判断都会用**别人的历史**去做。
        // 唯一能证明「打开的就是它」的证据，是会话页自己的标题。
        // 所以：标题必须非空且**精确等于** [Snapshot.openedRowName]，否则停。
        //
        // ★ 刻意**不做模糊匹配**：`title` 在真机上很可能带后缀（例如「她 在线」，
        //   来自 `user_status_tv` 拼在后面）。但把「等于/前缀/包含」任一放宽，就等于
        //   允许「小满」匹配到「小满的猫」—— 那正是重名要防的事。
        //   **真机待验证点**：如果实测确认标题恒带固定后缀，应在这里单独加一条
        //   「剥掉状态后缀再比」的规则（并且要有它自己的实测证据与单测），
        //   而不是现在凭猜写进去。写在这里，是为了让后来的人知道这是**已知未决项**。
        val openedName = name
        val detailTitle = detail.title?.trim().orEmpty()
        // identityOk **由这次比较决定**，不再是硬编码的 true：
        //   · 空标题 / 标题对不上 → 下面直接 Skip，这里根本不会再算出一个 false；
        //   · 所以走到下一行时它必然是 true，但「为什么是 true」现在有证据了。
        val identityOk = detailTitle.isNotEmpty() && detailTitle == openedName

        // ④.5 → ⑤ → ⑥ 三段都是**同一个 detail 对象**上的连续否决，合成一条 when 链：
        //   顺序即语义，不要调整；这里仍然每一步单独给出自己的 reason。
        //
        //   ⑤ 历史可信：结构有歧义、标题缺失、一条消息都没有时，宁可不说。
        //   ⑥ 可回复：没有输入框 / 发送按钮（真机实测「部分会话根本没有输入区」）就不谈起草。
        //      这是**能力**问题，不是历史问题，所以单独一个原因，不和 ⑤ 混用。
        when {
            detailTitle.isEmpty() ->
                return skip(Reason.IDENTITY_UNKNOWN, "会话页标题缺失，身份无法核对")

            !identityOk ->
                return skip(Reason.IDENTITY_UNKNOWN, "title_mismatch")

            !detail.trustedHistory ->
                return skip(Reason.HISTORY_UNTRUSTED, "会话页历史不可信")

            !detail.replyable ->
                return skip(Reason.NOT_REPLYABLE, "会话页没有可用的输入框/发送按钮")
        }

        // ⑦ 组会话：方向/正文按屏幕顺序原样映射；身份与打开状态在这一步已经是「已确认」
        //    ★ identityOk 不是写死的 true，而是第 ④.5 步标题比对的结论（走到这里必为 true）
        val entries = detail.messages.map { Entry(it.side, it.text) }
        val conversation = IvyInboundComposer.Conversation(
            rowName = name,
            identityOk = identityOk,
            opened = true,
            entries = entries,
            historyTrusted = detail.trustedHistory,
            nightMuted = isNightMuted(features, now),
            quotaLeft = snapshot.quotaLeft,
            alreadyRepliedThisMsg = snapshot.alreadyRepliedThisMsg,
        )

        // ⑧ 组合层判定（它内部会扫她的历史里的联系方式信号，并把策略结论原样带出来）
        val verdict = try {
            IvyInboundComposer.decide(conversation)
        } catch (_: Throwable) {
            // 纯函数理论上不抛；真抛了说明有我们没预料到的东西 → 当「历史不可用」
            return skip(Reason.HISTORY_UNTRUSTED, "组合层判定异常")
        }

        // ⑨/⑩/⑪ 只认「全部合规」这一种结论，其余原因原样透传（含策略自己给的 reason）
        return when (verdict.decision) {
            Decision.SKIP -> skip(verdict.reason, verdict.note)

            Decision.DRY_LOG_ONLY -> {
                // ⑩ 起草。null / 空白 = 没拿到候选，不能拿空串糊弄成一条 dry-run 记录
                val raw = try {
                    draft(conversation)
                } catch (_: Throwable) {
                    return skip(Reason.DRAFT_EMPTY, "起草回调失败（异常）")
                }
                val candidate = raw?.trim().orEmpty()
                if (candidate.isEmpty()) return skip(Reason.DRAFT_EMPTY, "起草结果为空")

                // ⑪ 文本自检：**复用** [VoiceLint] 的规则，一条都不在这里重写。
                //    只否决 HARD（客观机器指纹）；SOFT（R17/R18/R19）按 VoiceLint 自己的
                //    设计不单独否决 —— 那是「多候选挑最好」用的，不是拒绝条件。
                val violations = try {
                    VoiceLint.checkReply(
                        text = candidate,
                        ctx = VoiceLint.Ctx(
                            peer = name,
                            // 我方历史（用于「我开头」「两段式」「连续问句」「自我重复」）
                            mine = entries.filter { it.side == Side.ME && it.text.isNotBlank() }
                                .map { it.text },
                            // 她的历史（用于「复述」「回声」）；顺序与屏幕一致，最后一条=她刚说
                            herMsgs = entries.filter { it.side == Side.HER && it.text.isNotBlank() }
                                .map { it.text },
                            // 已答事实 / 全局已发记录本层拿不到（要读库），留空 = 只做文本自检。
                            // 这不是放宽：R16 的全局重复在真正发送前还有一道 duplicateReason，
                            // 而本层本来就不发送。
                        ),
                        now = millisOf(now),
                        strictStructure = true,
                    )
                } catch (_: Throwable) {
                    // 自检跑不动就不放行（宁可漏一条 dry-run，也不留一条没检过的候选）
                    return skip(Reason.VOICE_LINT, "文本自检异常")
                }
                val hard = VoiceLint.hardOf(violations)
                if (hard.isNotEmpty()) {
                    // 只写规则编号，不写候选原文、也不写命中词
                    return skip(Reason.VOICE_LINT, "硬性规则命中：" + hard.joinToString(",") { it.id })
                }

                Result.DryLog(candidate = candidate, conversationName = name)
            }
        }
    }

    // =====================================================================
    //  夜间静音（和 Orchestrator.canSendNow 同一口径，只是不读系统时钟）
    // =====================================================================

    /**
     * [features] 的夜间免打扰配置下，[now] 是否处于「只读不发」时段。
     *
     * 口径和 `Orchestrator.canSendNow` 逐位一致：
     *   · `nightMute == false` → 永不免打扰（那个开关的早退在原函数里，这里照搬）
     *   · 否则把 [now] 折成「当天第几分钟」，交给 [QuietWindow.inNight]
     *     （左闭右开；`start == end` = 空窗口；`start > end` = 跨午夜）
     *
     * ★ 为什么不直接用 `LocalTime` 比较：窗口配置是「当天第几分钟」，且可能跨午夜，
     *   用 [QuietWindow] 这一份**已经有单测**的判据，比在这里重写一段区间比较稳。
     */
    fun isNightMuted(features: Features, now: LocalDateTime): Boolean {
        if (!features.nightMute) return false
        val minuteOfDay = now.hour * 60 + now.minute
        return QuietWindow.inNight(minuteOfDay, features.nightStart, features.nightEnd)
    }

    // =====================================================================
    //  小工具
    // =====================================================================

    /** 统一构造 SKIP，顺便把 detail 收成单行（日志里一行一条，别换行刷屏） */
    private fun skip(reason: Reason, detail: String = ""): Result.Skip =
        Result.Skip(reason, detail.replace('\n', ' ').trim())

    /**
     * [LocalDateTime] → 毫秒时间戳（按 UTC 口径换算，**不读系统时区**）。
     *
     * 用途只有一个：[VoiceLint] 的重复窗口需要 `now: Long`。本层不传 `recentSent`，
     * 所以这个值不会影响任何判定；但它必须**确定**，否则同一个 [now] 在不同机器上
     * 可能给出不同结果。所以不做 `atZone(systemDefault())`。
     */
    private fun millisOf(now: LocalDateTime): Long =
        now.toLocalDate().toEpochDay() * 86_400_000L +
            now.toLocalTime().toNanoOfDay() / 1_000_000L
}
