package com.love.soulmate.platform

/**
 * 平台间共享的数据模型。
 *
 * 从 目标应用Bot 里提出来，让所有平台的 driver 共用同一套结构，
 * 这样 Orchestrator 处理「她说」和「目标应用」的代码完全一样。
 */

/** 会话列表里的一行 */
data class ChatRow(
    val name: String,
    val preview: String,
    val time: String = "",
    /** 未读条数，0 表示没有未读（没这个概念的平台传 0） */
    val unread: Int = 0,
    /** 系统标签，如「奇遇铃」「匹配」「新注册」 */
    val tag: String = "",
    /** 是否有「喜欢」标记（目标应用的红心） */
    val hearted: Boolean = false,
)

/** 一条消息 */
data class Msg(
    val side: String,
    val text: String,
    val y: Int = 0,
    /**
     * 消息时间（毫秒）。
     *
     * ★ 2026-11-28（回复改造）：提示词里要给每条历史标「大致时间」，
     *   模型才知道哪句是刚才说的、哪句是隔了两天的。
     *   注意：从屏幕读到的消息**没有真实时间**（界面只显示时间分隔行，
     *   且不一定在可视范围内），这个字段的来源只有两种：
     *     · Db.readMessages → chat_msg.created_at（= 入库时间，约等于「首次看到它的时间」）
     *     · 0 = 不知道（不猜，提示词里就不出现时间）
     */
    val ts: Long = 0L,
)

/** 一次对话的完整内容 */
data class ChatDetail(
    val with: String = "",
    val messages: List<Msg> = emptyList(),
) {
    val lastSide: String get() = messages.lastOrNull()?.side ?: ""
    val lastText: String get() = messages.lastOrNull()?.text ?: ""

    /**
     * 「最后一条是谁发的」——**按气泡左右侧判断**，不看列表顺序。
     *
     * ── 为什么不能只看顺序（2026-11-28）──
     *   `messages` 的顺序是「读到的先后 + y 排序」拼出来的，翻页、语音合并、
     *   时间分隔行被过滤，任何一步出错都会让顺序和真实时间线错位。
     *   而气泡的左右侧（`side`，由 `Screen.sideOf(x1)` 判定）是**每条消息自带**的，
     *   不受顺序影响：屏幕上最靠下的那条气泡就是最后一条。
     *
     * ── 取不到坐标时 ──
     *   有些来源（数据库历史）坐标是 0。这时退回 [lastSide]（顺序），
     *   但调用方要意识到这个结论是「顺序推断」而不是「气泡判定」。
     */
    val lastSideByBubble: String
        get() {
            val located = messages.filter { it.y > 0 }
            if (located.isEmpty()) return lastSide
            return located.maxByOrNull { it.y }?.side ?: lastSide
        }
}

/**
 * 对方的资料。
 * 各平台能拿到的字段不同，拿不到的留空字符串/空列表。
 *
 * ★ 2026-11-28：补了 [signature] / [age] / [origin]。
 *   审计 §1.1 的实测：`person` 表 87 行里 `signature` **全空**（0/87），
 *   因为写库的地方恒传 `""`（`Orchestrator` 里 `signature = ""`）。
 *   而对方简介是提示词里最有价值的资料之一（她的自我描述、她的边界），
 *   这条线断着，模型只能靠引力签猜。
 */
data class Profile(
    /** IP 属地，如「上海」 */
    val ip: String = "",
    /** 原始标签列表（引力签、认证、兴趣等） */
    val raw: List<String> = emptyList(),
    /** 匹配度，如「95%」 */
    val match: String = "",
    /** 对方简介/签名（界面读得到就填，读不到留空 —— 不要猜） */
    val signature: String = "",
    /** 年龄（读得到才有；Soul 卡片上一般没有，别从「99年」这种反推当成她的年龄） */
    val age: String = "",
    /** 这次对话的起因：从哪条帖子/动态/奇遇铃来的 */
    val origin: String = "",
)

/** 发送结果 */
data class SendResult(val ok: Boolean, val error: String = "")

/**
 * 解析聊天列表上显示的相对时间，返回距今的小时数；解析不了返回 null。
 *
 * 约定：当前时间由参数传入（不要在函数里取 System.currentTimeMillis()，方便测试）。
 * 只有「时刻」没有日期的，按今天算（列表只显示时刻 = 一定是今天）。
 *
 * ── 为什么需要它（2026-11-27，任务 C1）──
 *   小红书消息列表有 73-74 个会话，绝大多数是 11 月中旬的中介/投稿号。
 *   这些行的 `ChatRow.time` 里已经写着「11-20」「昨天」这样的时间，
 *   扫列表时零成本就能读到。原来完全没用，于是每轮都要把每个会话
 *   点进去开一遍再退出来（`openChat` 内部还要先回顶部再往下翻）。
 *
 *   用这个函数在**点进去之前**判掉旧会话，就省掉了这些开关动作。
 *
 * ── 返回 null 的语义（重要）──
 *   null = 「不知道多旧」，不是「很旧」。调用方必须当作「照常处理」，
 *   否则格式一变（小红书改版/系统语言变化）就会把真人的新消息全跳过。
 *   所以：认不出的格式一律返回 null，**不要猜**。
 *
 * ── 实测到的格式（Redmi，小红书 9.33.4）──
 *   `刚刚` `在线` / `12:45` `上午9:03` `下午2:27` / `昨天` / `前天` /
 *   `星期一` `周一` / `11-20` `11月20日` / `2025年11月24日`
 *
 * @param text 列表行上的时间文字
 * @param now  当前时间（测试时注入，默认取系统时间）
 * @return 距今多少小时；解析不了返回 null
 */
fun parseListTimeHours(
    text: String,
    now: java.util.Calendar = java.util.Calendar.getInstance(),
): Long? {
    val t = text.trim()
    if (t.isEmpty()) return null

    // ① 固定词
    when {
        t == "刚刚" || t == "在线" -> return 0L
        t == "昨天" -> return 24L
        t == "前天" -> return 48L
        // 「今天 12:30」这类：有「今天」前缀就等于今天，不细分时刻
        t.startsWith("今天") -> return 0L
    }

    // ② 星期几：「星期一」/「周一」/「星期日」/「周天」
    //    做法：复制 now 的年月日到一个新 Calendar（清零时分秒），
    //    set(DAY_OF_WEEK, 对应值)（Calendar 的 SUNDAY=1 … SATURDAY=7）。
    //    ★ 结果比「今天 00:00」还晚 → 那天在本周还没到 → 减 7 天当成上周。
    //      这一步必须做：set(DAY_OF_WEEK) 落在「本周」的定义依赖
    //      firstDayOfWeek（不同 locale 是周日或周一开头），周日/周一附近
    //      会算到未来去，不修正就得到负数小时。
    val wd = Regex("^(?:星期|周)([一二三四五六日天])$").find(t)
    if (wd != null) {
        val dow = when (wd.groupValues[1]) {
            "一" -> java.util.Calendar.MONDAY      // 2
            "二" -> java.util.Calendar.TUESDAY     // 3
            "三" -> java.util.Calendar.WEDNESDAY   // 4
            "四" -> java.util.Calendar.THURSDAY    // 5
            "五" -> java.util.Calendar.FRIDAY      // 6
            "六" -> java.util.Calendar.SATURDAY    // 7
            else -> java.util.Calendar.SUNDAY      // 日 / 天 → 1
        }
        val today0 = midnight(now)
        val day = midnight(now)
        day.set(java.util.Calendar.DAY_OF_WEEK, dow)
        if (day.after(today0)) day.add(java.util.Calendar.DAY_OF_WEEK, -7)
        // 「距今多久」= 今天 00:00 减那天 00:00（正数，和「昨天 → 24」同一个口径）
        return java.util.concurrent.TimeUnit.MILLISECONDS
            .toHours(today0.timeInMillis - day.timeInMillis)
    }

    // ③ 纯时刻：「12:45」→ 一定是今天，按小时差（不跨天，负数按 0）
    Regex("^(\\d{1,2}):(\\d{2})$").find(t)?.let { m ->
        val h = m.groupValues[1].toIntOrNull() ?: return null
        return hoursToday(h, now)
    }

    // ④ 带时段前缀：「上午9:03」「下午2:27」「晚上11:10」「凌晨1:20」「中午12:30」
    Regex("^(上午|下午|晚上|凌晨|中午)(\\d{1,2}):(\\d{2})$").find(t)?.let { m ->
        val h0 = m.groupValues[2].toIntOrNull() ?: return null
        val h = when (m.groupValues[1]) {
            // 上午 / 凌晨：原值
            "上午", "凌晨" -> h0
            // 中午：12 点以下按 12 算
            "中午" -> if (h0 < 12) 12 else h0
            // 下午 / 晚上：+12；12 点本身保持 12（下午12:30 不是 24:30）
            else -> if (h0 < 12) h0 + 12 else h0
        }
        return hoursToday(h, now)
    }

    // ⑤ 「11-20」→ 按今年的月日算；算出来比今天还晚说明是去年，年减一
    Regex("^(\\d{1,2})-(\\d{1,2})$").find(t)?.let { m ->
        val mo = m.groupValues[1].toIntOrNull() ?: return null
        val d = m.groupValues[2].toIntOrNull() ?: return null
        return hoursOfMonthDay(mo, d, now) ?: return null
    }

    // ⑥ 「2025年11月24日」（日字可省）
    Regex("^(\\d{4})年(\\d{1,2})月(\\d{1,2})日?$").find(t)?.let { m ->
        val y = m.groupValues[1].toIntOrNull() ?: return null
        val mo = m.groupValues[2].toIntOrNull() ?: return null
        val d = m.groupValues[3].toIntOrNull() ?: return null
        return hoursOfDate(y, mo, d, now) ?: return null
    }

    // ⑦ 「11月20日」/「11月20号」→ 同年处理，同 ⑤
    Regex("^(\\d{1,2})月(\\d{1,2})[日号]$").find(t)?.let { m ->
        val mo = m.groupValues[1].toIntOrNull() ?: return null
        val d = m.groupValues[2].toIntOrNull() ?: return null
        return hoursOfMonthDay(mo, d, now) ?: return null
    }

    // ⑧ 其他一律当作「不知道」，由调用方照常处理
    return null
}

/** 复制 [now] 的年月日并清零时分秒（用于算「整天」的差值） */
private fun midnight(now: java.util.Calendar): java.util.Calendar =
    java.util.Calendar.getInstance().apply {
        timeInMillis = now.timeInMillis
        set(java.util.Calendar.HOUR_OF_DAY, 0)
        set(java.util.Calendar.MINUTE, 0)
        set(java.util.Calendar.SECOND, 0)
        set(java.util.Calendar.MILLISECOND, 0)
    }

/**
 * 「今天的 h 点」距今多少小时。
 *
 * 只按小时算、不跨天：列表上显示的时刻一定在今天（也可能刚过零点时还挂着
 * 23:59 的今天旧值），负数按 0 处理，绝不返回负数（负数会被调用方当成
 * 「比现在新」，逻辑上说不通）。
 */
private fun hoursToday(h: Int, now: java.util.Calendar): Long {
    val nowHour = now.get(java.util.Calendar.HOUR_OF_DAY)
    return (nowHour - h).coerceAtLeast(0).toLong()
}

/**
 * 按「今年」的月日算；算出来比今天晚 → 去年。
 *
 * 比较用的是「今天 00:00」而不是「现在」：列表上出现的一定是**已经发生**的时间，
 * 所以只要那一天还没到今天（严格晚于今天 00:00），就只能是去年的同一天。
 * 用 now 比会把「今天」在凌晨 0 点刚过时误判成去年。
 */
private fun hoursOfMonthDay(
    mo: Int,
    d: Int,
    now: java.util.Calendar,
): Long? {
    if (mo !in 1..12 || d !in 1..31) return null
    val year = now.get(java.util.Calendar.YEAR)
    val then = dateMidnight(year, mo, d) ?: return null
    val y = if (then.after(midnight(now))) year - 1 else year
    return hoursOfDate(y, mo, d, now)
}

/** 指定年月日的 00:00 距今多少小时；日期非法（如 2-30）返回 null */
private fun hoursOfDate(
    y: Int,
    mo: Int,
    d: Int,
    now: java.util.Calendar,
): Long? {
    val then = dateMidnight(y, mo, d) ?: return null
    val today0 = midnight(now)
    // 「距今多久」= 今天 00:00 减那天 00:00（正数）
    return java.util.concurrent.TimeUnit.MILLISECONDS
        .toHours(today0.timeInMillis - then.timeInMillis)
}

/**
 * 构造某天 00:00，并**校验日期真实存在**。
 *
 * 为什么要校验：Calendar 会把 2-30 自动「顺延」成 3-2（宽松模式），
 * 那样 2 月 30 日就被当成一个合法日期算进天数差，等于猜。
 * 任务要求「不要猜」，所以这里严格比较回来，对不上就返回 null。
 */
private fun dateMidnight(y: Int, mo: Int, d: Int): java.util.Calendar? {
    if (y < 1970 || y > 2100) return null
    if (mo !in 1..12 || d !in 1..31) return null
    val c = java.util.Calendar.getInstance().apply {
        clear()
        set(y, mo - 1, d, 0, 0, 0)
    }
    if (c.get(java.util.Calendar.YEAR) != y ||
        c.get(java.util.Calendar.MONTH) != mo - 1 ||
        c.get(java.util.Calendar.DAY_OF_MONTH) != d
    ) return null
    return c
}
