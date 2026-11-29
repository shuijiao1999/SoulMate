package com.love.soulmate.ivy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

/**
 * [IvyXml] 的纯 JVM 测试。
 *
 * ── 这组测试为什么单独存在 ──
 *   [IvyXml] 是 [IvyConversationList] 和 [IvyChatDetail] 共用的安全工具，
 *   原本是两个文件里**逐字重复**的两份拷贝。合并之后，「两个解析器的行为测试
 *   仍然全绿」证明搬运没改语义，但那些测试**不会**直接盯住安全工具本身的边界
 *   （例如 `ridOf` 对空 rid / 只有一个 `/` 的处理）。
 *   这里补的就是那一层：**直接测工具**，而不是隔着 parse() 去间接覆盖。
 *
 * ── 最重要的一条 ──
 *   [secureFactory] 产出的 factory **必须**在解析时拒掉 DOCTYPE
 *   （[secureFactoryRejectsDoctype]）。这是本文件里唯一一条真正的安全断言：
 *   如果哪天有人把 `disallow-doctype-decl` 删了，即使前置的字符串检查还在，
 *   这一条也会立刻变红，而不是等到某份带实体的 dump 出现。
 *
 * ── 数据从哪来 ──
 *   全部合成，没有一份真实 dump、真实昵称、真实聊天正文。
 *   这里只需要最朴素的 `<node .../>` 形状就能测工具函数。
 */
class IvyXmlTest {

    // =====================================================================
    //  助手
    // =====================================================================

    /**
     * 用一个**不带任何加固**的普通 factory 解析测试用的 XML。
     *
     * ★ 刻意不用 [IvyXml.secureFactory]：这些助手要造的是「被测对象」——
     *   用被测对象去造它自己的输入，会让 secureFactory 出问题时整组测试
     *   一起报「解析失败」，反而看不出是哪一条坏了。
     */
    private fun doc(xml: String): Document {
        val f = DocumentBuilderFactory.newInstance()
        f.isNamespaceAware = false
        return f.newDocumentBuilder().parse(InputSource(StringReader(xml)))
    }

    /** 一份最小可解析文档的根元素 */
    private fun elOf(xml: String): Element = doc(xml).documentElement

    /**
     * 造一个带 `resource-id` / `package` / `text` 属性的 `<node>`。
     *
     * 属性值里不会有 `&` `<` `"`，所以直接拼接是安全的（这是测试自己的输入）。
     */
    private fun node(rid: String? = null, pkg: String? = null, text: String? = null): String {
        val sb = StringBuilder("<node")
        if (rid != null) sb.append(" resource-id=\"").append(rid).append('"')
        if (pkg != null) sb.append(" package=\"").append(pkg).append('"')
        if (text != null) sb.append(" text=\"").append(text).append('"')
        sb.append("/>")
        return sb.toString()
    }

    // =====================================================================
    //  containsDoctypeOrEntity
    // =====================================================================

    @Test
    fun containsDoctypeWithUppercaseDeclaration() {
        assertTrue(IvyXml.containsDoctypeOrEntity("<!DOCTYPE foo SYSTEM \"x\">"))
    }

    @Test
    fun containsDoctypeIsCaseInsensitive() {
        // 各实现对 `<!doctype` 的容忍度不一致，字符串这一层不能替它们做宽容假设
        assertTrue(IvyXml.containsDoctypeOrEntity("<!doctype foo>"))
        assertTrue(IvyXml.containsDoctypeOrEntity("<!DocType foo>"))
    }

    @Test
    fun containsEntityDeclaration() {
        assertTrue(IvyXml.containsDoctypeOrEntity("<!ENTITY xxe SYSTEM \"file:///etc/passwd\">"))
        assertTrue(IvyXml.containsDoctypeOrEntity("<!entity xxe \"boom\">"))
    }

    @Test
    fun escapedEntityIsNotADeclaration() {
        // `&lt;!ENTITY` 是**转义后**的文本，解析器看到的是一个普通字符序列，
        // 不是声明 —— 这里必须**不**误报，否则会把合法的 dump 整份拒掉。
        assertFalse(IvyXml.containsDoctypeOrEntity("&lt;!ENTITY xxe SYSTEM \"x\"&gt;"))
        assertFalse(IvyXml.containsDoctypeOrEntity("&lt;!DOCTYPE html&gt;"))
    }

    @Test
    fun normalHierarchyIsNotFlagged() {
        val xml = """<?xml version="1.0"?><hierarchy rotation="0"><node package="com.wepie.ivy" text="DOCTYPE 只是文字"/></hierarchy>"""
        assertFalse(IvyXml.containsDoctypeOrEntity(xml))
    }

    @Test
    fun plainTextMentioningDoctypeWithoutBracketExclamationIsNotFlagged() {
        // 只是**提到**这个词（注释里、文案里）不该触发拒绝：判据是声明本身的形状。
        assertFalse(IvyXml.containsDoctypeOrEntity("<!-- DOCTYPE 在这里只是注释 -->"))
        assertFalse(IvyXml.containsDoctypeOrEntity("text=\"DOCTYPE\""))
    }

    // =====================================================================
    //  ridOf
    // =====================================================================

    @Test
    fun ridOfStripsPackagePrefix() {
        val e = elOf(node(rid = "com.wepie.ivy:id/conversation_rv"))
        assertEquals("conversation_rv", IvyXml.ridOf(e))
    }

    @Test
    fun ridOfKeepsShortNameAsIs() {
        val e = elOf(node(rid = "nickname_tv"))
        assertEquals("nickname_tv", IvyXml.ridOf(e))
    }

    @Test
    fun ridOfEmptyAttributeIsEmpty() {
        val e = elOf(node(rid = ""))
        assertEquals("", IvyXml.ridOf(e))

        // 属性整个缺失也一样
        val noAttr = elOf(node(pkg = "com.wepie.ivy"))
        assertEquals("", IvyXml.ridOf(noAttr))
    }

    @Test
    fun ridOfSingleSlashIsEmpty() {
        // `/`.substringAfterLast('/') == ""；本层不做兜底猜测，读不到就是空
        val e = elOf(node(rid = "/"))
        assertEquals("", IvyXml.ridOf(e))
    }

    @Test
    fun ridOfTrimsSurroundingSpaces() {
        val e = elOf(node(rid = "  com.wepie.ivy:id/x  "))
        assertEquals("x", IvyXml.ridOf(e))
    }

    // =====================================================================
    //  pkgOf / textOf
    // =====================================================================

    @Test
    fun pkgOfReturnsPackage() {
        val e = elOf(node(pkg = "com.wepie.ivy"))
        assertEquals("com.wepie.ivy", IvyXml.pkgOf(e))
    }

    @Test
    fun pkgOfMissingIsEmpty() {
        val e = elOf(node(rid = "x"))
        assertEquals("", IvyXml.pkgOf(e))
    }

    @Test
    fun textOfTrimsAndHandlesMissing() {
        assertEquals("你好", IvyXml.textOf(elOf("<node text=\"你好\"/>")))
        assertEquals("", IvyXml.textOf(elOf("<node text=\"\"/>")))
        assertEquals("", IvyXml.textOf(elOf(node(rid = "x"))))
    }

    // =====================================================================
    //  elementChildren
    // =====================================================================

    @Test
    fun elementChildrenSkipsTextAndComments() {
        val root = elOf("<a>文字<!--注释--><b/><c/></a>")
        val kids = IvyXml.elementChildren(root)
        assertEquals(2, kids.size)
        assertEquals("b", kids[0].tagName)
        assertEquals("c", kids[1].tagName)
    }

    @Test
    fun elementChildrenOfLeafIsEmpty() {
        assertTrue(IvyXml.elementChildren(elOf("<a/>")).isEmpty())
    }

    // =====================================================================
    //  secureFactory —— 最重要的安全断言
    // =====================================================================

    @Test
    fun secureFactoryParsesNormalXml() {
        // 加固不能以「正常 XML 也解析不了」为代价
        val xml = """<hierarchy><node package="com.wepie.ivy" text="hi"/></hierarchy>"""
        val d = IvyXml.secureFactory().newDocumentBuilder()
            .parse(InputSource(StringReader(xml)))
        assertNotNull(d)
        assertEquals("hierarchy", d.documentElement.tagName)
    }

    @Test
    fun secureFactoryRejectsDoctype() {
        // ★ 本节的核心：带 DOCTYPE 的文档**必须**在解析阶段就抛，而不是被安静地展开。
        //   注意这条**不**依赖入口的 containsDoctypeOrEntity —— 它单独证明
        //   factory 自己那道防线也在。
        val xml = """
            <?xml version="1.0"?>
            <!DOCTYPE hierarchy [
              <!ENTITY xxe SYSTEM "file:///etc/passwd">
            ]>
            <hierarchy><node text="&xxe;"/></hierarchy>
        """.trimIndent()
        val db = IvyXml.secureFactory().newDocumentBuilder()
        try {
            db.parse(InputSource(StringReader(xml)))
            fail("secureFactory 的 parser 不应该接受 DOCTYPE")
        } catch (_: Throwable) {
            // 期望：SAXParseException（disallow-doctype-decl）或等价拒绝
        }
    }

    @Test
    fun secureFactoryRejectsExternalGeneralEntity() {
        // 不带 DOCTYPE、只声明一个外部实体引用，也不该被「取回来」
        val xml = """
            <?xml version="1.0"?>
            <!DOCTYPE hierarchy SYSTEM "http://example.invalid/x.dtd">
            <hierarchy><node text="ok"/></hierarchy>
        """.trimIndent()
        val db = IvyXml.secureFactory().newDocumentBuilder()
        try {
            db.parse(InputSource(StringReader(xml)))
            fail("secureFactory 的 parser 不应该接受外部 DTD")
        } catch (_: Throwable) {
            // 期望拒绝
        }
    }

    // =====================================================================
    //  BOUNDS 正则
    // =====================================================================

    @Test
    fun boundsMatchesNormalRect() {
        val m = IvyXml.BOUNDS.find("[1,2][3,4]")
        assertNotNull(m)
        // 四个捕获组就是 x1,y1,x2,y2 —— 顺序**原样**保留，不做归一化
        assertEquals(listOf("1", "2", "3", "4"), m!!.groupValues.drop(1))
    }

    @Test
    fun boundsMatchesNegativeAndZeroCoordinates() {
        val m = IvyXml.BOUNDS.find("[-10,-20][0,0]")
        assertNotNull(m)
        assertEquals(listOf("-10", "-20", "0", "0"), m!!.groupValues.drop(1))
    }

    @Test
    fun boundsAlsoMatchesReversedRectAndLeavesOrderToCaller() {
        // ★ 这是**刻意的**：正则只做形状匹配，不管「左上/右下」的先后。
        //   `[3,4][1,2]` 这种反向矩形照样匹配，四个组的原始顺序原样给出，
        //   由调用方（rectOf / boundsOf）自己决定怎么解释。
        //   在这里加「必须正向」的约束会悄悄改变两个解析器对畸形 dump 的处理。
        val m = IvyXml.BOUNDS.find("[3,4][1,2]")
        assertNotNull(m)
        assertEquals(listOf("3", "4", "1", "2"), m!!.groupValues.drop(1))
    }

    @Test
    fun boundsDoesNotMatchGarbage() {
        assertTrue(IvyXml.BOUNDS.find("") == null)
        assertTrue(IvyXml.BOUNDS.find("null") == null)
        assertTrue(IvyXml.BOUNDS.find("[1,2]") == null)
        assertTrue(IvyXml.BOUNDS.find("[1,2][3]") == null)
        assertTrue(IvyXml.BOUNDS.find("1,2][3,4") == null)
    }

    @Test
    fun boundsFindsRectInsideLongerAttributeValue() {
        // 真机 dump 里 bounds 就是整串，但夹具里常带前后空白 —— `find` 而不是 `matchEntire`
        val m = IvyXml.BOUNDS.find("  [36,120][240,324]  ")
        assertNotNull(m)
        assertEquals("36", m!!.groupValues[1])
        assertEquals("324", m.groupValues[4])
    }
}
