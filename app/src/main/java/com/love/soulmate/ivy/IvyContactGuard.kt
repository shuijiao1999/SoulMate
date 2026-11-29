package com.love.soulmate.ivy

import java.text.Normalizer
import java.util.Locale

/**
 * 青藤聊天里「她在提微信 / QQ / 换联系方式」的**只读语义信号检测**。
 *
 * ── 这个文件存在的原因 ──
 *   2026-11-28 的决定：先把「这条消息能不能被自动化碰」这件事判准，且**只判不动**。
 *   判断只需要一段文本，和 Android、无障碍、UI dump、模型都无关，
 *   所以做成纯函数，在 JVM 上就能把规则焊死。
 *
 * ── 三个硬约束（写进类型，不靠自觉）──
 *   1. 不 import 任何 Android 类；不读文件、不读 SharedPreferences、不联网、
 *      不取当前时间。输入只有一段字符串，输出只有一个不可变的 [Verdict]。
 *   2. **没有「发消息」这个出口**。[Verdict] 里没有 SEND / reply / send 之类字段，
 *      也没有任何地方会拼一句话出去。本期它只是「查一下有没有信号」。
 *   3. **不接任何运行入口**：本文件不被 IvyBot / Orchestrator / Monitor 引用，
 *      也没有 main。将来要接，必须由调用方显式调用 [scan]，逐条 review。
 *
 * ── 为什么「宁可拦截提及」，而不是判断她是不是真想加 ──
 *   误拦的代价：日志里多一条「本来不会自动处理」，人自己看一眼，零损失。
 *   漏放的代价：自动化去接一条「本来该由人来的」消息，损失不可逆。
 *   所以下面所有规则都朝「多拦」偏，并且明确**放弃**两类常见的「精细化」：
 *     · 不做否定词整体豁免：「不想加微信」「别留联系方式了」「微信就算了」
 *       全部照样命中。否定词判断在这类句子里极不可靠
 *       （「微信不方便，加QQ吧」里的「不」和「加」混在一起，
 *        任何「有否定词就放过」的规则都会把它漏掉）。
 *     · 不做「只在问句里才算」之类的意图分类：那是模型的事，不是这里的事。
 *   一句话总结：**只判「提没提」，不判「想不想」**。
 *
 * ── 文本归一化（为什么这么做）──
 *   a. NFKC：把全角/兼容字符压成标准形。
 *      「ＱＱ」「ｖｘ」「ＷｅＣｈａｔ」→「qq」「vx」「wechat」。
 *   b. 小写（[Locale.ROOT]，避免土耳其语的 i 问题）：「Qq」「WeChat」都能命中。
 *   c. 去掉零宽/格式字符（Cf 类）：`微\u200B信` 这种插零宽的写法照样命中。
 *   d. 空白**分两种视角**，这是本文件唯一需要仔细看的细节：
 *      · 纯 ASCII 关键词（wechat / weixin / vx / qq）在「保留空白」的文本上匹配，
 *        并要求 **ASCII 字母边界**：前后不能紧贴 a-z/A-Z。
 *        理由：`vx` 是极短的串，`avx`、`xvx` 这种必须排除；
 *        `qq` 更不能在 `abqqcd`、`qqq` 里命中，否则普通英文词/拟声词全是误报。
 *        数字**允许**贴边：`qq123456`、`vx9527` 正是最常见的写法。
 *        反过来，空格隔开的 `we chat`、`v x` 不算命中 —— 要求「连续书写」，
 *        否则普通英文句子 "we chat every day" 会被当成微信号。
 *      · 含中文的关键词（微信 / 扣扣 / 联系方式 …）在**去掉空白**的文本上匹配，
 *        不加边界。理由：中文里插空格是典型的规避写法（`微 信`），
 *        而中文关键词几乎不存在「词内误伤」——「微信」两个字连在一起就是微信。
 *
 * ── 输出怎么被未来消费（本期不接）──
 *   [Verdict.blocked] 直接就是「这一条含联系方式语义」的布尔值，
 *   可以喂给 `IvyInboundPolicy.IvyInboundInput.contactSignal`。
 *   但本文件**故意不 import** 那个策略：两个文件各自独立，谁都不依赖谁，
 *   免得将来改一边就逼着改另一边。要接的时候由调用方写一行 `guard.blocked`。
 */
object IvyContactGuard {

    /**
     * 命中的信号种类。`code` 是日志里约定的字符串，别随手改名。
     *
     * ★ 只有「渠道」这一维，没有 MEET / 邀约之类：
     *   那是 [com.love.soulmate.llm.InviteDetector] 的活，这里不重复实现，
     *   也不去改它（用户明确要求不动现有 InviteDetector）。
     */
    enum class Channel(val code: String) {
        /** 微信：中文「微信」/ wechat / weixin / vx / v信 */
        WECHAT("wechat"),

        /** QQ：qq / QQ号 / 扣扣 */
        QQ("qq"),

        /** 没点名渠道、但明说要换联系方式（「留个联系方式」） */
        CONTACT_EXCHANGE("contact_exchange"),
    }

    /** 一次命中：哪个渠道、被哪个写法触发 */
    data class Hit(
        val channel: Channel,
        /** 命中的那个写法（归一化后的词，如「微信」「qq」），只用于日志 */
        val matched: String,
    ) {
        /** 给人看的中文说明，写 dry-run 日志用；测试不断言它的措辞 */
        val note: String
            get() = when (channel) {
                Channel.WECHAT -> "提到微信「$matched」"
                Channel.QQ -> "提到QQ「$matched」"
                Channel.CONTACT_EXCHANGE -> "提到交换联系方式「$matched」"
            }
    }

    /**
     * 检测结论。**故意只有「命中了什么」这一种信息**，
     * 没有任何「已处理 / 已回复」之类会诱使调用方去发消息的字段。
     */
    data class Verdict(
        /** 按 [Channel] 声明顺序排列，同一渠道最多一条 */
        val hits: List<Hit> = emptyList(),
    ) {
        /** 只要命中任意一个渠道就算「有信号」—— 这就是给只读策略用的那个布尔值 */
        val blocked: Boolean get() = hits.isNotEmpty()

        /** 命中的渠道去重集合，方便测试与日志按渠道聚合 */
        val channels: Set<Channel> get() = hits.mapTo(LinkedHashSet<Channel>()) { it.channel }

        /** 一句话说明；没命中时说清楚「没提到」而不是留空 */
        val note: String
            get() = if (hits.isEmpty()) "没提到微信/QQ/交换联系方式"
            else hits.joinToString("；") { it.note }
    }

    /**
     * 关键词表。顺序 = 输出的命中顺序，保持稳定便于日志对比。
     *
     * 每一行都在注释里写明「为什么要它」和「它可能误伤什么」，
     * 因为这份表的取舍就是本文件全部的判断力所在。
     */
    private val TOKENS: Map<Channel, List<String>> = linkedMapOf(
        Channel.WECHAT to listOf(
            // 中文正写法。含在「加个微信」「微信多少」「微信不方便」里都能命中。
            // 会误伤：「微信支付」这类纯叙事 —— 但按「宁可拦截提及」，接受。
            "微信",
            // 英文正写法。要求 ASCII 字母边界（"mywechat" 不算，"加我wechat" 算）。
            "wechat",
            // 拼音写法。
            "weixin",
            // 最短也最脏的一个：只在前后都不是字母时才算（"avx" 不算，"vx123" 算）。
            "vx",
            // 「v信」是中文语境里的常见替代写法；含中文，走去空白匹配。
            "v信",
        ),
        Channel.QQ to listOf(
            // 「qq」「QQ」→ 小写后同一个；「QQ号」「qq123456」靠数字/中文贴边命中。
            // 明确不在 abqqcd / qqq 里命中，见 [asciiBoundaryOk]。
            "qq",
            // 中文谐音。
            "扣扣",
        ),
        Channel.CONTACT_EXCHANGE to listOf(
            // 只收「没点名渠道但明说要联系方式」的写法。
            // 点名渠道的（加个微信、QQ号多少）已经被上面两组覆盖，不必重复。
            "联系方式",
            "留个联系",
            "加个联系",
            "交换联系",
            "换个联系",
            "怎么联系",
            "留个号",
        ),
    )

    /**
     * 唯一入口。纯函数：同样的输入永远同样的输出，没有全局状态、没有副作用。
     *
     * @param text 要判的那一段文本（一条消息正文 / 一段历史拼接都行）
     * @return 命中列表；空列表 = 没提到任何联系方式
     */
    fun scan(text: String): Verdict {
        if (text.isBlank()) return Verdict()

        // 两种视角各归一化一次：ASCII 关键词要「连续书写」，中文关键词要「去掉空白」。
        val spaced = normalize(text, keepWhitespace = true)
        if (spaced.isEmpty()) return Verdict()
        val compact = normalize(text, keepWhitespace = false)

        val hits = ArrayList<Hit>(TOKENS.size)
        for ((channel, tokens) in TOKENS) {
            val matched = tokens.firstOrNull { token ->
                // 纯 ASCII 的走边界匹配，含中文的走去空白匹配（见文件头 d 段）
                if (token.isAsciiOnly()) {
                    containsAsciiToken(spaced, token)
                } else {
                    compact.contains(token)
                }
            } ?: continue
            hits += Hit(channel, matched)
        }
        return Verdict(hits)
    }

    /**
     * 扫多段文本（比如最近几条历史），按渠道去重合并。
     * 用途：将来只读策略想把「她这几句里有没有提过联系方式」一起判。
     */
    fun scanAll(texts: List<String>): Verdict {
        if (texts.isEmpty()) return Verdict()
        val merged = LinkedHashMap<Channel, Hit>()
        for (t in texts) {
            for (h in scan(t).hits) {
                // 先到先得：保留第一次命中的写法，顺序再按渠道声明顺序排一次
                merged.putIfAbsent(h.channel, h)
            }
        }
        return Verdict(merged.values.sortedBy { it.channel.ordinal })
    }

    /** 便捷布尔：只想知道「要不要交给人」，不关心是哪个渠道 */
    fun mentionsContact(text: String): Boolean = scan(text).blocked

    // ────────── 内部实现 ──────────

    /**
     * NFKC + 去格式字符 + 小写；[keepWhitespace] 决定空白是保留成单个空格还是全删。
     *
     * 正常调用方只需要 [scan]；这个函数公开出来只为了让测试能单独验证归一化，
     * 因为它包含了本文件全部「看得见的字符处理」，单独锁死比较好排查。
     */
    fun normalize(raw: String, keepWhitespace: Boolean): String {
        if (raw.isEmpty()) return ""
        val nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC)
        val sb = StringBuilder(nfkc.length)
        var i = 0
        while (i < nfkc.length) {
            val cp = nfkc.codePointAt(i)
            i += Character.charCount(cp)

            val isSpace = Character.isWhitespace(cp) || Character.isSpaceChar(cp)
            if (isSpace) {
                // 连续空白压成一个空格；首尾空白由最后的 trim 收掉
                if (keepWhitespace && sb.isNotEmpty() && sb.last() != ' ') sb.append(' ')
                continue
            }
            // 零宽空格 / 软连字符 / BOM 这类格式字符直接删，防止「微\u200B信」绕过
            if (Character.getType(cp) == Character.FORMAT.toInt()) continue // Cf 类：零宽/软连字符/BOM
            sb.appendCodePoint(cp)
        }
        return sb.toString().trim().lowercase(Locale.ROOT)
    }

    /** 纯 ASCII 关键词才做边界判断；含中文的没有"词边界"这个概念 */
    private fun String.isAsciiOnly(): Boolean = all { it.code < 0x80 }

    /**
     * 在 [text] 里找 [token]，且命中处前后都不能紧贴 ASCII 字母。
     * 数字、标点、中文、空白都算合法边界（`qq123`、`vx:9527`、`用qq聊` 都算命中）。
     */
    private fun containsAsciiToken(text: String, token: String): Boolean {
        if (token.isEmpty() || text.isEmpty()) return false
        var from = 0
        while (true) {
            val start = text.indexOf(token, from)
            if (start < 0) return false
            if (asciiBoundaryOk(text, start, start + token.length)) return true
            from = start + 1
        }
    }

    /**
     * 为什么只挡字母、不挡数字：
     *   `qq` + 号码（`qq123456`）和 `vx` + 号码（`vx9527`）是最常见的真实写法，
     *   挡了数字等于把这两类全漏掉；而「数字贴着 qq/vx 恰好又是英文词」的情况不存在。
     */
    private fun asciiBoundaryOk(text: String, start: Int, end: Int): Boolean {
        val before = if (start > 0) text[start - 1] else null
        val after = if (end < text.length) text[end] else null
        return (before == null || !before.isAsciiLetter()) &&
                (after == null || !after.isAsciiLetter())
    }

    private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'
}
