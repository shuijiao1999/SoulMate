package com.love.soulmate.ivy

import android.graphics.Bitmap
import android.util.Base64
import com.love.soulmate.llm.Llm
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * 单张卡片的「看脸」结论。
 *
 * ── 为什么 visible / face 都是可空 ──
 *   模型有 2% 的概率回一段脾气不明的话（"看不到人" / "这是二次元图片"），
 *   这时候「看得见看不见」本身就没有确定答案，硬塞一个 false 会让我们
 *   把一张本来正常的卡片取消喜欢 —— 不可逆动作，宁可不判。
 *
 * @param visible  综合各次调用：全说看得见 = true，全说看不见 = false，不一致 = null
 * @param face     综合各次调用取的**最小值**（悲观口径：只要有一次觉得难看就按难看算；
 *                 看不清 / 没有有效数字 → null）
 * @param reason   模型给的第一个非空理由（不超过 18 字，直接可以进日志）
 * @param shouldUnlike 是否该取消喜欢（看不清脸 / 一致低于及格线）
 * @param calls    真正解析成功、参与汇总的调用次数（不是发起次数）
 */
data class FaceVerdict(
    val visible: Boolean?,
    val face: Int?,
    val reason: String,
    val shouldUnlike: Boolean,
    val calls: Int,
)

/**
 * 「青藤清理喜欢列表」用的看脸工具：感知哈希 + 裁剪 + 视觉打分。
 *
 * ── 为什么单独一个文件（不复用 Portrait）──
 *   Portrait 那两个函数是为「主页大图」设计的：整块裁给模型、按瘦/自然/可爱打分、
 *   60 分及格。清理喜欢列表要的是完全不同的两件事：
 *     ① **认人**：列表会重排、卡片上的「N小时前在线」角标会变，同一个人的名字/坐标
 *        都不可靠，只有图片本身稳定 → 需要感知哈希（aHash + hamming）。
 *     ② **判脸**：只要「长相还行不行」这一件事，而且是在「用户已经喜欢过」的
 *        高颜值池子里做**相对**打分，绝对分没用。
 *   两套口径混在一起会让 Portrait 的分数线失去意义（那边 Soul/青藤两条链路都在用），
 *   所以这里独立成模块，Portrait 一行逻辑都没动。
 *
 * ── 截图 / 编码方式 ──
 *   截图：`Portrait.screenshotBitmap()`（[Portrait.screenshotBytes] 已有唯一文件名 +
 *   mtime 新鲜度校验 + 3 次重试，2026-11-28 修完「阻断-2」之后，拿到的必然是新帧）。
 *   送模型：**整张卡片图**（不裁 [faceZone]）+ JPEG 质量 90 + 长边 760 + base64 NO_WRAP。
 *   ★ 2026-11-28 之前是 PNG 720，而 `Llm.askVision` 的 data URL mime 写死成 `image/jpeg`
 *     —— 编码和 mime 一直对不上。现在改成真 JPEG，两边终于一致。
 *   ★ 之所以**不再用** [faceZone] 裁图：那个框把下半张脸切掉了，
 *     是调参实验里「第一轮误删 38.8%」的主因（64 张正常卡被判「看不清脸」）。
 *     [faceZone] 仍然用于算感知哈希（认人），见它的注释。
 *
 * ── 两个入口 ──
 *   本文件的实现在 [FaceScore]（和 Ui/Screen/Portrait/IvyBot 一致的 object 风格）；
 *   文件末尾另有**同名顶层函数**，签名与任务规格逐字一致，二者完全等价、随便用哪个。
 */
object FaceScore {

    /**
     * 给视觉模型的评脸提示词。
     *
     * ★★ 2026-11-28 换成金标准同款的 `PROMPT_V3` **原文**（调参实验结论）★★
     *
     * ── 为什么换（`takeover-tmp/face-tune-report.md`）──
     *   同一套「不裁剪」条件下对比：
     *     · 变体 B = 本提示词（V3 原文）→ 普通该留误删 **17/165 = 10.30%**
     *     · 变体 A = 上一版提示词            → 普通该留误删 **38/165 = 23.03%**
     *   V3 里「8 = 这条列表里拔尖的…4 = 明显普通」这套**名单内相对锚点**
     *   比上一版的措辞更稳，也把「列表里都是已经喜欢过的人」这个前提说清楚了。
     *
     * ── 为什么这里逐字照抄、不做任何润色 ──
     *   输出字段名必须和 [parseVerdict] 的解析**逐个对上**。历史事故：
     *   模型输出的是 `clear`、解析代码读的是 `face_visible`（或反过来）→
     *   解析永远失败 → 41 个人全判「看不清」→ 全删。
     *   这个提示词要求的就是 `face_visible` / `face` / `reason` 三个字段，
     *   和 [toRaw] 读的完全一致。**改提示词之前先看解析代码。**
     *
     * ── 为什么不再要求「强制分散评分」──
     *   上一版有一句「你这次评审的样本里必须出现各个分数段」—— 那句话让模型
     *   在单张图上瞎分配档位，实验证明有害。V3 没有这句，靠锚点表控制分布。
     *
     * 原文出处：`takeover-tmp/calib3.py` 的 `PROMPT_V3`（三引号内的内容逐字一致）。
     */
    const val FACE_PROMPT: String =
        """这是交友 App「我喜欢的」列表里的一张卡片。**这个列表里的人都是用户已经喜欢过的**，所以整体颜值偏高，你要在这个偏高的基准上做相对评价。

先在心里想一下：这条列表里最普通的那批人长什么样（五官平淡、脸型不流畅、皮肤状态差）。以那批人为 4 分基准。

再说一遍锚点（相对本标准，别拿明星比）：
- 8  = 这条列表里拔尖的，一眼惊艳
- 7  = 明显好看，五官有亮点（眼睛漂亮/鼻梁挺/脸型流畅/皮肤好）
- 6  = 清秀耐看，正常水平，不扣分
- 5  = 略低于平均，五官平淡或脸型偏圆
- 4  = 明显普通，缺乏吸引力
- 3  = 不好看：显老、五官粗、皮肤差

只有当你觉得"这个人我完全不会想认识"时才给 4 分以下。

必答：
- face_visible: 能否看清面部五官（侧脸/背影/遮挡/只剩半张脸 = false）
- face: 1-10（face_visible=false 时给 null）
- reason: 15字内，指出具体加分点或扣分点

只输出 JSON：{"face_visible": true, "face": 7, "reason": "..."}"""

    /**
     * 送模型的图片配方（2026-11-28，调参实验结论）：
     *   整卡不裁 + JPEG **质量 90** + 长边 **760** + `max_tokens` **256** + 同模型两票。
     *   实测这套在 243 张上解析成功率 100%，比 PNG/720 更省流量也更稳。
     */
    const val JPEG_QUALITY = 90
    const val DEFAULT_MAX_SIDE = 760

    /** 视觉调用的 max_tokens。只回三个字段的 JSON，256 足够（给多了模型会开始"解释"）。 */
    const val MAX_TOKENS = 256

    /**
     * 默认及格线 = **4**（保守档）。
     *
     * ★ 2026-11-28 从 5 降到 4，理由见 `engine/Features.kt` 里 `ivyCleanFacePass` 的注释：
     *   现有模型在这批卡片上单票最低就是 5 分，4 档下「分数」这一条实际不触发，
     *   只有「看不清脸」会触发删除；而按 5 删实测会错删约 10%（5 分档该删该留分不开）。
     *   宁可漏删，不能错删。
     */
    const val DEFAULT_PASS_LINE = 4

    /**
     * 单卡的时间预算上限（毫秒）：**两票合计不超过 120 秒**（规格 A3）。
     *
     * ★ 为什么要封顶：`Llm` 视觉调用默认 readTimeout 180s，两票之间没有中断点，
     *   单卡最坏 6 分钟；一屏 6 张卡就是 36 分钟，整轮 20 分钟的上限形同虚设
     *   （用户看到的是「点完立即检查，界面完全不动」）。
     *   现在每票单独 `callTimeout`，两票合计不会超过这个预算。
     */
    const val CARD_BUDGET_MS = 120_000L

    /**
     * 每一票的调用超时（秒）。两票合计 ≈ CARD_BUDGET_MS，留几秒给解析和线程调度。
     * 55×2 = 110s < 120s，够。
     */
    const val PER_VOTE_TIMEOUT_SEC = 55

    /**
     * 感知哈希（均值哈希 / aHash）。
     *
     * 步骤：转灰度 → 缩到 size×size → 逐像素和均值比大小 → 拼成 0/1 字符串。
     * 输出长度固定 size*size 位，所以 [hamming] 可以直接逐位比。
     *
     * ── 为什么要感知哈希而不是「按名字/坐标记账」──
     *   青藤喜欢列表的卡片**没有稳定的人标识**：取消一个人之后整个列表会重排，
     *   卡片顶部的「1小时前在线」角标也会自己变。只有照片本身是稳定的，
     *   把照片缩成 16×16 的灰度指纹，换个位置、换个角标文字都不影响它。
     *
     * @param bmp  任意图（整屏 or 裁好的卡片）
     * @param size 边长，默认 16 → 256 位
     * @return 长度为 size*size 的 0/1 字符串；bitmap 已回收等异常情况返回空串
     */
    fun aHash(bmp: Bitmap, size: Int = 16): String {
        if (bmp.isRecycled || bmp.width < 2 || bmp.height < 2) return ""
        val s = if (size < 2) 16 else size
        val small = try {
            Bitmap.createScaledBitmap(bmp, s, s, true)
        } catch (t: Throwable) {
            return ""
        }
        try {
            val gray = IntArray(s * s)
            var sum = 0L
            for (y in 0 until s) {
                for (x in 0 until s) {
                    val c = small.getPixel(x, y)
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    // 人眼亮度权重（绿最重、蓝最轻），比简单平均更能体现五官轮廓
                    val v = (r * 299 + g * 587 + b * 114) / 1000
                    gray[y * s + x] = v
                    sum += v
                }
            }
            val mean = sum.toDouble() / (s * s).toDouble()
            val sb = StringBuilder(s * s)
            for (v in gray) sb.append(if (v > mean) '1' else '0')
            return sb.toString()
        } catch (t: Throwable) {
            return ""
        } finally {
            // 缩放出来的是新对象，用完立刻还 —— 一次清理要算几十个哈希，
            // 不回收的话 16×16 的小图堆起来也能把老机器的堆撑爆。
            if (small !== bmp && !small.isRecycled) small.recycle()
        }
    }

    /**
     * 两个哈希的汉明距离（不同位的个数）。
     *
     * 长度不一致时，多出来的位直接算进距离 —— 不要抛异常：
     * 调用方可能是拿 16×16 和别处生成的哈希比，报错会让整轮跑挂，
     * 而「距离偏大 = 不是同一个人」本身就是安全的结论。
     */
    fun hamming(a: String, b: String): Int {
        if (a.isEmpty() && b.isEmpty()) return 0
        val n = minOf(a.length, b.length)
        var d = Math.abs(a.length - b.length)
        for (i in 0 until n) {
            if (a[i] != b[i]) d++
        }
        return d
    }

    /**
     * 卡片里「脸大概在哪」的那个矩形：宽 13%–87%、高 10%–58%。
     *
     * ★★ 2026-11-28：**打分链路已经不用它了**（见 [cropToBase64] 与
     *   [com.love.soulmate.engine.LikeCleanEngine] 的注释）。
     *   调参实验里「第一轮误删 38.8%」的主因就是这个框把下半张脸切掉了 ——
     *   64 张正常卡因此被模型判成「看不清脸」→ 全部取消喜欢。
     *   现在送**整张卡片图**给模型。
     *
     * ── 那为什么还留着这个函数 ──
     *   它仍然被用在**认人**（不是判脸）上：
     *   [com.love.soulmate.ivy.IvyLikes.cardHash] 和
     *   [com.love.soulmate.engine.LikeCleanEngine.cardHash] 拿它算感知哈希 ——
     *   只取照片中上部可以让「N小时前在线」角标不进哈希，那个用途是**对的**，
     *   而且和送给模型的图没有关系（一个是算哈希，一个是给模型打分）。
     *   删掉它会让这两个调用点跟着改，反而增加回归风险，所以保留。
     *
     * @return intArrayOf(x1, y1, x2, y2)；矩形退化的极端情况返回宽度为 0 的空框，
     *         调用方会因此跳过这张卡（哈希为空串），不会把乱七八糟的东西发给模型。
     */
    fun faceZone(x1: Int, y1: Int, x2: Int, y2: Int): IntArray {
        val w = x2 - x1
        val h = y2 - y1
        if (w < 40 || h < 40) return intArrayOf(x1, y1, x1, y1)
        val lx = x1 + (w * 0.13).toInt()
        val rx = x1 + (w * 0.87).toInt()
        val ty = y1 + (h * 0.10).toInt()
        val by = y1 + (h * 0.58).toInt()
        return intArrayOf(lx, ty, rx, by)
    }

    /**
     * 裁出 [rect] 并转成 base64（**JPEG，质量 90**）。
     *
     * ★★ 2026-11-28 从 PNG 改成 JPEG q90，长边默认 760（调参实验的配方）★★
     *
     * ── 为什么是这套参数 ──
     *   变体 B（`face-tune-report.md` 里最好的那个工作点）用的就是
     *   「整卡不裁 + JPEG q90 + 长边 760 + `max_tokens` 256」，
     *   实测解析成功率 **100%**（243 张 0 票解析失败）；
     *   而 PNG 720 的变体 A 有 1 票解析失败。JPEG 也更省流量。
     *   `Llm.askVision` 里 data URL 的 mime 本来就写死成 `image/jpeg`，
     *   以前传 PNG 字节其实是**标错了 mime**；现在编码和 mime 终于对上了。
     *
     * ── 调用方怎么送整卡 ──
     *   传 `card.rect()`（=[x1,y1,x2,y2]）即可。**不要**再套 [faceZone]
     *   —— 那个框会切掉下半张脸，是第一轮误删 38.8% 的主因。
     *
     * @param rect    屏幕绝对坐标 [x1, y1, x2, y2]，会自动夹到图内
     * @param maxSide 长边上限，默认 760
     * @return base64 字符串；裁不出来（矩形退化 / 越界）返回空串
     */
    fun cropToBase64(bmp: Bitmap, rect: IntArray, maxSide: Int = DEFAULT_MAX_SIDE): String {
        val cropped = cropBitmap(bmp, rect) ?: return ""
        // cropBitmap 一定返回**新对象**（不是 bmp 本身），所以缩完可以放心回收中间那张
        var scaled: Bitmap? = null
        val out0 = try {
            val long = maxOf(cropped.width, cropped.height)
            if (maxSide > 0 && long > maxSide) {
                val r = maxSide.toFloat() / long.toFloat()
                val w = (cropped.width * r).toInt().coerceAtLeast(1)
                val h = (cropped.height * r).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(cropped, w, h, true).also { scaled = it }
            } else {
                cropped
            }
        } catch (t: Throwable) {
            cropped
        }
        return try {
            val out = ByteArrayOutputStream()
            out0.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (t: Throwable) {
            ""
        } finally {
            scaled?.let { if (!it.isRecycled) it.recycle() }
            if (!cropped.isRecycled) cropped.recycle()
        }
    }

    /**
     * 按矩形裁一块（夹到图内）；退化矩形返回 null。
     *
     * ★ 一定返回**新对象**：Android 的 `createBitmap(src, 0, 0, src.width, src.height)`
     *   在矩形正好等于全图时会**直接把 src 返回**（"no new bitmap is created"）。
     *   调用方随后 recycle 这块「裁出来的图」，就会把传进来的整屏 Bitmap 一起回收
     *   （下一次裁图直接抛 "trying to use a recycled bitmap"）。所以发现返回的是
     *   同一个对象时，强制 copy 一份可用的。
     */
    private fun cropBitmap(bmp: Bitmap, rect: IntArray): Bitmap? {
        if (rect.size < 4 || bmp.isRecycled) return null
        val x1 = rect[0].coerceIn(0, bmp.width - 1)
        val y1 = rect[1].coerceIn(0, bmp.height - 1)
        val x2 = rect[2].coerceIn(x1 + 1, bmp.width)
        val y2 = rect[3].coerceIn(y1 + 1, bmp.height)
        if (x2 - x1 < 8 || y2 - y1 < 8) return null
        return try {
            val piece = Bitmap.createBitmap(bmp, x1, y1, x2 - x1, y2 - y1)
            if (piece === bmp) bmp.copy(Bitmap.Config.ARGB_8888, false) else piece
        } catch (t: Throwable) {
            null
        }
    }

    /** 模型的原始解析结果（内部用） */
    private data class Raw(val visible: Boolean, val face: Int?, val reason: String)

    /**
     * 给一张裁好的卡片打分，读 [agreeTimes] 次做「少数服从多数」。
     *
     * ── 为什么问两次 ──
     *   同一个人的同一张图，视觉模型的分数是会飘的（实测同图两次可能是 7 和 6，
     *   偶尔 A 说看得见、B 说看不清）。取消喜欢**不可逆**，所以：
     *     · 两次都说「看不清」→ 才取消（口径一致才动手）
     *     · 两次都看得见且两次都 ≤ [passLine] → 才取消
     *     · 其余一律**保留**（宁可漏，不可错）
     *   face 取两次里的**最小值**，理由取第一次的（够用，且便于人肉看日志）。
     *
     * ── 关于「只解析成功了一部分」（2026-11-28 改成「一次都不能失败」）──
     *   规格的判定条件是「**所有调用**都是看不清 / 都低分」。只要有**任何一次调用
     *   没解析出来**，就构不成「所有调用」，按「其余情况」处理 → shouldUnlike=false。
     *   现在更进一步：**第一票失败/超时就整体返回 null**（等价于「没法判」→ 保留），
     *   不再发第二票 —— 既符合「宁可漏删」，也把单卡最坏耗时从 6 分钟压到 1 分钟。
     *   理论上这时 `calls < times`，`unanimous` 恒为 false，所以下面那句保护仍然保留。
     *
     * @param pngBase64  [cropToBase64] 的输出（参数名沿用旧名，**实际是 JPEG**）
     * @param passLine   及格线，默认 [DEFAULT_PASS_LINE]（= 4，保守档；见 Features 里那段注释）
     * @param agreeTimes 调用次数，默认 2（同模型两票。**不要加第三票**：实测净收益只有 +1 张，
     *                   反而把召回和误删两个指标都拖差）
     * @return null = 没法判（视觉未启用 / 一次都没解析成功 / 入参为空）——
     *         调用方**必须**把 null 当成「保留」，绝不能当成「取消」
     */
    fun scoreCard(
        pngBase64: String,
        passLine: Int = DEFAULT_PASS_LINE,
        agreeTimes: Int = 2,
    ): FaceVerdict? {
        if (pngBase64.isBlank()) return null
        // 视觉没启用就直接说没法判：这里返回 null 而不是 shouldUnlike=true，
        // 否则「没配视觉模型」会把整个喜欢列表清空（想想就可怕）。
        if (!Llm.visionConfig.enabled) return null

        val times = if (agreeTimes < 1) 1 else agreeTimes
        val vis = ArrayList<Boolean>(times)
        val faces = ArrayList<Int>(times)
        val reasons = ArrayList<String>(times)
        var calls = 0
        val t0 = System.currentTimeMillis()

        repeat(times) {
            // ★ A3：两票合计不超过 [CARD_BUDGET_MS]。第一票刚回来就发现预算不够
            //   （比如已经花了 100 秒），第二票就**不发了** —— 少一票的结果是
            //   `unanimous = false` → 保留，方向安全；总比整轮卡住强。
            val spent = System.currentTimeMillis() - t0
            if (spent >= CARD_BUDGET_MS) return@repeat
            // 每票自己的预算取「单票上限」和「剩余预算」的较小值
            val budgetSec = minOf(
                PER_VOTE_TIMEOUT_SEC.toLong(),
                ((CARD_BUDGET_MS - spent) / 1000L).coerceAtLeast(5L),
            ).toInt()
            val r = try {
                // maxTokens 给 [MAX_TOKENS]：只回一个三字段的 JSON，给多了模型会开始"解释"
                // ★ 2026-11-28：带 callTimeout，避免单票 180 秒把整轮吃掉。
                Llm.askVision(FACE_PROMPT, pngBase64, MAX_TOKENS, budgetSec)
            } catch (t: Throwable) {
                null
            }
            // ★ 有**任何一次调用失败或超时** → 直接返回 null（调用方按「保留」处理）。
            //   规格 A3/B：「任何一票解析失败或超时 → 保留」。
            //   原来是 `return@repeat`（继续跑第二票），单卡最坏 2×180s=6 分钟；
            //   现在第一票失败就收手，省掉一半最坏耗时，判定方向也更保守。
            if (r == null || !r.ok) return null
            val p = parseVerdict(r.text) ?: return null
            calls++
            vis.add(p.visible)
            p.face?.let { faces.add(it) }
            if (p.reason.isNotBlank()) reasons.add(p.reason)
        }
        if (calls == 0) return null

        val allVisible = vis.isNotEmpty() && vis.all { it }
        val allHidden = vis.isNotEmpty() && vis.all { !it }
        // 说看得见的那些调用里，是不是每一张都给了有效分数
        val allFacesKnown = faces.size == vis.count { it }
        val allLow = allVisible && allFacesKnown && faces.all { it <= passLine }
        // 「所有调用」= 每个 agreeTimes 都拿到了可解析的结论，缺一次都不算
        val unanimous = calls == times

        return FaceVerdict(
            visible = when {
                allVisible -> true
                allHidden -> false
                else -> null          // 两次口径不一致：不下结论
            },
            face = faces.minOrNull(),
            reason = reasons.firstOrNull() ?: "",
            shouldUnlike = unanimous && (allHidden || allLow),
            calls = calls,
        )
    }

    /**
     * 从模型的回复里抠出 `{"face_visible":..., "face":..., "reason":...}`。
     *
     * 容忍：```json 代码块包裹、前后多一段「好的，我的判断是：」这类废话、
     * face 给个离谱数字（不在 1..10 就当没有）。
     * 返回 null = 这段回复里没有可用的 JSON。
     */
    private fun parseVerdict(text: String): Raw? {
        if (text.isBlank()) return null
        // ★ 这里**不能用** Portrait 那种非贪婪 `\{[\s\S]*?\}`：模型偶尔会先吐一句
        //   "我给的 JSON 是 {...}" 再吐正文，非贪婪会从那个 `{` 一路截到第一个 `}`，
        //   抠出来的根本不是我们要的对象。改成「逐个 `{` 起头往后试」，
        //   第一个能解析成 JSONObject 的就是答案。
        val starts = ArrayList<Int>(4)
        var i = text.indexOf('{')
        while (i >= 0) {
            starts.add(i)
            i = text.indexOf('{', i + 1)
        }
        for (s in starts) {
            val json = matchObject(text, s) ?: continue
            val raw = toRaw(json) ?: continue
            return raw
        }
        return null
    }

    /** 从 [from] 的 `{` 开始，找到配平的 `}`，返回这一段（含两端）；配不平 null */
    private fun matchObject(text: String, from: Int): String? {
        var depth = 0
        var inStr = false
        var esc = false
        for (i in from until text.length) {
            val ch = text[i]
            if (inStr) {
                when {
                    esc -> esc = false
                    ch == '\\' -> esc = true
                    ch == '"' -> inStr = false
                }
                continue
            }
            when (ch) {
                '"' -> inStr = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return text.substring(from, i + 1)
                }
            }
        }
        return null
    }

    /** JSON → Raw；没有 face_visible 字段就不算有效回复 */
    private fun toRaw(json: String): Raw? = try {
        val o = JSONObject(json)
        if (!o.has("face_visible")) {
            null
        } else {
            val v = o.optBoolean("face_visible", false)
            val n = o.optInt("face", -1)
            val f: Int? = if (v && n in 1..10) n else null
            Raw(v, f, o.optString("reason", "").trim().take(40))
        }
    } catch (t: Throwable) {
        null
    }
}

// ---------- 顶层同名入口（签名与任务规格逐字一致，内部直接转给 FaceScore） ----------
//
// 为什么不干脆只留一套：本仓库所有模块都是 object（Ui / Screen / Shell / U2 /
// Env / Portrait / Llm / IvyBot …），调用方写 `FaceScore.scoreCard(...)` 最顺；
// 但规格写的是裸 `fun scoreCard(...)`。两套并存、实现只有一份，谁都不会踩空。

/** [FaceScore.FACE_PROMPT] */
val FACE_PROMPT: String get() = FaceScore.FACE_PROMPT

/** [FaceScore.aHash] */
fun aHash(bmp: Bitmap, size: Int = 16): String = FaceScore.aHash(bmp, size)

/** [FaceScore.hamming] */
fun hamming(a: String, b: String): Int = FaceScore.hamming(a, b)

/** [FaceScore.faceZone] —— 只用于**算感知哈希**，不要再拿它裁图送给模型 */
fun faceZone(x1: Int, y1: Int, x2: Int, y2: Int): IntArray = FaceScore.faceZone(x1, y1, x2, y2)

/** [FaceScore.cropToBase64]（JPEG q90 / 长边 760） */
fun cropToBase64(bmp: Bitmap, rect: IntArray, maxSide: Int = FaceScore.DEFAULT_MAX_SIDE): String =
    FaceScore.cropToBase64(bmp, rect, maxSide)

/** [FaceScore.scoreCard] */
fun scoreCard(
    pngBase64: String,
    passLine: Int = FaceScore.DEFAULT_PASS_LINE,
    agreeTimes: Int = 2,
): FaceVerdict? = FaceScore.scoreCard(pngBase64, passLine, agreeTimes)
