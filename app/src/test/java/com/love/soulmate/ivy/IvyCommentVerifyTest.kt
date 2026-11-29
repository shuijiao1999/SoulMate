package com.love.soulmate.ivy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 青藤评论「读回验证」的纯 JVM 用例（V1–V4，2026-11-28）。
 *
 * 只测纯函数：不连手机、不 dump、不点、不等。
 *
 * ── 这组用例钉住的是什么 ──
 *   真机现状：点发送 → 死等 2.5s → 读「视口最下方那条」→ 没匹配 → 往下滚 1 屏再读
 *   → 还没匹配 → 判 `verify_failed`。评论**很可能已经发出去了**，
 *   只是读回的锚点（lastCommentText = 列表最后一条）和滚动策略都找不到它。
 *
 *   修法有两半，这里各钉一半：
 *     · 判据从「最下方那条」改成「可见区任一条」→ [commentMatches] / [hasComment]
 *     · 一次读到 ≠ 真的没发：空白差异、平台前缀、长评截断都必须认得出来
 *   闸门那一半（都没命中仍然 false → verify_failed → 不重发）不在纯函数里，
 *   由 [IvyCommentSetTest] 的「到底」判据和 IvyBot 的返回码保证。
 */
class IvyCommentVerifyTest {

    // ---------- commentMatches：同一句话的几种写法 ----------

    @Test
    fun `identical text matches`() {
        assertTrue(commentMatches("你的这段话说得很真诚", "你的这段话说得很真诚"))
    }

    @Test
    fun `want contains got and got is long enough`() {
        // 平台把长评论截断展示：读到的是我这句话的前半截（≥6 字）
        val want = "看下来你是个很在意细节的人，这种帖子现在不多了"
        val got = "看下来你是个很在意细节的人"
        assertTrue("截断展示必须认出来", commentMatches(want, got))
    }

    @Test
    fun `got contains want`() {
        // 平台给我的评论加了尾巴 / 把我的话和引文拼在一条里
        val want = "写得很实在"
        val got = "写得很实在，同意楼上"
        assertTrue(commentMatches(want, got))
    }

    @Test
    fun `whitespace difference still matches`() {
        // 真机上青藤会把换行折叠、连续空格压缩：同一个字串空白形态完全不同
        assertTrue(commentMatches("你好 啊", "你好啊"))
        assertTrue(commentMatches("你好啊", "你好 啊"))
        assertTrue(commentMatches("第一行\n第二行", "第一行 第二行"))
    }

    @Test
    fun `full width and nbsp are normalized away`() {
        // \u3000 全角空格、\u00a0 不换行空格：Java 的 \s 都不匹配，必须显式清掉
        assertTrue(commentMatches("上海 今天 很冷", "上海\u3000今天\u00a0很冷"))
    }

    @Test
    fun `short got that is not equal does not match`() {
        // ★ 反向护栏：短 got 不允许靠「被包含」混过去，否则别人的「嗯」「哈哈」
        //   会把每一轮都判成成功 —— 那是把闸门拆了，不是让它更准。
        val want = "你写的这些我都经历过"
        assertFalse(commentMatches(want, "嗯嗯"))
        assertFalse(commentMatches(want, "哈哈"))
        assertFalse(commentMatches(want, "这 些"))
    }

    @Test
    fun `empty got does not match`() {
        assertFalse(commentMatches("随便说点什么", ""))
        assertFalse(commentMatches("随便说点什么", "   "))
        assertFalse(commentMatches("随便说点什么", "\n\t"))
    }

    @Test
    fun `empty want does not match`() {
        // want 空 = 没东西可比，绝不能判成功
        assertFalse(commentMatches("", "随便说点什么"))
        assertFalse(commentMatches("", ""))
    }

    @Test
    fun `completely different text does not match`() {
        assertFalse(commentMatches("你的这段话说得很真诚", "哈哈哈太搞笑了吧"))
        assertFalse(commentMatches("今天加班到现在", "我也想去云南玩"))
    }

    @Test
    fun `pure whitespace normalization equality`() {
        val want = "  你 说 的 对  "
        val got = "\n你说的\n对\n"
        assertTrue(commentMatches(want, got))
    }

    @Test
    fun `platform prefix at-mention still matches`() {
        // ★ 设计上应该过：平台可能给评论加「@xx：」前缀（回复某人的形态），
        //   这时 got 里**完整包含** want，走 got.contains(want) 那一路。
        //   钉住它，免得以后有人把这条分支删掉。
        val want = "这个观点我同意，尤其是最后一句"
        val got = "@楼上的猫：这个观点我同意，尤其是最后一句"
        assertTrue(commentMatches(want, got))
    }

    @Test
    fun `reply prefix with whitespace still matches`() {
        val want = "说得挺好"
        val got = "回复 @小王： 说得挺好"
        assertTrue(commentMatches(want, got))
    }

    @Test
    fun `exactly six chars contained matches boundary`() {
        // ≥6 的下边界：正好 6 字算够
        val want = "这句话有六个字啊啊"
        assertTrue(commentMatches(want, "这句话有六个"))
        // 5 字不够（且不相等）→ false，这正是把「最短可真命中」和「凑巧撞上」分开的地方
        assertFalse(commentMatches(want, "这句话有六"))
    }

    @Test
    fun `normCommentText strips all whitespace kinds`() {
        assertEquals("你好啊", normCommentText(" 你 好\u3000啊\u00a0"))
        assertEquals("", normCommentText(" \n\t\u3000"))
    }

    // ---------- hasComment：可见区内任一条 ----------

    private fun detail(vararg texts: String, count: Int = -1) = MomentDetail(
        commentCount = count,
        comments = texts.map { MomentComment(text = it) },
    )

    @Test
    fun `hasComment hits when any comment matches`() {
        val d = detail("哈哈太搞笑了吧", "你的这段话说得很真诚", "楼上说得对")
        assertTrue("中间那条命中就够了", d.hasComment("你的这段话说得很真诚"))
    }

    @Test
    fun `hasComment misses when nothing matches`() {
        val d = detail("哈哈太搞笑了吧", "楼上说得对")
        assertFalse(d.hasComment("你的这段话说得很真诚"))
    }

    @Test
    fun `hasComment is false for empty comments`() {
        // 空评论列表 = 读不到，不是「发成功了」
        assertFalse(MomentDetail().hasComment("随便一句话"))
        assertFalse(detail().hasComment("随便一句话"))
    }

    @Test
    fun `hasComment matches any of many comments`() {
        val d = detail(
            "第一条", "第二条", "第三条", "第四条", "第五条", "第六条",
            "第七条", "第八条", "第九条", "第十条", "我要找的就是这一条评论",
        )
        assertTrue(d.hasComment("我要找的就是这一条评论"))
    }

    @Test
    fun `hasComment does not require being the last one`() {
        // ★ 这就是 V1 的核心：命中项在**开头**（新评论插在「评论 N」标题正下方），
        //   而 lastCommentText 是最后一条 —— 旧实现永远读不到它。
        val d = detail("我刚发的那句话", "别人的旧评论一", "别人的旧评论二")
        assertTrue(d.hasComment("我刚发的那句话"))
        assertEquals("旧实现读的就是这个（所以永远匹配不上）", "别人的旧评论二", d.lastCommentText)
    }

    @Test
    fun `hasComment ignores whitespace differences across the list`() {
        val d = detail("别人的评论", "你 说的 这段 话")
        assertTrue(d.hasComment("你说的这段话"))
    }

    // ---------- sameCommentSet：「到底了」 ----------

    @Test
    fun `same comment set detects identical batches`() {
        val a = listOf("评论一", "评论二", "评论三")
        val b = listOf("评论一", "评论二", "评论三")
        assertTrue(sameCommentSet(a, b))
    }

    @Test
    fun `same comment set is whitespace insensitive`() {
        assertTrue(
            sameCommentSet(
                listOf("评论一", "评论 二"),
                listOf("评论一", "评论二"),
            )
        )
    }

    @Test
    fun `different comment sets are not the same`() {
        assertFalse(sameCommentSet(listOf("评论一", "评论二"), listOf("评论一", "评论三")))
        assertFalse(sameCommentSet(listOf("评论一"), listOf("评论一", "评论二")))
    }

    @Test
    fun `empty batches are never treated as bottom`() {
        // ★ 关键：读到 0 条可能是「dump 到半截树」，当成到底会提前放弃 → 又变回误判
        assertFalse(sameCommentSet(emptyList(), emptyList()))
        assertFalse(sameCommentSet(emptyList(), listOf("评论一")))
        assertFalse(sameCommentSet(listOf("评论一"), emptyList()))
        assertFalse(sameCommentSet(listOf("", "  "), listOf("", "  ")))
    }

    @Test
    fun `order does not matter for bottom detection`() {
        // 到底之后前后两帧的条目顺序可能因为可见性略有不同；判「到底」只看集合
        assertTrue(sameCommentSet(listOf("甲", "乙", "丙"), listOf("丙", "甲", "乙")))
    }

    @Test
    fun `duplicate texts do not break comparison`() {
        assertTrue(sameCommentSet(listOf("哈哈", "哈哈", "好"), listOf("好", "哈哈")))
    }
}
