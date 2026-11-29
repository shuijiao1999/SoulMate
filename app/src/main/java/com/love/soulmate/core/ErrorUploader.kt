package com.love.soulmate.core

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * 错误日志上传 —— 出错时把「标题 + 描述 + 最近日志」直接 POST 到你自己的服务器。
 *
 * 服务器端需要你自己搭一个接收服务：收到 POST 后把报告写成 md 文件即可。
 * 参考实现见仓库 docs/errlog-receiver 示例（也可用任何能收 JSON 的服务替代）。
 *
 * ── 上传哪些 ──
 *   · Pusher.alert 的错误告警（邀约除外，invited 不是错误）
 *   · runOnce 的未捕获异常（带堆栈，级别 1）
 * 同一标题 10 分钟内只传一次；发送失败进本地待重试队列（最多 20 条），下次成功时补传。
 *
 * ── 配置 ──
 * SharedPreferences "upload"：
 *   url     你的接收地址（**默认空 = 完全不上传**）
 *   token   鉴权 token，没填整体关闭
 *   enabled 默认 true（但 url 空时不生效）
 */
object ErrorUploader {

    /** 给上传报告附上最近的运行日志（由 MainActivity 注入，避免反向依赖 engine 层） */
    @Volatile
    var logTailProvider: (() -> String)? = null

    private const val PREF = "upload"
    private const val THROTTLE_MS = 10 * 60_000L
    private const val MAX_PENDING = 20
    private val lastUpload = HashMap<String, Long>()

    data class Cfg(val url: String, val token: String, val enabled: Boolean) {
        val ok: Boolean
            get() = enabled && url.isNotBlank() && token.isNotBlank()

        companion object {
            fun load(ctx: Context): Cfg {
                val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                return Cfg(
                    url = sp.getString("url", "") ?: "",
                    token = sp.getString("token", "") ?: "",
                    enabled = sp.getBoolean("enabled", true),
                )
            }
        }
    }

    /**
     * 上报一条错误（异步，不阻塞调用方）。
     *
     * @param level 1=阻塞 2=功能受损 3=体验问题（和 PC 侧 _errlog.py 一致）
     * @param force true = 跳过同标题节流（异常必须看到）
     */
    fun report(
        ctx: Context,
        level: Int,
        title: String,
        desc: String,
        extra: Map<String, String> = emptyMap(),
        force: Boolean = false,
    ) {
        val cfg = Cfg.load(ctx)
        if (!cfg.ok) return

        val now = System.currentTimeMillis()
        val key = title.take(20)
        synchronized(lastUpload) {
            val last = lastUpload[key] ?: 0L
            if (!force && now - last < THROTTLE_MS) return
            lastUpload[key] = now
        }

        val logTail = try {
            logTailProvider?.invoke() ?: ""
        } catch (_: Throwable) {
            ""
        }
        val device = try {
            "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}" +
                    " · Android ${android.os.Build.VERSION.RELEASE}"
        } catch (_: Throwable) {
            ""
        }

        val payload = org.json.JSONObject().apply {
            put("title", title)
            put("level", level)
            put("desc", desc)
            put("device", device)
            put("log", logTail)
            put("extra", org.json.JSONObject(extra))
        }

        Thread {
            val client = okhttp3.OkHttpClient.Builder()
                .callTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .build()

            fun post(body: String): Boolean = try {
                val req = okhttp3.Request.Builder()
                    .url(cfg.url + "?key=" + cfg.token)
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .build()
                client.newCall(req).execute().use { it.isSuccessful }
            } catch (_: Throwable) {
                false
            }

            val sent = post(payload.toString())
            if (!sent) {
                // 失败 → 进待重试队列（最多 20 条，新来挤掉最老）
                try {
                    val f = java.io.File(ctx.filesDir, "pending_uploads.jsonl")
                    val lines = if (f.exists()) f.readLines().toMutableList() else mutableListOf()
                    lines.add(payload.put("ts", now).toString())
                    while (lines.size > MAX_PENDING) lines.removeAt(0)
                    f.writeText(lines.joinToString("\n"))
                } catch (_: Throwable) {
                }
                return@Thread
            }

            // 成功 → 补传之前积压的
            try {
                val f = java.io.File(ctx.filesDir, "pending_uploads.jsonl")
                if (f.exists()) {
                    val rest = f.readLines().toMutableList()
                    while (rest.isNotEmpty()) {
                        if (!post(rest[0])) break
                        rest.removeAt(0)
                    }
                    if (rest.isEmpty()) f.delete() else f.writeText(rest.joinToString("\n"))
                }
            } catch (_: Throwable) {
            }
        }.start()
    }
}
