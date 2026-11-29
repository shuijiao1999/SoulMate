package com.love.soulmate.llm

/**
 * 生成「同城广场帖子」的评论内容。
 *
 * ── 为什么单独一个文件，不塞进 [Replier] ──
 * Replier 里的 generateOpener / generateOpenerFromHome 都是「私聊开场白」，
 * 要求是「5-12 字、问她一个问题、能接出下一句」。
 * 评论完全不是一回事：
 *   · 评论是**公开**的，所有人（包括帖主的朋友）都能看到
 *   · 评论区不能显得像搭讪，得像「路过的人留了一句」
 *   · 评论不该带问题（问了帖主不一定回，反而显得急）
 *   · 评论短的更自然，长了像小作文，容易被当成营销号
 *
 * 分开写还有个好处：以后要调评论风格，不会碰到私聊那条已经调好的 prompt。
 *
 * ── 风格依据（用户本人的真实说话习惯，见 my-voice 统计）──
 *   · 中位数 8 字，68% 不超过 10 字
 *   · 句末标点（。！？）占比 1.1% —— 基本不用
 *   · 疑问句用「啊 / 吗 / 吧 / 呢」收尾，不用问号
 *   · 高频词：感觉 / 就是 / 可以 / 确实 / 怎么
 *   · 不复述对方原话（复述 = 一眼假）
 *   · 不夸好看（廉价，且评论区全是这种）
 *
 * ── 为什么评论要「不带钩子」──
 * 评论的唯一目的是**在她那儿留个印象**，让她点进我主页。
 * 所以评论要有信息量（我是什么人 / 我的看法），但不要钓鱼。
 * 加了「要不要认识一下」这种钩子，反而像微商。
 */
object CommentWriter {

    /**
     * 生成一条评论。
     *
     * @param postContent 帖子正文（纯图帖传空串）
     * @param authorName  帖主昵称（仅用于日志，不给模型——给了容易写出「XX你好」）
     * @param ip          帖主 IP 属地，可为空
     * @return 评论内容；素材不足或模型失败返回 null
     */
    fun generate(postContent: String, authorName: String, ip: String): String? {
        val body = postContent.trim()

        // 帖子太短（「哈喽」「？」）就别硬评 —— 只能写出「哈哈哈」这种废话，
        // 反而暴露是机器人在刷评论。
        if (body.length < 8) {
            android.util.Log.i("SoulMate", "CommentWriter: $authorName 的帖子太短，不评")
            return null
        }

        val prompt = buildString {
            append("你在目标应用的「同城广场」刷到一条帖子，想留一条评论。\n\n")
            append("帖子内容：\n")
            append(body).append("\n")
            if (ip.isNotBlank()) {
                append("\n她显示在同城（").append(ip).append("）。\n")
            }
            append("\n写一条评论。硬性要求：\n")
            append("- 5-20 个字，短一点更好，绝对不能超过 20 个字\n")
            append("- 不要用句号、感叹号、省略号、问号\n")
            append("- 不要问问题（评论不是搭讪，问了显得急）\n")
            append("- 必须让人看出你认真看了这条内容（提到她写的具体东西）\n")
            append("- 不要复述她的话，要接出你自己的反应或看法\n")
            append("- 不要夸她好看 / 夸身材（评论区全是这种，很廉价）\n")
            append("- 不要用「小姐姐」「美女」「你好」\n")
            append("- 可以自嘲、可以吐槽、可以说点自己的情况\n")
            append("- 语气像刷手机时随手留的一句，不要像评论员写作文\n")
            append("\n只输出评论本身，不要引号，不要解释。")
        }

        return generateWith(COMMENT_MAX_TOKENS, prompt, body)
    }

    /**
     * 评论类调用的 maxTokens。
     *
     * ★ 2026-11-28：评论目标 5-20 字，150 个 token 足够。
     *   和回复一样，额度越宽越容易写成「评论员腔」的长句。
     */
    internal const val COMMENT_MAX_TOKENS = 150

    /** 生成后的重试次数上限（含首次） */
    private const val MAX_ATTEMPTS = 3

    /**
     * 生成 + 过 [VoiceLint] + 带原因重试。
     *
     * ── 为什么评论也过同一个 lint ──
     *   用户要求「套用同一套长度、标点、不复述、不解释规则」。
     *   但不是所有规则都适合评论：
     *     · R17（我开头）/R18（两段式）/R19（连续问句）只看「回复序列」，
     *       评论是单条、公开的，`strictStructure = false` 直接跳过这三条
     *     · 其余（长度/标点/emoji/复述/书面语/共情套话/熟人词）照样判
     *
     * ── 为什么这里不需要「择优」这一步（2026-11-28 第二轮核对过）──
     *   评论走 `strictStructure = false`，而 R17/R18/R19 正好是仅有的三条软性规则，
     *   所以**评论能命中的每一条都是硬性**。「任一条违规就不发」和
     *   「硬性不为空就不发」在这里完全等价 —— 保持现在的直白写法即可。
     *   如果以后给评论放开结构类规则，这里要改成和 [Replier] 一样的候选择优。
     *
     * @param postBody 帖子正文，作为「复述」判定的对照（不能照抄帖主的话）
     */
    internal fun generateWith(maxTokens: Int, prompt: String, postBody: String): String? {
        val lintCtx = VoiceLint.Ctx(
            herMsgs = listOf(postBody),
            // 评论没有「我说过的话」序列，结构类规则不适用
            mine = emptyList(),
            answeredFacts = emptyList(),
            recentSent = emptyList(),
        )
        var lastViolations: List<VoiceLint.Violation> = emptyList()
        var apiOk = 0

        repeat(MAX_ATTEMPTS) { attempt ->
            val p = if (attempt == 0 || lastViolations.isEmpty()) {
                prompt
            } else buildString {
                append(prompt)
                append("\n\n【上一版不合格，必须改】\n")
                lastViolations.forEach { append("· ").append(it.label).append("\n") }
                append("重写一条，不要重复上一版的说法。")
            }

            val r = Llm.ask(PromptStore.commentSystem(), p, maxTokens)
            if (!r.ok) {
                android.util.Log.w("SoulMate", "CommentWriter: 调用失败 ${r.error}")
                return@repeat
            }
            apiOk++

            var text = Llm.unwrap(r.text)
            // 评论的格式修正比回复严：问号直接去掉（评论不该带问题）
            if (!check(text)) text = autoFix(text)
            if (text.isBlank()) return@repeat

            val bad = VoiceLint.checkReply(text, lintCtx, strictStructure = false)
            // strictStructure=false 时命中的全是硬性规则（见上面注释），所以「空即通过」
            if (bad.isEmpty()) return text

            lastViolations = bad
            android.util.Log.i(
                "SoulMate",
                "CommentWriter: 第 ${attempt + 1} 版不合格（" +
                    bad.joinToString("；") { it.id + ":" + it.label } + "）原文「${text.take(24)}」"
            )
        }

        if (apiOk == 0) {
            android.util.Log.w("SoulMate", "CommentWriter: 未发送：模型接口没调通，这条评论不发")
            return null
        }
        android.util.Log.w(
            "SoulMate",
            "CommentWriter: 未发送：连续 $MAX_ATTEMPTS 次都有硬性违规 " +
                "（${lastViolations.joinToString("；") { it.id }}）"
        )
        return null
    }

    /**
     * 修正格式问题。
     *
     * 模型经常写「确实。」「太真实了！」这种带标点的，
     * 或者偶尔写长成小作文。格式问题不该整条丢掉，修一下还能用。
     *
     * ★ 2026-11-28：截断阈值从 16 改成 [VoiceLint.MAX_LEN_COMMENT]（20），
     *   和 `check()` / lint 的 R2 保持一致。原来三处各写一个数（16/18/20），
     *   改一处另两处就对不上。
     */
    fun autoFix(text: String): String {
        var t = text.trim()
        t = t.trim('"', '\'', '「', '」', '“', '”', ' ')
        t = t.replace("。", " ").replace("！", " ").replace("!", " ")
            .replace("…", " ").replace("...", " ")
            .replace("\n", " ").trim()
        // 评论不该带问号：句尾问号直接去掉（内容本身留着）
        t = t.replace("？", "").replace("?", "").trim()
        if (t.length > VoiceLint.MAX_LEN_COMMENT) {
            val cut = t.take(VoiceLint.MAX_LEN_COMMENT)
            t = cut.substringBeforeLast(' ').ifBlank { cut }
        }
        return t.replace(Regex("""\s{2,}"""), " ").trim()
    }

    /**
     * 校验。规则比私聊开场白更严（评论是公开的，写崩了很丢人）。
     *
     * 只管「能不能拿去发」这一层的格式；
     * 风格判定（复述/书面语/共情套话/熟人词…）全部在 [VoiceLint]，
     * 由 [generateWith] 调用。
     */
    fun check(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (t.length > VoiceLint.MAX_LEN_COMMENT) return false
        if (t.contains("。") || t.contains("！") || t.contains("!")) return false
        if (t.contains("？") || t.contains("?")) return false
        // 明显的非人类输出
        if (t.startsWith("{") || t.contains("\"text\"")) return false
        if (t.startsWith("评论：") || t.startsWith("回复：")) return false
        // 廉价的通用评论 / 一开口就搭讪的
        //
        // ★ 2026-11-27（Q3）在原来的「小姐姐/美女/你好/在吗/私聊」后面补了
        //   「认识」「交个朋友」「小纸条」：青藤的评论区更"正经"，
        //   「能认识一下吗」这种半句就出戏，而且青藤底部还有个「小纸条」按钮，
        //   评论里出现这个词会让人以为在引导私信。
        val banned = listOf(
            "小姐姐", "美女", "你好", "在吗", "私聊",
            "认识", "交个朋友", "小纸条",
        )
        if (banned.any { t.contains(it) }) return false
        return true
    }
}
