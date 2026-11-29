package com.love.soulmate.engine

import com.love.soulmate.ivy.LikeCard
import com.love.soulmate.ivy.LikeCleanEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * 「清理喜欢列表」改成**随机单人、慢节奏**之后的测试（2026-11-28）。
 *
 * 用户原话：「一个人一个人的去取消，一次性对所有人是太浪费时间，
 * 每次最多花十分钟，随机选择一个人点开，不追求一次性删完」。
 *
 * ── 这里测什么 ──
 *   ① C1 默认值 / 上限：[Features.ivyCleanMax] 默认 **1**、
 *      [Features.clampCleanMax] 上限收到 **5**；
 *   ② C2 随机选择：抽出来的两个纯函数
 *      [LikeCleanEngine.pickRandomScreen] / [LikeCleanEngine.pickRandomCard]
 *      的边界与可复现性。
 *
 * ── 为什么只测纯函数 ──
 *   [LikeCleanEngine.run] 一进去就 `screenshotBitmap` / `driver.enterLikeList()`，
 *   真机上才有意义。随机逻辑被特意抽成**不碰 Android 的纯函数**，
 *   就是为了能在 JVM 上把「随机到什么程度 / 边界怎么退化」钉死。
 *
 * ── 为什么这里又抄了一遍 StubPrefs / newContext ──
 *   和 [FeaturesIvyInboundTest] 同样的原因：[FeaturesPrefsTest] 里的替身是
 *   `private` 的，抽公共工具类要动另一个文件，而本次改动不该扩大范围。
 *   只测默认常量的话其实连 prefs 都不需要，见下面的测试。
 */
class FeaturesCleanTest {

    // ────────────────────────── C1：默认值与上限 ──────────────────────────

    @Test
    fun `ivyCleanMax defaults to one person per run`() {
        // 用户要「一个人一个人的去取消」→ 默认必须是 1，不是 10。
        assertEquals(1, Features().ivyCleanMax)
    }

    @Test
    fun `clampCleanMax caps at five`() {
        // 上限从 50 收到 5：留一点余地，但不允许回到「一次删十个」的批量模式。
        assertEquals(5, Features.clampCleanMax(50))
        assertEquals(5, Features.clampCleanMax(10))
        assertEquals(5, Features.clampCleanMax(6))
        assertEquals(5, Features.clampCleanMax(Features.CLEAN_MAX_MAX))
    }

    @Test
    fun `clampCleanMax keeps legal small values untouched`() {
        assertEquals(1, Features.clampCleanMax(1))
        assertEquals(2, Features.clampCleanMax(2))
        assertEquals(3, Features.clampCleanMax(3))
        assertEquals(5, Features.clampCleanMax(5))
        assertEquals(0, Features.clampCleanMax(0))
    }

    @Test
    fun `clampCleanMax never goes negative`() {
        assertEquals(0, Features.clampCleanMax(-1))
        assertEquals(0, Features.clampCleanMax(Int.MIN_VALUE))
    }

    @Test
    fun `clean max bounds are the documented ones`() {
        assertEquals(0, Features.CLEAN_MAX_MIN)
        assertEquals(5, Features.CLEAN_MAX_MAX)
    }

    // ────────────────────────── C2：随机屏数 ──────────────────────────

    @Test
    fun `pickRandomScreen sticks to the documented 0 to 5 range`() {
        val rand = Random(20261128L)
        // 采样 500 次：结果必须永远落在 0..5（一屏 6-8 张卡，翻更多屏 10 分钟不够）
        repeat(500) {
            val s = LikeCleanEngine.pickRandomScreen(rand, 6)
            assertTrue("屏数越界：$s", s in 0..5)
        }
        // maxScroll 给得再大也只到 5
        val big = Random(7L)
        repeat(200) {
            val s = LikeCleanEngine.pickRandomScreen(big, 999)
            assertTrue("屏数越界：$s", s in 0..5)
        }
    }

    @Test
    fun `pickRandomScreen returns zero when maxScroll is zero`() {
        // maxScroll = 0 = 只看第一屏。这里**不能**让 nextInt(0, 0) 抛异常。
        val rand = Random(1L)
        repeat(50) { assertEquals(0, LikeCleanEngine.pickRandomScreen(rand, 0)) }
        // 负数同样退化到 0（老配置 / 手改 prefs）
        assertEquals(0, LikeCleanEngine.pickRandomScreen(rand, -3))
        // maxScroll = 1 → 只有 0 这一个合法值
        repeat(50) { assertEquals(0, LikeCleanEngine.pickRandomScreen(rand, 1)) }
    }

    @Test
    fun `pickRandomScreen is deterministic for a fixed seed`() {
        // 同一个 seed + 同样的调用序列 → 结果完全一样（测试可复现的前提）
        val a = Random(42L)
        val b = Random(42L)
        repeat(30) {
            assertEquals(
                LikeCleanEngine.pickRandomScreen(a, 6),
                LikeCleanEngine.pickRandomScreen(b, 6),
            )
        }
    }

    @Test
    fun `pickRandomScreen varies across different seeds`() {
        // 不同 seed 多次采样：结果集合必须不止一个值，
        // 否则「随机翻屏」名不副实（每次都会从第一屏挑，前几个人被反复看到）。
        val results = (0 until 40).map { LikeCleanEngine.pickRandomScreen(Random(it.toLong()), 6) }
        assertTrue("不同 seed 只得到 $results —— 随机没有生效", results.toSet().size >= 2)
    }

    // ────────────────────────── C2：随机挑卡 ──────────────────────────

    @Test
    fun `pickRandomCard returns null on an empty screen`() {
        // 列表见底 / 这一屏读不到卡片 = 正常结束，不是异常
        assertNull(LikeCleanEngine.pickRandomCard(emptyList(), Random(3L)))
    }

    @Test
    fun `pickRandomCard returns the only card when there is one`() {
        val only = card(0)
        assertEquals(only, LikeCleanEngine.pickRandomCard(listOf(only), Random(5L)))
        // 多试几次，一张卡就只能是它
        repeat(20) {
            assertEquals(only, LikeCleanEngine.pickRandomCard(listOf(only), Random(it.toLong())))
        }
    }

    @Test
    fun `pickRandomCard is deterministic for a fixed seed`() {
        val cards = (0 until 6).map { card(it) }
        val a = Random(2026L)
        val b = Random(2026L)
        repeat(30) {
            assertEquals(
                LikeCleanEngine.pickRandomCard(cards, a),
                LikeCleanEngine.pickRandomCard(cards, b),
            )
        }
        // 而且挑中的一定来自这一屏（不能凭空造卡）
        assertTrue(LikeCleanEngine.pickRandomCard(cards, Random(1L)) in cards)
    }

    @Test
    fun `pickRandomCard varies across different seeds`() {
        val cards = (0 until 6).map { card(it) }
        val picked = (0 until 60).map { LikeCleanEngine.pickRandomCard(cards, Random(it.toLong())) }
        // 全部命中同一张 = 又变成「每次都点同一个人」，不是随机
        assertTrue(
            "不同 seed 只挑到 ${picked.toSet().size} 张卡 —— 随机没有生效",
            picked.toSet().size >= 2,
        )
        // 挑中的一定合法
        picked.forEach { assertNotNull(it); assertTrue(it in cards) }
    }

    @Test
    fun `pickRandomCard does not depend on the card order alone`() {
        // 反过来的理解：**同一张卡的表、不同 seed** 也可能挑到不同位置。
        // 这里再钉一次「不是永远取第 0 个」（最容易写错的实现就是 cards.first()）。
        val cards = (0 until 6).map { card(it) }
        val firstOften = (0 until 100).count {
            LikeCleanEngine.pickRandomCard(cards, Random(it.toLong())) === cards[0]
        }
        assertNotEquals("永远不会挑到第 0 张，随机源接错了？", 0, firstOften)
        assertNotEquals("永远都在挑第 0 张，等于没有随机", 100, firstOften)
    }

    // ────────────────────────── 帮手 ──────────────────────────

    /** 造一张「完整可见」形状的卡片（坐标只用来区分身份，不参与判定） */
    private fun card(i: Int): LikeCard = LikeCard(
        x1 = i * 10,
        y1 = i * 20,
        x2 = i * 10 + 100,
        y2 = i * 20 + 100,
        labels = listOf("${20 + i}岁"),
    )
}
