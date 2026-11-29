package com.love.soulmate.ivy

import com.love.soulmate.ivy.IvyInboundPolicy.Side
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader

/**
 * 青藤「会话详情页」里一条消息的**结构事实**（2026-11-28）。
 *
 * ── 只带这一屏能读到的东西 ──
 *   [side]     谁发的（[Side.HER] / [Side.ME] / 读不出来就是 [Side.UNKNOWN]）
 *   [text]     气泡正文原文（**调用方负责脱敏**，本文件不写日志、不落库）
 *   [timeText] `chat_time_tv` 的时间文案；没有 / 多个 → null
 *   [order]    这次解析里按屏幕从上到下重新编号后的序号（0 起）
 *
 * ★ [order] 是**重新编号**的，不是 App 的内部索引、也不是消息 id。
 *   它只对「产出它的那一份 dump」有意义，不能入库、不能跨轮次比对
 *   （这个 App 的 dump 里没有 message-id，详见 IVY-DEVICE-STRUCTURE.md「待验证」）。
 *
 * ── 为什么重写 toString ──
 *   正文是整个链路里最不该外泄的东西。data class 默认的 toString 会把 [text] 打出来，
 *   而日志 / 崩溃上报 / 调试打印全都走 toString —— 一次顺手 `Log.d("x", msg.toString())`
 *   就把聊天原文写进日志了。这里把正文换成「已隐去 N 字」，
 *   结构信息（方向/序号/有没有时间）照旧可读，排查够用。
 */
data class IvyChatMessage(
    val side: Side,
    val text: String,
    val timeText: String? = null,
    val order: Int = 0,
) {
    /** ★ 绝不把 [text] 放进字符串化输出（见上方说明） */
    override fun toString(): String =
        "IvyChatMessage(side=$side, order=$order, " +
            "timeText=${if (timeText == null) "null" else "有"}, " +
            "text=<已隐去 ${text.length} 字>)"
}

/**
 * 青藤会话详情页的**纯 JVM 结构解析**。
 *
 * ── 它是什么 / 不是什么 ──
 *   是：把一次 `u2 dumpWindowHierarchy` 的 XML 里**已经实测确认过的那点结构**
 *       翻译成「这一屏有几条消息、谁发的、能不能回」。
 *   不是：不做任何 UI 动作、不点、不滑、不发送、不读库、不调模型、不写日志。
 *        没有 `import android.*`，可以直接在 JVM 单测里跑
 *        （`app/src/test/java/com/love/soulmate/ivy/IvyChatDetailTest.kt`）。
 *   不接运行入口：本文件不被 IvyBot / Platform / Orchestrator 引用，
 *   将来要接必须由调用方显式调用 [parse] 并逐条 review。
 *
 * ── 唯一的真机依据（Lenovo TB-J716F，Android 13，1079×2399，u2 dump）──
 *   顶部：`title_bar_root` > `back_press` / `avatar_iv` / `title_tv` / `user_status_tv`
 *   消息：`recycler_view` 的**直接子节点 = 消息 item**，按 bounds 的 y1 从上到下
 *   一条 item：`chat_time_tv`（居中时间戳）+ `chat_message_ll`（全宽容器）
 *              > `head_icon_view` + **无 resource-id 的 TextView**（气泡正文）
 *   底部：`chat_status_va` 区域。**没有输入框**时里面是
 *         `contact_us_tv` + `community_rule_tv`（表示不可回复）。
 *   输入框 / 发送按钮的 rid 本次**没有观察到**，所以本文件**一个都不猜**：
 *   只认调用方传进来的 rid 集合（见 [parse] 的 `inputRids` / `sendRids`）。
 *
 * ── 方向判定（唯一允许用坐标的地方，而且不写死宽度）──
 *   `head_icon_view` 的 **x1（左边界）**：
 *     · x1 在屏幕左半边 → [Side.HER]（实测对方头像 x1=36）
 *     · x1 在屏幕右半边 → [Side.ME]（实测未观察到，所以只按「右半边」推断，
 *       不做任何具体像素的假设）
 *     · 正好落在中线上 / 读不到 bounds → [Side.UNKNOWN]
 *   屏幕宽度 = **这份 dump 里青藤节点的** bounds 最大 x2，或者由调用方显式传入。
 *   为什么不用常量：换机型就错。为什么不用「气泡在上面还是下面」：
 *   实测没有可作为依据的结构差异，只有头像 x 这一个证据。
 *
 * ── 四条硬约束（「未知一律拒绝」）──
 *   ① **只认 `package == "com.wepie.ivy"` 的节点**，和 [IvyConversationList] 完全一致：
 *      缺 package / package 不同 → 当外部节点，既不参与定位 `recycler_view`，
 *      也不参与 item 内字段读取。**direct 子节点里混进外部节点 → 这一屏判为不可信**
 *      （宁可 trustedHistory=false，也不假装没看见）。
 *   ② **只认唯一一个 `recycler_view`**。0 个 / ≥2 个 → [parse] 直接返回 null，
 *      不挑一个用（和 IvyConversationList 的 `conversation_rv` 同一套逻辑）。
 *   ③ **单个 item 内同类节点必须唯一命中，绝不「取首个」**：
 *      两个 `head_icon_view` 或两个 rid-less TextView → 这个 item 整体 [Side.UNKNOWN]，
 *      正文一律当没读到（`""`），`trustedHistory=false`。
 *      取第一个就是**猜**哪句是她说的 —— 那正是本层要防的东西。
 *   ④ **正文不进任何输出通道**：没有 print / Log / println，[IvyChatMessage.toString]
 *      也刻意隐去了正文。
 *
 * ── trustedHistory 为什么这么严 ──
 *   下游（[IvyInboundComposer] 那一层）是拿这段历史去判断「她最后说了什么」的。
 *   只要有一处不确定（少解析了一条、有 item 结构不明、标题缺失/重复、没有消息），
 *   就会把「本来会回」变成「不知道」—— 所以这里宁可 false。
 *   ★ 但**方向 UNKNOWN 不在此列**：头像正好压在中线上是一个**明确的观测**
 *     （「看得出这条消息，只是看不出是谁」），不是结构歧义；下游拿到 UNKNOWN
 *     会得到 `not_inbound`，不会误发。同理 `replyable` 也不影响 trustedHistory：
 *     能不能回是能力问题，历史可不可信是事实问题，两者不该互相污染。
 */
data class IvyChatDetail(
    /** 会话标题（`title_tv`）；缺失 / 空 / 出现多个 → null */
    val title: String? = null,
    /** 按屏幕从上到下排列的消息；`order` 已按这个顺序重编号 */
    val messages: List<IvyChatMessage> = emptyList(),
    /** 输入框与发送按钮**都**找到可用节点时为 true；本文件不发送任何东西 */
    val replyable: Boolean = false,
    /** 命中的输入框 `resource-id`（原样，含 `包名:id/` 前缀）；没有或歧义 → null */
    val inputRid: String? = null,
    /** 命中的发送按钮 `resource-id`（同上）；没有或歧义 → null */
    val sendRid: String? = null,
    /**
     * 这段历史是否**可信**：
     * `recycler_view` 唯一 + 所有直接子节点 item 都解析成功（无歧义、无残缺）+
     * 至少 1 条消息 + `title_tv` 唯一且非空。
     * 任一不满足 → false（默认也是 false）。
     *
     * ★ 严格按定义：**方向 UNKNOWN 不影响**这个字段（见类注释末段）。
     */
    val trustedHistory: Boolean = false,
) {

    /** 最后一条（= 当前屏幕最下方那条），没有消息时为 null */
    val lastMessage: IvyChatMessage? get() = messages.lastOrNull()

    /** 是否「她说了最后一句」——**不**代表可以回，也不触发任何动作 */
    val lastFromHer: Boolean get() = lastMessage?.side == Side.HER

    /**
     * ★ 2026-11-28：`title` 是**昵称原文**（真人身份信息），`messages` 里全是聊天正文。
     *   data class 默认 toString 会把两样都打出来，而这层最容易被顺手 `Log.d`。
     *   所以这里只留「有没有标题」和「几条消息」——排查结构问题够用，
     *   一个字的正文、一个字的昵称都不外泄。
     *   （连字符细节也不打：正文长度已经是 [IvyChatMessage] 的粒度，
     *   这里再报总字数就等于给出了「她说了多少话」这种非结构信息。）
     */
    override fun toString(): String =
        "IvyChatDetail(title=${if (title == null) "<无>" else "<有>"}, " +
            "messages=<${messages.size} 条>, replyable=$replyable, " +
            "trustedHistory=$trustedHistory)"

    companion object {

        /** 目标 App 包名（和 [IvyConversationList.PKG] / [IvyBot.PKG] 一致） */
        const val PKG: String = "com.wepie.ivy"

        private const val NODE = "node"

        /** u2 / uiautomator dump 的根标记 */
        private const val HIERARCHY_ROOT = "hierarchy"

        /** 消息列表容器（实测唯一） */
        private const val RID_RECYCLER = "recycler_view"

        /** 一条消息 item 里的两个字段 */
        private const val RID_TIME = "chat_time_tv"
        private const val RID_HEAD = "head_icon_view"

        /** 会话标题 */
        private const val RID_TITLE = "title_tv"

        // =================================================================
        //  入口
        // =================================================================

        /**
         * 解析一份会话页 dump。
         *
         * **永不抛异常**：任何「这屏不该用」的情况都返回 null。
         *
         * @param xml         `u2 dumpWindowHierarchy` 的 XML 原文
         * @param inputRids   调用方已经确认过的输入框 rid 集合。
         *   可写全名（`com.wepie.ivy:id/xxx`）或短名（`xxx`），两种都认。
         *   空集合 = 调用方不知道输入框 rid → `replyable` 恒为 false。
         * @param sendRids    同上，发送按钮。**本文件不会去点它**。
         * @param widthPx     屏幕宽度（像素）。null = 从这份 dump 里**青藤节点**的 bounds
         *   取「x2 的最大值」（只算 `pkg == PKG`，别的 App 的悬浮层不参与几何推断 ——
         *   实测它能把 1079 抬到 1220，把中线推右 70px）。调用方有更权威的宽度
         *   （DisplayMetrics）时可以传进来，传 ≤0 视为无效，回落到自动推断。
         *
         * @return null 表示这一屏**整页不可用**：
         *   · 空串；
         *   · 含 `<!DOCTYPE` / `<!ENTITY`（在解析之前就拒，不给 XXE 任何机会）；
         *   · XML 根本解析不了 / 根不是 `<hierarchy>`；
         *   · `recycler_view` 不是恰好一个。
         *   除此之外都返回对象，用 [trustedHistory] / [replyable] 表达取舍。
         */
        fun parse(
            xml: String,
            inputRids: Set<String> = emptySet(),
            sendRids: Set<String> = emptySet(),
            widthPx: Int? = null,
        ): IvyChatDetail? {
            if (xml.isBlank()) return null

            // ① 先做字符串级安全检查，再谈解析（和 IvyConversationList 同一道防线）
            if (IvyXml.containsDoctypeOrEntity(xml)) return null

            val doc = try {
                val f = IvyXml.secureFactory()
                val db = f.newDocumentBuilder()
                db.parse(InputSource(StringReader(xml)))
            } catch (_: Throwable) {
                return null
            }

            val root: Element = doc.documentElement ?: return null

            // ② 根必须是 <hierarchy>：不是 u2/uiautomator 的 dump，就不是界面树。
            if (root.tagName != HIERARCHY_ROOT) return null

            // ③ 只收青藤自己的节点（约束 ①）
            val all = root.getElementsByTagName(NODE)
            val ivyNodes = ArrayList<Element>(all.length)
            for (i in 0 until all.length) {
                val e = all.item(i) as? Element ?: continue
                if (IvyXml.pkgOf(e) == PKG) ivyNodes.add(e)
            }

            // ④ 唯一 recycler_view（约束 ②）：0 个 = 不是会话页，≥2 个 = 结构不可信
            val recyclers = ivyNodes.filter { IvyXml.ridOf(it) == RID_RECYCLER }
            if (recyclers.size != 1) return null
            val recycler = recyclers[0]

            // ⑤ 宽度：调用方给就用调用方的，否则取全树 bounds 的最大 x2
            val width = if (widthPx != null && widthPx > 0) widthPx else maxX2(doc)

            var trusted = true

            // ⑥ 标题：必须**恰好一个**且非空（缺失/重复 → null + 不可信）
            val titleEls = ivyNodes.filter { IvyXml.ridOf(it) == RID_TITLE }
            val title = if (titleEls.size == 1) {
                IvyXml.textOf(titleEls[0]).takeIf { it.isNotEmpty() }
            } else {
                null
            }
            if (title == null || titleEls.size != 1) trusted = false

            // ⑦ 逐条 item
            val items = IvyXml.elementChildren(recycler)
            // 先收集（y1 + 文档序 + 事实），再统一排序，避免依赖 dump 的节点顺序
            val collected = ArrayList<Placed>(items.size)
            for ((docIndex, itemEl) in items.withIndex()) {
                if (IvyXml.pkgOf(itemEl) != PKG) {
                    // 约束 ①：recycler 里混进别的 App 的节点 —— 不猜它是不是消息，但这一屏不可信
                    trusted = false
                    continue
                }
                val r = readItem(itemEl, width)
                if (r == null) {
                    // 约束 ③：这一条结构残缺（缺 head_icon_view 或 TextView）→ 整条跳过
                    trusted = false
                    continue
                }
                if (!r.clean) trusted = false
                // ★ 方向 UNKNOWN **不**单独拉黑 trustedHistory：
                //   头像正好压在中线上是一个**明确的观测**（「看不出是谁」），不是结构歧义。
                //   而「两个 head_icon_view」那种才是歧义 —— 那个由 r.clean=false 兜住。
                //   下游拿 UNKNOWN 会得到 not_inbound，不会误发，所以这里不必再保守一层。

                val top = rectOf(itemEl)?.y1
                if (top == null) {
                    // 没有 bounds 就没法定位它的时间顺序 —— 排到最后，且这一屏不可信
                    trusted = false
                }
                collected.add(Placed(top, docIndex, r))
            }

            // ⑧ 按 y1 排序（y1 相同的用文档序兜底，保证结果稳定可复现）
            collected.sortWith(
                compareBy<Placed>({ it.top ?: Int.MAX_VALUE }, { it.docIndex })
            )

            val messages = ArrayList<IvyChatMessage>(collected.size)
            for ((order, p) in collected.withIndex()) {
                messages.add(
                    IvyChatMessage(
                        side = p.facts.side,
                        text = p.facts.text,
                        timeText = p.facts.timeText,
                        order = order,
                    )
                )
            }

            // ⑨ 底部输入区：只认调用方给的 rid，一个都不猜
            val inputEl = pickUsable(ivyNodes, inputRids)
            val sendEl = pickUsable(ivyNodes, sendRids)
            val inputRid = inputEl?.let { ridAttrOf(it) }
            val sendRid = sendEl?.let { ridAttrOf(it) }
            val replyable = inputRid != null && sendRid != null

            // ⑩ 至少一条消息，否则「历史」这件事不成立
            if (messages.isEmpty()) trusted = false

            return IvyChatDetail(
                title = title,
                messages = messages,
                replyable = replyable,
                inputRid = inputRid,
                sendRid = sendRid,
                trustedHistory = trusted,
            )
        }

        // =================================================================
        //  item
        // =================================================================

        /** 待排序的一条消息：[top] = item bounds 的 y1（读不到时 null，排到最后） */
        private class Placed(
            val top: Int?,
            val docIndex: Int,
            val facts: ItemFacts,
        )

        /**
         * 一条 item 的读取结果。
         *
         * [clean] = 这条 item 内部没有任何「多个同类节点」的歧义。
         * ★ 它和 [IvyChatDetail.trustedHistory] 的关系：clean 是 item 级别，
         *   trusted 是整页级别；一条不 clean 会把整页拖成不可信。
         */
        private class ItemFacts(
            val side: Side,
            val text: String,
            val timeText: String?,
            /** 这一条**没有**歧义（多个 head / 多个正文 / 多个时间都没有） */
            val clean: Boolean,
        )

        /**
         * 读一条 item；结构残缺（找不到 head_icon_view 或 TextView）时返回 null（跳过）。
         *
         * 层级只用来划分「这条 item 里有什么」，**不按坐标切分**；
         * 坐标只用于两件事：item 的 y1 排序、head_icon_view 的 x1 判方向。
         */
        private fun readItem(itemEl: Element, width: Int): ItemFacts? {
            val heads = descendantsMatching(itemEl) { IvyXml.pkgOf(it) == PKG && IvyXml.ridOf(it) == RID_HEAD }
            val texts = descendantsMatching(itemEl) {
                IvyXml.pkgOf(it) == PKG && IvyXml.ridOf(it).isEmpty() && isTextView(it)
            }
            val times = descendantsMatching(itemEl) {
                IvyXml.pkgOf(it) == PKG && IvyXml.ridOf(it) == RID_TIME
            }

            // 缺 head 或缺正文 = 这条没渲染完整。跳过它，但让整页不可信（不假装它不存在）。
            if (heads.isEmpty() || texts.isEmpty()) return null

            val headAmbiguous = heads.size > 1
            val textAmbiguous = texts.size > 1
            val timeAmbiguous = times.size > 1

            // ★ 约束 ③：正文多个时**一个字都不给**（不取首个、不拼接、不挑最长）
            val text = if (textAmbiguous) "" else IvyXml.textOf(texts[0])

            // 时间多个 → null；**没有** chat_time_tv 是正常的（连续消息只有首条带时间戳），
            // 所以「没有时间」不算不可信，也不算解析失败。
            val timeText = if (timeAmbiguous || times.isEmpty()) {
                null
            } else {
                IvyXml.textOf(times[0]).takeIf { it.isNotEmpty() }
            }

            // 方向：只有 head 唯一时才看 x1；否则整个 item 判 UNKNOWN
            val side = if (headAmbiguous || textAmbiguous) {
                Side.UNKNOWN
            } else {
                sideOf(heads[0], width)
            }

            return ItemFacts(
                side = side,
                text = text,
                timeText = timeText,
                clean = !(headAmbiguous || textAmbiguous || timeAmbiguous),
            )
        }

        /**
         * 方向判定：`head_icon_view` 左边界落在屏幕哪一半。
         *
         * 用 `2*x1` 和 `width` 比较，避免 `width/2` 的整数除法把 1079 这种奇数宽度截断成 539
         * 而把中线附近的消息判反。
         * 正好在中线上 → [Side.UNKNOWN]（宁可不知道，也不猜）。
         */
        private fun sideOf(head: Element, width: Int): Side {
            val r = rectOf(head) ?: return Side.UNKNOWN
            if (width <= 0) return Side.UNKNOWN
            val twice = r.x1.toLong() * 2L
            return when {
                twice < width.toLong() -> Side.HER
                twice > width.toLong() -> Side.ME
                else -> Side.UNKNOWN
            }
        }

        // =================================================================
        //  输入框 / 发送按钮
        // =================================================================

        /**
         * 在整棵树里找**恰好一个可用**的、rid 命中 [rids] 的青藤节点。
         *
         * 「可用」= 有正的 bounds 面积（不是 0×0 的占位）+ 没被标成不可见。
         * 刻意**不要求 `enabled=true`**：发送按钮在输入框为空时通常是 disabled 的，
         * 那仍然是「这个会话有输入区」的证据；本文件反正不发消息。
         *
         * 命中多个可用节点 → 返回 null（歧义不猜，和 item 内的处理同一个原则）。
         */
        private fun pickUsable(nodes: List<Element>, rids: Set<String>): Element? {
            if (rids.isEmpty()) return null
            var found: Element? = null
            var count = 0
            for (e in nodes) {
                if (!ridMatches(e, rids)) continue
                if (!isUsable(e)) continue
                count++
                if (found == null) found = e
            }
            return if (count == 1) found else null
        }

        private fun ridMatches(e: Element, rids: Set<String>): Boolean {
            val full = ridAttrOf(e)
            if (full.isEmpty()) return false
            val short = full.substringAfterLast('/').trim()
            for (raw in rids) {
                val want = raw.trim()
                if (want.isEmpty()) continue
                if (want == full) return true
                if (short.isNotEmpty() && want.substringAfterLast('/').trim() == short) return true
            }
            return false
        }

        private fun isUsable(e: Element): Boolean {
            // 「不可见」在 u2 的 dump 里表现为 visible / visible-to-user = false
            if (e.getAttribute("visible").trim() == "false") return false
            if (e.getAttribute("visible-to-user").trim() == "false") return false
            val r = rectOf(e) ?: return false
            return r.x2 > r.x1 && r.y2 > r.y1
        }

        // =================================================================
        //  安全 XML / DOM 小工具
        // =================================================================
        //
        //  ★ 这一层原本是本文件里的一段私有拷贝，和 IvyConversationList 的那份**逐字重复**。
        //    2026-11-28 全部搬到 [IvyXml]（改一处 = 改两处），这里只留调用。
        //    本文件不再持有任何 XML 安全逻辑，也不再有 DOM 取值实现。
        //
        //  ★ 下面这两个**留在本文件**，因为它们不是共用件：
        //    `ridAttrOf` 要的是「含包名前缀的原始 rid」（回传给调用方定位控件），
        //    和共用的短名 `ridOf` 语义相反；`isTextView` 是「气泡正文」这个界面专属判据。

        /** 原始 rid（含包名前缀），只在「回传给调用方去定位控件」时用 */
        private fun ridAttrOf(el: Element): String = el.getAttribute("resource-id").trim()

        /**
         * 是不是一个「气泡正文」候选：类名以 TextView 结尾（兼容 AppCompatTextView 这类包装），
         * 且**没有 resource-id**（实测气泡正文就是无 rid 的 TextView）。
         */
        private fun isTextView(el: Element): Boolean =
            el.getAttribute("class").trim().substringAfterLast('.').endsWith("TextView")        /**
         * 子树里所有满足 [pred] 的 `node`（**含 scope 自身**）。
         *
         * 含自身是为了容忍「App 改版后 item 本身就是目标节点」这种形态；
         * 用同一性挡掉 `getElementsByTagName` 万一也返回自身造成的重复计数。
         */
        private fun descendantsMatching(scope: Element, pred: (Element) -> Boolean): List<Element> {
            val out = ArrayList<Element>(4)
            if (pred(scope)) out.add(scope)
            val ns = scope.getElementsByTagName(NODE)
            for (i in 0 until ns.length) {
                val e = ns.item(i) as? Element ?: continue
                if (e === scope) continue
                if (pred(e)) out.add(e)
            }
            return out
        }

        /**
         * 屏幕宽度：**只算青藤自己节点**的最大 x2。
         *
         * ★ 2026-11-28 修：早先遍历全树所有节点。本项目自己的「停止」悬浮按钮
         *   实测挂在屏幕右侧（x≈1098..1220），会把宽度从 1079 抬到 1220，
         *   中线随之右移约 70px —— 结果是**左右方向判错**（把「我发的」当成「她发的」）。
         *   和 [IvyThreadNavigator.screenWidth] / [IvyConversationList] 一样：
         *   只认 `pkg == PKG` 的节点，别的 App 的悬浮层一律不参与几何推断。
         */
        private fun maxX2(doc: org.w3c.dom.Document): Int {
            var w = 0
            val ns = doc.getElementsByTagName(NODE)
            for (i in 0 until ns.length) {
                val e = ns.item(i) as? Element ?: continue
                if (IvyXml.pkgOf(e) != PKG) continue
                val r = rectOf(e) ?: continue
                if (r.x2 > w) w = r.x2
            }
            return w
        }

        private class Rect(val x1: Int, val y1: Int, val x2: Int, val y2: Int)

        private fun rectOf(el: Element): Rect? {
            val m = IvyXml.BOUNDS.find(el.getAttribute("bounds")) ?: return null
            val x1 = m.groupValues[1].toIntOrNull() ?: return null
            val y1 = m.groupValues[2].toIntOrNull() ?: return null
            val x2 = m.groupValues[3].toIntOrNull() ?: return null
            val y2 = m.groupValues[4].toIntOrNull() ?: return null
            return Rect(x1, y1, x2, y2)
        }
    }
}
