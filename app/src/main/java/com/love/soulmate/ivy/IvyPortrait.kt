package com.love.soulmate.ivy

import android.graphics.Bitmap
import com.love.soulmate.llm.Llm
import com.love.soulmate.llm.Portrait

/**
 * 青藤（Q2 / Q3）专属的人像评估与打分（波 1，2026-11-29，从 `llm/Portrait.kt` 搬出）。
 *
 * ── 为什么单独一个 object ──
 *   下面这 10 个成员**只有青藤用**：
 *     `PASS_LINE_IVY` / `evaluateRegionIvy` / `Eval` / `askIvy` / `ivyPrompt` /
 *     `parseScoreIvy` / `parsePortraitJson` / `computeTotalIvy` / `passesIvy` / `describeScoreIvy`。
 *   全仓 grep 过：`soul/` 包对它们的引用数是 0（Soul 用的是另一套
 *   `evaluateRegion` / `parseScore` / `computeTotal` / `passes` / `describeScore`），
 *   所以它们跟着青藤阶段一起搬进 `ivy/`。
 *
 * ── 搬的时候一个字都没改 ──
 *   函数体、prompt 文案、权重、分数线、日志文案全部原样。唯一的改动是：
 *     · 仍在 `llm/Portrait.kt` 的共享成员前面加 `Portrait.` 前缀
 *       （`Score` / `cropFrom` / `encodeJpeg` / `JPEG_QUALITY` /
 *        `MIN_SHORT_SIDE` / `screenshotBitmap`）；
 *     · 原来写全限定名的 `com.love.soulmate.llm.Llm.xxx` 改成 `Llm.xxx` + import。
 *
 * ── 为什么不搬 `Score` ──
 *   `Portrait.Score` 是 Soul 与青藤共用类型（`soul/Square.kt` 直接引用它，
 *   `Portrait.parseScore` 用位置参数构造它），本波不动它，这里只把它当返回类型用。
 *   同理 `cropFrom` / `targetSize` / `MIN_SHORT_SIDE` / `encodeJpeg` / `JPEG_QUALITY` /
 *   `screenshotBitmap` 都是青藤与 Soul 共用的工具，留在 `llm/Portrait.kt`。
 *
 * ── 与 `Portrait` 的分工 ──
 *   `llm/Portrait.kt` = Soul 那条路（同城广场帖子配图）+ 共用工具；
 *   本文件 = 青藤那条路（主页相册大图/头像，多问二次元、娇小、目测年龄）。
 */
object IvyPortrait {

    /** 青藤版通过分数线（默认 60）。独立常量，调青藤的线不会影响 Soul。 */
    private const val PASS_LINE_IVY = 60

    /**
     * 青藤版评估（Q2，2026-11-27）。
     *
     * ── 和 [evaluateRegion] 的区别 ──
     * 只是 prompt 多问两件事（二次元气质、娇小）和一个 ageGuess，
     * 因为青藤用户主页的大图就是相册主图，一个人一张，问的东西更具体。
     * 截图/缩放/解析全部复用同一套代码，Soul 那条路一个字没动。
     *
     * ── 为什么要目测年龄 ──
     * 主页 `age_and_school` 已经给了岁数，但列表阶段读不到；
     * 目测年龄是**兜底**：主页读不到岁数时，用模型猜的顶上。
     * 猜错了由 [passesIvy] 一票否决，宁可漏也不要错。
     *
     * @param bounds 大图所在区域 [x1, y1, x2, y2]
     * @param expectAge 期望年龄区间（含两端）；null = 不判年龄。
     *   ★ 本函数**只负责打分**，不做年龄判定 —— 年龄区间在 [passesIvy] 里用
     *   （它拿 score.ageGuess 和区间比）。参数保留是为了签名稳定、调用方
     *   一次把上下文传全，以后想在 prompt 里加「猜不准就往这个区间靠」时直接用。
     * @return 评分；截图或识别失败返回 null
     */
    @Suppress("UNUSED_PARAMETER")
    fun evaluateRegionIvy(bounds: IntArray, expectAge: IntRange? = null): Portrait.Score? {
        if (bounds.size < 4) return null
        val x1 = bounds[0]
        val y1 = bounds[1]
        val x2 = bounds[2]
        val y2 = bounds[3]
        if (x2 - x1 < 80 || y2 - y1 < 80) return null   // 太小，不是人像图

        // ① 截屏并**按 bounds 裁剪**（2026-11-27 魅族实测后改）
        //   ★ 为什么青藤要裁、Soul 不裁：Soul 的 evaluateRegion 截的是帖子配图区（图占满屏），
        //     整屏送过去也一样；青藤主页大部分是文字，整屏送过去视觉模型判成「不是人像」
        //     （实测：只有头像的人 → isPortrait=false → 直接跳过）。
        //     所以这里真的把头像/相册大图那一块裁出来送。
        //
        // ★ P2（2026-11-28）：这里**只截一次**，之后裁剪块、P3 的整屏重试都用这同一帧。
        //   以前 cropBase64 内部自己截屏，重试就得再截一次 —— 两票可能评两个画面。
        val full = Portrait.screenshotBitmap() ?: return null

        // ② 问模型（裁剪块）
        val first = askIvy(full, x1, y1, x2, y2, "crop", fullScreen = false) ?: return null

        // ③ P3（2026-11-28）：模型说「不是人像」时，如果**这一块本来就是个 136px 的小头像**，
        //    不要立刻当结论 —— 小图看不清五官是常态，「看不清」被当成「不是人像」
        //    等于凭一张看不清的图否掉一个真人。用**整张截图**再问一次，让它看看上下文
        //    （主页上有人脸、有相册、有年龄），两票都说 false 才拒。
        //
        //   ★ 为什么用「放大前」的短边判断：136×136 放大到 320×320 之后短边看着够了，
        //     但里面还是 136px 的像素，模型该看不清还是看不清。见 [Crop.srcShortSide]。
        //   ★ 为什么不改签名：整屏就在上面这张 [full] 里，不需要调用方传进来。
        if (!first.score.isPortrait && first.srcShortSide < Portrait.MIN_SHORT_SIDE) {
            android.util.Log.i(
                "SoulMate",
                "Portrait.evaluateRegionIvy: 小图(${first.cropW}x${first.cropH}，" +
                    "原 ${first.srcShortSide}px)判「不是人像」，用整屏重试一次"
            )
            val retry = askIvy(full, 0, 0, full.width, full.height, "fullscreen", fullScreen = true)
            if (retry != null && retry.score.isPortrait) {
                // ★ 只报「翻案了」和分数，**不打 reason 原文** —— 那是模型对这个人长相的描述，
                //   日志里不需要，也避免日志被人翻到当成资料。分数已经是全部决策依据。
                android.util.Log.i(
                    "SoulMate",
                    "Portrait.evaluateRegionIvy: 整屏重试翻案（${retry.score.total} 分），采信这一票"
                )
                return retry.score
            }
            // ★ 重试这一票**没拿到答案**（调用失败 / 回了空 / JSON 解析不了）：
            //   不能拿第一票的 false 当结论 —— 「一次说不是 + 一次没说」和
            //   「两次都说不是」不是一回事。返回 null 让上游报
            //   「没有人像分（没图或识别失败）」，描述的是事实而不是诬告她「不是人像」。
            //   （判定结果不变：checkProfile 对 null 也是不通过，变的只是日志措辞。）
            if (retry == null) {
                android.util.Log.w(
                    "SoulMate",
                    "Portrait.evaluateRegionIvy: 整屏重试没拿到结论，按「没有人像分」处理（不当成「不是人像」）"
                )
                return null
            }
            // 两票都明确说 false → 拒（这就是任务书要的「两次都 false 才拒」）
            android.util.Log.i(
                "SoulMate",
                "Portrait.evaluateRegionIvy: 整屏重试也判「不是人像」，两票一致，拒"
            )
        }
        return first.score
    }

    /** 一次「截图区 → base64 → 问模型 → 解析」的结果，顺带把日志要用的尺寸带出来 */
    private class Eval(
        val score: Portrait.Score,
        val cropW: Int,
        val cropH: Int,
        val srcShortSide: Int,
    )

    /**
     * 从**同一帧**整屏图里裁出指定区域问一次模型。
     *
     * @param full    已解好的整屏 Bitmap（整帧，P3 的重试也从它裁）
     * @param x1 要裁的区域左上角 x（屏幕坐标）；传 0,0,w,h 就是整屏（P3 的重试）
     * @param tag     日志里的用途标记（"crop" / "fullscreen"），只进日志，不进 prompt
     * @param fullScreen 这次问的是整屏吗 —— 只给 prompt 加一段「人像在哪」的说明
     * @return 解析成功的评分 + 尺寸；截图/调用/解析任何一步失败 → null
     */
    private fun askIvy(
        full: Bitmap, x1: Int, y1: Int, x2: Int, y2: Int, tag: String, fullScreen: Boolean,
    ): Eval? {
        val crop = Portrait.cropFrom(full, x1, y1, x2, y2) ?: return null
        val shot = try {
            Portrait.encodeJpeg(crop.bmp)
        } finally {
            if (!crop.bmp.isRecycled) crop.bmp.recycle()
        }

        // ★ P2 日志：只报**裁剪区坐标**和**产出图尺寸**，不报图像内容、不报模型说的理由。
        //   「4/4 全拒」那次排查全靠这几行 —— 当时日志里只有「多少字符」，看不出
        //   裁的到底是头像还是旁边的文字区。
        android.util.Log.i(
            "SoulMate",
            "Portrait.evaluateRegionIvy[$tag]: 裁剪区 " +
                "[${crop.x1},${crop.y1}][${crop.x2},${crop.y2}] → 产出 ${crop.w}x${crop.h}" +
                "（原 ${crop.srcW}x${crop.srcH}，JPEG q${Portrait.JPEG_QUALITY}）"
        )

        val raw = try {
            if (!Llm.visionConfig.enabled) return null
            val r = Llm.askVision(ivyPrompt(fullScreen), shot, 256)
            android.util.Log.i(
                "SoulMate",
                "Portrait.evaluateRegionIvy[$tag]: ${r.text.length} chars ok=${r.ok} " +
                    "err=${r.error.take(60)}"
            )
            if (r.ok) r.text else ""
        } catch (_: Throwable) {
            return null
        }
        if (raw.isBlank()) return null

        // ★ P3：parsePortraitJson 在 isPortrait **字段缺失**时返回 null
        //   （模型没说清 → 不猜），这里原样把 null 往上传，由 IvyFilter 报
        //   「没有人像分（没图或识别失败）」，比报「不是人像」准确。
        val score = parsePortraitJson(raw) ?: return null
        return Eval(score, crop.w, crop.h, crop.srcShortSide)
    }

    /**
     * 青藤版打分 prompt。
     *
     * ★ 抽出来是为了让「裁剪块」和「整屏重试」问**同一套问题**（分数口径必须一致，
     *   否则两票没法比）。
     * ★ [fullScreen] = true 只**加一段说明**（告诉模型这是一整页主页截图、人脸在左上角
     *   那块方形头像里，别把页面上的文字当成「文字截图」），评分标准一个字不改。
     */
    private fun ivyPrompt(fullScreen: Boolean = false): String = buildString {
        appendLine("这是一张交友软件里的照片。请评估里面的人像。")
        if (fullScreen) {
            appendLine()
            appendLine("注意：这是**一整个用户主页的截图**，页面上有大量文字（年龄、学校、")
            appendLine("自我介织、标签）。要找的人像在**左上角那块方形头像**里，")
            appendLine("或者在页面中部的**相册大图**里。请不要因为「页面上有文字」就判成")
            appendLine("「文字截图」——要判断的是**头像/相册里有没有人**。")
        }
        appendLine("严格按以下标准打分（1-10 分），每项独立判断：")
        appendLine("1. slim（身材瘦）：10=明显偏瘦/骨架细，5=匀称，1=偏胖")
        appendLine("2. natural（美颜轻）：10=几乎无美颜/素颜感，5=轻微滤镜，1=重度磨皮/脸型失真")
        appendLine("3. cute（长相甜美可爱）：10=非常甜美可爱，5=一般，1=不符合")
        appendLine("4. anime（二次元/cos 气质）：10=明显的 cos 服装/动漫周边/漫展场景，5=有一点相关元素（比如 T 恤印花、痛包），1=完全没有")
        appendLine("5. petite（看起来娇小）：10=看起来明显娇小/个子不高，5=中等，1=看起来高挑")
        appendLine("6. ageGuess（目测年龄，整数岁）：填一个数字")
        appendLine()
        appendLine("如果图里没有人脸或人物（纯风景/食物/宠物/文字截图/多人合影看不清主人物），isPortrait 填 false，其余填 0。")
        appendLine()
        appendLine("只输出 JSON，不要解释：")
        appendLine(
            "{\"isPortrait\":true,\"slim\":8,\"natural\":5,\"cute\":7," +
                "\"anime\":3,\"petite\":6,\"ageGuess\":25,\"reason\":\"一句话\"}"
        )
    }

    /**
     * 解析青藤版模型的 JSON（比 [parseScore] 多读 anime / petite / ageGuess）。
     *
     * ── 为什么不直接改 [parseScore] ──
     * 那个函数被 Soul 的 runProactive 在用。虽然青藤 prompt 和 Soul prompt
     * 不重叠、共用一个函数也不会互相污染，但「一个字节都不动」更好验证，
     * 所以这里独立成分支，Soul 那条路的解析逻辑完全没被触碰。
     *
     * ★ 2026-11-28（P3）：真正的解析逻辑搬到了 [parsePortraitJson]，
     *   这里是**保持签名不变**的转发。两个名字都在，是因为
     *   `parseScoreIvy` 是公开 API（日志/调试脚本按这个名字找），而
     *   `parsePortraitJson` 是抽出来给纯 JVM 单测盯着的那个。
     */
    fun parseScoreIvy(text: String): Portrait.Score? = parsePortraitJson(text)

    /**
     * 解析模型的 JSON —— **唯一**的解析实现（P3，2026-11-28）。
     *
     * ★ 纯函数（只吃字符串，不碰 Android），JVM 直接测 —— 见 `PortraitParseTest`。
     *
     * ── ★★ 这里修的是一个「静默误杀」★★ ──
     *   旧实现是 `o.optBoolean("isPortrait", false)`：字段**缺失**时默认值 false，
     *   于是「模型没答」「JSON 被截断成半截」「字段名拼错」全都变成
     *   `Score(isPortrait = false)` → 上游 [com.love.soulmate.ivy.IvyFilter.checkProfile]
     *   看到 isPortrait=false 就一票淘汰，日志上写着「不是人像」。
     *   可实际上模型**什么都没说**。这两件事完全不同：
     *
     *     · 模型明确说 isPortrait=false → 真的人像判定，拒，日志「不是人像」✅
     *     · 模型没说（缺字段/截断/垃圾）→ **不知道**，返回 null ❌ 不能当成 false
     *
     *   返回 null 之后，上游报的是「没有人像分（没图或识别失败）」——
     *   描述的是事实（我们没拿到分），而不是诬告这个姑娘「不是人像」。
     *
     * ── 三种返回 ──
     *   · `Score(isPortrait=true, …)`  —— 有分
     *   · `Score(isPortrait=false, …)` —— 模型**明确**说没人像
     *   · `null`                       —— 无法判断（JSON 缺失/截断/垃圾/没 isPortrait 字段）
     */
    internal fun parsePortraitJson(s: String): Portrait.Score? {
        if (s.isBlank()) return null
        val json = Regex("""\{[\s\S]*?\}""").find(s)?.value ?: return null
        return try {
            val o = org.json.JSONObject(json)
            // ★ 关键一行：**字段缺失 → 不知道 → null**，不再默认 false。
            //   `isNull` 也归到「没答案」：模型偶尔会吐 `"isPortrait": null`。
            if (!o.has("isPortrait") || o.isNull("isPortrait")) return null
            // 字段在、但值是字符串 "true"/"false"（有些模型会这样）—— 也认。
            val isP = when (val v = o.get("isPortrait")) {
                is Boolean -> v
                is String -> v.trim().equals("true", ignoreCase = true)
                else -> o.optBoolean("isPortrait", false)
            }
            val slim = o.optInt("slim", 0).coerceIn(0, 10)
            val natural = o.optInt("natural", 0).coerceIn(0, 10)
            val cute = o.optInt("cute", 0).coerceIn(0, 10)
            val anime = o.optInt("anime", 0).coerceIn(0, 10)
            val petite = o.optInt("petite", 0).coerceIn(0, 10)
            // 模型可能给个离谱数字（比如 200），夹到合理区间；0 表示「没猜」
            val ageGuess = o.optInt("ageGuess", 0).let {
                if (it in 1..99) it else 0
            }
            val reason = o.optString("reason", "")

            if (!isP) {
                // 明确说 false：保持原样（拒），reason 空时补一句给人看的话。
                // ★ 这一支**不动**：模型真的判了「不是人像」，该拒就拒。
                Portrait.Score(
                    isPortrait = false,
                    reason = reason.ifBlank { "不是人像" },
                    ageGuess = ageGuess,
                )
            } else {
                Portrait.Score(
                    isPortrait = true,
                    slim = slim,
                    natural = natural,
                    cute = cute,
                    total = computeTotalIvy(slim, natural, cute, anime, petite),
                    // reason 缺失 → 空串（不是「不是人像」那种默认值，那会误导日志）
                    reason = reason,
                    anime = anime,
                    petite = petite,
                    ageGuess = ageGuess,
                )
            }
        } catch (_: Throwable) {
            // JSON 截断/垃圾 → 解析抛异常 → 不知道 → null
            null
        }
    }

    /**
     * 青藤版综合分（Q2，2026-11-27）。
     *
     * 权重按用户原话的先后顺序：
     *   瘦 30%、自然 15%、可爱 30%、二次元 15%、娇小 10%
     * （「比较瘦, 长相甜美, 可爱类型, 最好喜欢二次元, cos, 身高170以下」；
     *   美颜只是「别太假」，给 15%；身高青藤 UI 读不到，只当软分给 10%）
     *
     * ★ 和 [computeTotal] 是两条独立的路：那边权重（40/35/25）一个字没动，
     *   Soul 的 runProactive 拿到的分数和以前完全一致。
     */
    fun computeTotalIvy(slim: Int, natural: Int, cute: Int, anime: Int, petite: Int): Int {
        // 先归一化到 0-100
        val s = slim.coerceIn(0, 10) * 10
        val n = natural.coerceIn(0, 10) * 10
        val c = cute.coerceIn(0, 10) * 10
        val a = anime.coerceIn(0, 10) * 10
        val p = petite.coerceIn(0, 10) * 10
        return (s * 0.30 + n * 0.15 + c * 0.30 + a * 0.15 + p * 0.10).toInt()
    }

    /**
     * 青藤版是否达标（Q2，2026-11-27）。
     *
     * ── 三条硬规则 ──
     *   1. 不是人像 → 直接否（没照片 / 纯风景 / 多人合影看不清主人物）
     *   2. 年龄不符 → 一票否决。用户明确给了 24-26，这是最硬的偏好；
     *      只有 ageGuess > 0（模型真给了数）才判，没给数就不当理由拒人。
     *   3. 综合分够 [PASS_LINE_IVY]
     *
     * @param expectAge 期望年龄区间（含两端）；null = 不判年龄
     * @param minTotal 及格线（0-100）。默认 [PASS_LINE_IVY]；
     *                 实际调用方传 `Features.typePortraitPass`，这样才能让用户改线。
     */
    fun passesIvy(score: Portrait.Score, expectAge: IntRange?, minTotal: Int = PASS_LINE_IVY): Boolean {
        if (!score.isPortrait) return false
        if (expectAge != null && score.ageGuess > 0 && score.ageGuess !in expectAge) return false
        return score.total >= minTotal
    }

    /** 给用户看的说明（青藤版，多两个维度和目测年龄） */
    fun describeScoreIvy(s: Portrait.Score): String {
        if (!s.isPortrait) return "不是人像"
        return "瘦${s.slim}/自然${s.natural}/可爱${s.cute}/二次元${s.anime}/娇小${s.petite}" +
            "/目测${s.ageGuess}岁 = ${s.total}分"
    }
}
