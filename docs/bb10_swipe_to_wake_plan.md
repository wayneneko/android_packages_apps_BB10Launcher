# BB10 熄屏底部上滑跟手掀帘偷看与唤醒解锁（Swipe-to-Wake & Live Curtain Peek）实施方案

## 目标背景与已锁定设计规格

面向 Zinwa P26（`1440×1440` 1:1 方屏 + 原装 BlackBerry Passport **In-Cell 显示触控一体化总成**：`panel-q30` + **Synaptics ClearPad S3320T** `0-0067` `passport_display.bin`，LineageOS 24.0 / Android 17），在严格遵守跨仓边界的前提下（仅修改个人 Fork 仓库 `kernel/xelex/mt6789`、`device/xelex/P26`、`frameworks/base` 并归档文档至 `packages/apps/BB10Launcher`，零污染 `device/xelex/mt6789-common` 等上游仓库），完整复刻 BlackBerry 10 OS 10.3 标志性的 **「熄屏底部边缘单指上滑唤醒 + 1:1 跟手掀帘偷看（Live Curtain Peek）与一气呵成上滑解锁」** 交互体验，并与 [bb10_lockscreen_plan.md](bb10_lockscreen_plan.md) 及 [bb10_statusbar_qs_plan.md](bb10_statusbar_qs_plan.md) 无缝融合：

1. **In-Cell 面板-触控硬件耦合解耦与超低功耗待机（真机 `202611000492` 实证架构）**：
   - **实机硬件耦合根因**：在物理 P26（`q30_v1_factory`）上，虽然外部触控供电（`GPIO 27 = 1`）、外部触控复位（`GPIO 152 = 1`）与深睡唤醒中断（`GPIO 9` / `EINT9`）在熄屏期间保持常通（实机对比全部 222 个 MT6789 GPIO `/proc/mtk_gpio/soc.pinctrl` 与全部 54 路 PMIC 稳压器 `/sys/class/regulator/regulator.*` 证实无任何外部 SoC 电源轨掉电），但原装 BlackBerry Passport `1440×1440` In-Cell 总成内部的触控 IC（`S3320T` `0-0067`）与显示驱动 IC（DDIC）存在**两处关键模组级硬件耦合**：
     1. **共用硬件复位（`GPIO 85`）**：`lcm_unprepare()` 拉低面板复位脚 `GPIO 85` 会同时将 DDIC 与 `S3320T` 钳位在硬件复位状态；
     2. **DDIC 内部触控供电轨（MIPI DCS `0x11` Sleep-Out vs `0x10` Sleep-In）**：向面板发送 MIPI DCS `0x10`（`mipi_dsi_dcs_enter_sleep_mode`）会直接关断 Passport 总成内部供给 `S3320T` 的电源轨（导致 `0-0067` I2C 访问返回 `transfer ACK error`）。
   - **已验证协同待机与免复位快速唤醒方案（`mtk_panel_ext.c` + `panel-q30-hd1440-lcm-dsi-vdo.c` + `synaptics_dsx_core.c`）**：
     - 当上滑唤醒激活（`mtk_panel_tch_is_gesture_active() == true`，即 `swipe_wakeup_enable == 1`）时，`lcm_unprepare()` 将背光彻底清零（`0x51 0x00` + `FB_BLANK_POWERDOWN`）、关闭 TE、下发 `0x28`（`set_display_off`），**跳过 `0x10`（`enter_sleep_mode`）并维持 `GPIO 85 = 1`（`lp_gesture_standby = true`）**；与此同时 MTK DSI 主机照常进入 ULPS / poweroff，MT6789 AP 零唤醒锁泄漏进入 `s2idle`/`mem` 深睡，而 `S3320T`（`0-0067`）稳定保持在 RMI4 自主硬件 Doze（`NORMAL_OPERATION | NO_SLEEP_OFF`）配合内核底部上滑几何状态机完成确定性手势识别。
     - 当从 `lp_gesture_standby` 唤醒（`lcm_prepare()` -> `lcm_panel_init(ctx, skip_hw_reset = true)`）时，**跳过 `reset_gpio`（`1 -> 0 -> 1`，`320 ms`）硬件复位脉冲**（若 DSI 初始化指令异常则自动回退完整硬件复位自愈）：既防止用户拇指仍在玻璃上按住/滑行时 `S3320T` 冷启动重校准触控电容基线，又将面板唤醒初始化耗时从 `~603 ms` 大幅缩短至 **`~260 ms`**！
     - 当「BB10 UI 模式」或「熄屏底部上滑唤醒」关闭（`swipe_wakeup_enable == 0`）时，`lcm_unprepare()` 执行完整的 `0x10` + `GPIO 85 = 0` 原生断电深睡（若在已熄屏状态下动态关闭，`lcm_tch_unprepared_reset` 亦立即拉低 `GPIO 85 = 0`）。
2. **原汁原味 BB10 熄屏跟手掀帘偷看（Live Curtain Peek：「熄屏上滑跟手掀帘偷看」）**：
   - **按电源键亮屏**：停留在静止的 BB10 锁屏帷幕（查看双行电量顶栏、`214u` 银白大时钟、左侧动态排序通知竖栏与红星 `*`、媒体控制条）。
   - **熄屏底边按住上滑偷看（Live Finger Handoff -> `1:1` 锚定底边跟手帷幕）**：
     - 用户拇指从熄屏底部 20% 边缘（`y >= 0.80H`，`>= 1151 px`）起滑仅 `~130 px`（`H / 11`，约 `9%` 屏高）即刻触发面板唤醒；
     - `synaptics_rmi4_resume()` 识别本轮为有效上滑唤醒（`handoff_live_swipe = true`），显式保持 **`ignore_touch = false`** 并置 `lp_handoff_hold = true` 暂缓上报 `125 ms`（规避 `SurfaceFlinger` `~73 ms` 首帧向 `InputDispatcher` 发布可触控 `NotificationShade` `WindowInfos` 前的空窗口丢帧竞争），在 `+125 ms`（仍早于 `leds-mtk` `200 ms` 开背光 `75 ms`）由 `lp_handoff_work` 排空 `F01` 中断并在手指静止按住玻璃偷看（`F12` 差值中断位为 `0`）时主动读取 `F12`/`F11` `data15`/`data1` 坐标寄存器，稳态向 `InputDispatcher` 补发当前拇指真实坐标的 `ACTION_DOWN`！
     - `BB10LockscreenViewController` 绝不在亮屏瞬间越过锁屏强跳黑屏密码盘或自动解锁，而是将接力到的在屏手指以屏幕底边（`anchorY = H = 1440 px`）为锚点无缝接入 `1:1` 跟手 BB10 锁屏帷幕（亮屏首帧帷幕即精准悬停在拇指正下方 `lift = (H - y) / denom`）：用户可自由上下拖动帷幕偷看锁屏通知/时钟或底层桌面；
     - **偷看回落 vs 继续上滑提交**：在偷看高度低于提交阈值（有安全锁 `< 34%`、无安全锁 `< 38%`）且未向上快速抛滑时松手，帷幕平顺回落至静止 **BB10 锁屏**（`animateCurtainReset`）；继续向上拉高跨过阈值（有安全锁 `>= 34%`、无安全锁 `>= 38%`，或向上快速抛滑且高度 `>= 20%`）松手，帷幕顺势上掀至 `100%` 进入已聚焦的 **BB10 纯黑密码盘（Primary Bouncer）** 或直达 **BB10 桌面 / 前台应用**！（亮屏态日常锁屏上滑仍保持原有轻快阈值：有锁 `16%` / 无锁 `22%` 不变。）
   - **熄屏快速轻拂早抬手回退（Peek Hint Bounce）**：若用户快速轻拂并在触控接力前已提前松开手指（经 `230 ms` `SWIPE_WAKE_TOUCH_HANDOFF_GRACE_MS` 触控接力宽限窗确认无在屏手指），屏幕唤醒后稳停在 **BB10 锁屏** 并对齐背光开启时刻播放一次灵动的 **`0 -> 18% -> 0`（`340 ms` 正弦半波）BB10 掀帘回弹提示动效**（`animatePeekHintFromSwipeWake()`），绝不误跳密码盘或误解锁（同时保留 `1400 ms` `swipeWakeAdoptWindowUntilUptimeMs` 兜底窗口，极端高负载下即使 `ACTION_DOWN` 晚至回弹动效启动后到达，亦立即取消回弹并 `1:1` 交还给实时手指）。
3. **严格跟随 BB10 UI 模式（原生支持 Direct Boot 开机未解锁态）**：
   - 内核 `swipe_wakeup_enable` 节点有效激活条件严格绑定为 `(bb10_ui_enabled == 1) && (bb10_swipe_to_wake != 0)`（子开关 `bb10_swipe_to_wake` 默认开启 `1`，置于 `设置 -> 显示 -> BB10 UI 模式` 面板内随主开关联动置灰/启用）。
   - 由 `system_server`（`PhoneWindowManager`）监听 `UserHandle.USER_ALL` 的上述 `Settings.Secure` 键值并异步同步至确定性 sysfs 节点 `/sys/devices/platform/soc/11e00000.i2c/i2c-0/0-0067/swipe_wakeup_enable`：**冷启动首次解锁前（Direct Boot）即刻生效**；一旦关闭「BB10 UI 模式」（或关闭子开关），内核节点立即自动置 `0`，恢复 `SENSOR_SLEEP` + 关中断 + 面板 `0x10` & `GPIO 85 = 0` 的零额外功耗深睡。
4. **零待机耗电的按需瞬时距离传感器防误触（已锁定：默认开启）**：
   - 启用 LineageOS 原生 `config_proximityCheckOnWake` + `PowerManager.wakeUpWithProximityCheck()`：**熄屏待机期间距离传感器 100% 断电关闭（`0.00 mA` 零待机损耗）**，仅在内核判定有效底部上滑并上报唤醒键瞬间通电采样一次（典型耗时 `20~50 ms`，超时上限 `250 ms`），采样结束立即关闭传感器；若检测到口袋或桌面倒扣遮挡（`NEAR`），直接放弃唤醒亮屏，`SystemUI` 侧挂起的唤醒标记超时自动作废，杜绝误亮屏与误触。

> [!IMPORTANT]
> **跨仓收敛与上游零污染保证**
> 全部代码变更严格限定在 `kernel/xelex/mt6789`、`device/xelex/P26`、`frameworks/base` 与本文档所在的 `packages/apps/BB10Launcher` 四个自有仓库（`p26-lab` 分支），不触碰 `device/xelex/mt6789-common`、`packages/apps/Launcher3` 等上游跟踪仓库，亦不修改公开 `Settings` API 或公开 `.aidl` 接口。

---

## 1. 硬件耦合拓扑、待机功耗预算与唤醒时序协同

### 1.1 P26 Passport In-Cell 显示触控硬件拓扑与耦合关系

Zinwa P26（`q30_v1_factory`）采用原装 BlackBerry Passport `1440×1440` In-Cell 显示触控总成接入 MT6789 平台，其外部管脚与模组内部电源/复位耦合关系如下：

| 硬件子系统 | 控制器 / 固件 / 驱动 | 总线与设备节点 | 关键管脚与模组级电源/复位耦合行为 |
| :--- | :--- | :--- | :--- |
| **In-Cell 触控 IC** | Synaptics ClearPad **S3320T**<br>固件：`passport_display.bin`（DS5 R2.5.1, RMI4 v4.0）<br>驱动：`mtk_touchscreen_hodafonehw` (`synaptics_dsx`) | I2C0 `@ 0x67`<br>`/sys/devices/platform/soc/11e00000.i2c/i2c-0/0-0067`<br>`input_dev->name = "touch_display"` | • **外部供电/复位脚**：`GPIO 27 = 1`、`GPIO 152 = 1`（熄屏期间常高，不随屏幕关闭翻转）<br>• **深睡唤醒中断**：`GPIO 9`（`EINT9`，`IRQF_TRIGGER_FALLING`，支持 `enable_irq_wake` 从 `s2idle`/`mem` 深睡唤醒 AP）<br>• **模组级耦合依赖**：受控于面板共享复位 `GPIO 85` 以及面板 DDIC 内部供电轨（MIPI DCS `0x11` 开启、`0x10` 关断） |
| **Q30 方屏面板与背光** | `1440×1440` In-Cell DSI 面板 (`panel-q30-hd1440-lcm-dsi-vdo`) + `mtk_panel_ext` + `leds-mtk` 背光驱动 | `mtk_disp_notifier` 亮灭屏通知链 + `mtk_panel_ext` 跨模块手势协同接口 | • **总成共用复位（`GPIO 85`）**：拉低 `GPIO 85` 会同时硬件复位 DDIC 与 `S3320T`<br>• **手势待机态（`lp_gesture_standby = true`）**：关背光（`0x51 0x00` + `FB_BLANK_POWERDOWN`）+ 关 TE + `0x28` Display Off，**跳过 `0x10` 并保持 `GPIO 85 = 1`**（MTK DSI 仍进入 ULPS/poweroff）<br>• **常规深睡态（`swipe_wakeup_enable == 0`）**：执行 `0x10`（`150 ms`）+ `GPIO 85 = 0` 完整断电 |

### 1.2 熄屏待机功耗精细拆解（Standby Power Consumption Analysis）

开启「熄屏底部上滑唤醒」（`swipe_wakeup_enable == 1`）时的各子系统熄屏待机电流增量拆解如下（基于 P26 `4000 mAh` 电池标定）：

| 子系统模块 | 熄屏手势待机硬件状态 | 额外待机电流开销 | 说明 |
| :--- | :--- | :---: | :--- |
| **MT6789 AP + DSI PHY + 距离传感器** | DSI 主机进入 `ULPS` + `poweroff`；AP 无唤醒锁泄漏正常进入 `s2idle`/`mem` 深睡；距离传感器仅在唤醒瞬间按需单次采样 | **`0.00 mA`** | 主控、高速 MIPI 链路与光学防误触均无任何常驻功耗开销 |
| **Synaptics S3320T 触控 IC (`0-0067`)** | RMI4 `NORMAL_OPERATION \| NO_SLEEP_OFF \| CONFIGURED` 自主硬件慢扫 Doze（无触碰慢扫，触碰瞬间切全速拉低 `EINT9`） | **`~0.8–1.5 mA`** | Synaptics ClearPad S3320T 原生硬件低功耗扫描 |
| **Passport `1440×1440` In-Cell DDIC (`panel-q30`)** | 跳过 `0x10`（维持 `0x11` Sleep-Out 内部模拟/数字偏置轨以向 In-Cell `S3320T` 供电），同时执行 `0x28` Display-Off + `0x51 0x00` 背光归零 + 关 TE + `GPIO 85 = 1` | **`~5–10 mA`** | 占待机增量大头（因 Passport In-Cell 模组内部将 `S3320T` 电源耦合在 DDIC `0x11` 域下） |
| **整机熄屏待机总增量合计** | 上述三项叠加（关闭开关时立即回落至 **`0.00 mA`**） | **`~6–11 mA`**<br>（典型值 **`~8 mA`**） | 折合 P26 `4000 mAh` 电池：<br>• **每小时约 `~0.15%–0.28% / h`**<br>• **8 小时夜间待机约 `~1.2%–2.2%`**<br>• **24 小时纯待机约 `~3.6%–6.5%`** |

> [!TIP]
> 当用户在「设置 -> 显示 -> BB10 UI 模式」中关闭「熄屏底部上滑唤醒」（或关闭 BB10 UI 模式主开关）时，驱动立即将 `S3320T` 切入 `SENSOR_SLEEP`、释放中断并通知 `panel-q30` 执行 `0x10` + `GPIO 85 = 0`，上述 `~6–11 mA` 待机增量即刻归零（**`0.00 mA`**）。

### 1.3 免硬件复位快速唤醒（`~260 ms` + `200 ms` = `~460 ms`）与跟手掀帘时序协同

1. **跳过唤醒期 `GPIO 85` 硬复位（面板唤醒耗时 `~603 ms` -> `~260 ms`）**：
   - 当从 `lp_gesture_standby` 唤醒时，DDIC 与 `S3320T` 均未掉电复位，`lcm_prepare()` 调用 `lcm_panel_init(ctx, skip_hw_reset = true)` 直接下发标准 DCS 初始化序列（`0x53..0x35`、`0x11`、`0x29`），省去 `320 ms` 复位脉冲（若 DSI 传输报错则自动回退 `lcm_panel_init(ctx, false)` 硬复位兜底）。
   - **双重收益**：一是彻底避免用户拇指仍在玻璃上按住偷看时 `GPIO 85` 脉冲触发 `S3320T` 重启与电容基线异常重校准；二是将 `lcm_prepare` 从 `~603 ms` 压缩至 **`~260 ms`**，配合 `leds-mtk.c` 中消除首帧雪花屏的 `WAKEUP_BACKLIGHT_DELAY_MS = 200 ms`，使面板点亮总物理窗口缩短至约 **`~460 ms`**。
2. **底边起滑 `~130 px` 即刻唤醒 + 在屏手指无缝接力**：
   - 内核手势状态机在单指从底边 20%（`y >= 1151 px`）起滑、向上净位移刚达到 `sensor_max_y / 11`（`BB10_SWIPE_MIN_DY_DIV = 11`，`0..1439` 下约 `130 px` / `~9% H`）的瞬间即发出单次 `KEY_BB10_SWIPE_WAKE` 脉冲唤醒 AP 与 DSI 面板；
   - `~260 ms` 后 `lcm_prepare()` / `lcm_enable()` 完成、背光尚处于 `200 ms` 遮蔽期内时，`synaptics_rmi4_resume()` 以 `ignore_touch = false` + `lp_handoff_hold = true` 唤醒触控并在 **`+125 ms`**（跨越 `SurfaceFlinger` `~73 ms` `WindowInfos` 发布且早于 `+200 ms` 背光开启 **`75 ms`**）由 `lp_handoff_work` 补报静止/移动拇指的 `ACTION_DOWN`；`BB10LockscreenViewController` 立即以底边 `anchorY = 1440 px` 接管触控并将帷幕抬升至拇指当前位置，实现**零 `InputDispatcher` 丢帧且背光亮起第 1 帧帷幕便已精确粘附在拇指下方**的纯正 BB10 掀帘手感。

---

## 2. S3320T 低功耗手势识别、在屏手指接力与跨层时序架构

### 2.1 S3320T RMI4 自主硬件 Doze、底部上滑状态机与在屏手指接力（Live Finger Handoff）

1. **RMI4 自主硬件 Doze 模式与面板联动状态机**：
   - `synaptics_rmi4_suspend()` 调用 `synaptics_rmi4_set_panel_gesture_keep_reset(true, false)` 通知面板保留 `GPIO 85 = 1` 且跳过 `0x10`，同时向 `F01_RMI_CTRL00` 写入 `NORMAL_OPERATION | NO_SLEEP_OFF | CONFIGURED`，使 `S3320T` 在无触碰时自动处于低功耗慢扫 Doze（`~0.8–1.5 mA`），手指触碰屏幕瞬间自动切回全速扫描并拉低 `GPIO 9`（`ATTN`）唤醒 AP。
   - 若用户在面板已处于 `0x10` + `reset_low` 常规深睡期间将 `swipe_wakeup_enable` 从 `0` 改为 `1`，`lcm_tch_unprepared_reset()` 返回 `-EAGAIN`，触控驱动保持 `swipe_wakeup_enable = true`（`lp_gesture_active = false`）并顺延至下一次亮灭屏周期生效。
2. **熄屏期触控隔离与亮屏「在屏手指实时接力 vs 误触抑制」精准分流**：
   - 在 `rmi4_data->suspend` 期间，`synaptics_rmi4_f12_abs_report()`（及 `f11_abs_report`）**100% 拦截所有常规 `ABS_MT_*`、`BTN_TOUCH`、`BTN_TOOL_FINGER` 上报**；若熄屏瞬间屏幕已有残留按压手指（`had_active_fingers`），本轮触碰直接标记 `gesture_invalid = true` 直至全部抬起。
   - 亮屏 `synaptics_rmi4_resume()` 时，先临时屏蔽 IRQ 并 `flush_work(&irq_work)` 消除并发竞争，随后按唤醒来源精准分流：
     - **有效上滑唤醒接力（`handoff_live_swipe == true`）**：显式置 **`rmi4_data->ignore_touch = false`** 与 **`rmi4_data->lp_handoff_hold = true`**（`lp_handoff_had_finger = had_finger_down`），正常恢复 `EINT9` 清中断但不发出过早边沿，并调度 `BB10_SWIPE_HANDOFF_DELAY_MS = 125` 的 `lp_handoff_work`！在 `+125 ms`（`SurfaceFlinger` 已于 `~73–85 ms` 向 `InputDispatcher` 发布可触控 `NotificationShade`，且早于 `leds-mtk` `+200 ms` 开背光 `75 ms`）时，`lp_handoff_work` 解除 `lp_handoff_hold` 并执行 `synaptics_rmi4_sensor_report()`；若此时用户拇指正**静止停留在玻璃上掀帘偷看**（`F01` 中 `F12` 差值中断位为 `0`，故 `!fingers_on_2d && had_finger`），驱动主动遍历 `support_fn_list` 对 `SYNAPTICS_RMI4_F12` / `F11` 调用一次 `synaptics_rmi4_report_touch()` 直接读取 `data15`/`data1` 寄存器，确保即使拇指纹丝不动也能稳态向 `InputDispatcher` 发出真实坐标的 `ACTION_DOWN`！
     - **非手势外部唤醒防误触（`!handoff_live_swipe && lp_gesture_active && had_finger_down`）**：例如手掌贴屏或中上部误触期间按下实体电源键亮屏，置 `rmi4_data->ignore_touch = true` 直至手指全部抬起，彻底杜绝电源键唤醒时的贴屏误点。
3. **底部上滑几何状态机（`synaptics_dsx_core.c` 实装参数，`0..1439` 屏幕坐标系）**：
   - **单指、固定槽位与防手掌误触**：一旦检测到 `F12_PALM_STATUS`、多目标（`any_objects > 1`、`active_fingers != 1`）或槽位跳变（`active_slot != gesture_slot`），立即置 `gesture_invalid = true` 直至手指全部抬起；
   - **底部起滑热区（`BB10_SWIPE_START_Y_PCT = 80`）**：落指起点必须位于屏幕底部 20% 边缘区域，即 `y >= (sensor_max_y * 80) / 100`（`0..1439` 下 `y >= 1151 px`），更贴合 BB10 下沿掀帘手势并进一步收敛中下部误触；
   - **回退容差与时限约束**：向下折返不得超过 `BB10_SWIPE_MAX_DOWN_DIV = 25`（`sensor_max_y / 25`，约 `<= 57 px`），从落指至触发唤醒的起滑时长不得超过 `BB10_SWIPE_MAX_DURATION_MS = 850`（`850 ms`；触发后按住偷看时长不受限）；
   - **灵敏触发位移与竖直斜率约束**：向上净位移 `dy = gesture_down_y - y >= sensor_max_y / BB10_SWIPE_MIN_DY_DIV`（`BB10_SWIPE_MIN_DY_DIV = 11`，约 `>= 130 px`，约 `9% H`），且满足 `(dy * 5) >= (dx * 6)`（竖直偏角 `< ~39.8°`）；
   - **单次脉冲锁存**：条件满足瞬间调用 `pm_wakeup_event(client_dev, 2000)`，上报一次完整 `KEY_BB10_SWIPE_WAKE`（`297`）按下与抬起同步序列，并置位 `gesture_triggered = true` 与 `gesture_wake_sent = true`。

### 2.2 串行化 `ATTN` 排空、RMI4 页缓存刷新与深睡 I2C PM 屏障

1. **串行化 `synaptics_rmi4_drain_attn()` 防止下降沿 `EINT9` 锁死**：`synaptics_rmi4_irq_work()` 最多循环 32 次调用 `synaptics_rmi4_sensor_report()` 直至 `irq_gpio` 恢复高电平；`synaptics_rmi4_drain_attn()` 在 `rmi4_irq_mutex` 保护下安全排空挂起中断。
2. **RMI4 页选择缓存强制刷新（`current_page = MASK_8BIT`）**：在 `resume`、`reinit_device` 及 `reset_device` 中无条件重置 `current_page = MASK_8BIT`。
3. **深睡唤醒 I2C PM Resume 完成度屏障（Completion Barrier）**：`synaptics_dsx_i2c.c` 注册 `SIMPLE_DEV_PM_OPS` 维护 `pm_suspended` 与 `pm_resume_cmpl`，确保 `EINT9` 深睡唤醒早于 `11e00000.i2c` PM 恢复时等待总线就绪，100% 零 `-EIO`。

### 2.3 全链路交互时序图（Live Curtain Peek & Early-Lift Bounce）

```mermaid
sequenceDiagram
    participant Finger as "用户拇指 (底边上滑/按住偷看)"
    participant TP as "Passport In-Cell (panel-q30 + S3320T 0-0067)"
    participant Kernel as "synaptics_dsx + mtk_panel_ext"
    participant PWM as "PhoneWindowManager / PMS"
    participant Prox as "距离传感器 (按需瞬时采样)"
    participant SysUI as "BB10LockscreenViewController"

    Note over TP,SysUI: 熄屏待机 (~6-11mA, 典型 ~8mA)：关背光 + 0x28 Display Off，跳过 0x10 且保持 GPIO 85=1；AP 深睡，S3320T RMI4 Doze
    Finger->>TP: 从屏幕底边 20% (y >= 0.80H, >=1151px) 单指上滑 (dy >= H/11, ~130px)
    TP->>Kernel: 拉低 GPIO 9 (EINT9 唤醒 MT6789 AP)
    Kernel->>Kernel: 等待 pm_resume_cmpl + 几何校验通过 (锁存 gesture_triggered & gesture_wake_sent)
    Kernel->>PWM: 上报 KEY_BB10_SWIPE_WAKE (scancode 297 -> SYSTEM_NAVIGATION_UP, WAKE)
    PWM->>SysUI: sendSystemKeyToStatusBarAsync -> onScreenOffSwipeWakeRequested() (TTL 1800ms)
    PWM->>PMS: wakeUpWithProximityCheck(WAKE_REASON_GESTURE)
    PMS->>Prox: 瞬时通电采样一次 (~20-50ms) 后立即断电关闭 (常驻 0.00mA)
    alt 口袋或桌面倒扣遮挡 (NEAR)
        Prox-->>PMS: 判定遮挡 -> 放弃亮屏唤醒
        Note over SysUI: 保持熄屏，pendingSwipeWakeUptimeMs 满 1800ms 自动作废
    else 正常手持无遮挡 (FAR)
        Prox-->>PMS: 无遮挡 -> lcm_prepare 免复位唤醒 (~260ms) + 200ms 防雪花背光延迟
        Kernel->>Kernel: synaptics_rmi4_resume(): handoff_live_swipe=1 -> ignore_touch=false, lp_handoff_hold=true (+125ms lp_handoff_work)
        alt 拇指仍在玻璃上按住/拖动 (含静止偷看)
            Kernel->>SysUI: +125ms (SurfaceFlinger ~73ms 发布 WindowInfos 后) sensor_report + F12 静止补报 -> ACTION_DOWN/MOVE
            SysUI->>SysUI: 拦截全屏高度触控 (防误入顶栏 QS)，以底边 anchorY=H 立即 1:1 抬起帷幕至拇指下方
            Note over Finger,SysUI: 背光点亮首帧 (+200ms) 即呈现跟手掀帘偷看 (有锁露暗化壁纸+小锁 / 无锁露实时桌面)
            alt 偷看后低位松手 (有锁 <34% / 无锁 <38% 且无上抛)
                Finger->>SysUI: ACTION_UP (低位释放)
                SysUI->>SysUI: animateCurtainReset() -> 帷幕平顺回落，停留在静止 BB10 锁屏
            else 继续上拉跨过阈值 (有锁 >=34% / 无锁 >=38% 或上抛 >=20%)
                Finger->>SysUI: ACTION_UP (高位释放或向上抛滑)
                SysUI->>SysUI: 帷幕顺势掀至 100% -> 聚焦 BB10 纯黑密码盘 (有锁) / 完成解锁进桌面 (无锁)
            end
        else 快速轻拂且已提前松手 (230ms 宽限窗无触控)
            SysUI->>SysUI: swipeWakePeekHintRunnable -> 对齐背光播放 340ms (0 -> 18% -> 0) 掀帘回弹提示并停留在 BB10 锁屏
        end
    end
```

---

## 3. 核心参数与跨层契约规格汇总

| 层级 / 维度 | 契约键名 / 路径 / 常量 | 已验证锁定规格说明 |
| :--- | :--- | :--- |
| **面板手势待机协同** | `mtk_panel_tch_is_gesture_active()`<br>`mtk_panel_tch_set_gesture_active()`<br>`ctx->lp_gesture_standby` | 激活时 `lcm_unprepare()` 发送 `0x51 0x00` + `tear_off` + `0x28`，跳过 `0x10` 并保持 `GPIO 85 = 1`；唤醒时 `lcm_prepare()` 跳过 `320 ms` 硬复位（`~603 ms` -> **`~260 ms`**）；总待机增量 **`~6–11 mA`**（典型 `~8 mA`），关闭时归零 **`0.00 mA`**。 |
| **内核上滑几何与接力** | `BB10_SWIPE_START_Y_PCT = 80`<br>`BB10_SWIPE_MIN_DY_DIV = 11`<br>`BB10_SWIPE_MAX_DOWN_DIV = 25`<br>`BB10_SWIPE_MAX_DURATION_MS = 850`<br>`BB10_SWIPE_HANDOFF_DELAY_MS = 125` | `0..1439` 屏幕坐标系：底部 20% 起滑（`y >= 1151 px`），向上净位移 `dy >= ~130 px`（`~9% H`）即刻唤醒；`resume` 时对有效上滑置 `ignore_touch = false` + `lp_handoff_hold = true`，延迟 `125 ms`（跨越 `SurfaceFlinger` `~73 ms` 首帧 `WindowInfos` 发布且早于 `+200 ms` 背光开启）由 `lp_handoff_work` 发出移动/静止拇指 `ACTION_DOWN`，仅对非手势外部唤醒残留触碰置 `ignore_touch = true`。 |
| **内核唤醒键码与映射** | `KEY_BB10_SWIPE_WAKE = 297`<br>`vendor/usr/keylayout/touch_display.kl` | `key 297 SYSTEM_NAVIGATION_UP WAKE`（适配 Android 17 `WAKE` 规范），每轮熄屏至多发送一次脉冲。 |
| **确定性 Sysfs 与联动** | `/sys/devices/platform/soc/11e00000.i2c/i2c-0/0-0067/swipe_wakeup_enable` | `0660`（`system:system`，`u:object_r:sysfs_touch_display:s0`）；有效条件 `(bb10_ui_enabled == 1) && (bb10_swipe_to_wake != 0)`，原生支持 Direct Boot。 |
| **距离防误触策略** | `config_proximityCheckOnWake = true`<br>`config_proximityCheckOnWakeEnabledByDefault = true` | 熄屏常驻功耗 **`0.00 mA`**；仅在唤醒瞬间单次采样，口袋/倒扣遮挡（`NEAR`）直接拦截亮屏。 |
| **SystemUI 掀帘偷看与提交** | `SWIPE_WAKE_TOUCH_HANDOFF_GRACE_MS = 230L`<br>`SWIPE_WAKE_ADOPT_WINDOW_MS = 1400L`<br>`SWIPE_WAKE_SECURE_COMMIT_FRACTION = 0.34f`<br>`SWIPE_WAKE_UNSECURED_COMMIT_FRACTION = 0.38f`<br>`SWIPE_WAKE_FLING_MIN_FRACTION = 0.20f`<br>`SWIPE_WAKE_PEEK_HINT_MAX_FRACTION = 0.18f`<br>`SWIPE_WAKE_PEEK_HINT_DURATION_MS = 340L` | • **在屏手指接力**：`anchorY = H` 底边锚定 `1:1` 跟手掀帘（`isSwipeWakeTouchAdoptableNow()` 屏蔽顶栏 QS 误拦截并在极端负载晚到触控时自动打断回弹提示无缝接管）；低于 `34%`（有锁）/ `38%`（无锁）松手回落静止 BB10 锁屏，高于阈值或上抛 `>= 20%` 提交至 Bouncer / 解锁。<br>• **早抬手轻拂回退**：`230 ms` 无触控接力时停留在 BB10 锁屏并播放 `0 -> 18% -> 0`（`340 ms`）掀帘回弹提示。<br>• **常规亮屏锁屏**：保持原有 `16%`（有锁）/ `22%`（无锁）提交阈值不变。 |

---

## 4. 跨仓模块实现清单

### 4.1 `kernel/xelex/mt6789` — In-Cell 面板手势待机协同、S3320T 底部上滑与在屏手指接力

#### [MODIFY] `kernel/xelex/mt6789/drivers/gpu/drm/mediatek/mediatek_v2/mtk_panel_ext.h` & `mtk_panel_ext.c`
- 新增 `panel_tch_unprepared_rst` 回调原型及导出接口 `mtk_panel_tch_unprepared_rst_reg()`、`mtk_panel_tch_is_gesture_active()`、`mtk_panel_tch_set_gesture_active(bool active, bool update_unprepared_rst)`，在 `panel_ext_lock` 保护下安全桥接 `synaptics_dsx` 触控驱动与 `panel-q30` 面板驱动的手势待机状态。

#### [MODIFY] `kernel/xelex/mt6789/drivers/gpu/drm/mediatek/mediatek_v2/mtk_dsi.c`、`mtk_drm_crtc.{h,c}`、`mtk_panel_ext.{h,c}` & `drivers/gpu/drm/panel/panel-q30-hd1440-lcm-dsi-vdo.c`
- 在 `lcm_unprepare()` 中当 `mtk_panel_tch_is_gesture_active()` 为真时跳过 MIPI DCS `0x10` 并维持 `GPIO 85 = 1`（`lp_gesture_standby = true`），保持 Passport In-Cell 总成内部供给 `S3320T` 的电源轨不断电；在 `lcm_prepare()` 从 `lp_gesture_standby` 唤醒时跳过 `reset_gpio`（`320 ms`）硬件复位脉冲，保护在屏手指触控基线并将 `lcm_prepare` 压缩至 `~225–260 ms`。
- **熄屏双向零闪烁电源门控（`0.00 mA` 深度断电 ⇄ 暗屏 LP 静默重武装）**：
  1. 熄屏态下发 `!active`（口袋/扣放遮挡或平放静止超时）时，`lcm_tch_unprepared_reset(panel, 0)` 直接拉低 `GPIO 85 = 0`（`reset_low = true`），立即切断 Passport DDIC 振荡器、`VSP/VSN` 电荷泵及 `S3320T` 内部电源轨至 **`0.00 mA`**；
  2. 熄屏态从深度断电恢复（离开口袋/翻转朝上或拿起/倾斜手机）时，`mtk_dsi_panel_dark_lp_wake()` 按 `priv->commit.lock -> mtk_crtc->lock` 严格锁序（零反向 `.ko` 依赖、零死锁）短暂开启 `wk_lock` + `MMSYS top_clk` + `mtk_preconfig_dsi_enable()`（纯 LP Command 模式，不启动 VDO 视频流、不动 `backlight`），调用 `lcm_tch_dark_lp_init()` 释放 `GPIO 85` 并仅下发 `0x51 0x00` + `0x34` + `0x11`（Sleep-Out）+ `125 ms` + `0x28`（Display-Off，**绝不下发 `0x29` Display-On**），随后立即归还 DSI ULPS 与 `top_clk`（总耗时 `~263 ms`，屏幕全程 `0 nit` 纯黑无闪烁）。

#### [MODIFY] `kernel/xelex/mt6789/drivers/input/touchscreen/mtk_touchscreen_hodafonehw/synaptics_dsx/synaptics_dsx_core.h`、`synaptics_dsx_i2c.c` & `synaptics_dsx_core.c`
- 定义 `KEY_BB10_SWIPE_WAKE = 297`、主开关 `swipe_wakeup_enable` 与运行时省电门控 `swipe_standby_active` 双 sysfs 节点（有效态 `effective = swipe_wakeup_enable && swipe_standby_active`，由最外层 `standby_ctrl_mutex` 串行化，暗屏重武装时自动重初始化 `S3320T` 进入 RMI4 Doze 并恢复 `enable_irq_wake`）、Linux PM I2C 恢复屏障（`pm_resume_cmpl`）及串行化 `synaptics_rmi4_drain_attn()`。
- 收紧并提速底部上滑几何状态机常量：`BB10_SWIPE_START_Y_PCT = 80`（底部 20%，`y >= 1151 px`）、`BB10_SWIPE_MIN_DY_DIV = 11`（`~130 px` 即刻唤醒）。
- 在 `synaptics_rmi4_resume()` 与 `synaptics_rmi4_lp_handoff_work()` 中实现**防空窗口丢帧的在屏手指无缝接力**：捕获 `handoff_live_swipe` 与 `had_finger_down`，对有效上滑显式置 `ignore_touch = false` 与 `lp_handoff_hold = true`，延迟 `BB10_SWIPE_HANDOFF_DELAY_MS = 125`（待 `SurfaceFlinger` `~73 ms` 首帧填充 `InputDispatcher` `WindowInfos` 后、且早于 `leds-mtk` `200 ms` 开背光前）调用 `synaptics_rmi4_sensor_report()` 并在静止按住偷看（`!fingers_on_2d && had_finger`）时主动调用 `SYNAPTICS_RMI4_F12` / `F11` 的 `synaptics_rmi4_report_touch()` 补发真实坐标 `ACTION_DOWN`，同时在 `Synaptic resume complete` 与 `BB10 live swipe handoff emitted` 日志中输出接力状态便于实机核验。

---

### 4.2 `device/xelex/P26` — Keylayout、Init 权限、SEPolicy、防误触 Overlay 与设置面板

#### [NEW] `device/xelex/P26/configs/keylayout/touch_display.kl` & `device/xelex/P26/configs/init/init.p26.rc`
- `touch_display.kl`：`key 297 SYSTEM_NAVIGATION_UP WAKE`；`init.p26.rc`：对 `/sys/devices/platform/soc/11e00000.i2c/i2c-0/0-0067/{swipe_wakeup_enable,swipe_standby_active}` 设置 `system:system` `0660`。

#### [MODIFY] `device/xelex/P26/sepolicy/vendor/`、`resource-overlay/LineageSDKResDevice/` & `devicesettings/`
- 配置 `sysfs_touch_display` SELinux 域（含 `swipe_wakeup_enable` 与 `swipe_standby_active`）与访问授权；启用 `config_proximityCheckOnWake`；在「BB10 UI 模式」设置面板内提供联动子开关 `bb10_swipe_to_wake`（「熄屏底部上滑唤醒」）及 **5 档省电策略选择器 `bb10_swipe_wake_power_mode`**（默认 **`0` = 仅口袋与遮挡断电（平放常驻，推荐）**，彻底消除 MT6789 SCP 无微动加速度唤醒传感器导致的桌面平放/小角度 `< 35°` 唤醒盲区，同时在入袋/遮挡/倒扣时保持 `0.00 mA`；可选 `300` 秒 / `900` 秒 / `120` 秒静止深度断电及 `-1` 始终就绪，并通过 `bb10_swipe_wake_power_mode_migrated_v2` 对历史默认 `300` 执行一次性无损迁移）。

---

### 4.3 `frameworks/base` — Direct Boot 节点同步、SCP 双级智能断电状态机、在屏触控接力掀帘偷看

#### [MODIFY] `frameworks/base/packages/SystemUI/src/com/android/systemui/bb10/BB10Constants.kt` & `frameworks/base/services/core/java/com/android/server/policy/PhoneWindowManager.java`
- 全生命周期异步同步 `swipe_wakeup_enable` 与 `swipe_standby_active` sysfs 节点（在传感器回调/防抖与 `IoThread` 写入事务之间全程无缝桥接 `BB10SwipeSensorEval` 与 `3000 ms` `BB10SwipeStandbyIo` 唤醒锁，并对 `swipe_standby_active=1` 做读回闭环校验与最多 3 次自动重试；静止与深睡期间 **AP 0 Wakelock**）。
- **MT6789 SCP 协处理器双级智能省电与光学防锁死状态机**（默认 `0`「仅口袋与遮挡断电」下：口袋/包内/倒扣 **`0.00 mA`**，桌面平放全时零盲区待命仅 **`~0.15%–0.20%/h`**）：
  1. **`LP_ACTIVE`（桌面平放常驻 / 锁屏活跃待命）**：`swipe_standby_active = 1`，注册唤醒型距离传感器 `hx32062se_ps`（仅当用户手动选择 `modeSec > 0` 时设定 `ELAPSED_REALTIME_WAKEUP` 静止超时闹钟）；针对 `tyhx hx32062se_ps` 长时通电（如 `> 20 min`）温漂越过 `ps_threshold_high` 误报 `0.00 (NEAR)` 且滞回不归零的问题，对锁屏满 `15 s` 后的 `NEAR`（经 `800 ms` 防抖后）在拉低 `GPIO 85` 前先执行一次 `unregister -> register`（触发 SCP `ps_autoadj` 重校准开阔环境底噪，`300 ms` 验证窗）：若属无遮挡温漂则直接清零恢复并继续保持 `LP_ACTIVE`（`GPIO 85` 全程不掉电），若确系真实遮挡（`ps_raw_data > max`）则在 `< 300 ms` 内重报 `NEAR` 正常切入 `POCKET_DEEP_SLEEP`；
  2. **`POCKET_DEEP_SLEEP`（口袋/皮套/扣放立即 `0.00 mA` + 拿起防锁死自愈）**：确认遮挡后立即写 `swipe_standby_active = 0` 断电（撤除计步/大幅运动传感器，走路不误唤醒），同时挂载超低功耗 SCP 唤醒型 `TYPE_TILT_DETECTOR (22)` 与 `TYPE_WAKE_GESTURE (23)`：正常掏兜/翻正时由 `hx32062se_ps` `FAR` 立即触发暗屏静默重武装（`0 ms` 等待）；即使口袋内温差导致 `hx32062se_ps` 锁死在 `NEAR` 滞回区，掏兜/拿起时的倾斜手势亦立即触发 `300 ms` 距离传感器断电重校准验证（已离开口袋则立即恢复 `LP_ACTIVE`，仍在袋内晃动则维持 `POCKET_DEEP_SLEEP` `0 mA` 并带 `1.5 s` 冷却防抖）；
  3. **`STATIONARY_DEEP_SLEEP`（可选 `120s/300s/900s` 静止超时 `0.00 mA`）**：无遮挡静止满设定时长后写 `swipe_standby_active = 0` 断电，保留 `hx32062se_ps`（同步启用 `800 ms` `NEAR` 防抖与长时温漂重校准校验）并挂载 `tilt`、`significant_motion`、`wake_gesture`、`step_detector_wakeup` 四路运动唤醒传感器，兼顾极致省电与运动预唤醒。
- 在 `interceptKeyBeforeQueueing()` 中拦截 `scanCode == 297`，异步通知 `SystemUI` 预置唤醒窗口，在 `modeSec < 0`（始终就绪）时直接调用 `wakeUp()`，其余档位调用 `wakeUpWithProximityCheck()`。

#### [MODIFY] `frameworks/base/packages/SystemUI/src/com/android/systemui/statusbar/phone/CentralSurfacesCommandQueueCallbacks.java`、`shade/NotificationShadeWindowViewController.java` & `bb10/lockscreen/BB10LockscreenViewController.kt`
- 在 `NotificationShadeWindowViewController` 顶栏 QS 拦截判定中增加 `!bb10Ls.isSwipeWakeTouchAdoptableNow()` 保护，防止熄屏快速大幅度上滑已滑入顶部状态栏区时被误判为下拉快捷设置。
- 在 `BB10LockscreenViewController` 中移除亮屏瞬间自动跳密码盘/自动解锁逻辑，改为：
  1. 在 `shouldInterceptShadeWindowTouch`、`handleShadeWindowTouch` 与 `handleDirectContainerTouch` 中通过 `isSwipeWakeTouchAdoptableNow()`（含 `1400 ms` `swipeWakeAdoptWindowUntilUptimeMs` 兜底窗口）对唤醒期的 `ACTION_DOWN` / `ACTION_MOVE` 全高度接管，以屏幕底边 `anchorY = H` 启动 `startCurtainTouch(..., fromSwipeWake = true)` 并立即刷新 `updateCurtainProgressFromEvent()`，使帷幕 `1:1` 紧贴拇指偷看；
  2. 松手时采用偷看友好提交阈值（有锁 `34%` / 无锁 `38%` / 上抛 `20%`）：低位偷看松手平顺回落 BB10 锁屏，高位拉起或上抛顺势进入 BB10 Bouncer 或解锁桌面；
  3. 若 `230 ms` 触控接力宽限窗（`SWIPE_WAKE_TOUCH_HANDOFF_GRACE_MS`）届满仍无在屏手指（快速轻拂早抬手），停留在 BB10 锁屏并调用 `animatePeekHintFromSwipeWake()` 播放 `0 -> 18% -> 0`（`340 ms`）掀帘回弹提示。

---

### 4.4 `packages/apps/BB10Launcher` — 设计文档持久化归档

#### [MODIFY] [bb10_swipe_to_wake_plan.md](bb10_swipe_to_wake_plan.md)
- 归档 Passport In-Cell 面板-触控硬件耦合解耦、待机功耗拆解（`~6–11 mA` / 典型 `~8 mA`）、内核静止/移动在屏手指实时接力机制与 SystemUI `1:1` 掀帘偷看交互规范。

---

## 5. 模块增量编译、安全刷入与真机验收清单

> [!WARNING]
> **MT6789 增量内核与 AVB 安全刷入注意事项**
> 1. `mtk_panel_ext.ko`、`panel-q30-hd1440-lcm-dsi-vdo.ko` 与 `mtk_touchscreen_hodafonehw.ko` 均打包在 `vendor_boot.img` 首阶段 ramdisk 中；增量重编内核模块后，**必须同步编译并刷入匹配当前槽位的 `vbmeta_<slot>`**（如 `vbmeta_b`），否则重启将触发 AVB 校验拦截。
> 2. **切勿在未重新核对槽位的情况下执行 `fastboot reboot fastboot`**：MT6789 Bootloader（LK）在切换至 `fastbootd` 时会将 `current-slot` 翻转回 `a`。日常内核/触控驱动迭代直接在 Bootloader `fastboot` 模式下显式指定当前活动槽位（例如 `_b`）刷入 `boot_b`、`vendor_boot_b`、`vbmeta_b` 后 `fastboot reboot`，再通过 `adb root && adb remount` 推送 `SystemUI.apk` 即可。

```bash
export JAVA_HOME="$HOME/.local/share/jdks/jdk-17"
export PATH="$JAVA_HOME/bin:$PATH"
export USE_CCACHE=1
export CCACHE_EXEC="$HOME/.local/bin/ccache"

source build/envsetup.sh
lunch lineage_P26-cp2a-userdebug
m -j$(nproc) SystemUI bootimage vendorbootimage vendor_dlkmimage vbmetaimage
```

1. **熄屏按住上滑跟手掀帘偷看验证（有密码 & 无密码）**：
   - 熄屏状态下从底边（`y >= 1151 px`）上滑至屏幕下中段（如 `15%–30%` 高度）并**按住拇指不动**，确认 `dmesg` 输出 `Synaptic resume complete (handoff_live_swipe=1 hold=1 ...)` 及 `+125 ms` 后的 `BB10 live swipe handoff emitted (fingers_on_2d=1)`，`logcat` 输出 `Adopted screen-off swipe into live BB10 curtain peek`（零 `InputDispatcher: Dropping event because there is no touchable window`），背光亮起首帧 BB10 锁屏帷幕即精准悬停在拇指正下方，上下拖动 `1:1` 丝滑跟手（绝不直接黑屏跳入密码盘！）；
   - 在 `< 34%`（有密码）/ `< 38%`（无密码）高度松开手指，确认帷幕平顺回落并停留在静止 **BB10 锁屏**；
   - 再次从熄屏底边一气呵成上拉超过 `34%`（有密码）/ `38%`（无密码）或向上快速抛滑（`>= 20%`）后松手，确认帷幕顺势掀至 `100%` 并聚焦打开 **BB10 纯黑密码盘**（可直接物理键盘盲打）或解锁直达 **BB10 桌面**。
2. **熄屏快速轻拂早抬手验证**：
   - 熄屏状态下从底边快速轻拂一下立即松手（在屏幕点亮前手指已离开玻璃），确认 `dmesg` 输出 `fingers_on_2d=0`，屏幕点亮后停留在 **BB10 锁屏** 并呈现干净利落的 `0 -> 18% -> 0` 帷幕回弹提示，不误跳密码盘、不误解锁。
3. **非手势唤醒防误触与距离传感器防误触验证**：
   - 熄屏时手掌或手指贴在屏幕中上部再按实体电源键亮屏，确认 `ignore_touch=1` 抑制残留触碰不误点；遮挡顶部距离传感器后从底边上滑，确认屏幕保持熄灭不亮屏。
