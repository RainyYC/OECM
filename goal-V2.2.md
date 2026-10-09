# LM-Plan 光网络管理面 · 外传开发文档 V2.2

> **交付物定位**：设备事实 + 南向/检查项规范 + 可实现契约。本文档**不是**可移植的完整实现，内网侧源码仅作参考。
> **分工（务必先读）**：连纤发现算法与设备写路径（含交叉管理）**均由外网侧实现**；内网侧仅提供真机验证与现场事实确认，不参与任何实现。§7 只描述不可协商的行为约束与 SPI 语义。
> **无设备开发**：**无设备、无内网、无二进制附件**，外网工程师/AI 依据本文档 + §3 模型 + §4 样本即可从零开发（路径见 §5）。
> 文中所有"实测"均来自真机 `<NE-IP>`（内网，外网不可达；具体地址见内网凭据库），均为**事实基准**而非待复验步骤。
> **证据级别说明**：写探测由内网侧 AI 在真机上实际下发，回报内容有人工核对（命令记录可查）。§4.5 / §4.6 的样本与约束因此按**实测事实**采用。仍建议在 P4 写路径交付前做一次独立复核（尤其错误码字符串与传播时序）。
> 涉及命名空间/叶子路径/枚举/真实响应样本已全部内联于 **§3–§4**；数据模型见 **§13**。

> **V2.2 新增**：§13 南向数据模型（冻结版）、§14 判据配置 schema、§15 检查项插件契约；§11 重写为**未验证项总表**（含已闭环清单与置信级别约定）。
> **V2.1 变更摘要**：① §1.4-6 单位条款改为"解析层归一化"（强制）；② §2 判据定性为巡检快照判据 + 交叉感知（**方向 + cross-mode 感知**）；③ §2 filter 策略明确分工、禁止逐口 RPC（依据 §4.8 实测延迟）；④ §2-8/9 写路径移出（保留配置入口，默认关闭）；⑤ §7 收敛为行为约束 + SPI 契约；⑥ §6.2 引入 CrossService 能力接口 + 能力注册表 + 卸载不变量；⑦ 新增 §9 非功能要求（审计主体化/凭据/白名单/鉴权）；⑧ 新增 §4.5–§4.8（交叉样本、写路径约束、哨兵过渡态、延迟实测）。

---

## 0. 决策与硬约束（不可违背）
- 定位：**管理面** = OXC 设备纳管与设备管理 + NETCONF 状态检查 + **交叉管理** + **告警管理** + Web 前端；连纤发现为后续能力（见 §7）。**非只读工具**——存在写路径，因此鉴权分级与写审计为必需项（§9）。
- **禁止 Spring/Spring Boot、禁止 CCAE 生态**；语言 **Kotlin**（JVM21，非 Spring 轻框架）；插件**运行时热插拔（不重启）**——硬需求，重启成本不可接受；可扩展性优先；性能非瓶颈。
- 核心/插件边界：核心只保留"不可让渡"的部分（SPI 类型与能力注册表、插件生命周期与版本校验、宿主服务、**会话仲裁**、调度）；其余能力一律以插件提供（§6.2）。

## 1. 接入与设备事实

### 1.1 接入
`<NE-IP>`：SSH 22 / NETCONF **830**，账号 `<DEVICE-USER>`，密码 `<DEVICE-PASSWORD>`（凭据不入文档，由内网凭据库/环境变量注入；建议为管理面单独申请最小权限账号，不要用 `root`）。NETCONF over SSH subsystem，RFC6242 chunked framing（兼容）。

### 1.2 板卡 → NETCONF 组件（components 共 296 个）
| MML 型号 | 槽位 | NETCONF 组件名 | state/description | state/type | oper-status |
|---|---|---|---|---|---|
| TKP1OM256 | 1 | OCS-1-1 | P1OM256 | oc-platform-types:OCS | ACTIVE |
| TKP1OMC | 11 | OCS-1-11 | P1OMC | oc-platform-types:OCS | ACTIVE |
| TKP1CTU | 71,72 | MCU-1-71 / MCU-1-72 | P1CTU | CONTROLLER_CARD | ACTIVE×2 |
| tkp1fanr | 94,95 | FAN-1-94 / FAN-1-95 | P1FANR | FAN | ACTIVE×2 |
| tkp1fan | 96,97 | FAN-1-96 / FAN-1-97 | P1FAN | FAN | ACTIVE×2 |
| tkp1pah | 110,113 | PSU-1-110 / PSU-1-113 | P1PAH | POWER_SUPPLY | ACTIVE×2 |

另：CHASSIS-1、SOFTWARE_MANAGER、PORT-1-71-NM/72-NM（网管口，`<NE-IP>/<PREFIX>`，网关 `<NE-GW>`）。

### 1.3 光口（284 个 `PORT-*`）— 命名与角色是关键事实
| 角色 | 端口 | 实测特征 |
|---|---|---|
| 业务口 | PORT-1-1-1..256 + PORT-1-1-B1..B16（合计 272 = CSV 的"1~272"） | 双向：input/output-power、infiber/outfiber 绝对+相对衰耗、link-state、sentry-config[in|out]、thresholds、properties(rx/tx-port-fault) |
| 哨兵接收 | PORT-1-1-SR1 / SR2 | 仅 input-power（5.3 / 5.2 dBm），POWER_ALM 阈值 high/low = 80.0/-20.0，纯接收 |
| 监控 | PORT-1-1-MONT / MONR | 仅 input-power（2.4 / 3.4 dBm），阈值 50.0/-70.0，纯接收 |
| 哨兵光源 | PORT-1-11-ST1..ST4（在 OCS-1-11 板上） | **有 transceiver * laser-bias-current（5.3/2.7/7.3/8.1 mA）+ output-power（3.5~6.1 dBm），无 input**；光机质量检查注入光源 |
| 监控 | PORT-1-11-MONT/MONR | 仅存在、无光数据 |

### 1.4 设备行为边界（南向层必须遵守，全部实测）
1. **只支持 subtree 过滤；不支持 XPath**（hello 无 xpath 能力；实测 starts-with 报错、contains 超时）。
2. **不支持叶子值过滤**：`<state><type>oc-platform-types:PORT</type></state>` 等任意写法均返回空 → **列端口只能拉全量 `<components/>` + 客户端按 name 前缀 `PORT-` 过滤**。
3. **支持按 key(name) 精确过滤**：`<component><name>OCS-1-1</name></component>` 可用。
4. 成功 `<get>` 回复**无 `<ok/>`**（`<ok/>` 是 edit-config 的回复）；无 rpc-error 即成功。
5. `get / get-config / validate / get-schema` 可用；`get-schema` 返回 YANG 源文本。当前 alarms 为空（返回空 `<data/>`，正常）。
6. **单位（强制条款，不得在业务层保留两种单位）**：
   - 单位归属：`optical-port/state/input-power|output-power`（及 `min/max/instant`）单位 **dBm**；`thresholds/high-threshold-val|low-threshold-val`、`infiber/outfiber-absolute-atten`、`infiber/outfiber-relative-atten` 单位 **0.1dBm**（`Dbm` 类型，range -600..600）。
   - **归一化位置**：0.1dBm 类型叶子在**解析层立即除以 10**，解析层出口一律 dBm；**业务层只存在 dBm 一种单位**，禁止把原始值透传到判据/比较/展示逻辑。
   - 反例样本（务必写入 fixtures）：`PORT-1-1-256` 的 `input-power=-60.0`（dBm），而同响应中 `infiber-absolute-atten=60.0`（0.1dBm = 6.0dBm）。**两者是不同物理量（功率 vs 衰减），数值相等属快照巧合**；不得据此断言二者同源、也不得用同一个解析函数处理。
   - MML 侧换算：MML 光功率粒度 0.1dBm（`-600`）↔ NETCONF dBm（`-60.0`）。
   - **证据强度（勿误当实测）**：`thresholds/*-val` 的"0.1dBm"属 **[既定]**——由 YANG 的 `Dbm` typedef 推出，**非真机比对得出**。其独立旁证是**物理合理性**：§4.1 样本 `high-threshold-val=134.0`，若按 dBm 直读则是 **134 dBm**，比整个光通信功率量级高约十个数量级，**物理上不可能存在**；归一化后为 **13.4 dBm**，才是光模块 POWER_ALM 高阈值的合理量级。**这条结论安全的原因是"另一种解释物理上不成立"，而不是"文档这么写了"。**
   - **实现注意（浮点）——必须用 `BigDecimal.movePointLeft(1)`，不要先转 Double 再除。**
     - **正确的理由**：0.1dBm → dBm 若走 Double 路径（`Double.parseDouble(text) / 10.0`），在**相当一部分**取值上会得到与十进制结果**位模式不同**的 double。Dbm 全量程（-600.0..600.0 步长 0.1，共 **12001** 个取值）中 **3564** 个可区分；落在关心区间 `-70..134` 内的有 **578** 个。
     - **❌ 已作废的错误理由（V2.2 订正，勿再引用）**：曾写"`134.0 → 13.4` 无法用二进制浮点精确表示，故直接 `isEqualTo(13.4)` 会失败"。**该陈述不成立**——实测 `134.0/10.0 == 13.4` 判 `true`（两者位模式均为 `0x402acccccccccccd`）。
     - **⚠️ 由此推出的后果（重要）**：**§4.1 样本用到的全部阈值（`134.0` / `80.0` / `-20.0` / `50.0` / `-70.0`）都是 10 的整数倍，两条路径逐位相同，测不出"先转 Double 再除"这个错实现。** 不能只用这些样本来验证归一化路径。
     - **⚠️ 且不存在简单的十进制规律**可判定"哪个值可区分"。曾误以为"非 10 的整数倍即可分离"，**该规律实测被推翻**。
       **违反次数取决于"10 的倍数"的两种读法（已实测复现，勿再重算对账）：**

       | 「X 是 10 的倍数」的定义 | 符合个数 | 规律违反次数 |
       |---|---|---|
       | A：X 是 10 的倍数（`-600.0`/`-590.0`…`600.0`） | 121 | **8316** / 12001 |
       | B：X 是整数（`-600.0`/`-599.0`…`600.0`） | 1201 | **7236** / 12001 |

       差异恰为 `1201 − 121 = 1080`；两种定义下"是倍数**且**可区分"的取值**均为 0**（**可区分的整数一个都没有**）。
       → **无论用哪种定义，规律都错得离谱（占比 60%~69%），必须废弃。这两个数字不承载任何论点，不要只引用其中一个。**
       明确反例：`137.3`（按两种定义都不是 10 的倍数）**不可区分**；`60.7`、`-69.4` 同样不可区分。
     - **实测确认可用的分离器样本**（单测必须至少覆盖其中若干）：

       | XML 原始文本（0.1dBm） | 期望（BigDecimal） | Double 路径实际 |
       |---|---|---|
       | `-60.6` | `-6.06` | `-6.0600000000000005` |
       | `-69.8` | `-6.98` | `-6.9799999999999995` |
       | `134.6` | `13.46` | `13.459999999999999` |
       | `60.6` | `6.06` | `6.0600000000000005` |
       | `300.6` | `30.06` | `30.060000000000002` |

     - 实现要求：**直接用 XML 文本构造 `BigDecimal(text)`**（字符串构造器），**不得** `BigDecimal.valueOf(Double.parseDouble(text))`；出口 `toDouble()` 时才做一次正确舍入。
   - ⚠️ 陷阱：功率与衰减叶子**位于同一 `<state>` 容器内但单位不同**，任何"统一 parseDecimal 后比较"的实现必然出错。

### 1.5 NETCONF 能力与模块清单
- hello 能力 61 项，要点：`base 1.0/1.1`、`writable-running`、`candidate`、`confirmed-commit 1.0/1.1`、`rollback-on-error`、`startup`、`validate 1.0/1.1`、`notification+interleave`、`yang-library 1.0/1.1`。
- 模块 59 个（yang-library states）：标准族（ietf-netconf、ietf-netconf-monitoring、ietf-netconf-notifications、ietf-yang-library、ietf-netconf-acm、ietf-datastores、ietf-interfaces、notifications、nc-notifications）+ OpenConfig 族（interfaces(+if-ethernet/ip/vlan/aggregate)、platform(+port/transceiver/cpu/fan/linecard/psu)、system(+aaa/logging/management/terminal)、telemetry、alarms、transport-line-common、rpc、messages）+ **华为专有 4 模型（§4）+ 华为偏差 huawei-openconfig-*-deviations-uts、huawei-openconfig-system-ext**。

## 2. 12 项检查项 → NETCONF 命令（全部实测；真机样本见 §4）

> **filter 策略（三种用法分工明确，不得混用）**
> 1. **枚举端口** = 一次全量 `<get><filter type="subtree"><components xmlns="http://openconfig.net/yang/platform"/></filter></get>`（1 次 RPC）+ 客户端按 name 前缀 `PORT-` 过滤。原因见 §1.4-2：设备不支持叶子值过滤。
> 2. **执行检查** = 在同一份全量响应上由客户端评估**全部**检查项。**禁止逐口 RPC**：284 口逐口发模板 = 284 次 RPC 往返（每次 50–200ms，合计 15–60s），且会压满设备 RPC 队列并触发并发错误。全量响应实测约 **652KB、秒级完成、无分块/超时问题**（已实测通过）。
> 3. **按 key(name) 精确过滤** = `<component><name>COMP</name></component>`，**仅用于单对象操作**：单板查询、单口查询、edit-config 定点下发、写后定点重查。
>
> 告警模板：`<get><filter type="subtree"><system xmlns="http://openconfig.net/yang/system"><alarms/></system></filter></get>`。

> **判据定性（重要）**：下表"正常判据"全部为**巡检快照判据**，前置条件 = `cross links` 为空 / 设备空载 / 维护窗口。判据文本源自公司硬件检查清单，属**既定巡检语义**，不由本文档作者自创、也不得被实现者改写。
> **但**：本系统是长期在线、会开交叉的管理面，快照判据**不可直接用作通用运行态规则**。检查引擎必须做到：① **判据与阈值配置化**（禁止硬编码）；② **交叉感知**——活跃交叉涉及的端口跳过"无光"判据（分类规则见下）。

> **交叉感知分类规则（必读；已由第二次授权写探测实测确认，见 §4.5）**
> 数据源 = `huawei-dc-oxc-cross` 的 `<links/>`；`src-dst-state` / `dst-src-state` ∈ {`LINK_UP`,`LINK_DOWN`}。
> **存在性语义（解析器规则，实测确认）**：**整条 link 缺席 = 无交叉**；**link 存在时两个 state 叶恒在**（不会只有一端）。`absent` 表示"未知/读不到"，**不得**被当作 DOWN 或 UP。
> **分类必须方向感知 + cross-mode 感知**（`cross-mode` 取值 `ONE_WAY` / `TWO_WAY`）：
> - **空闲口**（不在任何 link 中）→ 套用无光判据（`== -60.0`）。
> - **`TWO_WAY`**：**两端都判定**。任一方向 = `LINK_DOWN` → 单独立项上报（跳过无光判据）；两端均 `LINK_UP` → 跳过无光判据。
> - **`ONE_WAY`**：**只判定 `src-dst` 方向**。`src-dst-state=LINK_DOWN` → 上报；`=LINK_UP` → 跳过。
>   ⚠️ **`ONE_WAY` 的返向 `dst-src-state=LINK_DOWN` 是设计正常态，不是故障**（已实测：`PORT-1-1-254 → PORT-1-1-255`）。**若不区分方向，ONE_WAY 业务会全量误报。**
> - **多结果裁决**：某口同时出现在多条 link 的不同角色时，取最严重（任一**应激活方向**为 DOWN 即上报）；DOWN 只统计应激活方向。
> ⚠️ 判据只读 cross 的 state 叶：**端口自身的 `optical-port/state/link-state` 与光功率不参与 UP/DOWN 判定**（实测：交叉 state=LINK_UP 时该口 `link-state` 仍可为 `LINK_DOWN`、光功率 -60.0——两者相互独立）。
> ⚠️ **`rx-port-fault=true`（灭灯）不影响交叉 state**（故障口参与交叉仍 `LINK_UP`）→ **不得用灭灯作为 DOWN 的代理判据**，灭灯与交叉活性是两套独立检测。
> 当前设备 `links=0`，生产分支未运行；**已用真实样本（§4.5）建立 fixture，不再依赖手写猜测**。

| # | 检查项 | 取数叶子（**含数据根**） | 巡检快照判据 |
|---|---|---|---|
| 1 | 单板配置/逻辑板 ×6板型 / **10 个组件实例** | `components` / state/description（+config/name 存在） | == 板型码（§1.2 表） |
| 2 | 单板工作状态 ×6板型 / **10 个组件实例** | `components` / state/oper-status | == oc-platform-types:ACTIVE |
| 3 | TKP1OM256 输入光功率 | `components` / optical-port/state/input-power/instant（dBm） | 空闲业务口272个==-60.0；**1-1 板的 `SR1`/`SR2`/`MONT`/`MONR` 共 4 个** !=-60.0（其中 SR1/SR2 为 2 个、`PORT-1-1-MONT`/`MONR` 为 2 个）；**ST1-4 无 input 叶、1-11 板 `PORT-1-11-MONT`/`MONR` 无光数据 → 本项 SKIPPED_ROLE**；交叉口按上述分类处理 |
| 4 | TKP1OM256 输出光功率 | `components` / optical-port/state/output-power/instant | 空闲**业务口**（272）全部==-60.0；**ST1-4 归检查项 6，不在本项范围**；MONT/MONR 跳过；交叉口按上述分类处理 |
| 5 | TKP1OMC 激光器开关 | `components` / **transceiver**（ns=`http://openconfig.net/yang/platform/transceiver`）/state/laser-bias-current/instant（**mA，不归一化**） | ST1-4 全部>0（=LASER open；=0=close） |
| 6 | TKP1OMC 输出光功率 | `components` / optical-port/state/output-power/instant（ST1-4，dBm） | 全部!=-60.0；MONT/MONR 纯接收跳过 |
| 7 | 当前告警 | **`system`** / alarms/alarm/state/type-id | 不在黑名单（见下） |
| 8 | 主动开始哨兵检测 | **写路径，本次不在范围内**（见下方 TODO） | — 引擎仅保留配置入口，**默认 disabled** |
| 9 | 哨兵检测状态 | `components` / `optical-port/config/sentry-config[dir=in\|out]/sentry-state` — 注意 `sentry-config` 是 **list，key = `dir`**，`sentry-state` 与 key 叶 **同级**；**每个口恒有 in/out 两条** | 全部==NORMAL，但**必须容忍 `OXC_EXIST` 过渡态**（见 §4.7）；依赖 #8，同样默认 disabled |
| 10 | 哨兵/MON灭灯 | `components` / properties/property[name=rx-port-fault\|tx-port-fault]/state/value | 全部==false（**272 业务口**；网管口 `PORT-1-71/72-NM` **无此 property**，不属本项范围，见 §1.3）。⚠️ 灭灯 ≠ 交叉 DOWN，两套独立检测，不得互为代理 |
| 11 | TKP1OMC 光口使用 | **`links`**（ns=`urn:huawei:params:xml:ns:yang:oxc-cross`，独立数据根，与 `components` 并列） | 在任一 link 的 src 或 dst 中即视为"已使用" |
| 12 | N 项（温度门限、LOS门限、历史告警、光纤质量、连通性校验、LS&连纤发现、交叉管理、被动 FIBER_MISCONNECT） | 不映射，仅告警兜底 | — |

> ⚠️ **数据根说明（V2.2 新增，勿漏读）**：上表列名此前写作"components/component/…下"，**这是误导性 scope 约束** —— 检查项 7 在 `system` 根、检查项 11 在 `links` 根，**均不在 `components` 子树内**。
> → **一次巡检 = 3 次 RPC**，由核心合并注入 `DeviceSnapshot`，**不是一次 get 拿全**：
> 1. `<get><filter type="subtree"><components xmlns="http://openconfig.net/yang/platform"/></filter></get>` → `snapshot.components` / `snapshot.opticalPorts`（实测 4.6s / ~652KB，§4.8）
> 2. `<get><filter type="subtree"><system xmlns="http://openconfig.net/yang/system"><alarms/></system></filter></get>` → `snapshot.alarms`
> 3. `<get><filter type="subtree"><links xmlns="urn:huawei:params:xml:ns:yang:oxc-cross"/></filter></get>` → `snapshot.crossLinks`
> ⚠️ 4.6s / 652KB 只指第 1 次；不要把 §4.8 的数字当成整个巡检的成本。

**告警黑名单（31，type-id 不该出现）**：`BD_LEDTEST, BD_STATUS, NO_BD_PARA, NO_ELABEL, TEMP_OVER, NO_BD_POWER, PATCH_INIT_FAIL, HARD_BAD, HARD_ERR, SWDL_BD_MATCH_FAIL, SWDL_BD_NOT_MATCH, IN_PWR_HIGH, IN_PWR_LOW, MODULE_ADJUST_FAIL, NEBD_OXC_DIF, FIBER_INSERT_LOSS_HIGH, OXC_PATH_ERR, OXC_PORT_ERR, BACKUP_PORTS_EXHAUST, FIBER_MISCONNECT, COMMUN_FAIL, PORT_MODULE_OFFLINE, OUT_PWR_HIGH, OUT_PWR_LOW, TF, TD, LSR_WILL_DIE, LASER_MODULE_MISMATCH, MOD_COM_FAIL, STORAGE_FAIL, R_LOS`（⚠️ type-id 精确字符串需在设备出现真实告警时核对）。

> **TODO（哨兵写流程，本次不实现、流程未验证）**
> 原 V2.0 的哨兵 `edit-config` 启动报文（`<target><running/></target>` + `sentry-config/sentry-state=START`）已移除：该流程**未在真机下发验证**，且直接写 `running` 在生产 OXC 上风险最高。实现该功能时必须满足：
> 1. 走 `candidate` + `confirmed-commit`（设备已声明支持），超时未确认自动回滚，**禁止直接写 running**；
> 2. 下发前 `get-config` 备份该口相关配置，并保留回滚句柄；
> 3. 已知背景（仅供将来参考）：触发后约 6min 巡检完成，结果用 #9 读；巡检前须接好哨兵/索引光 MPO 光纤，否则会报 hard err。
> 检查引擎对 #8/#9 仅保留配置入口、**默认 disabled**。

## 3. 华为专有 YANG 模型（内联全文；外网唯一来源）
4 个模块命名空间：
- `huawei-dc-oxc-topology` → `urn:huawei:params:xml:ns:yang:oxc-topology`
- `huawei-dc-oxc-cross` → `urn:huawei:params:xml:ns:yang:oxc-cross`
- `huawei-dc-oxc-interface` → `urn:huawei:params:xml:ns:yang:dc-oxc-interface`
- `huawei-dc-oxc-types` → `urn:huawei:params:xml:ns:yang:types`

```yang
// ============ huawei-dc-oxc-topology.yang (rev 2024-03-08) ============
module huawei-dc-oxc-topology {
  namespace "urn:huawei:params:xml:ns:yang:oxc-topology"; prefix oxc-topology;
  import openconfig-platform { prefix oc-platform; }
  import openconfig-inet-types { prefix oc-inet; }
  grouping remote-info {
    leaf sn-id { type string; }
    leaf ne-ip { type oc-inet:ip-address; }
    leaf pod-id { type uint16; mandatory true; }
    leaf frame-id { type uint16; }
    leaf slot-id { type uint16; default "0"; }
    leaf subcard-id { type uint16; }
    leaf port-id { type uint16; mandatory true; }
  }
  grouping port-link-topology {
    container switch-port { uses remote-info; }
    leaf oxc-port { type leafref { path "/oc-platform:components/oc-platform:component/oc-platform:name"; }
      must "/oc-platform:components/oc-platform:component/oc-platform:state/oc-platform:type = 'PORT'"; }
  }
  grouping port-link-topology-top {
    container topologies {
      list topology { key "oxc-port"; uses port-link-topology; }  // oxc link
    }
  }
  uses port-link-topology-top;
}

// ============ huawei-dc-oxc-cross.yang (rev 2024-03-08) ============
module huawei-dc-oxc-cross {
  namespace "urn:huawei:params:xml:ns:yang:oxc-cross"; prefix oxc-cross;
  import openconfig-platform { prefix oc-platform; }
  import huawei-dc-oxc-types { prefix dc-oxc-types; }
  grouping oxc-cross-config {
    leaf src-port { type string; }
    leaf dst-port { type string; }
    leaf cross-mode { type dc-oxc-types:cross-mode; default "TWO_WAY"; }
  }
  grouping oxc-cross-state {
    leaf src-dst-state        { type dc-oxc-types:cross-state; config false; }
    leaf src-dst-absolute-atten { type dc-oxc-types:Dbm; default "10"; config false; }  // src->dst 绝对衰耗
    leaf src-dst-relative-atten { type dc-oxc-types:Dbm; default "10"; config false; }
    leaf dst-src-state        { type dc-oxc-types:cross-state; config false; }
    leaf dst-src-absolute-atten { type dc-oxc-types:Dbm; default "10"; config false; }
    leaf dst-src-relative-atten { type dc-oxc-types:Dbm; default "10"; config false; }
  }
  grouping oxc-cross-top {
    container links { list link { key "src-port"; uses oxc-cross-config; uses oxc-cross-state; } }
  }
  uses oxc-cross-top;
}

// ============ huawei-dc-oxc-interface.yang (rev 2024-03-08) ============
module huawei-dc-oxc-interface {
  namespace "urn:huawei:params:xml:ns:yang:dc-oxc-interface"; prefix dc-oxc-interface;
  import huawei-dc-oxc-types { prefix dc-oxc-types; }
  import openconfig-platform { prefix oc-platform; }
  import openconfig-transport-line-common { prefix oc-line-com; }
  grouping alm-threshold-config {
    list thresholds { key "threshold-type";
      leaf threshold-type { type dc-oxc-types:thresholds-type; }
      leaf dir { type dc-oxc-types:direction; }
      leaf high-threshold-val { type dc-oxc-types:Dbm; mandatory true; }
      leaf low-threshold-val  { type dc-oxc-types:Dbm; mandatory true; }
    }
  }
  grouping port-state {
    leaf link-state { type dc-oxc-types:cross-state; config false; }
    leaf ifindex { type uint32; }
    leaf infiber-absolute-atten  { type dc-oxc-types:Dbm; }
    leaf infiber-relative-atten  { type dc-oxc-types:Dbm; }
    leaf outfiber-absolute-atten { type dc-oxc-types:Dbm; }
    leaf outfiber-relative-atten { type dc-oxc-types:Dbm; }
  }
  grouping sentry-configs {
    list sentry-config { key "dir"; leaf dir { type dc-oxc-types:direction-no-both; }
      leaf sentry-state { type dc-oxc-types:sentry-state-type; } }
  }
  augment "/oc-platform:components/oc-platform:component/oc-line-com:optical-port/oc-line-com:state" {
    uses port-state { when "/oc-platform:components/oc-platform:component/oc-platform:state/oc-platform:type = 'PORT'"; }
  }
  augment "/oc-platform:components/oc-platform:component/oc-line-com:optical-port/oc-line-com:config" {
    uses sentry-configs;
  }
  augment "/oc-platform:components/oc-platform:component/oc-platform:config" {
    uses alm-threshold-config;
  }
}

// ============ huawei-dc-oxc-types.yang (rev 2024-03-08) ============
module huawei-dc-oxc-types {
  namespace "urn:huawei:params:xml:ns:yang:types"; prefix dc-oxc-types;
  typedef cross-state { type enumeration { enum LINK_UP {value 0;} enum LINK_DOWN {value 1;} } }
  typedef cross-mode { type enumeration { enum ONE_WAY {value 0;} enum TWO_WAY {value 1;} } }
  typedef thresholds-type { type enumeration {
    enum POWER_ALM {value 1;} enum PORT_INFIBER_LOSS {value 2;}
    enum PORT_OUTFIBER_LOSS {value 3;} enum PORT_E2E_LOSS {value 4;} } }
  typedef Dbm { type decimal64 { range "-600..600"; fraction-digits 1; } units "0.1dBm"; }
  typedef direction { type enumeration { enum both {value 0;} enum in {value 1;} enum out {value 2;} } }
  typedef direction-no-both { type enumeration { enum in {value 1;} enum out {value 2;} } }
  typedef sentry-state-type { type enumeration {
    enum UNKNOWN {value 0;} enum TESTING {value 1;} enum NORMAL {value 2;}
    enum FAILED {value 3;} enum FAULT {value 4;} enum OXC_EXIST {value 5;} enum START {value 6;} } }
}
```
运行数据结构：running 顶层 4 根 = `topologies`(126 条 oxc↔NE 映射) / `interfaces`(2) / `components`(296) / `system`；`cross links` 当前 0 条；组件 property 全集 = `sentry-period`(OCS-1-1)、`patch-version`(CHASSIS)、`rx-port-fault`/`tx-port-fault`(272 业务口)。

## 4. 真机响应样本（内联；实现解析器/手写 mock 的模板）
### 4.1 业务口 PORT-1-1-1（最完整形态，其余业务口同构）
```xml
<data xmlns="urn:ietf:params:xml:ns:netconf:base:1.0">
 <components xmlns="http://openconfig.net/yang/platform"><component>
  <name>PORT-1-1-1</name>
  <config><name>PORT-1-1-1</name>
   <thresholds xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface">
    <threshold-type>POWER_ALM</threshold-type><high-threshold-val>134.0</high-threshold-val><low-threshold-val>0.0</low-threshold-val>
   </thresholds></config>
  <properties><property><name>rx-port-fault</name><config><name>rx-port-fault</name><value>false</value></config><state><name>rx-port-fault</name><value>false</value></state></property>
   <property><name>tx-port-fault</name><config><name>tx-port-fault</name><value>false</value></config><state><name>tx-port-fault</name><value>false</value></state></property></properties>
  <optical-port xmlns="http://openconfig.net/yang/transport-line-common"><config>
    <sentry-config xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface"><dir>out</dir><sentry-state>NORMAL</sentry-state></sentry-config>
    <sentry-config xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface"><dir>in</dir><sentry-state>NORMAL</sentry-state></sentry-config>
   </config><state>
    <input-power><instant>6.0</instant><min>5.9</min><max>6.0</max><interval>900000000000</interval></input-power>
    <output-power><instant>-60.0</instant><min>-60.0</min><max>-60.0</max><interval>900000000000</interval></output-power>
    <link-state xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface">LINK_DOWN</link-state>
    <infiber-absolute-atten xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface">60.0</infiber-absolute-atten>
    <infiber-relative-atten xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface">60.0</infiber-relative-atten>
    <outfiber-absolute-atten xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface">60.0</outfiber-absolute-atten>
    <outfiber-relative-atten xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface">60.0</outfiber-relative-atten>
   </state></optical-port>
 </component></components>
</data>
```
> 样本值说明：`input-power` 6.0（**dBm**）=该口检测到光（按 §2-3 快照判据属"异常"演示）；`output-power` -60.0（dBm）=无交叉正常。**注意同响应中 `*-atten` 均为 0.1dBm**（`60.0` = 6.0dBm），解析层须 /10（§1.4-6）。
> PORT-1-1-256：`input-power=-60.0`（dBm）而 `infiber-absolute-atten` 仍 `60.0`（0.1dBm）——**两者是不同物理量（功率 vs 衰减），数值相等属快照巧合**，勿据此断言同源。SR1：仅 config.thresholds(80.0/-20.0 → 8.0/-2.0 dBm)+optical-port/state/input-power(5.3)；MON：仅 thresholds(50.0/-70.0 → 5.0/-7.0 dBm)+input-power(2.4)；均无 output/properties/sentry。

### 4.2 哨兵光源口 PORT-1-11-ST1（transceiver 命名空间示例）
```xml
<data xmlns="urn:ietf:params:xml:ns:netconf:base:1.0">
 <components xmlns="http://openconfig.net/yang/platform"><component>
  <name>PORT-1-11-ST1</name><config><name>PORT-1-11-ST1</name></config>
  <state><temperature><instant>25.3</instant><min>25.3</min><max>25.5</max><interval>900000000000</interval></temperature></state>
  <transceiver xmlns="http://openconfig.net/yang/platform/transceiver"><state>
    <laser-bias-current><instant>5.3</instant><min>4.5</min><max>5.8</max><interval>900000000000</interval></laser-bias-current>
  </state></transceiver>
  <optical-port xmlns="http://openconfig.net/yang/transport-line-common"><state>
    <output-power><instant>5.8</instant><min>5.7</min><max>5.8</max><interval>900000000000</interval></output-power>
  </state></optical-port>
 </component></components>
</data>
```

### 4.3 当前告警（空）
```xml
<data xmlns="urn:ietf:params:xml:ns:netconf:base:1.0"><data/></data>
```

### 4.4 单板组件示例 OCS-1-1（其余板仅 description/type/温度/电源等字段不同）
```xml
<component><name>OCS-1-1</name>
 <config><name>OCS-1-1</name><admin-state>ENABLED</admin-state></config>
 <state><name>OCS-1-1</name><admin-state>ENABLED</admin-state>
  <type xmlns:oc-platform-types="http://openconfig.net/yang/platform-types">oc-platform-types:OCS</type>
  <description>P1OM256</description><mfg-date>2026-08-18</mfg-date><hardware-version>VER.C</hardware-version>
  <software-version>24.56</software-version><serial-no>102688908988</serial-no><part-no>03035SVR</part-no>
  <oper-status xmlns:oc-platform-types="http://openconfig.net/yang/platform-types">oc-platform-types:ACTIVE</oper-status>
  <temperature><instant>65.5</instant><min>65.5</min><max>65.5</max><interval>900000000000</interval></temperature>
  <allocated-power>88</allocated-power><used-power>85</used-power>
 </state>
 <properties><property><name>sentry-period</name><config><name>sentry-period</name><value>1-0-0-0</value></config></property></properties>
</component>
```
> 完整样本集（5 板 + 8 端口 + alarms + hello_caps + 模块清单）另存于内网 `probe/fixtures/`，本文件已含充分的最小模板。

### 4.5 交叉 link 真实样本（第二次授权写探测实测；设备已还原）
> 用途：§2 交叉感知三分类的 fixture 依据。**以下为真机 read-back，非手写推测。**

**TWO_WAY 跨端口**（`PORT-1-1-255 → PORT-1-1-256`，两口均无外光）：
```xml
<link>
  <src-port>PORT-1-1-255</src-port><dst-port>PORT-1-1-256</dst-port>
  <cross-mode>TWO_WAY</cross-mode>
  <src-dst-state>LINK_UP</src-dst-state>
  <src-dst-absolute-atten>60.0</src-dst-absolute-atten><src-dst-relative-atten>60.0</src-dst-relative-atten>
  <dst-src-state>LINK_UP</dst-src-state>
  <dst-src-absolute-atten>60.0</dst-src-absolute-atten><dst-src-relative-atten>60.0</dst-src-relative-atten>
</link>
```

**ONE_WAY 跨端口**（`PORT-1-1-254 → PORT-1-1-255`）：`src-dst-state=LINK_UP`、**`dst-src-state=LINK_DOWN`** —— 两端状态**独立取值**（证实），且**返向 DOWN 属设计正常态**。

**DOWN 态真值形态（已闭合）**：**叶存在且值 = `LINK_DOWN`**，不是缺席。整条 link 缺席 = 无交叉；link 存在时两个 state 叶恒在。
→ 解析器规则：`absent = 未知`（≠DOWN≠UP）；`present + LINK_DOWN = DOWN`。**禁止**把"读不到"解析成 DOWN。

**`cross-mode` 回读（修正此前结论）**：read-back **会如实返回** `cross-mode`（ONE_WAY 返 ONE_WAY、TWO_WAY 返 TWO_WAY），**不会错返默认值 `TWO_WAY`**。此前"只写不出"是**提交后传播时序**造成的假象。
→ **commit 后传播时序**：`src-port`/`dst-port`/state 叶**即时出现**；`cross-mode` 与衰减类 config 叶在 **~1s 内陆续出现**（首读可能缺失）。
→ 因此：**提交后读回必须 ≥300ms 延迟 + ≥2 次重试**（§4.3 约束，此处再次印证）。`crossMode` 可暴露到数据模型，但须标注"回读受 ≤1s 传播延迟影响，**以台账为准**"。

### 4.6 写路径实测约束（第二次探测；P4 强制约定）
1. **`confirmed-commit` 是兜底安全网**：客户端崩溃/会话中断后，超时照常自动回滚（实测：脚本中断后 `links` 自动归零，无残留）。交叉写路径**应当依赖它做防呆**。
2. **pending confirmed 期间不能 delete**：未确认的 confirmed-commit 存活期内，对同一设备 delete 报 `The request requires a resource that already is in use`。
   → 写路径语义：**创建**可用 `confirmed` + 短超时自清理；**删除/重配**必须在该 confirmed **确认或回滚之后**进行。
3. 报文形态：**必须空 `<confirmed/>`**（1.1 风格 `<confirmed>true</confirmed>` 报 `Invalid empty value length 4`）。
4. `discard-changes` 未通告 → candidate 编辑只能 `delete` + `commit` 清除。
5. 逐设备严格串行；多会话并发写触发 `21001899`。

### 4.7 哨兵判定受交叉作业影响的实测事实
建/删交叉后，该口 `sentry-config/sentry-state` 由 `NORMAL` 变为 **`OXC_EXIST`**（持续数分钟，随巡检回落）。
→ **§2-9**「全部 == NORMAL」判据**必须容忍 `OXC_EXIST` 过渡态**（任何交叉作业/发现算法跑完后短时内会出现），否则误报。建议：交叉作业完成后**延迟 6~10 分钟**再跑该检查，或把 `OXC_EXIST` 归入"待巡检收敛"而非异常。
> ⚠️ **V2.2 订正**：原文此处误写为"§2-10"（灭灯检查），且 §14 把 `tolerate_sentry_states` 挂在了 `id: "10"` 下——而灭灯的取数是 `rx-port-fault`/`tx-port-fault` property，**其 metric 里根本没有 `sentry-state`，容忍配置无处生效**。容忍配置属 **§2-9**。§2-10 中"灭灯 ≠ 交叉 DOWN，两套独立检测"一句是**正确的**，保留在 §2-10。

### 4.8 延迟实测（filter 策略的硬约束依据）
| 操作 | 实测 |
|---|---|
| 全量 `<components/>` get | **4.6s**（~652KB） |
| 按 name 精确过滤 | min **302ms** / 中位 **351ms** / **P95 2.26s** |
| 284 口逐口过滤（外推） | 中位 **~100s**、**P95 ~640s** |

→ **结论（硬约束，非优化建议）**：检查路径**只允许一次全量 get**；284 口逐口 RPC 的 P95 外推达 **10.7 分钟**，已超出任何合理检查周期，且会压满设备 RPC 队列。按 name 过滤仅限单对象操作，并须加超时与退避。

## 5. 无设备开发路径（外网必读）
1. **单测（主）**：把"NETCONF 传输"抽象为接口；解析器/检查项/判据逻辑的单测注入 fake transport，返回 §4/§3 样本或你按 §3 模型手写的响应 → **无需设备即可完成全部解析与判据开发**。
2. **集成（可选）**：写一个 mock NETCONF server。协议面窄（仅 hello + subtree get + edit-config + get-schema），Python `paramiko`(server) 或裸 TCP+4 字节长度 framing 约 300 行可实现；状态机按 §3 模型，含可编程的 sentry-state 迁移（测哨兵流程）。Kotlin 端 transport 做成可配置（真实 SSH / mock 地址），生产只走 SSH。
3. **有真机时验收**（内网侧提供）：全量核验脚本 `verify_all_queries.py`（36 项 PASS 为黄金标准）；样本可重新采集。
4. 开发顺序：解析器（单测过）→ 检查项 → mock server → 纳管/检查引擎 → 交叉管理插件 → 发现 → 前端。
5. **fixtures 必备清单（V2.1；V2.2 补充）**：
   - **单位反例**：`PORT-1-1-256`（功率 `-60.0` dBm vs 衰减 `60.0`(0.1dBm) → `6.0` dBm，值相等但路径与解析入口互不通用）。
   - **阈值归一化**：`PORT-1-1-1` 的 `thresholds=134.0/0.0`(0.1dBm) → **`13.4/0.0` dBm**。⚠️ **该样本不可用于验证归一化路径**（10 的整数倍，Double 与 BigDecimal 两条路径逐位相同，见 §1.4-6）；**必须另加分离器样本**（`-60.6` / `-69.8` / `134.6` / `60.6` / `300.6`）才能钉死"先转 Double 再除"这个错实现。
   - **端口角色变体（此前遗漏）**：SR1 阈值 `80.0/-20.0` → `8.0/-2.0` dBm + 仅 `input-power`(5.3)；MON 阈值 `50.0/-70.0` → `5.0/-7.0` dBm + 仅 `input-power`(2.4)；MONT/MONR **无 output / properties / sentry**。这些值此前只在 §1.3 角色表中出现，**未进任何 fixture**，实现者易漏。
   - **交叉三分类**：既要有"`links` 容器为空"、也要有"`links` 容器不存在"两种形态，**二者均归 `Idle`**；另需 TWO_WAY 双端 UP、ONE_WAY（`src-dst`=UP + 返向=DOWN，**不得**产出 `CrossDown`）。
   - **告警非空样本**（当前设备无告警，需手写）。
   - **RPC 错误样本**：无 `<ok/>` 即成功；含 `rpc-error` 须抛异常而非返回脏数据。
   - **缺失语义正反向**：`input-power` 节点**不存在** → `null` + 命中 `missingPaths`；节点**存在且值 `-60.0`** → 为真实测量值且**不命中** `missingPaths`。**这两种错法都会静默通过，必须双向钉死。**

## 6. 技术选型结论与架构
**Kotlin + JVM21 非 Spring**（ktor 或 Javalin；手写 ServiceRegistry，无 DI 容器）+ kotlinx.coroutines + JDBI 或 Exposed + SQLite(WAL) 起步 + Vite+Vue3 前端 + OpenAPI 契约。

### 6.0 选型决策链（**V2.2 已复核；原"无现成 NETCONF 库"的排除理由作废**）

**定稿结论不变：Kotlin + JVM21。但请按下述修正后的理由理解它。**

> ⚠️ **V2.0 原文的选型理由有一处错误**：原文称 Go/Rust/Node 因"无现成 NETCONF 库"被排除。该判断在无网环境下做出，**不成立**——这些语言生态并非没有 NETCONF 实现（Go、Node 侧均有若干客户端库）。**以"没有库"作为排除理由会被外网审查直接推翻**，故本文档不再使用该理由。

**修正后的决策链**：

1. **硬需求是"运行时热插拔（不重启）"**，这是唯一具有排除力的条件；性能、生态、现有库都不足以单独定选型。
2. 该需求下**仅 JVM 原生满足**：

| 平台 | 运行时加载 | **运行时卸载** | 判定 |
|---|---|---|---|
| **JVM** | `URLClassLoader` + `ServiceLoader` | 可行（关 ClassLoader → GC 回收类） | ✅ 可行 |
| Go | `plugin` 包（仅 Linux） | **不支持** — 加载后无法卸载 | ❌ 不满足 |
| Rust | `libloading` (`dlopen`) | **无法安全卸载** — 静态生命周期/trait 对象；需 `abi_stable` 级 ABI 层 | ❌ 工程上不可行 |
| Node.js | `require` 可清缓存 | **不可靠** — ESM `import` 不可逆，无模块级隔离 | ❌ 不满足 |
| Python | `importlib.reload` | **不真正卸载** — `sys.modules` 残留旧模块 | ❌ 不满足 |

3. **NETCONF 库的有无不参与选型**：各语言无论有无现成库，都需自写或改造——设备侧使用**华为专有 YANG 模型**，通用库的 schema 支持对关键部分（`huawei-dc-oxc-cross` 等）帮不上忙；而协议面很窄（hello + message-id + subtree get + edit-config + RFC6242 chunked framing），自写成本可控（见 §8）。**"库"是成本项，不是可行性项。**
4. **语言定 Kotlin 的加分项**（此条成立且重要）：内网已有可参考的 **Java 发现算法（717 行）与 Java 直连 NETCONF 客户端**，同栈可直接移植并保持互操作；换语言等于重写这两块。
5. **禁止 Spring/Spring Boot 是独立约束**（与语言选型无关）：动机是**插件隔离**——DI 容器的反射/代理/字节码增强会干扰类加载与卸载。**注意勿误读为"JVM 本身不好"。**

**给外部审查者的说明（建议原样保留）**：本文档**不主张**"其他语言做不了这件事"，而主张——在"运行时热插拔不重启"这一硬需求下，**JVM 是唯一无需自建运行时隔离与卸载机制的平台**；换语言的主要代价是放弃既有 Java 资产（第 4 条），而非语言能力不足。

> **复核记录（V2.2）**：本条原为无网环境下的判断，联网复核后修正。**结论保留，理由替换。** 若后续有人主张换语言，请针对上表第 2 条"卸载能力"反驳，而不是针对"有没有库"——后者不是本文档的论据。


### 6.1 Gradle 模块（单仓库多模块）
plugin-api（唯一 SPI + 能力接口）| plugin-loader（热插拔 + 能力注册表）| host（配置/凭据/审计/HTTP/调度）| session（会话仲裁）| southbound（NETCONF 传输）| web | persistence | app。
> 插件（独立仓/独立发布，热装）：device-driver、check-item、southbound-provider、**cross-management**、discovery（后续）。

### 6.2 核心 / 插件边界（架构红线）

**核心只保留"不可让渡"的五项**，其余能力一律以插件形式提供：
1. **SPI 类型与能力注册表**（接口定义 + 能力名/版本）；
2. **插件生命周期与版本校验**（加载/卸载/重载、依赖拓扑排序、不兼容拒绝）；
3. **宿主服务**（配置、凭据、审计、调度、HTTP）；
4. **会话仲裁**——每设备单会话、串行化、写操作记账；
5. **任务调度**。

**为什么"会话仲裁"必须留在核心（不是设计偏好，是约束推理）**：若允许插件自建 SSH 连接，则 §9 的 NFR 会同时失效——单设备单会话复用无法保证、串行化无法保证（两个插件同时打同一台 OXC 即触发 `21001899`）、写审计必然漏（审计挂核心的写通道，插件自己发的 RPC 核心看不见）。因此插件**结构上**不得持有连接与凭据。

**交叉管理以插件提供，不作为驱动接口的一部分**。理由：交叉管理的数据模型建立在华为专有模型 `huawei-dc-oxc-cross` 上；若把交叉方法编译进 `DeviceDriver`，等于让通用南向接口硬绑定单一厂商业务域，接入第二家 OXC 时驱动接口必须分叉。抽为插件后，第二家厂商提供自己的交叉插件，南向层不动。

```kotlin
// 能力接口：放 plugin-api。不得放进 DeviceDriver / SouthboundProvider。
// 不支持交叉的设备不注册该能力即可——调用方拿到"能力不可用"，而非一个抛异常的空实现。
interface CrossService {
    suspend fun getExistingCross(dev: DeviceRef): List<CrossRecord>
    suspend fun addCrosses(dev: DeviceRef, list: List<CrossRecord>)
    suspend fun deleteCrosses(dev: DeviceRef, list: List<CrossRecord>)
    suspend fun getOxcLinkStates(dev: DeviceRef): List<OxcLinkState>
}
// 说明：LINK_UP/LINK_DOWN 的读侧在 CrossService.getOxcLinkStates()；四个签名由内网定稿，
// 外网实现、内网仅做真机验证。

data class PluginDescriptor(
    val id: String,
    val spiVersion: String,                          // 插件所依赖的 SPI 版本
    val provides: List<Capability> = emptyList(),    // 如 cross-management
    val requires: List<Capability> = emptyList(),    // 如 cross-management@1.x
)
// DeviceRef 为不透明引用：会话与凭据仅由核心解析，插件在类型层面拿不到口令。
```

**能力插件的代价（必须现在定义，否则 P2 会卡）**：
- 加载器需按 `requires` 做**拓扑排序**；依赖不满足时标记 `BLOCKED`（而非启动失败）。
- **卸载语义（定稿）**：**被依赖的插件不允许先于其后继卸载**——依赖方仍被引用时，卸载请求返回 `BLOCKED` + 列出阻塞它的依赖方，**不提供 force 绕过路径**。依赖关系构成偏序，卸载必须严格按**逆拓扑序**进行。运维需先卸载依赖方（或接受依赖方停机），再卸载目标。
  - 代价（已知并接受）：要卸载一个仍被依赖的插件，必须先停掉依赖方；若"依赖方此刻不该停"，唯一选择是不卸载。这是刻意的——没有绕过路径，就没有绕过依赖校验的后门。
  - **reload（替换 jar 升级）走完全相同的校验**：不因"只是升级"而放宽依赖检查。
- `spiVersion` 不兼容 → 标记 `DISABLED` + 原因（复用"坏 jar 不拖垮核心"机制）。注意：**SPI 升级意味着所有已装插件过期**，所以插件只能依赖稳定 SPI，务实的做法是插件只依赖 `plugin-api` 这一小块。

> ⚠️ **接口归属纠错（V2.1）**：内网侧曾建议把上述四个签名放 `SouthboundProvider` 或 `DeviceDriver`，**均不采纳**。放 `DeviceDriver` → 每台设备驱动（含普通交换机）都要实现 4 个 OXC 专用方法，交叉语义一变所有驱动一起改版；放 `SouthboundProvider` → 传输协议与设备域语义混在一个接口，且 `getOxcLinkStates` 本身不是协议操作。正确落点是 plugin-api 中的独立能力接口。

### 6.3 插件 SPI（plugin-api）
```kotlin
interface Plugin { val descriptor: PluginDescriptor
  fun onLoad(ctx: CoreContext); fun onStart(); fun onStop(); fun onUnload() }
interface DeviceDriver : Plugin { val vendor: String; val model: String
  suspend fun getSubtree(dev: DeviceRef, rpc: Rpc): Reply
  suspend fun editConfig(dev: DeviceRef, xml: Rpc); suspend fun close(dev: DeviceRef) }
interface CheckItem : Plugin { val id: String; val interval: Duration; suspend fun run(ctx: CheckContext): Report }
interface SouthboundProvider : Plugin { val protocol: String }
// CrossService 见 §6.2（独立能力接口，不属于上面任何接口）
```
> 变更：`DeviceDriver` 的 `connect(cred)` 改为 `DeviceRef`（凭据由核心注入会话，签名中不出现凭据类型）；不再包含交叉方法。

热插拔：每插件独立 `URLClassLoader`(parent-first) + `WatchService` 监听 `plugins/` 增/删/改 → load/unload/reload；`ServiceLoader.load(Plugin::class.java, pluginCl)` 发现（插件 jar 内 `META-INF/services`）；**卸载时序**：onStop → 取消该插件任务/关闭其经核心申请的资源 → onUnload → 关 URLClassLoader；坏 jar 单独标记 DISABLED+原因不拖垮核心；插件配置用独立命名空间。
- **泄漏防线（API 层面，不靠文档叮嘱）**：`CoreContext` 只暴露**受管资源工厂**（受管 executor、受管 `WatchService`、受管会话），插件拿不到裸 `Executors`/裸连接。`onStop` 时核心强制回收该插件名下全部受管资源。真正泄漏的是**线程与监听器**，不是类本身。
- 边界说明：热插拔管的是**插件**；核心自身升级仍需重启服务，勿误解为全系统可不停机升级。

**扩展轴（红线）**：新厂商/型号 → 新 DeviceDriver 插件（热装）；新检查项 → 新 CheckItem 插件（热装）；新南向协议 → 新 SouthboundProvider 插件（热装）；**新设备域能力（如交叉管理）→ 新能力接口 + 能力插件（热装）**。

### 6.4 任务模型
kotlinx.coroutines；每设备一问一答=IO 协程；长任务（发现等）=可取消协程（每轮 delay 500ms~3s）；Job 状态机 pending/running/success/failed/cancelled 落库；**单设备串行**（严禁同轮并发操作同一 OXC——设备端会报"21001899 其他用户执行业务操作"）；有界并发（见 §9）。

## 7. 连纤发现（仅契约与行为约束）
> **归属**：连纤发现**由外网侧实现**，内网不参与实现、仅做真机验证。本节只描述**不可协商的行为约束**与 SPI 语义；原二分眨眼算法细节（编码掩码规则、717 行逻辑等）不在本文档范围。
> **为什么保留本节**：以下约束来自真机踩坑，**无第二份来源**，删除即把风险外移给没有设备的人。

**必须遵守的行为约束（实现者不得自行简化）**：
1. **单设备严格串行**：任何时刻不得对同一 OXC 并发下发。
2. **自环回增删的时序**：删与加之间必须等待 500ms；状态验证后等待 3s 再读全量确认。
3. **状态验证**：读全量实际自环与期望 diff 比对，缺失补 ADD、多余补 DELETE；复核仍不一致必须抛异常（防止错位观测导致错误结论）。
4. **恢复语义（最高风险）**：任何中断/异常都必须恢复网络原状——`finally` 中恢复原交叉；**注意 delete 空列表会被设备短路，必须传当前实际列表**；失败重试 3 次/间隔 200ms；仍失败记入 failedRestoreDevices 并告警。
   - ⚠️ 补充约束（V2.1）：**不得"先清空设备全部交叉再按备份恢复"** 作为通用做法——设备上存在存量业务交叉时，清空瞬间即断业务。恢复必须是**增量式**（只增删本次 diff 涉及的口），且仅在维护窗口内执行全量恢复。
5. **一对多歧义不整体失败**：作为 conflicts 返回，由人工处理。
6. **运行前提**：仅限空载设备/维护窗口；需要可回滚的写通道（`candidate` + `confirmed-commit`）。

**SPI 契约（占位，由交叉管理插件提供，不实现）**：
`getExistingCross(dev) / addCrosses(dev,list) / deleteCrosses(dev,list) / getOxcLinkStates(dev)` —— 见 §6.2 的 `CrossService`。发现模块（宿主的调度插件）通过 `requires: cross-management@1.x` 消费该能力；另需交换机侧 `queryPortStatus(sw)`、`queryLldpNeighbors(sw)`、`getSysName(sw)`（交换机属 huawei-ifm/huawei-lldp/huawei-system 模型，外网按华为公开文档实现）。
模型：`OxcDeviceInfo(nodeId,ip,portIds)`、`CrossRecord(srcPort,dstPort)`（工厂 `CrossRecord.loopback(port)`）、`OxcSwitchLink(oxcId,oxcPortId,switchId,switchPortId)`、`PortStatus(portName,isUp)`、`SwitchInfo(ip)`、`DiscoveryResult(links, failedRestoreDevices, conflicts)`。

## 8. NETCONF 直连组件（外网实现）
协议面窄，自写工作量小：Apache MINA SSHD + RFC6242 chunked framing + hello/message-id + XML 解析，含自动重连、交叉增删查、端口查询。
> 内网 `network-opt/.../agent/netconf/` 有 4 文件实现（NetconfConnection / NetconfClient / NetconfMessageBuilder / NetconfXmlParser，CCAE 无关，真机验证过）**可作参考**。**但不要依赖"届时拷源码"**：按本文档定位，该源码仅在能作为附件冻结交付时才是交付物，否则请按上述自写（协议面窄，成本可控）。

## 9. 非功能要求（管理面为必需项，非可选）

1. **写操作审计**：记录 who / what / when / result，**append-only**。who = **发起方身份 + 会话 id + RPC message-id**（不可只记设备侧会话——长会话复用会掩盖发起方）。审计在**核心的写通道**上强制记录，插件无法绕过。
2. **凭据管理**：**凭据不落文档、不落配置文件**。经环境变量或凭据库注入，内存中加密保存，只用于建立会话；**日志脱敏在日志框架层实现**（不在调用点做，调用点漏一处即泄漏）；进程环境应避免通过 `/proc/*/environ` 泄露。插件在类型层面拿不到凭据（§6.2）。
3. **判据与阈值配置化**：全部检查项判据、阈值、告警黑名单均可配置，禁止硬编码（§2）。
4. **交叉感知**：见 §2 三分类规则。
5. **写路径预演/回滚**（实测依据见 §4.6）：所有写操作走 `candidate` + `confirmed-commit`（**报文必须空 `<confirmed/>`**），超时未确认自动回滚——**该回滚已被实测证明是可靠兜底**（客户端崩溃/会话中断后仍归零无残留）；**禁止直接写 running**；下发前备份并在失败时回滚。**pending confirmed 存活期内禁止对同一设备 delete**（会报 "requires a resource that already is in use"）→ 创建用"confirmed + 短超时自清理"，删除/重配必须在该 confirmed 确认或回滚之后。
6. **连接与会话**：每设备**单会话复用** + 空闲重连 + **有界并发**（并发上限可配置）；**单设备失败降级**（一台设备不可达不得影响其他设备的检查/纳管）。
7. **设备纳管白名单**：按 **厂商 + 型号 + IP 段**限定可纳管范围，超出范围拒绝接入。
8. **API 鉴权与读写分级**：只读接口与写接口分权；写接口需独立授权。

## 10. 路线图
P0 定稿（本文）→ P1 南向 + 解析器（含单位归一化）+ fixtures 单测（无设备可做，**含交叉三分类 fixture**）→ **P3 前置：判据配置化 + 交叉感知 + §9 NFR** → P2 插件框架热插拔 + 能力注册表（单测：装/卸/重载假插件、依赖拓扑、版本拒绝）→ P3 纳管 + 12 项检查引擎（mock 验证）→ P4 交叉管理插件（CrossService 实现 + mock）→ P5 发现算法 + 单测 → P6 Web 三屏（设备/检查报告/发现作业）→ P7 硬化（告警黑名单核对、哨兵闭环、写路径回滚演练、审计与鉴权复核）。
> 说明：判据配置化与交叉感知提到 P3 之前，因为它们是在线运行的前提——若排在最后，P3 上线即大面积误报（§2）。

## 11. 未验证项总表（**唯一权威清单**；正文其他位置的"待确认"以本表为准）

> **P1 不阻塞说明**：P1 的产物（解析器 / fixtures / 冻结模型）在 fake transport 上开发（§5-1），**不接触真机**，故本表全部 [待验] 设备事实项**均不阻塞 P1**。
> **读法**：本表区分三类内容，全文档都按此约定——
> - **[实测]** 真机上实际下发/读取得到的结果（含 §4.5、§4.6、§4.8），可作事实依赖。
> - **[既定]** 内网既定语义或公司清单，不得由实现者改写，但其"在线适用性"可能需调整（如巡检快照判据 + 交叉感知）。
> - **[待验]** 假设或未在真机验证的推断。**按假设实现，但不得当作契约**，须在上线前闭环。

### 11.1 阻塞 P4 交叉管理（写路径）

| # | 未验证项 | 级别 | 需要什么 |
|---|---|---|---|
| A1 | **交叉错误码只有字符串，无数值** | [待验] | errno 全表 + 触发条件。现仅有 `41751`、`21001899`、`already is in use`；靠字符串匹配做程序化处理，设备升级即崩 |
| A2 | **删除的精确语义** | [待验] | 只传 `src-port` + `nc:operation="delete"` 而 dst 不匹配时行为？TWO_WAY 删一端是否两端同删？**删不存在的交叉报错还是静默成功**？"delete 空列表被短路"为二手结论 |
| A3 | **单次 edit-config 可带 link 条数上限** | [待验] | 超限错误码。决定发现算法每轮报文切分粒度 |
| A4 | **衰减叶可写性** | [待验] | `src-dst-absolute-atten` 等能否写、范围、粒度。可写则为交叉管理核心能力；只读则须声明"不可配" |
| A5 | **commit 后状态稳定的完整分布** | [实测/待验] | 已知 ~1s 传播延迟（单次观测）。重试策略需要 P95，不是单点 |
| A6 | **单条 edit-config + commit 的 RPC 耗时** | [待验] | 决定超时设置与并发窗口 |

### 11.2 阻塞 P3 检查引擎的"可验收性"

| # | 未验证项 | 级别 | 需要什么 |
|---|---|---|---|
| B1 | **告警结构与 31 项黑名单对不上** | [既定/待验] | 黑名单全部来自公司清单，**从未在设备上见过**。§2-7 现在无法验收。建议**读历史告警日志**（零风险）而非制造故障，取真实 type-id / severity / resource |
| B2 | **`oper-status` 全集未知** | [待验] | 仅见 `ACTIVE`。检查项 2 应判 `== ACTIVE` 还是 `∈ 白名单`？ |
| B3 | **命名规则是否泛化** | [待验] | 296 组件 / 284 口是**这一台**的配置形态。`PORT-1-1-*`、`MCU-1-71` 的生成规则未知 → 解析器可能被写成只认单机 |
| B4 | **整机型号字符串缺失** | [待验] | 纳管白名单需"厂商+型号+IP段"，现仅有板卡型号（TKP1OM256…），无整机型号 |

### 11.3 NFR / 会话（**P3 前置**，见 §10）

| # | 未验证项 | 级别 | 需要什么 |
|---|---|---|---|
| C1 | **SSH 空闲超时** | [待验] | 设备多久踢空闲会话 → 决定 keepalive 间隔与重连策略 |
| C2 | **并发会话上限；多会话并发只读是否安全** | [待验] | `21001899` 已知是**写**冲突；读侧未探明 |
| C3 | **断连后 candidate 是否保留** | [待验] | SSH 断开重连后未提交内容是否还在 → 决定写路径恢复逻辑 |
| C4 | **设备时钟 / NTP 偏差** | [待验] | 审计时间戳需设备侧与管理侧对齐，需偏差量级 |

### 11.4 会话归属（**P2 前必须定**）

| # | 未验证项 | 级别 | 需要什么 |
|---|---|---|---|
| **C5** | **交换机（`huawei-ifm`/`huawei-lldp`/`huawei-system`）是否纳入核心的会话仲裁** —— 决定 §7 的 `queryPortStatus` / `queryLldpNeighbors` / `getSysName` 的**接口归属**（独立能力接口 vs 驱动实现） | [待验] | **分两段定：P2 定红线，P3 定签名。** P2 只会撞到「插件不得自建会话」（§6.2），**不会撞到签名**；签名可留到 P3 前置（发现算法属 P5，但接口形态应先定）。※ 本行只记问题、不预设方案，避免现在冻结签名 |

> ⚠️ 此项决定 §7 三个交换机侧方法（`queryPortStatus` / `queryLldpNeighbors` / `getSysName`）的**接口归属**：独立能力接口（如 `SwitchService`），还是由发现插件自带的驱动实现。**关键在于"自带驱动"是否意味着自建 SSH 连接** —— 若是，则直接违反 §6.2 红线，§9 的单会话/串行化/写审计同时失效。**本行只记问题、不预设方案**，避免现在冻结签名。

> **两种回答都指向同一结论**（V2.2 补，来自实现侧的分析）：① 若"自带驱动"= 自建 SSH → **违反 §6.2**；② 若"自带驱动"= 仅声明 SPI、会话仍由核心开 → **必须有新接口**。故**无论内网怎么答，结论都是"要新接口且不许自建会话"**，差别只在签名挂能力接口还是 `SouthboundProvider` 实现上。**
> → 实现侧倾向：**独立能力接口（`SwitchService`）**，理由同 §6.2 对 `CrossService` 的裁决（面向交换机而非 OXC，塞进 `CrossService` 会重蹈"通用接口硬绑单一业务域"）。

### 11.5 需要设计实验（非"跑条命令"）的两项

| # | 未验证项 | 级别 | 做法与影响 |
|---|---|---|---|
| D1 | **`ONE_WAY` 且 `src-dst-state=LINK_DOWN` 现实中是否会发生** | [待验] | 建 ONE_WAY 交叉 → 拔收端光纤 → 观察 state 是否翻转。**结论直接决定该分支是"检查失败"还是"仅提示"** |
| D2 | **`OXC_EXIST` 的影响面** | [实测/待验] | 仅被操作的那几口，还是全设备端口？决定 §2-10 是"全局延迟 6~10 分钟"还是"容忍名单" |

### 11.6 哨兵（§2-8/9，默认 disabled，若将来启用）

| # | 未验证项 | 级别 | 需要什么 |
|---|---|---|---|
| E1 | 整个 `START` 写流程 | [待验] | 报文形态、按口还是按板、6min 巡检实测耗时、失败表现、**是否必须物理接好 MPO 光纤**才不报 hard err |

### 11.7 §7 发现算法（外网实现，必然会撞上）

| # | 未验证项 | 级别 | 需要什么 |
|---|---|---|---|
| F1 | **光路稳定时间无实测依据** | [既定/待验] | 文档中 500ms / 3s 是内网算法取值，**非实测**。这是发现算法能否收敛的关键参数 |
| F2 | **交换机侧模型零样本** | [待验] | `huawei-ifm` / `huawei-lldp` / `huawei-system` 的查询报文与真实响应样本，目前一个都没有 |

### 11.8 工程侧（已知风险，非设备问题）

| # | 项 | 级别 | 处理 |
|---|---|---|---|
| G1 | JVM21 热插拔类回收依赖"全引用释放" | [待验] | P2 用 GC 日志/类加载日志验证卸载后类与**受管资源**可回收 |
| G2 | 第三方库版本未联网复核 | [待验] | ktor/Javalin/JDBI/Exposed/kotlinx.coroutines 落地前确认最新版 |
| G3 | mock 与真机差异 | [既定] | 必须按 §1.4 边界行为写 mock，勿自行发挥 |
| G4 | 最小权限账号 | [待验] | 现网是否已有非 root 账号；若无，列为**设备侧改造项**（按仅 root 设计凭据层） |

> **优先级建议（若只做一轮探测）**：A1+A2（错误码与删除语义）→ B1（历史告警日志）→ C1+C2+C3（会话）→ B2+B4（顺手取）→ D1（需现场动手，单独安排）。

### 11.9 已闭环（曾列为风险，现已确认）

| 项 | 结论 |
|---|---|
| ~~"交叉但 DOWN"无真机样本~~ | ✅ 已由 §4.5 实测闭合：叶存在且值为 `LINK_DOWN`；ONE_WAY 返向 DOWN 属**正常态**（方向感知） |
| ~~`cross-mode` 只写不出~~ | ✅ 已修正：如实回读；"只写不出"是 ≤1s 传播延迟造成的假象（§4.5） |
| ~~卸载语义待定~~ | ✅ 定稿：被依赖插件不允许先于后继卸载，无 force 路径，reload 同校验（§6.2） |
| ~~审计 who 被会话复用掩盖~~ | ✅ 已解：主体化四字段设计（§9.1） |
| ~~全量 get 体量/耗时未知~~ | ✅ 实测 4.6s / ~652KB（§4.8） |
| ~~逐口 RPC 是否可行~~ | ✅ 外推 P95 ~640s，**禁逐口**升格为硬约束（§4.8） |
| ~~按 name 过滤延迟未知~~ | ✅ min 302ms / 中位 351ms / P95 2.26s（§4.8） |

## 12. 内网侧资源（仅参考；不作为交付依赖）
> 按本文档定位（外网实现、内网仅验证），下列内容**仅在能作为附件冻结交付时**才是交付物；否则请按 §3 模型与 §4 样本自建。
- 内网参考实现：NETCONF 直连客户端 4 文件（§8）。
- `probe/fixtures/` 样本集、`probe/schemas/` 华为 4 模型（全文已在 §3）。
- 验收脚本 `verify_all_queries.py`（36 项 PASS 作黄金标准）、`probe/` 其他脚本。
- 检查项 CSV（映射已内联 §2）、历史报告（NETCONF探测报告.md / NETCONF检查项映射.md / 技术选型报告.md）。

---

## 13. 南向数据模型（冻结版 v1；实现者照此写代码）

> **本节的地位**：本文档中"字段叫什么、单位是什么、缺失怎么表示"的**唯一权威**。正文表格与样本是依据，本节的类型定义是结论。
> **冻结范围**：字段名、类型、单位、存在性语义。**新增字段**须走变更；**不得**因为某个叶"顺手也能读到"就加进模型（反例见 `crossMode` 的教训）。

### 13.1 通用规则（先于所有字段）

1. **单位归一化**：0.1dBm 类型的叶子（§1.4-6 列举）在**解析层立即 ÷10**；本节所有功率/衰减字段**单位一律 dBm**。业务层不得出现第二种单位。
2. **存在性语义**：所有字段用**可空类型**表达"设备未返回"（`null` = 未知），**不得用哨兵值代替**（如 `-60.0`、`0`、`false`、空串）。
   - `null` = 未知/本次未返回；**不得**解析成 `LINK_DOWN`、`false` 或"异常"。
   - 判据遇到 `null` 时**不得**判定为通过或失败，应报"数据缺失"（独立结果类别）。
3. **必需 vs 可选**：下表 `必` = 每次响应都应有；`选` = 依设备/端口角色可能缺失，缺失是正常情况（如 MON 口无 `output-power`）。
4. **命名**：组件名与端口名为不透明字符串，**不得**在业务逻辑里 parse 出槽位号等语义（泛化性未知，见 §11 B3）。需要槽位时从 `topologies`/映射表取。

### 13.2 类型定义

```kotlin
// ===== 组件（components/component）=====
data class Component(
    val name: String,                  // 必, key. 如 "PORT-1-1-256" / "OCS-1-1"
    val description: String?,          // 板卡:必 / 端口:选 —— state/description = 板型码（如 "P1OM256"）；端口类组件可能为空，故类型可空
    // ⚠️ V2.2 订正：端口类组件【不含】state/type、state/description、state/oper-status
    //    （§4.1 真机样本 PORT-1-1-1 三者皆无），故一律标注「板卡:必 / 端口:选」而非「必」。
    //    后果提示：端口组件的 type 将为 null；端到端摘要里显示为未知属【预期】，不是解析缺陷。
    val type: ComponentType?,          // 板卡:必 / 端口:选 —— state/type; 取值见 §1.2（oc-platform-types:*）
    val operStatus: OperStatus?,       // 板卡:必 / 端口:选 —— state/oper-status; 已知仅 ACTIVE，全集见 §11 B2
    val adminState: AdminState?,       // 选, state/admin-state (ENABLED/DISABLED)
    val hardwareVersion: String?,      // 选
    val softwareVersion: String?,      // 选
    val serialNo: String?,             // 选
    val partNo: String?,               // 选
    val mfgDate: String?,              // 选
    val temperatureC: Double?,         // 选, state/temperature/instant — 单位 **摄氏度**（唯一非 dBm 的度量，故在字段名中显式标注）
    val properties: Map<String, String>, // 选, properties/property[name]/state/value; 已知 name: sentry-period, patch-version, rx-port-fault, tx-port-fault
)

enum class ComponentType { OCS, CONTROLLER_CARD, FAN, POWER_SUPPLY, PORT, CHASSIS, SOFTWARE_MANAGER, OTHER }
enum class OperStatus { ACTIVE, STANDBY, DISABLED, FAILED, UNKNOWN }   // 除 ACTIVE 外为推断，见 §11 B2

// ===== 光口（component/optical-port）=====
data class OpticalPort(
    val ownerComponent: String,        // 必, 所属 component/name
    val inputPower: OpticalPower?,     // 选, optical-port/state/input-power（dBm）
    val outputPower: OpticalPower?,    // 选, optical-port/state/output-power（dBm）
    val linkState: PortLinkState?,     // 选, optical-port/state/link-state（华为扩展）
    val thresholds: List<Threshold>,   // 选, config/thresholds（单位 dBm，已归一化）
    val sentryConfig: List<SentryConfig>, // 选, config/sentry-config（按 dir 两条）
    // 注意：以下衰减叶属 optical-port/state，单位 0.1dBm → 已 ÷10
    val infiberAbsoluteAttenDbm: Double?,   // 选
    val infiberRelativeAttenDbm: Double?,   // 选
    val outfiberAbsoluteAttenDbm: Double?,  // 选
    val outfiberRelativeAttenDbm: Double?,  // 选
)

data class OpticalPower(val instant: Double, val min: Double?, val max: Double?, val intervalNanos: Long?)  // dBm
data class Threshold(val thresholdType: String, val highDbm: Double?, val lowDbm: Double?)  // 已归一化；§4.1 样本 134.0 → 13.4
data class SentryConfig(val dir: SentryDirection, val sentryState: SentryState)
// ⚠️ 命名：故意不叫 Direction —— 交叉的 src-dst/dst-src 也是"方向"但语义不同（链路方向 vs 配置入参），
//    合并成一个类型会在 P4 交叉管理时产生歧义。YANG 中哨兵用 direction-no-both{in,out}，故 {IN,OUT} 足够。
//    解析器遇到未知取值应记入 missingPaths，不得抛异常崩溃。
enum class SentryDirection { IN, OUT }
enum class SentryState { NORMAL, START, OXC_EXIST, UNKNOWN }   // OXC_EXIST: 交叉作业后过渡态（§4.7）
enum class PortLinkState { LINK_UP, LINK_DOWN }                // ⚠️ 与交叉 state 是两套独立概念，禁止混用（§4.5）

// ===== 交叉（huawei-dc-oxc-cross / links）=====
data class CrossLink(
    val srcPort: String,               // 必, src-port (list key)
    val dstPort: String,               // 必, dst-port
    val crossMode: CrossMode?,         // 选, cross-mode; 受 ≤1s 传播延迟影响 → 以台账为准（§4.5）
    val srcDstState: LinkState?,       // src-dst-state。⚠️ 可空：≤1s 传播延迟（§4.5）下首读可能缺失；
                                       //    null = 未知，【禁止】当作 LINK_DOWN（absent ≠ DOWN）
    val dstSrcState: LinkState?,       // dst-src-state。⚠️ ONE_WAY 时返向恒为 LINK_DOWN，属【正常态】！
    val srcDstAbsoluteAttenDbm: Double?,  // 选, 0.1dBm → ÷10
    val srcDstRelativeAttenDbm: Double?,
    val dstSrcAbsoluteAttenDbm: Double?,
    val dstSrcRelativeAttenDbm: Double?,
)
enum class CrossMode { ONE_WAY, TWO_WAY }
enum class LinkState { LINK_UP, LINK_DOWN }   // absent ≠ LINK_DOWN（§4.5）

// ===== 告警（system/alarms）=====
data class Alarm(
    val typeId: String,                // 必, state/type-id  ⚠️ 精确字符串全集未知，见 §11 B1
    val severity: String?,             // 选
    val resource: String?,             // 选
    val time: String?,                 // 选
)

// ===== 端口使用判定（检查项 11）=====
// 某端口"已使用" ⟺ 出现在任一 CrossLink 的 src 或 dst
// ⚠️ key 是 src-port，作为 dst 的口不唯一 → 必须建双向索引（§2 检查项 11 / §13.3 buildPortIndex）
fun isPortUsed(port: String, links: List<CrossLink>) =
    links.any { it.srcPort == port || it.dstPort == port }
```

### 13.3 交叉三分类判据（**方向 + cross-mode 感知**；实现唯一依据）

```kotlin
// 对某端口 p，依据其参与的 links 决定是否套用"无光"判据
sealed interface CrossVerdict {
    object Idle : CrossVerdict                      // 空闲 → 套用无光判据（== -60.0 dBm）
    object ActiveCross : CrossVerdict               // 应激活方向均 UP → 跳过无光判据
    data class CrossDown(val reasons: List<String>) : CrossVerdict  // 应激活方向存在 DOWN → 上报
    data class Unknown(val reasons: List<String>) : CrossVerdict    // 数据缺失 → 报"数据缺失"，不得判定通过
}

fun classify(port: String, links: List<CrossLink>): CrossVerdict {
    val involved = links.filter { it.srcPort == port || it.dstPort == port }
    if (involved.isEmpty()) return CrossVerdict.Idle          // 整条 link 缺席 = 无交叉
    val downs = mutableListOf<String>()
    val unknowns = mutableListOf<String>()
    for (l in involved) {
        // 应激活方向：TWO_WAY 两端都判；ONE_WAY 只判 src→dst。
        // ⚠️ 不要按"端口在该 link 中的角色"裁剪方向。设 ONE_WAY link A→B：
        //    src→dst 就是这条链路唯一的应激活方向，而【B 是收端、是唯一受损方】。
        //    前向 DOWN 时报 B 为 CrossDown 是正确结论。若让 B 免责（返回 ActiveCross），
        //    则 B 既跳过无光判据又不上报 —— 当 A 侧也未上报时该故障被【静默吞掉】。
        //    分类层问的是"这个口好不好"，让 B 对 A→B 免责等于对 B 的故障免疫。
        //    TWO_WAY 双端各报一次的 reasons 冗余属展示层问题，应在引擎层按
        //    "同 link 同方向"去重，不该在分类层让某一端不负责。
        val directions = if (l.crossMode == CrossMode.ONE_WAY) listOf(true) else listOf(true, false)
        for (isForward in directions) {
            // ⚠️ state 用【可空】类型：absent ≠ DOWN（§4.5）。V2.2 订正——
            //    此前 §13.2 把两个 state 声明为非空 LinkState，导致下面的 unknowns 分支
            //    是不可达的死代码，非空类型会逼实现者给"读不到"编一个值（§13.1-2 禁止）。
            val st: LinkState? = if (isForward) l.srcDstState else l.dstSrcState
            // ⚠️ label 必须按【真实方向】标注（V2.2 订正，此前返向分支仍写 src->dst，
            //    方向标错会误导排查）。
            val label = if (isForward) "${l.srcPort}->${l.dstPort}" else "${l.dstPort}->${l.srcPort}"
            when (st) {
                LinkState.LINK_DOWN -> downs += label
                null -> unknowns += label          // 读不到 ≠ DOWN
                LinkState.LINK_UP -> Unit
            }
        }
    }
    // 多结果裁决：取最严重，且【Down 优先于 Unknown】。
    //   理由：若某方向确知 DOWN 而另一条 link 读不到，报 CrossDown 而非 Unknown——
    //   Down 是可行动的确定结论；因另一条读不到就降级成 Unknown 会【漏报真实故障】。
    //   Unknown 仅用于"所有应激活方向都读不到"的情形。
    return when {
        downs.isNotEmpty() -> CrossVerdict.CrossDown(downs)
        unknowns.isNotEmpty() -> CrossVerdict.Unknown(unknowns)
        else -> CrossVerdict.ActiveCross
    }
}
```

**不可违反的五条**：
1. **`ONE_WAY` 只判 `src-dst` 方向**——返向 `dst-src-state=LINK_DOWN` 是设计正常态，若一并判定会导致 ONE_WAY 业务**全量误报**。
2. **但收端同样对 `src→dst` 负责**——不得因某口是 `ONE_WAY` 的 `dst` 就免除其判定；收端是这条链路的唯一受损方。
3. **只看 cross 的 state 叶**——端口自身 `optical-port/state/link-state` 与光功率**不参与** UP/DOWN 判定（两者相互独立，已实测）。
4. **灭灯（`rx-port-fault=true`）不得作为 DOWN 的代理判据**——故障口参与交叉仍可为 `LINK_UP`。
5. **多结果取最严重，且 Down 优先于 Unknown**：端口同时处于多条 link 时，任一**应激活方向**为 DOWN 即上报；只有全部应激活方向都读不到时才报 `Unknown`。

### 13.4 检查结果模型（供检查引擎与前端共用）

```kotlin
data class CheckResult(
    val checkId: String,               // "1".."12"
    val subject: String,               // 组件名/端口名
    val status: CheckStatus,
    val expected: String?, val actual: String?,   // 均以 dBm 表述（若涉功率）
    val detail: String?,
)
enum class CheckStatus { PASS, FAIL, SKIPPED_IDLE_CROSS, SKIPPED_ROLE, PENDING_CONVERGENCE, DATA_MISSING, DISABLED }
// PENDING_CONVERGENCE: 交叉作业后 OXC_EXIST 过渡态（§4.7）
// SKIPPED_IDLE_CROSS / SKIPPED_ROLE: 因交叉感知或端口角色跳过 → 必须显式记录，不得静默丢弃
// DATA_MISSING: 字段为 null → 不得算 PASS 或 FAIL
```

---

## 14. 判据配置 schema（§9.3「配置化」的形状）

> **实现契约**：12 项判据的阈值、黑名单、交叉感知参数**全部从配置读**；代码中的默认值仅为兜底，且必须在启动日志中打印实际生效值。
> ⚠️ **V2.2 修订**：本条此前存在四处缺陷（见文末"V2.2 修订记录"），已按 §15 红线补全 `rule.kind` 词汇表、拆分 `where`/`subject`、修正角色名、迁移 `tolerate_sentry_states`。

### 14.1 `rule.kind` 词汇表（**闭集**；实现必须拒绝未列出的 kind）

| kind | 适用量纲 | 语义 | 用于 |
|---|---|---|---|
| `equals` | 字符串 / 枚举 | 取值 == `value` | 检查项 1（板型码）、2（oper-status） |
| `not_equals` | dBm | 取值 != `value_dbm` | 检查项 3 的哨兵接收/监控口分流（`SR1`/`SR2`/`MONT`/`MONR`） |
| `equals_when_idle` | dBm | 端口空闲时 == `value_dbm`；交叉态由 `cross_aware` 接管 | 检查项 3、4 |
| `blacklist_absent` | 枚举集合 | 集合中**不含**黑名单任一取值 | 检查项 7 |
| `all_false` | 布尔 | 全为 false | 检查项 10 |
| `present_in_any_link` | 端口名 | 出现在任一 link 的 src 或 dst | 检查项 11 |
| `greater_than_zero` | mA（**不归一化**） | 取值 > 0 | 检查项 5 |

> **量纲与字段名绑定**：`value_dbm` 仅用于 dBm 类 kind；字符串/枚举用 `value`；布尔与集合类 kind 无取值字段。
> → **严禁**把字符串塞进 `value_dbm`（这正是此前 schema 无法表达检查项 1/2 的成因）。
> **未列出的 kind 必须启动即报错**（与"未知 check id / 未知 metric"同级）。

### 14.2 `where`（筛选）与 `subject`（结果主体）**必须分开**

⚠️ **这两个是不同的东西，此前混用 `subject` 一词导致检查项 3 的配置指向板卡、metric 却取端口**：
- **`where`** = **筛选条件**（选哪些对象），如 `board_model` / `port_role`。
- **`subject`** = **结果主体类型**（`CheckResult.subject` 填什么），取值仅 `board` / `port` / `alarm` / `link`。

| 检查项 | `subject`（结果粒度） | 条数 |
|---|---|---|
| 1、2 | `board`（板卡组件名） | **10**（6 板型 / 10 实例） |
| 3、4、6、9、10 | `port` | 依 `where` 而定 |
| 5 | `port` | ST1-4 共 4 |
| 7 | `alarm`（type-id 或资源） | 依据实际告警 |
| 11 | `port` | 284 |

### 14.3 完整配置

> ⚠️ **本节代码块受自动化校验约束**：实现侧已就本节的 YAML 编写文档自合规测试（读 `goal-V2.2.md` 本节、按 §14.1/§14.4 规则校验，含 `SR`/`MON`/`MGMT` 防回归）。**修改本节示例前请先确认该测试仍通过** —— 历史上本节出现过"示例违反本节规则"的问题（`[SR, MON]` 违反闭集校验与 scope 校验）。
> ※ 测试读取的是**本文件**，故本节改动会触发重跑（已声明为 Gradle 测试输入）。

```yaml
version: 1
defaults:
  # ⚠️ 阈值一律 dBm（必须是业务层单位）。非 dBm 量（mA / °C / 字符串 / 枚举）用各自的 kind 与字段。
  power_no_light_dbm: -60.0
  missing_data_policy: report      # report | pass | fail —— 强烈建议 report
  convergence_delay_sec: 600       # 交叉作业后跳过哨兵检查的等待（§4.7）

checks:
  # ---- 板卡（10 个组件实例，§1.2）----
  - id: "1"
    name: 单板配置/逻辑板
    enabled: true
    where: { component_type: [OCS, CONTROLLER_CARD, FAN, POWER_SUPPLY] }
    subject: board
    metric: components.state.description
    rule: { kind: equals, value: null }     # value 由 §1.2 板型码表按槽位提供（见 implementation_note）

  - id: "2"
    name: 单板工作状态
    enabled: true
    where: { component_type: [OCS, CONTROLLER_CARD, FAN, POWER_SUPPLY] }
    subject: board
    metric: components.state.oper_status
    rule: { kind: equals, value: "oc-platform-types:ACTIVE" }
    # ⚠️ oper-status 全集未知（§11 B2）。若将来发现合法非 ACTIVE 值，改为白名单 kind。

  # ---- 光功率（交叉感知）----
  - id: "3"
    name: TKP1OM256 输入光功率
    enabled: true
    subject: port
    # ⚠️ 角色名必须逐字取自 §15 的【闭集】（BUSINESS/SR1/SR2/MONT/MONR/ST1..ST4）。
    #    曾写 [BUSINESS, SR, MON]：`SR`/`MON` 均不在闭集内 → §14.4-4 会直接判配置错误；
    #    且 `MON` 在 §1.3 中根本不存在（只有 MONT/MONR）→ 按字面匹配无端口命中，
    #    这些口既不在外层集合、也不在 override，结果【根本不被检查而报告无 FAIL】。
    where: { port_role: [BUSINESS, SR1, SR2, MONT, MONR] }
    metric: optical_port.state.input_power.instant
    rule: { kind: equals_when_idle, value_dbm: -60.0 }
    role_overrides:
      # ⚠️ override 的角色集【必须被外层 where 覆盖】，否则 §14.4-5 判错（死配置）。
      #    此处 [SR1,SR2,MONT,MONR] ⊆ 外层 [BUSINESS,SR1,SR2,MONT,MONR] ✓
      - { port_role: [SR1, SR2, MONT, MONR], rule: { kind: not_equals, value_dbm: -60.0 } }
    cross_aware: true
    # ST1-4 无 input 叶、1-11 板 MONT/MONR 无光数据 → 由角色配置排除，落 SKIPPED_ROLE

  - id: "4"
    name: TKP1OM256 输出光功率
    enabled: true
    subject: port
    where: { port_role: [BUSINESS] }      # ST1-4 归检查项 6，不在此列
    metric: optical_port.state.output_power.instant
    rule: { kind: equals_when_idle, value_dbm: -60.0 }
    cross_aware: true

  - id: "5"
    name: TKP1OMC 激光器开关
    enabled: true
    subject: port
    where: { board_model: P1OMC, port_role: [ST1, ST2, ST3, ST4] }
    metric: transceiver.state.laser_bias_current.instant
    rule: { kind: greater_than_zero }     # 量纲 mA，【不归一化】

  - id: "6"
    name: TKP1OMC 输出光功率
    enabled: true
    subject: port
    where: { board_model: P1OMC, port_role: [ST1, ST2, ST3, ST4] }
    metric: optical_port.state.output_power.instant
    rule: { kind: not_equals, value_dbm: -60.0 }

  # ---- 告警 ----
  - id: "7"
    name: 当前告警
    enabled: true
    subject: alarm
    metric: system.alarms.alarm.state.type_id
    rule:
      kind: blacklist_absent
      blacklist: [BD_LEDTEST, BD_STATUS, NO_BD_PARA, NO_ELABEL, TEMP_OVER, NO_BD_POWER,
                  PATCH_INIT_FAIL, HARD_BAD, HARD_ERR, SWDL_BD_MATCH_FAIL, SWDL_BD_NOT_MATCH,
                  IN_PWR_HIGH, IN_PWR_LOW, MODULE_ADJUST_FAIL, NEBD_OXC_DIF, FIBER_INSERT_LOSS_HIGH,
                  OXC_PATH_ERR, OXC_PORT_ERR, BACKUP_PORTS_EXHAUST, FIBER_MISCONNECT, COMMUN_FAIL,
                  PORT_MODULE_OFFLINE, OUT_PWR_HIGH, OUT_PWR_LOW, TF, TD, LSR_WILL_DIE,
                  LASER_MODULE_MISMATCH, MOD_COM_FAIL, STORAGE_FAIL, R_LOS]
      # ⚠️ 31 项全部未经真机核对（§11 B1）→ 核对前建议 enabled: false 或仅作提示
      mode: fail_if_present

  # ---- 哨兵 ----
  - id: "8"
    name: 主动开始哨兵检测
    enabled: false                          # 写路径，本次不实现（§2 TODO）

  - id: "9"
    name: 哨兵检测状态
    enabled: false                          # 依赖 #8
    subject: port
    metric: optical_port.config.sentry_config.sentry_state
    rule: { kind: equals, value: NORMAL }
    # ⚠️ 容忍配置属于【本项】，此前被误挂在 id: "10"（灭灯）下 —— 灭灯的 metric 里
    #    没有 sentry-state，容忍无处生效，等于 OXC_EXIST 不被任何机制容忍（§4.7）。
    tolerate_sentry_states: [OXC_EXIST]

  - id: "10"
    name: 哨兵/MON 灭灯
    enabled: true
    subject: port
    where: { port_role: [BUSINESS] }        # 网管口无此 property，不在范围
    metric: properties.rx_port_fault, properties.tx_port_fault
    rule: { kind: all_false }
    # ⚠️ 灭灯与交叉活性无关，禁止与 checks[3/4] 结果互相推导

  - id: "11"
    name: TKP1OMC 光口使用
    enabled: true
    subject: port
    metric: cross_links                     # §13.2 isPortUsed / §13.3 双向索引
    rule: { kind: present_in_any_link }

  - id: "12"
    name: N 项（不映射）
    enabled: false                          # 仅告警兜底，见 §2-12
```

### 14.4 配置层必须做到（**启动即校验，失败即拒绝启动**）

1. **量纲校验**：`value_dbm` 必须为 dBm；**拒绝把非 dBm 阈值写进 `value_dbm`**（mA / °C / 字符串 / 枚举各有其 kind 与字段）。
2. **`rule.kind` 闭集校验**：未在 §14.1 词汇表中的 kind → 报错。
3. **未知 check id / 未知 metric** → 报错。
4. **⚠️ `port_role` 闭集校验（V2.2 新增，重要）**：`where` / `role_overrides` 中的角色名必须是 **§15 闭集**中的合法值 —— `BUSINESS` / `SR1` / `SR2` / `MONT` / `MONR` / `ST1` / `ST2` / `ST3` / `ST4`。
   ⚠️ 注意是 `SR1`/`SR2` 而**不是 `SR`**，是 `MONT`/`MONR` 而**不是 `MON`**。**闭集外角色名、或某条 role 规则在所有端口上零命中 → 必须报配置错误，不得静默通过。**
   → 这条专门堵住"角色名写错导致整组端口不被检查、而报告全绿"的静默失效（曾出现 `[SR, MON]`：`MON` 在 §1.3 中不存在）。
5. **`where` 与 `role_overrides` 的 scope 一致性校验**：override 的角色集必须被外层 `where` 覆盖；否则该 override 永不触发 → 报错。此前 `subject` 限定 `[BUSINESS]` 而 override 写 `[SR, MON]`，两层 scope 互斥、override 是死配置。
6. **`subject` 粒度校验**：检查项 1/2 必须为 `board`，其余按 §14.2 表校验；条数异常必须报错而非静默。
   - **「10」的来源公式（V2.2 补）**：不是硬编码常量，而是 **按 §1.2 的组件实例计数** —— `TKP1OM256`×1 + `TKP1OMC`×1 + `TKP1CTU`×2（槽位 71,72）+ `tkp1fanr`×2（94,95）+ `tkp1fan`×2（96,97）+ `tkp1pah`×2（110,113） = **10 个实例**。
   - ⚠️ §1.2 表是 **6 行（6 个板型）**，实例数才是 10。**校验应比对"选出的组件实例数"，不要按表行数（6）校验**；实现上宜由 `where` 选出的实际组件集计数，而非写死 10。
7. 每条配置变更落审计。

> **V2.2 修订记录**（相对上一版 schema）：
> 1. 补 `rule.kind` 闭集词汇表（此前**无任何 kind 定义**，无法实现"未知即报错"）与量纲绑定。
> 2. 拆分 `where`（筛选）与 `subject`（结果主体）：此前 `subject` 指向板卡而 `metric` 取端口，二者对不上。
> 3. 角色名 `[SR, MON]` → **`[BUSINESS, SR1, SR2, MONT, MONR]`**（`SR`/`MON` 均不在 §15 闭集内；`MON` 在 §1.3 中根本不存在，会导致哨兵/监控口的判据全部落空且报告无 FAIL）。同时保证 override 角色集被外层 `where` 覆盖（§14.4-5）。
> 4. `tolerate_sentry_states` 从 `id: "10"` 迁至 `id: "9"`（灭灯的 metric 不含 sentry-state，容忍无处生效）。
> 5. 补检查项 1/2/4/5/6/9/12 的条目：此前仅 6/12 项有配置，与 §9.3"全部可配置"矛盾。
> 6. 补 `port_role` 闭集与"零命中即报错"校验（§14.4-4/5），堵住静默失效。

---

## 15. 检查项插件契约（`CheckItem` 实现者需知）

```kotlin
interface CheckItem : Plugin {
    val id: String                     // "1".."12"，与 §2 编号一致
    val interval: Duration             // 建议 ≥5min；受 §4.8 全量 get 4.6s 约束
    suspend fun run(ctx: CheckContext): List<CheckResult>
}

interface CheckContext {
    /** 本次唯一一次全量 get 的解析结果（由核心提供，禁止自行发 RPC —— §2 filter 策略） */
    val snapshot: DeviceSnapshot
    val config: CheckConfig            // §14 中本 check 的配置节
    val clock: Clock
}

data class DeviceSnapshot(
    val deviceRef: DeviceRef,
    val takenAt: Instant,
    val components: List<Component>,
    val opticalPorts: Map<String, OpticalPort>,   // key = component name
    val crossLinks: List<CrossLink>,
    val alarms: List<Alarm>,
    val missingPaths: MissingPaths,               // = Set<MissingPathKey>，供 DATA_MISSING 判定。
    // ⚠️ 不是 Set<String>：键格式是【模型的一部分】。唯一构造入口 MissingPathKey.of(component, leafPath)，
    //    固定格式 "componentName|leafPath"。用裸 String 会让"唯一构造入口"退化为口头约定，编译器拦不住。
    // ⚠️ key 格式必须与解析器实现约定一致（属模型的一部分，不是实现细节）：
    //    建议 "componentName|leafPath"，如 "PORT-1-1-SR1|optical-port/state/input-power"。
    //    纯叶路径无法区分"哪个组件缺字段"，纯组件名无法区分"缺哪个字段"。
)
```

**红线**：
1. `CheckItem` **不得**自行发起 NETCONF 请求——一次全量 get 由核心完成并注入（§4.8 硬约束）。
2. **不得**在 `run` 内做跨设备的横向比较（设备间快照不同时，比较无意义）。
3. **不得**把 `SKIPPED_*` 静默吞掉——跳过原因必须进结果（"跳过"与"通过"是不同结论）。
4. 判据阈值**只能**来自 `ctx.config`，不得硬编码。
5. **端口角色取闭集，且判定规则由配置给出**，不得在代码里按名字前缀猜（泛化性未知，§11 B3）。
   - 闭集（V2.2 订正）：`BUSINESS` / `SR1` / `SR2` / `MONT` / `MONR` / `ST1` / `ST2` / `ST3` / `ST4`。
   - ⚠️ **不存在名为 `MON` 的角色**（§1.3 只有 `MONT` / `MONR`）；此前 §14 写 `[SR, MON]`，按字面匹配**无任何端口命中**，导致这些口既不在 `subject` 也不在 `role_overrides` → **根本不被检查而报告无 FAIL**。
   - ⚠️ **网管口 `PORT-1-71/72-NM`（见 §1.2）不属于本闭集**，不要为它引入 `MGMT` 之类的角色名。理由：① §1.3 的角色表只覆盖 282 个光口，网管口不参与任何光功率/灭灯判据（见 §14 检查项 10 的注释）；② **给闭集加一个在现实中零命中的合法值，恰好会制造它要堵的那类静默失效**——按字面写 `port_role: [MGMT]` 能通过闭集校验，却永远匹配不到任何端口。
   - ⚠️ `ST1-4` 是**集合记法**，不是端口名；须写为 `ST1`..`ST4`。
   - **配置里出现闭集外的角色名，或某条角色规则在所有端口上零命中 → 必须报配置错误**（§14.4-4）。

---

## 附：实现前提核对表

**可直接实现（无需设备）**
| 事项 | 说明 |
|---|---|
| 单位归一化（解析层 /10，业务层仅 dBm） | 纯客户端逻辑；含 §1.4-6 反例样本单测 |
| 枚举/检查统一为 1 次全量 get + 客户端评估 | 禁止逐口 RPC，在引擎设计层固化 |
| OpenConfig 解析器（platform / transport-line-common / transceiver） | §3 模型 + §4 样本足够写单测 |
| 插件框架（SPI + 独立 ClassLoader + 热插拔 + 能力注册表） | 与设备无关；含版本校验与依赖拓扑 |
| 交叉感知三分类逻辑（含 fixture） | 用 §3 模型手写 links 样本，无需设备 |
| 审计、API 鉴权读写分级、纳管白名单、凭据注入 | 纯管理面功能 |
| 判据与阈值配置化 | 纯客户端 |

**已实测通过（内网确认）**
| 事项 | 实测结论 |
|---|---|
| 单次全量 get 响应体量与耗时 | 约 **652KB、秒级完成**，无分块/超时问题 |
| 交叉感知数据源 | `huawei-dc-oxc-cross` 的 `<links/>`（口在 src/dst 即已配置交叉），当前 0 条 |

**需真机确认（不阻塞单测，但会阻塞 P3/P4 联调）**
| 事项 | 待确认点 |
|---|---|
| 有交叉设备上的 `<links/>` 内容语义 | 含 `src-dst-state`/`dst-src-state` 的实际取值范围与"交叉但 DOWN"的真实样本 |
| 最小权限账号可用性与权限边界 | 现网是否已有非 root 账号、edit-config 是否受限 |
| `candidate` + `confirmed-commit` 超时回滚行为 | 交叉管理（P4）动写之前必须实测 |
| 插件卸载后类与受管资源可回收 | GC 日志 / 类加载日志 |
| 设备侧并发上限与会话数上限 | `21001899` 之外的边界未探明 |
| 按 name 精确过滤的延迟 | 决定单对象操作路径是否需退避 |
