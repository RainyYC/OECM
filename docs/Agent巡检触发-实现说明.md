# 巡检触发路径 —— **实现说明**（t64 + t66）

> ⚠️ 本文是**实现说明**，与契约设计文并列。
> **设计契约以 `docs/Agent巡检触发-设计.md`（t63）为准**，本文不修改它、也不复述它。

## 1. 为什么**不可能绕过**准入闸（三条可检查的说法）

契约 §4.1 要求"走与 CLI 完全相同的那道闸"。这不是"记得调用一个函数"，而是**结构**：

**① 结构：`InspectionRunner` 是唯一的生产取数路径**
传输层实例只在 `InspectionRunner.inspect` 内部由 `transportFactory(...)` 建出来；
`AppRuntime` / `ReportHub` 都不持有 transport，HTTP handler 拿不到；
`NetconfSshTransport` 的构造需要 `(DeviceProfile, DeviceCredential, HostKeyPolicy)`，
而 `DeviceCredential` 只能从 `CredentialStore` 取，能取到的**前置**是
`DeviceRegistry.decide(...)` 返回 `Allowed`（= §9.7 白名单 + 信任锚 + 凭据 三关）。
⇒ HTTP 侧若要"自己连一次"，必须自己复制一遍档案+白名单+凭据解析 —— 那正是要防的分叉。
**这条由源码扫描断言钉住**（`InspectionTriggerTest.inspectionRunnerIsTheOnlyProductionPath`），
形态是**点名允许清单 + 逐条理由，多一条少一条都红**：

| 文件 | 是什么 | 处置 |
|---|---|---|
| `InspectionRunner.kt` | 巡检闸口自身调用注入的 `transportFactory(...)` | **就是那条唯一的路**（断言要保护的对象） |
| `CheckRun.kt` | 默认 `transportFactory` 的**实现体**（`NetconfSshTransport(...)`） | **不是第二条路**：它是喂给 `inspect` 的那一个 |
| `Adapters.kt` | **模拟/演示**适配器（无真机路径） | **豁免**：不参与巡检取数；删了会弄坏无设备验收 |
| `Demo.kt` | **demo 命令**自己的建连 | **豁免**：同上 |

> ⚠️ **这条断言如果写错会误伤什么**（t66 的 Lead 复核点）：
> 若写成"`app/src/main` 里只有一处 `NetconfSshTransport(`"，它会**误伤 demo 路径**，
> 而后来的人为了让它变绿，很可能去"修" `Adapters.kt`/`Demo.kt` ——
> **删掉它们 = 弄坏 demo**，而 demo 是"无设备也能验收"的唯一通道。
> 故必须点名豁免并写明理由，而不是用一句更"干净"的断言把两个合法路径一起判死。

**② 行为：被拒 ⇒ 零会话；获批 ⇒ 恰好 4 次 RPC**
· **零会话**：`InspectionTriggerTest.unknownOrUnwhitelistedIs404` 用**计数替身**（`sessionFactory`
  先计数再抛）显式断言 `sessions == 0` —— 被拒的触发一次设备会话都没建。
· **恰好 4 次**：`acceptedInspectionMakesExactlyFourRpcs` 走**同一条路**（`InspectionRunner.inspect`），
  但把 `transportFactory` 换成只数 RPC 的包装、设备侧用进程内 mock ⇒ 断言 **恰好 4**
  （不是 ≥4）：少一次 = 取数不全，多一次 = 有人在闸口之外又发了 RPC。
  这是 §2/§4.8"禁止逐口 RPC"那条硬约束的证据。

**③ 取值：拒绝原因受限于枚举**
路由把"档案里没有"与"不在白名单"都回 **404 `unknown_device`**（不区分 ⇒ 不泄露设备存在性），
而**真原因只进审计**，且写法是 `unknown_device:<RefusalReason 枚举名>`（不是自由文本）。

## 2. 单飞 / 间隔 / 审计

· **复用 `host` 的 `JobScheduler`**：每设备串行 + **非阻塞 `submit`** ⇒ 异步与"立即返回"白拿。
  ⚠️ 但它的"串行"是**排队**，而裁定是"在跑就 409" ⇒ **在飞表 CAS** 判定（锁内判+记），
  调度器只作第二道防线（契约 §4.3⑤ 明确要求不能靠调度器）。
· **间隔**：`oecm.inspection.minIntervalMs`（默认 0，负值配置期报错），自"上次**被受理**"起算；
  **409 优先于 429**；429 带 `Retry-After`（秒，向上取整、至少 1）。
· **审计**：六态 `accepted/busy/too_soon/refused/success/failed`，detail 带
  `device/jobId/source/subject` + **`reasonLength`**（自由文本只记长度、不记原文，契约 §6）。

## 3. 路由与能力

· `POST /api/inspection/triggers`（能力 `inspection.trigger` ⇒ **202**）；
  `GET /api/inspection-report`（能力 `inspection.read`）。
· 能力模型：`effective = declared(令牌第 4 列) ∩ ceiling(source)`；
  `ceiling(agent)` **不含** `inspection.trigger` / `approval.decide`（不可配置）。
· 403 **在路由命中之后**：未知路径仍是 404，不以其泄露路径存在性。
· `WebServer.registered()` 是**只读**接缝，用于断言"非 GET **恰好五条**"这个**负命题**：
  不足五条时该用例**显式跳过**（JUnit 记 skipped）并说明"待 t65"，五条齐了自动精确断言 ——
  刻意不做"⊆ 白名单"的弱化版。

## 4. 本轮遗留

1. `§7.2①` 的"非 GET 恰好五条"要等 t65 的四条路由合并后才**真正执行**（当前为 skipped）。
2. 失败结果的**轮询入口**：本笔给出 `requestId` 与审计，`GET /api/inspection/requests/{id}`
   属下一笔；面板若要"失败原因"要等它。
3. `inspection.read` 目前只挂在读报告路由上；`GET /api/inspection/capabilities` 等新路由落地时
   需一并挂上（同一处能力参数）。
