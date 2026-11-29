package com.love.soulmate.core

import android.content.pm.PackageManager
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuRemoteProcess
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Shizuku 外壳：拿到 shell 之后跑 adb 命令。
 *
 * 为什么不用无障碍服务：
 *   平板上有两个 目标应用 空间（u0 普通 / u900 分身），无障碍服务只能看前台那个，
 *   而 shell 可以 am start --user 900 精确切换，这一点无障碍做不到。
 *
 * 注意：Shizuku 类本身没有公开的 newProcess，
 * 必须走 IShizukuService.newProcess(...) 拿 IRemoteProcess，
 * 再包成 ShizukuRemoteProcess 才能读输出流。
 */
object Shell {

    fun isShizukuAvailable(): Boolean = try {
        Shizuku.pingBinder()
    } catch (t: Throwable) {
        false
    }

    fun hasPermission(): Boolean = try {
        if (!isShizukuAvailable()) false
        else Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (t: Throwable) {
        false
    }

    fun requestPermission() {
        try {
            if (isShizukuAvailable() && !hasPermission()) {
                Shizuku.requestPermission(1001)
            }
        } catch (_: Throwable) {
        }
    }

    private fun service(): IShizukuService? = try {
        IShizukuService.Stub.asInterface(Shizuku.getBinder())
    } catch (t: Throwable) {
        null
    }

    /**
     * 新建一个 shell 进程。
     *
     * ★ 自带 8 秒硬超时（2026-11-27 魅族实测）：`svc.newProcess()` 是同步 binder 调用，
     *   Shizuku server 偶发不回（backToList() 停了 6 分钟，一行日志都没有 ——
     *   因为卡在这一行，任何后续日志都出不来）。binder 本身没法设超时，
     *   所以整个 newProc 放到独立线程里跑，调用方最多等 8 秒。
     */
    private fun newProc(cmd: String, timeoutMs: Long = 8_000): ShizukuRemoteProcess? {
        var result: ShizukuRemoteProcess? = null
        val t = Thread {
            result = newProcSync(cmd)
        }
        t.isDaemon = true
        t.start()
        try { t.join(timeoutMs) } catch (_: Throwable) {}
        if (t.isAlive) {
            android.util.Log.w("SoulMate", "Shell.newProc: binder 8 秒没回（放弃）cmd=${cmd.take(50)}")
            return null
        }
        return result
    }

    private fun newProcSync(cmd: String): ShizukuRemoteProcess? {
        return try {
            val svc = service() ?: return null
            val rp = svc.newProcess(
                arrayOf("sh", "-c", cmd),
                null,
                null
            ) ?: return null
            ShizukuRemoteProcess::class.java
                .getDeclaredConstructor(moe.shizuku.server.IRemoteProcess::class.java)
                .apply { isAccessible = true }
                .newInstance(rp)
        } catch (t: Throwable) {
            null
        }
    }

    /** 执行命令，返回 stdout + stderr。
     *
     * ★ 自带硬超时（2026-11-27 魅族实测）：读 stdout/stderr 的 readLine() 在进程不结束、
     *   管道不关闭时会无限阻塞（`dumpsys`/`cat` 偶发），原来会跟着永远挂。
     *   现在读流 + 等待都放到独立线程，调用方最多等 timeoutMs，超时就拿已经读到的部分返回。
     */
    fun exec(cmd: String, timeoutMs: Long = 20_000): String {
        val t0 = System.currentTimeMillis()
        val p = newProc(cmd) ?: run {
            android.util.Log.w("SoulMate", "Shell.exec: newProc 返回 null（Shizuku 不可用）cmd=${cmd.take(60)}")
            return ""
        }
        val sb = StringBuilder()
        val lock = Any()
        fun drain(stream: java.io.InputStream?) {
            if (stream == null) return
            try {
                BufferedReader(InputStreamReader(stream)).use { r ->
                    var line = r.readLine()
                    while (line != null) {
                        synchronized(lock) { sb.append(line).append('\n') }
                        line = r.readLine()
                    }
                }
            } catch (_: Throwable) {
            }
        }
        val reader = Thread {
            drain(p.inputStream)
            drain(p.errorStream)
            try { p.waitFor() } catch (_: Throwable) {}
        }
        reader.isDaemon = true
        reader.start()
        try { reader.join(timeoutMs) } catch (_: Throwable) {}
        if (reader.isAlive) {
            android.util.Log.w("SoulMate", "Shell.exec: 等待超时 ${timeoutMs}ms（返回已读到的 ${sb.length} 字符）cmd=${cmd.take(60)}")
            try { p.destroy() } catch (_: Throwable) {}
        }
        val dt = System.currentTimeMillis() - t0
        if (dt > 3000) android.util.Log.w("SoulMate", "Shell.exec: 耗时 ${dt}ms cmd=${cmd.take(60)}")
        return synchronized(lock) { sb.toString() }
    }

    /** 只执行，不等输出。
     *
     * ★ 自带硬超时（2026-11-27 魅族实测）：`ShizukuRemoteProcess.waitForTimeout` 偶发不返回
     *   （binder 卡住 / input 命令等系统响应），原实现会跟着永远挂 —— 停在 backToList() 4 分钟不动。
     *   现在把等待放到独立线程，调用方最多等 timeoutMs 就走人；进程本身留给系统收。
     */
    fun run(cmd: String, timeoutMs: Long = 12_000) {
        val t0 = System.currentTimeMillis()
        val p = newProc(cmd) ?: run {
            android.util.Log.w("SoulMate", "Shell.run: newProc 返回 null（Shizuku 不可用）cmd=${cmd.take(60)}")
            return
        }
        try {
            val waiter = Thread {
                try { p.waitFor() } catch (_: Throwable) {}
            }
            waiter.isDaemon = true
            waiter.start()
            waiter.join(timeoutMs)
            if (waiter.isAlive) {
                android.util.Log.w("SoulMate", "Shell.run: 等待超时 ${timeoutMs}ms（放弃等待，进程留给系统）cmd=${cmd.take(60)}")
            }
        } catch (_: Throwable) {
        }
        val dt = System.currentTimeMillis() - t0
        if (dt > 3000) android.util.Log.w("SoulMate", "Shell.run: 耗时 ${dt}ms cmd=${cmd.take(60)}")
    }
}
