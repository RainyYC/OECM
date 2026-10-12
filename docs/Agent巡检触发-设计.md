
---

## §11 实现附录（`t65`）：落地时定下的东西、与契约的一处**偏差**

> 本文档 §0–§10 是**契约**；本节记"实现时实际怎么落的"，包含一处**必须让 lead 知道的偏差**
> 与一条对契约的**细化**。契约没被改：偏差是"形状"，细化是"更好的顺序"。

### 11.1 ⚠️ 偏差：路径参数 `{id}` 做不到 ⇒ id 放进 body / 查询串

契约 §5.1 写的是 `POST /api/inspection/requests/{id}/approve` 这种**路径参数**形式。
实现时发现：`WebServer.register(method, path, handler)` 是**精确匹配**，没有任何通配/前缀机制，
而 `WebServer*` 属于**另一笔并行任务**的写范围（本笔不许动）⇒ 路径参数**做不到**。

**实际落地**（语义与状态码**逐条不变**）：

| 契约写法 | 实际路径 | 说明 |
|---|---|---|
| `POST /api/inspection/requests` | 同 | 申请 |
| `GET /api/inspection/requests` | 同 | 列待批（要 `approval.decide`） |
| `GET /api/inspection/requests/{id}` | `GET /api/inspection/requests?id=<id>` | 单条（本人或批准人） |
| `POST …/{id}/approve` | `POST /api/inspection/requests/approve`（body 带 `id`） | 批准 |
| `POST …/{id}/reject` | `POST /api/inspection/requests/reject`（body 带 `id`） | 拒绝 |
| `POST …/{id}/execute` | `POST /api/inspection/requests/execute`（body 带 `id`） | 申请人执行 |

- ⚠️ 这不是"顺手改契约"：**行为**（403 能力、404 不区分、409 的六个 code、429、202/200 口径、
  单次、两个过期、摘要校验）全部与契约一致，只有 URL 形状不同。
- 换回 `{id}` 的成本被压到最小：**路径只写在 `InspectionApprovalRoutes.ROUTES` 一张表与五个 handle 里**。
  一旦允许改 `WebServer`（例如加 `register(method, pathPattern, …)`），照上表替换即可。

### 11.2 细化：`/execute` 先 `precheck` 再 `claim`（票**不**因"设备忙"被烧掉）

契约 §3.4 只说"claim 在执行之前"。字面实现会把票烧在"设备正在跑（409）"上 —— 而那不是申请人的错。
实际顺序：`InspectionTrigger.precheck(设备)` → 通过才 `store.claim(票)` → `trigger.trigger(...)`。

- ⚠️ 与"执行失败不归还"**不矛盾**：那条说的是"**已经跑起来之后**的失败"
  （分不清设备有没有被碰到）；"设备忙"根本没开始跑。
- 两个检查之间有一个极窄 TOCTOU 窗口（别人刚好抢位）：那个窗口里票会被烧掉，且**留审计**。
  契约从不把限流当安全边界，故不为它加锁。

### 11.3 落地时新增/明确的实现点

| 点 | 实现 | 为什么 |
|---|---|---|
| 三层保证的第 ② 层 | `ApproverIdentity.of` **同时**核"能力"与"`source == HUMAN`" | `AuthenticatedCaller` 是 data class，**任何代码都能手搓**一个"能力够了但来源是 agent"的调用方；只看能力的话保证就漏了（有用例） |
| 第 ③ 层的可检查说法 | 全仓扫描断言：`ApproverIdentity(` 只出现在定义文件里 | "没有别的构造路径"这句话要能被机器核对 |
| 设备预检 | 抽成 `InspectionPreflight`，触发路由与审批路由**共用** | 各写一遍必然分叉，症状是"两条入口的 404 语义不一样"（既是信息泄露，也让运维看到两套说法） |
| JSON 发射器 | 复用 `InspectionTriggerRoutes.jsonObject/jsonBody`（放宽 `private`→`internal`） | 第二份手写 JSON 必然在某次转义上分叉 |
| 执行条审计 | `approval_ref` 进 `inspection.trigger` 审计（`approvalRef` 参数） | 否则同设备两次"获批执行"的审计一样，事后分不出哪次是哪个批准 |
| 两个 TTL | 配置键 `oecm.approval.pendingTtlMs`（300000）/ `oecm.approval.ticketTtlMs`（60000），**正数校验** | 过期是审批链的必要组成；给 0/负数等于发长期通行证 |
| 触发器实例 | 装配时**只建一个**，人与审批链共用 | 否则"同设备同时只允许一次"会被两条入口各自放行一次 |

### 11.4 变异（`tools/mutate.py`，四条全被捕获）

| 变异 | 结果 |
|---|---|
| 去掉"批准人必须是 human"（`ApproverIdentity.of` 只核能力） | ★ 捕获：**1** 条失败 / 183 执行 |
| 去掉**单次**（`claim` 不把状态推到 `CONSUMED`） | ★ 捕获：**5** 条失败 |
| 去掉**票期**（已批票永不过期） | ★ 捕获：**2** 条失败 |
| 去掉**摘要校验**（防盲签失效） | ★ 捕获：**4** 条失败 |

⇒ 这四条不是"文档里写着"，而是**各自有一条断言在那里等着**。

### 11.5 契约里做不到 / 需要再拍的点（承接 §10.2）

- **P1（本笔已按"两次实现"落地）**：见 11.1 —— 路径形状偏差，请裁决是否接受；
  若要求 `{id}` 形式，需先允许改 `WebServer`（那属于另一笔）。
- **P2（本笔已实现，请复核）**：`GET /api/inspection/requests?id=…` 的**单条**查询**不**要求
  `approval.decide`：申请人必须能看自己那条（否则它只能干等，"少一个诱导面"就变成了"让人瞎等"）。
- **P3（本笔已定）**：执行条的主体是**申请人**，批准人只出现在批准条与 `requested_by`/`decidedBy` 字段里。
- **P4/P5/P6**：与 §10.2 相同（过期用自定义结果码 `expired`；令牌文件 v2 的升级顺序；最小间隔默认 0）。
