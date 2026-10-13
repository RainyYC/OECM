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
