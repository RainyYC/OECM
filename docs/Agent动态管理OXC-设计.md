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
2. **HTTP 层只认一个口令入口**：除 `POST /api/devices/credentials` 外，**任何**路由的扁平 JSON 里
   出现口令形状的字段名（同一条正则）⇒ `400 bad_request`，且**审计只记"字段名形状"不记值**。
3. **响应体永不回显**：凭据路由的响应只有 `{id, key, username_len, password_len, stored:true}`
   （★ 连 `username` 都不回显 —— 它也是自由文本，且 UI 手上本来就有用户刚输入的值）。
   一条断言：任何响应体里**不出现**提交过的口令（含 base64/URL 编码形态）。

---

## §4 ③ 信任锚的流程

### 4.1 全流程（4 步 + 2 个显式动作）

```
① 填连接信息        POST /api/devices              {id,host,port,vendor,model}     ⇒ 200（表里有它了，state=PENDING_TRUST）
② 填凭据            POST /api/devices/credentials  {id,username,password}          ⇒ 200（进凭据库，不回显）
③ 取指纹（只握手）  POST /api/devices/trust/probe  {id}                             ⇒ 200 {algorithm,fingerprint,seenAt}
   ★ 界面展示指纹（完整 hex + 便于口头核对的短指纹）+ 提示"与设备控制台核对"
④ 人工确认          POST /api/devices/trust/confirm {id,fingerprint}                ⇒ 200（写进该设备自己的锚）
   ★ confirm **必须回传界面看到的那个指纹**（防盲签，同 t65 的 digest 规则）
                          ↓
              （可选）撤销：DELETE /api/devices/trust?id=<id> ⇒ 200（回到 PENDING_TRUST，不删设备）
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
