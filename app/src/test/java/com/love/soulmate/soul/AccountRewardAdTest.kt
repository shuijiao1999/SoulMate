package com.love.soulmate.soul

import com.love.soulmate.core.Ui
import com.love.soulmate.core.UiNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Soul 奖励广告弹层判据的纯 JVM 测试。
 *
 * ── 这组测试守的是什么 ──
 *   Soul 被 `am start` 从后台拉回前台时会弹一个**全屏奖励广告层**（第三方广告
 *   SDK 的独立 APPLICATION 窗口）。它一亮，主界面窗口就被标成不可见，u2 dump
 *   里只剩弹层节点 → `meTextView` 缺席 → 读账号列表返回 null →
 *   从第 2 轮起每轮 0 回复。
 *
 *   修法依赖两个**纯函数**：判它是不是弹层 [isRewardAd]、关它该点哪 [rewardAdCloseTarget]。
 *   这两个函数出错的方式很讨厌：
 *     · 判太宽 → 把「自己」页那张**无害的内嵌广告卡**当成弹层去点，点出别的东西
 *     · 判太窄 → 真弹层漏掉，又回到每轮 0 回复
 *   所以这里逐级钉住四个判据和三种关闭目标。
 *
 * ── 数据从哪来 ──
 *   全部手写的最小片段，**没有**任何真实 dump、昵称、手机号、聊天原文。
 *   只有 rid / bounds / 活动文案（「领取」「放弃」这几个字是弹层结构的一部分）。
 */
class AccountRewardAdTest {

    // =====================================================================
    //  夹具：手写最小 XML
    // =====================================================================

    /**
     * 一份**完整的**奖励弹层片段。
     *
     * 结构与真机 dump 一致（只是砍掉了无关节点）：
     *   tslAdLayout → flAdBindingContent → cl_root_view
     *     ├ img_close  [0,1436][144,1580]     ← 关闭按钮，左边缘竖条
     *     ├ tv_title   「免费 Soul 币可领取」
     *     ├ tv_desc    「看视频领积分」
     *     ├ tv_cancel  「放弃奖励」
     *     └ tv_sure    「立即领取」            ← 绝对不能点
     */
    private fun fullAdXml(): String = """
        <hierarchy rotation="0">
          <node index="0" package="cn.soulapp.android" class="android.widget.FrameLayout"
                resource-id="cn.soulapp.android:id/tslAdLayout" bounds="[0,1436][1220,2712]">
            <node index="1" package="cn.soulapp.android" class="android.widget.FrameLayout"
                  resource-id="cn.soulapp.android:id/flAdBindingContent" bounds="[0,1436][1220,2712]">
              <node index="2" package="cn.soulapp.android" class="android.widget.FrameLayout"
                    resource-id="cn.soulapp.android:id/cl_root_view" clickable="true" bounds="[0,1436][1220,2712]"/>
              <node index="3" package="cn.soulapp.android" class="android.widget.LinearLayout"
                    resource-id="cn.soulapp.android:id/img_close" clickable="true" bounds="[0,1436][144,1580]"/>
              <node index="4" package="cn.soulapp.android" class="android.widget.TextView"
                    resource-id="cn.soulapp.android:id/tv_title" text="免费 Soul 币可领取" bounds="[144,1600][1076,1680]"/>
              <node index="5" package="cn.soulapp.android" class="android.widget.TextView"
                    resource-id="cn.soulapp.android:id/tv_desc" text="看视频领积分" bounds="[144,1700][1076,1780]"/>
              <node index="6" package="cn.soulapp.android" class="android.widget.TextView"
                    resource-id="cn.soulapp.android:id/tv_cancel" text="放弃奖励" clickable="true" bounds="[48,2466][596,2586]"/>
              <node index="7" package="cn.soulapp.android" class="android.widget.TextView"
                    resource-id="cn.soulapp.android:id/tv_sure" text="立即领取" clickable="true" bounds="[623,2466][1172,2586]"/>
            </node>
          </node>
        </hierarchy>
    """.trimIndent()

    /**
     * 「自己」页里那张**内嵌广告卡片**（假弹层）。
     *
     * ★ 这张卡**无害**：随列表滚动、不遮挡任何东西、不该点。
     *   它也有 `iv_close` —— 所以 `iv_close` 绝不能当判据。
     */
    private fun inlineAdCardXml(): String = """
        <hierarchy rotation="0">
          <node index="0" package="cn.soulapp.android" class="android.widget.FrameLayout"
                resource-id="cn.soulapp.android:id/layout_ad_container" bounds="[36,1438][1184,1558]">
            <node index="1" package="cn.soulapp.android" class="android.widget.TextView"
                  resource-id="cn.soulapp.android:id/tv_ad_title" text="活动推荐" bounds="[60,1450][900,1500]"/>
            <node index="2" package="cn.soulapp.android" class="android.widget.TextView"
                  resource-id="cn.soulapp.android:id/tv_ad_btn" text="去换 Soul 币" clickable="true" bounds="[900,1450][1100,1500]"/>
            <node index="3" package="cn.soulapp.android" class="android.widget.ImageView"
                  resource-id="cn.soulapp.android:id/iv_close" clickable="true" bounds="[1076,1462][1148,1534]"/>
          </node>
        </hierarchy>
    """.trimIndent()

    /** 关掉弹层之后的**正常主界面**（有底部 tab 和「自己」） */
    private fun mainUiXml(): String = """
        <hierarchy rotation="0">
          <node index="0" package="cn.soulapp.android" class="android.widget.FrameLayout" bounds="[0,0][1220,2712]">
            <node index="1" package="cn.soulapp.android" class="android.widget.TextView"
                  resource-id="cn.soulapp.android:id/main_tab_msg_text" text="聊天" bounds="[200,2650][280,2700]"/>
            <node index="2" package="cn.soulapp.android" class="android.widget.TextView"
                  resource-id="cn.soulapp.android:id/meTextView" text="自己" bounds="[1059,2667][1113,2704]"/>
            <node index="3" package="cn.soulapp.android" class="android.widget.ImageView"
                  resource-id="cn.soulapp.android:id/iv_switch_account" bounds="[48,134][138,224]"/>
          </node>
        </hierarchy>
    """.trimIndent()

    // =====================================================================
    //  isRewardAd —— 四级判据
    // =====================================================================

    @Test
    fun `full reward ad xml is detected`() {
        assertTrue(isRewardAd(fullAdXml()))
    }

    @Test
    fun `root rid alone is enough`() {
        // 判据 ①：tslAdLayout 独占就够（SDK 改版砍掉按钮时仍要认出来）
        val xml = """
            <hierarchy>
              <node package="cn.soulapp.android"
                    resource-id="cn.soulapp.android:id/tslAdLayout" bounds="[0,1436][1220,2712]"/>
            </hierarchy>
        """.trimIndent()
        assertTrue(isRewardAd(xml))
    }

    @Test
    fun `child container rid alone is enough`() {
        // 判据 ②：抗「只剩一层容器」的情况
        val xml = """
            <hierarchy>
              <node package="cn.soulapp.android"
                    resource-id="cn.soulapp.android:id/flAdBindingContent" bounds="[0,1436][1220,2712]"/>
            </hierarchy>
        """.trimIndent()
        assertTrue(isRewardAd(xml))
    }

    @Test
    fun `inline card with only iv_close is not an ad layer`() {
        // ★★ 最关键的一条反例：误判会把无害卡片当弹层去点
        assertFalse(isRewardAd(inlineAdCardXml()))
    }

    @Test
    fun `empty xml is not an ad layer`() {
        assertFalse(isRewardAd(""))
        assertFalse(isRewardAd("   \n\t  "))
        // 不是 XML、没有 hierarchy 根，同样不能判真
        assertFalse(isRewardAd("ERROR: could not get idle state."))
    }

    @Test
    fun `missing tv_sure is not an ad layer`() {
        // 判据 ③ 要求 img_close && tv_sure && tv_cancel **三者同现**。
        // 这里刻意造一个「少了 tv_sure、也没有广告容器 rid、文案里也没有活动词」的树：
        // 单靠 img_close + tv_cancel 就动作，等于把任何带两个按钮的对话框都当弹层。
        val noSure = """
            <hierarchy>
              <node package="cn.soulapp.android" resource-id="cn.soulapp.android:id/p1"
                    text="提示" bounds="[0,0][1220,100]"/>
              <node package="cn.soulapp.android" resource-id="cn.soulapp.android:id/img_close"
                    clickable="true" bounds="[0,1436][144,1580]"/>
              <node package="cn.soulapp.android" resource-id="cn.soulapp.android:id/tv_cancel"
                    text="取消" clickable="true" bounds="[48,2466][596,2586]"/>
            </hierarchy>
        """.trimIndent()
        assertFalse(isRewardAd(noSure))
    }

    @Test
    fun `missing img_close but container rid still detected`() {
        // 容器 rid 是最高优先级 —— 关闭按钮缺了也要认出来（否则就没法兜底按 back）
        val noClose = fullAdXml()
            .replace(Regex("""<node[^>]*id/img_close[^>]*/>"""), "")
        assertTrue(isRewardAd(noClose))
    }

    @Test
    fun `text fallback needs both buttons and campaign words`() {
        // 判据 ④：rid 全失效时才用文案。必须「活动词 + img_close + tv_cancel」三者齐。
        fun adLikeTextXml(titleRid: String): String = """
            <hierarchy>
              <node package="cn.soulapp.android" resource-id="cn.soulapp.android:id/$titleRid"
                    text="免费 Soul 币可领取" bounds="[0,0][1220,100]"/>
              <node package="cn.soulapp.android" resource-id="cn.soulapp.android:id/tv_cancel"
                    text="放弃奖励" clickable="true" bounds="[48,2466][596,2586]"/>
              <node package="cn.soulapp.android" resource-id="cn.soulapp.android:id/img_close"
                    clickable="true" bounds="[0,1436][144,1580]"/>
            </hierarchy>
        """.trimIndent()

        // 文案挂在非 tv_title / tv_desc 的节点上 → 不认（缩窄误伤面）
        assertFalse(isRewardAd(adLikeTextXml("x1")))
        // 挂在 tv_title 上 → 认
        assertTrue(isRewardAd(adLikeTextXml("tv_title")))
        // 挂在 tv_desc 上 → 也认
        assertTrue(isRewardAd(adLikeTextXml("tv_desc")))
    }

    // =====================================================================
    //  rewardAdCloseTarget —— 点哪里
    // =====================================================================

    @Test
    fun `close target lands on img_close left edge`() {
        // ★ 点左边缘不是喜好问题：killGiftWall 已经踩过「点中心被 RustDesk
        //   浮窗 + 系统无障碍菜单吃掉」的坑，这里统一 x = x1 + 5。
        val t = rewardAdCloseTarget(fullAdXml())
        assertTrue(t is RewardAdCloseTarget.Click)
        val c = t as RewardAdCloseTarget.Click
        assertEquals(5, c.x)     // img_close bounds [0,1436][144,1580] → x1=0 → 0+5
        assertEquals(1508, c.y)  // (1436+1580)/2
    }

    @Test
    fun `falls back to tv_cancel center`() {
        val noClose = fullAdXml()
            .replace(Regex("""<node[^>]*id/img_close[^>]*/>"""), "")
        val t = rewardAdCloseTarget(noClose)
        assertTrue(t is RewardAdCloseTarget.FallbackCancel)
        val c = t as RewardAdCloseTarget.FallbackCancel
        assertEquals((48 + 596) / 2, c.x)
        assertEquals((2466 + 2586) / 2, c.y)
    }

    @Test
    fun `container without close button falls back to back`() {
        val onlyContainer = """
            <hierarchy>
              <node package="cn.soulapp.android"
                    resource-id="cn.soulapp.android:id/tslAdLayout" bounds="[0,1436][1220,2712]"/>
            </hierarchy>
        """.trimIndent()
        assertEquals(RewardAdCloseTarget.UseBack, rewardAdCloseTarget(onlyContainer))
    }

    @Test
    fun `close target is null for non ad screens`() {
        // 调用方靠 null 保证「不点任何东西」——内嵌广告卡就是靠这条免死的
        assertNull(rewardAdCloseTarget(inlineAdCardXml()))
        assertNull(rewardAdCloseTarget(""))
        assertNull(rewardAdCloseTarget(mainUiXml()))
    }

    @Test
    fun `tv_sure is never a close target`() {
        // 任何情况下关闭目标都不能落在「立即领取」上（点了会去看视频，拖走整轮）
        val sure = fullAdXml()
            .replace(Regex("""<node[^>]*id/img_close[^>]*/>"""), "")
            .replace(Regex("""<node[^>]*id/tv_cancel[^>]*/>"""), "")
        val t = rewardAdCloseTarget(sure)
        // 只剩 tv_sure 和容器 → 只能按 back，绝不能算出一个 tv_sure 坐标
        assertEquals(RewardAdCloseTarget.UseBack, t)
    }

    // =====================================================================
    //  hasSoulMainUi —— 关完之后「主界面回来了」的复验
    // =====================================================================

    @Test
    fun `main ui markers are recognised`() {
        assertTrue(hasSoulMainUi(mainUiXml()))
        assertFalse(hasSoulMainUi(fullAdXml()))      // 弹层在时主界面节点全部缺席
        assertFalse(hasSoulMainUi(inlineAdCardXml()))
        assertFalse(hasSoulMainUi(""))
    }

    // =====================================================================
    //  isRewardAdNodes —— 吃已解析树的重载（gotoMain 热路径用它省 dump）
    // =====================================================================

    @Test
    fun `node overload agrees with xml version`() {
        val adNodes = Ui.parse(fullAdXml())
        val cardNodes = Ui.parse(inlineAdCardXml())
        assertTrue(isRewardAdNodes(adNodes))
        assertFalse(isRewardAdNodes(cardNodes))
        assertFalse(isRewardAdNodes(emptyList()))
        // 判真时两个重载算出的目标必须一样
        assertEquals(rewardAdCloseTarget(fullAdXml()), rewardAdCloseTargetNodes(adNodes))
    }

    @Test
    fun `hand built nodes are detected`() {
        // 不依赖解析器：证明判据只吃 rid / 坐标，不吃 XML 文本形状
        val ns = listOf(
            UiNode(0, 1436, 144, 1580, "", "img_close", "LinearLayout", true, ""),
            UiNode(623, 2466, 1172, 2586, "立即领取", "tv_sure", "TextView", true, ""),
            UiNode(48, 2466, 596, 2586, "放弃奖励", "tv_cancel", "TextView", true, ""),
        )
        assertTrue(isRewardAdNodes(ns))
        val c = rewardAdCloseTargetNodes(ns) as RewardAdCloseTarget.Click
        assertEquals(5, c.x)
        assertEquals(1508, c.y)
    }
}
