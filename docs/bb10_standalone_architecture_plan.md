# BB10Launcher 完全独立化与原生双栈热切换重构方案

## Goal Description

当前 Zinwa P26 的 BB10 体验存在两处结构性耦合痛点：
1. **手势与多任务寄生在原生 `Launcher3` 上**：应用内两段式 Flow & Peek 手势侵入修改了 `packages/apps/Launcher3` 的 11 个核心文件（2,335+ 行代码），借壳三方桌面 `FallbackSwipeHandler` 与 `RecentsActivity`，通过跨进程 `SurfaceControlViewHost`（`HubPeekService`）和 `gesture_nav_contract_v1` 拼装舞台。这不仅引发了 HOME 页上滑竞态命中 `"recents occluded 3p home"` 导致的透明 `RecentsActivity` 冻屏问题，还污染了原生 `Launcher3` 代码库。
2. **通知路由三处分裂且切换原生桌面后后台不休眠**：运行时通知弹窗（Instant Preview、进度 Toast、系统确认框）放在 `SystemUI`，而通知入库与去重放在 `BB10Launcher`，分类规则在 `SystemUI` 与 `BB10Launcher` 之间重复了三份；同时当用户切回原生 `Launcher3`（`bb10_ui_enabled=0`）后，`BB10Launcher` 的 `HubNotificationListenerService`、6 个系统数据库 `ContentObserver` 以及 `TaskSnapshotListener` 仍在后台常驻运行。

本方案从第一性原理出发，将 **`BB10Launcher` 升级为完全自包含的独立桌面 + QuickStep 手势引擎 + 运行时通知与 Hub 中心**，并通过 `frameworks/base` 极薄的动态绑定门闸实现与**零改动的官方原版 `Launcher3` / 原生 `RecentsActivity` / 原生通知体系**毫秒级无损热切换。

```mermaid
flowchart TB
    Toggle["Settings.Secure: bb10_ui_enabled / RoleManager: ROLE_HOME"]
    Toggle -->|"bb10_ui_enabled = 1"| BB10Stack["BB10 独立交互栈 (org.p26.bb10launcher)"]
    Toggle -->|"bb10_ui_enabled = 0"| NativeStack["原生 Android 交互栈 (100% 上游零改动)"]

    subgraph BB10["BB10 独立栈 (同进程零跨进程舞台拷贝)"]
        BB10Quickstep["BB10QuickstepService (ILauncherProxy + InputMonitor + IRecentsAnimationRunner)"]
        BB10Home["LauncherActivity (Active Frames + App Grid + BB10HomeFlowController)"]
        BB10Notif["BB10 统一通知引擎 (Router + InstantPreview + ProgressToast + PromptDialog)"]
        BB10Hub["BlackBerry Hub (HubNotificationListener + HubRepository + Rust Core)"]
        BB10Quickstep --> BB10Home
        BB10Quickstep --> BB10Hub
        BB10Hub --> BB10Notif
    end

    subgraph Native["原生 Android 栈 (BB10Launcher 完全休眠)"]
        L3Home["Launcher3 / Trebuchet (0 行本地修改)"]
        L3Recents["TouchInteractionService + RecentsActivity (原生卡片与底部横滑)"]
        AospNotif["原生 Heads-Up 横幅 + 下拉通知抽屉"]
        L3Home --> L3Recents
    end

    BB10Stack --> BB10
    NativeStack --> Native
```

---

## User Review Required

> [!IMPORTANT]
> **核心架构边界调整（零污染原生 `Launcher3` + 动态双栈切换）**
> 1. **`packages/apps/Launcher3` 100% 回退至官方原版**：移除 `Launcher3` 中全部 BB10 补丁（`BB10FlowBridge`、`BB10PeekController`、`BB10PeekStageView` 及对 `FallbackSwipeHandler`、`RecentsActivity`、`InputConsumerUtils` 等的修改）。切回原生模式时，原生桌面与原生 `RecentsActivity` 多任务 100% 原汁原味运行。
> 2. **在 `frameworks/base`（`LauncherProxyService` + `RecentTasks`）做轻量动态路由**：根据 `bb10_ui_enabled` 在运行时动态将 QuickStep 服务绑定与 `isCallerRecents` 权限在 `org.p26.bb10launcher` 与 `com.android.launcher3` 之间热切换，无需重启系统。
> 3. **废除半残混合开关 `bb10_flow_peek_hub_enabled`**：不再允许“使用 BB10Launcher 桌面但关闭 BB10 手势退回原生 RecentsActivity”的混合分裂态；BB10 手势与 `bb10_ui_enabled` 生命周期严格合一。

---

## Open Questions

> [!NOTE]
> 请确认以下 4 个设计决策，确认后即可落地文档并开启干净的新会话执行：

1. **规划文档是否持久化写入仓库？**
   建议将定稿后的架构方案同步保存到 [packages/apps/BB10Launcher/docs/bb10_standalone_architecture_plan.md](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/docs/bb10_standalone_architecture_plan.md)，这样新开的干净会话可以直接读取该规范按阶段执行，你觉得是否持久化到该目录？
2. **运行时通知浮层（Instant Preview / 常驻进度 Toast / 蓝牙系统确认框）的归属位置**：
   - **选项 A（推荐，完全收拢到 `BB10Launcher`）**：借助 `BB10Launcher` 已有的 `platform` 签名与 `INTERNAL_SYSTEM_WINDOW` 权限，将这三类运行时通知窗口与分类器全部迁入 `BB10Launcher` 同进程，由 `HubNotificationListenerService` 统一分流驱动，`SystemUI` 仅保留 1 行拦截开关屏蔽原生 Heads-Up 与下拉通知列表。优点是通知与 Hub 共享唯一分类器、行内回复与已读状态内存级同步、`SystemUI` 大幅瘦身。
   - **选项 B（保留在 `SystemUI`）**：继续留在 `com.android.systemui.bb10.*` 挂接 `HeadsUpManagerImpl`，仅抽离统一分类规则并在 `BB10Launcher` 侧补齐原生模式休眠。
3. **`packages/apps/Launcher3` 回退为纯上游代码后的仓库拓扑处理**：
   回退全部本地改动后，`packages/apps/Launcher3` 与 `github/lineage-24.0` 完全一致。你希望**顺便取消 `Launcher3` 的个人 fork**（从 `.repo/local_manifests/roomservice.xml`、`AGENTS.md` 与 `p26-prebuild-check.sh` 的 4-fork 列表中精简为 3 个 fork），还是暂时保留 `p26-lab` 空分支指向 `github/lineage-24.0`？
4. **新会话启动方式**：
   方案确认后，是否需要我通过本地 `ConversationService` 直接为你自动创建一个带初始执行指令的新会话（指向持久化后的方案文档从 Phase 1 开始执行）？

---

## Proposed Changes

整体重构拆分为 **4 个正交、可独立编译验证的阶段（Phase 1 → Phase 4）**。

### Phase 1: 全局双栈热切换路由与后台休眠网关（`frameworks/base` + `BB10Launcher`）

打通 `bb10_ui_enabled` 对 QuickStep 手势服务、WM Recents 特权以及 `BB10Launcher` 后台监听器的原子级热切换。

```mermaid
sequenceDiagram
    participant User as 用户 (设置开关 / 默认桌面)
    participant Repo as BB10UiModeRepository (SystemUI)
    participant LPS as LauncherProxyService (SystemUI)
    participant ATMS as RecentTasks (WM / ATMS)
    participant BB10 as BB10Launcher (ModeLifecycleManager)
    participant L3 as Launcher3 (原生 TouchInteractionService)

    User->>Repo: 切换 bb10_ui_enabled (1 -> 0)
    Repo->>ATMS: RoleManager 切换 ROLE_HOME -> com.android.launcher3
    Repo->>LPS: onBB10UiModeChanged(false)
    LPS->>BB10: unbindService(BB10QuickstepService)
    LPS->>L3: bindService(com.android.launcher3 / ACTION_QUICKSTEP)
    BB10->>BB10: 注销 TaskStack/Snapshot 监听 + 注销 6 个 ContentObserver + requestUnbind(HubNLS)
```

#### [MODIFY] [LauncherProxyService.java](file:///home/wayne/LineageOS_P26/frameworks/base/packages/SystemUI/src/com/android/systemui/LauncherProxyService.java)
- 注入 `BB10UiModeRepository`，新增动态目标解析方法 `resolveActiveQuickStepIntent()`：
  - 当 `mBB10UiModeRepository.isEnabledNow()` 为 `true` 且 `org.p26.bb10launcher` 声明了 `ACTION_QUICKSTEP` 服务时，返回 `new Intent(ACTION_QUICKSTEP).setPackage("org.p26.bb10launcher")`；
  - 否则返回原生的 `new Intent(ACTION_QUICKSTEP).setPackage(mRecentsComponentName.getPackageName())`。
- 在 `BB10UiModeRepository.Listener` 回调中，若目标包名发生变化，立即调用 `disconnectFromLauncherService("BB10 mode switched")` + `internalConnectToCurrentUser("BB10 mode switched")` 完成毫秒级热切换。
- 修正 `ACTION_PACKAGE_CHANGED` 广播过滤（[L618-L630](file:///home/wayne/LineageOS_P26/frameworks/base/packages/SystemUI/src/com/android/systemui/LauncherProxyService.java#L618-L630)），带当前激活包名执行 `resolveService`。

#### [MODIFY] [RecentTasks.java](file:///home/wayne/LineageOS_P26/frameworks/base/services/core/java/com/android/server/wm/RecentTasks.java)
- 在 `loadRecentsComponent(Resources)` 中同时解析并缓存 `org.p26.bb10launcher` 的 `mBB10LauncherUid`（并在包安装/更新时刷新）。
- 在 `isCallerRecents(int callingUid)` 与 `isRecentsComponentHomeActivity()` 中：
  - 当当前前台用户的默认桌面（或 `bb10_ui_enabled == 1`）为 `org.p26.bb10launcher` 时，允许 `mBB10LauncherUid` 通过 `isCallerRecents` 校验（授予 `SafeActivityOptions.getTransientLaunch()`、`WindowOrganizerController` 远程过渡与动画线程最高调度优先级），且在 `bb10_ui_enabled == 0` 时严格收回，仅放行原生 `mRecentsUid`。
  - 保持 `isRecentsComponent(ComponentName, int)` **不**将 `org.p26.bb10launcher/.LauncherActivity` 标记为 `ACTIVITY_TYPE_RECENTS`，确保 `LauncherActivity` 永远保持纯净的 `ACTIVITY_TYPE_HOME` 身份。

#### [NEW] [BB10ModeLifecycleManager.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/mode/BB10ModeLifecycleManager.kt)
- 在 `BB10LauncherApplication` 中集中管理 `bb10_ui_enabled` 生命周期：
  - **进入 BB10 模式（`enabled = true`）**：启动 `RecentTasksRepository.start()`、启动 `HubRepository.start()`、确保通知监听权限并通过 `NotificationListenerService.requestRebind(...)` 连接 `HubNotificationListenerService`、激活 BB10 运行时通知控制器。
  - **切回原生模式（`enabled = false`）**：调用 `RecentTasksRepository.stopAndClearSnapshots()`（注销 `TaskStackListener`/`TaskSnapshotListener` 并释放缓存 Bitmap）、`HubRepository.hibernate()`（注销 SMS/MMS/CallLog/Calendar/Contacts/Bluetooth 全部 6 个 `ContentObserver`）、`HubNotificationListenerService.requestUnbindIfConnected()`（主动断开通知监听，零后台拦截）、销毁所有 BB10 通知悬浮窗。

#### [MODIFY] [LauncherPrefs.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/model/LauncherPrefs.kt) & [LauncherSettingsActivity.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/settings/LauncherSettingsActivity.kt)
- 移除造成双栈分裂的 `SECURE_KEY_FLOW_PEEK_HUB`（`bb10_flow_peek_hub_enabled`）设置项，统一收敛到顶部的「BB10 UI 模式（`bb10_ui_enabled`）」总开关。

---

### Phase 2: `BB10Launcher` 独立手势与多任务引擎（零 `RecentsActivity`、零跨进程舞台）

在 `BB10Launcher` 内部全新构建 `org.p26.bb10launcher.quickstep.*`，彻底接管应用内手势与多任务过渡，并将 `packages/apps/Launcher3` 100% 还原为官方上游代码。

```mermaid
flowchart LR
    Touch["InputMonitor (bb10-swipe-up)"] --> CheckHome{"LauncherActivity\n同进程聚焦?"}
    CheckHome -->|"是 (HOME / Hub / Grid)"| Yield["0 拦截直接放行\nBB10HomeFlowController 视图内处理"]
    CheckHome -->|"否 (第三方 App 在前台)"| Slop{"越过上滑阈值\n(兼容 Y 轴容差)?"}
    Slop -->|"是"| Pilfer["pilferPointers() +\nIRecentTasks.startRecentsTransition"]
    Pilfer --> Stage["同进程 LauncherActivity 瞬态垫底\n实时驱动 App SurfaceControl Leash"]
    Stage --> Release{"松手 4 分支状态机"}
    Release -->|"右拉过阈值"| Hub["切至 PAGE_HUB\nfinish(toHome=true)"]
    Release -->|"上滑/停顿提交"| AF["直读内存 Slot 0 坐标飞入卡片\nfinish(toHome=true)"]
    Release -->|"下拉/左拉取消"| BackApp["弹性回弹全屏\nsetWillFinishToHome(false) + finish(toHome=false)"]
    Release -->|"支持 Auto-PiP"| PiP["执行 PiP 缩小事务"]
```

#### [NEW] [BB10QuickstepService.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/quickstep/BB10QuickstepService.kt)
- 在 [AndroidManifest.xml](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/AndroidManifest.xml) 注册 `android.intent.action.QUICKSTEP_SERVICE`（受 `android.permission.STATUS_BAR_SERVICE` 保护），并在 [org.p26.bb10launcher.xml](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/org.p26.bb10launcher.xml) 补齐所需特权声明（如 `MONITOR_INPUT`、`CONTROL_REMOTE_APP_TRANSITION_ANIMATIONS`、`MANAGE_ACTIVITY_TASKS`）。
- 实现 `ILauncherProxy.Stub`：
  - `onInitialize(bundle)`：提取 `ISystemUiProxy` 与 `IRecentTasks`（从 Shell 外部接口 Bundle 中获取 `extra_shell_recent_tasks`）。
  - `onSystemUiStateChanged(sysUiFlags, displayId)`：实时更新锁屏、Bouncer、QS 展开、Screen Pinning、无障碍等门禁位。
  - `onOverviewToggle()` / `onOverviewShown(triggeredFromAltTab)`：同进程直接拉起 `LauncherActivity` 并定位到 `PAGE_ACTIVE_FRAMES`（完美兼容三键导航多任务键与物理键盘 `Alt+Tab`）。

#### [NEW] [BB10GestureInputMonitor.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/quickstep/BB10GestureInputMonitor.kt)
- 管理 `InputMonitor` 与 `InputEventReceiver`（绑定主线程 `Choreographer`）：
  - **物理防冻屏保证**：同进程直接检查 `LauncherActivity.isResumedAndWindowFocused && !transitionController.isSettling`——只要当前已经在 `BB10Launcher` 桌面且无未收尾的应用内过渡，`ACTION_DOWN` 直接忽略，100% 由桌面自身的 `BB10HomeFlowController` 处理，不存在任何跨进程 `TopTaskTracker` 竞态。
  - 支持 `0° / 90° / 180° / 270°` 屏幕旋转下的底部手势热区换算与横屏全屏视频/游戏内的上滑手势。
  - 处理锁屏上打开相机（`SYSUI_STATE_STATUS_BAR_KEYGUARD_SHOWING_OCCLUDED`）时的上滑退回锁屏逻辑。

#### [NEW] [BB10RecentsTransitionController.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/quickstep/BB10RecentsTransitionController.kt) & [BB10InAppPeekStageController.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/quickstep/BB10InAppPeekStageController.kt)
- 实现 `IRecentsAnimationRunner.Stub`，封装单线程、无竞态的状态机（`IDLE → STARTING → DRAGGING_PEEK → DRAGGING_HUB → SETTLING_HOME / SETTLING_HUB / SETTLING_APP → CLEANUP`）：
  - 通过 `PendingIntent`（`LauncherActivity` + `FLAG_ACTIVITY_NEW_TASK`）与 `ActivityOptions.setTransientLaunch()` 调用 `IRecentTasks.startRecentsTransition`。
  - **同进程舞台联动**：在应用内手势期间，垫底的 `LauncherActivity` 切换到轻量 `InAppPeekStageMode`（直接复用自身的 `HubPeekContentView` 与 `BB10HomePeekOverlayView` 铃铛图层，无需跨进程 `SurfaceControlViewHost`！）。
  - **同进程零等待飞入卡片**：松手进入 `Active Frames` 时，直接调用 `LauncherActivity.prepareAndResolveSlot0Rect(pkg, userId)` 同步拿到精确屏幕坐标，驱动 `SurfaceControl.Transaction` 缩小对齐后无缝亮起卡片底栏，调用 `controller.finish(toHome = true, sendUserLeaveHint = true)`。
  - **确定性取消回弹**：下拉或左拉取消时，先调 `controller.setWillFinishToHome(false)`，待 App leash 回弹至全屏后调 `controller.finish(toHome = false, sendUserLeaveHint = false)`。
  - **状态栏 Peek 单通道收拢**：无论在桌面内还是应用内，统一通过 `BB10QuickstepService` 持有的 `ISystemUiProxy.onBB10PeekStateChanged(...)` 驱动状态栏电量百分比与黑底日期，彻底移除旧的双通道。

#### [MODIFY] [BB10HomeFlowController.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/flow/BB10HomeFlowController.kt) & [LauncherActivity.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/LauncherActivity.kt)
- 修复已定位的次级隐患：
  - `ACTION_DOWN` 若发现 `mode` 仍残留在 `HOME_PEEK_FLOW` / `HUB_EXIT_UP`（前序手势异常丢失 `UP/CANCEL`），调用 `cancelImmediately()` 完整恢复 `flowPager.isUserInputEnabled = true` 与视觉态，替代原先仅重置指针的 `resetTrackingOnly()`。
  - 在 `onInterceptTouchEvent` 中增加 `Mode.SETTLING` 自愈守护（若 `settleAnimator == null && pendingHubCommitCleanup == null` 则自动复位），并在 `ensureBottomBarInvariant` 兜底清理孤儿 `flowPager.isFakeDragging`。
- 移除跨进程 `GestureContractHelper` 依赖。

#### [DELETE] 移除跨进程冗余桥接与还原 `packages/apps/Launcher3`
- 在 `BB10Launcher` 中删除：`BB10StatusBarPeekClient.kt`、`GestureContractHelper.kt`（如独立成文件或从 `LauncherActivity` 内移除），以及 `SystemUI` 中的 [BB10PeekStatusBarService.kt](file:///home/wayne/LineageOS_P26/frameworks/base/packages/SystemUI/src/com/android/systemui/bb10/BB10PeekStatusBarService.kt)。
- 在 `packages/apps/Launcher3` 中：**完整回退全部本地提交与工作区修改至 `github/lineage-24.0`**（删除 `BB10FlowBridge.java`、`BB10PeekController.java`、`BB10PeekStageView.java`，还原 `AbsSwipeUpHandler.java`、`FallbackSwipeHandler.java`、`InputConsumerUtils.kt`、`OtherActivityInputConsumer.java`、`OverviewCommandHelper.kt`、`OverviewComponentObserver.java`、`RecentsActivity.java`、`RecentsState.kt`）。

---

### Phase 3: 独立通知引擎与 BlackBerry Hub 深度整合（单一路由源）

消除 `SystemUI` 与 `BB10Launcher` 之间三处重复的通知分类代码，将运行时通知交互面统一收拢至 `BB10Launcher`（若你在 Open Question 2 选择选项 A）。

#### [NEW] `org.p26.bb10launcher.notification.*`（迁入并统一通知四分流引擎）
- **`BB10NotificationRouter.kt`**：全系统唯一的 BB10 通知分类与提取器，统一输出：
  - `CONFIRMATION_DIALOG`（蓝牙配对/文件接收确认、USB/Nearby 握手弹窗 — 仅弹居中框，不入 Hub）
  - `PERSISTENT_PROGRESS_TOAST`（蓝牙传输/下载实时进度条 — 仅弹进度胶囊，传输完成后入 Hub）
  - `INSTANT_PREVIEW_AND_HUB`（新到达的可打断通信/应用通知 — 既触发顶部 ~3.5s Instant Preview 横幅、支持行内回复与 OTP 复制，又同步写入 `HubRepository`）
  - `HUB_SILENT_ONLY`（静默更新或低优先级通知 — 仅入库/更新 Hub，不弹顶部横幅）
  - `SUPPRESSED`（分组摘要 `FLAG_GROUP_SUMMARY`、媒体播放控制 `EXTRA_MEDIA_SESSION`、前台常驻服务等）
- **`BB10RuntimeNotificationPresenter.kt`**（整合原 `InstantPreview` + `PersistentToast` + `SystemPromptDialog` 视图与窗口管理）：
  - 使用 `BB10Launcher` 的平台特权挂载 `TYPE_STATUS_BAR_SUB_PANEL` 窗口，严格保持折叠态 `FLAG_NOT_FOCUSABLE`（绝不抢占 P26 物理全键盘输入焦点）。
  - 结合 `NotificationListenerService.Ranking`（`importance`、DND `interruptionFilter`、`groupAlertBehavior`）与内容签名去重，精准判断何时弹出横幅，避免应用后台静默刷新通知时重复弹窗。
  - 点击跳转通过 `IStatusBarService.onNotificationClick` / `PendingIntent` 执行，行内回复直接调用 `HubRepository` 的自发消息回声标记，实现通知横幅与 Hub 内存级零延迟联动。

#### [MODIFY] [HubNotificationListenerService.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/hub/HubNotificationListenerService.kt) & [HubPeekService.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/hub/HubPeekService.kt)
- `HubNotificationListenerService` 直接调用统一的 `BB10NotificationRouter`，同时驱动 `BB10RuntimeNotificationPresenter` 与 `HubRepository`，删掉原先手工重复维护的过滤词表。
- 将 `HubPeekService` 剥离全部 `SurfaceControlViewHost` 远程渲染逻辑（减少约 60% 代码与显存占用），精简为纯粹向 `SystemUI` 锁屏提供未读分类数与红星（`*`）已读时间戳同步的轻量桥接服务，且在 `bb10_ui_enabled = 0` 时拒绝绑定/立即解绑。

#### [MODIFY] `SystemUI` 通知层瘦身（[HeadsUpManagerImpl.java](file:///home/wayne/LineageOS_P26/frameworks/base/packages/SystemUI/src/com/android/systemui/statusbar/notification/headsup/HeadsUpManagerImpl.java) & `com.android.systemui.bb10.*`）
- `HeadsUpManagerImpl.showNotification()` 简化为纯模式门闸：`if (BB10UiModeRepository.isGlobalEnabledNow() && mStatusBarState == StatusBarState.SHADE) { entry.setInterruption(); return; }`。
- 从 `SystemUI` 移除已迁入 `BB10Launcher` 的 `bb10/preview/`、`bb10/toast/`、`bb10/dialog/`、`bb10/notification/`，SystemUI 仅保留结构上属于系统栏与锁屏的 `statusbar/`、`qs/`、`lockscreen/`、`bouncer/`。

---

### Phase 4: 双模式切换闭环与全量边界验证

重点校验双栈来回热切换时的状态清理、内存释放以及极端手势边界。

---

## Verification Plan

### Automated Tests
1. **Rust 核心库宿主单测**（验证拼音检索、智能验证码提取、号码归一化与 Frecency 未受影响）：
   ```bash
   USE_CCACHE=1 CCACHE_EXEC="$HOME/.local/bin/ccache" JAVA_HOME="$HOME/.local/share/jdks/jdk-17" \
     bash -c 'source build/envsetup.sh && lunch lineage_P26-cp2a-userdebug && atest --host libbb10_core_host_test'
   ```
2. **全模块编译与零污染校验**：
   ```bash
   # 确认 Launcher3 与官方上游 0 diff
   git -C /home/wayne/LineageOS_P26/packages/apps/Launcher3 diff github/lineage-24.0
   # 编译全部变更模块
   USE_CCACHE=1 CCACHE_EXEC="$HOME/.local/bin/ccache" JAVA_HOME="$HOME/.local/share/jdks/jdk-17" \
     bash -c 'source build/envsetup.sh && lunch lineage_P26-cp2a-userdebug && m services SystemUI BB10Launcher Launcher3QuickStep'
   ```

### Manual Verification
通过 `.agents/skills/p26-build-sync/scripts/p26-fast-dev.sh` 推送至真机 P26（或打包整包刷机）逐项验证：
1. **HOME 页高频连滑抗冻屏压测（BB10 模式）**：
   - 打开设置/微信 → 底部上滑回 HOME → 在动画刚落地的瞬间（<100ms）立刻连续在 HOME 页做底部上滑、斜向上滑、上滑右拐 Peek Hub、点击图标与左右翻页，连续 30 次确认 **0 次冻屏、且 `dumpsys activity activities` 中全程无 `RecentsActivity` 实例出现**。
2. **应用内独立手势全分支验证（BB10 模式）**：
   - 第三方 App 内垂直上滑 Stage 1（0.53x 方框 + 左侧铃铛 + 顶部电量百分比，悬停出两行黑底日期）；
   - 右拉 Stage 2 揭开同进程 Hub 抽屉（松手进 Hub / 左拉回退取消回原 App）；
   - 快速上滑飞入 Active Frames Slot 0（验证卡片底栏无缝展开、无跳变闪烁）；
   - 横屏全屏视频/游戏内底部上滑、自动进入画中画（Auto-PiP）、锁屏快捷打开相机后上滑退回锁屏、三键导航多任务按钮及物理键盘 `Alt+Tab` 跳转 Active Frames。
3. **独立通知引擎与 Hub 联动验证（BB10 模式）**：
   - 收到新消息弹出顶部 Instant Preview（验证物理键盘打字焦点不被抢占、行内直接回复成功且 Hub 不重复回声、验证码通知一键复制）；
   - 蓝牙传文件弹出居中确认框 → 确认后显示右上角常驻进度 Toast → 完成后自动入库 BlackBerry Hub。
4. **BB10 ↔ 原生 Android 在线双向热切换验证**：
   - 在 `DeviceSettings` 或 `LauncherSettingsActivity` 关闭「BB10 UI 模式」（`1 → 0`）：确认立即切回原生 `Launcher3` 桌面，应用内上滑停顿呼出**原生 `RecentsActivity` 横向卡片**、底部左右横滑切应用正常，收到通知弹出**原生 Material You 横幅**且下拉通知抽屉完整显示未读通知；通过 `dumpsys activity services org.p26.bb10launcher` 确认 `HubNotificationListenerService` 与 `BB10QuickstepService` 已解绑休眠。
   - 再次开启「BB10 UI 模式」（`0 → 1`）：确认无需重启即刻恢复 `BB10Launcher`、`BB10QuickstepService` 手势、BB10 状态栏/快捷面板以及 BlackBerry Hub 实时通知同步。
