package com.love.soulmate.llm

import com.love.soulmate.platform.Msg

/**
 * 上下文压缩 —— 把长对话压成「摘要 + 近期原文」。
 *
 * ── 用户需求（2026-11-27）──
 * 「压缩上下文」
 *
 * ── 为什么需要 ──
 * 现在有两个问题同时存在：
 *   ① 数据库里存了 60 条历史，但 `Replier.generate` 只用了 `takeLast(8)`
 *      → 前面的信息全浪费了，模型还是会「忘事」
 *   ② 如果把 60 条全丢给模型
 *      → token 暴涨、变慢、而且早期寒暄会稀释当前的对话焦点
 *
 * ── 做法 ──
 * 分层：**近期原文 + 早期摘要**
 *
 *   ┌──────────────────────────────┐
 *   │ 早期消息（第 1 ~ N-10 条）    │  → 压成一段「摘要」
 *   │  · 她说的实体 + 我说的实体      │
 *   ├──────────────────────────────┤
 *   │ 近期消息（最后 10 条）        │  → 原文，一字不改
 *   │  · 这是当前对话的焦点          │
 *   └──────────────────────────────┘
 *
 * ── ★ 2026-11-28 改：摘要要**两边都抽** ──
 *   原来 `summarize` 只 `filter { side == "her" }`（注释写着「我的信息在 Persona 里，
 *   不用从对话里找」）。这个假设是错的：早期我方说的话里才有
 *   「我说过我做什么的」「我答应过什么」「我上次说到哪」——
 *   丢掉它，模型就会把同一段自我介绍反复喂给同一个人，
 *   也会把自己的话当成「她没说过的」再问一遍。
 *
 *   现在两边都抽，但**分开记**：
 *     · 她：职业 / 城市 / 年龄线索 / 兴趣 / 边界
 *     · 我：我自曝过的细节（职业/城市/作息/兴趣）—— 只用来「别再重复」和「接着聊」
 *
 * ── 为什么摘要不用 LLM ──
 * 多一次模型调用 = 多 3-5 秒 + 多一份成本，而每轮每个会话都要压。
 * 实测规则提取就够用：对话早期的信息无非是「职业/城市/年龄/兴趣」这几类，
 * 用关键词 + 上下文窗口抽出来，比模型更快也不会幻觉。
 */
object ContextCompressor {

    /** 近期保留多少条原文 */
    const val RECENT_KEEP = 10

    /** 摘要最多多少字（防止早期信息占太多 token） */
    private const val SUMMARY_MAX = 320

    /**
     * 压缩后的上下文。
     *
     * @param summary 早期对话摘要（空字符串 = 没有早期消息）
     * @param recent  近期消息原文（旧→新）
     */
    data class Compressed(
        val summary: String,
        val recent: List<Msg>,
    ) {
        /** 转成给模型看的文本（带说话人和大致时间） */
        fun toPromptText(now: Long = System.currentTimeMillis()): String {
            val sb = StringBuilder()
            if (summary.isNotBlank()) {
                sb.append("【之前聊过】").append(summary).append("\n\n")
            }
            sb.append("【最近的对话】\n")
            recent.forEach { m ->
                sb.append(if (m.side == "me") "我" else "她")
                // ★ 时间标记（2026-11-28）：只标「相对现在多久」，
                //   因为 ts 是入库时间不是真实发送时间，标到「几点几分」会骗人。
                val tag = ageLabel(m.ts, now)
                if (tag.isNotEmpty()) sb.append("（").append(tag).append("）")
                sb.append("：").append(m.text).append("\n")
            }
            return sb.toString().trimEnd()
        }
    }

    /**
     * 压缩。
     *
     * @param msgs 完整历史（旧→新）
     * @param recentKeep 近期保留几条（默认 10）
     */
    fun compress(msgs: List<Msg>, recentKeep: Int = RECENT_KEEP): Compressed {
        if (msgs.isEmpty()) return Compressed("", emptyList())

        // 不够长就不用压
        if (msgs.size <= recentKeep) {
            return Compressed("", msgs)
        }

        val older = msgs.dropLast(recentKeep)
        val recent = msgs.takeLast(recentKeep)
        return Compressed(summarize(older), recent)
    }

    /**
     * 把早期消息压成一段摘要。
     *
     * 提取这几类：
     *   · 她：职业/工作、城市、年龄、兴趣、明确拒绝/边界
     *   · 我：我说过的职业/城市/作息/兴趣（用来避免重复自曝）
     *   · 双方：早期话题线索（各取最后 2 句原话）
     */
    private fun summarize(older: List<Msg>): String {
        val her = older.filter { it.side == "her" && it.text.isNotBlank() }
        val me = older.filter { it.side == "me" && it.text.isNotBlank() }
        if (her.isEmpty() && me.isEmpty()) return ""

        // ── 词表（两边共用一套，谁说的就记在谁名下）──
        val jobs = listOf(
            "程序员", "开发", "后端", "前端", "产品经理", "设计师", "运营",
            "老师", "教师", "医生", "护士", "会计", "财务", "律师", "公务员",
            "销售", "客服", "人事", "HR", "学生", "研究生", "大学", "在读",
            "自由职业", "创业者", "店主", "摄影师", "剪辑", "主播",
            "药剂", "外贸", "银行", "证券", "保险", "房产",
        )
        val cities = listOf(
            "上海", "北京", "杭州", "苏州", "南京", "广州", "深圳", "成都",
            "武汉", "西安", "重庆", "天津", "宁波", "无锡", "常州", "合肥",
            "长沙", "郑州", "青岛", "厦门", "福州", "昆明", "南昌", "济南",
        )
        val hobbies = listOf(
            "健身", "跑步", "瑜伽", "游泳", "爬山", "骑行", "羽毛球", "篮球",
            "游戏", "王者", "英雄联盟", "LOL", "原神", "剧本杀", "密室",
            "旅行", "旅游", "摄影", "拍照", "美食", "做饭", "烘焙", "咖啡",
            "音乐", "唱歌", "看电影", "追剧", "看番", "动漫", "二次元",
            "读书", "看书", "画画", "手账", "养猫", "养狗", "撸猫",
        )

        fun firstHit(list: List<Msg>, table: List<String>): String? {
            val m = list.firstOrNull { x -> table.any { x.text.contains(it) } } ?: return null
            return table.first { m.text.contains(it) }
        }

        val facts = LinkedHashMap<String, String>()

        // ── 她 ──
        firstHit(her, jobs)?.let { facts["职业"] = it }
        firstHit(her, cities)?.let { facts["城市"] = it }
        Regex("""(\d{2})\s*年""").find(her.joinToString(" ") { it.text })?.let {
            facts["年龄线索"] = it.value
        }
        val herHobbies = hobbies.filter { h -> her.any { it.text.contains(h) } }.distinct()
        if (herHobbies.isNotEmpty()) facts["她的兴趣"] = herHobbies.take(5).joinToString("/")

        val boundaries = listOf(
            "不聊骚", "勿扰", "不约", "不接受", "不喜欢", "拒绝",
            "别问", "不要再", "不想", "讨厌", "有对象", "已婚",
        )
        her.firstOrNull { m -> boundaries.any { m.text.contains(it) } }?.let { m ->
            facts["她提过的边界"] = m.text.take(20)
        }

        // ── 我（★ 2026-11-28 新增）──
        //
        // 只记「我说过什么」，不重复记和她一样的项。
        // 目的有两个：
        //   ① 不再重复自曝（审计里「闹钟」喂了 4 个人、「追番」2 个人）
        //   ② 接着自己的话往下聊（不要求模型完全凭空想新话题）
        firstHit(me, jobs)?.let { if (facts["我的职业"] == null) facts["我的职业"] = it }
        firstHit(me, cities)?.let { if (facts["我的城市"] == null) facts["我的城市"] = it }
        val meHobbies = hobbies.filter { h -> me.any { it.text.contains(h) } }.distinct()
        if (meHobbies.isNotEmpty()) facts["我说过的兴趣"] = meHobbies.take(5).joinToString("/")

        // ── 统计 ──
        val sb = StringBuilder()
        sb.append("她说了 ${her.size} 句")
        if (me.isNotEmpty()) sb.append("、我说了 ${me.size} 句")
        if (facts.isNotEmpty()) {
            sb.append("；")
            sb.append(facts.entries.joinToString("，") { "${it.key}=${it.value}" })
        }

        // ── 早期话题线索：两边各取最后 2 句原话 ──
        val herTail = her.takeLast(2).joinToString(" ／ ") { it.text.take(14) }
        val meTail = me.takeLast(2).joinToString(" ／ ") { it.text.take(14) }
        if (herTail.isNotBlank()) sb.append("。她早期说过：").append(herTail)
        if (meTail.isNotBlank()) sb.append("。我早期说过：").append(meTail)

        return sb.toString().take(SUMMARY_MAX)
    }

    /**
     * 「她已答过的事实词」——给 VoiceLint 的 R20（别问已答过的）用。
     *
     * 只返回**短的、可当问题主题**的词（职业/城市/兴趣），不返回整句，
     * 否则「她说过：我最近在健身」会让 `contains` 误命中任何提到健美的回复。
     *
     * @param msgs 完整历史（旧→新）
     */
    fun answeredFacts(msgs: List<Msg>): List<String> {
        val her = msgs.filter { it.side == "her" && it.text.isNotBlank() }
        if (her.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>()

        val table = listOf(
            "程序员", "开发", "产品经理", "设计师", "运营", "老师", "教师",
            "医生", "护士", "会计", "财务", "律师", "公务员", "销售", "客服",
            "人事", "学生", "研究生", "自由职业", "创业者", "主播",
            "上海", "北京", "杭州", "苏州", "南京", "广州", "深圳", "成都",
            "武汉", "西安", "重庆", "天津", "宁波", "无锡", "常州", "合肥",
            "健身", "跑步", "瑜伽", "游泳", "爬山", "骑行", "羽毛球", "篮球",
            "旅行", "摄影", "美食", "做饭", "烘焙", "咖啡", "电影", "追剧",
            "看番", "动漫", "二次元", "读书", "养猫", "养狗",
        )
        table.forEach { w -> if (her.any { it.text.contains(w) }) out.add(w) }

        Regex("""(\d{2})\s*年""").find(her.joinToString(" ") { it.text })
            ?.let { out.add(it.value) }

        return out.take(12)
    }

    /**
     * 把 ts 变成「刚刚 / 几分钟前 / 今天早些 / 今天 / 昨天 / N天前」。
     *
     * @param ts 消息时间（0 = 不知道 → 返回空串，提示词里就不出现时间）
     */
    private fun ageLabel(ts: Long, now: Long): String {
        if (ts <= 0 || now <= 0) return ""
        val d = now - ts
        if (d < 0) return ""
        val min = d / 60_000
        val hour = d / 3_600_000
        val day = hour / 24
        return when {
            min < 2 -> "刚刚"
            min < 60 -> "${min}分钟前"
            hour < 6 -> "今天早些"
            day < 1 -> "今天"
            day < 2 -> "昨天"
            day < 8 -> "${day}天前"
            // 超过一周就不标了：入库时间本来就不精确，标了反而误导
            else -> ""
        }
    }
}
