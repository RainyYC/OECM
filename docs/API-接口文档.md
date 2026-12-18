# OECM 后端 HTTP 接口文档（给测试人员）

> **核对基准：提交 `62d226e`，2026-10-26。**
> 文档里的响应片段来自**运行在 `http://127.0.0.1:3921` 的那个进程**（pid 128484，11:36:48 启动；
> `oxc-d` 在 11:37 跑过一次巡检）。
> ⚠️ **被测设备 `oxc-d` 是 mock**（由 `mock-access-lin` 代理到 emulator），不是真机：
> 下面的数值只用于说明**响应形状**，**不要**当成真机读数。
> 凡标"**写路径未实测**"的条目，形态按代码逐字写出，**没有**真的下发写请求——那会写到设备上。
>
> 本文只讲**怎么调、返回什么**；实现原理不在读者范围内。

---

## 0.0 ★ 全程无面板：一条脚本走完（设备操作也在接口里）

**结论：可以完全不依赖 DSH 前端。** DSH 只是这套 HTTP 的 UI；设备增删、信任锚、凭据、
触发巡检、读进度、取报告**全部有接口**。现成脚本：

```bash
tools/headless-e2e.sh --id DEV-1 --host 10.0.0.9 --port 830 \
                      --user <设备账号> --password '<设备口令>' [--keep]
```

它按顺序做六件事（每步都打印原始响应）：

| 步 | 接口 | 说明 |
|---|---|---|
| ① | `POST /api/devices/trust/probe-host` | **无状态**取对端指纹（不落库、不建链到设备之外） |
| ② | `POST /api/devices` | 带 `hostKey` ⇒ **直接 CONFIRMED**，不需要再走 probe/confirm 两步 |
| ③ | `POST /api/devices/credentials` | 写设备凭据；**没信任锚会被拒**（fail-closed，不是 bug） |
| ④ | `POST /api/inspection/triggers` | 触发巡检（⚠️ **含一次设备写**：哨兵检测下发） |
| ⑤ | `GET /api/inspection/progress?device=` | 轮询；哨兵阶段会带 `progress{settled,total,notTestable,etaMs}` |
| ⑥ | `GET /api/inspection-report?id=` | 取报告；脚本会打印 `counts` 与结论分布 |
| ⑦ | `DELETE /api/devices?id=` | 删设备 + 删凭据（报告保留）；`--keep` 可跳过 |

### 三个必须知道的约束（否则会卡住）

1. **令牌必须是 `source=human`**。机器身份（agent）的能力上限是
   `{inspection.read, inspection.request, device.read, device.request}` —— **没有**
   `device.manage` / `device.credential.write` / `inspection.trigger`。
   这是 `ApiCapability.ceilingOf` 里写死的（"每次要单次审批"因此是能力不可达，不是流程约定）。
   脚本默认从令牌文件里挑 `source=human` 那一行。
2. **令牌要手工加进文件，且改完必须重启 OECM 进程才生效**（文件头自己写着）。没有自助签发/轮换。
3. **报告只存内存**：OECM 重启后 `GET /api/inspection-report` 会 `no_report`。外部服务要自己留存。

### 目前接口**没有**做的一件事（若测试场景需要，请提前说）

**交叉连接的建/删**：只有 `GET /api/devices/cross-links`（只读）。
写路径的引擎能力（同会话 + 提交后读回校验）已经在，但**没有对外路由**。
如果测试场景包含"建交叉 / 删交叉"，这块要补（约需新增 2 条写路由 + 审计 + 面板）。

## 0. 三十秒上手

```bash
API=http://127.0.0.1:3921
TOKEN=$(awk '$1 !~ /^#/ && NF>=3 {print $1; exit}' ~/NMLite/.dsh-home/oecm-api-auth.tsv)

curl -s -H "Authorization: Bearer $TOKEN" "$API/api/devices" | head -c 400
curl -s -H "Authorization: Bearer $TOKEN" "$API/api/inspection-report" | head -c 400
```

后端**只监听回环地址**（`127.0.0.1`），不对外网开放。

---

## 1. 鉴权

### 1.1 令牌文件

路径：`<配置目录>/oecm-api-auth.tsv`（本机是 `~/NMLite/.dsh-home/oecm-api-auth.tsv`），权限必须是 **0600**。

```
# 每行：<令牌> <用户 id> <来源 human|agent> [<能力,能力>]
OiLXD4…（43 字符）  operator   human
xxxxx…（43 字符）  dsh-agent  agent
```

| 列 | 必填 | 说明 |
|---|---|---|
| 令牌 | 是 | ≥ 16 字符；重复令牌会让进程**启动失败**（来源不可判定） |
| 用户 id | 是 | 进审计主体；不得含空白 |
| 来源 | 是 | 只能是 `human` / `agent`（不认识的值 ⇒ 启动失败） |
| 能力（可选，第 4 列） | 否 | 逗号分隔；**缺省 = 该来源的上限**；写错能力名 ⇒ 启动失败 |

⚠️ 第 4 列只能**收窄**、不能扩张：与来源上限求交（多余的能力被静默降级）。
⚠️ 改完令牌文件要**重启进程**才生效；进程不会在日志/审计里回显令牌。

### 1.2 请求头与 401

```
Authorization: Bearer <token>
```

| 情形 | 状态 | 响应（实测） |
|---|---|---|
| 缺头 / 头不是 `Bearer …` | **401** | `{"error":"unauthorized","message":"缺少或格式错误的 Bearer 令牌"}` |
| 令牌不在文件里 | **401** | `{"error":"unauthorized","message":"令牌无效"}` |

⚠️ **401 不能用来判断"路由是否存在"**：本服务**先鉴权、后路由**，未知路径也先过鉴权。
用正确令牌访问未知路径才是 404（见下）。

### 1.3 能力（capability）

| 能力 | 管什么 |
|---|---|
| `inspection.read` | 读进度 / 读报告 / 设备总览里的巡检块 |
| `inspection.request` | 发起**巡检申请**（人批后执行） |
| `inspection.trigger` | **直接**触发巡检（打设备） |
| `approval.decide` | 批准/拒绝/列待批（巡检申请与设备变更申请都走它） |
| `device.read` | 读设备列表 / 单台 / 交叉连接 |
| `device.manage` | 加设备 / 删设备 / 确认或撤销信任锚 / 手动触发哨兵 |
| `device.credential.write` | 写/覆盖设备口令（**比 device.manage 更强**） |
| `device.request` | 发起**设备变更申请**（加/删/改凭据/确认锚） |
| `network.topology.import` | 导入 OXC 组网拓扑（写网管数据库；默认不授 Agent） |
| `network.topology.refresh` | 手动触发组网交叉只读刷新（还需 `device.read`；默认不授 Agent） |

**来源上限（不可配置）：**

| 来源 | 上限 |
|---|---|
| `human` | 全部 10 个 |
| `agent` | `inspection.read`、`inspection.request`、`device.read`、`device.request`（**不能直接触发、不能批准**） |

### 1.4 401 与 403 的分界（测试最容易搞混的一条）

| 状态 | 含义 | 响应体 |
|---|---|---|
| **401** | 令牌**缺失/格式错/无效** | `{"error":"unauthorized", …}` |
| **403** | 令牌**有效，但缺这项能力** | `{"error":"missing_capability","message":"该令牌没有 <能力> 能力（来源：agent）","required":"<能力>","source":"agent"}` |

实测（agent 令牌`GET /api/inspection/requests`）：

```json
{"error":"missing_capability", "message":"该令牌没有 approval.decide 能力（来源：agent）", "required":"approval.decide", "source":"agent"}
```

---

## 2. 统一错误信封与错误码清单

**所有错误**都是扁平 JSON：`{"error":"<code>","message":"<中文说明>"}`，部分带附加字段
（如 `"required"`、`"device"`、`"retryAfterMillis"`、`"error_tag"`）。

| HTTP | code | 出现在 | 含义 / 处置 |
|---|---|---|---|
| 400 | `bad_request` | 全部 | 请求体不是扁平 `{字符串:字符串}`、字段缺失/含控制字符、超长（`reason` ≤ 200 字、体 ≤ 4 KiB） |
| 401 | `unauthorized` | 鉴权层 | 令牌缺失/格式错/无效 |
| 403 | `missing_capability` | 全部写/读面 | 令牌有效但缺能力（见 1.3） |
| 403 | `not_requester` | 巡检申请 execute | 这条申请不是发给你的：执行只能由申请人发起 |
| 403 | `not_an_approver` | 设备变更申请 approve/reject | 该令牌不能当审批人 |
| 404 | `not_found` | 路由层 | 没有这条路径 |
| 404 | `no_device` | 设备/信任/哨兵 | 设备不在表里（或 id 不存在，两者刻意不区分） |
| 404 | `no_report` | 读报告 | 这台设备还没有报告（**不等于失败**：先跑一次巡检） |
| 404 | `no_progress` | 读进度 | 没有在跑、也没有历史（**不是"0%"**） |
| 404 | `no_request` | 两条申请线 | 没有这条申请（不存在或不是你的，刻意不区分） |
| 404 | `unknown_device` | 触发巡检 / 巡检申请 | 设备不在纳管名单里（与"档案没有"刻意不区分，避免泄露存在性） |
| 405 | `method_not_allowed` | 路由层 | 路径存在但方法不对（例：`GET /api/devices/trust`） |
| 409 | `device_exists` | 加设备 | id 已被占用（附 `createdBy`/`createdAt`） |
| 409 | `trust_not_confirmed` | 触发巡检 / 巡检申请 / 交叉查询 / 哨兵 | 设备在表里但信任锚未确认（**不是 404**：持有人看得到它） |
| 409 | `host_key_mismatch` | 信任确认 | 对端指纹与已确认的锚不符（按中间人处置） |
| 409 | `inspection_running` | 触发巡检 / 巡检申请 execute | **单飞**：该设备正在巡检（附 `runningRequestId`/`runningSince`/`runningBy`） |
| 409 | `sentry_in_use` | 哨兵启动 | 设备回 in-use：上一轮检测还在跑（附 `error_tag`/`error_app_tag`） |
| 409 | `sentry_no_port_snapshot` | 哨兵启动 | 没给 `ports`，且该设备还没有可推导的最近快照（"先跑一次巡检，或显式给出 ports"） |
| 409 | `sentry_no_sentry_ports` | 哨兵启动 | 没给 `ports`，且最近快照里没有任何带哨兵配置的口 |
| 409 | `already_decided` | 两条申请线 | 这条申请已被处理过 |
| 409 | `expired` | 两条申请线 | 待批有效期已过（不复活，重新申请） |
| 409 | `ticket_expired` | 两条申请线 | 批准已过票期（批了没执行） |
| 409 | `already_consumed` | 两条申请线 | 这张票被执行过（一次批准只能执行一次） |
| 409 | `not_approved` | 两条申请线 | 还没批准就执行 |
| 409 | `digest_mismatch` | 两条申请线 approve | 回传摘要与申请不一致（防盲签） |
| 409 | `challenge_mismatch` | 设备变更申请 execute | 挑战回传不一致 |
| 409 | `fingerprint_mismatch` | 设备变更申请（确认锚） execute | 回传指纹与申请里写的不一致 |
| 422 | `credential_no_trust_anchor` | 写凭据 / 测凭据 | 还没确认信任锚 ⇒ 拒绝把口令发出去 |
| 422 | `credential_host_key_failed` | 同上 | 对端主机密钥与锚不符（按中间人处置） |
| 422 | `credential_auth_failed` | 同上 | 设备拒绝该用户名/口令 |
| 429 | `too_frequent` | 触发巡检 / 巡检申请 execute | **间隔限制**：距上次触发不足最短间隔；带 `retryAfterMillis` + `Retry-After` 头（秒） |
| 500 | `internal_error` | 兜底 | 服务端处理失败（细节见服务端日志与审计） |
| 502 | `credential_unreachable` | 测凭据 | 连不上设备（网络/端口/NETCONF），**凭据未被验证** |
| 502 | `cross_links_unavailable` | 交叉查询 | 取交叉失败（附 `step`/`reason`）；**绝不降级成空表** |
| 502 | `probe_failed` | 取指纹 | 连不上/握手失败，拿不到对端指纹 |
| 502 | `sentry_start_failed` | 哨兵启动 | 写失败（附 `error_tag`/`error_app_tag`/`device_message`） |
| 502 | `sentry_session_changed` | 哨兵启动 | 写序列中途会话变了（附 `expected_session`/`actual_session`） |
| 502 | `sentry_timeout` | 哨兵启动 | 轮询超时（终态未落定） |
| 400 | `bad_request` | 组网拓扑 | 非法 JSON / 缺必填结构 / 刷新体非 `{}` |
| 409 | `topology_not_imported` | 组网拓扑刷新 | 尚未导入拓扑 |
| 409 | `revision_mismatch` | 组网拓扑导入 | `If-Match` 指定的 revision 已过时（附当前 `revision`） |
| 413 | `payload_too_large` | 组网拓扑导入 | 请求体超过 16 MiB |
| 415 | `unsupported_media_type` | 组网拓扑导入 | `Content-Type` 不是 `application/json` |
| 422 | `unsupported_version` / `unsupported_message_type` | 组网拓扑导入 | 版本或消息类型不在首版白名单 |
| 422 | `invalid_reference` / `invalid_port` / `port_mapping_conflict` / `no_mapped_ports` | 组网拓扑导入 | 语义校验失败（附字段 `path`） |
| 500 | `persist_failed` | 组网拓扑导入 | 落库失败，未切换旧快照 |

⚠️ **409 与 429 含义不同**：409 = 这台设备**正在跑**（等它跑完再触发，别当失败重试）；
429 = **间隔太短**（按 `Retry-After` 等）。

---

## 3. 路由总表

> 共 **36 个「方法 + 路径」组合 / 27 个路径**。下表"能力"= 首检能力（缺 ⇒ 403）。
> ⚠️ 这个数是**手数**出来的，改路由时**必须同步改它**（历史遗留：分步巡检 6 条曾只写在 §4.13，
> 总表漏计数，生成覆盖清单时会漏掉它们）。

| # | 方法 | 路径 | 能力 | 副作用 | 实测 |
|---|---|---|---|---|---|
| 1 | GET | `/api/devices` | `device.read` | 无 | ✅ |
| 2 | POST | `/api/devices` | `device.manage` | **写设备表**（可能同时立锚） | 写路径未实测 |
| 3 | DELETE | `/api/devices` | `device.manage` | **删设备 + 删凭据**（保留历史报告） | 写路径未实测 |
| 4 | POST | `/api/devices/credentials` | `device.credential.write` | **写 0600 凭据库**（会先连设备验证） | 写路径未实测 |
| 5 | POST | `/api/devices/credentials/test` | `device.credential.write` | 连设备验证，**不落盘** | 写路径未实测 |
| 6 | POST | `/api/devices/credentials/test-host` | `device.credential.write` | 连 `host:port` 验证，**不落盘** | 写路径未实测 |
| 7 | POST | `/api/devices/trust/probe` | `device.manage` | 连设备取指纹，**不写锚** | 写路径未实测 |
| 8 | POST | `/api/devices/trust/probe-host` | `device.manage` | 连 `host:port` 取指纹，**不写锚** | 写路径未实测 |
| 9 | POST | `/api/devices/trust/confirm` | `device.manage` | **写信任锚** | 写路径未实测 |
| 10 | DELETE | `/api/devices/trust` | `device.manage` | **撤销信任锚** | 写路径未实测 |
| 11 | GET | `/api/devices/overview` | `device.read` | 无 | ✅ |
| 12 | GET | `/api/devices/cross-links` | `device.read` | **读设备**（一次 RPC） | ✅ |
| 13 | GET | `/api/devices/trust` | — | **未注册 GET** ⇒ 405（见 §9-①） | ✅（405） |
| 14 | POST | `/api/inspection/triggers` | `inspection.trigger` | **巡检 = 一次设备写**（哨兵）+ 四次取数 | 写路径未实测 |
| 15 | GET | `/api/inspection/progress` | `inspection.read` | 无 | ✅ |
| 16 | GET | `/api/inspection-report` | `inspection.read` | 无 | ✅ |
| 17 | POST | `/api/inspection/requests` | `inspection.request` | 只建申请（不碰设备） | 写路径未实测 |
| 18 | GET | `/api/inspection/requests` | `approval.decide` | 无 | ✅（human 200 / agent 403） |
| 19 | POST | `/api/inspection/requests/approve` | `approval.decide` | 只改申请状态（不碰设备） | 写路径未实测 |
| 20 | POST | `/api/inspection/requests/reject` | `approval.decide` | 只改申请状态 | 写路径未实测 |
| 21 | POST | `/api/inspection/requests/execute` | `inspection.trigger` | **真的跑巡检**（含一次设备写） | 写路径未实测 |
| 22 | POST | `/api/device-requests` | `device.request` | 只建申请 | 写路径未实测 |
| 23 | GET | `/api/device-requests` | `approval.decide` | 无 | ✅（human 200 / agent 403） |
| 24 | POST | `/api/device-requests/approve` | `approval.decide` | 只改申请状态 | 写路径未实测 |
| 25 | POST | `/api/device-requests/reject` | `approval.decide` | 只改申请状态 | 写路径未实测 |
| 26 | POST | `/api/device-requests/execute` | `approval.decide` | **真的改设备表/凭据** | 写路径未实测 |
| 27 | POST | `/api/devices/sentry/start` | `device.manage` | **真的写设备**（哨兵 START） | 写路径未实测 |
| 28 | GET | `/api/inspection/steps?device=` | `inspection.read` | 这台设备的当前数据到了哪一步（steps/fetchedAt/partial） | ✅ |
| 29 | POST | `/api/inspection/steps?device=&step=` | 取数/sentry：`inspection.trigger` | **跑一步取数**（同步；同设备单飞） | ✅ |
| 30 | DELETE | `/api/inspection/steps?device=` | `inspection.request` | 清掉这台设备的当前数据（历史保留） | ✅ |
| 31 | GET | `/api/inspection/conclusion?device=` | `inspection.read` | **实时结论**（当前数据的纯函数；有部分数据也出） | ✅ |
| 32 | POST | `/api/network/topology/import` | `network.topology.import` | **写网管拓扑快照**（不写设备） | ✅ 自动化 |
| 33 | GET | `/api/network/topology/view` | `device.read` | 只读缓存（不触发 NETCONF） | ✅ 自动化 |
| 34 | POST | `/api/network/topology/refresh` | `network.topology.refresh` + `device.read` | 只读刷新（后端调度读设备） | ✅ 自动化 |

（第 13 行是"任务清单里以为有、代码里只有 DELETE"的那条，见 §9。）

---

## 4. 逐条详解

### 4.1 设备列表

`GET /api/devices` · 能力 `device.read` · 无副作用

**200**（实测，截断）：

```json
{"devices":[{"id":"1", "host":"127.10.0.11", "port":"8300", "trust":"CONFIRMED",
  "fingerprint":"SHA256:i/veWU0j…","credential":"PRESENT","createdBy":"operator",
  "createdAt":"2026-10-19T02:00:54.071614207Z"}, …],"count":4}
```

字段：`trust` ∈ `CONFIRMED` / `PENDING_TRUST`；`credential` ∈ `PRESENT` / `MISSING`。
⚠️ **类型不统一**是既有事实：物品的字段大多是**字符串**（`"port":"8300"`），
但 `count` 是**数字**（`"count":4`）。脚本按需分别处理，别假设"全是字符串"或"全是数字"。

### 4.2 加设备 · 删设备（**写路径未实测**）

`POST /api/devices` · 能力 `device.manage` · **写设备表**

请求体（扁平 JSON，值都是字符串）：

| 字段 | 必填 | 校验 |
|---|---|---|
| `id` | 是 | 非空、无控制字符；重复 ⇒ 409 `device_exists` |
| `host` | 是 | 非空、无控制字符 |
| `port` | 否 | 缺省 830；必须 1..65535 |
| `hostKey` / `fingerprint` | 否 | SHA-256 指纹（`SHA256:<base64>`，与 `ssh-keygen -lf` 同形）；两者都给时 `hostKey` 优先。**手填比 probe 弱**（我们没亲眼见过对端） |

⚠️ 本路由**不接受**口令类字段（`username`/`password` 等）⇒ 400，以免口令落进设备表文件。

**200**：`{"id":"…","state":"CONFIRMED|PENDING_TRUST","host":"…","port":"…","createdAt":"…"}`
错误：400 `bad_request`、403 `missing_capability`、409 `device_exists`。

`DELETE /api/devices?id=<设备 id>` · 能力 `device.manage` · **删设备 + 删凭据**

**200**：`{"device":"…","credential_deleted":"true|false","deleted":"true"}`
错误：400（缺 `id`）、404 `no_device`。

### 4.3 凭据（**写路径未实测**）

`POST /api/devices/credentials` · 能力 `device.credential.write` · **写 0600 凭据库**

| 字段 | 必填 | 说明 |
|---|---|---|
| `id` | 是 | 设备 id（必须在设备表里，否则 404 `no_device`） |
| `username` | 是 | 非空、无控制字符 |
| `password` | 是 | 原样使用，**不进审计**（审计只记长度） |

⚠️ 会**先连设备验证**再写：验证失败**不落盘**，返回 422/502 的具体 `credential_*` 码。
⚠️ 覆盖已有凭据是"更强"的动作（见 `device.credential.write` 的说明）——审批线里它走 `device-requests`。

**200**：`{"device":"…","key":"…","stored":"true","overwrite":"true|false","username_len":"…","password_len":"…"}`

`POST /api/devices/credentials/test`（按设备 id 测，**不落盘**）字段同上。
`POST /api/devices/credentials/test-host`（按 `host:port` 测，**不落盘**）：

| 字段 | 必填 | 校验 |
|---|---|---|
| `host` | 是 | 非空 |
| `port` | 是 | 数字 1..65535 |
| `username` | 是 | — |
| `password` | 是 | — |
| `hostKey` | 否 | 给了就按它校验对端，否则取一次再比 |

**200**（test-host）：`{"host":"…","port":"…","tested":"true","stored":"false","username_len":"…","password_len":"…"}`

判错码（两条 test 共用）：`credential_no_trust_anchor`(422)、`credential_host_key_failed`(422)、
`credential_auth_failed`(422)、`credential_unreachable`(**502**)。

### 4.4 信任锚（**写路径未实测**）

`POST /api/devices/trust/probe` · 能力 `device.manage` · 取指纹，**不写锚**
请求体：`{"id":"…"}`（必填）。

**200**（实测形态见代码）：`{"id":"…","algorithm":"SHA256","fingerprint":"SHA256:…","short":"ab:cd:…","trusted":"true|false","reason":"…","knownHostsLine":"…"}`

`POST /api/devices/trust/probe-host`：字段 `host`(必)、`port`(必，1..65535)、`hostKey`(选)。
**200**：`{"host":"…","port":"…","algorithm":"SHA256","fingerprint":"…","short":"…","trusted":"…","reason":"…"}`
错误：400（字段缺失/非法）、502 `probe_failed`。

`POST /api/devices/trust/confirm` · **写信任锚**
请求体：`{"id":"…","fingerprint":"SHA256:…","manual":"true|false"}`（`id`/`fingerprint` 必填；`manual=true` 表示人工核对后手填）。

**200**：`{"id":"…","trust":"CONFIRMED","fingerprint":"…","source":"…"}`
错误：404 `no_device`、409 `host_key_mismatch`（wrong 锚）、409 `fingerprint_mismatch`?（见 §9 注）。

`DELETE /api/devices/trust?id=<设备 id>` · **撤销信任锚**
**200**：撤销结果（同设备条目形态）；错误：400、404 `no_device`。

### 4.5 总览（实测）

`GET /api/devices/overview` · 能力 `device.read` · 无副作用

```json
{"devices":{"total":"4","trustConfirmed":"4","trustPending":"0","credentialPresent":"4","credentialMissing":"0"},
 "inspection":{"available":"true","reportsHeld":"1","devicesWithReport":"1","devicesWithFail":"0",
   "latestReceivedAt":"2026-10-26T03:37:20.747260966Z",
   "byDevice":[{"id":"oxc-d","receivedAt":"…","startedAt":"…","results":"1970",
     "counts":{"pass":"822","fail":"0","observed":"1","skippedIdleCross":"2","skippedRole":"580",
               "pendingConvergence":"0","dataMissing":"288","disabled":"0","skippedUnused":"277"},
     "notRun":"0"}]},
 "approvals":{"available":"true","pending":"0"}}
```

⚠️ `inspection.available` / `approvals.available` 是**字符串** `"true"/"false"`；为 false 时附 `required`（缺哪个能力）。

### 4.6 交叉连接（实测；**会读设备**）

`GET /api/devices/cross-links?id=<设备 id>` · 能力 `device.read` · 一次 RPC

```json
{"device":"1","takenAt":"2026-10-26T09:59:18.115051784Z","count":1,
 "links":[{"srcPort":"PORT-1-1-1","dstPort":"PORT-1-1-2","crossMode":"TWO_WAY",
   "srcDstState":"LINK_UP","dstSrcState":"LINK_UP","srcDstAbsoluteAttenDbm":6.0,
   "srcDstRelativeAttenDbm":6.0,"dstSrcAbsoluteAttenDbm":6.0,"dstSrcRelativeAttenDbm":6.0}],
 "missingPaths":[]}
```

错误：400（缺 `id`）、404 `no_device`、409 `trust_not_confirmed`（附 `required:"trust.confirm"`）、
502 `cross_links_unavailable`（附 `step`/`reason`）——**取不到就报错，绝不给空表**
（空表会被读成"这台设备没有交叉"）。

### 4.7 触发巡检（**写路径未实测**；⚠️ 巡检含一次设备写）

`POST /api/inspection/triggers` · 能力 `inspection.trigger` · **副作用：跑一轮巡检（哨兵写 + 四次取数）**

请求体：

| 字段 | 必填 | 校验 |
|---|---|---|
| `device` | 是 | 非空、无控制字符 |
| `reason` | 否 | ≤ 200 字；审计只记长度，不记原文 |

请求体上限 **4 KiB**；必须是扁平 `{字符串:字符串}`。

**202**（受理）：

```json
{"requestId":"job-1","state":"RUNNING","device":"oxc-d","startedAt":"2026-10-26T…Z"}
```

错误：400、403、404 `unknown_device`、409 `trust_not_confirmed`、
409 `inspection_running`（**单飞**：附 `runningRequestId`/`runningSince`/`runningBy`）、
429 `too_frequent`（附 `retryAfterMillis` + `Retry-After: <秒>`）。

⚠️ **202 只代表"开始跑了"**：结果要去 `GET /api/inspection/progress` 等终态、
再用 `GET /api/inspection-report` 取报告。

### 4.8 进度（实测）

`GET /api/inspection/progress?device=<设备 id>` · 能力 `inspection.read`

```json
{"device":"oxc-d","state":"SUCCESS","doneSteps":5,"totalSteps":5,"currentStep":null,
 "startedAt":"2026-10-26T03:37:17.849044609Z","finishedAt":"2026-10-26T03:37:20.751146929Z",
 "failedStep":null,
 "message":"巡检完成：11 项结论，其中 FAIL=0 · 本轮哨兵已执行：272 个口，触发后轮询 4 次得终态 NORMAL（2159ms）",
 "sentry":{"state":"ran","ports":272,"terminalState":"NORMAL","polls":4,"elapsedMs":2159}}
```

| 字段 | 说明 |
|---|---|
| `state` | `PENDING` / `RUNNING` / `SUCCESS` / `FAILED` / `CANCELLED`（终态 = 后三个） |
| `doneSteps` / `totalSteps` | 阶段进度，**今天 totalSteps = 5**（`components → sentry → links → topologies → alarms`） |
| `currentStep` | 正在做的阶段；`"sentry"` 表示正在写哨兵；`null` = 没在跑 |
| `failedStep` | 失败停在哪一步（阶段名，可能是 `sentry`） |
| `sentry` | 本轮哨兵结局；`null` = 还没走到那一步（字段见 §5.2） |

错误：400（缺 `device`）、404 `no_progress`。

### 4.9 读报告（实测；**测试脚本最常读它**）

`GET /api/inspection-report[?id=<设备 id>]` · 能力 `inspection.read`

不带参数 ⇒ 返回**最近收到的那一份**（任何设备）；带 `id` ⇒ 该设备最近一份。
（`?device=<id>` 是保留的旧别名，两者都给时 **`id` 优先**——面板按 `?id=` 写。）

结构见 §5。错误：404 `no_report`（附"已知设备"提示）。

### 4.10 巡检申请（两条审批线之一；**写路径未实测**）

> ⚠️ **两条审批线不要混**：`/api/inspection/requests*` 是"要不要跑巡检"，
> `/api/device-requests*` 是"要不要改设备（加/删/凭据/信任锚）"。错误码与状态机相似，但执行的东西完全不同。

`POST /api/inspection/requests` · 能力 `inspection.request` · 只建申请，**不碰设备**

请求体：`{"device":"…"}`（必填）＋ `{"reason":"…"}`（选，≤200 字、无控制字符）。

**202**：`{"id":"…","state":"PENDING","device":"…","digest":"…"}`
（`digest` 是**参数摘要**：批准时必须原样回传，防"你看到的与要批的不是同一件事"。）

错误：400、403 `missing_capability`、404 `unknown_device`、409 `trust_not_confirmed`、429 `too_frequent`。

`GET /api/inspection/requests[?id=…]` · 能力 `approval.decide`
**200**（实测，注意 `requests` 是**字符串**，里面才是 JSON 数组——见 §9-②）：

```json
{"requests":"[]", "count":"0"}
```

`POST /api/inspection/requests/approve` · 能力 `approval.decide`
请求体：`{"id":"…","digest":"…"}`（`digest` **必填**，否则 400）+ 可选 `{"note":"…"}`。
**200**：`{"id":"…","state":"APPROVED","device":"…","digest":"…"}`
错误：400、403、404 `no_request`、409 `already_decided` / `expired` / `digest_mismatch`。

申请状态（两条线一致）：`PENDING` →（批准）`APPROVED` →（执行）`CONSUMED`；
拒绝 ⇒ `REJECTED`；待批或票过期 ⇒ `EXPIRED`。**终态**：`CONSUMED`/`REJECTED`/`EXPIRED`。

`POST /api/inspection/requests/reject` · 同上（`digest` 可省）。
`POST /api/inspection/requests/execute` · 能力 `inspection.trigger`
请求体：`{"id":"…"}`。**副作用：真的跑巡检（含一次设备写）**。
**202**：`{"id":"…","state":"RUNNING","device":"…"}`（随后用进度/报告读结果）
错误：400、403 `not_requester`、404 `no_request`、409 `not_approved` / `ticket_expired` / `already_consumed` / `inspection_running`、429 `too_frequent`。

### 4.11 设备变更申请（**写路径未实测**）

`POST /api/device-requests` · 能力 `device.request` · 只建申请

请求体：

| 字段 | 必填 | 说明 |
|---|---|---|
| `kind` | 是 | `device.add` / `device.delete` / `device.trust.confirm` / `device.credential.write` |
| `device` | 是 | 设备 id |
| `reason` | 否 | ≤200 字 |
| `host` / `port` / `fingerprint` | 否 | 仅 `kind=device.add` 时被接收（只存这几个键） |

⚠️ **不接受口令类字段**（口令与用户名在**执行**时才提交，审批人看不到）。

**202**：`{"id":"…","state":"PENDING","device":"…","kind":"…"}`
`GET /api/device-requests[?id=…]` · 能力 `approval.decide` ⇒ `{"requests":[…],"count":"…"}`（这里是**真数组**）
`POST /api/device-requests/approve|reject` · 能力 `approval.decide` · 请求体 `{"id":"…","digest":"…","confirm":"…","note":"…"}`
`POST /api/device-requests/execute` · 能力 `approval.decide` · **真的改设备表/凭据**
错误码同上加 `challenge_mismatch` / `fingerprint_mismatch` / `host_key_mismatch` / `device_exists` / `not_an_approver`。

### 4.12 手动触发哨兵（**写路径未实测**；⚠️ 真的写设备）

`POST /api/devices/sentry/start` · 能力 `device.manage` · **副作用：向设备下发 START 并轮询到终态**

请求体（**不是**扁平字符串表——这条用真正的 JSON 解析器）：

| 字段 | 必填 | 说明 |
|---|---|---|
| `id` | 是 | 设备 id（注意不是 `device`） |
| `ports` | 否 | 字符串数组；缺省/空 ⇒ 由**该设备最近一份快照**推导"哨兵能力口" |
| `dirs` | 否 | 只能是**一个**方向，缺省 `["out"]` |

**200**：`{"device":"…","ports":<数>,"ports_from":"explicit|snapshot","dirs":"out",
"terminal_state":"…","seen_testing":"true|false","confirmed":"true|false","elapsed_ms":"…"}`

错误：400（`ports` 过多（上限 **284** 个）/名字非法/`dirs` 多值）、403、404 `no_device`、409 `trust_not_confirmed`、
409 `sentry_in_use`、409 `sentry_no_port_snapshot`（附 `required:"先跑一次巡检，或显式给出 ports"`）、
409 `sentry_no_sentry_ports`、502 `sentry_start_failed` / `sentry_session_changed` / `sentry_timeout`。

---

## 4.13 分步巡检（6 步可单独触发；缺省不用它）

巡检拆成 **5 步取数**，外加一个**只读的实时结论**。每一步都独立跑，直接作用在设备的**当前数据**上——
没有会话、没有 runId、没有「同设备唯一 / 空闲过期 / force 丢弃」。

⚠️ 整轮巡检（`POST /api/inspection/triggers`）行为未变；两条跑法现在**写同一份当前数据**。

| 方法 | 路径 | 能力 | 说明 |
|---|---|---|---|
| GET | `/api/inspection/steps?device=…` | `inspection.read` | 这台设备的数据到了哪一步 |
| POST | `/api/inspection/steps?device=…&step=…` | 取数/sentry：`inspection.trigger` | **跑一步取数**（同步） |
| DELETE | `/api/inspection/steps?device=…` | `inspection.request` | 清掉这台设备的当前数据（历史保留） |
| GET | `/api/inspection/conclusion?device=…` | `inspection.read` | **实时结论**（当前数据的纯函数） |

### 5.1 状态：`GET /api/inspection/steps?device=…`

```json
{"device":"oxc-a",
 "steps":[{"step":"components","state":"done","fetchedAt":"2026-11-19T10:14:33.006Z","partial":false},
          {"step":"sentry","state":"pending","fetchedAt":null,"partial":false},
          {"step":"links","state":"done","fetchedAt":"2026-11-19T10:14:56.511Z","partial":false},
          {"step":"topologies","state":"pending","fetchedAt":null,"partial":false},
          {"step":"alarms","state":"pending","fetchedAt":null,"partial":false}],
 "done":["components","links"],
 "serverTime":"2026-11-19T10:16:02.110Z"}
```

- `state`：`done` / `pending`（`failed` 只在响应里出现，不落库）；
- `fetchedAt`：**取自设备**的时刻（不是入库时刻）——判断"是否可能已过时"只能看它；
- ⚠️ 这里**只说数据**。结论不在这个响应里（见 5.4）：`concludedAt` / `conclusionStale`
  这类字段已随"结论是一步"一起去掉。

### 5.2 跑一步：`POST /api/inspection/steps?device=…&step=…`

步骤只有五个：`components` / `sentry` / `links` / `topologies` / `alarms`。
**没有 `conclude`**（结论不是步骤，见 5.4）。送 `step=conclude` ⇒ 400。

⚠️ **能力**：所有 POST 步骤（含只读的 `components`/`links`/`topologies`/`alarms`）都需要
`inspection.trigger`——"读设备"是要设备配合的动作，不是读 OECM 自己的数据。
agent 令牌没有这个能力 ⇒ **403 `missing_capability`**（响应里带 `required`）。
结论（5.4）只要 `inspection.read`，agent 令牌**可以**读。

| 步骤 | 前提（缺则 409 `missing_data`） | 副作用 |
|---|---|---|
| `components` | — | 读设备 |
| `sentry` | 当前数据里有 `components` | **写设备**（要 `inspection.trigger`；agent 令牌没有）；成败与逐口状态**落库**（见 5.2 末） |
| `links` / `topologies` / `alarms` | — | 读设备 |

成功 ⇒ `202`：

```json
{"device":"oxc-a","step":"components","state":"ok",
 "fetchedAt":"2026-11-19T10:14:33.006Z","durationMs":191,"reportId":null}
```

`reportId` 恒为 `null`（只有整轮巡检会产出报告）。

**`sentry` 的结局会落库**（`device_data.kind=sentry`）：否则状态接口永远显示「② 未运行」，
结论视图也拿不到"本轮跑过哨兵"，#8/#9 只能退回"设备当前值"语义。
落库内容 = `state|reason|ports|polls|elapsedMs|stalled` 一行 + 每个口一行 `端口=状态`；
读回后作为 `sentry` 观察值交给检查引擎。

**唯一会被拒的情形**是"这台设备还没取过这一步需要的数据"：

```json
{"error":"missing_data",
 "message":"这台设备还没取过这一步需要的数据：components",
 "missing":["components"],"device":"oxc-a","step":"sentry"}
```

其他错误码：`step_failed`（设备侧失败，附原始原因）、`step_in_progress`（同设备已有一步在跑，
409；设备端并发会报 `21001899`）、`unknown_device`（404）、`bad_request`（400，缺参数/未知 step）。

### 5.3 清空：`DELETE /api/inspection/steps?device=…`

```json
{"device":"oxc-a","cleared":3}
```

只清**当前数据**（`device_data`）；`data_changes` / `inspection_outcomes` / `audit_events` 全部保留。

### 5.4 实时结论：`GET /api/inspection/conclusion?device=…`

**结论 = 当前数据的纯函数**。每次请求都重算（实测 0.2–0.3 s），所以它永远对应当前数据，
不存在"过时"这件事。

```json
{"device":"oxc-a","startedAt":"…","receivedAt":"…","sentry":null,
 "counts":{"checksWithResults":11,"results":1118,"fail":2,"notRun":3},
 "verdict":"FAIL","pass":819,"fail":2,
 "missing":["links","topologies","alarms"],
 "basedOn":{"components":"2026-11-19T10:14:33.006Z"},
 "reports":[{"checkId":"1","name":"单板配置/逻辑板 ×6板型","results":[…]}, …],
 "notRun":[{"checkId":"7","reason":"DATA_NOT_COLLECTED","detail":"…"}]}
```

三条必须知道的约定：

1. **有部分数据也出结论**（用户要"采了就能看见"）：`missing` 列出还没采的类别
   （`components` / `links` / `topologies` / `alarms`），界面把它们标成灰；
   `basedOn` 给出每类数据**取自设备**的时刻。
2. **一类都没有** ⇒ `409 missing_data`（这时确实无可显示）：
   ```json
   {"error":"missing_data","message":"这台设备还没取过某些数据：components、links、topologies、alarms",
    "missing":["components","links","topologies","alarms"],"device":"oxc-a"}
   ```
3. **缺数据不会被判成"通过"**：依赖缺失类别的检查项不进 `reports`，而是进 `notRun`
   且 `reason="DATA_NOT_COLLECTED"`。拿空列表去跑"黑名单不能有 X"必然 PASS —— 那是假绿。
   同类原因还有 `disabled_by_config` / `no_implementation` / `failed` / `skipped_by_item`。

能力：`inspection.read`。不在册设备 ⇒ 404 `unknown_device`；缺 `device` ⇒ 400 `bad_request`。

⚠️ 当前数据**持久**在数据库里（重启后仍在）；只有"清空当前数据"才会消失。
⚠️ 整轮巡检（`POST /api/inspection/triggers`）也会把这一轮取到的数据写进同一份当前数据，
故两条跑法之后 `GET …/conclusion` 都能直接出结论。

### 5.5 纯 API 一条龙（可直接复用）

`tools/api-inspection-smoke.sh` 把整套流程跑了一遍，也是"只通过 API 完成采集"的参考实现：

```bash
BASE=http://127.0.0.1:3921 TOKEN_FILE=~/.oecm-api-auth.tsv \
DEV=dev1 HOST=10.0.0.9 PORT=8300 FINGERPRINT=SHA256:… \
USERNAME=u PASSWORD=p tools/api-inspection-smoke.sh
```

它断言（失败即非零退出）：

| # | 断言 |
|---|---|
| 1 | 未登记设备 ⇒ 404 `unknown_device` |
| 2 | `POST /api/devices` + `POST /api/devices/credentials` ⇒ 200 |
| 3 | 清空后无数据 ⇒ 409 `missing_data`（带 `missing` 列表） |
| 4 | 五步 `POST …/steps`（含 `sentry`）⇒ 202 |
| 5 | 状态里**五步都有** `fetchedAt` |
| 6 | 结论 200，`missing` 为空、`reports` 非空 |
| 7 | `step=conclude` / `step=nope` / 缺 `device` ⇒ 400；未知设备 ⇒ 404 |
| 8 | 只采组件 ⇒ 200 + `missing` 非空 + 至少一项 `DATA_NOT_COLLECTED` |

---

## 4.14 OXC 组网交叉视图（新增；后端主路径）

**信源边界**：外部 JSON 只提供 `oxc_nodes` / `leaf_nodes` / `spine_nodes` / `edges` 的端口→Group 映射；
`topology.full_oxc_crosses` 在解析阶段流式丢弃，不进领域对象、数据库、摘要、审计、日志或响应。
交叉只来自 `NetconfSnapshotLoader.loadCrossLinks`（现有只读 `oxc-cross` 取数链路）；不调用巡检/哨兵写路径。

| 方法 | 路径 | 能力 | 说明 |
|---|---|---|---|
| POST | `/api/network/topology/import` | `network.topology.import` | `Content-Type: application/json`，体 ≤16 MiB；全量替换；支持可选 `If-Match: "<revision>"` |
| GET | `/api/network/topology/view` | `device.read` | `Cache-Control: no-store`；只读缓存 |
| POST | `/api/network/topology/refresh` | `network.topology.refresh` + `device.read` | 请求体 `{}`；仅触发只读刷新 |

### 4.14.1 导入报文与响应

首版接受 `version` = `v3.0.260530` / `v4.0.261230`，`message_type` = `IMPORT_FULL_TOPO`，必填
`request_id` / `topology.oxc_nodes`（非空）/ `topology.edges`（数组）。`leaf_nodes` / `spine_nodes` 可缺省或空；
交换机节点须有唯一 `node_id` 与非空字符串 `group_id`。`server_nodes` 接受但不参与推导。
OXC `node_id` 为合法管理 IP（按设备表 `host` 精确匹配）；`port_num` 正整数。
OXC 端端口接受十进制正整数字符串或 JSON 整数；线路口 1..256 且不得大于声明的 `port_num`；
257..272 与 `B1..B16` 忽略并计入 `ignoredEdgeCount`；其余格式 422 `invalid_port`。
完全重复 / A-B 对调的目标边只保留一次（`duplicateEdgeCount`）；同一 OXC 端口或同一交换机物理端点指向不同对端
⇒ 422 `port_mapping_conflict`；无任何有效映射 ⇒ 422 `no_mapped_ports`；提前编译冲突均不替换旧版本。

成功 `200`：

```json
{"requestId":"Send_Alg_Topo","revision":7,"changed":true,
 "summary":{"oxcCount":1,"groupCount":2,"mappedPortCount":2,"ignoredEdgeCount":0,"duplicateEdgeCount":0},
 "warnings":[{"oxcIp":"192.0.2.10","code":"not_managed"}]}
```

语义未变（只改 `request_id`、`super_pod_id`、`full_oxc_crosses`、无关边或字段顺序）⇒ `changed:false`，revision 不变，
不清缓存、不触发设备读取。相同 `request_id` 携带不同有效拓扑仍会递增 revision 并整体替换。
`warnings[].code` 可为 `not_managed` / `trust_not_confirmed` / `credential_unavailable` / `binding_not_unique`；
这些只是运行条件，不销毁拓扑。**导入响应不包含原始报文/裁剪摘要/交叉记录。**

错误体：`{"error":"<code>","code":"<code>","message":"…","path":"topology.edges[7]",
"requestId":"…","revision":<当前>}`（后三项按场景出现）。

### 4.14.2 视图响应（`GET /api/network/topology/view`）

未导入：`200 {"state":"NOT_IMPORTED","revision":0}`。

已导入：

```json
{"state":"READY","instanceId":"boot-…","revision":7,"snapshotSeq":18,
 "generatedAt":"2026-12-17T11:00:01Z","refreshIntervalSec":10,
 "coverage":{"eligible":1,"fresh":1,"stale":0,"unavailable":0,"pending":0},
 "groups":[{"id":"1"},{"id":"2"}],
 "edges":[{"groupA":"1","groupB":"2","count":1,"staleCount":0}],
 "devices":[{"oxcIp":"192.0.2.10","status":"FRESH","refreshing":false,
   "takenAt":"2026-12-17T11:00:00Z","errorCode":null,
   "ports":[{"no":1,"groupId":"1","switchId":"192.0.2.21","switchKind":"LEAF","switchPort":"400GE1/0/17"}],
   "arcs":[{"src":1,"dst":5,"crossMode":"TWO_WAY","srcDstState":"LINK_UP","dstSrcState":"LINK_UP"}],
   "intraGroupCount":0,"qualityWarnings":[]}]}
```

- `state`：`LOADING`（有映射设备全在等待）、`READY`（全部 FRESH 且无质量冲突）、
  `PARTIAL`（有旧值/等待/失败/记录冲突）、`UNAVAILABLE`（已失败且无可用读数）。
- 设备 `status`：`PENDING`（首读未完成）、`FRESH`（成功且 ≤20s）、`STALE`（失败但有 60s 内上次成功，
  或成功读数 >20s）、`UNAVAILABLE`（从未成功且失败 / 距成功 >60s / 绑定或授权失效）、`NOT_APPLICABLE`（无有效映射）。
  阈值目前为后端常量（20s / 60s / 10s 调度 / 30s 单读超时），不是配置项。
- `coverage` 四项之和 = `eligible`（有有效映射的 OXC；`NOT_APPLICABLE` 不计入分母）。
- `edges` 是组间聚合；`staleCount` 是其中来自 STALE 设备的条数。`arcs` 保持设备方向与返回顺序；
  模式/状态缺失输出 `null`。`ports` 只列有效映射端口，按口号升序。
- `qualityWarnings[]` 稳定取值：`duplicate_cross_record` / `missing_cross_endpoint` /
  `conflicting_source` / `unmapped_cross_endpoint`（仅出现在可用读数上；有提示时 `state` 至少 `PARTIAL`）。
- 若存在最近一次手动轮次，附 `"manualRefresh":{"id":"r-42","status":"RUNNING|DONE|PARTIAL|FAILED","finishedAt":null|"…"}`。
- 响应不含原始 XML、凭据、堆栈或无关端口。

### 4.14.3 手动刷新

`POST /api/network/topology/refresh`，体 `{}`（其他非空体 400）。`202`：

```json
{"revision":7,"refreshId":"r-42","accepted":true,"coalesced":false}
```

同版本同轮次仍在执行 ⇒ 返回相同 `refreshId` 且 `coalesced:true`。无拓扑 ⇒ `409 topology_not_imported`。
`202` 只表示已受理；状态看 `GET view` 的 `manualRefresh`。

**后端实现未覆盖/说明**：
- 与巡检、写操作、现有单设备 `GET /api/devices/cross-links` 的全仓每设备共享互斥尚未实现；
  当前只保证本服务内同设备单飞与最多 4 台并发读取。
- 端口 1..256 之外只识别 257..272 与 `B1..B16` 为忽略；其他未识别格式报 422。
- 视图 `qualityWarnings` 为稳定 code 列表（未带端口明细，避免回显无关端口）。
- 调度周期/新鲜/保留/超时为代码常量，未新增配置键；重启后设备快照不恢复（只恢复拓扑，首读前 PENDING）。
- 无前端面板改动（由前端代理负责）。

---

---

## 5. 报告 JSON 的结构（实测）

### 5.1 顶层

```json
{"device":"oxc-d",
 "startedAt":"2026-10-26T03:37:17.868026936Z",
 "receivedAt":"2026-10-26T03:37:20.747260966Z",
 "sentry":{"state":"ran","ports":272,"terminalState":"NORMAL","polls":4,"elapsedMs":2159},
 "counts":{"checksWithResults":11,"results":1970,"fail":0,"notRun":0},
 "reports":[ … ],
 "notRun":[]}
```

| 字段 | 说明 |
|---|---|
| `device` | 设备 id |
| `startedAt` / `receivedAt` | 巡检开始 / 报告收到的时刻（UTC） |
| `sentry` | **本轮**哨兵结局；`null` = 本轮没有下发记录（例如旧报告） |
| `counts.checksWithResults` | 有结论的检查项个数 |
| `counts.results` | 结果条数（一个口/一块板通常一条） |
| `counts.fail` | `status=FAIL` 的条数（**只看它判断"有没有失败"**） |
| `counts.notRun` | 没跑的项数（今天计划内全有实现 ⇒ 恒为 0；不为 0 就要看 `notRun`） |
| `reports[]` | 每项一节：`{"checkId":"1","name":"…","results":[…]}` |
| `notRun[]` | 没跑的项：`{"checkId","name","reason","meaning","owner","detail"}` |

### 5.2 `sentry` 的几种形态

```jsonc
null                                                              // 本轮没有哨兵下发记录
{"state":"ran","ports":272,"terminalState":"NORMAL","polls":4,"elapsedMs":2159}
{"state":"skipped","reason":"no_capability"}                       // reason ∈ disabled/in_use/no_capability/no_sentry_ports
{"state":"failed","reason":"device_rejected"}
{"state":"failed","reason":"stalled"}                             // 卡死：放弃等待（设备侧可能仍在检测）
```

**检测进行中**（只在 `GET /api/inspection/progress` 上出现）：`sentry` 多一个 `progress` 对象，
且 `terminalState` / `polls` 此时**没有值**（它们要等落定）：

```jsonc
{"state":"ran","ports":276,"elapsedMs":150000,
 "progress":{"settled":120,"total":272,"notTestable":4,"etaMs":180000}}
```

| 字段 | 说明 |
|---|---|
| `progress.settled` | 已落定的**可测**口数（口径：状态已不是 `TESTING`） |
| `progress.total` | 分母 = 本次触发的口数**减去**不可测口数（`total ≥ settled`） |
| `progress.notTestable` | 本轮**不可能被测**的口数：`OXC_EXIST`（织构占用）/ `UNKNOWN`（读不到）——**不进分母** |
| `progress.etaMs` | 剩余时间的**估算**（毫秒）：`剩余 × (已耗时 / 已落定)`；一个口都没落定时按真机实测 **1.2 s/口** 给初值 |

⚠️ `etaMs` 是**估算**：设备没有作业进度 API，只能从"哪些口已离开 `TESTING`"反推 ⇒ 文案一律写"约"。
⚠️ 落定之后（成功或失败）`progress` 会**消失**（`null`），最终事实以 `terminalState`/`polls`/`elapsedMs` 为准。
⚠️ **没有总预算**：只要还有口在陆续落定就一直等；只有"一段时间内一个口都没落定"才判**卡死**
（`stalled`，阈值 `oecm.inspection.stallTimeoutSettleMs`，默认 60s）。卡死时未落定的口**仍是 `TESTING`**，
报告不会产出，作业记 FAILED，消息里会写清"设备侧可能仍在检测"。

### 5.3 `reports[].results[]`

```json
{"subject":"PORT-1-1-1","status":"PASS",
 "expected":"in/out 的 sentry-state 全部 == NORMAL； tolerate_sentry_states=[OXC_EXIST]",
 "actual":"本轮触发后轮询=NORMAL（快照原值 IN=NORMAL, OUT=NORMAL）",
 "detail":"…（给人看的判定说明）…",
 "source":"post_trigger"}
```

| 字段 | 说明 |
|---|---|
| `subject` | 主体（端口名 / 组件名 / **设备 id**——设备级项如 #7/#8） |
| `status` | `PASS` / `FAIL` / `OBSERVED` / `DATA_MISSING` / `SKIPPED_*` / `PENDING_CONVERGENCE` / `DISABLED` |
| `expected` / `actual` / `detail` | 期望 / 实际 / 说明（都可能为 `null`） |
| `source` | 判据来源：`post_trigger`（本轮触发后轮询）/ `snapshot`（本次快照原值）/ **`null` = 该项不区分来源** |

⚠️ **只有 `PASS`/`FAIL` 是结论**：`OBSERVED` 是"看见了但不下结论"，`DATA_MISSING` 是"没读到"，
`SKIPPED_*` 是"本项范围不管它"，`PENDING_CONVERGENCE` 是"等它收敛"。别把后几种当通过。

---

## 6. 脚本示例

### 6.1 bash：触发 → 轮询进度 → 取报告

```bash
#!/usr/bin/env bash
set -euo pipefail
API="${API:-http://127.0.0.1:3921}"
TOKEN=$(awk '$1 !~ /^#/ && NF>=3 {print $1; exit}' "${TOKEN_FILE:-$HOME/NMLite/.dsh-home/oecm-api-auth.tsv}")
DEVICE="${1:?用法: inspect.sh <设备id>}"

auth=(-H "Authorization: Bearer $TOKEN")

# ① 设备列表（确认 id 存在、信任已确认、凭据在）
curl -s "${auth[@]}" "$API/api/devices" | python3 -c 'import json,sys; d=json.load(sys.stdin); print([x["id"] for x in d["devices"]])'

# ② 触发（202 = 已受理；409/429 见文档错误码表）
code=$(curl -s -o /tmp/trig.json -w '%{http_code}' "${auth[@]}" -X POST \
  -H 'Content-Type: application/json' \
  -d "{\"device\":\"$DEVICE\",\"reason\":\"scripted smoke\"}" \
  "$API/api/inspection/triggers")
echo "trigger HTTP $code $(cat /tmp/trig.json)"

# ③ 轮询进度（1s 一次，最多 60s）；state 为终态即停
for i in $(seq 1 60); do
  curl -s "${auth[@]}" "$API/api/inspection/progress?device=$DEVICE" -o /tmp/prog.json || true
  state=$(python3 -c 'import json;print(json.load(open("/tmp/prog.json")).get("state","?"))' 2>/dev/null || echo "?")
  echo "[$i] state=$state"
  case "$state" in SUCCESS|FAILED|CANCELLED) break;; esac
  sleep 1
done

# ④ 报告 counts
curl -s "${auth[@]}" "$API/api/inspection-report?id=$DEVICE" \
  | python3 -c 'import json,sys; d=json.load(sys.stdin); print(json.dumps(d["counts"],ensure_ascii=False)); print("sentry:",json.dumps(d["sentry"],ensure_ascii=False))'
```

### 6.2 Python（requests）

```python
import json, time, os, requests

API = os.environ.get("API", "http://127.0.0.1:3921")
TOKENS = os.path.expanduser("~/NMLite/.dsh-home/oecm-api-auth.tsv")
token = next(l.split()[0] for l in open(TOKENS) if l.strip() and not l.startswith("#"))
H = {"Authorization": f"Bearer {token}"}

devices = requests.get(f"{API}/api/devices", headers=H, timeout=10)
devices.raise_for_status()
print("devices:", [d["id"] for d in devices.json()["devices"]])

device = "oxc-d"
r = requests.post(f"{API}/api/inspection/triggers", headers=H,
                  json={"device": device, "reason": "pytest smoke"}, timeout=10)
print("trigger:", r.status_code, r.json())
if r.status_code not in (202, 409):        # 409 = 正在跑，等它结束
    raise SystemExit(f"触发失败: {r.status_code} {r.text}")

deadline = time.time() + 60
while time.time() < deadline:              # 进度 1s 一次；整体 ~15s 量级
    p = requests.get(f"{API}/api/inspection/progress", headers=H,
                     params={"id": device}, timeout=10)
    if p.status_code == 404:               # 还没开始
        time.sleep(1); continue
    state = p.json()["state"]
    print("state:", state, p.json().get("doneSteps"), "/", p.json().get("totalSteps"))
    if state in ("SUCCESS", "FAILED", "CANCELLED"):
        break
    time.sleep(1)

rep = requests.get(f"{API}/api/inspection-report", headers=H,
                   params={"id": device}, timeout=10)
print("counts:", rep.json()["counts"])
print("sentry:", rep.json()["sentry"])
```

**轮询建议**：进度 **1s** 一次；一轮巡检整体 ~**15s** 量级（四次取数 + 一次哨兵 ~1.5–2s），
脚本超时给 **60s** 足够；不要在 1s 内重复轮询（没有长轮询）。

---

## 7. 测试人员最容易踩的坑

| # | 坑 | 为什么 |
|---|---|---|
| 1 | 重启后 `GET /api/inspection-report` 返回 404 | 报告**只存内存**，重启即空。先跑一次巡检再读 |
| 2 | 把 `409 inspection_running` 当失败重试 | 409 是**单飞**：这台设备正在跑。重试只会拿到新的 409；应等它跑完 |
| 3 | 把 `429` 和 `409` 混为一谈 | 429 是**间隔限制**（按 `Retry-After` 等）；409 是**正在跑**。两者处置不同 |
| 4 | 以为巡检是只读 | 巡检**含一次设备写**（触发哨兵）。只读测试请把 `oecm.sentry.startOnInspection=false` |
| 5 | 用 `401` 判断"路由不存在" | 先鉴权后路由：未知路径 + 无令牌 = 401；有令牌才是 404 |
| 6 | 把 `403` 当成令牌问题 | 403 = 令牌有效但缺能力（看 `required` 字段）；401 才是令牌问题 |
| 7 | 假设 JSON 类型统一 | 物品字段大多是**字符串**（`"port":"8300"`），但 `count` 是**数字**（`"count":4`）；按需分别处理 |
| 8 | 拿 `counts.results` 当"通过数" | 它是结果**条数**；失败看 `counts.fail`，通过看每个 `results[].status` |
| 9 | 把 `OBSERVED` / `DATA_MISSING` / `SKIPPED_*` 当通过 | 只有 `PASS` 是通过；那几种分别是"观测到但不判"、"没读到"、"范围外" |

---

## 8. 未实测项（如实列出）

1. **所有写路径的成功形态**（§4.2–4.4、4.7、4.10–4.12 里标"写路径未实测"的条目）：
   请求/响应形状按代码逐字写出，但**没有真的下发**——那会写到设备上。
2. `POST /api/devices/trust/confirm` 的 `fingerprint_mismatch` 具体触发条件：代码里该码在
   设备变更申请的 execute 分支；`trust/confirm` 自身返回 `host_key_mismatch`（两者别混）。
3. `GET /api/devices/trust` 的**成功**响应：代码里**只注册了 DELETE**（见 §9-①）。
4. 审批两条线的成功响应（approve/reject/execute 的 200/202）：只按代码写。
5. `POST /api/devices/sentry/start` 的 `ports` 推导分支（409 `sentry_no_port_snapshot` /
   `sentry_no_sentry_ports`）：按代码写；真机上从未在"无快照"状态下点过。
6. 真机上的 `429 too_frequent`：`Retry-After` 按秒向上取整（代码可读），未在真机触发过。
7. **真机告警型别与黑名单是否一致**：未核对（见 §9-⑥）。运行实例里那台是 **mock**，
   它回 `LOS`、清单写 `R_LOS`——只能说明"字符串可能不同"，不能当真实设备的结论。

---

## 9. 代码与"任务清单/直觉"不一致的地方（单列）

① **`GET /api/devices/trust` 不存在**。代码只注册了 `DELETE /api/devices/trust`（撤销锚）；
用 GET 打它返回 **405 `method_not_allowed`**（实测）。任务清单里把它列为 GET 是错的。
（设备列表里已有每台的 `trust` 字段，读"是否已确认"用 `GET /api/devices` 或 `GET /api/devices/overview`。）

② **两条申请线的 `requests` 字段类型不一致**：`GET /api/inspection/requests` 返回
`{"requests":"[]", "count":"0"}`（**字符串**里套 JSON 数组），而 `GET /api/device-requests` 返回
`{"requests":[], "count":0}`（**真数组**、数字）。脚本解析时这两条要分开写。

③ **路由条数**：任务清单说"18 条"，实际是 **26 个「方法+路径」组合 / 22 个路径**（见 §3）。

④ **令牌文件是 4 列**（第 4 列可选=能力声明，只能收窄）；任务清单只写了 3 列。

⑤ **`POST /api/devices/sentry/start` 的字段是 `id`**（不是 `device`），而 `POST /api/inspection/triggers`
用的是 `device`。两条相邻的写路径字段名不同，脚本别照抄。

⑥ **告警 `type-id` 的字符串在不同来源间**可能不同**（实测到的一个例子，**不是真机证据**）：
运行实例里被巡检的设备 `oxc-d` 是 **mock**（`mock-access-lin` 代理），它回的告警 `type-id` 是
**`LOS`**，而规格黑名单里写的是 **`R_LOS`**。#7 依"清单外 ⇒ PASS"判 PASS 是对的，
但这**不能**当作"真机的型别与清单不同"的证据——它只说明"字符串在不同来源间可能不同"。
⇒ 黑名单仍需内网用真实历史告警校正（《内网验证清单》B1）。
