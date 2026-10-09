# plugin-checkitem — 检查项插件

一个**真实的、可热插拔的** `CheckItem` 实现：§2 检查项 3「TKP1OM256 输入光功率」
（交叉感知三分类）。构建产物是一个可投放进 `plugins/` 目录、由 plugin-loader
在运行时装载的 jar —— 它是"插件化架构是否真的成立"的验收载体。

- SPI 声明：`src/main/resources/META-INF/services/com.nmlite.plugin.Plugin`
- 插件清单：`src/main/resources/META-INF/nmlite-plugin.properties`（加载器**不解类**即可读）
- 产物：`plugin-checkitem/build/libs/nmlite-plugin-checkitem-<version>.jar`
- 只依赖 `plugin-api`（§6.2；`southbound-model` 的类型经 plugin-api 的 `api` 依赖传递而来）
- 不申请任何受管资源、不发任何 NETCONF 请求（§15 红线 1）

## 怎么投放（热插拔验收）

```bash
./gradlew --offline :plugin-checkitem:jar
mkdir -p ./plugins
cp plugin-checkitem/build/libs/nmlite-plugin-checkitem-*.jar ./plugins/
# 把 ./plugins 作为 pluginsDir 交给 plugin-loader（PluginLoader(pluginsDir, coreSpiVersion)）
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

## 插件私有配置

只有一项（`CoreContext.config` 的命名空间里）：`interval_seconds`，覆盖建议调度间隔
（缺省 300s = §15 建议的下限）。判据阈值**不**在这里 —— 把阈值放进插件私有命名空间会造成
"运维要改两处才生效"。

## 测试

```bash
./gradlew --offline :plugin-checkitem:test
```

65 个用例，三组：

| 测试类 | 覆盖 |
|---|---|
| `InputPowerCheckTest`（23） | 三分类、ONE_WAY 方向、角色分流、缺失语义、阈值来自配置、结果完整性 |
| `CheckConfigValidationTest`（25） | §14.4 各类拒绝路径（kind 闭集、角色闭集、scope 一致性、角色规则自洽） |
| `PluginWiringTest`（17） | SPI 发现、清单与描述符一致、依赖卫生、生命周期（半启动 onStop / 卸载不留引用 / 不申请资源） |

变异验证（把实现改坏 → 确认断言真的会红 → 还原）记录在 `MUTATION-NOTES.md`。
