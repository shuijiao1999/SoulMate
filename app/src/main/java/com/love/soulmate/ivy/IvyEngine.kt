package com.love.soulmate.ivy

import android.content.Context
import com.love.soulmate.core.Db
import com.love.soulmate.core.Env
import com.love.soulmate.core.Pusher
import com.love.soulmate.core.StopSignal
import com.love.soulmate.core.U2
import com.love.soulmate.core.Ui
import com.love.soulmate.engine.Features
import com.love.soulmate.engine.StageContext
import com.love.soulmate.llm.Llm

/**
 * 青藤三个阶段引擎（波 1，2026-11-29）。
 *
 * ── 它是什么 ──
 *   原 `Orchestrator` 里三个 private 成员函数（村口评论 / 私信 dry-run / 清理喜欢）
 *   加上青藤专属的按天配额，整体搬到这里。**函数体、日志文案、睡眠时长、
 *   配额常量、返回值语义一个字没改**，只把对 `this` 的引用换成 `host.`。
 *
 * ── 它怎么拿到原来从 `this` 拿的东西 ──
 *   日志流 / 配置 / 限流计数 / 停止标志 / 阶段显示**都只有 Orchestrator 一份**
 *   （日志要进同一个 UI 列表、限流要和 Soul、小红书共用同一份 send_log），
 *   所以不能复制，只能通过 [StageContext] 注入。本类**不持有 Context 字段**，
 *   每次现取 `host.appContext`；**不缓存 `features`**，每次都写 `host.features.xxx`
 *   （它是 `@Volatile var`，运行中可能被 UI 改）。
 *
 * ── 不做什么 ──
 *   · 不做平台闸门：`ivyPlatformEnabled() && features.ivyX` 两个判断留在 Orchestrator
 *     的调用点（本波不动调度）。
 *   · 不做异常上报：`ErrorUploader.report(ctx, ...)` 留在 Orchestrator 的 catch 里。
 *
 * ── 方法名 ──
 *   类名已经叫 `IvyEngine`，方法名不再带 `Ivy` 前缀：
 *   `runIvyComments` → [runComments] 等。
 */
class IvyEngine(private val host: StageContext) {

    /**
     * 青藤按天计数用的 prefs（`ivy_quota`：`day` + `count`）。
     *
     * ★ 为什么和小红书 (`xhs_quota`) 分开：
     *   两个平台的「一天」语义相同，但**配额互相独立** ——
     *   小红书发满了不该把青藤也一起停掉。混在一个 prefs 里以后一定会算错。
     */
    private fun ivyPrefs() = host.appContext.getSharedPreferences("ivy_quota", Context.MODE_PRIVATE)

    /** 今天已经在青藤村口评论了几条 */
    private fun ivySentToday(): Int {
        val sp = ivyPrefs()
        return if (sp.getString("day", "") == host.todayKey()) sp.getInt("count", 0) else 0
    }

    /**
     * 记一条青藤评论（+1）。
     *
     * ★ 「同城」和「发现」**共用一个计数**（任务书指定）：
     *   两个分段背后是同一批人、同一个账号的风控额度，
     *   分开计会出现「同城 3 条 + 发现 3 条 = 一天 6 条」的双倍量。
     */
    private fun ivyMarkSent() {
        val sp = ivyPrefs()
        val today = host.todayKey()
        val n = if (sp.getString("day", "") == today) sp.getInt("count", 0) else 0
        sp.edit().putString("day", today).putInt("count", n + 1).apply()
    }

    // ---------- 三个阶段（原 engine/Orchestrator.kt:3258 / 3755 / 3859） ----------

    /**
     * 青藤村口评论编排：读村口动态 → 列表筛 → 进详情 → 进主页读资料+评分
     * → 生成评论 → 发送。
     *
     * 原 `Orchestrator.runIvyComments()`（2026-11-27 Q3）。函数体一个字没改，
     * 只把对 `this` 的引用换成 `host.`，把四个青藤纯函数换成 [IvyLog] 的。
     *
     * @return 本轮真发出去了几条
     */
    fun runComments(): Int {
        if (!host.features.ivyComment) {
            host.stageLog("青藤：未勾选「青藤村口评论」，跳过", "info")
            return 0
        }
        // ★ 电量守护（2026-11-28）：低电量时不开始这一阶段
        if (!host.batteryAllowsRun("青藤村口评论")) return 0

        // 夜间不发（和 Soul / 小红书同一套时段）
        if (!host.canSendNow()) {
            host.stageLog("青藤：夜间不发，留到白天", "info")
            return 0
        }

        // 配额先判：满了连村口都不用进
        val limit = host.features.ivyCommentDaily.coerceAtLeast(1)
        val sentToday = ivySentToday()
        if (sentToday >= limit) {
            host.stageLog("青藤：今日已评论 $sentToday/$limit 条，不再评论", "info")
            return 0
        }

        // 让 IvyBot 内部的轮询/滑动循环能被打断
        IvyBot.stopCheck = { host.stopRequested() }
        host.setPhase("ivy")

        val city = host.features.ivyCommentCity
        host.stageLog(
            "青藤：分段=${if (city) "同城" else "发现"}，" +
                "地区=${host.features.typeRegions.joinToString("/")}（全局 typeRegions），" +
                "年龄 ${host.features.typeAgeMin}-${host.features.typeAgeMax}，" +
                "每天最多 $limit 条（今日已 $sentToday）",
            "info"
        )

        val fail = IvyBot.ensureMomentTab(city)
        if (fail != null) {
            host.stageLog("青藤：$fail", "error")
            Pusher.alert(
                host.appContext,
                "青藤需要手动处理",
                "进不了村口：$fail\n\n请在设备上打开青藤之恋处理掉这个弹窗/登录，再试一次。",
                force = true,
            )
            return 0
        }

        val acc = "ivy|" + host.accountKey()
        // 已经评论过的人：send_log 里 account=ivy|<账号> 的记录。
        // 只按人跳过（不按帖子），因为同一个人发第二条动态时也不该再评 —— 会被认出来。
        //
        // ★ F9（2026-11-28）：读出来要先剥掉 `#verify_failed` 后缀。
        //   「发了但读回验证失败」的人也会写一条记录（见 ⑨ 的 else 分支），
        //   不剥的话集合里是 "明月#verify_failed"，永远匹配不上列表里的 "明月"，
        //   下一轮照样把她当新人重评 —— 公开评论区出现两条一样的评论。
        val commented = HashSet<String>()
        // ★ G1（2026-11-28）第二道：**「人+帖」**粒度。
        //   元素形如 "明月|h:1a2b3c"（人级闸门是上面的 commented）。
        //   为什么两道都要有：
        //     · 用户硬规则「每个帖子的评论只发一条」→ 帖维度；
        //     · 但用户同时也说「每人只评一次也行」，而且同一个人发第二条动态
        //       时再评会被认出来（公开评论区，比私聊难解释）→ 人维度保底。
        //   现在两条帖子到不了同一个人都被评（人级先拦），但**未来放开人级去重时**
        //   帖级这道就已经在位了，不用再改一次。
        val commentedPosts = HashSet<String>()
        try {
            Db.getSendLog(acc).forEach {
                val n = IvyLog.ivyLogNameOf(it.first)
                if (n.isNotBlank()) commented.add(n)
                val pk = IvyLog.ivyLogPostKeyOf(it.first)
                if (n.isNotBlank() && pk.isNotBlank()) {
                    commentedPosts.add(n + IvyLog.POST_KEY_SEP + pk)
                }
            }
        } catch (_: Throwable) {
        }

        var sent = 0
        var screens = 0
        val maxScreens = 6
        var emptyRounds = 0
        val seen = HashSet<String>()   // key = 昵称|正文前 20 字
        val nowYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)

        outer@ while (screens < maxScreens) {
            host.checkStop()
            screens++

            val moments = try {
                IvyBot.readMoments()
            } catch (s: StopSignal) {
                throw s
            } catch (t: Throwable) {
                host.stageLog("  青藤 读列表失败：${t.message}", "warn")
                emptyList()
            }

            if (moments.isEmpty()) {
                emptyRounds++
                host.stageLog("  青藤 第 $screens 屏没读到动态（第 $emptyRounds 次），翻一屏再看", "info")
                // ★ F9（2026-11-29）：阈值 3 → 5。
                //   同城 feed 后半段会出现「头像/正文都读到了但 comment_click 那一帧没渲染」
                //   的屏（见 IvyBot.pickClickTarget 的说明），放宽后这类屏由
                //   「评论按钮不可用 → 退到正文中心」兜住（F10 起；F9 原本是退到头像，
                //   那条会点进她的主页，已废）、不再算空屏；
                //   阈值留到 5 是为了给「滑到底 + 新一屏还在布局」留出余量 ——
                //   真到底时 5 屏的代价只是几次 scroll，比提前收工漏评后半段划算。
                if (emptyRounds >= 5) {
                    host.stageLog("  青藤 连续 $emptyRounds 屏读不到动态，本轮结束", "warn")
                    break
                }
                IvyBot.scrollMoments()
                continue
            }
            emptyRounds = 0
            host.stageLog("  青藤 第 $screens 屏：${moments.size} 条动态", "info")

            for (m in moments) {
                host.checkStop()

                // 配额（每条前都看，因为她可能在这是新一轮的第一条）
                if (ivySentToday() >= limit) {
                    host.stageLog("  青藤 达到今日上限 $limit 条，停止本轮", "info")
                    break@outer
                }

                val nm = m.nickname.ifBlank { "(无昵称)" }

                // ① 本轮去重：滑动回滚会把同一条再读到一次
                val key = m.nickname + "|" + m.content.take(20)
                if (key in seen) continue
                seen.add(key)

                // ② 之前评论过这个人 → 跳过（她在村口还会发新动态，不该再评）
                //
                // ★ G1（2026-11-28）：这道是**人**级闸门，下面 ②.5 是**帖**级闸门。
                //   用户硬规则是「每个帖子的评论只发一条」，而人级比它更严
                //   （一个人只评一次），用户也明确接受「每人只评一次也行」。
                //   所以这里保持原样不动 —— 它比帖级更保守，不该为了对齐规则而放松。
                if (m.nickname.isNotBlank() && m.nickname in commented) {
                    host.stageLog("  青藤 $nm 之前评论过这个人（人级去重），跳过", "info")
                    continue
                }

                // ②.5 ★ G1：**帖**级去重 —— 同一个人同一条帖子只评一条。
                //
                //   ── 位置 ──
                //   紧跟人级闸门、排在所有设备动作（进详情/进主页/调模型）之前：
                //   帖级命中时同样能省掉十几秒 + 一次视觉/LLM 调用。
                //   指纹取 `m.content`（列表 item 的正文），**不用** detail.content，
                //   因为记录侧（⑨ 的 logSend）与这里的读取侧必须用同一个来源，
                //   否则「列表正文被截断 → 详情正文完整」会算出两个指纹，
                //   这道闸永远打不中（静默失效，比没有闸更糟）。
                //
                //   ── 为什么现在打不中 ──
                //   人级闸门在它前面，同一个人根本走不到这里。这道闸是**为将来**放的：
                //   哪天放开人级去重（改成「每人每帖一条」），它立刻生效。
                val postKey = IvyLog.ivyPostFingerprint(m.content)
                if (m.nickname.isNotBlank() && postKey.isNotBlank() &&
                    (m.nickname + IvyLog.POST_KEY_SEP + postKey) in commentedPosts
                ) {
                    host.stageLog("  青藤 $nm 之前评论过这条帖子（帖级去重 $postKey），跳过", "info")
                    continue
                }

                // ③ 列表过滤（年龄/城市）：一句话就判，省掉进主页的十几秒
                val vr = IvyFilter.checkList(m.info, "", host.features, nowYear)
                if (!vr.ok) {
                    host.stageLog("  青藤 $nm 跳过：${vr.why}", "info")
                    continue
                }

                // ④ 纯图帖 / 太短：模型只能瞎猜，写出来的评论和内容对不上
                if (m.content.trim().length < 8) {
                    host.stageLog("  青藤 $nm 跳过：正文太短（${m.content.trim().length} 字）", "info")
                    continue
                }

                // ⑤ 进详情
                if (!IvyBot.openMoment(m)) {
                    host.stageLog("  青藤 $nm 进不了详情页，跳过", "warn")
                    IvyBot.backToList()
                    continue
                }
                val detail = IvyBot.readMomentDetail()
                if (detail.isEmpty) {
                    host.stageLog("  青藤 $nm 详情页读不到内容，跳过", "warn")
                    IvyBot.backToList()
                    continue
                }

                // ⑤.5 **评错人闸门**（★ F3，2026-11-28）：详情页顶部昵称必须等于列表行昵称。
                //
                //   在这之前 detail.nickname 读出来就没人用过 ——
                //   「列表点的是 A、详情页其实是 B」会一路走到发评论，
                //   于是按 A 的资料写的话发到 B 的帖子下。公开评论评错人是事故。
                //
                //   放在 readProfile **之前**：
                //     · 进主页要点详情页顶部昵称 —— 名字都不对，点进去是给错的人读资料+拍照
                //     · 早退一层比读完主页再退省十几秒，也少一次对别人的主页操作
                //   跳过方式沿用本循环一贯的做法（backToList + continue），
                //   不 throw、不 break：一个坏条目不该结束整轮。
                if (!IvyLog.ivyDetailIdentityMatches(m.nickname, detail.nickname)) {
                    // ★ F6（2026-11-28）：日志里补上「详情页昵称是从哪个 y 取的」，
                    //   只报坐标不报名字。排查时唯一需要知道的就是这个：
                    //     y 小（≈300）= 取到的是顶栏的帖主昵称 → 真的是点错了帖子；
                    //     y 大（≈1500）= 读到的是评论区昵称 → 是取位置的问题，不是点错。
                    //   没有这两个区分，真机上只能瞎猜。
                    host.stageLog(
                        "青藤：详情页身份不符（列表≠详情），跳过本条" +
                            "（列表«${m.nickname}» ≠ 详情«${detail.nickname}»" +
                            " · 详情昵称取自 y=${detail.nicknameY}）",
                        "warn"
                    )
                    IvyBot.backToList()
                    continue
                }

                // ⑥ 进主页读资料 + 评分。
                //   ★ 评分放在 onPage 回调里：readProfile 会在**还停在主页**时回调，
                //     拍照才拍得到她的相册大图（退了就拍成详情页了）。
                //   ★ 人像开关关着就不调视觉模型（省 3-5 秒），此时 score 保持 null，
                //     IvyFilter.checkProfile 对 null 的处理是「没有人像分 → 不通过」，
                //     所以下面要单独放行「开关关闭」的情况 —— 见 ⑦ 的处理。
                var score: com.love.soulmate.llm.Portrait.Score? = null
                val prof = IvyBot.readProfile { p ->
                    // ★ 这里的 p.bounds 和「onPage 里现拍的那一帧截图」**同帧** —— 这是
                    //   IvyBot.readProfile 明确保证的不变量（2026-11-28 修 P1）：
                    //   滚过屏之后 avatarBounds 取的是滚完那一帧的 user_avatar，
                    //   读不到就是 null（不会退回首帧那份已经滑出屏幕的坐标）。
                    //   所以这里可以放心按 photoBounds ?: avatarBounds 直接裁。
                    //   如果哪天 readProfile 改了这条，这里裁到的会是文字区，
                    //   视觉模型会忠实答「不是人像」—— 症状极难反推，别动它。
                    val b = p.photoBounds ?: p.avatarBounds
                    if (b != null && host.features.ivyPortraitFilter) {
                        score = IvyPortrait.evaluateRegionIvy(
                            b, host.features.typeAgeMin..host.features.typeAgeMax,
                        )
                    }
                }
                if (prof == null) {
                    host.stageLog("  青藤 $nm 读主页失败（没进去或没退回来），跳过", "warn")
                    IvyBot.backToList()
                    continue
                }

                // ⑦ 主页过滤：年龄一票否决 + 人像分。
                //
                // ★ 为什么要分两路（不是直接 checkProfile）：
                //   IvyFilter.checkProfile 在「score == null」时**先**返回
                //   「没有人像分（没图或识别失败）」，再看 ivyPortraitFilter。
                //   而 score 为 null 有两种完全不同的原因：
                //     a) 人像开关关着（我们压根没调视觉模型）→ 不该拒人
                //     b) 开关开着但没图/识别失败           → 拒（宁可漏，不要错）
                //   任务书不允许改 IvyFilter 的规则，所以在**调用方**把 (a) 分出去：
                //   人像关着时只判年龄（用同一个 IvyFilter.parseAge，规则没变）。
                val sc = score
                val passAge = if (!host.features.ivyPortraitFilter) {
                    // 只判年龄；ageAndSchool 解析不出岁数时放行（同 checkList 的铁律）
                    val age = IvyFilter.parseAge(
                        prof.ageAndSchool.split("·").firstOrNull()?.trim() ?: "", nowYear,
                    )
                    val okAge = age == null || age in host.features.typeAgeMin..host.features.typeAgeMax
                    (okAge to if (age == null) "人像过滤已关（年龄读不到，放行）"
                    else "人像过滤已关 · 年龄 $age")
                } else {
                    IvyFilter.checkProfile(prof.ageAndSchool, prof.about, sc, host.features, nowYear)
                }
                if (!passAge.first) {
                    val extra = sc?.let { " · " + IvyPortrait.describeScoreIvy(it) } ?: ""
                    host.stageLog("  青藤 $nm 跳过：${passAge.second}$extra", "info")
                    IvyBot.backToList()
                    continue
                }
                host.stageLog(
                    "  青藤 $nm 主页：${prof.brief()} · " +
                        (sc?.let { IvyPortrait.describeScoreIvy(it) }
                            ?: passAge.second),
                    "info"
                )

                // ⑧ 生成（青藤语境：素材多一个 her info + 二次元 hints）
                var text = IvyCommentWriter.generateIvy(
                    postContent = detail.content,
                    authorInfo = detail.info,
                    hints = IvyFilter.animeHints(prof.about),
                )
                if (text == null) {
                    host.stageLog("  青藤 $nm 评论生成失败（素材不足或模型无输出），跳过", "warn")
                    IvyBot.backToList()
                    continue
                }

                // ⑧.5 **评论查重**（★ F8，2026-11-28）
                //
                // ── 为什么必须有这道闸 ──
                //   `host.recordSentText("ivy|nick", text)` 在这之前**只写不读**：
                //   同一句话可以接着发在不同人的帖子下 —— 村口是公开评论区，
                //   几个人同时刷到自己主页下压着同一句评论，比私聊重复难解释得多。
                //   Soul / 小红书那边一直有 `dupReasonOrNull`，青藤这条链漏了。
                //
                // ── 口径完全照抄 Soul 链 ──
                //   peer 用 `ivy|<昵称>`，和 [recordSentText] 写进去的 key 一致
                //   （同一个键，同一个人 7 天内再写同一句才算命中）。
                //   命中 → 重新生成**一次**；仍然命中 → 这条不发（宁可漏一条，
                //   也不在公开评论区留重复）。
                val ivyPeer = "ivy|${m.nickname}"
                val recentSent = host.recentSentForLint()
                val dupReason = host.dupReasonOrNull(ivyPeer, text, recentSent)
                if (dupReason != null) {
                    val first = text
                    host.stageLog("  青藤 $nm 拦下重复评论「${first.take(16)}」：$dupReason，重新生成一次", "warn")
                    val retryText = try {
                        IvyCommentWriter.generateIvy(
                            postContent = detail.content,
                            authorInfo = detail.info,
                            hints = IvyFilter.animeHints(prof.about),
                        )
                    } catch (_: Throwable) {
                        null
                    }
                    val stillDup = retryText == null ||
                        host.dupReasonOrNull(ivyPeer, retryText, recentSent) != null
                    if (stillDup) {
                        host.stageLog("  青藤：评论查重拦截（重生成后仍然重复），跳过 $nm", "warn")
                        IvyBot.backToList()
                        continue
                    }
                    text = retryText!!
                    host.stageLog("  青藤 $nm 重生成后改为「${text.take(16)}」", "info")
                }

                // ⑧.6 **全局频率闸**（★ F7，2026-11-28）
                //
                // ── 为什么必须有这道闸 ──
                //   [checkRate]（同人 45s / 全局 20s / 每小时 25 / 每天 120）在 Soul 和
                //   小红书链上都调，**青藤评论链一次都没调** —— 只有成功后的
                //   `Thread.sleep(host.globalGapMs())`。于是「小时/日上限」和「同人冷却」
                //   在青藤这边完全不存在，失败重试时连全局间隔都没有。
                //
                // ── 位置 ──
                //   放在 `sendComment` **之前**、生成和查重**之后**：生成要花几秒到几十秒，
                //   太早判出来的结论到发送时已经过期；而查重是先于频率的（更便宜，
                //   且查重命中时重新生成也不必重新等一轮冷却）。
                //   返回非 null = 现在不该发，按本循环一贯做法 backToList + continue。
                val rate = host.checkRate(0, m.nickname)
                if (rate != null) {
                    host.stageLog("  青藤：频率闸拦截 $nm（$rate），跳过本条", "warn")
                    IvyBot.backToList()
                    continue
                }

                // ⑨ 真发
                val r = IvyBot.sendComment(text)
                if (r.ok) {
                    ivyMarkSent()
                    // 两条记录都写：
                    //   recordSend → send_log_xxx.json（Soul 那套小时/日限额统计）
                    //   Db.logSend → SQLite send_log（上面 commented 去重读的是这张表）
                    // ★ 任务书只写了 recordSend，但 Db.logSend 没有任何调用方，
                    //   只写 JSON 的话 commented 永远是空集，「评论过的人跳过」形同虚设。
                    host.recordSend(0, m.nickname)
                    // ★ G1（2026-11-28）：写进 send_log 的 name 从「纯昵称」变成
                    //   「昵称|帖指纹」。读取侧 [ivyLogNameOf] 剥回昵称、
                    //   [ivyLogPostKeyOf] 取帖指纹 —— 两个集合各自建立。
                    //   帖指纹为空（正文读不到）时 [ivySendLogName] 退回纯昵称，
                    //   人级闸门在任何情况下都还在。
                    val loggedName = IvyLog.ivySendLogName(m.nickname, postKey)
                    try {
                        Db.logSend(acc, loggedName)
                    } catch (_: Throwable) {
                    }
                    // 本轮也立刻记上，不必等下一轮读库（同一屏里可能还有她的帖子）
                    if (m.nickname.isNotBlank()) {
                        commented.add(m.nickname)
                        if (postKey.isNotBlank()) {
                            commentedPosts.add(m.nickname + IvyLog.POST_KEY_SEP + postKey)
                        }
                    }
                    // ★ 2026-11-28：评论文本也进全局已发表。
                    //   青藤评论和私聊是两个场子，但「同一句话反复出现在公开评论区」
                    //   一样扎眼，所以共用同一张表，peer 加前缀区分场子。
                    host.recordSentText("ivy|${m.nickname}", text)
                    sent++
                    host.stageLog(
                        "青藤 $nm 评「$text」（今日 ${ivySentToday()}/$limit）",
                        "sent"
                    )
                } else {
                    // ★ 不重试：Q1 的 sendComment 已保证「发失败不重发」，
                    //   重试只会在疑似已发出的情况下再补一条（重复评论是真事故）。
                    host.stageLog("  青藤 $nm 评论失败（${r.error}），不重试", "error")

                    // ★ F9（2026-11-28）：`verify_failed` 也必须记账。
                    //
                    // ── 为什么 ──
                    //   `verify_failed` = 点了发送，但读回的最后一条评论对不上。
                    //   它**不等于没发出去**（评论可能已经公开，只是 readMomentDetail
                    //   没读到 / 列表还没刷新）。原来这条分支不写 `Db.logSend`，
                    //   于是下一轮 `commented` 里没有她 → 把她当新人再评一次
                    //   → **同一个人主页下压着两条公开评论**。
                    //
                    // ── 怎么记 ──
                    //   `Db.logSend(account, name)` 只有两个参数，没有 note 字段；
                    //   `getSendLog` 是 `WHERE account = ?` 的**精确匹配**，不是前缀匹配。
                    //   所以不改 Db（不动签名），而是把标记写进 name：`昵称#verify_failed`。
                    //   读取侧（本函数上面构建 `commented` 的地方）用
                    //   [ivyLogNameOf] 把这个后缀剥掉再入集合 —— 于是
                    //   `alreadyCommented` 对「成功」和「读到怀疑」的人一视同仁地命中。
                    //
                    // ── 不做的两件事 ──
                    //   · 不加 `ivySentToday` 计数：评论是否真的公开无法证明，
                    //     拿它占今日配额会让「今天评了 3 条」变成谎话。
                    //   · 不重发：同上，宁可漏掉这个人，不要再补一条。
                    //
                    // ── 只对 verify_failed 记账 ──
                    //   其余错误码的语义是「**确定没发出去**」：
                    //     no_edit / input_failed → 连输入框都没填上
                    //     no_send               → 文字进了框但按钮不可用，草稿已清
                    //   把它们也记成「评论过」会白丢一个人（他其实还被评过）。
                    if (r.error == "verify_failed") {
                        // ★ G1：verify_failed 也要带帖指纹，顺序是
                        //   `昵称|帖指纹#verify_failed`。
                        //   [ivyLogNameOf] 先剥定长后缀再切 `|`、
                        //   [ivyLogPostKeyOf] 同样先剥后缀再取尾段 —— 两边都认得这个形状。
                        try {
                            Db.logSend(
                                acc, IvyLog.ivySendLogName(m.nickname, postKey) + IvyLog.VERIFY_FAILED_SUFFIX,
                            )
                        } catch (_: Throwable) {
                        }
                        // 本轮也别再评她（她可能还有别的帖子在这一屏里）
                        if (m.nickname.isNotBlank()) {
                            commented.add(m.nickname)
                            if (postKey.isNotBlank()) {
                                commentedPosts.add(m.nickname + IvyLog.POST_KEY_SEP + postKey)
                            }
                        }
                        // 这句文本也可能已经公开了 → 进全局已发表，防止换个人再发一遍
                        host.recordSentText("ivy|${m.nickname}", text)
                    }

                    Pusher.alertSendFailed(
                        host.appContext, m.nickname, "青藤:${r.error}", text,
                    )
                }

                Thread.sleep(2500)
                if (!IvyBot.backToList()) {
                    host.stageLog("  青藤：回不到村口，本轮结束", "warn")
                    break@outer
                }
                // 间隔：发出去了才歇（失败时本来就已经隔了几十秒的读+模型时间）
                if (r.ok) Thread.sleep(host.globalGapMs())
            }

            if (ivySentToday() >= limit) break
            IvyBot.scrollMoments()
        }

        host.stageLog("青藤评论结束：发出 $sent / $limit 条", "info")
        return sent
    }

    /**
     * 青藤私信入站 dry-run：只读地「进会话 → dump → 判定 → 记账」，不发任何消息。
     *
     * 原 `Orchestrator.runIvyInboundDryRun()`（2026-11-28）。
     *
     * @return **永远是 0**。★ 这个阶段不产生发送，所以不能像 [runComments] /
     *   [runCleanLikes] 那样把「做了几件事」当成返回值：调用点会把它累加进
     *   `total`（= 本轮发了多少条），返回非 0 就会把 dry-run 记成「发了消息」。
     *   将来真接上发送时，请另开一个阶段函数并显式返回条数，
     *   **不要改这个函数的返回值语义**。
     */
    fun runInboundDryRun(): Int {
        if (!host.features.ivyInboundDryRun) {
            host.stageLog("青藤：未勾选「私信 dry-run」，跳过", "info")
            return 0
        }
        // ★ 电量守护：低电量时不开始这一阶段（进去要连点连退，被中断在半路最难收场）
        if (!host.batteryAllowsRun("青藤私信 dry-run")) return 0

        // 夜间：dry-run 不发送，所以**不受 canSendNow 限制**，只在日志里说明。
        if (!host.canSendNow()) {
            host.stageLog("青藤私信：夜间，dry-run 只记日志不发送", "info")
        }

        // 调用方（IvyInboundRunner）要求青藤已经停在**会话列表页**。
        // 这一步不做导航：进不去就一轮空转，不会点错地方。
        host.setPhase("ivy_inbound")

        val nav = IvyThreadNavigator.forDevice(
            stopCheck = { host.stopRequested() },
            click = { x, y -> U2.click(x, y) },
            maxThreadsPerRound = host.features.ivyInboundMaxThreads,
        )
        // 每轮开始前必须重置计数（否则第二轮会一进去就撞 ROUND_LIMIT）
        nav.resetRound()

        host.stageLog(
            "青藤私信 dry-run：最多进 ${host.features.ivyInboundMaxThreads} 条已读会话，" +
                "只记日志、不发送、不调模型",
            "info"
        )

        val outcome = try {
            IvyInboundRunner.runOnce(
                stopCheck = { host.stopRequested() },
                detail = nav,
                // ★ stub：不调 LLM，不产生任何候选文本（管线会折成 DRAFT_EMPTY）
                drafter = { null },
                // ★ 显式传当前这份 features：runOnce 的默认值是「自己从 Context 读一遍」，
                //   那和本阶段已经判过的这份配置可能不是同一个时点，
                //   接线阶段宁可让「判了哪个开关就按哪个开关跑」这件事没有第二种可能。
                features = host.features,
            )
        } catch (s: StopSignal) {
            // 用户按停止 / 导航层触发任一停止条件：必须原样抛上去
            throw s
        } catch (t: Throwable) {
            // ★ 只打异常**类型**，不打 message：和 IvyInboundRunner.warn 同一口径。
            //   message 是从下往上层层拼出来的自由文本，可能带上行名 / 原文片段
            //   —— 那正是这几个文件反复在挡的东西（见 IvyInboundPipeline 的日志口径）。
            host.stageLog(
                "青藤私信 dry-run 异常：${t.javaClass.simpleName}",
                "error"
            )
            null
        }

        if (outcome != null) {
            // ★ 只打计数和 reason 的固定 code（不打印行名 / 候选原文）：
            //   和 IvyInboundRunner 的日志口径一致，昵称和原文都不进日志。
            val reasons = if (outcome.reasons.isEmpty()) {
                "无"
            } else {
                outcome.reasons.entries.joinToString(",") { "${it.key.code}=${it.value}" }
            }
            host.stageLog(
                "青藤私信 dry-run：扫 ${outcome.scanned} 跳 ${outcome.skipped} " +
                    "dry-log ${outcome.dryLogged} 原因 $reasons",
                "info"
            )
        }

        // ★ 永远返回 0：这个阶段不产生发送（见 KDoc）
        return 0
    }

    /**
     * 青藤清理喜欢列表：进「我的 → 我喜欢的」两列卡片网格，逐张看脸，
     * 把「看不清脸」和「一致觉得不行」的人**取消喜欢**（不可逆）。
     *
     * 原 `Orchestrator.runIvyCleanLikes()`（2026-11-28）。
     *
     * @return 本轮实际取消的人数
     */
    fun runCleanLikes(): Int {
        if (!host.features.ivyCleanLikes) {
            host.stageLog("青藤：未勾选「清理喜欢列表」，跳过", "info")
            return 0
        }
        // ★ 电量守护（2026-11-28）：低电量时不开始这一阶段。
        //   清理要长按 + 滑动，属于最容易做到一半被中断的那类动作，
        //   所以宁可不开始，也不要在低电量时进去。
        if (!host.batteryAllowsRun("青藤清理喜欢")) return 0

        // 视觉模型没启用时连列表都不进 —— 判不出分，一个人都不该动。
        // （LikeCleanEngine 里也有一道同样的闸，这里提前拦是为了少一次「进列表再退出来」。）
        if (!Llm.visionConfig.enabled) {
            host.stageLog("青藤清理喜欢：视觉模型未启用，一个都不取消", "warn")
            return 0
        }

        val opts = LikeCleanEngine.Opts(
            // ★ 2026-11-28：**不再** coerceAtLeast(1)。
            //   0 是用户合法的选择，含义是「这一次不删」—— 引擎里
            //   `maxPerRun <= 0` 有早退分支，会用一条报告说明「不做任何操作」。
            //   原来的 coerceAtLeast(1) 把「不动手」变成了「删掉 1 个人」，
            //   方向是错的（不可逆操作，宁可一个人都不删）。
            maxPerRun = Features.clampCleanMax(host.features.ivyCleanMax),
            facePass = host.features.ivyCleanFacePass.coerceIn(1, 5),
            // ★★ 2026-11-28 用户决定「随机单人、慢节奏、不追求删完」★★
            //   用户原话：「一个人一个人的去取消，一次性对所有人是太浪费时间，
            //   每次最多花十分钟，随机选择一个人点开，不追求一次性删完」。
            //   → 只挑 1 轮（随机翻 0-5 屏 → 随机挑一张 → 看完就收工）。
            //   原来这里是 3 轮（顺序扫到底、取消后重排再扫一遍），
            //   在随机单人模式下没有意义：每轮只处理一张，多轮只是把同一件事做三遍。
            maxPasses = 1,
            // 随机往下翻的最大屏数（引擎内部还会再夹到 0..5）。
            // 6 屏 × 一屏 6-8 张 ≈ 覆盖前 40 个人，配合随机种子足够「每次点到不一样的人」；
            // 再多就和「10 分钟内结束」冲突了。
            maxScrollScreens = 6,
            // ★ A11（2026-11-28）：保留词**由这里显式传**，不依赖引擎的默认值 ——
            //   「高颜值」是青藤的语义，通用引擎里写死它会变成隐式约定。
            //   现在引擎默认值也是「高颜值」（保证用户已确认的业务规则不会因为
            //   调用方漏传而失效），但真正的来源是这一行。
            keepLabelKeyword = LikeCleanEngine.KEEP_LABEL_DEFAULT,
            // seed = null → 真随机（每次运行挑中的人都不一样）。
            // 只有单元测试才需要固定种子。
            seed = null,
        )

        // ── 照其他青藤任务的开场：锁竖屏 → 退后台 → 注入停止开关 ──
        // 竖屏是硬前提（所有卡片坐标都是竖屏量的，横屏一律作废）。
        // moveToBack 在这里再调一次是**幂等**的：runOnceInner 开头已经退过一次，
        // 但如果中途被别的阶段拉回前台，这一步保证青藤能盖住 App。
        Env.ensurePortrait()
        host.moveToBackNow()
        // 等 App 真的退到后台（同 runOnceInner：moveTaskToBack 后 1-2 秒焦点会短暂为空，
        // 直接读包名会拿到空串，后面 monkey 拉起青藤时判断就会错）
        Ui.waitUntilNotForeground(host.appContext.packageName, 8000)
        Ui.waitFocusReady(6000)
        IvyBot.stopCheck = { host.stopRequested() }
        host.setPhase("ivy")

        host.stageLog("── 青藤清理喜欢列表阶段 ──", "info")
        host.stageLog("青藤清理喜欢：${opts.brief()}", "info")

        val report = LikeCleanEngine.run(
            driver = IvyLikes,
            opts = opts,
            shouldStop = { host.stopRequested() },
        ) { line -> host.stageLog("  青藤清理：$line", "info") }

        if (report.unliked >= opts.maxPerRun) {
            host.stageLog("青藤清理喜欢：已达单次上限 ${opts.maxPerRun} 人，本轮停止", "warn")
        } else {
            host.stageLog("青藤清理喜欢：${report.brief()}", "info")
        }
        // ★ A11（2026-11-28）：复核失败数单独报一行，不用在 errors 里翻。
        //   「复核异常」= 驱动没能证明卡片消失 / 引擎交叉复核拿不到截图 ——
        //   这类**既不计入成功、也不占每次上限的名额**。
        if (report.verifyFailed > 0) {
            host.stageLog(
                "青藤清理喜欢：复核异常 ${report.verifyFailed} 条（未计入成功、未占名额，请人工确认）",
                "warn"
            )
        }
        if (report.timedOut) {
            // ★ 2026-11-28：上限从 20 分钟收到 **10 分钟**（用户：「每次最多花十分钟」）。
            //   这里的文案直接跟着常量走的意思，别写死 —— 写死过一次就骗人了。
            host.stageLog("青藤清理喜欢：超时结束（跑满 10 分钟），下一轮再继续", "warn")
        }
        report.errors.forEach { host.stageLog("  青藤清理问题：$it", "warn") }

        return report.unliked
    }
}
