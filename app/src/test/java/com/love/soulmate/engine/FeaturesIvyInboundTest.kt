package com.love.soulmate.engine

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 青藤私信 dry-run 两个开关的测试（纯 JVM，不连手机、不请求模型）。
 *
 * 被测的是**真的** [Features] 源码：
 *   · 默认值 —— [Features.ivyInboundDryRun] 默认**关**（涉及读别人的私信，
 *     而且 Drafter 还是 stub，勾了也只会记 `DRAFT_EMPTY`）；
 *   · 取值保护 —— [Features.sanitizeInboundMaxThreads] 把一轮会话数夹到 1..10；
 *   · 持久化 —— [Features.save] → [Features.load] 两个字段都要原样回来，
 *     且**存进去的非法值也不能落盘/不能读出来**（否则手改 prefs 就能让导航层点 999 次）。
 *
 * ── 为什么这里又抄了一遍 StubPrefs / newContext ──
 *   [FeaturesPrefsTest] 里那两个替身是 `private`（同一个文件里的私有类，
 *   对别的文件不可见）。抽成公共测试工具类会改动那第三个文件，而本次改动的
 *   边界只允许碰这三个文件，所以这里照抄一份最小实现。
 *   ★ 两份替身的语义必须保持一致：写入先攒 pending、apply/commit 才落盘。
 *
 * ── 为什么不测 Orchestrator 里的阶段函数 ──
 *   [Orchestrator.runIvyInboundDryRun] 是 private，且它一进去就 `U2.click` /
 *   `Ui.dumpHierarchy`（真机上才有意义）。它的正确性靠「恒返回 0 + 只放行
 *   StopSignal」这一条写在代码里，不由单测覆盖 —— 这一轮是只读 dry-run，
 *   连真机都不会去跑它（默认关）。
 */
class FeaturesIvyInboundTest {

    // ────────────────────────── 测试替身（同 FeaturesPrefsTest） ──────────────────────────

    /** 内存版 SharedPreferences：只覆盖 Features.load / save 用到的路径。 */
    private class StubPrefs(initial: Map<String, Any?> = emptyMap()) : SharedPreferences {
        val data = HashMap<String, Any?>(initial)

        override fun getAll(): MutableMap<String, *> = HashMap(data)

        override fun getString(key: String?, def: String?): String? = data[key] as? String ?: def

        override fun getStringSet(key: String?, def: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<*>)?.mapTo(LinkedHashSet()) { it as String } ?: def

        override fun getInt(key: String?, def: Int): Int = data[key] as? Int ?: def
        override fun getLong(key: String?, def: Long): Long = data[key] as? Long ?: def
        override fun getFloat(key: String?, def: Float): Float = data[key] as? Float ?: def
        override fun getBoolean(key: String?, def: Boolean): Boolean = data[key] as? Boolean ?: def
        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = StubEditor(data)

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
    }

    /** 和真实 Editor 一致：写入先攒在 pending，apply/commit 才落盘，链式调用返回自己。 */
    private class StubEditor(private val target: MutableMap<String, Any?>) : SharedPreferences.Editor {
        private val pending = LinkedHashMap<String, Any?>()
        private val removed = HashSet<String>()
        private var cleared = false

        override fun putString(key: String?, value: String?): SharedPreferences.Editor =
            apply { pending[key!!] = value }

        override fun putStringSet(
            key: String?,
            values: MutableSet<String>?,
        ): SharedPreferences.Editor = apply { pending[key!!] = values }

        override fun putInt(key: String?, value: Int): SharedPreferences.Editor =
            apply { pending[key!!] = value }

        override fun putLong(key: String?, value: Long): SharedPreferences.Editor =
            apply { pending[key!!] = value }

        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor =
            apply { pending[key!!] = value }

        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor =
            apply { pending[key!!] = value }

        override fun remove(key: String?): SharedPreferences.Editor = apply { removed.add(key!!) }
        override fun clear(): SharedPreferences.Editor = apply { cleared = true }
        override fun commit(): Boolean = true.also { flush() }
        override fun apply() = flush()

        private fun flush() {
            if (cleared) target.clear()
            removed.forEach { target.remove(it) }
            target.putAll(pending)
            pending.clear()
        }
    }

    /**
     * 只重写 `getSharedPreferences` 的 Context。
     * 构造器 `ContextWrapper(null)` 在桩里必抛，所以这个类的构造器**永远不会被调用**
     * （见 [newContext]）。
     */
    private class FakeContext : ContextWrapper(null) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = bound!!

        companion object {
            var bound: SharedPreferences? = null
        }
    }

    /** 用 `Unsafe.allocateInstance` 分配 [FakeContext]：不走构造器，绕开桩里那个 throw。 */
    private fun newContext(prefs: SharedPreferences): Context {
        FakeContext.bound = prefs
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val theUnsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = theUnsafe.get(null)
        return unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, FakeContext::class.java) as Context
    }

    // ────────────────────────── 默认值 ──────────────────────────

    @Test
    fun `inbound dry run defaults to off`() {
        // ★ 默认必须是关：这个阶段会打开别人的私信会话，必须是用户自己勾的。
        //   （Drafter 还是 stub，勾了也只会记 DRAFT_EMPTY —— 但仍然默认关。）
        assertFalse(Features().ivyInboundDryRun)
        assertFalse(Features.load(newContext(StubPrefs())).ivyInboundDryRun)
    }

    @Test
    fun `inbound max threads defaults to 3`() {
        assertEquals(3, Features().ivyInboundMaxThreads)
        assertEquals(3, Features.DEFAULT_INBOUND_MAX_THREADS)
        assertEquals(3, Features.load(newContext(StubPrefs())).ivyInboundMaxThreads)
    }

    // ────────────────────────── sanitize：夹到 1..10 ──────────────────────────

    @Test
    fun `sanitizeInboundMaxThreads keeps legal values untouched`() {
        assertEquals(5, Features.sanitizeInboundMaxThreads(5))
        assertEquals(1, Features.sanitizeInboundMaxThreads(1))
        assertEquals(10, Features.sanitizeInboundMaxThreads(10))
        assertEquals(3, Features.sanitizeInboundMaxThreads(3))
    }

    @Test
    fun `sanitizeInboundMaxThreads clamps zero up to one`() {
        // 0 会被夹到 1 而不是保留：勾了开关却 0 条 = 静默空转，日志里只有「扫 0 行」，
        // 比「老老实实扫 1 条」更难排查（见 Features 里那条 KDoc）
        assertEquals(1, Features.sanitizeInboundMaxThreads(0))
        assertEquals(1, Features.sanitizeInboundMaxThreads(-7))
    }

    @Test
    fun `sanitizeInboundMaxThreads clamps eleven down to ten`() {
        assertEquals(10, Features.sanitizeInboundMaxThreads(11))
        assertEquals(10, Features.sanitizeInboundMaxThreads(999))
    }

    @Test
    fun `illegal persisted max threads is clamped on load`() {
        // 手改 prefs 写出 0 / 999：读出来必须是夹过的值，
        // 不能让导航层真的拿着这个数字去点（每点一次都要等 1.5s + 1.2s）
        assertEquals(
            1,
            Features.load(newContext(StubPrefs(mapOf("ivyInboundMaxThreads" to 0))))
                .ivyInboundMaxThreads,
        )
        assertEquals(
            10,
            Features.load(newContext(StubPrefs(mapOf("ivyInboundMaxThreads" to 999))))
                .ivyInboundMaxThreads,
        )
    }

    // ────────────────────────── save → load ──────────────────────────

    @Test
    fun `inbound fields survive a save and load round trip`() {
        val ctx = newContext(StubPrefs())
        val base = Features.load(ctx)
        assertFalse(base.ivyInboundDryRun)
        assertEquals(3, base.ivyInboundMaxThreads)

        // 打开 + 改条数：两个字段都要活下来
        val on = base.copy(ivyInboundDryRun = true, ivyInboundMaxThreads = 7)
        Features.save(ctx, on)
        val back = Features.load(ctx)
        assertTrue(back.ivyInboundDryRun)
        assertEquals(7, back.ivyInboundMaxThreads)
        // data class 相等 = 没有别的字段被这两个开关顺手改坏
        assertEquals(on, back)

        // 再关掉 + 改回 2：极性两个方向都要活下来
        val off = on.copy(ivyInboundDryRun = false, ivyInboundMaxThreads = 2)
        Features.save(ctx, off)
        val back2 = Features.load(ctx)
        assertFalse(back2.ivyInboundDryRun)
        assertEquals(2, back2.ivyInboundMaxThreads)
        assertEquals(off, back2)
    }

    @Test
    fun `saved illegal max threads is clamped before it reaches the prefs`() {
        // save 也要夹：面板 / 代码给什么值都不能把非法值落进持久化
        val ctx = newContext(StubPrefs())
        Features.save(ctx, Features.load(ctx).copy(ivyInboundMaxThreads = 999))
        assertEquals(10, Features.load(ctx).ivyInboundMaxThreads)

        Features.save(ctx, Features.load(ctx).copy(ivyInboundMaxThreads = 0))
        assertEquals(1, Features.load(ctx).ivyInboundMaxThreads)
    }
}
