package com.love.soulmate.core

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * 本地数据库（SQLite）：把以前散落在 5 个 JSON 文件里的东西统一进来。
 *
 * ── 用户需求（2026-11-25）──
 * 「你能自己保存一份聊天记录吗? 这样每次回复或者发起灵魂匹配聊天的时候就记录一份。
 *   然后回复的时候就不会需要再去读一份聊天记录，而是通过自己的聊天记录和最新的消息回复了
 *   (避免记忆缺失或者回复不完整)。最好就也搞一个自己的数据库，
 *   之前的所有需要记录的内容就保存在这个数据库中」
 *
 * ── 为什么必须改（原方案的硬伤）──
 * 原来每次回复都要 `readChat()` 重新 dump 屏幕，只拿到**当前可见的几条消息**。
 * 长对话早滚出屏幕的内容完全丢失 → 模型缺上下文 → 回复重复/跑题/接不上。
 *
 * 现在：每次进对话都 upsert 进库，库里是**完整历史**；
 * 回复时以库里的历史为主，屏幕只用来补「最新几条」。
 *
 * ── 表结构 ──
 *
 *   chat_msg      聊天记录（核心）
 *     account     账号（某账号/另一账号…）
 *     peer        对方昵称
 *     side        me / her
 *     text        消息内容
 *     msg_key     去重键 = side + 归一化文本（同一句话不重复入库）
 *     created_at  首次入库时间
 *
 *   person        人物档案（IP、签名、匹配度、星球…）
 *     account, name, ip, signature, planet, match_rate, days, updated_at
 *
 *   sent          我发出的消息（判断「她回没回」用）
 *     account, name, text, at
 *
 *   skipped       判定跳过的（★ 新增过期时间，解决永久跳过问题）
 *     account, name, preview, at
 *
 *   send_log      发送节奏记录（限流用）
 *     account, name, at
 *
 *   sent_text     ★ 新增（2026-11-28）：我发出去的**文本**索引，全账号可查
 *     account, peer, text, norm, at
 *     用途：发送前查重（同 peer 7 天内相同/相似；24h 内一字不差发给 ≥3 人的防群发）。
 *     `sent` 表一个 peer 只留最后一句，且按账号分区，
 *     做不了「跨账号查我发过什么」——审计里 20.9% 的重复正是这么漏掉的。
 *
 * ── 为什么用 msg_key 去重 ──
 * 屏幕 dump 每次都会把当前可见消息全读一遍，同一句话会反复出现。
 * 用 (account, peer, side, 归一化文本) 做唯一键，重复就忽略。
 * 归一化 = 去掉空白、去掉尾部标点，避免「你好」和「你好。」算两条。
 *
 * ── 为什么不用 Room ──
 * 项目没引 Room/KSP，加进去要改构建链，风险大。
 * 直接 SQLiteOpenHelper 够用，表结构简单，没有任何 ORM 需求。
 */
object Db {

    private const val DB_NAME = "soulmate.db"

    /**
     * 库版本。
     *
     * ★ 2（2026-11-28）：新增 `sent_text` 表（全账号已发文本索引）。
     *   用 [onUpgrade] 的增量分支加表，**不再整库重建** ——
     *   原来 onUpgrade 是「DROP 全部再 onCreate」，一次版本号变化就把
     *   用户几周的聊天记录全清空，代价太大。
     */
    private const val DB_VERSION = 2

    private var helper: Helper? = null

    /** 聊天记录一条 */
    data class Msg(
        val peer: String,
        val side: String,      // me / her
        val text: String,
        val at: Long,
    )

    /** 人物档案 */
    data class Person(
        val name: String,
        val ip: String = "",
        val signature: String = "",
        val planet: String = "",
        val matchRate: String = "",
        val days: String = "",
        val updatedAt: Long = 0,
    )

    /** 我发出去的一条文本（查重用） */
    data class SentText(
        val account: String,
        val peer: String,
        val text: String,
        val norm: String,
        val at: Long,
    )

    private class Helper(ctx: Context) : SQLiteOpenHelper(
        ctx.applicationContext, DB_NAME, null, DB_VERSION
    ) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE chat_msg (
                  id INTEGER PRIMARY KEY AUTOINCREMENT,
                  account TEXT NOT NULL,
                  peer TEXT NOT NULL,
                  side TEXT NOT NULL,
                  text TEXT NOT NULL,
                  msg_key TEXT NOT NULL,
                  created_at INTEGER NOT NULL,
                  UNIQUE(account, peer, msg_key)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX idx_msg_peer ON chat_msg(account, peer, id)")

            db.execSQL(
                """
                CREATE TABLE person (
                  account TEXT NOT NULL,
                  name TEXT NOT NULL,
                  ip TEXT,
                  signature TEXT,
                  planet TEXT,
                  match_rate TEXT,
                  days TEXT,
                  updated_at INTEGER,
                  PRIMARY KEY(account, name)
                )
                """.trimIndent()
            )

            db.execSQL(
                """
                CREATE TABLE sent (
                  account TEXT NOT NULL,
                  name TEXT NOT NULL,
                  text TEXT NOT NULL,
                  at INTEGER NOT NULL,
                  PRIMARY KEY(account, name)
                )
                """.trimIndent()
            )

            db.execSQL(
                """
                CREATE TABLE skipped (
                  account TEXT NOT NULL,
                  name TEXT NOT NULL,
                  preview TEXT NOT NULL,
                  at INTEGER NOT NULL,
                  PRIMARY KEY(account, name)
                )
                """.trimIndent()
            )

            db.execSQL(
                """
                CREATE TABLE send_log (
                  id INTEGER PRIMARY KEY AUTOINCREMENT,
                  account TEXT NOT NULL,
                  name TEXT NOT NULL,
                  at INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX idx_log_at ON send_log(account, at)")

            createSentText(db)
        }

        /**
         * 「我发过的文本」索引表（2026-11-28）。
         *
         * ── 为什么不用 send_log 加列 ──
         *   send_log 的语义是「发送节奏」（限流统计），主键自增、没有文本，
         *   而且它按账号查询。查重需要的是「**跨账号**、按时间窗口、按归一化文本」，
         *   两者查询模式相反，塞进一张表会让限流那条路径也跟着变慢。
         *
         * ── 为什么单独存 norm ──
         *   SQLite 里没法做「编辑距离」，精确查重必须在 SQL 里做（走索引），
         *   相似度判定才在 Kotlin 里做。norm 就是「去空白去标点」后的文本，
         *   精确匹配查它；模糊匹配靠 [Db.recentSentTexts] 把窗口内的行读出来算。
         */
        private fun createSentText(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS sent_text (
                  id INTEGER PRIMARY KEY AUTOINCREMENT,
                  account TEXT NOT NULL,
                  peer TEXT NOT NULL,
                  text TEXT NOT NULL,
                  norm TEXT NOT NULL,
                  at INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_senttext_at ON sent_text(at)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_senttext_norm ON sent_text(norm)")
        }

        override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
            // ★ 2026-11-28：改成**增量**升级。
            //
            // 原来这里是无条件 DROP 全部表再 onCreate —— 只要版本号一动，
            // 用户几周的聊天记录、人设素材、跳过记录全没。而 v2 只是加一张表，
            // 完全没必要付这个代价。
            //
            // 真正的「结构变了、旧数据不可用」的情况，仍然走最后那条重建分支
            //（只在 old < 1 这种极端未知状态触发）。
            if (old < 2) {
                try {
                    createSentText(db)
                } catch (_: Throwable) {
                }
            }
            if (old < 1) {
                // 未知的老版本：结构对不上，重建
                db.execSQL("DROP TABLE IF EXISTS chat_msg")
                db.execSQL("DROP TABLE IF EXISTS person")
                db.execSQL("DROP TABLE IF EXISTS sent")
                db.execSQL("DROP TABLE IF EXISTS skipped")
                db.execSQL("DROP TABLE IF EXISTS send_log")
                db.execSQL("DROP TABLE IF EXISTS sent_text")
                onCreate(db)
            }
        }
    }

    fun init(ctx: Context) {
        if (helper == null) helper = Helper(ctx)
    }

    private fun db(): SQLiteDatabase? = try {
        helper?.writableDatabase
    } catch (_: Throwable) {
        null
    }

    /** 归一化：去空白、去尾部标点，用作去重键 */
    private fun norm(s: String): String =
        s.replace(Regex("""\s+"""), "").trimEnd('.', '…', '。', '!', '！', '?', '？')

    // ───────────── 聊天记录 ─────────────

    /**
     * 把一次对话的消息批量入库（重复的自动忽略）。
     *
     * @return 新增了几条
     */
    fun saveMessages(account: String, peer: String, msgs: List<Msg>): Int {
        val d = db() ?: return 0
        if (account.isBlank() || peer.isBlank() || msgs.isEmpty()) return 0
        var added = 0
        val now = System.currentTimeMillis()
        try {
            d.beginTransaction()
            for (m in msgs) {
                val t = m.text.trim()
                if (t.isBlank()) continue
                val key = m.side + "|" + norm(t)
                val cv = ContentValues().apply {
                    put("account", account)
                    put("peer", peer)
                    put("side", m.side)
                    put("text", t)
                    put("msg_key", key)
                    put("created_at", now)
                }
                val id = d.insertWithOnConflict(
                    "chat_msg", null, cv, SQLiteDatabase.CONFLICT_IGNORE
                )
                if (id > 0) added++
            }
            d.setTransactionSuccessful()
        } catch (_: Throwable) {
        } finally {
            try {
                d.endTransaction()
            } catch (_: Throwable) {
            }
        }
        return added
    }

    /**
     * 读某个人的完整聊天记录（按入库顺序 = 屏幕顺序，旧→新）。
     *
     * ★ 2026-11-28：`created_at` 现在带上去了（`Msg.ts`）。
     *   提示词里要给每条历史标「大致时间」，模型才知道哪句是刚才说的、
     *   哪句是隔了两天的。注意它是**入库时间**，不是消息真实时间
     *   （`saveMessages` 统一写 `System.currentTimeMillis()`）——
     *   同一批入库的消息 ts 会一样，所以提示词里只用来标「今天/昨天/更早」。
     *
     * @param limit 最多取最近 N 条（给模型看的上下文别太长）
     */
    fun readMessages(account: String, peer: String, limit: Int = 40): List<Msg> {
        val d = db() ?: return emptyList()
        val out = ArrayList<Msg>()
        try {
            d.rawQuery(
                """
                SELECT side, text, created_at FROM chat_msg
                WHERE account = ? AND peer = ?
                ORDER BY id DESC LIMIT ?
                """.trimIndent(),
                arrayOf(account, peer, limit.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(Msg(peer, c.getString(0), c.getString(1), c.getLong(2)))
                }
            }
        } catch (_: Throwable) {
        }
        // 查出来是倒序，翻回来
        out.reverse()
        return out
    }

    /**
     * 读某个 peer 在**所有账号**下的聊天记录（按入库顺序，旧→新）。
     *
     * ── 为什么需要（2026-11-28）──
     *   审计发现「同一段对话被记到两个账号名下」：账号A 和 账号B 对同一个
     *   女生的 `chat_msg` 前缀逐字相同，还有 5 条 `side='her'` 的文本
     *   逐字等于我在另一个账号的实发文本 —— 上下文被严重污染。
     *
     *   做账号归属校验之后这类污染会大幅减少，但**历史脏数据还在库里**。
     *   给模型看上下文时用这个函数做一次「同一句话只出现一次」的去重，
     *   比让模型看两份重复对话要好。
     *
     * ★ 它返回的是「合并视图」，`side` 字段仍然保留（是谁说的没变），
     *   只是同一条消息不会因为挂在不同账号下而重复出现。
     */
    fun readMessagesAcrossAccounts(peer: String, limit: Int = 60): List<Msg> {
        val d = db() ?: return emptyList()
        val out = ArrayList<Msg>()
        try {
            d.rawQuery(
                """
                SELECT side, text, created_at FROM chat_msg
                WHERE peer = ?
                ORDER BY id DESC LIMIT ?
                """.trimIndent(),
                arrayOf(peer, (limit * 3).toString())
            ).use { c ->
                val seen = HashSet<String>()
                while (c.moveToNext() && out.size < limit) {
                    // ★ 去重键**不带账号**：审计里两个账号对同一 peer 的 chat_msg
                    //   前缀逐字相同（同一条消息挂了两份），带账号做键就等于没去重。
                    //   代价是「同一个人真的说了两次一模一样的话」会被合成一条 ——
                    //   对生成回复的影响可以忽略（少一句重复的话，不会误导语境）。
                    val key = c.getString(0) + "|" + norm(c.getString(1) ?: "")
                    if (!seen.add(key)) continue
                    out.add(Msg(peer, c.getString(0), c.getString(1), c.getLong(2)))
                }
            }
        } catch (_: Throwable) {
        }
        out.reverse()
        return out
    }

    /** 某人有多少条记录 */
    fun messageCount(account: String, peer: String): Int {
        val d = db() ?: return 0
        try {
            d.rawQuery(
                "SELECT COUNT(*) FROM chat_msg WHERE account = ? AND peer = ?",
                arrayOf(account, peer)
            ).use { c ->
                if (c.moveToFirst()) return c.getInt(0)
            }
        } catch (_: Throwable) {
        }
        return 0
    }

    // ───────────── 人物档案 ─────────────

    fun savePerson(account: String, p: Person) {
        val d = db() ?: return
        if (account.isBlank() || p.name.isBlank()) return
        try {
            val cv = ContentValues().apply {
                put("account", account)
                put("name", p.name)
                put("ip", p.ip)
                put("signature", p.signature)
                put("planet", p.planet)
                put("match_rate", p.matchRate)
                put("days", p.days)
                put("updated_at", System.currentTimeMillis())
            }
            d.insertWithOnConflict(
                "person", null, cv, SQLiteDatabase.CONFLICT_REPLACE
            )
        } catch (_: Throwable) {
        }
    }

    fun getPerson(account: String, name: String): Person? {
        val d = db() ?: return null
        try {
            d.rawQuery(
                "SELECT ip, signature, planet, match_rate, days, updated_at " +
                        "FROM person WHERE account = ? AND name = ?",
                arrayOf(account, name)
            ).use { c ->
                if (c.moveToFirst()) {
                    return Person(
                        name = name,
                        ip = c.getString(0) ?: "",
                        signature = c.getString(1) ?: "",
                        planet = c.getString(2) ?: "",
                        matchRate = c.getString(3) ?: "",
                        days = c.getString(4) ?: "",
                        updatedAt = c.getLong(5),
                    )
                }
            }
        } catch (_: Throwable) {
        }
        return null
    }

    /**
     * 读最近 [days] 天内、**所有账号**发过的文本（查重用）。
     *
     * ── 为什么是「所有账号」──
     *   审计查明的重复主因是「同一段对话被两个账号各存一份、各生成一次」，
     *   18/86 条逐字重复 **全部发生在这两个账号之间**。如果查重只查当前账号，
     *   这些一条都拦不住。
     *
     *   ★ 第三轮（2026-11-28）：同一份数据同时供 R16 的两个判定用 ——
     *   同一个人 7 天内相同/相似、跨人 24 小时内一字不差发给 ≥3 人（防群发）。
     *   所以窗口仍取 7 天（覆盖两个判定里更大的那个），跨人的 24h 窗口由 VoiceLint 按 at 过滤。
     *
     * @param days 窗口（天）
     * @param limit 最多取多少条（按时间倒序）
     */
    fun recentSentTexts(days: Int = 7, limit: Int = 400): List<SentText> {
        val d = db() ?: return emptyList()
        val out = ArrayList<SentText>()
        val cutoff = System.currentTimeMillis() - days.coerceAtLeast(1).toLong() * 24 * 3600_000
        try {
            d.rawQuery(
                """
                SELECT account, peer, text, norm, at FROM sent_text
                WHERE at >= CAST(? AS INTEGER)
                ORDER BY at DESC LIMIT ?
                """.trimIndent(),
                // ★ 必须 CAST（INTEGER 和 TEXT 比较时 SQLite 的规则会让条件恒真/恒假，
                //   chat_msg 那边踩过一模一样的坑，见 purgeStalePeople 的注释）
                arrayOf(cutoff.toString(), limit.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        SentText(
                            account = c.getString(0) ?: "",
                            peer = c.getString(1) ?: "",
                            text = c.getString(2) ?: "",
                            norm = c.getString(3) ?: "",
                            at = c.getLong(4),
                        )
                    )
                }
            }
        } catch (_: Throwable) {
        }
        return out
    }

    /**
     * 记一条「我发出去的文本」。
     *
     * ★ 发送成功后调用（不管走的是 Soul / 小红书 / 青藤）。
     *   刻意**不做去重插入**：同一句话在两个时间点各发一次，
     *   查重时需要看到两次记录（time window 判定依赖 at）。
     */
    fun saveSentText(
        account: String,
        peer: String,
        text: String,
        at: Long = System.currentTimeMillis(),
    ) {
        val d = db() ?: return
        val t = text.trim()
        if (t.isBlank()) return
        try {
            val cv = ContentValues().apply {
                put("account", account)
                put("peer", peer)
                put("text", t)
                put("norm", norm(t))
                put("at", at)
            }
            d.insert("sent_text", null, cv)
        } catch (_: Throwable) {
        }
    }

    /** 清掉 [days] 天之前的文本索引（跟着 cleanupOldSent 一起做） */
    fun purgeSentTextBefore(days: Int): Int {
        if (days <= 0) return 0
        val d = db() ?: return 0
        val cutoff = System.currentTimeMillis() - days.toLong() * 24 * 3600_000
        return try {
            d.delete("sent_text", "at < CAST(? AS INTEGER)", arrayOf(cutoff.toString()))
        } catch (_: Throwable) {
            0
        }
    }

    // ───────────── 我发过的消息 ─────────────

    fun saveSent(account: String, name: String, text: String, at: Long = System.currentTimeMillis()) {
        val d = db() ?: return
        try {
            val cv = ContentValues().apply {
                put("account", account)
                put("name", name)
                put("text", text.trim())
                put("at", at)
            }
            d.insertWithOnConflict("sent", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        } catch (_: Throwable) {
        }
    }

    fun getAllSent(account: String): Map<String, Pair<String, Long>> {
        val d = db() ?: return emptyMap()
        val m = HashMap<String, Pair<String, Long>>()
        try {
            d.rawQuery(
                "SELECT name, text, at FROM sent WHERE account = ?",
                arrayOf(account)
            ).use { c ->
                while (c.moveToNext()) {
                    m[c.getString(0)] = (c.getString(1) ?: "") to c.getLong(2)
                }
            }
        } catch (_: Throwable) {
        }
        return m
    }

    fun deleteSentBefore(account: String, cutoff: Long) {
        val d = db() ?: return
        try {
            // 必须 CAST（INTEGER < TEXT 恒真，会误删全部）
            d.delete("sent", "account = ? AND at < CAST(? AS INTEGER)",
                arrayOf(account, cutoff.toString()))
        } catch (_: Throwable) {
        }
    }

    // ───────────── 跳过的会话（带过期）─────────────

    /**
     * 记下「这次判定跳过」。
     *
     * ★ 关键改进（2026-11-25）：
     * 原来 skips 是永久的 —— 她预览文字不变就永远不再处理。
     * 实测误判过：「挺好」「[抠鼻]」都被写进 skips 后彻底死掉。
     *
     * 现在带 at 时间戳，读的时候只看 TTL 内的。
     */
    fun saveSkipped(account: String, name: String, preview: String) {
        val d = db() ?: return
        try {
            val cv = ContentValues().apply {
                put("account", account)
                put("name", name)
                put("preview", preview.trim())
                put("at", System.currentTimeMillis())
            }
            d.insertWithOnConflict("skipped", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        } catch (_: Throwable) {
        }
    }

    /**
     * 读「还在有效期内」的跳过记录。
     *
     * @param ttlMs 有效期，默认 24 小时。超过就从表里删掉，让这条会话重新参与判断。
     */
    fun getActiveSkipped(account: String, ttlMs: Long = 24 * 3600_000L): Map<String, String> {
        val d = db() ?: return emptyMap()
        val m = HashMap<String, String>()
        val cutoff = System.currentTimeMillis() - ttlMs
        try {
            // 先清过期的
            // 必须 CAST（INTEGER < TEXT 恒真，会误删全部）
            d.delete("skipped", "account = ? AND at < CAST(? AS INTEGER)",
                arrayOf(account, cutoff.toString()))
            d.rawQuery(
                "SELECT name, preview FROM skipped WHERE account = ?",
                arrayOf(account)
            ).use { c ->
                while (c.moveToNext()) {
                    m[c.getString(0)] = c.getString(1) ?: ""
                }
            }
        } catch (_: Throwable) {
        }
        return m
    }

    // ───────────── 发送节奏 ─────────────

    fun logSend(account: String, name: String) {
        val d = db() ?: return
        try {
            val cv = ContentValues().apply {
                put("account", account)
                put("name", name)
                put("at", System.currentTimeMillis())
            }
            d.insert("send_log", null, cv)
        } catch (_: Throwable) {
        }
    }

    /** 读发送记录（限流用）：返回 [(name, at)] */
    fun getSendLog(account: String): List<Pair<String, Long>> {
        val d = db() ?: return emptyList()
        val out = ArrayList<Pair<String, Long>>()
        try {
            d.rawQuery(
                "SELECT name, at FROM send_log WHERE account = ? ORDER BY at",
                arrayOf(account)
            ).use { c ->
                while (c.moveToNext()) {
                    out.add((c.getString(0) ?: "") to c.getLong(1))
                }
            }
        } catch (_: Throwable) {
        }
        return out
    }

    /**
     * 清理「超过 N 天没聊」的人的聊天记录。
     *
     * ── 用户需求（2026-11-26）──
     * 「如果超过n天没聊的用户聊天就要从数据库删除了」
     *
     * ── 判断依据 ──
     * 用 chat_msg 表里该 peer 的**最后一条记录时间**（max(created_at)）。
     * 超过 [days] 天没有任何新消息 → 视为「没聊了」，整条记录清掉。
     *
     * ── 为什么按 peer 整体删 ──
     * 只删部分消息会留下半截对话，模型读到的上下文断头断尾反而更差。
     * 要么完整保留，要么整条清掉。
     *
     * ── 同时清理 ──
     * · chat_msg  该 peer 的全部消息
     * · person    该 peer 的人物档案（IP/星球等，人都不聊了留着没意义）
     *
     * @param days 超过多少天算「没聊」。<=0 表示不清理
     * @return 清掉了几个人
     */
    fun purgeStalePeople(account: String, days: Int): Int {
        if (days <= 0) return 0
        val d = db() ?: return 0
        val cutoff = System.currentTimeMillis() - days.toLong() * 24 * 3600_000
        var removed = 0
        try {
            // ① 先找出所有「最后一条消息早于 cutoff」的 peer
            val stale = ArrayList<String>()
            d.rawQuery(
                """
                SELECT peer, MAX(created_at) AS last_at
                FROM chat_msg
                WHERE account = ?
                GROUP BY peer
                HAVING last_at < CAST(? AS INTEGER)
                """.trimIndent(),
                // ★ 关键：参数是 String（Android API 限制），
                //   但 SQL 里必须 CAST 成 INTEGER。
                //   否则 SQLite 做「INTEGER < TEXT」比较时恒为真，
                //   会把**所有** peer 都判成过期 —— 实测一次性删了 51 个人。
                arrayOf(account, cutoff.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    val p = c.getString(0)
                    if (!p.isNullOrBlank()) stale.add(p)
                }
            }

            if (stale.isEmpty()) return 0

            // ② 逐个清掉
            d.beginTransaction()
            for (p in stale) {
                d.delete("chat_msg", "account = ? AND peer = ?", arrayOf(account, p))
                d.delete("person", "account = ? AND name = ?", arrayOf(account, p))
                removed++
            }
            d.setTransactionSuccessful()
            d.endTransaction()
        } catch (_: Throwable) {
            try {
                d.endTransaction()
            } catch (_: Throwable) {
            }
        }
        return removed
    }

    /** 统计与清理 */
    fun stats(account: String): String {
        val d = db() ?: return "库未初始化"
        return try {
            fun cnt(sql: String): Int {
                d.rawQuery(sql, arrayOf(account)).use { c ->
                    if (c.moveToFirst()) return c.getInt(0)
                }
                return 0
            }
            "聊天记录 ${cnt("SELECT COUNT(*) FROM chat_msg WHERE account=?")} 条 · " +
                    "人物 ${cnt("SELECT COUNT(*) FROM person WHERE account=?")} 个 · " +
                    "发送 ${cnt("SELECT COUNT(*) FROM send_log WHERE account=?")} 次 · " +
                    "跳过 ${cnt("SELECT COUNT(*) FROM skipped WHERE account=?")} 个"
        } catch (_: Throwable) {
            "统计失败"
        }
    }
}
