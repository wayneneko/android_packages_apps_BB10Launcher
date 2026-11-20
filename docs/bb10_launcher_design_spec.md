# BB10 Launcher for Zinwa P26 (LineageOS 24.0) — 设计规格与实施方案

本文档汇总 `/grill-me` 需求对齐后的全部架构决策、交互细节与分阶段落地计划，面向 Zinwa P26（1:1 方屏 + 物理全键盘 + 电容触控键盘）与 LineageOS 24.0 代码库。

---

## 1. 总体架构与系统集成

```mermaid
flowchart LR
    subgraph App["packages/apps/BB10Launcher (独立特权系统应用)"]
        Hub["最左页: BlackBerry Hub\nNotificationListener + 通话/短信/日历"]
        Home["中心 Home 页: Active Frames\nPassport 10.3 动态 1-8 卡片 + 滚动"]
        Grid["右侧多页: 平铺 App Grid\n5x4 无抽屉 + 文件夹 + 抖动编辑"]
        Kbd["物理键盘引擎\nUniversal Search / Speed Keys / DPAD"]
        Bar["底部常驻栏\n电话 | 页面指示器 | 相机"]
        Hub <--> Home <--> Grid
    end

    subgraph System["Android 平台 & 轻量桥接"]
        ATM["ActivityTaskManager &\nITaskSnapshotManager"]
        L3["packages/apps/Launcher3\nTouchInteractionService / FallbackSwipeHandler\n(轻量手势桥接 + 备用桌面)"]
        Notif["NotificationManager &\nContentProviders (SMS/CallLog/Calendar)"]
    end

    Home <--> ATM
    Hub <--> Notif
    L3 -->|"上滑 / 上滑停顿 -> Active Frames\n上滑右拐 -> Peek Hub"| App
```

### 核心工程决策

| 项目 | 决策 |
| :--- | :--- |
| **源码仓库** | 独立新建 `packages/apps/BB10Launcher/`（后续挂入 [.repo/local_manifests/roomservice.xml](file:///home/wayne/LineageOS_P26/.repo/local_manifests/roomservice.xml) 便于独立开源与跨机型复用） |
| **系统分区与权限** | `system_ext_specific: true`、`privileged: true`、`certificate: "platform"`、`platform_apis: true`，配套 `privapp-permissions` 白名单与默认通知监听授权，通过 [device.mk](file:///home/wayne/LineageOS_P26/device/xelex/P26/device.mk) 编入系统 |
| **原生 Launcher3 角色** | 完整保留 [packages/apps/Launcher3](file:///home/wayne/LineageOS_P26/packages/apps/Launcher3)（`Launcher3QuickStep`）作为全面屏手势服务宿主及备用桌面；仅对其 `FallbackSwipeHandler` / 手势分发做极轻量桥接（最小化上游合并冲突） |
| **默认桌面策略** | 开发阶段作为可选桌面安装（可通过系统设置或 `adb shell cmd package set-home-activity` 随时切换，防崩溃兜底）；核心功能稳定后再在 ROM 中设为出厂默认 Home |
| **推荐技术栈** | **Kotlin + Android 原生 View / RecyclerView / 自定义 HorizontalPager & DragLayer + SQLite/Room**：在 MT6789 (Helio G99) 上内存占用低、冷启动快；跨页拖拽建文件夹、横纵向手势方向锁、P26 DPAD 焦点遍历掌控力强，且编译增量快，契合 `p26-dev push` 极速热更新 |

---

## 2. 核心模块规格

### 2.1 三段式横向空间与底部常驻栏

- **横向页序**：`[Hub (Index 0)] ↔ [Active Frames Home (Index 1, 默认落点)] ↔ [App Grid Page 1..N (Index 2+)]`
- **全屏通透壁纸**：直接透出系统壁纸（`WallpaperManager`），顶部状态栏与底部栏采用微渐变遮罩确保可读性；长按空白壁纸可更换壁纸或进入 BB10 Launcher 设置。
- **底部极简栏（BB10 10.3 布局）**：
  - **左下角**：电话快捷入口（设置支持自定义替换）
  - **右下角**：相机快捷入口（设置支持自定义替换）
  - **正中央**：经典页面指示器 `[✉️ Hub] [🏠 Active Frames] [①] [•] [•]`，高亮当前页，支持点按或横向拖动指示器快速跳页；Hub 有未读时在 `✉️` 右上角显示红底白星 `*`。

### 2.2 Home 页 — Active Frames（活动框架）

- **数据源（真实系统任务与快照）**：
  - 通过 [IActivityTaskManager.aidl](file:///home/wayne/LineageOS_P26/frameworks/base/core/java/android/app/IActivityTaskManager.aidl)（`getRecentTasks`、`startActivityFromRecents`、`removeTask`）、[ITaskSnapshotManager.aidl](file:///home/wayne/LineageOS_P26/frameworks/base/core/java/android/window/ITaskSnapshotManager.aidl)（高清实时任务截图）以及 `TaskStackListener` 实时监听任务变化（或直接复用 `SystemUISharedLib` 的 [ActivityManagerWrapper.java](file:///home/wayne/LineageOS_P26/frameworks/base/packages/SystemUI/shared/src/com/android/systemui/shared/system/ActivityManagerWrapper.java)）。
- **Passport 10.3 动态自适应排布**：
  - **0 张**：默认展示纯净壁纸（桌面设置提供 BB10 10.3 原版同款开关：「全部关闭时显示壁纸」 vs 「自动落回应用第一页」）。
  - **1 张**：大尺寸居中展示。
  - **2 张**：2 列等分展示。
  - **3~4 张**：2×2 均分网格。
  - **5~8 张**：复刻 Passport 10.3 经典的 3 列交错排布（如截图所示：第 1 列 2 张较高卡片，第 2、3 列各 3 张卡片，随数量 5/6/7/8 动态补全）。
  - **> 8 张**：首屏保持 Passport 布局，向下滚动继续浏览后续任务；严格实现横/纵向手势斜率方向锁，防止纵向滚动与左右翻页冲突。
- **卡片样式与操作**：
  - 锐利微圆角（2~4dp），上方为应用快照（无快照时回退为品牌色 + 图标占位），底部为统一纯白条（暗黑模式下自动切深灰）：`[应用图标] [应用名称] ... [× 关闭]`。
  - **单击卡片**：`startActivityFromRecents` 恢复应用；**点击 `×`**：动画移除并调用 `removeTask`；**长按卡片**：弹出快捷菜单（锁定防清理 / 应用信息 / 关闭全部）。

### 2.3 最左侧页面 — 原生内置 BlackBerry Hub（`✉️`）

- **多源聚合与持久化**：
  - **系统通知流**：内置特权 `NotificationListenerService`，自动持久化至本地数据库（保留近 7 天 / 上限可配），避免在状态栏划掉通知后 Hub 记录消失；在 Hub 中标为已读或删除时双向同步清除状态栏通知。
  - **系统通讯与日程融合**：接入 `CallLog`（未接/最近通话）、`SMS/MMS`、`CalendarContract`（近期日程），并通过时间戳 + 号码/内容特征做**跨源去重**，避免短信/未接来电与通知重复出现。
- **BB10 Hub 特色交互**：
  - **左侧分类色条**：不同来源/账号以不同色条区分（短信、邮件、即时通讯、未接来电、系统通知等）。
  - **顶部下拉日程预览**：在 Hub 列表顶部继续下拉，展开未来日程卡片（BB10 标志性细节）。
  - **筛选抽屉/标签**：支持一键切换「全部 / 未读 / 通知 / 短信 / 通话 / 按指定 App 筛选」。
  - **快捷操作**：点击直达对应会话或触发 `PendingIntent`、支持通知 `RemoteInput` 行内直接回复、侧滑标记已读/删除、右上角或菜单一键全部已读。
  - **与桌面红星角标联动**：实时汇总各包名未读状态，在 App Grid 图标右上角渲染经典的 **BB10 红底白星（`*`）Splat 角标**。

### 2.4 右侧页面 — 无抽屉平铺 App Grid

- **纯粹平铺网格**：禁用抽屉，所有可启动应用（`LauncherApps`）自动铺排到 Home 右侧页面，默认 **5 列 × 4 行**（可在设置调整行列数）；不做 Android 桌面小部件（AppWidget）。
- **图标与编辑模式**：
  - 优雅适配 Android Adaptive Icons（规整图标尺寸 + 微弱自然投影，避免丑陋的白底圆圈套壳），支持红底白星 `*` 未读角标。
  - 长按图标进入 **BB10 抖动编辑模式**：支持同页及跨页边缘自动翻页拖拽排序、拖动图标重叠自动创建/合入文件夹、支持文件夹重命名、应用卸载/隐藏不常用应用。
- **动态应用同步**：监听 `LauncherApps.Callback`，新安装应用自动追加到末页空位，卸载应用自动清理并按需回收空白尾页。

### 2.5 BB10 Flow 全面屏手势桥接

- **上滑回桌面 / 上滑停顿**：在 [packages/apps/Launcher3](file:///home/wayne/LineageOS_P26/packages/apps/Launcher3) 的手势处理层（`FallbackSwipeHandler` / `TouchInteractionService`）增加轻量判断——当当前默认 Home 为 `BB10Launcher` 时，底部上滑松手和上滑停顿均统一导向 `BB10Launcher` 的 **Active Frames 页**，彻底消除弹出原生 Android 横向 Recents 的割裂感。
- **应用内 Peek Hub 手势**：在手势桥接层识别「底部上滑达到阈值后向右拐」的 L 型轨迹，通过 Intent/Binder 回调 `BB10Launcher` 直接切入或半透明浮层偷看 Hub（左滑返回原应用或松手彻底进入 Hub）。

### 2.6 P26 物理全键盘 & 触控键盘联动

结合 P26 的 [qpnp_keypad.idc](file:///home/wayne/LineageOS_P26/device/xelex/P26/configs/idc/qpnp_keypad.idc) 与 [touch_kbd.idc](file:///home/wayne/LineageOS_P26/device/xelex/P26/configs/idc/touch_kbd.idc)（支持 `touch` / `dpad` 两种导航模式）：

- **桌面直接打字 — Universal Search**：在 Active Frames 或 App Grid 页直接敲物理键盘，无需先点搜索框，立即拉起全局搜索浮层，实时检索**已安装应用（含拼音/首字母）+ 联系人 + Hub 历史消息**，支持方向键/回车直达。
- **Speed Keys（长按 A–Z 快捷启动）**：支持在设置里为 26 个字母键绑定任意 App 或系统动作（如长按 `C` 相机、`W` 微信、`H` 直达 Hub）；桌面长按字母键直接启动，与短按打字搜索互不冲突。
- **Hub 经典单键导航**：焦点在 Hub 列表时，支持 `T`（跳顶部）、`B`（跳底部）、`U`（跳下一条未读）、`S`（搜索消息）、`Del/Backspace`（删除当前高亮条目）。
- **DPAD / Touch 双模式适配**：`touch` 模式下键盘电容面板直接映射滑屏翻页与滚动；`dpad` 模式下提供清晰的焦点框，支持方向键在 Active Frames 卡片、App Grid 图标、Hub 列表间流畅遍历并回车打开。

### 2.7 视觉体系与主题

- **高保真 BB10 10.3 视觉**：微圆角卡片、纯白 Active Frame 底部条、清晰微投影图标文字、红底白星 `*` 角标、Hub 左侧分类色条。
- **自适应暗黑模式**：跟随系统深色主题自动切换（Active Frame 底部条切深灰、Hub 列表与搜索面板切深色表面、保持高对比度文字与分类色条）。

---

## 3. 分阶段实施路线（配合 `p26-dev` 快速热更）

| 阶段 | 目标与交付物 | 上机验证方式 |
| :--- | :--- | :--- |
| **Phase 1：工程骨架 & 无抽屉 App Grid + 底部栏** | 建立 `packages/apps/BB10Launcher`、特权白名单与 `device.mk` 集成；完成三段式横向容器、5×4 平铺应用页、文件夹、抖动编辑/拖拽/隐藏、底部电话/指示器/相机栏及桌面设置页 | `p26-dev push BB10Launcher -p system_ext --no-reboot` + 手动切换默认桌面验证 |
| **Phase 2：Active Frames 首页（实时快照与任务控制）** | 接入 `IActivityTaskManager` / `ITaskSnapshotManager` / `TaskStackListener`；实现 Passport 10.3 动态 1~8 排版 + >8 纵向滚动 + 全部关闭显示纯壁纸开关 + 卡片关闭/恢复/长按菜单 | 同上，高频打开/切换/关闭多应用验证快照刷新与排版 |
| **Phase 3：原生内置 BlackBerry Hub** | 实现特权 `NotificationListenerService` + Room/SQLite 历史持久化 + CallLog/SMS/Calendar 融合去重 + 分类色条/筛选/快捷回复/顶部下拉日程 + 桌面红星 `*` 角标联动 | 真机接收通知/短信/未接来电验证 Hub 流与角标同步 |
| **Phase 4：BB10 Flow 手势桥接（含 Peek Hub）** | 对 `packages/apps/Launcher3` 手势层做最小化桥接，统一上滑与上滑停顿至 Active Frames，并实现应用内「上滑右拐 Peek Hub」轨迹触发 | `p26-dev push Launcher3QuickStep BB10Launcher -p system_ext --soft-reboot` 验证手势闭环 |
| **Phase 5：P26 物理键盘联动 & 暗黑精修 & 默认桌面切换** | 完成 Universal Search、长按 A–Z Speed Keys、Hub `T/B/U` 单键导航、DPAD 焦点遍历、暗黑模式打磨；稳定后配置为默认 Home（可选）并更新 `roomservice.xml` | 实机全键盘 + DPAD/Touch 切换测试 + 完整回归 |

---

> [!NOTE]
> 请审阅以上设计规格；确认无误后我们可以直接启动 **Phase 1**，初始化 `packages/apps/BB10Launcher` 仓库并快速跑通首个可上机体验的 BB10 三段式桌面骨架。
