package com.love.soulmate.ivy

import android.graphics.Bitmap
import com.love.soulmate.core.Env
import com.love.soulmate.core.Screen
import com.love.soulmate.core.Shell
import com.love.soulmate.core.Ui
import com.love.soulmate.core.UiNode
import com.love.soulmate.llm.Portrait

/**
 * 青藤之恋「我喜欢的」喜欢列表驱动（2026-11-28）。
 *
 * ── 职责边界（重要）──
 *   本文件**只做动作**：进列表 / 读卡片 / 滑动 / 取消喜欢 / 退出。
 *   所有**决策**（多轮扫描、按图片指纹去重、调视觉模型打分、每次运行的上限、
 *   取消后的核验、日志）都在 `engine/LikeCleanEngine`，那边不认识青藤的任何 rid。
 *   这样以后接牵手/探探，只要再实现一遍 [LikeListDriver] 就能复用整套清理逻辑。
 *
 * ── 真机事实（魅族 21 Pro / 1368×3192 / Android 16 / 青藤 5.64.5，2026-11-28 实测）──
 *   入口：主页底部 `bottom_profile_tab`（我的）→ 页面里的 `i_like` 区块
 *         → `com.wepie.ivy.like.mylike.MyLikeActivityV2`
 *         → 顶部两个 tab「喜欢」/「小纸条」，必须停在「喜欢」。
 *   列表：`recycler_view` 两列；每张卡以 `like_item_image_view` 为准
 *         （左列 x 56..672，右列 x 696..1312，卡高约 710，行距 758）。
 *   取消：长按卡片约 0.9s → 卡内出现 `like_item_remove`（「不再喜欢ta」）
 *         → 点它 → 弹原因选择框（标题含「取消喜欢的原因」）
 *         → 点文字为「其他」的选项 → 立即生效，卡片消失。
 *
 * ── 五条硬规矩（真机踩出来的，别改）──
 *   ① 读节点一律按 `pkg == "com.wepie.ivy"` 过滤：屏幕上有别的 App 的悬浮层节点，
 *      不过滤会把别人的节点当成卡片参数。
 *   ② 坐标一律以**当次 dump** 为准，绝不写死像素（本文件里没有任何魔法坐标）。
 *   ③ 滑动走**左列一侧**的 x（约 25% 屏宽），单次位移约 1000px、时长 0.38s；
 *      太慢会被识别成长按（= 弹出取消菜单，真事故），太靠边会触发系统返回手势。
 *   ④ 返回用 `input keyevent 4`（Shell），**不用** u2 的 back ——
 *      这台机器上 u2 的 back 只触发预测性返回预览，页面不动，返回值却还是 true。
 *   ⑤ 列表顺序会动态变化、顶部「N小时前在线」角标也会变，所以认人靠**图片感知哈希**
 *      （[FaceScore.aHash]）、而且要多轮扫描 —— 绝不按「第几行第几列」记账。
 */
object IvyLikes : LikeListDriver {

    const val PKG = "com.wepie.ivy"

    override val pkg: String get() = PKG

    /**
     * 最近一次「为什么停止动手」（规格 A1/A7：中止必须**记日志**，不许静默）。
     *
     * 驱动这一层失败时只能返回空列表 / false，原因丢不出去；
     * 挂在字段上，引擎收尾时取一次写进报告和日志。
     */
    @Volatile
    private var abortReason: String = ""

    override fun lastAbortReason(): String = abortReason

    private fun abort(why: String): String {
        abortReason = why
        android.util.Log.w("SoulMate", "IvyLikes 中止：$why")
        return why
    }

    private fun clearAbort() {
        if (abortReason.isNotEmpty()) abortReason = ""
    }

    // ---------- 资源 id / 文案（全部来自真机 dump） ----------

    private const val RID_BOTTOM_PROFILE = "bottom_profile_tab"
    private const val RID_LIKE_BLOCK = "i_like"
    private const val RID_RECYCLER = "recycler_view"
    private const val RID_CARD_IMAGE = "like_item_image_view"
    private const val RID_MUTUAL = "my_like_mutual_icon"
    private const val RID_LABEL = "label_list_view"
    private const val RID_BEHAVIOR = "behavior_label_view"
    private const val RID_REMOVE = "like_item_remove"
    private const val RID_CANCEL = "like_item_cancel"

    /**
     * 「我喜欢的」页面的**正向**特征：卡片底部渐变遮罩。
     *
     * ★ 2026-11-28 新增（审查「阻断-1」的核心）：这个 rid 在 11 个目标页 dump 里
     *   每张卡片各一个（74 个实例），在 3 个「喜欢我的」dump 里**一次都没出现** ——
     *   是最干净的单一判别特征。只能判「存在性」，**不能**用「数量 == 1」
     *   （它是每卡一个，不是整页唯一）。
     */
    private const val RID_GRADIENT = "my_like_gradient"

    /** 「喜欢我的」页面的**反向**特征 ①：它的 RecyclerView（目标页是 recycler_view） */
    private const val RID_NOT_MYLIKE = "data_content_rv"

    /** 「喜欢我的」页面的**反向**特征 ②：卡片上的「已喜欢」文字 */
    private const val RID_NOT_MYLIKE_TEXT = "like_state_text_tv"

    private const val TAB_LIKE = "喜欢"
    private const val TAB_PAPER = "小纸条"
    private const val TXT_OTHER = "其他"
    private const val TXT_CANCEL = "取消"
    private const val TXT_REASON_TITLE = "取消喜欢的原因"

    /** 相互喜欢图标的 content-desc（真机 dump 实录；rid 读不到时用它兜底） */
    private const val DESC_MUTUAL = "相互喜欢"

    /** 保留词（高颜值）——从引擎的 Opts 传下来，这里只为日志文案留一份 */
    private const val KEEP_LABEL = "高颜值"

    /** 原因框里的已知选项文案（真机 dump 实录）。用来兜底判断「框还开着吗」。 */
    private val REASON_OPTIONS = listOf(
        "不说话", "不回复消息", "言语让我不适", "本人与资料不相符",
        "接触后发现不合适", "其他", "取消",
    )

    /**
     * 卡片归属的横向容差（px）。
     *
     * ★ 2026-11-28：归属改成「节点的**横向中心**落在主图矩形内」（见 [readCards]），
     *   不再用「节点矩形被 ±12px 包住」。两者在真机 315 个节点上等价，
     *   但中心点判据不会被「节点略微溢出 1-2px」这种抗锯齿情况漏掉。
     *   这个常量保留作**滑动的横向安全边距**说明用，不再参与归属计算。
     */
    private const val ATTR_SLACK_PX = 12

    /**
     * 卡片归属：纵向窗口的高度（px）。
     *
     * ★★ 2026-11-28 从 **780 收到 733**（审查「重要-3」）★★
     *
     * ── 真机实测（`ui-notes/ivy-mylike-dump-analysis.md` §3，11 个网格 dump、
     *    74 张卡片、315 个归属节点全量校验）──
     *   · 卡片主图高 **733**；行距（上一行 top → 下一行 top）固定 **758**；
     *   · 下一行的 `my_like_mutual_icon` 落在 `y0 + 758 + 25~28 = y0 + 783~786`；
     *   · 原来窗口开到 **780**，783 只比它大 3px（注释里写的「150px 余量」是错的，
     *     那是相对本行文字 630 说的，不是相对下一行）—— 任何一次布局微调就串行。
     *   · 用 **733**：下一行的粉心在 +783，比窗口上界还远 **50px**，绝不误吸；
     *     而本卡自己的节点最大下探就是 `my_like_gradient` 底边 = `y0 + 733`，
     *     **正好齐平、0 px 溢出**。
     *   · 校验结论：三种口径（centerY / top / centerY+PITCH）在 315 个节点上
     *     都是 315/315 正确，把边界放宽 ±40px 也还是全对 —— 判据对误差不敏感。
     *
     * ── 归属条件（两条同时满足）──
     *   ① 节点的纵向中心落在 `[卡片顶, 卡片顶 + 733]`；
     *   ② 节点的横向中心落在卡片主图矩形内（`[x1, x2]`）。
     *   ★ 不用写死列坐标（56/696/1312 是这台机器的值，换机型就废）——
     *     一律以**当次 dump 的卡片矩形**为准（规矩 ②）。
     */
    private const val ATTR_BOTTOM_PX = 733

    /**
     * 长按取消菜单的按压时长，**依次重试**（2026-11-28，规格 A9-1）。
     *
     * 真机 0.9 秒稳定复现；PC 侧 `delete4.py: PRESS_VARIANTS` 用的就是这一组：
     *   900  = 常规（最长复现）
     *   1300 = 更久一点（覆盖「手势被截短、没到长按阈值」）
     *   700  = 更短（覆盖「按太久被系统当成滑动/预览手势」）
     * 三个都拿不到菜单就放弃（方向是漏删，安全）。
     */
    private val PRESS_MS_LIST = intArrayOf(900, 1300, 700)

    /**
     * 「同一张卡片」的指纹容差（256 位里的汉明距离）。
     *
     * ★ 2026-11-28：从 24 收紧到 6。PC 侧真机采样（delete4.py: match_of）用的是
     *   dist <= 6 判同一人，24 太松 —— 松了不会错删（错了也只是「以为见过、跳过」），
     *   但会把两张不同卡片认成同一张，导致**漏删**。这里只用于 [unlike] 里
     *   「这张卡还在不在」的核验，越紧越安全（宁可核验不过 → 不点任何东西）。
     */
    private const val VERIFY_HASH_MAX = 6

    /**
     * 取消之后判「这张卡**真的不在了**」的距离阈值（规格 A8：> 10 才算已取消）。
     *
     * ★ 这是**核验**阈值，方向和 [VERIFY_HASH_MAX] 不同：
     *   · [VERIFY_HASH_MAX] = 6 用于「这两张图是同一个吗」（严，避免误合并）；
     *   · 本值 = 10 用于「这一屏里还有没有像它的卡」（松，只要像就当还在）。
     *   松一点是**保守方向**：宁可核验不通过、报「没做到」，也不能瞎报成功。
     *   实测没对上金标准的风险就此兜住（不可逆操作必须能复盘）。
     */
    private const val GONE_DIST_MAX = 10

    /**
     * 长按目标点（相对卡片主图）。
     *
     * ★ 真机结论（`ui-notes/ivy-mylike-dump-analysis.md` §3.6）：
     *   x = card.x1 + 308（= 616/2，列中心）
     *   y = card.y1 + 400（避开顶部 28–95 的图标区和底部 509+ 的渐变区）
     *   这样不会落在 `my_like_mutual_icon`（右上 [25,95]）或
     *   `like_item_icon`（右下 [586,691]）上触发别的行为。
     *   ★ 用**比例**而不是写死 308/400（换机型卡宽不是 616 就废）。
     */
    private const val HOLD_AT_RX = 0.5f
    private const val HOLD_AT_RY = 0.546f    // 400 / 733

    /** 整屏「没动」的判定阈值（容忍角标刷新造成的几位抖动） */
    private const val SAME_SCREEN_MAX = 10

    // =====================================================================
    //  基础：读屏 / 过滤 / 轮询
    // =====================================================================

    /** 最近一次 dump 的结果（[fullyVisible] 要拿它算标题栏下沿，避免再 dump 一遍） */
    @Volatile
    private var lastNs: List<UiNode> = emptyList()

    /**
     * 只保留青藤自己的节点（规矩 ①）。
     *
     * `pkg` 为空也放行：部分 ROM 的子节点不带 package 属性，一律滤掉会让整棵树变空
     * （小红书那条链路踩过，IvyBot 也是这么写的）。
     */
    private fun own(ns: List<UiNode>): List<UiNode> =
        ns.filter { it.pkg.isEmpty() || it.pkg == PKG }

    /** dump 一屏并记住它（[fullyVisible] 依赖这份快照） */
    private fun snap(): List<UiNode> {
        val ns = own(Ui.snap())
        if (ns.isNotEmpty()) lastNs = ns
        return ns
    }

    /**
     * 轮询界面直到 [f] 返回非 null（本文件自己的实现，不用 IvyBot 的 private 方法）。
     *
     * @return f 的返回值；超时 null
     */
    private fun <T> poll(tries: Int = 8, gapMs: Long = 500, f: (List<UiNode>) -> T?): T? {
        repeat(tries) { i ->
            val got = f(snap())
            if (got != null) return got
            if (i < tries - 1) Thread.sleep(gapMs)
        }
        return null
    }

    /** 系统返回（规矩 ④）。固定等 1200ms 让转场走完，和 IvyBot.backKey 同一套。 */
    private fun backKey() {
        Shell.run("input keyevent 4")
        Thread.sleep(1200)
    }

    // =====================================================================
    //  截屏 / 哈希
    // =====================================================================

    /**
     * 整屏指纹（感知哈希）。
     *
     * ── 用途 ──
     *   ① 判断「已经滑到底了」：滑一屏之后整屏哈希没变 = 列表不动了；
     *   ② 判断「已经回到顶部」。
     *
     * @return null = 截屏失败（调用方必须把「拿不到指纹」当成「不知道」，
     *         不能当成「到底了」，否则会漏扫整屏）
     */
    override fun screenFingerprint(): String? {
        val bmp = Portrait.screenshotBitmap() ?: return null
        return try {
            val h = FaceScore.aHash(bmp, 16)
            if (h.isEmpty()) null else h
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    /** 按屏幕坐标裁一块出来（越界自动夹住）；失败 null */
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
     * 一张卡片的身份指纹：取脸部区域的感知哈希。
     *
     * ★ 为什么只哈希脸部区域而不是整张卡：卡片顶部的「1小时前在线」角标、
     *   在线状态图标会**自己变**，整卡哈希跟着变 → 同一个人被当成新人反复打分；
     *   也可能反过来把「角标恰好没变」的两个人算成一个人。脸部区域只有照片，
     *   稳定得多。区域用 [FaceScore.faceZone]（宽 13%-87%、高 10%-58%）。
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

    /**
     * 单独现截一屏，算某张卡的身份指纹（[unlike] 前后验证用）。
     *
     * 不复用之前的 Bitmap：那张图是**长按之前**的，如果列表在中间重排过，
     * 用旧图比出来的「消失」是假的。宁可多花一次截屏（约 1.5s）。
     *
     * ★ 2026-11-28：这里返回空串现在有明确含义 ——「**没截到新图**」
     *   （[Portrait.screenshotBytes] 已经有唯一文件名 + mtime 新鲜度校验 + 3 次重试），
     *   调用方 [unlike] 会因此直接返回 false（复核异常），不会再「没核验也报成功」。
     */
    private fun freshHashOf(c: LikeCard): String {
        val bmp = Portrait.screenshotBitmap() ?: return ""
        return try {
            cardHash(bmp, c)
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    /** 两个指纹是不是「同一张图」（容忍 [VERIFY_HASH_MAX] 位抖动） */
    private fun sameImage(a: String, b: String): Boolean =
        a.isNotEmpty() && b.isNotEmpty() && FaceScore.hamming(a, b) <= VERIFY_HASH_MAX

    // =====================================================================
    //  导航
    // =====================================================================

    /** 拉起青藤并等它真的到前台（照 IvyBot.ensureMomentTab 的做法：monkey，最多 3 次） */
    private fun bringToFront(): String? {
        if (Ui.isForeground(PKG)) {
            Ui.waitFocusReady(6000)
            return null
        }
        var attempts = 0
        while (attempts < 3 && !Ui.isForeground(PKG)) {
            attempts++
            // ★ 不能用 `am start -n`：MainActivity 没有 exported=true，
            //   Android 16 的 shell 直接拉起会报 SecurityException（真机实测）。
            //   monkey 走 launcher intent，不受这个限制。
            Shell.run("monkey -p $PKG -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1")
            var waited = 0
            while (waited < 8 && !Ui.isForeground(PKG)) {
                Thread.sleep(1000)
                waited++
            }
        }
        if (!Ui.isForeground(PKG)) {
            return "拉不起青藤之恋（monkey 试了 $attempts 次，前台仍是 ${Ui.currentPackage()}）"
        }
        Thread.sleep(2500)
        Ui.waitFocusReady(6000)
        return null
    }

    /** 底部「我的」tab */
    private fun profileTab(ns: List<UiNode>): UiNode? {
        val bottom = Screen.py(0.85)
        return ns.firstOrNull { it.rid == RID_BOTTOM_PROFILE && it.y1 >= bottom }
            ?: ns.firstOrNull { it.rid == RID_BOTTOM_PROFILE }
    }

    /** 页面上「我喜欢的」区块（`i_like`，里面是 `num` 数量 + `title` 文字） */
    private fun likeBlock(ns: List<UiNode>): UiNode? =
        ns.filter { it.rid == RID_LIKE_BLOCK }.maxByOrNull { it.w.toLong() * it.h }

    /** 顶部「喜欢」tab（必须压在列表上方，避免点到卡片标签里的「喜欢」二字） */
    private fun likeTab(ns: List<UiNode>): UiNode? {
        val rvTop = ns.filter { it.rid == RID_RECYCLER }.minOfOrNull { it.y1 } ?: Screen.py(0.30)
        return ns.filter { it.text.trim() == TAB_LIKE && it.y2 <= rvTop + 4 }
            .minByOrNull { it.y1 }
    }

    /**
     * 「喜欢我的」页面的特征 id 集合（**反向**判据用）。
     *
     * 目标页**一定没有**这两个：`data_content_rv` 是「喜欢我的」的列表容器，
     * `like_state_text_tv` 是它卡片上的「已喜欢」。11 个目标页 dump 里 100% 不出现，
     * 3 个「喜欢我的」dump 里 100% 出现。
     */
    private fun isNotMyLikePage(ids: Set<String>): Boolean =
        RID_NOT_MYLIKE in ids || RID_NOT_MYLIKE_TEXT in ids

    /**
     * 节点特征判据：现在是不是**「我喜欢的」两列网格**。
     *
     * ★★ 2026-11-28 重写（审查「阻断-1」，这是最危险的一条）★★
     *
     * ── 原来的 bug ──
     *   `inMyLike()` 第一条是「看到 `like_item_image_view` 就返回 true」，
     *   **而「喜欢我的」页面用的是同一个卡片 rid**。于是：
     *     点歪到「喜欢我的」→ 立刻判「在目标页」→ `settleOnLikeTab()` 里
     *     `likeTab()` 找不到精确文字「喜欢」（那页写的是「喜欢我的」）→
     *     不纠正 → 仍然判 true → 返回成功 → 把它那 6 张卡当成「我喜欢的」读。
     *   那页**没有**相互喜欢标记 → `mutual` 恒 false → 「相互喜欢一律不动」
     *   这条业务规则在这条路径上完全失效 → 在错的列表上长按取消喜欢（不可逆）。
     *
     * ── 现在的判据（离线在 14 个含卡片的 dump 上验过：旧规则 11/14，新规则 14/14）──
     *   在「我喜欢的」页  ⇔  有 like_item_image_view
     *                     ∧  有 my_like_gradient
     *                     ∧ ¬有 data_content_rv
     *                     ∧ ¬有 like_state_text_tv
     *   两组独立特征做「与」：任一侧 App 改版失效时另一侧还能兜底。
     *
     * @param ns 已经按 `pkg == com.wepie.ivy` 过滤过的节点（规矩 ①）
     */
    private fun isMyLikeGrid(ns: List<UiNode>): Boolean {
        val ids = ns.mapNotNull { it.rid.takeIf { r -> r.isNotEmpty() } }.toSet()
        if (RID_CARD_IMAGE !in ids) return false
        if (RID_GRADIENT !in ids) return false
        if (isNotMyLikePage(ids)) return false
        return true
    }

    /**
     * 现在是不是在「我喜欢的」列表页。
     *
     * ★★ 2026-11-28 重写（审查「阻断-1」，这是最危险的一条）★★
     *
     * ── 原来的 bug ──
     *   `inMyLike()` 第一条是「看到 `like_item_image_view` 就返回 true」，
     *   **而「喜欢我的」页面用的是同一个卡片 rid**。于是：
     *     点歪到「喜欢我的」→ 立刻判「在目标页」→ `settleOnLikeTab()` 里
     *     `likeTab()` 找不到精确文字「喜欢」（那页写的是「喜欢我的」）→
     *     不纠正 → 仍然判 true → 返回成功 → 把它那 6 张卡当成「我喜欢的」读。
     *   那页**没有**相互喜欢标记 → `mutual` 恒 false → 「相互喜欢一律不动」
     *   这条业务规则在这条路径上完全失效 → 在错的列表上长按取消喜欢（不可逆）。
     *
     * ── 现在的判据：**只有** [isMyLikeGrid] 那一条（两个正条件 + 两个反条件）──
     *   离线在 14 个含卡片的 dump 上验过：旧规则 11/14（3 个假阳性全是「喜欢我的」），
     *   新规则 **14/14**。在其余 30 个 dump 上一次都不误触发。
     *
     * ── 为什么**不**把焦点当成第二条 OR 分支 ──
     *   规格说「`mCurrentFocus` 含 `MyLikeActivityV2` 可以作为辅助信号，
     *   但长按弹出菜单时焦点会变，不能作为唯一依据」。
     *   反过来也成立：**不能**把焦点当成「即使节点不像也算在目标页」的放行条件 ——
     *   那就等于给假阳性开了一个新口子（「喜欢我的」页同样是个 MyLike 系 Activity 时
     *   就会直接放行）。
     *   所以这里只用焦点**做诊断日志**：节点不像时把焦点打出来，方便真机排查。
     *   宁可判「不在目标页」导致本轮中止（漏删），也不能认错页面（错删）。
     */
    private fun inMyLike(ns: List<UiNode>): Boolean {
        if (isMyLikeGrid(ns)) return true
        val act = Ui.currentActivity()
        val hasCard = ns.any { it.rid == RID_CARD_IMAGE }
        if (hasCard) {
            // 有卡片但四条件不成立 —— 最可能是「喜欢我的」页。这条日志很重要：
            // 它是「为什么本轮中止」的唯一线索，别删。
            val ids = ns.mapNotNull { it.rid.takeIf { r -> r.isNotEmpty() } }.toSet()
            android.util.Log.w(
                "SoulMate",
                "IvyLikes.inMyLike: 有卡片但判据不全（focus=$act, " +
                    "gradient=${RID_GRADIENT in ids}, " +
                    "dataRv=${RID_NOT_MYLIKE in ids}, " +
                    "stateTv=${RID_NOT_MYLIKE_TEXT in ids}）→ 判为不在目标页"
            )
        }
        return false
    }

    /**
     * 确认进了列表并把 tab 归位到「喜欢」；成功 null，否则返回原因。
     *
     * ★ 2026-11-28（审查「阻断-1」第 3 点）：`likeTab() == null` 时**必须报错返回**，
     *   不能当成「已经在正确的 tab」。原来的写法是「找不到就跳过点击」然后
     *   直接 `poll { inMyLike }` —— 在「喜欢我的」页上那个 poll 会因为旧判据
     *   立刻返回 true，等于**静默接受了错的页面**。
     *   现在找不到「喜欢」tab 就说明这一页不是我们要的那一页，直接失败，
     *   让上层（[enterLikeList] / 引擎）决定重试或中止本轮。
     */
    private fun settleOnLikeTab(): String? {
        val ns = snap()
        val tab = likeTab(ns)
            ?: return abort(
                "进到的不是「我喜欢的」页（找不到「$TAB_LIKE」tab，" +
                    "当前 ${Ui.currentActivity()}，读到 ${ns.size} 个节点）"
            )
        Ui.tap(tab.cx, tab.cy)
        Thread.sleep(1600)   // 切 tab 会重新拉一次列表，等它渲染
        val ok = poll(tries = 6, gapMs = 600) { n -> if (inMyLike(n)) n else null }
        return if (ok != null) {
            clearAbort()
            null
        } else {
            abort("进了喜欢页但列表没渲染出来（当前 ${Ui.currentActivity()}）")
        }
    }

    /**
     * 进「我喜欢的」列表。
     *
     * 流程：拉前台 → 底部「我的」→ 页面里的 `i_like` 区块 → 确认进了 MyLikeActivityV2
     * → 确认停在「喜欢」tab。
     *
     * @return null = 成功；否则是需要**人介入**的原因（文案直接可以给用户看）
     */
    override fun enterLikeList(): String? {
        // ★ 2026-11-28 复核「②」：下面三个**直接失败**的返回点也补 abort()。
        //   原来它们只返回原因串，[abortReason] 会留着上一次的旧值 ——
        //   引擎虽然用返回值兜住了日志，但 lastAbortReason 与实际状态不一致
        //   （真机排查时会被旧原因误导）。现在两条通道说的永远是同一件事。
        bringToFront()?.let { return abort(it) }
        // 竖屏是硬前提：所有坐标都是竖屏量出来的，横屏一律作废
        Env.ensurePortrait()
        // ★ 2026-11-28（审查「次要-3」）：ensurePortrait 会写系统设置（关闭自动旋转），
        //   这个动作本身可能把青藤挤到后面、或者触发了别的前台变化。
        //   所以**之后必须复核青藤确实还在前台** —— 不在就重拉一次，还不行就报错返回。
        //   （原来这里没有任何复核，后面的每一步 tap 都可能点到别的 App 上。）
        if (!Ui.isForeground(PKG)) {
            Ui.waitFocusReady(4000)
            bringToFront()?.let { return abort(it) }
            if (!Ui.isForeground(PKG)) {
                return abort(
                    "锁完竖屏后青藤不在前台（当前 ${Ui.currentPackage()}），本轮中止"
                )
            }
        }

        var tappedProfile = 0
        var scrolled = 0

        repeat(14) {
            val ns = snap()
            if (ns.isEmpty()) {
                Thread.sleep(1200)
                return@repeat
            }

            // ① 已经在喜欢列表：把 tab 归位到「喜欢」就算成功
            if (inMyLike(ns)) return settleOnLikeTab()

            // ② 在「我的」页：点「我喜欢的」区块
            val block = likeBlock(ns)
            if (block != null) {
                Ui.tap(block.cx, block.cy)
                // 区块有时只是滚动定位而不是跳转，所以「没进去」不算错，下一轮接着找
                if (poll(tries = 6, gapMs = 600) { n -> if (inMyLike(n)) n else null } != null) {
                    return settleOnLikeTab()
                }
                Thread.sleep(600)
                return@repeat
            }

            // ③ 底部切到「我的」（最多 3 次；之后转去滚动找区块）
            if (tappedProfile < 3) {
                val tab = profileTab(ns)
                if (tab != null) {
                    Ui.tap(tab.cx, tab.cy)
                    tappedProfile++
                    Thread.sleep(2200)
                    return@repeat
                }
            }

            // ④ 「我喜欢的」区块可能在「我的」页下面一屏：左侧往下滚着找
            if (tappedProfile > 0 && scrolled < 4) {
                swipeUp()
                scrolled++
                return@repeat
            }

            // ⑤ 什么都不认识：退一层再试（可能停在别人的主页/弹窗上）
            backKey()
        }

        return abort(
            "进不到「我喜欢的」列表（当前 ${Ui.currentActivity()}，读到 ${lastNs.size} 个节点）"
        )
    }

    /**
     * 退回青藤主页（清理结束后不管成功失败都要退）。
     *
     * 这是 [LikeListDriver.exit] 的实现：引擎在 finally 里一定会调。
     */
    override fun exit() {
        try {
            repeat(4) {
                if (!Ui.isForeground(PKG)) return
                val act = Ui.currentActivity()
                val ns = snap()
                // 主页 = MainActivity，且没有喜欢列表/原因框的痕迹
                val atHome = act.contains("MainActivity") &&
                    ns.none { it.rid == RID_CARD_IMAGE } &&
                    ns.none { it.text.contains(TXT_REASON_TITLE) }
                if (atHome) return
                backKey()
            }
        } catch (_: Throwable) {
        }
    }

    // =====================================================================
    //  列表读取
    // =====================================================================

    /**
     * 确认当前确实停在「我喜欢的」列表上；不在就自己导航回来。
     *
     * ★★ 2026-11-28 新增（审查「重要-5」／规格 A7）★★
     *
     * ── 为什么必须有这一步 ──
     *   PC 侧 `delete4.py: full_sweep` 每一屏开头都有
     *   `if not nav.in_list(): nav.enter_list()`，App 版**完全没有**。
     *   滑动/长按一旦被系统返回手势吃掉、或者被别的层盖住，下一次 `readCards()`
     *   就返回空 → 引擎直接 `break` 结束这一轮，只留一行「这一屏读不到卡片」。
     *   用户看到的是「跑了一轮只处理了 2 个人就结束了」，以为列表里只有 2 个人
     *   不合格 —— **静默漏删**。
     *
     * ── 重试策略（比 PC 侧更保守）──
     *   `enterLikeList()` 成功一次就够了；失败**再试一次**；两次都失败就返回 false，
     *   由引擎结束本轮（并记日志，不静默）。
     *   ★ 这里**不做更多次重试**：反复导航会在不确定的页面上连点，比少删几个人危险。
     *
     * @return true = 已确认在目标页；false = 两次都没能回来（本轮应当结束）
     */
    private fun ensureOnList(): Boolean {
        if (inMyLike(snap())) {
            clearAbort()
            return true
        }
        android.util.Log.w("SoulMate", "IvyLikes: 不在「我喜欢的」页，尝试重新进入（第 1 次）")
        var lastWhy = ""
        repeat(2) { i ->
            enterLikeList()?.let { why ->
                lastWhy = why
                android.util.Log.w("SoulMate", "IvyLikes: 第 ${i + 1} 次进列表失败：$why")
            }
            if (inMyLike(snap())) {
                android.util.Log.i("SoulMate", "IvyLikes: 第 ${i + 1} 次重新进入成功")
                clearAbort()
                return true
            }
        }
        abort(
            "两次都没能确认停在「我喜欢的」页" +
                (if (lastWhy.isNotEmpty()) "（最后一次原因：$lastWhy）"
                else "（页面判据不成立，当前 ${Ui.currentActivity()}）")
        )
        return false
    }

    /**
     * 读当前屏的卡片（两列，按 (y1, x1) 排序）。
     *
     * 卡片锚是 `like_item_image_view`；卡内的文字/相互喜欢图标按
     * 「纵向中心落在 `[卡片顶, 卡片顶 + 733]`、横向中心落在卡片主图矩形内」归属
     * —— **不按「这一行到下一行」切**：两列并排，按行切会把左右两张卡的文字混在一起。
     * 也**不写死列坐标**：一律以当次 dump 的卡片矩形为准。
     *
     * ★ 只有**完整可见**的卡片会返回（见 [fullyVisible]）：长按半张卡很可能
     *   按在隔壁那张卡上，那是错删（不可逆）。
     *
     * ★ 2026-11-28：进来先 [ensureOnList] 复核页面（A7），不在目标页就导航回来；
     *   回不来返回空列表（引擎会结束本轮并记日志，不会静默）。
     */
    override fun readCards(): List<LikeCard> {
        // ★ 先用同一个快照判页面（只 dump 一次）；不在目标页才走 [ensureOnList] 的
        //   导航修复流程（那里会自己 dump）。readCards 被调得非常频繁（每屏、
        //   每次核验都要读），多 dump 一次的代价是每次多 0.4s，不值得。
        var ns = snap()
        if (!inMyLike(ns)) {
            if (!ensureOnList()) return emptyList()
            ns = snap()
        }
        if (ns.isEmpty()) return emptyList()
        val out = ArrayList<LikeCard>(8)
        for (img in ns.filter { it.rid == RID_CARD_IMAGE && it.w > 0 && it.h > 0 }
            .sortedWith(compareBy({ it.y1 }, { it.x1 }))) {
            // 去重：同一张卡偶发 dump 出两个同位置图片（重绘），坐标差 < 30px 算同一个
            val dup = out.any {
                Math.abs(it.y1 - img.y1) < 30 && Math.abs(it.x1 - img.x1) < 30
            }
            if (dup) continue

            // ── 归属：纵向中心在 [top, top+733]，横向中心在主图矩形内 ──
            // ★ 用**中心点**而不是 y1：卡片顶部的图标/文字的 y1 可能略微小于主图 y1
            //   （抗锯齿），用中心点两侧都留了余量；实测三种口径（centerY / top /
            //   centerY+PITCH）在 315 个节点上都是 315/315 正确。
            val inside = ns.filter { n ->
                val cy = (n.y1 + n.y2) / 2
                val cx = (n.x1 + n.x2) / 2
                cx >= img.x1 && cx <= img.x2 &&
                    cy >= img.y1 && cy <= img.y1 + ATTR_BOTTOM_PX
            }
            val labels = inside
                .filter { it.rid == RID_LABEL || it.rid == RID_BEHAVIOR }
                .sortedBy { it.y1 }
                .map { it.text.trim() }
                .filter { it.isNotEmpty() }
            // ── 标签读全了吗（复核「③」）──
            // 归属窗口里**一个文字节点都没有** → 情况未知。
            // 青藤卡片上恒有「23岁 · 同城」这类文字（离线 64 张完整卡 100% 有 label），
            // 一个都没有只可能是节点树没读全。这时「有没有高颜值标签」是未知，
            // 交给引擎跳过（不打分、不取消），别让护栏静默失效。
            val textNodes = inside.filter { it.text.isNotBlank() }
            val labelsReadable = textNodes.isNotEmpty()
            if (!labelsReadable) {
                android.util.Log.w(
                    "SoulMate",
                    "IvyLikes: 卡片 (${
                        img.x1},${img.y1}) 归属窗口内无任何文字节点，" +
                        "判为标签漏读 → 交由引擎跳过（不打分、不取消）"
                )
            }
            // ── 相互喜欢（规格 A10）──
            // 节点树里能直接识别，不需要像素判断：卡片归属范围内存在
            // `my_like_mutual_icon`（content-desc「相互喜欢」，67×67，贴卡片右上角内缩 28px）。
            // rid 读不到时再用 content-desc 兜底（两个都试，任一命中就算）。
            val mutual = inside.any {
                it.rid == RID_MUTUAL || it.desc.trim() == DESC_MUTUAL
            }
            // ── 「高颜值」（规格 A10）──
            // 卡片归属范围内有文字包含「高颜值」的节点 → 跳过、不打分。
            // 引擎那层还有一道 keepLabelKeyword 的检查，这里是**同一事实的第二遍**：
            // 万一引擎的标签列表因为归属算法改动而漏读，这里能兜住。
            val highFace = inside.any { it.text.contains(KEEP_LABEL) }
            if (highFace && !labels.any { it.contains(KEEP_LABEL) }) {
                // 日志/引擎都要看到这条，所以把命中的文字补进 labels
                android.util.Log.i("SoulMate", "IvyLikes: 卡片命中保留词「$KEEP_LABEL」")
            }
            val c = LikeCard(
                x1 = img.x1, y1 = img.y1, x2 = img.x2, y2 = img.y2,
                labels = if (highFace && labels.none { it.contains(KEEP_LABEL) }) {
                    labels + KEEP_LABEL
                } else {
                    labels
                },
                mutual = mutual,
                labelsReadable = labelsReadable,
            )
            if (!fullyVisible(c)) continue
            out.add(c)
        }
        return out
    }

    /**
     * 列表区域的顶边（标题栏下沿 =「喜欢/小纸条」tab 的底 或 recycler_view 的顶）。
     *
     * 读不到就退回屏高 10% —— 这一步只是为了「别把被标题栏盖住一截的卡片当成完整卡片」，
     * 不需要很精确。
     */
    private fun listTop(ns: List<UiNode>): Int {
        val tabBottom = ns.filter {
            (it.text.trim() == TAB_LIKE || it.text.trim() == TAB_PAPER) && it.y1 < Screen.py(0.30)
        }.maxOfOrNull { it.y2 } ?: 0
        val rvTop = ns.filter { it.rid == RID_RECYCLER }.minOfOrNull { it.y1 } ?: 0
        val base = maxOf(tabBottom, rvTop)
        return if (base > 0) base else Screen.py(0.10)
    }

    /** 当前屏卡片高度的中位数（用来识别「被吃掉一截」的卡片） */
    private fun medianCardHeight(ns: List<UiNode>): Int {
        val hs = ns.filter { it.rid == RID_CARD_IMAGE && it.h > 0 }.map { it.h }.sorted()
        if (hs.isEmpty()) return 0
        return hs[hs.size / 2]
    }

    /**
     * 这张卡是不是**完整可见**（只有这样才允许长按）。
     *
     * 三条同时满足：
     *   ① 上边缘在标题栏以下（[listTop]）；
     *   ② 下边缘在屏幕内；
     *   ③ 高度不小于同屏卡片高度中位数的 75%。
     *
     * ★ 为什么要有 ③：`recycler_view` 会把滚到一半的卡片**裁剪到可见范围**，
     *   被裁过的卡片 y1 恰好等于列表顶边 —— 只看 ①② 的话，半张卡和完整卡片
     *   看起来一模一样。用「比同屏兄弟矮很多」来识别它，比按绝对高度可靠
     *   （换机型卡高不一样，但同一屏里所有卡高度是一致的）。
     */
    private fun fullyVisible(c: LikeCard): Boolean {
        if (c.w <= 0 || c.h <= 0) return false
        val ns = lastNs
        val top = if (ns.isEmpty()) Screen.py(0.10) else listTop(ns)
        if (c.y1 < top - 8) return false
        if (c.y2 > Screen.height()) return false
        val med = if (ns.isEmpty()) 0 else medianCardHeight(ns)
        if (med > 0 && c.h < (med * 0.75).toInt()) return false
        return true
    }

    // =====================================================================
    //  滑动
    // =====================================================================

    /**
     * 往下翻一屏（手指从下往上划）。
     *
     * ── 三个参数都是真机调出来的（规矩 ③）──
     *   x = 25% 屏宽：走左列一侧。屏幕正中/右侧偶尔被悬浮层吃掉手势，太靠左
     *                 （< 15%）会撞上系统返回手势区 —— 两种都表现成「列表纹丝不动」。
     *   位移约 0.31 屏高（1368×3192 上约 989px）：一屏差一点点，避免整行被跳过。
     *   时长 380ms：再慢（>500ms）会被当成长按 → 弹出取消菜单（真事故）。
     */
    override fun swipeUp() {
        val x = Screen.px(0.25)
        Ui.swipe(x, Screen.py(0.70), x, Screen.py(0.39), 380)
        Thread.sleep(900)
    }

    /** 往上翻一屏（手指从上往下划，用来回顶部）。参数同上，方向反过来。 */
    private fun swipeDown() {
        val x = Screen.px(0.25)
        Ui.swipe(x, Screen.py(0.35), x, Screen.py(0.66), 380)
        Thread.sleep(900)
    }

    /**
     * 滚到列表顶部。
     *
     * 判据：**向下滑动直到整屏感知哈希连续两次相同**。
     * 这里要求连续两次比较都无变化，避免「滑一下刚好卡在惯性动画里」被误判成到顶。
     *
     * @return true = 确认到顶；false = 滑满 40 次仍不稳定（截屏连续失败也算）
     */
    override fun scrollToTop(maxSwipes: Int): Boolean {
        var prev = screenFingerprint() ?: ""
        var stable = 0
        var missing = 0
        repeat(maxSwipes) {
            swipeDown()
            val cur = screenFingerprint()
            if (cur == null) {
                // 截屏失败不当作「到顶」，最多容忍 3 次连续失败
                missing++
                if (missing >= 3) return false
                return@repeat
            }
            missing = 0
            if (prev.isNotEmpty() && FaceScore.hamming(prev, cur) <= SAME_SCREEN_MAX) {
                stable++
                if (stable >= 2) return true
            } else {
                stable = 0
            }
            prev = cur
        }
        return false
    }

    // =====================================================================
    //  取消喜欢
    // =====================================================================

    /** 原因选择框的「其他」选项（精确匹配文字，排除标题里的「取消喜欢的原因」） */
    private fun otherOption(ns: List<UiNode>): UiNode? =
        ns.filter { it.text.trim() == TXT_OTHER && it.cls == "TextView" }
            .maxByOrNull { it.y1 }          // 标题在上、选项在下 → 取最靠下的
            ?: ns.filter { it.text.trim() == TXT_OTHER }.maxByOrNull { it.y1 }

    /**
     * 弹窗/对话框的根节点（`design_bottom_sheet` 或 `content`）。
     *
     * ★ 2026-11-28 新增（审查「次要-2」／规格 A9）：[cancelNode] 的文字兜底
     *   **只能点弹窗根节点下的按钮**，绝不能点列表页上的按钮。
     *   真机 dump 里：
     *     · 原因框 `q_unlike_confirm`：`design_bottom_sheet` + 底部 `cancel`（文字「取消」）
     *     · 长按菜单 `q_dlg1`：按钮是 `like_item_remove` / `like_item_cancel`
     *       （**没有** `design_bottom_sheet`，是直接铺在卡片上的浮层）
     *   所以这里返回「弹窗矩形」，主判据用 `design_bottom_sheet`，
     *   读不到再退回「列表顶边以下的整块区域」（只用来限定文字兜底的范围）。
     */
    private fun panelRoot(ns: List<UiNode>): UiNode? =
        ns.filter { it.rid == "design_bottom_sheet" || it.rid == "content" }
            .maxByOrNull { it.w.toLong() * it.h }

    /**
     * 原因选择框还开着吗。
     *
     * ── 为什么不能只认「其他」两个字 ──
     *   列表页的其它地方也可能出现「其他」文字（标签、按钮），只要屏幕上有它就会
     *   被误判成「框还开着」→ [unlike] 永远等不到「已关闭」→ 明明成功了却报失败。
     *
     * ── 主判据 / 兜底判据 ──
     *   主判据是**标题**（「取消喜欢的原因」）。
     *   ★ 2026-11-28（审查「次要-1」／规格 A9）：兜底逻辑改成**必须同时满足**：
     *     ① 命中至少 **3 个**已知选项文案；
     *     ② 其中必须**精确**包含「其他」和「取消」两个（`trim() ==`，不是 `contains`）。
     *   原来的兜底是「`hit >= 2` 且用 `contains`」—— `REASON_OPTIONS` 里就有「取消」，
     *   列表页某张卡的 `behavior_label_view` 文字含「取消」再加一个「其他」就会误判，
     *   于是成功的操作被报成失败、或者反复去点「取消」。
     *   ★ 另外：规格明确要求「不能把文字『取消』当成『原因框已打开』」——
     *     所以这里**排除**「只有『取消』命中」的情况：下面要求 `hit` 里必须另有
     *     至少两个**非「取消」**的选项，「取消」只作为**附加**条件（很多弹窗都有取消按钮）。
     */
    private fun reasonBoxOpen(ns: List<UiNode>): Boolean {
        if (ns.any { it.text.contains(TXT_REASON_TITLE) }) return true
        val texts = ns.map { it.text.trim() }.filter { it.isNotEmpty() }
        // 精确命中的选项（不是 contains：contains 会把「取消喜欢的原因」也算成「取消」）
        val exactHits = REASON_OPTIONS.filter { opt -> texts.any { it == opt } }
        val hasOther = exactHits.contains(TXT_OTHER)
        val hasCancel = exactHits.contains(TXT_CANCEL)
        // 「取消」只是弹窗的常见按钮，不能单独作为「原因框开着」的证据
        val nonCancelHits = exactHits.count { it != TXT_CANCEL }
        return hasOther && hasCancel && nonCancelHits >= 3
    }

    /** 卡片菜单还开着吗（`like_item_remove` 在） */
    private fun removeMenuOpen(ns: List<UiNode>): Boolean =
        ns.any { it.rid == RID_REMOVE } || ns.any { it.text.contains("不再喜欢") }

    /**
     * 「取消」按钮（`like_item_cancel`，或**弹窗根节点下**文字为「取消」的节点）。
     *
     * ★ 2026-11-28（审查「次要-2」／规格 A9）：文字兜底**只能点弹窗/对话框根节点下的
     *   按钮**，不能点列表页上的按钮。
     *   真机 dump `q_unlike_confirm` 里底部按钮的 rid 恰好是 `cancel`（不是
     *   `like_item_cancel`），所以文字兜底是必要的；但列表页若出现「取消」文字按钮，
     *   在「有没有面板」判断失误时就会被点到（连点几下可能把列表页也退掉）。
     *   现在：先按 rid 精确找（安全），找不到时**只在该弹窗根节点矩形内**找文字。
     *
     * @param root 弹窗根节点；null 时不做文字兜底（宁可按返回键，也不乱点）
     */
    private fun cancelNode(ns: List<UiNode>, root: UiNode?): UiNode? {
        ns.filter { it.rid == RID_CANCEL }.maxByOrNull { it.y1 }?.let { return it }
        if (root == null) return null
        // 文字兜底：必须落在弹窗根节点矩形内（含边界容差 8px，抗锯齿）
        return ns.filter {
            it.text.trim() == TXT_CANCEL &&
                it.x1 >= root.x1 - 8 && it.x2 <= root.x2 + 8 &&
                it.y1 >= root.y1 - 8 && it.y2 <= root.y2 + 8
        }.maxByOrNull { it.y1 }
    }

    /**
     * 收尾：把可能还开着的菜单/原因框关掉。
     *
     * 顺序是「有点「取消」的节点就先点它 → 还开着才按一次返回」。
     * **不无脑连按返回**：多按一次会把列表页也退掉，后面的卡片全部作废。
     */
    private fun dismissPanels() {
        val ns = snap()
        // ★ 只有确实有东西开着才动手：列表页上也可能有个「取消」文字的按钮，
        //   什么都不开的时候乱点一下可能触发别的筛选/排序，把列表搞乱。
        if (!reasonBoxOpen(ns) && !removeMenuOpen(ns)) return
        val cancel = cancelNode(ns, panelRoot(ns))
        if (cancel != null) {
            Ui.tap(cancel.cx, cancel.cy)
            Thread.sleep(900)
            val after = snap()
            if (!reasonBoxOpen(after) && !removeMenuOpen(after)) return
        }
        val again = snap()
        if (reasonBoxOpen(again) || removeMenuOpen(again)) backKey()
    }

    /**
     * 取消喜欢这张卡片（**不可逆**）。
     *
     * 流程：长按卡片 0.9s（没出菜单就换时长重试）→ 等 `like_item_remove`
     * （「不再喜欢ta」）→ 点它 → 等「其他」选项 → 点「其他」→ 等卡片从本屏消失。
     * 任何一步等不到 → 点「取消」收尾并返回 false（**绝不猜着往下点**）。
     *
     * ★★ 2026-11-28 两处修改 ★★
     *
     * ── ① 长按重试（审查「次要-4」／规格 A9-1）──
     *   PC 侧 `delete4.py: PRESS_VARIANTS` 会**换时长**重试：
     *   900ms → 1300ms → 700ms（先常规，再更长，最后更短 ——
     *   900/1300 覆盖「太短没唤出菜单」和「按到预览」两种失败，
     *   700 覆盖「按太久被系统当成滑动」）。App 版原来只试一次 900ms，
     *   不中就放弃（方向是漏删，安全但低效）。
     *   现在同样依次试 [PRESS_MS_LIST] 里的三个时长，最多 3 次。
     *
     * ── ② 核验不再是「面板关了就算删了」（审查「重要-6」／规格 A8）──
     *   原来 `before.isEmpty()`（截屏失败时）直接 `return closed == true` ——
     *   **完全没验证卡片是否消失**，把「没核验」当成「已删除」。
     *   引擎会把它算成成功 → 消耗 `maxPerRun` 配额、写一条「已取消喜欢」日志，
     *   而人其实还在（不可逆操作必须能复盘，这条落空）。
     *   现在：**没有操作前指纹就直接返回 false**（并收干净面板）。
     *   引擎会把这种情况记成「复核异常」，**不计入成功、不占每次上限的名额**。
     *
     * @return true = 已经确认这张卡片从列表里消失了（操作前有指纹 + 操作后比对通过）
     */
    override fun unlike(card: LikeCard): Boolean {
        val c = card
        if (c.w <= 0 || c.h <= 0) return false

        // ★ 动手之前再确认一次页面（A1/A7）：不在「我喜欢的」页就一步都不许走。
        //   长按是不可逆链路的起点，认错页面 = 在错的列表上取消喜欢。
        if (!ensureOnList()) {
            abort("unlike 前确认页面失败：" + lastAbortReason())
            return false
        }

        // 先记住「这张卡长什么样」，成功后用它验证真的消失了
        // （比坐标可靠：取消一个人之后整列卡片会往上挪，坐标必变）
        val before = freshHashOf(c)
        if (before.isEmpty()) {
            // ★★ 没有基准指纹 = 核验无从下手，**直接算失败**（绝不返回 true）。
            //   常见原因：截屏失败（[Portrait.screenshotBytes] 三次都没拿到新帧）。
            //   引擎会把这条记成「复核异常」，不占每次上限的名额。
            abort("拿不到操作前指纹（截屏失败），本次不尝试取消：${c.brief()}")
            return false
        }

        // ── ① 长按（换时长重试，A9-1）──
        // ★ 长按点用 [holdPoint]：卡片中心略往下（x 列中心、y 约 55% 卡高），
        //   避开顶部的「N小时前在线」/相互喜欢图标和底部的渐变+角标 ——
        //   落在那些节点上可能触发别的东西（比如打开主页），那是完全不同的动作。
        val (hx, hy) = holdPoint(c)
        var remove: UiNode? = null
        for (ms in PRESS_MS_LIST) {
            Ui.longPress(hx, hy, ms)
            remove = poll(tries = 5, gapMs = 400) { ns ->
                ns.filter { it.rid == RID_REMOVE }.maxByOrNull { it.y1 }
                    ?: ns.firstOrNull { it.text.contains("不再喜欢") }
            }
            if (remove != null) break
            // 长按可能被吞掉，也可能误触出别的东西；先收干净再换时长重试
            android.util.Log.i("SoulMate", "IvyLikes.unlike: 长按 ${ms}ms 没唤出菜单，换时长重试")
            dismissPanels()
            // 长按可能把列表页退掉了（系统返回手势），下一轮之前确认还在
            if (!ensureOnList()) {
                return false
            }
        }
        if (remove == null) {
            // 三次长按都没唤出菜单：算「没做到」，不算异常；
            // 收尾时只在面板真的开着时才动（dismissPanels 内部自己会先检查）。
            dismissPanels()
            abort("长按 ${PRESS_MS_LIST.joinToString("/")}ms 都没唤出取消菜单：${c.brief()}")
            return false
        }

        Ui.tap(remove.cx, remove.cy)

        // ② 等原因框的「其他」
        val other = poll(tries = 8, gapMs = 400) { ns -> otherOption(ns) }
        if (other == null) {
            // 菜单点开了但原因框没出来：必须收干净，否则下一张卡的长按会落在菜单上
            dismissPanels()
            abort("点了「不再喜欢」但原因框没出「其他」：${c.brief()}")
            return false
        }

        Ui.tap(other.cx, other.cy)

        // ③ 确认卡片消失：本屏任何一张卡的指纹都不再等于 before
        //   ★ A8 的核心：只有「确实比到了卡片」且「最近距离 > GONE_DIST_MAX(10)」
        //     才算取消成功。截图失败 / 一张卡都没读到 / 距离不够近 → 一律 false。
        val gone = poll(tries = 8, gapMs = 500) { ns ->
            if (reasonBoxOpen(ns) || removeMenuOpen(ns)) {
                null                      // 面板还没关，先别判
            } else {
                when (verifyGone(before)) {
                    VerifyVerdict.GONE -> true
                    VerifyVerdict.STILL_THERE, VerifyVerdict.UNKNOWN -> null
                }
            }
        }
        if (gone != true) {
            // ★ 这里**不点「取消」**：卡片其实可能已经删掉了，只是哈希没对上（模型抖动、
            //   列表还在滑动）。这时去点「取消」是点空气，甚至可能点到邻卡的按钮。
            //   什么都不做最安全：下一屏重新读卡片时自然会看到最新状态。
            abort("没能确认卡片消失（复核异常，不算成功）：${c.brief()}")
            return false
        }
        clearAbort()
        return true
    }

    /** [verifyGone] 的三种结论 */
    private enum class VerifyVerdict { GONE, STILL_THERE, UNKNOWN }

    /**
     * 长按的目标点（相对卡片主图矩形，见 [HOLD_AT_RX] / [HOLD_AT_RY]）。
     *
     * 卡片容器是个无 rid 的 clickable ViewGroup，bounds 与主图完全重合，
     * 所以点在主图内的这个位置就等于点在卡片上。
     */
    private fun holdPoint(c: LikeCard): Pair<Int, Int> {
        val x = c.x1 + (c.w * HOLD_AT_RX).toInt()
        val y = c.y1 + (c.h * HOLD_AT_RY).toInt()
        return Pair(x, y)
    }

    /**
     * 现截一屏，判断指纹为 [before] 的那张卡还在不在。
     *
     * ★ 2026-11-28 新增（规格 A8）：这一步就是「核验」本身，规则必须严格：
     *   · 截图失败 → **UNKNOWN**（不能说「已消失」）；
     *   · 这一屏一张卡都没读到 → **UNKNOWN**（列表可能还在重排，也可能 dump 失败，
     *     两种都不能当成「已删除」）；
     *   · 目标卡片与**所有**卡片的最近距离 **> GONE_DIST_MAX(10)** → GONE；
     *   · 有一张卡的距离 ≤ 10 → STILL_THERE。
     *
     * ── 为什么阈值是 10，而不是驱动内部的 6 ──
     *   规格给的判定是「目标卡片的脸部哈希与操作后所有卡片的最近距离 > 10」。
     *   注意这里是**核验**（要证明「不在了」），用松一点的 10 意味着
     *   「只要还有一张卡跟它足够像（≤10），就当作还在」——
     *   这是**保守方向**（宁可报「没做到」，也不能瞎报成功）。
     *   驱动内部用来判「同一张卡」的 [VERIFY_HASH_MAX] 是 6（更严），
     *   两者用途不同，不要合并。
     */
    private fun verifyGone(before: String): VerifyVerdict {
        // ★ 顺序：**先读卡片（dump），再截屏**（和引擎主循环同一条规矩）。
        //   反过来会让像素比坐标晚约 1.5 秒，列表刚好在这段时间重排就会
        //   「拿新坐标裁旧画面」→ 核验结论失真。
        val cards = readCards()
        if (cards.isEmpty()) return VerifyVerdict.UNKNOWN
        val bmp = Portrait.screenshotBitmap() ?: return VerifyVerdict.UNKNOWN
        return try {
            var best = Int.MAX_VALUE
            var compared = 0
            for (card in cards) {
                val h = cardHash(bmp, card)
                if (h.isEmpty()) continue          // 这张卡裁不出来，跳过（不算比到）
                compared++
                val d = FaceScore.hamming(h, before)
                if (d < best) best = d
            }
            // ★ 一张都没比到 = 没核验，不能说「已消失」
            if (compared == 0) return VerifyVerdict.UNKNOWN
            if (best > GONE_DIST_MAX) VerifyVerdict.GONE else VerifyVerdict.STILL_THERE
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }
}
