package com.love.soulmate.core

import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.util.regex.Pattern
import javax.xml.parsers.DocumentBuilderFactory

data class UiNode(
    val x1: Int, val y1: Int, val x2: Int, val y2: Int,
    val text: String,
    val rid: String,
    val cls: String,
    val clickable: Boolean,
    val desc: String,
    /**
     * 节点属于哪个应用。
     *
     * ★ 2026-11-27 为什么要这个：
     *   面板 dump 出来的是**整个屏幕**，本 App 的悬浮停止按钮
     *   （「■ 停止」，在右边 x≈1098..1220）会混进别的 App 的节点里。
     *   小红书的聊天页按 x1 判左右，那个悬浮按钮 x1 很大 → 被当成
     *   「我发的消息」→ 整条会话最后一条永远算成「我发的」→ 永远不回。
     *   有了包名就能在自己的 bot 里把这些外部节点滤掉。
     */
    val pkg: String = "",
    /**
     * 这个节点是不是被某一层**可点击容器**包住的子节点（自己不可点）。
     *
     * ★ 2026-11-27 为什么要有这个：
     *   小红书的聊天页底部有一排快捷短语按钮（hello / 谢谢宝 / 呃 / 在干嘛 / 喜欢），
     *   它们是 TextView、在消息区的最下面，和无障碍树里的真气泡长得一模一样。
     *   靠文字内容列黑名单永远列不全，靠 y 坐标又会被「消息正好在底部」破坏。
     *
     * ★ 但**光有这一个字段区分不了**（实测，别被第一印象骗了）：
     *   真消息气泡**也**被一层 clickable 容器包着（点气泡会弹回复/复制菜单）。
     *   真正的差别是容器的**宽度**：
     *     · 气泡的容器撑满整行（实测 860~1220px）
     *     · 按钮的容器只有两百来像素
     *   所以 XhsBot 是「inClickable && 容器宽 < 85% 屏宽」才判成按钮。
     *   这里只负责把「有没有被包住」标出来，宽度的判断留给各平台自己定。
     */
    val inClickable: Boolean = false,
    /**
     * 无障碍树里的 `enabled` 属性（★ F4，2026-11-28）。
     *
     * ★ 为什么必须读这个属性：
     *   青藤评论输入区的「发送」是 `rid=submit` 的 TextView，**空输入时 enabled=false**。
     *   旧代码按文字找按钮、找到就点 —— 在 disabled 状态下点下去的是一次空放：
     *   评论没发出去，读回验证也匹配不上，然后整条被记成 verify_failed，
     *   看上去像「发了没生效」，实际是「压根没发」。
     *
     * 缺省 false（= 属性不存在当不可用）。宁可漏发一条，也不要在不可用的按钮上乱点：
     * 漏发只丢一条评论，误点会把草稿/键盘状态搅乱，后面十几秒全废。
     */
    val enabled: Boolean = false,
) {
    val w get() = x2 - x1
    val h get() = y2 - y1
    val cx get() = (x1 + x2) / 2
    val cy get() = (y1 + y2) / 2
}

/**
 * 界面树读取 + 基础操作。
 *
 * 全机型通用性依赖：
 *   · 读取走 u2 server（不依赖分辨率）
 *   · 操作优先按 rid / text 定位节点
 *   · 必须用坐标时一律走相对比例
 */
object Ui {

    private val BOUNDS = Pattern.compile("\\[(\\d+),(\\d+)]\\[(\\d+),(\\d+)]")

    fun dumpHierarchy(): String {
        // 优先 u2：目标应用列表页持续刷新，系统 dump 会卡在 idle 等待
        val viaU2 = U2.dump()
        if (viaU2.contains("<hierarchy")) return viaU2
        // ★ fallback 必须带 timeout：`uiautomator dump` 在页面持续刷新时会无限等 idle
        //   （Android 16 实测卡了 4 分钟，整轮停在那儿）。
        //   12 秒拿不到就当这次没读到，让调用方重试 —— 比死等强。
        val t0 = System.currentTimeMillis()
        // ★ 先删除旧文件，并用 && 保证只有删除成功后才 dump 和 cat；这样即使 timeout
        //   不产出新文件，也绝不会把上一轮的页面树当成本轮结果返回。
        val out = Shell.exec(
            "rm -f /sdcard/_ui.xml && " +
                "timeout 12 uiautomator dump /sdcard/_ui.xml >/dev/null 2>&1 && " +
                "cat /sdcard/_ui.xml"
        )
        val valid = isValidFallbackHierarchy(out)
        android.util.Log.w(
            "SoulMate",
            "Ui.dumpHierarchy: u2 没拿到，fallback 耗时 ${System.currentTimeMillis() - t0}ms，" +
                "得到 ${out.length} chars，${if (valid) "可用" else "丢弃（空 / 无 hierarchy）"}"
        )
        return if (valid) out else ""
    }

    /** 纯校验：fallback 输出须非空且包含层级根标记；失败时调用方必须重试，不可用旧树。 */
    internal fun isValidFallbackHierarchy(xml: String): Boolean =
        xml.isNotBlank() && xml.contains("<hierarchy") && xml.trimEnd().endsWith("</hierarchy>")

    fun parse(xml: String): List<UiNode> {
        if (xml.isBlank() || !xml.contains("<hierarchy")) return emptyList()
        val out = ArrayList<UiNode>(256)
        try {
            val f = DocumentBuilderFactory.newInstance()
            f.isNamespaceAware = false
            val db = f.newDocumentBuilder()
            val doc = db.parse(InputSource(StringReader(xml)))
            val nodes = doc.getElementsByTagName("node")

            // ★ 2026-11-27：先标出「可点击祖先」的矩形集合。
            //
            // 目的：帮各平台把**气泡文本**和**按钮上的文字**区分开。
            // 小红书聊天页底部有一排快捷短语按钮（hello / 谢谢宝 / 呃 / 在干嘛 / 喜欢），
            // 它们和真消息一样都是 TextView，光看 class 分不出来。
            // 注意：真气泡也被 clickable 容器包着，所以这个标记单独不够用，
            // 各平台要再结合容器宽度判断（见 UiNode.inClickable 的说明）。
            val clickRects = ArrayList<IntArray>()
            for (i in 0 until nodes.length) {
                val e = nodes.item(i) as? Element ?: continue
                if (e.getAttribute("clickable") != "true") continue
                val cm = BOUNDS.matcher(e.getAttribute("bounds") ?: "")
                if (!cm.find()) continue
                clickRects.add(
                    intArrayOf(
                        cm.group(1).toInt(), cm.group(2).toInt(),
                        cm.group(3).toInt(), cm.group(4).toInt()
                    )
                )
            }

            for (i in 0 until nodes.length) {
                val e = nodes.item(i) as? Element ?: continue
                val b = e.getAttribute("bounds") ?: ""
                val m = BOUNDS.matcher(b)
                if (!m.find()) continue
                val x1 = m.group(1).toInt()
                val y1 = m.group(2).toInt()
                val x2 = m.group(3).toInt()
                val y2 = m.group(4).toInt()
                val clickable = e.getAttribute("clickable") == "true"
                // 自己可点不算；要有别的可点容器恰好包住它才算
                val inClickable = !clickable && clickRects.any {
                    it[0] <= x1 && it[1] <= y1 && it[2] >= x2 && it[3] >= y2 &&
                        !(it[0] == x1 && it[1] == y1 && it[2] == x2 && it[3] == y2)
                }
                out.add(
                    UiNode(
                        x1 = x1, y1 = y1, x2 = x2, y2 = y2,
                        text = e.getAttribute("text") ?: "",
                        rid = (e.getAttribute("resource-id") ?: "").substringAfterLast('/'),
                        cls = (e.getAttribute("class") ?: "").substringAfterLast('.'),
                        clickable = clickable,
                        desc = e.getAttribute("content-desc") ?: "",
                        pkg = e.getAttribute("package") ?: "",
                        inClickable = inClickable,
                        enabled = e.getAttribute("enabled") == "true",
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return out
    }

    fun snap(): List<UiNode> = parse(dumpHierarchy())

    // ---------- 操作 ----------

    fun tap(x: Int, y: Int) {
        if (!U2.click(x, y)) Shell.run("input tap $x $y")
    }

    /** 按屏幕比例点（0.0-1.0），换机型也能用 */
    fun tapRel(rx: Double, ry: Double) {
        tap(Screen.px(rx), Screen.py(ry))
    }

    fun longPress(x: Int, y: Int, ms: Int = 1200) {
        Shell.run("input swipe $x $y $x $y $ms")
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, ms: Int = 400) {
        Shell.run("input swipe $x1 $y1 $x2 $y2 $ms")
    }

    /** 按屏幕比例滑（0.0-1.0） */
    fun swipeRel(x1: Double, y1: Double, x2: Double, y2: Double, ms: Int = 400) {
        swipe(Screen.px(x1), Screen.py(y1), Screen.px(x2), Screen.py(y2), ms)
    }

    fun back() {
        Shell.run("input keyevent 4")
    }

    // ---------- 输入法 ----------

    private const val IME_ADB = "com.android.adbkeyboard/.AdbIME"

    @Volatile
    private var imeSwitched = false

    private var savedIme: String = ""

    /**
     * 切到 ADBKeyboard。
     *
     * 踩坑（真实反馈）：用户平时用搜狗，代码却往 ADBKeyboard 发广播，
     * 结果 ADBKeyboard 没启用 → 广播没人接 → 文字根本没进输入框，
     * 表现为「找到了要回的人，但就是没发出去」。
     *
     * 所以发消息前必须确认输入法，发完再切回去。
     */
    fun ensureAdbIme(): Boolean {
        val cur = Shell.exec("settings get secure default_input_method").trim()
        if (cur.contains("adbkeyboard")) {
            imeSwitched = false
            return true
        }
        savedIme = cur
        Shell.run("ime enable $IME_ADB")
        Shell.run("ime set $IME_ADB")
        Thread.sleep(1200)
        val now = Shell.exec("settings get secure default_input_method").trim()
        imeSwitched = now.contains("adbkeyboard")
        return imeSwitched
    }

    /** 切回用户原来的输入法，别把人家的键盘弄没了 */
    fun restoreIme() {
        if (!imeSwitched) return
        try {
            if (savedIme.isNotBlank() && !savedIme.contains("adbkeyboard")) {
                Shell.run("ime set $savedIme")
            } else {
                // 找不到原输入法就还原成搜狗（国内机型最常见）
                Shell.run("ime set com.sohu.inputmethod.sogou.oem/" +
                        "com.sohu.inputmethod.sogou.SogouIME")
            }
            Thread.sleep(600)
        } catch (_: Throwable) {
        }
        imeSwitched = false
    }

    /**
     * 输入文本（含中文）。
     *
     * 不再用 ADBKeyboard —— 实测它会让 目标应用的输入框节点直接消失。
     * 改走 u2 剪贴板（setClipboard + pasteClipboard，一次 shell 内完成）。
     */
    fun inputText(text: String): Boolean = U2.inputText(text)

    fun clearInput(): Boolean = U2.clearInput()

    // ---------- 前台信息 ----------

    private val FOCUS_RE = Regex("""u(\d+)\s+([\w.]+)/([\w.$]+)""")

    /**
     * 解析当前焦点窗口。
     *
     * ★ 踩坑（模拟器上暴露的严重问题）：
     *   `dumpsys window | grep mCurrentFocus` 在某些设备上会输出**多行**
     *   （模拟器就是两行：App 和 目标应用 各一行）。
     *   原来用 findFirst 取第一行，读到的是 App，于是永远判定「不在 目标应用」，
     *   整轮流程被跳过。
     *
     *   正确做法：**取最后一行**（dumpsys 里越靠后越靠上层），
     *   并且如果最后一个不是目标包、但列表里确实有目标包，就认为目标包可见。
     */
    private fun focusLines(): List<Triple<Int, String, String>> {
        val out = Shell.exec("dumpsys window | grep mCurrentFocus")
        return FOCUS_RE.findAll(out).map {
            Triple(
                it.groupValues[1].toIntOrNull() ?: -1,
                it.groupValues[2],
                it.groupValues[3].substringAfterLast('.')
            )
        }.toList()
    }

    /** 当前最上层包名（多行时取最后一行） */
    fun currentPackage(): String = focusLines().lastOrNull()?.second ?: ""

    /** 当前最上层 Activity（多行时取最后一行） */
    fun currentActivity(): String = focusLines().lastOrNull()?.third ?: ""

    /** 当前用户空间（多行时取最后一行） */
    fun currentUser(): Int = focusLines().lastOrNull()?.first ?: -1

    /**
     * 指定包是否在前台可见。
     * 多行输出时，只要列表里有它就算可见（模拟器同时挂两个窗口的情况）。
     */
    fun isForeground(pkg: String): Boolean = focusLines().any { it.second == pkg }

    /**
     * 等焦点稳定后再读，避免读到「切换过程中」的空值。
     *
     * ★ 踩坑：App 调 moveTaskToBack 后约 1.5-2 秒内，mCurrentFocus 会短暂为空。
     *   原来直接把「空」当成「App 已退出」，结果紧接着去读当前包名拿到空串，
     *   整轮跑挂（日志表现为「读不到当前用户空间」）。
     *
     * @param timeoutMs 最长等待
     * @return 是否等到了有效焦点
     */
    fun waitFocusReady(timeoutMs: Long = 6000): Boolean {
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            if (focusLines().isNotEmpty()) return true
            Thread.sleep(300)
        }
        return focusLines().isNotEmpty()
    }

    /**
     * 等指定包退出前台（切后台/被覆盖）。
     * 焦点为空时**继续等**，不算退出。
     */
    fun waitUntilNotForeground(pkg: String, timeoutMs: Long = 8000): Boolean {
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            val lines = focusLines()
            if (lines.isNotEmpty() && lines.none { it.second == pkg }) return true
            Thread.sleep(400)
        }
        return focusLines().none { it.second == pkg }
    }
}
