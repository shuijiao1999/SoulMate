package com.love.soulmate.ivy

import com.love.soulmate.ivy.IvyContactGuard.Channel
import com.love.soulmate.ivy.IvyInboundComposer.Entry
import com.love.soulmate.ivy.IvyInboundPolicy.Decision
import com.love.soulmate.ivy.IvyInboundPolicy.Reason
import com.love.soulmate.ivy.IvyInboundPolicy.Side
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [IvyInboundComposer] 的 JVM 用例。全部是**合成数据**的纯函数调用：
 * 不读私人聊天、不连手机、不开无障碍、不请求模型、不写文件、不构建。
 *
 * 重点锁四件事：
 *   1. 只检查「对方（[Side.HER]）且读到了文本」的消息；
 *   2. 联系方式信号覆盖**整段会话的她方历史**，不只最后一条；
 *   3. 历史中的**我方**消息（哪怕明写了微信号）绝不触发 contact_requested；
 *   4. 缺最后来信文本 / 历史不可信时必须拒绝，且结论只会是 SKIP 或 DRY_LOG_ONLY。
 */
class IvyInboundComposerTest {

    /** 一条「她说过话、历史可信、其余全部合规」的基准会话 */
    private fun ok(
        rowName: String = "林小满",
        identityOk: Boolean = true,
        opened: Boolean = true,
        entries: List<Entry> = listOf(
            Entry(Side.ME, "今天忙吗"),
            Entry(Side.HER, "刚下班，好累"),
        ),
        historyTrusted: Boolean = true,
        nightMuted: Boolean = false,
        quotaLeft: Int = 5,
        alreadyRepliedThisMsg: Boolean = false,
    ) = IvyInboundComposer.Conversation(
        rowName = rowName,
        identityOk = identityOk,
        opened = opened,
        entries = entries,
        historyTrusted = historyTrusted,
        nightMuted = nightMuted,
        quotaLeft = quotaLeft,
        alreadyRepliedThisMsg = alreadyRepliedThisMsg,
    )

    // ---------- 基线：全部合规只能 dry-run ----------

    @Test
    fun `clean conversation is dry-run only and never sends`() {
        val v = IvyInboundComposer.decide(ok())
        assertEquals(Decision.DRY_LOG_ONLY, v.decision)
        assertEquals(Reason.DRY_RUN_ONLY, v.reason)
        assertTrue(v.isDryRunOnly)
        assertFalse("没提到联系方式", v.contact.blocked)
        // 只扫了她的那一句，我方那句不参与
        assertEquals(1, v.checkedHerTexts)
        // 决策枚举里依然没有 SEND
        assertEquals(
            setOf(Decision.SKIP, Decision.DRY_LOG_ONLY),
            Decision.values().toSet(),
        )
    }

    // ---------- ① 只检查对方已验证的消息 ----------

    /** ★ 关键用例：我自己在历史里写了微信号 → 不得触发 contact_requested */
    @Test
    fun `my own wechat mention in history never triggers contact_requested`() {
        val v = IvyInboundComposer.decide(
            ok(
                entries = listOf(
                    Entry(Side.ME, "我微信号是 someone_9527，加我"),
                    Entry(Side.ME, "或者 qq 也行"),
                    Entry(Side.HER, "刚下班，好累"),
                ),
            )
        )
        assertFalse("我方的联系方式不算她的信号", v.contact.blocked)
        assertEquals(Decision.DRY_LOG_ONLY, v.decision)
        assertEquals(Reason.DRY_RUN_ONLY, v.reason)
        // 三条里只有一条是她的
        assertEquals(1, v.checkedHerTexts)
    }

    /** 来源不明（未知字段）的条目同样不算「她说的」，不参与扫描 */
    @Test
    fun `unknown side entries are not scanned as her messages`() {
        val v = IvyInboundComposer.decide(
            ok(
                entries = listOf(
                    Entry(Side.UNKNOWN, "系统提示：加个微信吧"),
                    Entry(Side.HER, "刚下班，好累"),
                ),
            )
        )
        assertFalse(v.contact.blocked)
        assertEquals(1, v.checkedHerTexts)
        assertEquals(Decision.DRY_LOG_ONLY, v.decision)
    }

    /** 她的空白消息不算「扫到了文本」 */
    @Test
    fun `blank her messages do not count as checked texts`() {
        val v = IvyInboundComposer.decide(
            ok(
                entries = listOf(
                    Entry(Side.HER, "  "),
                    Entry(Side.ME, "在吗"),
                    Entry(Side.HER, "刚下班，好累"),
                ),
            )
        )
        assertEquals(1, v.checkedHerTexts)
        assertEquals(Decision.DRY_LOG_ONLY, v.decision)
    }

    // ---------- ② 覆盖她方历史，不只最后一条 ----------

    /** ★ 关键用例：微信信号出现在**更早**的她方消息里，最后一句只是「嗯」 */
    @Test
    fun `her earlier wechat mention still blocks via history override`() {
        val v = IvyInboundComposer.decide(
            ok(
                entries = listOf(
                    Entry(Side.HER, "加个微信吧"),
                    Entry(Side.ME, "好呀"),
                    Entry(Side.HER, "嗯"),
                ),
            )
        )
        assertEquals(Reason.CONTACT_REQUESTED, v.reason)
        assertEquals(Decision.SKIP, v.decision)
        assertTrue(v.contact.blocked)
        assertTrue(Channel.WECHAT in v.contact.channels)
        assertEquals(2, v.checkedHerTexts)
    }

    /** 多个渠道跨条命中去重合并；QQ 也要命中 */
    @Test
    fun `multiple channels across her history are merged and deduped`() {
        val v = IvyInboundComposer.decide(
            ok(
                entries = listOf(
                    Entry(Side.HER, "微信不太方便"),
                    Entry(Side.HER, "扣扣：123456"),
                    Entry(Side.ME, "行"),
                    Entry(Side.HER, "你加一下"),
                ),
            )
        )
        assertEquals(Reason.CONTACT_REQUESTED, v.reason)
        assertEquals(setOf(Channel.WECHAT, Channel.QQ), v.contact.channels)
        assertEquals(3, v.checkedHerTexts)
    }

    /** 只提「留个联系方式」（没点名渠道）也算 */
    @Test
    fun `generic contact exchange phrase in her history blocks`() {
        val v = IvyInboundComposer.decide(
            ok(entries = listOf(Entry(Side.HER, "要不留个联系方式"), Entry(Side.HER, "嗯"))),
        )
        assertEquals(Reason.CONTACT_REQUESTED, v.reason)
        assertEquals(setOf(Channel.CONTACT_EXCHANGE), v.contact.channels)
    }

    // ---------- ③ 缺最后来信文本 / 历史不可信 → 拒绝 ----------

    @Test
    fun `empty entries yield history_missing`() {
        val v = IvyInboundComposer.decide(ok(entries = emptyList()))
        assertEquals(Decision.SKIP, v.decision)
        assertEquals(Reason.HISTORY_MISSING, v.reason)
    }

    /** 最后一条是她发的但文本没读到 → history_missing（不是 not_inbound） */
    @Test
    fun `blank last inbound text is rejected as history_missing`() {
        val v = IvyInboundComposer.decide(
            ok(entries = listOf(Entry(Side.HER, "刚下班，好累"), Entry(Side.HER, "   "))),
        )
        assertEquals(Reason.HISTORY_MISSING, v.reason)
        assertEquals(Decision.SKIP, v.decision)
    }

    /** ★ 关键用例：规则全过但历史不可信 → 降级 SKIP，绝不 dry-run */
    @Test
    fun `untrusted history downgrades an otherwise eligible case to skip`() {
        val v = IvyInboundComposer.decide(ok(historyTrusted = false))
        assertEquals(Decision.SKIP, v.decision)
        assertEquals(Reason.HISTORY_MISSING, v.reason)
        assertFalse(v.isDryRunOnly)
    }

    /** 安全默认值：不显式声明可信就不放行 */
    @Test
    fun `default conversation is never dry-run`() {
        val v = IvyInboundComposer.decide(IvyInboundComposer.Conversation())
        assertEquals(Decision.SKIP, v.decision)
        assertEquals(Reason.IDENTITY_UNKNOWN, v.reason)
    }

    /** 历史不可信不得覆盖策略已给出的更高优先级原因 */
    @Test
    fun `untrusted history does not mask identity_unknown or open_unconfirmed`() {
        assertEquals(
            Reason.IDENTITY_UNKNOWN,
            IvyInboundComposer.decide(ok(identityOk = false, historyTrusted = false)).reason,
        )
        assertEquals(
            Reason.OPEN_UNCONFIRMED,
            IvyInboundComposer.decide(ok(opened = false, historyTrusted = false)).reason,
        )
    }

    // ---------- ④ 事实层优先于接触信号 ----------

    /** 最后一句是我说的：即使她前面提过微信，也先报 not_inbound（事实层优先） */
    @Test
    fun `not_inbound outranks contact_requested when last message is mine`() {
        val v = IvyInboundComposer.decide(
            ok(
                entries = listOf(
                    Entry(Side.HER, "加个微信吧"),
                    Entry(Side.ME, "好，我看看"),
                ),
            )
        )
        assertEquals(Reason.NOT_INBOUND, v.reason)
        assertEquals(Decision.SKIP, v.decision)
        // 明细仍然如实反映她提过微信，只是不作为结论依据
        assertTrue(v.contact.blocked)
    }

    /** 最后一条来源不明 → not_inbound（不是 inbound） */
    @Test
    fun `unknown last side is not treated as inbound`() {
        val v = IvyInboundComposer.decide(
            ok(entries = listOf(Entry(Side.HER, "在吗"), Entry(Side.UNKNOWN, "？"))),
        )
        assertEquals(Reason.NOT_INBOUND, v.reason)
        assertEquals(Decision.SKIP, v.decision)
    }

    // ---------- 其余策略规则原样透传 ----------

    @Test
    fun `policy reasons pass through untouched`() {
        assertEquals(Reason.NIGHT_MUTED, IvyInboundComposer.decide(ok(nightMuted = true)).reason)
        assertEquals(Reason.QUOTA, IvyInboundComposer.decide(ok(quotaLeft = 0)).reason)
        assertEquals(
            Reason.DUP,
            IvyInboundComposer.decide(ok(alreadyRepliedThisMsg = true)).reason,
        )
        assertEquals(Reason.IDENTITY_UNKNOWN, IvyInboundComposer.decide(ok(rowName = "")).reason)
    }

    /** 联系信号依然排在静音/额度/重复之前（沿用策略顺序，不在组合层重排） */
    @Test
    fun `contact_requested still outranks night quota and dup`() {
        val v = IvyInboundComposer.decide(
            ok(
                entries = listOf(Entry(Side.HER, "加个微信吧")),
                nightMuted = true,
                quotaLeft = 0,
                alreadyRepliedThisMsg = true,
            )
        )
        assertEquals(Reason.CONTACT_REQUESTED, v.reason)
    }

    // ---------- 纯函数性 ----------

    @Test
    fun `decide is pure and repeatable`() {
        val c = ok()
        assertEquals(IvyInboundComposer.decide(c), IvyInboundComposer.decide(c))
    }

    /** 位置参数重载和 data class 入口必须完全一致 */
    @Test
    fun `overload agrees with the data class entry`() {
        val entries = listOf(Entry(Side.HER, "加个微信吧"), Entry(Side.HER, "嗯"))
        val a = IvyInboundComposer.decide(
            rowName = "林小满",
            identityOk = true,
            opened = true,
            entries = entries,
            historyTrusted = true,
            nightMuted = false,
            quotaLeft = 5,
            alreadyRepliedThisMsg = false,
        )
        val b = IvyInboundComposer.decide(
            ok(entries = entries, historyTrusted = true),
        )
        assertEquals(b, a)
    }

    /** 任意一项拦住都不该是 DRY_LOG_ONLY */
    @Test
    fun `every blocking condition keeps the decision at skip`() {
        val cases = listOf(
            ok(identityOk = false),
            ok(rowName = ""),
            ok(opened = false),
            ok(entries = emptyList()),
            ok(entries = listOf(Entry(Side.ME, "在吗"))),
            ok(entries = listOf(Entry(Side.UNKNOWN, "？"))),
            ok(entries = listOf(Entry(Side.HER, "  "))),
            ok(entries = listOf(Entry(Side.HER, "加个微信吧")), historyTrusted = true),
            ok(historyTrusted = false),
            ok(nightMuted = true),
            ok(quotaLeft = 0),
            ok(alreadyRepliedThisMsg = true),
        )
        cases.forEach { c ->
            assertEquals("不该放行：$c", Decision.SKIP, IvyInboundComposer.decide(c).decision)
        }
    }

    // ---------- ⑤ toString 不含聊天正文 / 昵称 ----------

    @Test
    fun `entry toString never contains the text`() {
        val secret = "这是一句绝对不该出现在日志里的原文ZZZ"
        val e = Entry(Side.HER, secret)
        // 数据本身当然还在（调用方要用），只是不许进字符串化输出
        assertEquals(secret, e.text)
        val s = e.toString()
        assertFalse("Entry.toString 不该含正文：$s", s.contains("ZZZ"))
        assertTrue("应换成字数而不是原文", s.contains("已隐去"))
        assertTrue("方向仍然可读，排查要用", s.contains("HER"))
    }

    @Test
    fun `conversation toString carries only structure facts`() {
        val secret = "聊天正文不该外泄QQQ"
        val rowName = "张三丰昵称"
        val c = ok(
            rowName = rowName,
            entries = listOf(Entry(Side.ME, secret), Entry(Side.HER, secret)),
        )
        val s = c.toString()
        // 一个字都不许漏：正文、昵称
        assertFalse("Conversation.toString 不该含正文：$s", s.contains("QQQ"))
        assertFalse("Conversation.toString 不该含昵称：$s", s.contains(rowName))
        // 结构事实照旧可读
        assertTrue(s.contains("identityOk=true"))
        assertTrue(s.contains("opened=true"))
        assertTrue(s.contains("historyTrusted=true"))
        assertTrue("只报条数", s.contains("2 条"))
        assertTrue("昵称位置必须写明已隐去", s.contains("rowName=<隐去>"))
    }
}
