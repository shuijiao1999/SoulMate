package com.love.soulmate.platform

/**
 * 平台注册表。
 *
 * 设计目的：App 不能只绑死 目标应用。以后接青藤/牵手/小红书时，
 * 只要实现 PlatformDriver 并在这里注册，UI 的勾选项会自动出现，
 * 不需要改界面代码。
 *
 * 目前状态：
 *   目标应用      —— 已实现（读列表/读对话/发送/匹配）
 *   其他      —— 占位，勾选后会在日志里提示「未实现」
 */
enum class Platform(
    val id: String,
    val label: String,
    val pkg: String,
    val implemented: Boolean,
    val note: String = "",
) {
    SOUL(
        id = "soul",
        label = "Soul",
        pkg = "cn.soulapp.android",
        implemented = true,
        note = "已支持：匹配 / 读消息 / 自动回复",
    ),
    QINGTENG(
        id = "qingteng",
        label = "青藤之恋",
        // ★ 2026-11-28 核对真机包名：青藤的 Activity 全是 `com.wepie.ivy.*`
        //   （`com.wepie.ivy.like.mylike.MyLikeActivityV2` 等）。原来的
        //   `com.qingteng.app` 是凭空猜的，按包名判断前台 / 按包名过滤节点时全部落空。
        pkg = "com.wepie.ivy",
        /**
         * ★ 2026-11-29 放行（原来是 false）。
         *
         * ── 为什么现在能开 ──
         *   三个青藤阶段（村口评论 / 清理喜欢 / 私信 dry-run）都已落地并有独立开关，
         *   界面也拆出了「青藤之恋 · 功能配置」这张独立面板（方案 B）。
         *   再挂着 `implemented=false` 就变成「功能有了、卡片却点不开」。
         *
         * ── 注意 ──
         *   它**不进** [driverOf]：IvyBot 刻意不实现 ChatPlatform（青藤没有
         *   「读会话 → 生成 → 发送」这条通用链路，三个阶段都是独立导航）。
         *   所以 Orchestrator 的平台循环里给青藤单独 `continue`，
         *   阶段入口靠 `ivyPlatformEnabled()` 判断平台勾没勾。
         */
        implemented = true,
        note = "已支持：村口评论 / 清理喜欢 / 私信 dry-run",
    ),
    QIANSHOU(
        id = "qianshou",
        label = "牵手",
        // ★ 2026-11-28：牵手实际包名是 `com.tantan.x`（探探团队的产品），
        //   原值 `com.qianshou.app` 是错的。
        pkg = "com.tantan.x",
        implemented = false,
        note = "预留",
    ),
    XIAOHONGSHU(
        id = "xiaohongshu",
        label = "小红书",
        pkg = "com.xingin.xhs",
        implemented = true,
        note = "已支持：读消息 / 自动回复（未互关每天1条）",
    ),
    TANTAN(
        id = "tantan",
        label = "探探",
        pkg = "com.p1.mobile.putong",
        implemented = false,
        note = "预留",
    ),
    /**
     * SheSay（她说）。
     *
     * ★ 2026-11-28 新增，`implemented = false`：
     *   只登记包名，让「平台列表」里的名字和包名对得上；
     *   `sanitize()` 会把未实现的剔掉，所以它**不会**在任何链路里被当成可运行平台。
     */
    SHESAY(
        id = "shesay",
        label = "她说",
        pkg = "com.intelcupid.shesay",
        implemented = false,
        note = "预留",
    ),
    /** 陌陌。同上：只登记包名，未实现。 */
    MOMO(
        id = "momo",
        label = "陌陌",
        pkg = "com.immomo.momo",
        implemented = false,
        note = "预留",
    );

    companion object {
        fun byId(id: String): Platform? = entries.firstOrNull { it.id == id }

        /**
         * 默认只勾 Soul。
         *
         * ★ 2026-11-27：小红书接进来之后不能再返回「所有已实现平台」——
         *   那样一升级就会自动开始跑小红书（用户还没配限流、也没确认话术）。
         *   小红书要用户在平台上手动勾选才跑。
         */
        fun defaultSelected(): Set<String> = setOf(SOUL.id)

        /** 过滤掉未实现的（历史配置里可能残留），保证跑起来不会卡 */
        fun sanitize(ids: Set<String>): Set<String> {
            val usable = ids.mapNotNull { byId(it) }.filter { it.implemented }
            return if (usable.isEmpty()) defaultSelected() else usable.map { it.id }.toSet()
        }

        /**
         * 拿这个平台的驱动实现。
         *
         * ── 2026-11-27 ──
         * 现在真的返回 driver 了：Soul 和 小红书 都实现了 [ChatPlatform]，
         * 通用回复循环只面对这个接口，不再直接写 `SoulBot.xxx` / `XhsBot.xxx`。
         * 以后接青藤/牵手，实现 ChatPlatform 再在这里加一个分支即可。
         */
        fun driverOf(id: String): ChatPlatform? = when (byId(id)) {
            SOUL -> com.love.soulmate.soul.SoulBot
            XIAOHONGSHU -> com.love.soulmate.xhs.XhsBot
            else -> null
        }

        /** 所有「已实现」的平台（不再检查 driver，因为已弃用该抽象） */
        fun runnable(): List<Platform> = entries.filter { it.implemented }
    }
}
