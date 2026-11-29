package com.love.soulmate.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [Platform] 注册表的纯函数测试（不连手机、不读 SharedPreferences）。
 *
 * 重点是 2026-11-29 那次「放行青藤卡片」：
 *   `QINGTENG.implemented` 从 false 改成 true，于是
 *   · 它开始进得了 `sanitize()` 的结果（勾了就是勾了）
 *   · 它**仍然**拿不到 driver（IvyBot 刻意不实现 ChatPlatform）
 *     —— 这一条最容易在后续重构里被「顺手补上」，所以要钉住
 */
class PlatformTest {

    // ---------- 放行 ----------

    @Test
    fun `qingteng is implemented`() {
        assertTrue(Platform.QINGTENG.implemented)
    }

    @Test
    fun `qingteng id and package are the verified ones`() {
        assertEquals("qingteng", Platform.QINGTENG.id)
        // 真机核对过的包名（青藤的 Activity 全是 com.wepie.ivy.*）
        assertEquals("com.wepie.ivy", Platform.QINGTENG.pkg)
    }

    @Test
    fun `qingteng note describes the three supported stages`() {
        val note = Platform.QINGTENG.note
        assertTrue(note, note.contains("村口评论"))
        assertTrue(note, note.contains("清理喜欢"))
        assertTrue(note, note.contains("私信 dry-run"))
    }

    // ---------- sanitize：勾了就留下 ----------

    @Test
    fun `sanitize keeps qingteng once it is selected`() {
        assertEquals(
            setOf("soul", "qingteng"),
            Platform.sanitize(setOf("soul", "qingteng")),
        )
        // 只勾青藤也允许（Soul 全关、只跑青藤是这个功能的真实用法）
        assertEquals(setOf("qingteng"), Platform.sanitize(setOf("qingteng")))
    }

    @Test
    fun `sanitize still drops unimplemented platforms`() {
        val out = Platform.sanitize(setOf("soul", "qianshou", "tantan", "shesay", "momo"))
        assertEquals(setOf("soul"), out)
    }

    @Test
    fun `sanitize falls back to default when nothing usable is left`() {
        assertEquals(Platform.defaultSelected(), Platform.sanitize(setOf("qianshou")))
        assertEquals(Platform.defaultSelected(), Platform.sanitize(emptySet()))
    }

    // ---------- driverOf：青藤刻意没有驱动 ----------

    @Test
    fun `driverOf returns null for qingteng`() {
        // ★ IvyBot 不实现 ChatPlatform（三个阶段都是独立导航），这里必须是 null。
        //   补上分支会让平台循环把青藤当成「通用回复平台」去跑，行为完全不同。
        assertNull(Platform.driverOf(Platform.QINGTENG.id))
    }

    @Test
    fun `driverOf still works for soul and xiaohongshu`() {
        assertEquals(com.love.soulmate.soul.SoulBot, Platform.driverOf("soul"))
        assertEquals(com.love.soulmate.xhs.XhsBot, Platform.driverOf("xiaohongshu"))
        assertNull(Platform.driverOf("不存在"))
    }

    // ---------- defaultSelected：默认仍只有 Soul ----------

    @Test
    fun `default selection stays soul only`() {
        // 放行青藤不等于默认勾上 —— 一升级就自己跑青藤是灾难
        assertEquals(setOf("soul"), Platform.defaultSelected())
        assertFalse(Platform.QINGTENG.id in Platform.defaultSelected())
    }

    @Test
    fun `byId round trips for every registered platform`() {
        Platform.entries.forEach { p ->
            assertEquals(p, Platform.byId(p.id))
        }
        assertNull(Platform.byId("no-such-platform"))
    }

    @Test
    fun `runnable includes qingteng but not the placeholders`() {
        val ids = Platform.runnable().map { it.id }.toSet()
        assertTrue("runnable=$ids", "qingteng" in ids)
        assertTrue("runnable=$ids", "soul" in ids)
        assertTrue("runnable=$ids", "xiaohongshu" in ids)
        assertFalse("runnable=$ids", "qianshou" in ids)
        assertFalse("runnable=$ids", "tantan" in ids)
        assertFalse("runnable=$ids", "shesay" in ids)
        assertFalse("runnable=$ids", "momo" in ids)
    }
}
