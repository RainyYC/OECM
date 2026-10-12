# plugin-checkitem — 检查项插件

八个**真实的、可热插拔的** `CheckItem` 实现（§2 检查项 **1 / 2 / 3 / 4 / 5 / 6 / 10 / 11**）：
单板配置/逻辑板、单板工作状态、TKP1OM256 输入光功率（交叉感知三分类）、
TKP1OM256 输出光功率、TKP1OMC 激光器开关、TKP1OMC 输出光功率、哨兵/MON 灭灯、
TKP1OMC 光口使用（数据源是 `links`）。
构建产物是**每项一个 jar**（可投放进 `plugins/` 目录、由 plugin-loader 在运行时装载）——
它是"插件化架构是否真的成立"的验收载体，也是"12 项检查引擎"的主体。

- SPI 声明：`src/main/resources/META-INF/services/com.oecm.plugin.Plugin`
- 插件清单：`src/main/resources/META-INF/oecm-plugin.properties`（加载器**不解类**即可读）
- 产物：`plugin-checkitem/build/libs/oecm-plugin-checkitem-<version>.jar`
- 只依赖 `plugin-api`（§6.2；`southbound-model` 的类型经 plugin-api 的 `api` 依赖传递而来）
- 不申请任何受管资源、不发任何 NETCONF 请求（§15 红线 1）

## 打包：每项一个 jar（不是大杂烩）

⚠️ plugin-loader 的裁决规则是「**一个 jar 一个插件**」：jar 内若发现多个 `Plugin` 实现且无清单
指定 id，会被判 DISABLED（"无法裁决应当加载哪一个"）；有清单时它按清单 id 过滤实例——
即一个 jar 只能声明一个插件 id。故本模块的产物形态是：

| jar | 插件 id | 能力 | §2 检查项 |
|---|---|---|---|
| `oecm-plugin-checkitem-<v>.jar` | `plugin-checkitem` | `check-item.input-power` | 3 |
| `oecm-plugin-checkitem-board-config-<v>.jar` | `plugin-checkitem-board-config` | `check-item.board-config` | 1 |
| `oecm-plugin-checkitem-board-status-<v>.jar` | `plugin-checkitem-board-status` | `check-item.board-status` | 2 |
| `oecm-plugin-checkitem-port-fault-led-<v>.jar` | `plugin-checkitem-port-fault-led` | `check-item.port-fault-led` | 10 |
| `oecm-plugin-checkitem-output-power-<v>.jar` | `plugin-checkitem-output-power` | `check-item.output-power` | 4 |
| `oecm-plugin-checkitem-source-output-power-<v>.jar` | `plugin-checkitem-source-output-power` | `check-item.source-output-power` | 6 |
| `oecm-plugin-checkitem-laser-bias-current-<v>.jar` | `plugin-checkitem-laser-bias-current` | `check-item.laser-bias-current` | 5 |
| `oecm-plugin-checkitem-port-usage-<v>.jar` | `plugin-checkitem-port-usage` | `check-item.port-usage` | 11 |

- 主 jar 落在 `build/libs/`（app 侧集成测试按名字找它，**保持不变**）；
- 另外七个落在 `build/plugin-jars/`（刻意不与主 jar 混放：混放会让"取 build/libs 里第一个 jar"
  的调用方取到不确定的产物）；
- 每个插件的清单/SPI 声明放在 `src/plugin-jars/<slug>/META-INF/...`，
  **不在** `src/main/resources`（否则会被一起打进主 jar，出现"一个 jar 里三份清单"的歧义）。

```bash
./gradlew --offline :plugin-checkitem:pluginJars   # 主 jar + 七个单项 jar 一起打
ls plugin-checkitem/build/libs plugin-checkitem/build/plugin-jars
# 把八个 jar 一起放进 plugins/，交给 plugin-loader（PluginLoader(pluginsDir, coreSpiVersion)）
```

实测（真加载器 + 八个 jar，`:app:run --args="plugins list"`）：

```
PLUGINS dir=... total=8 started=8 loaded=0 blocked=0 disabled=0
CAPABILITIES total=8
NAME                            VERSION  PROVIDER
check-item.board-config         1.0.0    plugin-checkitem-board-config
check-item.board-status         1.0.0    plugin-checkitem-board-status
check-item.input-power          1.0.0    plugin-checkitem
check-item.laser-bias-current   1.0.0    plugin-checkitem-laser-bias-current
check-item.output-power         1.0.0    plugin-checkitem-output-power
check-item.port-fault-led       1.0.0    plugin-checkitem-port-fault-led
check-item.port-usage           1.0.0    plugin-checkitem-port-usage
check-item.source-output-power  1.0.0    plugin-checkitem-source-output-power
```

装载成功的三个可观测证据：

1. 清单 id = `plugin-checkitem`，`state` 从 `DISCOVERED → LOADED → STARTED`；
2. 能力注册表里出现 `check-item.input-power@1.0.0`（`provides` 声明的能力）；
3. 插件 `onStart` 落一条审计（action = `check-item.start`，detail 含 checkId 与生效间隔）。

⚠️ 若"装了但没反应"，先查 `META-INF/services/com.oecm.plugin.Plugin` 里的类名是否
与实现类逐字一致 —— 这是唯一一个写错后**没有任何报错**的接线点
（`PluginWiringTest` 用 `ServiceLoader` 直接钉住了它）。

### 已经做过的产物级验证（可复现）

"能编译出 jar"不等于"jar 能被热装载"。下面这条探针把**产物**放进一个
父加载器不含本项目任何类的 `URLClassLoader` 里，模拟加载器的装载路径：

```bash
KOTLIN_STDLIB=$(find <GRADLE_USER_HOME> -name 'kotlin-stdlib-2.1.0.jar' | head -1)
# 探针源码见本仓提交信息/测试记录；核心三行：
#   URLClassLoader cl = new URLClassLoader(new URL[]{jar, pluginApi, southboundModel, kotlinStdlib},
#                                          ClassLoader.getPlatformClassLoader());
#   Class<?> spi = cl.loadClass("com.oecm.plugin.Plugin");
#   ServiceLoader.load(spi, cl) ...
```

实测输出（本模块交付时）：

```
插件类由谁加载  : java.net.URLClassLoader@...
ServiceLoader 发现: com.oecm.checkitem.InputPowerCheckItem
  id         = plugin-checkitem
  spiVersion = 1.0.0
  provides   = [check-item.input-power@1.0.0]
  requires   = []
  interval   = PT5M
发现插件数 = 1
清单条目存在 = true / SPI 声明存在 = true
```

## 配置契约（§14）

本插件读取 `CheckContext.config.raw()`（**本检查项的配置节**）。逐字来自 §14.3 的键：

| 键 | 语义 |
|---|---|
| `rule.kind` | **每项不同**，且**由插件声明**（见下节「插件声明」）：#3 = `power_by_fiber_presence`（按布纤登记分集合）/ #4 = `equals_when_idle` / #6 = `not_equals` / #11 = `present_in_topologies` / #1 = `equals` / #2 = `equals` 或 `in_whitelist` / #5 = `greater_than_zero` / #10 = `all_false` |
| `rule.value_dbm` | 阈值（dBm）。**没有**代码内默认值：缺了它本插件当场拒绝运行 |
| `where.port_role` | 本项覆盖的角色（§15 闭集）。缺省 = 不限定 |
| `role_overrides[]` | `{port_role: [...], rule: {...}}`，角色级阈值替换 |
| `cross_aware` | 是否启用交叉感知三分类（§2 / §13.3）。⚠️ **只有 #4 用它**：它是"空闲 = 不在交叉里"那条推导的配套开关，而该推导已被真机证据证伪（现场 `links`=0 而 `topologies`=126），#3 的 profile 会**拒绝**它 |
| `rule.when_unused` | **#11 专用**：真·空口的处置。不写 = **缺省 `skip`**（只检查已在用的口）；`observe` = 空口也报观测值（旧缺省）；`fail` = 严格模式（在册光口都应已布纤）。⚠️ 三个取值都合法，**删键是破坏性变更**故保留 |
| `defaults.power_no_light_dbm` | `rule.value_dbm` 缺省时的阈值来源 |
| `defaults.missing_data_policy` | `report` / `pass` / `fail`（缺省 `report`） |

### ⚠️ 两个插件侧补充键（§14.3 的示例里没有，但本检查项离不开它们）

§15 红线 5 要求"端口角色的判定规则**由配置给出**，不得在代码里按名字前缀猜"。
§14.3 的示例只给了"筛哪些角色"（`where.port_role`），**没有**给"哪个口是什么角色"。
故本插件要求配置补两个键：

```yaml
checks:
  - id: "3"
    subject: port
    metric: optical_port.state.input_power.instant
    where: { port_role: [BUSINESS, SR1, SR2, MONT, MONR] }
    # ⚠️ 检查项 3 的口径（真机证据）：在布纤登记里 ⇒ 期望有光；不在 ⇒ 期望无光
    rule: { kind: power_by_fiber_presence, value_dbm: -60.0 }
    # 例外集（SR/MON 这类**常亮**口）必须来自配置：§15 红线 4/5，代码里没有自动豁免
    role_overrides:
      - { port_role: [SR1, SR2, MONT, MONR], rule: { kind: not_equals, value_dbm: -60.0 } }
    # 刻意不写 cross_aware：它的"空闲"定义已被真机证据证伪，本项会拒绝

    # ---- 本插件补充的两个键 ----
    # 1) 端口 → 角色的判定规则（精确名单优先于正则；整串匹配）
    role_rules:
      - { role: BUSINESS, name_regex: "^PORT-1-1-(B?[0-9]{1,3})$" }
      - { role: SR1, ports: [PORT-1-1-SR1] }
      - { role: SR2, ports: [PORT-1-1-SR2] }
      - { role: MONT, ports: [PORT-1-1-MONT, PORT-1-11-MONT] }
      - { role: MONR, ports: [PORT-1-1-MONR, PORT-1-11-MONR] }
      - { role: ST1, ports: [PORT-1-11-ST1] }
      - { role: ST2, ports: [PORT-1-11-ST2] }
      - { role: ST3, ports: [PORT-1-11-ST3] }
      - { role: ST4, ports: [PORT-1-11-ST4] }

    # 2) 设计上就没有 input 叶的口（§2 点名 1-11 板 MONT/MONR）→ SKIPPED_ROLE
    not_applicable_ports: [PORT-1-11-MONT, PORT-1-11-MONR]
```

- 缺 `role_rules` → 本插件**拒绝运行**（而不是猜前缀、也不是"什么都不查"）。
  按前缀猜的失效形态是"设备命名一变，整组端口被静默判成别的角色"（§11 B3）。
- 缺 `not_applicable_ports` 时，1-11 板的 MONT/MONR 会落 `DATA_MISSING`
  （诊断上也说得通，但 §2 明确要求它们落 `SKIPPED_ROLE`）。
- `where` 里出现 `board_model` / `component_type` 等本项不认识的筛选键 → 拒绝：
  静默忽略筛选键会让检查范围超出运维的意图，而报告里看不出来。

## 展示文本是**纯文本**（detail / expected / actual 不得含 markdown 记号）

八个检查项写的 `detail` 就是运维在 CLI、面板与第三方 JSON 里读到的那句话。
契约（engine 的 `DisplayText` 文件头写了完整理由）：**它是纯文本，不得含 `**` / 反引号 /
`[文字](链接)` 这类 markdown 记号**。

为什么不定成"detail 是 markdown"：同一份文本有三个消费端（CLI / JSON / GUI），
要求每一个都自带渲染器是**把成本推给三个地方**；而终端里记号不是强调、是噪音
（本项目实际出现过面字面的 `**`）。

**要强调怎么办 —— 靠结构，不靠记号**：
   · 结论强度 ⇒ **状态**（PASS / FAIL / OBSERVED / SKIPPED_* / DATA_MISSING）；
   · "该谁处理" ⇒ `notRun.reason.owner` 字段；
   · "缺什么数据" ⇒ `expected` / `actual` 字段；
   · 段首 `⚠️` 与中文引号「」是纯字符，可以继续用。

**守卫**：`PlainText.assertPlain(...)` 挂在每个用例的公共出口上（`runItem` / `Fx.runCheck` /
`runPortUsage` 的收尾）⇒ 200+ 个既有用例同时守着这条契约；另有
`DisplayTextContractTest` 专门扫**配置校验消息**（它们不走"结果"那条路，但同样打在终端上）。
守卫**刻意不误报**领域记号：`SKIPPED_*` / `PORT-*` / `#8` / 列表项 `- ` / 标识符里的 `_`
都不是记号（误报会让人去改不是记号的东西）。

## 插件声明（`configKeys` / `ruleKinds`）—— 核心不得硬编码只属于插件域的名字表

两份声明都是**插件与宿主之间的契约**（宿主据此校验 §14 配置），
且**都必须"声明了就用、用了就声明"**：

| 声明 | 宿主用它做什么 | 说不准的后果 |
|---|---|---|
| `configKeys` | 把"插件键"与**笔误**分开（§14.4 未知键警告） | 漏报 ⇒ 合法键被报成「不认识」（假警报，本项目已栽过）；多报 ⇒ 笔误静默通过 |
| `ruleKinds` | §14.4-2 的放行集 = **§14.1 已知集 ∪ 声明集** | 漏报 ⇒ **插件自己的判据在启动期被拒**（装了却用不了）；多报 ⇒ 宿主的校验说谎 |

本插件各检查项声明的 kind：

| # | `ruleKinds` | 其中属**扩展**（不在 §14.1）的 |
|---|---|---|
| 1 | `equals` | — |
| 2 | `equals`, `in_whitelist` | **`in_whitelist`**（⚠️ 声明机制落地前它**根本写不出来**：功能实现了，配置一写就被 §14.4-2 拒） |
| 3 | `power_by_fiber_presence`, `not_equals` | **`power_by_fiber_presence`** |
| 4 | `equals_when_idle` | — |
| 5 | `greater_than_zero` | — |
| 6 | `not_equals` | — |
| 10 | `all_false` | — |
| 11 | `present_in_topologies` | **`present_in_topologies`** |

⚠️ 扩展 kind 必须同时登记在 `Section14_1Kinds.EXTENSIONS`（`RuleKindDeclarationTest` 会断言
"插件声明的扩展集 == 登记集"）——**属规格偏离，需经 DOC-EXCHANGE**。
⚠️ 量纲（该不该有 `value_dbm`）**不由 `ruleKinds` 表达**：§14.4-1 的量纲规则编码的是 §14.1
各 kind 的约定，宿主不认识插件 kind 的约定就不猜——那份约定的权威是本插件的配置校验
（缺 `value_dbm` 当场拒绝运行，有测试钉住）。

### ⚠️ 脆弱点：检查项 4 是"交叉 DOWN 单独立项上报"的**唯一载体**

交叉态三分类由共用判定体 `PortPowerJudge` 在 `cross_aware && kind == equals_when_idle` 时执行。
检查项 3 **已不再走这条路**（判据改为按布纤登记分集合），故今天只剩 #4 覆盖"交叉 DOWN"。
"只剩一处覆盖"的检测，任何一次改动都可能把它**静默清空**：
改 #4 的 kind / `cross_aware` / 范围（BUSINESS）前，先确认交叉 DOWN 仍有归属；
将来 P4 的**交叉管理**（§2 的 #12）落地后，这条应有**独立归属**。
（反过来，#4 的 `equals_when_idle` 语义在真机上是对的：输出有光要求 OXC 真的切光过去，
故"不在交叉里 ⇒ 不输出"对**输出**成立，对**输入**不成立——#3 被证伪的是输入那侧。）

## 八个检查项的判据来源（哪一个配置键）

| # | 检查项 | 数据源 | 判据键（**判据值只能来自配置**） | 范围键 |
|---|---|---|---|---|
| 1 | 单板配置/逻辑板 | `components[].description`（= `state/description`） | `rule.kind: equals` + **`board_expectations[].description`**（逐实例的期望板型码，§1.2 表） | `where.component_type` |
| 2 | 单板工作状态 | `components[].operStatus`（= `state/oper-status`） | `rule.kind: equals` + `rule.value`，**或** `rule.kind: in_whitelist` + `rule.values[]`（`[待验] §11.2-B2`） | `where.component_type`（+ `board_components[]` 显式名单） |
| 3 | 输入光功率 | `opticalPorts[].inputPower` + **`topologies[].oxcPort`（布纤登记）** | `rule.kind: power_by_fiber_presence` + `rule.value_dbm`（在登记中 ⇒ ≠ 阈值；不在 ⇒ == 阈值）（+ `role_overrides[].rule` 表达常亮口） | `where.port_role` + `role_rules` |
| 4 | TKP1OM256 **输出**光功率 | `opticalPorts[].outputPower`（= `optical-port/state/output-power`） | `rule.kind: equals_when_idle` + `rule.value_dbm`（+ `role_overrides[].rule`） | `where.port_role` + `role_rules` |
| 5 | TKP1OMC 激光器开关 | `components[].laserBiasCurrentMa`（= **`transceiver`**/state/laser-bias-current，与 `optical-port` **兄弟**） | `rule.kind: greater_than_zero`（**mA，不归一化**；§14.1 无取值字段） | `where.port_role` + `role_rules` |
| 6 | TKP1OMC **输出**光功率 | `opticalPorts[].outputPower`（同上，**仅 ST1-4**） | `rule.kind: not_equals` + `rule.value_dbm`（**与 #4 方向相反**） | `where.port_role` + `role_rules` |
| 10 | 哨兵/MON 灭灯 | `components[].properties`（`properties/property[name]/state/value`） | `rule.kind: all_false` + **`properties[]`**（精确 YANG property 名，§2：`rx-port-fault`/`tx-port-fault`） | `where.port_role` + `role_rules` |
| 11 | TKP1OMC 光口使用 | **`topologies[].oxcPort`（布纤登记）** —— 不再是 `links`；`links` 只作观测维度（并参与**范围**判定） | `rule.kind: present_in_topologies`；`rule.when_unused`（`skip` 缺省 / `observe` / `fail`）。**缺省 = 只检查已在用的口**（R15 裁决） | **候选集**=全部 `PORT-*`（§14.2：284）∪ 布纤登记中的口；**被检查的**=在 `topologies` **或** `links` 中的口；可选 `where.port_role` + `role_rules` |

八个检查项共享的键：`defaults.missing_data_policy`（缺省 `report`）、
`role_rules` / `not_applicable_ports`（端口类）、`where.*`、`rule.kind`。
判定体也**只有一份**：检查项 3/4/6 共用 `PortPowerJudge`（按叶参数化，叶不同而已）。

**检查项 1 的两个补充键**：`board_expectations[]`（判据值表）、`expected_component_count`（可选自查）。
**检查项 2 的一个补充键**：`board_components[]`（可选显式名单，用于把 `state/type` 缺失的板纳入范围）。
**检查项 1 的一个"拒绝键"**：`require_config_name: true` → 当场拒绝运行（见下）。

## `[待验]` 清单（本模块内标注的未验证项）

| 标注 | 位置 | 含义 | 闭环后要做什么 |
|---|---|---|---|
| `[待验] §11.2-B2` | 检查项 2 的 kind/取值/每条结果 detail | 设备侧 `oper-status` 全集未知，仅见 `ACTIVE`：判 `== ACTIVE` 还是 `∈ 白名单` 未裁决 | 由配置选择形态（两种都实现）；真机事实到手后把选定的形态回填进 §14.1/§14.3，并删除本标注 |
| 契约缺口（无编号） | 检查项 1 的 `require_config_name` | §2 的「+config/name 存在」子判据在 §13.2 的 `Component` 上**没有可读字段**，missingPaths 也没有该路径 → 本项只实现 `description == 板型码` | 模型侧补 `configName` 字段或缺失路径常量后，再实现该子判据 |
| `[待验]`（模型侧） | 检查项 2 的白名单取值校验 | 配置里写模型 `OperStatus` 未收录的取值会被拒绝；真机若确有该合法值，需先补进 §13.2 的模型 | 补模型枚举 → 配置即可写 |
| **`[待验] §2-11 极性`** | 检查项 11 的文件头、校验消息、每条结果 detail | §2 只说"在任一 link 的 src/dst 中即视为已使用"，**未定义"未使用"该判什么** | 已裁决（DOC-EXCHANGE R15）：**只检查已在用的口**（在 `topologies` **或** `links` 中）；真·空口逐条 **`SKIPPED_UNUSED`（范围跳过）**（缺省 `skip`），`observe`/`fail` 为旧口径可选值 |
| **`[待验] topologies 的"容器缺席"`**（转内网确认） | 检查项 3 的空表提示、检查项 11 的空表观测 | 「RPC 成功但响应里没有 `topologies` 容器」按 §4.5 为 `links` 确立的语义算"设备没有该数据"（**不是**取不到）。**设备是否真的存在"有布纤登记、但响应里没有该容器"的形态？** | 若存在，则"容器缺席 = 无登记"对 topologies **不成立**，需回改**取数层**（本插件已把两种读法写进结论，见下）；若不存在，把结论写进文档并删除本标注 |
| **`[待验] links 的引用完整性`**（只报告） | 检查项 11 的观测维度 | `links` 引用的端口**不在** `components` 里是否算异常——**未实现判定**（样本自身即为反例） | 先要文档结论；现有观测口径（`UNPATCHED_BUT_CROSSED` / `PATCHED_NOT_IN_COMPONENTS`）可无风险上线 |
| `[待验] §13.2 单位` | 检查项 5 的文件头、结果 detail | `laser-bias-current` 的单位（**mA**）在 §13.2 标注为"属【待验】：真机仅见 5.3/2.7/7.3/8.1 量级" | `> 0` 判据不受影响；真机核对后若单位不同，改报告量纲即可 |
| **§2/§14.3 判据 vs §13.2 模型（缺口）** | `where.board_model`（#1/#4/#5/#6/#11 共用文案 `ConfigCommon.BOARD_MODEL_GAP`） | §14.3 给 #5/#6 的 where 写了 `board_model: P1OMC`，但 §13.2 的 `Component`/`OpticalPort` **没有"端口 → 所属板卡"的关联**，且端口名是不透明字符串、不得 parse 槽位语义（§11 B3） | 本实现**指名到键地拒绝**（不静默忽略）；模型侧补 port→board 关联后即可支持 |

## 判定语义（§2 / §13.3）

对每个候选端口（组件名以 `PORT-` 开头 ∪ 有 optical-port 容器），按顺序：

1. 命中 `not_applicable_ports` → `SKIPPED_ROLE`
2. 没有角色规则命中 → `SKIPPED_ROLE`（**不猜**）
3. 角色不在 `where.port_role` 内 → `SKIPPED_ROLE`（ST1-4 走这一档）
3.5 **按布纤登记分集合**（**只对 `power_by_fiber_presence` 生效**，检查项 3 的唯一基础判据）：
   查 `DeviceSnapshot.topology(port)`——在登记中 ⇒ 期望**有光**（无光 = `FAIL`，原因写明 **LOS/断纤**）；
   不在 ⇒ 期望**无光**（有光 = `FAIL`，原因写明 **意外/误插**）。
   ⚠️ 布纤登记**为空表**时，每个带光口都会落到"意外/误插"侧 ⇒ detail 必须点出
   "布纤登记为空表"并给出核实提示（"设备真的没有登记"与"响应里没有容器"两种读法**无法区分**）。
   ⚠️ 集合成员事实同时进 `expected`/`detail`（报告里要能看出结论是按哪一侧判的）。
4. 交叉感知（**只对 `equals_when_idle` 生效**，即**只有检查项 4**；复用 `southbound-model` 的 `CrossClassifier`）：
   - 空闲 → 套用无光判据
   - 应激活方向均 `LINK_UP` → `SKIPPED_IDLE_CROSS`
   - 任一**应激活方向** `LINK_DOWN` → `FAIL`（**单独立项上报**，不套用无光判据）
   - 交叉 state 读不到 → `DATA_MISSING`（`absent ≠ LINK_DOWN`）
   - ⚠️ `ONE_WAY` 的返向 `dst-src-state=LINK_DOWN` 是设计正常态，**不判**（否则全量误报）
5. 取功率叶：叶缺失 → 按 `missing_data_policy`（缺省 `DATA_MISSING`）；
   **`-60.0` 是真实测量值，不是缺失**（§13.1-2）
6. 比较：`== value_dbm` / `!= value_dbm`

⚠️ 端口自身的 `optical-port/state/link-state` 与光功率**不参与**交叉 UP/DOWN 判定
（两者相互独立，§4.5 实测）。

### 检查项 1（单板配置/逻辑板）

候选集 = `where.component_type` 选中的组件 ∪ `board_expectations` 点名的组件（并集：
只看类型会让 `state/type` 未返回的板整条消失；只看配置表则发现不了多出来的板）。逐实例：

1. 配置点名但快照里没有该组件 → `DATA_MISSING`（§13.1「节点不存在 = 未知」，不是 FAIL）
2. 组件在候选集里但配置未覆盖 → `SKIPPED_ROLE`（显式记录，不静默消失）
3. `state/description` 缺失 → 按 `missing_data_policy`
4. `description == board_expectations[].description` → `PASS` / `FAIL`

### 检查项 2（单板工作状态）

候选集同上（`where.component_type` ∪ `board_components`）。逐实例：

1. `oper-status` 为 null（叶未返回**或**取值不被模型收录）→ 按 `missing_data_policy`
2. `rule.kind=equals` → `== rule.value`；`rule.kind=in_whitelist` → `∈ rule.values[]`
3. 结果 detail 一律带 `[待验] §11.2-B2`（这个结论依赖尚未闭环的真机事实）

### 检查项 4（TKP1OM256 输出光功率）

与检查项 3 逐字同构（同一份判定体 `PortPowerJudge`），只有两点不同：
叶是 `output-power`；`where.port_role` 是 `[BUSINESS]`（§14.3）。
候选集、交叉三分类（空闲→套判据 / 活跃→`SKIPPED_IDLE_CROSS` / DOWN→单独立项 / 未知→缺失）、
缺失语义、`role_overrides` 全部一致。**ST1-4 落 `SKIPPED_ROLE`**（§2 明确归检查项 6）。

⚠️ #4 与 **#6** 读同一个叶、方向相反（`== -60.0` vs `!= -60.0`）：抄错会让**两份报告同时全反**。
三道防线：`profile.allowedKinds` 按项收紧（连 `role_overrides` 一起管）、
`SourceOutputPowerCheckTest` 里"同一快照、两项结论相反"的对照断言、共用判定体。

### 检查项 5（TKP1OMC 激光器开关）

`components` / **`transceiver`**/state/laser-bias-current（**与 `optical-port` 是兄弟节点**，§1.4 实测）
→ ST1-4 全部 `> 0`（`>0` = LASER open；`=0` = close）。

⚠️ **量纲是 mA，不做 0.1 归一化**（§1.4-6 点名的非 dBm 叶）。这条最阴：判据是 `> 0`，
误按 0.1dBm ÷10 **不改变判定结果**，只把报告量纲写错十倍——故用
`actual == "5.3 mA"` 把它钉死，并把"mA、不归一化"写进文件头/校验消息/每条 detail。
`rule` 里出现 `value_dbm`/`value` 会被拒绝（`greater_than_zero` 在 §14.1 无取值字段）。

### 检查项 6（TKP1OMC 输出光功率）

`components` / `optical-port/state/output-power`（**仅 ST1-4**）→ 全部 `!= -60.0`。
MONT/MONR 与业务口落 `SKIPPED_ROLE`。**不做交叉感知**：ST1-4 是光源口、不参与交叉，
`cross_aware: true` 会被拒绝（否则一条活跃交叉会把"光源不出光"这个真故障一并跳过）。

### 检查项 10（哨兵/MON 灭灯）

候选集 = 组件名以 `PORT-` 开头（§2 的 filter 策略 1）∪ `role_rules` 精确点名的口。逐口：

1. `not_applicable_ports` → `SKIPPED_ROLE`
2. 没有角色规则命中 → `SKIPPED_ROLE`（**网管口 `PORT-1-71/72-NM` 走这一档**，不是 FAIL）
3. 角色不在 `where.port_role` 内 → `SKIPPED_ROLE`
4. 配置点名但快照里没有该口 → 按 `missing_data_policy`
5. 逐 property 取值：任一 `true` → `FAIL`；取值既非 `true` 也非 `false` → `FAIL`（**不猜成 false**）；
   任一缺失 → 按 `missing_data_policy`；否则 `PASS`

⚠️ 本项**不读** `crossLinks`：灭灯 ≠ 交叉 DOWN，两套独立检测不得互为代理（§2 / §13.3）。

### 检查项 11（TKP1OMC 光口使用）

**判据依据 = `topologies`（布纤登记）成员**（维护侧裁决）："已使用 / 已布纤"的正确语义是
布纤登记成员。⚠️ 曾经用 `links`（在不在交叉里）——那会让极性选择的**爆炸半径失真 126 倍**
（现场 `links`=0 而 `topologies`=126：126 个"已布纤未开通"的口会被判成"未使用"）。
旧 kind `present_in_any_link` 在本项被**明确拒绝**（它判的是 links，名字与实现必须一致）。

★ **范围（用户裁决 R15）：只检查"已在用的口"** —— `在 topologies 里（有布纤登记）` **或**
`在 links 里（有交叉）` ⇒ 检查；两者都没有 ⇒ **跳过**（真·空口，逐条 `SKIPPED_ROLE`，计数可见）。
理由：用户现场"端口不太可能是插满的"，"所有光口都应当被使用"这条前提不成立，判 FAIL 只会刷噪声。
⚠️ **交叉就是使用**：`UNPATCHED_BUT_CROSSED`（无登记、却有交叉）因此**在范围内**——
一刀切成"没登记就跳过"，会把**最像真故障**的那条信号一起跳掉。

**在范围内（在用）的口缺省 = 仅报告观测值**（`CheckStatus.OBSERVED`，R15 裁决），**不判故障**。
观测值同时给出**两个独立事实**的组合（它们互相推不出来）：

| `actual` | 含义 |
|---|---|
| `PATCHED_AND_CROSSED` | 已布纤 **且**已有交叉：正常在用 |
| **`PATCHED_NOT_CROSSED`** | **已布纤但无交叉** ← 现场 126 口的形态（布了纤、未开通业务） |
| `UNPATCHED_BUT_CROSSED` | 未布纤却有交叉：**只如实记录，不判**（"交叉是否允许预配在未布纤的口上"无文档结论） |
| `UNPATCHED` | 未布纤、无交叉 |
| `PATCHED_NOT_IN_COMPONENTS` | 拓扑登记了、本次 `components` 里没有（悬空登记，同样只记录） |

前四个取值里**在范围内的**一律是观测值：不是通过（`PASS`）、不是故障（`FAIL`）、也不是跳过
（`SKIPPED_*` 的语义是"没评估"，而本项评估了）。
⚠️ `UNPATCHED`（无登记、无交叉）**不在范围内** ⇒ 缺省下逐条 **`SKIPPED_UNUSED`**（范围跳过；
detail 写明"本项范围不覆盖它、不是不适用"）；`observe` 口径下它照旧报 `OBSERVED`。
★ 为什么用 `SKIPPED_UNUSED` 而不是 `SKIPPED_ROLE`（t52）：状态码的用途是**聚合与筛选**——
把空口（real-field 158 条）与真正因角色跳过的（8 条）混在一个取值里，按 `SKIPPED_ROLE`
筛出来的结果就没有意义了。

`rule.when_unused` 的三个取值（**都不删，既有配置文件行为不变**）：
  · 不写 / `skip`（**缺省**）：真·空口**不检查**（逐条 `SKIPPED_UNUSED`）；
  · `observe`（旧缺省）：空口也报观测值（`OBSERVED` + `UNPATCHED`）；
  · `fail`（严格模式）：空口 ⇒ `FAIL`（语义 = "在册光口都应已布纤"）。
`topologies` 为空表是"设备没有布纤登记"这个**正常态**：缺省下每个口都是真·空口 ⇒ 逐条跳过
（detail 写明"topologies 0 条"），`observe` 下全部观测为 `UNPATCHED`，`fail` 下全部 `FAIL`。

**候选集** = `PORT-*` 组件 ∪ `role_rules` 里的精确名单 ∪ **布纤登记中的口**：
最后一项是刻意的——悬空登记（登记了但组件里没有）也必须有观测结论，
否则"设备与台账不一致"会从报告里整条消失（§15 红线 3）。
范围之外的口（监控/哨兵/光源/网管口）落 `SKIPPED_ROLE` 而不是 `DATA_MISSING`——
范围判定先于"组件在不在快照里"。
⚠️ 与本项新增的 `SKIPPED_UNUSED` 的分工：`SKIPPED_ROLE` = 按**角色**（`where.port_role` /
`not_applicable_ports`）跳过；`SKIPPED_UNUSED` = 按**范围口径**跳过（真·空口，`when_unused: skip`）。

## 插件私有配置

只有一项（`CoreContext.config` 的命名空间里）：`interval_seconds`，覆盖建议调度间隔
（缺省 300s = §15 建议的下限）。判据阈值**不**在这里 —— 把阈值放进插件私有命名空间会造成
"运维要改两处才生效"。

## 测试

```bash
./gradlew --offline :plugin-checkitem:test
```

**219 个用例 0 失败 0 跳过**（声明数 == 执行数，逐文件核对），分组：

| 测试类 | 条数 | 覆盖 |
|---|---|---|
| `BoardConfigCheckTest` | 20 | 检查项 1：10 实例判定、缺失/不适用、期望表来自配置、§14.4 拒绝路径 |
| `BoardStatusCheckTest` | 17 | 检查项 2：`equals` / `in_whitelist` 两种形态、缺失语义、`[待验] §11.2-B2` 标注 |
| `PortFaultLedCheckTest` | 24 | 检查项 10：272 口范围、网管口不属范围、与交叉互相独立、布尔解析严格性 |
| `InputPowerCheckTest` | 23 | 检查项 3：三分类、ONE_WAY 方向、角色分流、缺失语义、阈值来自配置 |
| `CheckConfigValidationTest` | 25 | §14.4 各类拒绝路径（kind 闭集、角色闭集、scope 一致性、角色规则自洽） |
| `PluginWiringTest` | 17 | 检查项 3 的 SPI 发现、清单一致、依赖卫生、生命周期 |
| `OutputPowerCheckTest` | 24 | 检查项 4：272 口范围、ST1-4/MON 跳过、交叉三分类、方向（==）、阈值来自配置 |
| `SourceOutputPowerCheckTest` | 16 | 检查项 6：ST1-4 范围、**与 #4 的方向对照**、方向（!=）、cross_aware 被拒 |
| `LaserBiasCheckTest` | 16 | 检查项 5：mA 量纲不归一化、=0 即 close、transceiver 兄弟关系、缺失语义 |
| `PortUsageCheckTest` | 18 | 检查项 11：src/dst 双向、两种极性、**空 links 表的结论**、284 口范围、死配置 |
| `CheckItemPluginWiringTest` | 19 | 各检查项插件的身份不重复、每个 jar 的清单/SPI 与代码一致、生命周期五条、无设备访问面 |

变异验证（把实现改坏 → 确认断言真的会红 → 还原）记录在 `MUTATION-NOTES.md`。
