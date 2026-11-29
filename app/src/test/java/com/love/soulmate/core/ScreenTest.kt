package com.love.soulmate.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [Screen.parseWmSize] 的纯 JVM 用例（★ F1，2026-11-28）。
 *
 * 只喂字符串、只看返回值：不连手机、不执行 shell、不读界面树。
 *
 * ── 为什么这条最要紧 ──
 *   平板 `wm size` 会打两行：
 *     Physical size: 1600x2560
 *     Override size: 1080x2400
 *   而 u2 dump / 截图 / `input tap` 用的全都是 **Override 空间**（1080x2400）。
 *   旧实现用 `Regex("(\\d+)x(\\d+)").find(...)` 取第一个匹配 = Physical，
 *   于是 [Screen.px] 的 x 轴放大 1.48×、y 轴 1.07×，所有坐标点偏。
 *   点偏比找不到危险得多：找不到只是跳过，点偏会点到别人的帖子。
 *
 * 这些用例就是「换机器不许再退回去」的护栏：谁把 Override 优先级改掉，这里立刻红。
 */
class ScreenTest {

    // ---------- ① 只有 Physical ----------

    @Test
    fun `only physical size is used when there is no override`() {
        // 普通手机（没改过分辨率）只有这一行
        assertEquals(1080 to 2340, Screen.parseWmSize("Physical size: 1080x2340"))
    }

    @Test
    fun `physical line with trailing newline still parses`() {
        assertEquals(1600 to 2560, Screen.parseWmSize("Physical size: 1600x2560\n"))
    }

    // ---------- ② Physical + Override → 必须取 Override ----------

    @Test
    fun `override wins over physical on a tablet`() {
        // ★ 就是这条：线上平板实测的两行输出
        val out = "Physical size: 1600x2560\nOverride size: 1080x2400\n"
        assertEquals(1080 to 2400, Screen.parseWmSize(out))
    }

    @Test
    fun `override wins even when physical is much larger`() {
        // x 轴差 1.48×、y 轴差 1.07× 的那种机器
        assertEquals(
            720 to 1600,
            Screen.parseWmSize("Physical size: 1080x2400\nOverride size: 720x1600\n")
        )
    }

    // ---------- ③ 顺序无关：Override 在前也取 Override ----------

    @Test
    fun `override first then physical still takes override`() {
        val out = "Override size: 1080x2400\nPhysical size: 1600x2560\n"
        assertEquals(1080 to 2400, Screen.parseWmSize(out))
    }

    @Test
    fun `label order and extra noise lines do not matter`() {
        val out = """
            |WARNING: linker: /system/lib64/libfoo.so
            |Physical size: 1600x2560
            |something else 42x42
            |Override size: 1080x2400
            |done
        """.trimMargin()
        assertEquals(1080 to 2400, Screen.parseWmSize(out))
    }

    // ---------- ④ 多个 Override → 取最后一个 ----------

    @Test
    fun `multiple override lines take the last one`() {
        // 真机上后打的会覆盖先打的，dumpsys 也是越靠后越新
        val out = """
            |Physical size: 1600x2560
            |Override size: 1200x2000
            |Override size: 1080x2400
        """.trimMargin()
        assertEquals(1080 to 2400, Screen.parseWmSize(out))
    }

    @Test
    fun `multiple physical lines take the last one`() {
        assertEquals(
            1080 to 2400,
            Screen.parseWmSize("Physical size: 1600x2560\nPhysical size: 1080x2400\n")
        )
    }

    // ---------- ⑤ 空 / 垃圾输出 → null ----------

    @Test
    fun `empty output returns null`() {
        assertNull(Screen.parseWmSize(""))
    }

    @Test
    fun `blank output returns null`() {
        assertNull(Screen.parseWmSize("   \n\t\r\n  "))
    }

    @Test
    fun `garbage output returns null`() {
        listOf(
            "ERROR: could not get idle state.",
            "cat: /sdcard/_size.txt: No such file or directory",
            "size: unknown",
            "Physical size: unknown",
            "Override size:",
        ).forEach { assertNull("不该解析出尺寸：[$it]", Screen.parseWmSize(it)) }
    }

    @Test
    fun `zero dimensions are rejected`() {
        // 0x0 不是有效屏幕，不能拿来当坐标空间（会让 px() 恒 0，点 (0,0)）
        assertNull(Screen.parseWmSize("Physical size: 0x0"))
        assertNull(Screen.parseWmSize("Override size: 1080x0"))
        assertNull(Screen.parseWmSize("1080x0"))
    }

    @Test
    fun `an invalid override line falls back to physical`() {
        // Override 行在但尺寸读不出（0x0）→ 退回 Physical，总比拿 0 当屏宽好
        assertEquals(
            1600 to 2560,
            Screen.parseWmSize("Physical size: 1600x2560\nOverride size: 0x0")
        )
    }

    // ---------- ⑥ 格式容错 ----------

    @Test
    fun `crlf line endings are tolerated`() {
        // adb 在 Windows 上的输出常带 \r
        val out = "Physical size: 1600x2560\r\nOverride size: 1080x2400\r\n"
        assertEquals(1080 to 2400, Screen.parseWmSize(out))
    }

    @Test
    fun `spaces around the x separator are tolerated`() {
        assertEquals(1080 to 2400, Screen.parseWmSize("Physical size: 1080 x 2400"))
        assertEquals(
            1080 to 2400,
            Screen.parseWmSize("Physical size: 1600x2560\n  Override size :   1080 x 2400  ")
        )
    }

    @Test
    fun `label matching is case insensitive`() {
        assertEquals(1080 to 2400, Screen.parseWmSize("physical size: 1600x2560\nOVERRIDE SIZE: 1080x2400"))
    }

    // ---------- ⑦ 无标签的裸输出 ----------

    @Test
    fun `bare size without any label falls back to the first match`() {
        // 老 ROM / 定制 ROM 只打裸尺寸：仍然要能读出来
        assertEquals(1080 to 2340, Screen.parseWmSize("1080x2340"))
        assertEquals(1080 to 2340, Screen.parseWmSize("1080x2340\n"))
    }

    // ---------- ⑧ 纯函数性 ----------

    @Test
    fun `parseWmSize is pure and repeatable`() {
        val out = "Physical size: 1600x2560\nOverride size: 1080x2400"
        assertEquals(Screen.parseWmSize(out), Screen.parseWmSize(out))
        assertEquals(1080 to 2400, Screen.parseWmSize(out))
    }
}
