package com.love.soulmate.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-11-29「青藤独立卡片（方案 B）」的纯函数测试。
 *
 * 覆盖三件事：
 *   1. [Features.ivySummary] —— 卡片上显示的摘要**不带**「青藤」前缀
 *      （卡上标题已经是「青藤之恋」，再加前缀就重复了）
 *   2. [Features.summary] —— 组合器仍然把四段都拼进去
 *      （`MainActivity.startMonitor()` 的日志靠它）
 *   3. [Features.needsIvyMigration] —— 升级护航的真值表
 *      （漏判 = 老用户升级后青藤静默停跑；误判 = 平白多勾一个平台）
 */
class FeaturesIvyCardTest {

    // ---------- ivySummary：不带「青藤」前缀 ----------

    @Test
    fun `ivySummary has no qingteng prefix`() {
        val f = Features(ivyComment = true, ivyCleanLikes = true, ivyInboundDryRun = true)
        val s = f.ivySummary()
        assertFalse("卡片摘要不该再带「青藤」前缀：$s", s.contains("青藤"))
        // 但三段内容本身要在
        assertTrue(s, s.contains("评论"))
        assertTrue(s, s.contains("清理喜欢"))
        assertTrue(s, s.contains("私信dry-run"))
    }

    @Test
    fun `ivySummary is blank when all ivy switches are off`() {
        val f = Features(ivyComment = false, ivyCleanLikes = false, ivyInboundDryRun = false)
        assertEquals("", f.ivySummary())
    }

    @Test
    fun `ivySummary shows each switch independently with its count`() {
        assertEquals(
            "评论×5",
            Features(ivyComment = true, ivyCommentDaily = 5).ivySummary(),
        )
        assertEquals(
            "清理喜欢×3",
            Features(ivyCleanLikes = true, ivyCleanMax = 3).ivySummary(),
        )
        assertEquals(
            "私信dry-run×8",
            Features(ivyInboundDryRun = true, ivyInboundMaxThreads = 8).ivySummary(),
        )
    }

    // ---------- summary：组合器 ----------

    @Test
    fun `summary combines all four segments`() {
        val f = Features(
            reply = true,
            ivyComment = true,
            ivyCommentDaily = 3,
            xhsReply = true,
            xhsDailyLimit = 2,
            typeAgeMin = 24,
            typeAgeMax = 26,
            typeHeightMin = 155,
            typeHeightMax = 170,
            typePortraitPass = 60,
            typeRegions = setOf("上海"),
        )
        val s = f.summary()
        // Soul 段
        assertTrue(s, s.contains("回复"))
        // 全局类型段
        assertTrue(s, s.contains("类型24-26岁"))
        assertTrue(s, s.contains("155-170cm"))
        assertTrue(s, s.contains("≥60分"))
        assertTrue(s, s.contains("上海"))
        // 小红书段
        assertTrue(s, s.contains("小红书回复×2"))
        // 青藤段（组合时才带「青藤」—— 那是在组合器的上下文里，来自 ivySummary 之外）
        assertTrue(s, s.contains("评论×3"))
    }

    @Test
    fun `summary of default features still describes the soul stage`() {
        // 默认配置下 reply / 奇遇铃 / 同城 / 常驻监控 都开着，不该是「什么都没勾」
        val s = Features().summary()
        assertTrue(s, s.contains("回复"))
        assertTrue(s, s.contains("奇遇铃"))
        assertFalse(s, s == "（什么都没勾）")
    }

    @Test
    fun `summary never equals the empty sentinel because type is unconditional`() {
        // 「我喜欢类型」是纯约束、没有开关 → 永远贡献一段，所以组合结果不会是空哨兵
        val s = Features().copy(
            reply = false, miracleBell = false, squareProactive = false,
            greetings = false, squareComment = false, match = false,
            nightMute = false, batteryGuard = false, monitor = false,
            allAccounts = false, xhsReply = false, ivyComment = false,
            ivyCleanLikes = false, ivyInboundDryRun = false,
        ).summary()
        assertFalse(s, s == "（什么都没勾）")
        assertTrue(s, s.startsWith("类型"))
    }

    // ---------- needsIvyMigration：升级护航真值表 ----------

    @Test
    fun `needsIvyMigration is true when comment is on but platform is not selected`() {
        val f = Features(ivyComment = true)
        assertTrue(Features.needsIvyMigration(f, setOf("soul")))
    }

    @Test
    fun `needsIvyMigration is true for clean likes and dry run too`() {
        assertTrue(Features.needsIvyMigration(Features(ivyCleanLikes = true), setOf("soul")))
        assertTrue(Features.needsIvyMigration(Features(ivyInboundDryRun = true), setOf("soul")))
    }

    @Test
    fun `needsIvyMigration is false when nothing ivy is on`() {
        val f = Features(ivyComment = false, ivyCleanLikes = false, ivyInboundDryRun = false)
        assertFalse(Features.needsIvyMigration(f, setOf("soul")))
        // 空集合也不该给没在用青藤的人补勾
        assertFalse(Features.needsIvyMigration(f, emptySet()))
    }

    @Test
    fun `needsIvyMigration is false when qingteng is already selected`() {
        val f = Features(ivyComment = true)
        assertFalse(Features.needsIvyMigration(f, setOf("soul", "qingteng")))
        assertFalse(Features.needsIvyMigration(f, setOf("qingteng")))
    }

    @Test
    fun `needsIvyMigration only looks at the three ivy action switches`() {
        // 只开青藤「人像筛选」（纯约束、不单独产生动作）不构成迁移理由
        val f = Features(
            ivyComment = false,
            ivyCleanLikes = false,
            ivyInboundDryRun = false,
            ivyPortraitFilter = true,
        )
        assertFalse(Features.needsIvyMigration(f, setOf("soul")))
    }
}
