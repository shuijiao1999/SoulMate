package com.love.soulmate.platform

/**
 * 聊天类 App 的统一驱动接口。Orchestrator 只依赖这个接口，不依赖具体 Bot。
 *
 * ── 为什么要有它（2026-11-27）──
 *   「进列表 → 扫列表 → 打开会话 → 读消息 → 发送」这套动作 Soul 和小红书
 *   都已经各写了一遍，但 Orchestrator 里是直接 `SoulBot.xxx` / `XhsBot.xxx` 硬调，
 *   于是同一个回复循环想复用到第二个平台就只能复制一份（小红书那段就是这么来的）。
 *   收到这个接口之后，回复循环只面对 ChatPlatform，
 *   以后接青藤/牵手只要实现接口 + 在 [Platform.driverOf] 里注册就行。
 *
 * ── 约定 ──
 *   · 所有方法都可能在「不确定当前停在哪一页」时被调用，
 *     实现内部自己负责导航兜底，失败返回 null / false / 空列表，不要抛异常。
 *   · 需要人介入的情况（掉登录、拉不起 App）用 [ensureChatList] 的返回字符串上报。
 */
interface ChatPlatform {
    /** 目标 App 包名 */
    val pkg: String

    /** 进到消息列表。@return null=成功；否则是失败原因（需要人介入，如掉登录） */
    fun ensureChatList(): String?

    /** 扫消息列表（从顶部开始）。失败/读不到返回空列表。 */
    fun collectChats(): List<ChatRow>

    /** 打开指定昵称的会话；用聊天页标题确认真的进去了。 */
    fun openChat(name: String): Boolean

    /** 读当前会话的消息。调用前应已 openChat 成功。 */
    fun readChat(): ChatDetail

    /** 发一条消息（内部自己做读回验证）。 */
    fun send(text: String): SendResult

    /** 退回消息列表；@return 是否成功 */
    fun backToChatList(): Boolean

    /**
     * 进对话页后等布局稳定。默认什么都不做。
     *
     * 只有小红书需要（它的页面有淡入动画，dump 出来的坐标是动画中间态）。
     * 放进接口是为了让回复循环不必 `is XhsBot` 分支判断。
     */
    fun settleChatPage() {}
}
