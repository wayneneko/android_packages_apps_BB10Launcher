# Phase 4 实施方案：BB10 Flow 手势体系、底栏快切与独立设置入口

本方案基于 `/home/wayne/下载/P26/` 中 3 段真实 BlackBerry Passport（OS 10.3）参考视频的逐帧交互分析，以及对 LineageOS 24.0（Android 17）`packages/apps/Launcher3`（`0f245c5`）与 `SystemUI NavigationBar` 源码的独立评估而制定。

---

## 1. 三段参考视频的交互逻辑总结

| 参考视频 | 核心场景 | 关键交互摘要 |
| :--- | :--- | :--- |
| **`20261121_165250.mp4`**（18s） | 桌面内：**底部页面指示器按住/拖动快切（Scrub）** | 按住底部中央指示条进入 Scrub 态 → 左右快捷按钮淡出、当前 App Grid 页指示点变为放大亮白实心圆，槽位正上方弹出深黑圆形浮动气泡（`1/2/3` 或 `⌂`，**Hub 槽位不弹气泡**），底栏覆盖在 Hub 底部允许单指无断点来回扫过所有页，页面执行快速平滑横滑过渡；松手提交并恢复底栏与空心环静息态。 |
| **`20261122_112529.mp4`**（23s） | 桌面/Hub 内：**底边上滑 / 垂直 Peek / 上滑右拐入 Hub** | 从任意 App Grid 页底边直线上滑可直跳 Active Frames（跳过中间页）；慢拉停在 ~30–45% 进入垂直 Peek（壁纸保持全高、App Grid 图标层缩至 ~72–75% 半透明、左侧露 ~18% 深炭灰通知计数条、底栏隐藏），下拉回底边取消回原页并在状态栏左上短暂显示日期；继续右拖揭开底层静止 Hub，过半松手直达 Hub；在 Hub 内底边上滑直接退出至 Active Frames。 |
| **`20261122_112818.mp4`**（27s） | 应用内：**完整双阶段连续可逆 Flow & Peek** | 底边上滑将当前前景 App **居中、0dp 直角、100% 不透明等比缩至 ~50–52% 并钳位**（`y = 18%..69%`，绝不飞出顶部，背后仅壁纸+暗缘渐晕+左侧纯白通知列+状态栏第二行日期，**无 Active Frames 卡片和底栏**）；上推/下拉 1:1 连续可逆；高位右拐以 ~1.35x 单手增益从左侧抽屉式拉出 Hub，推走通知列与缩小 App；深度偷看 Hub 后若左拉关闭并松手，**直接取消回原 App** 而非退回 Active Frames。 |

### 1.1 应用内横向右拖的视觉确认（方案 A：左侧抽屉式揭开）

在方案 A 下，应用内横向右拖的视觉表现为**左侧抽屉式拉出 Hub**：
- **底层壁纸固定不动**：直接透出 Android 真实实时系统壁纸（零模糊、零拉伸、完美支持动态壁纸与静态壁纸）。
- **左侧 `[0 .. curtainX]`（Hub 抽屉面板）**：静止锚定在 `x = 0`（位于顶栏与日期行下方），随 `curtainX` 从左到右平滑展开露出完整清晰的实时 BlackBerry Hub 内容（对照视频 3 `00:17` 帧：刚露出 15% 时即可直接读到最左侧的 `"BlackB..."` 与日期标题，无多余平移眩晕），右边缘带柔和投影。
- **右侧 `[curtainX .. W]`**：纯白单色未读通知计数列（`curtainX + 8%`）与 ~51% 缩小的 0dp 直角实时 App 窗口（`curtainX + 19%`）紧随抽屉右边界整体向右推移并在屏幕右边缘自然裁剪。
- **最顶层**：Android 原生系统状态栏全宽置顶静止，状态栏下方左上角在 Peek 期间淡入临时日期行（如 `11月22日 星期日`）。

### 1.2 应用内四分支状态机（视频 3）

```mermaid
stateDiagram-v2
    [*] --> FullscreenApp
    FullscreenApp --> VerticalPeek: "底边上滑超过 touchSlop"
    VerticalPeek --> FullscreenApp: "下拉回低位(<35%)或向下轻扫松手"
    VerticalPeek --> ActiveFrames: "高位(>=35%)或向上轻扫松手(未深度看Hub)"
    VerticalPeek --> HorizontalHubPeek: "垂直进度>=70%且右拖超过阈值"
    HorizontalHubPeek --> VerticalPeek: "左拖关闭抽屉(curtainX->0)"
    HorizontalHubPeek --> FullHub: "右拖>=45%或向右轻扫松手"
    HorizontalHubPeek --> FullscreenApp: "曾深度看Hub(max>=25%)后左拉关闭再松手"
    ActiveFrames --> [*]
    FullHub --> [*]
```

---

## 2. 总体架构设计（从零评估后的清晰边界）

```mermaid
flowchart TB
    Touch["底部边缘触摸 / 系统导航键"] --> CheckHome{"当前前台任务是\nBB10Launcher 主界面?"}

    CheckHome -->|"是 (视频 1 & 视频 2)\nInputConsumerUtils 放行 NO_OP"| NativeBB10["BB10Launcher 同进程原生处理\n(零 IPC / 零 RecentsActivity)"]
    NativeBB10 --> Scrub["BottomBarView +\nBB10PageIndicatorView\n(视频 1: 底栏 Scrub 气泡)"]
    NativeBB10 --> InHomeFlow["BB10HomeFlowController\n(视频 2: 图标缩放透明 + 左侧通知条 +\n复用 HubPeekContentView 底层抽屉 / Hub 上滑回 Home)"]

    CheckHome -->|"否: 第三方或系统 App (视频 3)\nOtherActivityInputConsumer -> FallbackSwipeHandler"| QuickStep["Launcher3 极简桥接\n(3 个独立新类 + ~140 行钩子)"]
    QuickStep --> PeekCtrl["BB10PeekController\n(驱动 App Leash 居中钳位 ~51% 0dp 缩放\n+ 1.35x 右推 + 4 分支状态机)"]
    QuickStep --> StageView["BB10PeekStageView\n(挂载于 RecentsActivity middleLayers\n严格位于 App Leash 下方 & 状态栏下方)"]
    StageView <-->|"Binder SurfaceControlViewHost\n+ 未读汇总计数"| PeekSvc["BB10Launcher: HubPeekService\n(离屏渲染 HubPeekContentView)"]
```

### 三项关键底层验证结论
1. **桌面内底边触摸直通验证**：通过审计 `SystemUI/NavigationBar.java`（`:660-662`）与 `Launcher3/InputConsumerUtils.kt`（`:281-307, :622-640`），确认全面屏手势模式下 `NavigationBar` 可触摸区域为空，触摸默认可直达底层 `BB10Launcher`。只需在 `InputConsumerUtils.kt` 判断当前顶层 Activity 为 `org.p26.bb10launcher/.LauncherActivity` 时返回 `NO_OP` 且跳过 `NavHandleLongPressInputConsumer`（避免长按底栏 Scrub 触发语音助手/画圈搜索），视频 1 & 2 即可 100% 同进程原生完成，零跨进程延迟与帧同步竞态。
2. **复用 `HubPeekContentView` 规避 `ViewPager2` 跨页回收问题**：Phase 3 的 `HubPageView` 位于 `ViewPager2` 的 Position 0，用户在 App Grid 第 3 页（Position 4）时 Position 0 已被回收。为彻底不破坏 Phase 3 已经稳定的 `HubPageView` 触控分流（右划已读/删除 vs 左划回 Home），保持 `HubPageView` 留在 `ViewPager2` Position 0；而在 `main_content` 底层挂载一份轻量的同进程只读 `HubPeekContentView`（与视频 3 `HubPeekService` 离屏渲染共用同一组件！），仅在视频 2 的 App Grid 底边右拖期间按 `[0 .. curtainX]` 揭开，松手提交时无缝切至 `flowPager.setCurrentItem(0, false)` 后隐藏。
3. **应用内自然 Z 序匹配 Android 17 SurfaceFlinger**：`Wallpaper (MIN_VALUE)` < `RecentsActivity (middleLayers)` < `前景 App Leash (aboveLayers)` < `系统状态栏 (WM Layer 15)`。将 `BB10PeekStageView` 挂载在 `RecentsActivity` 内（关闭灰色 `ScrimView` 和 `DepthController` 高斯模糊），即可天然保证实时壁纸、抽屉式 Hub、通知列、0dp 缩放 App Leash 与真实状态栏 5 层严格有序，不借助 `TYPE_VOLUME_OVERLAY` 错层遮挡。

---

## 3. 详细模块与文件改动清单

### 3.1 `packages/apps/BB10Launcher`

| 文件 | 变更 | 实现要点 |
| :--- | :---: | :--- |
| `ui/pager/BB10PageIndicatorView.kt` | 修改 | **视频 1**：静息态空心白圈 / Scrub 态放大亮白实心圆；按住（~120ms）或横向拖动进入 Scrub；槽位上方渲染深黑圆形气泡（`1..N` / `⌂`，**Slot 0 Hub 隐藏气泡**）；进入 Scrub 前若向上滑出则立即让权给底边 Flow 手势。 |
| `ui/bottombar/BottomBarView.kt` & `res/layout/view_bottom_bar.xml` | 修改 | `clipChildren=false` 供浮动气泡高出指尖渲染；Scrub 期间淡隐电话/相机，在 Hub 页上呈现暗色半透明底栏覆盖；拦截底栏空白区横滑避免误翻页。 |
| `ui/flow/BB10HomeFlowController.kt` | **新增** | **视频 2**：挂接在 `DragLayerLayout` 底部边缘热区：<br>• **Hub 页直线上滑** → 平滑返回 Active Frames；<br>• **App Grid 页垂直上滑** → 图标缩至 ~72–75% 半透明、底栏隐藏、左侧渐现 ~18% 深炭灰未读通知计数条 + 状态栏左上临时日期行；下拉取消回原页（日期短暂停留 ~1.5s）；高位直上松手直跳 Active Frames；<br>• **App Grid 页上滑右拐** → 揭开底层静止 `HubPeekContentView`，前景壁纸+半透明图标区叠加渐深暗幕右移，过半松手无缝切至 `flowPager` Position 0（真实 Hub），左拉取消回原页。 |
| `ui/grid/DragLayerLayout.kt` | 修改 | 非拖拽图标、非文件夹展开状态下，将底边向上手势优先分发给 `BB10HomeFlowController`。 |
| `hub/HubPeekContentView.kt` | **新增** | 轻量只读 Hub 列表视图（与 `HubPageView` 像素对齐、支持浅/深色主题），同时服务于视频 2（同进程底层）与视频 3（`SurfaceControlViewHost` 离屏渲染）。 |
| `hub/HubPeekService.kt` | **新增** | **视频 3 供源服务**（受 `CONTROL_REMOTE_APP_TRANSITION_ANIMATIONS` 签名权限保护）：通过双向 `Messenger` 接收宿主 `hostToken + 宽高 + statusBarHeight`，创建 `SurfaceControlViewHost` 渲染 `HubPeekContentView` 并回传 `SurfacePackage`；实时推送未读分类汇总（通知/短信/未接来电）；在 `LauncherActivity` 全屏 Hub 首帧可见时回调 `MSG_FULL_HUB_VISIBLE`。 |
| `hub/HubModels.kt` & `hub/HubRepository.kt` | 修改 | 暴露不受当前筛选 Chip 影响的 `peekItems` 快照与分类未读计数。 |
| `LauncherActivity.kt` | 修改 | 接管 `EXTRA_TARGET_PAGE`（`hub` / `active_frames`）与 `EXTRA_SKIP_GESTURE_CONTRACT`；接入 `BB10HomeFlowController` 与底栏 Scrub；移除桌面空白处长按弹窗（统一由独立设置图标进入）；全屏 Hub 首帧就绪时通知 `HubPeekService.notifyFullHubVisible()`。 |
| `AndroidManifest.xml`、`model/AppRepository.kt`、`ui/settings/LauncherSettingsActivity.kt`、`ui/activeframes/ActiveFramesPageView.kt`、`PassportFramesLayout.kt`、`ui/grid/AppGridPageView.kt`、`ui/pager/BB10FlowPagerAdapter.kt`、`res/drawable/ic_launcher_bb10_settings*.xml`、`res/values*/strings.xml` | 修改/新增 | **独立「Launcher Settings」图标 & 清理空白长按**：为 `LauncherSettingsActivity` 注册 `MAIN/LAUNCHER` 与 `APPLICATION_PREFERENCES` 入口及独立自适应图标，`AppRepository` 仅过滤主 `LauncherActivity` 使其出现在 App Grid 中；在设置页内新增「更换壁纸」与「BB10 Flow 手势与 Peek Hub」开关（同步 `Settings.Secure` 键 `bb10_flow_peek_hub_enabled`）；移除 Active Frames 与 App Grid 的空白处长按桌面菜单。 |

### 3.2 `packages/apps/Launcher3`（最小化侵入，非 BB10 默认桌面时 100% 休眠）

| 文件 | 变更 | 估算改动 | 职责与实现要点 |
| :--- | :---: | :---: | :--- |
| `quickstep/BB10FlowBridge.java` | **新增** | ~420 行 | 默认桌面监测、`Settings.Secure` `ContentObserver`、`HubPeekService` 绑定与断线自愈、`SurfacePackage` 与未读计数缓存、`shouldYieldHomeGestureToBB10()` 判定。 |
| `quickstep/BB10PeekController.java` | **新增** | ~460 行 | 视频 3 物理与四分支状态机：垂直 `0..35% H` 映射 `scale 1.0 -> 0.51`、`top 0 -> 0.18 H`、水平始终居中、0dp 直角、高位钳位；横向 `1.35x` 抽屉增益、`curtainX + 19%` 推动 App Leash；四分支释放判定与无闪屏收尾交接。 |
| `quickstep/BB10PeekStageView.java` | **新增** | ~320 行 | `RecentsActivity` 透明舞台：Z0 为硬件裁剪 `[0 .. curtainX]` 的 Hub `SurfaceView`；Z1 绘制抽屉右缘阴影、暗色左/顶渐晕、`curtainX + 8%` 纯白未读通知列及顶部第二行日期条；右侧透出真实实时系统壁纸。 |
| `quickstep/InputConsumerUtils.kt` | 修改 | ~15 行 | `BB10Launcher` 主界面前台时返回 `NO_OP` 并跳过 `NavHandleLongPressInputConsumer`。 |
| `quickstep/inputconsumers/OtherActivityInputConsumer.java` | 修改 | ~30 行 | 应用内将原始位移送入 `BB10PeekController`，Peek 激活后阻断 `mRecentsViewDispatcher` 防止触发横向 Recents 滚动。 |
| `quickstep/AbsSwipeUpHandler.java` | 修改 | ~35 行 | 仅留 4 个最小委托钩子：`applyScrollAndTransform()`、`calculateEndTarget()`、`onGestureEnded()`/`animateToProgressInternal()`、生命周期清理。 |
| `quickstep/FallbackSwipeHandler.java` | 修改 | ~45 行 | `!mRunningOverHome && BB10FlowBridge.isActive()` 时创建 `BB10PeekController`；装饰 `startHomeIntent()` 参数（入 Hub 跳过 `gesture_nav_contract_v1`，入 Active Frames 保留卡片缩入契约）。 |
| `quickstep/RecentsActivity.java` & `fallback/RecentsState.kt` | 修改 | ~30 行 | 延迟挂载 `BB10PeekStageView`；Peek 激活时隐藏 `RecentsView`、透明化 `ScrimView`、禁用 `DepthController` 背景模糊。 |
| `quickstep/OverviewCommandHelper.kt` & `OverviewComponentObserver.java` | 修改 | ~25 行 | 3 键多任务 / `Alt+Tab` / `TOGGLE` 统一导向 `BB10Launcher` Active Frames；默认桌面变更即时同步 `BB10FlowBridge`。 |

---

## 4. 分里程碑实施与真机验证顺序

1. **M4.1 — 桌面内放行 + 独立设置入口 + 视频 1（底栏 Scrub）+ 视频 2（App Grid / Hub 底边手势）**
   - 推送：`p26-dev push Launcher3QuickStep BB10Launcher -p system_ext --soft-reboot`
   - 验收：底栏 Scrub 气泡与 Hub 覆盖、无语音助手误触；App Grid 末页底边直上回 Active Frames / 慢拉 Peek + 下拉取消 / 上滑右拐抽屉入 Hub；Hub 底边上滑退回 Active Frames；独立「桌面设置」图标正常启动且支持更换壁纸。
2. **M4.2 — 应用内统一 Active Frames + 视频 3 阶段一（垂直居中钳位 Peek）**
   - 验收：任意 App 底边上滑居中 0dp 直角缩至 ~51% 钳位，露真实壁纸 + 左侧纯白未读计数 + 顶部日期；上下推拉 1:1 可逆；低拉取消、高位上滑/停顿松手及 3 键/Alt+Tab 均统一进 Active Frames（彻底不弹原生 Recents）。
3. **M4.3 — 视频 3 阶段二（应用内左侧抽屉式 Hub Peek & 四分支闭环）**
   - 验收：浅偷看退回高位进 Active Frames、深偷看（~73%）左拉关闭回原 App、深偷看松手无闪屏进全屏 Hub；浅/深色模式、开关关闭与切回 `Launcher3` 默认桌面全通过。
4. **M4.4 — 对抗性代码审查与提交**
   - 审查 `SurfaceControlViewHost` / Binder / `SurfacePackage` 释放、连划竞态与内存泄漏，清理日志并分仓库整理干净 commit。
