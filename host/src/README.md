# host

本模块为 P2 骨架，实现由成员按 shared task 落地。

- 源码：`src/main/kotlin/`
- 测试：`src/test/kotlin/`

见 DOC-EXCHANGE.md 与 goal-V2.2.md 的 §6/§9。

---

## 插件域的名字表一律由插件声明（`configKeys` / `ruleKinds`）

宿主**不得**维护只属于插件域的名字表：那会让"装一个带来新判据的插件"变成
"先改核心源码并重新发布核心"，与 §0 的"运行时插件热插拔（不重启）"直接冲突。
两次修的是同一个病的不同器官：

| 名字表 | 曾经的形态 | 现在 |
|---|---|---|
| §14 check 节的**配置键** | 手工维护的透传键 Set（t23 的过渡） | `CheckItem.configKeys` + 兜底集（`FALLBACK_CHECK_KEYS`，仅"没有任何插件声明"时生效） |
| `rule.kind` | **写死的 §14.1 闭集** | **§14.1 已知集 ∪ 各检查项声明的集**（`CheckItem.ruleKinds`） |

接线只有一条：`CheckRun` 用**同一批在册检查项**调 `declaredKeysOf(...)` 与
`declaredKindsOf(...)`，两个结果一起交给 `parseFile(...)`。分两条通路必然分叉，
而分叉的症状是"某一份声明没生效"——表现为**合法配置被误拒**（插件装了却用不了）
或**笔误被误放**（检查项根本不判它）。

⚠️ **§14.4-2 的本意不变**：它防的是**打错的 kind**（`equal_when_idle` 写成 `equal_when_idle` 之类）。
故"未知**且未声明**"照样报错——声明机制不得被放宽成"什么都收"。
⚠️ **量纲（§14.4-1）只对 §14.1 的已知 kind 生效**：宿主不认识插件 kind 的量纲约定就不猜；
那份约定的权威是插件自己的配置校验（它会拒绝"该有却没有 / 不该有却有"）。

### 顺手扫过的其它硬编码闭集（同类问题的核查结果）

| 位置 | 结论 |
|---|---|
| `ChecksConfigValidator.dbmKinds` | **同类，已随之处理**：它把 kind 分"dBm 类 / 非 dBm 类"，插件 kind 落在这份表之外会被**反向规则误拒**（"非 dBm 类不得写 value_dbm"）——现在只对 §14.1 的已知 kind 生效 |
| `ChecksConfigValidator.validPortRoles` | **不同因**：§15 明说这是闭集，且被 `southbound-model` 的 `PortRole` **枚举镜像**（改它要动模型 = 文档级决策）。⚠️ 但风险性质相同：将来若出现新角色（新板型/新设备），配置会被拒——届时应走"模型 + 文档"的正路，不要在这里偷偷加字符串 |
| `ChecksConfigValidator.validSubjects` | **不同因**：§14.2 的 subject 闭集（board/port/alarm/link）是**结果粒度**，由模型层定义，不是插件自带的名字 |
| `ChecksConfigYaml.FALLBACK_CHECK_KEYS` | **已知的过渡兜底**（仅"没有任何插件声明"时生效）——不是病，但它是**唯一**还留着的插件域名字表；收紧它之前先确认所有插件都声明了 |
