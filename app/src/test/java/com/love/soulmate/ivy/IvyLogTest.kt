package com.love.soulmate.ivy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [IvyLog.ivyDetailIdentityMatches] 的纯 JVM 用例（★ F3，2026-11-28）。
 *
 * 只喂两个字符串、只看布尔值：不碰 Context、不读 SharedPreferences、
 * 不连手机、不 dump、不请求模型。
 *
 * ── 这道闸为什么必须存在 ──
 *   `IvyEngine.runComments` 一直把 `detail.nickname` 读出来，却**从来没和列表行的
 *   `m.nickname` 比对过**。于是「列表上点是 A、详情页其实是 B」照样往下走：
 *   进 B 的主页、按 B 的资料写评论、发在 B 的帖子下。
 *   公开评论评错人是事故（历史上「明月/图图」那条就是这么错的）。
 *
 * ── 判定口径的铁律 ──
 *   · trim 后比较（dump 出来的 text 常带首尾空格/换行）
 *   · 忽略大小写（中英混写昵称很常见，大小写变了不该算换人）
 *   · **任一侧为空 = 不匹配**：读不到名字就无法证明是同一个人，
 *     这和「名字不一样」一样危险，绝不能当放行条件。
 */
class IvyLogTest {

    // ---------- ① 相等 ----------

    @Test
    fun `identical names match`() {
        assertTrue(IvyLog.ivyDetailIdentityMatches("明月", "明月"))
    }

    @Test
    fun `identical ascii names match`() {
        assertTrue(IvyLog.ivyDetailIdentityMatches("Luna", "Luna"))
    }

    // ---------- ② 大小写不同 → 算同一个人 ----------

    @Test
    fun `case differences are ignored`() {
        assertTrue(IvyLog.ivyDetailIdentityMatches("luna", "Luna"))
        assertTrue(IvyLog.ivyDetailIdentityMatches("LUNA", "luna"))
        assertTrue(IvyLog.ivyDetailIdentityMatches("MiXeD", "mIxEd"))
    }

    // ---------- ③ 首尾空格 → 算同一个人 ----------

    @Test
    fun `leading and trailing spaces are trimmed on both sides`() {
        assertTrue(IvyLog.ivyDetailIdentityMatches("  明月  ", "明月"))
        assertTrue(IvyLog.ivyDetailIdentityMatches("明月", "\n明月\t"))
        assertTrue(IvyLog.ivyDetailIdentityMatches(" Luna ", "  luna  "))
    }

    @Test
    fun `inner spaces are not collapsed but must still be equal`() {
        // 内部空格是名字的一部分，不归一化（「A B」≠「AB」）
        assertTrue(IvyLog.ivyDetailIdentityMatches(" A B ", "A B"))
        assertFalse(IvyLog.ivyDetailIdentityMatches("A B", "AB"))
    }

    // ---------- ④ 详情页昵称为空 → 不匹配（不能放行）----------

    @Test
    fun `blank detail name never matches`() {
        // ★ 最关键的一条：读不到详情页昵称时**绝不能放行**。
        //   放行 = 在不知道评的是谁的情况下发公开评论。
        assertFalse(IvyLog.ivyDetailIdentityMatches("明月", ""))
        assertFalse(IvyLog.ivyDetailIdentityMatches("明月", "   "))
        assertFalse(IvyLog.ivyDetailIdentityMatches("明月", "\n\t"))
    }

    @Test
    fun `blank list name never matches`() {
        // 反过来也一样：列表行没读到昵称就无从比对
        assertFalse(IvyLog.ivyDetailIdentityMatches("", "明月"))
        assertFalse(IvyLog.ivyDetailIdentityMatches("  ", "明月"))
    }

    @Test
    fun `both blank never matches`() {
        assertFalse(IvyLog.ivyDetailIdentityMatches("", ""))
        assertFalse(IvyLog.ivyDetailIdentityMatches("   ", "\t\n"))
    }

    // ---------- ⑤ 不同名 → 不匹配 ----------

    @Test
    fun `different names do not match`() {
        assertFalse(IvyLog.ivyDetailIdentityMatches("明月", "图图"))
        assertFalse(IvyLog.ivyDetailIdentityMatches("Luna", "Lunar"))
    }

    @Test
    fun `prefix or substring is not a match`() {
        // ★ 不做模糊匹配：只是「包含」关系绝不等于同一个人
        assertFalse(IvyLog.ivyDetailIdentityMatches("图图", "图图的小号"))
        assertFalse(IvyLog.ivyDetailIdentityMatches("Luna", "Luna2"))
        assertFalse(IvyLog.ivyDetailIdentityMatches("明月", "明月🌙"))
    }

    // ---------- ⑥ 纯函数性 ----------

    @Test
    fun `identity check is pure and repeatable`() {
        val a = IvyLog.ivyDetailIdentityMatches(" 图图 ", "图图")
        val b = IvyLog.ivyDetailIdentityMatches(" 图图 ", "图图")
        assertTrue(a)
        assertTrue(b)
        assertFalse(IvyLog.ivyDetailIdentityMatches(" 图图 ", "明月"))
    }

    // ---------- ⑦ send_log 昵称后缀的还原（★ F9，2026-11-28）----------
    //
    // `verify_failed`（评论可能已经公开，只是读回失败）也要写一条 send_log，
    // 否则下一轮会把她当新人再评一次 → 同一个人主页下两条公开评论。
    //
    // Db.logSend(account, name) 只有两个参数、没有 note；Db.getSendLog 是
    // `WHERE account = ?` 的精确匹配。所以标记编码在 name 里（"昵称#verify_failed"），
    // 读取侧用 ivyLogNameOf 剥回真昵称 —— 下面就是这层还原的用例。

    @Test
    fun `plain log name is returned as is`() {
        assertEquals("明月", IvyLog.ivyLogNameOf("明月"))
        assertEquals("Luna", IvyLog.ivyLogNameOf("Luna"))
    }

    @Test
    fun `verify failed suffix is stripped`() {
        // ★ 这一条是 F9 的核心：写进去的是带后缀的，读回来必须能命中原始昵称
        assertEquals("明月", IvyLog.ivyLogNameOf("明月#verify_failed"))
        assertEquals("Luna", IvyLog.ivyLogNameOf("Luna#verify_failed"))
    }

    @Test
    fun `stripped name equals the list nickname so already commented hits`() {
        // 端到端语义：send_log 里存 "明月#verify_failed"，列表行读到的 m.nickname 是 "明月"
        val fromLog = IvyLog.ivyLogNameOf("明月#verify_failed")
        assertTrue(IvyLog.ivyDetailIdentityMatches("明月", fromLog))
        // 反过来，不剥就一定匹配不上（这就是修复前的行为）
        assertFalse(IvyLog.ivyDetailIdentityMatches("明月", "明月#verify_failed"))
    }

    @Test
    fun `prefix sharing names are still distinct after stripping`() {
        // ★ 不能用 SQL 的 `LIKE '昵称%'`：会误伤「明月」和「明月光」
        val a = IvyLog.ivyLogNameOf("明月#verify_failed")
        val b = IvyLog.ivyLogNameOf("明月光#verify_failed")
        assertEquals("明月", a)
        assertEquals("明月光", b)
        assertFalse(IvyLog.ivyDetailIdentityMatches("明月", b))
    }

    @Test
    fun `suffix marker itself is not mistaken for a nickname`() {
        // 只有后缀、没有名字 → 空串（调用方会跳过，不入集合）
        assertEquals("", IvyLog.ivyLogNameOf("#verify_failed"))
        // 空输入也不炸
        assertEquals("", IvyLog.ivyLogNameOf(""))
        assertEquals("", IvyLog.ivyLogNameOf("   "))
    }

    @Test
    fun `real nickname containing hash is not stripped`() {
        // 只认**结尾**的完整后缀；名字里带 # 不受影响
        assertEquals("#1号", IvyLog.ivyLogNameOf("#1号"))
        assertEquals("A#B", IvyLog.ivyLogNameOf("A#B"))
    }

    @Test
    fun `log name stripping is pure and repeatable`() {
        val once = IvyLog.ivyLogNameOf("明月#verify_failed")
        val twice = IvyLog.ivyLogNameOf("明月#verify_failed")
        assertEquals(once, twice)
        // 剥过一次的结果再剥一次不变（幂等）
        assertEquals(once, IvyLog.ivyLogNameOf(once))
    }

    // ---------- ⑧ 「人|帖」两段式 name 的还原（★ G1，2026-11-28）----------
    //
    // 用户硬规则：「每个帖子的评论只发一条」。
    // send_log 的 name 从「纯昵称」扩成「昵称|帖指纹」，读取侧要能两种都认。
    //
    // 帖指纹的来源见 [IvyLog.ivyPostFingerprint] 的注释：青藤列表 item 和
    // 详情页**都没有帖子 id 的 rid**（全量 dump 里只有 nickname / content /
    // comment_text / moment_publish_time / topic_name），所以用正文前 40 字的 hash。

    @Test
    fun `post suffix is stripped from log name`() {
        // ★ G1 最核心的一条：写进去的是 "明月|h:1a2b", 读回来必须还是 "明月"
        assertEquals("明月", IvyLog.ivyLogNameOf("明月|h:1a2b"))
        assertEquals("Luna", IvyLog.ivyLogNameOf("Luna|h:deadbeef"))
    }

    @Test
    fun `post suffix plus verify failed suffix is fully stripped`() {
        // 两种标记可以同时存在：先剥定长后缀、再剥最后一个 `|` 之后
        assertEquals("明月", IvyLog.ivyLogNameOf("明月|h:1a2b#verify_failed"))
        assertEquals("Luna", IvyLog.ivyLogNameOf("Luna|p:abc123#verify_failed"))
        // 反过来顺序（后缀在前）不是我们写出去的形状，但也不该炸
        assertEquals("明月", IvyLog.ivyLogNameOf("明月#verify_failed|h:1a2b"))
    }

    @Test
    fun `plain nickname without separator is unchanged`() {
        // ★ 老记录（G1 之前写的）必须原样通过，否则升级后历史去重全部失效
        assertEquals("明月", IvyLog.ivyLogNameOf("明月"))
        assertEquals("Luna", IvyLog.ivyLogNameOf("Luna"))
        assertEquals("#1号", IvyLog.ivyLogNameOf("#1号"))
    }

    @Test
    fun `empty post tail still yields the nickname`() {
        // "明月|" —— 空后缀。宁可当作「没有帖指纹」，昵称必须保住
        assertEquals("明月", IvyLog.ivyLogNameOf("明月|"))
        assertEquals("明月", IvyLog.ivyLogNameOf("明月|   "))
        // 只有分隔符、没有名字 → 空串（调用方会跳过，不入集合）
        assertEquals("", IvyLog.ivyLogNameOf("|h:1a2b"))
        assertEquals("", IvyLog.ivyLogNameOf("|"))
    }

    @Test
    fun `hash post key round trips through the log format`() {
        // 指纹本身是 `h:` + 十六进制 hash；拼进去再剥出来要能对上
        val fp = IvyLog.ivyPostFingerprint("清醒来的有那么容易吗 那是无数个夜晚")
        assertTrue("hash 指纹应带 h: 前缀，实际=$fp", fp.startsWith("h:"))
        val name = IvyLog.ivySendLogName("明月", fp)
        assertEquals("明月|$fp", name)
        assertEquals("明月", IvyLog.ivyLogNameOf(name))
        assertEquals(fp, IvyLog.ivyLogPostKeyOf(name))
    }

    @Test
    fun `post key extraction only accepts known prefixes`() {
        assertEquals("h:1a2b", IvyLog.ivyLogPostKeyOf("明月|h:1a2b"))
        assertEquals("p:abc", IvyLog.ivyLogPostKeyOf("明月|p:abc"))
        assertEquals("h:1a2b", IvyLog.ivyLogPostKeyOf("明月|h:1a2b#verify_failed"))
        // 老记录 / 空后缀 / 不像指纹的尾段 → 都没有帖指纹
        assertEquals("", IvyLog.ivyLogPostKeyOf("明月"))
        assertEquals("", IvyLog.ivyLogPostKeyOf("明月|"))
        assertEquals("", IvyLog.ivyLogPostKeyOf("明月|我不是指纹"))
        assertEquals("", IvyLog.ivyLogPostKeyOf(""))
    }

    @Test
    fun `post log name stripping is idempotent`() {
        // 剥一次和剥两次结果一样（每一轮都会对同一条历史记录再剥一遍）
        val once = IvyLog.ivyLogNameOf("明月|h:1a2b#verify_failed")
        assertEquals("明月", once)
        assertEquals(once, IvyLog.ivyLogNameOf(once))
        assertEquals(once, IvyLog.ivyLogNameOf(IvyLog.ivyLogNameOf(once)))
    }

    // ---------- ⑨ 帖指纹本身（★ G1）----------

    @Test
    fun `same content yields the same fingerprint`() {
        val a = IvyLog.ivyPostFingerprint("今天去看了海边的日落，风很舒服")
        val b = IvyLog.ivyPostFingerprint("今天去看了海边的日落，风很舒服")
        assertEquals(a, b)
        // 空白归一化：dump 出来的详情页正文换行很多，列表页是一行
        assertEquals(
            IvyLog.ivyPostFingerprint("今天去看了海边的日落，风很舒服"),
            IvyLog.ivyPostFingerprint("  今天去看了海边的日落，\n风很舒服  "),
        )
    }

    @Test
    fun `different content yields different fingerprints`() {
        assertNotEquals(
            IvyLog.ivyPostFingerprint("今天去看了海边的日落，风很舒服"),
            IvyLog.ivyPostFingerprint("今天去看了海边的日落，风很大"),
        )
        // 只是开头相同、后面不同 —— 取前 40 字，长度都不足 40 所以整句参与
        assertNotEquals(
            IvyLog.ivyPostFingerprint("短帖 A"),
            IvyLog.ivyPostFingerprint("短帖 B"),
        )
    }

    @Test
    fun `blank content has no fingerprint`() {
        // 正文读不到 → 空指纹，调用方退回纯昵称（人级闸门仍然在）
        assertEquals("", IvyLog.ivyPostFingerprint(""))
        assertEquals("", IvyLog.ivyPostFingerprint("   "))
        assertEquals("", IvyLog.ivyPostFingerprint("\n\t "))
    }

    @Test
    fun `blank post key falls back to plain nickname`() {
        // ★ 帖指纹为空时绝不能写出 "明月|" —— 那样老读取路径会切错
        assertEquals("明月", IvyLog.ivySendLogName("明月", ""))
        assertEquals("明月", IvyLog.ivySendLogName("明月", "   "))
        // 昵称为空时也不拼
        assertEquals("", IvyLog.ivySendLogName("", "h:1a2b"))
        // 正常拼装
        assertEquals("明月|h:1a2b", IvyLog.ivySendLogName("  明月 ", " h:1a2b "))
    }

    @Test
    fun `per post key differs for two posts by the same person`() {
        // ★ G1 的语义本身：同一个人、两条帖子 → 两个不同的帖级 key
        val nick = "明月"
        val k1 = nick + IvyLog.POST_KEY_SEP +
            IvyLog.ivyPostFingerprint("第一帖：今天去看了海边的日落，风很舒服")
        val k2 = nick + IvyLog.POST_KEY_SEP +
            IvyLog.ivyPostFingerprint("第二帖：终于把那个难缠的项目收尾了真累")
        assertNotEquals(k1, k2)
        // 但剥回去是同一个「人」（人级闸门仍然命中）
        assertEquals(nick, IvyLog.ivyLogNameOf(k1))
        assertEquals(nick, IvyLog.ivyLogNameOf(k2))
    }
}
