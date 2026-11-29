package com.love.soulmate.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.love.soulmate.engine.EngineState
import com.love.soulmate.engine.Features
import com.love.soulmate.engine.LogItem
import com.love.soulmate.platform.Platform

// ── 配色：深色紫蓝，科技感，和 目标应用的调性接近但不撞
val Bg0 = Color(0xFF0B0E1A)
val Bg1 = Color(0xFF141A2E)
val CardBg = Color(0xFF1B2238)
val CardHi = Color(0xFF232C47)
val Accent = Color(0xFF7C5CFF)
val Accent2 = Color(0xFF4AC8E8)
val Sent = Color(0xFF4ADE80)
val Warn = Color(0xFFFBBF24)
val Err = Color(0xFFF87171)
val Dim = Color(0xFF8891A8)

/**
 * 有「独立功能配置面板」的平台 id。
 *
 * 长按这些卡片会弹出对应的 sheet（见 SoulMateApp 里的长按分发）。
 * 目前：
 *   · soul     → [SoulFeatureSheet]
 *   · qingteng → [IvyFeatureSheet]（2026-11-29 方案 B：独立卡片）
 *
 * ★ 加新平台时**只改这一处**：PlatformPicker 的 combinedClickable / ⚙ 图标都读它，
 *   不会再出现「只有 Soul 能长按」这种写死。
 */
private val PlatformsWithSheet = setOf("soul", "qingteng")

@Composable
fun SoulMateApp(
    state: EngineState,
    logs: List<LogItem>,
    shizukuOk: Boolean,
    onRequestShizuku: () -> Unit,
    onRun: () -> Unit,
    onStop: () -> Unit,
    onOpenSettings: () -> Unit,
    onSwitchAccount: () -> Unit,
    selectedPlatforms: Set<String>,
    onTogglePlatform: (String) -> Unit,
    features: Features,
    onFeaturesChange: (Features) -> Unit,
    floatOk: Boolean,
    onRequestFloat: () -> Unit,
) {
    // 长按平台卡片弹出的功能配置框（按平台 id 分支，不再写死 Soul）
    var showSoulSheet by remember { mutableStateOf(false) }
    var showIvySheet by remember { mutableStateOf(false) }
    // 「我喜欢类型（全局）」独立 sheet：Soul / 青藤两张卡都能进（方案 B）
    var showTypeSheet by remember { mutableStateOf(false) }

    Box(
        Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Bg0, Bg1)))
    ) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {

            // ── 顶部固定区（不滚动）──
            TopBar(state, shizukuOk, onRequestShizuku, onOpenSettings, onSwitchAccount)
            if (!shizukuOk) {
                ShizukuBanner(onRequestShizuku)
            }

            // ── 中间可滚动区 ──
            //
            // ★ 踩坑（2026-11-24，用户实测反馈）：
            // 原来整个页面是 Column 没有 verticalScroll，
            // 手机上（1080x2340）高度不够时，下面的「立即检查」按钮被挤出屏幕外，
            // 用户根本点不到 —— 选了同城私聊（展开档位后更高）就更点不到了。
            //
            // 修法：
            //   1. 中间部分包一层 verticalScroll
            //   2. 底部「立即检查」固定住不滚（用户明确要求「别让我找不到按钮」）
            //   3. 日志区改成可折叠，默认收起，减少高度占用
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                StatusCards(state)
                Spacer(Modifier.height(8.dp))

                // 平台选择（长按卡片弹出该平台的功能配置）
                PlatformPicker(
                    selected = selectedPlatforms,
                    onToggle = onTogglePlatform,
                    onLongPress = { id ->
                        if (id == "soul") showSoulSheet = true
                        else if (id == "qingteng") showIvySheet = true
                    },
                    featureSummaries = mapOf(
                        "soul" to features.soulSummary(),
                        "qingteng" to features.ivySummary(),
                    ),
                    running = state.running,
                )
                Spacer(Modifier.height(8.dp))

                // 悬浮窗权限提示
                if (!floatOk) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp)
                            .clickable { onRequestFloat() },
                        shape = RoundedCornerShape(10.dp),
                        color = Color(0x33FFA726)
                    ) {
                        Row(
                            Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("⚠", color = Color(0xFFFFA726), fontSize = 13.sp)
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "开启「悬浮停止按钮」",
                                    color = Color(0xFFFFCC80),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    "点了才能随时停止 · 点这里去开",
                                    color = Dim,
                                    fontSize = 10.sp
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }

                // 运行日志（可折叠）
                LogSection(
                    logs = logs,
                    running = state.running,
                )
                Spacer(Modifier.height(8.dp))
            }

            // ── 底部固定区：运行按钮永远可见 ──
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Bg0)))
            ) {
                if (state.running) {
                    Text(
                        "运行中，配置已锁定。要改配置请先点「停止」。",
                        color = Dim.copy(alpha = 0.7f),
                        fontSize = 10.sp,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)
                    )
                }
                ActionRow(state, onRun, onStop)
                Spacer(Modifier.height(8.dp))
            }
        }

        // ── 长按平台卡片弹出的功能配置框 ──
        if (showSoulSheet) {
            SoulFeatureSheet(
                visible = true,
                running = state.running,
                features = features,
                onChange = onFeaturesChange,
                onDismiss = { showSoulSheet = false },
                // 「筛选口径 →」：先关掉平台面板再开 TypeSheet，
                // 避免两个 Dialog 叠在一起（Android 上会叠成两层遮罩）。
                onOpenType = {
                    showSoulSheet = false
                    showTypeSheet = true
                },
            )
        }

        // ── 青藤之恋的独立卡片（方案 B）：长按青藤卡片弹出 ──
        if (showIvySheet) {
            IvyFeatureSheet(
                visible = true,
                running = state.running,
                features = features,
                onChange = onFeaturesChange,
                onDismiss = { showIvySheet = false },
                onOpenType = {
                    showIvySheet = false
                    showTypeSheet = true
                },
            )
        }

        // ── 「我喜欢类型（全局）」：两张卡都从这里进，各平台共用一份口径 ──
        if (showTypeSheet) {
            TypeSheet(
                visible = true,
                running = state.running,
                features = features,
                onChange = onFeaturesChange,
                onDismiss = { showTypeSheet = false },
            )
        }
    }
}

@Composable
private fun TopBar(
    state: EngineState,
    shizukuOk: Boolean,
    onRequestShizuku: () -> Unit,
    onOpenSettings: () -> Unit,
    onSwitchAccount: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Brush.linearGradient(listOf(Accent, Accent2))),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Default.AutoAwesome, null, tint = Color.White, modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text("SoulMate", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text(
                if (state.running) "正在运行 · ${state.phase}" else "待命",
                color = if (state.running) Sent else Dim,
                fontSize = 12.sp
            )
            if (state.account.isNotBlank()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "账号：${state.account}",
                        color = Accent2.copy(alpha = 0.85f),
                        fontSize = 11.sp
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "切换",
                        color = Accent.copy(alpha = 0.9f),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(Accent.copy(alpha = 0.12f))
                            .clickable { onSwitchAccount() }
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
        }
        Surface(
            shape = CircleShape,
            color = if (shizukuOk) Sent.copy(alpha = 0.15f) else Err.copy(alpha = 0.15f),
            modifier = Modifier.clickable(enabled = !shizukuOk) { onRequestShizuku() }
        ) {
            Row(
                Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(if (shizukuOk) Sent else Err)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    if (shizukuOk) "Shizuku 已授权" else "点此授权",
                    color = if (shizukuOk) Sent else Err,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        IconButton(onClick = onOpenSettings) {
            Icon(Icons.Default.Settings, null, tint = Dim)
        }
    }
}

@Composable
private fun ShizukuBanner(onRequest: () -> Unit) {
    Surface(
        color = Warn.copy(alpha = 0.12f),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .clickable { onRequest() }
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Warning, null, tint = Warn, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(10.dp))
            Text(
                "需要 Shizuku 授权才能操作目标应用，点这里授权。",
                color = Warn, fontSize = 12.sp, modifier = Modifier.weight(1f)
            )
            Icon(Icons.Default.ChevronRight, null, tint = Warn, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun StatusCards(state: EngineState) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        StatCard("待处理", state.pending.toString(), Modifier.weight(1f))
        StatCard("本小时发出", state.sentThisHour.toString(), Modifier.weight(1f))
        StatCard("上次检查", state.lastRun.ifBlank { "—" }, Modifier.weight(1f))
    }
}

/**
 * 平台多选。
 *
 * 规则：
 *   · 只勾默认平台（目标应用），未实现的平台一律置灰、不可点
 *   · 未实现的平台即使被历史配置勾上，也会在逻辑里被过滤掉
 *   · 新增平台只需在 Platform 枚举里把 implemented 改成 true，这里自动可点
 *
 * ★ 2026-11-29 泛化：原来只有 Soul 卡片能长按弹配置（`onLongPressSoul`、
 *   `soulFeatureSummary`、isSoul 三个写死的地方）。青藤开了独立卡片之后，
 *   两张卡都要能长按 → 参数改成 `onLongPress(id)` + `featureSummaries[id]`，
 *   是否「可长按配功能」由 [PlatformsWithSheet] 决定。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PlatformPicker(
    selected: Set<String>,
    onToggle: (String) -> Unit,
    onLongPress: (String) -> Unit = {},
    featureSummaries: Map<String, String> = emptyMap(),
    running: Boolean = false,
) {
    Column(Modifier.padding(horizontal = 20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "平台",
                color = Dim,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(Modifier.width(8.dp))
            val usable = selected.count { id -> Platform.byId(id)?.implemented == true }
            Text(
                "可用 ${usable} 个",
                color = Dim.copy(alpha = 0.55f),
                fontSize = 11.sp
            )
            Spacer(Modifier.weight(1f))
            // ★ 用户要求（2026-11-24）：
            // 「点 soul 的选择框时不会弹出来」→ 给一个明确的入口提示
            Text(
                "长按卡片配置功能",
                color = Accent2.copy(alpha = 0.8f),
                fontSize = 10.sp
            )
        }
        Spacer(Modifier.height(8.dp))

        // 两列流式布局
        val items = Platform.entries.toList()
        items.chunked(2).forEach { rowItems ->
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                rowItems.forEach { p ->
                    val enabled = p.implemented
                    val checked = enabled && p.id in selected
                    // 有独立配置面板的平台：Soul / 青藤。其余平台仍然是单击勾选。
                    val hasSheet = p.id in PlatformsWithSheet
                    val summary = featureSummaries[p.id].orEmpty()

                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .then(
                                if (!enabled) Modifier
                                else if (hasSheet) {
                                    // 有面板的卡片：单击=勾选，长按=打开该平台的功能配置
                                    Modifier
                                        .combinedClickable(
                                            onClick = { onToggle(p.id) },
                                            onLongClick = { onLongPress(p.id) },
                                        )
                                } else {
                                    Modifier.clickable { onToggle(p.id) }
                                }
                            ),
                        shape = RoundedCornerShape(12.dp),
                        color = when {
                            !enabled -> CardBg.copy(alpha = 0.4f)
                            checked -> Accent.copy(alpha = 0.18f)
                            else -> CardBg
                        },
                        border = androidx.compose.foundation.BorderStroke(
                            1.dp,
                            if (checked) Accent else Color.Transparent
                        ),
                    ) {
                        Row(
                            Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = if (enabled) {
                                    { onToggle(p.id) }
                                } else null,
                                enabled = enabled,
                                colors = CheckboxDefaults.colors(
                                    checkedColor = Accent,
                                    uncheckedColor = Dim.copy(alpha = 0.5f),
                                    disabledCheckedColor = Dim.copy(alpha = 0.25f),
                                    disabledUncheckedColor = Dim.copy(alpha = 0.2f),
                                ),
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    p.label,
                                    color = when {
                                        !enabled -> Dim.copy(alpha = 0.4f)
                                        checked -> Color.White
                                        else -> Color(0xFFB8C0D4)
                                    },
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium
                                )
                                if (!enabled) {
                                    Text(
                                        "待开发",
                                        color = Dim.copy(alpha = 0.35f),
                                        fontSize = 9.sp
                                    )
                                } else if (hasSheet && summary.isNotBlank()) {
                                    // 显示当前勾了哪些功能，让用户不点开也知道
                                    Text(
                                        summary,
                                        color = Accent2.copy(alpha = 0.75f),
                                        fontSize = 9.sp,
                                        maxLines = 1,
                                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                    )
                                }
                            }
                            // 有配置面板的卡片右侧加个设置图标，提示可长按
                            if (hasSheet) {
                                Text(
                                    "⚙",
                                    color = if (running) Dim.copy(alpha = 0.3f)
                                    else Accent2.copy(alpha = 0.7f),
                                    fontSize = 13.sp,
                                )
                            }
                        }
                    }
                }
                if (rowItems.size == 1) {
                    Spacer(Modifier.weight(1f))
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun StatCard(label: String, value: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = CardBg
    ) {
        Column(Modifier.padding(vertical = 14.dp, horizontal = 12.dp)) {
            Text(value, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(2.dp))
            Text(label, color = Dim, fontSize = 11.sp)
        }
    }
}

/**
 * 目标应用 功能配置弹窗（长按平台卡片里的 目标应用 时弹出）。
 *
 * ── 用户要求（2026-11-24 实测反馈）──
 * 「我觉得灵魂匹配这些功能按钮应该是我长按 soul 选项的时候弹出来的一个选项框」
 * 「然后点 soul 的选择框时不会弹出来」
 *
 * 所以：
 *   · 单击 目标应用 卡片 = 勾选/取消勾选平台（和别的平台一致）
 *   · 长按 目标应用 卡片 = 弹出这个框配置功能
 *   · 卡片右侧有个 ⚙ 图标，提示可以长按
 *
 * 四个功能，独立勾选：
 *   1. 灵魂匹配   —— 消耗额度，主动找新人         默认 关
 *   2. 回复会话   —— 维护已有对话（价值最高）      默认 开
 *   3. 奇遇铃     —— 她主动靠近，点进去聊         默认 开
 *   4. 同城私聊   —— 去广场主动搭话             默认 关（带人数档位）
 */
@Composable
private fun SoulFeatureSheet(
    visible: Boolean,
    running: Boolean,
    features: Features,
    onChange: (Features) -> Unit,
    onDismiss: () -> Unit,
    onOpenType: () -> Unit = {},
) {
    if (!visible) return

    // ── 面板上的「当前电量 · 状态」（2026-11-28 电量守护）──
    //
    // 每 15 秒刷新一次：电量在充电时会变，阈值也会被用户当场改，
    // 文案里的「到 N% 恢复」要跟着变。
    // 只读：BatteryGuard.statusText() 不写任何持久化状态，
    // 所以这里刷新不会把「暂停」状态改掉。
    val batteryCtx = androidx.compose.ui.platform.LocalContext.current
    var batteryStatus by remember(batteryCtx) {
        mutableStateOf(com.love.soulmate.engine.BatteryGuard.statusText(batteryCtx, features))
    }
    LaunchedEffect(
        batteryCtx,
        features.batteryPauseBelow,
        features.batteryResumeAt,
        features.batteryGuard,
    ) {
        while (true) {
            batteryStatus = com.love.soulmate.engine.BatteryGuard.statusText(batteryCtx, features)
            kotlinx.coroutines.delay(15_000L)
        }
    }

    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false,
        ),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                // 弹窗内部也允许滚动，档位展开变高也不怕
                .heightIn(max = 620.dp),
            shape = RoundedCornerShape(18.dp),
            color = Color(0xFF1B2233),
        ) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 16.dp)) {
                // 标题行
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "功能配置",
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (running) "运行中不可改" else "勾了才跑",
                        color = if (running) Color(0xFFFFA726) else Dim.copy(alpha = 0.55f),
                        fontSize = 10.sp
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        "关闭",
                        color = Accent2,
                        fontSize = 12.sp,
                        modifier = Modifier.clickable { onDismiss() }
                    )
                }

                Spacer(Modifier.height(4.dp))
                Text(
                    if (running) "要改配置请先停止运行"
                    else "长按平台卡片可再次打开这个框",
                    color = Dim.copy(alpha = 0.5f),
                    fontSize = 10.sp
                )

                Spacer(Modifier.height(14.dp))

                // 功能列表（可滚动）
                Column(
                    Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                ) {
                    FeatureRow(
                        checked = features.nightMute,
                        locked = running,
                        title = "夜间不发（${features.quietLabel()}）",
                        desc = "时段内照常读消息、做判断、做记录，只是不发；回复留到白天",
                        onChange = { onChange(features.copy(nightMute = it)) },
                    )
                    Spacer(Modifier.height(12.dp))

                    // ── 电量守护（2026-11-28 新增）──
                    //
                    // 用户原话：「手机电量低于 20 后就停止 soulmate，
                    //          等手机电量到了 80 之后继续；这个也加个配置」
                    //
                    // 放在「夜间不发」旁边：两个都是**全局的「什么情况下别干活」**，
                    // 和下面那些「干什么活」的开关不是一类。
                    //
                    // 阈值用 ChoiceRow 的按钮写法（没有现成的数字选择器），
                    // 和青藤年龄 / 清理条数那里的做法一致。
                    FeatureRow(
                        checked = features.batteryGuard,
                        locked = running,
                        title = "电量守护",
                        desc = "低于 ${features.batteryPauseBelow}% 暂停，达到 " +
                            "${features.batteryResumeAt}% 恢复（中间不来回抖）",
                        onChange = { onChange(features.copy(batteryGuard = it)) },
                    )
                    if (features.batteryGuard) {
                        Spacer(Modifier.height(8.dp))
                        ChoiceRow(
                            label = "低于",
                            suffix = "% 暂停",
                            options = listOf(5, 10, 15, 20, 30, 40, 50),
                            current = features.batteryPauseBelow,
                            locked = running,
                            // ★ 恢复阈值必须比暂停阈值高至少 10（见 BatteryGuard.RESUME_GAP），
                            //   否则两个阈值撞在一起就退化成单阈值、会来回抖。
                            //   这里选完立刻把 resumeAt 提上去，和青藤年龄那里的夹法一样。
                            onPick = { v ->
                                val (pb, ra) = com.love.soulmate.engine.BatteryGuard
                                    .sanitize(v, features.batteryResumeAt)
                                onChange(
                                    features.copy(
                                        batteryPauseBelow = pb,
                                        batteryResumeAt = ra,
                                    )
                                )
                            },
                        )
                        Spacer(Modifier.height(6.dp))
                        ChoiceRow(
                            label = "达到",
                            suffix = "% 恢复",
                            options = listOf(30, 40, 50, 60, 70, 80, 90, 100),
                            current = features.batteryResumeAt,
                            locked = running,
                            onPick = { v ->
                                val (pb, ra) = com.love.soulmate.engine.BatteryGuard
                                    .sanitize(features.batteryPauseBelow, v)
                                onChange(
                                    features.copy(
                                        batteryPauseBelow = pb,
                                        batteryResumeAt = ra,
                                    )
                                )
                            },
                        )
                        // 当前电量 + 状态（只读）。UI 侧每 15 秒刷新一次，
                        // 刷新源见 SoulFeatureSheet 里的 batteryStatus 参数。
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "当前：$batteryStatus",
                            color = Dim.copy(alpha = 0.62f),
                            fontSize = 10.sp,
                            modifier = Modifier.padding(start = 28.dp)
                        )
                    }

                    Spacer(Modifier.height(12.dp))
                    FeatureRow(
                        checked = features.monitor,
                        locked = running,
                        title = "常驻监控",
                        desc = "勾选后自动开启：每 30 秒查一次新消息并自动处理，不用点「立即检查」",
                        onChange = { onChange(features.copy(monitor = it)) },
                    )
                    // ── 启动时自动开始（2026-11-28 新增）──
                    //
                    // 为什么要有这一行：`monitor` 默认就是开的，所以原来一打开 App
                    // 就自己跑起来（Soul 被拉前台、青藤被截图），用户连设置都没看到，
                    // dry-run 之类的测试根本没法安全进行。
                    // 现在「监控功能开不开」和「启动时要不要自动跑」拆成两个开关：
                    // 这一行默认**关**，打开 App 只显示主界面，要跑手动点「开始」。
                    //
                    // ★ 不受 running 锁：它只影响**下一次启动**，运行中改它不改变当前这轮，
                    //   锁住反而让人以为「在跑就没法改这个」。
                    FeatureRow(
                        checked = features.autoStartOnLaunch,
                        locked = false,
                        title = "启动时自动开始",
                        desc = "默认关。关掉后打开 App 只显示主界面，要在面板上点「开始」才跑监控",
                        onChange = { onChange(features.copy(autoStartOnLaunch = it)) },
                    )
                    Spacer(Modifier.height(12.dp))
                    FeatureRow(
                        checked = features.allAccounts,
                        locked = running,
                        title = "多账号轮跑",
                        desc = "每轮自动切换到 Soul 里所有已登录账号各跑一遍，跑完切回原账号",
                        onChange = { onChange(features.copy(allAccounts = it)) },
                    )
                    Spacer(Modifier.height(12.dp))

                    // ── 筛选口径（2026-11-29 拆成独立 sheet）──
                    //
                    // 原来「我喜欢类型（全局）」这一大块（年龄/身高/及格线/地区，约 125 行）
                    // 直接铺在这里，占掉了整个面板的一半高度，而它和任何单个平台的功能开关
                    // 都无关 —— 是各平台共用的一份口径。
                    //
                    // ★ 现在抽成 [TypeSheet]，Soul 和青藤两张卡都有这一行入口（方案 B），
                    //   谁点进来看到的是同一份配置，改一处两边都生效。
                    FeatureRowEntry(
                        title = "筛选口径（我喜欢类型）",
                        desc = features.typeSummary(),
                        enabled = !running,
                        onClick = onOpenType,
                    )

                    Spacer(Modifier.height(12.dp))

                    // ── 小红书（2026-11-27 新增）──
                    //
                    // 只做「她最后说的 → 生成 → 发送」，不做主动私信。
                    // 未互关每天只能发 1 条，所以下面还有一层全局每日上限。
                    FeatureRow(
                        checked = features.xhsReply,
                        locked = running,
                        title = "小红书回复",
                        desc = "读小红书消息列表，最后一条是她说的就回（未互关每天限 1 条）",
                        onChange = { onChange(features.copy(xhsReply = it)) },
                    )
                    if (features.xhsReply) {
                        Spacer(Modifier.height(8.dp))
                        Row(
                            Modifier.padding(start = 28.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("每天最多", color = Dim.copy(alpha = 0.6f), fontSize = 11.sp)
                            Spacer(Modifier.width(4.dp))
                            listOf(1, 2, 3).forEach { n ->
                                val picked = n == features.xhsDailyLimit
                                Surface(
                                    modifier = if (running) Modifier
                                    else Modifier.clickable {
                                        onChange(features.copy(xhsDailyLimit = n))
                                    },
                                    shape = RoundedCornerShape(8.dp),
                                    color = when {
                                        running -> CardBg.copy(alpha = 0.3f)
                                        picked -> Accent.copy(alpha = 0.28f)
                                        else -> CardBg
                                    },
                                    border = androidx.compose.foundation.BorderStroke(
                                        1.dp,
                                        if (picked && !running) Accent else Color.Transparent
                                    ),
                                ) {
                                    Text(
                                        "$n",
                                        color = when {
                                            running -> Dim.copy(alpha = 0.4f)
                                            picked -> Accent2
                                            else -> Dim
                                        },
                                        fontSize = 12.sp,
                                        fontWeight = if (picked) FontWeight.SemiBold
                                        else FontWeight.Normal,
                                        modifier = Modifier.padding(
                                            horizontal = 16.dp, vertical = 6.dp
                                        )
                                    )
                                }
                            }
                            Spacer(Modifier.width(2.dp))
                            Text("条", color = Dim.copy(alpha = 0.5f), fontSize = 11.sp)
                        }
                        // 读主页素材（任务 B）：进她主页读简介/属地当素材。
                        // 默认关 —— 每人多花 3-5 秒，且主页结构还没在真机摸过。
                        Spacer(Modifier.height(10.dp))
                        FeatureRow(
                            checked = features.xhsReadProfile,
                            locked = running,
                            title = "读主页素材",
                            desc = "进她主页读简介/属地当素材（每人多花几秒，实验性）",
                            onChange = { onChange(features.copy(xhsReadProfile = it)) },
                        )
                        // 只看最近 N 天（任务 C1）：用列表行上的时间在点进去之前
                        // 判掉旧会话，省掉「回顶部→往下翻→点开→退出」这一套。
                        // 0 = 不限（默认，不改变现有行为）。
                        Spacer(Modifier.height(10.dp))
                        Row(
                            Modifier.padding(start = 28.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("只看最近", color = Dim.copy(alpha = 0.6f), fontSize = 11.sp)
                            Spacer(Modifier.width(4.dp))
                            listOf(0, 1, 3, 7).forEach { n ->
                                val picked = n == features.xhsMaxDays
                                Surface(
                                    modifier = if (running) Modifier
                                    else Modifier.clickable {
                                        onChange(features.copy(xhsMaxDays = n))
                                    },
                                    shape = RoundedCornerShape(8.dp),
                                    color = when {
                                        running -> CardBg.copy(alpha = 0.3f)
                                        picked -> Accent.copy(alpha = 0.28f)
                                        else -> CardBg
                                    },
                                    border = androidx.compose.foundation.BorderStroke(
                                        1.dp,
                                        if (picked && !running) Accent else Color.Transparent
                                    ),
                                ) {
                                    Text(
                                        if (n == 0) "不限" else "$n",
                                        color = when {
                                            running -> Dim.copy(alpha = 0.4f)
                                            picked -> Accent2
                                            else -> Dim
                                        },
                                        fontSize = 12.sp,
                                        fontWeight = if (picked) FontWeight.SemiBold
                                        else FontWeight.Normal,
                                        modifier = Modifier.padding(
                                            horizontal = 16.dp, vertical = 6.dp
                                        )
                                    )
                                }
                            }
                            Spacer(Modifier.width(2.dp))
                            Text("天", color = Dim.copy(alpha = 0.5f), fontSize = 11.sp)
                        }
                    }
                    Spacer(Modifier.height(12.dp))

                    FeatureRow(
                        checked = features.match,
                        locked = running,
                        title = "灵魂匹配",
                        desc = "消耗匹配额度，主动找新人",
                        onChange = { onChange(features.copy(match = it)) },
                    )
                    Spacer(Modifier.height(12.dp))

                    FeatureRow(
                        checked = features.reply,
                        locked = running,
                        title = "回复会话",
                        desc = "逐个打开会话，最后一条是她说的就回",
                        onChange = { onChange(features.copy(reply = it)) },
                    )
                    Spacer(Modifier.height(12.dp))

                    // ★ 连续回复（用户要求 2026-11-26）
                    if (features.reply) {
                        FeatureRow(
                            checked = features.multiReply,
                            locked = running,
                            title = "连续回复",
                            desc = "第一句偏短时再补一句（不会追问，只补充想法）",
                            onChange = { onChange(features.copy(multiReply = it)) },
                        )
                        Spacer(Modifier.height(12.dp))
                        Spacer(Modifier.height(12.dp))
                        FeatureRow(
                            checked = features.previewSkip,
                            locked = running,
                            title = "预判跳过",
                            desc = "列表预览和我最后发的那句一模一样（不少于 6 个字）→ 她没回，不打开",
                            onChange = { onChange(features.copy(previewSkip = it)) },
                        )
                    }

                    FeatureRow(
                        checked = features.miracleBell,
                        locked = running,
                        title = "奇遇铃",
                        desc = "弹窗出现时点「立即私聊」搭话，聊完回原任务",
                        onChange = { onChange(features.copy(miracleBell = it)) },
                    )
                    Spacer(Modifier.height(12.dp))

                    FeatureRow(
                        checked = features.greetings,
                        locked = running,
                        title = "新招呼",
                        desc = "处理「收到的新招呼」里主动来找你的人，发一条即开启私聊",
                        onChange = { onChange(features.copy(greetings = it)) },
                    )
                    Spacer(Modifier.height(12.dp))

                    FeatureRow(
                        checked = features.deleteDeadChats,
                        locked = running,
                        title = "删除废弃会话",
                        desc = "回复时发现最后一条是我发的：超过 N 天没回，或属地不在选中地区（删前现场核实）",
                        onChange = { onChange(features.copy(deleteDeadChats = it)) },
                    )
                    Spacer(Modifier.height(12.dp))

                    FeatureRow(
                        checked = features.squareProactive,
                        locked = running,
                        title = "同城私聊",
                        desc = "去广场同城主动搭话",
                        onChange = { onChange(features.copy(squareProactive = it)) },
                    )

                    // 人像筛选（只在同城私聊开启时可用）
                    if (features.squareProactive) {
                        Spacer(Modifier.height(6.dp))
                        FeatureRow(
                            checked = features.portraitFilter,
                            locked = running,
                            title = "看脸筛选",
                            desc = "有配图的帖子先识别长相：偏瘦优先、美颜不重、长相可爱",
                            onChange = { onChange(features.copy(portraitFilter = it)) },
                        )
                    }

                    // 人数档位
                    if (features.squareProactive) {
                        Spacer(Modifier.height(8.dp))
                        Row(
                            Modifier.padding(start = 28.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("每轮", color = Dim.copy(alpha = 0.6f), fontSize = 11.sp)
                            Spacer(Modifier.width(4.dp))
                            listOf(5, 10, 15).forEach { n ->
                                val picked = n == features.proactiveCount
                                Surface(
                                    modifier = if (running) Modifier
                                    else Modifier.clickable {
                                        onChange(features.copy(proactiveCount = n))
                                    },
                                    shape = RoundedCornerShape(8.dp),
                                    color = when {
                                        running -> CardBg.copy(alpha = 0.3f)
                                        picked -> Accent.copy(alpha = 0.28f)
                                        else -> CardBg
                                    },
                                    border = androidx.compose.foundation.BorderStroke(
                                        1.dp,
                                        if (picked && !running) Accent else Color.Transparent
                                    ),
                                ) {
                                    Text(
                                        "$n",
                                        color = when {
                                            running -> Dim.copy(alpha = 0.4f)
                                            picked -> Accent2
                                            else -> Dim
                                        },
                                        fontSize = 12.sp,
                                        fontWeight = if (picked) FontWeight.SemiBold
                                        else FontWeight.Normal,
                                        modifier = Modifier.padding(
                                            horizontal = 16.dp, vertical = 6.dp
                                        )
                                    )
                                }
                            }
                            Spacer(Modifier.width(2.dp))
                            Text("个", color = Dim.copy(alpha = 0.5f), fontSize = 11.sp)
                        }
                    }

                    // ── 同城帖子评论（2026-11-25 新增）──
                    //
                    // 和「同城私聊」并列但独立开关：
                    // 私聊有送花墙，评论没有。两者都跑的时候串行（先私聊再评论），
                    // 因为它们共用同一个广场页面。
                    Spacer(Modifier.height(12.dp))
                    FeatureRow(
                        checked = features.squareComment,
                        locked = running,
                        title = "同城评论",
                        desc = "在广场帖子下评论（无送花墙，公开曝光）",
                        onChange = { onChange(features.copy(squareComment = it)) },
                    )

                    // 条数档位（只在勾了「同城评论」时显示）
                    if (features.squareComment) {
                        Spacer(Modifier.height(8.dp))
                        Row(
                            Modifier.padding(start = 28.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("每轮", color = Dim.copy(alpha = 0.6f), fontSize = 11.sp)
                            Spacer(Modifier.width(4.dp))
                            listOf(3, 5, 10).forEach { n ->
                                val picked = n == features.squareCommentCount
                                Surface(
                                    modifier = if (running) Modifier
                                    else Modifier.clickable {
                                        onChange(features.copy(squareCommentCount = n))
                                    },
                                    shape = RoundedCornerShape(8.dp),
                                    color = when {
                                        running -> CardBg.copy(alpha = 0.3f)
                                        picked -> Accent.copy(alpha = 0.28f)
                                        else -> CardBg
                                    },
                                    border = androidx.compose.foundation.BorderStroke(
                                        1.dp,
                                        if (picked && !running) Accent else Color.Transparent
                                    ),
                                ) {
                                    Text(
                                        "$n",
                                        color = when {
                                            running -> Dim.copy(alpha = 0.4f)
                                            picked -> Accent2
                                            else -> Dim
                                        },
                                        fontSize = 12.sp,
                                        fontWeight = if (picked) FontWeight.SemiBold
                                        else FontWeight.Normal,
                                        modifier = Modifier.padding(
                                            horizontal = 16.dp, vertical = 6.dp
                                        )
                                    )
                                }
                            }
                            Spacer(Modifier.width(2.dp))
                            Text("条", color = Dim.copy(alpha = 0.5f), fontSize = 11.sp)
                        }
                    }

                // ★ 删除规则配置（2026-11-26 简化）
                //
                // 用户要求：
                // 「超过N天的记录直接删除，非选中地域的也删除，
                //   这两个是命中一个条件就删除，两个都弄成配置」
                // 「地域不要详细到市，到省就行」
                if (features.deleteDeadChats) {
                    Spacer(Modifier.height(14.dp))

                    // ── 天数（命中即删）──
                    Text(
                        "多少天没新消息就删（0 = 不按天数删）",
                        color = Dim.copy(alpha = 0.6f),
                        fontSize = 11.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        listOf(0, 1, 2, 3, 5, 7, 14, 30).forEach { d ->
                            val sel = features.deadChatDays == d
                            Surface(
                                modifier = Modifier.clickable(enabled = !running) {
                                    if (!running) onChange(features.copy(deadChatDays = d))
                                },
                                shape = RoundedCornerShape(8.dp),
                                color = when {
                                    running -> Color(0xFF232B3D)
                                    sel -> Accent.copy(alpha = 0.22f)
                                    else -> Color(0xFF232B3D)
                                },
                            ) {
                                Text(
                                    if (d == 0) "关" else "$d",
                                    color = when {
                                        running -> Dim.copy(alpha = 0.4f)
                                        sel -> Accent2
                                        else -> Dim.copy(alpha = 0.7f)
                                    },
                                    fontSize = 11.sp,
                                    fontWeight = if (sel) FontWeight.SemiBold
                                    else FontWeight.Normal,
                                    modifier = Modifier.padding(
                                        horizontal = 9.dp, vertical = 5.dp
                                    ),
                                )
                            }
                            Spacer(Modifier.width(5.dp))
                        }
                        Text("天", color = Dim.copy(alpha = 0.5f), fontSize = 11.sp)
                    }

                    // ── 地区（命中即删）──
                    Spacer(Modifier.height(14.dp))
                    Text(
                        "可接受地区（IP 不在这里的也删，命中任一条件即删）",
                        color = Dim.copy(alpha = 0.6f),
                        fontSize = 11.sp,
                    )
                    Spacer(Modifier.height(8.dp))

                    val all = Features.ALL_REGIONS
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        all.chunked(7).forEach { rowItems ->
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                rowItems.forEach { region ->
                                    val picked = region in features.regions
                                    Surface(
                                        modifier = Modifier.clickable(enabled = !running) {
                                            if (running) return@clickable
                                            val next = features.regions.toMutableSet()
                                            if (picked) next.remove(region) else next.add(region)
                                            if (next.isEmpty()) return@clickable  // 至少留一个
                                            onChange(features.copy(regions = next))
                                        },
                                        shape = RoundedCornerShape(8.dp),
                                        color = when {
                                            running -> Color(0xFF232B3D)
                                            picked -> Accent.copy(alpha = 0.22f)
                                            else -> Color(0xFF232B3D)
                                        },
                                    ) {
                                        Text(
                                            region,
                                            color = when {
                                                running -> Dim.copy(alpha = 0.4f)
                                                picked -> Accent2
                                                else -> Dim.copy(alpha = 0.7f)
                                            },
                                            fontSize = 11.sp,
                                            fontWeight = if (picked) FontWeight.SemiBold
                                            else FontWeight.Normal,
                                            modifier = Modifier.padding(
                                                horizontal = 10.dp, vertical = 5.dp
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                }

                Spacer(Modifier.height(16.dp))

                // 完成按钮
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onDismiss() },
                    shape = RoundedCornerShape(12.dp),
                    color = Accent.copy(alpha = 0.9f),
                ) {
                    Text(
                        "完成",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(vertical = 11.dp),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                }
            }
        }
    }
}

/**
 * 青藤之恋的独立功能面板（2026-11-29 · 方案 B）。
 *
 * ── 为什么单独一张 ──
 *   青藤三个阶段（村口评论 / 清理喜欢 / 私信 dry-run）原来混在 Soul 的面板里，
 *   而青藤的卡片一直 `implemented=false`、点不开，于是「青藤的开关」只能从
 *   Soul 的长按面板里找 —— 用户根本联想不到。
 *   放行青藤卡片之后，长按青藤卡片就打开这个框。
 *
 * ── 锁定逻辑和 SoulFeatureSheet 一致 ──
 *   `running` 时整块只读（本轮已经按旧值跑完了，运行中改没有意义），
 *   顶部会明说「运行中不可改 · 要改配置请先停止运行」。
 *
 * ── 三段各自独立 ──
 *   1. 村口评论   —— 公开发言，带分段 / 每天几条 / 人像筛选
 *   2. 清理喜欢   —— 不可逆（只能取消不能撤销），随机单人、慢节奏
 *   3. 私信 dry-run —— 只读，不发送、不调模型
 *   三者互不依赖，各自一个总开关。
 */
@Composable
private fun IvyFeatureSheet(
    visible: Boolean,
    running: Boolean,
    features: Features,
    onChange: (Features) -> Unit,
    onDismiss: () -> Unit,
    onOpenType: () -> Unit = {},
) {
    if (!visible) return

    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false,
        ),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .heightIn(max = 620.dp),
            shape = RoundedCornerShape(18.dp),
            color = Color(0xFF1B2233),
        ) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 16.dp)) {
                // 标题行
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "青藤之恋 · 功能配置",
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (running) "运行中不可改" else "勾了才跑",
                        color = if (running) Color(0xFFFFA726) else Dim.copy(alpha = 0.55f),
                        fontSize = 10.sp
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        "关闭",
                        color = Accent2,
                        fontSize = 12.sp,
                        modifier = Modifier.clickable { onDismiss() }
                    )
                }

                Spacer(Modifier.height(4.dp))
                Text(
                    if (running) "要改配置请先停止运行"
                    else "长按青藤卡片可再次打开这个框",
                    color = Dim.copy(alpha = 0.5f),
                    fontSize = 10.sp
                )

                Spacer(Modifier.height(14.dp))

                Column(
                    Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                ) {
                    // ── 筛选口径入口（方案 B：抽成独立 sheet，两张卡都能进）──
                    FeatureRowEntry(
                        title = "筛选口径（我喜欢类型）",
                        desc = features.typeSummary(),
                        enabled = !running,
                        onClick = onOpenType,
                    )
                    Spacer(Modifier.height(12.dp))

                    // ── 村口评论 ──
                    FeatureRow(
                        checked = features.ivyComment,
                        locked = running,
                        title = "村口评论",
                        desc = "读村口动态，按偏好筛人后评论（每天 ${features.ivyCommentDaily} 条）",
                        onChange = { onChange(features.copy(ivyComment = it)) },
                    )
                    if (features.ivyComment) {
                        // 分段：同城 / 发现（**没有「关注」，原因见 Features.ivyCommentCity**）
                        Spacer(Modifier.height(8.dp))
                        ChoiceRow(
                            label = "分段",
                            options = listOf(1, 0),
                            current = if (features.ivyCommentCity) 1 else 0,
                            locked = running,
                            display = { if (it == 1) "同城" else "发现" },
                            onPick = { onChange(features.copy(ivyCommentCity = it == 1)) },
                        )

                        // 每天最多几条。「同城」「发现」共用一个计数（见 runIvyComments）
                        Spacer(Modifier.height(8.dp))
                        ChoiceRow(
                            label = "每天最多",
                            suffix = "条",
                            options = listOf(1, 3, 5),
                            current = features.ivyCommentDaily,
                            locked = running,
                            onPick = { onChange(features.copy(ivyCommentDaily = it)) },
                        )

                        // 人像筛选（及格线口径在独立 sheet「筛选口径」里）
                        Spacer(Modifier.height(10.dp))
                        FeatureRow(
                            checked = features.ivyPortraitFilter,
                            locked = running,
                            title = "人像筛选",
                            desc = "进她主页看相册大图：偏瘦、甜美可爱、二次元气质；没照片的跳过",
                            onChange = { onChange(features.copy(ivyPortraitFilter = it)) },
                        )
                    }

                    // ── 清理「我喜欢的」──
                    //
                    // ★ 为什么不套在 `if (features.ivyComment)` 里：
                    //   这两件事是两个独立功能（评论村口动态 / 取消喜欢过的人），
                    //   用户可能只想清理列表、完全不想评论。套在里面会导致
                    //   「不勾评论就永远看不到清理开关」。
                    //
                    // ★ 默认关：取消喜欢是**不可逆**的，删错了没有撤销。
                    // ★★ 2026-11-28 用户决定改成「随机单人、慢节奏」★★
                    //   用户原话：「一个人一个人的去取消，一次性对所有人是太浪费时间，
                    //   每次最多花十分钟，随机选择一个人点开，不追求一次性删完」。
                    Spacer(Modifier.height(10.dp))
                    FeatureRow(
                        checked = features.ivyCleanLikes,
                        locked = running,
                        title = "清理喜欢列表",
                        desc = "随机挑卡片看脸：看不清脸 / 分数 ≤ " +
                            "${Features.clampFacePass(features.ivyCleanFacePass)} 的取消喜欢" +
                            "（相互喜欢和高颜值不动，每次随机看 " +
                            "${Features.clampCleanMax(features.ivyCleanMax)} 人）",
                        onChange = { onChange(features.copy(ivyCleanLikes = it)) },
                    )
                    if (features.ivyCleanLikes) {
                        // 每次运行随机看几张卡（不可逆，先小量试）
                        // ★ 2026-11-28：选项从 [0,1,2,5,10,20] 收到 [1,2,3,5] ——
                        //   用户明确不要「一次性对所有人」，选项里就不该再出现 10/20。
                        //   「不删」仍然做得到：把上面那个总开关关掉即可，不必留一个 0 档。
                        Spacer(Modifier.height(8.dp))
                        ChoiceRow(
                            label = "每次随机看",
                            suffix = "人",
                            options = listOf(1, 2, 3, 5),
                            current = Features.clampCleanMax(features.ivyCleanMax),
                            locked = running,
                            display = { "$it" },
                            onPick = {
                                onChange(features.copy(ivyCleanMax = Features.clampCleanMax(it)))
                            },
                        )
                        // ★ 2026-11-28 用户要求的节奏说明：写得越具体，
                        //   越不容易被误解成「一次把列表清空」。
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "每次随机挑一张卡看脸，10 分钟内结束，不追求一次删完",
                            color = Dim.copy(alpha = 0.45f),
                            fontSize = 10.sp,
                            modifier = Modifier.padding(start = 28.dp)
                        )
                        // 脸评分及格线：<= 这个分就取消
                        // ★ 取值由 Features.clampFacePass 夹在 1..5（见该常量注释：
                        //   模型单票最低就是 5，线放到 6 以上等于把整页人全判不合格）
                        Spacer(Modifier.height(8.dp))
                        ChoiceRow(
                            label = "及格线",
                            suffix = "分",
                            options = listOf(3, 4, 5),
                            current = Features.clampFacePass(features.ivyCleanFacePass),
                            locked = running,
                            onPick = {
                                onChange(
                                    features.copy(
                                        ivyCleanFacePass = Features.clampFacePass(it)
                                    )
                                )
                            },
                        )
                        // ★ 调参实验的结论必须写在用户看得见的地方：
                        //   现有视觉模型在「5 分」这一档同时装着该删和该留的人，
                        //   按 5 删实测错删约 10%，所以默认停在 4（保守档）。
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "及格线旁提示：现有模型 5 分档分不开，建议保持 4",
                            color = Accent2.copy(alpha = 0.7f),
                            fontSize = 10.sp,
                            modifier = Modifier.padding(start = 28.dp)
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "只能取消，不能撤销。默认一次只随机看一个人，看过日志再调大。" +
                                "需要视觉模型已启用，否则一个都不动。",
                            color = Dim.copy(alpha = 0.45f),
                            fontSize = 10.sp,
                            modifier = Modifier.padding(start = 28.dp)
                        )
                    }
                    Spacer(Modifier.height(12.dp))

                    // ── 私信 dry-run ──
                    //
                    // 数据层（Features.ivyInboundDryRun）和编排层（Orchestrator 的
                    // runIvyInboundDryRun）早就有了，只是一直没有出口 —— 这里补上。
                    //
                    // ★ 和「村口评论」一样不套在 `if (features.ivyComment)` 里：
                    //   两者独立（评论是公开发言，私信是读别人的会话）。
                    // ★ locked 用 `running`：这个开关会真的去驱动导航进出会话，
                    //   运行中改它没有意义（本轮已经按旧值跑完了）。
                    FeatureRow(
                        checked = features.ivyInboundDryRun,
                        locked = running,
                        title = "私信 dry-run",
                        desc = "进已读会话读结构，只记日志不发送不调模型。" +
                            "一轮最多 ${features.ivyInboundMaxThreads} 条",
                        onChange = { onChange(features.copy(ivyInboundDryRun = it)) },
                    )
                    if (features.ivyInboundDryRun) {
                        // 一轮进几条会话。取值由 Features.sanitizeInboundMaxThreads 夹在 1..10
                        // （下限 1 而不是 0：勾了就至少扫 1 条，0 会变成静默空转）
                        Spacer(Modifier.height(8.dp))
                        ChoiceRow(
                            label = "一轮最多",
                            suffix = "条",
                            options = listOf(1, 2, 3, 5, 8, 10),
                            current = Features.sanitizeInboundMaxThreads(
                                features.ivyInboundMaxThreads
                            ),
                            locked = running,
                            onPick = {
                                onChange(
                                    features.copy(
                                        ivyInboundMaxThreads =
                                            Features.sanitizeInboundMaxThreads(it)
                                    )
                                )
                            },
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "每条都要「点开 → 等 1.5s → dump → 退出 → 等 1.2s」，" +
                                "10 条就接近 30 秒纯等待；未读会话一律不进。",
                            color = Dim.copy(alpha = 0.45f),
                            fontSize = 10.sp,
                            modifier = Modifier.padding(start = 28.dp)
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))

                // 完成按钮
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onDismiss() },
                    shape = RoundedCornerShape(12.dp),
                    color = Accent.copy(alpha = 0.9f),
                ) {
                    Text(
                        "完成",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(vertical = 11.dp),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                }
            }
        }
    }
}

/**
 * 「我喜欢类型（全局）」独立 sheet（2026-11-29 · 方案 B）。
 *
 * ── 为什么独立 ──
 *   这份配置**不属于任何一个平台**：年龄 / 身高 / 及格线 / 地区是各平台共用的
 *   筛选口径（Soul 的同城看脸、青藤的村口评论都读它，以后牵手/探探/她说/陌陌
 *   也读同一份）。原来它整块铺在 Soul 的功能面板里，既占高度，
 *   语义上也不对 —— 用户会以为「这是 Soul 的设置」。
 *
 * ── 入口 ──
 *   Soul 面板和青藤面板各有一行「筛选口径 →」，点进来都是这一个框，
 *   改一处两边都生效（features.type* 是同一份字段）。
 *
 * ── 写法 ──
 *   年龄 / 身高用两个 ChoiceRow 互相夹（onPick 过 Features.sanitizeTypeAge /
 *   sanitizeTypeHeight，保证 min<=max），及格线用 ChoiceRow，
 *   地区用「删除废弃会话」那块的省级多选网格。
 */
@Composable
private fun TypeSheet(
    visible: Boolean,
    running: Boolean,
    features: Features,
    onChange: (Features) -> Unit,
    onDismiss: () -> Unit,
) {
    if (!visible) return

    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false,
        ),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .heightIn(max = 620.dp),
            shape = RoundedCornerShape(18.dp),
            color = Color(0xFF1B2233),
        ) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 16.dp)) {
                // 标题行
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "我喜欢类型（全局）",
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (running) "运行中不可改" else "各平台共用",
                        color = if (running) Color(0xFFFFA726) else Dim.copy(alpha = 0.55f),
                        fontSize = 10.sp
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        "关闭",
                        color = Accent2,
                        fontSize = 12.sp,
                        modifier = Modifier.clickable { onDismiss() }
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "Soul 的同城看脸和青藤的村口评论都按这一份口径筛；以后接别的平台也用这份。",
                    color = Dim.copy(alpha = 0.5f),
                    fontSize = 10.sp
                )

                Spacer(Modifier.height(14.dp))

                Column(
                    Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                ) {
                    // 年龄区间：选的时候夹一下，保证 min <= max 且在 18–60 内
                    ChoiceRow(
                        label = "年龄从",
                        suffix = "岁",
                        options = listOf(18, 20, 22, 24, 26),
                        current = features.typeAgeMin,
                        locked = running,
                        onPick = { v ->
                            val (lo, hi) = Features.sanitizeTypeAge(v, features.typeAgeMax)
                            onChange(features.copy(typeAgeMin = lo, typeAgeMax = hi))
                        },
                    )
                    Spacer(Modifier.height(6.dp))
                    ChoiceRow(
                        label = "到",
                        suffix = "岁",
                        options = listOf(22, 24, 26, 27, 28, 30),
                        current = features.typeAgeMax,
                        locked = running,
                        onPick = { v ->
                            val (lo, hi) = Features.sanitizeTypeAge(features.typeAgeMin, v)
                            onChange(features.copy(typeAgeMin = lo, typeAgeMax = hi))
                        },
                    )
                    // 身高区间：同一套夹法（120–220，min <= max）
                    Spacer(Modifier.height(6.dp))
                    ChoiceRow(
                        label = "身高从",
                        suffix = "cm",
                        options = listOf(140, 145, 150, 155, 160),
                        current = features.typeHeightMin,
                        locked = running,
                        onPick = { v ->
                            val (lo, hi) = Features.sanitizeTypeHeight(v, features.typeHeightMax)
                            onChange(features.copy(typeHeightMin = lo, typeHeightMax = hi))
                        },
                    )
                    Spacer(Modifier.height(6.dp))
                    ChoiceRow(
                        label = "到",
                        suffix = "cm",
                        options = listOf(155, 160, 165, 170, 175, 180),
                        current = features.typeHeightMax,
                        locked = running,
                        onPick = { v ->
                            val (lo, hi) = Features.sanitizeTypeHeight(features.typeHeightMin, v)
                            onChange(features.copy(typeHeightMin = lo, typeHeightMax = hi))
                        },
                    )
                    // 及格线（0–100）：全局这份没有独立开关，无条件展示
                    Spacer(Modifier.height(6.dp))
                    ChoiceRow(
                        label = "及格线",
                        suffix = "分",
                        options = listOf(50, 60, 70),
                        current = features.typePortraitPass,
                        locked = running,
                        onPick = {
                            onChange(
                                features.copy(typePortraitPass = Features.clampTypePass(it))
                            )
                        },
                    )

                    // 可接受地区（省级多选，至少留一个）
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "可接受地区（省级，各平台共用）",
                        color = Dim.copy(alpha = 0.6f),
                        fontSize = 11.sp,
                    )
                    Spacer(Modifier.height(6.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Features.ALL_REGIONS.chunked(7).forEach { rowItems ->
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                rowItems.forEach { region ->
                                    val picked = region in features.typeRegions
                                    Surface(
                                        modifier = Modifier.clickable(enabled = !running) {
                                            if (running) return@clickable
                                            val next = features.typeRegions.toMutableSet()
                                            if (picked) next.remove(region) else next.add(region)
                                            if (next.isEmpty()) return@clickable  // 至少留一个
                                            onChange(features.copy(typeRegions = next))
                                        },
                                        shape = RoundedCornerShape(8.dp),
                                        color = when {
                                            running -> Color(0xFF232B3D)
                                            picked -> Accent.copy(alpha = 0.22f)
                                            else -> Color(0xFF232B3D)
                                        },
                                    ) {
                                        Text(
                                            region,
                                            color = when {
                                                running -> Dim.copy(alpha = 0.4f)
                                                picked -> Accent2
                                                else -> Dim.copy(alpha = 0.7f)
                                            },
                                            fontSize = 11.sp,
                                            fontWeight = if (picked) FontWeight.SemiBold
                                            else FontWeight.Normal,
                                            modifier = Modifier.padding(
                                                horizontal = 10.dp, vertical = 5.dp
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))

                // 完成按钮
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onDismiss() },
                    shape = RoundedCornerShape(12.dp),
                    color = Accent.copy(alpha = 0.9f),
                ) {
                    Text(
                        "完成",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(vertical = 11.dp),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                }
            }
        }
    }
}

/**
 * 「点这里进下一个面板」的一行（带 › 箭头）。
 *
 * 用途：面板里那些**不放开关、只放入口**的项（目前是「筛选口径 →」）。
 * 视觉上刻意和 [FeatureRow] 区分：FeatureRow 左边是 checkbox，
 * 这里是一整行可点的卡片，避免用户以为「点勾选框能关掉筛选口径」。
 */
@Composable
private fun FeatureRowEntry(
    title: String,
    desc: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF232B3D))
            .clickable(enabled = enabled) { if (enabled) onClick() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                color = if (enabled) Color.White else Dim.copy(alpha = 0.5f),
                fontSize = 12.sp
            )
            Text(
                desc,
                color = Dim.copy(alpha = 0.5f),
                fontSize = 10.sp,
                maxLines = 2,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            "›",
            color = if (enabled) Accent2.copy(alpha = 0.85f) else Dim.copy(alpha = 0.3f),
            fontSize = 16.sp,
        )
    }
}

/**
 * 一行「选项按钮组」（`每天最多 [1][3][5] 条` 那种写法）。
 *
 * ── 为什么抽出来 ──
 *   面板里已经有 4 处一模一样的 Surface 按钮组（每天最多 / 每轮 / 只看最近 / 天数），
 *   青藤那块还要再来 5 组。抽一个就不会再复制粘贴出一堆字号不一致的副本。
 *   老的四处**没动**（正在用，改它们只会引入回归风险）。
 *
 * @param options  每个选项的「值」（不一定是显示文字，见 [display]）
 * @param current  当前选中的值
 * @param suffix   单位文字（「条」「个」「岁」「分」），空则不显示
 * @param display  值 → 显示文字；默认直接 toString
 */
@Composable
private fun <T> ChoiceRow(
    label: String,
    options: List<T>,
    current: T,
    locked: Boolean,
    suffix: String = "",
    display: (T) -> String = { it.toString() },
    onPick: (T) -> Unit,
) {
    Row(
        Modifier
            .padding(start = 28.dp)
            // 年龄那一行有 5 个选项，窄屏会超出面板宽度 → 允许横向滚，
            // 而不是让最后一个选项被裁掉（裁掉就选不到 26/28）。
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, color = Dim.copy(alpha = 0.6f), fontSize = 11.sp)
        Spacer(Modifier.width(4.dp))
        options.forEach { v ->
            val picked = v == current
            Surface(
                modifier = if (locked) Modifier else Modifier.clickable { onPick(v) },
                shape = RoundedCornerShape(8.dp),
                color = when {
                    locked -> CardBg.copy(alpha = 0.3f)
                    picked -> Accent.copy(alpha = 0.28f)
                    else -> CardBg
                },
                border = androidx.compose.foundation.BorderStroke(
                    1.dp,
                    if (picked && !locked) Accent else Color.Transparent
                ),
            ) {
                Text(
                    display(v),
                    color = when {
                        locked -> Dim.copy(alpha = 0.4f)
                        picked -> Accent2
                        else -> Dim
                    },
                    fontSize = 12.sp,
                    fontWeight = if (picked) FontWeight.SemiBold else FontWeight.Normal,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }
        }
        if (suffix.isNotEmpty()) {
            Spacer(Modifier.width(2.dp))
            Text(suffix, color = Dim.copy(alpha = 0.5f), fontSize = 11.sp)
        }
    }
}

/** 一行功能开关 */
@Composable
private fun FeatureRow(
    checked: Boolean,
    locked: Boolean,
    title: String,
    desc: String,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = { onChange(it) },
            enabled = !locked,
            colors = CheckboxDefaults.colors(
                checkedColor = Accent,
                uncheckedColor = Dim.copy(alpha = if (locked) 0.3f else 0.5f),
            ),
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                color = if (locked) Dim.copy(alpha = 0.5f) else Color.White,
                fontSize = 12.sp
            )
            Text(
                desc,
                color = Dim.copy(alpha = 0.5f),
                fontSize = 10.sp
            )
        }
    }
}


@Composable
private fun ActionRow(
    state: EngineState,
    onRun: () -> Unit,
    onStop: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (state.running) {
            // ── 运行中：只有一个「停止」按钮 ──
            // 用户要求：「开始之后就不能再按开始了，加个停止功能，
            //          只有停止后或者主动按停止后，开始功能继续」
            Button(
                onClick = onStop,
                modifier = Modifier.weight(1f).height(48.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFFB3261E),   // 红色，明显区别
                )
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    color = Color.White,
                    strokeWidth = 2.dp
                )
                Spacer(Modifier.width(10.dp))
                Text("停止", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
        } else {
            Button(
                onClick = onRun,
                modifier = Modifier.weight(1f).height(48.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Accent)
            ) {
                Icon(Icons.Default.PlayArrow, null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(6.dp))
                Text("立即检查", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

/**
 * 运行日志区（可折叠）。
 *
 * ── 为什么折叠（2026-11-24 用户实测反馈）──
 * 原来日志区用 weight(1f) 占满剩余空间，手机上把按钮挤到屏幕外了。
 * 改成：默认只显示最后 3 条，点标题展开看全部。
 *
 * 运行中自动展开（这时候日志最重要）。
 */
@Composable
private fun LogSection(
    logs: List<LogItem>,
    running: Boolean,
) {
    var expanded by remember { mutableStateOf(false) }
    // 运行中自动展开
    LaunchedEffect(running) {
        if (running) expanded = true
    }

    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 6.dp)
                .clickable { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "运行日志",
                color = Dim,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
            if (logs.isNotEmpty()) {
                Spacer(Modifier.width(6.dp))
                Text(
                    "${logs.size} 条",
                    color = Dim.copy(alpha = 0.45f),
                    fontSize = 10.sp
                )
            }
            Spacer(Modifier.weight(1f))
            Text(
                if (expanded) "收起 ▲" else "展开 ▼",
                color = Accent2.copy(alpha = 0.7f),
                fontSize = 10.sp
            )
        }

        if (logs.isEmpty()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .height(110.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    Icons.Default.Inbox, null, tint = Dim.copy(alpha = 0.3f),
                    modifier = Modifier.size(32.dp)
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "还没有日志\n点下方按钮开始",
                    color = Dim.copy(alpha = 0.5f),
                    fontSize = 11.sp,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    lineHeight = 16.sp
                )
            }
        } else {
            // 收起时只显示最后 3 条，展开时给固定的高度（避免无限拉长）
            val shown = if (expanded) logs else logs.takeLast(3)
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(if (expanded) 260.dp else (shown.size * 46).dp.coerceAtMost(150.dp))
                    .padding(horizontal = 20.dp)
            ) {
                LogList(shown, Modifier.fillMaxSize())
            }
        }
    }
}

@Composable
private fun LogList(logs: List<LogItem>, modifier: Modifier = Modifier) {
    val listState = rememberLazyListState()

    LaunchedEffect(logs.size) {
        if (logs.isNotEmpty()) {
            listState.animateScrollToItem(0)
        }
    }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        reverseLayout = true
    ) {
        items(logs.asReversed()) { item ->
            LogRow(item)
        }
    }
}

@Composable
private fun LogRow(item: LogItem) {
    val color = when (item.level) {
        "sent" -> Sent
        "warn" -> Warn
        "error" -> Err
        else -> Color(0xFFB8C0D4)
    }
    val icon = when (item.level) {
        "sent" -> Icons.Default.Send
        "warn" -> Icons.Default.Warning
        "error" -> Icons.Default.Error
        else -> Icons.Default.Circle
    }

    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            item.time,
            color = Dim.copy(alpha = 0.6f),
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(top = 2.dp)
        )
        Spacer(Modifier.width(8.dp))
        Icon(
            icon, null, tint = color.copy(alpha = 0.7f),
            modifier = Modifier.size(12.dp).padding(top = 3.dp)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            item.text,
            color = color,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            modifier = Modifier.weight(1f)
        )
    }
}