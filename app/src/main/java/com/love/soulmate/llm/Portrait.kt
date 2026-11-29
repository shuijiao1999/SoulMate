package com.love.soulmate.llm

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.love.soulmate.core.Screen
import com.love.soulmate.core.Shell

/**
 * 人像审美筛选。
 *
 * ── 用户需求（2026-11-24）──
 * 「如果空间有人像图的话，我希望你能识别下人像，
 *   我喜欢的女孩子是比较瘦，然后图片的美颜不要太严重，长相比较可爱的」
 *
 * ── 怎么实现 ──
 * 三步：
 *   1. 从帖子配图区域截出图片（用 u2 的 bounds）
 *   2. 把图片发给视觉模型，让它打分
 *   3. 分数不够就跳过这个人
 *
 * ── 评分设计（关键）──
 * 用户给了三个维度，权重不同：
 *
 *   slim    瘦        —— 最重要，用户明确说「比较瘦」
 *   natural 美颜轻    —— 重要，「不要太严重」
 *   cute    可爱      —— 加分项，「长相可爱」
 *
 * 模型输出 JSON，这里转成 0-100 分：
 *   基础 50
 *   slim:    +25（瘦）/+10（匀称）/-15（偏胖）
 *   natural: +15（自然）/+5（轻微）/ -20（重度美颜）
 *   cute:    +10（可爱）/0（一般）
 *   不是人像：直接 0 分（跳过）
 *
 * ── 为什么要量化 ──
 * 让模型直接说「我喜欢/不喜欢」不稳定（每次判断飘）。
 * 拆成三个可观测维度打分，再按权重算，结果稳定得多，
 * 而且用户如果觉得「瘦」更重要，可以调权重。
 */
object Portrait {

    /** 一张图的人像评估 */
    data class Score(
        /** 是不是人像（有人脸/人物） */
        val isPortrait: Boolean = false,
        /** 瘦：0-10，10 = 很瘦 */
        val slim: Int = 0,
        /** 美颜轻：0-10，10 = 完全自然 */
        val natural: Int = 0,
        /** 可爱：0-10 */
        val cute: Int = 0,
        /** 综合分 0-100 */
        val total: Int = 0,
        /** 模型给的一句话理由 */
        val reason: String = "",
        // ── 以下三个维度是青藤（Q2，2026-11-27）新加的 ──
        // ★ 一律追加在最后：Soul 的 parseScore 用位置参数构造 Score，
        //   插在中间会把 reason(String) 塞进 Int 位，破坏既有调用。
        /** 二次元/cos 气质：0-10，10=明显（cos 服/痛包/手办背景/动漫元素） */
        val anime: Int = 0,
        /** 看起来是否娇小（对应 155-170 的软判断）：0-10，10=明显娇小 */
        val petite: Int = 0,
        /** 模型目测年龄（整数岁）；0 = 没猜出来 */
        val ageGuess: Int = 0,
    ) {
        companion object {
            val EMPTY = Score()
        }
    }

    /** 通过分数线（默认 60） */
    private const val PASS_LINE = 60

    /**
     * 截屏校验参数（2026-11-28，审查「阻断-2」）。
     *
     * [SHOT_TRIES]          失败重试次数（PC 侧 delete4.py 是 4 次，这里 3 次：
     *                       一次 screencap 约 1.5s，3 次 ≈ 5s，再久就该让调用方放弃）
     * [SHOT_MIN_BYTES]      小于这个长度一定不是一张有效 PNG（沿用原值 10,000）
     * [SHOT_MTIME_SLACK_MS] mtime 允许比 t0 早多少。给 1000ms 是因为
     *                       `screencap` 的写入时间戳精度在不同 ROM 上有抖动；
     *                       PC 侧用的是 1 秒，这里对齐。**不能放宽到分钟级**，
     *                       那等于没有新鲜度校验。
     */
    private const val SHOT_TRIES = 3
    private const val SHOT_MIN_BYTES = 10_000
    private const val SHOT_MTIME_SLACK_MS = 1_000L

    /**
     * 评估当前屏幕上某个区域的图片。
     *
     * @param bounds 图片所在区域 [x1, y1, x2, y2]
     * @return 评分；截图或识别失败返回 null
     */
    fun evaluateRegion(bounds: IntArray): Score? {
        if (bounds.size < 4) return null
        val x1 = bounds[0]
        val y1 = bounds[1]
        val x2 = bounds[2]
        val y2 = bounds[3]
        if (x2 - x1 < 80 || y2 - y1 < 80) return null   // 太小，不是人像图

        // ① 截屏
        val full = screenshotBase64() ?: return null

        // ② 问模型
        val q = buildString {
            appendLine("这是一张社交软件里的照片。请评估里面的人像。")
            appendLine()
            appendLine("严格按以下标准打分（1-10 分）：")
            appendLine("1. slim（身材瘦）：10=明显偏瘦/骨架细，5=匀称，1=偏胖")
            appendLine("2. natural（美颜轻）：10=几乎无美颜/素颜感，5=轻微滤镜，1=重度磨皮/脸型失真")
            appendLine("3. cute（长相可爱）：10=非常可爱，5=一般，1=不符合")
            appendLine()
            appendLine("如果图里没有人脸或人物（纯风景/食物/宠物/文字截图），")
            appendLine("isPortrait 填 false，其余填 0。")
            appendLine()
            appendLine("只输出 JSON，不要解释：")
            appendLine("{\"isPortrait\":true,\"slim\":8,\"natural\":5,\"cute\":7,\"reason\":\"一句话\"}")
        }

        val raw = try {
            com.love.soulmate.core.Vision.describe(q)
        } catch (_: Throwable) {
            return null
        }
        if (raw.isBlank()) return null

        return parseScore(raw)
    }

    /**
     * 截屏并裁出 [x1,y1,x2,y2] 区域，转 base64（**JPEG q90，短边不足 320 会先放大**）。
     * 失败返回 null。
     *
     * 裁剪时给一点边距（头像裁太紧会切到下巴/头顶），并夹到屏幕范围内。
     *
     * ── ★ 2026-11-28 改（P2）：小图放大 + 编码对齐 mime ──
     *   ① **放大**：青藤主页的头像 `user_avatar` 只有 136×136（真机实测）。
     *      136px 的正脸送进视觉模型基本看不清五官，模型只能说「不像人像 / 看不清」，
     *      于是被当成「不是人像」一票否掉。[targetSize] 把短边抬到 [MIN_SHORT_SIDE]，
     *      用双线性（`filter = true`）放大 —— 放大会糊，但**五官轮廓比 136px 强得多**，
     *      这是「有没有人」这个判断最需要的信息。
     *   ② **JPEG q90**：以前发 PNG。136×136 的 PNG 里，一张照片的色块用 PNG 存
     *      反而比 JPEG 大、而且是「无损」地保留了放大后的块状边缘，对模型没有好处。
     *      现在统一 JPEG q90 —— 和 [com.love.soulmate.llm.FaceScore.cropToBase64] 的配方一致，
     *      也和 [com.love.soulmate.llm.Llm.askVision] 里 data URL 写的 `image/jpeg` **终于对上了**
     *      （以前传 PNG 字节却标 `image/jpeg`，是标错了 mime）。
     *
     * ★ 调用方 [evaluateRegionIvy] 会打一行日志报裁剪区和产出尺寸（只报坐标和尺寸，不报内容）。
     */
    internal fun cropBase64(x1: Int, y1: Int, x2: Int, y2: Int): String? {
        val bmp = screenshotBitmap() ?: return null
        return try {
            val c = cropFrom(bmp, x1, y1, x2, y2) ?: return null
            try {
                encodeJpeg(c.bmp)
            } finally {
                if (!c.bmp.isRecycled) c.bmp.recycle()
            }
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    /**
     * 裁剪并放大后的结果（给日志报尺寸、给 P3 判「是不是小图兜底」用）。
     *
     * @param x1 实际裁出来的左上角 x（已含边距、已夹到屏内）
     * @param srcW 放大前的宽 —— P3 的重试判据用的是这个（放大不产生信息）
     */
    internal class Crop(
        val bmp: Bitmap,
        val x1: Int, val y1: Int, val x2: Int, val y2: Int,
        val srcW: Int, val srcH: Int,
    ) {
        val w: Int get() = bmp.width
        val h: Int get() = bmp.height
        /** 放大前那张图的短边（P3 判「这是不是头像兜底的小图」） */
        val srcShortSide: Int get() = minOf(srcW, srcH)
    }

    /**
     * 从一张**已经解好的**整屏 Bitmap 里裁出 [x1..x2, y1..y2] 并（短边不足时）放大。
     *
     * ★ 返回的 Bitmap 是**新对象**，调用方负责 recycle；[src] 不会被回收、也不会被返回。
     * ★ 放大后长边也会涨（按比例），所以 100×500 会变成 320×1600 —— 见 [targetSize]。
     *
     * ── 为什么参数是 Bitmap 而不是内部自己截屏（P3，2026-11-28）──
     *   P3 的重试要用**同一帧**的整屏图（裁一块 → 看不清 → 拿整屏再问一次）。
     *   如果这里自己截屏，重试时就会再截一次，两票评的可能是两个不同的画面。
     *   拆成「截一次 + 从这张图里反复裁」之后，整屏重试和裁剪区域**严格同帧**。
     */
    internal fun cropFrom(src: Bitmap, x1: Int, y1: Int, x2: Int, y2: Int): Crop? {
        val pad = ((x2 - x1).coerceAtMost(y2 - y1) / 10).coerceAtLeast(8)
        val cx1 = (x1 - pad).coerceAtLeast(0)
        val cy1 = (y1 - pad).coerceAtLeast(0)
        val cx2 = (x2 + pad).coerceAtMost(src.width)
        val cy2 = (y2 + pad).coerceAtMost(src.height)
        if (cx2 - cx1 < 60 || cy2 - cy1 < 60) return null
        val cropped = try {
            Bitmap.createBitmap(src, cx1, cy1, cx2 - cx1, cy2 - cy1)
        } catch (_: Throwable) {
            return null
        }
        // 裁出来的可能就直接是原图对象（矩形等于全图时 Android 不新建 "no new bitmap is created"），
        // 那就必须复制一份再交出去 —— 否则调用方 recycle 它会把整屏图一起回收。
        val own = if (cropped === src) {
            try {
                src.copy(Bitmap.Config.ARGB_8888, false)
            } catch (_: Throwable) {
                null
            } ?: return null
        } else {
            cropped
        }

        // ★ 记下放大前的尺寸：P3 的重试判据用这个（放大不产生信息，
        //   136×136 放大到 320×320 之后短边看着够了，但里头还是 136px 的像素）。
        val own0w = own.width
        val own0h = own.height
        val (tw, th) = targetSize(own0w, own0h)
        val out = if (tw != own.width || th != own.height) {
            try {
                Bitmap.createScaledBitmap(own, tw, th, true).also {
                    if (!own.isRecycled) own.recycle()
                }
            } catch (_: Throwable) {
                own
            }
        } else {
            own
        }
        return Crop(out, cx1, cy1, cx2, cy2, own0w, own0h)
    }

    /** JPEG 质量。和 [com.love.soulmate.llm.FaceScore] 的配方一致（q90）。 */
    internal const val JPEG_QUALITY = 90

    /** 送视觉模型的最小短边（低于这个值模型看不清五官）。 */
    internal const val MIN_SHORT_SIDE = 320

    /**
     * 放大倍数低于这个值就不放大（见 [targetSize] 的「宽容带」说明）。
     *
     * 取 1.5：136×136 的头像是 2.35×（该放），400×300 的照片是 1.07×（不该放）。
     * 落在这条线以下的放大只是把已有像素铺开，多一次重采样、换不到信息。
     */
    private const val MIN_UPSCALE = 1.5f

    /**
     * 把一张图编码成 base64 JPEG（q90）。
     *
     * ★ 为什么单独抽出来：[cropBase64] 和 P3 的「整屏重试」都要编码，
     *   两处各写一份迟早参数不一致（一处 q90 一处 q70，模型表现就飘了）。
     */
    internal fun encodeJpeg(bmp: Bitmap): String {
        val out = java.io.ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        return android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
    }

    /**
     * 算「送模型的那张图」的尺寸：短边明显不足 [minSide] 时**等比放大**到短边 [minSide]，
     * 已经够大（或只差一点点）就原样返回。
     *
     * ★ 纯函数，JVM 直接测（不碰 Bitmap）—— 见 `PortraitCropTest`。
     *
     * ── 为什么要放大 ──
     *   青藤头像 `user_avatar` 真机只有 136×136。136px 的脸对视觉模型来说太小，
     *   它分不清「一个模糊的人脸」和「一块色块」，输出就成了「不是人像」。
     *   这不怪模型 —— 输入本来就没有五官。
     *
     * ── 为什么按短边、为什么等比 ──
     *   · 短边决定「这张图里最小那个人有多大」，比长边更接近模型的可用性；
     *   · 等比缩放不会把人脸拉变形（拉变形会让 slim（瘦）这一维直接失效）。
     *
     * ── 为什么还留一条「差一点点就不放大」的宽容带 ──
     *   放大本身不产生信息，只是把同样的像素铺得更开。短边 300 放大到 320（1.07×）
     *   纯属多一次重采样 —— 而 400×300 这种「正常手机照片顺手裁出来的尺寸」正好
     *   落在这一档边缘。所以只在**放大倍数达到 [MIN_UPSCALE]** 时才真的放大，
     *   否则原样返回。这样三种真实输入各归各位：
     *     136×136（头像）→ 2.35× → 320×320
     *     150×150         → 2.13× → 320×320
     *     400×300（照片） → 1.07× → 不动
     *     100×500（细长） → 3.2×  → 320×1600
     *
     * @return `(宽, 高)`；退化输入（非正数）原值返回，交给调用方判废
     */
    internal fun targetSize(w: Int, h: Int, minSide: Int = MIN_SHORT_SIDE): Pair<Int, Int> {
        if (w <= 0 || h <= 0 || minSide <= 0) return w to h
        val short = minOf(w, h)
        if (short >= minSide) return w to h
        val scale = minSide.toFloat() / short.toFloat()
        // 只放大到有意义的地步，见上面的宽容带说明
        if (scale < MIN_UPSCALE) return w to h
        val nw = Math.round(w * scale).coerceAtLeast(1)
        val nh = Math.round(h * scale).coerceAtLeast(1)
        return nw to nh
    }

    /**
     * 截屏原始字节（2026-11-27 改：App 直接读 /sdcard 文件，**不再走 shell base64**）。
     *
     * ★ 原来用 `Shell.exec("base64 '$p'")` 把整张 PNG（魅族 1368×3192 约 2.6MB）从 shell stdout
     *   读回来 —— 单行 3.5MB 文本，实测直接卡死 4 分钟以上（停在主页不动）。
     *   `Vision.screenshotBase64` 一直是 `File(...).copyTo()` 直接读，那条路从没卡过。
     *   现在和它对齐：截到 /sdcard/Download，App 自己读。
     *
     * ★★ 2026-11-28 加**新鲜度校验**（审查「阻断-2」）★★
     *
     * ── 原来的三个洞 ──
     *   ① 固定文件名 `_sm_portrait.png`：上一次的图会留在原地；
     *   ② `Shell.run` 是 fire-and-forget（12 秒等不到就放弃，不检查退出码、
     *      不检查是否真的写成功）；
     *   ③ 唯一校验是 `length() < 10_000` —— 只挡空文件，**挡不住「上一次的完整 PNG」**。
     *
     * ── 后果（三条都真实会发生）──
     *   · **错删**：先按当次 dump 算出新坐标，再拿一张**旧帧**去裁 → 裁到别人的脸 →
     *     分数属于别人 → 给这张卡判低分 → 取消这个人的喜欢（不可逆）；
     *   · **漏删/误判到底**：`screenFingerprint()` 连续两次读到同一张旧图 → 哈希相同
     *     → 判「已到底」→ 整屏跳过；
     *   · **核验失真**：`unlike()` 前后都用旧图 → 「还在/已消失」判反。
     *
     * ── 现在的做法（对齐 PC 侧 delete4.py: shot()）──
     *   · **每次唯一文件名**（纳秒时间戳），从根上不可能读到上一轮的图；
     *   · 截图前记 `t0`；
     *   · 截完校验「文件存在 + 长度 ≥ 10,000 + `lastModified() >= t0 - 1000ms`」；
     *   · 不满足就**删掉文件重试**，最多 [SHOT_TRIES] 次；仍失败返回 **null**；
     *   · 有唯一文件名兜底，所以拿到的一定是这一次拍的（陈旧文件根本不存在）。
     *
     * @return PNG 字节；任何一次校验不过重试完还是失败 → null（**调用方必须把 null
     *         当成「这一屏作废」**，绝不能当成「到底了」，也不能拿旧图去裁剪/核验）
     */
    internal fun screenshotBytes(): ByteArray? {
        // ★ ① 优先走 u2 的同步截图接口：拿得到就说明这一次真的拍完了，
        //   不落盘 = 结构上不可能读到上一轮的旧图（这是最干净的做法）。
        //   拿不到（u2 版本不支持 / server 半死）再走下面的文件链路 —— 那条
        //   有唯一文件名 + mtime 新鲜度校验，同样不会拿到旧图。
        val viaU2 = try {
            com.love.soulmate.core.U2.screenshotPng()
        } catch (_: Throwable) {
            null
        }
        if (viaU2 != null && viaU2.size >= SHOT_MIN_BYTES) return viaU2

        // ★ ② 文件链路：每次唯一文件名 + 新鲜度校验
        var lastWhy = ""
        repeat(SHOT_TRIES) { attempt ->
            val p = "/sdcard/Download/_sm_shot_${System.nanoTime()}_$attempt.png"
            val t0 = System.currentTimeMillis()
            try {
                // 保险：万一文件名撞了（理论不可能），先把同名残留删掉
                Shell.run("rm -f '$p' 2>/dev/null")
                Shell.run("screencap -p '$p' 2>/dev/null")
                val f = java.io.File(p)
                val ok = f.exists() && f.length() >= SHOT_MIN_BYTES &&
                    f.lastModified() >= t0 - SHOT_MTIME_SLACK_MS
                if (ok) {
                    val bytes = f.readBytes()
                    // 读完就删：这些 2.6MB 的 PNG 攒在 /sdcard 里会占满下载目录
                    try {
                        if (f.exists()) f.delete()
                    } catch (_: Throwable) {
                    }
                    if (bytes.size >= SHOT_MIN_BYTES) return bytes
                    lastWhy = "读到 ${bytes.size}B（太短）"
                } else {
                    lastWhy = if (!f.exists()) "文件没生成"
                    else "长度 ${f.length()}B / mtime 太旧"
                    try {
                        if (f.exists()) f.delete()
                    } catch (_: Throwable) {
                    }
                }
            } catch (t: Throwable) {
                lastWhy = "${t.javaClass.simpleName}: ${(t.message ?: "").take(40)}"
            }
            android.util.Log.w(
                "SoulMate",
                "Portrait.screenshotBytes: 第 ${attempt + 1}/$SHOT_TRIES 次失败（$lastWhy）"
            )
            if (attempt < SHOT_TRIES - 1) Thread.sleep(700)
        }
        return null
    }

    /**
     * 截屏 → Bitmap（2026-11-28 新增，给「清理喜欢列表」用）。
     *
     * ── 为什么加这个 ──
     *   [com.love.soulmate.ivy.IvyLikes] 要对**很多张卡片**分别裁剪打分，
     *   每张卡都调一次 cropBase64 就要截一次屏（魅族一次约 1.5 秒），
     *   一屏 6 张卡光截屏就 9 秒，而且**每张卡截到的还不是同一帧**
     *   （列表在自动刷新，角标在变）。所以那边要拿到「一张整屏 Bitmap」自己反复裁。
     *
     * ── 为什么不改任何现有行为 ──
     *   只是把 [screenshotBytes] 解码包一层，编码/路径/screencap 命令一个字没动；
     *   evaluateRegion / evaluateRegionIvy 完全不经过这里，输出和以前逐字节一致。
     *
     * ★ 2026-11-28：新鲜度校验加在 [screenshotBytes] 里（唯一文件名 + mtime + 重试），
     *   所以走这条路的调用方**拿到的必然是新帧**。null 的含义也变了 ——
     *   不再是「可能拿到旧图」，而是「**这一次真的没截到**」，
     *   调用方必须把这一屏当作作废（不能当成「到底」、不能拿旧图核验）。
     *
     * @return null = 截屏失败或字节解码不出来
     */
    internal fun screenshotBitmap(): Bitmap? {
        val bytes = screenshotBytes() ?: return null
        return try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 评估一张本地图片文件（用于已经截好的图）。
     */
    fun evaluateImageFile(path: String): Score? {
        if (!java.io.File(path).exists()) return null
        return evaluateRegion(intArrayOf(0, 0, Screen.width(), Screen.height()))
    }

    /** 解析模型返回的 JSON */
    fun parseScore(text: String): Score? {
        // 提取 JSON（模型可能包在 ```json 里）
        val json = Regex("""\{[\s\S]*?\}""").find(text)?.value ?: return null
        return try {
            val o = org.json.JSONObject(json)
            val isP = o.optBoolean("isPortrait", false)
            val slim = o.optInt("slim", 0).coerceIn(0, 10)
            val natural = o.optInt("natural", 0).coerceIn(0, 10)
            val cute = o.optInt("cute", 0).coerceIn(0, 10)
            val reason = o.optString("reason", "")

            if (!isP) {
                Score(false, 0, 0, 0, 0, reason.ifBlank { "不是人像" })
            } else {
                Score(true, slim, natural, cute, computeTotal(slim, natural, cute), reason)
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 算综合分。
     *
     * 权重按用户优先级：
     *   瘦 40%、自然 35%、可爱 25%
     * （用户先说瘦，再说美颜不严重，最后才是可爱）
     */
    fun computeTotal(slim: Int, natural: Int, cute: Int): Int {
        // 先归一化到 0-100
        val s = slim.coerceIn(0, 10) * 10
        val n = natural.coerceIn(0, 10) * 10
        val c = cute.coerceIn(0, 10) * 10
        return (s * 0.40 + n * 0.35 + c * 0.25).toInt()
    }

    /** 是否达标 */
    fun passes(score: Score): Boolean = score.isPortrait && score.total >= PASS_LINE

    /** 截屏并转 base64（2026-11-27 改：App 直接读文件，不再走 shell base64 —— 见 screenshotBytes） */
    private fun screenshotBase64(): String? {
        val bytes = screenshotBytes() ?: return null
        return android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
    }

    /** 给用户看的说明 */
    fun describeScore(s: Score): String {
        if (!s.isPortrait) return "不是人像"
        return "瘦${s.slim}/自然${s.natural}/可爱${s.cute} = ${s.total}分"
    }

}
