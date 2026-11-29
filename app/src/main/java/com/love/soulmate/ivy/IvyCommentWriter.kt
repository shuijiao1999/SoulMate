package com.love.soulmate.ivy

import com.love.soulmate.llm.CommentWriter

/**
 * 青藤「村口」评论生成（波 1，2026-11-29，从 `llm/CommentWriter.kt` 搬出）。
 *
 * ── 为什么单独一个 object ──
 *   原 `CommentWriter.generateIvy` 是青藤专用的那条评论链（村口语境、素材多一个
 *   her info + 二次元 hints）。全仓调用点只有青藤阶段的两处
 *   （原 `Orchestrator.runIvyComments` 的 ⑧ 与 ⑧.5 重生成），
 *   Soul 的同城广场走的是 `CommentWriter.generate`，两条 prompt 互不影响。
 *
 * ── 方法名保留 `generateIvy`，不改成 `generate` ──
 *   方法体里的日志前缀写的是 `"CommentWriter(Ivy): ..."`，日志口径一字不改；
 *   名字保留 `Ivy` 后缀也能和 `CommentWriter.generate` 一眼区分开。
 *   搬的只有住所，调用点前面多一层 `IvyCommentWriter.`。
 *
 * ── 复用的是 CommentWriter 的内部件 ──
 *   `CommentWriter.generateWith(...)` 与 `CommentWriter.COMMENT_MAX_TOKENS`
 *   留在 `llm/CommentWriter.kt`（Soul 的 `generate` 也用它们），
 *   本波只把这两个成员从 `private` 放宽到 `internal`，实现只有一份。
 */
object IvyCommentWriter {

    /**
     * 生成一条**青藤之恋「村口」**的评论（Q3，2026-11-27）。
     *
     * ── 为什么不复用 [generate] ──
     *   Soul 的同城广场和青藤的村口是两种场子：
     *     · 村口是「正经相亲」语境，能看到她的年龄/学校/自我介绍/标签，
     *       素材比 Soul 多，模型很容易写出一整段「你的自我介绍好有意思」；
     *     · 青藤评论区的暴露面更大 —— 她会看，她自己也会点进我主页，
     *       所以**绝对不能提「认识/交个朋友/私聊」**，那是把「路过」变成「搭讪」。
     *   硬塞进 `generate` 会把 Soul 那条已经调好的 prompt 改坏（Soul 还在用），
     *   所以这里独立一个函数，SYSTEM / check / autoFix 全部复用。
     *
     * @param postContent 帖子正文（< 8 字直接 null，和 Soul 同一条线）
     * @param authorInfo  她的资料原文，如「01年 · 上海 · 本科 · 传媒/艺术」；可为空
     * @param hints       自我介绍里的兴趣信号（`IvyFilter.animeHints`），可为空
     * @return 评论内容；素材不足或模型失败返回 null
     */
    fun generateIvy(
        postContent: String,
        authorInfo: String,
        hints: List<String>,
    ): String? {
        val body = postContent.trim()

        // 太短的帖子只能写出「哈哈哈」，一眼机器人 —— 和 Soul 同一个判断
        if (body.length < 8) {
            android.util.Log.i("SoulMate", "CommentWriter(Ivy): 帖子太短（${body.length} 字），不评")
            return null
        }

        val prompt = buildString {
            append("你在青藤之恋的「村口」刷到一条动态，想留一条评论。\n\n")
            append("帖子内容：\n")
            append(body).append("\n")
            if (authorInfo.isNotBlank()) {
                append("\n她的资料：").append(authorInfo.trim()).append("\n")
            }
            if (hints.isNotEmpty()) {
                // ★ 明确写「接不上就别硬凑」：青藤这边对「为了聊二次元而聊二次元」特别敏感，
                //   一条硬凑的 cos 评论比不提更糟。
                append("她的自我介绍里提到了：").append(hints.joinToString(" / "))
                append(" —— 如果能自然接上可以提一句，接不上就别硬凑\n")
            }
            append("\n写一条评论。硬性要求：\n")
            append("- 5-20 个字，短一点更好，绝对不能超过 20 个字\n")
            append("- 不要用句号、感叹号、省略号、问号\n")
            append("- 不要问问题（评论不是搭讪，问了显得急）\n")
            append("- 必须让人看出你认真看了这条内容（提到她写的具体东西）\n")
            append("- 不要复述她的话，要接出你自己的反应或看法\n")
            append("- 不要夸她好看 / 夸身材（评论区全是这种，很廉价）\n")
            append("- 不要用「小姐姐」「美女」「你好」\n")
            append("- 不要提「认识」「交个朋友」「私聊」「小纸条」，")
            append("评论只是路过留一句，让她自己决定要不要点进你主页\n")
            append("- 可以自嘲、可以吐槽、可以说点自己的情况\n")
            append("- 语气像刷手机时随手留的一句，不要像评论员写作文\n")
            append("\n只输出评论本身，不要引号，不要解释。")
        }

        return CommentWriter.generateWith(CommentWriter.COMMENT_MAX_TOKENS, prompt, body)
    }
}
