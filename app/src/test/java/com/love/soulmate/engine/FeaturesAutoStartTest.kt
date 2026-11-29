package com.love.soulmate.engine

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「启动时自动开始」守卫的测试（纯 JVM，不连手机、不请求模型）。
 *
 * ── 为什么需要这个开关（2026-11-28 平板实测）──
 *   `monitor` 默认 true，于是**一打开 App 就自己进入监控并开始操作**
 *   （Soul 被拉前台、青藤被读新招呼 + 截图 + 视觉分析）。
 *   青藤私信 dry-run 这类「只想看不动手」的验证根本没法安全进行 ——
 *   用户还没看到设置界面，动作已经发生了。
 *
 * ── 被测的三件事 ──
 *   1. 默认值：[Features.autoStartOnLaunch] 默认 **false**，
 *      而且 load() 读不到这个键时也是 false（**不做迁移**：
 *      老机器上 monitor=true 是常态，不能把它当成「用户同意自动启动」）。
 *   2. 持久化：两个极性都要 save → load 原样回来。
 *   3. 守卫真值表：[Features.shouldAutoStartMonitor] 是启动路径唯一的判断入口，
 *      monitor=false → false、autoStart=false → false、两者都 true → true。
 *   4. [Features.any] **不受**这个开关影响：它只管启动行为，本身不产生动作。
 *
 * ── 为什么 StubPrefs / newContext 又抄了一份 ──
 *   [FeaturesPrefsTest] 和 [FeaturesIvyInboundTest] 里那两个替身都是文件内
 *   `private`（对本文件不可见）。抽公共工具类要改第三个文件，而这一轮的
 *   改动边界只允许碰这几个文件，所以照抄一份最小实现。
 *   ★ 三份替身的语义必须一致：写入先攒 pending、apply/commit 才落盘。
 */
class FeaturesAutoStartTest {

    // ────────────────────────── 测试替身 ──────────────────────────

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
    private class StubEditor(private val target: MutableMap<String, Any?>) :
        SharedPreferences.Editor {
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
    fun `auto start on launch defaults to off`() {
        // ★ 构造函数默认值：真实代码里的 `val autoStartOnLaunch: Boolean = false`
        assertFalse(Features().autoStartOnLaunch)
    }

    @Test
    fun `prefs without the key also load as off`() {
        // 全新安装 / 老版本机器：SharedPreferences 里根本没有这个键
        assertFalse(Features.load(newContext(StubPrefs())).autoStartOnLaunch)
    }

    @Test
    fun `monitor is still on by default but does not imply auto start`() {
        // 这两个开关必须互相独立：monitor 默认 true 是历史行为，
        // 但它**绝不能**从侧面把「启动时就自动跑」带回来 —— 那正是这次要修的东西。
        val f = Features.load(newContext(StubPrefs()))
        assertTrue(f.monitor)
        assertFalse(f.autoStartOnLaunch)
        assertFalse(Features.shouldAutoStartMonitor(f))
    }

    @Test
    fun `no migration from legacy monitor true to auto start`() {
        // 老机器上持久化里只有 monitor=true（没有新键）。
        // 若把 monitor=true 当成「用户认过自动启动」的授权，这次改动等于没改。
        val legacy = Features.load(newContext(StubPrefs(mapOf("monitor" to true))))
        assertTrue(legacy.monitor)
        assertFalse(legacy.autoStartOnLaunch)
        assertFalse(Features.shouldAutoStartMonitor(legacy))
    }

    // ────────────────────────── 守卫真值表 ──────────────────────────

    @Test
    fun `guard is false when monitor is off`() {
        assertFalse(
            Features.shouldAutoStartMonitor(
                Features(monitor = false, autoStartOnLaunch = false)
            )
        )
        // ★ monitor=false 时，即使勾了「启动时自动开始」也不跑（monitor 的语义是总闸）
        assertFalse(
            Features.shouldAutoStartMonitor(
                Features(monitor = false, autoStartOnLaunch = true)
            )
        )
    }

    @Test
    fun `guard is false when auto start is off`() {
        assertFalse(
            Features.shouldAutoStartMonitor(
                Features(monitor = true, autoStartOnLaunch = false)
            )
        )
    }

    @Test
    fun `guard is true only when both are on`() {
        assertTrue(
            Features.shouldAutoStartMonitor(
                Features(monitor = true, autoStartOnLaunch = true)
            )
        )
    }

    @Test
    fun `guard only looks at the two switches`() {
        // 真值表覆盖其余字段：别的功能全关也不影响「启动时要不要进监控」
        // （进监控之后再靠 Features.any 这道闸门决定跑不跑，那是另一回事）
        val allOff = Features(
            match = false, reply = false, miracleBell = false, squareProactive = false,
            greetings = false, squareComment = false, xhsReply = false,
            ivyComment = false, ivyCleanLikes = false, ivyInboundDryRun = false,
            monitor = true, autoStartOnLaunch = true,
        )
        assertTrue(Features.shouldAutoStartMonitor(allOff))
        assertFalse(Features.shouldAutoStartMonitor(allOff.copy(monitor = false)))
        assertFalse(Features.shouldAutoStartMonitor(allOff.copy(autoStartOnLaunch = false)))
    }

    // ────────────────────────── any：不受这个开关影响 ──────────────────────────

    @Test
    fun `any ignores auto start because it produces no action`() {
        // 这个开关只管「启动行为」，本身不产生任何动作，所以不能进 any。
        // 否则「全关 + 只勾启动自动跑」会让 any=true → 监控起来了但什么都不做。
        val quiet = Features(
            match = false, reply = false, miracleBell = false, squareProactive = false,
            greetings = false, squareComment = false, xhsReply = false,
            ivyComment = false, ivyCleanLikes = false, ivyInboundDryRun = false,
        )
        assertFalse(quiet.any)
        assertFalse(quiet.copy(autoStartOnLaunch = true).any)
        // 反过来：本来 any 就是 true 的配置，动这个开关也不会改变结果
        val loud = quiet.copy(reply = true)
        assertTrue(loud.any)
        assertTrue(loud.copy(monitor = false, autoStartOnLaunch = true).any)
        assertTrue(loud.copy(monitor = true, autoStartOnLaunch = false).any)
    }

    // ────────────────────────── save → load ──────────────────────────

    @Test
    fun `auto start survives save and load in both polarities`() {
        val ctx = newContext(StubPrefs())
        val base = Features.load(ctx)
        assertFalse(base.autoStartOnLaunch)

        // 打开：必须活下来，而且没有别的字段被顺手改坏（data class 相等）
        val on = base.copy(autoStartOnLaunch = true)
        Features.save(ctx, on)
        val back = Features.load(ctx)
        assertTrue(back.autoStartOnLaunch)
        assertEquals(on, back)

        // 再关掉：反方向也要活下来（不能出现「关不掉」的情况）
        val off = on.copy(autoStartOnLaunch = false)
        Features.save(ctx, off)
        val back2 = Features.load(ctx)
        assertFalse(back2.autoStartOnLaunch)
        assertEquals(off, back2)
    }

    @Test
    fun `saving writes the key to the prefs so the panel and the app agree`() {
        // 面板（SoulMateApp）和 MainActivity 都走 Features.save：
        // 只要键真的落盘了，下次启动读到的就是用户勾的那个值。
        val prefs = StubPrefs()
        val ctx = newContext(prefs)
        Features.save(ctx, Features.load(ctx).copy(autoStartOnLaunch = true))
        assertEquals(true, prefs.data["autoStartOnLaunch"])
        assertTrue(Features.load(ctx).autoStartOnLaunch)

        Features.save(ctx, Features.load(ctx).copy(autoStartOnLaunch = false))
        assertEquals(false, prefs.data["autoStartOnLaunch"])
        assertFalse(Features.load(ctx).autoStartOnLaunch)
    }

    @Test
    fun `toggling auto start does not disturb monitor`() {
        // 两个开关独立：改任何一个都不能改到另一个
        val a = Features(monitor = true, autoStartOnLaunch = false)
        assertTrue(a.copy(autoStartOnLaunch = true).monitor)
        val b = Features(monitor = false, autoStartOnLaunch = true)
        assertTrue(b.copy(monitor = true).autoStartOnLaunch)
        // 全字段 round-trip 里也不会互相污染
        val ctx = newContext(StubPrefs())
        val wanted = Features(monitor = false, autoStartOnLaunch = true)
        Features.save(ctx, wanted)
        val back = Features.load(ctx)
        assertFalse(back.monitor)
        assertTrue(back.autoStartOnLaunch)
    }
}
