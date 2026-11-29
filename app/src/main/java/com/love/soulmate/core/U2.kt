package com.love.soulmate.core

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 通过 uiautomator2 的 android-server 读界面树 + 输入文字。
 *
 * 为什么不用系统的 `uiautomator dump`：
 *   目标应用的聊天列表有持续刷新（在线绿点、时间跳动），
 *   系统的 dump 会一直等 "idle state"，实测 6 次全部失败：
 *       ERROR: could not get idle state.
 *   而 u2 server 走 AccessibilityService 直连，不等待 idle，100% 能拿到。
 *
 * 关键：涉及中文的请求一律走 OkHttp 直连 HTTP，
 *       绝不经过 shell（shell 会破坏 UTF-8，实测中文变 ?????）。
 */
object U2 {

    // 全部从 Env 探测，不写死任何设备相关常量
    @Volatile
    private var port: Int = 9008

    @Volatile
    private var ready = false

    private val URL get() = "http://127.0.0.1:$port/jsonrpc/0"

    /**
     * 默认 client（兜底；实际每个 rpc 都按 timeoutSec 单独建）。
     *
     * ★ 禁用 keep-alive（2026-11-27 魅族实测）：u2 server 会单方面关掉空闲连接，
     *   OkHttp 连接池不知道，复用时卡在 TCP read —— readTimeout 都救不回来
     *   （表现为详情页明明打开了、u2 ping 也通，SoulMate 却停 5 分钟不动）。
     *   本地 RPC 每次新建连接的代价是 0，所以 ConnectionPool(0, …) 直接不复用。
     */
    private val client = OkHttpClient.Builder()
        .connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS))
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    /** 按 timeoutSec 缓存的 client（共享上面的禁 keep-alive 连接池配置） */
    private val clients = java.util.concurrent.ConcurrentHashMap<Int, OkHttpClient>()

    private fun clientFor(timeoutSec: Int): OkHttpClient =
        clients.getOrPut(timeoutSec) {
            client.newBuilder()
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .build()
        }

    /**
     * 发 JSON-RPC。
     *
     * ★ 一律走 OkHttp 直连 127.0.0.1，**不依赖设备上的 curl**。
     *   踩坑：模拟器（API 34 google_apis）系统镜像里没有 curl，
     *   原来用 shell curl 的写法在那类设备上 100% 失效。
     *   直连还有一个好处：中文参数不经过 shell 转义，不会再乱码。
     *
     * ★ 2026-11-27 修：原来 timeoutSec 参数**没用上**（client 是 40 秒全局的），
     *   于是 dump 传 35 / click 传 15 都是摆设 —— u2 一旦半死，每次调用都等满 40 秒，
     *   一次 poll（8 次）最坏 6 分钟，整轮停在那儿（魅族实测卡了 5 分钟）。
     *   现在按 timeoutSec 建独立 client（缓存复用），默认降到 12 秒。
     */
    private fun rpc(json: String, timeoutSec: Int = 12): String {
        val t0 = System.currentTimeMillis()
        val method = Regex(""""method":"(\w+)"""").find(json)?.groupValues?.get(1) ?: "?"
        return try {
            val body = json.toRequestBody("application/json; charset=utf-8".toMediaType())
            val req = Request.Builder().url(URL).post(body).build()
            clientFor(timeoutSec).newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return ""
                resp.body?.string() ?: ""
            }
        } catch (t: Throwable) {
            val dt = System.currentTimeMillis() - t0
            if (dt > 2000) android.util.Log.w("SoulMate", "U2.rpc $method 异常 ${dt}ms: ${t.javaClass.simpleName} ${t.message?.take(50)}")
            ""
        } finally {
            val dt = System.currentTimeMillis() - t0
            if (dt > 2000) android.util.Log.w("SoulMate", "U2.rpc $method 耗时 ${dt}ms")
        }
    }

    private fun pingOn(p: Int): Boolean {
        val saved = port
        port = p
        val ok = rpc("""{"jsonrpc":"2.0","id":1,"method":"ping"}""", 6).contains("pong")
        if (!ok) port = saved
        return ok
    }

    private fun ping(): Boolean =
        rpc("""{"jsonrpc":"2.0","id":1,"method":"ping"}""", 3).contains("pong")

    private fun startServer(): Boolean {
        // ★ 先清掉残留的 u2 进程（2026-11-27）
        //
        // 实测：u2 实例偶发死锁（ps 里看到 futex_wait 的 app_process），
        // 它还占着端口但永不响应。原来的 startServer 不清理旧进程，
        // 直接在候选端口上起新的 → 死实例继续占 9008，每次 ping 都要等满超时，
        // 整个 App 静默卡几分钟。
        try {
            Shell.run("pkill -f com.wetest.uia2.Main 2>/dev/null; pkill -f 'app_process / com.wetest' 2>/dev/null")
            Thread.sleep(600)
        } catch (_: Throwable) {
        }

        // ★ findJar() 找不到时会自动从 APK 的 assets 里解压
        val jar = Env.findJar()
        if (jar.isBlank()) {
            android.util.Log.e(
                "SoulMate",
                "U2: u2.jar 找不到，且从 assets 解压也失败 —— " +
                        "检查 APK 是否打包了 assets/u2.jar"
            )
            return false
        }

        android.util.Log.i("SoulMate", "U2: 用 jar=$jar 启动 u2 server")

        for (p in Env.portCandidates()) {
            // ★ 用 setsid + 重定向三件套，不用 nohup（2026-11-27 魅族 Android 16 实测）：
            //   `nohup app_process ... &` 在 Shizuku 的 sh -c 退出时进程跟着被杀，
            //   server 永远起不来；setsid 让它脱离会话，stdin 接 /dev/null 才不会挂住 shell。
            Shell.run(
                "setsid sh -c 'CLASSPATH=$jar exec app_process / com.wetest.uia2.Main -p $p' " +
                        ">/dev/null 2>&1 < /dev/null &"
            )
            repeat(10) {
                Thread.sleep(900)
                if (pingOn(p)) {
                    port = p
                    android.util.Log.i("SoulMate", "U2: server 已启动，端口 $p")
                    return true
                }
            }
        }

        android.util.Log.e("SoulMate", "U2: 所有端口都试过，server 起不来")
        return false
    }

    /** 确保 server 可用（第一次调用会拉起） */
    fun ensure(): Boolean {
        if (ready && ping()) return true
        val t0 = System.currentTimeMillis()
        android.util.Log.w("SoulMate", "U2.ensure: ping 失败（ready=$ready port=$port），尝试重启 server")
        if (ping()) {
            ready = true
            return true
        }
        ready = startServer()
        android.util.Log.w("SoulMate", "U2.ensure: startServer -> $ready，耗时 ${System.currentTimeMillis() - t0}ms")
        return ready
    }

    /** 拿界面 XML。失败返回空串（12 秒上限：实测 0.3-0.5 秒，超过就是 u2 半死了） */
    fun dump(): String {
        if (!ensure()) return ""
        val r = rpc(
            """{"jsonrpc":"2.0","id":2,"method":"dumpWindowHierarchy","params":[false,50]}""",
            12
        )
        if (r.isBlank()) return ""
        return try {
            val o = JSONObject(r)
            o.optString("result", "")
        } catch (t: Throwable) {
            // 有些版本直接返回 xml 不包 json
            if (r.contains("<hierarchy")) r else ""
        }
    }

    /** 直接点屏幕（u2 的 click，比 input tap 稳，不需要额外权限） */
    fun click(x: Int, y: Int): Boolean {
        if (!ensure()) return false
        val r = rpc(
            """{"jsonrpc":"2.0","id":3,"method":"click","params":[$x,$y]}""", 15
        )
        return r.contains("\"result\"")
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, steps: Int = 10): Boolean {
        if (!ensure()) return false
        val r = rpc(
            """{"jsonrpc":"2.0","id":4,"method":"swipe","params":[$x1,$y1,$x2,$y2,$steps]}""",
            20
        )
        return r.contains("\"result\"")
    }

    fun pressBack(): Boolean {
        if (!ensure()) return false
        val r = rpc("""{"jsonrpc":"2.0","id":5,"method":"pressKey","params":["back"]}""", 12)
        return r.contains("\"result\"")
    }

    /**
     * 直接拿一张截图（PNG 的 base64 字符串）。
     *
     * ★ 2026-11-28 新增，给「清理喜欢列表」的截图链路做**无落盘**方案
     *   （审查「阻断-2」的建议：「如果 U2.kt 里有直接返回字节的 u2 截图接口，
     *   优先用它（不落盘就没有旧图问题）」）。
     *
     * ── 为什么比 shell `screencap -p 文件` 好 ──
     *   `Shell.run("screencap ...")` 是 **fire-and-forget**：等不到就放弃、
     *   不检查退出码、写没写成功都不知道，只能靠「事后读文件」兜。
     *   u2 的 `takeScreenshot` 是**同步 RPC**：拿到返回就说明这次真的拍完了，
     *   天然没有「读到上一轮旧图」的可能，也不用在 /sdcard 里留文件。
     *
     * ── 注意事项（真机环境差异，所以调用方必须做兜底）──
     *   ① u2 版本不同，返回的字段名可能是 `result`（base64 直接给）或
     *      `result.data`（对象里包一层），两种都试；
     *   ② 有的 u2 版本以文件路径返回，这里**不猜**，直接判失败让调用方走
     *      `Portrait.screenshotBytes()`（那边有唯一文件名 + mtime 新鲜度校验）；
     *   ③ 整屏 PNG 的 base64 约 3.5MB 文本，所以超时给足 20 秒
     *      （**只解析内存里的 JSON，不经过 shell**，不会像原来那样卡 4 分钟）。
     *
     * @return PNG 字节；u2 不可用 / 返回里没有图 → null
     */
    fun screenshotPng(): ByteArray? {
        if (!ensure()) return null
        val r = rpc("""{"jsonrpc":"2.0","id":6,"method":"takeScreenshot"}""", 20)
        if (r.isBlank()) return null
        val b64 = try {
            val o = JSONObject(r)
            val res = o.opt("result")
            when (res) {
                // ① 直接把 base64 放在 result 里
                is String -> res
                // ② result.data 里包一层（部分版本的 uiautomator2）
                else -> o.optJSONObject("result")?.optString("data", "") ?: ""
            }
        } catch (t: Throwable) {
            ""
        }
        if (b64.length < 1000) return null
        val bytes = try {
            android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
        } catch (t: Throwable) {
            return null
        }
        // ★ 2026-11-28 复核「④」：**校验 PNG 魔数** `89 50 4E 47`
        //   （\x89 P N G，PNG 规范签名 `89 50 4E 47 0D 0A 1A 0A` 的前四字节）。
        //   为什么加：下游虽然会被 `BitmapFactory.decodeByteArray` 兜住（垃圾字节 → null），
        //   但那是**间接**兜底，而且 `decodeByteArray` 对某些畸形头有一定的容错，
        //   有可能解出一张尺寸古怪的图 → 哈希/裁剪按错误尺寸算 → 核验结论失真。
        //   在入口一次性判死最干净：不是 PNG 就当这次没截到（null），
        //   让 [com.love.soulmate.llm.Portrait.screenshotBytes] 落回文件链路。
        if (!isPng(bytes)) {
            android.util.Log.w(
                "SoulMate",
                "U2.screenshotPng: 返回不是 PNG（前 4 字节 ${headHex(bytes)}），丢弃"
            )
            return null
        }
        return bytes
    }

    /** PNG 签名前四字节：`89 50 4E 47` */
    private val PNG_MAGIC = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47,
    )

    /**
     * 字节开头是不是 PNG 签名。
     *
     * 用**无符号**比较（`toInt() and 0xFF`）：Kotlin 的 Byte 是有符号的，
     * `0x89.toByte()` 是 -119，直接和 0x89(137) 比永不相等。
     */
    private fun isPng(b: ByteArray): Boolean {
        if (b.size < PNG_MAGIC.size) return false
        for (i in PNG_MAGIC.indices) {
            if (b[i].toInt() and 0xFF != PNG_MAGIC[i].toInt() and 0xFF) return false
        }
        return true
    }

    /** 日志用：前 4 字节的十六进制 */
    private fun headHex(b: ByteArray): String =
        b.take(4).joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    /**
     * 往当前焦点输入框输入文字（含中文）。
     *
     * 踩过的巨坑（多轮排查才定位）：
     *   1) ADBKeyboard 广播会让 目标应用的输入框节点直接消失 → 弃用
     *   2) 用 shell + curl 传中文 JSON，经过 sh 转义后变成乱码 → 弃用
     *   3) 【正解】直接用 OkHttp POST 到 u2 的 127.0.0.1 端口，
     *      不经过 shell，UTF-8 原样传输。Python 版就是这样才成功的。
     */
    fun inputText(text: String): Boolean {
        if (!ensure()) return false

        // 清空旧内容
        post("""{"jsonrpc":"2.0","id":20,"method":"clearInputText"}""")

        val setJs = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", 21)
            put("method", "setClipboard")
            put("params", JSONArray().put("lbl").put(text))
        }.toString()

        val r1 = post(setJs)
        Thread.sleep(500)
        val r2 = post("""{"jsonrpc":"2.0","id":22,"method":"pasteClipboard"}""")
        return r1 != null && r2 != null
    }

    /** 直接用 HTTP POST，不经过 shell（中文安全的唯一方式） */
    private fun post(json: String, timeoutSec: Int = 20): String? {
        return try {
            val req = okhttp3.Request.Builder()
                .url(URL)
                .post(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client.newCall(req).execute().use { resp ->
                resp.body?.string()
            }
        } catch (t: Throwable) {
            null
        }
    }

    /** 清空输入框 */
    fun clearInput(): Boolean {
        if (!ensure()) return false
        val r = post("""{"jsonrpc":"2.0","id":23,"method":"clearInputText"}""")
        return r != null
    }
}
