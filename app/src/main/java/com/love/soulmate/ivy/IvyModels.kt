package com.love.soulmate.ivy

/**
 * 青藤之恋「村口」的数据模型。
 *
 * 为什么不放进 platform/Models.kt：
 *   那边的 ChatRow / ChatDetail / Msg 是「聊天」语义（soul / xhs 共用），
 *   而村口是「帖子 + 评论」，字段完全不同（头像位置、年龄城市、评论条数）。
 *   硬塞进 ChatRow 会让两边都变形，所以青藤自己一套，Q3 做 ChatPlatform 时再做转换。
 *
 * 字段口径（都以 `UiNode.rid` 读到的原文为准，不做任何推测/清洗）：
 *   nickname   rid=nickname           TextView
 *   info       rid=user_other_info    TextView，形如「01年 · 上海 · 同行业 · 年薪20w+」
 *   content    rid=content            TextView，帖子正文
 */

/**
 * 村口列表里的一条帖子（一屏内读到的条目）。
 *
 * [headBounds] / [commentBounds] 都是 `intArrayOf(x1, y1, x2, y2)` 的屏幕绝对坐标，
 * 保留原始矩形而不是只留中心点，是为了：
 *   · Q2 做视觉（头像打分 / 配图判断）时可以直接把这块矩形裁出来；
 *   · 点 comment_click 时用中心点，和后续任何坐标逻辑都从同一份数据出发。
 */
data class Moment(
    /** 昵称，原文 */
    val nickname: String = "",
    /** user_other_info 原文，如「01年 · 上海 · 同行业 · 年薪20w+」 */
    val info: String = "",
    /** 从 [info] 里切出来的第一段年龄，如「01年」；切不出就空 */
    val age: String = "",
    /** 从 [info] 里切出来的城市，如「上海」；切不出就空（**绝不猜**） */
    val city: String = "",
    /** 正文原文 */
    val content: String = "",
    /** 条目里有没有配图（按「大尺寸 ImageView」判，头像/性别图标不算） */
    val hasImage: Boolean = false,
    /** 头像矩形 x1,y1,x2,y2（后续视觉评分用） */
    val headBounds: IntArray = IntArray(4),
    /**
     * **点击目标**矩形 x1,y1,x2,y2 —— 点这里进详情。
     *
     * ★ F9（2026-11-29）：这里装的**不一定**是 `comment_click`。
     *   正常情况下就是 `comment_click`（[com.love.soulmate.ivy.IvyBot.pickClickTarget] ①）；
     *   评论按钮那一帧没渲染出来时，退到**正文矩形中心的一个 1px 小矩形**（②）。
     *   字段名保留 `commentBounds` 是为了不动既有 626 个测试与所有调用点。
     *
     * ★ F10（2026-11-29）：兜底**从头像中心改成正文中心**。点头像/昵称进的是
     *   `UserDetailActivityV2`（**她的主页**）而不是帖子详情页 —— 一个 1px 小矩形
     *   落在头像内部，点下去就是「进主页」，`openMoment` 白跑（真机 6 轮 12 次复现）。
     *   正文中心落在 item 内部空白处，tap 会向上派发到 `clickable=true` 的 item 根 → 详情页。
     */
    val commentBounds: IntArray = IntArray(4),
    /**
     * 正文 `content` 的矩形。进详情时**优先点它**（2026-11-27 魅族实测）：
     * 条目滚到屏幕底部时 comment_click 的 y 会落进系统手势区（y > 0.88 屏高），
     * 点了没反应；正文在条目中间，不会被吃掉，点正文一样能进详情。
     */
    val contentBounds: IntArray = IntArray(4),
    /** comment_text 原文：「1」/「抢首评」/「4」 */
    val commentText: String = "",
) {
    /** 已经有评论（「抢首评」= 还没人评，不算有评论） */
    val hasComment: Boolean get() = commentText.isNotEmpty() && commentText != "抢首评"

    /** 头像顶部 y；读不到返回 0。用来判断这一条是否被滑出屏幕 */
    val headTop: Int get() = headBounds.getOrElse(1) { 0 }

    /** 日志用：头像矩形 */
    fun headDesc(): String = headBounds.joinToString(",", "[", "]")

    // ★ data class + IntArray 的 equals/hashCode 是引用比较，
    //   这里显式覆盖，避免调用方（Q2 去重）按对象比较时行为诡异。
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Moment) return false
        return nickname == other.nickname &&
            content == other.content &&
            info == other.info &&
            commentText == other.commentText &&
            hasImage == other.hasImage &&
            headBounds.contentEquals(other.headBounds) &&
            commentBounds.contentEquals(other.commentBounds) &&
            contentBounds.contentEquals(other.contentBounds)
    }

    override fun hashCode(): Int {
        var r = nickname.hashCode()
        r = 31 * r + content.hashCode()
        r = 31 * r + info.hashCode()
        r = 31 * r + commentText.hashCode()
        r = 31 * r + headBounds.contentHashCode()
        r = 31 * r + commentBounds.contentHashCode()
        r = 31 * r + contentBounds.contentHashCode()
        return r
    }
}

/**
 * 她的主页（UserDetailActivityV2）读到的资料。
 *
 * ── 为什么单列一个模型（Q3，2026-11-27）──
 *   [Moment] 是列表里的一条帖子，[MomentDetail] 是帖子详情页；
 *   主页是**人**的维度（年龄/学校/自我介绍/相册大图），三者的节点 rid 完全不重叠，
 *   混进任何一个都会让字段语义变糊（`content` 在详情页是帖子正文，在主页是自我介绍）。
 *
 * ── 截图时机（关键）──
 *   [photoBounds] / [avatarBounds] 是**屏幕绝对坐标**，只有在主页上截屏才有意义。
 *   Q3 的评分不在读资料时做，而是由 [com.love.soulmate.ivy.IvyBot.readProfile]
 *   在**还停在主页**的时候回调 `onPage(profile)` 让编排方截图，
 *   见 [com.love.soulmate.ivy.IvyBot.readProfile]。
 *
 * 字段口径（全部原文，不清洗）：
 *   nickname       rid=nickname          TextView（主页顶部的昵称，和列表里的同一个 rid）
 *   ageAndSchool   rid=age_and_school    TextView，形如「25岁 · 郑州西亚斯学院」
 *   about          rid=content（在 rid=about_me 容器下）自我介绍长文，可能多段
 *   tags           rid=tag_tv            「相信爱情」「热爱一切美食」「追求灵魂共鸣」
 *   photoBounds    rid=photo2            相册大图，首屏往下滚一屏后才出现；没发过照片 → null
 *   avatarBounds   rid=user_avatar       头像（顶部），当 photo2 不存在时的兜底评分图
 */
data class IvyProfile(
    /** 昵称，原文 */
    val nickname: String = "",
    /** 「25岁 · 郑州西亚斯学院」 */
    val ageAndSchool: String = "",
    /** 自我介绍全文 */
    val about: String = "",
    /** 标签列表（按屏幕从上到下） */
    val tags: List<String> = emptyList(),
    /** 相册大图 photo2 的矩形 x1,y1,x2,y2；没有 → null */
    val photoBounds: IntArray? = null,
    /** 头像矩形 x1,y1,x2,y2（photo2 不存在时的兜底评分用） */
    val avatarBounds: IntArray? = null,
) {
    /** 有没有可评分的图（相册大图优先，头像兜底） */
    val hasPhoto: Boolean get() = photoBounds != null || avatarBounds != null

    /** 日志用：「25岁 · 郑州西亚斯学院 / 3 个标签 / 有相册大图」 */
    fun brief(): String = buildString {
        append(ageAndSchool.ifBlank { "(没读到年龄)" })
        if (tags.isNotEmpty()) append(" / ${tags.size}个标签")
        append(if (photoBounds != null) " / 有相册大图" else " / 只有头像")
    }

    // ★ 和 [Moment] 同理：data class + IntArray 的 equals/hashCode 是引用比较，
    //   这里显式覆盖，免得调用方（去重）按对象比较时行为诡异。
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is IvyProfile) return false
        return nickname == other.nickname &&
            ageAndSchool == other.ageAndSchool &&
            about == other.about &&
            tags == other.tags &&
            (photoBounds?.contentEquals(other.photoBounds)
                ?: (other.photoBounds == null)) &&
            (avatarBounds?.contentEquals(other.avatarBounds)
                ?: (other.avatarBounds == null))
    }

    override fun hashCode(): Int {
        var r = nickname.hashCode()
        r = 31 * r + ageAndSchool.hashCode()
        r = 31 * r + about.hashCode()
        r = 31 * r + tags.hashCode()
        r = 31 * r + (photoBounds?.contentHashCode() ?: 0)
        r = 31 * r + (avatarBounds?.contentHashCode() ?: 0)
        return r
    }
}

// ---------- 读回验证的纯函数（V1 / V4 / V3，2026-11-28） ----------

/**
 * 去掉所有空白（空格 / 全角空格 / 换行 / 制表符）。
 *
 * ★ 为什么必须去空白（V4）：
 *   青藤会把长评论**改写**：换行折叠成空、连续空格压成一个、
 *   `\u00a0`（不换行空格）混进来。同一个字串在两边的空白形态可以完全不同，
 *   直接 `==` 就变成「评论发出去了但读不出来」。
 *
 * 注意 `Regex("\\s+")` 在 Java/Kotlin 默认**不匹配全角空格 U+3000**，
 * 所以额外把 `\u3000` 和 `\u00a0` 也清掉 —— 中文评论里这两种很常见。
 */
internal fun normCommentText(s: String): String =
    s.replace(Regex("[\\s\\u3000\\u00a0]+"), "")

/**
 * 读回比对：平台上的这条评论，是不是我刚发出去的那句话（V4）。
 *
 * ── 判定（原文顺序，命中任一即 true）──
 *   ① 归一化后完全相等
 *   ② `want` 包含 `got` 且 `got` 够长（≥6）—— 平台把长评论截断展示时用
 *   ③ `got` 包含 `want` —— 平台给评论加了前缀（「@xx：」「回复 xx：」）或
 *      把我的话和别人的引文拼在一条里时用
 *
 * ── 这不是放宽 ──
 *   三种命中都要求**同一段文字真的出现在屏幕上**：① 是全等；②③ 是一方物理包含另一方。
 *   没有任何「相似度」「关键词命中」这类模糊判据，所以不会把别人的评论认成我的。
 *   长度闸门 ≥6 只加在 ② 上：太短的 `got`（「嗯」「哈哈」）几乎必然被别人的短评撞上，
 *   而 ③ 反过来是 `got` 更长、包含我发的那整句，撞车需要一个更长的字串完全包含它，
 *   真撞上也只能说明屏幕上确实出现了那句话。
 */
internal fun commentMatches(want: String, got: String): Boolean {
    val nWant = normCommentText(want)
    val nGot = normCommentText(got)
    if (nWant.isEmpty() || nGot.isEmpty()) return false
    if (nGot == nWant) return true
    if (nWant.contains(nGot) && nGot.length >= 6) return true
    if (nGot.contains(nWant)) return true
    return false
}

/**
 * 两次读到的评论文本集合是不是**完全一样**（V3，「到底了」的判据）。
 *
 * ── 为什么要它 ──
 *   `comment_rv` 到底之后再怎么划都不动，读到的评论文本集合一模一样。
 *   连续两次相同 = 已经到底，继续划只是白等 6 轮。
 *
 * ── 为什么两边都空时返回 false ──
 *   「读到 0 条」有两种含义：真的没有评论 **或者** 这一帧 dump 到的是空/半截树
 *   （青藤列表刷新时会这样）。把它当「到底」会**提前放弃**，
 *   正好把「评论发了但读不到」变回 verify_failed —— 那就修反了。
 *   空集合一律不算到底，让调用方把 6 次循环走完。
 */
internal fun sameCommentSet(a: List<String>, b: List<String>): Boolean {
    if (a.isEmpty() || b.isEmpty()) return false
    val sa = a.map(::normCommentText).filter { it.isNotEmpty() }.toSet()
    val sb = b.map(::normCommentText).filter { it.isNotEmpty() }.toSet()
    if (sa.isEmpty() || sb.isEmpty()) return false
    return sa == sb
}

/** 详情页里的一条评论 */
data class MomentComment(
    /** 评论者昵称 */
    val nickname: String = "",
    /** 评论者的 user_other_info（「98年 · 杭州 · 新加入嘉宾」这类） */
    val info: String = "",
    /** 评论正文，rid=comment_content_text */
    val text: String = "",
    /** 时间文案，rid=time */
    val time: String = "",
    /** 这条评论的纵坐标（排查 / 排序用） */
    val y: Int = 0,
)

/**
 * 帖子详情页（MomentDetailActivityV2）。
 *
 * [commentCount] 从 `comment_title`（「评论 1」）里解析；
 * 解析不出来就是 -1（= 不知道），**不要当成 0**（0 的语义是「确认没人评论」）。
 */
data class MomentDetail(
    val nickname: String = "",
    val info: String = "",
    val content: String = "",
    val hasImage: Boolean = false,
    /** 「评论 1」里的 1；读不到 -1 */
    val commentCount: Int = -1,
    /** 评论列表（按屏幕从上到下） */
    val comments: List<MomentComment> = emptyList(),
    /**
     * [nickname] 是从哪个节点取的（那个节点的 y1，像素）。
     *
     * ★ F6（2026-11-28）：只报坐标，**不报名字** —— 排查「评错人闸门为什么拦下这条」
     *   时需要知道「昵称是从顶部栏取到的（≈y 300），还是从评论区取到的（≈y 1500）」，
     *   那是判据是否取错位置的关键证据；名字本身不进日志。
     *   0 = 没取到昵称（没有任何候选节点）。
     */
    val nicknameY: Int = 0,
) {
    /**
     * 最后一条评论正文。
     *
     * ★ V1（2026-11-28）：**不再作为发送验证依据**。
     *   原来 verifyComment 拿它和刚发的内容比 —— 但「最后一条」只是「视口最下方那条」，
     *   新评论插在「评论 N」标题正下方 / 被键盘挡住时，`lastOrNull()` 永远不是它，
     *   于是评论其实发出去了却一路判 verify_failed。
     *   验证改由 [hasComment] 在**可见区任意一条**里找。
     *   这个字段别处还在用（读详情展示），保留不动。
     */
    val lastCommentText: String get() = comments.lastOrNull()?.text?.trim() ?: ""

    /**
     * 可见区里有没有一条评论和 [want] 是同一句（V1，2026-11-28）。
     *
     * 判据全部交给 [commentMatches]（去空白 + 包含关系），这里只负责「任一命中」。
     * 为什么改成「任一条」而不是「最后一条」：见 [lastCommentText] 的说明。
     */
    fun hasComment(want: String): Boolean = comments.any { commentMatches(want, it.text) }

    val isEmpty: Boolean get() = nickname.isBlank() && content.isBlank() && comments.isEmpty()
}
