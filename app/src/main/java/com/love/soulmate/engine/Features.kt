package com.love.soulmate.engine

import android.content.Context

/**
 * 功能开关：把整条流程拆成独立可勾选的模块。
 *
 * ── 用户要求（2026-11-24）──
 * 「把所有的功能都拆分出来吧，比如匹配、回复、同城私聊、奇遇铃，
 *   这些都弄成可勾选项，没勾的就不用这个功能」
 *
 * ── 为什么这样设计更好 ──
 * 之前是硬编码顺序「匹配 → 回复 → 同城」，想只测同城必须去关「跳过匹配」，
 * 而且奇遇铃是隐式行为，用户不知道它在跑。
 *
 * 现在每个功能都有明确开关，勾了才跑，顺序固定但可裁剪。
 *
 * ── 执行顺序（按价值排序；2026-11-27 调整：回复提到匹配前面）──
 *   1. 新招呼     —— 主动来找的人，回复意愿最强
 *   2. 回复会话   —— 维护已有对话（价值最高，几乎免费）
 *   3. 灵魂匹配   —— 主动找新人（消耗额度）；排在回复后面，因为跑完要几十分钟
 *   4. 奇遇铃     —— 她主动靠近，含金量最高（遇到就插队处理）
 *   5. 同城私聊   —— 主动开拓（消耗风控额度）
 *
 * 顺序不可调，因为「先处理已有的，再开拓新的」是更合理的资源分配。
 */
data class Features(
    /** 灵魂匹配：点「开始匹配」消耗额度，进来的人会自动打招呼 */
    val match: Boolean = false,
    /** 回复已有会话：扫聊天列表，回她最后说的话 */
    val reply: Boolean = true,
    /** 奇遇铃：弹窗出现时点「立即私聊」搭话，聊完回原任务 */
    val miracleBell: Boolean = true,
    /**
     * 同城主动私聊：去广场同城找人搭话。
     *
     * ★ 2026-11-26 改成**默认开启**。
     *
     * ── 为什么改 ──
     * 之前默认关闭是因为「私聊陌生人必弹送花墙，实测 3 个连不上就得放弃」。
     * 后来实测推翻了这个认知：
     *   · 10 次采样里 7 次**免费**直接进对话，3 次弹墙
     *   · 弹墙的根源其实是「点不到关闭按钮」的 bug（按钮被系统悬浮窗盖住），
     *     修完之后送花墙出现次数降到 0
     *
     * 现在它是性价比最高的功能之一：不用等对方回、主动建立会话。
     */
    val squareProactive: Boolean = true,
    /** 同城私聊每轮目标人数（只在 squareProactive=true 时生效） */
    val proactiveCount: Int = 15,
    /**
     * 同城广场「帖子评论」（2026-11-25 新增）。
     *
     * ── 为什么单独做一个功能，而不是私聊的副产品 ──
     * 私聊陌生人有「送花开聊」硬拦截，实测 3 个连不上就得放弃整轮；
     * 评论**没有墙**，实测在陌生人帖子下直接评论一次成功。
     * 换句话说：评论是同城拓客里唯一不受风控限制的曝光方式。
     *
     * 而且评论是公开的 —— 她、她的评论区朋友、刷到这条帖子的人都看得见，
     * 一次评论的曝光量比一条私聊大得多。
     */
    val squareComment: Boolean = false,
    /** 同城评论每轮条数（只在 squareComment=true 时生效） */
    val squareCommentCount: Int = 5,
    /**
     * 人像审美筛选（用户要求 2026-11-24）。
     *
     * 「空间有人像图的话，识别下人像。我喜欢比较瘦、美颜不重、长相可爱的」
     *
     * 开了之后：有配图的帖子会先让视觉模型打分，
     * 不合格的直接跳过（省掉后面 20-40 秒的读资料+生成）。
     * 代价：每张图多 3-5 秒。
     */
    val portraitFilter: Boolean = false,
    /**
     * 处理「收到的新招呼」（用户要求 2026-11-25）。
     *
     * 「收到的新招呼你也处理下，里面也会开启私聊」
     *
     * 这批人是**主动来打招呼**的，回复意愿最强。
     * 点进去发一条就直接建立私聊会话（目标应用的规则：
     * 「发消息后对话框将会被放出哦」）。
     */
    val greetings: Boolean = true,
    /**
     * 删除废弃会话（用户要求 2026-11-25，规则 11-26 / 11-27 两次细化）。
     *
     * 什么时候判断：回复时逐个打开会话，发现**最后一条是我发的**（她没回）。
     *
     * 满足**任意一条**就删（两个条件各自可配）：
     *   ① 我发出去已经超过 [deadChatDays] 天，她一直没回
     *   ② IP 属地不在 [regions] 里（删之前会去她资料页现场核实一次）
     *
     * 数据不够（没记过 IP、没发过消息）一律不删 —— 宁可留着。
     * 同一个开关也管「本地数据库里超过 N 天没聊的记录」的清理。
     */
    val deleteDeadChats: Boolean = true,
    /**
     * 可接受的地区（多选）。默认江浙沪。
     *
     * 用户要求（2026-11-25）：「这个也可以做一个多选框配置，默认是江浙沪」
     */
    /**
     * 可接受的地区（多选）。**只到省/直辖市级别**。
     *
     * 用户要求（2026-11-26）：
     * 「地域不要详细到市，到省就行」
     *
     * 为什么改回省级：
     *   · Soul 的 IP 属地只有省/直辖市（「IP属地:上海」「IP属地:河南」）
     *   · 之前配到市级（南京/苏州/无锡…），但对方如果显示「江苏」，
     *     白名单里「江苏」也在，能匹配上；反之显示「南京」时
     *     「江苏」匹配不上 → 误删。
     *   · 省级更宽松、更安全，不容易误杀。
     */
    val regions: Set<String> = DEFAULT_REGIONS,

    /**
     * 同一会话连续回复多条。
     *
     * ── 用户需求（2026-11-26）──
     * 「同一个会话可以连续回复多条」
     *
     * ── 触发条件 ──
     * 只在第一句偏短（< 8 字）时追加一句，把意思说完整。
     * 每次会话最多追加 1 条，且追加句**绝对不能是问句**
     * （上面已经问过，再问就是连环追问，很烦人）。
     */
    val multiReply: Boolean = true,

    /**
     * 删除废弃会话：超过 N 天没新消息就删。0 = 不按天数删。
     *
     * 用户要求（2026-11-26）：
     * 「超过N天的记录直接删除，非选中地域的也删除，
     *   这两个是命中一个条件就删除，两个都弄成配置」
     */
    val deadChatDays: Int = 3,

    /**
     * 严格版预判（用户确认 2026-11-27）。
     *
     * 列表预览和我最后发出去的那句**完整相等**（去空白后，不少于 6 个字），
     * 说明她没回 → 不打开这个会话。
     * 她只要说了别的话，预览就变了，照常打开。
     * 实测一轮里 39 个这样的会话约占 29 分钟。
     */
    val previewSkip: Boolean = true,

    /**
     * 夜间不发（用户确认 2026-11-27）。
     *
     * 时段内照常读消息、做判断、做记录，只是不生成不发送；回复留到白天。
     * 新招呼 / 奇遇铃 / 同城私聊 / 灵魂匹配 / 同城评论整段跳过。
     *
     * ★ 2026-11-28：窗口从「23:30–08:00」推到「02:00–08:00」。
     *   用户原话「23:30 后 soul 不回复，这个时间可以拉长到凌晨 2 点」——
     *   是让回复一直干到凌晨 2:00，不是把截止时间提前。
     *   所以动的是**起点**（23:30 → 02:00），终点 08:00 不变。
     *   00:00–02:00 属于**可回复**时段（不在免打扰窗口内）。
     */
    val nightMute: Boolean = true,

    /** 夜间不发的起点：当天第几分钟（2*60 = 凌晨 2:00） */
    val nightStart: Int = NIGHT_START_MIN,

    /** 夜间不发的终点：当天第几分钟（8*60 = 08:00）；比起点小表示跨午夜 */
    val nightEnd: Int = NIGHT_END_MIN,

    /**
     * 电量守护（用户要求 2026-11-28）。
     *
     * 「手机电量低于 20 后就停止 soulmate，等手机电量到了 80 之后继续；
     *   这个也加个配置」
     *
     * ── 两个阈值，不是一阈值 ──
     * 低于 [batteryPauseBelow] 才停，达到 [batteryResumeAt] 才继续；
     * 中间那段保持原状态（滞回）。原因和「停止」的确切含义见
     * [com.love.soulmate.engine.BatteryGuard] 的类注释。
     *
     * ── 默认开 ──
     * 它只会让 App 少干活（省电），不会误发消息，所以默认开是安全的。
     */
    val batteryGuard: Boolean = true,

    /** 电量低于这个值就暂停（%）。取值保护在 [BatteryGuard.sanitize]，范围 5–50 */
    val batteryPauseBelow: Int = BatteryGuard.DEFAULT_PAUSE_BELOW,

    /** 电量达到这个值才恢复（%）。取值保护在 [BatteryGuard.sanitize]，范围 pauseBelow+10–100 */
    val batteryResumeAt: Int = BatteryGuard.DEFAULT_RESUME_AT,

    /**
     * 常驻监控（用户要求 2026-11-27：改成勾选框，不需要手动点「开启」）。
     *
     * 勾选状态下**打开 App 就自动进入监控**：每 30 秒查一次目标应用数据变化，
     * 有新消息自动跑一轮（回复 / 删除等照常受各自开关控制）。
     * 取消勾选立即停止。Shizuku 没就绪时不启动，授权后自动接上。
     */
    val monitor: Boolean = true,

    /**
     * 启动时自动进入监控（2026-11-28 新增，默认 **false**）。
     *
     * ── 为什么默认关 ──
     *   之前 `monitor=true` 时打开 App 就直接开跑，用户连设置都没看到，
     *   Soul 就被拉到前台、青藤就被截图了（2026-11-28 平板实测）。
     *   现在打开 App 只显示主界面，要跑监控得用户在面板上手动点「开始」。
     *
     * ── 和 [monitor] 的关系 ──
     *   `monitor` 是「监控功能本身开不开」（决定面板上的开关状态和调度逻辑），
     *   这个是「启动时要不要自动进入监控」。两者独立：
     *   · monitor=true + autoStartOnLaunch=false → 打开 App 显示主界面，用户点开始才跑
     *   · monitor=true + autoStartOnLaunch=true  → 和以前一样
     *   · monitor=false → 无论如何都不跑
     *
     * ── 守卫范围 ──
     *   只挡**启动路径**：`onCreate` 里那次自动启动、以及 Shizuku 授权后
     *   自动接上的补启。手动点「开始」/ 在面板上勾「常驻监控」/ 切完账号
     *   恢复监控都不受影响 —— 那些都是用户明确要跑的场景。
     *   `any`（是否有会产生动作的功能）也**不含**这个开关：它只管启动行为，
     *   本身不产生任何动作。
     */
    val autoStartOnLaunch: Boolean = false,

    /**
     * 一轮跑遍所有已登录账号（用户要求 2026-11-27）。
     *
     * 勾选后：每轮开始时读 目标应用「切换账号」页里的账号列表，
     * 逐个自动切过去跑完整流程，全部跑完再切回原来的账号。
     * 不用手动在 SoulMate 里选账号。
     *
     * 读不到列表、或只有 1 个账号时，退回「只跑当前账号」的老行为。
     * 关掉这个开关也可以只跑当前账号。
     */
    val allAccounts: Boolean = true,

    /**
     * 小红书：回复已有会话（2026-11-27 新增）。
     *
     * 只做「她最后说的 → 生成 → 发送」这一条链路，
     * 不做主动私信（未互关每天只能发 1 条，主动开拓性价比太低）。
     */
    val xhsReply: Boolean = false,

    /**
     * 小红书每天最多发几条私聊。
     *
     * ── 为什么必须节流 ──
     * 小红书对**未互关**的人有硬限制：每天只能发 1 条，
     * 系统提示「对方关注或者回复你之前，每天只能发1条消息～」。
     * 而且拆成多条发只有第一条能送达，所以小红书这边**默认只发 1 条**。
     *
     * 配额是**按人**算的（每个陌生人每天 1 条），但为了稳，
     * 这里再加一层**全局限额**：默认每轮最多 1 条，宁可少发。
     */
    val xhsDailyLimit: Int = 1,

    /**
     * 小红书：进她的主页读简介 / IP 属地 / 话题标签当回复素材（任务 B，默认关）。
     *
     * ── 为什么要这个 ──
     * 小红书这边原来生成回复传的是**空 Profile**，模型只看到对话本身，
     * 话术不稳（实测同类自我介绍句连续三次生成相同开头，
     * 两次把「可以吗」听成「谢谢」）。Soul 那边这些素材是从聊天页顶部卡片读的。
     *
     * ── 为什么默认关 ──
     * 每人多花 3-5 秒（点标题进主页 → 读 → 返回），
     * 而且**小红书的主页结构没摸过**，读不到就是空资料、白花时间。
     * 等真机验证过再打开。
     */
    val xhsReadProfile: Boolean = false,

    /**
     * 小红书：只处理列表时间在 N 天内的会话（0 = 不限）。解析不了时间的会话一律处理。
     *
     * ── 为什么需要（任务 C，用户反馈 4.5）──
     * 「每轮都从 73 个会话里逐个找，openByName 每次都先回顶部再往下翻，很慢。」
     * 列表里绝大多数是 11 月中旬的中介/投稿号，不是目标人群；
     * 真正像真人的不到 10 个。列表行上本来就写着时间（`ChatRow.time`），
     * 用它**在点进去之前**判掉旧会话，是零成本的过滤。
     *
     * ── 为什么默认 0（不限）──
     * 这是行为改变：开启后确实会漏掉「很久没说话但她今天回了」的会话吗？
     * 不会 —— 她回了消息，列表上的时间就会刷新成今天，所以按时间过滤是安全的。
     * 但解析不了的时间（格式不认识）会一律处理，说明过滤不是全覆盖的；
     * 上线先不改变默认行为，等真机验证过时间格式再打开。
     */
    val xhsMaxDays: Int = 0,

    // ────────────────────────── 全局「我喜欢类型」（2026-11-28） ──────────────────────────
    //
    // 用户要求：后面还要接牵手、探探、她说、陌陌，都共用同一份「我喜欢的类型」，
    // 所以年龄 / 身高 / 及格线 / 地区抽成全局配置（type* 前缀）。
    // 青藤那份 ivy* 口径已并入这里（2026-11-28）：筛选改读 type*，旧的 ivy 口径字段已删。
    //
    // 取值保护：年龄夹 18–60、身高夹 120–220、及格线夹 0–100，且 min 不得大于 max
    // （不满足就把 max 设成 min）。load / save / 面板三条写入路径都过
    // companion 里的 sanitizeTypeAge / sanitizeTypeHeight / clampTypePass。

    /**
     * 全局：年龄范围下限（含）。
     *
     * 2026-11-28 用户放宽到 22–27（原 24–26），上下各松 2 岁 / 1 岁。
     */
    val typeAgeMin: Int = 22,
    /**
     * 全局：年龄范围上限（含）。
     *
     * 2026-11-28 用户放宽到 22–27（原 24–26），上下各松 2 岁 / 1 岁。
     */
    val typeAgeMax: Int = 27,
    /** 全局：身高范围下限（cm，含）。青藤没配过身高，默认值即用户原话的 155–170 */
    val typeHeightMin: Int = TYPE_HEIGHT_DEFAULT_MIN,
    /** 全局：身高范围上限（cm，含） */
    val typeHeightMax: Int = TYPE_HEIGHT_DEFAULT_MAX,
    /** 全局：人像评分及格线（0–100） */
    val typePortraitPass: Int = 60,
    /**
     * 全局：可接受地区（省级）。写法照 [IVY_DEFAULT_REGIONS]（默认江浙沪），
     * 值也是独立一份，各平台共用、互不牵连。
     */
    val typeRegions: Set<String> = TYPE_DEFAULT_REGIONS,

    // ────────────────────────── 青藤（Q2，2026-11-27） ──────────────────────────
    //
    // 旧的青藤单独口径 ivyAgeMin / ivyAgeMax / ivyRegions / ivyPortraitPass
    // 已于 2026-11-28 并入上面的全局「我喜欢类型」（type*）：筛选改读全局，字段删除。
    // 迁移规则见 load（读原始键 ivyAgeMin 等，type* 键不存在时兜底一次）。

    /** 青藤：村口评论每天最多几条（「同城」和「关注」各自算） */
    val ivyCommentDaily: Int = 3,
    /** 青藤：人像过滤开关（关了只按年龄/地区/性别筛） */
    val ivyPortraitFilter: Boolean = true,

    /**
     * 青藤：村口评论总开关（默认关，和小红书回复一样要用户手动勾）。
     *
     * ── 为什么默认关 ──
     * 它会在别人的动态下面**公开发言**，曝光比私聊大得多，也更容易被认出来。
     * 这种「对外发言」的功能一律默认关，用户自己确认过再去勾。
     */
    val ivyComment: Boolean = false,

    /**
     * 青藤：评论哪个分段：true = 同城（`one_city_tab`），false = 发现（`recommend_tab`）。
     *
     * ★ 只用这两个分段，**绝不碰「关注」（follow_tab）**：
     *   关注流里的人是我已经关注过的，评论语义完全不同（她会觉得是我在追她）。
     */
    val ivyCommentCity: Boolean = true,

    /**
     * 青藤：清理「我喜欢的」列表（2026-11-28 新增，默认**关**）。
     *
     * ── 干什么 ──
     *   进「我的 → 我喜欢的」两列卡片网格，逐张看脸：
     *   **看不清脸** 或 **脸评分 <= [ivyCleanFacePass]** → 取消喜欢；
     *   **相互喜欢**（粉心）和标签含「高颜值」的一律不动。
     *
     * ── 为什么默认关 ──
     *   「取消喜欢」是**不可逆**的：删错了没有撤销，那个人就从列表里永久消失了。
     *   这种操作必须用户自己确认过才勾，而且第一次跑建议把
     *   [ivyCleanMax] 设成 1-2 人，先人肉看几轮日志。
     *
     * ── 依赖 ──
     *   视觉模型必须已启用（`Llm.visionConfig.enabled`）：判不出分时
     *   [com.love.soulmate.engine.LikeCleanEngine] 会**一个人都不取消**直接返回。
     */
    val ivyCleanLikes: Boolean = false,

    /**
     * 青藤清理喜欢列表：**每次运行**随机看几张卡（默认 **1**）。
     *
     * ★★ 2026-11-28 用户决定：**随机单人、慢节奏、不追求删完** ★★
     *   用户原话：「一个人一个人的去取消，一次性对所有人是太浪费时间，
     *   每次最多花十分钟，随机选择一个人点开，不追求一次性删完」。
     *   所以这个值不再是「一次批量扫多少人」，而是「这一轮随机点开几张卡」：
     *   引擎每次**随机翻 0-5 屏 → 那一屏随机挑一张**，看完就收工，
     *   不再从第一屏顺序扫到底。
     *
     * 硬上限：取消动作本身仍然不超过这个数（不可逆操作，上限不能松）。
     * 默认 1 = 一次只处理一个人；上限 5（见 [clampCleanMax]）留一点余地，
     * 但**不允许回到「一次删十个」的批量模式**。
     *
     * ★ **0 表示「这一次不删」**（不是 1）。引擎 [com.love.soulmate.engine.LikeCleanEngine]
     *   里 `maxPerRun <= 0` 会直接早退、一个人都不动。取值夹在 0..5（见 [clampCleanMax]）。
     */
    val ivyCleanMax: Int = 1,

    /**
     * 青藤清理喜欢列表：脸评分及格线（默认 4）；取值 1..5。
     *
     * 模型的 face 分数 **<= 这个值** 就取消（相对打分：8 一眼惊艳 / 6 清秀耐看 /
     * 5 略低于平均 / 4 明显普通 / 3 不好看）。调高 = 删得更狠，调低 = 更保守。
     *
     * ★ 2026-11-28 默认从 5 改为 **4**（调参实验的保守档）：
     *   现有视觉模型在这批卡片上的单票最低分就是 5，几乎从不给 4 分以下，
     *   所以「分数」这一条在 4 档实际不触发 —— 真正会触发删除的只有「看不清脸」。
     *   而 5 分档同时装着该删和该留的人（金标准里 32 张该删全是 5 分，
     *   165 张该留里也有 25 张是 5 分），按 5 删会错删约 10%。
     *   宁可漏删，不能错删 → 默认停在 4。
     *
     * ★ 取值范围 1..5，三条写入路径（[load] / [save] / 面板）都过 [clampFacePass]：
     *   这个值直接决定「删不删一个不可逆的人」，不能信任来源
     *   （老配置 / 手改 SharedPreferences / 将来加的输入框）。
     */
    val ivyCleanFacePass: Int = DEFAULT_CLEAN_FACE_PASS,

    /**
     * 青藤：私信入站 dry-run（2026-11-28 新增，默认**关**）。
     *
     * ── 干什么 ──
     *   进消息列表 → 对每条**已读**会话进去 dump → 跑入站判定 → 生成候选 → **只记日志，不发送**。
     *   这是青藤私信功能上线前的验证阶段，用来在真机上看：
     *   · 导航层能不能正确进出会话（不卡死、不误点未读）
     *   · 入站判定在真实会话上的拒绝分布
     *   · 候选文本质量（Drafter 接 LLM 后）
     *
     * ── 为什么默认关 ──
     *   和村口评论一样：涉及读别人的私信，用户自己勾了才跑。
     *   而且 Drafter 现在是 stub（返回 null），勾了也只会记 DRAFT_EMPTY，不会产生任何文本。
     *
     * ── 安全边界 ──
     *   · 一轮最多进 [ivyInboundMaxThreads] 条会话（默认 3）
     *   · 未读会话一律不进
     *   · 这个阶段**没有发送能力**：IvyThreadNavigator 只会 click 行 / keyevent 4 / dump
     */
    val ivyInboundDryRun: Boolean = false,

    /** 青藤：私信 dry-run 一轮最多进几条会话（默认 3，防刷屏） */
    val ivyInboundMaxThreads: Int = DEFAULT_INBOUND_MAX_THREADS,
) {
    companion object {
        private const val PREF = "features"

        /**
         * 免打扰**起点**：凌晨 2:00。
         *
         * ★ 2026-11-28 用户要求：「23:30 后 soul 不回复，这个时间可以拉长到凌晨 2 点」
         *   —— 要一直回复到凌晨 2:00 才停，所以起点从 23:30（1410）推到 02:00（120）。
         *   窗口因此变成 02:00–08:00：00:00–02:00 仍然**可以回复**。
         */
        const val NIGHT_START_MIN: Int = 2 * 60       // 凌晨 2:00

        /** 免打扰**终点**：08:00（不变）。 */
        const val NIGHT_END_MIN: Int = 8 * 60         // 早上 8:00

        /**
         * 改造前的起点默认值（23:30）。只用于迁移判断，见 [load]。
         */
        private const val LEGACY_NIGHT_START_MIN: Int = 23 * 60 + 30

        /**
         * 读出夜间免打扰的起点。
         *
         * ★ 为什么要迁移（2026-11-28）：`nightStart` **从来没有 UI**，
         *   用户改不了它；但 [save] 每次都会把当时的值写回 SharedPreferences
         *   —— 只要用户切换过任意功能开关，机器上就存了一份 1410（23:30）。
         *   只改默认值的话，已经存过的那台手机永远停在 23:30，改动等于没生效。
         *   所以把「存着的值正好是旧默认 1410」认作「旧默认、没被人改过」→ 升到 120。
         *   值不是 1410 的（未来若有 UI 让人自己调）一律原样保留。
         */
        private fun loadNightStart(sp: android.content.SharedPreferences): Int {
            val v = sp.getInt("nightStart", NIGHT_START_MIN)
            return if (v == LEGACY_NIGHT_START_MIN) NIGHT_START_MIN else v
        }

        /** 清理喜欢列表：脸评分及格线的默认值（保守档 4，见 `ivyCleanFacePass` 的注释） */
        const val DEFAULT_CLEAN_FACE_PASS: Int = 4

        /**
         * 及格线的合法区间：**1..5**。
         *
         * 为什么上限是 5 而不是 10：模型在这批卡片上的单票范围是 5..8，
         * 及格线一旦被设到 6 以上，`faces.all { it <= passLine }` 会变成「几乎全员都合格」
         * → 整个喜欢列表被清空。这是不可逆操作，所以宁可从源头夹死。
         * 下限 1 而不是 0：0 在语义上等于「关闭这一条」，但那样用户会以为
         * 「还在跑」，不如让 1 表示「只有最差的一档才删」。
         */
        const val CLEAN_FACE_PASS_MIN: Int = 1
        const val CLEAN_FACE_PASS_MAX: Int = 5

        /**
         * 每次上限的合法区间：**0..5**。**0 = 这一次不删**。
         *
         * ★ 2026-11-28 用户决定「随机单人、不追求删完」：上限从 50 收到 **5**。
         *   5 只是留一点余地（用户偶尔想让它多看两张），
         *   但不能再回到「一次删十个」的批量模式 —— 那样又变回「一次性对所有人」，
         *   正是用户明确否掉的做法。默认值是 1。
         */
        const val CLEAN_MAX_MIN: Int = 0
        const val CLEAN_MAX_MAX: Int = 5

        /** 把及格线夹到 1..5（老配置 / 手改 prefs / 面板写入前都要过一遍） */
        fun clampFacePass(v: Int): Int = v.coerceIn(CLEAN_FACE_PASS_MIN, CLEAN_FACE_PASS_MAX)

        /**
         * 把每次上限夹到 0..5（0 = 这一次不删）。
         *
         * ★ 2026-11-28：上限从 50 收到 5（见 [CLEAN_MAX_MAX]）。
         *   老机器 prefs 里存着的 10 会被夹成 5，也顺带满足「不让回到批量模式」。
         */
        fun clampCleanMax(v: Int): Int = v.coerceIn(CLEAN_MAX_MIN, CLEAN_MAX_MAX)

        // ── 青藤私信 dry-run 的一轮会话数（2026-11-28） ──

        /** 私信 dry-run 一轮最多进几条会话的默认值：3（和 IvyThreadNavigator 的默认一致） */
        const val DEFAULT_INBOUND_MAX_THREADS: Int = 3

        /**
         * 私信 dry-run 一轮会话数的合法区间：**1..10**。
         *
         * 下限 1 而不是 0：这个开关的语义是「勾了就扫几条」，
         * 0 会让「勾了却一条都不扫」变成一种静默的空转（日志里只有 0 行），
         * 比「老老实实扫 1 条」更难排查。想不扫就别勾开关。
         * 上限 10 而不是更大：每进一条会话都要「点 → 等 1.5s → dump → 退 → 等 1.2s」，
         * 10 条已经接近 30 秒纯等待，再多就是在轮次时长上赌运气。
         */
        const val INBOUND_MAX_THREADS_MIN: Int = 1
        const val INBOUND_MAX_THREADS_MAX: Int = 10

        /** 把私信 dry-run 的一轮会话数夹到 1..10（老配置 / 手改 prefs / 面板写入前都要过一遍） */
        fun sanitizeInboundMaxThreads(v: Int): Int =
            v.coerceIn(INBOUND_MAX_THREADS_MIN, INBOUND_MAX_THREADS_MAX)

        /**
         * 启动路径上的守卫：**打开 App 时要不要自动进监控**（2026-11-28）。
         *
         * ── 为什么抽成纯函数 ──
         * 原来这个判断在 `MainActivity` 里写了两遍（`onCreate` 的自动启动、
         * Shizuku 授权后的补启），逻辑是裸的 `features.monitor`。
         * 抽出来之后：单测能直接覆盖真值表，也保证两条启动路径**只能**读同一份判断
         * —— 以后再加第三条启动路径时想绕过守卫就必须显式改这个函数。
         *
         * ── 真值表 ──
         *   · monitor=false                     → false（监控本身关了，无论如何不跑）
         *   · monitor=true, autoStart=false     → false（★ 默认：开 App 只显示主界面）
         *   · monitor=true, autoStart=true      → true （用户明确要旧行为）
         *
         * ── 不管谁 ──
         *   只用于**启动时**的判断。用户手动点「开始」、在面板上勾「常驻监控」、
         *   切完账号要恢复监控，都不走这里（那些是用户当场明确要跑）。
         */
        fun shouldAutoStartMonitor(f: Features): Boolean = f.monitor && f.autoStartOnLaunch

        // ── 全局「我喜欢类型」的合法区间与保护（2026-11-28） ──

        /** 年龄合法区间：18–60 */
        const val TYPE_AGE_LO: Int = 18
        const val TYPE_AGE_HI: Int = 60

        /** 身高合法区间：120–220（cm） */
        const val TYPE_HEIGHT_LO: Int = 120
        const val TYPE_HEIGHT_HI: Int = 220

        /** 及格线合法区间：0–100 */
        const val TYPE_PASS_LO: Int = 0
        const val TYPE_PASS_HI: Int = 100

        /** 身高默认值：155–170（用户原话；青藤没有身高配置可迁移） */
        const val TYPE_HEIGHT_DEFAULT_MIN: Int = 155
        const val TYPE_HEIGHT_DEFAULT_MAX: Int = 170

        /** 全局默认地区：江浙沪（省级），写法照 [IVY_DEFAULT_REGIONS] */
        val TYPE_DEFAULT_REGIONS: Set<String> = setOf("上海", "江苏", "浙江")

        /** 年龄夹到 18–60 */
        fun clampTypeAge(v: Int): Int = v.coerceIn(TYPE_AGE_LO, TYPE_AGE_HI)

        /** 身高夹到 120–220 */
        fun clampTypeHeight(v: Int): Int = v.coerceIn(TYPE_HEIGHT_LO, TYPE_HEIGHT_HI)

        /** 及格线夹到 0–100 */
        fun clampTypePass(v: Int): Int = v.coerceIn(TYPE_PASS_LO, TYPE_PASS_HI)

        /**
         * 年龄区间保护：两端各自夹到 18–60，再保证 min <= max
         * （不满足就把 max 设成 min，和面板「选下限自动抬上限」同一套规则）。
         */
        fun sanitizeTypeAge(min: Int, max: Int): Pair<Int, Int> {
            val lo = clampTypeAge(min)
            val hi = clampTypeAge(max)
            return if (lo > hi) lo to lo else lo to hi
        }

        /** 身高区间保护：规则同 [sanitizeTypeAge]，区间换成 120–220。 */
        fun sanitizeTypeHeight(min: Int, max: Int): Pair<Int, Int> {
            val lo = clampTypeHeight(min)
            val hi = clampTypeHeight(max)
            return if (lo > hi) lo to lo else lo to hi
        }

        /**
         * 升级迁移判定：老配置里青藤开了功能、平台上却没勾青藤 → 需要补勾。
         *
         * ── 为什么需要 ──
         *   2026-11-29 之前 `Platform.QINGTENG` 是 `implemented=false`，
         *   `Platform.sanitize()` 会把 id 剔掉，所以**老用户不可能勾上青藤平台**
         *   （勾了也会在洗完配置后被丢掉）。但同一批用户可能早就把
         *   「村口评论 / 清理喜欢 / 私信 dry-run」勾开了 —— 那几个开关一直在，
         *   只是以前从 Soul 的面板里配。
         *   卡片放行之后，Orchestrator 的青藤阶段要求「平台勾了 **且** 阶段开了」，
         *   于是这些配置会因为平台没勾而**静默停跑**：症状是「升级后青藤不动了」，
         *   日志里只有一行「平台未勾选或未开」，极难联想到是迁移问题。
         *   所以启动时补一刀：开着任一青藤开关 → 自动把青藤加进已勾选平台。
         *
         * ★ 纯函数（不读 Context、不写 SharedPreferences），可以直接单测。
         * ★ 三条都不开 → false：不会给没在用青藤的人平白多勾一个平台。
         *
         * @param features 已 load 出的功能开关
         * @param enabled  已清洗过的平台勾选集合（`Platform.sanitize` 之后）
         */
        fun needsIvyMigration(features: Features, enabled: Set<String>): Boolean {
            val anyIvyOn = features.ivyComment ||
                features.ivyCleanLikes ||
                features.ivyInboundDryRun
            return anyIvyOn && com.love.soulmate.platform.Platform.QINGTENG.id !in enabled
        }

        fun load(ctx: Context): Features {
            val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            // ★ 电量守护的两个阈值先过一遍取值保护再进对象：
            //   持久化里的值可能是老版本 / 手改 SharedPreferences 出来的非法值
            //   （比如 pauseBelow=90、resumeAt=10），不夹一下会出现
            //   「一直暂停永远不恢复」。保护规则和运行时用的是同一份（BatteryGuard.sanitize）。
            val (pauseBelow, resumeAt) = BatteryGuard.sanitize(
                sp.getInt("batteryPauseBelow", BatteryGuard.DEFAULT_PAUSE_BELOW),
                sp.getInt("batteryResumeAt", BatteryGuard.DEFAULT_RESUME_AT),
            )
            // ★ 全局「我喜欢类型」迁移（2026-11-28）：
            //   type* 键刚上线，SharedPreferences 里还没有。读取规则：
            //   该键**存在** → 原样读；**不存在** → 用青藤 ivy* 的当前值初始化
            //   （身高青藤没配过，直接用默认 155–170）。
            //   save 每次都会把 type* 落盘，所以迁移只在第一次 load→save 生效，
            //   之后全局和青藤各改各的、互不影响。
            //   读出来的值统一过一遍区间保护，手改 prefs 的非法值进不了对象。
            val typeAge = sanitizeTypeAge(
                // 默认值 2026-11-28 由 24–26 放宽到 22–27（用户要求）。
                sp.getInt("typeAgeMin", sp.getInt("ivyAgeMin", 22)),
                sp.getInt("typeAgeMax", sp.getInt("ivyAgeMax", 27)),
            )
            val typeHeight = sanitizeTypeHeight(
                sp.getInt("typeHeightMin", TYPE_HEIGHT_DEFAULT_MIN),
                sp.getInt("typeHeightMax", TYPE_HEIGHT_DEFAULT_MAX),
            )
            return Features(
                match = sp.getBoolean("match", false),
                reply = sp.getBoolean("reply", true),
                miracleBell = sp.getBoolean("miracleBell", true),
                squareProactive = sp.getBoolean("squareProactive", true),
                proactiveCount = sp.getInt("proactiveCount", 15),
                squareComment = sp.getBoolean("squareComment", false),
                squareCommentCount = sp.getInt("squareCommentCount", 5),
                portraitFilter = sp.getBoolean("portraitFilter", false),
                greetings = sp.getBoolean("greetings", true),
                deleteDeadChats = sp.getBoolean("deleteDeadChats", true),
                regions = sp.getStringSet("regions", DEFAULT_REGIONS)?.toSet()
                    ?: DEFAULT_REGIONS,
                deadChatDays = sp.getInt("deadChatDays", 3),
                previewSkip = sp.getBoolean("previewSkip", true),
                nightMute = sp.getBoolean("nightMute", true),
                // ★ 免打扰起点：凌晨 2:00（原来是 23:30，见 NIGHT_START_MIN / loadNightStart）
                nightStart = loadNightStart(sp),
                nightEnd = sp.getInt("nightEnd", NIGHT_END_MIN),
                batteryGuard = sp.getBoolean("batteryGuard", true),
                batteryPauseBelow = pauseBelow,
                batteryResumeAt = resumeAt,
                monitor = sp.getBoolean("monitor", true),
                // ★ 2026-11-28：启动自动跑监控，默认**关**（见 autoStartOnLaunch 的 KDoc）。
                //   这里刻意**不做迁移**：老机器上 monitor=true 是常态，若把它当成
                //   「用户认过自动启动」的授权，改完等于没改 —— 必须由用户自己去面板上勾。
                autoStartOnLaunch = sp.getBoolean("autoStartOnLaunch", false),
                allAccounts = sp.getBoolean("allAccounts", true),
                multiReply = sp.getBoolean("multiReply", true),
                xhsReply = sp.getBoolean("xhsReply", false),
                xhsDailyLimit = sp.getInt("xhsDailyLimit", 1),
                xhsReadProfile = sp.getBoolean("xhsReadProfile", false),
                xhsMaxDays = sp.getInt("xhsMaxDays", 0),
                ivyCommentDaily = sp.getInt("ivyCommentDaily", 3),
                ivyPortraitFilter = sp.getBoolean("ivyPortraitFilter", true),
                ivyComment = sp.getBoolean("ivyComment", false),
                ivyCommentCity = sp.getBoolean("ivyCommentCity", true),
                ivyCleanLikes = sp.getBoolean("ivyCleanLikes", false),
                // ★ 2026-11-28 取值保护：这两个值直接决定「删不删一个不可逆的人」，
                //   持久化里的值可能是老版本 / 手改 SharedPreferences 出来的非法值
                //   （比如 facePass=10 会把整页人全判不合格），必须夹回来。
                // ★ 默认 10 → **1**（用户决定「随机单人、不追求删完」）；
                //   上限收到 5，所以老机器 prefs 里存着的 10/20 读出来一律变成 5 ——
                //   正好满足「不允许回到批量模式」。
                ivyCleanMax = clampCleanMax(sp.getInt("ivyCleanMax", 1)),
                ivyCleanFacePass = clampFacePass(
                    sp.getInt("ivyCleanFacePass", DEFAULT_CLEAN_FACE_PASS)
                ),
                // ★ 青藤私信 dry-run（2026-11-28）：默认关；一轮会话数同样夹到 1..10
                //   （手改 prefs 写出 0 或 999 时不能让导航层真的去点 999 次）
                ivyInboundDryRun = sp.getBoolean("ivyInboundDryRun", false),
                ivyInboundMaxThreads = sanitizeInboundMaxThreads(
                    sp.getInt("ivyInboundMaxThreads", DEFAULT_INBOUND_MAX_THREADS)
                ),
                // ── 全局「我喜欢类型」（迁移规则见上面的注释） ──
                typeAgeMin = typeAge.first,
                typeAgeMax = typeAge.second,
                typeHeightMin = typeHeight.first,
                typeHeightMax = typeHeight.second,
                typePortraitPass = clampTypePass(
                    sp.getInt("typePortraitPass", sp.getInt("ivyPortraitPass", 60))
                ),
                typeRegions = sp.getStringSet("typeRegions", null)
                    ?: sp.getStringSet("ivyRegions", null)?.toSet()
                    ?: TYPE_DEFAULT_REGIONS,
            )
        }

        fun save(ctx: Context, f: Features) {
            // ★ 全局「我喜欢类型」存之前也夹一次（区间 + min<=max）：
            //   面板/代码给什么值都不把非法值落进持久化，和上面 ivyClean* 同一套思路。
            val tAge = sanitizeTypeAge(f.typeAgeMin, f.typeAgeMax)
            val tHeight = sanitizeTypeHeight(f.typeHeightMin, f.typeHeightMax)
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putBoolean("match", f.match)
                .putBoolean("reply", f.reply)
                .putBoolean("miracleBell", f.miracleBell)
                .putBoolean("squareProactive", f.squareProactive)
                .putInt("proactiveCount", f.proactiveCount)
                .putBoolean("squareComment", f.squareComment)
                .putInt("squareCommentCount", f.squareCommentCount)
                .putBoolean("portraitFilter", f.portraitFilter)
                .putBoolean("greetings", f.greetings)
                .putBoolean("deleteDeadChats", f.deleteDeadChats)
                .putStringSet("regions", f.regions)
                .putInt("deadChatDays", f.deadChatDays)
                .putBoolean("previewSkip", f.previewSkip)
                .putBoolean("nightMute", f.nightMute)
                .putInt("nightStart", f.nightStart)
                .putInt("nightEnd", f.nightEnd)
                .putBoolean("batteryGuard", f.batteryGuard)
                .putInt("batteryPauseBelow", f.batteryPauseBelow)
                .putInt("batteryResumeAt", f.batteryResumeAt)
.putBoolean("monitor", f.monitor)
                .putBoolean("autoStartOnLaunch", f.autoStartOnLaunch)
                .putBoolean("allAccounts", f.allAccounts)
                .putBoolean("multiReply", f.multiReply)
                .putBoolean("xhsReply", f.xhsReply)
                .putInt("xhsDailyLimit", f.xhsDailyLimit)
                .putBoolean("xhsReadProfile", f.xhsReadProfile)
                .putInt("xhsMaxDays", f.xhsMaxDays)
                .putInt("ivyCommentDaily", f.ivyCommentDaily)
                .putBoolean("ivyPortraitFilter", f.ivyPortraitFilter)
                .putBoolean("ivyComment", f.ivyComment)
                .putBoolean("ivyCommentCity", f.ivyCommentCity)
                .putBoolean("ivyCleanLikes", f.ivyCleanLikes)
                // ★ 存之前也夹一次：面板/代码给什么值都不能把非法值落到持久化里
                .putInt("ivyCleanMax", clampCleanMax(f.ivyCleanMax))
                .putInt("ivyCleanFacePass", clampFacePass(f.ivyCleanFacePass))
                // ★ 青藤私信 dry-run（2026-11-28）：存之前也夹一次
                .putBoolean("ivyInboundDryRun", f.ivyInboundDryRun)
                .putInt("ivyInboundMaxThreads", sanitizeInboundMaxThreads(f.ivyInboundMaxThreads))
                // ── 全局「我喜欢类型」 ──
                .putInt("typeAgeMin", tAge.first)
                .putInt("typeAgeMax", tAge.second)
                .putInt("typeHeightMin", tHeight.first)
                .putInt("typeHeightMax", tHeight.second)
                .putInt("typePortraitPass", clampTypePass(f.typePortraitPass))
                .putStringSet("typeRegions", f.typeRegions)
                .apply()
        }

        /**
         * 所有可选的地区（多选框用）—— **省级**。
         *
         * 用户要求（2026-11-26）：「地域不要详细到市，到省就行」
         */
        val ALL_REGIONS = listOf(
            "上海", "北京", "天津", "重庆",
            "江苏", "浙江", "安徽", "福建", "江西", "山东", "河南",
            "湖北", "湖南", "广东", "广西", "海南",
            "四川", "贵州", "云南", "陕西", "甘肃", "青海",
            "山西", "河北", "内蒙古", "辽宁", "吉林", "黑龙江",
            "宁夏", "新疆", "西藏",
        )

        /** 默认地区：江浙沪（省级） */
        val DEFAULT_REGIONS: Set<String> = setOf("上海", "江苏", "浙江")

        /**
         * 青藤默认地区：江浙沪（省级）。
         *
         * 和 [DEFAULT_REGIONS] 值一样但**是两份独立的配置**：
         * 用户以后想「Soul 只留上海、青藤留整个江浙沪」时不用改代码。
         * 写法和 `regions` 完全一致（同样是省级、同样走 Replier.ipAllowed 判）。
         */
        val IVY_DEFAULT_REGIONS: Set<String> = setOf("上海", "江苏", "浙江")
    }

    /** 「02:00–08:00」这样的时段文字 */
    fun quietLabel(): String {
        fun f(m: Int) = "%02d:%02d".format(m / 60, m % 60)
        return "${f(nightStart)}–${f(nightEnd)}"
    }
    /**
     * 至少勾一个「会产生动作」的功能，否则跑起来什么都不做。
     *
     * ★ 2026-11-28 修（审查「重要-2」）：原来只含 Soul 那 6 个开关，
     *   而它是 `MainActivity.startMonitor()` 唯一的闸门。于是
     *   「Soul 全关、只勾青藤清理喜欢列表」这种最可能的用法 →
     *   常驻监控根本起不来 → 清理永远不会自动执行（手动点「立即检查」还能跑，
     *   所以这个 bug 表现为「设了却不动」，很难联想到闸门）。
     *
     * 纳入的是**会产生动作的平台开关**：
     *   Soul 各开关 + 小红书回复 + 青藤村口评论 + 青藤清理喜欢 + 青藤私信 dry-run。
     * **不纳入**纯约束类开关（夜间不发 / 电量守护 / 常驻监控 / 多账号轮跑 /
     *   预览预判 …）：它们只限制行为，单勾它们本来就不该启动一轮。
     *
     * ★ 2026-11-28 补：青藤私信 dry-run 也在里面。它虽然**不发送**，但会真去点会话、
     *   真去 dump —— 属于「会产生动作」的那一类。不纳进来就会出现
     *   「只勾了私信 dry-run → 常驻监控根本起不来 → 永远不跑」的老 bug 复现。
     */
    val any: Boolean
        get() = match || reply || miracleBell || squareProactive || greetings || squareComment ||
            xhsReply || ivyComment || ivyCleanLikes || ivyInboundDryRun

    /**
     * 给日志用的一句话摘要（**全部**功能的组合）。
     *
     * ★ 2026-11-29 拆过：原来是一个大 `summary()`，平台上只有 Soul 一张卡，
     *   卡片上/日志里把它整串显示出来就够了。现在青藤有了独立卡片，
     *   每张卡只要显示**自己的**那几个开关 —— 于是拆成
     *   [soulSummary] / [typeSummary] / [xhsSummary] / [ivySummary] 四段，
     *   这个函数退化成组合器（顺序 = 实际执行顺序）。
     *
     * ★ 为什么组合器保留：`MainActivity.startMonitor()` 的日志要用一整句
     *   「本轮打算干什么」，那里不该看到四段拼装细节。
     */
    fun summary(): String {
        val parts = listOf(soulSummary(), typeSummary(), xhsSummary(), ivySummary())
            .filter { it.isNotBlank() }
        return if (parts.isEmpty()) "（什么都没勾）" else parts.joinToString(" + ")
    }

    /**
     * Soul 那张卡的功能摘要（也用于运行日志）。
     *
     * 顺序 = 实际执行顺序（2026-11-27：新招呼 → 回复 → 匹配 → 同城）。
     * **不含**「我喜欢类型」（那是全局口径，见 [typeSummary]），
     * **不含**小红书 / 青藤（各有各的卡）。
     */
    fun soulSummary(): String {
        val on = ArrayList<String>()
        if (greetings) on.add("新招呼")
        if (reply) {
            on.add(buildString {
                append("回复")
                if (multiReply) append("+连发")
                if (previewSkip) append("(预判)")
            })
        }
        if (match) on.add("匹配")
        if (miracleBell) on.add("奇遇铃")
        if (squareProactive) {
            on.add(if (portraitFilter) "同城×$proactiveCount+看脸" else "同城×$proactiveCount")
        }
        if (squareComment) on.add("同城评论×$squareCommentCount")
        if (nightMute) on.add("夜间不发")
        if (batteryGuard) on.add("电量守护（<$batteryPauseBelow% 停，$batteryResumeAt% 续）")
        if (monitor) on.add("常驻监控")
        if (allAccounts) on.add("多账号轮跑")
        return on.joinToString(" + ")
    }

    /**
     * 全局「我喜欢类型」的一句话口径。
     *
     * 2026-11-28 起它是一份**各平台共用**的纯约束配置（没有开关），
     * 所以无条件带上当前值 —— 用户看卡片就知道「现在按什么筛」。
     * 它不产生动作，因此不进 [any]、也不进 [soulSummary]。
     */
    fun typeSummary(): String =
        "类型${typeAgeMin}-${typeAgeMax}岁·${typeHeightMin}-${typeHeightMax}cm·" +
            "≥${typePortraitPass}分·" + typeRegions.joinToString("、")

    /** 小红书的摘要（只在勾了「小红书回复」时有内容；空串 = 没勾）。 */
    fun xhsSummary(): String {
        if (!xhsReply) return ""
        return "小红书回复×$xhsDailyLimit" + if (xhsMaxDays > 0) "，只看${xhsMaxDays}天" else ""
    }

    /**
     * 青藤那张卡的功能摘要。
     *
     * ★ 不带「青藤」前缀：卡上标题已经是「青藤之恋」了，再加前缀会变成
     *   「青藤之恋 / 青藤评论×3」的重复。日志里 [summary] 组合时才需要区分。
     * ★ 三段各自独立：勾了才算，一段没勾就整串空。
     */
    fun ivySummary(): String {
        val on = ArrayList<String>()
        // 只在勾了「村口评论」时才显示（Q3 之前是无条件显示，
        // 那时候还没有总开关，只是让用户看见每天几条，容易被误读成「已经在跑」）。
        if (ivyComment) on.add("评论×$ivyCommentDaily")
        if (ivyCleanLikes) on.add("清理喜欢×$ivyCleanMax")
        // 私信 dry-run：带上「最多进几条」，一眼看出这是个只读阶段（不写「回复」字样）
        if (ivyInboundDryRun) on.add("私信dry-run×$ivyInboundMaxThreads")
        return on.joinToString(" + ")
    }
}
