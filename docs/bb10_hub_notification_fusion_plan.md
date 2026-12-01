# BlackBerry 10 Hub 全功能拆解与 Android 通知体系深度融合方案

## 目标背景与设计总纲

基于 `/home/wayne/下载/P26/bb hub/` 下的 **5 张 BlackBerry Passport 原机无损截图**（`1440×1440` `1:1` 方屏，BB10 OS 10.3.x）与 **`01:05` 真机常规操作视频（`20261124_221336.mp4`）** 的逐帧像素级拆解，结合当前 Zinwa P26（LineageOS 24.0 / Android 17）中 `SystemUI` 与 `BB10Launcher` 的现有通知链路源码审查，本方案旨在解决两大核心命题：

1. **打破「所有 Android 通知一股脑塞进 Hub」的割裂感，建立 BB10 原生六大承载面（6 Native Surfaces）全局分流架构**：
   - 在原生 BB10 中，Hub 本质是 **PIM 通讯与高价值事件中心**，而非杂乱的状态栏回收站——例如**蓝牙接收请求是居中模态弹窗**、**蓝牙/传输进度是常驻进度 Toast**、**后台连接状态归属顶栏图标/下拉快捷设置**、**流媒体归属快捷设置与锁屏媒体条**。我们将 Android 的全量 `Notification` 属性（`flags`、`category`、`Style`、`Progress`、`PendingIntent`、`ShortcutInfo`、`Ranking`）100% 映射转化为对应的 BB10 交互组件。
2. **彻底攻克 Android「通知点击后 Dismiss / 二次点击无响应」与 Hub 历史留存的固有矛盾，并将 Hub UI 1:1 升级至 Passport 10.3 原生形态**：
   - 解决当前 `HubRepository` 在标已读或首次点击后销毁 `PendingIntent` 导致二次点击失效或盲跳应用首页的问题；
   - 修正当前 Phase 3 Hub 中的非原生设计（移除顶部分类胶囊条、补齐 **BB10 底部五键专属操作栏 + 居中凸起蓝色 `编写` 按钮**、**左侧推挤式纯黑账户抽屉**、**右侧物理快捷键菜单抽屉**、**长按右侧滑入窄条悬停气泡菜单**、**顶栏 `≡✓` 行内分拣模式**、**顶置下沉式快速回复卡片**、**吸顶日期条** 与 **双指捏合过滤**）。

---

## User Review Required

> [!IMPORTANT]
> **跨仓边界与无损回退保证**
> 1. 全部改动严格收敛于个人已 Fork 的 `frameworks/base`（`packages/SystemUI`，`p26-lab`）与 `packages/apps/BB10Launcher`（`p26-lab`），不修改 AOSP 核心 `NotificationManagerService` 或蓝牙模块源码，全部产物位于 `system_ext` 分区，支持 `p26-dev push SystemUI BB10Launcher -p system_ext --soft-reboot` 秒级热更。
> 2. 所有新增弹窗（`BB10SystemPromptDialog`）与常驻进度条（`BB10PersistentToast`）均受全局 **`bb10_ui_enabled` 开关** 管控；关闭 BB10 UI 模式时 100% 无损恢复原生 Android 状态栏、通知抽屉与横幅弹窗。

---

## Open Questions（待对齐的关键融合决策）

在正式编码前，请确认以下 **5 项关键产品设计取舍**（均已给出优先遵循 BB10 体验的推荐默认项）：

> [!WARNING]
> **决策 1：一次性普通应用通知（`FLAG_AUTO_CANCEL` 且非聊天/短信/通话/邮件）在点击消费后的去留策略？**
> - **方案 A（推荐 — 智能分级留存 + BB10 详情阅读卡兜底）**：
>   - **纯系统/临时动作提示**（如「登录 Wi-Fi 网络 Captive Portal」、「USB 用途选择」、「低电量提示」、「安装包权限确认」）：属于瞬态动作，**一旦点击或系统自动消除，立即从 Hub 自动移除**，绝不留死条目；
>   - **有内容阅读价值的普通应用通知**（如银行动账推送、物流状态、B站/小红书动态、系统验证提醒如截图 1 的 `BlackBerry ID`）：首次点击触发 `PendingIntent` 直达目标页并转为**已读（灰色图标 + 常规字重）留在 Hub**；若原 `PendingIntent` 已被应用 Dismiss，**再次点击时滑入「BB10 原生 Hub 内置通知详情页」**（展示完整保存的 `BigText` 多行全文、时间、支持一键复制验证码/链接，底部附带明确的 **`[打开 <应用名>]`** 与 **`[删除]`** 按钮），彻底杜绝「点击无响应」或「莫名冷启动到无关首页」。
> - **方案 B（激进清理）**：除短信、通话、IM 聊天、邮件、已完成下载/蓝牙文件外，其余所有带 `FLAG_AUTO_CANCEL` 的普通应用通知在**用户点击打开后一律从 Hub 自动移除**（仅未点击划掉时保留在 Hub）。

> [!IMPORTANT]
> **决策 2：三方 Android 应用图标在 Hub 列表行中的视觉融合方式？**
> 截图 1 与视频显示：原生 BB10 对短信/通知/邮件采用**未读金黄彩色矢量图标（`#ECC01B`）+ 粗体标题**、**已读中性单色灰图标（`#808080`）+ 常规字重标题**（无左侧彩色竖条）。但在 Android 上，微信、Telegram、支付宝、淘宝等应用繁多，若全部统一画成黄色小铃铛会丧失应用辨识度。
> - **方案 A（推荐 — 原生分类矢量图标 + 三方应用「未读全彩 / 已读去色单色灰 `#808080`」混合体系）**：
>   - **系统原生源**（短信 `信息`、通话记录 `通话`、下载完成、蓝牙文件、系统通知）：100% 采用截图 1 同款 **BB10 矢量分类图标**（未读 `#ECC01B` 金黄 / 未接 `#DC2626` 红 / 已接 `#007399` 蓝青，已读 `#808080` 中性灰）；
>   - **三方应用通知**（微信、Telegram、邮箱等）：**未读时显示全彩应用图标 + 粗体标题**，**已读时自动将应用图标去色转为 `#808080` 单色灰度轮廓 + 常规字重标题**！既 100% 保留 BB10「一眼扫过只有未读有色彩、已读全部退入静谧灰阶」的视觉秩序，又能通过图标轮廓秒认微信/Telegram。
> - **方案 B（纯 BB10 分类图标）**：所有三方 IM 统一画 BB10 气泡图标、所有普通 App 统一画 BB10 铃铛图标，仅靠标题或前缀区分应用。

> [!NOTE]
> **决策 3：长耗时下载进度（如浏览器/应用商店下载几个 GB 文件）的常驻 Toast 交互细节？**
> - 蓝牙文件传输通常在数秒至一两分钟内结束，非常适合**全程显示 BB10 顶部/浮动常驻进度 Toast**；但 Android 应用商店或浏览器下载大文件可能持续 10 分钟以上。
> - **推荐设计**：蓝牙收发进度默认全程展开为 **BB10 常驻进度 Toast**（完成后自动收起并将接收记录送入 Hub `蓝牙` 分类）；对于持续超过 `8s` 或用户主动上推的非蓝牙大文件下载 Toast，支持**一键折叠为顶栏右侧极简进度微胶囊（显示百分比，点按可随时再展开查看/取消）**，既不进 Hub 制造垃圾进度条，又不长期遮挡屏幕操作。是否认可该处理？

> [!NOTE]
> **决策 4：Hub 底部操作栏左二槽位与「编写 (`编写` 蓝色主按钮)」的目标动作？**
> - 在截图 1 中底部栏为 `☰ | 附件 | 编写 | 搜索 | ⋮`，而在视频 `00:09` 中底部栏为 `☰ | Priority Hub | 编写 | 搜索 | ⋮`（因为 Android 通知不含独立邮件附件库，**推荐左二槽位设为 `Priority Hub`（重要/未读优先视图）**，或在设置中可选）。
> - 点击正中央凸起蓝色 **`编写`（Compose）** 按钮时，由于 Android 没有内置全能邮件客户端，**推荐弹出紧凑的 BB10 上滑新建面板**（如：`新建短信`、`拨号`、以及已安装的邮箱/IM 快捷发起如 Gmail/微信/Telegram；若当前正处于 `信息` 过滤页则直接拉起新建短信）。是否认可？

> [!NOTE]
> **决策 5：长期规划文档归档确认**
> - 按照工作区规范，本规划与架构设计文档在您审阅后，**是否需要同步持久化归档至代码库 [`packages/apps/BB10Launcher/docs/bb10_hub_notification_fusion_plan.md`](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/docs/)**（与现有的 [bb10_launcher_design_spec.md](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/docs/bb10_launcher_design_spec.md)、[bb10_statusbar_qs_plan.md](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/docs/bb10_statusbar_qs_plan.md) 和 [bb10_lockscreen_plan.md](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/docs/bb10_lockscreen_plan.md) 统一维护）？

---

## 一、Android 全量通知类型拆解与 BB10 六大交互面转化矩阵

### 1.1 全局通知分流架构图（6 Native BB10 Surfaces）

```mermaid
flowchart TD
    In["Android 通知与通讯事件源\nStatusBarNotification + Ranking + SMS/MMS/CallLog/Calendar"] --> Classifier["BB10 通知语义与生命周期分类器\n(flags / category / Style / Progress / Actions / ShortcutInfo)"]

    Classifier -->|"1. 硬件/连接配对与接收确认\n(蓝牙OPP待确认 / 蓝牙配对 / USB授权 / QuickShare接收)"| S3["承载面 3: BB10 系统模态确认弹窗\n(BB10SystemPromptDialog)\n居中弹窗 [拒绝 | 接受], 不进 Hub"]

    Classifier -->|"2. 活跃文件传输与任务进度\n(蓝牙收发进度 / 下载进度 / ProgressStyle)"| S4["承载面 4: BB10 常驻进度 Toast\n(BB10PersistentToast)\n实时进度条+文件名, 进行中不进 Hub\n完成后收起并将结果写入 Hub"]

    Classifier -->|"3. 媒体会话播放控制\n(EXTRA_MEDIA_SESSION / MediaStyle)"| S5["承载面 5: BB10 快捷设置媒体条 & 锁屏音乐条\n(BB10MediaBar / LockscreenMedia)\n不进 Hub, 不弹横幅"]

    Classifier -->|"4. 后台守护进程与静默硬件状态\n(FLAG_FOREGROUND_SERVICE / VPN / 热点 / 充电 / 输入法)"| S6["承载面 6: BB10 顶栏系统图标 & Active Frames\n静默过滤, 不进 Hub"]

    Classifier -->|"5. 来电与紧急响铃\n(CATEGORY_CALL / ALARM + fullScreenIntent)"| S2A["承载面 2A: 锁屏全屏响铃 / 解锁态 BB10 粘性来电横幅\n通话结束后由 CallLog 汇入 Hub"]

    Classifier -->|"6. 通讯消息、提醒与可阅读应用通知\n(SMS / IM / Email / 日程 / 下载完成 / 社交与业务通知)"| S2B["承载面 2B: BB10 顶置 Instant Preview 横幅\n(仅解锁态高优新通知 ~3.5s, 含行内回复 & 预览关闭×)"]
    S2B --> S1["承载面 1: BlackBerry Hub 统一收件箱\n(联动锁屏 5 类脊线预览 & 桌面红星 * 角标)"]
```

### 1.2 Android 11 大通知类型逐项拆解与转化对照表

结论先行：**Android 的全部通知类型均可通过 `flags + category + extras + actions + Ranking` 的确定性特征组合，100% 无死角地转化为纯正的 BB10 交互组件。**

| 序号 | Android 通知类型与典型代表 | 关键识别特征（AOSP 源码级） | 是否进入 Hub | 转化后的 BB10 目标交互形态 | 二次点击 / 销毁生命周期处理 |
| :--- | :--- | :--- | :---: | :--- | :--- |
| **1** | **系统/硬件即时二元确认**<br>• 蓝牙接收文件请求 (`BluetoothOpp` `WHERE_CONFIRM_PENDING`)<br>• 蓝牙配对请求 (`Settings`/`Bluetooth`)<br>• Quick Share / Nearby 接收确认<br>• USB 调试/文件传输授权提示 | `FLAG_ONGOING_EVENT`（或系统特权包 `com.android.bluetooth` / `com.android.settings` / `gms`）+ 包含成对正负语义按钮（`接受/拒绝`、`配对/取消`、`允许/禁止`）+ 无 `RemoteInput` 且无 `EXTRA_PROGRESS_MAX > 0` | **否** | **BB10 系统模态确认弹窗 (`BB10SystemPromptDialog`)**：<br>屏幕居中弹出硬朗直角深/浅色卡片，展示设备名、文件名、文件大小（`EXTRA_SUB_TEXT`）及底部等宽分割 **`[拒绝 \| 接受]`** 按钮（支持 P26 物理键盘 `Enter` 接受 / `Esc` 拒绝）。用户操作或发送方超时取消后弹窗立即关闭。 | 不入 Hub，无残留失效按钮问题。 |
| **2** | **实时文件传输与下载进度**<br>• 蓝牙发送/接收中 (`BluetoothOpp` `NOTIFICATION_ID_PROGRESS`)<br>• 系统/浏览器/应用商店下载 (`DownloadProvider` 等)<br>• Android 16/17 `ProgressStyle` 实时进度 | `EXTRA_PROGRESS_MAX > 0` 或 `EXTRA_PROGRESS_INDETERMINATE == true` 或 `category == CATEGORY_PROGRESS`（排除静默后台同步 `IMPORTANCE_LOW + FLAG_FOREGROUND_SERVICE`） | **进行中：否**<br>**完成后：是** | **BB10 常驻进度 Toast (`BB10PersistentToast`)**：<br>浮现紧凑单行/双行深灰常驻条（左侧蓝牙/下载图标 + 文件名 + 右侧百分比 + 底部 `2dp #0092CC` 实时进度条，点按可拉起原生取消框；非蓝牙长下载支持上推折叠为微胶囊）。<br>当传输结束转为「已完成」通知（如 `BluetoothOpp` `NOTIFICATION_ID_INBOUND_COMPLETE` 或截图 1 `下载完成! Insta+ v10.14.0.apk`）时，常驻 Toast 闪现完成并自动消失，**完成态记录正式写入 Hub（及左侧抽屉 `蓝牙` 分栏）**。 | 对蓝牙完成记录绑定永久回退 Intent `ACTION_OPEN_INBOUND_TRANSFER`（直达 `BluetoothOppTransferHistory`）；对系统下载绑定 `DownloadManager.ACTION_VIEW_DOWNLOADS`，无论过多久点击均能打开接收/下载列表！ |
| **3** | **语音 / VoIP 视频来电与通话中**<br>• 电话来电、微信/Telegram 语音通话<br>• 通话中计时常驻通知 | `category == CATEGORY_CALL` 或 (`fullScreenIntent != null` + 接听/挂断 Action)；通话中带 `FLAG_ONGOING_EVENT` | **响铃/通话中：否**<br>**结束后：是** | • **锁屏/息屏**：放行 `fullScreenIntent` 拉起原生来电界面；<br>• **亮屏使用中**：顶部弹出粘性 **BB10 来电横幅**（绿底边 + 红/绿听筒块）；<br>• **通话结束后**：由 `CallLog` 写入 Hub（未接红听筒 `×` `#DC2626`，已接/呼出蓝青听筒 `↙/↗` `#007399`，与拨号盘未接通知自动去重）。 | 依托 `CallLog` 号码永久生成 `ACTION_DIAL` / 通话详情，点击与长按回拨永久有效。 |
| **4** | **闹钟响铃与计时器到点**<br>• `DeskClock` 闹钟/秒表/倒计时 | `category == CATEGORY_ALARM` / `CATEGORY_STOPWATCH` | **否** | 息屏拉起全屏响铃页；亮屏弹出带 **`[稍后提醒 \| 关闭]`** 的紧急红边 BB10 确认弹窗/粘性顶条；未来待响闹钟仅显示在顶栏左侧 BB10 闹钟图标槽位。 | 不入 Hub，关闭即彻底结束。 |
| **5** | **音乐、播客与视频后台播放**<br>• 网易云、Spotify、B站后台听视频 | `extras.containsKey(EXTRA_MEDIA_SESSION)` 或 `category == CATEGORY_TRANSPORT` | **否** | 100% 路由至 **BB10 顶部下拉快捷设置紧凑媒体条 (`BB10MediaBar`)** 与 **BB10 锁屏极简纯白音乐控制条**。 | 不入 Hub。 |
| **6** | **常驻后台服务与连接状态守护**<br>• VPN/代理常驻、输入法切换、计步器、Termux、ADB/USB 充电提示、空白自定义 `RemoteViews` 工具条 | `FLAG_FOREGROUND_SERVICE` 或 (`FLAG_ONGOING_EVENT` + `CATEGORY_SERVICE`/`CATEGORY_STATUS`/`IMPORTANCE_LOW`/`MIN`) 或无文本常驻 `RemoteViews` | **否** | 系统硬件状态映射为 **BB10 顶栏图标**（VPN、热点、定位、静音、蓝牙、NFC）；三方常驻应用本身已在 Home 页 **Active Frames** 卡片中可见，彻底静默过滤。 | 不入 Hub。 |
| **7** | **瞬态系统动作提示（Tier 1）**<br>• Captive Portal「登录到 Wi-Fi 网络」<br>• 低电量警告、截图临时预览条、一次性授权请求 | 来自 `android` / `com.android.systemui` / `com.google.android.captiveportallogin` 等系统组件，或无持久消息体的动作型系统提醒 | **仅活跃期在 Hub**<br>**（阅后/失效即焚）** | 活跃期间进入 Hub `通知` 供用户随时点击处理；**一旦用户点击处理（`REASON_CLICK`）或系统因状态解除而撤销（`REASON_APP_CANCEL`），立即自动从 Hub 数据库移除**！ | 失效即自动消失，**绝不在 Hub 中留下点不动的系统死条目**。 |
| **8** | **短信 / 彩信与验证码（SMS/MMS & OTP）**<br>• 运营商/银行短信（如截图 `95533`、`95528`）、好友短信 | `Telephony.Sms` / `Telephony.Mms` ContentProvider + 默认短信应用通知去重；正则提取 4~8 位验证码 | **是（永久）** | • 新到弹出顶置 `BB10InstantPreview`（支持 `[↩]` 物理键盘秒回 + 验证码一键 `[复制 XXXX]`）；<br>• 汇入 Hub 总视图与左侧抽屉 **`信息`** 专页；支持行内 `⬅` 顶置快速回复浮层（截图 5）。 | 底层绑定 `smsto:` 与 `mms-sms/conversations/<threadId>`，**任意次数重复点击均 100% 直达对应短信会话**。 |
| **9** | **即时通讯聊天（IM / Chat）**<br>• 微信、QQ、Telegram、WhatsApp、Signal、飞书、钉钉 | `MessagingStyle` (`EXTRA_MESSAGES`) 或 `Ranking.isConversation` 或高频 IM 包名白名单；过滤 `FLAG_GROUP_SUMMARY` 汇总条 | **是（按会话聚合持久化）** | • 按会话 `sbnKey` / `shortcutId` 聚合更新最新消息与时间，归入 Hub 总视图、左侧抽屉对应 **App 独立账户栏**（如 `微信`、`Telegram`）及锁屏 `CHAT` 分类；<br>• 活跃期支持顶置横幅回复与 Hub 行内 `⬅` 顶置回复浮层。 | **三级重入链**：<br>1) 活跃 `PendingIntent` 直跳聊天窗；<br>2) 通知被 Dismiss 后调用特权 **`LauncherApps.startShortcut(pkg, conversationShortcutId)`** 依然直跳该联系人聊天窗！<br>3) 无 Shortcut 的旧应用滑开 **Hub 内置会话预览卡 + `[打开微信]`**。 |
| **10** | **电子邮件与日程提醒（Email & Calendar）**<br>• Gmail、Outlook、QQ邮箱、网易邮箱、系统日历提醒 | `CATEGORY_EMAIL` / 邮箱包名；`CalendarContract.Instances` + `CATEGORY_EVENT` / `CATEGORY_REMINDER` | **是（持久化）** | • 未来 7 天日程收纳于 Hub **顶栏下拉日程预览板（`⌄`/`⌃`）**，无日程时显示 `今天或明天无其他事件`（视频 `00:00`），向下滚列表自动丝滑收起（视频 `00:16`）；<br>• 邮件与已触发提醒存入 Hub，左侧抽屉自动生成对应邮箱账户入口。 | 日程绑定 `CalendarContract` `EVENT_ID` 永久可打开；已消亡通知的邮件二次点击打开 **Hub 内置邮件摘要阅读卡 + `[在邮箱中打开]`**。 |
| **11** | **普通可阅读应用通知（Tier 3）**<br>• 银行/支付动账 App 推送、快递物流、社交点赞/评论、账号安全提示（如截图 1 `BlackBerry ID`） | 常规可清除通知（多带 `FLAG_AUTO_CANCEL`、`BigTextStyle`） | **是（持久化）** | 归入 Hub `通知` 分类：未读态全彩图标+粗体标题，已读态 `#808080` 单色灰图标+常规标题。 | **彻底告别二次点击无响应**：<br>首次点击触发 `contentIntent` 直达目标页；当通知已被消费（`!isActiveNotification`）后，**二次点击滑入 BB10 原生 Hub 通知详情阅读页（`HubItemDetailView`）**，展示完整多行正文、时间、链接/单号复制及显式 `[打开 <App>]` 按钮！ |

---

## 二、核心难题攻克：Android「点击后 Dismiss / 二次点击无响应」的四层根治机制

排查现有 [HubRepository.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/hub/HubRepository.kt) 可见当前导致「二次点击无响应或乱跳」的三个具体根因：
1. **标已读误杀句柄**：`openItem()` 与右滑标已读均调用了 `markRead() -> cancelLiveNotifications() -> cancelNotification(sbnKey)`，直接把内存 `liveHandles` 中的 `contentIntent` 提前清空；
2. **`PendingIntent` 不可持久化且易失效**：应用自身设置 `FLAG_AUTO_CANCEL` 或 `FLAG_ONE_SHOT` 后，首次点击即注销通知或令 `PendingIntent.send()` 抛出 `CanceledException`；
3. **无桌面入口的系统包兜底失败**：`android`、`com.android.bluetooth`、`com.android.providers.downloads`、`com.android.systemui` 等系统包没有 `MAIN/LAUNCHER` Activity，`launchPackage()` 直接返回 `false` 弹出「无法启动」。

我们将通过以下 **四层递进机制** 彻底根治：

```mermaid
flowchart LR
    Tap["用户在 Hub 点击某条目"] --> L1{"Layer 1: 活跃/缓存 PendingIntent?"}
    L1 -->|"存在且 send() 未抛 CanceledException"| Jump1["直达通知原始目标页面\n(仅在 FLAG_AUTO_CANCEL 时通知系统消除状态栏)"]
    L1 -->|"已 Dismiss 或 CanceledException"| L2{"Layer 2: 永久系统协议 / 专属历史页?"}
    L2 -->|"SMS / Call / Calendar / 蓝牙完成 / 系统下载"| Jump2["构造永久确定性 Intent\n(smsto: / tel: / Events / BluetoothOppTransferHistory / VIEW_DOWNLOADS)"]
    L2 -->|"否"| L3{"Layer 3: 已持久化的 Conversation ShortcutId?"}
    L3 -->|"存在且 LauncherApps 查询有效"| Jump3["特权调用 LauncherApps.startShortcut()\n跨通知销毁/跨重启直达对应联系人聊天窗!"]
    L3 -->|"无 Shortcut (如普通资讯/银行通知)"| L4["Layer 4: 推入 BB10 Hub 内置详情阅读卡 (HubItemDetailView)\n完整展示保存的多行全文 + 一键复制 + [打开 <应用名>] 按钮"]
```

1. **读写分离（标已读不自毁内存 `PendingIntent`）**：
   - 将 `liveHandles`（活跃状态栏通知）与 `cachedContentIntents: LruCache<String, CachedIntentEntry>(256)` 分离。用户在 Hub 中仅「标为已读」时，虽同步清除系统状态栏残留通知，但只要目标应用未主动销毁该 `PendingIntent`（非 `FLAG_ONE_SHOT`），内存缓存仍保留该 `PendingIntent`，后续点击依然尝试精确跳转，捕获 `PendingIntent.CanceledException` 后再无缝降级。
2. **持久化 Android 会话 `shortcutId`（`COL_SHORTCUT_ID`）**：
   - 在 `HubNotificationListenerService.onNotificationPosted(sbn, rankingMap)` 中通过 `Ranking.getConversationShortcutInfo()?.id ?: sbn.notification.shortcutId` 提取会话级 Shortcut ID 写入 SQLite。由于 `BB10Launcher` 持有系统默认桌面（`ROLE_HOME`）与特权签名，即使状态栏通知早已消失甚至手机重启，`LauncherApps.startShortcut(packageName, shortcutId, ...)` 仍能直接打开 Telegram / WhatsApp / Google 信息等应用的指定会话页。
3. **系统无图标组件专属路由表**：
   - `com.android.bluetooth`（已完成传输）→ 显式跳转 `Constants.ACTION_OPEN_INBOUND_TRANSFER` / `BluetoothOppTransferHistory`；
   - `com.android.providers.downloads` → 显式跳转 `DownloadManager.ACTION_VIEW_DOWNLOADS`；
   - 其它纯瞬态系统通知（Tier 1）→ 在 `onNotificationRemoved` 时直接从 Hub 自动清理，不留死尸记录。
4. **BB10 原生通知详情阅读器（`HubItemDetailView`）**：
   - 在 SQLite 新增 `COL_FULL_BODY` 完整保存 `EXTRA_BIG_TEXT` / 多行 `EXTRA_TEXT_LINES`（列表行仅单行渐隐预览，详情页展示全文）。当已失效 `PendingIntent` 的历史通知被再次点击时，从右侧丝滑推入 BB10 风格详情阅读页（支持自由选中文本、电话/链接点击、验证码一键复制，底部提供 `[打开 <App名>]` 按钮），**100% 保证每一次点击都有清晰、即时的 BB10 响应**。

---

## 三、基于真机截图与视频的 BlackBerry 10 Hub 1:1 交互还原清单

对照 5 张真机截图与 `01:05` 实拍视频，我们将对现有 `HubPageView` 及其子组件执行 **10 项像素级重构**：

### 3.1 界面布局与配色体系（`1440×1440` 基准校准）

1. **顶部标题栏（复刻截图 1 & 截图 4，彻底移除非原生筛选胶囊条）**：
   - 背景 `#F0F0F0`（深色模式 `#1A1D20`），底部贯穿 **`4dp` `#0092CC` 经典黑莓青蓝分割线**；
   - 左侧：粗体视图标题（默认 `BlackBerry Hub`，切换抽屉后显示对应标签如 `Priority Hub`、`通知`、`信息`、`通话`、`蓝牙` 或具体应用名）；
   - 右侧仅保留两枚原生图标：
     - **日程折叠箭头（展开态 `⌃` / 收起态 `⌄`）**：点击展开/收起近期日程条；
     - `1dp #CFCFCF` 竖向细分割线；
     - **行内快捷分拣开关 `≡✓`（Instant Actions Toggle）**：默认炭黑 `#262626`；点按激活后变为 **`#0092CC` 黑莓蓝**（截图 4，视频 `00:13`）。
2. **底部五键专属操作栏（`HubBottomActionBarView`，复刻截图 1 / 4 / 5）**：
   - 高度约 `56dp`（`1440px` 下约 `140px`），采用微透磨砂浅灰 `#E6EAEAEA`（深色模式 `#E61E2024`），列表末行可微弱透出：
     1. **最左 `☰` 账户抽屉键**：有自上次打开以来未查看的新消息时，右上角亮起 **`#DC2626` 红底白星 `*`（Red Splat）**（截图 1 `22:04:52`），拉开抽屉瞬间自动消星（截图 2 `22:04:59`）；
     2. **左二快捷槽**：`Priority Hub`（重要/高优视图，视频 `00:09`）；
     3. **正中签名主按钮 `编写`**：直径约 `56dp`、**向上凸出底栏顶边约 `18dp` 的实心 `#0092CC` 黑莓蓝正圆按钮**，内嵌纯白方框铅笔图标，下方配 `编写` 文字；
     4. **右二 `搜索`（`🔍`）**：页内实时检索发件人、正文、号码与应用名；
     5. **最右 `⋮` 菜单键**：呼出右侧全高黑色操作菜单。
   - **键盘弹起自适应折叠（复刻截图 5）**：当打开顶置快速回复或搜索输入法时，底栏自动收拢隐藏文字槽，仅保留左下 `☰` 与右下 `⋮` 紧凑角标。
3. **左侧推挤式纯黑账户与分类抽屉（复刻截图 2 + 视频 `00:08–00:12`）**：
   - 纯黑 `#000000` 背景，`1px #222222` 分割线，顶部留出 **约 `22%` 屏高的纯黑单手触控留白区**；
   - **真实推挤动效（Push + 20% Dim）**：打开时并非浮在上方，而是**将右侧整个 Hub 主面板（含顶栏、列表、底栏）同步向右推挤平移**并叠加 `20%` 暗幕；
   - **手势打通**：取消原有的 iOS 式单行右滑，改为与真机视频 `00:08` 完全一致的 **在 Hub 列表向右单指滑动即可跟手推开左侧账户抽屉**（向左滑则先收起抽屉，抽屉已关闭时向左滑则丝滑跟手滑回 Home 页 Active Frames！）；
   - **抽屉内置与动态账户项**：`Hub`（选中态整行填充 `#0092CC`）→ `Priority Hub` → `通知` → `信息` → `通话（全部）` → `蓝牙`（蓝牙开启或有传输记录时显示）→ 动态聚合的高频应用账户（如 `微信`、`Telegram`、`Gmail` 等，带深灰椭圆未读计数胶囊 `#1C1C1C` 与新消息红星 `*`）。
4. **右侧非推挤纯黑快捷菜单抽屉（`HubOverflowDrawerView`，复刻截图 3 + 视频 `00:04`）**：
   - 点击右下 `⋮` 从右边缘滑入纯黑 `#000000` 面板（宽约 `55.4%`），**不推挤、不压暗左侧列表**，支持双指/单指右滑关闭（视频 `01:01`）；
   - 条目右上角原样标注 **P26 物理全键盘单键快捷键提示**（`#9E9E9E`）：
     `转至顶部 (T)`、`转至底部 (B)`、`全部标为已读 (R)`、`编写 (C)`、`搜索 (S)`、`设置`、`刷新`、`选择更多`（加上焦点列表原本支持的 `U` 跳下一条未读、`Del/Backspace` 删除）。

### 3.2 核心列表交互、动效与行内操作（复刻视频 `00:13–00:58`）

5. **标志性长按「右侧窄条图标栏 + 不松手上下滑动悬停气泡菜单」（复刻视频 `00:34–00:58`）**：
   - 长按任意行（`~400ms`）→ 当前行染为 `#D8EEF8` 柔和浅蓝高亮，屏幕右边缘滑入全高窄幅深色图标条（宽约 `56dp`，`#1E1E1E`，仅显示白色线性图标，底部固定锚定 `🗑 删除`）；
   - **单手连贯滑选（Slide-to-Peek）**：手指无需抬起，顺势滑入右侧图标条并上下移动，当前指尖所在槽位左侧实时弹出深色圆角矩形提示签 `[图标] 操作名称`（如 `标记为未读` / `标记为已读`、`回复`、`呼叫`、`发送信息`、`添加至联系人`、`查看联系人`、`屏蔽此应用`、`选择更多`、`删除`），**松手即刻执行并收起窄条**（同时兼容直接抬手后再点按图标）。
6. **顶栏 `≡✓` 行内分拣模式（Triage Mode）与底部撤销条（复刻截图 4 + 视频 `00:13–00:31`）**：
   - 关闭态（默认）：列表极简清爽，时间戳靠最右对齐，正文右侧平滑渐隐（Horizontal Alpha Fade，无生硬省略号）；
   - 开启态（`≡✓` 亮蓝）：时间戳左移，每行最右侧出现竖线分隔的 **`🗑` 一键删除列**，支持快捷回复/快捷操作的行在其左侧再出现一列 **`⬅` 快速回复图标**；
   - 点击 `🗑` 行立即动画移除，底栏上方浮现深炭黑 **`信息已删除  [↶]`** 撤销浮条（视频 `00:29`），点击 `↶` 原位恢复。
7. **顶置下沉式快速回复浮层（`HubInstantReplyOverlayView`，复刻截图 5 + 视频 `00:18–00:21`）**：
   - 点击行内 `⬅` 或长按菜单「回复」时，从屏幕最顶部（`y = 0`）滑下 `#FAFAFA` 近不透明卡片（底边 `2px #333333` 描边，下方列表叠加 `25%` 暗幕）：
     - 上部显示彩色分类图标 + 发件人标题 + 右上 `×` + **最多 3~4 行消息原文上下文**；
     - 下部为 `#F2F2F2` 输入框（黑莓蓝光标 `|` + 斜体占位符 `写入消息`）+ 右侧 `#E4E4E4` **`发送`** 按钮；
     - **打开回复浮层即自动将该未读消息标为已读**（严格对齐视频 `00:21` 细节！），支持 P26 物理键盘直接打字按 `Enter` 发送、`Esc` 收起。
8. **吸顶日期分组条（Sticky Date Header）与日程预览滚动自动收起（复刻视频 `00:16–00:18`）**：
   - 日期条采用完整本地化格式（如 `2026年11月24日星期二`），列表向上滚动时**当前最顶部分组日期条严丝合缝吸顶悬停于 `BlackBerry Hub` 蓝线正下方**，直至被下一日期顶替；点击或右滑日期条可弹出 **`标记此前日期全部已读`**；
   - 当顶部日程面板处于展开态（如 `今天或明天无其他事件` 或近期日程列表）时，**手指向上滚动消息列表即同步跟手平滑收起日程面板，并将顶栏箭头由 `⌃` 翻回 `⌄`**（视频 `00:16`）。
9. **双指捏合过滤手势（Pinch-to-Filter，完善视频 `00:22–00:27`）**：
   - 在 `HubTimelineRecyclerView` 最前置接入多指手势仲裁：一旦检测到 `pointerCount >= 2`，立即锁定并禁止触发左侧抽屉右滑或 ViewPager2 翻页（避免视频中单手斜向捏合误拉出左抽屉的问题），由 `ScaleGestureDetector` 识别双指内捏平滑切换至 **「未读 / Priority 过滤态」**，外张或再点顶栏恢复全部。
10. **行视觉细节校准（复刻截图 1 & 视频 `00:44 / 00:52`）**：
    - **通话记录单行化**：`通话` 条目不显示多余的第二行摘要，左侧为语义着色听筒图标（未接红听筒带 `×` `#DC2626`、已接蓝青听筒带 `↙` `#007399`、呼出带 `↗`）+ **`1dp #E0E0E0` 细竖分割线** + 垂直居中的联系人/号码（截图 1 第 5 行 & 截图 5 倒数第 2 行）；
    - **红星 `*` 精准语义**：手动标记为未读（视频 `00:44`、`00:52`）或尚未查看的新消息在行图标右上角显示红星 `*`；已读条目采用 `#808080` 单色灰图标 + 常规字重标题；短信摘要前缀带小圆点 `●`（未读金黄 `#D9A31E`，已读灰 `#999999`）。

---

## Proposed Changes（分模块落地计划）

### 组件一：`frameworks/base/packages/SystemUI` — BB10 通知分流器、系统确认弹窗与常驻进度 Toast

在 `SystemUI` 的 `com.android.systemui.bb10` 包下扩建非 Hub 类通知的原生 BB10 承载层，与 `BB10InstantPreviewController` 协同工作。

#### [NEW] `frameworks/base/packages/SystemUI/src/com/android/systemui/bb10/notification/BB10SystemNotificationRouter.kt`
- 统一判定每条 `NotificationEntry` 在 `bb10_ui_enabled=1` 下的归属面：
  - ` CONFIRMATION_DIALOG`（蓝牙文件接收确认、蓝牙配对、Quick Share 接收、USB 确认等带正负二元按钮的即时请求）
  - `PERSISTENT_PROGRESS_TOAST`（蓝牙发送/接收进度、系统/应用下载进度、`ProgressStyle`）
  - `INSTANT_PREVIEW`（常规通讯、来电、高优可阅读通知）
  - `SILENT_SUPPRESSED`（媒体会话、静默前台守护服务）

#### [NEW] `frameworks/base/packages/SystemUI/src/com/android/systemui/bb10/dialog/BB10SystemPromptDialogController.kt` & `BB10SystemPromptDialogView.kt`
- `CoreStartable` 单例，监听 `CommonNotifCollection` 中路由为 `CONFIRMATION_DIALOG` 的活跃通知：
  - 使用 `TYPE_STATUS_BAR_SUB_PANEL` 居中模态窗口渲染 BB10 确认框（顶栏图标+标题、中部设备/文件名/文件大小卡片、底部等分 `[拒绝 | 接受]` 按钮）；
  - 支持 P26 物理键盘焦点与快捷键，点击按钮发送对应 `Action.actionIntent`，并在底层 `NotificationEntry` 移除或转入进度态时平滑关闭弹窗。

#### [NEW] `frameworks/base/packages/SystemUI/src/com/android/systemui/bb10/toast/BB10PersistentToastController.kt` & `BB10PersistentToastView.kt`
- `CoreStartable` 单例，监听路由为 `PERSISTENT_PROGRESS_TOAST` 的活跃进度通知：
  - 采用 `FLAG_NOT_FOCUSABLE` 渲染紧凑 BB10 常驻进度条 Toast（绝对不抢物理键盘焦点），实时刷新文件名、百分比与 `#0092CC` 进度条；
  - 蓝牙传输默认全程常驻直至完成；长耗时三方下载支持上推最小化为顶栏边缘进度胶囊；点击主体触发原通知 `contentIntent`（如打开蓝牙传输取消框或下载详情）；移除时若检测到完成态通知则平滑闪现完成并淡出。

#### [MODIFY] [BB10InstantPreviewController.kt](file:///home/wayne/LineageOS_P26/frameworks/base/packages/SystemUI/src/com/android/systemui/bb10/preview/BB10InstantPreviewController.kt) & [BB10Module.kt](file:///home/wayne/LineageOS_P26/frameworks/base/packages/SystemUI/src/com/android/systemui/bb10/BB10Module.kt)
- 将原 `CONFIRM_PREVIEW_TIMEOUT_MS` 临时借道横幅的蓝牙确认通知移交 `BB10SystemPromptDialogController` 处理；
- 在 `BB10InstantPreviewView` 中补充短信/通知验证码（OTP）自动识别与一键 `[复制 XXXX]` 快捷动作；在 `BB10Module` 注册上述两个新 `CoreStartable`。

---

### 组件二：`packages/apps/BB10Launcher` — 数据层：四级生命周期、Shortcut 深链与蓝牙/下载融合

升级 Hub 数据与持久化层，彻底清理非 Hub 通知并打通二次点击全链路。

#### [MODIFY] [HubModels.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/hub/HubModels.kt)
- 新增 `HubPersistenceTier`（`IGNORE`、`EPHEMERAL_AUTO_REMOVE`、`PERSIST_CONVERSATION`、`PERSIST_ARTIFACT_OR_CONTENT`）；
- 在 `HubCategory` 增加 `BLUETOOTH`（对应左抽屉 `蓝牙` 视图）与 `DOWNLOAD`；
- 在 `HubFilter` 增加 `Priority`（对应 `Priority Hub`）与 `Bluetooth`；
- 在 `HubItem` 与 `NotificationRecordSnapshot` 增加 `fullBody: String`、`conversationShortcutId: String?`、`autoCancelOnTap: Boolean`、`isUnseen: Boolean`、`otpCode: String?`。

#### [MODIFY] [HubNotificationListenerService.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/hub/HubNotificationListenerService.kt)
- **移除旧版将进行中蓝牙确认与进度条塞入 Hub 的逻辑**：凡命中 `CONFIRMATION_DIALOG` 或活跃 `PROGRESS` 的通知一律不进 Hub，仅在传输**完成态**（如 `BluetoothOpp` 完成通知、`DownloadProvider` 完成通知）提取进入 Hub；
- 利用 `onNotificationPosted(sbn, rankingMap)` 解析 `Ranking.conversationShortcutInfo?.id ?: notif.shortcutId`、`Ranking.importance`（支持 `Priority Hub` 筛选高优/星标联系人会话），并对空白 `RemoteViews` 做安全过滤或文本兜底；
- 区分 `onNotificationRemoved` 的 `reason`（`REASON_CLICK`、`REASON_APP_CANCEL`、`REASON_CANCEL`），驱动 Tier 1 瞬态系统通知自动清除。

#### [MODIFY] [HubDatabaseHelper.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/hub/HubDatabaseHelper.kt) & [HubRepository.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/hub/HubRepository.kt)
- 数据库平滑升级至 `DB_VERSION = 3`：新增 `full_body`、`shortcut_id`、`persistence_tier`、`is_priority`、`is_unseen` 列，新增「将指定时间戳之前全部标为已读（`markPriorRead`）」与「多选批量标已读/删除」事务接口；
- 在 `HubRepository` 实现 **读写分离的 `cachedContentIntents` LRU 缓存** 与 **四级 `openItem` 重入链**（活跃/缓存 `PendingIntent` → 短信/通话/日历/蓝牙历史/下载管理专属系统 Intent → `LauncherApps.startShortcut()` 会话深链 → 返回 `OpenResult.ShowDetailSheet(item)` 拉起 Hub 内置详情阅读卡）。

---

### 组件三：`packages/apps/BB10Launcher` — UI 层：1:1 Passport BlackBerry Hub 视觉与全手势重构

#### [NEW] `packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/hub/HubBottomActionBarView.kt`
- 实现 `1440×1440` 比例校准的磨砂灰底栏：`☰`（带未查看红星 `*`）| `Priority Hub` | 居中上凸 `#0092CC` 圆形 `编写` 主按钮 | `搜索` | `⋮`，以及键盘弹起时的左右角标收缩态。

#### [NEW] `packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/hub/HubOverflowDrawerView.kt`
- 实现右侧 `55.4%` 宽纯黑非推挤覆盖式菜单抽屉，内置 P26 物理键盘快捷键角标（`T`、`B`、`R`、`C`、`S`）及「选择更多」多选模式入口。

#### [NEW] `packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/hub/HubContextActionStripView.kt`
- 实现长按行触发的右侧窄幅全高深色图标栏（`~56dp`）与 **手指不抬起上下滑动悬停弹出左侧气泡标签（Slide-to-Peek Tooltip）** 状态机，完整复刻视频 `00:34–00:58` 的丝滑单手体验。

#### [NEW] `packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/hub/HubInstantReplyOverlayView.kt` & `HubItemDetailView.kt`
- `HubInstantReplyOverlayView`：复刻截图 5 与视频 `00:19` 的顶部下沉式 `#FAFAFA` 快速回复卡片（3~4 行原文预览 + `写入消息 | 发送` + 打开即标已读 + 25% 列表暗幕）；
- `HubItemDetailView`：BB10 风格页内消息/通知详情阅读卡（展示完整多行全文、精确时间、验证码/链接一键复制、以及显式 `[打开 <应用名>]` / `[进入会话]` / `[删除]` 底栏）。

#### [NEW] `packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/hub/HubStickyDateHeaderDecoration.kt` & `HubCategoryIcons.kt`
- `HubStickyDateHeaderDecoration`：在 `RecyclerView` 顶部绘制吸顶日期分组条（视频 `00:16–00:18`），并支持点击吸顶日期条触发「标记此前日期已读」；
- `HubCategoryIcons`：绘制高保真 BB10 原生矢量分类图标（金黄/中性灰铃铛、短信气泡、红/蓝青听筒、蓝牙、下载）及三方应用图标的已读 `#808080` 去色灰化滤镜。

#### [MODIFY] [HubFilterDrawerView.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/hub/HubFilterDrawerView.kt)、[HubTimelineAdapter.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/hub/HubTimelineAdapter.kt)、[HubPageView.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/hub/HubPageView.kt) & [LauncherActivity.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/LauncherActivity.kt)
- `HubFilterDrawerView`：改为纯黑 `#000000` + 顶部 `22%` 留白 + **跟手右滑推挤主面板（Push + 20% Dim）**，加入 `Priority Hub` 与动态 `蓝牙` 标签；
- `HubTimelineAdapter`：去除 4dp 左色条与三行冗余底栏，实现通话单行+细竖线、正文右端平滑渐隐、`≡✓` Triage 行内 `⬅ | 🗑` 双动作列动态切换、以及多选勾选态；
- `HubPageView`：移除顶部分类胶囊条，接入新顶栏（`⌄/⌃` + `≡✓`）、吸顶日期条、滚动自动收起日程面板、双指捏合过滤手势（优先于单指水平滑动）、页内实时搜索栏、底部 `信息已删除 [↶]` 撤销浮条及 `HubItemDetailView`；
- `LauncherActivity`：完善 P26 物理键盘在 Hub 页的全套单键导航（`T` 顶、`B` 底、`U` 下一未读、`R` 标已读、`C` 编写、`S` 搜索、`Del` 删除、`Esc` 逐层退出抽屉/详情/回复）。

---

## Verification Plan（验证方案）

### 编译与极速热更验证

```bash
export USE_CCACHE=1
export CCACHE_EXEC="$HOME/.local/bin/ccache"
export JAVA_HOME="$HOME/.local/share/jdks/jdk-17"

# 编译 SystemUI 与 BB10Launcher 并秒级热推至连接的 P26（保留全部用户数据与 GApps）
.agents/skills/p26-build-sync/scripts/p26-fast-dev.sh push \
    SystemUI BB10Launcher -p system_ext --soft-reboot
```

### 真机端到端场景验收矩阵

1. **蓝牙接收与进度常驻 Toast 全链路验证**：
   - 从另一台设备向 P26 蓝牙发送图片/APK：
     - **确认阶段**：验证屏幕居中弹出 **BB10 系统模态确认弹窗**（显示设备名、文件名、大小及 `[拒绝 | 接受]`），且此时 Hub 列表内**不出现**待确认条目；
     - **传输阶段**：点击「接受」后，确认弹窗关闭并转为 **BB10 常驻进度 Toast**（实时跳动百分比与蓝条，不抢物理键盘焦点），Hub 内**无**闪烁进度条；
     - **完成阶段**：传输完成后常驻 Toast 自动收起，Hub（及左抽屉 `蓝牙` 标签）新增已完成记录，多次重复点击该记录均能稳定打开蓝牙已接收文件列表。
2. **Android `FLAG_AUTO_CANCEL` 二次点击与 IM 会话深链重入验证**：
   - 发送微信/Telegram 消息：首次点击直跳对应聊天页（状态栏通知自动消失）；返回 Hub 再次点击已读记录，验证有 `ShortcutInfo` 的应用仍直达该联系人会话，普通 `FLAG_AUTO_CANCEL` 通知则丝滑滑开 **Hub 内置详情阅读卡**（可查看多行全文并点 `[打开应用]`），**零无响应、零死条目**；
   - 触发 Captive Portal / 系统瞬态提示：点击处理或消除后验证自动从 Hub 消失。
3. **Passport 10.3 Hub 原生手势与 UI 逐项对照验证**：
   - 核对顶栏（无胶囊条，`⌄/⌃` 与 `≡✓` 亮蓝切换）、底栏（`☰` 新消息红星 `*`、居中凸起蓝色 `编写` 圆钮、`⋮`）；
   - 验证单指右滑跟手推开纯黑左抽屉（主面板右移变暗）、左滑收起抽屉、再左滑回 Active Frames；
   - 验证点 `⋮` 滑出右侧快捷键菜单（左侧不暗不移）及物理键盘 `T / B / C / S / U / R / Del` 响应；
   - 验证长按任意条目弹出右侧窄图标条，**手指不松开上下滑动弹出左侧动态中文提示签**，松手即切换已读/未读或删除并弹出 `信息已删除 [↶]` 撤销条；
   - 验证点击行内 `⬅` 滑下顶部 `#FAFAFA` 快速回复卡片（自动标已读 + 物理键盘回车发送）、向上滚动列表自动收起日程条、吸顶日期条悬停及双指捏合切换未读视图。
