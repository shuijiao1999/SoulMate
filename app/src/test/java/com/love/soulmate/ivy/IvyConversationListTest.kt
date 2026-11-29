package com.love.soulmate.ivy

import com.love.soulmate.ivy.IvyConversationList.Reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [IvyConversationList] 的纯 JVM 测试。
 *
 * ── 数据从哪来 ──
 *   **全部合成**。这里没有任何一份真实 dump 的原文、真实昵称或真实聊天正文，
 *   连行高/坐标都是随手编的（解析逻辑不看坐标，见 IvyConversationList 的约束 ③）。
 *   结构形状参照已核实的 `q_ivy_stuck.xml`：
 *     hierarchy → node → conversation_rv(RecyclerView)
 *       → 无 rid 的 clickable ViewGroup（一行）
 *          → conversation_info_block1 → nickname_tv / (user_status_tv) / timestamp_tv
 *          → conversation_info_block2 → content_tv
 *
 * ── 这组测试想钉住的东西 ──
 *   ① 未知就拒绝：任何结构/字段不齐、身份不可判定 → 不出候选，且**整页原因优先于行原因**。
 *   ② 只认包：别的 App 的节点既不参与定位列表、也不算行。
 *   ③ 唯一 conversation_rv：0 个 = 不是消息页，≥2 个 = 结构不可信，两者都整页拒。
 *   ④ 不泄漏：产物里**没有**预览正文、没有方向字段（用反射钉死）；
 *      未读**有**（`unread`，2026-11-28 平板实测 `badge_view_num` 纯数字）。
 *   ⑤ 短生命周期：候选只有「第几行 + 昵称 + bounds + 未读」，没有任何可当身份用的东西。
 */
class IvyConversationListTest {

    private val ivy = IvyConversationList.PKG // com.wepie.ivy
    private val other = "com.example.other"

    // =====================================================================
    //  合成 XML
    // =====================================================================

    private fun node(
        rid: String? = null,
        cls: String = "android.widget.TextView",
        pkg: String = ivy,
        text: String? = null,
        clickable: Boolean = false,
        bounds: String = "[0,0][100,100]",
        children: List<String> = emptyList(),
    ): String {
        val sb = StringBuilder("<node")
        sb.append(" class=\"").append(cls).append('"')
        sb.append(" package=\"").append(pkg).append('"')
        if (rid != null) sb.append(" resource-id=\"").append(pkg).append(":id/").append(rid).append('"')
        if (text != null) sb.append(" text=\"").append(text).append('"')
        sb.append(" clickable=\"").append(clickable).append('"')
        sb.append(" bounds=\"").append(bounds).append('"')
        return if (children.isEmpty()) {
            sb.append(" />").toString()
        } else {
            sb.append('>')
            children.forEach { sb.append(it) }
            sb.append("</node>")
            sb.toString()
        }
    }

    /** 一个真人会话行的默认形态；每个开关对应一种「该被拒」的变异 */
    private fun row(
        name: String? = "甲",
        time: String? = "11:11",
        preview: String? = "脱敏预览",
        official: Boolean = false,
        viewBtn: Boolean = false,
        flipper: Boolean = false,
        clickable: Boolean = true,
        pkg: String = ivy,
        withBlock1: Boolean = true,
        withBlock2: Boolean = true,
        top: Int = 600,
        /**
         * 未读角标（`badge_view_num`）的 **text 原文**。
         * null = 这一行**没有**角标节点；`""` = 有节点但 text 空。
         */
        badgeNum: String? = null,
        /** 额外的角标节点（用来造「同一行多个 `badge_view_num`」） */
        extraBadges: List<String> = emptyList(),
    ): String {
        val block1 = if (!withBlock1) emptyList() else listOf(
            node(
                rid = "conversation_info_block1",
                cls = "android.widget.LinearLayout",
                pkg = pkg,
                bounds = "[294,${top + 50}][1000,${top + 120}]",
                children = buildList {
                    if (name != null) {
                        add(
                            node(
                                rid = "nickname_tv",
                                pkg = pkg,
                                text = name,
                                bounds = "[294,${top + 50}][500,${top + 120}]",
                            )
                        )
                    }
                    if (official) {
                        add(
                            node(
                                rid = "user_status_tv",
                                pkg = pkg,
                                text = "官方",
                                bounds = "[520,${top + 55}][620,${top + 110}]",
                            )
                        )
                    }
                    if (time != null) {
                        add(
                            node(
                                rid = "timestamp_tv",
                                pkg = pkg,
                                text = time,
                                bounds = "[900,${top + 55}][1000,${top + 110}]",
                            )
                        )
                    }
                },
            )
        )

        val block2 = if (!withBlock2) emptyList() else listOf(
            node(
                rid = "conversation_info_block2",
                cls = "android.view.ViewGroup",
                pkg = pkg,
                bounds = "[294,${top + 130}][1000,${top + 200}]",
                children = buildList {
                    if (preview != null) {
                        add(
                            node(
                                rid = "content_tv",
                                pkg = pkg,
                                text = preview,
                                bounds = "[294,${top + 130}][1000,${top + 200}]",
                            )
                        )
                    }
                    if (flipper) {
                        add(
                            node(
                                rid = "content_flipper",
                                cls = "android.widget.ViewFlipper",
                                pkg = pkg,
                                bounds = "[294,${top + 130}][1000,${top + 200}]",
                            )
                        )
                    }
                },
            )
        )

        val extra = if (!viewBtn) emptyList() else listOf(
            node(rid = "view_btn", pkg = pkg, text = "查看", bounds = "[1020,${top + 50}][1080,${top + 120}]")
        )

        // 未读角标：badge_view_num（text = 数字 → 未读）。
        // 位置放在 block2 之后（实测 `_num` 在行内层级不固定，解析只看子树，不看坐标）。
        val badges: List<String> = buildList {
            if (badgeNum != null) {
                add(
                    node(
                        rid = "badge_view_num",
                        pkg = pkg,
                        text = badgeNum,
                        bounds = "[990,${top + 40}][1050,${top + 100}]",
                    )
                )
            }
            extraBadges.forEachIndexed { i, t ->
                add(
                    node(
                        rid = "badge_view_num",
                        pkg = pkg,
                        text = t,
                        bounds = "[990,${top + 40 + i * 60}][1050,${top + 100 + i * 60}]",
                    )
                )
            }
        }

        return node(
            rid = null,
            cls = "android.view.ViewGroup",
            pkg = pkg,
            clickable = clickable,
            bounds = "[0,$top][1080,${top + 266}]",
            children = listOf(
                node(
                    rid = "head_icon_view",
                    cls = "android.widget.ImageView",
                    pkg = pkg,
                    bounds = "[56,${top + 40}][238,${top + 222}]",
                )
            ) + block1 + extra + block2 + badges,
        )
    }

    /** 把若干「conversation_rv」拼成一整份 dump（默认一个列表） */
    private fun page(vararg rows: String, lists: Int = 1): String {
        val list = node(
            rid = "conversation_rv",
            cls = "androidx.recyclerview.widget.RecyclerView",
            bounds = "[0,600][1080,1900]",
            children = rows.toList(),
        )
        val body = buildString {
            repeat(lists) { append(list) }
        }
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
            "<hierarchy rotation=\"0\">" +
            node(cls = "android.widget.FrameLayout", bounds = "[0,0][1080,2000]", children = listOf(body)) +
            "</hierarchy>"
    }

    // =====================================================================
    //  整页级拒绝
    // =====================================================================

    @Test
    fun `blank input is rejected without touching the parser`() {
        assertEquals(Reason.BLANK_INPUT, IvyConversationList.parse("").pageReject)
        assertEquals(Reason.BLANK_INPUT, IvyConversationList.parse("   \n\t ").pageReject)
    }

    @Test
    fun `doctype is rejected before parsing`() {
        val xml = "<!DOCTYPE hierarchy SYSTEM \"http://example.invalid/x.dtd\"><hierarchy/>"
        val r = IvyConversationList.parse(xml)
        assertEquals(Reason.UNSAFE_XML, r.pageReject)
        assertTrue(r.candidates.isEmpty())
    }

    @Test
    fun `entity declaration is rejected before parsing`() {
        // Billion-laughs 的形态：一旦被展开就会炸内存，必须在解析前拒掉
        val xml = "<!DOCTYPE lolz [<!ENTITY lol \"lol\">]><hierarchy>&lol;</hierarchy>"
        assertEquals(Reason.UNSAFE_XML, IvyConversationList.parse(xml).pageReject)
    }

    @Test
    fun `doctype detection is case insensitive`() {
        assertEquals(
            Reason.UNSAFE_XML,
            IvyConversationList.parse("<!doctype hierarchy><hierarchy/>").pageReject,
        )
    }

    @Test
    fun `truncated or non xml input is unreadable`() {
        assertEquals(Reason.UNREADABLE_XML, IvyConversationList.parse("<hierarchy><node").pageReject)
        assertEquals(Reason.UNREADABLE_XML, IvyConversationList.parse("not xml at all").pageReject)
    }

    @Test
    fun `root must be hierarchy`() {
        // 结构正确的 XML，但根不是 hierarchy → 这不是界面树，连列表都不该认
        val inner = node(
            rid = "conversation_rv",
            cls = "androidx.recyclerview.widget.RecyclerView",
            children = listOf(row()),
        )
        val xml = "<notahierarchy>" + inner + "</notahierarchy>"
        val r = IvyConversationList.parse(xml)
        assertEquals(Reason.NOT_A_HIERARCHY, r.pageReject)
        assertTrue(r.candidates.isEmpty())
    }

    @Test
    fun `root check comes before list discovery`() {
        // 根不对时，报的是「不是界面树」而不是「找不到列表」
        val xml = "<dump>" + node(cls = "android.widget.FrameLayout") + "</dump>"
        assertEquals(Reason.NOT_A_HIERARCHY, IvyConversationList.parse(xml).pageReject)
    }

    @Test
    fun `page without conversation list is not the message page`() {
        val xml = "<hierarchy><node class=\"android.widget.FrameLayout\" package=\"$ivy\"/></hierarchy>"
        val r = IvyConversationList.parse(xml)
        assertEquals(Reason.NO_CONVERSATION_LIST, r.pageReject)
        assertTrue(r.candidates.isEmpty())
    }

    @Test
    fun `two conversation lists make the whole page unusable`() {
        val r = IvyConversationList.parse(page(row(), row(name = "乙"), lists = 2))
        assertEquals(Reason.MULTIPLE_CONVERSATION_LIST, r.pageReject)
        // 关键：不是「挑一个用」，是一个候选都不给
        assertTrue(r.candidates.isEmpty())
    }

    @Test
    fun `a conversation list from another package does not count`() {
        // 别的 App 的同名 rid 不能参与「唯一性」判断，否则一个悬浮层就能让整页作废；
        // 但它也**不会**被当成我们要的列表 —— 这里青藤那一份才是唯一的。
        val foreign = node(
            rid = "conversation_rv",
            cls = "androidx.recyclerview.widget.RecyclerView",
            pkg = other,
            bounds = "[0,0][10,10]",
        )
        val mine = node(
            rid = "conversation_rv",
            cls = "androidx.recyclerview.widget.RecyclerView",
            bounds = "[0,600][1080,1900]",
            children = listOf(row()),
        )
        val xml = "<hierarchy>" + node(children = listOf(foreign, mine)) + "</hierarchy>"
        val r = IvyConversationList.parse(xml)
        assertNull(r.pageReject)
        assertEquals(listOf("甲"), r.candidates.map { it.name })
    }

    @Test
    fun `only an ivy conversation list is enough and foreign one alone is nothing`() {
        val foreignOnly = node(
            rid = "conversation_rv",
            cls = "androidx.recyclerview.widget.RecyclerView",
            pkg = other,
            bounds = "[0,0][10,10]",
        )
        val xml = "<hierarchy>" + node(children = listOf(foreignOnly)) + "</hierarchy>"
        assertEquals(Reason.NO_CONVERSATION_LIST, IvyConversationList.parse(xml).pageReject)
    }

    // =====================================================================
    //  行级：该出的出
    // =====================================================================

    @Test
    fun `two clean rows produce two candidates in document order`() {
        val r = IvyConversationList.parse(page(row(name = "甲", top = 600), row(name = "乙", top = 866)))
        assertNull(r.pageReject)
        assertEquals(2, r.candidates.size)
        assertEquals(listOf("甲", "乙"), r.candidates.map { it.name })
        assertEquals(listOf(0, 1), r.candidates.map { it.rowIndex })
        // bounds 只是日志定位，读得到就带上
        assertEquals(600, r.candidates[0].rowTop)
        assertEquals(866, r.candidates[0].rowBottom)
        assertTrue(r.rejected.isEmpty())
    }

    @Test
    fun `a clean row survives even when its bounds cannot be parsed`() {
        // 坐标不参与判断：读不到就是 0，候选仍然成立（换机型/裁剪都不影响结构解析）
        val rowWithBrokenBounds = node(
            rid = null,
            cls = "android.view.ViewGroup",
            clickable = true,
            bounds = "garbage",
            children = listOf(
                node(
                    rid = "conversation_info_block1",
                    cls = "android.widget.LinearLayout",
                    children = listOf(
                        node(rid = "nickname_tv", text = "丙"),
                        node(rid = "timestamp_tv", text = "11:11"),
                    ),
                ),
                node(
                    rid = "conversation_info_block2",
                    children = listOf(node(rid = "content_tv", text = "脱敏预览")),
                ),
            ),
        )
        val list = node(
            rid = "conversation_rv",
            cls = "androidx.recyclerview.widget.RecyclerView",
            children = listOf(rowWithBrokenBounds),
        )
        val xml = "<hierarchy>" + node(children = listOf(list)) + "</hierarchy>"
        val r = IvyConversationList.parse(xml)
        assertNull(r.pageReject)
        assertEquals(listOf("丙"), r.candidates.map { it.name })
        assertEquals(0, r.candidates[0].rowTop)
        assertEquals(0, r.candidates[0].rowBottom)
    }

    @Test
    fun `an extra wrapper layout around the blocks does not break attribution`() {
        // App 改版在 block1/block2 外面多套一层时，层级归属仍然成立（只是多一层）
        val wrapped = node(
            rid = null,
            cls = "android.view.ViewGroup",
            clickable = true,
            children = listOf(
                node(
                    rid = null,
                    cls = "android.widget.FrameLayout",
                    children = listOf(
                        node(
                            rid = "conversation_info_block1",
                            cls = "android.widget.LinearLayout",
                            children = listOf(
                                node(rid = "nickname_tv", text = "丁"),
                                node(rid = "timestamp_tv", text = "12:00"),
                            ),
                        ),
                        node(
                            rid = "conversation_info_block2",
                            children = listOf(node(rid = "content_tv", text = "脱敏预览")),
                        ),
                    ),
                )
            ),
        )
        val list = node(
            rid = "conversation_rv",
            cls = "androidx.recyclerview.widget.RecyclerView",
            children = listOf(wrapped),
        )
        val xml = "<hierarchy>" + node(children = listOf(list)) + "</hierarchy>"
        val r = IvyConversationList.parse(xml)
        assertEquals(listOf("丁"), r.candidates.map { it.name })
    }

    @Test
    fun `a single node of each kind is not mistaken for ambiguity`() {
        // 反向保护：唯一性检查不能把「恰好一个」误判成「多个」。
        // 这是 uniqueByRid 里 `e === scope` 那道防御要守的东西 ——
        // 万一某个 DOM 实现把节点自身也返回，计数会变成 2，好行就被白拒了。
        val r = IvyConversationList.parse(page(row(name = "唯一", top = 600)))
        assertNull(r.pageReject)
        assertEquals(listOf("唯一"), r.candidates.map { it.name })
        assertTrue(r.rejected.isEmpty())
    }

    @Test
    fun `a block1 nested inside another block1 is ambiguous`() {
        // 改版套了两层同 rid 的容器 → 无法确定哪一层是「这一行」的信息
        val nested = node(
            rid = null,
            cls = "android.view.ViewGroup",
            clickable = true,
            children = listOf(
                node(
                    rid = "conversation_info_block1",
                    cls = "android.widget.LinearLayout",
                    children = listOf(
                        node(
                            rid = "conversation_info_block1",
                            cls = "android.widget.LinearLayout",
                            children = listOf(
                                node(rid = "nickname_tv", text = "甲"),
                                node(rid = "timestamp_tv", text = "11:11"),
                            ),
                        ),
                    ),
                ),
                node(
                    rid = "conversation_info_block2",
                    children = listOf(node(rid = "content_tv", text = "脱敏预览")),
                ),
            ),
        )
        val list = node(
            rid = "conversation_rv",
            cls = "androidx.recyclerview.widget.RecyclerView",
            children = listOf(nested),
        )
        val xml = "<hierarchy>" + node(children = listOf(list)) + "</hierarchy>"
        val r = IvyConversationList.parse(xml)
        assertTrue(r.candidates.isEmpty())
        assertEquals(Reason.AMBIGUOUS_ROW, r.rejected.single().reason)
    }

    @Test
    fun `a blank duplicate nickname still counts as ambiguous`() {
        // 唯一性按「节点个数」判，不是「非空文本个数」：
        // 两个 nickname_tv（一个空）仍然是结构不明，不能拿非空那个当答案
        val blankDup = node(
            rid = null,
            cls = "android.view.ViewGroup",
            clickable = true,
            children = listOf(
                node(
                    rid = "conversation_info_block1",
                    cls = "android.widget.LinearLayout",
                    children = listOf(
                        node(rid = "nickname_tv", text = ""),
                        node(rid = "nickname_tv", text = "甲"),
                        node(rid = "timestamp_tv", text = "11:11"),
                    ),
                ),
                node(
                    rid = "conversation_info_block2",
                    children = listOf(node(rid = "content_tv", text = "脱敏预览")),
                ),
            ),
        )
        val list = node(
            rid = "conversation_rv",
            cls = "androidx.recyclerview.widget.RecyclerView",
            children = listOf(blankDup),
        )
        val xml = "<hierarchy>" + node(children = listOf(list)) + "</hierarchy>"
        val r = IvyConversationList.parse(xml)
        assertTrue(r.candidates.isEmpty())
        assertEquals(Reason.AMBIGUOUS_ROW, r.rejected.single().reason)
    }

    @Test
    fun `a normal page still parses when optional factory flags are unsupported`() {
        // 这条覆盖的是 secureFactory 的健壮性：isNamespaceAware / isExpandEntityReferences /
        // isXIncludeAware 在部分实现上会抛 UnsupportedOperationException。
        // 如果它们和 newDocumentBuilder 共用一个 try，一次设不上就会让**整页**变成
        // UNREADABLE_XML（lead 复核指出的真实风险）。
        // 这里无法在 JVM 上模拟「抛异常的实现」，但至少钉住：正常输入必须解析成功 ——
        // 也就是这条链路里不允许有任何「设不上就整页失败」的行为。
        val r = IvyConversationList.parse(page(row(name = "戊", top = 600), row(name = "己", top = 866)))
        assertNull("secureFactory 不应让正常输入失败：${r.pageReject}", r.pageReject)
        assertEquals(listOf("戊", "己"), r.candidates.map { it.name })
    }

    @Test
    fun `doctype rejection still works even though factory flags are best effort`() {
        // 主防线是入口的字符串级拒绝，不依赖任何 factory feature 是否设置成功
        val r = IvyConversationList.parse(
            "<!DOCTYPE hierarchy [<!ENTITY x \"y\">]><hierarchy><node package=\"$ivy\"/></hierarchy>"
        )
        assertEquals(Reason.UNSAFE_XML, r.pageReject)
    }

    // =====================================================================
    //  行级：不该出的都判掉
    // =====================================================================

    @Test
    fun `official row is rejected`() {
        val r = IvyConversationList.parse(page(row(name = "官方小助手", official = true)))
        assertNull(r.pageReject)
        assertTrue(r.candidates.isEmpty())
        assertEquals(Reason.OFFICIAL_ROW, r.rejected.single().reason)
    }

    @Test
    fun `paper note entry row is rejected`() {
        // 「小纸条」是一次性语义，不是「回对方最后一条」，不进候选
        val r = IvyConversationList.parse(page(row(name = "小纸条消息")))
        assertTrue(r.candidates.isEmpty())
        assertEquals(Reason.PAPER_NOTE_ROW, r.rejected.single().reason)
    }

    @Test
    fun `aggregate row with view button is rejected`() {
        val r = IvyConversationList.parse(page(row(name = "喜欢我的人（13人）", viewBtn = true)))
        assertTrue(r.candidates.isEmpty())
        assertEquals(Reason.AGGREGATE_ROW, r.rejected.single().reason)
    }

    @Test
    fun `aggregate row with flipper is rejected`() {
        val r = IvyConversationList.parse(page(row(name = "某信号", flipper = true)))
        assertEquals(Reason.AGGREGATE_ROW, r.rejected.single().reason)
    }

    @Test
    fun `row without block1 is an aggregate row`() {
        // 「心动信号」这类：昵称和预览直接挂在行上，没有 block1/block2 两段结构
        val bare = node(
            rid = null,
            cls = "android.view.ViewGroup",
            clickable = true,
            children = listOf(
                node(rid = "nickname_tv", text = "某信号", bounds = "[294,650][500,700]"),
                node(rid = "content_tv", text = "脱敏预览", bounds = "[294,720][1000,780]"),
            ),
        )
        val list = node(
            rid = "conversation_rv",
            cls = "androidx.recyclerview.widget.RecyclerView",
            children = listOf(bare),
        )
        val xml = "<hierarchy>" + node(children = listOf(list)) + "</hierarchy>"
        val r = IvyConversationList.parse(xml)
        assertEquals(Reason.AGGREGATE_ROW, r.rejected.single().reason)
        assertTrue(r.candidates.isEmpty())
    }

    @Test
    fun `row missing preview is incomplete and rejected`() {
        // 实测滚到屏幕底部的行会丢预览 —— 语境未知，不发
        val r = IvyConversationList.parse(page(row(name = "甲", preview = null)))
        assertTrue(r.candidates.isEmpty())
        assertEquals(Reason.INCOMPLETE_ROW, r.rejected.single().reason)
    }

    @Test
    fun `row missing time is incomplete and rejected`() {
        val r = IvyConversationList.parse(page(row(name = "甲", time = null)))
        assertEquals(Reason.INCOMPLETE_ROW, r.rejected.single().reason)
    }

    @Test
    fun `row missing name is incomplete and rejected`() {
        val r = IvyConversationList.parse(page(row(name = null)))
        assertEquals(Reason.INCOMPLETE_ROW, r.rejected.single().reason)
    }

    @Test
    fun `blank texts count as missing`() {
        val r = IvyConversationList.parse(page(row(name = "   ", time = "", preview = "")))
        assertEquals(Reason.INCOMPLETE_ROW, r.rejected.single().reason)
    }

    @Test
    fun `non clickable row is not a conversation row`() {
        val r = IvyConversationList.parse(page(row(name = "甲", clickable = false)))
        assertEquals(Reason.NOT_A_ROW, r.rejected.single().reason)
    }

    @Test
    fun `row from another package is rejected`() {
        // 别的 App 的悬浮层会混进同一棵树，绝不能当成会话行
        val r = IvyConversationList.parse(page(row(name = "甲", pkg = other)))
        assertTrue(r.candidates.isEmpty())
        assertEquals(Reason.NOT_OUR_PACKAGE, r.rejected.single().reason)
    }

    // =====================================================================
    //  身份不明必须不出
    // =====================================================================

    @Test
    fun `duplicate names reject every row with that name`() {
        val r = IvyConversationList.parse(
            page(row(name = "同名", top = 600), row(name = "同名", top = 866), row(name = "乙", top = 1132))
        )
        // 不挑一个「更可信的」：两个同名都判掉，只有乙留下
        assertEquals(listOf("乙"), r.candidates.map { it.name })
        val dup = r.rejected.filter { it.reason == Reason.DUPLICATE_NAME }
        assertEquals(2, dup.size)
        assertTrue(dup.all { it.name == "同名" })
    }

    @Test
    fun `duplicate counting includes rows rejected for other reasons`() {
        // 官方号占用了同一个昵称 → 真人那一行也判成身份不明（宁可不发）
        val r = IvyConversationList.parse(
            page(row(name = "同名", official = true, top = 600), row(name = "同名", top = 866))
        )
        assertTrue(r.candidates.isEmpty())
        assertEquals(Reason.OFFICIAL_ROW, r.rejected[0].reason)
        assertEquals(Reason.DUPLICATE_NAME, r.rejected[1].reason)
    }

    @Test
    fun `duplicate detection is case and space sensitive to the raw text`() {
        // 只有原文完全一致才算重名；「甲」和「甲 」在读取阶段已被 trim，仍算重名
        val r = IvyConversationList.parse(page(row(name = "甲", top = 600), row(name = "甲 ", top = 866)))
        assertTrue(r.candidates.isEmpty())
        assertTrue(r.rejected.all { it.reason == Reason.DUPLICATE_NAME })
    }

    // =====================================================================
    //  优先级：整页 > 结构 > 官方 > 小纸条 > 不完整 > 重名
    // =====================================================================

    @Test
    fun `page level rejection wins over every row`() {
        val r = IvyConversationList.parse(page(row(name = "甲"), lists = 2))
        assertEquals(Reason.MULTIPLE_CONVERSATION_LIST, r.pageReject)
        assertTrue(r.rejected.isEmpty())
    }

    @Test
    fun `structure checks come before official and paper note`() {
        // 既不可点又是官方号 → 报更早的那条（结构）
        val r = IvyConversationList.parse(page(row(name = "甲", clickable = false, official = true)))
        assertEquals(Reason.NOT_A_ROW, r.rejected.single().reason)
    }

    @Test
    fun `official check comes before paper note`() {
        val r = IvyConversationList.parse(page(row(name = "小纸条消息", official = true)))
        assertEquals(Reason.OFFICIAL_ROW, r.rejected.single().reason)
    }

    @Test
    fun `incomplete check comes before duplicate`() {
        val r = IvyConversationList.parse(
            page(row(name = "甲", preview = null, top = 600), row(name = "甲", top = 866))
        )
        assertEquals(Reason.INCOMPLETE_ROW, r.rejected[0].reason)
        assertEquals(Reason.DUPLICATE_NAME, r.rejected[1].reason)
    }

    @Test
    fun `ambiguous check comes before incomplete`() {
        // 有歧义又缺预览 → 报歧义（更根本：连字段都没确定，谈不上齐不齐）
        val twoNamesNoPreview = node(
            rid = null,
            cls = "android.view.ViewGroup",
            clickable = true,
            children = listOf(
                node(
                    rid = "conversation_info_block1",
                    cls = "android.widget.LinearLayout",
                    children = listOf(
                        node(rid = "nickname_tv", text = "甲"),
                        node(rid = "nickname_tv", text = "乙"),
                        node(rid = "timestamp_tv", text = "11:11"),
                    ),
                ),
                node(rid = "conversation_info_block2", cls = "android.view.ViewGroup"),
            ),
        )
        val list = node(
            rid = "conversation_rv",
            cls = "androidx.recyclerview.widget.RecyclerView",
            children = listOf(twoNamesNoPreview),
        )
        val xml = "<hierarchy>" + node(children = listOf(list)) + "</hierarchy>"
        assertEquals(Reason.AMBIGUOUS_ROW, IvyConversationList.parse(xml).rejected.single().reason)
    }

    // =====================================================================
    //  结构不明：绝不取首个（lead 复核要求的反例）
    // =====================================================================

    /** 在同一行里塞两份 block1 */
    private fun rowWithTwoBlock1(nameA: String, nameB: String): String = node(
        rid = null,
        cls = "android.view.ViewGroup",
        clickable = true,
        children = listOf(
            node(
                rid = "conversation_info_block1",
                cls = "android.widget.LinearLayout",
                children = listOf(
                    node(rid = "nickname_tv", text = nameA),
                    node(rid = "timestamp_tv", text = "11:11"),
                ),
            ),
            node(
                rid = "conversation_info_block1",
                cls = "android.widget.LinearLayout",
                children = listOf(
                    node(rid = "nickname_tv", text = nameB),
                    node(rid = "timestamp_tv", text = "12:12"),
                ),
            ),
            node(
                rid = "conversation_info_block2",
                children = listOf(node(rid = "content_tv", text = "脱敏预览")),
            ),
        ),
    )

    @Test
    fun `two block1 in one row is ambiguous and rejected`() {
        // 关键：不是「取第一个名字」，是整行拒。否则等于猜这是谁。
        val list = node(
            rid = "conversation_rv",
            cls = "androidx.recyclerview.widget.RecyclerView",
            children = listOf(rowWithTwoBlock1("甲", "乙")),
        )
        val xml = "<hierarchy>" + node(children = listOf(list)) + "</hierarchy>"
        val r = IvyConversationList.parse(xml)
        assertNull(r.pageReject)
        assertTrue(r.candidates.isEmpty())
        assertEquals(Reason.AMBIGUOUS_ROW, r.rejected.single().reason)
    }

    @Test
    fun `two block2 in one row is ambiguous and rejected`() {
        val twoBlock2 = node(
            rid = null,
            cls = "android.view.ViewGroup",
            clickable = true,
            children = listOf(
                node(
                    rid = "conversation_info_block1",
                    cls = "android.widget.LinearLayout",
                    children = listOf(
                        node(rid = "nickname_tv", text = "甲"),
                        node(rid = "timestamp_tv", text = "11:11"),
                    ),
                ),
                node(
                    rid = "conversation_info_block2",
                    children = listOf(node(rid = "content_tv", text = "预览一")),
                ),
                node(
                    rid = "conversation_info_block2",
                    children = listOf(node(rid = "content_tv", text = "预览二")),
                ),
            ),
        )
        val list = node(
            rid = "conversation_rv",
            cls = "androidx.recyclerview.widget.RecyclerView",
            children = listOf(twoBlock2),
        )
        val xml = "<hierarchy>" + node(children = listOf(list)) + "</hierarchy>"
        val r = IvyConversationList.parse(xml)
        assertTrue(r.candidates.isEmpty())
        assertEquals(Reason.AMBIGUOUS_ROW, r.rejected.single().reason)
    }

    @Test
    fun `two nicknames inside one block1 is ambiguous and rejected`() {
        val twoNames = node(
            rid = null,
            cls = "android.view.ViewGroup",
            clickable = true,
            children = listOf(
                node(
                    rid = "conversation_info_block1",
                    cls = "android.widget.LinearLayout",
                    children = listOf(
                        node(rid = "nickname_tv", text = "甲"),
                        node(rid = "nickname_tv", text = "乙"),
                        node(rid = "timestamp_tv", text = "11:11"),
                    ),
                ),
                node(
                    rid = "conversation_info_block2",
                    children = listOf(node(rid = "content_tv", text = "脱敏预览")),
                ),
            ),
        )
        val list = node(
            rid = "conversation_rv",
            cls = "androidx.recyclerview.widget.RecyclerView",
            children = listOf(twoNames),
        )
        val xml = "<hierarchy>" + node(children = listOf(list)) + "</hierarchy>"
        val r = IvyConversationList.parse(xml)
        assertTrue(r.candidates.isEmpty())
        assertEquals(Reason.AMBIGUOUS_ROW, r.rejected.single().reason)
    }

    @Test
    fun `two previews inside one block2 is ambiguous and rejected`() {
        val twoPreviews = node(
            rid = null,
            cls = "android.view.ViewGroup",
            clickable = true,
            children = listOf(
                node(
                    rid = "conversation_info_block1",
                    cls = "android.widget.LinearLayout",
                    children = listOf(
                        node(rid = "nickname_tv", text = "甲"),
                        node(rid = "timestamp_tv", text = "11:11"),
                    ),
                ),
                node(
                    rid = "conversation_info_block2",
                    children = listOf(
                        node(rid = "content_tv", text = "预览一"),
                        node(rid = "content_tv", text = "预览二"),
                    ),
                ),
            ),
        )
        val list = node(
            rid = "conversation_rv",
            cls = "androidx.recyclerview.widget.RecyclerView",
            children = listOf(twoPreviews),
        )
        val xml = "<hierarchy>" + node(children = listOf(list)) + "</hierarchy>"
        val r = IvyConversationList.parse(xml)
        assertTrue(r.candidates.isEmpty())
        assertEquals(Reason.AMBIGUOUS_ROW, r.rejected.single().reason)
    }

    @Test
    fun `two timestamps inside one block1 is ambiguous and rejected`() {
        val twoTimes = node(
            rid = null,
            cls = "android.view.ViewGroup",
            clickable = true,
            children = listOf(
                node(
                    rid = "conversation_info_block1",
                    cls = "android.widget.LinearLayout",
                    children = listOf(
                        node(rid = "nickname_tv", text = "甲"),
                        node(rid = "timestamp_tv", text = "11:11"),
                        node(rid = "timestamp_tv", text = "12:12"),
                    ),
                ),
                node(
                    rid = "conversation_info_block2",
                    children = listOf(node(rid = "content_tv", text = "脱敏预览")),
                ),
            ),
        )
        val list = node(
            rid = "conversation_rv",
            cls = "androidx.recyclerview.widget.RecyclerView",
            children = listOf(twoTimes),
        )
        val xml = "<hierarchy>" + node(children = listOf(list)) + "</hierarchy>"
        val r = IvyConversationList.parse(xml)
        assertTrue(r.candidates.isEmpty())
        assertEquals(Reason.AMBIGUOUS_ROW, r.rejected.single().reason)
    }

    @Test
    fun `ambiguous row does not leak either candidate name`() {
        // 歧义时连「我认为它是谁」都不能给出去
        val list = node(
            rid = "conversation_rv",
            cls = "androidx.recyclerview.widget.RecyclerView",
            children = listOf(rowWithTwoBlock1("甲", "乙")),
        )
        val xml = "<hierarchy>" + node(children = listOf(list)) + "</hierarchy>"
        val r = IvyConversationList.parse(xml)
        assertTrue(r.candidates.isEmpty())
        assertEquals("", r.rejected.single().name)
    }

    @Test
    fun `one clean row next to an ambiguous row still yields the clean one`() {
        val list = node(
            rid = "conversation_rv",
            cls = "androidx.recyclerview.widget.RecyclerView",
            children = listOf(rowWithTwoBlock1("甲", "乙"), row(name = "丙", top = 866)),
        )
        val xml = "<hierarchy>" + node(children = listOf(list)) + "</hierarchy>"
        val r = IvyConversationList.parse(xml)
        assertEquals(listOf("丙"), r.candidates.map { it.name })
        assertEquals(Reason.AMBIGUOUS_ROW, r.rejected.single().reason)
    }

    @Test
    fun `ambiguous check comes before official`() {
        // 既有多份 block1 又带官方标 → 报更早且更根本的那条（结构不明）
        val twoBlock1Official = node(
            rid = null,
            cls = "android.view.ViewGroup",
            clickable = true,
            children = listOf(
                node(
                    rid = "conversation_info_block1",
                    cls = "android.widget.LinearLayout",
                    children = listOf(
                        node(rid = "nickname_tv", text = "甲"),
                        node(rid = "user_status_tv", text = "官方"),
                        node(rid = "timestamp_tv", text = "11:11"),
                    ),
                ),
                node(
                    rid = "conversation_info_block1",
                    cls = "android.widget.LinearLayout",
                    children = listOf(
                        node(rid = "nickname_tv", text = "乙"),
                        node(rid = "timestamp_tv", text = "12:12"),
                    ),
                ),
                node(
                    rid = "conversation_info_block2",
                    children = listOf(node(rid = "content_tv", text = "脱敏预览")),
                ),
            ),
        )
        val list = node(
            rid = "conversation_rv",
            cls = "androidx.recyclerview.widget.RecyclerView",
            children = listOf(twoBlock1Official),
        )
        val xml = "<hierarchy>" + node(children = listOf(list)) + "</hierarchy>"
        assertEquals(Reason.AMBIGUOUS_ROW, IvyConversationList.parse(xml).rejected.single().reason)
    }

    // =====================================================================
    //  不泄漏：产物里没有预览正文 / 未读 / 方向
    // =====================================================================

    @Test
    fun `preview text never appears anywhere in the result`() {
        val secret = "这是一段不该泄漏的正文ZZZ"
        val r = IvyConversationList.parse(page(row(name = "甲", preview = secret)))
        assertEquals(1, r.candidates.size)
        // 用 toString 覆盖所有字段：candidates / rejected 里都不能出现正文
        assertTrue(!r.toString().contains("ZZZ"))
        assertTrue(!r.candidates.toString().contains("ZZZ"))
        assertTrue(!r.rejected.toString().contains("ZZZ"))
    }

    @Test
    fun `candidate carries no preview or direction field but does carry unread`() {
        // 结构层面的保证：不是「我没填」，是「这个类根本没有能力携带这些信息」。
        // ★ 2026-11-28 平板实测把 unread 从禁列里放出来了（`badge_view_num` 纯数字），
        //   所以 banned 里不再有 unread/badge —— 但正文和方向仍然一律不许有字段。
        val banned = listOf("preview", "content", "text", "side", "direction", "last")
        val fields = IvyConversationList.Candidate::class.java.declaredFields
            .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .map { it.name.lowercase() }
        assertTrue("Candidate 字段可疑：$fields", fields.none { n -> banned.any { n.contains(it) } })
        // 顺便钉住当前字段集合，防止以后悄悄加字段
        // （2026-11-28：4 → 5，只追加了 unread，前 4 个顺序不变）
        assertEquals(
            setOf("rowindex", "name", "rowtop", "rowbottom", "unread"),
            fields.toSet(),
        )
    }

    @Test
    fun `result type carries no preview unread or direction field`() {
        val banned = listOf("preview", "content", "text", "unread", "badge", "side", "direction", "last")
        val fields = IvyConversationList.Result::class.java.declaredFields
            .map { it.name.lowercase() }
        assertTrue("Result 字段可疑：$fields", fields.none { n -> banned.any { n.contains(it) } })
    }

    @Test
    fun `candidate is not an identity - same page yields same row index only`() {
        // 短生命周期语义：候选只说明「这一屏第几行」，不携带任何可入库的身份
        val a = IvyConversationList.parse(page(row(name = "甲", top = 600)))
        val b = IvyConversationList.parse(page(row(name = "甲", top = 600)))
        // 两份 dump 各自独立解析，值相等但生命周期仅限各自那一次
        assertEquals(a.candidates, b.candidates)
        assertEquals(0, a.candidates.single().rowIndex)
    }

    // =====================================================================
    //  未读：badge_view_num 纯数字 → 未读（2026-11-28 平板实测）
    // =====================================================================

    @Test
    fun `digit badge text makes the row unread`() {
        val r = IvyConversationList.parse(page(row(name = "甲", badgeNum = "3")))
        assertEquals(1, r.candidates.size)
        assertTrue("badge_view_num=3 应判未读", r.candidates.single().unread)
    }

    @Test
    fun `badge with empty text is read`() {
        // 节点在、但没渲染出文字 → 不算未读（空字符串不是纯数字）
        val r = IvyConversationList.parse(page(row(name = "甲", badgeNum = "")))
        assertEquals(1, r.candidates.size)
        assertTrue("空 text 的 badge 不能算未读", !r.candidates.single().unread)
    }

    @Test
    fun `no badge at all is read`() {
        val r = IvyConversationList.parse(page(row(name = "甲")))
        assertEquals(1, r.candidates.size)
        assertTrue("没有 badge_view_num 的行必须判已读", !r.candidates.single().unread)
    }

    @Test
    fun `non digit badge text is deliberately treated as read`() {
        // ★ 刻意的保守取舍：`"99+"`（以及任何含符号/字母/空白的角标文案）
        //   **不是纯数字**，按**已读**处理。宁可漏判未读，也不把「没验证过的形状」
        //   当成未读证据 —— 真机实测到的未读角标形态就是纯数字。
        for (bad in listOf("99+", "3 条", "三点", "  ", "一")) {
            val r = IvyConversationList.parse(page(row(name = "甲", badgeNum = bad)))
            assertEquals("badge=\"$bad\" 应仍是一行有效候选", 1, r.candidates.size)
            assertTrue(
                "badge=\"$bad\" 不是纯数字，必须按已读处理",
                !r.candidates.single().unread,
            )
        }
    }

    @Test
    fun `two badges one empty one digit makes the row unread`() {
        // 同一行多个 badge_view_num：**任一**是纯数字就算未读（宁可错判未读，别漏判）
        val r = IvyConversationList.parse(
            page(row(name = "甲", badgeNum = "", extraBadges = listOf("5"))),
        )
        assertEquals("多个 badge 不该让整行被拒", 1, r.candidates.size)
        assertTrue("一个空一个数字 → 未读", r.candidates.single().unread)
    }

    @Test
    fun `two digit badges still count as one unread row`() {
        // 多个纯数字 badge 同理：不因为「数量不唯一」而拒整行（未读不是身份）
        val r = IvyConversationList.parse(
            page(row(name = "甲", badgeNum = "2", extraBadges = listOf("7"))),
        )
        assertEquals(1, r.candidates.size)
        assertTrue(r.candidates.single().unread)
    }

    @Test
    fun `container badge_view without num suffix is never the unread evidence`() {
        // `badge_view`（无 `_num`）是**容器**，真机上 text 恒空；即便有人给它塞了数字，
        // 也**不**能当未读依据 —— 解析只按 rid 精确相等匹配 `badge_view_num`。
        val withContainer = node(
            rid = null,
            cls = "android.view.ViewGroup",
            clickable = true,
            bounds = "[0,600][1080,866]",
            children = listOf(
                node(
                    rid = "conversation_info_block1",
                    cls = "android.widget.LinearLayout",
                    children = listOf(
                        node(rid = "nickname_tv", text = "甲"),
                        node(rid = "timestamp_tv", text = "11:11"),
                    ),
                ),
                node(
                    rid = "conversation_info_block2",
                    cls = "android.view.ViewGroup",
                    children = listOf(node(rid = "content_tv", text = "脱敏预览")),
                ),
                // 容器本身带数字 text（真机恒空，这里刻意造得极端一点）
                node(rid = "badge_view", cls = "android.widget.FrameLayout", text = "8"),
            ),
        )
        val list = node(
            rid = "conversation_rv",
            cls = "androidx.recyclerview.widget.RecyclerView",
            children = listOf(withContainer),
        )
        val xml = "<hierarchy>" + node(children = listOf(list)) + "</hierarchy>"
        val r = IvyConversationList.parse(xml)
        assertEquals(1, r.candidates.size)
        assertTrue("badge_view 是容器，绝不能当未读依据", !r.candidates.single().unread)
    }

    @Test
    fun `unread badge written as whitespace is read`() {
        // trim 之后为空 → 已读（和「节点不在」同一种结论）
        val r = IvyConversationList.parse(page(row(name = "甲", badgeNum = "   ")))
        assertTrue(!r.candidates.single().unread)
    }

    @Test
    fun `unread is per row and does not leak from a rejected row`() {
        // 被拒行（官方号）带纯数字 badge：它自己进 rejected，
        // 也**不许**把自己的未读状态串到别的行上。
        val r = IvyConversationList.parse(
            page(
                row(name = "甲", top = 600),
                row(name = "官方号", top = 900, official = true, badgeNum = "9"),
                row(name = "乙", top = 1200, badgeNum = "4"),
            ),
        )
        assertEquals("官方号被拒，剩两行", 2, r.candidates.size)
        assertEquals(listOf("甲", "乙"), r.candidates.map { it.name })
        assertEquals(
            "未读必须逐行独立：甲(无badge)=false、乙(4)=true",
            listOf(false, true),
            r.candidates.map { it.unread },
        )
        assertEquals(Reason.OFFICIAL_ROW, r.rejected.single().reason)
    }

    @Test
    fun `unread defaults to false for a candidate built by hand`() {
        // 默认值 = false：现有调用点（只传前 4 个参数）不必改，也不会被误判成未读
        val c = IvyConversationList.Candidate(0, "甲")
        assertTrue("unread 默认必须是 false", !c.unread)
    }
}
