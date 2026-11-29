package com.love.soulmate.ivy

import android.graphics.Bitmap
import com.love.soulmate.llm.Llm
import com.love.soulmate.llm.Portrait
import kotlin.random.Random

/**
 * 「清理喜欢列表」通用引擎（2026-11-28）。
 *
 * ── 它负责什么 / 不负责什么 ──
 *   负责 **决策**：随机翻屏 + 随机挑一张、按图片指纹去重、裁卡片调 [FaceScore.scoreCard]
 *   打分、每次运行的上限、取消后的核验、日志、异常时退出列表。
 *   不负责 **动作**：进列表 / 读卡片 / 滑动 / 取消喜欢 / 退出 全部走
 *   [LikeListDriver]，本文件里**没有任何平台的 rid、文案或写死坐标**。
 *
 * ── 为什么这样拆 ──
 *   青藤是第一个「喜欢列表」，但不会是最后一个。规则（看不清脸 / 分数低 → 取消）
 *   和流程（随机挑人、去重、限额、核验）是通用的，只有「哪个节点是卡片、长按多久、
 *   原因框点哪个词」是平台专有的。分开之后接牵手/探探只要再实现一遍驱动接口，
 *   引擎一行都不用改 —— 也保证了「取消一个不可逆的人」这套谨慎逻辑只有一份。
 *
 * ── ★★ 2026-11-28 用户决定的运行模式：随机单人、慢节奏、不追求删完 ★★ ──
 *   用户原话：「一个人一个人的去取消，一次性对所有人是太浪费时间，
 *   每次最多花十分钟，随机选择一个人点开，不追求一次性删完」。
 *
 *   所以本引擎**不再**从第一屏开始顺序扫到底，改成：
 *     ① 先随机决定往下翻几屏（0-5 屏）；
 *     ② 翻到那一屏，从那屏的卡片里**随机挑一张**；
 *     ③ 只对这一张走完整流程（截图 → 打分 → 决定 → 取消/保留 → 复核）；
 *     ④ 做完就结束，**不继续扫后面的**。
 *   这样每次只花几分钟、每次点到的人都不一样，攒几次就把列表慢慢过完了。
 *
 * ── 安全第一（这是**不可逆**操作，宁可漏删，不能错删）──
 *   ① 视觉模型没启用 → 一个人都不取消，直接返回（判不出分就不动手）；
 *   ② 相互喜欢（[LikeCard.mutual]）和带保留词标签的一律跳过；
 *   ③ 引擎只对驱动标记「完整可见」的卡片动手（半张卡长按会按到隔壁）；
 *   ④ 驱动说「已消失」之后，引擎**自己再截一屏复核一次**；
 *   ⑤ 拿不准一律算失败：不重试、不猜、不在失败后补点一下「取消」。
 *   ★ 随机化只改「看哪一张」，**上面五条安全闸门一条都没动**。
 */
object LikeCleanEngine {

    /**
     * 「同一张卡片」的指纹容差（256 位里的汉明距离）。
     *
     * ★ 2026-11-28：从 24 收紧到 **6**。PC 侧真机采样（delete4.py: match_of）用
     *   dist <= 6 判「同一个人」。这个值松了不会错删（错了只是「以为见过、跳过」），
     *   但会把两张不同卡片认成同一张 → **漏删**。收紧后只影响漏删率，不影响安全。
     *   用途：① 一次运行内的去重；② 取消后「这张卡还在不在」的复核。
     */
    const val SAME_HASH_MAX = 6

    /**
     * 一次运行最多往下翻多少屏（兜底：防止列表异常时无限往下翻）。
     *
     * ★ 2026-11-28「随机单人」改造后：正常情况下只会翻 0-5 屏（见
     *   [Opts.maxScrollScreens]），这个值退化成**走偏时的保险丝** ——
     *   目标屏读不到卡片要「再往前试几屏」（[EMPTY_SCREEN_TRIES]）时也用这个上限兜住。
     */
    private const val MAX_SCREENS_PER_PASS = 60

    /**
     * 「目标屏没有可用卡片」时最多再往前翻几屏（2026-11-28）。
     *
     * 用户要求：「如果翻到的那屏没有完整可见的卡，往前翻一屏再试，最多试 3 屏，
     * 都没有就正常结束」。**正常结束**（不是报错）—— 翻到列表底部是正常情况。
     */
    private const val EMPTY_SCREEN_TRIES = 3

    /**
     * 保留词的**默认值**。
     *
     * ★ 2026-11-28（规格 A11「keepLabelKeyword 保持可配置」）：
     *   默认保持「高颜值」—— 这是用户已经确认的业务规则（带「高颜值」标签的一律不动），
     *   不能因为「通用引擎不该懂青藤语义」就把默认值清空，那等于把这条保护关掉。
     *   但它**可配置**：调用方可以传空串关掉，或者传别的词。
     *   真正的青藤语义由 `Orchestrator` 显式传下来（见 runIvyCleanLikes）。
     */
    const val KEEP_LABEL_DEFAULT = "高颜值"

    /**
     * 连续多少次「截屏失败」就结束这一轮。
     *
     * ★ 2026-11-28：单次失败**只作废这一次挑人**，不结束整轮 ——
     *   截屏失败多半是瞬时的（u2 半死一下，下一次就好了），
     *   一次偶发失败就 break 会让这一轮白跑。
     *   但连续失败说明设备/u2 真的坏了，那时继续跑只是白等，
     *   所以用这个阈值兜住（3 次 × 每次内部还重试 3 次 ≈ 10 秒）。
     */
    private const val SHOT_FAIL_MAX = 3

    /**
     * 一次运行最多跑多久（毫秒）= **10 分钟**。
     *
     * ★ 2026-11-28 用户要求「每次最多花十分钟」：从 20 分钟收到 **10 分钟**。
     *   配合「随机单人」模式（一次只处理一张卡），10 分钟足够从容走完
     *   「回顶部 → 翻几屏 → 挑一张 → 打分（两票） → 取消 → 复核」；
     *   到了上限就当作**正常收尾**，不会留半截弹窗（[LikeListDriver.exit] 一定会跑）。
     *
     * ★ 历史教训（规格 A3，仍然有效）：这个上限原来**形同虚设** ——
     *   `timeout()` 只在「每屏开头」和「每轮开头」判一次，一屏里的
     *   `for (c in cards)` 会为每张卡调 [FaceScore.scoreCard]（内部两票、每票 readTimeout 180s），
     *   单卡最坏 6 分钟。现在 [timeout] 在**每张卡之前、每一票模型调用之前**都判一次
     *   （见 [deadline] / [scoreOne]），单卡另有 [FaceScore.CARD_BUDGET_MS] 的硬预算，
     *   到点优雅收尾（报告里写「超时结束」）。
     */
    private const val MAX_MS_PER_RUN = 10L * 60L * 1000L

    /**
     * 清理参数。
     *
     * ★ 2026-11-28 用户决定「随机单人、不追求删完」，默认值随之收紧：
     *   [maxPerRun] 10 → **1**，[maxPasses] 3 → **1**（一个人不需要多轮）。
     *
     * @param maxPerRun 单次运行最多取消几个人（**硬上限**，到了立刻停 ——
     *                  不可逆操作，先让人肉看几轮日志再放开）。默认 1。
     * @param facePass  及格线：模型的 face 分数 **小于等于这个值** 就取消
     * @param maxPasses 最多挑几轮（**默认 1**）。随机单人模式下每轮只处理一张卡，
     *                  一轮就是一次尝试；因为不再「顺序扫到底」，也就没有
     *                  「取消后列表重排、上一轮没扫到」的问题，多轮没有意义。
     * @param keepLabelKeyword 标签里含这个词的卡片**直接保留**（用户偏好：「高颜值」的留着）
     * @param maxScrollScreens ★ 2026-11-28 新增：随机往下翻的**最大屏数**（默认 6）。
     *        每次运行实际翻 `0 .. min(maxScrollScreens, 6) - 1` 屏（见 [pickRandomScreen]）。
     *        传 0 = 永远只看第一屏（测试用）。
     * @param seed      ★ 2026-11-28 新增：随机源种子。
     *        **null = 真随机**（生产；每次运行点到的人都不一样）；
     *        非 null = 固定种子（单元测试用，保证结果可复现）。
     */
    data class Opts(
        val maxPerRun: Int = 1,
        val facePass: Int = 4,
        val maxPasses: Int = 1,
        val keepLabelKeyword: String = KEEP_LABEL_DEFAULT,
        val maxScrollScreens: Int = 6,
        val seed: Long? = null,
    ) {
        fun brief(): String = "每次随机看 $maxPerRun 人 / 及格线 <=$facePass / " +
            "最多 $maxPasses 轮 / 最多翻 $maxScrollScreens 屏 / " +
            (if (keepLabelKeyword.isEmpty()) "无保留词" else "保留词「$keepLabelKeyword」")
    }

    /**
     * 一次清理的结果。
     *
     * @param unliked 实际取消了几个人（= 驱动确认 + 引擎复核都通过的张数）
     * @param kept    看脸后决定保留的张数（不含互相喜欢/关键词跳过/重复卡片）
     * @param scanned 真正送去打分的人次（不是屏幕上出现过的卡片数）
     * @param errors  需要人看的问题（截屏失败 / 长按菜单没出来 / 复核没过 …）
     * @param verifyFailed ★ 2026-11-28（规格 A8/A11）：**复核异常**的条数。
     *        这类既不算成功、也不占每次上限的名额（驱动没能证明卡片消失）。
     *        单列出来是为了让人肉复盘时一眼看到「有多少次是没核验成」，
     *        而不用在 errors 那一长串里翻。
     * @param timedOut ★ 2026-11-28（规格 A3）：是不是因为**跑满时长上限**而收尾的。
     *        报告文案会写「超时结束」，和「正常结束」「到达人数上限」区分开。
     */
    data class Report(
        val unliked: Int,
        val kept: Int,
        val scanned: Int,
        val passes: Int,
        val errors: List<String> = emptyList(),
        val verifyFailed: Int = 0,
        val timedOut: Boolean = false,
    ) {
        fun brief(): String {
            val sb = StringBuilder("取消 $unliked / 保留 $kept / 打分 $scanned / 挑了 $passes 轮")
            // ★ A11：复核失败数单独汇总（原来只混在 errors 里，人肉复盘要翻日志）
            if (verifyFailed > 0) sb.append(" / 复核异常 $verifyFailed")
            if (timedOut) sb.append(" / 超时结束")
            if (errors.isNotEmpty()) sb.append(" / ${errors.size} 个问题")
            return sb.toString()
        }
    }

    // =====================================================================
    //  随机选择（2026-11-28「随机单人」的核心；纯函数，可单测）
    // =====================================================================

    /**
     * 这次运行要**往下翻几屏**（0 = 直接用第一屏）。
     *
     * 为什么要随机翻屏：用户要的是「不追求一次性删完」——
     * 每次都从第一屏挑，前几个人会被反复看到、后面永远轮不到。
     * 随机翻 0-5 屏之后，整张列表都有机会被点到。
     *
     * ★ 结果 = `rand.nextInt(0, min(maxScroll, 6))`：
     *   · `maxScroll <= 0` → 恒 0（**不能让 nextInt(0,0) 抛异常**）；
     *   · `maxScroll = 1` → 恒 0；
     *   · `maxScroll >= 6` → 0..5（一屏 6~8 张卡，翻太多屏太慢，10 分钟不够）。
     *
     * @return 要翻过的屏数，范围 `0 until min(maxScroll, 6)`
     */
    fun pickRandomScreen(rand: Random, maxScroll: Int): Int {
        val limit = maxScroll.coerceIn(0, 6)
        if (limit <= 0) return 0
        return rand.nextInt(0, limit)
    }

    /**
     * 从这一屏的卡片里**随机挑一张**（2026-11-28「随机单人」核心）。
     *
     * ★ 只挑「完整可见」的卡 —— 但这件事**不需要**在这里判：
     *   [LikeListDriver.readCards] 的契约就是「只返回完整可见的卡片」
     *   （被列表裁掉一截的由驱动挡掉，长按半张卡会按到隔壁，那是错删）。
     *   所以 [cards] 传进来时已经是安全集合，这里只做「随机 + 空判断」。
     *   ★ [LikeCard] 上**没有** `fullyVisible` 字段（可见性是驱动的私有判定，
     *     见 IvyLikes.fullyVisible），本文件也不该按坐标重算一遍：
     *     那需要屏高/列表顶边，属于平台知识。
     *
     * @return 挑中的卡片；这一屏一张都没有（或列表见底）= **null**
     */
    fun pickRandomCard(cards: List<LikeCard>, rand: Random): LikeCard? {
        if (cards.isEmpty()) return null
        return cards[rand.nextInt(cards.size)]
    }

    // =====================================================================
    //  截屏 / 指纹（全平台通用，只用 core + llm）
    // =====================================================================

    /** 按屏幕坐标裁一块；越界自动夹住，退化返回 null */
    private fun crop(bmp: Bitmap, x1: Int, y1: Int, x2: Int, y2: Int): Bitmap? {
        val ax1 = x1.coerceIn(0, bmp.width - 1)
        val ay1 = y1.coerceIn(0, bmp.height - 1)
        val ax2 = x2.coerceIn(ax1 + 1, bmp.width)
        val ay2 = y2.coerceIn(ay1 + 1, bmp.height)
        if (ax2 - ax1 < 16 || ay2 - ay1 < 16) return null
        return try {
            Bitmap.createBitmap(bmp, ax1, ay1, ax2 - ax1, ay2 - ay1)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 一张卡片的身份指纹：取**脸部区域**的感知哈希。
     *
     * ★ 为什么不哈希整张卡：卡片顶部的「N小时前在线」角标会自己变，
     *   整卡哈希跟着变 → 同一个人被当成新人反复打分（而且会重复取消风险）。
     *   脸部区域只有照片，稳定得多。区域由 [FaceScore.faceZone] 给（13%-87% / 10%-58%）。
     *
     * ★★ 2026-11-28 用途要分清 ★★
     *   `faceZone` **只用于算哈希（认人）**，**不再用于裁图送给模型打分**。
     *     · 算哈希：取中上部能避开角标 —— 这个用途是对的，保留；
     *     · 打分：把下半张脸切掉会让模型判「看不清脸」→ 误删 38.8%（已改）。
     *   所以本文件里 `faceZone` 只出现在这一处，**打分链路里没有任何 faceZone 调用**。
     */
    private fun cardHash(bmp: Bitmap, c: LikeCard): String {
        val z = FaceScore.faceZone(c.x1, c.y1, c.x2, c.y2)
        val sub = crop(bmp, z[0], z[1], z[2], z[3]) ?: return ""
        return try {
            FaceScore.aHash(sub, 16)
        } finally {
            if (sub !== bmp && !sub.isRecycled) sub.recycle()
        }
    }

    /** 两个指纹是不是「同一张图」（容忍 [SAME_HASH_MAX] 位抖动） */
    private fun sameImage(a: String, b: String): Boolean =
        a.isNotEmpty() && b.isNotEmpty() && FaceScore.hamming(a, b) <= SAME_HASH_MAX

    /**
     * 现截一屏，算当前屏所有卡片的指纹（拿不到截屏返回空列表）。
     *
     * ★ 2026-11-28（A2）：顺序和主流程一致 —— **先 dump 卡片，再截屏**。
     *   反过来的话「像素比坐标旧 1.5s」，列表刚好在这段时间重排时就会
     *   「拿新坐标裁旧画面」→ 裁到隔壁那张卡 → 核验结论完全失真。
     *   现在顺序统一，且截图本身有新鲜度校验（唯一文件名 + mtime）。
     *
     * ★ 返回空列表的含义：**没截到 / 一张卡都读不到** —— 调用方必须当成
     *   「没核验」，不能当成「什么都没剩下」（后者会误判成「已删除」）。
     */
    private fun screenHashes(driver: LikeListDriver): List<String> {
        val cards = driver.readCards()
        if (cards.isEmpty()) return emptyList()
        val bmp = Portrait.screenshotBitmap() ?: return emptyList()
        return try {
            cards.map { cardHash(bmp, it) }.filter { it.isNotEmpty() }
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    /**
     * 读卡片；读不到就等两帧再读一次（列表刚切 tab / 刚取消完在重排时很常见）。
     *
     * ★ 返回空列表仍然要由调用方**明确处理**（记日志 / 结束），不许静默当成「到底」。
     */
    private fun readCardsSettled(driver: LikeListDriver): List<LikeCard> {
        val first = driver.readCards()
        if (first.isNotEmpty()) return first
        try {
            Thread.sleep(1200)
        } catch (_: Throwable) {
        }
        return driver.readCards()
    }

    // =====================================================================
    //  主流程
    // =====================================================================

    /**
     * 清理喜欢列表（**2026-11-28：随机单人、慢节奏**）。
     *
     * 流程：
     *   ① 视觉模型没启用 → 直接返回（一个人都不取消）；
     *   ② `driver.enterLikeList()` → 回顶部；
     *   ③ **随机决定往下翻几屏**（0-5，见 [pickRandomScreen]）→ 翻到那一屏 →
     *      **随机挑一张卡**（见 [pickRandomCard]）→ 只对这一张：
     *      查重 → 相互喜欢/保留词/标签漏读跳过 → 裁卡片打分 → 取消或保留 → 复核；
     *   ④ 做完就结束（默认 `maxPasses = 1`），**不继续扫后面的**；
     *   ⑤ `finally` 里一定 `driver.exit()`（不能把人手机停在取消菜单上）。
     *
     * ── 为什么一次只截一张图 ──
     *   魅族一次 `screencap` 约 1.5s；只处理一张卡，就只截这一次——
     *   坐标（当次 dump）和像素（当次截图）必然同源，不存在错位。
     *
     * @param log 逐条输出（挑中哪张 / 取消 / 保留 / 分数 / 理由 各一行），由调用方决定去哪
     * @param shouldStop 用户点了「停止」时返回 true —— 引擎在每一轮 / 每一屏 /
     *                   每一张卡之前查一次，true 就收尾退出（仍然会调 `driver.exit()`）。
     *                   做成回调而不是让 log 里抛异常：引擎的 catch 会把异常当成
     *                   「设备出问题」记一条 error，而停止是正常操作。
     * @return 统计；因为不可逆操作已经发生，**不要**因为返回值不好看就重跑
     */
    fun run(
        driver: LikeListDriver,
        opts: Opts,
        shouldStop: () -> Boolean = { false },
        log: (String) -> Unit,
    ): Report {
        var unliked = 0
        var kept = 0
        var scanned = 0
        var pass = 0
        val t0 = System.currentTimeMillis()
        val errors = ArrayList<String>()
        // ★ A11：复核异常单独计数（既不算成功、也不占上限名额）
        var verifyFailed = 0
        // ★ A3：是不是因为跑满时长上限才收尾的（报告里要写「超时结束」）
        var timedOut = false
        // ★ A2：连续截屏失败计数（见 [SHOT_FAIL_MAX]）
        var shotFails = 0
        // 这次运行里「已经处理过的卡片」指纹（不是名字/坐标 —— 列表会重排）
        val seen = ArrayList<String>()

        fun note(msg: String) {
            android.util.Log.i("SoulMate", "LikeClean: $msg")
            try {
                log(msg)
            } catch (_: Throwable) {
            }
        }

        fun isSeen(h: String): Boolean = seen.any { sameImage(it, h) }

        /**
         * 整轮截止时间。
         *
         * ★ 2026-11-28（A3）：`deadline` 是**绝对时刻**，比「每次算一次差值」更明确；
         *   每张卡之前、每一票模型调用之前都会查一次 [timeout]。
         */
        val deadline = t0 + MAX_MS_PER_RUN

        fun timeout(): Boolean = System.currentTimeMillis() > deadline

        /** 还剩多少毫秒（负数 = 已经超了） */
        fun remaining(): Long = deadline - System.currentTimeMillis()

        // ① 视觉模型没启用：判不出分就不许动手
        if (!Llm.visionConfig.enabled) {
            // ★ 必须**在动手之前**返回：这时每张卡都判不出分数，
            //   继续跑要么全保留（白跑），要么（更糟）把「判不出」当成
            //   「看不清 → 取消」—— 那会把整个喜欢列表清空。
            return Report(0, 0, 0, 0, listOf("视觉模型未启用，无法判断长相，未做任何操作"))
        }
        if (opts.maxPerRun <= 0) {
            return Report(0, 0, 0, 0, listOf("maxPerRun=${opts.maxPerRun}，不做任何操作"))
        }

        // ★ 2026-11-28：随机源。生产传 seed=null → Random.Default（真随机，
        //   每次运行挑中的人都不一样）；测试传固定 seed → 结果可复现。
        val rand: Random = opts.seed?.let { Random(it) } ?: Random.Default

        try {
            driver.enterLikeList()?.let { reason ->
                return Report(0, 0, 0, 0, listOf(reason))
            }
            note("已进入喜欢列表，开始清理：${opts.brief()}")

            while (pass < opts.maxPasses && unliked < opts.maxPerRun) {
                pass++
                if (shouldStop()) {
                    note("收到停止请求，结束清理（已取消 $unliked 人）")
                    break
                }
                if (timeout()) {
                    timedOut = true
                    note("已跑满 ${MAX_MS_PER_RUN / 60000} 分钟（超时结束），本轮不再继续（已取消 $unliked 人）")
                    break
                }

                // ── ③-1 回顶部，然后**随机**往下翻几屏 ──
                //   ★ 为什么还是要回顶部：随机屏数只有「相对列表顶部」才有意义，
                //     否则上一轮停在哪就变成偏置（越靠后越容易被挑到）。
                if (driver.scrollToTop()) {
                    note("已回到列表顶部")
                } else {
                    note("警告：没能确认滚到顶部，从当前屏开始算屏数")
                }
                val targetScreen = pickRandomScreen(rand, opts.maxScrollScreens)

                var screens = 0
                var cards = readCardsSettled(driver)
                while (screens < targetScreen &&
                    screens < MAX_SCREENS_PER_PASS &&
                    cards.isNotEmpty()
                ) {
                    if (shouldStop()) {
                        note("收到停止请求，结束这一轮")
                        break
                    }
                    if (timeout()) {
                        timedOut = true
                        note("已跑满 ${MAX_MS_PER_RUN / 60000} 分钟（超时结束），停止翻屏")
                        break
                    }
                    driver.swipeUp()
                    screens++
                    cards = readCardsSettled(driver)
                }

                // ── ③-2 这一屏读不到卡片 → 往前翻一屏再试，最多 [EMPTY_SCREEN_TRIES] 屏 ──
                //   「往前翻」= 继续往下翻（[LikeListDriver.swipeUp]，本工程的统一用词）。
                //   都没有就**正常结束**（翻到列表底部是正常情况，不是故障）。
                var tries = 0
                while (cards.isEmpty() &&
                    tries < EMPTY_SCREEN_TRIES &&
                    screens < MAX_SCREENS_PER_PASS
                ) {
                    tries++
                    note("这一屏没有可用的卡片（第 $tries 次往前试）")
                    driver.swipeUp()
                    screens++
                    cards = readCardsSettled(driver)
                }

                if (cards.isEmpty()) {
                    // ★ A1/A7：**不许静默结束**。驱动那边把真正的原因挂在
                    //   lastAbortReason() 上（例如「两次都没能确认停在『我喜欢的』页」），
                    //   这里取出来写进日志和报告，人肉复盘才看得出是「漏删」还是「已见底」。
                    val why = try {
                        driver.lastAbortReason()
                    } catch (_: Throwable) {
                        ""
                    }
                    if (why.isNotEmpty()) {
                        errors.add("中止本轮：$why")
                        note("翻到第 ${screens + 1} 屏仍然读不到卡片，中止本轮（原因：$why）")
                    } else {
                        note("翻到第 ${screens + 1} 屏仍然读不到卡片（可能列表见底或还在渲染），结束")
                    }
                    break
                }

                // ── ③-3 随机挑**一张**（不是顺序遍历）──
                //   ★ 先看停止/超时：翻屏过程中可能刚好到点，这时**不挑人**，
                //     否则会在「用户已经点了停止」之后还长按一张卡（不可逆动作）。
                if (shouldStop()) {
                    note("收到停止请求，结束这一轮")
                    break
                }
                if (timeout()) {
                    timedOut = true
                    note("已跑满 ${MAX_MS_PER_RUN / 60000} 分钟（超时结束），不再挑人")
                    break
                }
                val picked = pickRandomCard(cards, rand)
                if (picked == null) {
                    note("这一屏随机挑不到完整可见的卡片，结束")
                    break
                }
                // ★ C4：一行把「翻到第几屏、挑中第几张」记下来（**不记昵称** ——
                //   日志会外传/截图分享，别人的昵称不该出现在这里）。
                //   用引用相等找下标（data class 的 == 会把两张字段相同的卡认成同一张）。
                val indexOnScreen = cards.indexOfFirst { it === picked } + 1
                note("清理喜欢：随机翻到第 ${screens + 1} 屏，挑中第 $indexOnScreen 张")

                // ── ③-4 截屏（只截这一次，坐标与像素同源）──
                // ★ A2（审查「阻断-2」）：截屏失败 = **这一次作废**。
                //   绝不能当成「到底了」，也绝不能拿上一张旧图去裁剪 ——
                //   Portrait.screenshotBytes 有唯一文件名 + mtime 新鲜度校验 + 3 次重试，
                //   这里**退回这一轮重来**（`pass--` 再 continue），不是 `break`：
                //   截屏失败通常是瞬时的（u2 半死一下），重来一次多半就好了。
                //   ★ 为什么必须 pass--：随机单人模式默认 maxPasses = 1，
                //     不退回的话一次偶发截屏失败就把整轮变成「什么都没做」，
                //     而用户是每 10 分钟才跑一次 —— 那等于白等一轮。
                //   ★ 重来次数由 [SHOT_FAIL_MAX] 兜住（最多 3 次截屏尝试），不会无限循环。
                //   ★ 重来时**会重新随机挑屏挑人**（不是死磕同一张）：这一屏拍不到，
                //     很可能整屏都在重绘，换一屏比原地重试更容易成功。
                val bmp = Portrait.screenshotBitmap()
                if (bmp == null) {
                    shotFails++
                    errors.add("截屏失败（拿不到新帧），这一次作废（连续 $shotFails 次）")
                    note("截屏失败（拿不到新帧），这一次作废（连续 $shotFails 次）")
                    if (shotFails >= SHOT_FAIL_MAX) {
                        errors.add("连续 $SHOT_FAIL_MAX 次截屏失败，结束这一轮（可能是 u2 半死）")
                        note("连续 $SHOT_FAIL_MAX 次截屏失败，结束这一轮（可能是 u2 半死）")
                        break
                    }
                    pass--
                    continue
                }
                shotFails = 0

                try {
                    // ── ③-5 只对这一张走完整流程（安全闸门原样保留）──
                    handleOne(
                        c = picked,
                        bmp = bmp,
                        pass = pass,
                        note = ::note,
                        isSeen = ::isSeen,
                        onSeen = { seen.add(it) },
                        timeout = ::timeout,
                        remaining = ::remaining,
                        onTimedOut = { timedOut = true },
                        onUnliked = { unliked++ },
                        onKept = { kept++ },
                        onScanned = { scanned++ },
                        onVerifyFailed = { verifyFailed++ },
                        onError = { errors.add(it) },
                        opts = opts,
                        driver = driver,
                    )
                } finally {
                    if (!bmp.isRecycled) bmp.recycle()
                }

                // ★ 用户要的「不追求一次删完」：处理完这一张就停，不继续扫后面的。
                //   只有 maxPerRun > 1（面板上手动调大过）才会再挑下一张。
                if (unliked >= opts.maxPerRun) {
                    note("已达单次上限 ${opts.maxPerRun} 人，停止（不可逆操作，先人工看日志）")
                    break
                }
                if (opts.maxPasses <= pass) {
                    note("随机单人模式：这一张处理完就结束（不追求一次删完）")
                }
            }

            // ★ A11：收尾给一句可复盘的汇总（原来要人肉翻日志）
            note(
                "本轮收尾：取消 $unliked 人，保留 $kept 人，打分 $scanned 人，其中 $verifyFailed " +
                    "条复核异常（未计入成功/未占名额）" +
                    (if (timedOut) "；因跑满 ${MAX_MS_PER_RUN / 60000} 分钟超时结束" else "")
            )
        } catch (t: Throwable) {
            errors.add("异常 ${t.javaClass.simpleName}: ${(t.message ?: "").take(80)}")
            note("异常终止：${t.javaClass.simpleName} ${t.message}")
        } finally {
            // 不管成败都退出列表：停在取消菜单/原因框上，用户拿回手机就懵了
            try {
                driver.exit()
            } catch (_: Throwable) {
            }
        }

        return Report(
            unliked = unliked,
            kept = kept,
            scanned = scanned,
            passes = pass,
            errors = errors,
            verifyFailed = verifyFailed,
            timedOut = timedOut,
        )
    }

    /**
     * 处理**刚挑中的那一张卡**（2026-11-28 从主循环里抽出来）。
     *
     * 顺序 = 安全闸门的顺序，**一条都不能动**：
     *   算指纹 → 本次运行内查重 → 相互喜欢跳过 → 标签漏读跳过 → 保留词跳过 →
     *   裁卡片图 → 打分 → 保留或取消 → 取消后再独立复核一遍。
     *
     * 为什么抽成函数而不再内联：随机单人模式每轮只处理一张卡，
     * 内联会让主循环里「翻屏 / 挑人 / 安全闸门」三种关注点混在 200 行里，
     * 以后调参数（比如 facePass）容易改错地方。
     */
    private fun handleOne(
        c: LikeCard,
        bmp: Bitmap,
        pass: Int,
        note: (String) -> Unit,
        isSeen: (String) -> Boolean,
        onSeen: (String) -> Unit,
        timeout: () -> Boolean,
        remaining: () -> Long,
        onTimedOut: () -> Unit,
        onUnliked: () -> Unit,
        onKept: () -> Unit,
        onScanned: () -> Unit,
        onVerifyFailed: () -> Unit,
        onError: (String) -> Unit,
        opts: Opts,
        driver: LikeListDriver,
    ) {
        // ★ A3：**每张卡之前**都要查一次超时。
        //   原来是只在屏边界查，一屏 6 张卡各 2 票 × 180s 就能吃掉 36 分钟。
        if (timeout()) {
            onTimedOut()
            note("已跑满 ${MAX_MS_PER_RUN / 60000} 分钟（超时结束），不再处理这张卡")
            return
        }

        // ★ 先算指纹、先查重，再决定「跳过/保留/打分」：
        //   否则同一张互相喜欢的卡会在每一轮都被重复记一行日志。
        val hash = cardHash(bmp, c)
        if (hash.isEmpty()) {
            onError("卡片指纹算不出来：${c.brief()}")
            return
        }
        if (isSeen(hash)) {
            note("这张卡本次运行已经处理过，跳过：${c.brief()}")
            return
        }

        // ★ A10：相互喜欢 → 跳过，**不打分**（业务规则，不可改）
        if (c.mutual) {
            onSeen(hash)
            note("跳过（相互喜欢）：${c.brief()}")
            return
        }
        // ★★ 复核「③」（2026-11-28，最重要的一条）★★
        // 这张卡的**标签一个都没读到** = 情况未知。
        //
        // ── 为什么必须在打分前拦 ──
        //   青藤卡片上恒有「23岁 · 同城」这类文字（离线 64 张完整卡 100% 有），
        //   一个文字节点都没有，只可能是节点树没读全（dump 不完整 / 还没渲染完）。
        //   而「高颜值一律不动」和 keepLabelKeyword 都依赖标签 ——
        //   标签漏读会让**不可逆操作前面最后一道业务护栏静默失效**：
        //   一张本来是「高颜值」的卡会被当成无标签 → 照常打分 → 可能被取消。
        //   所以这里**直接跳过**：不打分、不取消，只记日志。
        //   方向：宁可这一轮少删一个，也不能错删。
        //
        // ── 为什么不重试一次 dump ──
        //   重试会把「这一次的坐标与像素同源」这条前提打破（见截屏顺序的注释），
        //   而且漏读是**整屏**级别的现象（下一张卡也会漏），重试收益低、风险高。
        if (!c.labelsReadable) {
            onSeen(hash)
            note(
                "跳过（标签未读到，情况未知，不打分不取消）：${c.brief()} " +
                    "| 归属窗口内无任何文字节点，可能是节点树没读全"
            )
            onError("标签漏读已跳过（保守）：${c.brief()}")
            return
        }
        // ★ A10：「高颜值」→ 跳过。保留词可配置（Opts.keepLabelKeyword）
        if (opts.keepLabelKeyword.isNotEmpty() &&
            c.labels.any { it.contains(opts.keepLabelKeyword) }
        ) {
            onSeen(hash)
            onKept()
            note("保留（标签含「${opts.keepLabelKeyword}」）：${c.brief()}")
            return
        }

        // ★★ B 组：送**整张卡片图**给视觉模型，**不再用 faceZone 裁剪**。
        //
        //   为什么去掉裁剪（`face-tune-report.md` §8.1）：
        //     faceZone 是「宽 13%–87% / 高 10%–58%」，把下半张脸切掉了，
        //     导致 64 张正常卡被模型判成「看不清脸」→ 全部取消喜欢。
        //     去裁剪是这一轮**唯一被实验明确证实的收益点**：
        //     普通该留误删 38.79% → 10.30%。
        //   cropToBase64 内部已经是 JPEG q90 + 长边 760（变体 B 的配方）。
        val b64 = FaceScore.cropToBase64(bmp, c.rect())
        if (b64.isEmpty()) {
            onError("卡片裁图失败：${c.brief()}")
            return
        }

        // ★ A3：单卡预算封顶（两票合计 ≤ FaceScore.CARD_BUDGET_MS）。
        //   scoreCard 内部每票还有 callTimeout，两重保护。
        //   ★ 预检：如果整轮剩的时间已经不够单卡预算，就别再开新卡了 ——
        //     开了大概率也会被超时打断，白花掉几分钟。
        if (remaining() < 10_000L) {
            onTimedOut()
            note("整轮剩余时间不足 10 秒（超时结束），不再开新卡片")
            return
        }
        val v = FaceScore.scoreCard(b64, opts.facePass, 2)
        if (v == null) {
            // ★ B 组判定：任何一票解析失败或超时 → **保留**（这里就是保留）。
            onError("评分失败（模型无有效返回，按保留处理）：${c.brief()}")
            note("评分失败，保留：${c.brief()}")
            // 记进 seen：同一轮不要反复重试这张（会一直失败）
            onSeen(hash)
            return
        }

        onScanned()
        onSeen(hash)
        val scoreTxt = v.face?.toString() ?: "看不清"
        val why = v.reason.ifBlank { "—" }

        if (!v.shouldUnlike) {
            onKept()
            note("保留：${c.brief()} | 分数=$scoreTxt | $why")
            return
        }

        val tag = if (v.visible == false) "看不清脸"
        else "分数 $scoreTxt <= ${opts.facePass}"
        // ★ 每条取消都单独一行，含轮次 / 分数 / 理由（不可逆操作要能复盘）
        note("第 $pass 轮 待取消：${c.brief()} | $tag | $why")

        val okDriver = driver.unlike(c)
        if (!okDriver) {
            // ★★ A8（审查「重要-6」）：驱动返回 false = **没能证明卡片消失**
            //   （可能菜单没出来，也可能截屏失败导致操作前指纹拿不到）。
            //   这种情况记成「复核异常」：**不计入成功、不占每次上限的名额**。
            //   原来的写法是把「面板关了」当成「已删除」→ 计数 +1、写一条
            //   「已取消喜欢」，而人其实还在（配额被虚耗，日志与实际不符）。
            onVerifyFailed()
            onError("复核异常（未确认已取消）：${c.brief()} | $tag")
            note("复核异常：没能确认这张卡消失，不计入成功、不占名额：${c.brief()} | $tag")
            return
        }

        // ★ 计数**先加**，再复核。
        //   顺序不能反：复核要现截一屏（1.5s）+ 重新 dump，中间列表
        //   可能已经重排；万一复核误判成「还在」，先加计数至少保证
        //   「每次运行最多 N 人」这个**硬上限**不会被突破 ——
        //   宁可少删一个人，也不能因为记错数而多删。
        //   ★ 注意：走到这里说明**驱动已经用新鲜截图比对确认卡片消失**
        //     （A8：目标卡片与所有卡片的最近距离 > 10），所以这里加计数
        //     是有依据的，不再是「没核验也报成功」。
        onUnliked()

        // ④ 驱动说消失了，引擎**自己再独立看一眼**（交叉验证，只记日志）
        //   历史教训：光信驱动自己那句话，一旦驱动的状态机有 bug
        //   （比如把「面板关了」当成「卡片没了」），就会连删一片。
        //   ★ A8：这里拿不到截图（screenHashes 返回空）时**不能**当成
        //     「已经没了」—— 那一屏等于没复核，必须记成复核异常。
        val nowHashes = screenHashes(driver)
        if (nowHashes.isEmpty()) {
            // 计数已经加过（不可逆操作真的发生了），但要把「没复核到」
            // 单独记出来，方便复盘时提高警惕。
            onVerifyFailed()
            onError("复核异常：${c.brief()} 引擎交叉复核时拿不到截图")
            note("复核异常：交叉复核拿不到截图（驱动已确认删除，但引擎未能二次核验）")
        } else {
            val stillThere = nowHashes.any { sameImage(it, hash) }
            if (stillThere) {
                onVerifyFailed()
                onError("复核异常：${c.brief()} 驱动说已删除但本屏仍能看到")
                note("复核异常（本屏仍能看到这张卡，可能只是同款照片）：${c.brief()}")
            }
        }
        note("已取消喜欢（第 $pass 轮）：${c.brief()} | $tag | $why")
    }
}
