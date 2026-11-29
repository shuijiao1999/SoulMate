package com.love.soulmate.llm

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class GlmResult(val ok: Boolean, val text: String, val error: String = "")

/**
 * 模型接口。完全可配置：baseUrl / apiKey / model 都由用户在设置里填，
 * 不写死任何一家。
 *
 * 默认兼容两种协议：
 *   OpenAI 格式  /v1/chat/completions
 *   Anthropic 格式 /v1/messages
 * 自动判断：url 里含 messages 走 Anthropic，否则走 OpenAI。
 */
data class LlmConfig(
    val baseUrl: String = DEFAULT_BASE,
    val apiKey: String = "",
    val model: String = DEFAULT_MODEL,
    val maxTokens: Int = 4096,
    val temperature: Double = 0.9,
) {
    companion object {
        // ★ 默认值故意留空：开源版本不内置任何网关地址或密钥。
        //
        // 用户必须在 App 设置里填自己的：
        //   · API 地址（如 https://api.openai.com/v1）
        //   · API Key
        //   · 模型名
        //
        // ── 为什么留空 ──
        // 之前的版本把某商用网关的地址和 key 写死在代码里，
        // 一旦公开仓库就等于把密钥送出去了。
        // 现在改成空字符串，App 启动时会提示「请先填 API Key」。
        const val DEFAULT_BASE = ""
        const val DEFAULT_MODEL = ""
        const val DEFAULT_KEY = ""

        fun load(ctx: Context): LlmConfig {
            val sp = ctx.getSharedPreferences("llm", Context.MODE_PRIVATE)
            return LlmConfig(
                baseUrl = sp.getString("baseUrl", DEFAULT_BASE) ?: DEFAULT_BASE,
                apiKey = sp.getString("apiKey", DEFAULT_KEY) ?: DEFAULT_KEY,
                model = sp.getString("model", DEFAULT_MODEL) ?: DEFAULT_MODEL,
                maxTokens = sp.getInt("maxTokens", 4096),
                temperature = sp.getFloat("temperature", 0.9f).toDouble(),
            )
        }

        fun save(ctx: Context, c: LlmConfig) {
            ctx.getSharedPreferences("llm", Context.MODE_PRIVATE).edit()
                .putString("baseUrl", c.baseUrl)
                .putString("apiKey", c.apiKey)
                .putString("model", c.model)
                .putInt("maxTokens", c.maxTokens)
                .putFloat("temperature", c.temperature.toFloat())
                .apply()
        }
    }
}

object Llm {

    var config: LlmConfig = LlmConfig()

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    /**
     * 按「整次调用总时长」缓存的 client（2026-11-28，见 [askVision] 的 callTimeoutSec）。
     *
     * ★ 用 `callTimeout` 而不是只改 `readTimeout`：
     *   readTimeout 只管「两次读到数据之间的间隔」，服务端慢吞吞地每 100 秒吐一个字节
     *   也永远不会触发；callTimeout 是**整个 call 的总预算**，到点就掐。
     *   连接/写入/读取三个 timeout 也一起收紧，避免「连上了但一直不发」占满预算。
     */
    private val visionClients = java.util.concurrent.ConcurrentHashMap<Int, OkHttpClient>()

    private fun visionClientFor(timeoutSec: Int): OkHttpClient =
        visionClients.getOrPut(timeoutSec) {
            client.newBuilder()
                .callTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
                .connectTimeout(minOf(20, timeoutSec).toLong(), TimeUnit.SECONDS)
                .readTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
                .writeTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
                .build()
        }

    /**
     * 调模型。
     *
     * @param system   system prompt
     * @param user     user prompt
     * @param maxTokens 本次调用的 max_tokens 上限；<=0 表示用配置里的值。
     *
     * ★ 2026-11-28 加了这个参数：回复生成只要 2-8 字，
     *   设备配置里 maxTokens=4096 等于「允许模型写长文」，
     *   越宽的额度越容易滑向「解释 + 举例 + 收尾」的书面语结构。
     *   回复类调用现在走 [com.love.soulmate.llm.Replier.REPLY_MAX_TOKENS]（150）。
     *   **只降不升**：传进来的值不会超过配置值，避免把用户配的小额度顶上去。
     */
    fun ask(system: String, user: String, maxTokens: Int = -1): GlmResult {
        val c0 = config
        if (c0.apiKey.isBlank()) return GlmResult(false, "", "未配置 API Key")
        if (c0.baseUrl.isBlank()) return GlmResult(false, "", "未配置 Base URL")
        val c = if (maxTokens > 0 && maxTokens < c0.maxTokens) {
            c0.copy(maxTokens = maxTokens)
        } else {
            c0
        }

        val anthropic = c.baseUrl.contains("/messages") ||
                c.baseUrl.contains("anthropic") ||
                c.model.startsWith("claude") ||
                c.model.startsWith("glm")

        return if (anthropic) askAnthropic(c, system, user) else askOpenAi(c, system, user)
    }

    // OpenAI 风格：POST {base}/chat/completions
    private fun askOpenAi(c: LlmConfig, system: String, user: String): GlmResult {
        val url = c.baseUrl.trimEnd('/') + "/chat/completions"
        return try {
            val body = JSONObject().apply {
                put("model", c.model)
                put("max_tokens", c.maxTokens)
                put("temperature", c.temperature)
                put("messages", JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", user))
                )
            }.toString()

            val req = Request.Builder()
                .url(url)
                .post(body.toRequestBody("application/json".toMediaType()))
                .addHeader("Content-Type", "application/json")
                .addHeader("Authorization", "Bearer ${c.apiKey}")
                .build()

            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string() ?: ""
                if (!resp.isSuccessful) {
                    return GlmResult(false, "", "HTTP ${resp.code} ${raw.take(120)}")
                }
                val j = JSONObject(raw)
                val choices = j.optJSONArray("choices") ?: return GlmResult(false, "", "无 choices")
                if (choices.length() == 0) return GlmResult(false, "", "choices 为空")
                val msg = choices.getJSONObject(0).optJSONObject("message")
                val text = msg?.optString("content", "")?.trim()
                    ?: choices.getJSONObject(0).optString("text", "").trim()
                if (text.isBlank()) GlmResult(false, "", "返回空文本")
                else GlmResult(true, text)
            }
        } catch (t: Throwable) {
            GlmResult(false, "", t.javaClass.simpleName + ": " + (t.message ?: "").take(80))
        }
    }

    // Anthropic 风格：POST {base}/messages
    private fun askAnthropic(c: LlmConfig, system: String, user: String): GlmResult {
        var url = c.baseUrl.trimEnd('/')
        if (!url.endsWith("/messages")) url += "/messages"

        return try {
            val body = JSONObject().apply {
                put("model", c.model)
                put("max_tokens", maxOf(c.maxTokens, 6400)) // GLM 的 thinking 会吃掉额度
                put("temperature", c.temperature)
                put("system", system)
                put("messages", JSONArray().put(
                    JSONObject().put("role", "user").put("content", user)
                ))
            }.toString()

            val req = Request.Builder()
                .url(url)
                .post(body.toRequestBody("application/json".toMediaType()))
                .addHeader("Content-Type", "application/json")
                .addHeader("x-api-key", c.apiKey)
                .addHeader("anthropic-version", "2023-06-01")
                .build()

            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string() ?: ""
                if (!resp.isSuccessful) {
                    return GlmResult(false, "", "HTTP ${resp.code} ${raw.take(120)}")
                }
                val j = JSONObject(raw)
                val arr = j.optJSONArray("content") ?: return GlmResult(false, "", "无 content")
                val sb = StringBuilder()
                for (i in 0 until arr.length()) {
                    val p = arr.optJSONObject(i) ?: continue
                    if (p.optString("type") == "text") sb.append(p.optString("text"))
                }
                val text = sb.toString().trim()
                if (text.isBlank()) GlmResult(false, "", "返回空文本")
                else GlmResult(true, text)
            }
        } catch (t: Throwable) {
            GlmResult(false, "", t.javaClass.simpleName + ": " + (t.message ?: "").take(80))
        }
    }

    /** 连通性测试 */
    fun test(): GlmResult = ask("你是助手，只输出回复内容本身。", "回复两个字：收到")

    // ---------- 视觉调用（带图片）----------

    /**
     * 视觉模型独立配置。
     *
     * 可以填和文本模型同一个（只要它支持图片输入），也可以单独指定一个
     * 更便宜的视觉模型。两者互不影响。
     *
     * 实测参考：支持看图的模型用来「在截图里找坐标」是可行的，
     * 偏差通常在 10px 以内，单次调用耗时 3 秒左右。
     */
    data class VisionConfig(
        val enabled: Boolean = true,
        val baseUrl: String = DEFAULT_BASE,
        val apiKey: String = LlmConfig.DEFAULT_KEY,
        val model: String = DEFAULT_MODEL,
        val maxTokens: Int = 512,
    ) {
        companion object {
            // 同样不内置网关地址和模型名，由用户在自己设置里填
            const val DEFAULT_BASE = ""
            const val DEFAULT_MODEL = ""

            fun load(ctx: Context): VisionConfig {
                val sp = ctx.getSharedPreferences("llm", Context.MODE_PRIVATE)
                return VisionConfig(
                    enabled = sp.getBoolean("visionEnabled", true),
                    baseUrl = sp.getString("visionBase", DEFAULT_BASE) ?: DEFAULT_BASE,
                    apiKey = sp.getString("visionKey", LlmConfig.DEFAULT_KEY)
                        ?: LlmConfig.DEFAULT_KEY,
                    model = sp.getString("visionModel", DEFAULT_MODEL) ?: DEFAULT_MODEL,
                    maxTokens = sp.getInt("visionMaxTokens", 512),
                )
            }

            fun save(ctx: Context, c: VisionConfig) {
                ctx.getSharedPreferences("llm", Context.MODE_PRIVATE).edit()
                    .putBoolean("visionEnabled", c.enabled)
                    .putString("visionBase", c.baseUrl)
                    .putString("visionKey", c.apiKey)
                    .putString("visionModel", c.model)
                    .putInt("visionMaxTokens", c.maxTokens)
                    .apply()
            }
        }
    }

    var visionConfig: VisionConfig = VisionConfig()

    /**
     * 带图片提问。图片以 base64 传入（OpenAI 兼容的 image_url 格式）。
     *
     * 只用 OpenAI 协议 —— 实测网关的视觉模型都走这个格式，
     * Anthropic 的 image source 格式在这台网关上没验证过，不做猜测。
     *
     * ★ 2026-11-28 新增 [callTimeoutSec]（审查「重要-1」）：
     *   原来所有视觉调用共用 [client]，`readTimeout` 是 180 秒，而且**没有** callTimeout。
     *   `repeat(2)` 之间没有中断点 → 单卡最坏 2×180s = 6 分钟，一屏 6 张卡就是 36 分钟，
     *   远超整轮 20 分钟的上限，表现是「点了立即检查后界面完全不动」。
     *   现在调用方可以给一次调用封顶（`callTimeout` 是**整体**超时：连接+写入+读完，
     *   比 readTimeout 更强 —— readTimeout 只管两次读之间的间隔）。
     *
     * @param callTimeoutSec >0 = 这次调用总共最多等这么多秒；<=0 = 用默认 client（老行为）
     * @param mime data URL 里的 MIME 类型，**必须和 [pngBase64] 里真的是什么编码**一致。
     *   默认 `image/jpeg`：视觉调用里绝大多数图都是 JPEG
     *   （[com.love.soulmate.llm.FaceScore.cropToBase64] q90、
     *   [com.love.soulmate.llm.Portrait.cropBase64] q90、`Vision.screenshotBase64` q72）。
     *   ★ 2026-11-28（P2）：这个前缀以前**写死** `image/jpeg`，而青藤那条路传进去的
     *     [Portrait.cropBase64] 压的是 **PNG** —— 字节是 PNG、标签是 JPEG，标错了。
     *     现在青藤改成 JPEG q90，两边终于对上，默认值不动（现有 5 个调用方
     *     发的都是 JPEG）。以后真有发 PNG 的调用方，显式传 `image/png` 即可，
     *     不用再改这个函数。
     */
    fun askVision(
        prompt: String,
        pngBase64: String,
        maxTokens: Int = -1,
        callTimeoutSec: Int = 0,
        mime: String = "image/jpeg",
    ): GlmResult {
        val c = visionConfig
        if (!c.enabled) return GlmResult(false, "", "视觉未启用")
        if (c.apiKey.isBlank()) return GlmResult(false, "", "视觉未配 Key")

        val http = if (callTimeoutSec > 0) visionClientFor(callTimeoutSec) else client
        val url = c.baseUrl.trimEnd('/') + "/chat/completions"
        return try {
            val content = JSONArray()
                .put(JSONObject().put("type", "text").put("text", prompt))
                .put(
                    JSONObject().put("type", "image_url").put(
                        "image_url", JSONObject()
                            .put("url", "data:$mime;base64,$pngBase64")
                    )
                )

            val body = JSONObject().apply {
                put("model", c.model)
                put("max_tokens", if (maxTokens > 0) maxTokens else c.maxTokens)
                put("temperature", 0.1)
                put(
                    "messages", JSONArray().put(
                        JSONObject().put("role", "user").put("content", content)
                    )
                )
            }.toString()

            val req = Request.Builder()
                .url(url)
                .post(body.toRequestBody("application/json".toMediaType()))
                .addHeader("Content-Type", "application/json")
                .addHeader("Authorization", "Bearer ${c.apiKey}")
                .build()

            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string() ?: ""
                if (!resp.isSuccessful) {
                    return GlmResult(false, "", "HTTP ${resp.code} ${raw.take(100)}")
                }
                val j = JSONObject(raw)
                val choices = j.optJSONArray("choices") ?: return GlmResult(false, "", "无 choices")
                if (choices.length() == 0) return GlmResult(false, "", "choices 为空")
                val msg = choices.getJSONObject(0).optJSONObject("message")
                val txt = msg?.optString("content", "")?.trim() ?: ""
                if (txt.isBlank()) GlmResult(false, "", "空回复") else GlmResult(true, txt)
            }
        } catch (t: Throwable) {
            GlmResult(false, "", t.javaClass.simpleName + ": " + (t.message ?: "").take(80))
        }
    }

    /** 从可能被 JSON 包了一层的返回里抠出真正文本 */
    fun unwrap(text: String): String {
        var cur = text.trim()
        repeat(3) {
            if (!cur.startsWith("{")) return cur
            val m = Regex("\"text\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(cur) ?: return cur
            cur = try {
                org.json.JSONTokener("\"${m.groupValues[1]}\"").nextValue() as String
            } catch (_: Throwable) {
                return cur
            }
        }
        return cur.trim()
    }
}
