package com.love.soulmate.llm

/**
 * 生成后的机械检查 —— 用户风格硬约束的**唯一判定实现**。
 *
 * ── 为什么必须存在（2026-11-28）──
 *
 * 审计（`reply-audit2.md`）把 86 条实发回复逐条打标后，结论是：
 * 显性指纹（句号/emoji/超长/书面语）已经被压到 0，剩下的「AI 味」是**结构性**的：
 *   · 93.0%（80/86）是「A B」两段式（中间一个空格，前半接话、后半自曝）
 *   · 31.4% 以「我」开头
 *   · 长度中位 11 字，≤5 字的短反应 **0 条**（真实语料 ~30%）
 *   · 20.9% 与之前发过的完全重复（跨账号串号 + 无全局文本表）
 *
 * 这些都不是「提示词写清楚」就能保证的，只能在生成后逐条判。
 * 所以这里把审计第五部分的判定条件落成纯函数：**输入候选文本 + 上下文，输出违规项列表**。
 *
 * ── 纯函数的边界 ──
 * 本文件不碰数据库、不碰界面、不调模型、不取系统时间（`now` 由调用方传）。
 * 这样同一份实现才能被电脑上的评估脚本复用（把 prompt 喂给模型 →
 * 用同一套规则判输出），也才能在真机上单独复现某一条判定。
 *
 * ── 规则编号 ──
 * R1…R20，编号稳定，**不要重排**（报告、日志、评估脚本都引用这些编号）。
 * 审计第五部分列的 17 条判定全部落在下面，另外补了 3 条
 * （R5 省略号、R7 波浪号过量、R15 本会话内自我重复）：
 *
 *   R1  空 / 纯符号            R11 熟人词（兄弟/狗托/太菜了…）
 *   R2  超长（回复 25 / 评论 20）R12 解释自己为什么发这条
 *   R3  句号感叹号              R13 复述她最后一条（连续 ≥6 字）
 *   R4  问号（一律不用）         R14 回声（与她任一条连续 ≥8 字）
 *   R5  省略号                  R15 和本会话我说过的相同/高度相似
 *   R6  emoji                   R16 全局重复（同 peer 7 天 / 群发 24h）
 *   R7  波浪号 >1 个            R17 「我/刚」开头（最近 3 条里 ≥2 条也这样）
 *   R8  共情套话                R18 两段式（上一条也是两段式）
 *   R9  书面语                  R19 连续第二条以问题收尾
 *   R10 过度热情                R20 问她已经答过的事
 *
 * ── ★ 2026-11-28 第二轮：规则分两档（[Level]）──
 *
 * 第一版把 20 条全部当「命中即拒」，离线复测（`reply-compare.md`）暴露了新问题：
 *   · **R18 太极端**：自我介绍、约见面、报地址天然就是两段式，
 *     一律拦掉 → 合规的生成被否 → 被迫降级 → 降级词库又答非所问。
 *     实测 `synth:10`「你是哪里的来着」和 `synth:7`「你定吧 我都行」
 *     各有一半概率**整条不发**，而这两句是最该回的。
 *   · **R19 在真实节奏下基本失效**：她一问我一答，两条之间隔着她的回复，
 *     「上一条也是问句」很少成立；一旦成立又常常是正常的一问一答。
 *
 * 所以现在分成：
 *   · **HARD（硬性）**：命中就**绝不能发**。这类是「一眼机器」的客观指纹，
 *     和语境无关 —— 标点、emoji、超长、复述、重复、套话、熟人词。
 *   · **SOFT（软性）**：R17/R18/R19。只用来**在多个候选之间挑更好的**，
 *     绝不单独否决一条回复。合规的生成不会被它们丢掉。
 *
 * 生成 3 次后按「硬性违规最少 → 软性违规最少」选一条；最佳候选仍有硬性违规 → 不发。
 */
object VoiceLint {

    /**
     * 违规的严重级别。
     *
     * @property HARD 命中就绝不能发（客观机器指纹，与语境无关）
     * @property SOFT 只参与「多候选挑最好」，单独不否决一条回复
     */
    enum class Level { HARD, SOFT }

    /**
     * 一个违规项。
     *
     * @param id    稳定编号（R1…），日志/报告里用它
     * @param label 给模型看的一句话（重试时直接拼进提示词）
     * @param level 硬性 / 软性，见 [Level]
     */
    data class Violation(
        val id: String,
        val label: String,
        val level: Level = Level.HARD,
    )

    /** 本次会话里我发过的一条（旧→新），用来判「我开头」「两段式」「问句连续」 */
    data class Mine(val text: String)

    /** 全局已发文本的一条记录（跨账号）。只带归一化所需的原始文本 */
    data class SentRecord(val peer: String, val text: String, val at: Long)

    /**
     * 判定所需的全部上下文。
     *
     * @param peer          当前会话的对方昵称（同 peer 去重要用）
     * @param mine          本次会话里我已发出的回复（旧→新，最后一个是最近的）
     * @param herMsgs       她的消息（旧→新），最后一条是「她刚说」
     * @param answeredFacts 她已答过的事实词（职业/城市等），用于「别问已答过的」
     * @param recentSent    全局已发文本（建议取最近 7 天，**全账号**）
     */
    data class Ctx(
        val peer: String = "",
        val mine: List<String> = emptyList(),
        val herMsgs: List<String> = emptyList(),
        val answeredFacts: List<String> = emptyList(),
        val recentSent: List<SentRecord> = emptyList(),
    )

    // ---------- 阈值（改这里就等于改规则，报告里引用的就是这些数）----------

    /** R2 长度上限。my-voice 实测最长的一档是 15-20 字，25 是硬上限 */
    const val MAX_LEN = 25

    /** 评论的长度上限（用户要求 5-20 字；比回复更严，评论长了像小作文） */
    const val MAX_LEN_COMMENT = 20

    /** R13 复述判定：与她最后一条的**连续**重合字数 ≥6 即算复述 */
    const val RESTATE_MIN = 6

    /** R14 回声判定：与她任一条的连续重合字数 ≥8 即算回声 */
    const val ECHO_MIN = 8

    /** R15/R16 归一化后编辑距离 ≤2 视为「高度相似」 */
    const val SIMILAR_DISTANCE = 2

    /** R18 两段式：往前看几条我发的话（看 1 条 = 「上一条也是两段式就违规」） */
    const val SEG_LOOKBACK = 1

    /** R17 开头词：往前看几条我发的话里有几条以「我」或「刚」开头 */
    const val HEAD_LOOKBACK = 3

    /** R17 阈值：最近 3 条里 ≥2 条以「我」或「刚」开头 → 这条别再用这两个字开头 */
    const val HEAD_REPEAT = 2

    /** R19 连续问题：往前看几条（1 = 上一条也是问题就违规） */
    const val QUESTION_LOOKBACK = 1

    /** 同 peer 去重窗口：7 天内发过相同/高度相似文本就算重复（任一账号） */
    const val DUP_SAME_PEER_MS = 7L * 24 * 3600_000

    /** 防群发窗口：24 小时内把一字不差的同一句发给多人就算群发 */
    const val DUP_ANY_PEER_MS = 24L * 3600_000

    /** R16 防群发阈值：24 小时内同一句（一字不差）已发给 ≥N 个其他人 → 拦 */
    const val MASS_SEND_MIN_PEERS = 3

    // ---------- 词表 ----------

    /** R8 共情套话（她说累/难受时模型最爱写的，一句都不用） */
    private val EMPATHY = listOf(
        "我理解", "听起来", "确实不容易", "我懂", "能理解", "心疼",
        "辛苦你了", "抱抱", "别难过", "会好起来的", "感同身受",
    )

    /** R9 书面语 / 评论员腔 */
    private val FORMAL = listOf(
        "或许", "较为", "非常", "很高兴认识", "很开心认识", "不妨",
        "想必", "颇为", "其实我觉得", "总体而言", "不得不说",
        "值得", "建议你", "个人认为",
    )

    /** R10 过度热情 */
    private val OVERT = listOf(
        "真的呀", "太棒了", "超喜欢", "哇塞", "好棒", "爱了爱了", "太厉害了",
    )

    /**
     * R11 熟人才用的词。
     *
     * my-voice 的语料**多来自熟人和群聊**，「兄弟 / 笑死 / 狗托 / 太菜了」
     * 是特定关系才用的。对象是刚认识的女生时用这些词，一眼就不是正常对话。
     */
    private val BUDDY = listOf(
        "兄弟", "狗托", "太菜了", "老铁", "哥们", "铁子", "家人们", "大佬",
        "牛逼", "卧槽", "他妈", "特么",
    )

    /** R12 解释自己为什么发这条（句首） */
    private val EXPLAIN_HEADS = listOf(
        "看到", "因为", "所以", "本来想", "刚看到", "想着", "由于", "既然",
    )

    /** 疑问收尾字符（my-voice：疑问不用问号，用这些字收尾） */
    private const val Q_TAILS = "啊吗吧呢嘛"

    // ---------- 入口 ----------

    /**
     * 判定一条回复候选。
     *
     * @param text 候选文本（模型输出；**没有任何降级词库**，见 Replier 的说明）
     * @param ctx  上下文
     * @param now  当前时间（毫秒），去重窗口要用
     * @param strictStructure true = 回复（查两段式/我开头/连续问句）；false = 评论（放宽这三条）
     */
    fun checkReply(
        text: String,
        ctx: Ctx,
        now: Long = System.currentTimeMillis(),
        strictStructure: Boolean = true,
    ): List<Violation> {
        val t = text.trim()
        val out = ArrayList<Violation>()

        // ── R1 空 / 纯符号 ──
        if (t.isEmpty()) return listOf(Violation("R1", "输出是空的"))
        val han = t.count { it in '\u4e00'..'\u9fff' }
        if (han == 0 && t.none { it.isLetterOrDigit() }) {
            return listOf(Violation("R1", "输出只有符号没有字"))
        }

        // ── R2 超长 ──
        //   评论的上限更低（20 字）：用户明确要求「评论长度 5-20 字」。
        val maxLen = if (strictStructure) MAX_LEN else MAX_LEN_COMMENT
        if (t.length > maxLen) {
            out.add(Violation("R2", "太长（${t.length} 字，上限 $maxLen）：砍到 2-8 字"))
        }

        // ── R3 句号 / 感叹号 ──
        if (t.any { it == '。' || it == '！' || it == '!' }) {
            out.add(Violation("R3", "有句号或感叹号，全部去掉"))
        }

        // ── R4 问号 ──
        if (t.any { it == '？' || it == '?' }) {
            out.add(Violation("R4", "不要问号，疑问用「啊/吗/吧/呢/嘛」收尾"))
        }

        // ── R5 省略号 ──
        if (t.contains("…") || t.contains("...") || t.contains("。。")) {
            out.add(Violation("R5", "不要省略号"))
        }

        // ── R6 emoji ──
        if (containsEmoji(t)) {
            out.add(Violation("R6", "不要 emoji"))
        }

        // ── R7 波浪号过量 ──
        if (t.count { it == '~' || it == '～' } > 1) {
            out.add(Violation("R7", "「~」一条最多一个"))
        }

        // ── R8 共情套话 ──
        EMPATHY.firstOrNull { t.contains(it) }?.let {
            out.add(Violation("R8", "「$it」是共情套话，不要写"))
        }

        // ── R9 书面语 ──
        FORMAL.firstOrNull { t.contains(it) }?.let {
            out.add(Violation("R9", "「$it」是书面语，不要写"))
        }

        // ── R10 过度热情 ──
        OVERT.firstOrNull { t.contains(it) }?.let {
            out.add(Violation("R10", "「$it」太热情了，他不用这种词"))
        }

        // ── R11 熟人才用的词 ──
        BUDDY.firstOrNull { t.contains(it) }?.let {
            out.add(Violation("R11", "「$it」是对熟人和群里才用的词，对刚认识的女生不用"))
        }

        // ── R12 解释自己为什么发这条 ──
        EXPLAIN_HEADS.firstOrNull { t.startsWith(it) }?.let {
            out.add(Violation("R12", "不要解释自己为什么发这条（「$it…」）"))
        }

        // ── R13 复述她的话（连续 ≥6 字重合）──
        val herLast = ctx.herMsgs.lastOrNull()?.let { norm(it) } ?: ""
        val tNorm = norm(t)
        if (herLast.isNotEmpty() && tNorm.isNotEmpty()) {
            val run = longestCommonRun(tNorm, herLast)
            if (run >= RESTATE_MIN) {
                out.add(Violation("R13", "复述了她的话（连续 $run 字和她最后一条一样），换个说法"))
            }
        }

        // ── R14 回声（与她任一条连续 ≥8 字重合）──
        if (tNorm.isNotEmpty()) {
            ctx.herMsgs.dropLast(1).forEach { h ->
                val n = norm(h)
                if (n.isEmpty()) return@forEach
                val run = longestCommonRun(tNorm, n)
                if (run >= ECHO_MIN) {
                    out.add(Violation("R14", "和她之前说过的某句重复了 $run 字"))
                    return@forEach
                }
            }
        }

        // ── R15 和本次会话里我说过的重复 ──
        ctx.mine.forEach { m ->
            val n = norm(m)
            if (n.isEmpty()) return@forEach
            if (n == tNorm) {
                out.add(Violation("R15", "这句你这次会话已经说过了：「${m.take(12)}」"))
                return@forEach
            }
            if (editDistance(n, tNorm) <= SIMILAR_DISTANCE) {
                out.add(Violation("R15", "和你说过的「${m.take(12)}」太像了，换个说法"))
                return@forEach
            }
        }

        // ── R16 全局重复（发送前还会用 [duplicateReason] 再判一次）──
        //   ① 同一个人：7 天内（任一账号）相同或编辑距离 ≤2 → 拦
        //   ② 不同的人：只在 24 小时内把**一字不差**的同一句发给 ≥3 个其他人才拦（防群发），
        //     不再用编辑距离 ——★ 第三轮（2026-11-28）：「你做什么工作」「多大了」「哪里的」
        //     这类只有一个答案的问题，对不同人的回答几乎一样，旧规则会把正常的事实性回答
        //     当重复拦掉 → 整条不发（见 reply-compare.md 第三轮）。
        //   ★ 「对谁发过」不参与账号过滤：跨账号串号产生的重复，peer 也一样，
        //     如果只按「当前账号」查，就正好漏掉审计查出来的那 18 条。
        if (tNorm.isNotEmpty()) {
            var hitSamePeer = false
            val massPeers = HashSet<String>()
            for (r in ctx.recentSent) {
                val rn = norm(r.text)
                if (rn.isEmpty()) continue
                val age = now - r.at
                if (age < 0 || age > DUP_SAME_PEER_MS) continue
                if (ctx.peer.isNotBlank() && r.peer == ctx.peer &&
                    (rn == tNorm || editDistance(rn, tNorm, SIMILAR_DISTANCE) <= SIMILAR_DISTANCE)
                ) {
                    hitSamePeer = true
                    if (massPeers.size >= MASS_SEND_MIN_PEERS) break
                }
                if (age <= DUP_ANY_PEER_MS && rn == tNorm &&
                    ctx.peer.isNotBlank() && r.peer != ctx.peer && r.peer.isNotBlank()
                ) {
                    massPeers.add(r.peer)
                    if (hitSamePeer || massPeers.size >= MASS_SEND_MIN_PEERS) break
                }
            }
            if (hitSamePeer) {
                out.add(Violation("R16", "这句 7 天内已经发给过她了，换一句"))
            } else if (massPeers.size >= MASS_SEND_MIN_PEERS) {
                out.add(
                    Violation(
                        "R16",
                        "这句 24 小时内已经一字不差地发给 ${massPeers.size} 个人了，换一句",
                    )
                )
            }
        }

        if (!strictStructure) return out

        // ── 以下是 SOFT（软性）规则 ──
        //
        // ★ 2026-11-28 第二轮：这三条**不否决**回复，只用来在多个候选之间挑更好的。
        //   理由见文件头注释：R18 会把「自我介绍 / 约见面」这种天然两截的话拦死，
        //   而 R19 在「她一问我一答」的正常节奏里也会误拦。

        // ── R17 「我/刚」开头（最近 3 条里 ≥2 条以这两个字开头才提示）──
        //   ★ 第三轮（2026-11-28）：复测里 14.8% 的回复以「刚」开头（真实语料 0.2%），
        //     「刚」成了「我」之后的新模板，和「我」一起算。见 reply-compare.md 第三轮。
        val recentHeads = ctx.mine.takeLast(HEAD_LOOKBACK)
        val myHeadCount = recentHeads.count {
            it.trim().startsWith("我") || it.trim().startsWith("刚")
        }
        if ((t.startsWith("我") || t.startsWith("刚")) && myHeadCount >= HEAD_REPEAT) {
            out.add(
                Violation(
                    "R17",
                    "你最近 ${recentHeads.size} 条里已经有 $myHeadCount 条以「我」或「刚」开头了，" +
                        "这条最好别再用这两个字开头",
                    Level.SOFT,
                )
            )
        }

        // ── R18 两段式（上一条也是两段式才提示）──
        if (isTwoSegment(t)) {
            val prevSame = ctx.mine.takeLast(SEG_LOOKBACK).any { isTwoSegment(it) }
            if (prevSame) {
                out.add(
                    Violation(
                        "R18",
                        "上一句已经是「接话 + 空格 + 自曝」两段式了，这条最好换个结构" +
                            "（自我介绍、约见面这类需要分两句说的情况除外）",
                        Level.SOFT,
                    )
                )
            }
        }

        // ── R19 连续第二条以问题收尾 ──
        if (endsWithQuestion(t)) {
            val prevQ = ctx.mine.takeLast(QUESTION_LOOKBACK).any { endsWithQuestion(it) }
            if (prevQ) {
                out.add(
                    Violation(
                        "R19",
                        "上一条已经是个问题了，这条最好别再问，给内容不给问题",
                        Level.SOFT,
                    )
                )
            }
        }

        // ── R20 问她已经答过的事（疑问句里出现已答事实词）──
        if (endsWithQuestion(t)) {
            ctx.answeredFacts.firstOrNull { f -> f.length >= 2 && t.contains(f) }?.let {
                out.add(Violation("R20", "「$it」她已经答过了，不要再问"))
            }
        }

        return out
    }

    /**
     * 全局重复判定（发送前的最后一道闸）。
     *
     * 和 R16 是**同一套规则**，抽出来是为了让 Orchestrator 在「真正发送之前」
     * 还能再问一次「这句和已发记录撞不撞」，而不用把阈值抄第二遍。
     *
     * @return 命中的原因（给日志和重生成提示用）；无重复返回 null
     */
    fun duplicateReason(
        peer: String,
        text: String,
        recentSent: List<SentRecord>,
        now: Long = System.currentTimeMillis(),
    ): String? {
        val tNorm = norm(text)
        if (tNorm.isEmpty()) return null
        var samePeer: String? = null
        val massPeers = HashSet<String>()
        for (r in recentSent) {
            val rn = norm(r.text)
            if (rn.isEmpty()) continue
            val age = now - r.at
            if (age < 0 || age > DUP_SAME_PEER_MS) continue
            if (peer.isNotBlank() && r.peer == peer && samePeer == null &&
                (rn == tNorm || editDistance(rn, tNorm, SIMILAR_DISTANCE) <= SIMILAR_DISTANCE)
            ) {
                samePeer = r.text
            }
            if (age <= DUP_ANY_PEER_MS && rn == tNorm &&
                peer.isNotBlank() && r.peer != peer && r.peer.isNotBlank()
            ) {
                massPeers.add(r.peer)
            }
            if (samePeer != null && massPeers.size >= MASS_SEND_MIN_PEERS) break
        }
        return when {
            samePeer != null -> "7 天内已经发给过她了：「${samePeer.take(16)}」"
            massPeers.size >= MASS_SEND_MIN_PEERS ->
                "这句 24 小时内已经一字不差地发给 ${massPeers.size} 个人了"
            else -> null
        }
    }

    // ---------- 判定工具（全部纯函数）----------

    /** 归一化：去掉空白和所有标点、符号，只留汉字/字母/数字 */
    fun norm(s: String): String = buildString {
        for (c in s) {
            if (c in '\u4e00'..'\u9fff' || c.isLetterOrDigit()) append(c)
        }
    }

    /** 最长公共**连续**子串长度（用于复述/回声判定） */
    fun longestCommonRun(a: String, b: String): Int {
        if (a.isEmpty() || b.isEmpty()) return 0
        val n = a.length
        val m = b.length
        var best = 0
        var prev = IntArray(m + 1)
        var cur = IntArray(m + 1)
        for (i in 1..n) {
            for (j in 1..m) {
                cur[j] = if (a[i - 1] == b[j - 1]) prev[j - 1] + 1 else 0
                if (cur[j] > best) best = cur[j]
            }
            val tmp = prev
            prev = cur
            cur = tmp
            java.util.Arrays.fill(cur, 0)
        }
        return best
    }

    /**
     * 编辑距离（Levenshtein），带提前退出。
     *
     * @param limit 超过它就返回 limit+1（只需要知道「是否 ≤2」）
     */
    fun editDistance(a: String, b: String, limit: Int = Int.MAX_VALUE): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        if (kotlin.math.abs(a.length - b.length) > limit) return limit + 1
        val n = a.length
        val m = b.length
        var prev = IntArray(m + 1) { it }
        var cur = IntArray(m + 1)
        for (i in 1..n) {
            cur[0] = i
            var rowMin = cur[0]
            for (j in 1..m) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
                if (cur[j] < rowMin) rowMin = cur[j]
            }
            if (rowMin > limit) return limit + 1
            val tmp = prev
            prev = cur
            cur = tmp
        }
        return prev[m]
    }

    /**
     * 是不是「两段式」：恰好**一个**空格，两侧各自成句（各 ≥2 个汉字）。
     *
     * 沿用审计的判定：`先喝口水 我请你吃冰的` → 两段式；
     * `这样啊` / `我八点起 全靠咖啡撑着 真的困`（两个空格）→ 不算。
     */
    fun isTwoSegment(s: String): Boolean {
        val t = s.trim()
        if (t.isEmpty()) return false
        val parts = t.split(' ').filter { it.isNotBlank() }
        if (parts.size != 2) return false
        return parts[0].length >= 2 && parts[1].length >= 2
    }

    /** 以问题收尾（无问号，用「啊/吗/吧/呢/嘛」） */
    fun endsWithQuestion(s: String): Boolean {
        val t = s.trim().trimEnd('~', '～', ' ')
        if (t.isEmpty()) return false
        return t.last() in Q_TAILS
    }

    /** 含 emoji：覆盖 U+1F300-1FAFF / U+2600-27BF / U+FE0F / U+1F000-1F0FF */
    fun containsEmoji(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            if (cp in 0x1F300..0x1FAFF || cp in 0x2600..0x27BF ||
                cp == 0xFE0F || cp in 0x1F000..0x1F0FF ||
                cp in 0x2190..0x21FF || cp in 0x2B00..0x2BFF
            ) return true
            i += Character.charCount(cp)
        }
        return false
    }

    /** 规则编号 → 级别。改规则级别只改这里。 */
    private val SOFT_IDS = setOf("R17", "R18", "R19")

    /** 这条规则是软性的（只用来挑最好的候选，不否决） */
    fun isSoft(id: String): Boolean = id in SOFT_IDS

    /** 只留硬性违规 */
    fun hardOf(vs: List<Violation>): List<Violation> = vs.filter { it.level == Level.HARD }

    /** 只留软性违规 */
    fun softOf(vs: List<Violation>): List<Violation> = vs.filter { it.level == Level.SOFT }

    /**
     * 多候选择优：**硬性违规最少 → 软性违规最少**。
     *
     * ── 为什么不是「第一个通过的」──
     *   模型每次生成都是独立采样（temperature 0.9），三次里经常有
     *   「一条硬性干净但软性 2 条」和「一条硬性干净软性 0 条」并存。
     *   取第一条会把更好的丢掉。而旧的「不过就继续生成」在第三次仍不过时
     *   只能降级/放弃 —— 明明前两次里已经有能用的候选。
     *
     * ── 平手怎么办 ──
     *   硬性、软性都相同 → 取**先出现的**（生成顺序靠前的通常更贴近指令）。
     *
     * @param candidates [(文本, 违规列表)]，按生成顺序
     * @return 最佳候选；候选为空返回 null。**调用方仍要检查它的硬性违规是否为空**
     */
    fun bestOf(candidates: List<Pair<String, List<Violation>>>): Pair<String, List<Violation>>? {
        if (candidates.isEmpty()) return null
        return candidates.minByOrNull { (_, vs) ->
            hardOf(vs).size * 1000 + softOf(vs).size
        }
    }

    /** 全部规则编号（报告/评估脚本用它核对条数） */
    val RULE_IDS: List<String>
        get() = listOf(
            "R1", "R2", "R3", "R4", "R5", "R6", "R7", "R8", "R9", "R10",
            "R11", "R12", "R13", "R14", "R15", "R16", "R17", "R18", "R19", "R20",
        )

    /** 硬性规则编号（命中即不发） */
    val HARD_RULE_IDS: List<String>
        get() = RULE_IDS.filter { !isSoft(it) }

    /** 软性规则编号（只影响择优） */
    val SOFT_RULE_IDS: List<String>
        get() = RULE_IDS.filter { isSoft(it) }
}
