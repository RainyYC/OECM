# 前端动态管理 OXC（增删 + 设备专属视图 + 对该设备扫描）+ 删掉 §9.7 白名单 —— 契约设计

> 状态：**契约草案（本笔只有文档，未改任何代码）**。作者：实现侧（session-dev / t72）。
> 上位文档：`docs/Agent集成设计.md`（R17 约束）、`docs/Agent巡检触发-设计.md`（t63/t65，能力维度与审批链）、
> `DOC-EXCHANGE.md`（本条以 **[R24]** 追加）。
>
> ★ 本笔是**删除一层已有控制**（§9.7 白名单）**并新开一条写路径**（凭据）——
> 两者都不是"加个功能"，故每一条决定都写了**失去了什么**。

---

## §0 一页摘要

### 0.1 用户已拍定的 4 条（其中 2 条是规格偏离）

| # | 用户裁定 | 与既有规格的关系 |
|---|---|---|
| 1 | 界面**可输入用户名/口令** | ★ **偏离 R13**（"凭据是**引用**不是内容"）与 §9.2 |
| 2 | 界面展示**对端指纹** ⇒ 人工核对后确认 | ＝**显式 TOFU**（比现在的"配置文件里写死"多一步人的动作） |
| 3 | 人与 Agent **都能改设备表**；Agent **每次单次审批** | 与 t65 的审批链**同构**（复用能力维度 + `ApproverIdentity`） |
| 4 | ★★ **remove whitelist**（删掉 §9.7 那一层） | **删除一层已有控制**（不是新增功能） |

### 0.2 ★★ 第 4 条的两种读法（**必须在文档里都写清**）

Lead 的理解（**待用户确认**）：

> **「设备表本身就是准入面」** —— 不再另设"IP 段 + 厂商/型号"白名单；把设备加进设备表 ⇒ 它就被纳管了。

**另一种读法**：**连"设备表即准入"也不要** —— 任何 IP、任何凭据都能打（设备表退化成书签）。

| | 读法 **A：表即准入**（★ **本设计按 A 做**） | 读法 **B：表只是书签** |
|---|---|---|
| 触发一次巡检的前提 | 目标**必须在设备表里**（否则 404） | 请求体可带任意 `host/port` |
| 谁能打设备 | 只有**被显式登记**过的目标 | 任何持有凭据的调用方 |
| 失去什么 | "未经登记的目标连不上"**这条没有了** | 连 A 剩下的那道"显式登记"也没有了 |
| 为什么选它 | 用户选了"界面可增删"，再叠一层**静态**白名单会**互相打架**（前端加了设备却因为不在某个配置文件区段里而用不了）；而 A 仍然保留了"**必须有人显式登记**"这个动作与留痕 | — |

★ **换成 B 要改什么**（本设计**不做**，但写清代价）：
1. `InspectionPreflight` / `InspectionRunner` 里"目标必须在档案里"那一关要删 ⇒ 触发路由的 body 要能带
   `host/port/vendor/model/credential/信任锚`；凭据不能再按 deviceId 存（要按 ad-hoc 目标）。
2. 审计的 `device` 字段要能容纳非纳管目标（`device=adhoc:<host>`），于是"这台机器被谁打过"**没有单一事实来源**。
3. ★★ **与底线②（信任锚必须显式确认）直接冲突**：ad-hoc 目标每次都是第一次见 ⇒ 要么每次都让人核对指纹
   （流程上不可用），要么退化成 TOFU（**违反底线②**）⇒ **这是 B 不可取的一条硬理由**，不只是口味问题。

### 0.3 本设计的 9 条决定（一句话版）

| # | 问题 | 决定 | 最硬的那条理由 |
|---|---|---|---|
| ① | 设备表形态与持久化 | **每台一个文件**（`oecm-devices/<id>.properties`，0600，目录 0700），**持久**；配置里的 `devices.*` **仍然算数**且**不可被 API 删**；两侧 id 冲突 ⇒ **启动失败** | 独占创建（O_EXCL）**免费**给出"并发加同一台 ⇒ 恰好一个成功"；而"删了重启又回来"比拒绝删除更糟 |
| ② | 凭据落点与生命周期 | 新的**文件凭据库**（`oecm-credentials.tsv`，0600，TSV 三列，key=**deviceId**）；**删设备即删凭据**；写凭据**单独审计** | key=deviceId ⇒ **结构上不存在**"别的设备引用同一条 ⇒ 删不得"的两难，也没有孤儿凭据 |
| ③ | 信任锚流程 | 存凭据 → **probe（只握手取指纹，不改纳管状态）** → 界面展示 → 人工与设备控制台核对 → **confirm 必须回传看到的指纹** → 写进该设备自己的锚 | 与 `NetconfHostKeyException` 既有文案同口径：**指纹不符时不许写进信任库**，且**不提供 override**（改锚=撤销+重探+重确认三个显式动作） |
| ④ | 主体与能力 | 新增 `device.read` / `device.manage` / **`device.credential.write`** / `device.request`，**拆开写凭据**；Agent 的 `ceiling` **不含** manage 与 credential.write；审批**复用 t65 的 store 并泛化**（同 `ApproverIdentity` 类型） | 写凭据能**覆盖一台已有设备的凭据** ⇒ 之后所有连接都走别人的账号 ⇒ 最坏后果发生在**设备侧**，与"改我们自己的表"不是一个量级 |
| ⑤ | 路由契约 | 见 §6（id 走 **body/查询串** —— `{id}` 做不到）；触发类 202、状态变更类 200；409 优先于 429；未找到与越权都用 404；400 只收扁平 JSON | 与 t64/t65 已落地的口径**逐条对齐**，不让"同一个词在两处含义不同" |
| ⑥ | 审计 | `device.add` / `device.delete` / `device.trust.probe\|confirm\|revoke` / `device.credential.write` + `device.request\|approve\|execute`；失败也留痕；**自由文本只记长度**（口令尤其） | 删设备后历史仍在：审计里 `device` 是**字符串**不是外键 ⇒ 删表项动不到它 |
| ⑦ | 删 §9.7 之后的替代 | 见 §8 的"**A 挡 X 挡不住 Y，Y 由 B 挡**"表 | 不做"有这几样就够了"的自我安慰 |
| ⑧ | 面板流程 | 设备列表 → 专属视图 → 扫描（复用 t64）；新增走 4 步向导；删除要确认 | 沿用 R19 的 UI 纪律：**后端结论、面板照抄**，不自造状态名 |
| ⑨ | 诚实边界 | 本笔**大部分**在"不递刀"侧，但**删白名单**把天平往"递了刀也伤不了人"侧挪了 ⇒ 必须由 §9.2 最小权限账号承接 | 用户原话："接口负责不递刀，§9 负责递了刀也伤不了人。两者防的不是同一件事。" |

### 0.4 需要 Lead/用户裁决的点
见 **§11**（11 项，含"两种读法"本身）。

---

## §1 现状复核（我读到的，逐条带出处）

### 1.1 设备档案：配置里的、启动时读、不可变

- `AppConfig` 的设备档案前缀 `devices.<id>.<字段>`（`app/src/main/kotlin/com/oecm/app/AppConfig.kt:239-240`），
  逐台解析出 `DeviceProfile`（id/host/port/vendor/model/凭据引用/信任锚）。
- ★ 它是 **`data class` + 启动时一次性构造**（`AppConfigLoader.load`），运行期没有任何写入口。
  ⇒ "从界面增删设备"**没有任何现成落点**，这正是 ① 要解决的问题。
- ★ 凭据引用只有两种形状（R13 定稿）：`devices.<id>.credential.storeKey` 与 `devices.<id>.credential.env`
  （`AppConfig.kt:309-315`）。

### 1.2 准入其实有**两层**，本笔要删的是第二层

| 层 | 谁 | 回答什么 | 出处 |
|---|---|---|---|
| 第一层：**档案** | `DeviceProfile` / `DeviceRegistry` | "这台是哪台、用什么凭据、信不信对端" | `host/src/main/kotlin/com/oecm/host/device/DeviceProfile.kt` |
| 第二层：**§9.7 白名单** | `DeviceWhitelist`（IP 段 + 厂商 + 型号**合取**） | "**允不允许**它接入"（纯策略） | `host/src/main/kotlin/com/oecm/host/whitelist/DeviceWhitelist.kt`、`AppConfig.admission.toWhitelist()` |

★ 两层的**交接点**是 `DeviceRegistry.decide(...)`：它先 `whitelist.preCheck(host)`，再查信任锚、凭据、厂商、型号，
每一步失败都给**机读原因**（`RefusalReason`：`IP_NOT_ALLOWED` / `VENDOR_NOT_ALLOWED` /
`MODEL_NOT_ALLOWED` / `MODEL_UNKNOWN` / `HOST_KEY_UNCONFIGURED` / `CREDENTIAL_UNAVAILABLE`…）
与**修法提示**（`fixHint`）。⇒ **删第二层 = 删 `preCheck` 与厂商/型号两关**，
`RefusalReason` 里那四项**再也不会被产生**。

★ 还有一条**设计得很对、但会随白名单一起消失**的东西：
`MODEL_UNKNOWN` 与 `MODEL_NOT_ALLOWED` **刻意分开**（`DeviceProfile.kt:176-184`），
理由是"前者要先去量设备，后者是这台不该纳管"——**型号未知被当成 fail-closed 的绊线**。
删白名单后这条绊线没了 ⇒ §8 必须给出替代（我的替代：**probe 必做** + 设备视图如实显示"型号未知"）。

### 1.3 凭据：**内存**，两类来源，**没有持久化**

- `CredentialStore` 的文件头写得很清楚（`host/src/main/kotlin/com/oecm/host/security/CredentialStore.kt`）：
  来源只有 **环境变量**（`fromEnvironment`）与**凭据库回调**（`fromProvider`，接 Vault/KMS/文件 secret），
  §9.2 原文引用："凭据不落文档、不落配置文件。经环境变量或凭据库注入，**内存中加密保存**，只用于建立会话。"
- ★ **关键事实**：本仓**目前没有**任何持久凭据文件；库里是内存 map，进程退出即失。
  ⇒ "界面输入的口令"必须要有**新的持久落点**（②），这是本笔**最需要说清"为什么不违反 §9.2"**的地方。

### 1.4 信任锚：fail-closed，且文案已经写全（本笔沿用，不另起一套）

- 三选一：`hostKey.knownHosts` / `hostKey.fingerprints` / `hostKey.tofu`；**缺失 ⇒ 拒连**
  （`RefusalReason.HOST_KEY_UNCONFIGURED`，`DeviceProfile.kt:246-254`），
  文案原文："⚠️ 不会退回「不校验对端」：§9.2 的最小权限账号与 §9.7 的白名单都拦不住中间人。"
- ★ 注意这句文案里**点名了 §9.7**：白名单一删，这句话要改（不能留一句指向已删机制的说明）
  —— 属于 §8 的"文案债"，我把它列为实现时的必改项。

### 1.5 能力维度（t64）与审批链（t65）：本笔直接复用

- `ApiCapability`（`host/src/main/kotlin/com/oecm/host/web/ApiCapability.kt`）现在 4 个能力：
  `inspection.read` / `inspection.request` / `inspection.trigger` / `approval.decide`；
  `ceilingOf(AGENT) = {inspection.read, inspection.request}`；令牌文件接受 **3..4 列**（第 4 列是能力表，`ApiTokens.kt:222`）。
- `ApprovalStore` + `ApproverIdentity`（t65，`host/src/main/kotlin/com/oecm/host/approval/ApprovalStore.kt`）：
  单次（claim CAS 在执行之前）、两个过期、四条并发竞争、**"Agent 不可能构造出批准人身份"的三层保证**。
  本笔**复用同一套**（可行性已由 t65 的 28 条用例证明）。

### 1.6 面板形态（R19 已裁定，本笔不再改）

管理面 = **DSH 客户端插件（React 18）**，三屏（设备 / 检查报告 / 发现作业）；
**后端是权威**（鉴权分级 + 写审计），插件只渲染后端给的结论（`DOC-EXCHANGE.md` 的 **[R19]** 第二/四节）。

### 1.7 ★ §9.2 在配置层**已有**一条硬防线（本笔必须与它对齐，不许削弱）

`AppConfig` 里有一条 lint（`AppConfig.kt:300-345`）：任何形如
`(?i)(password|passwd|pwd|secret|token|credential|private[-_.]?key|api[-_.]?key)` 的**键名**一律**硬拒绝**，
只豁免 `devices.<id>.credential.(storeKey|env)` 两个**引用**键，且**豁免键的值**还要过"引用标识符"形状校验
（否则 `credential.storeKey=MyP@ssw0rd` 会绕过 §9.2 而**防线看起来还在**）。
报错信息**不得回显该值**。

⇒ 本笔三条推论（都写成了可检查的说法，见 §3.4）：
1. 口令**不许**进 `oecm.properties`（既有防线继续生效）；
2. **设备表文件也要过同一条正则**（它是新的"配置文件"，不能成为绕过口）；
3. HTTP 层：除凭据路由外，**任何**路由的扁平 JSON 里出现口令形状的字段 ⇒ **400 硬拒**
   （防止"把口令写给 `/api/devices`，它落进设备表文件"）。

### 1.8 ★ 删除 §9.7 的爆炸半径（实测，不是估计）

| 面 | 具体 |
|---|---|
| 生产代码 | `host/.../whitelist/DeviceWhitelist.kt`（整层）、`host/.../device/DeviceProfile.kt`（`preCheck` + 厂商/型号两关 + 三个 `RefusalReason` + 两处 `fixHint` 提到 §9.7）、`app/.../AppConfig.kt`（`admission.*` 键与 `toWhitelist()`）、`app/.../AppRuntime.kt:199`、`app/.../InspectionRunner.kt:87`、`app/.../InspectionPreflight.kt:46`、`app/.../Main.kt:247`（诊断输出里印着"纳管白名单"） |
| 测试（必须跟着改，否则红） | `host/src/test/.../whitelist/DeviceWhitelistTest.kt`（**整文件**，18 处提白名单）、`host/src/test/.../device/DeviceProfileTest.kt`（11 处）、`app/src/test/.../AppConfigTest.kt`（6 处） |
| 夹具（配置里写着 `admission.*`） | 至少 9 个 app 测试文件（`WebApiTest` / `StandaloneMockAcceptanceTest` / `DisplayTextContractTest` / `InspectionApprovalTest` / `CheckRunTest` / `CheckFixtures` / `ServeCheckTest` / `InspectionTriggerTest` / `AppConfigTest`） |
| 文档 | `app/src/README.md`、`mock-device/README.md`、`docs/Agent集成设计.md`、`docs/现场部署-运维手册.md`、`tools/dsh-seal-verify/evidence-bundle.md` |

★ **两个不在此列的"白名单"**（避免误伤，实现时别抄错）：
`MarkerWhitelistScanTest`（22 处）与 `DisplayTextContract` 里的白名单**是显示标记的白名单**，与准入无关。

★ **配置兼容**：本设计选**响亮失败** —— 配置里出现 `admission.*` ⇒ **启动失败**，错误信息要求
"删掉这些键以确认你知道这道闸没了"（理由：静默忽略会让运维**以为还有一道闸**，
而"配置里写着、实际不生效"是这类删除最危险的失效形态；与本仓 token 文件 v2 的"响亮失败"同一纪律）。
⚠️ 代价：所有既有部署都要改一次配置（**这正是目的**），见 §11 的 P3。

---

## §2 ① 设备表的形态与持久化

### 2.1 决定

| 项 | 决定 |
|---|---|
| 位置 | 目录 `oecm.devices.dir`（默认 `<dsh-home>/oecm-devices/`，**目录 0700**） |
| 形态 | **每台设备一个文件** `<id>.properties`（**0600**）；文件里只有**非秘密**事实 |
| 内容 | `id` / `host` / `port` / `vendor` / `model`（可空）/ `credentialKey`（=deviceId，见 §3）/ `hostKey.fingerprints`（信任锚）/ `createdAt` / `createdBy` / `source=dynamic` |
| 持久性 | ★ **持久**（重启后还在）。**不是**内存态 |
| 新增 | 独占创建（`Files.newOutputStream(..., CREATE_NEW)`）⇒ **并发加同一台 ⇒ 恰好一个成功** |
| 更新 | 原子写（同目录 temp + `ATOMIC_MOVE`）⇒ 任何时刻文件要么是旧的要么是新的 |
| 删除 | 删文件（**先按 id 白名单校验文件名**，见 2.3） |
| 与配置的关系 | `oecm.properties` 里的 `devices.*` **仍然算数**（`source=config`），动态表只能**新增别的 id** |
| id 冲突 | 两侧同 id ⇒ **启动失败**（响亮） |
| 删除配置设备 | **409 `device_from_config`**（不允许） |

### 2.2 为什么是"每台一个文件"，而不是一张大表

1. **并发语义是免费的**：独占创建把"两个请求同时加同一台设备"变成文件系统的原子操作
   ⇒ 一个 `201/200`、一个 `409 device_exists`，**不需要跨进程锁**（同一张 TSV 就需要"读-改-写"的整体锁，
   而那种锁在崩溃/断电时会留下半写状态）。
2. **崩溃粒度 = 一台设备**：改 A 设备的信任锚不会碰到 B 设备的文件。
3. **可人工检查、可手工恢复**：运维 `ls` 一下就知道纳管了哪些；出事时删一个文件就行
   （而大表需要解析+重写）。
4. ★ 代价（诚实写出来）：**目录即台账**，"有多少台设备"靠列目录；没有跨设备的原子操作
   （本设计里也确实不需要：没有"批量增删"的需求）。

### 2.3 id 是**文件名**，故必须是严格形状

- 正则 `^[A-Za-z0-9_-]{1,32}$`，**拒绝** `.`/`/`/`..`/空白/控制字符/Unicode 任何其它字符。
- ★ 理由不是洁癖：id 会拼进路径。`../../etc/x` 这类 id 在"拼接+写文件"的实现里会变成
  **任意路径写入**（而这条路径的写者持有 0600 凭据库的目录权限）。
- 拒绝方式：新增时非法 id ⇒ `400 bad_request`（**先校验形状，再碰文件系统**）。

### 2.4 与 `oecm.properties` 的合并规则（逐条）

| 情形 | 行为 |
|---|---|
| 只在配置里 | 照旧（`source=config`）；不可被 API 删；其凭据仍走 env/Vault（**不变**） |
| 只在动态表里 | `source=dynamic`；凭据走文件凭据库（§3） |
| **两边都有同一个 id** | ★ **启动失败**，错误信息点名 id 与两个来源 |
| 动态表里出现配置里的字段（如 `credential.env`） | **启动失败**（动态表不认"引用"之外的凭据键，见 §3.4） |
| 动态表文件权限不是 0600 | ★ **启动失败**（"我以为是私有的"是这类文件最危险的错觉；与 token 文件同纪律） |

★ 为什么"同 id ⇒ 启动失败"而不是"配置优先"：
两台不同的机器共用一个名字，是全系统**最不能容忍的混淆**（审计里 `device=PORT1`
会指向两个不同的物理事实，且事后无法分辨）。宁可拒绝启动，也不要一个"看起来能用"的歧义。

### 2.5 并发语义（定死）

| 竞争 | 结果 |
|---|---|
| 两个请求**同时加**同一台 | 独占创建 ⇒ 恰好一个成功；另一个 `409 device_exists`（含创建者与时间，见 §6） |
| **删**一台**正在被扫描**的设备 | ★ **不打断**已在飞的巡检（它跑完、报告照旧进 `ReportHub`）；但**新的**触发/执行对该设备 **404**（预检读表） |
| 删与改（信任锚）同台 | 文件粒度的原子性 ⇒ 一个先落地；另一个对**已不存在的文件**操作 ⇒ `404` |
| 删与"配置里也有它" | 不能删（2.4） |

★ 为什么不"取消在飞的巡检"：`JobScheduler` 没有取消语义（t53 家族只保证**回收**），
而"删除设备"的产品语义是"**移出纳管**"，不是"**紧急停止**"——后者是另一个功能
（要它就得单独设计"停什么、谁有权停、停了之后状态怎么算"）。**写进 §9 的诚实边界。**

---

## §3 ② 凭据的落点与生命周期

### 3.1 决定

| 项 | 决定 |
|---|---|
| 落点 | 新的文件凭据库 `oecm.credentials.file`（默认 `<dsh-home>/oecm-credentials.tsv`，**0600**，父目录 0700） |
| 格式 | TSV 三列：`<deviceId>\t<username>\t<password>`，首行注释（**与既有 `oecm-api-auth.tsv` 同档**：那份也是明文 0600 的令牌文件） |
| key | **deviceId**（不是共享的 storeKey） |
| 写入口 | 只有 `POST /api/devices/credentials`（能力 `device.credential.write`，见 §5） |
| 读入口 | ★ **没有任何 API 能把它读回来**（连自己那台都不行）—— UI 只显示"已配置 / 未配置" |
| 删设备 | ★ **凭据一起删**（同一个原子动作的一部分，见 3.3） |
| 审计 | 写/覆盖/删除**各一条**，字段只有**长度**（3.4） |
| 内存期 | 进程内仍是 `Secret` 对象，经 `revealForSessionUse()` 取用（不变） |

### 3.2 ★ 为什么不违反 §9.2 的意图（这一节是本笔的自证义务）

§9.2 的原文约束是："凭据**不落文档、不落配置文件**。经环境变量或**凭据库**注入，内存中加密保存，只用于建立会话。"
逐条对照本设计：

| §9.2 防的 | 本设计 | 依据 |
|---|---|---|
| 进**文档** | 不进任何 `docs/**`、不进审计 detail（只记长度） | §6；`Redactor` 是第二道 |
| 进**配置文件** | 不进 `oecm.properties`（既有 lint 继续硬拒绝）；**设备表文件也过同一条正则**（§3.4） | `AppConfig.kt:300-345` + 3.4 |
| 进**日志/堆栈** | `Secret` 类型（`toString()=REDACTED`）+ 审计只记长度 | 既有 `Secret` / `Redactor` |
| 进**浏览器存储** | 面板只 POST 一次：不进 `localStorage`/`sessionStorage`/`indexedDB`/cookie，输入框 `type=password` + `autocomplete="new-password"`，**提交后立即清空组件状态** | §9 的面板纪律（R19：后端权威） |
| 生命周期 | 进程内是内存 `Secret`；磁盘上那份**仅用于下次启动** | — |

★ **诚实写出的差别**：§9.2 说"**内存中加密保存**"，而本设计**在磁盘上留了一份**
（0600、不在版本控制里、gitignore 覆盖 —— `.gitignore:71` 忽略 `.dsh-home/`）。
这不是"解读 §9.2",而是**一条规格偏离**（用户已拍定"界面可输入口令"，而"界面输入 + 重启后还在"
必然意味着磁盘上有东西；只有"重启后凭据全失"才能守住 §9.2 的字面）。
⇒ 故本笔把它作为**偏离登记**，并给出两条硬化选项（§11 的 P4）：
- (a) **明文 0600**（本设计的默认；理由：与既有令牌文件同档，且 0600 是本仓已在用的信任模型）；
- (b) `OECM_CREDENTIAL_KEY` 派生密钥加密整份文件（**无密钥 ⇒ 启动失败，不静默降级**）——
  好处是"文件被抄走也没用"（防镜像/备份泄漏），代价是"密钥也在这台机器上"，且多一个"密钥丢了"的故障模式。

★ 无论 (a)/(b)，**必须**同时做的一件事：把 `.dsh-home/` 从备份/镜像里排除（写进运维手册）；
因为 0600 防的是**同机其它用户**，防不住 **root/快照**。

### 3.3 删除设备时凭据怎么办（本设计的两难与解法）

| 方案 | 结果 | 结论 |
|---|---|---|
| 凭据留着 | **孤儿凭据**：设备没了、口令还在盘上；下次有人加同名 id ⇒ **继承了旧口令**（最坏：以为换了账号，其实没换） | ✗ |
| 凭据删掉 | 若凭据**被多台设备共享**（按 storeKey 引用）⇒ 删一台**弄坏另一台** | ✗（但**只在共享时**成立） |
| ★ **本设计：key = deviceId** | **结构上不可能共享** ⇒ 删设备即删凭据，**既不孤儿也不连坐** | ✓ |

- 删设备的实现顺序（**先文件、后凭据**，还是反过来？）：
  1. 删设备表文件（先）——它才是"纳管"的事实来源；
  2. 删凭据行（后）；
  3. 两步各落一条审计（`device.delete`、`device.credential.delete`）。
  ★ 若第 2 步失败（磁盘满/权限）：**不回滚第 1 步**，而是**报告"凭据残留"**
  （响应里带 `credentialRemaining=true` + 一条 `failed` 审计）——
  因为"设备已不在表里但凭据还在"是**可修**的（重试删凭据），
  而"回了滚但表文件已经没了"会产生更难解释的状态。

### 3.4 ★ 可检查的三条（与 §1.7 的既有防线对齐）

1. **设备表文件过同一条正则**：加载/写入设备表文件时，任何键名命中
   `(?i)(password|passwd|pwd|secret|token|credential|private[-_.]?key|api[-_.]?key)` ⇒ **拒绝该次写入**
   （写入口给 `400 bad_request`，启动加载给**启动失败**）。
   ⇒ "有人把口令塞进设备表"这条路被**同一条正则**堵死，不是靠新写一条。
2. **HTTP 层只认两个口令入口**（★ 用户裁定"允许界面输入用户名/口令"后新增了第二个）：
   `POST /api/devices/credentials`（**先验证、后落库**）与
   `POST /api/devices/credentials/test`（**只验证、绝不落库**，供向导"测试成功才能继续"用）。
   除这两条外，**任何**路由的扁平 JSON 里出现口令形状的字段名（同一条正则）⇒ `400 bad_request`，
   且**审计只记"字段名形状"不记值**。
   ⚠️ **两条路由必须共用同一套验证与分类**（`CredentialValidation`）——各写一份必然漂移，
   而症状是"测试说能通、写入却失败"，是最难查的一类不一致。
   ★★ 用户追加裁定：**"不需要这种口子，只需要简单地要求凭证必须当前可用。"**
   ⇒ 于是它是一条**不变量**（不只是界面上一个按钮的禁用状态）：任何把口令写进凭据库的
   路径，前面都必须有一次"拿它去设备上认证"。
   ⇒ 落成一张静态网 `CredentialWritePathScanTest`：扫 app 的 main 源，**每一处**写凭据的
   调用点前面都必须有一次 `CredentialValidator.validate(...)`，且**写入口的文件清单与
   处数都钉死**（多一处 = 多了一条落库路径；少一处 = 判据自己坏了 ⇒ 网变恒绿）。
   运行期用例证明不了"没有绕过它的路" —— 这张网补的正是那一条。
3. **响应体永不回显**：凭据路由的响应只有 `{id, key, username_len, password_len, stored:true}`
   （★ 连 `username` 都不回显 —— 它也是自由文本，且 UI 手上本来就有用户刚输入的值）。
   一条断言：任何响应体里**不出现**提交过的口令（含 base64/URL 编码形态）。

---

## §4 ③ 信任锚的流程

### 4.1 全流程（4 步 + 2 个显式动作）

★ **顺序在 t73 之后变了，而且是必须变**：锚（指纹确认）**先于**凭据。
理由见 4.3 —— 凭据现在要"先测后写"，而**测试必须把口令发出去**，
没有一个已确认的对端身份锚，我们**拒绝**把口令发给"自称是它"的任何人。

```
① 填连接信息        POST /api/devices              {id,host,port,vendor,model}     ⇒ 200（表里有它了，state=PENDING_TRUST）
② 取指纹（只握手）  POST /api/devices/trust/probe  {id}                             ⇒ 200 {algorithm,fingerprint,seenAt}
   ★ 界面展示指纹（完整 hex + 便于口头核对的短指纹）+ 提示"与设备控制台核对"
   ★ 这一步**一个字节的凭据都不发**（只做 KEX，不认证）
③ 人工确认          POST /api/devices/trust/confirm {id,fingerprint}                ⇒ 200（写进该设备自己的锚）
   ★ confirm **必须回传界面看到的那个指纹**（防盲签，同 t65 的 digest 规则）
④ 测试凭据          POST /api/devices/credentials/test {id,username,password}       ⇒ 200（**只验证，不落库**）
   ★ 测通才允许走下一步（用户要求"测试成功可通才能继续"）
⑤ 写入凭据          POST /api/devices/credentials  {id,username,password}          ⇒ 200（进凭据库，不回显）
   ★ 这条路由**自己也验一遍**（验证不过 ⇒ 422 且不落库）：向导那道闸是体验，
     服务端这道闸才是事实 —— 否则绕过界面直接 POST 就能把一份错的凭据写进去
                          ↓
              （可选）撤销：DELETE /api/devices/trust?id=<id> ⇒ 200（回到 PENDING_TRUST，不删设备/凭据）
```

### 4.2 ★ 那一步"取指纹"到底做了什么（必须定死）

- **是**：一次 TCP 连接 + SSH/Netconf **握手**，读到对端主机密钥，**断开**。
- **不是**：不做任何 `get`/`get-config`/`edit-config`，不建立会话（不消耗设备 RPC 预算），
  **不改变纳管状态**（设备仍是 `PENDING_TRUST`），**不写信任库**。
- ⇒ 所以它与"纳管"的先后是：**probe ← 纳管** 可以，**probe ⇒ 纳管** 不行。
  纳管发生在 **④ 确认** 那一刻（此前任何触发/执行都拿不到它，见 4.4）。
- ★ 它**仍然是一次设备访问**（有人会把它当"只是看看"）⇒ 必须**留审计**（`device.trust.probe`），
  且与巡检共用**每设备在飞闸**（正在跑巡检 ⇒ `409 inspection_running`）：避免"扫描的同时又去握手"
  让设备侧看到两路连接（也让"谁在碰这台设备"始终只有一条线）。

### 4.3 ★★ 一处**顺序冲突**：用户口述是"先取指纹、后填凭据"，但现有连接路径**要求先有凭据**

技术上，SSH 的主机密钥交换发生在**认证之前** ⇒ "只握手不认证"是**可以**做到的。
但本仓现有连接路径（`DeviceRegistry.decide` → 凭据 → 传输层）**把凭据当作建连前置**，
而**本笔不许改代码** ⇒ 本设计按 **"② 先存凭据 → ③ probe"** 落地。

★ 若产品坚持"先看指纹再输密码"的体验（这在安全上**更好**：不必把口令先交给一个未验证的对端），
需要的改动**很小但必须动 southbound**：
`NetconfConnectConfig`/`NetconfChannel` 暴露一个 **只做 KEX、不认证** 的入口
（例如 `probeHostKey(host, port): HostKeyFingerprint`），然后 probe 路由改调它、凭据顺序可以后置。
⚠️ **这是本笔发现的"必须先改代码才能做到某个说法"的地方** —— 按纪律**停在文档里报 Lead**（§11 的 P2），
不在本笔顺手改。

#### 4.3.1 后记：这个改动后来真的做了，于是顺序**反过来**了（不再是可选项）

上面那段"报 Lead"的改动已经落地（`HostKeyProbe`：只做 KEX + 取指纹，**零次认证**，
由 `HostKeyProbeTest` 在**线缆层**断言"认证回调 0 次"）⇒ 现在：

- 向导/文档的顺序是 **① 连接信息 → ② probe → ③ confirm → ④ 测试凭据 → ⑤ 写入凭据**；
- ★★ 而"先存凭据再 probe"这个旧顺序**已经不可行**了：凭据现在要"先测后写"，
  测试必然要把口令发出去，**没有已确认的锚时我们只有一个回答** ——
  `422 credential_no_trust_anchor`（见 6.5）。这不是保守，是 4.3 自己写的理由：
  "不必把口令先交给一个未验证的对端"。
- ⇒ 于是"顺序冲突"从"体验取舍"变成了**结构约束**：锚是凭据测试的前置。
  任何把凭据步骤提前的改动都会立刻撞上这个 422（而不是安静地降级成"不校验对端"）。

### 4.4 信任锚存哪、谁写、可不可撤销

| 项 | 决定 | 理由 |
|---|---|---|
| 存哪 | **该设备自己的文件**（`hostKey.fingerprints=<algo>:<hex>`），**不用全局 known_hosts** | 一处事实来源；删设备即删锚（不留孤儿行）；与配置设备的 `known_hosts/fingerprints/tofu` 三选一并存，动态设备**只**允许 `fingerprints` |
| 谁写 | 只有 `POST /api/devices/trust/confirm`（能力 `device.manage`），且必须回传**看到的**指纹 | 防盲签；人工动作有审计主体 |
| 可撤销 | ✓ `DELETE /api/devices/trust?id=` ⇒ 回 `PENDING_TRUST`（不删设备、不删凭据） | "撤销信任"是运维的常规动作（换板卡/重装系统后对端密钥会变） |
| 指纹不符 | ★ `409 host_key_mismatch`，响应体**照抄** `NetconfHostKeyException` 的口径（是什么/不是什么/三条处置/**不要把指纹写进信任库**） | 沿用既有文案，不另起一套（Lead 明写的底线②） |
| 改锚（override） | ★ **不提供**。要改锚 = 撤销信任 → 重新 probe → 重新确认（**三个显式动作**，各有审计） | "一键接受新指纹"正是中间人攻击最想要的按钮；把它拆成三步，让"我在换掉一个不再可信的锚"这件事必须被人**意识到** |
| "跳过校验"选项 | ★ **不存在**。动态设备**不接受** `tofu=true`（即使全局配置里开了）；锚是必需字段，缺失 ⇒ 拒连（沿用 `HOST_KEY_UNCONFIGURED`） | §9.2 原话"不会退回'不校验对端'"；TOFU 的"第一次就是错的"问题在这里**不能**靠配置开关来省事 |

### 4.5 `PENDING_TRUST` 的设备被触发扫描 ⇒ 回答什么状态码

- 决定：**409 `trust_not_confirmed`**（**不是 404**）。
- 理由：404 的用途是"**不泄露存在性**"（未纳管与不存在**刻意不分**，§1.2/契约 §5.4）。
  而 `device.read` 的持有者**本来就能在设备列表里看到它**（`trust: "PENDING_TRUST"`）
  ⇒ 这里不存在"泄露"问题；此时给 404 只会让运维以为"设备没保存"，
  而真正该做的是去确认指纹 ⇒ 409 + 明确指路（`required: "trust.confirm"`）**更有用且不牺牲什么**。
- ⚠️ 反向对照：对**完全没有** `device.read` 能力的调用方，这个设备**不出现**在它的列表里，
  触发时也**不**因"它存在"而得到不同的码（对该调用方，表里表外的差别被能力层抹平，
  与 t64/t65 的既有纪律一致）。

---

## §5 ④ 主体与能力

### 5.1 新增 4 个能力（沿用 t64 的 `ApiCapability` + `ceilingOf`）

| wire 名 | 覆盖什么 | `ceiling(human)` | `ceiling(agent)` |
|---|---|---|---|
| `device.read` | 列设备、看单台、看状态（纯读） | ✓ | ✓ |
| `device.manage` | 加设备 / 删设备 / 探指纹 / 确认指纹 / 撤销信任 | ✓ | ✗ |
| **`device.credential.write`** | 写 / 覆盖凭据（**含给已有设备换口令**） | ✓ | ✗ |
| `device.request` | **Agent 发起**一次设备变更的申请（不落任何变更） | ✓（人也可用来做双重确认） | ✓ |

⇒ `ceilingOf(AGENT)` 变成 `{inspection.read, inspection.request, device.read, device.request}`：
**"Agent 改设备表每次要单次审批"不是流程约定，是能力上不可达**（它没有 `device.manage` /
`device.credential.write`，而令牌文件只能与上限**求交**）。

### 5.2 ★★ 为什么必须把"写凭据"从"改设备表"里拆出来

不是"权限粒度好看"，而是**风险不对称**，且**最坏后果发生在设备侧**：

| 动作 | 最坏后果 | 谁受害 |
|---|---|---|
| 加一台设备（`device.manage`） | 我们的表里多一条没人用的记录；审计里多一条 | **我们的表** |
| 删一台设备（`device.manage`） | 少一台可扫的设备；可在别处重建 | **我们的表** |
| ★ **覆盖一台已有设备的凭据**（`device.credential.write`） | 之后**所有**对该设备的连接都走**别人的账号/口令** ⇒ 要么（a）把设备让给攻击者（他此后看到/改的一切都是他想要的），要么（b）让设备不可达（DoS）。**我们的表一个字节都没变，防线看起来完好** | **设备侧**（以及设备承载的业务） |

⇒ 三条推论：
1. **拆能力**：可以让某些运维角色"能加设备、不能换凭据"，也让审计/审批能按能力分档（后者见 5.3 的挑战）。
2. **覆盖必须是"有意识"的**：审批"覆盖已有凭据"的申请时，**必须回传挑战**（`confirm=<deviceId>`）——
   光点"批准"不算（同 t65 的 digest 防盲签，但更强：它强迫批准人**把设备 id 打出来**）。
3. **凭据写入是敏感写入**：即便它是"我们自己的文件"，也**单独审计**（§7），且 UI 显式提示
   "此操作会替换该设备当前凭据，之后所有连接都用新账号"。

### 5.3 审批：**复用 t65 的 store，泛化成"带 kind 的申请"**

| 项 | 决定 | 理由 |
|---|---|---|
| 复用还是新开 | ★ **复用同一个 `ApprovalStore`，泛化出 `kind`**（`inspection` 保留给 t65；新增 `device.add` / `device.delete` / `device.trust.confirm` / `device.credential.write`） | 新开一类要把"四条并发竞争 + 两个过期 + 单次 claim + 失败不归还"**复制一遍** ⇒ 必然分叉（t65 里把设备预检抽成一份、JSON 发射器复用，都是同一条理由） |
| 批准人身份 | ★ **同一个 `ApproverIdentity` 类型**，**不许**新开"设备批准人" | 类型级保证（"Agent 不可能构造出批准人"）是**一个**证明；新开一个类型就等于把那个证明再做一遍，而"两套等价实现"里总有一套会先腐化 |
| 待批列表 | 同一个待批列表（人只在一个地方批准），条目带 `kind` | 审批是**一个人的工作台**，分成两个列表会让人漏看 |
| 窗口 | 巡检：待批 5 分钟 / 票 60 秒（**不变**）；设备变更：待批 **30 分钟** / 票 **10 分钟** | 加设备的审批常常要**去机房/控制台核对指纹**，5 分钟不够；而票仍要短（"现在做"） |
| 执行者 | **申请人自己** `POST /api/device-requests/execute`（票期内），同 t65（批准≠执行） | 让"批准"这一下不直接落变更；两份审计（谁批的 / 谁执行的） |
| 覆盖凭据的挑战 | `approve` 必须带 `confirm=<deviceId>`；不符 ⇒ `409 challenge_mismatch` | 见 5.2 |
| 单次与不归还 | ★ 同 t65：claim（CAS）在**执行之前**；**执行失败不归还** | 一致优先；⚠️ 诚实注记：设备变更的"本地失败"其实**分得清**（文件系统原子写：要么落地要么没落地），故 t65 那条理由（"分不清设备有没有被碰到"）**在这里不成立** —— 但仍选"不归还"，因为**替代方案（失败后可复用票）会开一个"长期通行证"的口子**，而它的收益只是"少点一次批准"。★ 缓解：把**本地可判定的前置条件**放在 `claim` **之前**（同 t65 的 precheck-before-claim）⇒ 幂等冲突（设备已存在、id 非法、配置设备不可删）**不会烧票** |

### 5.4 路由 → 能力对照（实现时的唯一事实来源）

| 路由 | 能力 | 说明 |
|---|---|---|
| `GET /api/devices` | `device.read` | 列表 + 状态 |
| `POST /api/devices` | `device.manage` | 加设备 |
| `DELETE /api/devices` | `device.manage` | 删设备 |
| `POST /api/devices/trust/probe` | `device.manage` | 探指纹（**一次握手**） |
| `POST /api/devices/trust/confirm` | `device.manage` | 确认指纹 |
| `DELETE /api/devices/trust` | `device.manage` | 撤销信任 |
| `POST /api/devices/credentials` | **`device.credential.write`** | 写/覆盖凭据（**先验证**） |
| `POST /api/devices/credentials/test` | **`device.credential.write`** | 只验证凭据（**绝不落库**） |
| `POST /api/device-requests` | `device.request` | Agent 发起申请 |
| `GET /api/device-requests` | `approval.decide` | 列待批（**Agent 看不到**，同 t65） |
| `GET /api/device-requests?id=` | **本人或 `approval.decide`** | 轮询自己那条（Agent 不瞎） |
| `POST /api/device-requests/approve` \| `reject` | `approval.decide` | 批准/拒绝（**只有人能**） |
| `POST /api/device-requests/execute` | `device.request` + **必须是申请人** | 领票执行 |

### 5.5 不许绕过的类型级保证（逐条说清"怎么绕不过"）

1. `ApprovalStore.decide(id, by: ApproverIdentity, ...)` 全项目**唯一**决定入口（t65 已钉：构造函数 private +
   全仓扫描断言 `ApproverIdentity(` 只在定义文件里）。
2. 本笔新增的**申请**路径（`POST /api/device-requests`）与**执行**路径（`/execute`）**都不接受** `ApproverIdentity`，
   它们只接受 `AuthenticatedCaller` ⇒ **申请者与执行者都无法自批**。
3. Agent 侧不可能拿到该身份：`ceiling(agent)` 不含 `approval.decide`，且 `of()` **再核一遍来源**
   （t65 的第二层：防手搓 `AuthenticatedCaller`）⇒ 新增能力**不动**这条。
4. ★ **新增能力的 `ceiling` 表本身就是断言**：一条"agent 令牌在任何路由上都不会得到 200/202 的写结果"
   的用例（对上面 4 条 `device.manage`/`device.credential.write` 路由逐条探测 ⇒ 403 `missing_capability`）。

---

## §6 ⑤ 路由契约（逐字规格）

### 6.1 ⚠️ 先说形状：`{id}` 做不到（t65 已踩过一次）

`WebServer.register(method, path, handler)` 是**精确匹配、没有任何通配**
（`host/src/main/kotlin/com/oecm/host/web/WebServer.kt`；t65 的 §11.1 记了同一件事）。
⇒ **id 走 body（写类）与查询串（读/删类）**，**语义与状态码逐条不受影响**。
★ 形状集中在**一张路径常量表**里，将来 `WebServer` 支持通配时按同一张表替换。

### 6.2 端点总表

| 方法 | 路径 | 能力 | 成功 | 语义 |
|---|---|---|---|---|
| GET | `/api/devices` | `device.read` | **200** `{devices:[…],count}` | 列表（含 `source`/`trust`/`credential`/型号等**只读事实**） |
| POST | `/api/devices` | `device.manage` | **200** `{id,state:"PENDING_TRUST",…}` | 加设备（**同步落文件** ⇒ 200，不是 202） |
| DELETE | `/api/devices?id=<id>` | `device.manage` | **200** `{id,deleted:true,credentialRemaining:false}` | 删设备（连带凭据） |
| POST | `/api/devices/trust/probe` | `device.manage` | **200** `{id,algorithm,fingerprint,short,seenAt}` | 只握手取指纹（**不改纳管状态**） |
| POST | `/api/devices/trust/confirm` | `device.manage` | **200** `{id,trust:"CONFIRMED",fingerprint,confirmedAt}` | 写信任锚（必须回传看到的指纹） |
| DELETE | `/api/devices/trust?id=<id>` | `device.manage` | **200** `{id,trust:"PENDING_TRUST"}` | 撤销信任（不删设备/凭据） |
| POST | `/api/devices/credentials/test` | **`device.credential.write`** | **200** `{id,tested:"true",stored:"false",username_len,password_len}`；验证不过 **422** `{error:<四类之一>,message}` | 只用这份凭据认证一次（**绝不落库**） |
| POST | `/api/devices/credentials` | **`device.credential.write`** | **200** `{id,key,username_len,password_len,stored:true}`；验证不过 **422**（同上，**且不落库**） | 写/覆盖凭据（**不回显**；**先验证后落库**） |
| POST | `/api/device-requests` | `device.request` | **202** `{requestId,kind,state:"PENDING",expiresAt,digest}` | Agent 发起设备变更申请 |
| GET | `/api/device-requests` | `approval.decide` | **200** `{requests:[…],count}` | 列待批（Agent ⇒ 403） |
| GET | `/api/device-requests?id=<id>` | 本人或 `approval.decide` | **200** `{…}` | 轮询自己那条 |
| POST | `/api/device-requests/approve` \| `/reject` | `approval.decide` | **200** `{requestId,state:"APPROVED"\|"REJECTED"}` | 批准/拒绝 |
| POST | `/api/device-requests/execute` | `device.request` + 申请人本人 | **202** `{requestId,state:"RUNNING"}` | 领票执行 |

### 6.3 请求体（**只收扁平 `{字符串:字符串}`**，≤4KB；不在查询串里放口令）

```jsonc
// POST /api/devices
{ "id":"PORT9", "host":"10.1.2.9", "port":"830", "vendor":"acme", "model":"OXC-1" }

// DELETE /api/devices?id=PORT9              （id 走查询串：DELETE 带 body 的实现/代理差异太大）
// POST /api/devices/trust/probe
{ "id":"PORT9" }
// POST /api/devices/trust/confirm
{ "id":"PORT9", "fingerprint":"SHA256:AbCd…" }        // ★ 必须是界面展示过的那一个
// DELETE /api/devices/trust?id=PORT9
// POST /api/devices/credentials
{ "id":"PORT9", "username":"ops-ro", "password":"…" }  // ★ 只在这一条路由上被接受
// POST /api/device-requests
{ "kind":"device.add", "id":"PORT9", "host":"10.1.2.9", "port":"830", "vendor":"acme", "model":"OXC-1",
  "reason":"新增接入" }
{ "kind":"device.credential.write", "id":"PORT9", "username":"ops-ro", "password":"…" }
// POST /api/device-requests/approve
{ "id":"req-…", "digest":"sha256:…" }                  // 覆盖凭据时另需 "confirm":"PORT9"
// POST /api/device-requests/execute
{ "id":"req-…" }
```

★ 三条处置规则（都可检查）：
1. **口令只在** `POST /api/devices/credentials`、`POST /api/devices/credentials/test`
   与 `POST /api/device-requests`（`kind=device.credential.write`）**三个**位置被接受；
   **其它任何**路由的 body 里出现口令形状的**键名** ⇒ `400 bad_request`（§3.4）。
   ⚠️ 三条路口的审计**一律只记长度**（原文与散列都不记）——"测试"这条路拿到的口令最"半途"，
   但它进审计的东西与写入路径**一模一样**，不因为"反正没存"就放松。
2. 口令**不许**出现在查询串（会被日志/历史/Referer 带走）⇒ 带口令的请求一律 **POST body**。
3. 申请体里带口令 ⇒ ★ 它的原文**同样进凭据库/内存**，但**审计只记长度**；
   ⚠️ 且**审批人看不到口令**（待批列表里只有 `id/kind/host/username_len/password_len`）——
   人批准的是"**让 Agent 给 PORT9 换凭据**"，不是"批准这个具体口令"（他看不到，也就不可能核对它）
   ⇒ 这条**必须写进审计与 UI**，否则"批准"会给人一个错误的安心感。

### 6.4 响应体（`WebResponse` + `quote`；不引 JSON 库；错误信封沿用 `{"error":…,"message":…}`）

```jsonc
// 200 GET /api/devices
{"devices":[
  {"id":"PORT9","source":"dynamic","host":"10.1.2.9","port":"830","vendor":"acme","model":"OXC-1",
   "trust":"CONFIRMED","fingerprint":"SHA256:AbCd…","credential":"PRESENT","createdBy":"operator",
   "createdAt":"2026-10-13T10:00:00Z"},
  {"id":"MOCK1","source":"config","host":"127.0.0.1","port":830,"vendor":"Huawei","model":"TKP1OM256",
   "trust":"CONFIRMED","fingerprint":"","credential":"PRESENT","createdBy":"config","createdAt":""}
 ],"count":"2"}
// 200 POST /api/devices/trust/probe
{"id":"PORT9","algorithm":"SHA256","fingerprint":"SHA256:AbCd…","short":"Ab:CD:…","seenAt":"2026-10-13T10:01:00Z"}
// 200 POST /api/devices/credentials —— ★ 只有长度，没有任何回显
{"id":"PORT9","key":"PORT9","username_len":"7","password_len":"12","stored":"true"}
// 200 POST /api/devices/credentials/test —— ★ 同样只有长度；stored 明确说"没存"
{"id":"PORT9","tested":"true","stored":"false","username_len":"7","password_len":"12"}
// 422 凭据验证不过（四类之一；此处是"口令被拒"）
{"error":"credential_auth_failed","message":"设备拒绝了这个用户名/口令（对端身份已核对通过）：请确认账号存在、口令正确、且该账号允许口令登录。"}
// 409 指纹不符（口径照抄 NetconfHostKeyException 的三条处置）
{"error":"host_key_mismatch","message":"对端指纹与已确认的锚不符：…（三条处置：①优先按已知的专线/跳板排除中间人 ②在设备控制台核对指纹 ③若确属正当变更：撤销信任→重新探指纹→重新确认。⚠️ 指纹不符时**不要**把它写进信任库）",
 "seen":"SHA256:AbCd…","anchored":"SHA256:9999…"}
```

### 6.5 状态码逐个定死

| 码 | `error` | 何时 | 备注 |
|---|---|---|---|
| **400** | `bad_request` | body 非扁平 JSON / 缺字段 / 字段超长 / id 形状非法 / **口令形状字段出现在非凭据路由** | 错误信息**不回显**口令（既有 `AppConfig` lint 同纪律） |
| **401** | `unauthorized` | 令牌缺失/错误 | 由 `HttpApiServer` 在**路由之前**处理（本设计不介入） |
| **403** | `missing_capability` | 令牌有效但能力不足（**Agent 打写类路由**） | body 带 `required`/`source`（不回显令牌）—— 这是"Agent 每次要审批"的**对外可见代价** |
| **422** | `credential_no_trust_anchor` | 这台设备**还没确认过锚**就来测/写凭据 | OECM **拒绝**把口令发给身份未确认的对端；指路"先走 ② ③"（4.3.1） |
| **422** | `credential_host_key_failed` | 对端出示的密钥与已确认的锚**不符** | ★ 处置是**停手带外核对**（可能中间人），不是重试；文案与 `host_key_mismatch` 同口径 |
| **422** | `credential_auth_failed` | 对端（身份已核对）拒绝了这个用户名/口令 | 处置是**改账号/口令** —— 与上一行是**相反**的动作，故必须是两个码 |
| **422** | `credential_unreachable` | 连不上设备（网络/端口/NETCONF 服务） | 含义是"这份凭据**根本没被验证过**"，不能据此认为它可用 |
| **404** | `no_device` | 设备不在表里（**与"不存在"不分**） | 与 t64/t65 的 `unknown_device`/`no_request` 同纪律 |
| **404** | `no_request` | 申请 id 不存在 / 不属于你 | 不区分二者 |
| **405** | `method_not_allowed` | 路径在、方法不符 | 由 `HttpApiServer` 统一 |
| **409** | `device_exists` | 加设备时 id 已占用（含并发） | body 带 `createdBy`/`createdAt`（信息不丢） |
| **409** | `device_from_config` | 试图删/改**配置里**的设备 | "删了重启又回来"比拒绝更糟 |
| **409** | `trust_not_confirmed` | 设备还在 `PENDING_TRUST`（§4.5） | 不是 404（持有人看得到它） |
| **409** | `host_key_mismatch` | probe 到的指纹与已确认的锚**不符** | **不提供 override**；要改锚走撤销→重探→重确认 |
| **409** | `fingerprint_mismatch` | confirm 回传的指纹 ≠ 刚探到的那个 | 防盲签（同 t65 的 digest 规则） |
| **409** | `credential_exists` / `credential_missing` | 覆盖已有凭据却没走挑战；或设备没有凭据就 probe | 后者指路"先 POST /credentials" |
| **409** | `challenge_mismatch` | 覆盖凭据的批准没回传/回错了 `confirm` | 见 5.2 |
| **409** | `inspection_running` | 该设备正在被扫描（probe 与执行共用每设备在飞闸） | **409 优先于 429** |
| **409** | `already_decided` / `expired` / `ticket_expired` / `already_consumed` / `not_approved` | 审批家族（**与 t65 逐字相同**） | 复用同一套 store ⇒ 码不变 |
| **429** | `too_frequent` | probe 距上次不足 `oecm.device.probeMinIntervalMs`（默认 0） | 带 `Retry-After`；**409 优先** |
| **500** | `internal_error` | handler 抛异常 | 无堆栈（`HttpApiServer` 统一） |

★ 202 vs 200 的口径**照旧**：**触发类**（开始一件异步的事：Agent 的 `/execute`）202；
**状态变更类**（加/删设备、确认指纹、写凭据）是**同步完成**的 ⇒ 200。
（审批链的 `POST /api/device-requests` 是"登记一件待批的事"⇒ 202，与 t65 一致。）

---

## §7 ⑥ 审计（§9.1）

### 7.1 事件表（每条都写：动作 / 主体 / 结果 / 关键 detail）

| 事件 | `action` | 主体 | `result` | 关键 `detail` |
|---|---|---|---|---|
| 加设备 | `device.add` | 操作者（人）或**执行申请的 Agent** | `ok` / `failed:<code>` | `device`、`host`、`port`、`vendor`、`model`、`source=dynamic`、`via`、`request_id`（若来自申请） |
| 删设备 | `device.delete` | 同上 | `ok` / `failed:<code>` | `device`、`credential_deleted`(true/false)、`credential_remaining`、`request_id` |
| 探指纹 | `device.trust.probe` | 谁探的 | `ok` / `failed:<code>` | `device`、`algorithm`、`fingerprint`（**公钥hash，可记**）、`short`、`seenAt` |
| 确认指纹 | `device.trust.confirm` | 谁确认的（**必须是人的动作**） | `ok` / `failed:host_key_mismatch` / `failed:fingerprint_mismatch` | `device`、`fingerprint`、`anchored`（不符时**两个都记**）、`request_id` |
| 撤销信任 | `device.trust.revoke` | 操作者 | `ok` | `device`、`previous_fingerprint` |
| **写/覆盖凭据** | `device.credential.write` | 操作者或执行申请的 Agent | `ok` / `failed:<code>` | `device`、`key`、`username_len`、**`password_len`**、`overwrite`(true/false)、`request_id` |
| 删凭据（随删设备） | `device.credential.delete` | 同上 | `ok` / `failed:<code>` | `device`、`key` |
| Agent 申请 | `device.request` | 申请人（Agent 或人） | `pending` / `refused:<code>` | `request_id`、`kind`、`device`、`host`、`username_len`、`password_len`、`reason_len` |
| 批准/拒绝 | `device.approve` | **批准人** | `approved` / `rejected` / `failed:<code>` | `request_id`、`kind`、`device`、`requested_by`、`requested_source`、`challenge_ok` |
| 执行 | `device.execute` | **申请人** | `accepted` / `failed:<code>` | `request_id`、`kind`、`device`、`approval_ref` |

### 7.2 五条纪律（逐条对应本仓已立的规矩）

1. **失败也留痕**（t53）：`failed:<code>` 覆盖 400/403/404/409/429 的每一种。
2. ★★ **自由文本只记长度**（t65）：
   - `password_len`、`username_len`（凭据）／`reason_len`（申请理由）／`note_len`（拒绝备注）；
   - **没有任何一处**记 `password`、`username`、`password` 的 base64/URL 编码形态；
   - 一条断言：**提交过的口令**在整份审计里**不出现**（含编码形态）。
3. **凭据不进 detail**（§9.2）：连"口令的散列"都不记（散列对短口令可爆破，且会变成"口令的指纹"
   —— 一旦泄漏就能离线验证猜想）。
4. ★ **指纹可以记**（它是**公钥**的散列，不是秘密；记下来正是为了事后核对"当时信任的是哪把钥匙"）。
   指纹**不符**时**两个都记**（seen + anchored）—— 这是排查中间人的第一手材料。
5. **删设备不删历史**：审计里 `device` 是**字符串**，不是外键 ⇒ 删表项动不到它；
   ★ 并且**不提供**任何"按设备删除审计"的 API（append-only）。一条用例：
   加设备 → 删设备 → **`device.add` 仍在**（且 `device.delete` 也在）。

### 7.3 能互相关联（这是审批链的全部价值，与 t65 同构）

- 一次"Agent 申请 → 人批准 → Agent 执行加设备"至少 4 条：`device.request` / `device.approve` /
  `device.execute` / `device.add`，**共用 `request_id`**；
- 全部带 `via="http"`、`tool="oecm-http-api"`、`api="1"`（R17 的"工具/版本"）；
- 执行条带 `approval_ref=<request_id>` ⇒ 从任一 id 出发都能串出
  "**谁要的 → 谁批的 → 谁执行的 → 结果**"。

---

## §8 ⑦ ★★ 删掉 §9.7 之后的替代说明（本笔最要紧的一节）

### 8.1 删掉的到底是什么（先精确定义，免得"删了个名字，留了个影子"）

| 删掉 | 具体 |
|---|---|
| `DeviceWhitelist` 整层 | IP 段 + 厂商 + 型号**合取**的准入判定 |
| `DeviceRegistry.decide` 里的两处调用 | `whitelist.preCheck(host)` 与"厂商/型号未知即拒" |
| 四个 `RefusalReason` | `IP_NOT_ALLOWED` / `VENDOR_NOT_ALLOWED` / `MODEL_NOT_ALLOWED` / `MODEL_UNKNOWN` |
| 两个配置键族 | `admission.segments` / `admission.vendors.*` |
| 三处"解释它"的文案 | `DeviceProfile.kt` 的两处 `fixHint`（点名 §9.7）与 `Main.kt:247` 的诊断行 |

★ **保留**：档案（第一层）**一字不动** —— "这台是哪台、用什么凭据、信不信对端"仍在。

### 8.2 ★ 谁在约束"能打哪些设备"（逐条：**A 挡 X 但挡不住 Y，Y 由 B 挡**）

| 控制 | 挡住什么 | ★ 挡不住什么 | 谁接住"挡不住的" |
|---|---|---|---|
| **设备表（读法 A：表即准入）** | 随手把系统指向一个**从未登记**的地址（必须先显式新增 + 留痕） | 有 `device.manage` 的人**登记的就是一台恶意目标** | 审计（事后）+ 令牌发放纪律（事前，见 P10） |
| **凭据（§9.2 最小权限账号）** | 没有账号的机器**根本连不上**；账号权限之外的配置**改不动**（设备侧 ACL） | ★ 持有凭据的人**可以把系统指向任意 IP**（原来被 IP 段挡住 —— **这正是本笔放弃的那一块**）；凭据本身被泄漏 | 主机密钥校验（下一条）挡"对端不对"；审计挡"事后不知" |
| **主机密钥校验（+ 人工确认指纹）** | 中间人；误连到"另一台长得像的机器" | **"第一次就是错的"**（TOFU 的固有性质：第一次没有可比的锚） | **人工与设备控制台核对**（底线②，唯一接得住它的东西）；撤销→重探→重确认三步 |
| **审计（§9.1）** | "事后查不到"（含失败、含指纹、含谁批的） | **事前与实时**：它不是阻断点 | 能力（写类路由 agent 不可达）+ 审批（人必须点）+ 在飞闸 |
| **Agent 逐次审批** | Agent **自作主张**改设备表（能力上不可达 ⇒ 必须有人批） | **人橡皮图章**（看都没看就点批准） | 待批列表**如实显示**发起者/来源/kind/影响 + 覆盖凭据的**挑战**（强迫打出设备 id）+ 审批窗口短（30 分钟） |
| **在飞闸 + 最小间隔** | 同一台设备被并发打/连点打（409/429） | "慢慢打"（持续低频骚扰） | 审计的**可聚合**（"谁在反复 probe 这台"）—— ⚠️ 但没有自动告警，见 §10 |

★ **禁止的写法**："有这五样就够了"。上面每一行的第三列都是**真实存在的洞**。

### 8.3 ★★ 这次删除【放弃了什么】（四条，写清楚）

1. **空间边界没了**："能打的地址范围"从"配置里写死的 IP 段"变成
   "**设备表里的条目 + 凭据能认证到的机器**"。⇒ 前者是**结构性**的（一个配置文件改错也越不过），
   后者是**流程性**的（有权限的人就能登记新目标）。
2. **厂商/型号不再是准入条件**，于是 `MODEL_UNKNOWN` 那条 **fail-closed 绊线**（"型号未知 ⇒ 先去量设备"）
   一起消失。⇒ 替代（必须做）：设备视图**如实显示**"型号未知"、**probe 必做**（它要求设备真的回应）、
   审计记下 `model` 当时的值（事后能看出"这台从来没量清楚过就纳管了"）。
3. **排错语言少了一条**：`IP_NOT_ALLOWED`/`VENDOR_NOT_ALLOWED`/`MODEL_*` 这四个**机读原因 + 修法提示**
   是运维真实用过的（`fixHint` 写在代码里）。⇒ 删除时**必须**改写其余 `fixHint` 的措辞
   （尤其 §1.4 那句点名 §9.7 的"两者都拦不住中间人"），否则会留下**指向已删机制的说明**
   —— 那比没有说明更坏（运维会去找一个不存在的东西）。
4. ★ **新增了一个可写的准入面**：设备表本身。⇒ 攻击面从"改配置文件"（要 shell/root/文件权限）
   变成"调 API"（要**令牌 + 能力**）。这不是纯粹变好或变坏，而是**危险的载体换了个地方**：
   本笔补上的能力拆分 / 审批 / 审计 / 挑战，就是这次搬迁的**配套**，不是可选项。

### 8.4 为什么这次删除**可以**接受（论证，不是口号）

- 删白名单的合理场景是：**设备集合是动态的，且运营方就是设备方**（内网自建、同一拨人管两头）。
  在这种场景里，白名单是**装饰性**的：能改 `oecm.properties` 的人**本来就能**改白名单
  ⇒ 它拦不住有权限的人，只能拦住"手滑"。删掉它 = **承认现实，并把那个动作变成有审计、有审批的动作**。
  （★ 与 t63 推翻"HTTP 面永不触发"同一手法：**指出原控制的实际效力**，而不是抽象地比较安全等级。）
- ★ **反过来也要说清**：若场景是"设备集合固定，且**改配置文件的人 ≠ 有权纳管设备的人**"（托管/多团队），
  白名单是一层**真实的职责分离**，删它就是**安全降级**。
  ⇒ 那种场景下，本设计的补偿是：**把职责分离搬到令牌层**
  （谁拿 `device.manage` / 谁拿 `device.credential.write` / 谁拿 `approval.decide` 三者可分）；
  ★ 但它**只有在令牌发放本身有纪律时才成立** ⇒ 列为待拍 **P10**。

---

## §9 ⑧ 面板流程（DSH 客户端插件，R19 已裁定形态）

### 9.1 设备列表 → 设备专属视图

```
[设备]                                   ← 三屏之一（R19）
 ┌────────────────────────────────────────────────────────────┐
 │ ＋ 添加设备        （只有 device.manage 才显示这个按钮）      │
 ├────────────────────────────────────────────────────────────┤
 │ MOCK1   config    127.0.0.1  Huawei TKP1OM256  CONFIRMED   │  ← 点整行 ⇒ 专属视图
 │ PORT9   dynamic   10.1.2.9   acme   OXC-1      CONFIRMED   │
 │ PORT8   dynamic   10.1.2.8   acme   OXC-1     PENDING_TRUST │  ← 未确认：整行可见，但"扫描"不可用
 └────────────────────────────────────────────────────────────┘
（列出的字段全是后端给的**只读事实**；`source`/`trust` 原样显示，不自造中文状态名）
```

**设备专属视图**（点进去）：

| 区域 | 内容 | 纪律 |
|---|---|---|
| 身份 | id / source / host:port / vendor / model（**未知就显示"未知"**） | 不替后端推断型号 |
| 信任 | `trust` 原值 + 指纹（短形态供口头核对）+ 已确认时间 | `PENDING_TRUST` ⇒ 显示"未确认信任锚"，并给"探指纹/确认"入口 |
| 凭据 | `PRESENT` / `MISSING`（★ **没有"查看"按钮**，永远看不到口令） | 只有 `device.credential.write` 才能"设置/替换" |
| ★ 两个按钮 | 「**刷新**」= `GET /api/inspection-report`（**纯读**，不碰设备）/「**重新巡检**」= `POST /api/inspection/triggers`（打设备，202 后轮询） | 与 R19/t64 的分工**一字不改**；按钮的显隐由后端返回的**能力**决定 |
| 三个时间戳 | 报告 `startedAt` / 收到时刻 / 任务状态时刻 —— 语义**照旧**（t64 已定：`ReportHub` 按**收到时刻**定"最近一次"） | 不合并、不用本地时钟推断 |

### 9.2 加设备：4 步向导（与 §4.1 的路由一一对应）

```
第 1 步 连接信息    id / host / port / vendor / model            → POST /api/devices
第 2 步 取指纹      [取指纹]  →  展示 SHA256:AbCd…（完整）+ Ab:CD:…（短） → POST /api/devices/trust/probe
                   ★ 文案必须写："这会与设备**握一次手**（不读取任何配置）。
                     请把上面的指纹与**设备控制台**显示的指纹核对一致后再继续。"
第 3 步 确认        勾选"我已与设备控制台核对一致" → POST /api/devices/trust/confirm
                   ★ 勾选框是**人的动作**的显式载体（不是装饰）；不勾选则按钮禁用
                                 ↓
第 4 步 凭据        [测试连接] username / password → POST /api/devices/credentials/test
                   ★ **测通之前「完成（写入凭据）」是禁用的**（用户要求"测试成功可通才能继续"）
                   ★ 任何一个字段被改动 ⇒ 那份"通过"的回执**作废**，必须重测
                     （否则会出现"拿 A 测通、把 B 写进去"）
                   ★ 失败按 **422 的四个 code 分开说话**（4.3.1/6.5）：其中
                     `credential_host_key_failed` 的正确反应是**停手带外核对**，不是重试
                   [完成] → POST /api/devices/credentials（**服务端会再验一遍**；不含口令回显）
失败态              指纹不符 ⇒ **原样显示** §4.4 的三条处置 + "不要把指纹写进信任库"
```

★ 一步一屏、每步可停：任何一步失败都**不回滚**前面的步骤（第 1 步成功 ⇒ 设备已在表里，只是
`PENDING_TRUST`）—— "半途的设备"是**可解释、可继续、可删除**的，而不是一个神秘中间态。

### 9.3 删设备：必须确认，且说清连带影响

```
┌───────────────────────────────────────────────┐
│ 删除设备 PORT9？                               │
│ 这台设备将被**移出纳管**：                      │
│  · 它的凭据会一并删除（key=PORT9）              │
│  · 之后对它的巡检/触发将返回 404                │
│  · ★ 已经在跑的巡检**不会被中断**（跑完为止）    │
│  · 历史审计**保留**（不随删除消失）              │
│  · ⚠️ 若它是配置设备（source=config）⇒ 不可删除  │
│            [取消]   [确认删除]                  │
└───────────────────────────────────────────────┘
```

### 9.4 待批工作台（人）

- 一行：`kind`（`device.add` / `device.delete` / `device.trust.confirm` / `device.credential.write`）
  + `device` + **发起者与来源**（`requestedBy` / `requestedSource` 原值）+ 剩余有效期 + `reason`（纯文本）。
- ★ 覆盖凭据的申请：**多一个输入框**，要求批准人**手打设备 id**（挑战），不打就批不了。
  并且**明确显示**："看不到该口令（后端不回显）；你批准的是**让这个发起者**为该设备换凭据。"
- ★ 批准按钮回传 `digest`（t65 已立的防盲签），列表里的 `digest` 就是待批那一份。

### 9.5 UI 纪律（沿用，逐条对应既有规矩）

1. **不自造状态名**：`PENDING_TRUST` / `CONFIRMED` / `PRESENT` / `MISSING` 原样显示（可加中文注释，不替换）。
2. **不替后端判定**：能不能扫、要不要确认，都看后端返回的能力/状态；面板**不用本地时钟**推断过期。
3. `detail` 是**纯文本**（`DisplayText` 契约：不得含 markdown 记号 —— 已有的网会钉住新加的文案）。
4. 凭据表单：`type=password`、`autocomplete="new-password"`、**不进** `localStorage`/`sessionStorage`/
   `indexedDB`/cookie、提交后清空组件状态、失败时**不回显**输入值。
5. ★ 三个时间戳 + 「刷新 vs 重新巡检」的分工在设备专属视图里**保持**（t64 的口径），
   新增的字段（指纹、trust）**不改变**它们。

---

## §10 ⑨ ⚠️ 诚实边界：这套机制【不】防什么

| 不防 | 为什么 | 谁能挡住 |
|---|---|---|
| **有 `device.manage` 的人登记一台恶意/陌生目标** | 这正是本笔**放弃的那块边界**（原 IP 段能挡） | 令牌发放纪律（谁能拿到这个能力）+ 审计 |
| **批准橡皮图章**（人没看就点） | 审批链只保证"**有人**批过"，不保证判断独立 | 待批列表如实显示发起者/影响 + 覆盖挑战 + 短窗口 |
| **口令在浏览器侧被偷**（XSS/键盘记录） | 界面必须接收口令 ⇒ 输入路径存在 | 无第三方脚本、不回显、不落浏览器存储、HTTPS/回环 —— ⚠️ 但**输入路径本身**消灭不了 |
| **设备侧账号能做的一切** | §9.2 的最小权限账号是**设备侧 ACL** 的事 | 设备侧配置（不在本系统范围内） |
| **凭据文件被 root / 镜像快照拿走** | 0600 只防同机其它用户 | 把 `.dsh-home/` 排除出备份（运维手册）；可选 `OECM_CREDENTIAL_KEY` 加密（P4） |
| **删除清单项 ≠ 停止在飞任务** | `JobScheduler` 没有取消语义（§2.5） | 什么都没有 —— 这是**已知且刻意**的缺口（"紧急停止"是另一个功能） |
| **probe 的握手本身对设备的扰动** | 它是一次真实连接（不做 get，但设备会记一次登录/握手） | 在飞闸 + 最小间隔（429）+ 审计（可聚合"谁在反复探这台"） |
| **持续低频骚扰**（每次都在限额内） | 限流只防并发/连点 | **没有自动告警**（本设计不引入监控系统） |

★ **本笔属于哪一侧？天平往哪边挪了？**
用户的原则："**接口负责不递刀，§9 负责递了刀也伤不了人。两者防的不是同一件事。**"

- 本笔**两侧都有动作**：
  - **"不递刀"侧**：能力拆分（写凭据独立）、Agent 逐次审批、挑战回传、审计只记长度、响应不回显、
    指纹不提供 override、动态设备不接受 TOFU；
  - **撤闸侧**：删掉 §9.7 白名单（§8.3 的四条代价）。
- ⇒ **净效果**：把"**能打哪些机器**"的约束，从**配置层的静态边界**（结构性、与调用者无关）
  换成了**凭据 + 人 + 审计**（流程性、依赖令牌发放纪律）。
- ★ **所以本笔把天平往"递了刀也伤不了人"那一侧挪了一点** —— 而那正是 §9 的战场：
  **§9.7 的删除必须由 §9.2 的"最小权限账号"承接**（设备侧只给只读/必要权限），
  否则"能指向任意 IP"这件事就真的只是"能指向任意 IP"。这句话是本笔最想让维护侧看到的一句。

---

## §11 ★ 需要 Lead / 用户再拍的点

| # | 待拍 | 我的建议 | 影响面 |
|---|---|---|---|
| **P1** | 第 4 条的**读法**：A（表即准入，本设计）还是 B（表只是书签） | **A**（B 与底线②不可调和，见 §0.2） | 决定 3 个模块的闸门位置 |
| **P2** | ★ **probe 与凭据的顺序**：是否要"先看指纹再输密码"？ | 本笔按"先凭据后 probe"（零 southbound 改动）；若要另一种，需要 southbound 暴露**只做 KEX 不认证**的入口（**本笔不许改代码，故停在这里报**） | `southbound` 传输层 |
| **P3** | `admission.*` 遗留键 ⇒ **启动失败**还是告警？ | **启动失败**（"配置里写着、实际不生效"是最危险的静默） | 所有既有部署要改一次配置 |
| **P4** | 凭据库：明文 0600（默认）还是 `OECM_CREDENTIAL_KEY` 加密？ | 先明文 0600（与既有令牌文件同档），把加密列为下一步硬化 | 凭据库读写路径 |
| **P5** | 能力拆分是否认可（`device.manage` 与 `device.credential.write` 分开） | **拆**（§5.2） | 令牌文件第 4 列 + 所有写类路由 |
| **P6** | 设备变更的审批窗口（待批 30 分钟 / 票 10 分钟） | 取 30/10（核指纹要去机房） | `ApprovalStore` 参数 |
| **P7** | `PENDING_TRUST` 设备被触发 ⇒ **409** 还是 404？ | 409 `trust_not_confirmed`（§4.5） | 触发/执行的预检 |
| **P8** | 覆盖凭据的"挑战回传"是否够？（还是要**双人复核**） | 先挑战；若口令是生产账号，再加"双人"作为可选策略 | 审批 UI + 路由 |
| **P9** | 动态设备是否允许 `tofu`？ | **不允许**（锚是必需字段） | 传输层配置映射 |
| **P10** | ★ **谁拿 `device.manage` / `device.credential.write` / `approval.decide`**（令牌发放纪律） | 三者可分；**至少要有一份书面纪律**，否则 §8.4 的补偿不成立 | 运维流程（非代码） |
| **P11** | 是否允许"**手填指纹**"（不 probe，直接 confirm） | 允许（有人能从设备控制台抄），但同样要显式确认 + 审计；⚠️ 它比 probe 弱（我们没亲眼见过对端） | 路由（confirm 的 `source` 字段） |

---

## §12 报 DOC-EXCHANGE：[R24]（**只追加，校验前缀 md5**）

本节是**待追加到 `DOC-EXCHANGE.md` 末尾**的条目正文（该文件在**仓库根**、`.gitignore:37` 忽略，
故它**不在**本 worktree 的提交里 —— 追加动作与 md5 校验见报告）。

> ## [R24] 来自实现侧：**删掉 §9.7 白名单 + 前端动态管理 OXC（含界面收凭据）** —— 请规格侧同步
>
> ### 一、用户已拍定四条（其中两条是规格偏离）
> 界面可输用户名/口令（**偏离 R13「凭据是引用不是内容」与 §9.2**）；界面展示指纹 ⇒ 人工确认（＝显式 TOFU）；
> 人与 Agent 都能改设备表、**Agent 每次单次审批**；**remove whitelist**。
>
> ### 二、§9.7 的删除（**这是删一层已有控制**）
> 删掉 `DeviceWhitelist`（IP 段 + 厂商 + 型号合取）与四个机读拒绝原因
> （`IP_NOT_ALLOWED`/`VENDOR_NOT_ALLOWED`/`MODEL_NOT_ALLOWED`/`MODEL_UNKNOWN`），
> 以及 `admission.segments` / `admission.vendors.*` 两族配置键。**档案（第一层）不动。**
> 新准入面 = **设备表本身**（把设备加进表就纳管）—— 这是 Lead 的理解，**待用户确认**；
> 另一种读法（表只是书签、任何 IP 都能打）在实现侧文档 §0.2 里写了代价，本实现按前一种做。
>
> ### 三、★ 删掉之后，谁在约束"能打哪些设备"（**逐条：挡什么 / 挡不住什么**）
> 设备表挡"未登记的目标"，挡不住"有权限的人登记恶意目标"；
> 凭据挡"没有账号的机器"，**挡不住"持有凭据者把系统指向任意 IP"**（原 IP 段挡的正是这个）；
> 主机密钥校验挡中间人，挡不住"第一次就是错的"（TOFU 固有）⇒ 由**人工与设备控制台核对**接住；
> 审计挡"事后查不到"，挡不住事前与实时；Agent 审批挡"Agent 自作主张"，挡不住"人橡皮图章"。
>
> ### 四、★★ 这次删除**放弃了什么**（请规格侧记录，并在 §9 里更新承接关系）
> ① IP 段的**空间边界**没了（"能打的地址范围"由配置层静态约束变成"表里的条目 + 凭据能认证到的机器"）；
> ② 厂商/型号不再是准入条件 ⇒ `MODEL_UNKNOWN` 这条 **fail-closed 绊线**消失
> （替代：设备视图如实显示"型号未知" + probe 必做 + 审计记当时的值）；
> ③ 四个机读原因与修法提示消失 ⇒ 运维的排错语言少一条，且 §9.7 的**文案债**要还
> （`DeviceProfile.kt` 两处 `fixHint` 与 `Main.kt:247` 的诊断行点名了 §9.7）；
> ④ 新增**一个可写的准入面**（设备表）⇒ 危险载体从"文件权限"搬到"令牌 + 能力"，
> 故本笔配套做了能力拆分（写凭据独立成 `device.credential.write`）、Agent 逐次审批、审计与挑战回传。
> ★ **结论（请规格侧确认）**：§9.7 的删除**必须由 §9.2 的"最小权限账号"承接**，否则
> "能指向任意 IP"就真的只是"能指向任意 IP"。若维护侧认为 §9.7 是**职责分离**（改配置文件的人 ≠ 纳管设备的人），
> 那这次删除就是**安全降级**，需要把那份职责分离**搬到令牌层**（谁拿 `device.manage`/`device.credential.write`/
> `approval.decide`）并形成书面纪律。
>
> ### 五、请规格侧同步的
> 1. §9.7 整节的处置（删除？还是改写为"设备表即准入"）—— 需要一句话的**规格级**裁定。
> 2. §6.1 前端形态（R19 已报 Vite+Vue3 → DSH 客户端插件 React 18）是否据此修订。
> 3. 若界面收口令被接受：§9.2 里"**内存中加密保存**"要不要改成
> "内存中保存 + 0600 凭据库（不进配置/日志/浏览器存储）"，以便实现与规格**字面一致**。
> 4. `admission.*` 遗留键**启动失败**是否可接受（我们选响亮失败，代价是既有部署要改一次配置）。


---

## §13 落地进度（t74，**进行中**：本笔只落了切片①）

> ⚠️ 本节是**进度记录**，不是契约的一部分。契约（§0–§12）未改。

| 切片 | 状态 | 说明 |
|---|---|---|
| ① 可变设备表 | ✅ **已落地** | `host/.../device/DeviceStore.kt` + `host/.../security/CredentialFieldLint.kt` + `DeviceStoreTest`（12 条）。host 211 → **223** |
| ② 凭据库 | ⏳ 未做 | `oecm-credentials.tsv`（0600，key=deviceId）、删设备即删凭据、写凭据单独审计 |
| ③ 信任流 | ⏳ 未做 | probe（`HostKeyProbe`）→ 展示 → confirm 回传指纹 → 不提供 override |
| ④ 能力与审批 | ⏳ 未做 | 4 个新能力 + `ApprovalStore` 泛化 kind + 覆盖凭据的挑战 |
| ⑤ 12 条端点 | ⏳ 未做 | id 走 body/查询串；口令三条处置 |
| ⑥ 审计 | ⏳ 未做 | 10 个事件；失败也留痕；只记长度（连散列都不记）；指纹**可以**记 |
| ⑦ 删 §9.7 + 文案债 | ⏳ 未做 | 含 `admission.*` 遗留键 ⇒ 启动失败、六行替代表、**R25** |
| ⑧ 根 README 索引 | ✅ **已落地** | 加了 `HostKeyProbe-取指纹入口.md` 与本文两行 |

### 13.1 ★★ 落地时发现的两个**真 bug**（都发生在"独占创建"这一处，都由用例抓住）

1. **`createFile(target)` 然后写内容** ⇒ 目标**先以空文件出现**。并发时另一个线程 `CREATE_NEW` 失败后
   去读，会读到**空文件** ⇒ 拿到异常而不是"id 已被占用"。症状：并发加同一台时
   "恰好一个成功"后面**跟着一串报错**。
2. **"先写临时文件、再 `move(tmp, target, ATOMIC_MOVE)`"** ⇒ **`ATOMIC_MOVE` 在 POSIX 上就是
   `rename(2)`，它会静默替换目标**（JDK 文档：ATOMIC_MOVE 时其余选项被忽略）⇒ 独占语义**没了**，
   两次并发创建**都报成功** —— 正是设计里明令禁止的"后写的赢"。

⇒ 最终实现：`createFile(target, attrs)` 拿独占（唯一有保证的原子独占原语）+ 预算好的字节一次写入
+ **读取侧有界重试**（容忍"文件在、内容未到"的微秒窗口）。
★ 两个性质各归其位：**"恰好一个 Created"由内核保证**，"其余 7 个拿到 Exists"由重试保证。
（`persistReplace` 那条路径**相反**：它要覆盖语义，`ATOMIC_MOVE` 在那里恰恰是对的。）

⇒ 对后续切片的启示：**"落盘的原子性"在这套系统里是一条要逐处想清的线**——
同一台"先写后改名"在"创建"路径上是 bug、在"替换"路径上是修法。

---

## §14 §9.7 删除的**落地记录**（t74 切片⑦）

> ⚠️ 本节是落地记录，不是契约改写。契约 §8 的六行替代表**原样有效**——本节只说"哪一行落在了哪个文件里"。

### 14.1 删了什么（实测清单）

| 删掉的 | 落点 |
|---|---|
| `DeviceWhitelist` 整层（IP 段 + 厂商 + 型号合取） | `host/src/main/kotlin/com/oecm/host/whitelist/DeviceWhitelist.kt` **文件删除** + 其测试文件删除（11 条用例） |
| 四个机读原因 | `DeviceProfile.kt` 的 `RefusalReason`：`IP_NOT_ALLOWED` / `VENDOR_NOT_ALLOWED` / `MODEL_NOT_ALLOWED` / `MODEL_UNKNOWN` ⇒ 枚举从 **7 项收到 3 项** |
| 两处调用 | `DeviceRegistry.decide` 的 `whitelist.preCheck(...)` 段与"厂商/型号"两关；`DeviceRegistry.of(profiles, whitelist)` ⇒ `of(profiles)` |
| `confirmAfterConnect` 两个重载 | 它按**设备自报值**再判一次白名单 ⇒ 随白名单一起删除 |
| 两族配置键 | `admission.segments` / `admission.vendors.*` ⇒ **不再是配置**，而是**启动失败**（P3） |

### 14.2 六行替代表**落在哪**（对应契约 §8.2）

| 契约 §8.2 的行 | 落地形态 |
|---|---|
| **设备表（读法 A）** | 配置里的 `devices.*` 仍是表的一部分（t74 切片① 的动态表已合并）；未登记 id ⇒ `UNKNOWN_DEVICE` ⇒ HTTP 面 **404**（且"不在表里"与"在表里但不可达"**同一个 404 体**，真原因只进审计） |
| **凭据（§9.2 最小权限账号）** | `RefusalReason.CREDENTIAL_UNAVAILABLE` 保留；`resolveCredential` 不变（`Store` 分支不退回环境变量）。**注释里明写**：删除白名单之后，"能打哪些机器"的主要约束之一就是它 |
| **主机密钥校验** | `RefusalReason.HOST_KEY_UNCONFIGURED` 保留；它的 `fixHint` 是本次**文案债**的①（原文见提交信息）：现在明说"§9.7 已删除 ⇒ 对端身份只由这一条把关" |
| **审计** | 本次删除**没有**动审计：`inspection.trigger` 的 `refused` 记录仍带 `reason=unknown_device:<原因>`（真原因落审计、客户端看不到）——由 `InspectionTriggerTest` 的 404 用例继续钉住 |
| **Agent 逐次审批** | 不受影响（`ApprovalStore`/`ApproverIdentity` 与白名单无关） |
| **在飞闸 / 最小间隔** | 不受影响（`InspectionTrigger` 的账本与间隔逻辑未动） |

### 14.3 放弃的四条（契约 §8.3）在代码里的**可见痕迹**

1. **IP 段的"空间边界"没了** ⇒ `DeviceProfile.host` 的注释从"必须是**字面 IPv4**（白名单要吃它）"
   改成"**建议**字面 IPv4（域名会让「这台是哪台」取决于 DNS）"；并有用例钉住"域名亦可纳管"。
2. **`MODEL_UNKNOWN` 绊线没了** ⇒ `isFullyEnumerated` 的注释改成"只是一个如实呈现的事实，
   不再参与准入；绊线换成「probe 必做」"；并有用例钉住"型号未知**不再**拒连"（配"缺锚仍拒"的反向对照）。
3. **四个机读原因与修法提示消失** ⇒ 这正是**文案债**（三处 + 一处 KDoc），改前/改后原文见提交信息。
4. **新增一个可写的准入面（设备表）** ⇒ 危险载体从"文件权限"搬到"令牌 + 能力"；
   本笔的能力拆分/审批/审计/挑战**尚未落地**（切片②③④⑤⑥ 未做）⇒ ⚠️ **在那之前，谁拿到令牌谁就能改设备表**，
   这条要写进交接（不是"以后再说"，是**当前状态**）。

### 14.4 一条工程教训（写给后面的切片）

**"先写临时文件再改名"在"创建"路径上是 bug、在"替换"路径上恰恰是修法**（见 §13.1）：
`ATOMIC_MOVE` 在 POSIX 上就是 `rename(2)`，它会**静默替换**目标 ⇒ 用它做"独占创建"会得到
"后写的赢"。⇒ 后续切片凡涉及落盘（凭据库、审批记录若落盘），都要**逐处**想清要的是"独占"还是"覆盖"。

### 14.5 P4 的运维要求（写进 `docs/运行与运维.md`）

§9.2 的凭据库与设备表都在 `.dsh-home/` 下（0600/0700、`.gitignore` 已覆盖）：
**0600 防的是同机其它用户，防不住 root 与镜像/备份快照** ⇒ 运维手册已加一条：
**把 `.dsh-home/` 排除出备份与镜像**（否则"凭据不落文档/不进 git"这条纪律会被一次快照带走）。

---

## §15 落地进度（t74 attempt 3）：设备/凭据的第一条**竖线**已通

> 进度记录，不是契约改写。§13 的逐片表按本节更新。

| 切片 | 状态 | 说明 |
|---|---|---|
| ① 设备表 | ✅ | 载体（DeviceStore）**+ 尾巴已接线**：配置设备与动态设备合并成一份 `devices`；两侧同 id ⇒ **启动失败**；`configDeviceIds` 回答"是不是配置来的" |
| ② 凭据库 | ✅ | `CredentialFile`（0600 TSV，key=deviceId，原子重写，删即删）**+ 已接到 HTTP 面** |
| ③ 信任流 | ⏳ | probe/confirm/revoke 三条**未做**（本片只到"手填指纹"这一步：`POST /api/devices` 可带 `fingerprint`） |
| ④ 能力与审批 | ◐ | **能力已落**（4 个新名 + agent ceiling 不含写类两个）；**审批（kind 泛化 + 覆盖凭据的挑战）未做** |
| ⑤ 端点 | ◐ | 已落 4 条（`GET/POST/DELETE /api/devices`、`POST /api/devices/credentials`）；剩 `trust/*` 三条与 `device-requests` 五条 |
| ⑥ 审计 | ◐ | 已落 4 个事件（add/delete/credential.delete/credential.write，含失败留痕与只记长度）；剩 probe/confirm/revoke 与申请/批准/执行三段 |
| ⑦ 删 §9.7 | ✅ | 见 §14 |
| ⑧ README 索引 | ✅ | 见 §13 |

### 15.1 ★ 本片被用例抓到的两个**真 bug**（都已修，且第二个**不止在本片**）

1. **数组被转义成字符串**：`jsonObject("devices" to joinToString("[", "]"))` 会把整串转义 ⇒
   客户端拿到 `"devices":"[{…}]"`（**字符串，不是数组**）⇒ 面板一解析就炸。
   ⇒ 新增 `jsonRaw`（值**按原样**嵌入）；★ **同一个 bug 在 t65 的待批列表里也躺着**
   （当时那条用例只测了 403 分支，没测列表体）⇒ 两处一并修，并补"必须是数组"的断言。
2. **凭据存在性判错**：按 `CredentialStore.get(id)` 查 ⇒ 配置设备（key 是 `storeKey`）**永远显示 MISSING**。
   ⇒ 改成**按它的引用**判（`Store(key)` / `Env(host)` 两条通路）—— 面板与后端说法不一致会让人怀疑整条链路。

### 15.2 一处"守卫红得正是时候"

`InspectionTriggerTest` 里那条"**非 GET 路由恰好是名单里那些**"在本片变红 —— 而它的报错**自己说了**：
"这次红是预期的、也是好事 —— 写路径变了，就该有人看一眼"。⇒ 按它的指引把名单从 5 条改成 8 条
（**不改成子集、不加跳过**）。★ 这正是 t63 设计文 §7.2① 想要的那种守卫：**新增一条能改世界的路由，
必须留下一次人工痕迹**。

### 15.3 仍未做（下一笔的开工点）

③ 信任流（probe/confirm/revoke，`HostKeyProbe` 已就位；★ `trusted=false` **不是失败**）；
④ 审批（复用 `ApprovalStore` 泛化 kind、覆盖凭据的**挑战** `confirm=<deviceId>`）；
⑤ 剩 8 条端点（`device-requests` 五条 + `trust/*` 三条）；
⑥ 剩 6 个事件（probe/confirm/revoke + 申请/批准/执行）。
⚠️ **当前真实暴露面**（与 §14.3 第 4 条一致）：设备表的**增删**已经可经 HTTP 做，
但**Agent 的逐次审批（④）还没落** ⇒ 目前"能改设备表"的只有持 `device.manage` / `device.credential.write`
的令牌（agent 令牌**没有**这两个能力，故它仍然只能申请——而"申请"这条链**尚未实现**，
所以 agent 现在**完全改不了设备表**，这是安全的默认）。

---

## 落地修正（`t76` 追加，**不改写上面 §2 的原文**）：凭据库的默认落点不是 `<dsh-home>/…`

上面那张表写的是 `oecm.credentials.file`（默认 `<dsh-home>/oecm-credentials.tsv`）。
**实现落到的是另一条更硬的规则**（`t76` 定死）：

> **相对路径（含默认值）一律以「配置文件所在目录」为锚** ⇒
> `oecm.credentials.file` 默认 = `<配置文件所在目录>/oecm-credentials.tsv`；
> `oecm.devices.dir` 默认 = `<配置文件所在目录>/oecm-devices/`；
> **没有配置文件**时相对路径/默认值**响亮失败**（不退回 cwd）。

原因（事故记录）：默认值曾是相对 **cwd** ⇒（a）测试把库落在**模块目录**（套件不幂等、测试共用一个库）；
（b）那个产物**被提交进了 git** ⇒ 每次检出都出现，而 git 只还原可执行位、不还原 0600
⇒ 检出即 **0644** ⇒ 0600 检查拒绝启动 ⇒ **91 条失败**；CI 的 umask 是 077 时却是 0600 ⇒ **本地红 / CI 绿**。

⇒ 采用「配置文件目录」而不是 `<dsh-home>`：本仓当前**没有**数据目录这个概念，与其新造一个需要运维
记的约定，不如钉在运维**已经在用的那个文件**旁边（一句话可回答）。

---

## §16 落地进度（t74 attempt 4）：信任流已通，另修掉一个**真 gap**

> 进度记录，不是契约改写。§15 的逐片表按本节更新。

| 切片 | 状态 | 说明 |
|---|---|---|
| ③ 信任流 | ✅ | `probe` / `confirm` / `revoke` 三条端已落；**不提供 override**；手填指纹（P11）显式标 `source=manual` |
| ④ 能力 | ✅ | 4 个能力已落（agent 不含写类两个） |
| ④ 审批 | ⏳ | `device-requests` 五条 + 覆盖凭据的**挑战**仍未做 |
| ⑤ 端点 | ◐ | 已落 **7** 条（devices ×3、credentials、trust ×3）；剩 `device-requests` 5 条 |
| ⑥ 审计 | ◐ | 已落 **7** 个事件（add/delete/credential.delete/credential.write/trust.probe/trust.confirm/trust.revoke）；剩申请/批准/执行三段 |
| ⑦ P7 | ✅ | `PENDING_TRUST` 被**触发/申请/执行** ⇒ **409 `trust_not_confirmed`**（执行路径在 claim **之前**判 ⇒ 票不被烧） |

### 16.1 ★★ 本片修掉的真 gap：**运行期加的设备，巡检路径看不见**

`AppConfig.devices` 是**启动时定格**的，而 `InspectionPreflight` / `InspectionRunner` / 审批的 `execute`
都从它取 ⇒ 症状是"**加设备成功、probe/confirm 都成功、触发却 404**"（本片的信任流用例正是这么撞上的）。
⇒ 新增 `DeviceCatalog`（配置设备 + 动态表，**运行期可见**），并把
`DeviceStore` / `CredentialFile` / `DeviceTrust` / `DeviceCatalog` 做成装配期**各一份实例**贯穿
目录、路由与执行路径；`preflight` / `inspect` 的新参数**带默认值**（null ⇒ 只按配置）⇒ 旧调用点与既有测试零改动。
★ 列设备的响应也改用目录（否则刚加的设备不出现在列表里 —— 同一个 gap 的另一个面）。

### 16.2 一处设计约束带来的"绕路"（值得记下）

`HostKeyPolicy.Fingerprints(emptySet())` **按设计被拒**（"空白名单 = 谁都连不上"是 fail-closed 的正确默认），
而"还没确认锚"的设备恰恰需要一个**不接受任何东西、但要把对端出示的钥匙带回来**的策略
⇒ 用**空 known_hosts**（`KnownHosts(不存在的文件)`）表达"没有可比的条目"：`trusted=false` + 指纹照给 ✓。
⇒ 教训：**"取指纹"和"验指纹"要用不同的策略表达**，而**不能**用"放宽校验"来表达（那就退回 §9.2 明令禁止的形态了）。

### 16.3 仍未做（下一笔开工点）

④ 审批：`device-requests` 五条（申请/列待批/单条/批准/拒绝）+ **覆盖凭据的挑战** `confirm=<deviceId>`
（复用 t65 的 `ApprovalStore` 泛化 kind、**同一个 `ApproverIdentity`**、窗口 30min/10min）；
⑤ 剩 5 条端点；⑥ 剩 3 个事件。
⚠️ **当前真实暴露面**（与 §15.3 一致）：设备表的增删与**信任确认**现在都能经 HTTP 做（都要 `device.manage`），
但 **Agent 的逐次审批尚未落** ⇒ agent 令牌没有那两个写类能力、且"申请"这条链还没实现
⇒ **agent 目前完全改不了设备表、也确认不了信任**（安全的默认）。

---

## §17 落地进度（t74 attempt 5）：**收口**——12 条端点齐、③④⑤⑥ 全落

> 进度记录，不是契约改写。§16 的逐片表按本节更新。

| 切片 | 状态 | 端点/事件 |
|---|---|---|
| ① 设备表 | ✅ | `GET/POST/DELETE /api/devices` |
| ② 凭据库 | ✅ | `POST /api/devices/credentials` |
| ③ 信任流 | ✅ | `POST /api/devices/trust/probe`、`…/confirm`、`DELETE /api/devices/trust` |
| ④ 审批 | ✅ | `POST/GET /api/device-requests`、`…/approve`、`…/reject`、`…/execute`（**六条**，含 `GET ?id=` 单条） |
| ⑤ 端点 | ✅ | **12 条**齐（上表合计 3+1+3+5=12 行，其中 approve/reject 两条） |
| ⑥ 审计 | ✅ | **14 个事件**：`device.add`/`device.delete`/`device.credential.delete`/`device.credential.write`/`device.trust.probe`/`device.trust.confirm`/`device.trust.revoke`/`device.request`/`device.request.approve`/`device.request.reject`/`device.request.execute`（外加巡检那族的 4 个沿用） |
| ⑦ 删 §9.7 + P3 + R25 | ✅ | 见 §14 |
| ⑧ README 索引 | ✅ | 见 §13 |

### 17.1 ★★ 两条"必须说出口"的话（本笔都落到了代码里，且有用例钉住）

1. **审批人看不到口令**。`device.credential.write` 的申请 **payload 是空的**：申请路由出现口令形状的字段
   ⇒ 400（口令只在**执行时**提交）。待批列表每条都带 `approverNote`，口令类那条写着：
   > 审批人看不到口令：你批准的是「让 Agent 为该设备换凭据」，不是批准某个具体口令。
   > 口令在执行时才由申请人提交，且经挑战（confirm）确认换的是这台设备。

   ★ 同一句话进**审计**（`approver_note`）。不说出口的代价是**错误的安心感**。
2. **票不归还 ≠ 惩罚手滑**。覆盖凭据的挑战（`confirm=<设备 id>`）校验放在 **claim 之前**：
   挑战错/缺字段是**客户端错误**（设备一次都没被碰过），烧票只会让"改对了再试一次"变成 409
   —— 与 t65"设备忙不烧票"同一个道理；而"执行失败不归还"针对的是**已经跑起来之后**的失败
   （分不清设备有没有被碰到）。⭐ 这一条是**本笔的用例抓出来的**：最初的实现把校验放在 claim 之后，
   用例的"挑战错 ⇒ 拒；改对了 ⇒ 应当成功"直接红。

### 17.2 ⭐ 一处"复用"的代价与收益

批准链**复用**了 t65 的 `ApprovalStore`（`kind` 泛化 + `payload` 进摘要）与**同一个** `ApproverIdentity`：
· 收益：**"谁能批准"只有一份定义**（不新开"设备批准人"，否则迟早出现把巡检的批准人用到设备变更上）；
  摘要防盲签、单次消费、两个过期这些性质**自动继承**，不必各写一遍。
· 代价：`InspectionRequest` 这个**名字**现在装着设备变更申请 —— 名字比内容窄了。
  本笔选择**不改名**（改名会波及 t65 的四处调用与文档），而是在 `kind` 字段上写清；
  若后续要改名，`DeviceChangeRequest` 是更好的名字（记在这里，免得下次有人以为它是漏改）。

---

## §18 设备数据形状与"只有一个来源"（t80）+ 换 DB 清单

> 本节只**追加/修订**与 t80 有关的口径，不改写前文。§14/§15/§16/§17 的落地记录仍然有效。
> ⚠️ 本节取代 §3.3（设备表 vs 配置设备）与 §6.4 里凡是提"配置设备 / `source` / `device_from_config`"的部分。

### 18.1 ★ 设备数据形状：**只有 id + 连接信息**

| 字段 | 保留？ | 说明 |
|---|---|---|
| `id` | ✅ | 表项文件名、审计里指代设备的东西 |
| `host` / `port` | ✅ | 连接信息 |
| `fingerprint` | ✅ | **已确认的信任锚**（null = `PENDING_TRUST`） |
| `createdAt` / `createdBy` | ✅ | 谁建的、什么时候（409 `device_exists` 要回显它） |
| ~~`vendor` / `model`~~ | ❌ **删除** | 用户："我们并不关心设备的品牌、型号"。t74 删 §9.7 时它们**已不参与任何判据**，故删得干净 |
| ~~`source`（`config`/`dynamic`）~~ | ❌ **删除** | 只剩一个来源 ⇒ 它不携带信息（见 18.2） |

  · **配置键 `devices.<id>.vendor|model`：遗留即启动失败**（与整族 `devices.<id>.*` 同一条口径）。
    ★ 口径选择与理由：本仓对"已删除机制"一向**响亮**（§9.7 的 `admission.*`）。这里同样选响亮，
    但理由**不止**是"保持一致"：静默忽略会让运维以为"我在配置里配的设备还在"——实际它不在设备表里、
    连不上、面板上也看不到（**看起来配过了**是最坏的一类故障）。而且报错本身就把"现在怎么加设备"讲了，
    升级成本只是一次知情的确认（一次编辑）。
    ⚠️ 与 `admission.*` 的差别也写清楚：那两个是**闸门**，留着会给人"还有一道防线"的错觉；
    这两个是**纯数据**，不涉及安全 ⇒ 选响亮纯粹是因为"静默失效最难查"，不是因为安全。

### 18.2 ★★ 设备**只有一个来源**：设备表

  · 用户裁定："**配置文件能配 OXC 这条路径本身就不该存在**，所有 OXC 应以相同的方式存储"。
  · ⇒ `devices.<id>.*` **不再被读取**；遗留键 ⇒ 启动失败（见 18.1）。
  · ⇒ 下列东西**一起消失**（这就是"拿掉设计缺陷"而不是"打补丁"）：
    `configDeviceIds` / `isFromConfig` / `source: "config"` / `device_from_config` /
    两侧同 id 冲突检查 / 合并规则。
  · ★★ **墓碑不做**：墓碑是在给"两个真相来源"打补丁（"删了重启又回来"这个病）。
    来源只剩一个时，**病没了，药也就不需要了**。三条判据因此变得平凡：
    ① 全新部署设备表是空的；② 加设备只有一条路且**重启后还在**；③ **删了 ⇒ 重启后不回来**
    （**因为没有第二个来源**，不是因为有个名单拦着）。
  · ⚠️ 删掉的路径里有一条**真正有价值的**东西也被一起删了，得说清：
    "配置设备**不可删**"当初防的是"删了又回来"。现在这个风险由**结构**消除（没有第二来源），
    不再由"拒绝删除"消除 ⇒ 于是"配置设备也不可删"这条限制**没有必要存在**了。

### 18.3 存储的**契约与实现**分开（为将来换 DB）

  判据（Lead 定的，可核对）：**"换实现时改几个文件"能数出来**。

  ① 契约各一份、且**窄**：
     · `host/.../device/DeviceTable.kt`：`list` / `get` / `create` / `delete` / `setFingerprint`
       （+ 领域记录 `DeviceRecord`、`DeviceCreateResult`、`DeviceTable.ID_PATTERN`）
     · `host/.../security/CredentialVault.kt`：`ids` / `has` / `put` / `remove`
     · contract 里**不许**出现：nio 的 file 包、`Files` 调用、权限位常量、原子改名、构造路径字面量

  ② **存储机制的知识只在实现/机制类里**（两条 grep 的原始输出见 t80 报告）：
     · 契约与领域层 ⇒ grep **空**；
     · `FileDeviceTable.kt`（25 处）/ `FileCredentialVault.kt`（21 处）/ `ProbeTrustAnchor.kt`（6 处）⇒ 应有尽有。

  ③ **装配处只有一个**：`app/src/main/kotlin/com/oecm/app/AppRuntime.kt`
     `FileDeviceTable.open(config.devicesDir)`（:285）、`FileCredentialVault.open(config.credentialsFile)`（:286）、
     `ProbeTrustAnchor.open(config.devicesDir)`（:290）。

  ★ **不做的**（为"将来"而加、今天没有使用者的东西）：查询 DSL、per-entity 仓储、迁移框架、
    连接池、ORM 映射、"每台设备一个 repository"这类包装。理由：**一层没有第二个实现的接口不是缝，是负担** ——
    它会让下一个人以为"这里被抽象保护着"，而实际上唯一的那份实现才是真相。

### 18.4 ★★ "换 DB 时到底要动什么"（诚实清单）

| # | 现在的保证 | 换 DB 后靠什么 | 谁负责 |
|---|---|---|---|
| 1 | **独占创建**：`FileDeviceTable` 用 `createFile(attrs)` 一次调用拿到 O_EXCL ⇒ 并发加同一台**恰一个成功**（另有 8 线程用例钉住） | DB 的 **唯一约束**（`PRIMARY KEY`/`UNIQUE(id)`）+ 把"约束冲突"映射成 `DeviceCreateResult.Exists(现有那条)`；⚠️ **不能用"先 SELECT 再 INSERT"**（那是 TOCTOU，正是 O_EXCL 免费替我们挡住的东西） | 实现类作者 |
| 2 | **事务语义**：文件实现**没有**跨表事务（改设备表 + 写凭据是两个动作，删设备时先删表再删凭据，失败只如实回 `credentialRemaining`） | DB 可以给事务 ⇒ **要求对齐**：删设备 + 删凭据放进同一事务（今天"删了表没删凭据"是**允许存在**的中间态，只是会被如实报出来） | 实现类作者 + Lead 裁决（是否升级语义） |
| 3 | **原子重写**：`FileCredentialVault` 先写临时文件再原子改名；`FileDeviceTable.create` 恰恰相反（**不能**覆盖） | DB 里两者都是普通写 ⇒ 注意"创建"那条要保住第 1 行的唯一约束语义 | 实现类作者 |
| 4 | ★★ **凭据的权限模型**：**0600 文件 + 目录 0700** —— §9.2 的"不递刀"今天**由文件权限保证**（同机其它用户读不到） | ⚠️ **必须重新回答**：DB 里"只有该看的人能看到凭据"由**什么**保证？候选：① 独立 DB 账号 + 权限（`GRANT` 到列/表）② 凭据列**加密**且密钥不在同一库（KMS/环境）③ DB 审计（谁在什么时候读了凭据表）。★ **三者都要有人签字**：它从"操作系统替我们保证"变成"**部署方 / DBA 替我们保证**"——**这一条不能留白** | **部署方/DBA + Lead**（不是实现类作者自己能定的） |
| 5 | **口令不落备份的提醒**：运维文档要求把 `.dsh-home/` 排除出备份 | DB 侧对应"**备份里有没有明文凭据**"⇒ 与第 4 条同一个答案 | 部署方/DBA |
| 6 | **启动期加载**：`FileCredentialVault.open` 把口令装进进程内 `CredentialStore`（唯一取用通路） | DB 里改为**按需查询**或**同样的一次性加载**；契约不变 ⇒ 调用方不变 | 实现类作者 |
| 7 | **测试替身**：今天没有内存实现（判据②③不要求有） | 若将来要"不启 DB 跑用例"，加一个内存实现即可 —— ★ **但那一天再写**（今天写它没有第二个使用者，是负担） | 下一位 |

  ⚠️ 本清单**不是实现**：本笔**没有写一行 DB 代码**，也没有为它加任何抽象层。

---

## §19 收掉 `oecm.device.hostKey.*`：一个"看起来在做事、其实不起作用"的键族（t84）

> 本节只追加。§18 的设备形状与单一来源仍然有效；本节处理的是它留下的最后一个"名不副实"。

### 19.1 ★ 判定与依据：它到底还有没有用

**实测（代码级证据，不是推断）**

| 路径 | 用的锚来自哪 | 本键族是否参与 |
|---|---|---|
| `check run`（真机） | `CheckRunCommand.buildTransport(profile, credential, policy)`，`policy` 来自 `DeviceRegistry.decide()` ⇒ **设备表里的指纹** | ❌ **不参与** |
| `serve --check` / 触发 / 审批执行 | 同上（`InspectionRunner.inspect` → `DeviceRegistry`） | ❌ **不参与** |
| demo / `--mock` | **显式逃生口** `HostKeyPolicy.InsecureAcceptAnyHostKey`（`Demo.kt:361`；`InspectionRunner` 的 mock 分支） | ❌ **不参与** |
| **插件会话（写通道）** | `AppRuntime` 的 `CredentialSessionFactory(hostKeyPolicy = config.hostKeyPolicyOrNull())` | ✅ **唯一的消费者** |

  · `config.hostKeyPolicyOrNull()` 在**全仓 main 里只有一个调用点**：`AppRuntime:234`（会话工厂）。
  · 而该会话工厂的唯一出口是 `SessionArbiter → ManagedSessionFactory → CoreSessionProvider`
    ⇒ 插件 API 的 `acquireSession` **仓库内今天没有任何插件调用它**（是给将来写类插件的接口）。
  · ★ 所以判定是：**它既不是"设备在用"，也不是"demo 在用"，而是"只连着一条当前没有消费者的插件会话路径"**。
  · ★★ **它不构成 §9.2 的"不校验对端复活"**：没配时工厂**拒绝建连**（fail-closed，不是放行）。
    真正的毛病是**名字**：叫 `oecm.device.hostKey.*`，运维读成"给设备配了信任锚"，
    而**设备根本不看它** —— 与 `devices.*`（t80）同一种病。

### 19.2 收口：选 (a) **改名**，并把旧名做成响亮失败

  · 新名字按**它实际作用的对象**取：`oecm.session.hostKey.{knownHosts|fingerprints|tofu}`
    （环境变量 `OECM_SESSION_HOSTKEY_*`）—— 名字里带 `session` 就不可能与"设备锚"混淆。
  · 旧名 `oecm.device.hostKey.*` **与旧环境变量 `OECM_HOSTKEY_*` 一律 ⇒ 启动失败**，
    报错说清三件事：①这是**改名**；②它**不是设备的信任锚**（设备锚在设备表里，每台一份、probe 确认）；
    ③新名字是什么（配置键 + 环境变量名都给）。

  ★ **为什么选 (a) 而不是 (b)（保留旧名 + 响亮失败）**：
    (b) 会**删掉能力** —— 会话锚就再没有别的配置入口了，插件会话将永远拒建连；
    而本笔要治的是**名不副实**，不是"这个能力不该存在"。改名保住了能力，同时把作用域写进名字。
    （若 Lead 认为插件会话这条路根本不该配锚 ⇒ 那是一次**能力删除**的决定，应当单独裁 —— 见 19.4。）

### 19.3 文案债（同 t74 的手法：指向已不存在机制的说明比没有说明更坏）

| 位置 | 改前 | 改后 |
|---|---|---|
| `app/src/README.md` 三行 | "**真机路径的**对端主机密钥信任锚（t12，fail-closed）…**必配**" | "**插件会话（写通道）**的对端主机密钥锚 … ⚠️ **不是设备的锚**" |
| `docs/运行与运维.md` | "`OECM_HOSTKEY_*` → **对端信任锚**，三选一互斥" | "`OECM_SESSION_HOSTKEY_*` → **插件会话（写通道）**的对端信任锚 … ⚠️ **不是设备的锚**：设备锚在设备表里（每台一份，probe 确认后写入）" |
| `AppConfig.HostKeyConfig` KDoc | "真机路径的对端主机密钥信任锚（t12 …）" | "**插件会话**（经 SessionArbiter 的写通道）… ★★ **它不是设备的信任锚** … 真机巡检走的是**设备表**那条路" |
| `AppConfig.hostKey` / `hostKeyPolicyOrNull` KDoc | 未说明作用域 | 各自点名"与设备无关" |
| `AppRuntime` 会话工厂注释 | "未配置信任锚时传 null…" | 加一句"这是**插件会话**的锚，**不是设备的锚**；真机巡检用设备表里的指纹" |
| `InspectionProgressTest` 夹具 | `oecm.device.hostKey.tofu=true` | **删掉**（旧名 + 设备根本不看它 ⇒ 留着只会误导，而旧名现在还会响亮失败） |

### 19.4 仍待 Lead 裁的一处（不在本笔范围）

  插件会话的锚**该不该**由这族键提供？今天它提供的是**一个全局锚**；
  而设备锚已经是**每台一份**（P9）。若将来写类插件真的要连设备，
  更一致的做法是：**插件会话也用那台设备在设备表里的锚**（而不是全局锚）。
  ⇒ 那是一次**语义升级**（可能要改 session 侧的接缝），本笔**没做**，只把现状的名字改诚实。
