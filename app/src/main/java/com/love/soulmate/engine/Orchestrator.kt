package com.love.soulmate.engine

import android.content.Context
import com.love.soulmate.core.Screen
import com.love.soulmate.core.StopSignal
import com.love.soulmate.core.Ui
import com.love.soulmate.llm.Replier
import com.love.soulmate.platform.ChatDetail
import com.love.soulmate.platform.ChatPlatform
import com.love.soulmate.platform.ChatRow
import com.love.soulmate.platform.Msg
import com.love.soulmate.platform.Profile
import com.love.soulmate.soul.SoulBot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

data class LogItem(val time: String, val level: String, val text: String)

data class EngineState(
    val running: Boolean = false,
    val phase: String = "idle",       // idle / match / scan / reply
    val pending: Int = 0,
    val sentThisHour: Int = 0,
    val lastRun: String = "",
    val account: String = "",         // 当前 Soul 账号昵称
)

/**
 * 编排器：扫列表 → 靠预览判断谁没回 → 逐个打开处理 → 发送。
 *
 * 关键设计（在电脑版上实盘验证过）：
 *   列表预览就是「最后一条消息」。只要预览 == 我上次发的那句，
 *   她肯定没回，直接跳过不打开。这样 50 多个会话通常只需要打开 0-3 个。
 */
class Orchestrator(private val ctx: Context) {

    companion object {
        private const val SAME_PERSON_GAP = 45_000L   // 同一人最少隔 45 秒
        private const val GLOBAL_GAP = 20_000L        // 任意两条最少隔 20 秒
        private const val HOURLY_CAP = 25
        private const val DAILY_CAP = 120
        private const val BLOCKED = "野源葵|做你的小太阳☀|顾倍瑜|两忘"

        /** 属地不符被跳过后，多久之内不重复读她的资料（过了就重新核实一次） */
        private const val SKIP_RECHECK_MS = 3 * 24 * 3600_000L

        /** 同一个会话连续打不开几次后进入退避 */
        private const val OPEN_FAIL_MAX = 3

        /** 打不开的退避时长 */
        private const val OPEN_FAIL_BACKOFF_MS = 3 * 24 * 3600_000L

        /** 「匹配额度已用完」这个结论保留多久（不写成一整天：不确定额度几点刷新） */
        private const val QUOTA_EMPTY_TTL_MS = 6 * 3600_000L

    }

    private val _state = MutableStateFlow(EngineState())
    val state: StateFlow<EngineState> = _state

    private val _logs = MutableStateFlow<List<LogItem>>(emptyList())
    val logs: StateFlow<List<LogItem>> = _logs

    private val blockedNames = BLOCKED.split("|")

    /**
     * 写一条日志。
     *
     * 从 private 改成 public（2026-11-24）：
     * Monitor 常驻监控需要往同一个日志流里写，
     * 否则界面收不到监控状态。
     */
    fun log(text: String, level: String = "info") {
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date())
        _logs.value = (_logs.value + LogItem(t, level, text)).takeLast(300)
        // 同时写 logcat，方便 adb 侧排查（早期只写内存，导致日志看不见）
        try {
            when (level) {
                "error" -> android.util.Log.e("SoulMate", text)
                "warn" -> android.util.Log.w("SoulMate", text)
                else -> android.util.Log.i("SoulMate", text)
            }
        } catch (_: Throwable) {
        }
    }

    /** 供 UI 层写日志（点在 UI 线程之外也能调） */
    fun logExternal(text: String, level: String = "info") = log(text, level)

    // ---------- 持久化（按账号昵称分区，不按用户空间）----------

    /** 当前账号 key，空则用 _default */
    private fun accKey(): String {
        val n = com.love.soulmate.soul.Account.lastKnown()
        if (n.isBlank()) return "_default"
        return n.replace(Regex("""[\\/:*?"<>|\s]"""), "_").take(30)
    }

    private fun handledFile() = File(ctx.filesDir, "handled_${accKey()}.json")
    private fun sendLogFile() = File(ctx.filesDir, "send_log_${accKey()}.json")
    private fun sentMsgFile() = File(ctx.filesDir, "sent_msg_${accKey()}.json")

    // ---------- 发过的消息记录（核心判断依据）----------

    /**
     * 一条「我发出去的消息」记录。
     *
     * ── 为什么用这个代替原来的 handled 预览对比 ──
     * 用户提的思路（更简单可靠）：
     *   记住自己发过的内容 → 列表预览 == 我发的 → 说明她没回，跳过
     *                      → 预览 != 我发的 → 她说了新的，需要回
     *
     * 比原来的方案好在：
     *   · 不依赖未读角标（那是一次性信号，点开就没了）
     *   · 不依赖「谁发的」语义猜测（容易猜错）
     *   · 列表预览就是最后一条消息，直接比对文字，零歧义
     */
    private class SentMsg(
        val text: String,     // 我发的内容
        val at: Long,         // 发送时间
    )

    /**
     * 读「我发过的消息」。
     *
     * ★ 2026-11-25 改成读数据库（原来读 sent_msg_xxx.json）。
     * 旧的 JSON 已不再写入，但为了不丢历史，第一次读时会把 JSON 迁移进库。
     */
    private fun loadSentMsgs(): MutableMap<String, SentMsg> {
        val m = HashMap<String, SentMsg>()
        val acc = accKey()
        try {
            // 迁移旧 JSON（只做一次，成功后删掉）
            val f = sentMsgFile()
            if (f.exists()) {
                try {
                    val j = JSONObject(f.readText())
                    j.keys().forEach { name ->
                        val o = j.optJSONObject(name) ?: return@forEach
                        val tx = o.optString("t", "")
                        val at = o.optLong("at", 0L)
                        if (tx.isNotBlank() && at > 0) {
                            com.love.soulmate.core.Db.saveSent(acc, name, tx, at)
                        }
                    }
                    f.delete()
                } catch (_: Throwable) {
                }
            }

            com.love.soulmate.core.Db.getAllSent(acc).forEach { (name, v) ->
                if (v.first.isNotBlank() && v.second > 0) {
                    m[name] = SentMsg(v.first, v.second)
                }
            }
        } catch (_: Throwable) {
        }
        return m
    }

    private fun saveSentMsgs(m: Map<String, SentMsg>) {
        try {
            val acc = accKey()
            m.forEach { (name, s) ->
                com.love.soulmate.core.Db.saveSent(acc, name, s.text, s.at)
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * 记一条我发出去的消息。
     *
     * @param freshTime true  = 这条是**刚发出去**的，时间记为现在（发送成功后调用）
     *                  false = 只是打开会话时看到「最后一条是我之前发的」，
     *                          把内容补进记录。**同一句话保留最初记下的时间。**
     *
     * ── 为什么要区分（2026-11-27 修的 bug）──
     * 原来不管「刚发」还是「打开时看到」都把时间写成现在。
     * 但回复流程每轮都会逐个打开会话，于是「我发出消息的时间」
     * 每打开一次就被续期一次：
     *   · 只要 SoulMate 每隔不到 N 天跑一轮，「超过 N 天没回」永远不成立 → 永远不删；
     *   · 反过来隔了 N 天以上没跑，下一次打开时全部超期 → 一次性全删。
     * 「几天没回」必须从消息发出去那一刻算，不能从上次打开算。
     */
    private fun recordSentMsg(name: String, text: String, freshTime: Boolean = true) {
        val m = loadSentMsgs()
        val t = text.trim()
        val old = m[name]
        m[name] = if (!freshTime && old != null && squash(old.text) == squash(t)) {
            old
        } else {
            SentMsg(t, System.currentTimeMillis())
        }
        saveSentMsgs(m)
    }

    /** 去掉所有空白，用来判断「是不是同一句话」（读回来的空格可能不一样） */
    private fun squash(s: String): String = s.replace(Regex("""\s+"""), "")

    /**
     * 这个会话名是不是「我自己的某个账号昵称」。
     *
     * ── 为什么需要（2026-11-28）──
     *   审计 §2.2 证据 3：`账号B` 既是我登录的账号之一，又出现在 peer 列表里。
     *   Soul 的会话列表会把「我在另一个账号上聊过的自己」也当一个会话显示，
     *   于是同一段对话被两个账号各读一遍、各回一次。
     *
     * 判据用 `Account.knownList()`（历史识别到过的所有账号昵称），
     * 不只看当前账号 —— 切号之后当前账号已经变了，
     * 只有「全部已知账号」才能把跨账号那个自己挡掉。
     *
     * ★ 2026-11-28 复核「④」：名单从「只靠 knownList」扩成
     *   [Account.configuredNicks]（`switch_list` + `knownList` + `lastKnown`）。
     *   原因：`knownList` 只在**账号校验通过**后才写入，**首轮**它可能只有一个账号，
     *   于是另一个账号的昵称漏过滤 → 「自己」的会话被当普通 peer 读+回一次
     *   （正是审计 §2.2 说的跨账号重复）。
     *   配置里登记的昵称（`switch_list` 是 Soul「切换账号」页读到的完整名单，
     *   每轮开头 `readSoulAccounts()` 就会写好）是**已知的，不需要先验证**。
     */
    private fun isOwnAccountNick(peer: String): Boolean {
        val p = peer.trim()
        if (p.isBlank()) return false
        // 当前账号
        val cur = com.love.soulmate.soul.Account.lastKnown().trim()
        if (cur.isNotBlank() && cur == p) return true
        // 配置里登记的全部账号 + 历史上识别过的（内部已过 isValidNickname）
        val known = try {
            com.love.soulmate.soul.Account.configuredNicks()
        } catch (_: Throwable) {
            emptyList()
        }
        return known.any { it.trim() == p }
    }

    /**
     * 取「最近 7 天我发过的全部文本」（跨账号），给生成和发送前的查重用。
     *
     * ── 为什么要跨账号 ──
     *   审计里 18 条逐字重复 **全部**发生在「账号A × 账号B」这一对账号之间，
     *   同一个女生被两个账号各发了一次同样的句子。
     *   如果只查当前账号的记录，这 20.9% 一条都拦不住。
     *
     * ── 为什么在 DB 之外再兜一层 ──
     *   `sent` 表（一个 peer 一行）也一起读进来：`sent_text` 是这次新加的表，
     *   重装/升级后是空的，但 `sent` 里还留着上一版发过的最后一句 ——
     *   不并进来，升级后第一轮就可能把刚发过的话再说一遍。
     */
    private fun recentSentForLint(): List<com.love.soulmate.llm.VoiceLint.SentRecord> {
        val out = ArrayList<com.love.soulmate.llm.VoiceLint.SentRecord>()
        try {
            com.love.soulmate.core.Db.recentSentTexts(days = 7, limit = 400).forEach {
                out.add(
                    com.love.soulmate.llm.VoiceLint.SentRecord(
                        peer = it.peer, text = it.text, at = it.at
                    )
                )
            }
        } catch (_: Throwable) {
        }
        // 兜底：`sent` 表里「我发给每个人的最后一句」
        try {
            // ★ 复核「④」：同样用 configuredNicks()，首轮也能拿到全部账号的 key
            val accounts = com.love.soulmate.soul.Account.configuredNicks()
            accounts.filter { it.isNotBlank() }.distinct().forEach { name ->
                val key = name.replace(Regex("""[\\/:*?"<>|\s]"""), "_").take(30)
                com.love.soulmate.core.Db.getAllSent(key).forEach { (peer, v) ->
                    if (v.first.isNotBlank() && v.second > 0) {
                        out.add(
                            com.love.soulmate.llm.VoiceLint.SentRecord(
                                peer = peer, text = v.first, at = v.second
                            )
                        )
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return out
    }

    /**
     * 生成回复时传给 [Replier] 的额外上下文。
     *
     * 每一项都是「拿得到才给，拿不到就是空串」——提示词里对应那一行直接不出现。
     * 审计 §4 列的缺口里，这一层补上了：对方简介、起因、已答事实，
     * 以及全局已发文本（查重用）。
     */
    private fun buildExtras(
        peer: String,
        prof: Profile,
        origin: String = "",
        tone: String = "",
    ): Replier.Extras {
        val prev = try {
            com.love.soulmate.core.Db.getPerson(accKey(), peer)
        } catch (_: Throwable) {
            null
        }
        return Replier.Extras(
            origin = origin.ifBlank { tone },
            signature = prof.signature.ifBlank { prev?.signature ?: "" },
            age = prof.age,
            recentSent = recentSentForLint(),
        )
    }

    /**
     * 发送前的最后一道查重。
     *
     * 调用点就在 `SoulBot.send` / `bot.send` / `IvyBot.sendComment` 之前。
     * 生成阶段已经过 [VoiceLint] 的 R16，这里再判一次的原因是：
     *   · 生成和发送之间隔着限流、followUp、界面操作，几百毫秒到几秒；
     *   · 同一轮里两个账号/两个 peer 可能先后生成出同一句
     *     （审计的重复就是「隔了 12-40 分钟的两个账号」，同一轮内的更常见）。
     *
     * @return 命中的原因；null = 不重复，可以发
     */
    private fun dupReasonOrNull(
        peer: String,
        text: String,
        recent: List<com.love.soulmate.llm.VoiceLint.SentRecord>,
    ): String? = try {
        com.love.soulmate.llm.VoiceLint.duplicateReason(peer, text, recent)
    } catch (_: Throwable) {
        null
    }

    /**
     * 记一条「我发出去的文本」（成功发送之后立即调用）。
     *
     * 两个作用：
     *   ① 下一轮（哪怕换了账号）能查到「这句已经发过」
     *   ② 生成阶段把它作为【最近已经发过的句子】喂给模型
     */
    private fun recordSentText(peer: String, text: String) {
        try {
            com.love.soulmate.core.Db.saveSentText(accKey(), peer, text)
        } catch (_: Throwable) {
        }
    }

    /**
     * 标记「这条会话我主动跳过了」（冷淡词 / 软收尾 / IP 不符）。
     *
     * ── 踩过的坑（2026-11-24，严重）──
     * 原来直接把「当前预览」写进 sentMsgs 当「我发的内容」。
     * 但预览是**她说的**，不是我说的！
     *
     * 后果：needReply 下一轮比对时，预览和她那句话一致 → 判定「她没回」→ 永远跳过。
     * 实测漏掉了 8 个未读会话（截图里明明 9 个红点，代码只认出 1 个）。
     *
     * ── 正确做法 ──
     * 只记录「这次已经判断过了」这个事实，用**独立字段**区分，
     * 而不是伪装成「我发过的话」。
     */
    private fun markSkipped(name: String, preview: String) {
        val pv = preview.trim()
        if (name.isBlank() || pv.isBlank()) return
        // 只写这一条（2026-11-27 修）。原来先把全部记录读出来再全部重写一遍，
        // 等于每次都把**所有人**的跳过时间续期，有效期形同虚设。
        try {
            com.love.soulmate.core.Db.saveSkipped(accKey(), name, pv)
        } catch (_: Throwable) {
        }
    }

    /** IP 属地记录的存储文件（和 sentMsgs 放一起） */
    private fun ipRecordsFile(): File =
        File(ctx.filesDir, "ip_records.json")

    /** 读「每个人的 IP 属地」记录 */
    private fun loadIpRecords(): MutableMap<String, String> {
        val m = HashMap<String, String>()
        try {
            val f = ipRecordsFile()
            if (f.exists()) {
                val j = JSONObject(f.readText())
                j.keys().forEach { m[it] = j.optString(it) }
            }
        } catch (_: Throwable) {
        }
        return m
    }

    /**
     * 记下某个人的 IP 属地。
     *
     * ── 为什么要记（2026-11-25）──
     * 用户要求「删除废弃会话」的规则之一是「不在我选择的地区」。
     * 但聊天列表页**看不到 IP**，必须点进会话才能读到。
     * 为了不在删除时逐个点进去（每人 20-40 秒），
     * 就在平时筛人/读资料时把 IP 顺手记下来，删除时直接查表。
     *
     * 没记过的人一律不删（宁可留着，不误删）。
     */
    private fun recordIp(name: String, ip: String) {
        val v = ip.trim()
        if (name.isBlank() || v.isBlank()) return
        try {
            val m = loadIpRecords()
            if (m[name] == v) return          // 没变就不写盘
            m[name] = v
            val j = JSONObject()
            m.forEach { (k, val2) -> j.put(k, val2) }
            ipRecordsFile().writeText(j.toString())
        } catch (_: Throwable) {
        }
    }

    /**
     * 清掉用不上的旧发送记录。
     *
     * ── 2026-11-27 修（原来有两个问题）──
     *   ① 只把「剩下的」重新写了一遍，没调用任何删除 → 实际一条都没清，
     *      日志却报「已清理 N 条」
     *   ② 天数写死 2 天，和「超过 N 天没回就删」没有关系。①修好之后，
     *      N ≥ 2 时记录会先被清掉，按天数删就永远轮不到
     *
     * 现在：真正从库里删；保留天数由调用方按 deadChatDays 算。
     *
     * @param keepDays 保留最近几天内的记录
     * @return 实际删掉几条
     */
    private fun cleanupOldSent(keepDays: Int): Int {
        if (keepDays <= 0) return 0
        val acc = accKey()
        val cutoff = System.currentTimeMillis() - keepDays * 24L * 3600_000
        val before = loadSentMsgs().size
        com.love.soulmate.core.Db.deleteSentBefore(acc, cutoff)
        // ★ 2026-11-28：全局已发文本索引跟着一起清。
        //   查重窗口是 7 天，所以至少保留 7 天（keepDays 更小时按 7 算）——
        //   清太勤会让 R16 失效，把那 20.9% 的重复原样放回来。
        try {
            com.love.soulmate.core.Db.purgeSentTextBefore(maxOf(keepDays, 8))
        } catch (_: Throwable) {
        }
        return before - loadSentMsgs().size
    }

    private fun loadHandled(): MutableMap<String, String> {
        val m = HashMap<String, String>()
        try {
            val f = handledFile()
            if (f.exists()) {
                val j = JSONObject(f.readText())
                j.keys().forEach { m[it] = j.optString(it) }
            }
        } catch (_: Throwable) {
        }
        return m
    }

    private fun saveHandled(m: Map<String, String>) {
        try {
            val j = JSONObject()
            m.forEach { (k, v) -> j.put(k, v) }
            handledFile().writeText(j.toString())
        } catch (_: Throwable) {
        }
    }

    private class SendEvent(val at: Long, val user: Int, val name: String)

    private fun loadSendLog(): MutableList<SendEvent> {
        val list = ArrayList<SendEvent>()
        try {
            val f = sendLogFile()
            if (f.exists()) {
                val arr = org.json.JSONArray(f.readText())
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    list.add(SendEvent(o.optLong("at"), o.optInt("user"), o.optString("name")))
                }
            }
        } catch (_: Throwable) {
        }
        return list
    }

    private fun saveSendLog(list: List<SendEvent>) {
        try {
            val cut = System.currentTimeMillis() - 3L * 86400_000
            val arr = org.json.JSONArray()
            list.filter { it.at > cut }.forEach {
                arr.put(JSONObject().put("at", it.at).put("user", it.user).put("name", it.name))
            }
            sendLogFile().writeText(arr.toString())
        } catch (_: Throwable) {
        }
    }

    /** 发送前的风控检查 */
    private fun checkRate(user: Int, name: String): String? {
        val now = System.currentTimeMillis()
        val ev = loadSendLog()
        val same = ev.filter { it.user == user && it.name == name }.maxOfOrNull { it.at } ?: 0
        if (same > 0 && now - same < SAME_PERSON_GAP) {
            return "同一人冷却 ${(SAME_PERSON_GAP - (now - same)) / 1000}s"
        }
        val any = ev.maxOfOrNull { it.at } ?: 0
        if (any > 0 && now - any < GLOBAL_GAP) {
            return "全局冷却 ${(GLOBAL_GAP - (now - any)) / 1000}s"
        }
        if (ev.count { now - it.at < 3600_000 } >= HOURLY_CAP) return "本小时已达上限"
        if (ev.count { now - it.at < 86400_000 } >= DAILY_CAP) return "今日已达上限"
        return null
    }

    /**
     * 用视觉确认页面健康，异常则尝试恢复。
     *
     * 为什么需要：之前流程卡死全靠人工看截图猜原因。
     * 现在每进一个关键阶段前看一眼，能自动认出「额度用完 / 网络错误 / 弹窗」并处理掉。
     *
     * @param stage 当前阶段名，仅用于日志
     * @return 是否健康（或已恢复成功）
     */
    private fun ensureHealthy(stage: String): Boolean {
        val act = Ui.currentActivity()
        val st = com.love.soulmate.core.StateReader.read(act)
        val label = com.love.soulmate.core.StateReader.label(st.state)

        val healthy = st.state in setOf(
            com.love.soulmate.core.StateReader.PageState.MAIN,
            com.love.soulmate.core.StateReader.PageState.CHAT_LIST,
            com.love.soulmate.core.StateReader.PageState.CONVERSATION,
            com.love.soulmate.core.StateReader.PageState.PLANET,
            com.love.soulmate.core.StateReader.PageState.MATCH_PAGE,
        )

        if (healthy) {
            log("  [$stage] 页面正常：$label", "info")
            return true
        }

        log("  [$stage] 页面异常：$label「${st.reason}」", "warn")

        if (!st.canRecover) {
            log("  [$stage] 该状态无法自动恢复", "error")
            return false
        }

        if (com.love.soulmate.core.StateReader.tryRecover(st.state)) {
            Thread.sleep(1500)
            val after = com.love.soulmate.core.StateReader.read(Ui.currentActivity())
            val ok = after.state in setOf(
                com.love.soulmate.core.StateReader.PageState.MAIN,
                com.love.soulmate.core.StateReader.PageState.CHAT_LIST,
                com.love.soulmate.core.StateReader.PageState.PLANET,
            )
            log(
                "  [$stage] 恢复后：${com.love.soulmate.core.StateReader.label(after.state)}" +
                        if (ok) " ✓" else " ✗",
                if (ok) "info" else "warn"
            )
            return ok
        }
        return false
    }

    /**
     * 匹配阶段主循环。抽出来是为了让主流程更清晰，也方便单独跳过。
     */
    private fun runMatchLoop(
        user: Int,
        matcher: com.love.soulmate.soul.Matcher,
        q: com.love.soulmate.soul.Matcher.Quota,
    ) {
        if (q.left == 0) {
            markQuotaEmpty()
            log("u$user 匹配额度为 0，跳过匹配", "info")
            return
        }

        var matched = 0
        var fails = 0
        var round = 0
        val maxRounds = if (q.left > 0) q.left + 3 else 6

        // 原来 fails < 5，偶发几次界面抖动就整体放弃匹配。
        // 放宽到 12 次（额度本来就有限，别因为抖动浪费）
        while (matched < maxRounds && fails < 12 && round < maxRounds) {
            round++
            val live = matcher.readQuota()
            if (live.left == 0) {
                log("u$user 匹配额度已用完", "info")
                break
            }

            SoulBot.gotoMain()
            matcher.tapPlanetTab()
            Thread.sleep(1800)

            if (!matcher.startMatch()) {
                fails++
                log("u$user 第 $round 次匹配失败（没进对话）", "warn")
                continue
            }

            val (nm, tags) = matcher.readCard()
            val name = nm.ifBlank { "匹配用户$round" }

            // ★★★ 去她主页读真实资料（用户要求 2026-11-24）★★★
            //
            // 「灵魂匹配打招呼的时候，记得去她主页看下信息后再打招呼，
            //   光看标签不行」
            //
            // 匹配对话页顶部只有标签（星球名/引力签/认证/匹配度），
            // 这些都是别人给她打的标签，同质化严重，
            // 写出来就是「看你喜欢独处」这种谁都能说的废话。
            //
            // 主页上有她自己写的东西：
            //   · 签名
            //   · 瞬间（帖子）内容 ← 最值钱，有人有事有情绪
            //   · 灵魂画像
            //
            // 代价：多花 6-10 秒（进主页 + 读 + 返回）。
            // 但换来的是「接得上话」的开场白，值得。
            val homeInfo = try {
                com.love.soulmate.soul.UserHome.readFromConversation()
            } catch (s: StopSignal) {
                throw s
            } catch (t: Throwable) {
                log("  $name 读主页失败：${t.message}", "warn")
                null
            }

            if (homeInfo != null) {
                log(
                    "  $name 主页：签名「${homeInfo.signature.take(20)}」" +
                            " 瞬间 ${homeInfo.posts.size} 条"
                            + if (homeInfo.posts.isNotEmpty())
                        " 最新「${homeInfo.posts.first().replace("\n", " ").take(30)}」"
                    else "",
                    "info"
                )
            } else {
                log("  $name 主页读不到，退回用标签", "warn")
            }

            // 排除规则：先用主页资料过一遍（已婚带娃常在签名/瞬间里）
            val homeProf = Profile(
                ip = homeInfo?.ip ?: "",
                raw = buildList {
                    if (homeInfo != null) {
                        if (homeInfo.signature.isNotBlank()) add(homeInfo.signature)
                        addAll(homeInfo.posts.take(3))
                        addAll(homeInfo.traits)
                        if (homeInfo.planet.isNotBlank()) add(homeInfo.planet)
                    }
                    addAll(tags)
                },
                match = homeInfo?.matchRate ?: "",
            )

            val ex = com.love.soulmate.soul.Excluder.check(
                name = name,
                tags = homeProf.raw,
                post = homeInfo?.posts?.joinToString(" ").orEmpty(),
            )
            if (ex.exclude) {
                log("  $name 跳过：${ex.reason}", "info")
                SoulBot.gotoMain()
                continue
            }

            // ★ 生成开场白：优先用主页素材
            val opener = if (homeInfo != null && homeInfo.hasContent) {
                Replier.generateOpenerFromHome(name, homeProf, homeInfo.toPromptText())
            } else {
                // 退回原来的标签方式
                // ★ 2026-11-28：加上 extras（签名/起因/全局已发表），
                //   否则「X 这名字有点意思」这种模板句会连用好几个人（审计实测 3 人）。
                Replier.generate(
                    msgs = listOf(Msg("her", tags.joinToString(" / ").take(80), 0)),
                    profile = homeProf,
                    name = name,
                    extras = Replier.Extras(
                        origin = "灵魂匹配匹配到的",
                        signature = homeProf.signature.ifBlank { homeInfo?.signature ?: "" },
                        age = homeProf.age,
                        recentSent = recentSentForLint(),
                    ),
                    peerKey = name,
                )
            }
            if (opener == null) {
                log("$name 开场白生成失败", "warn")
                fails++
                SoulBot.gotoMain()
                continue
            }

            // ★ 发送前查重（2026-11-28）：开场白撞车很常见
            val openerDup = dupReasonOrNull(name, opener, recentSentForLint())
            if (openerDup != null) {
                log("$name 拦下重复开场白「${opener.take(16)}」：$openerDup", "warn")
                fails++
                SoulBot.gotoMain()
                continue
            }

            val sr = SoulBot.send(opener)
            if (sr.ok) {
                matched++
                fails = 0
                recordSend(user, name)
                recordSentText(name, opener)
                log("u$user 匹配 $name → $opener", "sent")
            } else {
                fails++
                log("$name 开场发送失败（${sr.error}）", "error")
                SoulBot.gotoMain()
            }
            Thread.sleep(3000)
        }
        log("u$user 匹配完成，共打开 $matched 个对话", "info")
    }

    private fun recordSend(user: Int, name: String) {
        val ev = loadSendLog()
        ev.add(SendEvent(System.currentTimeMillis(), user, name))
        saveSendLog(ev)
    }

    // ---------- 主流程 ----------

    /**
     * 灵魂匹配阶段。
     *
     * ★ 2026-11-27 挪到回复之后（用户确认）。
     * 原来排在回复前面：额度可用时（每天刷新后）先把额度跑完要 20-40 分钟，
     * 已经回了话的人要干等这么久才收到回复。匹配什么时候做都行，回复等不起。
     *
     * 另外两处省时间的：
     *   · 夜间免打扰时段整段跳过（匹配要发开场白）
     *   · 不久前刚确认「额度用完」就不再去读（见 quotaKnownEmpty）
     */
    private fun runMatchStage(user: Int) {
        if (!features.match) {
            log("u$user 未勾选「灵魂匹配」，跳过", "info")
            return
        }
        // ★ 电量守护（2026-11-28）：回复可能已经跑了几十分钟，电量会掉。
        //   匹配是新的一段（要发开场白），低电量时不该开始。
        if (!batteryAllowsRun("u$user 灵魂匹配")) return
        if (!canSendNow()) {
            log("u$user 夜间不发，跳过灵魂匹配", "info")
            return
        }
        if (quotaKnownEmpty()) {
            log("u$user ${quotaEmptyCheckedAt()} 刚确认过匹配额度已用完，这段时间不再去读", "info")
            return
        }
        if (!SoulBot.gotoMain()) {
            log("u$user 回不到主界面，跳过匹配", "warn")
            return
        }
        SoulBot.killDialogs()
        // ===== 阶段 0：灵魂匹配（只在勾选「匹配」时跑）=====
        //
        // 用户要求（2026-11-24）：每个功能独立开关，没勾就不跑。
        val matcher = com.love.soulmate.soul.Matcher
        _state.value = _state.value.copy(phase = "match")

        if (!features.match) {
            log("u$user 未勾选「灵魂匹配」，跳过", "info")
        } else {
            // ★ 进入匹配前先用视觉确认页面状态，异常则处理掉再进
            ensureHealthy("准备匹配")

            var q = matcher.readQuota()
            log("u$user 灵魂匹配剩余 ${if (q.left < 0) "读不到" else "${q.left} 次"}（${q.raw}）", "info")

            // ★ 读不到额度时，用视觉查明真实原因并尝试恢复
            if (q.left < 0) {
                val st = com.love.soulmate.core.StateReader.read(Ui.currentActivity())
                log("  页面状态：${com.love.soulmate.core.StateReader.label(st.state)}「${st.reason}」", "warn")

                // 额度用完是「正常但不可行动」的状态，直接跳过匹配
                if (st.state == com.love.soulmate.core.StateReader.PageState.QUOTA_EMPTY) {
                    log("  匹配额度已用完，今天不再匹配", "info")
                    com.love.soulmate.core.StateReader.tryRecover(st.state)
                    q = com.love.soulmate.soul.Matcher.Quota(0, "额度已用完")
                } else if (st.canRecover) {
                    if (com.love.soulmate.core.StateReader.tryRecover(st.state)) {
                        log("  已恢复，重新读额度", "info")
                        Thread.sleep(2000)
                        q = matcher.readQuota()
                        log("  重读额度：${if (q.left < 0) "仍读不到" else "${q.left} 次"}", "info")
                    } else {
                        log("  恢复失败，跳过匹配阶段", "warn")
                        SoulBot.gotoMain()
                        q = com.love.soulmate.soul.Matcher.Quota(0, "恢复失败")
                    }
                }
            }

            runMatchLoop(user, matcher, q)
        }
    }

    /** 处理当前空间，返回真正发出的条数（只算回复；匹配的开场白不计入） */
    fun processSpace(user: Int): Int {
        // ★ 电量守护（2026-11-28）：低电量时**不开始**回复这一段。
        //   已经开始的阶段不会被中途掐断（见 [batteryAllowsRun]），这里判的是入口。
        if (!batteryAllowsRun("u$user 回复")) return 0
        // ★ 回复在前，匹配在后（2026-11-27 用户确认）。说明见 runMatchStage。
        val replied = processSpaceCore(user)
        runMatchStage(user)
        return replied
    }

    private fun processSpaceCore(user: Int): Int {
        SoulBot.user = user
        Screen.reset()

        // 账号昵称运行时读，不写死
        val who = com.love.soulmate.soul.Account.lastKnown().ifBlank { "（未识别）" }
        log("── 账号：$who · 屏幕 ${Screen.desc()} ──", "info")

        // ★ 先把 目标应用 拉到前台再判断（踩坑：刚点完按钮 App 自己还在前台，
        //   此时直接判断会误报「不在 目标应用」，整轮回复被跳过）
        if (!Ui.isForeground(SoulBot.PKG)) {
            com.love.soulmate.core.Shell.run(
                "am start --user $user -n ${SoulBot.MAIN_ACT}"
            )
            // 目标应用 冷启动实测要 10-20 秒（模拟器更慢），必须轮询等它真起来
            var waitSoul = 0
            while (waitSoul < 30 && !Ui.isForeground(SoulBot.PKG)) {
                Thread.sleep(1000)
                waitSoul++
            }
            // 起来了再多给一点渲染时间
            if (Ui.isForeground(SoulBot.PKG)) Thread.sleep(3000)
            if (!Ui.isForeground(SoulBot.PKG)) {
                log("u$user 等 30 秒仍不可见，重启一次", "warn")
                com.love.soulmate.core.Shell.run("am force-stop ${SoulBot.PKG}")
                Thread.sleep(1500)
                com.love.soulmate.core.Shell.run(
                    "am start --user $user -n ${SoulBot.MAIN_ACT}"
                )
                var retry = 0
                while (retry < 40 && !Ui.isForeground(SoulBot.PKG)) {
                    Thread.sleep(1000)
                    retry++
                }
                Thread.sleep(3000)
            }
        }
        // ★ 先确保焦点稳定，再读当前空间。
        //   踩坑：App 刚启动/刚从后台切走时，mCurrentFocus 会短暂为空，
        //   这时读 currentUser() 拿到 -1，整轮就被跳过了。
        if (!Ui.waitFocusReady(8000)) {
            log("等待前台焦点超时，强制拉起目标应用后重试", "warn")
            com.love.soulmate.core.Shell.run(
                "am start --user 0 -n ${SoulBot.MAIN_ACT}"
            )
            Thread.sleep(5000)
            Ui.waitFocusReady(10000)
        }

        if (!SoulBot.ensureCurrentSpace()) {
            log("u$user 拉不起目标应用（焦点未稳定）", "error")
            com.love.soulmate.core.Pusher.alertTargetBroken(
                ctx, "拉不起目标应用",
                "等待 30 秒 + 强制重启都没能进入目标应用，本轮放弃。"
            )
            return 0
        }

        // ★ 检查是不是掉登录了
        //
        // 踩过的坑（2026-11-24）：目标应用 被登出后停在登录页，
        // App 还傻乎乎地找聊天列表，找不到就卡到超时，
        // 表现就是「回复时卡住」。必须一进来就检查。
        run {
            val st = com.love.soulmate.core.StateReader.read(Ui.currentActivity())
            if (st.state == com.love.soulmate.core.StateReader.PageState.LOGIN_EXPIRED) {
                log("u$user 目标应用掉登录了，需要你手动登录", "error")
                com.love.soulmate.core.Pusher.alert(
                    ctx,
                    "目标应用掉登录了",
                    """
                    |Soul 停在登录页，App 没法发消息。
                    |
                    |请在平板上手动登录 Soul（输手机号 + 验证码），
                    |登录后点 App 的「立即检查」就会继续。
                    |
                    |页面特征：${st.reason}
                    """.trimMargin(),
                    force = true,
                )
                return 0
            }
        }

        // ★ 发帖页检查（2026-11-27）
        //
        // 同城私聊点「私聊」坐标偏了会进到发帖页，而流程原来不认识这一页：
        // 按返回只会弹「保存草稿」，gotoMain 一路升级到重启 目标应用，
        // 而那一页右上角就是「发布」。这里先安全退出。
        // 内容框里有用户没发完的草稿时，退出函数不会动它 —— 那就停下来报警。
        if (!SoulBot.exitPublishPageIfAny()) {
            log("u$user 目标应用停在发帖页，里面有没发完的草稿，自动化不动它", "error")
            com.love.soulmate.core.Pusher.alert(
                ctx,
                "目标应用停在发帖页",
                "发帖页的内容框里有没发完的内容，自动化没有替你关。" +
                        "请手动保存或清掉草稿，再点「立即检查」。"
            )
            return 0
        }
        // ★ 先识别当前账号（目标应用 里的昵称），所有数据按账号分区
        val real = com.love.soulmate.soul.Account.readCurrent()
        if (real.isNotBlank()) {
            com.love.soulmate.soul.Account.setCurrent(real)
            _state.value = _state.value.copy(account = real)
            log("  ✓ 当前账号：$real", "info")
        } else {
            val last = com.love.soulmate.soul.Account.lastKnown()
            if (last.isNotBlank()) {
                _state.value = _state.value.copy(account = last)
                log("  ⚠ 读不到昵称，沿用上次：$last", "warn")
            } else {
                log("  ⚠ 读不到昵称，请先打开一次目标应用的「自己」页面", "warn")
            }
        }
        SoulBot.gotoMain()
        SoulBot.killDialogs()

        // ★ 删除废弃会话（用户要求 2026-11-25）
        //
        // 「删除废弃会话这个加到灵魂匹配这一轮操作后」
        //
        // ── 为什么放在这里（匹配之后、回复之前）──
        //   ① 匹配跑完后列表会多出刚聊的新人，正好一起清理
        //   ② 必须在扫回复列表**之前**清，否则死会话还占着顶部，
        //      真正有新消息的人被挤出 topN(8) —— 那正是
        //      「有些人回我话了但没被处理」的根因
        //
        // ── 删哪些 ──
        // 只删「最后一条是我发的、她一直没回」的会话。
        // 不删从没聊过的、也不删已经回我的（那些要回）。
        if (features.deleteDeadChats) {
            try {
                checkStop()
                // 数据库清理已挪到回复之后（2026-11-27），见 purgeStaleDbNow 的说明
                // ★ 2026-11-27 改：不再单独扫列表删会话
                //
                // 用户原话：
                // 「每次在回复的时候打开发现最后一条是我回的时候，
                //   就可以判断是否要删除这个聊天会话了」
                //
                // 所以平台会话的删除已经合并进回复流程
                // （见 processSpace 里 `d.lastSide != "her"` 那段，
                //   调用 shouldDeleteNow() 判断 + deleteChat 删除）。
                //
                // 这里只保留**数据库**清理 —— 它清的是本地记录，
                // 能处理「平台那边会话已经没了，但本地还留着」的残留。

                // ★ 清理数据库里「超过 N 天没聊」的人（2026-11-26 用户要求）
                //
                // 「如果超过n天没聊的用户聊天就要从数据库删除了」
                //
                // 为什么单独做一遍（而不是复用上面删掉的名字）：
                //   ① 上面删的是目标应用里的会话，这里删的是**本地数据库**
                //   ② 两者的判断依据不同：
                //      目标应用那边看「列表预览 + 我最后发送时间」
                //      数据库这边看「本地记录的最后一条消息时间」
                //   ③ 有些人在目标应用里已经被删/拉黑，列表里根本扫不到，
                //      但数据库还留着 —— 这一遍能把这类残留也清掉
            } catch (s: StopSignal) {
                throw s
            } catch (t: Throwable) {
                log("  清理废弃会话出错：${t.message}", "warn")
            }
        } else {
            log("u$user 未勾选「删除废弃会话」，跳过", "info")
        }

        // ===== 阶段 1：回复已有会话（只在勾选「回复」时跑）=====
        //
        // 用户要求（2026-11-24）：每个功能独立开关。
        if (!features.reply) {
            log("u$user 未勾选「回复会话」，跳过", "info")
            return 0
        }

        if (!SoulBot.gotoMain()) {
            log("u$user 回不到主界面", "error")
            return 0
        }
        SoulBot.killDialogs()

        // ★ 快速跳过：目标应用的数据文件没变化 = 没有新消息，不用扫
        //
        // 依据：目标应用 用 ObjectBox 存聊天数据（files/objectbox/*/data.mdb），
        // 收/发消息都会写这个文件，mtime 随之变化。
        // 实测一次完整扫描要 4 分钟，而大多数时候其实没有新消息。
        if (!forceScan && !com.love.soulmate.soul.DirtyCheck.hasNewData(ctx)) {
            val mt = com.love.soulmate.soul.DirtyCheck.currentMtime()
            val whenStr = if (mt > 0) {
                java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
                    .format(java.util.Date(mt))
            } else "?"
            log("u$user 数据无变化（上次写入 $whenStr），跳过扫描", "info")
            return 0
        }

        // 用分级处理确保在聊天列表（不再一遇空列表就重启 u2）
        var listNodes = SoulBot.ensureChatListNodes()
        // ★ 按「最后聊天时间」排序列表（2026-11-27）：
        // 最近活跃的会话聚到顶部 —— 谁刚说话一屏可见，openByName 也更快命中。
        // 失败静默放弃（回退默认顺序），不影响流程。
        SoulBot.sortChatListByLastChatTime()
        if (listNodes.isEmpty()) {
            // ★ 读不到列表时，用视觉看一眼到底卡在什么页面
            log("u$user 读不到列表，视觉检查页面状态...", "warn")
            val st = com.love.soulmate.core.StateReader.read(Ui.currentActivity())
            log("  页面状态：${com.love.soulmate.core.StateReader.label(st.state)}「${st.reason}」", "warn")

            if (st.canRecover && com.love.soulmate.core.StateReader.tryRecover(st.state)) {
                log("  已尝试恢复，重试读列表", "info")
                listNodes = SoulBot.ensureChatListNodes()
            }
            if (listNodes.isEmpty()) {
                log("u$user 仍读不到列表，放弃本轮", "error")
                com.love.soulmate.core.Pusher.alertTargetBroken(
                    ctx, "读不到聊天列表",
                    "已尝试恢复（关弹窗/重启目标应用）仍未读到会话列表。"
                )
                return 0
            }
        }

        // ===== 阶段 1：先查数据库拿候选名单，再对列表做定向验证 =====
        //
        // 用户规则（2026-11-23）：超过两天的对话不再聊。
        // 数据库里能直接读到「每个会话的匹配时间」，所以先按这个筛一遍：
        //   匹配时间在 2 天内 + 没隐藏 + 有昵称  → 候选
        // 然后只对候选走 UI 验证，不用盲扫 46 个。
        _state.value = _state.value.copy(phase = "scan")

        val dbSessions = try {
            com.love.soulmate.soul.DbReader.readSessions(maxAgeDays = 2)
        } catch (t: Throwable) {
            log("  读数据库失败（${t.javaClass.simpleName}），回退到全列表扫描", "warn")
            emptyList()
        }

        if (dbSessions.isNotEmpty()) {
            log(
                "u$user 数据库：${dbSessions.size} 个 2 天内的会话 → " +
                        dbSessions.take(8).joinToString(", ") { it.name },
                "info"
            )
        } else {
            log("  数据库没读到会话，回退到全列表扫描", "warn")
        }

        val allChats = SoulBot.collectAllChats()
        if (allChats.isEmpty()) {
            log("u$user 列表为空（可能确实没有会话）", "warn")
            return 0
        }
        // ★ 不再截断（2026-11-25 用户指出这是不合理限制）
        //
        // 原来的 `allChats.take(topN)` 只处理顶部 8 个，
        // 但实测列表有 66 个会话 —— 第 9 名之后**永远不会被处理**。
        // 那 45 个「昨天」的会话就是被这个截断漏掉的，
        // 表现就是用户反馈的「有些人回我话了但没被处理」。
        //
        // 现在全量处理。代价是慢（每个会话约 20-25 秒，
        // 66 个约 25 分钟），但有「停止」按钮随时可以中断，
        // 而且限流（每小时 25 条 / 每天 120 条）会自动兜住发送量。
        val chats = allChats
        log("u$user 共 ${allChats.size} 个会话，全部处理（不再只看顶部 8 个）")

        // ★ 清掉用不上的旧发送记录（2026-11-27：天数跟着「删除废弃会话」走）
        //
        // 「我发的那句话」的记录是按天数删会话的唯一依据，不能先被清掉：
        //   · 按天数删开着（N > 0）→ 记录保留 N+7 天，中间几天没跑也来得及触发
        //   · 关着（N = 0）        → 保持原来的 2 天
        val keepDays = if (features.deadChatDays > 0) features.deadChatDays + 7 else 2
        val purged = cleanupOldSent(keepDays)
        if (purged > 0) {
            log("  已清理 $purged 条超过 $keepDays 天的发送记录", "info")
        }

        // ── 不再做任何列表级预判（2026-11-26 用户要求彻底简化）──
        //
        // ── 用户反馈 ──
        // 「我感觉你判断是否需要回复这个一直改不好了，
        //   干脆就一条一条打开吧」
        //
        // ── 为什么去掉预判 ──
        // 之前尝试过很多种列表级判定：比对预览文字、比对我发过的话、
        // skips 记录、24 小时过期……每一种都有误判：
        //   · 我上次发的话和上上次一样 → 误判成「她没回」
        //   · 她说的正好和我发过的短句重合（如「嗨」）→ 误判成「我说的」
        //   · skips 里的「挺好」「[抠鼻]」是正常回应，却被永久挡掉
        // 结果就是用户反复反馈的「有些人回我话了但没被处理」。
        //
        // ── 现在的做法 ──
        // 列表不做任何判断，**全部会话都进 todo**。
        // 真正要不要回，只由一个事实决定：
        //   进对话页 → 看最后一条消息是谁发的
        //     · 是我发的   → 她没回，跳过（看下一条）
        //     · 是她发的   → 读历史 → 生成 → 发送
        //
        // 这个判断 100% 准确，因为它看的是气泡的左右位置，
        // 不是从预览文字猜。代价是每轮会多打开一些会话
        // （每个约 5-8 秒，因为她没回的会话进去就退），
        // 但换来「绝不漏人」。
        val sentMsgs = loadSentMsgs()
        val todo = ArrayList<ChatRow>()
        var newOnes = 0
        var heartHit = 0

        var previewSkipped = 0
        var openFailSkipped = 0
        var regionSkipped = 0
        for (c in chats) {
            if (blockedNames.any { c.name.contains(it) }) continue
            if (c.hearted) heartHit++

            val rec = sentMsgs[c.name]
            if (rec == null) newOnes++

            // ★ 严格版预判（2026-11-27，用户确认启用）
            //
            // 「一条一条打开」绝不漏人，但每个没回的会话也要进去看一眼：
            // 实测约 45 秒/个，一轮 39 个 ≈ 29 分钟，占整轮三分之二。
            //
            // 只跳一种情况（iSaidThisLast）：列表预览就是我最后发的那句
            // （完整相等、不少于 6 个字、行上没有未读角标）。
            // 她只要说了别的话，预览就变了 → 照常打开。
            //
            // 一个例外，预判命中也要打开：
            //   · 开了「删除废弃会话」且这个人已经命中删除条件（要进去看一眼才能删）
            if (features.previewSkip && iSaidThisLast(rec, c.preview, c.unread)) {
                val mustOpen = features.deleteDeadChats && shouldDeleteNow(c.name) != null
                if (!mustOpen) {
                    previewSkipped++
                    continue
                }
            }

            // ★ 属地不符且她没说新的 → 列表阶段直接跳过，连会话都不打开（2026-11-27）
            //
            // 跳过时存过「当时的预览 + 她的属地」。预览没变 = 她没说新话，
            // 属地也不合规 → 结论不会变，打开只是浪费时间
            //（实测：打开 + 读资料每人约 40-80 秒，一轮 6 个人 ≈ 5 分钟）。
            // 她一发新消息预览就变 → 照常打开重新判断；
            // 跳过记录超过 3 天也会重新读一次资料（防属地变更/读错）。
            if (skippedForRegionRecently(c.name, c.preview)) {
                regionSkipped++
                continue
            }
            // ★ 「打不开」的退避：只在她说没说新话时跳过（她回了话，再难开也要开）
            if (openFailBackoff(c.name) && iSaidThisLast(rec, c.preview, c.unread)) {
                openFailSkipped++
                continue
            }
            todo.add(c)
        }
        if (previewSkipped > 0) {
            log("  预判跳过 $previewSkipped 个（最后一条就是我发的那句，她没回）", "info")
        }
        if (openFailSkipped > 0) {
            log("  $openFailSkipped 个会话连续打不开，3 天后再试", "warn")
        }
        if (regionSkipped > 0) {
            log("  $regionSkipped 个上次已因属地跳过且无新消息，未打开", "info")
        }

        // ★ 用数据库名单做「排序参考」，而不是「硬过滤」
        //
        // ── 踩过的坑（2026-11-24）──
        // 一开始按 matchSuccessTimeStr（匹配时间）过滤 2 天内的，
        // 结果漏掉一堆会话：这个字段是「当初匹配成功的时间」，
        // **不是她最后说话的时间**。3 天前匹配的人昨晚才发消息，会被误过滤。
        //
        // ── 正确用法 ──
        // 数据库名单只用来「把最近的会话排到前面」，
        // 是否要回仍然由 needReply（比对预览）决定，绝不用时间卡死。
        if (dbSessions.isNotEmpty()) {
            val dbNames = dbSessions.map { it.name }.toSet()

            // 数据库里的会话优先排在前面（按匹配时间倒序）
            val ordered = ArrayList<ChatRow>()
            for (s in dbSessions) {
                todo.firstOrNull { it.name == s.name }?.let { ordered.add(it) }
            }
            // 其余保持在列表里的原顺序
            for (row in todo) {
                if (row.name !in dbNames) ordered.add(row)
            }
            todo.clear()
            todo.addAll(ordered)

            log(
                "  数据库 ${dbSessions.size} 个会话作为排序参考" +
                        "（匹配时间≠最后消息时间，不做硬过滤）",
                "info"
            )
        }

        // ★ 排序：她最后说话的人优先（2026-11-27）
        //
        // ── 用户反馈 ──
        // 「可以优先处理这种明显回话很积极的人」（截图里有未读红点的那位）
        //
        // ── 实测：未读角标读不到 ──
        // 目标应用的未读红点是**自绘 View**，不在 accessibility 节点树里。
        // 试过 unread_msg_number / red_text / mentioned，全部读不到 → unread 恒为 0。
        //
        // ── 改用数据库里的可靠信号 ──
        // 查本地 DB：某人最后一条消息是 "her" 发的 → 她在等我回 → 她最活跃。
        // 这是 100% 准确的（来自我自己存的聊天记录），不依赖界面。
        //
        // 排序：她最后说话的 → 前面（按她说话的时间倒序）；其余保持列表原顺序。
        val acc0 = accKey()
        val pendingReply = HashMap<String, Long>()
        for (c in todo) {
            val msgs = com.love.soulmate.core.Db.readMessages(acc0, c.name, limit = 1)
            val last = msgs.lastOrNull() ?: continue
            if (last.side == "her") pendingReply[c.name] = last.at
        }
        if (pendingReply.isNotEmpty()) {
            val hers = todo.filter { pendingReply.containsKey(it.name) }
                .sortedByDescending { pendingReply[it.name] ?: 0L }
            val rest = todo.filter { !pendingReply.containsKey(it.name) }
            todo.clear()
            todo.addAll(hers)
            todo.addAll(rest)
        }

        log(
            "u$user 最终需处理 ${todo.size} 个" +
                    "（${pendingReply.size} 个她最后说话，优先处理；" +
                    "${newOnes} 个没记录过，${heartHit} 个红心）",
            "info"
        )
        _state.value = _state.value.copy(pending = todo.size)

        if (todo.isEmpty()) {
            purgeStaleDbNow()
            return 0
        }

        // ===== 阶段 2：逐个处理 =====
        _state.value = _state.value.copy(phase = "reply")
        var sent = 0
        var sendFailCount = 0      // 发送失败次数（用于判断要不要告警）
        var openFailCount = 0      // 打不开次数
        var inviteCount = 0        // 检测到的邀约数量（高价值信号）
        var deletedCount = 0       // 回复时顺手删掉的废弃会话数
        var skippedSelfAccount = 0 // 因为「是我自己的另一个账号」而跳过的会话数
        var dupBlocked = 0         // 因为「和发过的话重复」而拦下的条数

        for (row in todo) {
            val nm = row.name

            // 用户点了停止就立刻退出（每处理一个人检查一次）
            checkStop()

            // ★★★ 不把自己的另一个账号当成对方（2026-11-28）★★★
            //
            // ── 审计证据 ──
            //   `账号B` 这个昵称同时是「我的一个账号」和「会话列表里的一个 peer」。
            //   同一段对话因此被两个账号各读一遍、各生成一次，
            //   20.9% 的重复就是这么来的（9 组重复的 peer 全是真实女生，
            //   但「账号B」自己也在 peer 列表里，说明扫到了自己）。
            //
            // ── 怎么判 ──
            //   拿 peer 昵称和我**所有历史账号昵称**比对（Account.knownList 是
            //   历史上识别到过的账号名，切换账号时由 setCurrent 写进去）。
            //   命中就整条跳过，连打开都不打开。
            if (isOwnAccountNick(nm)) {
                log("  $nm 是我自己的另一个账号昵称，不是对话对象，跳过", "warn")
                skippedSelfAccount++
                continue
            }

            // ★ 遇到奇遇铃：点进去搭话，聊完回到这里继续
            //
            // 用户要求（2026-11-24）：
            // 「如果遇到奇遇铃就点一下立即私聊，然后再回到还没完成的功能中」
            // 加上功能开关：没勾「奇遇铃」就直接关掉弹窗，不进去。
            if (features.miracleBell) {
                if (SoulBot.handleMiracleBell { bellName ->
                        handleBellGreeting(bellName, user) { sent++ }
                    }) {
                    log("  处理完奇遇铃，回到「$nm」", "info")
                    // handleMiracleBell 已经回到聊天列表，这里重新打开当前会话
                    if (!SoulBot.openByName(nm)) {
                        log("$nm 重新打开失败，下轮再试", "warn")
                        openFailCount++
                        continue
                    }
                }
            } else if (SoulBot.checkMiracleBell()) {
                log("  未勾选「奇遇铃」，直接关掉弹窗", "info")
            }

            if (!SoulBot.openByName(nm)) {
                log("$nm 打不开（连续第 ${recordOpenFail(nm)} 次）", "warn")
                openFailCount++
                continue
            }
            clearOpenFail(nm)

            // 打开会话后也可能弹（概率低但见过）—— 这种情况直接关掉，
            // 不要再点进去（已经进过对话了，再进去会乱）
            if (SoulBot.checkMiracleBell()) {
                log("  会话页又弹奇遇铃，关掉后重新打开会话", "info")
                if (!SoulBot.openByName(nm)) continue
            }

            // ★ 进对话页后先等页面稳住，再读消息 / 转写语音
            //
            // 用户反馈（2026-11-25）：
            // 「打开回复界面我觉得可以停2s再识别语音，因为这个页面还会弹出
            //   别的内容导致点击到空白处」
            //
            // 现象：刚进对话页的 1-2 秒里，目标应用 会依次做这些事：
            //   1. 顶部卡片（匹配度/引力签）淡入，布局高度在变
            //   2. 消息列表滚到底
            //   3. 可能弹「送花墙」「开通会员」这类浮层
            // 这期间 dump 出来的节点坐标是**动画中间态**，
            // 拿去 longPress 转写语音就会点到空白处 —— 转写失败，
            // 模型看不到她说的话，回复文不对题。
            //
            // 所以先静置 2 秒，再检查有没有浮层，然后才读。
            SoulBot.settleChatPage()

            val d = SoulBot.readChat(transcribe = true)
            if (d.messages.isEmpty()) {
                log("$nm 读不到消息，下轮重试", "warn")
                SoulBot.gotoMain(); SoulBot.tapChatTab(); Thread.sleep(1500)
                continue
            }
            // ★ 读对话页顶部卡片上的资料，作为生成回复的素材
            //   （匹配度 / 星球 / ISFP认证 / 引力签 / 共同点）
            val cardProf = SoulBot.readChatCard()
            // ★ 顺手记下她的 IP 属地（给「删除废弃会话」用）
            //   列表页看不到 IP，只能在这里读到时记下来
            if (cardProf.ip.isNotBlank()) {
                recordIp(nm, cardProf.ip)
            }
            if (cardProf.raw.isNotEmpty()) {
                log("  $nm 资料：${cardProf.raw.take(6).joinToString(" ")}" +
                        if (cardProf.match.isNotBlank()) " 匹配${cardProf.match}" else "")
            }

            // ★★★ 聊天记录入库 + 用库里的完整历史做上下文（2026-11-25）★★★
            //
            // 用户要求：
            // 「每次回复或者发起灵魂匹配聊天的时候就记录一份。然后回复的时候
            //   就不会需要再去读一份聊天记录，而是通过自己的聊天记录和最新的消息
            //   回复了(避免记忆缺失或者回复不完整)」
            //
            // ── 原来的硬伤 ──
            // readChat() 只能读到**屏幕当前可见的几条**消息。
            // 长对话早滚出屏幕的内容全丢了 → 模型缺上下文 →
            // 回复重复、跑题、接不上上面说过的话。
            //
            // ── 现在的做法 ──
            //   ① readChat 读当前屏
            //   ② loadHistory 向上翻页读更早的（见下面的新代码）
            //   ③ 全部 upsert 进库（去重）
            //   ④ 从库里取完整历史给模型
            //
            // ★ 2026-11-25：旧的「只存 d.messages」代码已删除，
            //   统一由下面的 loadHistory + saveMessages 处理。

            // ★★★ 向上翻页读完整历史（2026-11-25 用户要求）★★★
            //
            // 「AI 能更智能点吗，就是可以再读完历史会话之后再回话」
            //
            // 现在流程：
            //   ① readChat 读当前屏（一般 8-15 条）
            //   ② loadHistory 向上翻页，把更早的也读进来
            //   ③ 入库
            //   ④ 从库里取完整历史给模型（库比屏幕更全）
            //
            // 只有一种情况才翻页：**她最后一句是新的**（需要我回）。
            // 如果最后一条是我说的（她没回），翻了也白翻，直接跳过。
            val needReply = d.lastSide == "her"
            val fullMsgs: List<com.love.soulmate.platform.Msg> = if (needReply) {
                try {
                    val h = SoulBot.loadHistory(d.messages, maxPages = 6, keep = 60)
                    if (h.size > d.messages.size) {
                        log(
                            "  $nm 翻页读到 ${h.size} 条历史" +
                                    "（当前屏只有 ${d.messages.size} 条）",
                            "info"
                        )
                    }
                    h
                } catch (t: Throwable) {
                    log("  $nm 翻页失败（用当前屏）：${t.message}", "warn")
                    d.messages
                }
            } else {
                d.messages
            }

            val acc = accKey()
            val added = com.love.soulmate.core.Db.saveMessages(
                acc, nm,
                fullMsgs.map { com.love.soulmate.core.Db.Msg(nm, it.side, it.text, 0) }
            )
            if (added > 0) {
                log("  $nm 新增 $added 条聊天记录入库", "info")
            }

            // 人物档案也入库（IP/签名/匹配度等，下次不用重读）
            //
            // ★ 2026-11-28 修：`signature` 原来恒传空串，导致 `person` 表
            //   87 行里签名 **0 行非空**（审计 §1.1 实测）。对方简介是提示词里
            //   最有价值的资料之一（她的自我描述、她的边界），这条线断着，
            //   模型只能靠引力签猜。
            //
            //   现在的规则：**读到就写，读不到就保留上一次读到的**。
            //   绝不把已有的非空值覆盖成空 —— 界面偶尔读不全（卡片折叠、
            //   页面还在淡入）很常见，用空值覆盖等于把好数据洗掉。
            val prevPerson = try {
                com.love.soulmate.core.Db.getPerson(acc, nm)
            } catch (_: Throwable) {
                null
            }
            val signature = cardProf.signature.ifBlank { prevPerson?.signature ?: "" }
            com.love.soulmate.core.Db.savePerson(
                acc,
                com.love.soulmate.core.Db.Person(
                    name = nm,
                    ip = cardProf.ip.ifBlank { prevPerson?.ip ?: "" },
                    signature = signature,
                    planet = cardProf.raw.firstOrNull { it.startsWith("星球:") }
                        ?.removePrefix("星球:") ?: prevPerson?.planet ?: "",
                    matchRate = cardProf.match.ifBlank { prevPerson?.matchRate ?: "" },
                    days = prevPerson?.days ?: "",
                )
            )
            if (signature.isNotBlank()) {
                log("  $nm 简介：${signature.take(24)}", "info")
            }

            // 用库里的完整历史（如果没有就用刚才翻页读到的）
            //
            // ★ 2026-11-28：库里的 `created_at` 一起带上去（`Msg.ts`），
            //   提示词里才有「她（昨天）：…」这种时间标记。
            //   屏幕读到的消息没有可靠时间（界面只显示时间分隔行，
            //   且不一定在可视范围内），ts 留 0 —— 提示词里就不出现时间，不猜。
            val histFromDb = com.love.soulmate.core.Db.readMessages(acc, nm, limit = 60)
            val historyMsgs = if (histFromDb.size > fullMsgs.size) {
                log(
                    "  $nm 用库里的 ${histFromDb.size} 条历史" +
                            "（翻页读到 ${fullMsgs.size} 条）",
                    "info"
                )
                histFromDb.map {
                    com.love.soulmate.platform.Msg(it.side, it.text, 0, it.at)
                }
            } else {
                fullMsgs
            }

            // ★★★ 「最后一条是对方发的」按**气泡左右侧**判断（2026-11-28）★★★
            //
            // ── 为什么不能只按顺序 ──
            //   `d.messages` 的顺序是「读到的先后 + y 排序 + 语音合并」拼出来的。
            //   翻页（loadHistory 把早期消息插到前面）、时间分隔行被过滤、
            //   连续语音被合并 —— 任何一步出错都会让顺序和真实时间线错位。
            //   而气泡的左右侧（`Msg.side`，由 `Screen.sideOf(x1)` 判定）
            //   是**每条消息自带**的属性，不受顺序影响：
            //   屏幕上最靠下的那条气泡，就是真的最后一条。
            //
            // ── 判据 ──
            //   `lastSideByBubble` = 「有屏幕坐标的消息里，y 最大的那条的 side」。
            //   读不到坐标（y=0）时才退回顺序判断（`lastSide`），
            //   日志里会把这种情况标出来，方便排查。
            val lastSide = if (d.messages.any { it.y > 0 }) d.lastSideByBubble else d.lastSide
            if (d.messages.any { it.y > 0 } && lastSide != d.lastSide) {
                log(
                    "  $nm 气泡侧判定和顺序不一致（气泡=$lastSide 顺序=${d.lastSide}），" +
                            "以气泡为准",
                    "warn"
                )
            }

            if (lastSide != "her") {
                // ── 我最后说的 → 她没回 ──
                //
                // ★ 用户要求（2026-11-27）：
                // 「每次在回复的时候打开发现最后一条是我回的时候，
                //   就可以判断是否要删除这个聊天会话了」
                //
                // ── 为什么合并到这里 ──
                // 原来删除是单独扫一遍聊天列表（collectAllChats），
                // 扫完再一个个 deleteChat，等于把列表走了两遍。
                //
                // 而现在回复流程本来就会**逐个打开每个会话**，
                // 打开后已经能看到「最后一条是谁发的」——
                // 这正是判断要不要删的时机，不用再单独扫一遍。
                //
                // ── 删除规则不变（两个条件是 OR）──
                //   ① 超过 deadChatDays 天没新消息
                //   ② IP 已知且不在 regions 里
                // 命中任一 → 删。
                // freshTime=false：这是「打开时看到的」，不是刚发的，不续期。
                // 否则「超过 N 天没回」永远算不出来（见 recordSentMsg 的说明）。
                if (d.lastText.isNotBlank()) recordSentMsg(nm, d.lastText, freshTime = false)

                // 受「删除废弃会话」开关控制（用户要求：每个功能独立开关，没勾就不跑）
                val cachedReason = if (features.deleteDeadChats) shouldDeleteNow(nm) else null

                // ★ 只因为 IP 要删的，删之前现场核对一次（2026-11-27 加）
                //
                // ip_records 是平时读资料时顺手记的缓存，可能过期，也可能读错。
                // 当天就出过事：一条写错的缓存把一个正常会话删掉了。
                // 删除不可逆 → 去她资料页当场读一次，只信当场读到的。
                // 读不到（资料页打不开 / 没显示属地）→ 不按 IP 删。宁可留着，不误删。
                val shouldDelete: String? =
                    if (cachedReason != null && cachedReason.startsWith("IP ")) {
                        val liveIp = try {
                            SoulBot.readProfile().ip
                        } catch (_: Throwable) {
                            ""
                        }
                        SoulBot.gotoMain(); SoulBot.tapChatTab(); Thread.sleep(1500)
                        val live = liveIp.trim()
                        if (live.isNotBlank()) recordIp(nm, live)
                        if (ipOutOfRegions(live)) {
                            "IP $live 不在 ${features.regions.joinToString("/")}（现场核实）"
                        } else {
                            null
                        }
                    } else {
                        cachedReason
                    }

                if (shouldDelete != null) {
                    log("  $nm 删除（$shouldDelete）", "sent")
                    try {
                        if (SoulBot.deleteChat(nm)) {
                            deletedCount++
                        } else {
                            log("  $nm 没删成（列表里没找到 / 长按菜单没出来）", "warn")
                        }
                    } catch (t: Throwable) {
                        log("  $nm 删除失败：${t.message}", "warn")
                    }
                }

                // 没删成 = 她没回且不满足删除条件。原来这里完全静默，
                // 「明明没回为什么说处理过了」就是这类看不见的跳过造成的，补一行日志。
                if (shouldDelete == null) {
                    log("  $nm 最后一条是我发的，她没回，跳过", "info")
                }

                SoulBot.gotoMain(); SoulBot.tapChatTab(); Thread.sleep(1500)
                continue
            }

            val last = d.lastText.trim()

            // ★★★ 最高价值检查：她有没有约见面 / 要联系方式 ★★★
            //
            // 用户要求（2026-11-24）：
            // 「对方约你吃饭、见面或者要加微信的时候，要发个消息通知下」
            //
            // 这是整个流程唯一的「转化信号」，命中就：
            //   1. 立刻推微信（force=true 绕过节流）
            //   2. **不自动回复**，交给用户决定
            //   3. 在日志里高亮
            //
            // 为什么不能自动回：她提见面是在等你的态度，
            // 机器人回「好呀」会显得敷衍，而且后面要不要见面得你本人定。
            // 用标志位代替 continue（run{} 里不能直接 continue）
            var handledAsInvite = false
            run {
                val msgs = historyMsgs.map { it.side to it.text }
                var signal = com.love.soulmate.llm.InviteDetector.scanHerMessages(msgs)

                // 关键词没命中，但这句话稍长 → 让模型二次判断
                // （覆盖「你说得我都想试试了」这种暗示型）
                if (signal.kind == com.love.soulmate.llm.InviteDetector.Kind.NONE &&
                    last.length >= 8
                ) {
                    try {
                        com.love.soulmate.llm.InviteDetector.askLlm(last)?.let {
                            signal = it
                        }
                    } catch (_: Throwable) {
                    }
                }

                if (signal.kind != com.love.soulmate.llm.InviteDetector.Kind.NONE) {
                    val kindStr = signal.kind.name
                    val label = when (signal.kind) {
                        com.love.soulmate.llm.InviteDetector.Kind.MEET -> "想约见面"
                        com.love.soulmate.llm.InviteDetector.Kind.CONTACT -> "想要联系方式"
                        com.love.soulmate.llm.InviteDetector.Kind.HINT -> "在探你时间/位置"
                        else -> ""
                    }

                    // 高价值（约会/联系方式）→ 高亮日志 + 推送 + 不自动回
                    if (signal.isHighValue) {
                        log("🔥🔥 $nm $label：「${signal.trigger}」", "sent")
                        log("    已推送通知，这条不自动回复，等你决定", "info")

                        val recent = d.messages.takeLast(6)
                            .joinToString("\n") {
                                "${if (it.side == "me") "我" else "她"}：${it.text}"
                            }

                        com.love.soulmate.core.Pusher.alertInvite(
                            ctx = ctx,
                            who = nm,
                            kind = kindStr,
                            trigger = signal.trigger,
                            note = signal.note,
                            recentChat = recent,
                        )

                        // 记录成「已处理」，避免下轮又推一遍
                        recordSentMsg(nm, last)
                        inviteCount++
                        handledAsInvite = true
                    } else {
                        // HINT 级别：只记录，仍自动回复（因为还没明说）
                        log("  $nm $label：「${signal.trigger}」（继续自动回）", "info")
                    }
                }
            }

            if (handledAsInvite) {
                SoulBot.gotoMain(); SoulBot.tapChatTab(); Thread.sleep(1500)
                continue
            }

            // ★ 冷淡词 / 软收尾：不再直接跳过（2026-11-26 用户要求简化）
            //
            // ── 用户反馈 ──
            // 「我感觉你判断是否需要回复这个一直改不好了，
            //   干脆就一条一条打开吧……如果是回话的话，
            //   先看下最后一条发送是否是自己，如果不是就读取历史会话，
            //   生成回话发送」
            //
            // ── 为什么去掉 ──
            // 冷淡词表（哦/嗯/哈哈/没有/不知道）和软收尾表（慢慢来/随缘/改天聊）
            // 都是**猜她的态度**，而且经常猜错：
            //   「嗯」可能是在等你继续说，也可能是不想聊
            //   「挺好」被归进冷淡词后，一条正常对话就死了
            //
            // 现在交给模型判断：把完整历史丢给它，
            // 它比一张固定词表更懂「这时候该不该接」。
            // 如果她真的不想聊，生成的回复也不会让它更糟。
            //
            // 唯一保留的硬规则：她只回 1-2 个字且是纯语气词时，
            // 生成阶段会要求模型给出有信息量的内容（见 Replier 的规则）。

            // 属地校验：优先用卡片上的「共同点」（如「你们的共同点：上海」），
            // 没有才去资料页读 IP（那次跳转很慢，能省则省）
            var prof = cardProf
            if (prof.ip.isBlank()) {
                val p2 = SoulBot.readProfile()
                if (p2.ip.isNotBlank()) {
                    prof = prof.copy(
                        ip = p2.ip,
                        raw = (prof.raw + p2.raw).distinct(),
                        match = prof.match.ifBlank { p2.match }
                    )
                }
                if (!SoulBot.openByName(nm)) {
                    log("$nm 重开失败", "warn")
                    continue
                }
            }

            if (prof.ip.isNotBlank() && !Replier.ipAllowed(prof.ip)) {
                log("$nm IP ${prof.ip} 不在 ${features.regions.joinToString("/")}，跳过", "info")
                // 记下属地 + 记下「这句已因属地跳过」（2026-11-27 补）
                //   原来只写了跳过、没存属地 → 下一轮又得去资料页重读一遍
                if (Replier.looksLikeCity(prof.ip)) recordIp(nm, prof.ip)
                markSkipped(nm, row.preview)
                SoulBot.gotoMain(); SoulBot.tapChatTab(); Thread.sleep(1500)
                continue
            }

            // 夜间不发（2026-11-27）：邀约检测、属地判断照常做，只是不生成不发送。
            // 她的话还在那儿，白天下一轮会重新生成回复。
            if (!canSendNow()) {
                log("  $nm 夜间不发，留到白天回", "info")
                SoulBot.gotoMain(); SoulBot.tapChatTab(); Thread.sleep(1500)
                continue
            }
            // ── 生成（2026-11-28 改造）──
            //
            // ① 上下文：把对方的简介/年龄/起因，以及**最近 7 天我发过的全部文本**
            //    （跨账号）一起传进去。原来只给 msgs + prof + name，
            //    模型不知道自己说过什么，也不知道「这句之前发过」。
            // ② 生成内部：3 次带原因重试 + VoiceLint 20 条判定（分硬性/软性两档）
            //    +「硬性最少 → 软性最少」择优，见 Replier.generate 的注释。
            //    ★ 2026-11-28 第二轮：**没有降级词库了**。最佳候选仍有硬性违规时就返回 null，
            //      宁可这一条不回，也不发一句和语境无关的固定短句。
            val recentSent = recentSentForLint()
            // 起因：会话列表行上的 tag（「奇遇铃」/「匹配」/「新注册」）。
            // 没有 tag 就是空串，提示词里那一行不出现 —— 不编。
            val origin = when {
                row.tag.isNotBlank() -> "从「${row.tag}」来的会话"
                row.hearted -> "她在聊天列表里被你标了红心"
                else -> ""
            }
            val extras = buildExtras(nm, prof, origin)

            var text = Replier.generate(
                msgs = historyMsgs,
                profile = prof,
                name = nm,
                extras = extras,
                peerKey = nm,
            )
            if (text == null) {
                log("$nm 生成失败", "warn")
                SoulBot.gotoMain(); SoulBot.tapChatTab(); Thread.sleep(1500)
                continue
            }

            // 她说很短时不许纯提问
            //
            // ★ 2026-11-28：重生成时把已生成的那一句一起带上，
            //   否则第二次可能又给出一模一样的纯提问（重试不带上下文 = 白重试）。
            if (last.length <= 3 && Replier.isPureQuestion(text)) {
                val t2 = Replier.generate(
                    msgs = historyMsgs,
                    profile = prof,
                    name = nm,
                    extras = extras.copy(
                        // 把已经被否掉的那句当成「我说过的」传给 lint，
                        // 让新的候选不能和它相同/高度相似
                        recentSent = extras.recentSent + com.love.soulmate.llm.VoiceLint.SentRecord(
                            peer = nm, text = text, at = System.currentTimeMillis(),
                        ),
                    ),
                    peerKey = nm,
                )
                if (t2 != null && !Replier.isPureQuestion(t2)) {
                    text = t2
                } else {
                    log("$nm 她只说${last.length}字，我的回复是纯提问，放弃", "warn")
                    SoulBot.gotoMain(); SoulBot.tapChatTab(); Thread.sleep(1500)
                    continue
                }
            }

            // ★ 发送前最后一道查重（R16 / duplicateReason，跨账号、跨 peer）
            //   生成阶段已经判过一次，这里再判一次是因为「生成 → 发送」之间
            //   隔着限流检查和界面操作，而同一轮里两个会话先后生成同一句很常见。
            val dupReason = dupReasonOrNull(nm, text, recentSent)
            if (dupReason != null) {
                dupBlocked++
                log("$nm 拦下重复回复「${text.take(16)}」：$dupReason", "warn")
                // 带着原因重新生成一次；再撞就不发（宁可这条不回，也不发重复的）
                val retryText = try {
                    Replier.generate(
                        msgs = historyMsgs,
                        profile = prof,
                        name = nm,
                        extras = extras.copy(
                            recentSent = recentSent + com.love.soulmate.llm.VoiceLint.SentRecord(
                                peer = nm, text = text, at = System.currentTimeMillis(),
                            ),
                        ),
                        peerKey = nm,
                    )
                } catch (_: Throwable) {
                    null
                }
                val stillDup = retryText == null ||
                    dupReasonOrNull(nm, retryText, recentSent) != null
                if (stillDup) {
                    log("$nm 重生成后仍然重复，这条不发", "warn")
                    SoulBot.gotoMain(); SoulBot.tapChatTab(); Thread.sleep(1500)
                    continue
                }
                text = retryText!!
                log("$nm 重生成后改为「${text.take(16)}」", "info")
            }

            val rate = checkRate(user, nm)
            if (rate != null) {
                log("$nm 限流跳过（$rate）", "warn")
                SoulBot.gotoMain(); SoulBot.tapChatTab(); Thread.sleep(1500)
                continue
            }

            val sr = SoulBot.send(text)
            if (sr.ok) {
                recordSentMsg(nm, text)
                // ★ 记进全局已发文本表（跨账号查重的依据，2026-11-28）
                recordSentText(nm, text)
                recordSend(user, nm)
                sent++
                log("u$user $nm 说「${last.take(18)}」→ 回「$text」", "sent")

                // ★ 同一会话连续回复多条（2026-11-26 用户要求）
                //
                // 「同一个会话可以连续回复多条」
                //
                // ── 什么时候追加 ──
                // 不是每次都追加（会像刷屏）。只在「第一句偏短」时追加一句，
                // 让整段话更完整。判断条件：
                //   · 第一句 < 12 字（还有点没说透）
                //   · 本次会话随机 50% 概率（避免每轮都连发，显得机械）
                //
                // ── 追加的限制 ──
                //   · 只追加 1 条（不无限连发）
                //   · 追加句绝对不能是问句（上面问过了，再问就是连环追问）
                //   · 间隔 1.5-3 秒，像真人在打字
                //   · 追加句也要过限流检查
                // ★ 2026-11-26 第二轮调整：阈值从 8 放宽到 12
                //
                // 实测：本轮 4 条回复都 11-16 字，一次都没触发追加。
                // 用户确认「可以」放宽，所以改成 12 字。
                // 这样大多数回复都会追加一句，能实际用上这个功能。
                if (features.multiReply && text.length < 12) {
                    val followUp = try {
                        Replier.generateFollowUp(
                            msgs = historyMsgs + com.love.soulmate.platform.Msg("me", text, 0),
                            previous = text,
                            profile = prof,
                            // ★ 2026-11-28：追加句同样要过跨账号查重，
                            //   所以把「已有的 + 刚发的第一句」一起传进去
                            extras = extras.copy(
                                recentSent = extras.recentSent + com.love.soulmate.llm.VoiceLint.SentRecord(
                                    peer = nm, text = text, at = System.currentTimeMillis(),
                                ),
                            ),
                            peerKey = nm,
                        )
                    } catch (_: Throwable) {
                        null
                    }

                    // 追加句也要查重（和上面第一句同一套判据）
                    val followUpDup = if (followUp == null) null
                    else dupReasonOrNull(nm, followUp, recentSentForLint())

                    if (followUp != null && followUpDup == null && checkRate(user, nm) == null) {
                        // 随机 1.5-3 秒的「打字」停顿
                        Thread.sleep(1500 + (Math.random() * 1500).toLong())
                        val sr2 = SoulBot.send(followUp)
                        if (sr2.ok) {
                            recordSentMsg(nm, followUp)
                            recordSentText(nm, followUp)
                            recordSend(user, nm)
                            sent++
                            log("u$user $nm 追加一条：「$followUp」", "sent")
                        } else {
                            log("$nm 追加消息失败（${sr2.error}）", "warn")
                        }
                    } else if (followUpDup != null) {
                        log("$nm 追加句重复，不发：$followUpDup", "info")
                    }
                }
            } else {
                log("$nm 发送失败（${sr.error}）", "error")
                // ★ 发送失败是必须人介入的（可能卡输入法/界面变了/被风控）
                com.love.soulmate.core.Pusher.alertSendFailed(ctx, nm, sr.error, text)
                sendFailCount++
            }

            Thread.sleep(2500)
            SoulBot.gotoMain(); SoulBot.tapChatTab(); Thread.sleep(1500)
        }

        // 回复时顺手删掉的废弃会话：有才报（和发送数放在一起看）
        lastDeletedCount = deletedCount
        if (deletedCount > 0) {
            log("本轮顺手删除 $deletedCount 个废弃会话", "info")
        }
        if (skippedSelfAccount > 0) {
            log("本轮跳过 $skippedSelfAccount 个「我自己的账号」会话（不是对话对象）", "info")
        }
        if (dupBlocked > 0) {
            log("本轮拦下 $dupBlocked 条重复回复", "info")
        }
        // 数据库清理（超过 N 天没聊的人）—— 放在回复之后，见 purgeStaleDbNow 的说明
        purgeStaleDbNow()

        // 记下当前数据文件的 mtime，下次检查时用它判断「有没有新消息」
        com.love.soulmate.soul.DirtyCheck.markChecked(ctx)

        // ★ 本轮结果汇总告警
        //
        // 只在「明显不对」时推，避免刷屏：
        //   · 有会话要处理，但一个都没成功（全打不开 / 全发送失败）
        //   · 连续大量打不开（目标应用界面结构可能变了）
        when {
            todo.isNotEmpty() && sent == 0 && sendFailCount == 0 && openFailCount == todo.size -> {
                log("本轮 ${todo.size} 个会话全部打不开，推送告警", "warn")
                com.love.soulmate.core.Pusher.alert(
                    ctx,
                    "所有会话都打不开",
                    """
                    |本轮要处理 ${todo.size} 个会话，但一个都打不开。
                    |
                    |可能情况：
                    |· 目标应用界面结构变了（按钮/列表 ID 改了）
                    |· Soul 卡在某个弹窗里
                    |· 登录态失效
                    |
                    |建议：打开 Soul 看一眼日志定位卡在哪一步
                    """.trimMargin()
                )
            }

            sent == 0 && sendFailCount > 0 -> {
                log("本轮 ${sendFailCount} 次发送全失败，已告警", "warn")
                com.love.soulmate.core.Pusher.alertAllFailed(
                    ctx, 1, "$sendFailCount 次发送失败"
                )
            }
        }

        _state.value = _state.value.copy(
            sentThisHour = loadSendLog().count {
                System.currentTimeMillis() - it.at < 3600_000
            }
        )
        return sent
    }

    /** 由 UI 层注入：把 App 压到后台 / 拉回前台 */
    var moveToBack: (() -> Unit)? = null
    var bringToFront: (() -> Unit)? = null

    /** 当前勾选的平台。默认只有 目标应用 */
    private var enabledPlatforms: Set<String> = setOf("soul")

    /**
     * 青藤平台有没有被勾选（2026-11-29 · 卡片放行后的闸门）。
     *
     * ── 为什么需要它 ──
     *   青藤那张卡原来 `implemented=false`，`sanitize()` 会把它从 enabledPlatforms
     *   里剔掉，所以三个青藤阶段只看 `features.ivyX` 就够了 —— 平台层面永远进不来。
     *   现在卡片放行了，用户可以在平台上**不勾青藤**但把 ivyX 开着
     *   （老版本配置迁移、或手动关掉平台）。那种情况下如果还只看 features.ivyX，
     *   就会出现「平台没勾，青藤照样被拉起来跑」—— 平台勾选框形同虚设。
     *
     * 所以：`ivyX` 管「这个阶段想不想跑」，这个函数管「青藤这个平台准不准跑」，
     * 两个都为真才真的跑。
     */
    private fun ivyPlatformEnabled(): Boolean =
        com.love.soulmate.platform.Platform.QINGTENG.id in enabledPlatforms

    /**
     * 功能开关（用户要求 2026-11-24：每个功能独立勾选，没勾就不跑）。
     */
    @Volatile
    var features: Features = Features()
        set(value) {
            field = value
            // 属地白名单只有一份：界面上选的地区（2026-11-27 修）。
            // 原来 Replier 里另有一张写死的表，界面改了这里不跟着变。
            Replier.regions = value.regions
        }

    /**
     * 只看列表顶部的 N 个会话。
     *
     * 依据：聊天列表按时间倒序，顶部是最近活跃的，后面基本断联。
     * 实测扫全部 49 个约 25 分钟，只看顶部 8 个约 4 分钟。
     */
    @Volatile
    var topN: Int = 8

    /**
     * 强制扫描，忽略「数据没变化就跳过」的优化。
     * 用户手动点「立即检查」时应该置 true（他点了就是想跑）。
     */
    @Volatile
    var forceScan: Boolean = false

    // ---------- 同城主动私聊 ----------

    /**
     * 同城私聊目标人数 —— 快捷读写 [features] 里的字段。
     *
     * 保留这个属性是为了兼容旧调用点；新代码请直接用 features.squareProactive。
     */
    var proactiveCount: Int
        get() = features.proactiveCount
        set(v) {
            features = features.copy(proactiveCount = v, squareProactive = v > 0)
        }

    /** 运行时把配置「锁住」——开始跑之后 UI 不再允许改 */
    @Volatile
    private var configLocked: Boolean = false

    fun isConfigLocked(): Boolean = configLocked

    // ---------- 停止机制 ----------

    /**
     * 停止标志。用户点「停止」时置 true，各步骤会检查它并尽快退出。
     *
     * 为什么用 @Volatile 而不是 cancel coroutine：
     *   流程里大量 Thread.sleep 和 Shell 调用，协程取消不穿透这些阻塞点，
     *   实测点了停止后还要等好几分钟。用标志位在每个关键节点主动检查更可靠。
     */
    @Volatile
    private var stopRequested: Boolean = false

    fun isStopRequested(): Boolean = stopRequested

    /** 用户点「停止」 */
    fun requestStop() {
        stopRequested = true
        log("收到停止请求，正在收尾…", "warn")
    }

    /**
     * 在流程各节点调用：如果用户要停，就在这里抛出去。
     * 用异常而不是 return，能一次跳出多层嵌套。
     */
    private fun checkStop() {
        if (stopRequested) throw StopSignal()
    }

    /**
     * 找出「废弃会话」。
     *
     * ── 用户规则（2026-11-25）──
     * 「删除的规则是超过3天没有新的聊天，然后不在我选择的地区」
     *
     * **两个条件必须同时满足**才删：
     *   ① 超过 2 天没有新聊天
     *   ② IP 属地不在用户选的地区里
     *
     * ── ① 「超过3天」怎么判断 ──
     * 聊天列表的 time 只有「09:38」和「昨天」两种，看不出 3 天。
     * 所以用**自己的发送时间戳**（SentMsg.at）：我最后一次发消息超过 3 天
     * → 说明这段对话已经冷了。
     *
     * 但「我发过消息」不等于「她后来没回」。所以还要确认
     * 列表预览还是我那句（她没回）—— 两个都满足才算冷掉。
     *
     * ── ② 「不在选定地区」怎么判断 ──
     * 列表页没有 IP。用**之前筛人时记录下的 IP**（ipRecords）。
     * 没记录过的（比如很早就聊过、在我加这个功能之前）一律**不删** ——
     * 宁可留着，不要误删。
     *
     * @return 可以删除的会话名列表
     */
    /**
     * 判断某个会话现在该不该删（用于「回复时顺手删」）。
     *
     * ── 用户要求（2026-11-27）──
     * 「每次在回复的时候打开发现最后一条是我回的时候，
     *   就可以判断是否要删除这个聊天会话了」
     *
     * ── 删除规则（两个条件是 OR，命中任一即删）──
     *   ① 超过 [Features.deadChatDays] 天没新消息
     *   ② IP 属地已知，且不在 [Features.regions] 里
     *
     * ── 为什么返回 String? 而不是 Boolean ──
     * 方便打日志的时候直接说明「因为什么删的」，
     * 排查问题时一眼看出命中的是哪条规则。
     *
     * @return null = 不该删；非 null = 要删，字符串是原因
     */
    private fun shouldDeleteNow(name: String): String? {
        val now = System.currentTimeMillis()

        // ── 条件 ①：超过 N 天没新消息 ──
        val days = features.deadChatDays
        if (days > 0) {
            val rec = loadSentMsgs()[name]
            if (rec != null) {
                val idleDays = (now - rec.at) / 86400_000L
                if (now - rec.at > days.toLong() * 86400_000L) {
                    return "$idleDays 天没回（阈值 $days 天）"
                }
            }
        }

        // ── 条件 ②：IP 已知且不在允许地域 ──
        // 注意：真正删之前还会去资料页现场核实一次（见 processSpace 里的删除块）
        val ip = loadIpRecords()[name]
        if (ip != null && ipOutOfRegions(ip)) {
            return "IP $ip 不在 ${features.regions.joinToString("/")}"
        }

        return null
    }

    /**
     * 这个 IP 属地算不算「不在选中地域」。
     *
     * 判断统一走 Replier.ipAllowed()（2026-11-27 改）：和「回复 / 同城私聊 /
     * 同城评论」用的是同一把尺子，都跟着界面上选的地区走。
     * 里面自带保护：空的、不像地名的（「水象星座」这种读错的字段）都不算不符。
     */
    private fun ipOutOfRegions(ip: String): Boolean = !Replier.ipAllowed(ip.trim())

    /**
     * 清掉「超过 N 天没聊」的人的本地记录（聊天记录 + 人物档案）。
     *
     * ── 为什么放在回复之后（2026-11-27 挪过来的）──
     * 原来放在回复之前。问题是：她刚回了一句、而这轮才第一次被读到时，
     * 按旧记录她还算「N 天没聊」→ 先被清掉 → 紧接着生成回复时一句历史都没有。
     * 放到回复之后：她的新消息已经入库，最后活跃时间就是现在，不会被误清。
     */
    private fun purgeStaleDbNow() {
        val days = features.deadChatDays
        if (!features.deleteDeadChats || days <= 0) return
        try {
            val purged = com.love.soulmate.core.Db.purgeStalePeople(accKey(), days)
            if (purged > 0) {
                log("数据库清理：${purged} 个超过 $days 天没聊的人已删除", "info")
            }
        } catch (t: Throwable) {
            log("数据库清理出错：${t.message}", "warn")
        }
    }

    /**
     * 「她最后这句话，是不是不久前已经因为属地跳过过」。
     *
     * 三个条件同时成立才算（任一不成立 → 走完整判断）：
     *   ① 跳过记录里记的就是这句话（她没说新的）
     *   ② 记录在 SKIP_RECHECK_MS 之内（过期会重新读一次资料，
     *      防止她换了属地，或上次读错）
     *   ③ 记下来的属地确实不在选中地域
     */
    private fun skippedForRegionRecently(name: String, preview: String): Boolean {
        val pv = preview.trim()
        if (name.isBlank() || pv.isBlank()) return false
        val skippedPreview = try {
            com.love.soulmate.core.Db.getActiveSkipped(accKey(), SKIP_RECHECK_MS)[name]
        } catch (_: Throwable) {
            null
        }
        if (skippedPreview.isNullOrBlank()) return false
        if (!sameHeadline(skippedPreview, pv)) return false
        val ip = loadIpRecords()[name] ?: return false
        return ipOutOfRegions(ip)
    }

    /**
     * 两段「跳过记录」算不算同一句话（判断她有没有说新的）。
     *
     * ★ 2026-11-27 晚改：完全相等也算。
     * 原来「不足 4 字不比」是为跨来源比对设的（我发的话 vs 列表预览，短句会撞）。
     * 但这里比的是**同一个字段**的前后两次读数——存的时候的列表预览 vs 现在的列表预览，
     * 完全相等就说明列表没变，跟长短无关。
     * 实测：6 个属地不符的人里 4 个因为最后一句话只有 1-2 字（「哦」「挺好」「是的」「九江」）
     * 每轮都被完整重读一遍（每人多花约 40 秒）。
     *
     * 长消息仍保留前缀兜底：列表可能截断显示，前后截断长度不一致时比开头一段。
     */
    private fun sameHeadline(a: String, b: String): Boolean {
        val na = squash(a).trimEnd('.', '…', '。')
        val nb = squash(b).trimEnd('.', '…', '。')
        if (na.isBlank() || nb.isBlank()) return false
        if (na == nb) return true
        val k = minOf(12, minOf(na.length, nb.length))
        return k >= 4 && na.take(k) == nb.take(k)
    }
    // ---------- 夜间免打扰 ----------

    // ---------- 电量守护（2026-11-28）----------

    /** 「电量读不到」一轮只提示一次，免得每个阶段都刷一行 */
    @Volatile
    private var batteryUnreadableLogged = false

    /**
     * 电量闸门：现在能不能**开始**一件新事（新的一轮 / 新的阶段）。
     *
     * ── 用户需求（2026-11-28）──
     * 「手机电量低于 20 后就停止 soulmate，等手机电量到了 80 之后继续」
     *
     * ── 这个函数只回答「要不要开始」，不打断已经在做的事 ──
     * 调用点都在「阶段即将开始」的位置。已经进去的阶段（打字、长按、发送）
     * **不能**从中途掐断：半截动作会把界面留在异常页，反而要人工救；
     * 每个阶段自己结束时会退回主页，所以只要不开始下一段就安全。
     *
     * ── 状态写回 ──
     * 暂停状态由 [BatteryGuard.savePaused] 持久化：
     * 进程被杀后重启时，哪怕电量 50%（介于两个阈值之间）也不会自己恢复，
     * 必须真的充到 [Features.batteryResumeAt] 才继续。
     *
     * @param where 日志里说明是哪个阶段被挡下的（「本轮」「新招呼」…）
     * @return true = 可以继续；false = 因电量跳过这一段
     */
    private fun batteryAllowsRun(where: String): Boolean {
        // 开关关掉：顺手把残留的暂停状态清掉。
        // 否则「暂停中 → 关掉守护 → 过几天再打开」会一开始就莫名其妙停着，
        // 用户看不出原因（电量明明 90%）。
        if (!features.batteryGuard) {
            BatteryGuard.savePaused(ctx, false)
            return true
        }

        val pct = BatteryGuard.readPercent(ctx)
        val wasPaused = BatteryGuard.loadPaused(ctx)
        val d = BatteryGuard.decide(
            pct, wasPaused, features.batteryPauseBelow, features.batteryResumeAt,
        )
        // 每次判断都把结论写回持久化（只在变化时才真写，见 savePaused）
        BatteryGuard.savePaused(ctx, d.paused)

        // 电量未知时沿用守护状态：没有暂停则继续，已经暂停则等待确认达到恢复阈值。
        if (!d.readable) {
            if (!batteryUnreadableLogged) {
                batteryUnreadableLogged = true
                val handling = if (d.run) "按正常运行处理" else "保持暂停，等待确认电量达到 ${features.batteryResumeAt}%"
                log("电量读不到（BatteryManager 和 ACTION_BATTERY_CHANGED 都失败），$handling（$where）", "warn")
            }
            return d.run
        }

        // 状态切换各记一条（只在「进入暂停」「恢复」那一刻写，不是每次都写）
        if (d.paused && !wasPaused) {
            log(
                "🔋 电量 ${d.percent}% 低于 ${features.batteryPauseBelow}%，进入暂停：不再开始新的" +
                        "任务轮次/阶段（正在执行的那一段会做完）",
                "warn"
            )
        } else if (!d.paused && wasPaused) {
            log(
                "🔋 电量 ${d.percent}% 已达到 ${features.batteryResumeAt}%，恢复运行",
                "info"
            )
        }

        if (!d.run) {
            // 每次因电量跳过都记一条，写清当前电量和阈值，方便回看
            log(
                "🔋 电量 ${d.percent}%：低于 ${features.batteryPauseBelow}%" +
                        "（或还没充到 ${features.batteryResumeAt}%），跳过 $where",
                "info"
            )
        }
        return d.run
    }

    /** 夜间免打扰期间一轮只提示一次，免得每个会话都刷一行 */
    @Volatile
    private var nightMuteLogged = false

    /**
     * 现在能不能发消息。
     *
     * 夜间免打扰（用户确认 2026-11-27，默认窗口 02:00–08:00）时段内**只读不发**：
     * 邀约检测、属地判断、入库记录照常做，只是不生成、不发送。
     * 她的话还在那儿，白天下一轮会重新生成回复。
     * 新招呼 / 奇遇铃 / 同城私聊 / 灵魂匹配 / 同城评论在时段内整段跳过。
     *
     * ★ 2026-11-28：窗口从 23:30–08:00 改成 02:00–08:00（起点推迟，终点不变）。
     *   00:00–02:00 落在窗口外 = **可以回复**（跨午夜分支仍按 s>e 正确处理）。
     *   值为 0..1439 的「当天第几分钟」，默认见 Features.NIGHT_START_MIN。
     */
    private fun canSendNow(): Boolean {
        if (!features.nightMute) return true
        val cal = java.util.Calendar.getInstance()
        val m = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
        val s = features.nightStart
        val e = features.nightEnd
        // 02:00–08:00（s=120 < e=480）走「同一天区间」；起点若被设到夜里、
        // 终点在上午（s > e）仍走跨午夜分支，两种配置都正确。
        // ★ 2026-11-28：区间判定提成 [QuietWindow.inNight]（纯函数，有 JUnit 覆盖），
        //   这里的入参、判据、结果都和提取前完全一致。
        val inNight = QuietWindow.inNight(m, s, e)
        if (!inNight) return true
        if (!nightMuteLogged) {
            nightMuteLogged = true
            log("夜间免打扰（${features.quietLabel()}）：只读不发，留言留到白天", "info")
        }
        return false
    }

    // ---------- 严格版预判 ----------

    /**
     * 「列表预览」是不是就是我最后发出去的那句。
     *
     * 三个条件全满足才算：
     *   ① 有我发过这句话的记录（发送成功后才写）
     *   ② 去空白后**完整相等**
     *   ③ 不少于 6 个字（「在吗」「哈哈」这种短句撞句太常见，不拿来判断）
     * 行上有未读角标的也不算（角标 = 她有没看的新消息）。
     */
    private fun iSaidThisLast(rec: SentMsg?, preview: String, unread: Int): Boolean {
        if (rec == null || unread > 0) return false
        val a = squash(rec.text)
        val b = squash(preview)
        if (a.length < 6 || b.length < 6) return false
        return a == b
    }

    // ---------- 「打不开」的退避 ----------

    private fun openFailPrefs() = ctx.getSharedPreferences("open_fail", Context.MODE_PRIVATE)

    /**
     * 这个会话是不是「连续打不开、还在退避期内」。
     *
     * 打不开的会话原来每轮都要走完整套找人流程：滚 6 屏 + 回顶 + 截图给视觉模型，
     * 每个 60-90 秒，而且永远失败。现在连续 3 次打不开后，3 天内不再尝试。
     * 调用方只在「她没说新话」时才据此跳过 —— 她回了话，再难开也要开。
     */
    private fun openFailBackoff(name: String): Boolean {
        val v = openFailPrefs().getString("${accKey()}|$name", null) ?: return false
        val n = v.substringBefore(':').toIntOrNull() ?: return false
        val at = v.substringAfter(':', "").toLongOrNull() ?: return false
        return n >= OPEN_FAIL_MAX && System.currentTimeMillis() - at < OPEN_FAIL_BACKOFF_MS
    }

    /** 记一次打不开，返回连续第几次 */
    private fun recordOpenFail(name: String): Int {
        val p = openFailPrefs()
        val k = "${accKey()}|$name"
        val n = (p.getString(k, null)?.substringBefore(':')?.toIntOrNull() ?: 0) + 1
        p.edit().putString(k, "$n:${System.currentTimeMillis()}").apply()
        return n
    }

    private fun clearOpenFail(name: String) {
        openFailPrefs().edit().remove("${accKey()}|$name").apply()
    }

    // ---------- 匹配额度已用完的缓存 ----------

    private fun runtimePrefs() = ctx.getSharedPreferences("runtime", Context.MODE_PRIVATE)

    /**
     * 不久前刚确认过「匹配额度已用完」。
     * 原来每轮都要去星球页读一遍额度（约 30 秒 + 一次视觉调用），结论几小时都不变。
     * 不写成一整天：不确定额度几点刷新，只保留 QUOTA_EMPTY_TTL_MS。
     */
    private fun quotaKnownEmpty(): Boolean {
        val until = runtimePrefs().getLong("quota_empty_until", 0L)
        return until > System.currentTimeMillis()
    }

    private fun markQuotaEmpty() {
        runtimePrefs().edit()
            .putLong("quota_empty_until", System.currentTimeMillis() + QUOTA_EMPTY_TTL_MS)
            .putString(
                "quota_empty_at",
                java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                    .format(java.util.Date())
            )
            .apply()
    }

    private fun quotaEmptyCheckedAt(): String =
        runtimePrefs().getString("quota_empty_at", "") ?: ""

    /** 上一轮回复时顺手删掉了几个废弃会话（给本轮汇总用） */
    @Volatile
    var lastDeletedCount: Int = 0


    /**
     * 处理「收到的新招呼」。
     *
     * ── 用户要求（2026-11-25）──
     * 「收到的新招呼你也处理下，里面也会开启私聊」
     *
     * ── 为什么这批人值得优先回 ──
     * 他们是**主动来打招呼**的，回复意愿最强（比同城广场陌生搭话高得多）。
     * 而且 目标应用 把规则写在页面上：
     *   「发消息后对话框将会被放出哦」
     * 也就是在这里点进去发一条，就直接建立了私聊会话。
     *
     * ── 页面结构（真机 MEIZU 21 Pro 实测）──
     * 聊天列表顶部 tv_greeting_title「收到的新招呼」
     *   → NewGreetingDetailActivity
     *      rv_new_greeting_list / list_itease_layout
     *        name / tv_from「匹配」/ time / message（招呼语）/ avatar
     *   → 点某人 → ConversationActivity（标准对话页，有 et_sendmessage）
     *
     * ── 和奇遇铃的区别 ──
     * 奇遇铃是弹窗、一次一个；这里是列表，能批量处理。
     * 每处理完一个都要退回主界面再重进招呼页，否则后面流程会找不到聊天列表。
     */
    private fun runGreetings(user: Int): Int {
        // ★ 电量守护（2026-11-28）：低电量时不开始新的阶段
        if (!batteryAllowsRun("u$user 新招呼")) return 0
        if (!canSendNow()) {
            log("u$user 夜间不发，新招呼留到白天", "info")
            return 0
        }
        log("u$user 检查「收到的新招呼」…", "info")

        if (!SoulBot.openNewGreetingsPage()) {
            log("  进不去「收到的新招呼」页面（可能今天没有新招呼）", "info")
            SoulBot.gotoMain()
            SoulBot.tapChatTab()
            Thread.sleep(1200)
            return 0
        }

        val greetings = try {
            SoulBot.readNewGreetings()
        } catch (s: StopSignal) {
            throw s
        } catch (t: Throwable) {
            log("  读新招呼列表失败：${t.message}", "warn")
            emptyList()
        }

        if (greetings.isEmpty()) {
            log("  新招呼列表是空的", "info")
            SoulBot.gotoMain()
            SoulBot.tapChatTab()
            Thread.sleep(1200)
            return 0
        }

        log(
            "  新招呼 ${greetings.size} 个：" +
                    greetings.joinToString("、") { it.name }.take(120),
            "info"
        )

        val sentMsgs = loadSentMsgs()
        var sent = 0
        var tried = 0
        var skipped = 0

        // 超时保护：招呼列表最多处理 6 分钟
        val startAt = System.currentTimeMillis()
        // 原来 6 分钟，但招呼多时跑不完（每个约 25 秒，6 分钟只够 14 个）
        // 用户要求去掉不合理限制 → 放宽到 20 分钟
        val maxMs = 20 * 60_000L

        for (g in greetings) {
            checkStop()

            if (System.currentTimeMillis() - startAt > maxMs) {
                log("  新招呼处理超时（6 分钟），收尾", "warn")
                break
            }

            // ① 排除规则（名字/招呼语里带「已婚」「带娃」等）
            val v = com.love.soulmate.soul.Excluder.check(
                name = g.name,
                tags = emptyList(),
                post = g.message,
            )
            if (v.exclude) {
                log("    ${g.name} 跳过：${v.reason}", "info")
                skipped++
                continue
            }

            // ② 之前聊过就不重复
            if (sentMsgs.containsKey(g.name)) {
                log("    ${g.name} 之前聊过了，跳过", "info")
                skipped++
                continue
            }

            // ③ 限流
            val rate = checkRate(user, g.name)
            if (rate != null) {
                log("    ${g.name} 限流（$rate），本轮新招呼结束", "warn")
                break
            }

            tried++

            // ④ 点进去（= 开启私聊）
            val detail = try {
                SoulBot.openGreetingChat(g)
            } catch (s: StopSignal) {
                throw s
            } catch (t: Throwable) {
                log("    ${g.name} 进不去对话：${t.message}", "warn")
                null
            }

            if (detail == null) {
                log("    ${g.name} 进不去对话，跳过", "warn")
                skipped++
                if (!SoulBot.openNewGreetingsPage()) break
                continue
            }

            // ⑤ 读资料卡片
            val prof = try {
                SoulBot.readChatCard()
            } catch (_: Throwable) {
                Profile("", emptyList(), "")
            }
            // 顺手记 IP（给「删除废弃会话」用）
            if (prof.ip.isNotBlank()) recordIp(g.name, prof.ip)

            val v2 = com.love.soulmate.soul.Excluder.check(
                name = g.name,
                tags = prof.raw,
                post = g.message,
            )
            if (v2.exclude) {
                log("    ${g.name} 跳过：${v2.reason}", "info")
                skipped++
                SoulBot.gotoMain(); SoulBot.tapChatTab(); Thread.sleep(1200)
                if (!SoulBot.openNewGreetingsPage()) break
                continue
            }

            // ⑥ 生成回复
            //
            // 她是主动打招呼的，但招呼语往往是系统模板
            // （如「[樱花]和今日份奇遇打个招呼吧」），
            // 所以这里**当开场白处理**：用她主页/卡片素材起话头，
            // 而不是机械地回那句模板话。
            val opener = Replier.generateOpener(
                name = g.name,
                profile = prof,
                postContent = g.message,
            )
            if (opener == null) {
                log("    ${g.name} 生成失败", "warn")
                SoulBot.gotoMain(); SoulBot.tapChatTab(); Thread.sleep(1200)
                if (!SoulBot.openNewGreetingsPage()) break
                continue
            }

            // ⑦ 发送前确认还在对话页（生成花了几十秒，页面可能跑了）
            if (!SoulBot.prepareToSend()) {
                log("    ${g.name} 发送前不在对话页，跳过", "warn")
                SoulBot.gotoMain(); SoulBot.tapChatTab(); Thread.sleep(1200)
                if (!SoulBot.openNewGreetingsPage()) break
                continue
            }

            val sr = SoulBot.send(opener)
            if (sr.ok) {
                recordSentMsg(g.name, opener)
                recordSend(user, g.name)
                sent++
                log("u$user 新招呼 ${g.name} → $opener", "sent")
            } else {
                log("    ${g.name} 发送失败（${sr.error}）", "error")
                com.love.soulmate.core.Pusher.alertSendFailed(ctx, g.name, sr.error, opener)
            }

            // ⑧ 回主界面 → 重新进招呼页继续下一个
            SoulBot.gotoMain()
            SoulBot.tapChatTab()
            Thread.sleep(1200)
            if (!SoulBot.openNewGreetingsPage()) {
                log("  重进招呼页失败，本批结束", "warn")
                break
            }

            Thread.sleep(GLOBAL_GAP)
        }

        log(
            "u$user 新招呼处理完：发出 $sent，试了 $tried，跳过 $skipped",
            "info"
        )

        SoulBot.gotoMain()
        SoulBot.tapChatTab()
        Thread.sleep(1500)
        return sent
    }

    // ---------- 小红书 ----------

    /**
     * 小红书按天计数用的 prefs。
     *
     * 为什么单独存而不是复用 send_log：
     *   send_log 的 user 字段是「Soul 用户空间号」，小红书没有这个概念，
     *   而且小红书要按**自然日**算配额（未互关每人每天 1 条），
     *   跟 Soul 的「一小时 25 条」不是一个口径，混在一起以后一定会算错。
     */
    private fun xhsPrefs() = ctx.getSharedPreferences("xhs_quota", Context.MODE_PRIVATE)

    /** 今天的日期串（yyyy-MM-dd），用来判断配额是否跨天 */
    private fun todayKey(): String =
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
            .format(java.util.Date())

    /** 今天已经在小红书发了几条 */
    private fun xhsSentToday(): Int {
        val sp = xhsPrefs()
        return if (sp.getString("day", "") == todayKey()) sp.getInt("count", 0) else 0
    }

    private fun xhsMarkSent() {
        val sp = xhsPrefs()
        val today = todayKey()
        val n = if (sp.getString("day", "") == today) sp.getInt("count", 0) else 0
        sp.edit().putString("day", today).putInt("count", n + 1).apply()
    }

    /** 小红书某个人今天是不是已经发过了（未互关每天只能 1 条） */
    private fun xhsSentToToday(name: String): Boolean {
        val sp = xhsPrefs()
        if (sp.getString("peersday", "") != todayKey()) return false
        return sp.getStringSet("peers", emptySet())?.contains(name) == true
    }

    private fun xhsMarkPeer(name: String) {
        val sp = xhsPrefs()
        if (sp.getString("peersday", "") != todayKey()) {
            sp.edit().putString("peersday", todayKey()).putStringSet("peers", setOf(name)).apply()
            return
        }
        val cur = sp.getStringSet("peers", emptySet())?.toMutableSet() ?: mutableSetOf()
        cur.add(name)
        sp.edit().putStringSet("peers", cur).apply()
    }

    // ---------- 小红书：今天已检查名单（任务 C2，「她没回」的会话不再重复点开）----------

    /**
     * 「今天已经检查过、且当时最后一条是我发的」名单，`name → 当时的列表预览`。
     *
     * ── 为什么要这个（任务 C2，用户反馈 4.5）──
     *   每轮对每个会话都 `openChat` → `readChat` → 发现「最后一条是我」→
     *   `backToChatList`。对 70 个会话来说，这一开一关纯属浪费。
     *
     * ── ★ 为什么必须连预览一起存，不能只按名字跳过 ──
     *   如果只存名字：她今天回了消息之后，C2 会在 `openChat` **之前**就把她跳过，
     *   我们永远看不到她的回复 —— 这是会漏真人消息的严重回归。
     *   她回了消息，列表行上的预览**一定会变**，所以只有
     *   「名字相同 **且** 预览相同」才跳过才是安全的：
     *   预览变了 = 列表有新内容 = 照常点进去看。
     *
     * ── 存在哪、为什么跟配额放一起 ──
     *   `xhs_quota` 里（key `idle` 存一个 JSONObject 字符串，`idleday` 存日期）。
     *   和小红书其它按自然日算的状态同一个 prefs，跨天判断用同一个 `todayKey()`。
     *
     * ── 读的时候不写回 ──
     *   跨天时直接返回空 map，**不写回** —— 读操作保持只读，
     *   免得每次调用都触发一次磁盘写（这个函数在循环里，每个会话都调一次）。
     *   清理由 `xhsMarkIdleChecked` 写 `idleday` 时自然完成。
     */
    private fun xhsIdleMap(): MutableMap<String, String> {
        val out = LinkedHashMap<String, String>()
        val sp = xhsPrefs()
        // 跨天 → 昨天的名单作废
        if (sp.getString("idleday", "") != todayKey()) return out
        val raw = sp.getString("idle", "") ?: ""
        if (raw.isBlank()) return out
        try {
            val j = org.json.JSONObject(raw)
            val keys = j.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                out[k] = j.optString(k, "")
            }
        } catch (_: Throwable) {
            // 存的东西坏了（升级/手改 prefs）就当作空名单重新开始，不抛
        }
        return out
    }

    /**
     * 记下「今天检查过 [name]，当时最后一条是我发的，列表预览是 [preview]」。
     *
     * 只在「最后一条是我发的，她没回」那个分支里调用。
     * 名单上限 200 人：超出直接清空重来 —— 一天真实会检查的会话数量级
     * 就是几十个，200 已经远超正常值，说明有异常（名字带随机后缀之类），
     * 与其做淘汰策略不如直接重置，简单且不会无限涨。
     */
    private fun xhsMarkIdleChecked(name: String, preview: String) {
        val sp = xhsPrefs()
        val map = xhsIdleMap()
        if (map.size >= 200 && !map.containsKey(name)) map.clear()
        map[name] = preview.trim()
        val j = org.json.JSONObject()
        for ((k, v) in map) {
            try {
                j.put(k, v)
            } catch (_: Throwable) {
            }
        }
        sp.edit()
            .putString("idle", j.toString())
            .putString("idleday", todayKey())
            .apply()
    }

    /**
     * [name] 今天是不是已经检查过、且列表预览还是当时那个（= 她没回）。
     *
     * ── 为什么预览为空时一律返回 false ──
     *   预览读不到（列表行没解析出第二行文字）时，`row.preview` 是空串。
     *   如果空串也算「预览没变」，那么名单里存的也是空串 → 一律命中 → 全跳过。
     *   读不到预览就说明我们没有足够的证据判断「她没回」，
     *   所以直接返回 false（照常点进去），宁可慢也不漏消息。
     *
     * ── 占位类预览也不跳过（lead review 补）──
     *   她连发两张图片，列表预览两次都是「[图片]」—— 文字相同、内容不同。
     *   C2 是**没有开关**的默认优化，而它的失败模式是「漏回她一整天」，
     *   比多开一次会话糟得多。所以预览含 `[`（[图片]/[表情]/[语音] 之类）、
     *   或短到没有区分度（< 4 字）的，一律不跳过。
     */
    private fun xhsIdleCheckedToday(name: String, preview: String): Boolean {
        val p = preview.trim()
        if (p.isEmpty() || p.length < 4 || p.contains("[")) return false
        val seen = xhsIdleMap()[name] ?: return false
        return seen.isNotEmpty() && seen == p
    }

    /**
     * 小红书：从列表行 tag + 聊天页顶部标签 + （可选）主页资料组出 Profile（任务 B）。
     *
     * ── 为什么收口成一个函数 ──
     *   三条素材来源的成本差别很大，混在 runXhsReplies 里写会把那个循环撑爆：
     *     · 列表行 tag      零成本（扫列表时顺手读的，[ChatRow.tag]）
     *     · 聊天页顶部标签  零成本（只 dump 一次，不点任何东西）
     *     · 主页资料        高成本（点两下 + 等 3-5 秒），**受开关控制**
     *
     * ── 为什么参数类型是 ChatPlatform 而不是 XhsBot ──
     *   回复循环现在只面对接口（任务 A）。为了不让 Orchestrator 反过来依赖具体 Bot，
     *   这里收 ChatPlatform，进函数后用 `as? XhsBot` 取那两个小红书特有的方法。
     *   接口里刻意**不加** readPeerProfile/chatHeaderTags：它们只有小红书有实现，
     *   加进去等于逼 Soul 也写一份空实现，是假抽象。
     *   转型失败（理论上不会）时按「读不到」处理，返回只有 tag 的 Profile，不抛异常。
     */
    private fun xhsProfile(bot: ChatPlatform, row: ChatRow): Profile {
        val x = bot as? com.love.soulmate.xhs.XhsBot
        val raw = ArrayList<String>()

        // ① 列表行关系标签（零成本）
        if (row.tag.isNotBlank()) raw.add("关系:" + row.tag)

        // ② 聊天页顶部标签（零成本，只读不点）
        try {
            x?.chatHeaderTags()?.forEach { t ->
                val tag = "关系:" + t
                if (raw.none { it == tag }) raw.add(tag)
            }
        } catch (_: Throwable) {
        }

        // ③ 主页资料（高成本，开关控制）
        var ip = ""
        if (features.xhsReadProfile) {
            val prof = try {
                x?.readPeerProfile() ?: Profile()
            } catch (e: StopSignal) {
                throw e
            } catch (_: Throwable) {
                Profile()
            }
            ip = prof.ip
            raw.addAll(prof.raw)
        }

        return Profile(ip = ip, raw = raw)
    }

    /**
     * 小红书回复一轮（最小可用版）。
     *
     * ── 只做这一条链路（用户第 4 节）──
     *   消息页 → 读会话 → 判断「她最后说的」→ 复用 Replier 生成 → 发送
     *
     * ── 驱动方式（2026-11-27）──
     *   通过 ChatPlatform 接口驱动，不再直接依赖 XhsBot。
     *   接口里没有的小红书特有动作（等布局稳定）走接口的默认方法。
     *
     * ── 刻意不做的事 ──
     *   · 主动私信（未互关每天只 1 条，拿去开拓太浪费）
     *   · 删会话、读资料页、看主页 —— 小红书这几页都还没摸，先不碰
     *
     * ── 节流（两层）──
     *   ① 按人：同一个人今天已经发过 → 跳过
     *   ② 全局：今天总数达到 features.xhsDailyLimit → 整段停
     *
     * @return 本轮成功发出的条数
     */
    private fun runXhsReplies(): Int {
        if (!features.xhsReply) {
            log("小红书：未勾选「小红书回复」，跳过", "info")
            return 0
        }
        // ★ 电量守护（2026-11-28）：低电量时不开始这一阶段
        if (!batteryAllowsRun("小红书回复")) return 0

        // 驱动：只认接口，不认具体 Bot
        val bot = com.love.soulmate.platform.Platform
            .driverOf(com.love.soulmate.platform.Platform.XIAOHONGSHU.id)
            ?: throw IllegalStateException("小红书 driver 未注册")

        // ① 全局配额先判，满了连列表都不用扫
        val limit = features.xhsDailyLimit.coerceAtLeast(1)
        val sentToday = xhsSentToday()
        if (sentToday >= limit) {
            log("小红书：今日已发 $sentToday/$limit 条，不再发", "info")
            return 0
        }

        // ② 夜间不发（和 Soul 同一套时段）
        if (!canSendNow()) {
            log("小红书：夜间不发，留到白天", "info")
            return 0
        }

        // ③ 进消息列表（掉登录 / 拉不起 都在这里拦下）
        val fail = bot.ensureChatList()
        if (fail != null) {
            log("小红书：$fail", "error")
            com.love.soulmate.core.Pusher.alert(
                ctx,
                "小红书需要手动处理",
                "进不了消息列表：$fail\n\n请在设备上打开小红书处理掉这个弹窗/登录，再点「立即检查」。",
                force = true,
            )
            return 0
        }

        val chats = bot.collectChats()
        if (chats.isEmpty()) {
            log("小红书：列表为空（可能确实没有会话）", "warn")
            return 0
        }
        log("小红书：共 ${chats.size} 个会话", "info")

        val acc = "xhs|" + accKey()
        var sent = 0
        // 按列表时间跳过的旧会话数（任务 C1），循环结束后打一行汇总
        var skippedOld = 0

        for (row in chats) {
            checkStop()
            // 配额已满 → 整段停。
            //
            // ★ 这一条排在 C1 前面（任务书里它在 C1 之后，这里上移了几行）：
            //   「今天发够了没有」是「这个循环还要不要继续」的总开关，
            //   放在时间过滤前面，配额满了就直接 break，
            //   不会再多打一行「某会话超过 N 天，跳过」这种没意义的日志
            //   （那个会话本来也不会被处理，打出来只会让人以为过滤在生效）。
            if (xhsSentToday() >= limit) {
                log("小红书：达到今日上限 $limit 条，停止本轮", "info")
                break
            }
            // 列表时间太旧的直接跳过（不点进去）。解析不了的时间（null）一律处理。
            if (features.xhsMaxDays > 0) {
                val hrs = com.love.soulmate.platform.parseListTimeHours(row.time)
                if (hrs != null && hrs > features.xhsMaxDays * 24L) {
                    log(
                        "  小红书 ${row.name} 列表时间「${row.time}」超过 ${features.xhsMaxDays} 天，跳过",
                        "info"
                    )
                    skippedOld++
                    continue
                }
            }

            val nm = row.name

            // 按人节流：今天已经给她发过，跳过（未互关再发也不会送达）
            if (xhsSentToToday(nm)) {
                log("  小红书 $nm 今天已发过，跳过", "info")
                continue
            }

            // 今天已经检查过、当时最后一条是我发的、预览也没变 → 她没回，不用再点进去。
            // ★ 判据是「名字 + 预览」双匹配，理由见 [xhsIdleMap]：
            //   她回了消息，列表预览一定会变，只有预览没变才敢跳过。
            if (xhsIdleCheckedToday(nm, row.preview)) {
                log("  小红书 $nm 今天查过没新消息，跳过", "info")
                continue
            }

            if (!bot.openChat(nm)) {
                log("  小红书 $nm 打不开，跳过", "warn")
                // 打不开之后列表已经被翻过页了，必须回顶部，
                // 否则后面的人也全在下面找不到（连环「打不开」就是这么来的）
                bot.ensureChatList()
                continue
            }

            bot.settleChatPage()
            val d = bot.readChat()
            if (d.messages.isEmpty()) {
                log("  小红书 $nm 读不到消息，跳过", "warn")
                bot.backToChatList()
                continue
            }

            // 入库（复用 Soul 那套表，账号 key 前面加 xhs| 前缀隔离）
            com.love.soulmate.core.Db.saveMessages(
                acc, nm,
                d.messages.map { com.love.soulmate.core.Db.Msg(nm, it.side, it.text, 0) }
            )
            val hist = com.love.soulmate.core.Db.readMessages(acc, nm, limit = 40)
            val historyMsgs = if (hist.size > d.messages.size) {
                // ★ 带上 created_at（Msg.ts），小红书同样需要时间标记
                hist.map { com.love.soulmate.platform.Msg(it.side, it.text, 0, it.at) }
            } else {
                d.messages
            }

            // 判断「她最后说的」——只看气泡左右，不看列表预览
            //
            // ★ 2026-11-28：改成 `lastSideByBubble`。顺序会被翻页/语音合并打乱，
            //   而气泡的左右侧是消息自带的属性，屏幕上最靠下的那条才是最后一条。
            val xhsLastSide =
                if (d.messages.any { it.y > 0 }) d.lastSideByBubble else d.lastSide
            if (xhsLastSide != "her") {
                log("  小红书 $nm 最后一条是我发的，她没回，跳过", "info")
                bot.backToChatList()
                // 记进「今天已检查」名单（任务 C2）：下一轮如果列表预览没变，
                // 就不用再点进来了。
                xhsMarkIdleChecked(nm, row.preview)
                continue
            }

            // 生成（复用同一个 Replier / 同一个 my-voice 人设）
            //
            // ★ 2026-11-27（任务 B）：不再传空 Profile。
            //   素材来源见 [xhsProfile]：列表行 tag + 顶部标签（零成本）
            //   + 她主页的简介/IP/标签（开关控制，默认关）。
            val prof = xhsProfile(bot, row)
            if (prof.raw.isNotEmpty() || prof.ip.isNotBlank()) {
                log(
                    "  小红书 $nm 资料：${prof.raw.take(4).joinToString(" ")}" +
                        if (prof.ip.isNotBlank()) " ${prof.ip}" else "",
                    "info"
                )
            }
            // ★ 2026-11-28：小红书也走同一套「额外上下文 + 跨账号查重」。
            //   平台会话键加 `xhs|` 前缀，避免和 Soul 上同名的人混成一个 peer。
            val xhsPeer = "xhs|$nm"
            val recentSent = recentSentForLint()
            val extras = Replier.Extras(
                origin = if (row.tag.isNotBlank()) "从「${row.tag}」来的私聊" else "",
                signature = prof.signature,
                age = prof.age,
                recentSent = recentSent,
            )
            val text = Replier.generate(
                msgs = historyMsgs,
                profile = prof,
                name = nm,
                extras = extras,
                peerKey = xhsPeer,
            )
            if (text == null) {
                log("  小红书 $nm 生成失败", "warn")
                bot.backToChatList()
                continue
            }

            // 发送前最后一道查重（和小红书自己的「每天 1 条」是两件事：
            // 那条限的是频率，这条限的是「同一句话」）
            val xhsDup = dupReasonOrNull(xhsPeer, text, recentSent)
            if (xhsDup != null) {
                log("  小红书 $nm 拦下重复回复「${text.take(16)}」：$xhsDup", "warn")
                bot.backToChatList()
                continue
            }

            // ★ 小红书不要连发：未互关每天 1 条，拆两条只有第一条送达
            val sr = bot.send(text)
            if (sr.ok) {
                xhsMarkSent()
                xhsMarkPeer(nm)
                recordSentText(xhsPeer, text)
                sent++
                log(
                    "小红书 $nm 说「${d.lastText.take(18)}」→ 回「$text」" +
                        "（今日 ${xhsSentToday()}/$limit）",
                    "sent"
                )
            } else {
                log("小红书 $nm 发送失败（${sr.error}）", "error")
                com.love.soulmate.core.Pusher.alertSendFailed(ctx, nm, "小红书:${sr.error}", text)
            }

            Thread.sleep(2500)
            if (!bot.backToChatList()) {
                log("小红书：回不到消息列表，本轮结束", "warn")
                break
            }
        }

        if (skippedOld > 0) {
            log("小红书：按时间跳过 $skippedOld 个旧会话", "info")
        }

        return sent
    }

    fun setPlatforms(ids: Set<String>) {
        // 兜底：无论外部传什么，只保留已实现的
        enabledPlatforms = com.love.soulmate.platform.Platform.sanitize(ids)
    }

    /**
     * 奇遇铃搭话：读资料 → 生成开场白 → 发送。
     *
     * 由 [目标应用Bot.handleMiracleBell] 在进入对话页后回调。
     * 这里不负责导航（进/退都由 目标应用Bot 管），只管「说什么」。
     *
     * @param bellName 对话对象昵称
     * @param onSent   发送成功后的回调（用来给外层 sent 计数 +1）
     */
    private fun handleBellGreeting(
        bellName: String,
        user: Int,
        onSent: () -> Unit,
    ) {
        // 夜间不发（2026-11-27）
        if (!canSendNow()) {
            log("    夜间不发，奇遇铃 $bellName 先不搭话", "info")
            return
        }
        // 已经聊过就不重复开场
        val sentMsgs = loadSentMsgs()
        if (sentMsgs.containsKey(bellName)) {
            log("    奇遇铃 $bellName 之前聊过，跳过", "info")
            return
        }

        // 读对话，如果她已经说话了就直接回复，否则自己开场
        val d = try {
            SoulBot.readChat(transcribe = false)
        } catch (_: Throwable) {
            null
        }

        val prof = try {
            SoulBot.readChatCard()
        } catch (_: Throwable) {
            Profile("", emptyList(), "")
        }
        if (prof.ip.isNotBlank()) recordIp(bellName, prof.ip)

        val text = if (d != null && d.lastSide == "her" && d.lastText.isNotBlank()) {
            // 她先开口了 → 正常回复
            // ★ 2026-11-28：走同一套 extras（简介/起因/全局已发表）
            Replier.generate(
                msgs = d.messages,
                profile = prof,
                name = bellName,
                extras = buildExtras(bellName, prof, origin = "从「奇遇铃」点进来的会话"),
                peerKey = bellName,
            )
        } else {
            // 她还没说话 → 主动开场
            Replier.generateOpener(
                name = bellName,
                profile = prof,
                postContent = prof.raw.joinToString(" "),
            )
        }

        if (text == null) {
            log("    奇遇铃 $bellName 生成失败", "warn")
            return
        }

        val rate = checkRate(user, bellName)
        if (rate != null) {
            log("    奇遇铃 $bellName 限流（$rate）", "warn")
            return
        }

        // ★ 发送前查重（2026-11-28）：开场白也很容易撞（模板句就是这么来的）
        dupReasonOrNull(bellName, text, recentSentForLint())?.let { why ->
            log("    奇遇铃 $bellName 拦下重复开场白「${text.take(16)}」：$why", "warn")
            return
        }

        val sr = SoulBot.send(text)
        if (sr.ok) {
            recordSentMsg(bellName, text)
            recordSentText(bellName, text)
            recordSend(user, bellName)
            onSent()
            log("u$user 奇遇铃 $bellName → $text", "sent")
        } else {
            log("    奇遇铃 $bellName 发送失败（${sr.error}）", "error")
            com.love.soulmate.core.Pusher.alertSendFailed(ctx, bellName, sr.error, text)
        }
    }

    /**
     * 同城主动私聊。
     *
     * 用户要求（2026-11-24）：
     *   「同城主动私聊 15 个，配置到 soul 选项旁边，开始跑之后不能再修改」
     *
     * ── 流程 ──
     *   1. 广场 → 同城标签
     *   2. 读当前屏帖子（昵称/正文/IP/私聊按钮）
     *   3. Excluder 筛掉：不聊天、已婚带娃、找搭子、年龄不符
     *   4. 点私聊 → 读卡片资料 → 生成开场白 → 发送
     *   5. 发够了 / 滚到底 / 用户停止 就结束
     *
     * ── 风控 ──
     *   · 每次间隔至少 GLOBAL_GAP（20 秒）
     *   · 每天上限由调用方（proactiveCount）控制
     *   · 已私聊过的人记在 sent_msg 里，不重复
     *
     * @return 实际发出条数
     */
    private fun runProactive(user: Int, limit: Int): Int {
        // ★ 电量守护（2026-11-28）：低电量时不开始这一阶段
        if (!batteryAllowsRun("u$user 同城私聊")) return 0
        if (!canSendNow()) {
            log("u$user 夜间不发，跳过同城私聊", "info")
            return 0
        }
        log("u$user 开始同城主动私聊，目标 $limit 个", "info")

        _state.value = _state.value.copy(phase = "proactive")
        var sent = 0
        var tried = 0
        var skipped = 0
        var rounds = 0
        val seenNames = HashSet<String>()

        // ★ 整段超时保护（2026-11-24 加的）
        //
        // 踩坑：送花墙堵住每个帖子都要浪费 40 秒然后失败，
        // 12 屏 × 4 帖 = 48 个 × 40s = 30 分钟，把整个监控轮次拖死。
        //
        // 现在限制整段最多 8 分钟，超了就收尾。
        val startAt = System.currentTimeMillis()
        // 原来 8 分钟，同理放宽到 20 分钟
        val maxDurationMs = 20 * 60_000L

        // 连续失败保护：好几次进不去对话就说明这条路不通（送花墙），直接放弃
        var enterFailStreak = 0
        val maxEnterFailStreak = 3

        if (!com.love.soulmate.soul.Square.gotoSquare()) {
            log("  进不去同城广场，尝试强制恢复…", "warn")
            if (!com.love.soulmate.soul.Square.forceBackToSquare()) {
                log("  回不到广场，跳过主动私聊", "warn")
                return 0
            }
        }

        val sentMsgs = loadSentMsgs()
        // 连续「读不到帖子」的次数（用来判断是不是已经不在广场了）
        var emptyRounds = 0

        while (sent < limit && rounds < 12) {
            checkStop()

            // 超时 / 连续失败 → 收尾
            if (System.currentTimeMillis() - startAt > maxDurationMs) {
                log("  同城私聊超时（8 分钟），本轮结束", "warn")
                break
            }
            if (enterFailStreak >= maxEnterFailStreak) {
                log(
                    "  连续 $enterFailStreak 个都进不去对话（送花墙拦截），放弃本轮同城",
                    "warn"
                )
                log(
                    "  提示：目标应用对「没发过消息就想私聊陌生人」有硬拦截，" +
                            "需要先送花解锁，或改用奇遇铃/匹配来的对话",
                    "info"
                )
                break
            }

            rounds++

            // ★ 每屏开头先看有没有奇遇铃：有就点进去搭话，完了再回广场
            //   （只在勾选「奇遇铃」时进；没勾就关掉弹窗）
            if (features.miracleBell) {
                if (SoulBot.handleMiracleBell { bellName ->
                        handleBellGreeting(bellName, user) { sent++ }
                    }) {
                    log("  处理完奇遇铃，回到广场继续", "info")
                    if (!com.love.soulmate.soul.Square.gotoSquare()) {
                        log("  回不到广场，本轮同城结束", "warn")
                        break
                    }
                }
            } else if (SoulBot.checkMiracleBell()) {
                log("  未勾选「奇遇铃」，关掉弹窗继续", "info")
            }

            val posts = try {
                com.love.soulmate.soul.Square.readPosts()
            } catch (s: StopSignal) {
                throw s
            } catch (t: Throwable) {
                log("  读帖子失败：${t.message}", "warn")
                emptyList()
            }

            if (posts.isEmpty()) {
                emptyRounds++
                log("  当前屏没读到帖子（第 $emptyRounds 次），滚一屏再看", "info")

                // ★ 连续读不到就说明不在广场了，别再空滚
                if (emptyRounds >= 3) {
                    log("  连续 $emptyRounds 次读不到帖子，强制回广场", "warn")
                    if (!com.love.soulmate.soul.Square.forceBackToSquare()) {
                        log("  回不到广场，本轮同城结束", "warn")
                        break
                    }
                    emptyRounds = 0
                    continue
                }

                com.love.soulmate.soul.Square.scrollNext()
                continue
            }
            emptyRounds = 0

            log("  第 $rounds 屏：${posts.size} 条帖子", "info")

            for (p in posts) {
                if (sent >= limit) break
                checkStop()
                if (p.name in seenNames) continue
                seenNames.add(p.name)

                // ① 筛人
                val verdict = com.love.soulmate.soul.Excluder.check(
                    name = p.name,
                    tags = emptyList(),
                    post = p.content,
                )
                if (verdict.exclude) {
                    log("    ${p.name} 跳过：${verdict.reason}", "info")
                    skipped++
                    continue
                }

                // ①.5 帖子太短、没内容可接 → 跳过
                //     实测有人只发「哈喽」「？」两三个字，
                //     这种硬搭话只能写出废话，不如不搭。
                //
                //     纯图帖（content 为空但 pureImage=true）也跳过 ——
                //     没有文字素材，模型只能瞎猜，不如等她说点什么。
                val bodyLen = p.content.trim().length
                if (p.pureImage || bodyLen < 8) {
                    log(
                        "    ${p.name} 跳过：" +
                                if (p.pureImage) "纯图帖（无文字）" else "帖子太短（$bodyLen 字）",
                        "info"
                    )
                    skipped++
                    continue
                }

                // ② IP 属地：必须上海或江浙沪
                if (p.ip.isNotBlank() && !Replier.ipAllowed(p.ip)) {
                    log("    ${p.name} 跳过：IP ${p.ip} 不在江浙沪", "info")
                    skipped++
                    continue
                }

                // ②.5 人像审美筛选（用户要求 2026-11-24）
                //
                // 「如果空间有人像图的话，我希望你能识别下人像，
                //   我喜欢的女孩子是比较瘦，然后图片的美颜不要太严重，
                //   长相比较可爱的」
                //
                // 有配图才评（没图的跳过这一步）。
                // 评分维度：瘦 40% + 自然(美颜轻) 35% + 可爱 25%，60 分及格。
                //
                // 代价：每张图多花 3-5 秒。
                // 所以只在「有配图」时评，而且一旦判定不合格立刻跳过，
                // 省掉后面读资料 + 生成开场白的时间（那要 20-40 秒）。
                if (features.portraitFilter && p.imageBottom > p.imageTop) {
                    val ps = try {
                        com.love.soulmate.llm.Portrait.evaluateRegion(
                            intArrayOf(0, p.imageTop, com.love.soulmate.core.Screen.width(), p.imageBottom)
                        )
                    } catch (_: Throwable) {
                        null
                    }

                    if (ps != null && ps.isPortrait) {
                        log(
                            "    ${p.name} 人像：${com.love.soulmate.llm.Portrait.describeScore(ps)}" +
                                    "「${ps.reason.take(24)}」",
                            "info"
                        )
                        if (!com.love.soulmate.llm.Portrait.passes(ps)) {
                            log("    ${p.name} 跳过：人像不符合偏好", "info")
                            skipped++
                            continue
                        }
                    } else if (ps != null && !ps.isPortrait) {
                        // 不是人像（风景/食物等）→ 不因颜值筛掉，继续走文字
                        log("    ${p.name} 配图非人像，忽略颜值筛选", "info")
                    }
                }

                // ③ 已经私聊过（记录里有她）
                if (sentMsgs.containsKey(p.name)) {
                    log("    ${p.name} 已经聊过了，跳过", "info")
                    continue
                }

                // ④ 进去
                tried++
                if (!com.love.soulmate.soul.Square.openChat(p)) {
                    enterFailStreak++
                    log(
                        "    ${p.name} 进不去对话（连续第 $enterFailStreak 次），强制回广场",
                        "warn"
                    )
                    // ★ 关键：点 ivChat 失败后页面可能停在各种奇怪状态，
                    //   必须强行回到广场，否则后面会连续「读不到帖子」空转
                    if (!com.love.soulmate.soul.Square.forceBackToSquare()) {
                        log("  回不到广场，本轮同城结束", "warn")
                        break
                    }
                    continue
                }
                enterFailStreak = 0   // 成功进去就重置

                // ⑤ 读资料（卡片上有认证/引力签/共同点）
                val prof = try {
                    SoulBot.readChatCard()
                } catch (_: Throwable) {
                    Profile("", emptyList(), "")
                }
                if (prof.ip.isNotBlank()) recordIp(p.name, prof.ip)

                // 卡片资料也过一遍排除规则（已婚带娃常在引力签里）
                val v2 = com.love.soulmate.soul.Excluder.check(
                    name = p.name,
                    tags = prof.raw,
                    post = p.content,
                )
                if (v2.exclude) {
                    log("    ${p.name} 跳过：${v2.reason}", "info")
                    skipped++
                    SoulBot.gotoMain(); SoulBot.tapChatTab(); Thread.sleep(1200)
                    continue
                }

                // ⑥ 生成开场白
                //    同城帖子是「从她的帖子来的」，所以要把帖子内容给模型
                val opener = Replier.generateOpener(
                    name = p.name,
                    profile = prof,
                    postContent = p.content,
                )
                if (opener == null) {
                    log("    ${p.name} 开场白生成失败", "warn")
                    SoulBot.gotoMain(); SoulBot.tapChatTab(); Thread.sleep(1200)
                    continue
                }

                // ⑦ 限流
                val rate = checkRate(user, p.name)
                if (rate != null) {
                    log("    ${p.name} 限流（$rate），本轮结束主动私聊", "warn")
                    SoulBot.gotoMain(); SoulBot.tapChatTab(); Thread.sleep(1200)
                    return sent
                }

                // ⑧ 发送
                //
                // ★ 踩坑（2026-11-24，同城批量 no_input 的真正根因）
                //
                // 时间线：
                //   openChat 成功进对话页（1 秒内）
                //   → readChatCard() 花 5-10 秒
                //   → generateOpener() 调模型花 10-30 秒
                //   → 这期间送花墙又弹出来，把对话页关了
                //   → send() 找不到 et_sendmessage → no_input
                //
                // 日志证据：每次 no_input 前都有「关掉送花墙，当前 MainActivity」，
                // 说明关弹窗时页面已经不在对话页了。
                //
                // 修法：发送前重新确认在对话页，不在就重进一次。
                var sendTarget = opener
                var ready = SoulBot.prepareToSend()
                if (!ready) {
                    log("    发送前不在对话页，重进一次", "warn")
                    if (com.love.soulmate.soul.Square.openChat(p)) {
                        ready = SoulBot.prepareToSend()
                    }
                }
                if (!ready) {
                    log("    ${p.name} 重进仍未就绪，跳过", "error")
                    SoulBot.gotoMain(); SoulBot.tapChatTab(); Thread.sleep(1200)
                    if (!com.love.soulmate.soul.Square.gotoSquare()) break
                    continue
                }

                val sr = SoulBot.send(sendTarget)
                if (sr.ok) {
                    recordSentMsg(p.name, opener)
                    recordSentText(p.name, opener)
                    recordSend(user, p.name)
                    sent++
                    log("u$user 同城 $p.name → $opener", "sent")
                } else {
                    log("    ${p.name} 发送失败（${sr.error}）", "error")
                }

                SoulBot.gotoMain(); SoulBot.tapChatTab(); Thread.sleep(1200)
                if (!com.love.soulmate.soul.Square.gotoSquare()) break

                // ⑨ 间隔
                Thread.sleep(GLOBAL_GAP)
            }

            if (sent >= limit) break
            checkStop()
            com.love.soulmate.soul.Square.scrollNext()
        }

        log(
            "u$user 同城私聊结束：发出 $sent / $limit，" +
                    "试了 $tried 个，跳过 $skipped 个",
            "info"
        )
        return sent
    }

    // ==================================================================
    //  同城广场「帖子评论」
    // ==================================================================

    /**
     * 在同城广场的帖子下逐个发评论。
     *
     * ── 为什么值得单独跑 ──
     * 私聊陌生人要过「送花开聊」的墙（见 [runProactive] 里那条 20 分钟的教训），
     * 而评论**实测没有墙**：在陌生人帖子下直接评论一次成功，
     * 评论数 29 → 30，全程零付费弹窗。
     *
     * 所以同城拓客的正确顺序是「先评论（免费、无墙、公开曝光），
     * 再私聊（有墙、要送花）」。
     *
     * ── 流程 ──
     *   切广场 → readPosts → 逐条：生成评论 → 点评论入口 → 粘贴 → 发送
     *   → 回广场 → 下一条
     *
     * ── 三道保护（照抄 runProactive 的经验）──
     *   ① 整段超时：8 分钟。评论单条约 20-40 秒（含 LLM），
     *      5 条正常 3 分钟内跑完；超时说明卡在弹窗/回不到广场了。
     *   ② 连续失败 3 次即放弃：说明这条路当前不通（被风控 / 页面结构变了），
     *      继续试只会烧时间。
     *   ③ 每条之间 GLOBAL_GAP 间隔，和私聊共用同一套风控节奏。
     *
     * @param user   当前 目标应用 用户空间（仅用于日志，单空间运行）
     * @param limit  本轮最多发几条评论
     * @return 实际发出的评论条数
     */
    fun runSquareComments(user: Int, limit: Int): Int {
        // ★ 电量守护（2026-11-28）：低电量时不开始这一阶段
        if (!batteryAllowsRun("u$user 同城评论")) return 0
        if (!canSendNow()) {
            log("u$user 夜间不发，跳过同城评论", "info")
            return 0
        }
        log("u$user 开始同城帖子评论，目标 $limit 条", "info")

        _state.value = _state.value.copy(phase = "square_comment")

        var done = 0          // 成功发出
        var tried = 0         // 尝试过（含失败）
        var skipped = 0       // 主动跳过（素材不足/地区不符）
        var rounds = 0        // 滚屏轮次
        val seen = HashSet<String>()   // 按「昵称+正文前 20 字」去重

        val startAt = System.currentTimeMillis()
        // 8 分钟够跑 5 条（每条 20-40 秒）；超了就是卡住了
        val maxDurationMs = 8 * 60_000L

        // 连续失败保护：连 3 个发不出去 → 大概率被拦或页面结构变了
        var failStreak = 0
        val maxFailStreak = 3

        // ① 先去广场
        if (!com.love.soulmate.soul.Square.gotoSquare()) {
            log("  进不去同城广场，尝试强制恢复…", "warn")
            if (!com.love.soulmate.soul.Square.forceBackToSquare()) {
                log("  回不到广场，跳过帖子评论", "warn")
                return 0
            }
        }

        var emptyRounds = 0

        while (done < limit && rounds < 10) {
            checkStop()

            if (System.currentTimeMillis() - startAt > maxDurationMs) {
                log("  帖子评论超时（8 分钟），本轮结束", "warn")
                break
            }
            if (failStreak >= maxFailStreak) {
                log("  连续 $failStreak 条评论发不出去，放弃本轮", "warn")
                log("  可能原因：评论区被风控限制 / 页面结构变化 / 账号需要验证", "info")
                break
            }

            rounds++

            val posts = try {
                com.love.soulmate.soul.Square.readPosts()
            } catch (s: StopSignal) {
                throw s
            } catch (t: Throwable) {
                log("  读帖子失败：${t.message}", "warn")
                emptyList()
            }

            if (posts.isEmpty()) {
                emptyRounds++
                log("  当前屏没读到帖子（第 $emptyRounds 次），滚一屏再看", "info")
                if (emptyRounds >= 3) {
                    log("  连续 $emptyRounds 次读不到帖子，强制回广场", "warn")
                    if (!com.love.soulmate.soul.Square.forceBackToSquare()) {
                        log("  回不到广场，本轮结束", "warn")
                        break
                    }
                    emptyRounds = 0
                    continue
                }
                com.love.soulmate.soul.Square.scrollNext()
                continue
            }
            emptyRounds = 0
            log("  第 $rounds 屏：${posts.size} 条帖子", "info")

            for (p in posts) {
                if (done >= limit) break
                checkStop()

                // 去重：同一个人可能发多条帖子，也可能滚回去又看到
                val key = p.name + "|" + p.content.take(20)
                if (key in seen) continue
                seen.add(key)

                // ② 地区过滤：和私聊共用同一套「江浙沪」规则
                if (p.ip.isNotBlank() && !Replier.ipAllowed(p.ip)) {
                    log("    ${p.name} 跳过：IP ${p.ip} 不在江浙沪", "info")
                    skipped++
                    continue
                }

                // ③ 纯图帖评不了：没有文字素材，模型只能瞎猜，
                //    出来的评论和内容对不上，一眼就是机器人。
                if (p.pureImage || p.content.trim().length < 8) {
                    log(
                        "    ${p.name} 跳过：" +
                                if (p.pureImage) "纯图帖（无文字）"
                                else "帖子太短（${p.content.trim().length} 字）",
                        "info"
                    )
                    skipped++
                    continue
                }

                // ④ 生成评论
                val text = com.love.soulmate.llm.CommentWriter.generate(
                    postContent = p.content,
                    authorName = p.name,
                    ip = p.ip,
                )
                if (text == null) {
                    log("    ${p.name} 评论生成失败（素材不足或模型无输出），跳过", "warn")
                    skipped++
                    continue
                }

                tried++

                // ⑥ 真发
                val r = com.love.soulmate.soul.SquareComment.comment(p, text)
                if (r.ok) {
                    done++
                    failStreak = 0
                    recordSend(user, p.name)
                    // ★ 2026-11-28：同城评论也进全局已发表（见 Ivy 那段注释）
                    recordSentText("square|${p.name}", text)
                    log("u$user 同城评论 ${p.name} → $text", "sent")
                } else {
                    failStreak++
                    log("    ${p.name} 评论失败（${r.error}），连续第 $failStreak 次", "error")
                }

                // ⑦ 不管成功失败都先回到广场，否则下一条没法定位
                if (!com.love.soulmate.soul.SquareComment.backToSquare()) {
                    log("  回不到广场，本轮结束", "warn")
                    return done
                }

                // ⑧ 间隔（和私聊共用节奏）
                if (done < limit) Thread.sleep(GLOBAL_GAP)
            }

            if (done >= limit) break
            checkStop()
            com.love.soulmate.soul.Square.scrollNext()
        }

        log(
            "u$user 同城评论结束：发出 $done / $limit，" +
                    "试了 $tried 条，跳过 $skipped 条",
            "info"
        )
        return done
    }

    /** 是否有一条流程正在跑（防重入） */
    private val runningFlag = java.util.concurrent.atomic.AtomicBoolean(false)

    fun runOnce() {
        // ★ 电量守护（2026-11-28）：低电量时**不开始新的一轮**。
        //
        // 放在防重入判断**之前**、整个流程最外层，原因：
        //   · 先说清「为什么这轮没跑」，而不是被后面的日志淹没；
        //   · 手动点「立即检查」也走这条路 —— 用户要求低电量时点了就跳过、
        //     并在日志里说明原因（"跳过本轮"由 [batteryAllowsRun] 统一写，
        //     那里能带上当前电量和阈值，所以这里不重复记）；
        //   · 监控定时器照常到点调这里（[Monitor] 的定时逻辑一行没改），
        //     只是每次都会在这里被挡下 —— 所以暂停期间仍然能发现电量回来了。
        if (!batteryAllowsRun("本轮")) return

        // ★ 防重入（2026-11-27）
        //
        // 「常驻监控」每 30 秒查一次数据变化；手动点「立即检查」时监控线程还在，
        // 它一看到数据变了就会再起一轮 —— 两条流程同时操作 目标应用，界面必乱。
        // 按钮在运行时会隐藏，但挡不住监控那条路，所以在这里统一挡。
        if (!runningFlag.compareAndSet(false, true)) {
            log("已有流程在运行，这次不重复启动", "warn")
            return
        }
        try {
            runOnceInner()
        } finally {
            runningFlag.set(false)
        }
    }

    private fun runOnceInner() {
        // 重置停止标志（上一轮可能停过）
        stopRequested = false
        // 锁住配置：开始跑之后不允许改（用户要求）
        configLocked = true
        // 把停止检查注入 目标应用Bot，让它内部的扫描循环也能被打断
        SoulBot.stopCheck = { stopRequested }
        // 小红书驱动也要能被打断（扫列表/等页面都是秒级循环）
        com.love.soulmate.xhs.XhsBot.stopCheck = { stopRequested }

        _state.value = _state.value.copy(running = true)
        nightMuteLogged = false
        batteryUnreadableLogged = false
        lastDeletedCount = 0
        val t0 = System.currentTimeMillis()
        try {
            // 锁竖屏：所有坐标都按竖屏量的，一横全失效（用户反馈 2026-11-27）
            com.love.soulmate.core.Env.ensurePortrait()
            moveToBack?.invoke()

            // 等 App 真的退到后台再继续。
            // ★ 踩坑：moveTaskToBack 后 1-2 秒内 mCurrentFocus 会短暂为空，
            //   原来把「空」当「已退出」，接着读当前包名拿到空串，整轮失败
            //   （日志表现为「读不到当前用户空间」）。
            Ui.waitUntilNotForeground(ctx.packageName, 8000)
            // 等焦点彻底稳定
            Ui.waitFocusReady(6000)

            // 只有 目标应用有实现，其他平台先提示，方便后续接入
            val platforms = enabledPlatforms.mapNotNull {
                com.love.soulmate.platform.Platform.byId(it)
            }
            if (platforms.isEmpty()) {
                log("没有选择任何平台", "error")
                return
            }

        // ★ 多账号轮跑（2026-11-27）：一轮自动把 Soul 里所有已登录账号各跑一遍。
        // 分「回复」「开拓」两个阶段按账号轮，见下面的 runReplyStage / runExpandStage。
        val accounts = if (features.allAccounts) {
            com.love.soulmate.soul.Account.readSoulAccounts()
        } else {
            null
        }
        // 本轮开始时的账号（Soul 切换页里带 ✓ 的那个），跑完要切回来
        val originalAccount = accounts?.firstOrNull { it.selected }?.nickname
            ?: com.love.soulmate.soul.Account.lastKnown()
        // 读不到 / 只有一个 → 只跑当前账号（老行为）
        val toRun: List<String> = if (accounts != null && accounts.size > 1) {
            // 原账号排最后跑，跑完就不用再切回来
            accounts.map { it.nickname }.sortedBy { it == originalAccount }
        } else {
            emptyList()
        }

        var total = 0
        var greeted = 0       // 新招呼发出
        var replied = 0       // 回复发出
        var proactive = 0     // 同城私聊发出
        /**
         * 阶段 1（回复）：在当前账号上处理「已经有人在等回复」的事。
         * 返回 [总数, 新招呼, 回复]
         */
        fun runReplyStage(u: Int): IntArray {
            var g = 0; var r = 0
            if (features.greetings) {
                checkStop()
                val x = runGreetings(u)
                g += x
            } else {
                log("u$u 未勾选「新招呼」，跳过", "info")
            }
            // 电量检查在 processSpace / runMatchStage 各自的入口，
            // 这里不重复判：那样一次低电量会在一个回合里刷好几条同样的日志。
            r += processSpace(u)      // 回复（含排在回复后面的灵魂匹配）
            return intArrayOf(g + r, g, r)
        }

        /**
         * 阶段 2（开拓）：在当前账号上主动找新人。
         * 返回 [总数, 同城私聊, 评论]
         */
        fun runExpandStage(u: Int): IntArray {
            var pr = 0; var cm = 0
            if (features.squareProactive && features.proactiveCount > 0) {
                checkStop()
                pr += runProactive(user = u, limit = features.proactiveCount)
            } else {
                log("u$u 未勾选「同城私聊」，跳过", "info")
            }
            if (features.squareComment && features.squareCommentCount > 0) {
                checkStop()
                cm += runSquareComments(user = u, limit = features.squareCommentCount)
            } else if (!features.squareComment) {
                log("u$u 未勾选「同城评论」，跳过", "info")
            }
            return intArrayOf(pr + cm, pr, cm)
        }

        /** 当前用户空间（切换后焦点要重新稳定）；读不到返回 -1 */
        fun currentUserSpace(): Int {
            Ui.waitFocusReady(5000)
            var u = Ui.currentUser()
            if (u < 0) { Ui.waitFocusReady(5000); u = Ui.currentUser() }
            return u
        }

        /**
         * 校验「界面上当前登录的账号」确实就是 [nick]。
         *
         * ★ 必须声明在 [switchToAccount] **之前**：Kotlin 的局部函数不能前向引用。
         *
         * @return true = 确认一致；false = 不一致或读不到（**一律当作不一致**）
         */
        fun verifyCurrentAccount(nick: String): Boolean {
            val target = nick.trim()
            if (target.isBlank()) return false
            // 读两次：Soul 切号后「自己」页会重载，第一次常读到上一个账号
            repeat(2) { i ->
                val cur = try {
                    com.love.soulmate.soul.Account.readCurrent().trim()
                } catch (_: Throwable) {
                    ""
                }
                if (cur == target) {
                    // 读到一致 → 把缓存同步成它（accKey 依赖这个值）
                    com.love.soulmate.soul.Account.setCurrent(cur)
                    _state.value = _state.value.copy(account = cur)
                    if (i > 0) log("  账号归属校验通过（第 ${i + 1} 次读到「$cur」）", "info")
                    return true
                }
                if (i == 0) {
                    log("  账号归属校验：第 1 次读到「$cur」，等页面稳定后重读", "warn")
                    Thread.sleep(3000)
                } else {
                    log("  账号归属校验：第 2 次仍读到「$cur」，不是「$target」", "error")
                }
            }
            return false
        }

        /**
         * 切到指定账号：先恢复页面，失败重试一次。
         * @return 切换成功且读到了用户空间（否则 -1）
         */
        fun switchToAccount(nick: String): Int {
            // 上一个账号可能把 Soul 跑到异常页 / 甚至强杀重启过，
            // 这时直接点切换图标会打不开（实测 11:36 某账号被跳过）
            if (!SoulBot.gotoMain()) {
                log("  页面没恢复到主界面，重新拉起目标应用", "warn")
                com.love.soulmate.core.Shell.run("am start --user 0 -n ${SoulBot.MAIN_ACT}")
                Thread.sleep(6000)
                Ui.waitFocusReady(6000)
            }
            var ok = com.love.soulmate.soul.Account.switchTo(nick)
            if (!ok) {
                log("  第一次切「$nick」失败，恢复页面后重试一次", "warn")
                try {
                    com.love.soulmate.core.Shell.run("am start --user 0 -n ${SoulBot.MAIN_ACT}")
                    Thread.sleep(6000)
                    Ui.waitFocusReady(6000)
                } catch (_: Throwable) {
                }
                ok = com.love.soulmate.soul.Account.switchTo(nick)
            }
            if (!ok) {
                log("  「$nick」切不过去，跳过这个账号", "warn")
                com.love.soulmate.core.ErrorUploader.report(
                    ctx, 2, "多账号轮跑切换失败", "目标账号「$nick」切换失败（已重试一次）",
                )
                return -1
            }

            // ★★★ 账号归属校验（2026-11-28，治重复回复的主因）★★★
            //
            // ── 审计查明的事实 ──
            //   86 条实发回复里 18 条（20.9%）一字不差地重复，全部是
            //   **同一个女生**被「账号A」和「账号B」两个账号各发了一次。
            //   两个账号对同一个 peer 的 chat_msg **逐字相同**，
            //   其中 5 条 `side='her'` 的文本逐字等于我在另一个账号的实发文本
            //   —— 我的发言被读成了「她说的」，上下文彻底污染。
            //
            // ── 机制上的漏洞 ──
            //   `accKey()` 读的是 `Account.lastKnown()`（一个 SharedPreferences 缓存），
            //   而 `readChat` / `send` 作用在**当前前台界面**上。
            //   两者之间原来没有任何一致性校验 —— 切号慢半拍、切号失败、
            //   或者 Soul 自己弹回了上一个账号，就会出现
            //   「界面是 B 账号、落库记到 A 账号」。
            //
            // ── 现在怎么做 ──
            //   1. `Account.switchTo` 内部已经读过一次「自己」页昵称做校验，
            //      这里**再独立读一次**（不信上一次的结论，界面可能又变了）
            //   2. 读到空（读不到）→ 与目标名比较，不一致就跳过这个账号
            //   3. 读到别的名字 → 跳过这个账号，并记日志 + 上报
            //   4. 只有读到**恰好等于目标名**才继续跑这个账号的阶段
            //   代价是每个账号多 5-8 秒（一次「自己」页跳转 + dump），
            //   但换来「不会把 A 账号的会话写到 B 账号名下」，值得。
            val verified = verifyCurrentAccount(nick)
            if (!verified) {
                log(
                    "  ⚠ 账号归属校验失败：期望「$nick」，界面读到「${
                        runCatching { com.love.soulmate.soul.Account.readCurrent() }.getOrNull()
                            ?: ""
                    }」—— 跳过这个账号本轮，不写入任何数据",
                    "error"
                )
                com.love.soulmate.core.ErrorUploader.report(
                    ctx, 2, "账号归属校验失败",
                    "切到「$nick」后界面上的昵称对不上（可能切号没完成 / Soul 弹回了上个账号）。" +
                        "本轮跳过这个账号，避免把数据记到错误的账号名下。",
                )
                return -1
            }

            val u = currentUserSpace()
            if (u < 0) log("  「$nick」读不到用户空间，跳过", "error")
            return u
        }

            // ★ 青藤村口评论（Q3，2026-11-27）：和 Soul / 小红书并列的独立阶段。
            //
            // ── 为什么放在平台循环**外面** ──
            //   青藤没有「用户空间 / 多账号 / 奇遇铃 / 新招呼 / 灵魂匹配」这些 Soul 概念，
            //   硬塞进 Soul 的阶段函数里只会到处 if；三个阶段各有自己的导航
            //   （IvyBot 刻意不实现 ChatPlatform）。所以它们在循环之前单独跑，
            //   循环里再给 qingteng 一句 `continue`（它没有驱动）。
            //
            // ── 入口是两个条件的与 ──
            //   · `ivyPlatformEnabled()` —— 平台上勾了青藤没有（2026-11-29 卡片放行后
            //     才可能为假，见该函数的注释）
            //   · `features.ivyComment`  —— 这个阶段本身开没开（默认 false，
            //     和「小红书回复」同一个套路：不勾就一行都不跑）
            //
            // ── 约束都在 runIvyComments 里面，一字未改 ──
            //   · 开关 features.ivyComment
            //   · 夜间不发（canSendNow）
            //   · 每日配额 features.ivyCommentDaily（ivy_quota 计数）
            //   · 「已评论过的人」去重（Db.send_log 里 account=ivy|<账号>）
            //   · 本轮 seen 去重 + 列表/主页过滤
            if (ivyPlatformEnabled() && features.ivyComment) {
                checkStop()
                log("── 青藤村口评论阶段 ──", "info")
                val n = try {
                    ivyEngine.runComments()
                } catch (s: StopSignal) {
                    throw s
                } catch (t: Throwable) {
                    log("青藤阶段异常：${t.javaClass.simpleName} ${t.message}", "error")
                    com.love.soulmate.core.ErrorUploader.report(
                        ctx, 1, "青藤阶段异常 ${t.javaClass.simpleName}",
                        (t.message ?: "") + "\n" + t.stackTraceToString().take(1000),
                    )
                    0
                }
                total += n
                log("── 青藤村口评论阶段完成：评论 $n 条 ──", "info")
            } else {
                log("青藤：平台未勾选或未开「村口评论」，跳过", "info")
            }

            // ★ 青藤私信入站 dry-run（2026-11-28）：**只读、不发送**的验证阶段。
            //
            // ── 为什么排在村口评论之后、清理喜欢之前 ──
            //   它在语义上比清理喜欢「轻」（不改变任何状态，只是读几页 dump），
            //   而且和评论同样是「读青藤的界面」，两个阶段连着跑时都在消息/村口
            //   这一片页面里，少一次来回跳。清理喜欢要独占地长按 + 滑动，放在最后。
            //
            // ── 为什么不累加到 total ──
            //   `total` 是「本轮发出去了几条」。本阶段**没有发送能力**，
            //   函数恒返回 0（见 runIvyInboundDryRun 的 KDoc），这里也就不写 total += n，
            //   免得将来有人把返回值改成非 0 时静默污染发送计数。
            //
            // ── 异常口径 ──
            //   和上面几个青藤阶段一致：只放行 StopSignal，其余记日志、继续往下跑
            //   （一个只读阶段出了问题不该让「清理喜欢」这类后续阶段一起停摆）。
            if (ivyPlatformEnabled() && features.ivyInboundDryRun) {
                checkStop()
                log("── 青藤私信 dry-run 阶段 ──", "info")
                try {
                    ivyEngine.runInboundDryRun()
                } catch (s: StopSignal) {
                    throw s
                } catch (t: Throwable) {
                    // ★ 同 runIvyInboundDryRun 的 catch：只打类型，不打 message
                    log("青藤私信阶段异常：${t.javaClass.simpleName}", "error")
                }
                log("── 青藤私信 dry-run 阶段完成 ──", "info")
            } else if (features.ivyInboundDryRun) {
                log("青藤：平台未勾选，跳过私信 dry-run", "info")
            }

            // ★ 青藤清理喜欢列表（2026-11-28）：和村口评论**相邻但独立**的另一个阶段。
            //
            // ── 为什么排在村口评论之后 ──
            //   评论是「对外发言」，先做；清理喜欢列表只是本地列表维护，
            //   晚一点没有时效性损失。而且清理必须独占屏幕（长按 + 滑动），
            //   放在同一轮的后半段，前面那些阶段都已经把青藤退干净了。
            //
            // ── 为什么也放在平台循环外面 ──
            //   同村口评论：青藤没有 ChatPlatform 驱动，进不了 `for (p in platforms)`。
            //   入口同样要过 `ivyPlatformEnabled()`（平台没勾就不该被拉起来）。
            //
            // ── 两件事互不依赖 ──
            //   只勾评论不勾清理 → 这段直接跳过；只勾清理不勾评论 → 上面那段跳过。
            //   两个都勾 → 一轮里先评论再清理。
            if (ivyPlatformEnabled() && features.ivyCleanLikes) {
                checkStop()
                val n = try {
                    ivyEngine.runCleanLikes()
                } catch (s: StopSignal) {
                    throw s
                } catch (t: Throwable) {
                    log("青藤清理喜欢阶段异常：${t.javaClass.simpleName} ${t.message}", "error")
                    com.love.soulmate.core.ErrorUploader.report(
                        ctx, 1, "青藤清理喜欢异常 ${t.javaClass.simpleName}",
                        (t.message ?: "") + "\n" + t.stackTraceToString().take(1000),
                    )
                    0
                }
                log("── 青藤清理喜欢列表阶段完成：取消 $n 人 ──", "info")
            } else {
                log("青藤：平台未勾选或未开「清理喜欢列表」，跳过", "info")
            }

            for (p in platforms) {
                if (!p.implemented) {
                    log("${p.label}：尚未接入（${p.note}）", "warn")
                    continue
                }

                // ★ 小红书（2026-11-27 新增）：独立的一段，不复用 Soul 那条流程。
                //
                // 为什么不分进 runReplyStage：
                //   小红书没有「用户空间 / 多账号切换 / 奇遇铃 / 新招呼 /
                //   灵魂匹配 / 同城私聊」这些概念，硬塞进 Soul 的阶段函数里
                //   会到处 if，而且那些步骤一来就报「未勾选」刷日志。
                if (p.id == "xiaohongshu") {
                    checkStop()
                    log("── 小红书回复阶段 ──", "info")
                    val n = try {
                        runXhsReplies()
                    } catch (s: StopSignal) {
                        throw s
                    } catch (t: Throwable) {
                        log("小红书阶段异常：${t.javaClass.simpleName} ${t.message}", "error")
                        com.love.soulmate.core.ErrorUploader.report(
                            ctx, 1, "小红书阶段异常 ${t.javaClass.simpleName}",
                            (t.message ?: "") + "\n" + t.stackTraceToString().take(1000),
                        )
                        0
                    }
                    total += n
                    replied += n
                    log("── 小红书阶段完成：回复 $n 条 ──", "info")
                    continue
                }

                // ★ 青藤（2026-11-29）：它**不走平台循环**。
                //
                //   三个阶段（评论 / 私信 dry-run / 清理喜欢）在上面、
                //   在循环之前就跑完了，入口是 `ivyPlatformEnabled() && features.ivyX`。
                //   IvyBot 刻意不实现 ChatPlatform，也没有「用户空间 / 多账号」概念，
                //   走到这里只剩一句「驱动未实现」的噪音日志 —— 提前跳过。
                if (p.id == "qingteng") {
                    continue
                }

                if (p.id != "soul") {
                    log("${p.label}：驱动未实现，跳过", "warn")
                    continue
                }

                // ★ 多账号轮跑（2026-11-27 改成按阶段轮，用户要求：
                //   「一个账号回复完本次全部会话换另一个账号」）
                //
                // 两遍：
                //   第 1 遍（回复）：A 的新招呼+回复 → B 的新招呼+回复
                //   第 2 遍（开拓）：A 的同城私聊+评论 → B 的同城私聊+评论
                // 原账号在两遍里都排最后，跑完停在原账号。
                // 这样两个号的「有人在等回复」都最先处理完，不会被同城私聊拖到后面。
                if (toRun.isNotEmpty()) {
                    log("多账号轮跑：共 ${toRun.size} 个账号（${toRun.joinToString("、")}）· 先全部回复，再开拓", "info")
                    var r1 = 0; var g1 = 0
                    // ── 第 1 遍：回复 ──
                    for (nick in toRun) {
                        checkStop()
                        // ★ 电量守护：先判再切账号，避免「切过去了才发现不该跑」
                        if (!batteryAllowsRun("「$nick」回复阶段")) break
                        val u = switchToAccount(nick)
                        if (u < 0) continue
                        log("── 「$nick」回复阶段 ──", "info")
                        val c = runReplyStage(u)
                        total += c[0]; greeted += c[1]; replied += c[2]; r1 += c[2]; g1 += c[1]
                        log("── 「$nick」回复阶段完成：回复 ${c[2]} · 新招呼 ${c[1]} ──", "info")
                    }
                    log("所有账号回复阶段完成：共回复 $r1 · 新招呼 $g1", "info")
                    // ── 第 2 遍：开拓 ──
                    for (nick in toRun) {
                        checkStop()
                        // ★ 电量守护：同上，切账号之前先判
                        if (!batteryAllowsRun("「$nick」开拓阶段")) break
                        val u = switchToAccount(nick)
                        if (u < 0) continue
                        log("── 「$nick」开拓阶段 ──", "info")
                        val c = runExpandStage(u)
                        total += c[0]; proactive += c[1]
                        log("── 「$nick」开拓阶段完成：同城私聊 ${c[1]} · 评论 ${c[2]} ──", "info")
                    }
                    log("多账号轮跑结束，停在「${com.love.soulmate.soul.Account.lastKnown()}」", "info")
                } else {
                    // 老行为：只跑当前账号
                    val u = currentUserSpace()
                    if (u < 0) {
                        log("读不到当前用户空间（焦点未稳定）", "error")
                    } else {
                        val a = runReplyStage(u)
                        val b = runExpandStage(u)
                        total += a[0] + b[0]; greeted += a[1]; replied += a[2]; proactive += b[1]
                    }
                }
            }

            val mins = ((System.currentTimeMillis() - t0) / 60000L).coerceAtLeast(0)
            log(
                "本轮完成 · 用时 $mins 分钟 · 回复 $replied · 新招呼 $greeted · " +
                        "同城私聊 $proactive · 删除 $lastDeletedCount",
                "info"
            )
            val now = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                .format(java.util.Date())
            _state.value = _state.value.copy(lastRun = now)
            if (total == 0) {
                log("本轮没有可回的消息", "info")
            }
        } catch (s: StopSignal) {
            // ★ 2026-11-28：区分「用户按停止」与「某层自动停下」。
            //   两者都靠同一个异常类型传播（导航层等 40 多处 catch/rethrow 一行没改），
            //   只有这里按 reason 分岔措辞 —— 用户看到「已按你的要求停止」时
            //   确实是自己在按；自动停下会明确写出原因码，便于排查。
            //   reason 只允许是固定枚举 code（见 IvyThreadNavigator.Reason），不含原文。
            if (s.reason.isNullOrBlank()) {
                log("已按你的要求停止", "warn")
            } else {
                log("自动停止：${s.reason}", "warn")
            }
        } catch (t: Throwable) {
            log("异常：${t.javaClass.simpleName} ${t.message ?: ""}", "error")
            com.love.soulmate.core.ErrorUploader.report(
                ctx, 1,
                "运行异常 ${t.javaClass.simpleName}",
                (t.message ?: "") + "\n" + t.stackTraceToString().take(1200),
                force = true,
            )
        } finally {
            stopRequested = false
            configLocked = false
            _state.value = _state.value.copy(running = false, phase = "idle", pending = 0)
            bringToFront?.invoke()
        }
    }

    // ---------- 阶段引擎的注入面（波 1，2026-11-29） ----------

    /**
     * 青藤阶段引擎拿到的能力集合。
     *
     * 用匿名对象而不是让 Orchestrator 直接实现接口：见 `engine/StageContext.kt` 的说明。
     * 每个 override 都是**一行转发**到现有私有成员，语义与搬走前完全一致。
     */
    private val stageCtx: StageContext = object : StageContext {
        override val appContext: Context get() = this@Orchestrator.ctx
        override val features: Features get() = this@Orchestrator.features
        override fun stageLog(text: String, level: String) = this@Orchestrator.log(text, level)
        override fun stopRequested(): Boolean = this@Orchestrator.stopRequested
        override fun checkStop() = this@Orchestrator.checkStop()
        override fun setPhase(phase: String) {
            _state.value = _state.value.copy(phase = phase)
        }
        override fun accountKey(): String = this@Orchestrator.accKey()
        override fun todayKey(): String = this@Orchestrator.todayKey()
        override fun checkRate(user: Int, name: String): String? =
            this@Orchestrator.checkRate(user, name)
        override fun recordSend(user: Int, name: String) = this@Orchestrator.recordSend(user, name)
        override fun recordSentText(peer: String, text: String) =
            this@Orchestrator.recordSentText(peer, text)
        override fun recentSentForLint(): List<com.love.soulmate.llm.VoiceLint.SentRecord> =
            this@Orchestrator.recentSentForLint()
        override fun dupReasonOrNull(
            peer: String,
            text: String,
            recent: List<com.love.soulmate.llm.VoiceLint.SentRecord>,
        ): String? = this@Orchestrator.dupReasonOrNull(peer, text, recent)
        override fun globalGapMs(): Long = GLOBAL_GAP
        override fun batteryAllowsRun(where: String): Boolean =
            this@Orchestrator.batteryAllowsRun(where)
        override fun canSendNow(): Boolean = this@Orchestrator.canSendNow()
        override fun moveToBackNow() {
            moveToBack?.invoke()
        }
    }

    /** 青藤阶段引擎（懒加载，避免 Orchestrator 构造期就去碰 Context/SharedPreferences） */
    private val ivyEngine: com.love.soulmate.ivy.IvyEngine by lazy {
        com.love.soulmate.ivy.IvyEngine(stageCtx)
    }
}
