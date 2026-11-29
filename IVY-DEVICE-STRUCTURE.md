# 青藤私信：真机结构证据（2026-11-28，Lenovo TB-J716F 平板，Android 13）

采集方式：u2 server（`u2.jar` 自 APK 提取，adb shell 独立启动，不经 SoulMate）。只记录控件标识和位置，不记录文本。

## 消息列表（`bottom_message_tab`）

- 容器：`conversation_rv`，直接子节点 = 行，行高 228px（平板 1079×2399）。
- 每行：`head_icon_view`（x=48，固定左侧）+ `nickname_tv` + `timestamp_tv` + `conversation_info_block2`（含 `special_message_ll` + `content_tv`）。
- **未读判定**：`badge_view_num` 的 `text` 是纯数字 → 未读；无数字 → 已读。这是可靠的已读/未读依据。
- **ROW0 是横幅不是会话**：点它跳到「喜欢」页（`bottom_like_tab`）。列表索引从 1 起才是会话。
- `special_message_ll` 存在的行是特殊消息（系统/提示），不是普通会话。
- 列表会滚动，**不能按索引定位**，必须每次重新解析 bounds。
- `bottom_message_tab` 在冷启动后可能落到「喜欢我」子页（`like_me_tab`/`visitor_tab`），再点一次才到会话列表。

## 会话页（已进入 2 条，其中一条有来有回）

- Activity：`com.wepie.ivy.chat.FriendChatActivity`。
- 顶部：`title_bar_root` > `back_press` + `avatar_iv` + `title_tv` + `user_status_tv`。
- 消息列表：`recycler_view` > item > `chat_time_tv`（居中时间戳，x 392–687）+ `chat_message_ll`（全宽）> `head_icon_view` + `TextView`（气泡文本）。
- **方向判定（已验证）**：`head_icon_view` 的 x1 **严格分两组**，中间没有散值：
  - 对方 x1 = **36**（屏幕左侧），己方 x1 = **930**（屏幕右侧）。
  - 屏幕宽 1079，两组**镜像对称**；实测同屏 4:4 交替（双方各 4 条，左右轮流出）。
  - 判定规则：`x1 < 宽度/2` → HER；`x1 > 宽度/2` → ME；`2*x1 == 宽度`（正压中线）→ UNKNOWN。
- 气泡文本是**无 resource-id 的 TextView**，在 `chat_message_ll` 内，用「在 `head_icon_view` 右侧 / 左侧」区分。

## 输入区结构（已验证）

输入区在 **y 2166–2328**，挂在 `chat_status_va` 这个 ViewAnimatorCompat 下，层级为：

```
chat_status_va
└─ send_view
   └─ send_view_content_ll
      └─ input_area_ll
         ├─ voice_switch_btn                ImageView  [36,2208][114,2286]   clickable  语音切换
         ├─ layout_content_et
         │  └─ send_et                      EditText   [144,2193][840,2300]  clickable  输入框 ★唯一稳定锚点
         ├─ chat_expression_or_keyboard_iv  ImageView  [870,2214][942,2286]             表情/键盘
         └─ extension_or_send_va            ViewAnimator [972,2214][1044,2301]          发送位
```

- `send_et` 是**唯一的稳定锚点**：它是 EditText、带 rid、位置固定，判断「这条会话能不能回」只看它。
- `extension_or_send_va` 是**发送位**，但它是 `ViewAnimator` 且会有两种显示态：当前状态下显示 `chat_extension_iv`（加号），**输入文字之后才切换成发送按钮**。所以发送键**没有常驻 rid**，只能用 `extension_or_send_va` 的几何位置来定位。
- `chat_bottom_quick_view`（**[0,2034][1079,2166]**）在输入框**正上方**，内含 3 个 clickable 的快捷操作。它**不是消息**，解析消息列表时必须排除。

## 关键发现：输入区不是每条会话都有（已修正）

不是「所有会话都没有输入框」——上次进的那条没有，这次这条有：

- 会话 A（2 条消息，均对方发送，用户从未回复）：底部是 `contact_us_tv`（x 0–538）+ `community_rule_tv`（x 541–1079），**没有 `send_et`** → 不可回复。
- 会话 B（有来有回）：底部是上面那棵完整的输入区树，`send_et` 在 → 可回复。
- 结论：**`replyable` 的判定依据是 `send_et` 是否存在**，不是「有没有 `contact_us_tv`」——后者只是 A 那种形态的附带现象，不是判据。
- 接入时仍然必须先检测 `send_et`，不存在就跳过，不能盲发。

## 待验证

- `extension_or_send_va` 切到发送态后，发送按钮的实际 rid。**需要输入文字后再 dump；不要为了取这个 rid 去输入任何内容**（取 rid 的手段必须是只读的）。
- 消息 item 的稳定标识：目前只有位置和文本，没有 message-id。
- 时间戳 `chat_time_tv` 的格式（是否可用于去重）。
- 会话页 `title_tv` 是否带状态后缀（如「她 在线」）——管线现在用 `title == rowName` 精确匹配做点击后身份核对，带后缀会判 `IDENTITY_UNKNOWN`。真机验证时若大量 `title_mismatch`，需要先观察 title 格式再决定是否加后缀剥离。

## 设备侧经验

- 该平板 adb `shell` 身份下 `uiautomator dump` 报 `Bad file descriptor`，Shizuku（同为 ADB 启动的 shell）同样失败。**u2 是唯一可用通道**。
- linlinlink（`com.linlinapp.android`）无障碍、UU 远程（`com.netease.uuremote`）都会占用 UiAutomation，需先关闭。
- 平板上 SoulMate 是 11/24 旧版，曾在未启动情况下运行，已 force-stop。
