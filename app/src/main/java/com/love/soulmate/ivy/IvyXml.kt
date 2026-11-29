package com.love.soulmate.ivy

import org.w3c.dom.Element
import org.w3c.dom.Node
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 青藤两个 XML 解析器共用的**安全工具**（[IvyConversationList] / [IvyChatDetail]）。
 *
 * ★ 改这里 = 改两处，这是**刻意的设计**。
 *   这份代码原本在两个解析器里各有一份**逐字重复**的拷贝（会话列表一份、会话详情一份）。
 *   它是全项目安全等级最高的一段：XXE / 外部实体 / 外部 DTD 的防线全在这里。
 *   两份拷贝意味着「改一处忘一处」—— 那种漏洞不会有任何测试报警，
 *   只会在某一天被人用一份带 `<!ENTITY` 的 dump 打开。所以必须只有一份。
 *
 * ── 这里放什么 / 不放什么 ──
 *   放：**与「哪个界面」无关**的东西 —— 安全检查、加固过的 factory、DOM 取值小工具、
 *       bounds 正则。两个解析器对它们的语义要求完全一致。
 *   不放：任何跟会话列表 / 会话详情结构有关的东西（`conversation_rv`、`recycler_view`、
 *       行/item 的归属判断、方向判定）。那些是两个界面的**不同事实**，
 *       合并它们等于把「这一屏是什么」的判据搞混。
 *
 * ── 搬运原则 ──
 *   本文件的代码是**纯搬运**，逻辑一字未改。两个解析器的行为测试
 *   （`IvyConversationListTest` / `IvyChatDetailTest`）在重构后**必须原样通过**，
 *   那就是这次搬运没有改变行为的证明。
 *
 * ★ 这里的成员用 `internal` 而不是 `private`：两个解析器在同一个模块里，而单测
 *   （`IvyXmlTest`）也要直接测 [secureFactory] 产出的 factory —— 那是本节最重要的
 *   安全断言，不能只靠 `parse()` 间接覆盖。
 */
internal object IvyXml {

    /**
     * u2 dump 里 bounds 的形状：`[x1,y1][x2,y2]`（允许负数）。
     *
     * ★ 只做**匹配**，不做任何区间合法性判断：`[3,4][1,2]`（反向）也照样匹配 ——
     *   谁是 x1/y1、这个矩形是否有面积，由调用方自己判（例如 `rectOf` / `boundsOf`）。
     *   在这里加「必须正向」的约束会悄悄改变两个解析器对畸形 dump 的处理。
     */
    internal val BOUNDS = Regex("""\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]""")

    /**
     * 字符串级的**前置安全拒**：出现 `<!DOCTYPE` / `<!ENTITY` 就整份拒绝。
     *
     * ★ 为什么要有这一道（而不是只靠 parser 的 feature）：
     *   `disallow-doctype-decl` 这类 feature 在某些实现上**设不上**
     *   （会抛 `ParserConfigurationException`），设不上就等于没保护。
     *   这里在解析器启动**之前**就挡掉，和 [secureFactory] 里的 feature 设置
     *   构成两道**互相独立**的防线 —— 任何一道失效，另一道还在。
     *
     * ★ 为什么大小写不敏感：XML 的 `DOCTYPE` 声明按规范是大写，但攻击面在于
     *   「解析器认不认小写」—— 各实现对 `<!doctype` 的容忍度并不一致，
     *   字符串匹配这一层不能替解析器做宽容假设。所以统一按不敏感匹配。
     */
    internal fun containsDoctypeOrEntity(xml: String): Boolean =
        xml.contains("<!DOCTYPE", ignoreCase = true) || xml.contains("<!ENTITY", ignoreCase = true)

    /**
     * 关掉一切「让 parser 去外面取东西」的能力。
     *
     * 逐个 feature 单独 try：不同实现支持的 feature 集合不一样，
     * 一个设不上不该让整条解析失败（真正的保护是 [containsDoctypeOrEntity] 那道前置拒）。
     * 属性名用字面量而不是 `XMLConstants.ACCESS_EXTERNAL_DTD` 常量，
     * 是为了在 Android 上也能跑（那个常量出现得比较晚）。
     */
    internal fun secureFactory(): DocumentBuilderFactory {
        val f = DocumentBuilderFactory.newInstance()

        // ★ 这三个属性在 Android 的 DocumentBuilderFactory 实现上**可能是 UnsupportedOperationException**，
        //   而不是静默失败：
        //     · `isXIncludeAware`（Android 19+ 才有，部分 ROM 的实现直接抛）
        //     · `isExpandEntityReferences`
        //     · `isNamespaceAware`（个别实现也会抛）
        //   ★★ 这是真实踩过的坑（lead 复核指出）：如果它们和 `newDocumentBuilder()` 待在同一个
        //   try 里，一次「设不上」就会被外层 catch 成 UNREADABLE_XML —— **整页永远解析失败**，
        //   而且日志上看起来像「dump 坏了」，极难查。
        //   所以：每一个都单独 try（helper 只管「能设就设」），**失败就跳过**。
        //   这些属性是**加固**，不是功能前提；真正的安全主防线是入口的 [containsDoctypeOrEntity]
        //   前置拒（在解析器启动之前就把 DOCTYPE/ENTITY 挡掉）+ 下面的 feature 设置。
        trySetFlag { f.isNamespaceAware = false }
        trySetFlag { f.isExpandEntityReferences = false }
        trySetFlag { f.isXIncludeAware = false }

        trySetFeature(f, "http://javax.xml.XMLConstants/feature/secure-processing", true)
        trySetFeature(f, "http://apache.org/xml/features/disallow-doctype-decl", true)
        trySetFeature(f, "http://xml.org/sax/features/external-general-entities", false)
        trySetFeature(f, "http://xml.org/sax/features/external-parameter-entities", false)
        trySetFeature(f, "http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        try {
            f.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "")
        } catch (_: Throwable) {
        }
        try {
            f.setAttribute("http://javax.xml.XMLConstants/property/accessExternalSchema", "")
        } catch (_: Throwable) {
        }
        return f
    }

    /**
     * 「能设就设」：实现不支持这个开关时跳过，绝不让它影响解析本身。
     *
     * 刻意**不加 inline**：`inline` 的 lambda 出现在 try/catch 里时，
     * Kotlin 对「可能带非局部返回的 lambda」有一堆约束，这里完全不需要那个优化，
     * 保持普通函数最稳。
     */
    private fun trySetFlag(block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
        }
    }

    private fun trySetFeature(f: DocumentBuilderFactory, name: String, on: Boolean) {
        try {
            f.setFeature(name, on)
        } catch (_: Throwable) {
        }
    }

    // =====================================================================
    //  DOM 小工具
    // =====================================================================

    /**
     * 短 rid：`com.wepie.ivy:id/foo` → `foo`。
     *
     * 没有 `/` 的短名原样返回（`substringAfterLast` 在没有分隔符时返回整串）；
     * 空属性 → 空串。**这两个边界都是刻意的**：本层「读不到就当没有」，不做兜底猜测。
     */
    internal fun ridOf(el: Element): String =
        el.getAttribute("resource-id").trim().substringAfterLast('/').trim()

    internal fun pkgOf(el: Element): String = el.getAttribute("package").trim()

    internal fun textOf(el: Element): String = el.getAttribute("text").trim()

    /** 直接子元素（跳过文本/注释节点），文档顺序 */
    internal fun elementChildren(el: Element): List<Element> {
        val kids = el.childNodes
        val out = ArrayList<Element>(kids.length)
        for (i in 0 until kids.length) {
            val n = kids.item(i)
            if (n != null && n.nodeType == Node.ELEMENT_NODE) out.add(n as Element)
        }
        return out
    }
}
