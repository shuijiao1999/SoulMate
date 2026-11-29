package com.love.soulmate.engine

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [Features.load] / [Features.save] 的 round-trip 测试（纯 JVM，不连手机、不请求模型）。
 *
 * ── 为什么需要两个测试替身 ──
 * 单元测试跑在 JVM 上，classpath 里的 android.jar 只是**桩**：
 * `ContextWrapper(ctx)` 的构造器直接抛 `RuntimeException("Stub!")`，
 * SharedPreferences 的方法体也全是桩 —— 也就是说 Android 方法一个都不会真的执行。
 * 所以：
 *   1. [StubPrefs]：手写一份内存版 SharedPreferences（直接实现接口，不引 mock 框架）。
 *      它能被 [Features.save] 写、被 [Features.load] 读，等价于「持久化」。
 *   2. [newContext]：用 `Unsafe.allocateInstance` **跳过构造器**分配 [FakeContext]，
 *      因为唯一能拿到 prefs 的入口就是 `Context.getSharedPreferences`，
 *      而 ContextWrapper 的构造器在桩里必抛。只重写这一个方法。
 *
 * 被测的是**真的** Features.load / save 源码：默认值、23:30→02:00 迁移、
 * 每个开关、电量阈值这些口径一旦被改坏，这里就会红。
 */
class FeaturesPrefsTest {

    // ────────────────────────── 测试替身 ──────────────────────────

    /** 内存版 SharedPreferences：覆盖 load/save 用到的全部读写路径。 */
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
     *
     * 构造器 `ContextWrapper(null)` 在桩里必抛，所以这个类的构造器**永远不会被调用**
     * （见 [newContext]）；`bound` 是给「跳过构造器」的实例补上依赖的静态入口。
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
    fun `empty prefs fall back to the documented defaults`() {
        val f = Features.load(newContext(StubPrefs()))

        // 夜间免打扰：02:00–08:00（起点从 23:30 推到 02:00 之后的口径）
        assertEquals(Features.NIGHT_START_MIN, f.nightStart)
        assertEquals(Features.NIGHT_END_MIN, f.nightEnd)
        assertEquals("02:00–08:00", f.quietLabel())

        // 电量守护：低于 20% 停，到 80% 续
        assertEquals(BatteryGuard.DEFAULT_PAUSE_BELOW, f.batteryPauseBelow)
        assertEquals(BatteryGuard.DEFAULT_RESUME_AT, f.batteryResumeAt)

        // 几个易被改坏的默认：匹配默认关、回复/新招呼默认开、地区默认江浙沪
        assertFalse(f.match)
        assertTrue(f.reply)
        assertTrue(f.greetings)
        assertEquals(Features.DEFAULT_REGIONS, f.regions)
        assertEquals(Features.TYPE_DEFAULT_REGIONS, f.typeRegions)
        assertEquals(Features.DEFAULT_CLEAN_FACE_PASS, f.ivyCleanFacePass)

        // 全局「我喜欢类型」年龄默认值：2026-11-28 用户放宽到 22–27（原 24–26）
        assertEquals(22, f.typeAgeMin)
        assertEquals(27, f.typeAgeMax)
    }

    // ────────────────────────── 23:30 → 02:00 迁移 ──────────────────────────

    @Test
    fun `legacy 23_30 start is migrated to 02_00`() {
        // 老配置里存着 1410（23:30）—— 那是「没人改过的旧默认」，读出来要升到 120（02:00）
        assertEquals(
            Features.NIGHT_START_MIN,
            Features.load(newContext(StubPrefs(mapOf("nightStart" to 23 * 60 + 30)))).nightStart,
        )
        // 已经落盘成新默认（02:00）的，再读还是 02:00（幂等）
        assertEquals(
            Features.NIGHT_START_MIN,
            Features.load(newContext(StubPrefs(mapOf("nightStart" to Features.NIGHT_START_MIN))))
                .nightStart,
        )
        // 不是旧默认的值（将来有 UI 让人自己调）一律原样保留
        assertEquals(
            90,
            Features.load(newContext(StubPrefs(mapOf("nightStart" to 90)))).nightStart,
        )
    }

    @Test
    fun `saving the default night window does not make it look legacy`() {
        // save 会把 02:00 写回去；下一次 load 不能再把它当成老值改一遍
        val ctx = newContext(StubPrefs())
        Features.save(ctx, Features.load(ctx))
        val f = Features.load(ctx)
        assertEquals(Features.NIGHT_START_MIN, f.nightStart)
        assertEquals("02:00–08:00", f.quietLabel())
    }

    // ────────────────────────── 开关：两种极性都要活下来 ──────────────────────────

    @Test
    fun `every switch survives save and load in both polarities`() {
        val ctx = newContext(StubPrefs())
        val base = Features.load(ctx)

        val allOff = base.copy(
            match = false, reply = false, miracleBell = false, squareProactive = false,
            squareComment = false, portraitFilter = false, greetings = false,
            deleteDeadChats = false, previewSkip = false, nightMute = false,
            batteryGuard = false, multiReply = false, monitor = false, allAccounts = false,
            xhsReply = false, xhsReadProfile = false, ivyPortraitFilter = false,
            ivyComment = false, ivyCommentCity = false, ivyCleanLikes = false,
        )
        Features.save(ctx, allOff)
        assertEquals(allOff, Features.load(ctx))

        val allOn = allOff.copy(
            match = true, reply = true, miracleBell = true, squareProactive = true,
            squareComment = true, portraitFilter = true, greetings = true,
            deleteDeadChats = true, previewSkip = true, nightMute = true,
            batteryGuard = true, multiReply = true, monitor = true, allAccounts = true,
            xhsReply = true, xhsReadProfile = true, ivyPortraitFilter = true,
            ivyComment = true, ivyCommentCity = true, ivyCleanLikes = true,
        )
        Features.save(ctx, allOn)
        assertEquals(allOn, Features.load(ctx))
    }

    // ────────────────────────── 全字段 round-trip ──────────────────────────

    @Test
    fun `a non default config round trips without losing a field`() {
        val ctx = newContext(StubPrefs())
        val wanted = Features(
            match = true,
            reply = false,
            miracleBell = false,
            squareProactive = false,
            proactiveCount = 0,
            squareComment = true,
            squareCommentCount = 9,
            portraitFilter = true,
            greetings = false,
            deleteDeadChats = false,
            regions = setOf("广东", "四川"),
            deadChatDays = 7,
            previewSkip = false,
            nightMute = false,
            nightStart = 90,
            nightEnd = 420,
            batteryGuard = false,
            batteryPauseBelow = 15,
            batteryResumeAt = 70,
            multiReply = false,
            monitor = false,
            allAccounts = false,
            xhsReply = true,
            xhsDailyLimit = 2,
            xhsReadProfile = true,
            xhsMaxDays = 5,
            ivyCommentDaily = 4,
            ivyPortraitFilter = false,
            ivyComment = true,
            ivyCommentCity = false,
            ivyCleanLikes = true,
            // ★ 2026-11-28：这里是**唯一**被要求改动的一处既有测试 ——
            //   原来是 7，但「随机单人」改造把上限从 50 收到 5（见 Features.CLEAN_MAX_MAX），
            //   7 已是非法的持久化值，save() 会夹成 5，round-trip 断言必然失败。
            //   round-trip 的本意是「非默认值原样回来」，换成 4 完全保留这个意图
            //   （4 ≠ 默认值 1，且合法）。没有删任何断言。
            ivyCleanMax = 4,
            ivyCleanFacePass = 3,
            // 下限用 23 而不是 22：22 已经是 2026-11-28 之后的默认值，
            // 拿它做「非默认值 round-trip」就测不出什么了。23 合法且 != 默认值。
            typeAgeMin = 23,
            typeAgeMax = 30,
            typeHeightMin = 150,
            typeHeightMax = 180,
            typePortraitPass = 70,
            typeRegions = setOf("北京"),
        )

        Features.save(ctx, wanted)
        // data class 相等 = 每个字段（含 Set）都原样回来了
        assertEquals(wanted, Features.load(ctx))
    }

    // ────────────────────────── 电量阈值 ──────────────────────────

    @Test
    fun `battery thresholds round trip and illegal persisted values are clamped`() {
        val ctx = newContext(StubPrefs())
        Features.save(ctx, Features.load(ctx).copy(batteryPauseBelow = 30, batteryResumeAt = 90))
        val f = Features.load(ctx)
        assertEquals(30, f.batteryPauseBelow)
        assertEquals(90, f.batteryResumeAt)

        // 手改 prefs 出来的非法组合（pauseBelow 高于上限、resumeAt 低于 pauseBelow）：
        // 读出来必须夹成 pauseBelow=50、resumeAt=50+10，否则会「一直暂停永远不恢复」
        val bad = Features.load(
            newContext(StubPrefs(mapOf("batteryPauseBelow" to 90, "batteryResumeAt" to 10)))
        )
        assertEquals(BatteryGuard.PAUSE_MAX, bad.batteryPauseBelow)
        assertEquals(BatteryGuard.PAUSE_MAX + BatteryGuard.RESUME_GAP, bad.batteryResumeAt)
    }
}
