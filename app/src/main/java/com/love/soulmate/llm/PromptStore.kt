package com.love.soulmate.llm

import com.love.soulmate.R
import com.love.soulmate.core.Env

/**
 * 提示词模板的**唯一来源**。
 *
 * ── 为什么要单独抽出来（2026-11-28）──
 *
 * 用户反馈两条：「回复有一股 AI 味」「回复没有结合上下文」。
 * 这类问题只能靠反复调提示词解决，调完必须能**在电脑上离线评估**——
 * 把同一段提示词喂给模型，逐条看输出是否过 [VoiceLint]。
 *
 * 如果提示词还散在 Kotlin 的字符串常量里，评估脚本就得从 Kotlin 源码里
 * 反解析多行字符串（缩进、转义、`$` 插值都会带来偏差），
 * 那就不是「一字不差」了。
 *
 * 所以：模板正文放在 `res/raw` 下的 `reply_system.txt` / `comment_system.txt`，
 * 运行时用 `resources.openRawResource` 读。
 * 评估脚本直接读同一个文件 → 两边看到的是同一段字节。
 *
 * ── 读不到时怎么办 ──
 *   ① 先用缓存（同一个进程内只读一次盘）
 *   ② 再退到 [FALLBACK_REPLY] / [FALLBACK_COMMENT]（和 raw 文件同源的短版本）
 *   任何情况下都不返回空串 —— 空 system prompt 会让模型彻底跑飞。
 *
 * ── 不做的事 ──
 *   这里**不拼任何变量**。人设（[Persona]）和上下文由调用方拼在 user prompt 里，
 *   模板本身就是一段静态文本，这样它才能被原样导出、原样比对。
 */
object PromptStore {

    /** res/raw 里的文件名（不带扩展名） */
    private const val RAW_REPLY = "reply_system"
    private const val RAW_COMMENT = "comment_system"

    @Volatile
    private var cachedReply: String? = null

    @Volatile
    private var cachedComment: String? = null

    /**
     * 回复用的 system prompt 模板正文。
     *
     * 读不到 raw 资源时返回 [FALLBACK_REPLY]。
     */
    fun replySystem(): String {
        cachedReply?.let { return it }
        val t = readRaw(RAW_REPLY) ?: FALLBACK_REPLY
        cachedReply = t
        return t
    }

    /**
     * 评论用的 system prompt 模板正文（Soul 同城广场 + 青藤村口共用）。
     */
    fun commentSystem(): String {
        cachedComment?.let { return it }
        val t = readRaw(RAW_COMMENT) ?: FALLBACK_COMMENT
        cachedComment = t
        return t
    }

    /** 只给调试/自检用：清掉缓存，下次重新读盘 */
    fun invalidate() {
        cachedReply = null
        cachedComment = null
    }

    private fun readRaw(name: String): String? {
        return try {
            val ctx = Env.context() ?: return null
            // res/raw/<name>.txt —— 用资源 id 查，不硬编码路径
            val id = when (name) {
                RAW_REPLY -> R.raw.reply_system
                RAW_COMMENT -> R.raw.comment_system
                else -> return null
            }
            ctx.resources.openRawResource(id).use { ins ->
                ins.readBytes().toString(Charsets.UTF_8).trim()
            }.ifBlank { null }
        } catch (_: Throwable) {
            null
        }
    }

    // ---------- 兜底 ----------
    //
    // ★ 和 raw 文件同源，但**故意写短**：它不是给正常路径用的，
    //   只在 raw 读不到（打包出问题/资源被裁掉）时顶一下，
    //   保证模型至少知道「说什么、多长、不用标点」。

    private const val FALLBACK_REPLY = """你在代替一个男生回复女生在社交 App 上的私聊消息，要像他本人随手打的字。

【长度】日常接话 2-8 字为主，讲一件事可以 15-20 字，2-5 字的短反应鼓励用（真的假的/确实/可以啊/好家伙/我去）。
【标点】不用句号感叹号问号；疑问用「啊/吗/吧/呢/嘛」收尾；逗号只用于长句内切分；不用 emoji；「~」偶尔一个。
【结构】禁止每条都写成「接她的话 + 空格 + 讲自己」两段式；不要每条以「我」开头；可以只给一个短反应不追问。
【内容】接她最后一条里的具体细节；可呼应更早聊过的；不复述她的话；不解释自己为什么发这条；不说共情套话和书面语；不重复问她已经答过的问题；不重复自己说过的信息。
【节奏】不是每条都以问题收尾；她只回「哈哈/嗯/哦」时给内容不给问题。
【禁用词】兄弟 / 狗托 / 太菜了 / 老铁 / 哥们（对刚认识的女生不用）。

只输出那一句话本身。不要引号，不要解释，不要 JSON。"""

    private const val FALLBACK_COMMENT = """你在帮一个男生在社交 App 的公开评论区留言，评论是路过留一句，不是搭讪。

【长度】5-20 字，短一点更好。
【标点】不用句号感叹号问号省略号；不带问题；不用 emoji。
【内容】让人看出你看了这条内容；不复述原话；不解释自己为什么评论；不说共情套话和书面语；不夸好看；不用「小姐姐/美女/你好/在吗」；不提「认识/交个朋友/私聊」；不用「兄弟/狗托/太菜了」这类词。

只输出评论本身。不要引号，不要解释，不要 JSON。"""
}
