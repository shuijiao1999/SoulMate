package com.love.soulmate.ivy

import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader

/**
 * 青藤之恋「消息」页会话列表的**纯 JVM 结构解析**（2026-11-28）。
 *
 * ── 它是什么 / 不是什么 ──
 *   是：把一次 `u2 dumpWindowHierarchy` 的 XML 里**已经实测确认过的那点结构**
 *       翻译成「这一屏有哪些可以进一步处理的会话行」。
 *   不是：不做任何 UI 动作、不点、不滑、不发送、不读库、不调模型。
 *        没有 `import android.*`，可以直接在 JVM 单测里跑（见
 *        `app/src/test/java/com/love/soulmate/ivy/IvyConversationListTest.kt`）。
 *
 * ── 唯一的真机依据 ──
 *   `takeover-tmp/q_ivy_stuck.xml`（1368×3192，魅族 21 Pro，青藤 5.64.5，
 *   2026-11-27 21:58）—— 全部青藤 dump 里**唯一**一份「消息」页：
 *     · `conversation_rv`（RecyclerView）是会话列表容器；
 *     · 每个会话行是它的**直接子节点**，一个 `clickable=true` 的无 rid `ViewGroup`；
 *     · 行内 `conversation_info_block1` 包 `nickname_tv` / `user_status_tv` / `timestamp_tv`；
 *     · 行内 `conversation_info_block2` 包 `content_tv`（最后一句预览）；
 *     · 左侧 `head_icon_view`。
 *   **除这一份之外，会话内页（气泡/输入框/发送）连一份 dump 都没有**，
 *   所以本文件刻意只碰列表，一个字节都不猜会话页。
 *
 * ── 四条硬约束（对应「未知一律拒绝」）──
 *   ① **只认 `package == "com.wepie.ivy"` 的节点**。包名缺失/不同的节点一律当外部节点，
 *      既不参与定位 `conversation_rv`，也不参与行内字段读取（宁可这一屏放弃）。
 *   ② **只认唯一一个 `conversation_rv`**。0 个 = 这一屏不是消息页；
 *      ≥2 个 = 结构不可信（可能是叠层/别的页），两种都整页拒绝，不挑一个用。
 *   ③ **只用 XML 层级归属，不用坐标**。行的边界 = 它是不是 `conversation_rv` 的直接子节点；
 *      字段的归属 = 它是不是该行（或 `conversation_info_block1/2`）的后代。
 *      `bounds` 会被读出**仅用于日志定位**，**绝不参与任何判断** —— 换机型不会错，
 *      但也不存在「按 y 切行」这种会串行的逻辑。
 *   ④ **同一种节点必须唯一命中，绝不「取首个」**（2026-11-28 复核修正）。
 *      行内出现两个 `conversation_info_block1`、或 block1 里两个 `nickname_tv`、
 *      或 block2 里两个 `content_tv` 时，取第一个就等于**猜**这是谁 ——
 *      那正是「结构不明必须拒绝」要防的东西。详见 [uniqueByRid]。
 *   另外根节点必须是 `<hierarchy>`：那不是 u2/uiautomator 的 dump，就不当界面树看。
 *
 * ── 输出什么 / 坚决不输出什么 ──
 *   输出：[Candidate] —— 昵称 + 行序号 + 行的 bounds（仅供日志）+ **未读**。
 *   **未读以 `badge_view_num` 纯数字为准，2026-11-28 平板实测**：
 *   行的子树里 `badge_view_num.text` 是纯数字 → 该行未读；没有这个节点、
 *   或它的 text 为空/非纯数字（如 `99+`）→ 已读。
 *   ★ `badge_view`（无 `_num` 后缀）是**容器**，text 恒空，**绝不当未读依据**。
 *   ★ 早先「60 份 dump 里会话行上没有任何未读节点」的结论是**样本不足**，
 *     已在 2026-11-28 平板实测上被推翻 —— 那份结论连同「不输出未读」一起作废。
 *   不输出：
 *     · **预览正文**（`content_tv` 的原文）—— 一行都不留，连字段都没有。
 *       它只被用来判断「这一行渲染完整了吗」（`hasPreview`），判断完就丢。
 *     · **方向**（这条最后一句是谁说的）。列表里只有一段预览文本，没有左右气泡、
 *       没有方向信息；任何「看似是她说/我说的」结论都是猜。本文件不猜。
 *
 * ── 「短生命周期候选」是什么意思（很重要，别拿它当身份）──
 *   一个 [Candidate] 只对**产出它的那一份 dump** 有效：
 *     · 不能入库、不能当人去重键、不能跨轮次比对；
 *     · 昵称在这套 App 里并不唯一（实测同屏会出现重名与官方号），所以本文件
 *       只要发现同一屏里昵称重复，就把**所有**同名的行都判掉（[Reason.DUPLICATE_NAME]），
 *       而不是挑一个「更可信的」。身份不明 → 不发。
 *     · 进会话之后必须**用会话页自己的标题再核对一次身份**，那是调用方的事，
 *       本文件无法替代（也没有会话页证据）。
 */
object IvyConversationList {

    /** 目标 App 包名（和 [IvyBot.PKG] 一致，这里重新声明是为了本文件不依赖 Android 层） */
    const val PKG: String = "com.wepie.ivy"

    private const val NODE = "node"

    /** u2 / uiautomator dump 的根标记；不是它就当「这不是界面树」 */
    private const val HIERARCHY_ROOT = "hierarchy"

    /** 会话列表容器（实测唯一） */
    private const val RID_LIST = "conversation_rv"

    /** 行内的两段容器：真人会话行**必须有** block1；block2 装预览 */
    private const val RID_BLOCK1 = "conversation_info_block1"
    private const val RID_BLOCK2 = "conversation_info_block2"

    private const val RID_NAME = "nickname_tv"
    private const val RID_TIME = "timestamp_tv"
    private const val RID_PREVIEW = "content_tv"
    private const val RID_STATUS = "user_status_tv"

    /**
     * 未读角标的 rid（2026-11-28 平板实测）。
     *
     * `badge_view_num` 的 `text` 是**纯数字**（如 `"3"`）→ 该行有未读。
     * ★ 不要用 `badge_view`（无 `_num` 后缀）：那是**容器**，text 恒空，
     *   拿它当依据会把所有行都判成已读（甚至反过来把容器本身读成未读证据）。
     */
    private const val RID_UNREAD_BADGE = "badge_view_num"

    /**
     * 聚合行（不是某一个人）的两个特征。
     *
     * 实测两种聚合行：
     *   · 「喜欢我的人（N人）」—— 带 `view_btn`（「查看」）+ `content_flipper`（轮播）；
     *   · 「心动信号」这类 —— 昵称和预览**直接挂在行上**，没有 block1/block2。
     * 后者由「必须有 block1」这条结构要求兜住（见 [decideRow]）。
     */
    private const val RID_VIEW_BTN = "view_btn"
    private const val RID_FLIPPER = "content_flipper"

    /**
     * 「小纸条」入口行。
     *
     * 实测它的昵称就是「小纸条消息」，点进去是**一次性小纸条**语义，
     * 和「回对方最后一条」完全是两件事，所以在这里就剔掉，不让它进候选。
     * 只做「包含」判断，不认识更细的文案 —— 读不出就靠结构兜（没有 block1 → 聚合）。
     */
    private val PAPER_NOTE_MARKERS: List<String> = listOf("小纸条")

    // =====================================================================
    //  对外结果
    // =====================================================================

    /**
     * 整页级别被拒的原因。
     *
     * 出现任何一个，[Result.candidates] **一定是空的** ——
     * 调用方不需要也不应该再看列表内容。
     */
    enum class Reason {
        /** 输入是空串 / 全空白 */
        BLANK_INPUT,

        /** 含 `<!DOCTYPE` / `<!ENTITY`：直接拒绝，不做任何解析尝试 */
        UNSAFE_XML,

        /** XML 根本解析不了（截断、非法字符、不是 XML） */
        UNREADABLE_XML,

        /** 根节点不是 `<hierarchy>`：不是 u2/uiautomator dump，结构无从谈起 */
        NOT_A_HIERARCHY,

        /** 一个 `conversation_rv` 都没有：这一屏不是「消息」页 */
        NO_CONVERSATION_LIST,

        /** 出现多个 `conversation_rv`：结构不可信，整页拒绝 */
        MULTIPLE_CONVERSATION_LIST,

        // ---- 行级别 ----
        /** 行节点不属于青藤（别的 App 的悬浮层/叠加节点），一律不算 */
        NOT_OUR_PACKAGE,

        /** 行容器不可点（滚动占位/装饰），不当会话行 */
        NOT_A_ROW,

        /** 聚合行（「喜欢我的人」「心动信号」这类，不是某个人） */
        AGGREGATE_ROW,

        /** 官方号（行内有非空 `user_status_tv`） */
        OFFICIAL_ROW,

        /** 「小纸条」入口行（一次性小纸条，不是会话回复） */
        PAPER_NOTE_ROW,

        /** 同屏昵称重复 → 身份不可判定，全部同名的行都拒 */
        DUPLICATE_NAME,

        /**
         * 结构不明：同一行里 block1/block2 出现多次，或 block1 里的昵称/时间出现多次、
         * block2 里的预览出现多次。
         *
         * 为什么不「取首个」：那是在猜「哪个才是这个人的」。本文件的职责就是
         * 「结构不明 → 拒绝」，猜一次就把 inbound 的安全前提破了。
         */
        AMBIGUOUS_ROW,

        /** 字段不全：昵称/时间/预览任一为空 —— 行没渲染完整，语境未知 */
        INCOMPLETE_ROW,
    }

    /**
     * 一条**短生命周期**候选。
     *
     * @param rowIndex 该行在 `conversation_rv` 直接子节点里的序号（0 起，文档顺序）。
     *   只用来说明「是这一屏的第几行」，**不是身份、不要入库**。
     * @param name 昵称原文（可靠读取到的那个）
     * @param rowTop / @param rowBottom 行容器的 bounds，**仅供日志定位**，不参与判断；
     *   读不到 bounds 时是 0（此时仍然是有效候选，见下）
     * @param unread 这一行**有没有未读**（详见 [RID_UNREAD_BADGE]）：
     *   行子树里任一 `badge_view_num` 的 `text.trim()` 非空且**全是数字** → true。
     *   ★ 刻意保守：`"99+"` 这类非纯数字按**已读**处理（见 [hasDigitOnlyBadge]）。
     *   ★ 追加在最后一个字段并带默认值，是为了**不改现有调用点**；
     *   前四个字段的名字/顺序/语义保持原样。
     */
    data class Candidate(
        val rowIndex: Int,
        val name: String,
        val rowTop: Int = 0,
        val rowBottom: Int = 0,
        val unread: Boolean = false,
    )

    /** 一条被拒的行（只留原因和昵称，**不留预览正文**） */
    data class Rejected(
        val rowIndex: Int,
        val reason: Reason,
        val name: String = "",
    )

    /**
     * 一次解析的完整结果。
     *
     * @param pageReject 非 null = 整页不可用，`candidates` 必为空
     * @param candidates 可以进入下一步（进会话核对身份）的行，文档顺序
     * @param rejected   被拒的行及原因（用于日志「为什么这一屏只认了 N 行」）
     */
    data class Result(
        val pageReject: Reason? = null,
        val candidates: List<Candidate> = emptyList(),
        val rejected: List<Rejected> = emptyList(),
    ) {
        /** 这一屏可用（不是因为整页原因被拒） */
        val pageUsable: Boolean get() = pageReject == null
    }

    // =====================================================================
    //  入口
    // =====================================================================

    /**
     * 解析一份 dump。
     *
     * 永不抛异常：任何失败都折成 [Result.pageReject]。
     */
    fun parse(xml: String): Result {
        if (xml.isBlank()) return Result(pageReject = Reason.BLANK_INPUT)

        // ① 先做字符串级安全检查，再谈解析。
        //    为什么不只依赖 parser 的 disallow-doctype-decl：那个 feature 在某些
        //    实现上设不上（会抛 ParserConfigurationException），设不上就等于没保护。
        //    这里在**入口**就拒，和后面的 feature 设置构成两道独立防线。
        if (IvyXml.containsDoctypeOrEntity(xml)) return Result(pageReject = Reason.UNSAFE_XML)

        val doc = try {
            val f = IvyXml.secureFactory()
            val db = f.newDocumentBuilder()
            // 显式用 InputSource：避免 parser 把字符串当 URI 去取外部资源
            db.parse(InputSource(StringReader(xml)))
        } catch (_: Throwable) {
            return Result(pageReject = Reason.UNREADABLE_XML)
        }

        val root: Element = doc.documentElement ?: return Result(pageReject = Reason.UNREADABLE_XML)

        // ② 根必须是 <hierarchy>。
        //    为什么单独判：u2 / `uiautomator dump` 的产物恒以 `<hierarchy>` 为根。
        //    根不是它 → 这份输入根本不是界面树（可能是错误文本被当成 XML、
        //    或者别的接口的返回），里面「碰巧」出现 conversation_rv 也不能信。
        if (root.tagName != HIERARCHY_ROOT) return Result(pageReject = Reason.NOT_A_HIERARCHY)

        // ③ 只收青藤自己的节点（约束 ①）
        val all = root.getElementsByTagName(NODE)
        val ivyNodes = ArrayList<Element>(all.length)
        for (i in 0 until all.length) {
            val e = all.item(i) as? Element ?: continue
            if (IvyXml.pkgOf(e) == PKG) ivyNodes.add(e)
        }

        // ④ 唯一 conversation_rv（约束 ②）
        val lists = ivyNodes.filter { IvyXml.ridOf(it) == RID_LIST }
        if (lists.isEmpty()) return Result(pageReject = Reason.NO_CONVERSATION_LIST)
        if (lists.size > 1) return Result(pageReject = Reason.MULTIPLE_CONVERSATION_LIST)

        // ⑤ 行 = conversation_rv 的直接子元素（约束 ③：纯层级，不看坐标）
        val rows = IvyXml.elementChildren(lists[0])

        // ⑥ 逐行取事实（不判去留）
        val facts = rows.mapIndexed { i, el -> readRow(i, el) }

        // ⑦ 同屏重名统计：统计范围是**所有**读到昵称的行，包括已被结构/官方/聚合判掉的行。
        //    方向是保守的：宁可把一个可以回的真人判成「身份不明」，
        //    也不能在同名两行里挑一个去开聊。
        val nameCount = HashMap<String, Int>()
        for (f in facts) {
            val n = f.name
            if (n.isNotEmpty()) nameCount[n] = (nameCount[n] ?: 0) + 1
        }

        // ⑧ 逐行定去留
        val out = ArrayList<Candidate>(facts.size)
        val rej = ArrayList<Rejected>(0)
        for (f in facts) {
            val verdict = decideRow(f, nameCount)
            if (verdict == null) {
                out.add(Candidate(f.index, f.name, f.rowTop, f.rowBottom, f.unread))
            } else {
                rej.add(Rejected(f.index, verdict, f.name))
            }
        }
        return Result(null, out, rej)
    }

    // =====================================================================
    //  安全 XML / DOM 小工具
    // =====================================================================
    //
    //  ★ 这一层原本是本文件里的一段私有拷贝，和 IvyChatDetail 的那份**逐字重复**。
    //    2026-11-28 全部搬到 [IvyXml]（改一处 = 改两处），这里只留调用。
    //    本文件不再持有任何 XML 安全逻辑，也不再有 DOM 取值实现。

    /**
     * 该元素子树里 rid 命中的节点**必须恰好一个**。
     *
     * ★ 为什么不能「取第一个」（lead 复核指出，这是原来的真实缺陷）：
     *   同一行里出现**两个** `conversation_info_block1` 或**两个** `nickname_tv` 时，
     *   「取首个」等于**猜**——猜哪个是这个人的名字。而这一层的唯一职责就是
     *   「结构不明就拒绝」，猜一次就把整个 inbound 安全前提破了（可能读到她人的名字、
     *   或者把另一行的字段拼到这一行上）。
     *   所以：0 个 → [Uniq.NONE]；≥2 个 → [Uniq.AMBIGUOUS]；恰好 1 个 → [Uniq.one]。
     *   调用方拿到 AMBIGUOUS 一律**整行拒**，不做任何「挑一个更可信」的补救。
     *
     * 层级归属不变：仍然只看后代（容忍 App 改版多套一层），但**个数必须唯一**。
     */
    private fun uniqueByRid(scope: Element, rid: String): Uniq {
        var found: Element? = null
        var count = 0
        // scope 自己也可能是目标节点（例如传进来的就是 block1）
        if (IvyXml.pkgOf(scope) == PKG && IvyXml.ridOf(scope) == rid) {
            found = scope
            count = 1
        }
        val ns = scope.getElementsByTagName(NODE)
        for (i in 0 until ns.length) {
            val e = ns.item(i) as? Element ?: continue
            // ★ 防御：`getElementsByTagName` 按规范只返回**后代**（不含自身），
            //   但这里用同一性再挡一次 —— 万一某个实现把自身也算进来，
            //   上面的自检就会重复计数，把「唯一」误判成「歧义」，白白拒掉好行。
            if (e === scope) continue
            if (IvyXml.pkgOf(e) != PKG || IvyXml.ridOf(e) != rid) continue
            count++
            if (found == null) found = e
        }
        return when {
            count == 0 -> Uniq.NONE
            count == 1 -> Uniq.one(found!!)
            else -> Uniq.AMBIGUOUS
        }
    }

    /**
     * 「恰好一个」的匹配结果。
     *
     * [NONE] 和 [AMBIGUOUS] 都是「拿不到可靠值」，但语义不同：
     * NONE = 这个字段没有（可能是不完整行）；AMBIGUOUS = 有多个、无法判定。
     * 两者在 [decideRow] 里都通向「拒绝」，只是原因不同，方便日志排查。
     */
    private class Uniq private constructor(val el: Element?, val ambiguous: Boolean) {
        companion object {
            val NONE = Uniq(null, false)
            val AMBIGUOUS = Uniq(null, true)
            fun one(e: Element) = Uniq(e, false)
        }
    }

    private fun hasRid(scope: Element, rid: String): Boolean {
        val ns = scope.getElementsByTagName(NODE)
        for (i in 0 until ns.length) {
            val e = ns.item(i) as? Element ?: continue
            if (IvyXml.pkgOf(e) == PKG && IvyXml.ridOf(e) == rid) return true
        }
        return false
    }

    /**
     * 这一行**有没有未读**：子树里**任一** `badge_view_num` 的 text 是纯数字。
     *
     * ── 为什么不是 [uniqueByRid]「必须唯一」──
     *   别的字段「多个 = 猜谁是谁」必须拒；未读不是身份，没有「串行」风险。
     *   而且这里的方向是**宁可错判未读**：判成未读最多是少扫一行（保守），
     *   漏判未读则会让「进入前仍有未读」那道闸失效。所以多个 badge 里
     *   **有一个是纯数字就算未读**，不做唯一性检查、也不因为出现多个而拒绝整行。
     *
     * ── 为什么 `"99+"` 算已读（刻意保守）──
     *   实测未读角标是纯数字（`"3"`）。`"99+"` 这种「超过 99」的形态**没有被真机验证过**，
     *   不是纯数字就不认 —— 本文件的规矩是「没实测过的形状不当证据」。
     *   代价是这类行会被当已读继续扫；换来的是**绝不**把「没渲染出来的角标文字」
     *   或任何含字母/符号的文案误当成未读。
     *
     * ── 为什么只认 `badge_view_num` ──
     *   `badge_view`（无 `_num` 后缀）是**容器**，text 恒空；把它当依据等于恒判已读。
     *   这里按 rid **精确相等**匹配，`badge_view` 天然不会被命中。
     */
    private fun hasDigitOnlyBadge(row: Element): Boolean {
        // scope 自己也可能是角标（防御：调用方传进来的就是角标节点时也成立）
        if (IvyXml.pkgOf(row) == PKG && IvyXml.ridOf(row) == RID_UNREAD_BADGE &&
            isDigitOnly(IvyXml.textOf(row))
        ) {
            return true
        }
        val ns = row.getElementsByTagName(NODE)
        for (i in 0 until ns.length) {
            val e = ns.item(i) as? Element ?: continue
            if (e === row) continue
            if (IvyXml.pkgOf(e) != PKG || IvyXml.ridOf(e) != RID_UNREAD_BADGE) continue
            if (isDigitOnly(IvyXml.textOf(e))) return true
        }
        return false
    }

    /**
     * 非空且**全是数字**（`"99+"`、`"3 条"`、`""` 都不是）。
     *
     * 用 `Char.isDigit()` 而不是 `in '0'..'9'`：全角/其它书写系统的数字也会被算成未读，
     * 方向仍然是「宁可错判未读」，不会因为角标字体差异漏判。
     */
    private fun isDigitOnly(s: String): Boolean =
        s.isNotEmpty() && s.all { it.isDigit() }

    private fun boundsOf(el: Element): Pair<Int, Int>? {
        val m = IvyXml.BOUNDS.find(el.getAttribute("bounds")) ?: return null
        val top = m.groupValues[2].toIntOrNull() ?: return null
        val bottom = m.groupValues[4].toIntOrNull() ?: return null
        return top to bottom
    }

    // =====================================================================
    //  行事实 / 去留
    // =====================================================================

    /**
     * 一行的原始事实。
     *
     * ★ 这里**故意不保存预览原文和时间原文**：它们只用来判「有没有」，
     *   保存下来就等于给「不小心把正文带进日志/上层」开了一个口子。
     */
    private class RowFacts(
        val index: Int,
        /** 行节点本身是否属于青藤（别的 App 的悬浮层会混进同一棵树） */
        val isOurs: Boolean,
        val clickable: Boolean,
        val rowTop: Int,
        val rowBottom: Int,
        /** 行内 block1/block2/字段的**唯一性**结论（0/1/多个） */
        val block1: Uniq,
        val block2: Uniq,
        /** 昵称（只在 block1 里找）；[nameAmbiguous] = true 时无意义 */
        val name: String,
        val nameAmbiguous: Boolean,
        val timeIsAmbiguous: Boolean,
        /** block1 里**恰好一个**非空时间 */
        val hasTime: Boolean,
        /** block2 里**恰好一个**非空预览 */
        val hasPreview: Boolean,
        val previewIsAmbiguous: Boolean,
        /** 行内有非空 `user_status_tv`（实测只有官方号有） */
        val hasStatus: Boolean,
        val hasViewBtn: Boolean,
        val hasFlipper: Boolean,
        /**
         * 行内有没有**纯数字**的 `badge_view_num`（未读证据，见 [hasDigitOnlyBadge]）。
         * ★ 只在**进候选**时才会被用上；被拒的行有这个值也不会影响别的行。
         */
        val unread: Boolean,
    )

    private fun readRow(index: Int, el: Element): RowFacts {
        // 行必须是可点的。实测真人行 clickable=true（部分还 long-clickable=true）；
        // 不可点的子元素不是会话行，不往下猜。
        val clickable = el.getAttribute("clickable").trim() == "true"

        val b1 = uniqueByRid(el, RID_BLOCK1)
        val b2 = uniqueByRid(el, RID_BLOCK2)

        // 昵称只在 block1 里找 —— 挂在行上的昵称是聚合行，不算「这个人的名字」。
        // block1 有多个 → 整个 block1 不可信 → 昵称/时间一律当「不可判定」。
        val nameUniq = b1.el?.let { uniqueByRid(it, RID_NAME) }
        val timeUniq = b1.el?.let { uniqueByRid(it, RID_TIME) }
        val previewUniq = b2.el?.let { uniqueByRid(it, RID_PREVIEW) }
        val statusUniq = b1.el?.let { uniqueByRid(it, RID_STATUS) }

        val nameAmbiguous = b1.ambiguous || nameUniq?.ambiguous == true
        val timeAmbiguous = b1.ambiguous || timeUniq?.ambiguous == true
        val previewAmbiguous = b2.ambiguous || previewUniq?.ambiguous == true
        val statusAmbiguous = b1.ambiguous || statusUniq?.ambiguous == true

        val name = if (nameAmbiguous) "" else nameUniq?.el?.let { IvyXml.textOf(it) } ?: ""

        // ★ 这里用局部 val 先接住，避免 `x?.el != null && textOf(x.el)` 这种
        //   「靠 smart cast 把 nullable 变 non-null」的写法 —— 在 Kotlin 里
        //   `x?.el != null` **不能**让下一行的 `x.el` 变成非空，编译不过。
        val timeEl = if (timeAmbiguous) null else timeUniq?.el
        val previewEl = if (previewAmbiguous) null else previewUniq?.el
        val statusEl = if (statusAmbiguous) null else statusUniq?.el

        val hasTime = timeEl != null && IvyXml.textOf(timeEl).isNotEmpty()
        val hasPreview = previewEl != null && IvyXml.textOf(previewEl).isNotEmpty()
        // ★ 官方判据是「存在」而不是「有文字」：实测 `user_status_tv` 只出现在官方号行上，
        //   而这类角标偶尔会渲染成空 text。空文字时按「可能是官方」处理 —— 方向是拒绝，
        //   符合「未知一律不发」；反过来（要求非空才判官方）会在角标没渲染时误放行官方号。
        val hasStatus = statusEl != null

        val (top, bottom) = boundsOf(el) ?: (0 to 0)

        return RowFacts(
            index = index,
            isOurs = IvyXml.pkgOf(el) == PKG,
            clickable = clickable,
            rowTop = top,
            rowBottom = bottom,
            block1 = b1,
            block2 = b2,
            name = name,
            nameAmbiguous = nameAmbiguous,
            timeIsAmbiguous = timeAmbiguous,
            hasTime = hasTime,
            hasPreview = hasPreview,
            previewIsAmbiguous = previewAmbiguous,
            hasStatus = hasStatus,
            hasViewBtn = hasRid(el, RID_VIEW_BTN),
            hasFlipper = hasRid(el, RID_FLIPPER),
            unread = hasDigitOnlyBadge(el),
        )
    }

    /**
     * 决定这一行去留。
     *
     * 顺序即优先级，且**每一层都往「拒绝」偏**：
     *   NOT_OUR_PACKAGE → NOT_A_ROW → AMBIGUOUS → AGGREGATE → OFFICIAL
     *   → PAPER_NOTE → INCOMPLETE → DUPLICATE_NAME
     *
     * ★ 为什么 AMBIGUOUS 排在 AGGREGATE 之前：
     *   [Uniq.AMBIGUOUS] 的 `el` 也是 null（因为「唯一」不成立就不给元素），
     *   如果先判「没有 block1 → 聚合行」，重复 block1 的行会被误报成 AGGREGATE，
     *   把「结构不明」伪装成「这是聚合行」—— 两种结论对排查的意义完全不同。
     *   歧义必须先说清楚。
     *
     * @return null = 通过；否则是被拒原因
     */
    private fun decideRow(f: RowFacts, nameCount: Map<String, Int>): Reason? {
        if (!f.isOurs) return Reason.NOT_OUR_PACKAGE
        if (!f.clickable) return Reason.NOT_A_ROW

        // ★ 结构不明 → 拒绝（lead 复核要求）：
        //   同一行里 block1/block2 出现多次，或 block1 里昵称/时间出现多次、
        //   block2 里预览出现多次 → 无法确定哪个属于这个人。绝不取首个去猜。
        if (f.block1.ambiguous || f.block2.ambiguous) return Reason.AMBIGUOUS_ROW
        if (f.nameAmbiguous || f.timeIsAmbiguous || f.previewIsAmbiguous) return Reason.AMBIGUOUS_ROW

        // 聚合行：「喜欢我的人（N人）」带 view_btn / 轮播；「心动信号」这类连 block1 都没有。
        // 真人会话行一定是 block1 + block2 的两段结构。
        if (f.block1.el == null || f.hasViewBtn || f.hasFlipper) return Reason.AGGREGATE_ROW

        if (f.hasStatus) return Reason.OFFICIAL_ROW

        if (PAPER_NOTE_MARKERS.any { f.name.contains(it) }) return Reason.PAPER_NOTE_ROW

        // 字段不全 = 这一行没渲染完整（实测滚到屏幕底部的行会丢掉预览）。
        // 语境未知 → 不发（这里只是「不进候选」，连判断都轮不到它）。
        if (f.name.isEmpty() || !f.hasTime || !f.hasPreview) return Reason.INCOMPLETE_ROW

        if ((nameCount[f.name] ?: 0) > 1) return Reason.DUPLICATE_NAME

        return null
    }
}
