package com.love.soulmate.ivy

import com.love.soulmate.ivy.IvyContactGuard.Channel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [IvyContactGuard] 的 JVM 用例。全部是纯函数调用：
 * 不连手机、不开无障碍、不请求模型、不写文件、不读真实聊天记录。
 *
 * 语料一律是**手写的合成短句**（「加个微信吧」这种），
 * 不含任何来自真实会话的文本。
 *
 * 覆盖五件事：
 *   1. 微信渠道：中文 / wechat / weixin / vx，含大小写与全角；
 *   2. QQ 渠道：qq / QQ号 / 扣扣，含全角、大小写，且**不误判**含 qq 的英文串；
 *   3. 明确的交换联系方式短语；
 *   4. 「宁可拦截提及」：否定句、混合句一样命中；
 *   5. 归一化细节（零宽字符、插空格、ASCII 边界、纯函数性）。
 */
class IvyContactGuardTest {

    // ---------- ① 微信渠道 ----------

    @Test
    fun `chinese wechat is detected`() {
        val v = IvyContactGuard.scan("那加个微信吧")
        assertTrue(v.blocked)
        assertEquals(setOf(Channel.WECHAT), v.channels)
        assertEquals(Channel.WECHAT, v.hits.first().channel)
    }

    @Test
    fun `plain mention without any asking tone still blocks`() {
        // 只是提了一句，没有「加/给我」这种意图词 —— 照样算命中。
        // 这是刻意的：这里判「提没提」，不判「想不想」。
        assertTrue(IvyContactGuard.scan("我微信一般不怎么看").blocked)
    }

    @Test
    fun `wechat in ascii and mixed case is detected`() {
        listOf("wechat", "WeChat", "WECHAT", "Wechat").forEach {
            assertTrue("应命中：$it", IvyContactGuard.scan("加我$it 吧").blocked)
        }
    }

    @Test
    fun `weixin pinyin is detected`() {
        assertTrue(IvyContactGuard.scan("weixin多少").blocked)
        assertTrue(IvyContactGuard.scan("WeiXin 号给我").blocked)
    }

    @Test
    fun `fullwidth letters are normalized by NFKC`() {
        // 全角 ＷｅＣｈａｔ / ｖｘ / ＱＱ 都必须命中
        assertTrue(IvyContactGuard.scan("加个ＷｅＣｈａｔ").blocked)
        assertTrue(IvyContactGuard.scan("加个ｖｘ").blocked)
        assertTrue(IvyContactGuard.scan("ＱＱ号多少").blocked)
    }

    // ---------- ② vx 的 ASCII 边界 ----------

    @Test
    fun `vx hits with digits punctuation or chinese neighbours`() {
        listOf(
            "vx9527",        // 微信号直接跟数字，最常见
            "vx:9527",
            "加我vx",
            "vx多少",
            "VX",            // 大小写不敏感
        ).forEach { assertTrue("应命中：$it", IvyContactGuard.scan(it).blocked) }
    }

    @Test
    fun `vx does not hit when glued to ascii letters`() {
        // 极短的关键词不做边界判断就会把这类正常英文串全吃进来
        listOf(
            "avx512 is a cpu thing",
            "xvx",
            "vvx",
            "svx",
        ).forEach { assertFalse("不该命中：$it", IvyContactGuard.scan(it).blocked) }
    }

    // ---------- ③ QQ 渠道 ----------

    @Test
    fun `qq is detected in all common spellings`() {
        listOf(
            "加个qq",
            "QQ多少",
            "Qq号给我",
            "qq号多少",
            "扣扣多少",
            "qq123456",
            "qq:123456",
            "用qq聊",
        ).forEach { assertTrue("应命中：$it", IvyContactGuard.scan(it).blocked) }
    }

    @Test
    fun `qq does not hit inside ordinary english words`() {
        // ★ 本用例是整张表里最容易回归的一条：
        //   若把「qq」当成裸子串匹配，"abqqcd"、"qqq" 这类都会误报。
        listOf(
            "abqqcd",
            "qqq",
            "webqqq",
            "he said zzqqzz loudly",
        ).forEach { assertFalse("不该命中：$it", IvyContactGuard.scan(it).blocked) }
    }

    @Test
    fun `qq channel is distinct from wechat channel`() {
        val v = IvyContactGuard.scan("加我qq吧")
        assertEquals(setOf(Channel.QQ), v.channels)
    }

    // ---------- ④ 明确的交换方式短语 ----------

    @Test
    fun `explicit contact exchange phrases are detected`() {
        listOf(
            "留个联系方式吧",
            "交换一下联系方式",
            "怎么联系你",
            "加个联系",
            "留个号呗",
        ).forEach {
            val v = IvyContactGuard.scan(it)
            assertTrue("应命中：$it", v.blocked)
            assertEquals("应命中 contact_exchange：$it", setOf(Channel.CONTACT_EXCHANGE), v.channels)
        }
    }

    @Test
    fun `channel codes are the documented ones`() {
        assertEquals("wechat", Channel.WECHAT.code)
        assertEquals("qq", Channel.QQ.code)
        assertEquals("contact_exchange", Channel.CONTACT_EXCHANGE.code)
    }

    // ---------- ⑤ 宁可拦截提及：否定句 / 混合句 ----------

    @Test
    fun `negated offers still block instead of being exempted`() {
        // ★ 刻意不做「有否定词就整体豁免」。
        //   「微信不方便，加QQ吧」这种句子里否定词和关键词搅在一起，
        //   任何整体豁免规则都会把它漏掉；而误拦只是多一条日志。
        listOf(
            "不想加微信",
            "微信就算了",
            "别加我qq",
            "不加微信也行",
            "我没微信",
        ).forEach { assertTrue("应命中：$it", IvyContactGuard.scan(it).blocked) }
    }

    @Test
    fun `mixed sentence reports every channel it touches`() {
        // 一句话里同时踩到两个渠道 → 两个都报，不因为先命中一个就提前返回
        val v = IvyContactGuard.scan("微信不方便的话，加QQ也行")
        assertTrue(v.blocked)
        assertEquals(setOf(Channel.WECHAT, Channel.QQ), v.channels)
        assertEquals(2, v.hits.size)
    }

    @Test
    fun `mixed sentence also catches contact exchange alongside a channel`() {
        val v = IvyContactGuard.scan("留个联系方式，微信或qq都行")
        assertEquals(
            setOf(Channel.WECHAT, Channel.QQ, Channel.CONTACT_EXCHANGE),
            v.channels,
        )
    }

    // ---------- ⑥ 归一化细节 ----------

    @Test
    fun `zero width characters cannot bypass detection`() {
        // 插零宽空格是老写法了，NFKC 之后再删 FORMAT 类字符
        assertTrue(IvyContactGuard.scan("微\u200B信").blocked)
        assertTrue(IvyContactGuard.scan("微\uFEFF信").blocked)
    }

    @Test
    fun `spaces between chinese characters do not bypass detection`() {
        assertTrue(IvyContactGuard.scan("微 信 多 少").blocked)
    }

    @Test
    fun `spaces inside an ascii keyword are not treated as a hit`() {
        // 反过来：ASCII 关键词必须连续书写，否则普通英文句子会误报
        assertFalse(IvyContactGuard.scan("we chat every day").blocked)
        assertFalse(IvyContactGuard.scan("we chat").blocked)
        assertFalse(IvyContactGuard.scan("v x").blocked)
    }

    @Test
    fun `normalize lowercases and collapses whitespace`() {
        assertEquals("we chat", IvyContactGuard.normalize("  We   Chat ", keepWhitespace = true))
        assertEquals("we chat", IvyContactGuard.normalize("We\tChat", keepWhitespace = true))
        assertEquals("wechat", IvyContactGuard.normalize("  We   Chat ", keepWhitespace = false))
        assertEquals("vx", IvyContactGuard.normalize("ＶＸ", keepWhitespace = false))
    }

    // ---------- ⑦ 空输入 / 纯函数 ----------

    @Test
    fun `blank input never blocks`() {
        listOf("", "   ", "\n\t", "\u200B").forEach {
            val v = IvyContactGuard.scan(it)
            assertFalse("不该命中：[$it]", v.blocked)
            assertTrue("没命中也要有说明", v.note.isNotBlank())
            assertEquals(emptySet<Channel>(), v.channels)
        }
    }

    @Test
    fun `ordinary chat is not blocked`() {
        listOf(
            "刚下班，好累",
            "今天下雨了",
            "你周末干嘛",
            "哈哈哈哈",
        ).forEach { assertFalse("不该命中：$it", IvyContactGuard.scan(it).blocked) }
    }

    @Test
    fun `scan is pure and repeatable`() {
        val text = "加个微信吧"
        assertEquals(IvyContactGuard.scan(text), IvyContactGuard.scan(text))
        assertNotEquals(IvyContactGuard.scan("加个微信吧"), IvyContactGuard.scan("刚下班"))
    }

    @Test
    fun `mentionsContact matches scan blocked`() {
        listOf("加个微信", "刚下班", "qq多少", "").forEach {
            assertEquals(
                "mentionsContact 应与 scan().blocked 一致：[$it]",
                IvyContactGuard.scan(it).blocked,
                IvyContactGuard.mentionsContact(it),
            )
        }
    }

    // ---------- ⑧ 多段文本合并 ----------

    @Test
    fun `scanAll merges channels across messages without duplicates`() {
        val v = IvyContactGuard.scanAll(
            listOf("刚下班", "加个微信吧", "微信多少", "我qq也行"),
        )
        assertEquals(setOf(Channel.WECHAT, Channel.QQ), v.channels)
        assertEquals(2, v.hits.size)      // 微信说了两次，只报一条
    }

    @Test
    fun `scanAll on empty or clean input never blocks`() {
        assertFalse(IvyContactGuard.scanAll(emptyList()).blocked)
        assertFalse(IvyContactGuard.scanAll(listOf("刚下班", "今天好冷")).blocked)
    }

    // ---------- ⑨ 结构约束：没有发送出口 ----------

    @Test
    fun `verdict carries no send semantics`() {
        // 本期 Verdict 只有 hits/blocked/channels/note 四个只读视角，
        // 没有任何「已回复 / 已发送」状态，也没有目标会话字段。
        val v = IvyContactGuard.scan("加个微信")
        assertEquals(1, v.hits.size)
        assertEquals(Channel.WECHAT, v.hits.first().channel)
        assertTrue(v.hits.first().note.isNotBlank())
        assertTrue("命中时 note 要能直接写日志", v.note.contains("微信"))
        // 默认构造 = 什么都没提到
        assertFalse(IvyContactGuard.Verdict().blocked)
    }
}
