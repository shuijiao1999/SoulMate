package com.love.soulmate.ivy

import com.love.soulmate.core.UiNode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [IvyBot.isOnMomentFeed] 的纯 JVM 用例（★ F2，2026-11-28）。
 *
 * 只喂 `List<UiNode>`、只看布尔值：不连手机、不 dump、不点、不睡。
 *
 * ── 为什么要这条判据 ──
 *   旧的就位条件只有 `moment_rv 在 && (segTapped || 分段不存在)`。
 *   分段 rid 变了的 ROM 上 `segTapped` 恒 false、`segVisible` 也恒 false，
 *   括号里恒真 → **任何带 moment_rv 的页面**（寻觅/推荐/别人的动态流）
 *   都被判成「已到村口」，然后在这一屏上挑帖子评。
 *   评错 feed 不报错，只会安静地评错人。
 *
 * 所以三条与（rv 唯一 + 底部 tab + 顶部分段）每一条都要单独有用例，
 * 任何一条被放宽，这里必须红。
 */
class IvyMomentFeedTest {

    // ---------- 构造小工具 ----------

    private fun node(
        rid: String,
        text: String = "",
        desc: String = "",
        y1: Int = 100,
        y2: Int = 300,
        x1: Int = 0,
        x2: Int = 200,
    ) = UiNode(
        x1 = x1, y1 = y1, x2 = x2, y2 = y2,
        text = text,
        rid = rid,
        cls = "TextView",
        clickable = false,
        desc = desc,
    )

    /** 一个「正常村口页」的骨架：列表 + 底部 tab + 三段分段 */
    private fun fullFeed() = listOf(
        node("follow_tab", y1 = 120, y2 = 260),
        node("one_city_tab", y1 = 120, y2 = 260),
        node("recommend_tab", y1 = 120, y2 = 260),
        node("moment_rv", y1 = 300, y2 = 2200),
        node("bottom_moment_tab", y1 = 2360, y2 = 2400),
    )

    // ---------- ① 全满足 → true ----------

    @Test
    fun `all three conditions met yields true`() {
        assertTrue(IvyBot.isOnMomentFeed(fullFeed(), segTapped = false))
    }

    @Test
    fun `segTapped state does not change the verdict`() {
        // segTapped 只是调用方的轮询状态，不该放宽/收紧判据
        assertTrue(IvyBot.isOnMomentFeed(fullFeed(), segTapped = true))
        // ★ 但点和判据是两件事：没有分段文本时，点过了也不算就位
        val noSeg = fullFeed().filter { it.rid != "follow_tab" && it.rid != "one_city_tab" && it.rid != "recommend_tab" }
        assertFalse(IvyBot.isOnMomentFeed(noSeg, segTapped = true))
    }

    // ---------- ② 无 moment_rv → false ----------

    @Test
    fun `no moment_rv yields false`() {
        val ns = fullFeed().filter { it.rid != "moment_rv" }
        assertFalse(IvyBot.isOnMomentFeed(ns, segTapped = false))
        assertFalse(IvyBot.isOnMomentFeed(ns, segTapped = true))
    }

    @Test
    fun `two moment_rv nodes yield false`() {
        // 两个 rv = 转场中/叠层，空间关系不可信，这时的坐标不能用来切条目
        val ns = fullFeed() + node("moment_rv", y1 = 320, y2 = 2100)
        assertFalse(IvyBot.isOnMomentFeed(ns, segTapped = false))
        assertFalse(IvyBot.isOnMomentFeed(ns, segTapped = true))
    }

    // ---------- ③ 无 bottom_moment_tab → false ----------

    @Test
    fun `no bottom moment tab yields false`() {
        // ★ 这条堵的就是「寻觅/推荐/我的」这些二级 feed：
        //   它们也有 moment_rv，但没有底部村口 tab
        val ns = fullFeed().filter { it.rid != "bottom_moment_tab" }
        assertFalse(IvyBot.isOnMomentFeed(ns, segTapped = false))
        assertFalse(IvyBot.isOnMomentFeed(ns, segTapped = true))
    }

    // ---------- ④ 无分段、也无 ivy_tab 文字 → false ----------

    @Test
    fun `no segment node and no tab label yields false`() {
        val ns = fullFeed().filter {
            it.rid != "follow_tab" && it.rid != "one_city_tab" && it.rid != "recommend_tab"
        }
        assertFalse(IvyBot.isOnMomentFeed(ns, segTapped = false))
    }

    @Test
    fun `ivy_tab with unrelated text is not accepted`() {
        val ns = fullFeed().filter {
            it.rid != "follow_tab" && it.rid != "one_city_tab" && it.rid != "recommend_tab"
        } + node("ivy_tab", text = "消息")
        assertFalse(IvyBot.isOnMomentFeed(ns, segTapped = false))
    }

    // ---------- ⑤ rid 变了，靠 ivy_tab 文字认页面身份 ----------

    @Test
    fun `ivy_tab labelled city is accepted when rid changed`() {
        // 平板实测场景：分段 rid 全变，只剩 ivy_tab 的文字还能认
        val ns = fullFeed().filter {
            it.rid != "follow_tab" && it.rid != "one_city_tab" && it.rid != "recommend_tab"
        } + node("ivy_tab", text = "同城")
        assertTrue(IvyBot.isOnMomentFeed(ns, segTapped = false))
    }

    @Test
    fun `ivy_tab labelled follow or discover is accepted too`() {
        val base = fullFeed().filter {
            it.rid != "follow_tab" && it.rid != "one_city_tab" && it.rid != "recommend_tab"
        }
        assertTrue(IvyBot.isOnMomentFeed(base + node("ivy_tab", text = "关注"), false))
        assertTrue(IvyBot.isOnMomentFeed(base + node("ivy_tab", text = "发现"), false))
    }

    @Test
    fun `ivy_tab label match tolerates surrounding spaces and extra glyphs`() {
        // 真机 dump 常带装饰（「同城 · 上海」「 发现 」）
        val base = fullFeed().filter {
            it.rid != "follow_tab" && it.rid != "one_city_tab" && it.rid != "recommend_tab"
        }
        assertTrue(IvyBot.isOnMomentFeed(base + node("ivy_tab", text = " 同城 · 上海 "), false))
        assertTrue(IvyBot.isOnMomentFeed(base + node("ivy_tab", text = "发现 "), false))
    }

    // ---------- ⑥ 空树 / 只有无关节点 ----------

    @Test
    fun `empty tree yields false`() {
        assertFalse(IvyBot.isOnMomentFeed(emptyList(), segTapped = false))
        assertFalse(IvyBot.isOnMomentFeed(emptyList(), segTapped = true))
    }

    @Test
    fun `detail page nodes yield false`() {
        // 帖子详情页：有 back/edit_hint/comment_rv，没有 moment_rv —— 绝不算就位
        val detail = listOf(
            node("back", y1 = 40, y2 = 120),
            node("nickname", text = "明月"),
            node("content", text = "今天天气不错"),
            node("comment_title", text = "评论 1"),
            node("comment_rv", y1 = 800, y2 = 2200),
            node("edit_hint", text = "走心，说点好听的…"),
        )
        assertFalse(IvyBot.isOnMomentFeed(detail, segTapped = false))
    }

    // ---------- ⑦ 纯函数性 ----------

    @Test
    fun `isOnMomentFeed is pure and repeatable`() {
        val ns = fullFeed()
        val a = IvyBot.isOnMomentFeed(ns, segTapped = false)
        val b = IvyBot.isOnMomentFeed(ns, segTapped = false)
        assertTrue(a)
        assertTrue(b)
        // 输入列表没被改动（没有就地排序/清空这类副作用）
        assertTrue(ns.isNotEmpty())
        assertTrue(IvyBot.isOnMomentFeed(ns, segTapped = false))
    }

    // ---------- ⑧ 假 Moment：head_icon 可见高度阈值（★ F5，2026-11-28）----------
    //
    // 平板真机实测（takeover-tmp/ui-notes/青藤村口-平板.md §6 补充 3）：
    //   row[2] 被底部 tab 栏切到只剩 3px，但仍 dump 出
    //     head_icon [48,2175][174,2178]   ← h = 3
    //     nickname  [198,2175][288,2178]  ← text 非空
    //   旧判据 `w > 0 && h > 0` 放行它 → 产出一条 commentBounds 全 0 的假 Moment
    //   → openMoment 点 (0,0)。
    //
    // 阈值是**绝对像素** 30px（不用比例）：
    //   完整头像实测 126px（两台机器都是，dp 排的），残片 3px，30px 两边都有 ≥4 倍余量。

    /** 构造一个 head_icon 节点：宽度固定 126，高度由参数决定 */
    private fun head(y1: Int, h: Int, y2Override: Int? = null) = UiNode(
        x1 = 48, y1 = y1, x2 = 174, y2 = y2Override ?: (y1 + h),
        text = "",
        rid = "head_icon",
        cls = "ImageView",
        clickable = false,
        desc = "",
    )

    @Test
    fun `head icon cut to 3px by the bottom tab bar is not usable`() {
        // 平板真机那一帧的原样坐标
        assertFalse(IvyBot.headUsable(head(y1 = 2175, h = 3)))
    }

    @Test
    fun `head icon exactly at the 30px threshold is still usable`() {
        // 边界取「包含」：阈值写成 h >= 30，正好 30 的放行
        assertTrue(IvyBot.headUsable(head(y1 = 2175, h = 30)))
        // 29 就必须丢
        assertFalse(IvyBot.headUsable(head(y1 = 2175, h = 29)))
    }

    @Test
    fun `head icon with zero height is not usable`() {
        assertFalse(IvyBot.headUsable(head(y1 = 2175, h = 0)))
    }

    @Test
    fun `head icon with reversed bounds is not usable`() {
        // y2 < y1 = dump 异常，不是一条真的行（h 算出来是负数）
        assertFalse(IvyBot.headUsable(head(y1 = 900, h = 0, y2Override = 880)))
        // y2 == y1 同样不可用
        assertFalse(IvyBot.headUsable(head(y1 = 900, h = 0, y2Override = 900)))
    }

    @Test
    fun `normal 126px head icon is usable`() {
        // 平板/魅族实测的完整头像高度
        assertTrue(IvyBot.headUsable(head(y1 = 836, h = 126)))
    }

    @Test
    fun `head icon with zero width is not usable`() {
        val n = UiNode(
            x1 = 48, y1 = 836, x2 = 48, y2 = 962,
            text = "", rid = "head_icon", cls = "ImageView",
            clickable = false, desc = "",
        )
        assertFalse(IvyBot.headUsable(n))
    }

    // ---------- ⑨ 评论按钮矩形可用性（同一条假 Moment 的第二个判据）----------

    @Test
    fun `all zero comment bounds are not usable`() {
        // 假 Moment 的典型形态：commentBounds = intArrayOf(0,0,0,0)
        assertFalse(IvyBot.boundsUsable(intArrayOf(0, 0, 0, 0)))
    }

    @Test
    fun `reversed or degenerate comment bounds are not usable`() {
        assertFalse(IvyBot.boundsUsable(intArrayOf(700, 2000, 600, 1900)))  // 反向
        assertFalse(IvyBot.boundsUsable(intArrayOf(600, 2000, 700, 2000)))  // 高 0
        assertFalse(IvyBot.boundsUsable(intArrayOf(600, 2000, 600, 2083)))  // 宽 0
        assertFalse(IvyBot.boundsUsable(IntArray(0)))                        // 空数组
    }

    @Test
    fun `real comment click rect is usable`() {
        // 平板实测 comment_click [597,1981][771,2083]
        assertTrue(IvyBot.boundsUsable(intArrayOf(597, 1981, 771, 2083)))
    }

    // ---------- ⑩ 点击目标回退：评论按钮不可用 → 用**正文中心**（★ F10，2026-11-29）----------
    //
    // 真机现象（同城 feed 第 4–6 屏）：
    //   `parseMoments: «月月月» 的评论按钮矩形不可用（[0, 0, 0, 0]），丢弃`
    //   同一帧里 head_icon / nickname / content 全都读到了。
    //   根因**不是 rid 改名**（平板/魅族 5.64.x 都还有 comment_click），
    //   而是 moment_ops（comment_click 的父容器）被 rv 底边裁掉/还在 prefetch，
    //   u2 dump 跳过它 → band 里没有 comment_click → commentBounds 落成 IntArray(4)。
    //
    //   ★ F10 根因修正：F9 曾把兜底设成「头像中心」，但点头像/昵称进的是
    //   `UserDetailActivityV2`（**她的主页**），不是帖子详情页 ——
    //   6 轮 12 次复现。头像是「进主页」的语义，**彻底不作为候选**；
    //   兜底改正文中心：正文点在 item 内部，tap 向上派发到 clickable=true 的
    //   item 根 → 详情页。

    /** 平板实测的正文矩形 [48,1100][1030,1250]（整行宽，中心 = (539, 1175)） */
    private val realContent = intArrayOf(48, 1100, 1030, 1250)

    /** 平板实测的完整头像 [48,836][174,962]（126px）—— F10 起**不再**是点击目标 */
    private val realHead = intArrayOf(48, 836, 174, 962)

    @Test
    fun `zero comment bounds falls back to the content centre`() {
        val t = IvyBot.pickClickTarget(intArrayOf(0, 0, 0, 0), realContent)
        // 正文中心 = ((48+1030)/2, (1100+1250)/2) = (539, 1175)
        assertTrue(t != null)
        assertTrue(t!!.contentEquals(intArrayOf(539, 1175, 540, 1176)))
        // 回退目标自己必须是「可点的」，否则 openMoment 还是会拒
        assertTrue(IvyBot.boundsUsable(t))
    }

    @Test
    fun `null comment bounds also falls back to the content centre`() {
        val t = IvyBot.pickClickTarget(null, realContent)
        assertTrue(t != null)
        assertTrue(t!!.contentEquals(intArrayOf(539, 1175, 540, 1176)))
    }

    @Test
    fun `usable comment bounds wins over the content centre`() {
        // 评论按钮正常时必须原样用它 —— 它才是进详情的正门
        val comment = intArrayOf(597, 1981, 771, 2083)
        val t = IvyBot.pickClickTarget(comment, realContent)
        assertTrue(t != null)
        assertTrue(t!!.contentEquals(comment))
        assertFalse(t.contentEquals(intArrayOf(539, 1175, 540, 1176)))
    }

    @Test
    fun `both unusable yields null so the row is dropped`() {
        // 真·假条目：评论按钮全 0 + 正文也不可用 → 必须丢
        assertTrue(IvyBot.pickClickTarget(intArrayOf(0, 0, 0, 0), intArrayOf(0, 0, 0, 0)) == null)
        assertTrue(IvyBot.pickClickTarget(intArrayOf(0, 0, 0, 0), null) == null)
        assertTrue(IvyBot.pickClickTarget(null, null) == null)
        assertTrue(IvyBot.pickClickTarget(null, intArrayOf(0, 0, 0, 0)) == null)
    }

    @Test
    fun `reversed or degenerate content bounds cannot be a click target`() {
        // 反向 / 高 0 / 宽 0 的正文都不算可点
        assertTrue(IvyBot.pickClickTarget(null, intArrayOf(48, 1250, 1030, 1100)) == null)  // 反向
        assertTrue(IvyBot.pickClickTarget(null, intArrayOf(48, 1100, 1030, 1100)) == null)  // 高 0
        assertTrue(IvyBot.pickClickTarget(null, intArrayOf(48, 1100, 48, 1250)) == null)     // 宽 0
    }

    @Test
    fun `all zero content bounds falls back to null`() {
        // content 全 0（这条没有正文节点）= 无可用矩形
        assertTrue(IvyBot.pickClickTarget(null, intArrayOf(0, 0, 0, 0)) == null)
        assertTrue(IvyBot.pickClickTarget(intArrayOf(0, 0, 0, 0), intArrayOf(0, 0, 0, 0)) == null)
    }

    @Test
    fun `fallback target centre equals the content centre of the row`() {
        // 不同的真实正文矩形：回退点必须落在正文内部（不然就是点空白/点别人）
        for (b in listOf(
            intArrayOf(48, 1100, 1030, 1250),   // 整行宽正文
            intArrayOf(198, 300, 1030, 420),    // 首行，x 内缩到昵称右
            intArrayOf(198, 1500, 900, 1620),   // x 偏移一档
        )) {
            val t = IvyBot.pickClickTarget(null, b)
            assertTrue(t != null)
            val cx = (b[0] + b[2]) / 2
            val cy = (b[1] + b[3]) / 2
            assertTrue(t!![0] <= cx && cx < t[2])
            assertTrue(t[1] <= cy && cy < t[3])
        }
    }

    @Test
    fun `fallback centre is content centre never the head icon centre`() {
        // ★ F10 回归闸门：同一条行的正文中心与头像中心必须在不同位置，
        //   且兜底取的是正文那个。头像中心 (111,899) = 进主页，正文中心 (539,1175) = 进详情。
        val contentCentre = IvyBot.pickClickTarget(null, realContent)!!
        val headCentre = intArrayOf((realHead[0] + realHead[2]) / 2, (realHead[1] + realHead[3]) / 2, 0, 0)
        assertTrue(contentCentre[0] != headCentre[0] || contentCentre[1] != headCentre[1])
        // 头像是「进她的主页」的语义，绝不能是 parseMoments 传进去的那个矩形：
        // 这里锁死「兜底结果落在正文矩形内、不落在头像矩形内」。
        assertTrue(contentCentre[0] >= realContent[0] && contentCentre[0] <= realContent[2])
        assertTrue(contentCentre[1] >= realContent[1] && contentCentre[1] <= realContent[3])
        assertFalse(contentCentre[0] in realHead[0]..realHead[2] && contentCentre[1] in realHead[1]..realHead[3])
    }

    @Test
    fun `pickClickTarget is pure and does not mutate its inputs`() {
        val comment = intArrayOf(0, 0, 0, 0)
        val content = realContent.copyOf()
        IvyBot.pickClickTarget(comment, content)
        assertTrue(comment.contentEquals(intArrayOf(0, 0, 0, 0)))
        assertTrue(content.contentEquals(realContent))
        // 正常矩形走「原样返回」分支，也不会被改
        val ok = intArrayOf(597, 1981, 771, 2083)
        val again = IvyBot.pickClickTarget(ok, content)
        assertTrue(again!!.contentEquals(ok))
    }

    // ---------- ⑪ 主页 / 详情判据互斥（★ F10，2026-11-29）----------
    //
    // openMoment 点到她的主页（UserDetailActivityV2）时，必须能被认出来并退回，
    // 而不是把主页当详情页读（评错人）。inProfile/inDetail 都接 List<UiNode>，
    // 纯 JVM 可测。

    @Test
    fun `user_detail alone means profile not detail`() {
        val ns = listOf(node("user_detail"), node("back"), node("thumps_up_click"))
        assertTrue(IvyBot.inProfile(ns))
        // ★ 关键：主页绝不能被判成详情页（F10 的负判据）
        assertFalse(IvyBot.inDetail(ns))
    }

    @Test
    fun `age_and_school means profile`() {
        assertTrue(IvyBot.inProfile(listOf(node("age_and_school"))))
        assertTrue(IvyBot.inProfile(listOf(node("about_me"))))
        assertFalse(IvyBot.inDetail(listOf(node("age_and_school"), node("back"), node("edit_hint"))))
    }

    @Test
    fun `comment_title alone means detail not profile`() {
        val ns = listOf(node("comment_title"), node("comment_rv"), node("back"), node("content"))
        assertTrue(IvyBot.inDetail(ns))
        assertFalse(IvyBot.inProfile(ns))
    }

    @Test
    fun `empty screen is neither profile nor detail`() {
        val ns = emptyList<UiNode>()
        assertFalse(IvyBot.inProfile(ns))
        assertFalse(IvyBot.inDetail(ns))
    }
}
