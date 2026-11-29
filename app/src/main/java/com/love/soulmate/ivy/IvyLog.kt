package com.love.soulmate.ivy

/**
 * 青藤日志记账用的纯函数集合（原 engine/Orchestrator.kt companion 成员，波 1 搬出，2026-11-29）。
 *
 * ── 为什么单独一个文件 ──
 *   这 9 个成员（5 个函数 + 2 个 public const + 3 个 private const）**只有青藤用**：
 *   `runIvyComments` 里用它们拼/拆 `Db.send_log` 的 name，测试
 *   `ivy/IvyLogTest.kt` 直接喂字符串验它们的纯函数性。
 *   Soul 与小红书两条链一次都没引用过，所以它们跟着青藤阶段一起搬进 `ivy/`。
 *
 * ── 一个字都没改 ──
 *   函数体、KDoc、可见性（`internal` / `private` / `const`）全部原样。
 *   唯一的变化是住所：从 `Orchestrator.companion` 变成 `IvyLog`，
 *   调用点前面多了 `IvyLog.` 前缀。**不要**在这里"顺手"改判定口径或日志文案。
 */
object IvyLog {

    /**
     * **评错人闸门**：列表行昵称 vs 详情页顶部昵称是不是同一个人（★ F3，2026-11-28）。
     *
     * ── 为什么必须有这道闸 ──
     *   `runComments` 一直把 `readMomentDetail().nickname` 读出来，
     *   但**从来没和列表行的 `m.nickname` 比对过**。
     *   一旦「列表上点是 A、详情页读到的却是 B」（点偏、列表惯性滑动、
     *   上一条详情页还没退干净就点了下一条、ride 变了按错 anchor），
     *   后面流程照样往下走：进 B 的主页、读 B 的资料、调模型、
     *   最后在 B 的帖子下发出按 A 的内容写的评论。
     *   公开评论评错人是事故（历史上「明月/图图」那条就是这么错的），
     *   所以这里**宁可跳过，不许放行**。
     *
     * ── 判定口径 ──
     *   · 两边都 trim（dump 出来的 text 常带首尾空格/换行）
     *   · 不区分大小写（青藤昵称里中英混写很常见，大小写变了不该算换人）
     *   · **详情页昵称空 = 不匹配**：读不到名字就无法证明是同一个人，
     *     这和「名字不一样」一样危险，不能当放行条件。
     *   · 列表昵称空 = 不匹配（同上：无从比对）
     *
     * 纯函数，JVM 可直接测（见 IvyLogTest）。
     */
    internal fun ivyDetailIdentityMatches(listName: String, detailName: String): Boolean {
        val a = listName.trim()
        val b = detailName.trim()
        if (a.isEmpty() || b.isEmpty()) return false
        return a.equals(b, ignoreCase = true)
    }

    /**
     * 「发过但读回验证失败」的昵称后缀（★ F9，2026-11-28）。
     *
     * ── 为什么用后缀而不是改表 ──
     *   `Db.logSend(account, name)` 只有两个参数，没有 note 字段；
     *   `Db.getSendLog(account)` 是 `WHERE account = ?` 的精确匹配（不是前缀匹配）。
     *   改 Db 的签名/表结构会牵动 Soul / 小红书两条已经在跑的链，
     *   所以把「这条记录是可疑的」编码进 `name` 本身，
     *   读取侧用 [ivyLogNameOf] 剥掉后缀再入集合。
     *
     * ── 为什么不能在 SQL 里 `LIKE '昵称%'` ──
     *   会误伤「明月」和「明月光」这种前缀相同的人（青藤上很常见）。
     *   后缀是**定长且不可能出现在真昵称里**的，剥掉后比对才安全。
     */
    const val VERIFY_FAILED_SUFFIX = "#verify_failed"

    /**
     * 「人 + 帖」两个维度的分隔符（★ G1，2026-11-28）。
     *
     * send_log 的 name 里写成 `昵称|帖指纹`，读取侧用 [ivyLogNameOf] 剥回昵称、
     * 用 [ivyLogPostKeyOf] 取帖指纹。
     *
     * ── 为什么可以用 `|` 当分隔符 ──
     *   青藤昵称来自 dump 的 `rid=nickname` 原文。全部青藤 dump
     *   （takeover-tmp/q_moment*.xml、q_comments.xml、q_my_tab.xml 等）里
     *   昵称文本**一次都没出现过 `|`**；`#` 也一样（F9 已用它做后缀）。
     *   剥取一律按**最后一个** `|` 切，所以即便昵称里真混进了 `|`，
     *   昵称部分也能完整保留。
     */
    const val POST_KEY_SEP = "|"

    /** 帖指纹的前缀：`h:` = 内容 hash（当前唯一可用的 fallback） */
    private const val POST_FP_HASH_PREFIX = "h:"

    /** 帖指纹的前缀：`p:` = 真·帖子 id（青藤列表暂时读不到，留给以后） */
    private const val POST_FP_ID_PREFIX = "p:"

    /** 内容指纹取正文前多少字（不含空白） */
    private const val POST_FP_HEAD_CHARS = 40

    /**
     * 一条帖子的**去重 key**（★ G1，2026-11-28）。
     *
     * ── 为什么是「内容指纹」而不是 id ──
     *   翻遍全部青藤 dump，列表 item（`moment_feed_item`）和详情页都**没有任何
     *   帖子唯一的 rid**：能读到的只有 nickname / user_other_info / content /
     *   comment_text / moment_publish_time / topic_name，其中
     *     · `moment_publish_time` 是「今天活跃」「最近活跃」「2026年11月24日」这类
     *       相对时间文案，两条帖子同一天就撞；
     *     · `topic_name` 只是话题名，同话题的人全撞；
     *     · `moment_feed_item` 没有 `post_id` / `moment_id` / `topic_id` 之类。
     *   所以退化到「正文前 N 字的 hash」当指纹。
     *
     * ── 已知局限（写在这里，不藏着）──
     *   1. 帖子**被编辑过**（前 40 字改掉）指纹就会变 → 同一条帖子会被当成新帖。
     *      但「每人只评一次」的人级闸门仍然兜着（用户明确要求保底按人），
     *      所以真正泄漏成重复评论的可能性极低。
     *   2. 评论区里两条正文前 40 字完全相同的不同帖子会撞。同一个人发的两条
     *      一模一样的正文本来就极少见，且人级闸门同样会先拦住。
     *   3. 取的是**正文开头**：列表 item 的 content 在长文时尾部可能被截断，
     *      开头的 40 字在两屏之间是稳定的（实测 dump 一致）。
     *
     * ── 为什么用 String.hashCode 而不是 MD5 ──
     *   `String.hashCode()` 由 JVM 规范**逐字节定义**（s[0]*31^(n-1)+…），
     *   在 Android / 桌面 JVM / 不同 Gradle 版本上都一样，不需要引 MessageDigest
     *   也不会踩到 crypto provider 的差异。这里只要「同内容同 key」，
     *   不需要抗碰撞的密码学强度。
     *
     * 纯函数，JVM 直测（见 IvyLogTest）。
     */
    internal fun ivyPostFingerprint(content: String): String {
        // 归一化：**去掉全部空白**（含换行/全角空格不处理，只处理 Character.isWhitespace）。
        //
        // 为什么是「全去掉」而不是「压成一个空格」：
        //   实测同一条帖子在列表 item 和详情页的 dump 里换行位置不同
        //   （详情页按容器宽度折行，列表页一行到底），压成空格仍会得到
        //   「日落， 风」vs「日落，风」两个不同指纹。既然两边必须算出**同一个**
        //   指纹，就把空白彻底抹掉 —— 对去重语义没有损失（两条帖子只差空格的
        //   情况不存在，真撞了也是「宁可少评一条」，符合本链一贯的保守方向）。
        val t = content.filterNot { it.isWhitespace() }
        if (t.isEmpty()) return ""
        val head = if (t.length <= POST_FP_HEAD_CHARS) t else t.substring(0, POST_FP_HEAD_CHARS)
        return POST_FP_HASH_PREFIX + Integer.toHexString(head.hashCode())
    }

    /**
     * 组合写进 `Db.logSend(account, name)` 的 name（★ G1）。
     *
     * 帖指纹为空（正文读不到）时**退回纯昵称** —— 和 G1 之前的行为一致，
     * 保证人级闸门在任何情况下都还在。
     */
    internal fun ivySendLogName(nickname: String, postKey: String): String {
        val n = nickname.trim()
        val p = postKey.trim()
        return if (p.isEmpty() || n.isEmpty()) n else n + POST_KEY_SEP + p
    }

    /**
     * 把 send_log 里写进去的 name 还原成「真人昵称」（★ F9 / ★ G1）。
     *
     * `"明月#verify_failed"` → `"明月"`
     * `"明月|h:1a2b3c"`      → `"明月"`
     * `"明月|h:1a2b3c#verify_failed"` → `"明月"`
     * `"明月"`                → `"明月"`（老记录不含分隔符，原样返回）
     *
     * 顺序：先剥 `#verify_failed`（定长后缀），再剥最后一个 `|` 之后的帖指纹。
     * 先把定长后缀剥掉再切 `|`，是为了让两种标记能同时出现在一条记录上
     * （`verify_failed` 的那条也要带帖指纹）。
     *
     * 纯函数，JVM 直测（见 IvyLogTest）。
     */
    internal fun ivyLogNameOf(logName: String): String {
        val n = stripVerifyFailed(logName)
        if (n.isEmpty()) return ""
        val i = n.lastIndexOf(POST_KEY_SEP)
        val base = if (i < 0) n else n.substring(0, i)
        // 再剥一次：`昵称#verify_failed|h:xxx` 这种「后缀在分隔符之前」的形状
        // 不是我们写出去的（我们写 `昵称|h:xxx#verify_failed`），但历史记录
        // 或将来有人改了写入顺序时不该让昵称带着标记进集合 ——
        // 带着标记就永远匹配不上列表昵称，人级闸门会静默失效。
        return stripVerifyFailed(base)
    }

    /**
     * 从 send_log 的 name 里取出**帖指纹**（★ G1）。
     *
     * `"明月|h:1a2b3c"` → `"h:1a2b3c"`；不含分隔符（老记录 / verify_failed 老记录）→ `""`。
     *
     * ★ 只认 `h:` / `p:` 两种前缀：这样「昵称里恰好带 `|`」的极端情况不会被
     *   误当成帖指纹（虽然实测青藤昵称没有 `|`，仍然按最保守的写法）。
     *   而 [ivyLogNameOf] 那一侧是「无条件剥最后一个 `|` 之后」——
     *   两边口径不同是故意的：宁可**少记**一个帖指纹（人级闸门兜底），
     *   不可**剥错**昵称（会让人级闸门失效）。
     *
     * 纯函数，JVM 直测（见 IvyLogTest）。
     */
    internal fun ivyLogPostKeyOf(logName: String): String {
        val n = stripVerifyFailed(logName)
        val i = n.lastIndexOf(POST_KEY_SEP)
        if (i < 0) return ""
        val tail = n.substring(i + 1).trim()
        return if (tail.startsWith(POST_FP_HASH_PREFIX) || tail.startsWith(POST_FP_ID_PREFIX)) {
            tail
        } else {
            ""
        }
    }

    /** `"x#verify_failed"` → `"x"`；不含该后缀 → 原样（trim 后） */
    private fun stripVerifyFailed(logName: String): String {
        val n = logName.trim()
        if (n.isEmpty()) return ""
        return if (n.endsWith(VERIFY_FAILED_SUFFIX)) {
            n.dropLast(VERIFY_FAILED_SUFFIX.length).trim()
        } else {
            n
        }
    }
}
