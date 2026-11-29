package com.love.soulmate.ivy

import com.love.soulmate.core.UiNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * [IvyBot.findSubmitButton] 的纯 JVM 用例（★ F4，2026-11-28）。
 *
 * 只喂 `List<UiNode>`、只看返回的节点：不连手机、不 dump、不点、不等。
 *
 * ── 为什么要 rid 优先 ──
 *   归档 dump（q_comment_input.xml）里发送按钮有稳定 rid `submit`，
 *   而按文字找（`text == "发送"`）在换版本/换 ROM/文案微调时会直接失效。
 *
 * ── 为什么 submit 存在但 disabled 时**不退回文字** ──
 *   空输入时 `submit.enabled=false`。这时退回文字照样找到同一个 disabled 控件，
 *   点下去是一次**空放**：评论没发、读回验证必然失败，整条被记成
 *   verify_failed —— 把「压根没发」误报成「发了没生效」，最难查的那种日志。
 *   返回 null 让 [IvyBot.sendComment] 走 no_send 并清掉草稿，才是对的。
 *
 * ── enabled 缺失按 false ──
 *   ROM 不吐 enabled 属性时无法证明可点；宁可漏发一条，不要在不可用的按钮上乱点。
 */
class IvySubmitButtonTest {

    // ---------- 构造小工具 ----------

    private fun node(
        rid: String,
        text: String = "",
        enabled: Boolean = false,
        cls: String = "TextView",
        clickable: Boolean = false,
        x1: Int = 900,
        y1: Int = 2000,
        x2: Int = 1060,
        y2: Int = 2100,
    ) = UiNode(
        x1 = x1, y1 = y1, x2 = x2, y2 = y2,
        text = text,
        rid = rid,
        cls = cls,
        clickable = clickable,
        desc = "",
        enabled = enabled,
    )

    // ---------- ① rid=submit 且 enabled=true → 返回 ----------

    @Test
    fun `enabled submit is returned`() {
        val btn = node("submit", text = "发送", enabled = true)
        val got = IvyBot.findSubmitButton(listOf(node("content"), btn))
        assertNotNull("enabled 的 submit 必须被找到", got)
        assertSame(btn, got)
    }

    @Test
    fun `enabled submit is returned regardless of its text`() {
        // 文案换了（「发布」「评论」）也不影响：认的是 rid
        listOf("发送", "发布", "评论", "").forEach { t ->
            val btn = node("submit", text = t, enabled = true)
            assertSame("文案[$t]", btn, IvyBot.findSubmitButton(listOf(btn)))
        }
    }

    // ---------- ② rid=submit 但 enabled=false → null（不退回文字）----------

    @Test
    fun `disabled submit returns null and does not fall back to text`() {
        // ★ 核心用例：同屏还有一个 enabled 的「发送」文字节点，也**不许**退回它。
        //   disabled 说明输入没进去，点谁都是空放。
        val disabledSubmit = node("submit", text = "发送", enabled = false, clickable = true)
        val textSend = node("", text = "发送", enabled = true, clickable = true, x1 = 880)
        assertNull(
            "submit disabled 时必须返回 null，不能退回文字匹配",
            IvyBot.findSubmitButton(listOf(disabledSubmit, textSend)),
        )
    }

    @Test
    fun `enabled attribute missing on submit is treated as false`() {
        // enabled 不写 = 默认 false（无法证明可点）
        val noAttr = node("submit", text = "发送")   // enabled 缺省 false
        val textSend = node("", text = "发送", enabled = true, clickable = true, x1 = 880)
        assertNull(IvyBot.findSubmitButton(listOf(noAttr, textSend)))
        assertNull(IvyBot.findSubmitButton(listOf(noAttr)))
    }

    // ---------- ③ 没有 submit，退回文字匹配 ----------

    @Test
    fun `text send button is returned when no submit exists`() {
        val textSend = node("", text = "发送", enabled = true, clickable = true)
        val got = IvyBot.findSubmitButton(listOf(node("content"), textSend))
        assertNotNull("没有 submit 时应退回文字匹配", got)
        assertSame(textSend, got)
    }

    @Test
    fun `text match still works when enabled attribute is absent`() {
        // 老路径的行为必须原样保留：文字按钮不看 enabled（这条是不回归护栏）
        val textSend = node("", text = "发送", clickable = true)
        assertSame(textSend, IvyBot.findSubmitButton(listOf(textSend)))
    }

    // ---------- ④ 两者都无 → null ----------

    @Test
    fun `no submit and no text button yields null`() {
        assertNull(
            IvyBot.findSubmitButton(
                listOf(node("content"), node("edit_content", cls = "EditText"), node("back"))
            )
        )
    }

    @Test
    fun `empty tree yields null`() {
        assertNull(IvyBot.findSubmitButton(emptyList()))
    }

    // ---------- ⑤ 两者都在、都 enabled → 优先 submit ----------

    @Test
    fun `submit wins over an enabled text button`() {
        val submit = node("submit", text = "发送", enabled = true, x1 = 1000)
        val textSend = node("", text = "发送", enabled = true, clickable = true, x1 = 880)
        val got = IvyBot.findSubmitButton(listOf(textSend, submit))
        assertNotNull(got)
        assertEquals("submit", got!!.rid)
        assertSame(submit, got)
    }

    // ---------- ⑥ 多候选 ----------

    @Test
    fun `first enabled submit among several is picked`() {
        val a = node("submit", enabled = false)
        val b = node("submit", enabled = true, x1 = 1000)
        val c = node("submit", enabled = true, x1 = 1020)
        val got = IvyBot.findSubmitButton(listOf(a, b, c))
        assertSame("取第一个 enabled 的 submit", b, got)
    }

    @Test
    fun `all submits disabled yields null`() {
        val ns = listOf(node("submit", enabled = false), node("submit", enabled = false, x1 = 1000))
        assertNull(IvyBot.findSubmitButton(ns))
    }

    // ---------- ⑦ 纯函数性 ----------

    @Test
    fun `findSubmitButton is pure and repeatable`() {
        val ns = listOf(
            node("submit", text = "发送", enabled = true),
            node("", text = "发送", enabled = true, clickable = true),
        )
        val a = IvyBot.findSubmitButton(ns)
        val b = IvyBot.findSubmitButton(ns)
        assertNotNull(a)
        assertSame(a, b)
        assertEquals(2, ns.size)   // 输入没被改动
    }
}
