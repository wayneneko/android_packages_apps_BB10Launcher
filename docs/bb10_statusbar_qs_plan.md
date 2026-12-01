# BB10 风格状态栏、下拉快捷设置与全局 BB10 UI 开关实施方案

面向 Zinwa P26（1:1 方屏，LineageOS 24.0 / Android 17）新增一套 **100% 像素级复刻 BlackBerry 10 OS 10.3（Passport）** 的状态栏与下拉快捷设置菜单，并将现有的桌面切换升级为跨 `SystemUI`、`BB10Launcher`、`Launcher3` 与 `DeviceSettings` 双向联动的 **「BB10 UI 模式」整体开关**。当关闭该开关时，100% 无损回退至原生 LineageOS 24.0 状态栏、通知栏、快捷设置与 `Launcher3` 桌面。

---

## 1. 跨仓范围与核心设计决策

全部改动严格收敛于个人 Fork 仓库（不触碰未 Fork 的 `packages/apps/Settings` 或 `framework-minus-apex`，全部 4 个产物均位于 `system_ext` 分区支持极速热更）：

1. **`frameworks/base`（`p26-lab`）**：`SystemUI` 全局 `BB10UiModeRepository`、底边上滑 Peek 状态栏控制器与 Binder 服务、BB10 状态栏布局与 100% BB10 图标集、双行纯黑日期顶栏、纯黑 `87.5%` 屏高 `2×6` 分页两段式/一段式快捷设置面板、亮度行内手风琴滑块、有音乐播放时的紧凑媒体条及内置「编辑快捷设置」磁贴。
2. **`packages/apps/BB10Launcher`（`p26-lab`）**：「桌面设置」升级为「BB10 UI 模式」一键直切开关、底边 Flow/Peek 手势接入 `SystemUI` 状态栏双阶段联动、清理旧版重复绘制的第二行日期条。
3. **`packages/apps/Launcher3`（`p26-lab`）**：应用内底边 Peek 手势通过 `ISystemUiProxy` 实时驱动 `SystemUI` 电量转百分比与双行纯黑日期顶栏（含取消回应用后的 `~1.2s` 停留淡出）。
4. **`device/xelex/P26`（`p26-lab`）**：在 `DeviceSettings` 中新增「BB10 UI 模式」系统设置页（通过 `IA_SETTINGS` 动态注入「设置 → 显示」）。

### 关键交互规范
- **顶部下拉**：解锁状态下顶部任意位置单指下拉直接展开纯黑 BB10 快捷设置菜单（隐藏普通下拉通知卡片列表，通知由左侧 BlackBerry Hub 与底边 Peek 承接；完整保留顶部横幅弹窗 HUN 与锁屏通知）；当有活跃音乐/媒体播放时，在 BB10 快捷设置面板内动态展示紧凑媒体控制条（无媒体播放时完全隐藏）。
- **原生增删排序入口**：日期栏（如 `2月26日星期一`）右侧严格留白；在分页磁贴网格末尾固定提供一枚 **「编辑快捷设置」一段式磁贴**，点击即切入原生 Compose `EditMode` 进行磁贴增删与拖拽排序。
- **亮度磁贴设计**：无常驻顶部亮度条；`亮度` 作为 **Variant A 两段式分割磁贴** 位于分页网格内——点击左侧方形图标格在当前行正下方手风琴展开/收起跨双列行内水平滑块（左格亮起 `#2F2F2F` 底 + `#00A8DF` 蓝图标 + `2dp` 底边蓝条，下方行整体下移一格），点击右侧「亮度」文字格直达系统显示设置。
- **整体开关双向同步**：`BB10Launcher` 设置页与系统设置 `DeviceSettings` 均读写 `Settings.Secure` 键 `"bb10_ui_enabled"`，由持有 `MANAGE_ROLE_HOLDERS` 权限的 `SystemUI` 双向同步 `RoleManager.ROLE_HOME`（在系统默认主屏幕设置里手动切换桌面也会自动同步）。

---

## 2. 像素与色值规格（基于 Passport `1440×1440` 截图与视频逐帧采样）

| 区域 / 元素 | 规格细节 |
| :--- | :--- |
| **状态栏（静息态）** | 左起：横置电池（约 `19dp×9.5dp`，白框 `#E0E0E0` + 内留黑缝 + 纯白实心液位条，无百分比）→ 左簇系统图标（静音斜杠铃铛、蓝牙 `ᛒ` 未连浅灰 `#6E6E6E`/已连纯白、双斜带竖体 `N` NFC 徽标、闹钟、定位、旋转锁定、热点等）；正中：`下午8:00`（`下午` 约 `60%` 字高基线对齐，数字 `sans-serif-light`）；右起：Wi-Fi（3 同心弧 + 底圆点，开启未连暗灰 `#606060`/已连纯白）、无卡 SIM 框 / 移动网络 `4G`/`5G` + 4/5 级阶梯竖条、右上 45° 飞行模式图标；**零应用通知图标**。 |
| **状态栏（底边上滑态）** | **阶段 1（上滑越过阈值）**：左端横置电池图标原地替换为纯白数字 `81%`，自然右推相邻左簇图标，背景保持透明；<br>**阶段 2（Peek 停顿 `>=220ms` 或 Hub Peek）**：`StatusBarWindow` 视觉高度平滑展至 `2×statusBarHeight`（`providedInsets` 恒为 `1×statusBarHeight` 零重排），纯黑 `#000000` 背景，`81%` 正下方左对齐滑出 `M月d日EEEE`（如 `2月25日星期五`）；下拉取消回桌面或应用后保持 `~1.25s` 整体同步淡出；提交进入全屏 Hub 立即归零。 |
| **下拉面板容器** | 展开最大高度为屏高 **`87.5%`**（`0dp` 直角纯黑 `#000000`，零高斯模糊）；下部露出 `12.5%` 底层画面并覆盖 `rgba(0,0,0,0.55)` 纯暗幕；顶部留出真实状态栏高度 + 左对齐日期行（右侧留白）+ `1dp` `#404040` 分割线 + 居中分页圆点（`#FFFFFF` / `#585858`）+ 2 列 × 6 行水平分页网格 + 底部三横杠收起抓手（`#353535`）。 |
| **Variant A（两段式）** | 左侧方形图标格 + `3.5dp` 纯黑纵向分割缝 + 右侧文字格；关闭态全 `#1D1D1D` + `#FFFFFF` 图标与文字；开启态**仅左侧图标格**切为 `#2F2F2F` + `#00A8DF` 图标 + 底部 `2dp` `#00A8DF` 蓝条，右侧文字格保持 `#1D1D1D`（副标题 `#9A9A9A`）。点左格开关，点右格直达设置。 |
| **Variant B（一段式）** | 整块连续 `0dp` 直角矩形无纵向黑缝；开启态**整块全宽**切为 `#2F2F2F` + `#00A8DF` 图标 + 全宽底部 `2dp` `#00A8DF` 蓝条。 |
| **亮度行内滑块** | 跨双列纯黑背景水平滑块：激活轨 `#0092CC`、未激活轨 `#282828`、扁平正圆滑块 `#727272`，实时双向绑定 `BrightnessSliderViewModel`。 |

---

## 3. 快速上机验证命令

```bash
export USE_CCACHE=1
export CCACHE_EXEC="$HOME/.local/bin/ccache"
export JAVA_HOME="$HOME/.local/share/jdks/jdk-17"

.agents/skills/p26-build-sync/scripts/p26-fast-dev.sh push \
    SystemUI BB10Launcher Launcher3QuickStep DeviceSettings \
    -p system_ext --soft-reboot
```
