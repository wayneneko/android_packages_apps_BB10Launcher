# BB10 锁屏（BlackBerry 10 OS 10.3）还原与原生 Android 融合实施方案

## 目标背景与核心定位

面向 Zinwa P26（`1440×1440` 1:1 方屏 + 物理全键盘，LineageOS 24.0 / Android 17），基于真机演示视频 `20261123_225651.mp4` 与 Passport 原生锁屏截图（`IMG_20261124_121320_121458.png`、`IMG_20261124_121640_121752.png`、`IMG_20261124_121652_121718.png` 及 HOME Peek 截图 `IMG_20261123_232143_112206.png`）的 `1440×1440` 像素级差分校准，在 `SystemUI` 与 `BB10Launcher` 之间构建一套高保真 **BlackBerry 10 OS 10.3 锁屏系统**，并与全局 **「BB10 UI 模式」开关（`Settings.Secure: bb10_ui_enabled`）** 联动：

- **开启 BB10 UI 模式时**：完整接管锁屏视觉并彻底屏蔽原生锁屏手势/浮层（屏蔽左滑添加微件 Communal Hub、长按自定义锁屏、双击息屏等）；还原双行左上电量图标+百分比顶栏、`214u` 银白微渐变大时钟与基线对齐上下午、按最新消息动态排序且带红色新消息星标（`#FF3333` `*` Spark）的透明左侧 5 类通知竖栏、零暗幕无卡片纯白纵向 `<` 指针标注线预览及双击「`点按打开`」二次确认跳转、右下角 `144u × 144u` 微透暗方格平顶旁轴相机按钮、**屏幕空间 100% 静止壁纸（`translateY = 0`）+ `168u` 指尖微拱柔和贝塞尔消融边缘与上方壁纸漫射自发光掀幕（无安全锁时露出底层桌面，有安全锁时露出 `20%` 低亮度静止壁纸与底部小锁头 `🔒`）**、锁屏顶部下拉 BB10 纯黑快捷设置、时钟上方极简纯白音乐控制条、BB10 纯黑深透直角密码盘（Bouncer）及 P26 物理全键盘直通输入解锁。
- **关闭 BB10 UI 模式时**：100% 无损回退至原生 LineageOS 24.0 锁屏、微件页、通知卡片流、快捷设置与 Material You 密码盘。

---

## User Review Required

> [!IMPORTANT]
> **跨仓边界与极速热更保证**
> 1. 全部代码改动严格收敛于已 Fork 的 `packages/apps/BB10Launcher`（`p26-lab`）与 `frameworks/base`（`packages/SystemUI`，`p26-lab`），产物均位于 `system_ext` 分区，可通过 `p26-dev push SystemUI BB10Launcher -p system_ext --soft-reboot` 秒级热更验证。
> 2. **设计文档归档**：遵循 `/plan` 流程规范，在您点击批准本方案后，第一步即同步将本方案持久化写入仓库 [bb10_lockscreen_plan.md](bb10_lockscreen_plan.md)，与现有桌面及状态栏设计文档统一归档。
> 3. **隐私与开机首次解锁前（Direct Boot）安全**：锁屏通知主数据源直接接入 `SystemUI` 自身的 `CommonNotifCollection` + `NotificationLockscreenUserManager`，即使重启后尚未首次解锁（`BB10Launcher` 未启动）也能正常显示实时通知分类与脱敏预览；用户首次解锁后自动双向融合 `BB10Launcher` 的 `HubPeekService` 未读短信/未接来电计数与已读星标状态，确保与 HOME 上滑侧边栏 100% 一致，同时严格遵守系统「锁屏隐藏敏感通知内容」设置。

---

## 1. 视觉、几何与物理动效规格（`1440×1440` `1u = 1px` 像素级基准）

| 区域 / 模块 | 像素级还原与融合规格 |
| :--- | :--- |
| **全局背景与模糊度** | 全链路强制 **`0px` 高斯模糊**（覆盖静息锁屏、展开通知预览、顶部下拉快捷设置、上滑掀幕及 BB10 Bouncer）；锁屏静息态与上滑态均**不叠加人工顶部/左侧暗压渐变（零 `topGradPaint` / `leftGradPaint` 暗角）**，100% 忠实保留壁纸原始切面色阶。 |
| **顶部双行锁屏状态栏** | 透明背景，容器高度 `>= 120u`（顶部快捷设置下拉触发区仍保持单倍 `~1.4× statusBarHeight`），左右边距 `10u`（`lift 0.62 -> 0.92` 淡出）：<br>• **第 1 行左**：`61u × 29u` BB10 横置电池图标（`x = 9..69u, y = 22..50u`，`#E3E3E3 -> #D2D2D2` 银白竖向渐变 + `1u` 暗影，`<=15%` 红色 `#E53935` 液位，充电闪电标识）+ 右侧间距 `~30u` 起排列 BB10 单色系统状态图标（`cy = 36u`：静音斜杠铃铛、震动、蓝牙、NFC `N`、闹钟、定位、热点等）；<br>• **第 2 行左**：电池图标正下方显示电量百分比文字（`x = 10u, baseline = 112u`，`38u` `sans-serif` `#F5F5F5`）；<br>• **正中**：**严格留空**（无状态栏小时间、无运营商、无小锁头，上滑掀幕未完成前持续抑制桌面顶栏时钟）；<br>• **第 1 行右**：`43u × 30u` BB10 Wi-Fi 扇弧（右距 `10u`）+ 已插卡活跃移动网络 `4G`/`5G` 阶梯信号条 / 飞行模式（未插卡 `mobileIcons` 为空时不显示无卡图标）。 |
| **极简音乐控制条（条件显示）** | 仅当检测到活跃媒体会话时，在顶部状态栏与大时钟之间（`y ≈ 7.5% .. 13.5%`）居中浮现 BB10 极简纯白无背景控制条：单行省略曲目与歌手 + 纯白 `[⏮] [⏯] [⏭]` 按钮；停止播放时自动隐藏（0 高度），上滑掀幕时在 `lift 0.00 -> 0.16` 内原地快速淡出。 |
| **中上方大时钟与日期（双遍超清无白晕渲染）** | 展开通知预览或二次确认期间 **100% 静止不变（零位移、零变暗）**：<br>• **消除 HWUI `BlurDrawLooper` 渐变白晕（双遍绘制 + 亚像素对齐）**：分离阴影画笔（`shader = null` + `BlurMaskFilter(2.2u)`，偏移 `dy = +1.0u`）与字面渐变画笔（`LinearGradient(0, 146u -> 304u, #ECECEC -> #D0D0D0)`，`clearShadowLayer()`，`SUBPIXEL_TEXT_FLAG` + 整像素坐标对齐），彻底根除 `Shader + ShadowLayer` 同画笔导致的白色虚影；<br>• **时间数字与自定义 `18u` 圆点冒号 `:`**：`hourStr` 与 `minStr` 采用 `214u` 可变字重 `'wght' 260, 'wdth' 93` + `pnum`（`baseline = 300u`），中间留 `60u` 冒号槽位自绘两枚 `r = 9.0u`（直径 `18u`）BB10 实心正圆点（`cy = 180.5u` 与 `269.5u`），并按 **`[hourInkLeft .. minInkRight]` 真实墨迹边界在屏幕正中 `cx = 720u` 精确居中**；<br>• **上下午（`上午`/`下午` / `AM`/`PM`）**：`58u` 可变字重 `'wght' 350`（`letterSpacing = 0.05`，`baseline = 299u`），按真实墨迹边界保持精确 **`33u` 视觉净间距**外挂于小时数字左侧（中日韩）或分钟数字右侧（拉丁）；<br>• **短星期日期**：`baseline = 372u` 居中绘制 `61u` `'wght' 400`（`pnum`，`letterSpacing = 0.025`）`#F5F5F5` 纯色日期（`11月24日周二` / `Tue, Nov 24`，`shader = null` 安全挂载 `2.2u` 暗影）；<br>• **上滑静止锚定**：底边上滑掀幕期间保持 `translateY = 0` 原地不动（`lift <= 0.58` 保持 `alpha = 1.0`，`0.58 -> 0.88` 平滑淡出）。 |
| **左侧动态排序通知竖栏与红星 Spark** | 固定从 **`y = 574u`** 起向下按 **`173u` 行距**堆叠（5 类全满 `574..1439u` 无需上移），图标与数字水平中心 **`cx = 104u`**（`iconTop = tileTop + 13u`，未读数字 `50u` `#F5F5F5` 位于 `baseline = tileTop + 134u`）：<br>• **动态时间倒序排列**：仅展示未读数 `> 0` 的分类（`BELL 🔔`、`EMAIL ✉️`、`SMS 💬`、`CHAT 🗨️`、`CALL 📞`），并按**各分类最新消息时间戳倒序动态重排**（新消息分类自动置顶）；<br>• **原生无底框 + 瞬态按压高亮**：静息态与展开选中态背景均为 **100% 全透明（无白底块、无分割横线、未选中图标不压暗）**；手指按下瞬间（`ACTION_DOWN`）在 `x = 0..192u` 呈现 `0x26FFFFFF` 轻触反馈；<br>• **红色新消息星标（Red `*` Spark Badge）**：当某分类存在自上次进入 BlackBerry Hub（`MSG_FULL_HUB_VISIBLE`）或锁屏点按打开以来尚未查看的新消息时，在图标右上 **`(141.5u, tileTop + 7.5u)`** 渲染 **`34u × 34u` 纯红圆章（`#FF3333`）+ 内嵌 5 辐白色圆头星号 `*`**。 |
| **纵向 `<` 脊线预览与双击「点按打开」** | 单击左侧任一分类格：<br>• **零背景暗幕与卡片**：预览区完全透明（`0` alpha 暗幕、`0px` 模糊、无条目分割线），右下角相机按钮同步完全隐藏；<br>• **实心纯白纵向脊线与左指 `<` 尖角**：在 **`x = 236u`** 绘制 `4u` 宽、`#FFFFFFFF` 不渐隐纯白竖脊线，顶端固定于 `spineTop = 440u`，底端随列表实际内容高度动态收尾 `spineBottom = max(previewContentBottom + 16u, caretCy + 42u)`，并在所选分类图标中心高度 **`caretCy = selectedTileTop + 41u` 向左折出 `45°` `<` 三角指针（顶点 `(209u, caretCy)`，上下跨度 `±27u`）**；<br>• **固定顶对齐列表**：列表固定从 `x = 288u .. 1281u, y = 456u .. 1340u` 顶对齐排布（不随所选槽位下移）：标题 `42u` Regular `#F5F5F5` + 右对齐 `38u` 时间戳（当日 `上午10:42`、同年 `5月17日`、跨年 `2020年5月17日`），正文 `38u` Light/Regular 最多 2 行，条目间留白 `~96u`；<br>• **两段式「`点按打开`」确认跳转**：**第 1 次点按某条通知**时，该条目保持原高度原位切换为斜体 `42u` **`点按打开` / `Tap to open`**（其余条目同步压暗至 `30%` 透明度，重置 `3.5s` 自动收起计时器）；**第 2 次点按该条目**即通过 `ActivityStarter` 解锁/拉起 Bouncer 打开目标通知并清除该分类红星 `*`。 |
| **右下角暗方格平顶相机按钮** | 静息态位于右下角 **`144u × 144u` 半透明暗方格（`x = 1280..1424u, y = 1296..1440u`，右留 `16u`、底贴齐 `0u`，填充 `#24000000`）** 内，居中绘制 `100%` 纯白 **`69u × 48u` BB10 平顶旁轴相机图标**（无顶部梯形突起，左上独立悬浮 `3u` 间隙快门钮，右上闪光灯镂空，中心 `14.5u / 10.5u` 空心镜头圆环）；展开通知预览时完全隐藏，起滑 `lift 0.00 -> 0.10` 快速淡出；轻点向上 `-14dp` 微弹防误触，长按 `>= 400ms`（进度环 + 震动）或左/上滑 `>= 36dp` 立即拉起安全相机。 |
| **静止壁纸 + 微明晰贝塞尔渐变边缘与壁纸自发光掀幕** | 从底部边缘热区（`y >= 90%`）向上 `1:1` 跟手拖动 `(fingerX, fingerY)`（全程每 `800ms` 节流调用 `pokeUserActivity()` 保持亮屏，上下往复滑动绝不误息屏，推回底边平滑归零）：<br>• **壁纸 100% 屏幕静止（`translateY = 0`）**：锁屏壁纸固定绘制在 `(0, 0)` 绝不上移；<br>• **清晰优雅的 `168u`（`~11.7% H`）指尖贝塞尔柔和过渡边**：采用随指尖横坐标偏斜的三次贝塞尔拱形（最大垂度 **`MAX_SAG_U = 78u`**），配合五次平滑阶跃 `4 × 256` GPU `drawBitmapMesh`（`PorterDuff.Mode.DST_OUT`，跨度 `-76u .. +92u = 168u`），既有清晰可感知的柔和弧形滑动边缘，又无生硬刀割线或白色描边；<br>• **上方静止壁纸漫射自发光（`PorterDuff.Mode.ADD`）**：上方剩余静止锁屏壁纸叠加 `58%` 峰值壁纸自身加色辉光并平滑延伸至贝塞尔弧线轮廓附近自然收束，使发光壁纸自然勾勒出指尖掀起的弧度；<br>• **下方揭开区（Layer 0）**：**无密码时**显露底层 `1:1` 静止桌面/应用窗口（越过 `36% H` 或上扫松手完成解锁）；**有安全锁时**显露同一张 `(0, 0)` 静止壁纸的 `20%` 低亮度暗底（`0xCC000000`）与底部偏上居中（`cx = 50% W, cy = 82% H`）的纯白小锁头 `🔒`（`42u × 54u`，越过 `26% H` 或上扫松手进入 BB10 Bouncer）。 |
| **彻底屏蔽原生锁屏手势与浮层** | 开启 BB10 UI 模式时，全量拦截并隐藏原生 AOSP/LineageOS 锁屏残留交互：禁用左滑打开微件中心（Glanceable / Communal Hub「添加微件」）、禁用锁屏长按弹出「自定义锁定屏幕」（`keyguard_long_press` / `keyguard_settings_button`）、禁用锁屏顶栏与面板双击息屏（`mQQSGestureHandler` / `mDoubleTapGesture`）、禁用锁屏空白点击防误触提示条（`shade_falsing_tap_again` / `onMiddleClicked`），并在非 Bouncer 态隐藏 `keyguard_message_area_container`。 |
| **顶部下拉快捷设置** | 锁屏态从顶部状态栏区域（`y <= statusBarHeight * 1.4`）单指下拉，直接以 `1:1` 单段展开 `87.5%` 纯黑直角 `BB10QuickSettingsPanel.kt`（`frameworks/base/packages/SystemUI/src/com/android/systemui/bb10/qs/BB10QuickSettingsPanel.kt`）覆盖在锁屏之上（底部露出 `12.5%` 暗化锁屏），彻底隐藏原生 `NotificationStackScrollLayout` 与原生 `ShadeHeader`；锁屏态点击「编辑快捷设置」通过 `ActivityStarter` 安全鉴权解锁后进入编辑。 |
| **BB10 极简密码盘 & P26 物理键盘** | • **BB10 Bouncer 视觉**：`ScrimState.BOUNCER` 采用 `rgba(0,0,0,0.88)` 纯黑深透遮罩（`0px` 模糊）；PIN 数字键与功能键重绘为 `#1D1D1D` `2dp` 微直角扁平格（按下 `#2F2F2F` + `#00A8DF` 黑莓蓝高亮，纯白细体数字）；Password 输入框采用 `#161616` 直角深灰底 + `#00A8DF` 聚焦底边线；Pattern 采用纯白点阵与 `#00A8DF` 轨迹线；<br>• **P26 物理全键盘直通**：无密码锁屏下按 `Space` / `Enter` 直接自动掀幕解锁；有密码锁屏下按 `Space` / `Enter` 直接拉起密码盘，**直接敲击任意字母或数字键**时通过 `BB10PendingBouncerInputBuffer` 缓存首字符并立即拉起 Bouncer，在输入框就绪首帧自动填入该字符，实现零吞字盲打解锁。 |

---

## 2. 总体架构与状态流转

```mermaid
flowchart TB
    subgraph BB10Launcher["packages/apps/BB10Launcher (system_ext)"]
        HubRepo["HubRepository\n(5类去重计数 + 未读短信/未接来电)"]
        PeekSvc["HubPeekService\n(多客户端广播 + MSG_FULL_HUB_VISIBLE)"]
        HubRepo --> PeekSvc
    end

    subgraph SystemUI["frameworks/base/packages/SystemUI (system_ext)"]
        UiMode["BB10UiModeRepository\n(bb10_ui_enabled 全局开关)"]
        NotifRepo["BB10LockscreenNotificationRepository\n(动态时间排序 + 红星Spark* + 隐私脱敏 + Hub融合)"]
        WallRepo["BB10LockscreenWallpaperController\n(FLAG_LOCK / FLAG_SYSTEM 静止壁纸缓存)"]
        MediaTrk["BB10MediaPlaybackTracker +\nBB10LockscreenMediaController"]
        KeyBuf["BB10PendingBouncerInputBuffer +\nKeyguardKeyEventInteractor 物理键盘直通"]
        LsView["BB10LockscreenContainerView\n(双行电量顶栏 + 214u银白时钟 + 纵向<脊线双击打开预览 +\n168u指尖贝塞尔自发光掀幕 + 144u暗方格平顶相机)"]
        Unlock["KeyguardUnlockAnimationController +\nActivityStarter (底层1:1露出 & 点按打开鉴权跳转)"]
        QsShade["NotificationPanelViewController +\nNotificationShadeWindowViewController\n(锁屏下拉BB10快捷设置 + 彻底屏蔽原生微件/长按)"]
        Bouncer["KeyguardPin/Password/Pattern +\nScrimController (BB10 纯黑直角 Bouncer)"]
    end

    PeekSvc <-->|"未读计数/摘要 & Hub已读消星同步"| NotifRepo
    UiMode --> LsView
    UiMode --> QsShade
    UiMode --> Bouncer
    NotifRepo --> LsView
    WallRepo --> LsView
    MediaTrk --> LsView
    LsView -->|"指尖贝塞尔掀幕 / 双击点按打开"| Unlock
    KeyBuf --> Bouncer
```

```mermaid
stateDiagram-v2
    [*] --> RestingLockscreen
    RestingLockscreen --> InlinePreviewExpanded: "单击左侧透明分类图标 (展开 236u 实心白竖线 + < 尖角列表, 隐藏右下相机)"
    InlinePreviewExpanded --> TapToOpenArmed: "第1次点按某条通知 (原位变斜体『点按打开』, 其余条目30%压暗)"
    TapToOpenArmed --> OpenTargetApp: "第2次点按同一条目 (清除分类红星*, 解锁/Bouncer跳转目标通知)"
    TapToOpenArmed --> InlinePreviewExpanded: "点按其他分类格切换 / 超时重置"
    InlinePreviewExpanded --> RestingLockscreen: "3.5s 无操作自动收起 / 再点同格 / 点空白壁纸"

    RestingLockscreen --> LockedQuickSettings: "顶部状态栏区下拉 (y <= 1.4x statusBarH)"
    LockedQuickSettings --> RestingLockscreen: "上推收起 / 点击底部 12.5% 留白区"

    RestingLockscreen --> CameraLaunch: "右下角 144u 相机方格 长按 >=400ms 或 左/上滑 >=36dp"
    RestingLockscreen --> RestingLockscreen: "右下角相机轻点微弹提示"

    RestingLockscreen --> CurtainLifting: "底边热区上滑 (y >= 90%, 168u指尖贝塞尔渐变边 + 上部壁纸自发光)"
    CurtainLifting --> RestingLockscreen: "不松手推回底边平滑归零(绝不误息屏) / 未达阈值松手回弹"
    CurtainLifting --> UnlockedHomeOrApp: "无密码: 揭开底层桌面, 上滑 >=36% 或上扫松手"
    CurtainLifting --> BB10Bouncer: "有密码: 揭开20%暗壁纸+底部小锁头🔒, >=26%松手入密码盘"
    RestingLockscreen --> BB10Bouncer: "有密码: 敲物理键盘任意字符(自动填入首字)/空格/回车"
    RestingLockscreen --> UnlockedHomeOrApp: "无密码: 敲物理键盘空格/回车"
```

---

## 3. Proposed Changes

### 组件一：`packages/apps/BB10Launcher`（多客户端同步与文档归档）

升级 `HubPeekService` 支持 `Launcher3QuickStep` 与 `SystemUI` 双客户端同时在线（避免互相覆盖 `clientMessenger`），向 `SystemUI` 推送与 HOME 侧边栏完全一致的 5 类未读计数、未读短信/未接来电摘要及 `MSG_FULL_HUB_VISIBLE` 已查看信号；同时归档本设计方案。

#### [NEW] [bb10_lockscreen_plan.md](bb10_lockscreen_plan.md)
- 同步保存本完整技术方案文档，与 [bb10_launcher_design_spec.md](bb10_launcher_design_spec.md) 及 [bb10_statusbar_qs_plan.md](bb10_statusbar_qs_plan.md) 保持一致。

#### [MODIFY] [HubPeekService.kt](../src/main/java/org/p26/bb10launcher/hub/HubPeekService.kt)
- 将单一 `private var clientMessenger: Messenger?` 替换为按 `IBinder` 去重的客户端集合 `ConcurrentHashMap<IBinder, Messenger>`（并注册 `DeathRecipient` 自动清理断线客户端），保留 `surfaceClientMessenger: Messenger?` 专用于 `Launcher3QuickStep` 的 `SurfaceControlViewHost` 请求，使 `SystemUI` 绑定注册时绝不挤掉应用内 Peek 的 `SurfacePackage` 通道。
- 新增 `MSG_UNREGISTER_CLIENT = 4` 与服务端推送载荷：在 `MSG_UNREAD_COUNTS` 的 `Bundle` 中附带完整的 5 分类计数以及未读 `SMS/MMS/CALL` 与持久化未读条目的轻量摘要列表（最多 25 条），并在进入全屏 Hub 时向所有客户端广播 `MSG_FULL_HUB_VISIBLE` 以清除锁屏红星 `*` 徽标。

---

### 组件二：`frameworks/base/packages/SystemUI` — BB10 锁屏核心视图、通知与贝塞尔自发光帷幕层

#### [NEW] `frameworks/base/packages/SystemUI/src/com/android/systemui/bb10/lockscreen/BB10LockscreenModels.kt`
- 定义 `BB10LockscreenCategory`、`BB10LockscreenNotifItem`（含 `contentIntent`、`packageName`、`userId` 以支撑双击「`点按打开`」）、`BB10LockscreenNotifState`（含 `sparkCategories` 红星集合与按各分类最新 `timestampMs` 动态倒序排列的 `activeCategories`）及 `BB10LockscreenMediaState`。

#### [NEW] `frameworks/base/packages/SystemUI/src/com/android/systemui/bb10/lockscreen/BB10CategoryGlyphRenderer.kt`
- 统一将 5 枚 BB10 分类矢量图标（`BELL 🔔`、`EMAIL ✉️`、`SMS 💬`、`CHAT 🗨️`、`CALL 📞`）垂直居中校准于 `iconTop + 28u`（使 `iconTop = tileTop + 13u` 时精准对齐 `tileTop + 41u` 的 `<` 标注尖角）；新增 `drawSparkBadge` 绘制 `34u × 34u` `#FF3333` 实心圆章与 5 辐纯白圆头星号 `*`；将 `drawCameraGlyph` 校准为原生 `69u × 48u` 平顶旁轴相机（独立 `3u` 间隙左上快门钮 + 右上闪光灯镂空 + `17.5u/14.5u/10.5u` 空心镜头圆环）。

#### [NEW] `frameworks/base/packages/SystemUI/src/com/android/systemui/bb10/lockscreen/BB10NotificationClassifier.kt` & `BB10LockscreenNotificationRepository.kt`
- **原生主通道（Direct Boot 安全）+ 锁屏隐私脱敏**：监听 `CommonNotifCollection`、`NotificationLockscreenUserManager`、`DynamicPrivacyController`、`RoleManager`，填充跳转 `PendingIntent` 与包名；安全锁屏需脱敏时将标题替换为应用名、正文替换为 `notification_hidden_text`。
- **`HubPeekService` 融合与红星 Spark 追踪**：解锁后自动绑定 `HubPeekService` 去重合并未读通讯记录；维护未查看消息集合与 `lastHubSeenMs`，收到 `MSG_FULL_HUB_VISIBLE` 或调用 `clearSparkForCategory(cat)` 时自动消除对应分类的 `#FF3333` 红星 `*`。

#### [NEW] `frameworks/base/packages/SystemUI/src/com/android/systemui/bb10/lockscreen/BB10LockscreenWallpaperController.kt` & `BB10LockscreenMediaController.kt`
- 后台线程解码 `FLAG_LOCK` / `FLAG_SYSTEM` / 默认静态壁纸为不可变 `Bitmap`（动态壁纸回退深透炭黑帷幕）；监听 `MediaDataManager` 与 `MediaSessionManager` 驱动极简纯白音乐控制条。

#### [NEW] `frameworks/base/packages/SystemUI/src/com/android/systemui/bb10/lockscreen/BB10LockscreenStatusBarView.kt`、`BB10LockscreenContainerView.kt` & `BB10LockscreenViewController.kt`
- **双行左上电量锁屏顶栏**：第 1 行左 `61u × 29u` 银白渐变横置电池图标 + 左簇系统图标，第 2 行左 `38u` 电量百分比数字，正中留空，第 1 行右 `43u × 30u` BB10 Wi-Fi + 已插卡移动信号条。
- **`214u` 双遍超清银白渐变时钟 + 自定义 `18u` 圆点冒号 + `33u` 净距上下午 + `61u` 日期**：采用独立 `BlurMaskFilter` 暗影遍与整像素对齐 `LinearGradient(#ECECEC -> #D0D0D0)` 字面遍双遍绘制（消除 HWUI `BlurDrawLooper` 白晕虚影）；`'wght' 260, 'wdth' 93` 数字与 `r = 9u` 双圆点冒号按真实墨迹边界居中于 `cx = 720u`（`baseline = 300u`），`58u` `'wght' 350` `上午`/`下午` 按 `33u` 真实墨迹间距外挂对齐（`baseline = 299u`），`61u` `'wght' 400` 日期位于 `baseline = 372u`；去除人工顶部暗角渐变（零 `topGradPaint`）。
- **透明动态排序通知竖栏 + 实心 `236u` `<` 脊线预览 + 双击「`点按打开`」**：左栏按最新时间排序并叠加 `#FF3333` `*` 红星；展开预览时隐藏右下相机、无背景暗幕，在 `x = 236u` 绘制实心 `4u` 纯白脊线与左指 `<` 尖角，支持第 1 击原位斜体 `点按打开`（其余条目 `30%` 压暗）、第 2 击经 `ActivityStarter.postStartActivityDismissingKeyguard` 打开目标通知。
- **右下角 `144u × 144u` `#24000000` 暗方格平顶相机**：支持轻点 `-14dp` 微弹防误触、长按 `400ms` 进度环触发与左/上滑 `36dp` 拉起安全相机。
- **静止壁纸 + `168u` 指尖贝塞尔渐变边与上部壁纸自发光掀幕**：壁纸固定 `(0, 0)` 不上移，`MAX_SAG_U = 78u` 指尖贝塞尔拱形配合 `168u`（`-76u .. +92u`）GPU 网格柔和消融与 `58%` 峰值上部壁纸 `ADD` 漫射自发光；全程 `800ms` 节流 `pokeUserActivity()` 防止滑动中误息屏。

---

### 组件三：`frameworks/base/packages/SystemUI` — 系统挂载、原生手势全屏蔽、顶栏下拉、无模糊解锁与 BB10 Bouncer / 物理键盘

- **`BB10Module.kt` & `super_notification_shade.xml`**：注册 `CoreStartable` 并在 `scrim_notifications` 之后、`status_bar_expanded` 与 `keyguard_bouncer_container` 之前挂载 `BB10LockscreenContainerView`。
- **`KeyguardRootViewBinder.kt`、`KeyguardStatusBarViewController.java`、`Clock.java`**：隐藏原生锁屏视图与状态栏，并在锁屏及上滑掀幕期间抑制桌面顶栏居中时钟。
- **`QSFragmentCompose*`、`QuickSettingsControllerImpl.java`、`ShadeHeaderController.kt`**：支持锁屏顶部单段 `1:1` 拉出 `87.5%` 纯黑直角 `BB10QuickSettingsPanel`。
- **`NotificationPanelViewController.java`、`LockscreenShadeTransitionController.kt`、`NotificationShadeWindowViewController.java`**：隐藏原生锁屏通知流，并彻底屏蔽左滑微件中心（Glanceable/Communal Hub「添加微件」）、长按「自定义锁定屏幕」、双击息屏与非 Bouncer 提示条。
- **`ScrimController.java`、`NotificationShadeDepthController.kt`、`WindowRootViewBinder.kt`、`KeyguardUnlockAnimationController.kt`**：全链路 `0px` 模糊、`0.88f` 纯黑 Bouncer 遮罩、底层桌面/应用 `1:1` 零缩放静止露出。
- **`BB10BouncerStyler.kt`、`BB10PendingBouncerInputBuffer.kt`、`KeyguardKeyEventInteractor.kt` 及各 SecurityViewController**：`#1D1D1D`/`#2F2F2F`/`#00A8DF` 纯黑微直角密码盘样式与 P26 物理全键盘首字符零丢失直通解锁。

---

## 4. 编译、热更与真机验收清单

```bash
export USE_CCACHE=1
export CCACHE_EXEC="$HOME/.local/bin/ccache"
export JAVA_HOME="$HOME/.local/share/jdks/jdk-17"

# 编译并推送至连接的 P26（保留用户数据与 GApps）
.agents/skills/p26-build-sync/scripts/p26-fast-dev.sh push \
    SystemUI BB10Launcher -p system_ext --soft-reboot
```

1. **顶栏、双遍超清大时钟与右下相机**：确认左上第 1 行为银白横置电池+系统图标、第 2 行为电量百分比，正中留空，右上为 Wi-Fi/活跃信号（无卡时不显示无卡框）；大时钟笔画锐利通透无白色虚影（`214u` `'wght' 260, 'wdth' 93` 银白渐变 + `18u` 双圆点冒号按墨迹居中），`58u` `上午`/`下午` 以 `33u` 净距在数字左侧对齐，下方显示 `61u` `11月24日周二`；右下角 `144u` 微透暗方格内显示平顶旁轴相机图标。
2. **动态排序左栏、红星 `*`、`<` 脊线预览与双击「点按打开」**：新来通知确认对应分类自动排至左栏顶部并亮起右上 `#FF3333` 红色星标 `*`；点按图标确认背景保持透明无黑幕、右侧 `x = 236u` 出现实心白竖线与指向该图标中心的 `<` 尖角（右下相机同步隐藏）；第 1 次点击通知条目确认原位变为斜体「`点按打开`」且其余条目变暗至 `30%`，第 2 次点击确认解锁/拉起密码盘并打开对应应用且红星 `*` 消失（进入桌面 Hub 后锁屏红星同样自动消失）。
3. **静止壁纸贝塞尔边缘掀幕与防误息屏**：底边上滑确认壁纸原地静止、手指滑动处呈现柔和清晰的贝塞尔弧形渐变边缘与上方壁纸透亮自发光（无生硬白线；有密码时下方露出 `20%` 暗壁纸与小锁头 `🔒`），持续往复滑动不误息屏，左滑不弹「添加微件」，长按不弹「自定义锁定屏幕」。
4. **锁屏下拉快捷设置、Bouncer、物理键盘与无损回退**：验证顶栏下拉纯黑 BB10 快捷设置、音乐控制条、`#1D1D1D`/`#00A8DF` 纯黑密码盘、物理键盘盲敲首字直通输入，以及关闭「BB10 UI 模式」后 100% 无损恢复原生锁屏。
