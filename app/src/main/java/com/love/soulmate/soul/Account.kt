package com.love.soulmate.soul

import com.love.soulmate.core.Env
import com.love.soulmate.core.Screen
import com.love.soulmate.core.Shell
import com.love.soulmate.core.Ui
import com.love.soulmate.core.UiNode

/**
 * 目标应用 账号档案。
 *
 * 设计变更（2026-11-23）：
 *   早期按「Android 用户空间」分数据（handled_u0 / handled_u900），
 *   但那套要操作分身，容易破坏数据，已经废弃。
 *
 *   现在改用 **目标应用 自带的「切换账号」**：
 *   用户在 目标应用 里切换，App 只负责识别「当前是哪个昵称」，
 *   然后所有状态（已回复记录 / 发送限流 / 匹配记录）按昵称分文件。
 *
 *   好处：
 *     · App 不碰登录、不碰用户空间 —— 零风险
 *     · 无论原生多账号还是分身，只要 目标应用 能切过去，App 就能识别
 *     · 各账号数据完全隔离，不会串
 */
/** Soul「切换账号」页里的一个账号 */
data class SoulAccount(
    val nickname: String,
    val selected: Boolean,
    val cx: Int,
    val cy: Int,
)

/**
 * Soul「奖励广告弹层」的关闭目标（纯数据，方便单测直接断言坐标）。
 *
 * ── 为什么要有这个类型（2026-11-29）──
 *   该弹层是 Soul 里**第三方广告 SDK** 自己的一个独立 APPLICATION 窗口
 *   （`ty=APPLICATION` + `fl=DIM_BEHIND`）。它一出现，主界面那个
 *   `BASE_APPLICATION` 窗口就被标成不可见，u2 的 dumpWindowHierarchy
 *   **只返回弹层节点** —— `meTextView` / `iv_switch_account` 全都不在树里。
 *   表现就是从第 2 轮起 `Account: 打不开切换页`，每轮 0 回复。
 *
 *   关闭顺序：`img_close`（点左边缘）→ `tv_cancel`（放弃奖励）→ 返回键兜底。
 *   `tv_sure`（立即领取）**绝对不能点**，点了会跳去看视频，把整轮流程拖走。
 */
sealed class RewardAdCloseTarget {
    /** 首选：`img_close`，坐标已按「左边缘」算好（x = x1 + 5） */
    data class Click(val x: Int, val y: Int) : RewardAdCloseTarget()

    /** 次选：`tv_cancel`（文案「放弃奖励」），按按钮中心点 */
    data class FallbackCancel(val x: Int, val y: Int) : RewardAdCloseTarget()

    /** 兜底：有广告容器但没有任何关闭按钮 → 按一次返回 */
    object UseBack : RewardAdCloseTarget()
}

/**
 * 奖励弹层的根 rid（广告 SDK 的容器，最准的判据）。
 *
 * ★ `flAdBindingContent` 是 `tslAdLayout` 的子容器，两个都留着是为了
 *   抗「SDK 改版只留一层」这种情况；任一命中即判真。
 */
private val REWARD_AD_ROOT_RIDS = listOf("tslAdLayout", "flAdBindingContent")

/**
 * 文本兜底判据里的关键词。
 *
 * ★ 只用「领取」「放弃」这种**活动语义**词，不用「查看」「确定」这类通用词，
 *   也不含任何昵称 / 手机号 / 聊天内容 —— 这个函数只认弹层结构。
 */
private val REWARD_AD_TEXT_MARKS = listOf("领取", "放弃")

/**
 * 「主界面回来了」的特征节点。
 *
 * 关掉弹层后用它复验，避免「以为关了其实只是页面还没重绘」。
 */
private val SOUL_MAIN_RIDS = listOf(
    "meTextView",          // 底部「自己」tab 文字
    "iv_switch_account",   // 「自己」页左上角切换图标
    "main_tab_msg",        // 底部「聊天」tab 容器
    "main_tab_msg_text",   // 底部「聊天」tab 文字
    "main_tab_square",     // 底部「广场」tab
)

/**
 * 这份 XML 是不是 Soul 的奖励广告弹层？
 *
 * 判据四级（按优先级，任一命中即真）：
 *   ① 根 rid == `tslAdLayout`
 *   ② 根 rid == `flAdBindingContent`
 *   ③ `img_close` && `tv_sure` && `tv_cancel` **三者同现**
 *   ④ `img_close` && `tv_cancel` 同现，且 `tv_title`/`tv_desc` 文本含「领取」「放弃」
 *
 * ★★ 匹配禁区（踩过的坑）★★
 *   - **绝不能单独用 `iv_close`**：「自己」页 RecyclerView 里那张**内嵌广告卡片**
 *     也有 `iv_close`，它随列表滚动、不遮挡、不阻塞，点它反而点错东西。
 *   - **绝不能拿 `tv_sure` 当关闭目标**：那是「立即领取」。
 *
 * @param xml u2 / uiautomator 的原始 XML（纯字符串，不碰设备，可单测）
 */
fun isRewardAd(xml: String): Boolean = isRewardAdNodes(Ui.parse(xml))

/** 同 [isRewardAd]，但直接吃已解析好的节点列表（省一次解析） */
fun isRewardAdNodes(ns: List<UiNode>): Boolean {
    if (ns.isEmpty()) return false
    val rids = ns.mapTo(HashSet(ns.size)) { it.rid }

    // ① / ② 广告容器专属 rid —— 最准
    if (REWARD_AD_ROOT_RIDS.any { rids.contains(it) }) return true

    val hasClose = rids.contains("img_close")
    val hasSure = rids.contains("tv_sure")
    val hasCancel = rids.contains("tv_cancel")

    // ③ rid 组合：三者同现才算（少一个就可能是别的对话框）
    if (hasClose && hasSure && hasCancel) return true

    // ④ 文本兜底：只在 rid 全失效时用，且必须两按钮同现
    if (hasClose && hasCancel) {
        return ns.any { n ->
            (n.rid == "tv_title" || n.rid == "tv_desc") &&
                    REWARD_AD_TEXT_MARKS.any { n.text.contains(it) }
        }
    }
    return false
}

/**
 * 算出该点哪里才能关掉它；不是弹层则返回 null（调用方据此不做任何动作）。
 *
 * 坐标理由：`img_close` 的 bounds 实测 `[0,1436][144,1580]`，是屏幕左侧一根竖条。
 *   **点左边缘 `x1 + 5`**，沿用 `SoulBot.killGiftWall()` 2026-11-26 的教训：
 *   屏幕右边缘 x≥1076 盖着 RustDesk 输入法浮窗 + 系统无障碍菜单，
 *   点按钮中心可能被浮窗吃掉。这个按钮本身靠左，但统一用左边缘更稳。
 *
 * @param xml 原始 XML
 */
fun rewardAdCloseTarget(xml: String): RewardAdCloseTarget? =
    rewardAdCloseTargetNodes(Ui.parse(xml))

/** 同 [rewardAdCloseTarget]，吃已解析好的节点列表 */
fun rewardAdCloseTargetNodes(ns: List<UiNode>): RewardAdCloseTarget? {
    if (!isRewardAdNodes(ns)) return null

    // 首选：img_close 左边缘
    ns.firstOrNull { it.rid == "img_close" }?.let {
        return RewardAdCloseTarget.Click(it.x1 + 5, it.cy)
    }
    // 次选：tv_cancel（「放弃奖励」），rid 优先，文本兜底
    val cancel = ns.firstOrNull { it.rid == "tv_cancel" }
        ?: ns.firstOrNull { it.text.contains("放弃") }
    if (cancel != null) return RewardAdCloseTarget.FallbackCancel(cancel.cx, cancel.cy)

    // 兜底：有容器没有按钮
    return RewardAdCloseTarget.UseBack
}

/**
 * 主界面特征节点在不在？（关完弹层后的复验用）
 *
 * ★ 为什么不能只判「`tslAdLayout` 不在了」：
 *   弹层是独立窗口，它消失和主窗口重绘之间有时间差。
 *   只看前者会把「页面还没回来」误判成「已经好了」。
 */
fun hasSoulMainUi(xml: String): Boolean = hasSoulMainUiNodes(Ui.parse(xml))

/** 同 [hasSoulMainUi]，吃已解析好的节点列表 */
fun hasSoulMainUiNodes(ns: List<UiNode>): Boolean =
    ns.any { SOUL_MAIN_RIDS.contains(it.rid) }

data class Account(
    val nickname: String,
    val firstSeenAt: Long = 0,
) {
    /** 用于文件名的安全 key */
    val key: String
        get() = nickname.replace(Regex("""[\\/:*?"<>|\s]"""), "_").take(30)

    companion object {
        private const val PREFS = "accounts"
        private const val KEY_CURRENT = "current"
        private const val KEY_LIST = "list"

        /**
         * 打开 Soul 原生的「切换账号」页并读出账号列表。
         *
         * 入口（2026-11-27 真机实测，Redmi）：「自己」页左上角 rid=iv_switch_account。
         * 页面结构：
         *   main_title「切换账号」 right_btn「管理」← 管理里有删除账号，绝不点
         *   每行：iv_avatar / tv_nick（昵称）/ iv_selected（当前账号才有）
         *   末行：「添加账号」
         *
         * @return 账号列表（只含真账号，不含「添加账号」）；打不开页面返回 null
         */
        fun readSoulAccounts(): List<SoulAccount>? {
            // ★ 整体超时保护（2026-11-27 实测：u2 偶发无响应时，Ui.snap → ensure →
            //   startServer 会在多个端口上静默重试好几分钟，期间一行日志都没有）。
            //   账号列表是个「锦上添花」的操作，绝不能让它把整个 App 卡死。
            val box = java.util.concurrent.LinkedBlockingQueue<Result<List<SoulAccount>?>>()
            val worker = Thread {
                val result = try {
                    Result.success(readSoulAccountsWithRetry())
                } catch (t: Throwable) {
                    Result.failure(t)
                }
                box.put(result)
            }
            worker.isDaemon = true
            worker.name = "read-accounts"
            worker.start()
            val result = try {
                box.poll(30, java.util.concurrent.TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                null
            }
            if (result == null && worker.isAlive) {
                android.util.Log.w("SoulMate", "Account: 读账号列表 30 秒没回来，放弃（u2 可能没响应）")
            }
            // 读不到 → 用缓存（多账号轮跑靠它兜底，不至于整轮退回单账号）
            return result?.getOrNull() ?: cachedAccounts()
        }

        /** 读账号列表：失败重试一次（首次常被顶部消息通知卡片挡住） */
        private fun readSoulAccountsWithRetry(): List<SoulAccount>? {
            var r = readSoulAccountsInner()
            if (r == null || r.isEmpty()) {
                android.util.Log.w("SoulMate", "Account: 第一次没读到，关掉可能的弹窗再试一次")
                try {
                    Ui.back()
                    Thread.sleep(1200)
                    SoulBot.gotoMain()
                } catch (_: Throwable) {
                }
                r = readSoulAccountsInner()
            }
            if (!r.isNullOrEmpty()) saveAccounts(r)
            return r
        }

        /** 缓存上次读到的账号列表（跨轮复用，读不到时兜底） */
        private fun saveAccounts(list: List<SoulAccount>) {
            val ctx = Env.context() ?: return
            val names = list.map { it.nickname }
            val selected = list.firstOrNull { it.selected }?.nickname ?: ""
            ctx.getSharedPreferences(PREFS, 0).edit()
                .putString("switch_list", names.joinToString("\u0001"))
                .putString("switch_selected", selected)
                .apply()
        }

        /** 读缓存的账号列表；返回时把「当前账号」按 lastKnown() 重新标一遍 */
        private fun cachedAccounts(): List<SoulAccount>? {
            val ctx = Env.context() ?: return null
            val raw = ctx.getSharedPreferences(PREFS, 0)
                .getString("switch_list", "") ?: ""
            if (raw.isBlank()) return null
            val cur = lastKnown()
            val list = raw.split("\u0001").filter { isValidNickname(it) }.map {
                SoulAccount(it, it == cur, 0, 0)
            }
            if (list.isEmpty()) return null
            android.util.Log.i("SoulMate", "Account: 用缓存的账号列表 ${list.joinToString { it.nickname }}")
            return list
        }

        /**
         * 关掉 Soul 的「奖励广告弹层」（2026-11-29，从第 2 轮起每轮 0 回复的真凶）。
         *
         * ── 现场 ──
         *   Soul 被 `am start` 从后台拉回前台时会弹这个全屏奖励弹层（广告 SDK）。
         *   它是**独立的 APPLICATION 窗口** + `DIM_BEHIND`，一亮起来主界面窗口就
         *   被标成不可见，`Ui.snap()` 只拿得到弹层那 20 个节点 —— `meTextView`
         *   不在里面，于是 [readSoulAccountsStay] 立刻 return null，
         *   上层打出 `Account: 打不开切换页`，一个账号都切不动。
         *
         * ── 流程（判据 → 关 → 复验，最多 2 轮）──
         *   ① 不是弹层：直接 false，**不点、不 sleep、不再 dump**
         *   ② 是弹层：点 `img_close` 左边缘（见 [rewardAdCloseTarget] 的坐标理由），
         *      没有就点 `tv_cancel`（「放弃奖励」），都没有才按返回
         *   ③ sleep 1500 → 重新 dump → 复验「弹层没了」；顺带记一行主界面有没有回来
         *      （★ 主界面没回来**不算失败**：弹层也可能压在对话页 / 用户主页上，
         *        那些页面本来就没有底部 tab，这时再按 back 会把页面退坏）
         *   ④ 没关掉：按一次返回，再判一轮
         *
         * ★ 绝不点 `tv_sure`（立即领取）—— 会跳去看视频，把整轮流程拖走。
         * ★ 关不掉时**明确打日志**而不是静默返回，方便下次第一时间发现 rid 又改版了。
         *
         * @return 是否「现在可以确定没有这个弹层了」
         */
        fun dismissRewardAd(): Boolean = dismissRewardAdNodes(Ui.snap())

        /** 同 [dismissRewardAd]，但吃一份**已经 dump 好**的树（调用方省一次 dump） */
        fun dismissRewardAdNodes(ns0: List<UiNode>): Boolean {
            return try {
                var cur = ns0
                // 先判一次：不是弹层就立刻走人（这是高频路径，绝不能有任何额外动作）
                if (rewardAdCloseTargetNodes(cur) == null) return false

                repeat(2) { round ->
                    val target = rewardAdCloseTargetNodes(cur)
                    if (target == null) {
                        // 上一轮的动作生效了（比如按 back 之后弹层没了）
                        android.util.Log.i(
                            "SoulMate",
                            "Account: 奖励弹层已关掉（第 ${round} 轮复验时已不在，" +
                                    "当前 ${Ui.currentActivity()}）"
                        )
                        return true
                    }
                    val where = when (target) {
                        is RewardAdCloseTarget.Click -> {
                            Ui.tap(target.x, target.y)
                            "img_close 左边缘 (${target.x},${target.y})"
                        }
                        is RewardAdCloseTarget.FallbackCancel -> {
                            Ui.tap(target.x, target.y)
                            "tv_cancel「放弃奖励」(${target.x},${target.y})"
                        }
                        RewardAdCloseTarget.UseBack -> {
                            Ui.back()
                            "没有关闭按钮，按返回"
                        }
                    }
                    android.util.Log.i(
                        "SoulMate",
                        "Account: 关掉奖励弹层（第 ${round + 1} 次，点 $where）"
                    )
                    // 弹层是独立窗口，消失后主窗口重绘要时间
                    Thread.sleep(1500)
                    cur = Ui.snap()
                    if (!isRewardAdNodes(cur)) {
                        if (hasSoulMainUiNodes(cur)) {
                            android.util.Log.i(
                                "SoulMate",
                                "Account: 奖励弹层已关掉，主界面回来了" +
                                        "（当前 ${Ui.currentActivity()}）"
                            )
                        } else {
                            // ★ 只把「没认出主界面」记下来，**不**再按 back：
                            //   弹层也可能压在对话页 / 用户主页上，那些页面本来就没有
                            //   底部 tab 的 rid。这时按 back 会把页面退坏，比不做更糟。
                            //   页面该往哪走交给 gotoMain 后面的逻辑判断。
                            android.util.Log.i(
                                "SoulMate",
                                "Account: 奖励弹层已关掉（没认出主界面特征，" +
                                        "可能在别的页面，当前 ${Ui.currentActivity()}）"
                            )
                        }
                        return true
                    }
                    android.util.Log.w(
                        "SoulMate",
                        "Account: 奖励弹层这一轮没关掉（弹层还在=true，" +
                                "主界面=${hasSoulMainUiNodes(cur)}）"
                    )
                    // 没关掉：按一次返回，下一轮再判（DIM 对话框可能吃掉返回，所以只当兜底）
                    if (round == 0) {
                        Ui.back()
                        Thread.sleep(1200)
                        cur = Ui.snap()
                        if (!isRewardAdNodes(cur)) {
                            android.util.Log.i(
                                "SoulMate",
                                "Account: 奖励弹层已关掉（按返回后消失，" +
                                        "当前 ${Ui.currentActivity()}）"
                            )
                            return true
                        }
                    }
                }
                android.util.Log.w(
                    "SoulMate",
                    "Account: 奖励弹层关不掉（2 轮都没成，可能 rid 改版了）"
                )
                false
            } catch (t: Throwable) {
                android.util.Log.w("SoulMate", "Account: 关奖励弹层出错 ${t.message}")
                false
            }
        }

        private fun readSoulAccountsInner(): List<SoulAccount>? {
            return try {
                // ① 回到主界面再点「自己」（从别的页面直接找 meTextView 会找不到）
                if (!SoulBot.gotoMain()) return null
                // ★ 止血（2026-11-29）：gotoMain 会因为「Soul 在前台且是 MainActivity」
                //   提前 return true，但那时屏幕上可能正压着奖励广告弹层 ——
                //   弹层在的时候 dump 里根本没有 meTextView。所以进任何 dump 之前先清场。
                dismissRewardAd()
                val ns = Ui.snap()
                val me = ns.firstOrNull { it.rid == "meTextView" }
                    ?: return null
                Ui.tap(me.cx, me.cy)
                Thread.sleep(2500)

                // ② 左上角切换图标
                val sw = Ui.snap().firstOrNull { it.rid == "iv_switch_account" }
                    ?: run {
                        SoulBot.gotoMain()
                        return null
                    }
                Ui.tap(sw.cx, sw.cy)
                Thread.sleep(2500)

                // ③ 读列表：每个 tv_nick 一行，同一行右侧有 iv_selected 表示当前账号
                val page = Ui.snap()
                if (page.none { it.rid == "main_title" && it.text.trim() == "切换账号" }) {
                    android.util.Log.w("SoulMate", "Account: 切换账号页没打开")
                    SoulBot.gotoMain()
                    return null
                }
                val list = ArrayList<SoulAccount>()
                for (nick in page.filter { it.rid == "tv_nick" && it.text.isNotBlank() }) {
                    val name = nick.text.trim()
                    if (!isValidNickname(name)) continue
                    val selected = page.any {
                        it.rid == "iv_selected" && kotlin.math.abs(it.cy - nick.cy) < 60
                    }
                    list.add(SoulAccount(name, selected, nick.cx, nick.cy))
                }
                android.util.Log.i("SoulMate", "Account: Soul 里已登录 ${list.size} 个账号：${list.joinToString { it.nickname }}")
                // 读完了先退回主界面（不留在切换页，避免后面流程点到「管理」）
                SoulBot.gotoMain()
                list
            } catch (t: Throwable) {
                android.util.Log.w("SoulMate", "Account: 读账号列表失败 ${t.message}")
                try { SoulBot.gotoMain() } catch (_: Throwable) {}
                null
            }
        }

        /**
         * 切换到指定账号（一键）。
         *
         * 流程：打开切换页 → 找到那一行（tv_nick == 目标）→ 点 → 等 Soul 重载 →
         * 读「自己」页昵称校验。校验对不上返回 false（绝不谎报成功）。
         *
         * @return 切换并校验成功
         */
        fun switchTo(nickname: String): Boolean {
            val target = nickname.trim()
            if (!isValidNickname(target)) return false
            // 同样加整体超时（切换页上卡住比读列表更糟）
            val box = java.util.concurrent.LinkedBlockingQueue<Boolean>()
            val worker = Thread {
                try { box.put(switchToInner(target)) } catch (_: Throwable) { box.put(false) }
            }
            worker.isDaemon = true
            worker.name = "switch-account"
            worker.start()
            val r = try {
                box.poll(60, java.util.concurrent.TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                null
            }
            return r ?: false
        }

        private fun switchToInner(target: String): Boolean {
            return try {
                val accounts = readSoulAccountsStay()
                if (accounts == null) {
                    android.util.Log.w("SoulMate", "Account: 打不开切换页")
                    false
                } else {
                    val row = accounts.firstOrNull { it.nickname == target }
                    when {
                        row == null -> {
                            android.util.Log.w("SoulMate", "Account: 切换页里没有「$target」")
                            SoulBot.gotoMain()
                            false
                        }
                        row.selected -> {
                            android.util.Log.i("SoulMate", "Account: 已经是「$target」，不用切")
                            SoulBot.gotoMain()
                            true
                        }
                        else -> {
                            Ui.tap(row.cx, row.cy)
                            Thread.sleep(6000)           // Soul 切账号要重载
                            // 校验：读「自己」页昵称，对不上不算成功
                            val now = readCurrent()
                            if (now == target) {
                                setCurrent(now)
                                android.util.Log.i("SoulMate", "Account: 已切换到「$target」")
                                true
                            } else {
                                android.util.Log.w("SoulMate", "Account: 切换后读到的是「$now」，不是「$target」")
                                false
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                android.util.Log.w("SoulMate", "Account: 切换失败 ${t.message}")
                false
            }
        }

        /** 同 readSoulAccounts，但读完**留在**切换页（给 switchTo 接着点选用） */
        private fun readSoulAccountsStay(): List<SoulAccount>? {
            if (!SoulBot.gotoMain()) return null
            // ★ 止血点（2026-11-29）：这里是本次故障的**精确位置**。
            //   gotoMain() 因「Soul 在前台 + MainActivity」提前 return true，
            //   但屏幕上可能正压着奖励广告弹层 → 下一行 dump 只有弹层节点 →
            //   找不到 meTextView → return null → 上层「打不开切换页」。
            //   所以必须在第一次 snap() 之前清场。
            dismissRewardAd()
            val ns = Ui.snap()
            val me = ns.firstOrNull { it.rid == "meTextView" } ?: return null
            Ui.tap(me.cx, me.cy)
            Thread.sleep(2500)
            val sw = Ui.snap().firstOrNull { it.rid == "iv_switch_account" } ?: run {
                // ★ 二次机会：点「自己」之后弹层才起来的情况（慢一点的那种）
                dismissRewardAd()
                SoulBot.gotoMain()
                return readSoulAccountsStayRetry()
            }
            Ui.tap(sw.cx, sw.cy)
            Thread.sleep(2500)
            val page = Ui.snap()
            if (page.none { it.rid == "main_title" && it.text.trim() == "切换账号" }) {
                dismissRewardAd()
                return null
            }
            val list = ArrayList<SoulAccount>()
            for (nick in page.filter { it.rid == "tv_nick" && it.text.isNotBlank() }) {
                val name = nick.text.trim()
                if (!isValidNickname(name)) continue
                val selected = page.any { it.rid == "iv_selected" && kotlin.math.abs(it.cy - nick.cy) < 60 }
                list.add(SoulAccount(name, selected, nick.cx, nick.cy))
            }
            return list
        }

        /**
         * [readSoulAccountsStay] 的一次重试（只走一遍主流程，不再递归）。
         *
         * ★ 为什么要单独抽：原来 `?: return null` 的地方，弹层可能是**点完「自己」
         *   之后**才起来的，一次机会不够；但递归回 [readSoulAccountsStay] 又会有
         *   弹层一直关不掉时无限重入的风险，所以这里只给一次。
         */
        private fun readSoulAccountsStayRetry(): List<SoulAccount>? {
            return try {
                dismissRewardAd()
                val ns = Ui.snap()
                val me = ns.firstOrNull { it.rid == "meTextView" } ?: return null
                Ui.tap(me.cx, me.cy)
                Thread.sleep(2500)
                val sw = Ui.snap().firstOrNull { it.rid == "iv_switch_account" } ?: return null
                Ui.tap(sw.cx, sw.cy)
                Thread.sleep(2500)
                val page = Ui.snap()
                if (page.none { it.rid == "main_title" && it.text.trim() == "切换账号" }) return null
                val list = ArrayList<SoulAccount>()
                for (nick in page.filter { it.rid == "tv_nick" && it.text.isNotBlank() }) {
                    val name = nick.text.trim()
                    if (!isValidNickname(name)) continue
                    val selected = page.any {
                        it.rid == "iv_selected" && kotlin.math.abs(it.cy - nick.cy) < 60
                    }
                    list.add(SoulAccount(name, selected, nick.cx, nick.cy))
                }
                list
            } catch (t: Throwable) {
                android.util.Log.w("SoulMate", "Account: 重试读切换页失败 ${t.message}")
                null
            }
        }

        /**
         * 昵称合法性校验。
         *
         * ── 为什么需要（2026-11-24 严重 bug）──
         * 悬浮球文字「■ 停止」被误存成账号名：
         *   `<string name="current">■ 停止</string>`
         *
         * 后果：所有状态文件都变成 `sent_msg_■_停止.json`，
         * 之前「某账号」账号的记录全部失效 → 大量重复回复风险。
         *
         * 根因：悬浮窗是独立 Window，u2 dump 会把它读进来，
         * 而「自己」页的昵称识别走了兜底分支，把任意短文本都当了昵称。
         *
         * 这里加一道最后防线：**任何来源的昵称都要过这个校验**。
         */
        private fun isValidNickname(s: String): Boolean {
            val t = s.trim()
            if (t.length !in 1..16) return false
            // 不能含图形符号（悬浮球/图标文字常见）
            if (t.any { it in "■□●○▶◀◆◇★☆▲△" }) return false
            // 不能是纯符号/纯空白
            if (t.none { it.isLetterOrDigit() || it in '\u4e00'..'\u9fff' }) return false
            // 不能是已知的非昵称文本
            val bad = listOf("停止", "SoulMate", "再点一次", "自己", "聊天",
                             "广场", "星球", "发布", "通讯录")
            if (bad.any { t == it || t.contains(it) && t.length < 8 }) return false
            return true
        }

        /** 读上次识别到的账号名（App 启动时用，不必马上读屏） */
        fun lastKnown(): String {
            val ctx = Env.context() ?: return ""
            val v = ctx.getSharedPreferences(PREFS, 0)
                .getString(KEY_CURRENT, "") ?: ""
            // ★ 脏数据自动清理：读到不认识的直接当没有
            if (v.isNotBlank() && !isValidNickname(v)) {
                android.util.Log.w("SoulMate", "Account: 清理脏账号名「$v」")
                ctx.getSharedPreferences(PREFS, 0).edit()
                    .remove(KEY_CURRENT).apply()
                return ""
            }
            return v
        }

        fun setCurrent(nickname: String) {
            val name = nickname.trim()
            if (name.isBlank()) return
            // ★ 关键：不合法的昵称一律拒绝写入
            if (!isValidNickname(name)) {
                android.util.Log.w("SoulMate", "Account: 拒绝写入非法昵称「$name」")
                return
            }
            val ctx = Env.context() ?: return
            val sp = ctx.getSharedPreferences(PREFS, 0)
            val list = (sp.getStringSet(KEY_LIST, emptySet()) ?: emptySet()).toMutableSet()
            // 顺手清理列表里的脏数据
            list.removeAll { !isValidNickname(it) }
            list.add(name)
            sp.edit()
                .putString(KEY_CURRENT, name)
                .putStringSet(KEY_LIST, list)
                .apply()
        }

        /** 历史上识别过的所有账号名 */
        fun knownList(): List<String> {
            val ctx = Env.context() ?: return emptyList()
            return (ctx.getSharedPreferences(PREFS, 0)
                .getStringSet(KEY_LIST, emptySet()) ?: emptySet()).toList().sorted()
        }

        /**
         * **配置里登记的全部账号昵称**（2026-11-28 复核「④」新增）。
         *
         * ── 为什么需要它 ──
         *   [knownList] 只在**账号校验通过**时由 [setCurrent] 写入，
         *   所以**首轮**它可能只有一个账号（甚至空）。而 [com.love.soulmate.engine.Orchestrator.isOwnAccountNick]
         *   靠这份名单过滤「Soul 会话列表里出现的我自己另一个账号」——
         *   首轮名单不全 → 那个「自己」的会话会被当成普通 peer，
         *   于是同一段对话被两个账号各读一遍、各回一次（审计 §2.2 的跨账号重复）。
         *
         * ── 数据来源（都**不需要**先验证，写在本地就是已知的）──
         *   ① `switch_list`：每轮 [readSoulAccounts] 成功后由 [saveAccounts] 写入，
         *      里面是 Soul「切换账号」页读到的**全部**昵称。它在本轮开始时就已经写好了
         *      （`Orchestrator.runOnceInner` 先读账号列表，再跑回复阶段），
         *      所以**首轮就能拿到完整名单**。
         *   ② [knownList]：历史上验证过的（补充，防止 switch_list 被清掉）。
         *   ③ [lastKnown]：当前账号（兜底）。
         *
         * ★ 一律过 [isValidNickname]：老版本可能存过脏数据（「■ 停止」那种），
         *   不过这一关的话，脏昵称会反过来把正常 peer 误判成「自己」→ 漏回复。
         */
        fun configuredNicks(): List<String> {
            val out = LinkedHashSet<String>()
            try {
                val ctx = Env.context()
                if (ctx != null) {
                    val raw = ctx.getSharedPreferences(PREFS, 0)
                        .getString("switch_list", "") ?: ""
                    raw.split("\u0001").forEach { n ->
                        val t = n.trim()
                        if (isValidNickname(t)) out.add(t)
                    }
                }
            } catch (_: Throwable) {
            }
            try {
                knownList().forEach { n ->
                    val t = n.trim()
                    if (isValidNickname(t)) out.add(t)
                }
            } catch (_: Throwable) {
            }
            try {
                val cur = lastKnown().trim()
                if (isValidNickname(cur)) out.add(cur)
            } catch (_: Throwable) {
            }
            return out.toList()
        }

        /**
         * 实地读当前账号昵称：点「自己」tab → 读昵称节点。
         *
         * 实测节点（模拟器 1080x2340 + 真机 1600x2560 都验证过）：
         *   rid=tv_me_sign  → 昵称（如「某账号」）
         *   rid=tvLongSignature → 签名
         *   rid=me_time → 天数（如「987天」）
         * 有精确 rid 就绝不用位置猜。
         */
        fun readCurrent(): String {
            return try {
                val ns = Ui.snap()
                val me = ns.firstOrNull { it.rid == "meTextView" }
                    ?: ns.firstOrNull { it.text == "自己" && it.y1 > Screen.height() * 0.82 }
                if (me == null) return ""
                Ui.tap(me.cx, me.cy)
                Thread.sleep(2500)

                val pn = Ui.snap()

                // ① 最优：直接用确定的 rid
                pn.firstOrNull { it.rid == "tv_me_sign" && it.text.isNotBlank() }
                    ?.let { return it.text.trim() }

                // ② 退而求其次：找「自己」页里最靠上的短文本（排除 UI 噪音）
                val SKIP = listOf(
                    "免费测测", "立即揭秘", "关注", "被关注", "看过我",
                    "我的展示标识", "+", "Ta ", "数字藏馆", "Soul币中心",
                    "超级星人", "个性商城", "娱乐中心", "瞬间", "视频", "收藏",
                    "未设置", "已读就回", "切换账号", "设置", "IP属地",
                    // ★ 自己 App 的悬浮球文字（踩坑 2026-11-24）
                    //   悬浮窗是独立 Window，u2 dump 会读进来，
                    //   它落在「自己」页顶部区域时会被当成昵称。
                    //   实测账号被读成「■ 停止」。
                    "停止", "■", "SoulMate", "再点一次"
                )
                val cand = pn.filter { n ->
                    val t = n.text.trim()
                    t.length in 1..15 &&
                            t.none { it.isDigit() } &&
                            !SKIP.any { s -> t.contains(s) } &&
                            !t.endsWith("天") && !t.endsWith("前") &&
                            // 额外：昵称不会含这些符号
                            !t.contains("■") && !t.contains("●") && !t.contains("▶") &&
                            n.y1 in (Screen.height() * 0.15).toInt()..(Screen.height() * 0.40).toInt()
                }.minByOrNull { it.y1 }
                cand?.text?.trim() ?: ""
            } catch (_: Throwable) {
                ""
            }
        }

        /**
         * 打开 目标应用的「切换账号」页面，供用户手动切换。
         * 路径：自己 tab → 设置 → 切换账号
         * 找不到就返回 false，让用户自己找。
         */
        fun openSwitchAccount(): Boolean {
            return try {
                // 1. 点「自己」
                val ns = Ui.snap()
                val me = ns.firstOrNull { it.rid == "meTextView" }
                    ?: ns.firstOrNull { it.text == "自己" && it.y1 > Screen.height() * 0.85 }
                if (me != null) {
                    Ui.tap(me.cx, me.cy)
                    Thread.sleep(2500)
                }

                // 2. 找「设置」入口（齿轮或文字）
                val ns2 = Ui.snap()
                val gear = ns2.firstOrNull {
                    it.text.trim() == "设置" || it.rid == "settingImageView" ||
                            it.rid == "iv_setting" || it.rid == "settings"
                }
                if (gear != null) {
                    Ui.tap(gear.cx, gear.cy)
                    Thread.sleep(2500)
                } else {
                    // 兜底：设置图标通常在右上角
                    Ui.tap(Screen.px(0.92), Screen.py(0.055))
                    Thread.sleep(2500)
                }

                // 3. 滚到「切换账号」
                repeat(5) {
                    val ns3 = Ui.snap()
                    val sw = ns3.firstOrNull { it.text.trim() == "切换账号" }
                    if (sw != null) {
                        Ui.tap(sw.cx, sw.cy)
                        Thread.sleep(2000)
                        return true
                    }
                    // 往上滑找
                    Ui.swipe(Screen.width() / 2, Screen.py(0.75),
                        Screen.width() / 2, Screen.py(0.35), 300)
                    Thread.sleep(800)
                }
                false
            } catch (_: Throwable) {
                false
            }
        }
    }
}
