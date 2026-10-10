# plugin-checkitem — 检查项插件

八个**真实的、可热插拔的** `CheckItem` 实现（§2 检查项 **1 / 2 / 3 / 4 / 5 / 6 / 10 / 11**）：
单板配置/逻辑板、单板工作状态、TKP1OM256 输入光功率（交叉感知三分类）、
TKP1OM256 输出光功率、TKP1OMC 激光器开关、TKP1OMC 输出光功率、哨兵/MON 灭灯、
TKP1OMC 光口使用（数据源是 `links`）。
构建产物是**每项一个 jar**（可投放进 `plugins/` 目录、由 plugin-loader 在运行时装载）——
它是"插件化架构是否真的成立"的验收载体，也是"12 项检查引擎"的主体。

- SPI 声明：`src/main/resources/META-INF/services/com.nmlite.plugin.Plugin`
- 插件清单：`src/main/resources/META-INF/nmlite-plugin.properties`（加载器**不解类**即可读）
- 产物：`plugin-checkitem/build/libs/nmlite-plugin-checkitem-<version>.jar`
- 只依赖 `plugin-api`（§6.2；`southbound-model` 的类型经 plugin-api 的 `api` 依赖传递而来）
- 不申请任何受管资源、不发任何 NETCONF 请求（§15 红线 1）

## 打包：每项一个 jar（不是大杂烩）

⚠️ plugin-loader 的裁决规则是「**一个 jar 一个插件**」：jar 内若发现多个 `Plugin` 实现且无清单
指定 id，会被判 DISABLED（"无法裁决应当加载哪一个"）；有清单时它按清单 id 过滤实例——
即一个 jar 只能声明一个插件 id。故本模块的产物形态是：

| jar | 插件 id | 能力 | §2 检查项 |
|---|---|---|---|
| `nmlite-plugin-checkitem-<v>.jar` | `plugin-checkitem` | `check-item.input-power` | 3 |
| `nmlite-plugin-checkitem-board-config-<v>.jar` | `plugin-checkitem-board-config` | `check-item.board-config` | 1 |
| `nmlite-plugin-checkitem-board-status-<v>.jar` | `plugin-checkitem-board-status` | `check-item.board-status` | 2 |
| `nmlite-plugin-checkitem-port-fault-led-<v>.jar` | `plugin-checkitem-port-fault-led` | `check-item.port-fault-led` | 10 |
| `nmlite-plugin-checkitem-output-power-<v>.jar` | `plugin-checkitem-output-power` | `check-item.output-power` | 4 |
| `nmlite-plugin-checkitem-source-output-power-<v>.jar` | `plugin-checkitem-source-output-power` | `check-item.source-output-power` | 6 |
| `nmlite-plugin-checkitem-laser-bias-current-<v>.jar` | `plugin-checkitem-laser-bias-current` | `check-item.laser-bias-current` | 5 |
| `nmlite-plugin-checkitem-port-usage-<v>.jar` | `plugin-checkitem-port-usage` | `check-item.port-usage` | 11 |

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

⚠️ 若"装了但没反应"，先查 `META-INF/services/com.nmlite.plugin.Plugin` 里的类名是否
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
#   Class<?> spi = cl.loadClass("com.nmlite.plugin.Plugin");
#   ServiceLoader.load(spi, cl) ...
```

实测输出（本模块交付时）：

```
插件类由谁加载  : java.net.URLClassLoader@...
ServiceLoader 发现: com.nmlite.checkitem.InputPowerCheckItem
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
| `rule.kind` | `equals_when_idle`（空闲口无光判据）或 `not_equals`（SR/MON 分流） |
| `rule.value_dbm` | 阈值（dBm）。**没有**代码内默认值：缺了它本插件当场拒绝运行 |
| `where.port_role` | 本项覆盖的角色（§15 闭集）。缺省 = 不限定 |
| `role_overrides[]` | `{port_role: [...], rule: {...}}`，角色级阈值替换 |
| `cross_aware` | 是否启用交叉感知三分类（§2 / §13.3） |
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
    rule: { kind: equals_when_idle, value_dbm: -60.0 }
    role_overrides:
      - { port_role: [SR1, SR2, MONT, MONR], rule: { kind: not_equals, value_dbm: -60.0 } }
    cross_aware: true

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

## 八个检查项的判据来源（哪一个配置键）

| # | 检查项 | 数据源 | 判据键（**判据值只能来自配置**） | 范围键 |
|---|---|---|---|---|
| 1 | 单板配置/逻辑板 | `components[].description`（= `state/description`） | `rule.kind: equals` + **`board_expectations[].description`**（逐实例的期望板型码，§1.2 表） | `where.component_type` |
| 2 | 单板工作状态 | `components[].operStatus`（= `state/oper-status`） | `rule.kind: equals` + `rule.value`，**或** `rule.kind: in_whitelist` + `rule.values[]`（`[待验] §11.2-B2`） | `where.component_type`（+ `board_components[]` 显式名单） |
| 3 | 输入光功率 | `opticalPorts[].inputPower` | `rule.kind: equals_when_idle` + `rule.value_dbm`（+ `role_overrides[].rule`） | `where.port_role` + `role_rules` |
| 4 | TKP1OM256 **输出**光功率 | `opticalPorts[].outputPower`（= `optical-port/state/output-power`） | `rule.kind: equals_when_idle` + `rule.value_dbm`（+ `role_overrides[].rule`） | `where.port_role` + `role_rules` |
| 5 | TKP1OMC 激光器开关 | `components[].laserBiasCurrentMa`（= **`transceiver`**/state/laser-bias-current，与 `optical-port` **兄弟**） | `rule.kind: greater_than_zero`（**mA，不归一化**；§14.1 无取值字段） | `where.port_role` + `role_rules` |
| 6 | TKP1OMC **输出**光功率 | `opticalPorts[].outputPower`（同上，**仅 ST1-4**） | `rule.kind: not_equals` + `rule.value_dbm`（**与 #4 方向相反**） | `where.port_role` + `role_rules` |
| 10 | 哨兵/MON 灭灯 | `components[].properties`（`properties/property[name]/state/value`） | `rule.kind: all_false` + **`properties[]`**（精确 YANG property 名，§2：`rx-port-fault`/`tx-port-fault`） | `where.port_role` + `role_rules` |
| 11 | TKP1OMC 光口使用 | **`crossLinks`**（= `links`，**独立数据根**，与 `components` 并列） | `rule.kind: present_in_any_link` + **`rule.when_unused: fail\|skip`**（§2 未定义，必填） | 缺省**全部** `PORT-*`（§14.2：284）；可选 `where.port_role` + `role_rules` |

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
| **`[待验] §2-11 极性`** | 检查项 11 的文件头、校验消息、每条结果 detail | §2 只说"在任一 link 的 src/dst 中即视为已使用"，**未定义"未使用"该判 FAIL 还是跳过** | 已做成必填键 `rule.when_unused: fail\|skip`（缺配置即拒绝运行，不替文档裁决）；文档裁决后收窄 schema 并删除本标注 |
| `[待验] §13.2 单位` | 检查项 5 的文件头、结果 detail | `laser-bias-current` 的单位（**mA**）在 §13.2 标注为"属【待验】：真机仅见 5.3/2.7/7.3/8.1 量级" | `> 0` 判据不受影响；真机核对后若单位不同，改报告量纲即可 |
| **§2/§14.3 判据 vs §13.2 模型（缺口）** | `where.board_model`（#1/#4/#5/#6/#11 共用文案 `ConfigCommon.BOARD_MODEL_GAP`） | §14.3 给 #5/#6 的 where 写了 `board_model: P1OMC`，但 §13.2 的 `Component`/`OpticalPort` **没有"端口 → 所属板卡"的关联**，且端口名是不透明字符串、不得 parse 槽位语义（§11 B3） | 本实现**指名到键地拒绝**（不静默忽略）；模型侧补 port→board 关联后即可支持 |

## 判定语义（§2 / §13.3）

对每个候选端口（组件名以 `PORT-` 开头 ∪ 有 optical-port 容器），按顺序：

1. 命中 `not_applicable_ports` → `SKIPPED_ROLE`
2. 没有角色规则命中 → `SKIPPED_ROLE`（**不猜**）
3. 角色不在 `where.port_role` 内 → `SKIPPED_ROLE`（ST1-4 走这一档）
4. 交叉感知（**只对 `equals_when_idle` 生效**，复用 `southbound-model` 的 `CrossClassifier`）：
   - 空闲 → 套用无光判据
   - 应激活方向均 `LINK_UP` → `SKIPPED_IDLE_CROSS`
   - 任一**应激活方向** `LINK_DOWN` → `FAIL`（**单独立项上报**，不套用无光判据）
   - 交叉 state 读不到 → `DATA_MISSING`（`absent ≠ LINK_DOWN`）
   - ⚠️ `ONE_WAY` 的返向 `dst-src-state=LINK_DOWN` 是设计正常态，**不判**（否则全量误报）
5. 取 `input-power`：叶缺失 → 按 `missing_data_policy`（缺省 `DATA_MISSING`）；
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

数据源是 **`links`**（独立数据根，模型里是 `DeviceSnapshot.crossLinks`），不是 `components`。
判定复用 `CrossClassifier.isPortUsed`（§13.2 为它定义了双向索引——list 的 key 是 src-port，
只按 key 索引会漏掉"仅作 dst 出现"的口）。**只看存在性**：方向 state 的 UP/DOWN 不参与
（那是检查项 3/4 的交叉三分类）。

范围缺省 = **全部 `PORT-*`**（§1.3 的 284 个，含网管口；§14.2 表也是 284）。
`links` 为空表是**确定事实**（= 无任何交叉）：此时每个口都会得到明确结论（按极性落 FAIL 或
`SKIPPED_ROLE`），不会崩、也不会整条消失。

⚠️ **"未使用"的处置 §2 没有定义** → 必填配置 `rule.when_unused: fail|skip`，缺了就拒绝运行
（见 `[待验] §2-11 极性`）。
范围之外的口（监控/哨兵/光源/网管口）落 `SKIPPED_ROLE` 而不是 DATA_MISSING——
范围判定先于"组件在不在快照里"。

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
