package com.love.soulmate.ivy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * [IvyBot.chooseAvatarBounds] 的纯 JVM 用例（P1，2026-11-28）。
 *
 * ── 为什么这一条值得单独写测试 ──
 *   `readProfile` 自己跑不了（要 u2 dump、要 swipe、要真机），但它**做错的那一步**
 *   是纯逻辑：滚屏之后该用哪一份 `user_avatar` 坐标。把它抽成纯函数之后，
 *   这个曾经发生在真机上的事故（裁到文字区 → 视觉模型忠实答「不是人像」→ 4/4 全拒）
 *   就变成一个可以在 CI 上盯死的三条分支。
 *
 * ── 不变量（所有用例都在守它）──
 *   返回值必须能和 **onPage 被调用那一刻的截图**对上。`evaluateRegionIvy` 在那个
 *   回调里现拍一帧、按这个坐标去裁；坐标早一帧 = 裁到别的区域。
 *
 * ── 最容易写错的一条 ──
 *   [scrolledButCurrentNullIsNullNotFirst] —— 滚了屏却读不到头像时**不许退回**首帧。
 *   直觉上「有个坐标总比没有强」，但那正是把文字区当头像送进模型的写法。
 *   宁可不打分（上游报「没有人像分」），也不要凭一块文字否掉一个真人。
 */
class IvyBotChooseAvatarBoundsTest {

    /** 首帧的头像（真机上头像在 y≈300 那一带） */
    private val firstFrame = intArrayOf(48, 300, 184, 436)

    /** 滚了一屏之后的头像 —— 位置不同，这就是两份坐标不能混用的原因 */
    private val currentFrame = intArrayOf(48, 120, 184, 256)

    // ---------- ① 没滚屏：用首帧（此刻首帧就是当前帧） ----------

    @Test
    fun `not scrolled uses the first frame`() {
        val b = IvyBot.chooseAvatarBounds(firstFrame, currentFrame, scrolled = false)
        assertSame(firstFrame, b)
    }

    @Test
    fun `not scrolled and first frame missing yields null`() {
        val b = IvyBot.chooseAvatarBounds(null, currentFrame, scrolled = false)
        assertNull(b)
    }

    // ---------- ② 滚了屏：只认当前帧 ----------

    @Test
    fun `scrolled uses the current frame`() {
        val b = IvyBot.chooseAvatarBounds(firstFrame, currentFrame, scrolled = true)
        assertSame(currentFrame, b)
    }

    // ---------- ③ ★ 滚了屏但当前帧没有头像：null，绝不退回首帧 ----------

    @Test
    fun `scrolled but current null is null not first`() {
        // ★ 全组最重要的一条：这正是「头像滑出屏幕」的真实情形。
        val b = IvyBot.chooseAvatarBounds(firstFrame, null, scrolled = true)
        assertNull(b)
    }

    // ---------- ④ 都 null ----------

    @Test
    fun `both null yields null in either mode`() {
        assertNull(IvyBot.chooseAvatarBounds(null, null, scrolled = false))
        assertNull(IvyBot.chooseAvatarBounds(null, null, scrolled = true))
    }

    // ---------- ⑤ 内容不能被改写 ----------

    @Test
    fun `the chosen bounds are passed through unchanged`() {
        // 不许在这里做偏移/夹取 —— 那会把「同一帧」这个前提悄悄破坏掉
        val b = IvyBot.chooseAvatarBounds(firstFrame, currentFrame, scrolled = true)
        requireNotNull(b)
        assertEquals(listOf(48, 120, 184, 256), b.toList())
    }
}
