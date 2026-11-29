package com.love.soulmate.ivy

import com.love.soulmate.core.Env
import com.love.soulmate.core.StopSignal
import com.love.soulmate.core.Ui
import com.love.soulmate.engine.Features
import com.love.soulmate.engine.Orchestrator
import com.love.soulmate.ivy.IvyConversationList.Candidate
import com.love.soulmate.ivy.IvyInboundPolicy.Reason
import java.time.LocalDateTime

/**
 * 青藤私信的**运行时 dry-run 入口**（2026-11-28）。
 *
 * ── 它是什么 / 不是什么 ──
 *   是：把已经写完的纯 JVM 链路（[IvyConversationList] → [IvyChatDetail] →
 *       [IvyInboundComposer] → [VoiceLint]，由 [IvyInboundPipeline] 串好）接到
 *       **真实设备的一帧**上的那一层薄壳。它只做三件事：
 *         ① 读一帧列表（[Ui.dumpHierarchy]）；
 *         ② 对每一个候选行，问调用方要一次会话页 XML（[DetailProvider]）；
 *         ③ 把这一帧交给 [IvyInboundPipeline.run]，然后把结论**记进日志和计数**。
 *   不是：不是发送器、不是导航器、不是 UI 操作层。本文件里**没有**任何点击 /
 *       滑动 / 输入 / 系统按键 / 直接调服务的能力，也不 import
 *       `core.U2` / `core.Shell`。唯一碰设备的地方是 [Ui.dumpHierarchy]（只读 dump）。
 *       要真的发消息，必须另开一个文件、逐条 review；**不要把本文件改造成发送器**。
 *
 * ── 为什么不导航 ──
 *   调用方保证青藤已经停在**会话列表页**。本层不切 tab、不点行、不按返回：
 *   一次「自己导航」会引入一堆「现在到底在哪一页」的判断，而那些判断需要会话页
 *   证据，本层恰恰只有列表页。把导航留在外面，本层就永远是「读一帧、算一帧」，
 *   失败最多是「这一轮没读到」，不会是「点到了别的地方」。
 *
 * ── 为什么会话页 XML 要由调用方注入 ──
 *   因为 runtime dry-run 阶段**不允许打开任何会话**（打开就是导航）。所以
 *   [DetailProvider] 现在注入的是一个返回 `""` 的 stub，[IvyInboundPipeline] 会把它
 *   折成 `HISTORY_MISSING` —— 这也是本阶段**唯一**可能的行级结论。
 *   注入点写成接口而不是「本层自己去点」：将来真要读会话页，只需要换一个
 *   由人 review 过的 provider，本层一行不改。
 *
 * ── 未读：本层**不猜，只转交**，且未读行**不扫**（重要）──
 *   真机上未读的唯一证据是行内 `badge_view_num.text` 是纯数字
 *   （`IVY-DEVICE-STRUCTURE.md`「未读判定」）。这条判定现在由
 *   [IvyConversationList] 做，结果放在 [IvyConversationList.Candidate.unread] 里；
 *   本层只做两件事：
 *     · [unreadEvidence] 如实读那个字段（**不**在本层重新解析 XML 去数角标 ——
 *       那是列表解析器的职责，两处规则必然漂移；也不按「行里有数字」这类形状去猜）；
 *     · [plan] 把 `unread == true` 的行**滤掉**：未读行不扫（宁可少扫，不拿未读行开聊）。
 *   于是进到管线快照的行**一定是已读行**；`rowHadUnread` 仍然**如实**转交
 *   [IvyConversationList.Candidate.unread]（2026-11-28 起不再写死 false），
 *   管线里那条 `OPEN_UNCONFIRMED` 因此是真正的双保险，而不只是注释里的承诺。
 *   ★ 早先「本层拿不到未读 → 一行都不丢」的取舍已经作废，别再按那个口径改回去。
 *
 * ── stop 优先 ──
 *   每读一帧之前、每个候选行之前都问一次 [stopCheck]；true 就抛
 *   [StopSignal]（和 `IvyBot.throwIfStop` 同一个口径、同一个异常类型）。
 *   本函数**只**放行这一种异常向上抛，其余异常一律吞掉并记日志：dry-run 的价值是
 *   「一轮里尽量多记几条」，一个坏行不该让整轮归零；而用户按停止必须立刻停。
 *
 * ── 日志（这是本阶段唯一的产物，所以口径写死）──
 *   只写：扫了几行、跳了几行、各 reason 的计数、每行一行 `skip(reason=…)` 或
 *        `dry-log(N 字)`。
 *   不写：行名 / 昵称、候选原文、任何 XML 片段。
 *   为什么不写行名：日志会被复制粘贴去排查，昵称是真人身份信息；
 *   而本阶段的产物是「计数和原因」，不是「谁」。
 *   为什么不写候选原文：候选是整条链路里最不该顺手落进日志的东西
 *   （[IvyInboundPipeline.Result.DryLog.toString] 也是同一个理由）。
 */
object IvyInboundRunner {

    private const val TAG = "SoulMate"

    /** 日志前缀，和 `IvyBot:` 同一套风格 */
    private const val PREFIX = "IvyInboundRunner: "

    // =====================================================================
    //  注入点
    // =====================================================================

    /**
     * 给一个行名，返回**会话页 XML**。
     *
     * dry-run 阶段注入 `{ "" }`：本阶段不允许打开会话，所以永远拿不到会话页，
     * [IvyInboundPipeline] 会把空串折成 `HISTORY_MISSING`。
     * 实现方**不允许**在里面做任何 UI 动作（这条只写在契约里，运行时不检查）：
     * 一旦有人写了「点开这一行再 dump」，本层的「只读」就名存实亡了。
     */
    fun interface DetailProvider {
        fun detail(rowName: String): String
    }

    /**
     * 给一个会话，返回候选文本（null = 拿不到）。
     *
     * dry-run 阶段注入 `{ null }`：本层不调模型，[IvyInboundPipeline] 会把它折成
     * `DRAFT_EMPTY`。将来接真起草器时，模型调用、提示词、上下文都在 provider 里面，
     * 本层只负责「起草出来的东西能不能进入 dry-run 记录」。
     */
    fun interface Drafter {
        fun draft(conv: IvyInboundComposer.Conversation): String?
    }

    // =====================================================================
    //  输出
    // =====================================================================

    /**
     * 一轮的累计结果。
     *
     * @param scanned   扫了多少行（= 交给 [IvyInboundPipeline.run] 的次数）
     * @param skipped   其中多少行是 `Skip`
     * @param dryLogged 其中多少行走到 `DryLog`
     * @param reasons   `Skip` 的 reason 计数。
     *   ★ 列表层就结束的那一轮**不扫任何行**，但仍然会在这里记一条
     *     `HISTORY_MISSING = 1`（见 [plan]）—— 否则「这一轮什么都没读到」
     *     和「这一轮列表页不可用」在结果上就分不开了。
     *     那时 [scanned] 仍是 0：它记的是**行**，不是「页」。
     */
    data class Outcome(
        val scanned: Int = 0,
        val skipped: Int = 0,
        val dryLogged: Int = 0,
        val reasons: Map<Reason, Int> = emptyMap(),
    ) {
        /** 不打印任何原文/行名，只有计数 —— 这个类本来也没有那些字段 */
        override fun toString(): String =
            "Outcome(scanned=$scanned, skipped=$skipped, dryLogged=$dryLogged, " +
                "reasons=${reasons.entries.joinToString(",") { "${it.key.code}=${it.value}" }})"
    }

    /**
     * 「这一轮要扫哪些行」——**纯函数**，不碰设备，可在 JVM 上单测。
     *
     * @param rows  要扫的行，**文档顺序**（= 列表页从上到下的顺序）
     * @param ended 非 null = 这一轮在列表层就结束了，[rows] 必为空；
     *   值直接就是这一轮该返回的 [Outcome]（省得调用方再翻译一遍原因）
     */
    data class Plan(
        val rows: List<Candidate> = emptyList(),
        val ended: Outcome? = null,
    )

    // =====================================================================
    //  纯函数：从解析结果到「要扫哪些行」
    // =====================================================================

    /**
     * 把一次列表解析结果翻成「这一轮要扫哪些行」。
     *
     * 规则只有三条，且**每一条都往「不扫」偏**：
     *   ① `null`（没解析 / 没读到）→ 一行不扫，`HISTORY_MISSING`；
     *   ② `pageUsable == false`（空 XML / 不安全 XML / 不是 hierarchy /
     *      `conversation_rv` 不唯一）→ 一行不扫，`HISTORY_MISSING`。
     *      为什么和 null 同一种结果：两者都是「这一帧没有可信的列表」，
     *      上面那句 `pageReject` 只是给人看的细节，不影响结论；
     *   ③ 其余情况 → `candidates` 里**去掉未读行**，其余原样保留、顺序不变。
     *
     * ★ 除了「未读行不扫」，本层**不**做任何额外的行级筛选：行级去留全部由
     *   [IvyConversationList] 自己负责（官方号 / 聚合行 / 小纸条 / 重名 /
     *   结构不明它都已经拒了）。本层再筛一遍 = 两处规则，必然漂移。
     *   未读是唯一例外，因为它是**这一层**的取舍（未读行不扫），见 [unreadEvidence]。
     */
    fun plan(parsed: IvyConversationList.Result?): Plan {
        if (parsed == null) {
            return Plan(ended = pageMissing())
        }
        if (!parsed.pageUsable) {
            return Plan(ended = pageMissing())
        }
        return Plan(rows = parsed.candidates.filterNot { unreadEvidence(it) })
    }

    /**
     * 这一行**有没有未读证据**。
     *
     * ★ 现在**如实转交** [Candidate.unread]（列表层按 `badge_view_num` 纯数字判定，
     *   见 `IvyConversationList.hasDigitOnlyBadge`）。本层仍然**不猜**：
     *   不从 XML 再解析一遍角标，也不按行的形状推断 —— 两处规则必然漂移。
     *
     * 返回 true 的行在 [plan] 里就被滤掉（**未读行不扫**），
     * `rowHadUnread` 也就能交真值给管线
     * （管线里那条「进入前仍有未读 → OPEN_UNCONFIRMED」才会真正生效）。
     *
     * ⚠ 原先这里恒返回 false（因为 [Candidate] 没有未读字段）。那个状态连同
     *   `IvyConversationListTest` 里「字段集合必须不含 unread」的反射断言一起作废了。
     */
    private fun unreadEvidence(row: Candidate): Boolean = row.unread

    /** 列表层就结束的那一轮的结果：0 行、一条 `HISTORY_MISSING` */
    private fun pageMissing(): Outcome =
        Outcome(scanned = 0, skipped = 0, dryLogged = 0, reasons = mapOf(Reason.HISTORY_MISSING to 1))

    // =====================================================================
    //  纯函数：记账
    // =====================================================================

    /**
     * 把一条管线结论计入 [outcome]（**纯函数**，返回新对象，不改入参）。
     *
     * `Skip`  → scanned+1、skipped+1、reasons[reason]+1
     * `DryLog`→ scanned+1、dryLogged+1（**不碰** reasons：它没有 reason）
     *
     * ★ 为什么不把计数直接写进 [runOnce] 的局部变量：那样这段唯一需要
     *   「被多种分支反复执行还不出错」的逻辑就只能在真机上验；
     *   抽成纯函数才好在 JVM 上把「同一个 reason 累计两次」「dry-log 不动 reasons」
     *   这类最容易写错的地方钉死。
     */
    fun account(outcome: Outcome, result: IvyInboundPipeline.Result): Outcome =
        when (result) {
            is IvyInboundPipeline.Result.Skip -> {
                val next = LinkedHashMap(outcome.reasons)
                next[result.reason] = (next[result.reason] ?: 0) + 1
                outcome.copy(
                    scanned = outcome.scanned + 1,
                    skipped = outcome.skipped + 1,
                    reasons = next,
                )
            }

            is IvyInboundPipeline.Result.DryLog -> outcome.copy(
                scanned = outcome.scanned + 1,
                dryLogged = outcome.dryLogged + 1,
            )
        }

    // =====================================================================
    //  薄壳：跑一轮
    // =====================================================================

    /**
     * 跑一轮。**调用方保证青藤已在会话列表页。**
     *
     * 步骤（顺序即语义，不要调整）：
     *   1. [stopCheck] 为 true → 抛 [StopSignal]
     *   2. [Ui.dumpHierarchy] → 空串则返回全 0 的 [Outcome] 并记一条日志
     *   3. [IvyConversationList.parse] → [plan] 判定「这一轮有没有行可扫」
     *   4. 逐行：再问一次 stop → `detail.detail(row.name)` → 组 [IvyInboundPipeline.Snapshot]
     *      → [IvyInboundPipeline.run] → 记账并记日志
     *   5. 返回累计的 [Outcome]
     *
     * **只抛 [StopSignal]**：其余任何异常都在这里被吞掉并记日志，
     * 返回**已经累计的** [Outcome]（不是全 0）—— 「扫到第 3 行崩了」应该留下前两行的计数。
     *
     * @param stopCheck 停止标志（由 Orchestrator 注入；null = 本层不检查停止）。
     *   每读一帧之前、每个候选行之前各问一次。
     * @param detail    会话页 XML 来源。dry-run 阶段注入 `{ "" }`。
     *   它抛异常 → 当作「这一行没拿到会话页」（空串），不中断整轮。
     * @param drafter   候选文本来源。dry-run 阶段注入 `{ null }`。
     * @param now       判定用的时间（夜间静音用）。默认取系统时钟 ——
     *   ★ 这是本层唯一读时钟的地方；[IvyInboundPipeline.run] 自己是纯函数。
     * @param features  功能开关。默认 = [defaultFeatures]（运行时从 [Env.context]
     *   读 `Features.load`）。★ 为什么默认值不是字面的 `Features.load()`：
     *   那个函数的入参是 `Context`，没有无参重载；默认参数在**调用点**求值，
     *   所以「拿不到 Context」必须在 [defaultFeatures] 里兜住，不能让它抛。
     *   默认值里夜间静音是**开着**的（02:00–08:00），凌晨跑会得到 `night_muted`，
     *   这是有意的保守方向。
     */
    fun runOnce(
        stopCheck: (() -> Boolean)?,
        detail: DetailProvider,
        drafter: Drafter,
        now: LocalDateTime = LocalDateTime.now(),
        features: Features = defaultFeatures(),
    ): Outcome {
        var outcome = Outcome()
        try {
            // ① 停止优先：连 dump 都不做。这是 body 里的第一条语句。
            //   ★ 注意 Kotlin 的默认参数在**调用点**求值：`features = defaultFeatures()`
            //     会先于 body 跑一次。所以「停止」严格来说是「先于一切设备读取」，
            //     而不是「先于读配置」；读配置那条路径本身是全 try 的，不会抛。
            stopNow(stopCheck)

            // ② 只读地读一帧
            val xml = Ui.dumpHierarchy()
            if (xml.isBlank()) {
                log("列表 dump 为空，本轮不扫任何行")
                return Outcome()
            }

            // ③ 纯解析 + 规划
            val parsed = IvyConversationList.parse(xml)
            val planned = plan(parsed)
            // ★ 用局部 val 接住再判空，不依赖「val 属性能不能 smart cast」这种细节
            val ended = planned.ended
            if (ended != null) {
                // 只记一次，不逐行刷屏：整页被拒时「每一行都失败」是没有信息量的噪声
                log("列表页不可用（reason=${Reason.HISTORY_MISSING.code}），本轮不扫任何行")
                return ended
            }
            log("列表可用，候选 ${planned.rows.size} 行")

            // ④ 逐行：stop → 取会话页 → 跑管线 → 记账
            for (row in planned.rows) {
                stopNow(stopCheck)

                val detailXml = try {
                    detail.detail(row.name)
                } catch (t: Throwable) {
                    // 提供方自己的问题不该让整轮归零；空串会让管线给出 HISTORY_MISSING
                    warn("detail 提供方异常（${t.javaClass.simpleName}），按空会话页处理")
                    ""
                }

                // 输入区检测（replyable）在管线里做（看 send_et），本层不加逻辑。
                // inputRids / sendRids 一律用 Snapshot 的默认值 —— 那是真机实测值，
                // 本层没有更好的证据，也就不去动它。
                val snapshot = IvyInboundPipeline.Snapshot(
                    listPage = parsed,
                    openedRowName = row.name,
                    // ★ 未读行已经在 plan 里被滤掉了（见 unreadEvidence），所以正常路径上
                    //   走到这里的行一律是已读行。但这里**不再写死 false**：如实转交
                    //   row.unread，让管线里那条「进入前仍有未读 → OPEN_UNCONFIRMED」
                    //   成为**真正的双保险**（万一有人绕过 plan 直接构造 Candidate 进来，
                    //   或者将来 plan 的过滤口径被改动，这道闸仍然在）。
                    rowHadUnread = row.unread,
                    detailXml = detailXml,
                    quotaLeft = 1,
                    alreadyRepliedThisMsg = false,
                )

                // ★ 用 lambda 而不是 `drafter::draft`：绑定引用对 fun interface 的
                //   SAM 方法支持依赖版本，lambda 是零歧义的写法。
                val result = IvyInboundPipeline.run(snapshot, features, now) { conv ->
                    drafter.draft(conv)
                }
                outcome = account(outcome, result)
                logResult(result)
            }

            log(
                "本轮结束：扫 ${outcome.scanned} 行，skip ${outcome.skipped}，" +
                    "dry-log ${outcome.dryLogged}，reason ${reasonCounts(outcome)}"
            )
        } catch (s: StopSignal) {
            // 用户要求停止：必须原样抛上去，不能当成「这一轮失败」吞掉
            throw s
        } catch (t: Throwable) {
            // 其余异常一律吞掉：返回**已累计**的结果，而不是假装这一轮什么都没发生
            warn(
                "异常中断（${t.javaClass.simpleName}），" +
                    "返回已累计：扫 ${outcome.scanned} 行，skip ${outcome.skipped}，" +
                    "dry-log ${outcome.dryLogged}"
            )
        }
        return outcome
    }

    // =====================================================================
    //  小工具
    // =====================================================================

    /** stop 口径和 `IvyBot.throwIfStop` 一致；只借风格，不调它的任何方法 */
    private fun stopNow(stopCheck: (() -> Boolean)?) {
        if (stopCheck?.invoke() == true) {
            throw StopSignal()
        }
    }

    /**
     * 运行时默认的 [Features]。
     *
     * `Features.load` 的入参是 `Context`，所以「默认参数」拿不到无参版本；
     * 这里按 [Env] 的口径取应用 Context，取不到就用全默认值兜住。
     * ★ 读配置失败**不**中断这一轮：dry-run 只是记账，退化成默认值比什么都不做好，
     *   而且这件事必须留痕（否则「为什么这一轮全是 night_muted」查不出来）。
     */
    private fun defaultFeatures(): Features {
        val ctx = try {
            Env.context()
        } catch (_: Throwable) {
            null
        }
        if (ctx == null) {
            warn("拿不到 Context，features 退回默认值")
            return Features()
        }
        return try {
            Features.load(ctx)
        } catch (t: Throwable) {
            warn("features 读取失败（${t.javaClass.simpleName}），退回默认值")
            Features()
        }
    }

    /**
     * 一条结论一行日志。
     *
     * `Skip`   → `skip(reason=xxx)`（reason 是固定枚举的 code，不含任何原文）
     * `DryLog` → `dry-log(N 字)`（**只有字数**：不写候选、不写行名）
     */
    private fun logResult(result: IvyInboundPipeline.Result) {
        when (result) {
            is IvyInboundPipeline.Result.Skip -> log("skip(reason=${result.reason.code})")
            is IvyInboundPipeline.Result.DryLog ->
                log("dry-log(${result.candidate.length} 字)")
        }
    }

    /** reason 计数拼成一行（枚举 code，顺序跟着 [Outcome.reasons] 的插入顺序） */
    private fun reasonCounts(outcome: Outcome): String =
        if (outcome.reasons.isEmpty()) {
            "无"
        } else {
            outcome.reasons.entries.joinToString(",") { "${it.key.code}=${it.value}" }
        }

    private fun log(msg: String) {
        // ★ 包一层 try：`android.util.Log` 在纯 JVM 单测里是 "not mocked" 会抛
        //   RuntimeException。本层是只读记账层，**日志写不出去不该让这一轮失败**
        //   （真机上它不会失败；JVM 上失败也不该把异常变成业务结果）。
        try {
            android.util.Log.i(TAG, PREFIX + msg)
        } catch (_: Throwable) {
        }
    }

    private fun warn(msg: String) {
        try {
            android.util.Log.w(TAG, PREFIX + msg)
        } catch (_: Throwable) {
        }
    }
}
