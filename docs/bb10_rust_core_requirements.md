# BB10Launcher Rust 核心引擎（`libbb10_core`）需求规格与架构设计书

本文档梳理 `packages/apps/BB10Launcher` 引入 Rust 原生核心引擎（`libbb10_core` + `libbb10_core_jni.so`）的技术边界、功能需求规格、性能指标与分阶段落地路线，面向 Zinwa P26（MT6789 / Helio G99，`1:1` 方屏 + 物理全键盘）与 LineageOS 24.0 代码库。

---

## 1. 背景与架构评估结论

审查 `packages/apps/BB10Launcher` 当前代码库（总计约 **2.48 万行 Kotlin**，含已完成 1:1 Passport 10.3 重构的 BlackBerry Hub 模块）后，从第一性原理出发确立以下核心决策：

### 1.1 保持纯 Kotlin + 原生 View 的模块（不迁往 Rust / 不迁往全量 Compose）

1. **主桌面 UI、Flow 手势与系统桥接层保持原生 View**：
   - 现有的 [PassportFramesLayout.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/activeframes/PassportFramesLayout.kt)、[BB10HomeFlowController.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/flow/BB10HomeFlowController.kt)、[BB10FlowPageTransformer.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/pager/BB10FlowPageTransformer.kt)、[DragController.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/grid/DragController.kt) 以及 [HubPeekService.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/hub/HubPeekService.kt)（`SurfaceControlViewHost` 跨进程表面托管）均采用扁平代码构建并直接操作 GPU RenderNode 属性，无 XML 膨胀开销，帧率与内存表现已接近硬件上限。
2. **Hub 数据库与生命周期状态机保留在 Kotlin（不引入 `librusqlite` 接管存储）**：
   - [HubDatabaseHelper.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/hub/HubDatabaseHelper.kt)（`DB_VERSION = 3`）与 [HubRepository.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/hub/HubRepository.kt) 已完整闭环四层防死点重入链（`liveHandles` → `cachedContentIntents` → 系统确定性协议 → `LauncherApps.startShortcut` → 内置详情页 [HubItemDetailView.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/hub/HubItemDetailView.kt)）、左抽屉拉开消红星（`markAllSeen`）、顶置快速回复 [HubInstantReplyOverlayView.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/hub/HubInstantReplyOverlayView.kt) 乐观已读（`locallyReadOverlayIds`）、吸顶日期条「标记此前已读」（`markPriorRead`）、多选批量操作、删除撤销恢复（`UndoDeleteRecord`）以及向锁屏广播的 25 条未读融合 Bundle。
   - 当前 Hub 明确采用有界滚动窗口（`MAX_STORED_ITEMS = 600`、`MAX_LOADED_ITEMS = 400`），且 UI 适配器与服务层最终均需消费 JVM `HubItem` 实例。将 SQLite 存储搬入 Rust 收益极小且生命周期回归风险高；对于切换筛选 Tab 时的重复查库，仅需在 Kotlin `HubRepository` 缓存最近一次 `fusedAll` 即可消除。
3. **图标与窗口快照渲染、小体积网格配置保留在 Kotlin**：
   - [IconLoader.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/util/IconLoader.kt)、[RecentTasksRepository.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/model/RecentTasksRepository.kt)（`HardwareBuffer` 零拷贝与 Skia 硬件裁剪）及 [WorkspaceStorage.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/model/WorkspaceStorage.kt) 不跨 JNI 处理。

### 1.2 精准切入 Rust 的三大高收益业务痛点

1. **P26 物理全键盘「桌面全局盲打搜索（Phase 5 Universal Search）」与「Hub 页内折叠搜索栏（`S` 键）」**：
   - 桌面直接敲物理键盘跨源秒搜（应用 + 联系人 + Hub 消息 + 设置项）尚未落地；同时 [HubPageView.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/hub/HubPageView.kt) 新落地的折叠搜索栏目前每敲一键触发 `rebuildAndEmitLocked()`，仅做 `.lowercase().contains()` 纯子串匹配，不支持中文全拼、首字母缩写（如敲 `wx` 找「微信」、敲 `zs` 找「张三」）、多音字与盲打错别字容错，也无法向 [HubTimelineAdapter.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/hub/HubTimelineAdapter.kt) 提供命中高亮区间。共用一套 Rust 内存拼音与 Frecency 检索引擎可实现**零 JVM GC、`< 0.3ms` 敲键响应、一核双用**。
2. **Hub 新增三处快捷码交互入口的提取精度升级（验证码 OTP + 快递取件码）**：
   - 最新 Hub 已在 **顶栏 `≡✓` 分拣列**、**长按右侧滑选条 [HubContextActionStripView.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/hub/HubContextActionStripView.kt)** 与 **详情页顶置蓝条 [HubItemDetailView.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/hub/HubItemDetailView.kt)** 建立了一键复制入口，但 [HubDeduplicator.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/hub/HubDeduplicator.kt#L21-L25) 的纯数字正则 `([0-9]{4,8})` 无法识别带连字符或字母前缀的真实快递取件码（如 `3-2-1048`、`A05-2319`，会截断或漏检），且遇到含银行卡尾号/消费金额的通知时容易误抓尾号而非真实验证码。
3. **内置详情页 [HubItemDetailView.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/hub/HubItemDetailView.kt#L342) 的中文实体识别（替代原生 `Linkify`）**：
   - `fullBodyView` 当前依赖原生 `Linkify.WEB_URLS or EMAIL_ADDRESSES or PHONE_NUMBERS`，在中文长通知中极易将订单号、快递取件码（`3-2-1048`）、日期（`2026-11-25`）误判为电话号码，或把中文句号/括号吞入 URL 链接并在主线程产生正则卡顿。

### 1.3 明确排除项（Non-Goals）

- **不接管 SQLite 数据库**：`bb10_hub_v1.db` 与轻量 Frecency 统计持久化均由 Kotlin 侧负责落盘，启动时同步至 Rust 内存核，杜绝跨语言并发锁库风险；移除 `librusqlite` 依赖可将 `.so` 体积控制在 `500KB` 以内。
- **不纳入 Instant Actions 指令语法**：不实现桌面敲 `sms ...`、`call ...` 指令解析或四则运算器，聚焦纯粹的跨源检索与实体提取。
- **零外部联网依赖**：100% 仅使用当前 LineageOS 24.0 源码树 `external/rust/android-crates-io/crates` 内置模块。

---

## 2. 总体架构与数据流设计

```mermaid
flowchart LR
    subgraph KotlinApp["Kotlin 系统交互与 UI 层 (packages/apps/BB10Launcher)"]
        Ingest["通知 / 短信 / 通话入库\nHubNotificationListenerService\nHubProviderSync -> HubRepository"]
        AppContacts["应用与联系人源\nAppRepository + ContactsObserver"]
        SqliteStore["既有持久化层 (保持不变)\nHubDatabaseHelper (v3+)\nWorkspaceStorage / FrecencyStore"]
        HubUI["Passport 10.3 Hub UI\n• HubPageView 折叠搜索栏 (S)\n• HubTimelineAdapter (分拣列 & 搜索高亮)\n• HubContextActionStripView (滑选复制)\n• HubItemDetailView (顶置码横幅 & 正文实体)"]
        GlobalSearchUI["Phase 5 桌面全局搜索浮层\nUniversalSearchOverlay\n(Active Frames / App Grid 盲打直出)"]
    end

    subgraph JniLayer["极薄批量 JNI 桥接 (libbb10_core_jni.so, <= 500KB)"]
        Codec["Little-Endian 紧凑字节缓冲 + catch_unwind"]
    end

    subgraph RustEngine["Rust 纯内存计算与检索引擎 (libbb10_core, host_supported: true)"]
        SearchCore["模块一: 统一拼音与 Frecency 检索核 (search_core)\n• .rodata 静态多音字表 (全拼/首字母/跳字)\n• Damerau-Levenshtein 物理键盘盲打容错\n• App + 联系人 + Hub消息 + 设置项四源内存索引\n• 72h 半衰期 Frecency 综合排序 + UTF-16 高亮区间"]
        EntityCore["模块二: 离线智能提取与实体扫描核 (entity_core)\n• 上下文窗口抗干扰提取: OTP 验证码 vs 快递取件码\n• 高速无正则编译号码候选归一化 (加速去重)\n• CJK 标点感知的详情页 URL/电话/邮箱 UTF-16 定位"]
    end

    Ingest -->|"1. 入库前单次调用提取 SmartCode & 号码候选"| Codec
    Ingest --> SqliteStore
    SqliteStore -->|"2. 增量同步轻量索引字段"| Codec
    AppContacts -->|"增量同步 App / 联系人 / 设置词条"| Codec
    Codec <--> SearchCore
    Codec <--> EntityCore
    SearchCore -->|"< 0.3ms 返回排序 ID + UTF-16 命中高亮区间"| HubUI
    SearchCore -->|"< 0.3ms 返回分组跨源结果"| GlobalSearchUI
    EntityCore -->|"打开详情页时按需扫描全文可点击 Span"| HubUI
```

---

## 3. 详细功能需求规格（Functional Requirements）

### 3.1 模块一：多音字拼音、容错模糊与 Frecency 跨源检索引擎（`search_core`）

同一套内存引擎同时暴露 **全局跨源检索模式（Universal Search）** 与 **Hub 作用域检索模式（In-Hub Search）**：

| 需求编号 | 需求名称 | 规格明细与验收规则 |
| :--- | :--- | :--- |
| **FR-SRCH-01** | **四源统一内存索引与增量同步** | 线程安全（`parking_lot::RwLock`）维护四类检索文档：<br>1. **`App`（已安装应用）**：应用名、包名、`componentKey`、`userId`；<br>2. **`Contact`（系统联系人）**：显示姓名、多电话号码、邮箱、`lookupKey`；<br>3. **`HubMessage`（Hub 历史记录）**：仅同步轻量检索字段 `(id, category, isRead, isPriority, timestampMs, title, singleLineBody, appName, contactAddress, smartCode)`，由 `HubRepository` 在 `fusedAll` 变更时增量推送，搜索敲键期间 **0 SQLite 查询**；<br>4. **`Setting`（桌面设置入口）**：BB10 Launcher 设置项与功能入口词条（如 `Speed Keys 快捷键`、`网格行列`、`暗黑模式`、`Hub 保留天数`）。 |
| **FR-SRCH-02** | **`.rodata` 零堆膨胀多音字全拼与首字母匹配** | 1. **编译期静态词表**：生成 `U+4E00..U+9FFF` 汉字至多音字音节 ID 紧凑映射表并置于 `.so` 只读 `.rodata` 段（零运行时堆分配），覆盖常见多音姓氏与多音词（`重` chong/zhong、`长` chang/zhang、`行` hang/xing、`单` shan/dan、`曾` zeng/ceng、`区` qu/ou、`查` zha/cha 等）；<br>2. **多模式匹配**：支持**全拼前缀**（`weixin` → 微信）、**首字母缩写**（`wx` → 微信、`zs` → 张三、`zsyh` → 招商银行）、**音节边界跳字**（`weix` → 微信）、**拉丁字母大小写/重音剥离**及**电话号码任意连续数字片段匹配**；<br>3. **精确 UTF-16 高亮区间输出**：直接计算并返回命中字符在原始字符串中的 UTF-16 起止下标 `Vec<(u16, u16)>`，供全局搜索结果行与 [HubTimelineAdapter.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/hub/HubTimelineAdapter.kt) 直接渲染 `#0092CC` 黑莓蓝高亮。 |
| **FR-SRCH-03** | **P26 物理全键盘盲打容错（Fuzzy Match）** | 针对物理小键盘高速盲打易出现的**单字母漏打、多打、相邻双字母颠倒（如 `weixni` → `weixin`、`telegrma` → `telegram`）**：当查询长度 $\ge 3$ 且精确前缀/首字母命中数量不足时，自动启用有界 Damerau-Levenshtein 距离（编辑距离 $\le 1$）容错召回，并以折扣权重排在精确命中之后。 |
| **FR-SRCH-04** | **Frecency（频次 + 时间衰减）智能加权排序** | 采用无明细日志膨胀的**指数半衰期递推公式**（默认半衰期 $T_{1/2} = 72\text{ 小时}$）：<br>$$F_{\text{new}} = F_{\text{old}} \cdot 2^{-\frac{t_{\text{now}} - t_{\text{last}}}{T_{1/2}}} + 1.0$$<br>综合评分公式：<br>$$\text{Score} = W_{\text{source}} \cdot S_{\text{match}} + W_{\text{frecency}} \cdot \ln(1 + F_{\text{decayed}}) + B_{\text{recency}}$$<br>• **Universal Search 模式**：高频点击打开的应用/联系人自动跃居同首字母首位（例如常开微信时敲单键 `w` 微信置顶）；<br>• **In-Hub Search 模式**：按「匹配度层级 + 时间戳倒序（最新消息优先）+ 未读/Priority 微调加权」排序。 |

---

### 3.2 模块二：本地离线智能提取与 CJK 实体扫描引擎（`entity_core`）

纯本地确定性自动机与字节上下文扫描，无网络依赖、零隐私外泄：

| 需求编号 | 需求名称 | 规格明细与验收规则 |
| :--- | :--- | :--- |
| **FR-ENT-01** | **上下文抗干扰验证码（OTP）提取** | 基于 `aho-corasick` 触发词定位 + 双向距离窗口打分：<br>• 支持 4~8 位数字及常见字母数字混合码（如 `G-482910`、`894021`）；<br>• **上下文防误报规则**：对紧邻 `尾号`、`末四位`、`卡号`、`金额`、`消费`、`余额`、`元`、`¥`、`\$`、年份（`2018`–`2035`）、日期（`11月25日`）及时间（`10:30`）的数字施加负权剔除，确保「尾号 6789 卡消费 1200 元，动态码 9527」100% 精准提取 `9527`。 |
| **FR-ENT-02** | **真实快递取件码提取与分类动作语义** | 识别菜鸟驿站、丰巢、顺丰、京东、兔喜生活、妈妈驿站、邮政等主流通知模板：<br>• 完整提取含连字符、字母货架号、楼层编码的取件码（如 `3-2-1048`、`A05-2319`、`B2-6018`、`882910`），不截断连字符前缀；<br>• 输出结构化分类 `SmartCodeKind { Otp, PickupCode }` 与码值，赋能 [HubTimelineAdapter.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/hub/HubTimelineAdapter.kt) 分拣列、[HubContextActionStripView.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/hub/HubContextActionStripView.kt) 悬停标签与 [HubItemDetailView.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/hub/HubItemDetailView.kt) 顶置横幅自动区分显示 **`复制验证码 XXXX`** 与 **`复制取件码 3-2-1048`**。 |
| **FR-ENT-03** | **`HubItemDetailView` 正文 CJK 实体扫描（替代 `Linkify`）** | 在打开 [HubItemDetailView.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/hub/HubItemDetailView.kt) 展示 `fullBody` 时单趟扫描输出 `Vec<DetectedEntity>` `(kind, start_utf16, end_utf16, action_value)`：<br>• **`URL`**：遇到中文字符、全角标点（`，。！？】）》`）及非配对右括号时精准截断；<br>• **`PHONE`**：仅匹配合法手机号、固话、400/800 及运营商/银行短号（如 `10086`、`95533`），严禁将订单流水号、取件码 `3-2-1048`、日期 `2026-11-25` 误标为电话；<br>• **`EMAIL`** 与 **`SMART_CODE`**：支持详情页正文内直接点按复制或唤起对应动作。 |
| **FR-ENT-04** | **入库期号码候选与摘要归一化加速** | 提供零正则重编译的号码候选提取与空白符压缩原语，在通知/短信入库期一次性计算缓存，配合 `HubRepository` 内存 `fusedAll` 缓存，消除筛选切换与状态更新时的重复文本扫描。 |

---

## 4. 非功能与性能指标（Non-Functional Requirements）

| 指标维度 | 目标阈值（基准设备：Zinwa P26 / MT6789 Helio G99） |
| :--- | :--- |
| **全局搜索 / Hub 页内搜索延迟** | `300 App + 2,000 联系人 + 600 条 Hub 消息` 规模下，单次敲键 P50 **$\le 0.20\text{ms}$**，P99 **$\le 0.60\text{ms}$**（零 SQLite I/O、零 JVM GC） |
| **单条消息智能提取 + 详情页实体扫描** | 单条提取 P99 **$\le 0.08\text{ms}$**；2,000 字长通知详情页实体扫描 **$\le 0.15\text{ms}$** |
| **Native 内存占用预算（PSS）** | 动态堆内存常驻 **$\le 1.5\text{MB}$**（多音字静态词表位于 `.rodata` 只读共享物理页） |
| **编译产物增量体积** | `libbb10_core_jni.so`（`arm64-v8a` strip 后）体积 **$\le 500\text{KB}$** |
| **JNI 跨界与崩溃安全** | 采用紧凑 Little-Endian 二进制字节缓冲区单次批量交互（零 JNI 循环反射创建对象）；所有 JNI 导出入口强制包裹 `std::panic::catch_unwind`，确保异常输入下 **0 Native `SIGABRT`** |

---

## 5. 目录规划与 AOSP Soong 内置依赖映射

### 5.1 目录结构规划

```text
packages/apps/BB10Launcher/
├── Android.bp                              # 挂载 rust_library / rust_test_host / rust_ffi_shared (jni_libs)
├── docs/
│   └── bb10_rust_core_requirements.md      # 本需求规格与架构设计书
└── rust/
    ├── core/                               # libbb10_core (纯平台无关 Rust 库, host_supported: true)
    │   ├── lib.rs
    │   ├── wire.rs                         # Little-Endian 紧凑二进制帧编解码协议
    │   ├── pinyin/                         # .rodata 汉字多音字表 + 全拼/首字母/跳字匹配 + UTF-16 高亮计算
    │   ├── search/                         # 四源内存索引 + 编辑距离容错 + Frecency 72h 衰减评分器
    │   └── entity/                         # 抗干扰 OTP / 快递取件码提取器 + CJK 详情页实体扫描器
    └── jni/                                # libbb10_core_jni (极薄 JNI 导出 + catch_unwind)
        └── lib.rs
```

### 5.2 LineageOS 24.0 内置可用 Rust Crates 清单

均已存在于 `/home/wayne/LineageOS_P26/external/rust/android-crates-io/crates/`，支持纯离线 Soong 构建：

| 用途 | 对应 Soong `rustlibs` 模块名 |
| :--- | :--- |
| JNI 绑定与 Android 日志 | `libjni`, `liblog_rust`, `libandroid_logger` |
| 多模式自动机与字节高速扫描 | `libaho_corasick`, `libmemchr` |
| 高性能哈希容器、栈内小数组与读写锁 | `libahash`（或 `librustc_hash`）, `libsmallvec`, `libparking_lot` |

---

## 6. 分阶段实施路线与验证标准

### 6.1 两阶段落地路线

1. **Phase R1 — 构建骨架与 `entity_core`（直接点亮 Hub 快捷码与详情页体验）**
   - 在 [Android.bp](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/Android.bp) 配通 `libbb10_core`（开启 `host_supported: true` 与 `rust_test_host`）及 `libbb10_core_jni`；
   - 实现抗尾号/金额干扰的验证码 + 快递取件码提取器并接入 `HubDeduplicator` / `HubItem`，使 Hub 分拣列 `≡✓`、长按滑选条与详情页横幅同步支持验证码与取件码一键复制；
   - 用 CJK 实体扫描器替换 [HubItemDetailView.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/hub/HubItemDetailView.kt) 原生 `Linkify`，并在 `HubRepository` 增加内存 `fusedAll` 缓存。
2. **Phase R2 — `search_core` 多音字拼音与 Frecency 检索引擎（打通 Hub 搜索与桌面盲打全局搜索）**
   - 落地 `.rodata` 多音字词表、Damerau-Levenshtein 盲打容错与 Frecency 衰减评分核；
   - 接入 [HubPageView.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/hub/HubPageView.kt) 折叠搜索栏与 [HubTimelineAdapter.kt](file:///home/wayne/LineageOS_P26/packages/apps/BB10Launcher/src/main/java/org/p26/bb10launcher/ui/hub/HubTimelineAdapter.kt) 命中词高亮；
   - 挂载 **Phase 5 桌面物理键盘直接打字全局搜索（Universal Search）** 浮层，完成跨源秒搜闭环。

### 6.2 验证与验收标准

1. **宿主机单元测试（`atest libbb10_core_host_test`）**：
   - 覆盖菜鸟/丰巢/顺丰等 30+ 真实快递取件码及银行尾号/金额干扰样本；
   - 覆盖中文长通知中 URL 全角标点截断与订单号/日期防电话误判样本；
   - 覆盖多音字（`重庆`/`银行`/`单`/`曾`）全拼、首字母、跳字、错别字容错及 UTF-16 偏移量断言；
   - 覆盖 72h 半衰期 Frecency 时间衰减排序单调性测试。
2. **P26 真机热更验证（`p26-dev push BB10Launcher -p system_ext --no-reboot`）**：
   - 验证 Hub 按物理 `S` 键拼音搜消息与蓝字高亮、详情页链接/电话零误判点击、取件码一键复制；
   - 验证桌面盲打拉起 Universal Search 的端到端检索耗时（`< 0.6ms`）及 `dumpsys meminfo org.p26.bb10launcher` Native Heap 增量（`< 1.5MB`）。
