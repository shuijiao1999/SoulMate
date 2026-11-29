package com.love.soulmate.llm

import com.love.soulmate.platform.Msg
import com.love.soulmate.platform.Profile

/**
 * 回复生成 + 质量校验。
 *
 * ── 2026-11-28 改造（用户反馈：回复有 AI 味 / 没结合上下文）──
 *
 * 改动分三层，各自解决一个问题：
 *
 * ① **提示词**从 `res/raw/reply_system.txt` 读（见 [PromptStore]），
 *    不再硬编码在这个文件里 —— 电脑上的评估脚本要能读到一字不差的同一段。
 *
 * ② **上下文块**重写：先单列「她刚说」，再给「最近的对话」（带说话人和大致时间）、
 *    「我之前说过的」、「她的资料（简介/起因能拿到就给）」、
 *    「她已答过的事（不要再问）」、「最近已经发过的句子（不要重复）」。
 *    原来只有一段扁平的对话文本，模型不知道自己说过什么、也不知道自己问过什么。
 *
 * ③ **生成后机械检查**从「长度 + 句号」扩展成 [VoiceLint] 的 20 条判定。
 *    审计实测的证据：93% 的旧回复是「接话 + 空格 + 自曝」两段式、31% 以「我」开头、
 *    ≤5 字短反应 0 条 —— 这些都不是提示词说一句就能保证的，必须逐条判。
 *
 * ── ★ 2026-11-28 第二轮（离线复测 `reply-compare.md` 之后改的）──
 *
 * 第一版把 20 条规则全部当「命中即拒」，并且在一轮全不合格时降级到 15 句固定短句。
 * 复测证明这带来两个**比原问题更糟**的后果：
 *
 *   · **R18 太极端**：自我介绍（「籍贯+城市」）、约见面（「某地标附近」）
 *     天然就是两段式，一律拦掉 → 合规的生成被否 → 被迫降级。
 *     实测 `synth:10`「你是哪里的来着」和 `synth:7`「你定吧 我都行」
 *     各有一半概率**整条不发**，而这两句是最该回的。
 *
 *   · **降级词库跨语境**：她只回「嗯」却发「不好讲啊」（答了个不存在的问题）、
 *     聊 cos 缝衣服却发图片池的「这是哪儿啊」（完全错频）、
 *     同一对会话连发「今天累死了」「今天挺闲的」（语义自相矛盾）。
 *
 * 现在：
 *   ① 规则分两档 —— 硬性 17 条（命中绝不发）/ 软性 3 条（R17/R18/R19，只用于择优）
 *   ② 生成最多 3 次，**全部留作候选**，按「硬性最少 → 软性最少」选一条
 *   ③ 最佳候选仍有硬性违规 → **不发**，日志写清是哪几条
 *   ④ **彻底删掉降级词库** —— 宁可这一条不回，也绝不发一句和语境无关的话
 */
object Replier {

    /**
     * 回复类调用的 maxTokens。
     *
     * ★ 2026-11-28：从 4096 降到 150。
     *   回复目标是 2-8 字，150 个 token 已经给了 10 倍余量（模型偶尔会先写一句
     *   「好的，这句可以：」再给正文，[Llm.unwrap] 会剥掉）。
     *   4096 的问题不是慢，而是**给了模型写长文的额度**：
     *   额度越宽，越容易滑向「解释 + 举例 + 收尾」的书面语结构。
     */
    const val REPLY_MAX_TOKENS = 150

    /** 生成后最多重试几次（含首次） */
    private const val MAX_ATTEMPTS = 3

    // 硬冷淡：她这么说就是不想聊了
    private val COLD = setOf(
        ".", "。", "呃", "哦", "嗯", "哈哈", "嗯嗯", "哦哦", "哦哦哦",
        "嗯嗯嗯", "没有", "不知道", "。。"
    )

    // 软收尾：她在礼貌地结束，不该硬接
    private val SOFT_END = listOf(
        "慢慢来", "随缘", "好的吧", "你忙吧", "不打扰了", "改天聊",
        "有空再说", "再说吧", "看情况", "睡了", "先这样"
    )

    /**
     * 用户在界面上选的可接受地区（省级）。
     *
     * ★ 2026-11-27 修：原来这里是一张写死的表（上海 + 江苏各市 + 浙江各市），
     * 界面上改地区对「回复 / 同城私聊 / 同城评论」都不生效，只有删除逻辑跟着走，
     * 两边对不上。现在只有这一份，由 Orchestrator 在配置变化时写入。
     */
    @Volatile
    var regions: Set<String> = com.love.soulmate.engine.Features.DEFAULT_REGIONS

    /** 属地显示到市的时候，按市归到省（Soul 多数显示省级，个别显示到市） */
    private val CITY_PROVINCE = mapOf(
        "南京" to "江苏", "苏州" to "江苏", "无锡" to "江苏", "常州" to "江苏",
        "南通" to "江苏", "徐州" to "江苏", "扬州" to "江苏", "镇江" to "江苏",
        "泰州" to "江苏", "盐城" to "江苏", "淮安" to "江苏", "连云港" to "江苏",
        "宿迁" to "江苏",
        "杭州" to "浙江", "宁波" to "浙江", "温州" to "浙江", "嘉兴" to "浙江",
        "湖州" to "浙江", "绍兴" to "浙江", "金华" to "浙江", "衢州" to "浙江",
        "舟山" to "浙江", "台州" to "浙江", "丽水" to "浙江",
    )
    private val FAR_IP = listOf("徐州", "连云港", "宿迁", "淮安", "盐城", "丽水", "衢州", "温州")

    // ---------- ★ 降级词库已删除（2026-11-28 第二轮）----------
    //
    // ── 为什么删掉 ──
    //   第一版在一轮生成全不合格时，从 15 句固定短句里挑一条发出去。
    //   离线复测（`reply-compare.md` §三）证明这是**新增的、比没有更糟的风险**：
    //     · 她只回「嗯」（没提问）→ 发了「不好讲啊」，等于答了一个不存在的问题
    //     · 她聊 cos 缝衣服（没发图）→ 发了图片池的「这是哪儿啊」，完全错频
    //     · 她连发语音问「怎么办呀」→ 发了「今天挺闲的」，答非所问
    //     · 同一对会话连续降级出「今天累死了」和「今天挺闲的」，语义自相矛盾
    //   根因是**按字面分池、不看语义**，池子用尽后还会跨池张冠李戴。
    //
    // ── 现在怎么处理「生成不合格」──
    //   改用 [pickBest]：3 次生成全部留下来，按「硬性违规最少 → 软性违规最少」择优。
    //   软性违规（R17/R18/R19）**不导致丢弃** —— 它们只是「不够好」，
    //   不是「像机器」。只有最佳候选仍有硬性违规时才不发，并记日志说明具体是哪几条。
    //
    //   宁可这一条不回，也绝不发一句和语境无关的话。

    // ---------- System prompt ----------

    /**
     * 组装完整的 system prompt。
     *
     * 结构：模板（res/raw/reply_system.txt）+ 人设事实 + 收尾约束。
     *
     * ★ `Persona.style` 字段现在**拼进去了**（原来只拼 factsBlock，style 是死字段）。
     *   用户的风格自定义优先于模板里的默认口径 —— 模板给的是「审计统计出的默认值」，
     *   用户在设置里改了就按用户的来。
     */
    private fun systemPrompt(p: Persona? = null): String {
        val persona = p ?: com.love.soulmate.core.Env.context()?.let { Persona.load(it) }
            ?: Persona()
        return buildString {
            appendLine(PromptStore.replySystem())
            appendLine()
            appendLine(persona.factsBlock())
            if (persona.style.isNotBlank() && persona.style != Persona.DEFAULT_STYLE) {
                appendLine()
                appendLine("【用户自己补充的说话风格（优先于上面的长度/标点口径）】")
                appendLine(persona.style)
            }
            appendLine()
            appendLine("只输出一句话本身，不要 JSON，不要解释。")
        }
    }

    // ---------- 基础判定（给 Orchestrator 用）----------

    fun isCold(text: String): Boolean = text.trim() in COLD

    fun isSoftEnd(text: String): Boolean = SOFT_END.any { text.contains(it) }

    /**
     * 属地是否放行。
     *
     * ★ 加一层防误判：只有「看起来像地名」的才参与判断。
     *   踩坑：「水象星座」曾被当成 IP，把一条正常会话整条跳过。
     *   现在要求：2-6 个字符、纯中文（不含数字/符号）、无「星座/座/岁/恋爱」等非地名词。
     */
    fun ipAllowed(ip: String): Boolean {
        if (ip.isBlank()) return true
        if (!looksLikeCity(ip)) return true          // 不像地名 → 不拿来卡人
        if (regions.any { ip.contains(it) }) return true
        return CITY_PROVINCE[ip.trim()]?.let { it in regions } == true
    }

    fun isFar(ip: String): Boolean {
        if (ip.isBlank()) return false
        if (!looksLikeCity(ip)) return false
        return FAR_IP.any { ip.contains(it) }
    }

    /** 粗略判断是不是地名 */
    fun looksLikeCity(s: String): Boolean {
        val t = s.trim()
        if (t.length !in 2..6) return false
        if (!t.all { it in '\u4e00'..'\u9fff' }) return false
        val banned = listOf("星座", "座", "岁", "恋爱", "朋友", "毕业", "单身",
            "希望", "在线", "刚刚", "匹配", "星球", "认证", "共同", "属地")
        return banned.none { t.contains(it) }
    }

    /** 纯提问判定：没有任何自曝内容 */
    fun isPureQuestion(text: String): Boolean {
        val t = text.trim()
        if (t.contains("？") || t.contains("?")) return true
        if (t.endsWith("吗") || t.endsWith("呢") || t.endsWith("吧") || t.endsWith("嘛")) {
            if (!t.contains("我")) return true
        }
        if (!t.contains("我") && t.contains("你")) return true
        return false
    }

    /** 话题打转检测：最近 12 条里同一片段出现 ≥3 次 */
    fun topicRounds(msgs: List<Msg>): Pair<Int, String> {
        val recent = msgs.takeLast(12)
        if (recent.size < 4) return 0 to ""
        val text = recent.joinToString("") { it.text }
        val han = text.filter { it in '\u4e00'..'\u9fa5' }
        if (han.length < 8) return 0 to ""

        val counts = HashMap<String, Int>()
        for (n in intArrayOf(2, 3)) {
            for (i in 0..(han.length - n)) {
                val w = han.substring(i, i + n)
                counts[w] = (counts[w] ?: 0) + 1
            }
        }
        val stop = setOf(
            "可以", "什么", "这个", "那个", "就是", "不是", "没有", "还是", "觉得",
            "知道", "一个", "我们", "你们", "他们", "所以", "因为", "但是", "而且",
            "然后", "已经", "应该", "可能", "一下", "一样", "不过", "有点", "好像",
            "其实", "不知道", "可以了", "什么的"
        )
        stop.forEach { counts.remove(it) }
        val top = counts.maxByOrNull { it.value } ?: return 0 to ""
        return if (top.value >= 3) top.value to top.key else 0 to ""
    }

    // ---------- 外部上下文 ----------

    /**
     * 调用方额外能给的东西（拿不到就留空，**不要编**）。
     *
     * @param origin      这次对话的起因（从哪条帖子/动态/奇遇铃来的）
     * @param signature   对方简介/签名（`person.signature`；界面上读不到就是空）
     * @param age         对方年龄（读得到才有）
     * @param recentSent  最近 7 天我发过的全部文本（**跨账号**），用于全局查重
     */
    data class Extras(
        val origin: String = "",
        val signature: String = "",
        val age: String = "",
        val recentSent: List<VoiceLint.SentRecord> = emptyList(),
    )

    // ---------- 生成 ----------

    /**
     * 生成一条回复。返回 null 表示放弃（调用方会跳过这个会话）。
     *
     * @param msgs    完整对话历史（旧→新）
     * @param profile 她的资料
     * @param name    她的昵称
     * @param extras  额外上下文（起因/简介/全局已发文本）
     * @param peerKey 会话键（用于全局查重里「同一个 peer」的判定，默认用 name）
     */
    fun generate(
        msgs: List<Msg>,
        profile: Profile,
        name: String,
        extras: Extras = Extras(),
        peerKey: String = name,
    ): String? {
        if (msgs.isEmpty()) return null

        val now = System.currentTimeMillis()
        val compressed = ContextCompressor.compress(msgs)
        val herLast = msgs.lastOrNull { it.side == "her" }?.text?.trim() ?: ""

        // 本次会话里我已经发过的话（旧→新）。
        // ★ 这是 VoiceLint 判「我开头/两段式/连续问句/别重复自己」的依据，
        //   也是提示词里【我之前说过的】的数据源 —— 审计指出这段原来完全缺失。
        val mine = msgs.filter { it.side == "me" && it.text.isNotBlank() }
            .map { it.text.trim() }

        val answered = ContextCompressor.answeredFacts(msgs)

        val lintCtx = VoiceLint.Ctx(
            peer = peerKey,
            mine = mine,
            herMsgs = msgs.filter { it.side == "her" }.map { it.text },
            answeredFacts = answered,
            recentSent = extras.recentSent,
        )

        val base = buildPrompt(
            compressed = compressed,
            profile = profile,
            name = name,
            herLast = herLast,
            mine = mine,
            answered = answered,
            extras = extras,
            recentSent = extras.recentSent,
            now = now,
            msgs = msgs,
        )

        // ── 生成 3 次，每次都留下来候选，最后按硬性/软性违规数择优 ──
        //
        // ★ 2026-11-28 第二轮改法（`reply-compare.md` §三）：
        //   原来「第一次通过就 return，第三次还不过就降级」有两个毛病：
        //     ① 丢掉前面已经可用的候选 —— 明明第 2 次是干净的，
        //        第 3 次却偏偏写得带句号，于是整条被降级
        //     ② 降级词库跨语境挑句子（她只回「嗯」却发「不好讲啊」），比不发更糟
        //   现在：软性违规（R17/R18/R19）**不导致丢弃**，只用来排名；
        //   只有**硬性违规**才决定「这条到底能不能发」。
        val candidates = ArrayList<Pair<String, List<VoiceLint.Violation>>>()
        var lastViolations: List<VoiceLint.Violation> = emptyList()
        var apiCalls = 0             // 真正调通模型接口的次数

        repeat(MAX_ATTEMPTS) { attempt ->
            // 重试时把上一版命中的违规项带回去（硬性 + 软性都带：
            // 软性的那句「最好换个结构」对模型也是有用的指引，只是不强制）
            val prompt = if (attempt == 0) base else buildRetryPrompt(base, lastViolations)
            val r = Llm.ask(systemPrompt(), prompt, REPLY_MAX_TOKENS)
            if (!r.ok) {
                // 网络/额度类失败：换 prompt 也没用，但要给下一次机会（偶发超时）
                android.util.Log.w("SoulMate", "Replier: 第 ${attempt + 1} 次调用失败 ${r.error}")
                return@repeat
            }
            apiCalls++

            var text = Llm.unwrap(r.text)

            // 格式性修正先做（去句号/感叹号/截断）——这些是纯格式，内容通常是好的
            if (!check(text)) text = autoFix(text)
            if (text.isBlank()) return@repeat

            val bad = VoiceLint.checkReply(text, lintCtx, now)
            candidates.add(text to bad)

            // 硬性、软性全空 → 不用再试了，这就是最好的
            if (bad.isEmpty()) {
                android.util.Log.i("SoulMate", "Replier: 第 ${attempt + 1} 版完全合格「${text.take(30)}」")
                return text
            }

            lastViolations = bad
            android.util.Log.i(
                "SoulMate",
                "Replier: 第 ${attempt + 1} 版" +
                    "（硬 ${VoiceLint.hardOf(bad).size} / 软 ${VoiceLint.softOf(bad).size}）" +
                    "「${text.take(30)}」 ${bad.joinToString("；") { it.id }}"
            )
        }

        // ── 一次都没调通模型接口 → 不发并记日志 ──
        if (apiCalls == 0) {
            android.util.Log.w(
                "SoulMate",
                "Replier: 未发送：模型接口 $MAX_ATTEMPTS 次都没调通，这条不发"
            )
            return null
        }

        // ── 择优：硬性违规最少 → 软性违规最少 ──
        val best = VoiceLint.bestOf(candidates)
        if (best == null) {
            android.util.Log.w("SoulMate", "Replier: 未发送：$MAX_ATTEMPTS 次都是空输出，这条不发")
            return null
        }

        val (bestText, bestBad) = best
        val hard = VoiceLint.hardOf(bestBad)
        val soft = VoiceLint.softOf(bestBad)

        if (hard.isNotEmpty()) {
            // 最佳候选仍有硬性违规 → **不发**，日志写清楚是哪几条
            android.util.Log.w(
                "SoulMate",
                "Replier: 未发送：硬性违规 ${hard.joinToString("；") { it.id + ":" + it.label }}" +
                    "（最佳候选「${bestText.take(24)}」，共 ${candidates.size} 个候选）"
            )
            return null
        }

        // 没有硬性违规 → 发。软性违规只记日志，不拦
        if (soft.isNotEmpty()) {
            android.util.Log.i(
                "SoulMate",
                "Replier: 采用「${bestText.take(30)}」" +
                    "（软性提示 ${soft.joinToString("、") { it.id }}，不拦发送）"
            )
        }
        return bestText
    }

    /**
     * 拼 user prompt（第一版）。
     */
    private fun buildPrompt(
        compressed: ContextCompressor.Compressed,
        profile: Profile,
        name: String,
        herLast: String,
        mine: List<String>,
        answered: List<String>,
        extras: Extras,
        recentSent: List<VoiceLint.SentRecord>,
        now: Long,
        msgs: List<Msg>,
    ): String {
        // 小红书来的资料带「简介:/标签:/关系:」前缀（由 XhsBot.readPeerProfile 写入，
        // Replier 靠前缀判断语境）。前缀是内部约定，拼进 prompt 前剥掉，否则模型看到的是
        // 「她的资料：关系:互相关注 简介:xxx」这种怪句子。Soul 的「星球:」保留原样。
        val display = { s: String ->
            val xhsPrefix = listOf("简介:", "标签:", "关系:").firstOrNull { s.startsWith(it) }
            if (xhsPrefix != null) s.removePrefix(xhsPrefix).trim() else s
        }

        val fromXhs = profile.raw.any { it.startsWith("简介:") || it.startsWith("标签:") }
        val lastLen = msgs.last().text.length

        return buildString {
            // ① 她刚说 —— 单列，优先级最高
            //    审计 §5.2：她最后一条原来只是 10 条历史里的第 10 条，
            //    没有单列，模型容易把注意力放在更早的、更长的内容上。
            if (herLast.isNotBlank()) {
                append("【她刚说】").append(herLast).append("\n\n")
            }

            // ② 最近的对话（带说话人和大致时间）
            append(compressed.toPromptText(now)).append("\n\n")

            // ③ 我之前说过的 —— 审计指出这块完全缺失，是「重复自我介绍」的直接原因
            if (mine.isNotEmpty()) {
                append("【我之前在这个会话里说过的（不要重复这些内容）】\n")
                mine.takeLast(5).forEach { append("· ").append(it).append("\n") }
                append("\n")
            }

            // ④ 她的资料：能拿到多少给多少，**拿不到的那项就不出现**
            append("【她的资料】\n")
            append("昵称：").append(name).append("\n")
            if (extras.age.isNotBlank()) append("年龄：").append(extras.age).append("\n")
            if (profile.ip.isNotBlank()) append("地区：").append(profile.ip).append("\n")
            if (extras.signature.isNotBlank()) {
                append("简介：").append(extras.signature).append("\n")
            }
            val tags = profile.raw.map(display).filter { it.isNotBlank() }
            if (tags.isNotEmpty()) {
                val label = if (fromXhs) "主页标签" else "引力签/认证"
                append(label).append("：").append(tags.take(8).joinToString(" / ")).append("\n")
            }
            if (profile.match.isNotBlank()) append("匹配度：").append(profile.match).append("\n")
            if (extras.origin.isNotBlank()) {
                append("这次对话的起因：").append(extras.origin).append("\n")
            }
            append("\n")

            // ⑤ 她已答过的事 —— 不要再问
            if (answered.isNotEmpty()) {
                append("【她已经答过的事（不要再问这些）】")
                append(answered.joinToString("、")).append("\n\n")
            }

            // ⑥ 最近发过的句子 —— 明确列为禁例
            //    ★ 取最近 8 条，只给文本；跨账号，防的就是审计里那 20.9% 的重复。
            val recent = recentSent.sortedByDescending { it.at }.take(8)
            if (recent.isNotEmpty()) {
                append("【最近已经发过的句子（这些不要再发一遍，也不要改一两个字）】\n")
                recent.forEach { append("· ").append(it.text.take(20)).append("\n") }
                append("\n")
            }

            // ⑦ 动态硬规则
            val extra = ArrayList<String>()

            if (fromXhs) {
                extra.add(
                    "【语境】这是小红书私聊，不是 Soul。她可能是看了你的评论/笔记才聊起来的，" +
                        "不要提 Soul、引力签、匹配度、星球这些词。"
                )
            }

            val (rounds, hotWord) = topicRounds(msgs)
            if (rounds >= 3) {
                extra.add("【硬规则】「$hotWord」这个话题已经聊了 $rounds 轮，这条绝对不能出现相关词，必须换新话题。")
            }

            if (lastLen <= 3) {
                extra.add(
                    "【硬规则】她上一条只有 $lastLen 个字，在收力。这条给内容，不给问题：\n" +
                        "✅ 说一句你此刻的状态、刚做的事、具体的细节（2-10 字就够）\n" +
                        "❌ 禁止提问、禁止问号结尾、禁止追问「在忙吗」"
                )
            }

            val unread = msgs.filter {
                it.side == "her" && it.text.startsWith("[语音") && !it.text.contains("转写:")
            }
            if (unread.isNotEmpty()) {
                extra.add(
                    "【硬规则】带 [语音] 的是语音消息，你听不到内容。\n" +
                        "❌ 绝对不要猜测语音说了什么，不要因为看到「晚上」「桌球」「礼物」" +
                        "这类词就以为她在说这些——那是界面按钮，不是聊天内容。\n" +
                        "✅ 只根据已转写的内容和文字消息回。"
                )
            }

            val multiVoice = msgs.lastOrNull { it.text.contains("她连发") }
            if (multiVoice != null) {
                extra.add(
                    "【硬规则】她刚才**连发了多条语音**，那是一段话被切开说的，" +
                        "不是多个话题。\n" +
                        "✅ 必须把它们当成**一整段意思**综合理解后再回\n" +
                        "✅ 如果几条语音前后补充同一件事，就针对那件事回\n" +
                        "❌ 不要只回应最后一条语音\n" +
                        "❌ 不要逐条点评\n" +
                        "❌ 不要提「语音」这个词"
                )
            }

            val mbti = profile.raw.firstOrNull { it.startsWith("认证:") }?.removePrefix("认证:")
            if (!mbti.isNullOrBlank()) {
                extra.add("【素材】她是 $mbti。如果要提，用轻松的方式带一句，别当话题主体。")
            }

            val common = profile.raw.firstOrNull { it.startsWith("共同点:") }?.removePrefix("共同点:")
            if (!common.isNullOrBlank()) {
                extra.add("【素材】你们都在 $common。这是很自然的话题点。")
            }

            if (isFar(profile.ip)) {
                extra.add("【提示】她在${profile.ip}，离上海不近。现在别急着谈见面，先把话说上头。")
            }

            if (extra.isNotEmpty()) append(extra.joinToString("\n"))

            append("\n生成一条回复。")
        }.trim()
    }

    /**
     * 拼重试 prompt：**带着上一版的违规原因**重写。
     *
     * 审计 §5.5 指出旧实现重试时 prompt 完全不变，模型大概率再犯同样的错；
     * 把命中的违规项直接写进去，通过率明显更高。
     *
     * ★ 2026-11-28 第二轮：硬性和软性分开写。
     *   硬性用「必须改」，软性用「尽量」——
     *   如果软性也写成「必须改」，模型会为了避开两段式而写出更别扭的句子
     *   （实测代价：自我介绍、约见面被逼成一整句长文）。
     */
    private fun buildRetryPrompt(base: String, violations: List<VoiceLint.Violation>): String {
        if (violations.isEmpty()) return base
        val hard = VoiceLint.hardOf(violations)
        val soft = VoiceLint.softOf(violations)
        return buildString {
            append(base)
            if (hard.isNotEmpty()) {
                append("\n\n【上一版有硬性问题，必须改】\n")
                hard.forEach { append("· ").append(it.label).append("\n") }
            }
            if (soft.isNotEmpty()) {
                append("\n【上一版还可以更好（改了更好，改不动也没关系）】\n")
                soft.forEach { append("· ").append(it.label).append("\n") }
            }
            append("重写一句，不要重复上一版的说法。")
        }
    }

    // ---------- 追加一条（multiReply）----------

    /**
     * 生成「追加一条」的后续消息（同一会话连续回复多条）。
     *
     * ── 场景 ──
     * 第一句回完后，紧接着再说一句。不是追问她，而是**补充自己的想法**。
     *
     * ── 和第一句的区别（硬约束）──
     *   ① **绝对不能再提问**（第一句已经问过了，再问就是连环追问，很烦）
     *   ② 必须换角度：第一句说的是 A，这句要说 B
     *   ③ 可以更短（2-8 字）
     *   ④ 不能重复第一句里的词
     *
     * @param msgs 完整对话历史（含我刚发的那一句）
     * @param previous 我刚发的第一句（用于去重）
     * @param profile 她的资料
     * @return 追加的消息，失败返回 null
     */
    fun generateFollowUp(
        msgs: List<Msg>,
        previous: String,
        profile: Profile,
        extras: Extras = Extras(),
        peerKey: String = "",
    ): String? {
        if (msgs.isEmpty() || previous.isBlank()) return null

        val now = System.currentTimeMillis()
        // 上下文带上我刚发的那句，让模型知道「已经说过什么」
        val ctxText = ContextCompressor.compress(msgs).toPromptText(now)
        val mine = msgs.filter { it.side == "me" }.map { it.text.trim() } + previous

        val lintCtx = VoiceLint.Ctx(
            peer = peerKey,
            mine = mine,
            herMsgs = msgs.filter { it.side == "her" }.map { it.text },
            answeredFacts = ContextCompressor.answeredFacts(msgs),
            recentSent = extras.recentSent,
        )

        val prompt = buildString {
            append("【最近的对话】\n").append(ctxText).append("\n\n")
            append("我刚发了一句：「").append(previous).append("」\n\n")
            append("现在想**紧接着再补一句**（同一个连发，不是新话题）。要求：\n")
            append("- 2-8 字，比上一句更短\n")
            append("- 绝对不能提问（上一句已经问过了，再问就是连环追问）\n")
            append("- 不能重复上一句用过的词\n")
            append("- 上面「最近的对话」里我说过的意思也不要再说一遍\n")
            append("- 补充一个新角度：自嘲、画面、具体细节都行\n")
            append("- 感觉像是一个人在连着自言自语，不是在对话\n")
        }

        // ★ 2026-11-28 第二轮：followUp 也改成分档。
        //   第一版这里对 lint 的**任何**违规都 return null，包括 R18 两段式 ——
        //   追加句 2-8 字本来就很难是两段式，一旦模型写成两段式，
        //   明明内容没问题也被丢掉。现在同样只按硬性违规否决。
        val candidates = ArrayList<Pair<String, List<VoiceLint.Violation>>>()
        var apiCalls = 0
        repeat(2) { attempt ->
            val r = Llm.ask(systemPrompt(), prompt, REPLY_MAX_TOKENS)
            if (!r.ok) {
                android.util.Log.w("SoulMate", "Replier(followUp): 调用失败 ${r.error}")
                return@repeat
            }
            apiCalls++

            var text = Llm.unwrap(r.text)
            if (!check(text)) text = autoFix(text)
            if (text.isBlank()) return@repeat

            // 硬校验：不能有问号（这是追加句，不许再问）——
            // 这一条是**追加句自身的定义**，不是风格规则，所以保持直接丢
            if (text.contains("?") || text.contains("？")) return@repeat

            // 不能和上一句太像（同上，是追加句的定义）
            if (text.trim() == previous.trim() ||
                VoiceLint.editDistance(VoiceLint.norm(text), VoiceLint.norm(previous)) <= 2
            ) return@repeat

            val bad = VoiceLint.checkReply(text, lintCtx, now)
            if (bad.isEmpty()) return text
            candidates.add(text to bad)
            android.util.Log.i(
                "SoulMate",
                "Replier(followUp): 第 ${attempt + 1} 版" +
                    "（硬 ${VoiceLint.hardOf(bad).size} / 软 ${VoiceLint.softOf(bad).size}）" +
                    "「${text.take(24)}」"
            )
        }

        if (apiCalls == 0) {
            android.util.Log.w("SoulMate", "Replier(followUp): 未发送：模型接口没调通，这条追加不发")
            return null
        }
        val best = VoiceLint.bestOf(candidates) ?: return null
        val hard = VoiceLint.hardOf(best.second)
        if (hard.isNotEmpty()) {
            android.util.Log.w(
                "SoulMate",
                "Replier(followUp): 未发送：硬性违规 ${
                    hard.joinToString("；") { it.id + ":" + it.label }
                }（最佳候选「${best.first.take(24)}」）"
            )
            return null
        }
        return best.first
    }

    // ---------- 开场白 ----------

    /**
     * 生成「同城主动私聊」的开场白。
     *
     * ── 和 generate() 的区别 ──
     * generate() 是「延续已有对话」，有上下文可接。
     * 这个是「从零开始搭话」，唯一素材是：
     *   · 她的帖子内容（这是最重要的 —— 从帖子私聊，她那边会显示引用）
     *   · 她的资料卡（认证/引力签/共同点）
     *
     * ── 质量要求 ──
     * 好的开场白必须**明显看过她的帖子**，不是通用寒暄。
     * 例：她写「想找个00~05的上海独生子」，可以接「我99的 差一岁算及格吗」
     *     她写「半个阿宅 steam彩六」，可以接「彩六打了多久 我最近在打R6」
     */
    fun generateOpener(
        name: String,
        profile: Profile,
        postContent: String,
    ): String? {
        // 素材太少就别硬生成 —— 会写出「哈喽」这种没人想回的废话
        val hasPost = postContent.trim().length >= 8
        val hasProfile = profile.raw.isNotEmpty()
        if (!hasPost && !hasProfile) return null

        val tags = profile.raw.take(8).joinToString(" / ")
        val ip = profile.ip.ifBlank { "未知" }

        val prompt = buildString {
            append("你要主动私聊一个人。\n\n")
            if (hasPost) {
                append("她的帖子：\n")
                append(postContent).append("\n\n")
            } else {
                append("她没发帖子内容。\n\n")
            }
            append("她的资料：").append(tags.ifBlank { "（无）" }).append("\n")
            append("IP属地：").append(ip).append("\n\n")
            append("生成一句开场白。要求：\n")
            append("- 5-12 字（超过 20 字就废了）\n")
            append("- 不用句号、感叹号、问号；要问就用「啊/吗/吧/呢」收尾\n")
            if (hasPost) {
                append("- 必须让我看出你看过她的帖子（提到她写的具体内容）\n")
            } else {
                append("- 从她的引力签/认证里挑一个具体的点切入\n")
            }
            append("- 可以自曝一点自己的情况\n")
            append("- 不要用「你好」「在吗」「嗨」这种通用开场\n")
            append("- 不要写成「X 这名字有点意思」这种模板句\n")
            append("- 不要夸她好看（很廉价）\n")
            append("- 不要问「你是做什么的」这种查户口\n")
            append("\n只输出那一句话本身。")
        }

        return retryGenerate(prompt)
    }

    /**
     * 基于「她的主页」生成开场白。
     *
     * ── 和 [generateOpener] 的区别 ──
     * generateOpener 用于「广场帖子私聊」——素材是一个帖子。
     * 这个用于「灵魂匹配」——素材是她主页的签名 + 多条瞬间 + 灵魂画像。
     *
     * @param homeText 已经整理好的主页素材（见 UserHome.HomeInfo.toPromptText）
     */
    fun generateOpenerFromHome(
        name: String,
        profile: Profile,
        homeText: String,
    ): String? {
        if (homeText.trim().length < 8) return null

        val prompt = buildString {
            appendLine("你刚匹配到一个女生，要跟她打招呼。")
            appendLine()
            appendLine("她的主页资料：")
            appendLine(homeText.trim())
            appendLine()
            appendLine("生成一句开场白。要求：")
            appendLine("- 5-14 字（超过 20 字就废了）")
            appendLine("- 不用句号、感叹号、问号；要问就用「啊/吗/吧/呢」收尾")
            appendLine("- 必须提到她主页里的具体内容（签名原话、某条瞬间里的事）")
            appendLine("- 优先接「瞬间」而不是标签 —— 瞬间是她自己写的话，更真实")
            appendLine("- 如果瞬间里有具体的事（面试/工作/心情/吐槽），就接那件事")
            appendLine("- 可以顺带自曝一点自己的情况，显得自然")
            appendLine("- 不要用「你好」「在吗」「嗨」这种通用开场")
            appendLine("- 不要写成「X 这名字有点意思」这种模板句")
            appendLine("- 不要夸她好看（廉价）")
            appendLine("- 不要问「你是做什么的」这种查户口")
            appendLine("- 不要复述她的原话，要接出下一句")
            appendLine()
            append("只输出那一句话本身，不要引号不要解释。")
        }

        return retryGenerate(prompt)
    }

    /** 带重试 + 自动修正的生成（内部用） */
    private fun retryGenerate(prompt: String): String? {
        repeat(2) {
            val r = Llm.ask(systemPrompt(), prompt, REPLY_MAX_TOKENS)
            if (!r.ok) return null
            var text = Llm.unwrap(r.text)
            if (!check(text)) text = autoFix(text)
            if (check(text)) return text
        }
        return null
    }

    // ---------- 格式修正 ----------

    /**
     * 自动修正不规范的输出。
     *
     * 模型有时会写「九点了。」这种带句号的，或者稍微超长。
     * 与其丢弃，不如修一下 —— 这些规则纯粹是格式，内容通常是好的。
     *
     * ★ 2026-11-28：问号不再「合并成一个」，而是**直接去掉**。
     *   旧实现允许 1 个问号（`q > 1` 才拒），和提示词里「问号全部禁止」自相矛盾，
     *   审计专门点出这条口径冲突。现在统一：问号一律不留。
     *   要去掉的是「句末问号」，句子本身留着 —— 「你玩什么？」→「你玩什么」，
     *   `check` 之后仍然可能被判「以问题收尾」（VoiceLint R19），那是另一回事。
     */
    fun autoFix(text: String): String {
        var t = text.trim()
        // 去掉包裹的引号
        t = t.trim('"', '\'', '「', '」', '“', '”', ' ')
        // 去句号/感叹号/省略号/问号（换行也去掉）
        t = t.replace("。", " ").replace("！", " ").replace("!", " ")
            .replace("？", " ").replace("?", " ")
            .replace("…", " ").replace("...", " ")
            .replace("\n", " ").trim()
        // 超长就截到 20 字以内（VoiceLint.MAX_LEN 之内），尽量在空格处断开
        if (t.length > 20) {
            val cut = t.take(20)
            t = cut.substringBeforeLast(' ').ifBlank { cut }
        }
        // 压缩多余空格
        return t.replace(Regex("""\s{2,}"""), " ").trim()
    }

    /**
     * 基本可读性校验（格式层的门槛，不判风格）。
     *
     * 风格判定全部在 [VoiceLint]，这里只管「这段话能不能拿去发」：
     * 非空、长度、没有明显非人类输出。
     */
    fun check(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (t.length > VoiceLint.MAX_LEN) return false
        if (t.contains("。") || t.contains("！") || t.contains("!")) return false
        if (t.contains("？") || t.contains("?")) return false
        // 明显的非人类输出：JSON 残留、解释文字
        if (t.startsWith("{") || t.contains("\"text\"")) return false
        if (t.startsWith("回复：") || t.startsWith("答：")) return false
        return true
    }
}
