package com.love.soulmate.llm

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [Portrait.targetSize] 的纯 JVM 用例（P2，2026-11-28）。
 *
 * ── 为什么抽这个函数来测 ──
 *   `cropBase64` 全程是 Android Bitmap（`BitmapFactory.decodeByteArray` /
 *   `createBitmap` / `createScaledBitmap` / `compress`），JVM 上跑不了（会抛 Stub!）。
 *   但「这张图该被放大到多大」是**纯算术**，抽成 [Portrait.targetSize] 之后
 *   就能在 JVM 上盯死。放大规则错了（比如把 136×136 的头像原样发出去），
 *   症状是「视觉模型看不清 → 答不是人像 → 4/4 全拒」，在真机上很难反推到这里。
 *
 * ── 这些用例在守什么 ──
 *   ① 青藤头像 136×136 **必须**被放大（这是本次修复的主诉）；
 *   ② 正常照片尺寸不能被无意义地放大（多一次重采样，换不到信息）；
 *   ③ 细长图要**等比**放大（拉变形会让 slim（瘦）维度直接失效）。
 */
class PortraitCropTest {

    // ---------- ① 头像：一定要放大 ----------

    @Test
    fun `tiny 136 square avatar is upscaled to 320`() {
        // 真机实测的青藤主页 user_avatar 尺寸
        assertEquals(320 to 320, Portrait.targetSize(136, 136))
    }

    @Test
    fun `150 square is still a small image and gets upscaled`() {
        // 稍大一点但同样看不清五官的尺寸
        assertEquals(320 to 320, Portrait.targetSize(150, 150))
    }

    // ---------- ② 已经够大的照片：原样返回 ----------

    @Test
    fun `400x300 photo is left alone because short side almost reaches the target`() {
        // 短边 300，离 320 只差 1.07 倍 —— 放大纯属多一次重采样
        assertEquals(400 to 300, Portrait.targetSize(400, 300))
    }

    @Test
    fun `image already at the minimum side is untouched`() {
        assertEquals(320 to 320, Portrait.targetSize(320, 320))
    }

    @Test
    fun `large photo2 is untouched`() {
        // 青藤相册大图真机尺寸量级
        assertEquals(1368 to 1270, Portrait.targetSize(1368, 1270))
    }

    // ---------- ③ 细长图：等比放大，不许拉变形 ----------

    @Test
    fun `100x500 upscales proportionally to 320x1600`() {
        // 短边 100 → 放大 3.2 倍，长边跟着涨到 1600（不是 320×500）
        assertEquals(320 to 1600, Portrait.targetSize(100, 500))
    }

    @Test
    fun `wide 500x100 upscales proportionally the other way`() {
        assertEquals(1600 to 320, Portrait.targetSize(500, 100))
    }

    @Test
    fun `aspect ratio is preserved for a non square avatar crop`() {
        val (w, h) = Portrait.targetSize(120, 180)
        // 2:3 的比例必须保住（短边 120 → ×2.667 → 320×480）
        assertEquals(320 to 480, w to h)
        assertEquals(2.0 / 3.0, w.toDouble() / h.toDouble(), 0.01)
    }

    // ---------- ④ 退化输入 ----------

    @Test
    fun `zero or negative size is returned unchanged for the caller to reject`() {
        assertEquals(0 to 0, Portrait.targetSize(0, 0))
        assertEquals(0 to 120, Portrait.targetSize(0, 120))
        assertEquals(-5 to 100, Portrait.targetSize(-5, 100))
    }

    @Test
    fun `custom minSide is honoured`() {
        // 换个阈值时行为要跟着变（不要写死 320）
        assertEquals(640 to 640, Portrait.targetSize(136, 136, minSide = 640))
        assertEquals(136 to 136, Portrait.targetSize(136, 136, minSide = 100))
    }
}
