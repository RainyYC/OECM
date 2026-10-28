---
name: oecm-device-status
description: 用只读命令 `oecm api` 查 OECM 的设备清单、巡检报告、巡检进度与交叉连接。当用户问"现在设备状态怎么样""有哪些设备""某台设备巡检结果""巡检跑到哪了""交叉连接"时使用。只读——不要用它改设备。
---

# 查 OECM 设备状态（只读）

## 什么时候用

用户问到下面任何一件事时，用本 skill：

- 有哪些设备 / 某台设备在不在纳管名单里；
- 某台设备的巡检结果、某检查项为什么 PASS/FAIL/OBSERVED；
- 巡检跑到哪一步了（进度 / 哨兵检测进度）；
- 交叉连接（哪两个口连在一起）。

## 怎么查（两条命令，都只读；**不需要 --config**）

> ⚠️ 如果 `oecm: command not found`（例如在源码工作区里、CLI 还没装到 PATH），
> 用仓库内的等价 shim：**`tools/oecm-shim.sh devices list`** / **`tools/oecm-shim.sh api "<path>"`**。
> 两者行为一致（都只读）。


```bash
# ① 先拿设备清单（--json 原样，便于解析；去掉 --json 是人读摘要）
oecm devices list --json

# ② 再按设备 id 查报告
oecm api "/api/inspection-report?id=<设备id>" --json
```


> ⚠️ `oecm api` / `oecm devices list` 需要知道**连哪个后端**：
> 若报「没有配置文件」，加 `--config=<OECM 配置>`（部署包内通常是安装目录下的 `oecm.properties`），
> 或设环境变量 `OECM_CONFIG`。**不要**因此改 `serve` 的启动方式——那是两件事。

其他可用路径（同样是 GET）：

| 想知道 | 命令 |
|---|---|
| 设备清单 | `oecm devices list --json` |
| 设备总览（含巡检/审批摘要） | `oecm api /api/devices/overview --json` |
| 某台设备的报告 | `oecm api "/api/inspection-report?id=<id>" --json` |
| 巡检进度（含哨兵检测进度） | `oecm api "/api/inspection/progress?device=<id>" --json` |
| 交叉连接 | `oecm api "/api/devices/cross-links?id=<id>" --json` |

⚠️ 路径写**引号**（`?id=` 里的 `&`/`?` 在 shell 里有意义）。

⚠️ **查询命令不需要配置文件**：不给 `--config` 时连 `127.0.0.1:3921`，令牌文件按
`<当前目录>/.dsh-home/oecm-api-auth.tsv` → `~/.dsh-home/oecm-api-auth.tsv` 的顺序找。
要连别的实例/别的令牌文件，给 `--config=<app.properties>` 或设环境变量 `OECM_CONFIG`
（`--config` 优先）。实际连的地址与令牌文件会打在 **stderr** 一行，读错端口时先看它。

## 报告 JSON 怎么读

只讲最要紧的几个字段（完整说明见 `docs/API-接口文档.md`）：

- `counts.fail`：**唯一**表示"有未通过结论"的数字；`counts.results` 只是结果条数，不是通过数。
- `counts.notRun`：没跑的项数（计划内现在应为 0；不为 0 时看 `notRun[]` 的 `reason`）。
- `sentry`：本轮哨兵下发/检测的结局；`null` = 本轮没有下发记录。
- `reports[].results[].status`：`PASS` / `FAIL` / `OBSERVED` / `DATA_MISSING` / `SKIPPED_*`。
  **只有 `PASS` 是通过**；`OBSERVED` 是"看见了但不下结论"，`DATA_MISSING` 是"没读到"，
  `SKIPPED_*` 是"本项范围不管它"。不要把它们说成通过。
- `reports[].results[].source`：`post_trigger`（本轮触发后轮询）/ `snapshot`（快照原值）/ `null`（不区分）。

## 没有报告时怎么说

`oecm api "/api/inspection-report?id=<id>"` 返回 `{"error":"no_report", ...}` 且**退出码 0**：
"没有报告"是一个**有效答案**，不是错误。此时应当告诉用户：

> 该设备本次启动以来还没跑过巡检，所以还没有报告。

**不要**根据设备清单、配置或历史猜测任何检查结论。

## 不要做的事

- **不要编造或推算数值**。命令没给出来的（例如某口的实际光功率），就说没查到。
- **不要绕过 `no_report`**：不要用别的数据拼一份"看起来像报告"的东西。
- **不要用本工具做任何写操作**：`oecm api` 只会发 GET，也没有写参数；
  改设备要走审批线（见 `docs/API-接口文档.md` 的写路径章节）。
- 连不上后端（退出码 7）时，直接说"后台服务没在跑"，不要把空结果说成"没有设备"。

## 退出码

| 码 | 含义 | 你该怎么说 |
|---|---|---|
| 0 | 成功（含 `no_report`） | 按 JSON 如实回答 |
| 1 | 401/403/其他 4xx-5xx | 说清是令牌问题还是请求问题（看 stderr 那一行） |
| 2 | 参数错（路径不合法、给了写参数） | 修正命令；不要试着"换个方法名"绕过 |
| 7 | 连不上本机后端 | 说"服务没在跑" |
