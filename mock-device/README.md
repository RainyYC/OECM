# mock-device — 模拟 NETCONF 设备 / 交换机 SSH shell

> 两种互不干扰的模式：缺省仍是本文前五节的 **NETCONF 假设备（端口 830，netconf subsystem）**；
> 第六节是新增的 **`--mode switch-cli` 交换机 SSH shell 仿真**（全拓扑 8 台 Leaf/Spine，
> 为 OECM 的交换机端口负载功能提供真实 SSH 对端）。

**它在交互形式上等价于真机**：真 SSH 端口 + `netconf` subsystem + RFC6242 framing + 真机同形的
`<get>` 报文与 `rpc-error`，**主机密钥可持久化**、**凭据真的校验**。
于是它可以被**当成一台真设备接上去**（不经 `--mock`），用于在外网调 UI 效果。

它**同时**是一个库（`startMockDevice(config)`）：app 的 `demo` 与 `check run --mock` 在进程内用它。
两条路共用同一份数据与协议实现——否则"进程内的假设备"和"独立跑的假设备"迟早分叉，
而用户在外网调 UI 时用的正是后者。

⚠️ 它**不进 app 的生产分发包**（生产部署里不该出现"能冒充 NETCONF 设备"的东西），
但**有自己独立的分发包**（见下）。

---

## 一、当独立程序跑（用户在外网调 UI 用这条）

### 1. 起假设备（终端 A）

```bash
# 直接跑（从分发包里，不依赖仓库）
./gradlew --offline :mock-device:installDist
mock-device/build/install/mock-device/bin/mock-device \
    --port 8300 --scenario real-field --username mockuser --password mockpass
```

或者不生成分发包，直接：

```bash
./gradlew --offline :mock-device:run --args="--port 8300 --scenario real-field"
```

启动输出（**运维要抄的就是中间那两行**）：

```
场景      : real-field —— 复刻内网真机形态：links=0 而 topologies=126（集合重合）…
数据来源  : 内网真机只读核查（§1.3/§1.4）：links=0、topologies=126、126 个业务口带光 5.4~7.9 dBm…
监听      : 127.0.0.1:8300（SSH + netconf subsystem；只绑回环）
凭据      : 用户名 mockuser（口令按启动参数；**错误凭据会被拒绝**，与真机一致）
主机密钥  : /home/<you>/.oecm/mock-device/hostkey.ser（本次新建并落盘 ⇒ 重启不变）
指纹      : SHA256:qx1iANBlNIGqi+CeppYOuuA3UVz7DIYVXBpAKdHIWAU   ← 写 devices.<id>.hostKey.fingerprints
known_hosts 一行（可直接追加）:
  [127.0.0.1]:8300 ecdsa-sha2-nistp521 AAAAE2VjZHNh…
```

参数：

| 参数 | 说明 |
|---|---|
| `--port <n>` | 监听端口（默认 `830`，NETCONF 的标准端口；`0` = 系统分配随机端口） |
| `--scenario <name>` | 数据场景（默认 `healthy`；`--list-scenarios` 看全部） |
| `--username` / `--password` | 登录凭据（默认 `mockuser` / `mockpass`）；**错的会被拒** |
| `--host-key <path>` | 主机密钥文件（默认 `~/.oecm/mock-device/hostkey.ser`）。同一路径**重启后指纹不变** |
| `--no-persistent-host-key` | 临时密钥（每次启动都不同）——**只适合一次性演示**：客户端没法配信任锚 |
| `--list-scenarios` / `--help` | 列出场景 / 帮助 |

⚠️ **只绑 `127.0.0.1`**：假设备不该被外部网络访问到。要让别人看，请让对方访问你机器上的
OECM 面板，而不是把假设备暴露出去。
⚠️ 主机密钥文件是**本机开发资产**（不是凭据）。默认路径在用户目录下，天然在仓库之外。

### 2. OECM 侧：**完全按真机配**（终端 B）

> ⚠️ **当前 OECM 版本的设备配置已改为设备表（`oecm.devices.dir` 目录，一台一个 0600 文件）；
> 旧的 `devices.<id>.*` 配置键在启动时会被明确拒绝（t80）。** 下面这一段保留为
> NETCONF 假设备的上手说明，其中 `devices.*` 片段是旧写法；**当前可照抄的 8 台交换机
> isolated demo profile 配置见第六节 6.5**（含设备表文件、凭据库与拓扑导入）。

```properties
# app.properties —— 注意：没有任何 mock 相关开关
oecm.plugins.dir=<插件目录>
oecm.checks.config=<checks.yaml>
admission.segments=127.0.0.0/8
admission.vendors.Huawei.models=TKP1OM256
devices.MOCK1.host=127.0.0.1
devices.MOCK1.port=8300
devices.MOCK1.vendor=Huawei
devices.MOCK1.model=TKP1OM256
devices.MOCK1.credential.env=MOCK1                # 凭据走环境变量（§9.2）
devices.MOCK1.hostKey.fingerprints=SHA256:qx1i…    # ← 上面打印的指纹
```

```bash
OECM_DEVICE_MOCK1_USERNAME=mockuser OECM_DEVICE_MOCK1_PASSWORD=mockpass \
  oecm serve --check MOCK1                       # ← 注意：没有 --mock
```

⚠️ 不想写指纹也可以写 `devices.MOCK1.hostKey.knownHosts=<path>`，把启动输出里那行
`[127.0.0.1]:8300 ssh-…` 追加进去（两者**互斥**，同时给会被拒）。
⚠️ **不要**用 `credential.storeKey`：那条路走进程内凭据库，命令行里库是空的（会被拒接入）。

★ **这就是"等价于真机"的验收**：这条命令里**没有 `--mock`**，信任锚走的是**真实指纹校验**；
把指纹写错就**连不上、产不出报告**（对照见下）。

### 3. 实测（本仓，real-field 场景）

⚠️ 现场 `links`=0 ⇒ #11 的"在用"只剩有布纤登记的 126 口：**126 OBSERVED + 158 SKIPPED_ROLE**。
   "无登记却有交叉"那条**矛盾形态**（`UNPATCHED_BUT_CROSSED`）现场造不出来，
   由 **`sample` 场景**负责钉（`PORT-1-1-SR1`），见 plugin-checkitem 的用例。

```
已跑      : 8    未跑：4
[3] TKP1OM256 输入光功率 —— 跑过，284 条结论
      状态：PASS=276 SKIPPED_ROLE=8          ← ★ 零 FAIL：126 个已布纤口全 PASS
[11] TKP1OMC 光口使用 —— 跑过，284 条结论
      状态：OBSERVED=126 SKIPPED_ROLE=158     ← ★ 范围收窄：只检查已在用的口
      · OBSERVED PORT-1-1-1：PATCHED_NOT_CROSSED（已布纤但无交叉：布了纤、未开通业务）
结论：1 条 FAIL（退出码 6）
[判据 3] 判据 kind=power_by_fiber_presence（在布纤登记中 ⇒ 期望有光；不在 ⇒ 期望无光）…
[判据 11] 判据 kind=present_in_topologies（是否在布纤登记中；缺省只检查已在用的口）；metric=topologies
```

那条唯一的 FAIL 来自 **#1 板卡配置**：`FAN-1-96` 的实际板型码是 `P1FANR`，而台账登记的是
`P1FAN` —— **这是真机读数与台账的真实差异**（§4.4 的读数如实保留），不是场景缺陷。
要一台"全绿"的设备请用 `--scenario healthy`。

**对照组（把指纹写错）**：

```
NetconfHostKeyException: ⚠️ 对端主机密钥校验失败（**不是**超时，也**不是**认证失败）：127.0.0.1:8300
  原因：对端指纹不在白名单内（白名单 1 个）
  对端出示的指纹：SHA256:qx1iANBlNIGqi+…
…启动巡检未能产出报告 ⇒ **serve 不会带着空面板常驻**（退出码 7）
```

这条对照很重要：没有它，"能跑出报告"也可能只是"校验被绕过了"。

---

## 二、场景（`--scenario` / `--list-scenarios`）

| 场景 | 演示什么 | 数据来源 |
|---|---|---|
| `healthy` | **全绿**：判据全过时不报错（零 FAIL） | `sample` + 逐条修平它故意埋的差异（清单见 `MockScenarios.HEALTHY_FIXES`） |
| `sample` | 把八项检查项的**各类结论**都喂出来（PASS / FAIL / SKIPPED / DATA_MISSING + 一条 TWO_WAY 交叉） | §1.2/§4.1/§4.2/§4.4/§4.5 的真机读数（样本规模缩小，形态保留） |
| `real-field` | ★ 复刻内网真机形态：`links`=0 而 `topologies`=126、**拓扑 126 口与带光 126 口完全重合**。演示"**126 条误报被治好**"与 #11 的观测形态 | 内网真机只读核查（§1.3/§1.4）——**生成**，见 `RealFieldData` |
| `sentry-converging` | 哨兵状态**收敛过渡**：交叉两端（`PORT-1-1-255/256`）`sentry-state=OXC_EXIST`，其余 `NORMAL` —— 给 #9 判据一张**稳定复现** `{NORMAL, OXC_EXIST}` 取值域的数据 | ⚠️ **构造**：按 §4.7「建/删交叉后该口变 `OXC_EXIST`、数分钟后回 `NORMAL`」把 `sample` 的交叉两端置成 `OXC_EXIST`。真机时间线/影响面待 §八 回填 |
| `alarms` | `sample` + 1 条告警（给将来的 #7 与 UI 告警面板留东西） | ⚠️ 那条告警是**构造**的：真机当前告警为空（§4.3 实测 `<data/>`） |

`real-field` 的构造要点（都在 `RealFieldScenario.kt` 里，可逐条核对）：

- **284** 个 `PORT-*` = 272 业务口（`PORT-1-1-1..256` + `PORT-1-1-B1..B16`）
  + 4 哨兵/监控（`SR1`/`SR2`/`MONT`/`MONR`）+ 4 哨兵光源（`PORT-1-11-ST1..4`）
  + 2 网管口（`PORT-1-71/72-NM`）+ 2 个 1-11 板监控口；
- **296** 个组件 = 284 口 + 12 组件（§1.4 的总数）；
- **126** 个业务口带光（5.4~7.9 dBm 均匀铺开），**拓扑登记就是这 126 个**（逐一重合）；
- 4 个哨兵/监控口常亮且**不在**拓扑登记里（"带光−拓扑 = 仅那 4 个"）；
- `links` = 0 是**确定事实**：回一个**空的 `<links/>` 容器**，而不是 `<data/>`（后者会被读成"没取到"）；
- ST1-4 有 `laser-bias-current`（5.3/2.7/7.3/8.1 mA）与 `output-power`（3.5~6.1 dBm）、**无 input**；
- 网管口**没有** `rx/tx-port-fault`、1-11 板 `MONT`/`MONR`**没有光数据**（§1.3 的事实，不是缺数据）。

⚠️ **[待验]** §1.2 另提到一个 `SOFTWARE_MANAGER` 组件，但 §1.4 说组件总数是 296 = 284 + 12。
本场景按 296 构造（不造它），这条差异留给内网核对。

---

## 三、当库用（app 的 `demo` / `check run --mock`）

```kotlin
val dev = startMockDevice(MockDeviceConfig(port = 0, responses = myScript))
// 或直接用场景：
val dev = startMockDevice(MockScenarios.of("real-field").config(port = 0, hostKeyPath = null))
dev.use { … }   // 用完必须 close（关监听 socket 与定时器）
```

- `port = 0` ⇒ 系统分配端口（并发测试用，避免端口冲突）；
- `hostKeyPath = null` ⇒ **内存主机密钥**（每次启动都不同）：进程内演示/测试要的就是它。
  独立程序**默认落盘**，因为只有这样才能给客户端一个可配置的信任锚；
- `dataXml`（场景默认走这条）⇒ `<get>` 由**真实子树过滤**应答，与真机同形；
  `responses` ⇒ 按 RPC 内容匹配的脚本回复（可脚本化错误分支，如 `rpc-error`、confirmed-commit 拒绝）。

### 关于 `check run --mock` 的信任锚（本笔**刻意未改**）

`--mock` 在进程内起假设备，并把信任锚换成 `InsecureAcceptAnyHostKey`（它的主机密钥是内存生成的，
每次启动都不同 ⇒ 没法定指纹）。有了持久化主机密钥之后，它**也可以**改成
`HostKeyPolicy.Fingerprints(setOf(dev.hostKeyFingerprint))`，从而让"进程内演示"也走真实校验路径。
本笔**没有**改，理由三条：
① 写范围是 `mock-device` 与样本（`app/src/main/kotlin` 不在内）；
② 它改变既有语义（那是 t13 当初**刻意**做的决定，报告里一直标注"未校验对端身份"）；
③ 现在**不需要**它了：要覆盖真实信任路径，请用上面的独立程序（那是本笔的验收路径）。
若将来决定改，改动是一行（`CheckRun` 里的 `HostKeyPolicy`），外加横幅文案与两条测试。

---

## 四、测试与证据

```bash
./gradlew --offline :mock-device:test        # 144 例（NETCONF + 交换机 SSH 仿真）
./gradlew --offline :app:test                # 422 例（含 serve --check 与 mock SSH flow-stat 集成）
```

本模块的证据重点是这几条（都在 `src/test` 里，可逐条读）：

| 用例 | 钉住的事实 |
|---|---|
| `HostKeyTest` | 同一路径两次加载 ⇒ **同一把密钥/指纹**；指纹是 OpenSSH 风格；`known_hosts` 行在非 22 端口用 `[host]:port` |
| `StandaloneDeviceEquivalenceTest` | 错口令/错用户名**被拒**；正确凭据能开 `netconf` subsystem；**用对端指纹能连、用别的指纹连不上**；重启身份不变；`<get>` 由**数据存储+子树过滤**应答（296 个组件）；不支持的 filter 回 `<rpc-error>`；**经真 SSH 取数能读到哨兵的 in/out 两条与 `OXC_EXIST`** |
| `ScenariosTest` | 场景数据**如实**：126↔126 重合、带光 130、哨兵不在登记里、links 为空容器、ST1-4 无 input；**业务口每口恒 in/out 两条 sentry-config**（`sample`/`real-field` 全 `NORMAL`，`sentry-converging` 的 `OXC_EXIST` 只出现在交叉两端） |
| `SentryShape`（helper） | 哨兵形态的**同一口径**：每口恒 2 条、`dir`={in,out}、`sentry-state` 与 `dir` **同级**、命名空间是 dc-oxc-interface、带 sentry 的口恰是业务口 |
| `app: StandaloneMockAcceptanceTest` | ★ `serve --check=MOCK1`（**不加 `--mock`**）出报告；**指纹写错就产不出报告**；real-field 下 #3 零 FAIL；重启后档案一行不用改 |

---

## 五、★ 哨兵（sentry）数据：**外网 mock ≠ 真机**

`components` 里的哨兵片段（`optical-port/config/sentry-config`，list key = `dir`）是
**照规格 §4.1 编的**，不是内网真机的读数。本仓库**没有**真机的完整 `components` 响应。

- **`sample` / `healthy` / `sentry-converging`**：业务口每口写了 `dir=out` 与 `dir=in` 两条，
  `sentry-state` 与 key 叶同级（见 `scenarios/sample/reply-get-components.xml`）。
- **`real-field`**：272 个业务口每口两条，`NORMAL`（见 `RealFieldScenario.businessPort`）。
- **`sentry-converging`**：`sample` + 交叉两端（255/256）改成 `OXC_EXIST`（见 `MockScenarios.sentryConverging`）。

⇒ 这些数据只保证"**能稳定复现我们以为的形态**"。真机到底长什么样，按
[`docs/内网验证清单.md`](../docs/内网验证清单.md) **§八** 去采、去回填；在回填之前，
**不要把这份 mock 当成"真机就是这样"**，也不要用它去证明判据在真机上成立。

| 项 | 外网 mock（本仓库） | 真机（待 §八 回填） |
|---|---|---|
| 业务口数 | `sample` 建模 5 个；`real-field` 272 个（§1.3） | 272（§1.3 的清单，待全量核对） |
| 每口 `sentry-config` 条数 | 恒 **2**（按假定写死） | 是否**恒**两条 —— §八 假定 1，**未验** |
| `sentry-state` 与 key 叶 `dir` 是否同级 | 同级（按假定写死） | §八 假定 2，**未验**（若不同级，解析会整项落缺失） |
| `sentry-state` 取值域 | `{NORMAL, OXC_EXIST}`（`sentry-converging` 两种都有） | "只见过这两种" —— §八 假定 3；**"只见过"≠"只有两种"** |
| `OXC_EXIST` 的出现/回落时间 | **恒定**（静态数据，不会自己回落） | 数分钟后回 `NORMAL` —— §八 假定 4，**时间线未验** |
| `OXC_EXIST` 的影响面 | 只有交叉两端（255/256） | 仅被操作的口，还是全设备端口？—— D2，**未验** |
| 哨兵的**写**路径（开始/停止检测） | 不支持（本笔不实现） | §2-8 明确"本次不实现"；真机需要 `candidate` + `confirmed-commit` 与物理 MPO 光纤 |
| 哨兵/光源/网管口有没有 `sentry-config` | 没有（按 §1.3 的角色事实） | §1.3 只说明业务口有；其余口的形态**未单独核对** |


---

## 六、交换机端口负载仿真（`--mode switch-cli`）

> 目的：给 **OECM 的交换机端口负载**（真实 SSH 交互 shell →
> `display interface brief` + `display current-configuration | include flow-stat` →
> `SwitchPortCliParser` → 端口负载 API；旧 detail 路径仍兼容）提供可复现的完整组网对端。
> 缺省模式与 `MockDeviceConfig` / `startMockDevice` **完全不变**（NETCONF 兼容）；本模式是
> 独立的库 API 与 CLI 分支，只扩展 `mock-device`。

### 6.1 它做什么 / 不做什么

- **只提供真实 SSH 交互 shell**：`ssh mockuser@127.0.0.21 -p 22`，首屏是 Huawei VRP 风格
  提示符（`<mock-leaf-1>` / `<mock-spine-1>`）。没有 `netconf` subsystem，也没有 exec
  (`commandFactory` 为空，exec 请求被拒；转发被关闭)。
- **命令白名单是精确的固定集合**（逐字匹配，大小写/多空格/分号/管道/带参数/换行注入/近似命令全部拒绝；
  不开放任意 `display ...` 或配置写入）：

  | 命令 | 回应 |
  |---|---|
  | `screen-length 0 temporary` | 回显命令行 + 提示符（无正文，等价于关闭分页；会话初始化） |
  | `display interface brief` | 回显 + 全端口 brief 表 + 提示符 |
  | `display current-configuration | include flow-stat` | 回显 + `set flow-stat interval N`（N = 该机 `effectiveWindowSec()`）+ 提示符；**现行采集器的全局窗口来源** |
  | `display interface` | 回显 + 逐端口 detail 块（`Last N seconds`，旧采集器/legacy 兼容；现行采集器不再发送，mock 也不用它推导全局配置窗口）+ 提示符 |
  | 其它任何命令 | 回显 + `Error: Unrecognized command found at '^' position.` + 提示符；**不执行** |

  ⇒ 现行生产链路发 `display interface brief` + `display current-configuration | include flow-stat`；
  每台 mock 的配置响应输出与自身有效窗口一致的 `set flow-stat interval N`（见 6.4），
  `SwitchPortCliParser` 以该配置为全局窗口（不再从端口 detail 的 `Last N seconds` 推导）。

- **只绑 127/8 回环字面 IPv4**：`MockSwitchConfig.host` 在构造期严格校验 `127.a.b.c`
  （`0.0.0.0`、`10.*`、`192.168.*`、`localhost`、`::1`、`127.0.0.01` 等一律拒绝）。
- **口令真的校验、主机密钥可持久**：口令错误/用户名错误被拒；公钥认证一律拒绝并计数
  （只认口令）；`--host-key-dir` 下每台交换机一把独立密钥（默认
  `~/.oecm/mock-device/switches/<deviceId>.ser`），跨重启指纹不变，客户端可用
  `hostKey.fingerprints` 或 `known_hosts` 做真实校验，写错指纹连不上。
- **回显与正文一次写出**：每条命令的「回显行 + 正文 + 换行 + 提示符」是**单次 write**；
  初始提示符不带换行（首屏 `<mock-leaf-1>` 被现行 `SwitchCliShell` 的初始提示符读取收掉）。
  业务命令的回复一定以完整提示符结尾，长输出（最大单机 24 口 detail）也不会被分页/静默兜底截断；
  **本任务未改 southbound 生产代码**。自动化里用真实 `SshSwitchCliSessionFactory` 对 8 台/160 端口做了验证。

### 6.2 启动

```bash
./gradlew --offline :mock-device:installDist

# 1) 全拓扑 8 台（Leaf x4 + Spine x4），每台绑定各自 127/8 地址的 22 端口
mock-device/build/install/mock-device/bin/mock-device \
    --mode switch-cli \
    --topology-out /tmp/oecm-mock-topology.json

# 2) 只起一台（适合单台调试 / 换端口）
mock-device/build/install/mock-device/bin/mock-device \
    --mode switch-cli --device-id leaf-1 --bind-host 127.0.0.21 \
    --port 0 --host-key /tmp/leaf-1.ser

# 3) 看设备/地址/端口/分支说明（纯文本）
mock-device/build/install/mock-device/bin/mock-device --mode switch-cli --list-scenarios
```

- `--mode`：缺省 `netconf`（原行为）；只有显式 `switch-cli` 才走本模式。
- `--profile`：目前只有 `full-topology`（缺省）。
- `--device-id`：`leaf-1..leaf-4` / `spine-1..spine-4`（也接受 `127.0.0.21` 这类 nodeId）；
  不给就是 8 台并行。`--bind-host` 只在单台时可用（必须 127/8）。
- 端口：switch-cli 缺省 **22**；`--port 0` 由系统分配（自动化测试用，OECM 侧固定连 22，
  所以联调必须让 mock 听 22）。
- ⚠️ **22 是特权端口**：普通用户在隔离开发机上若要让 OECM 联调，需要让进程有权绑定 22
  （例如在**隔离 demo 机**上临时 `sudo sysctl -w net.ipv4.ip_unprivileged_port_start=22`，
  或给专用 java 二进制 `cap_net_bind_service`）；也可以只在测试里用 `--port 0`。
  不要在生产主机上放这个 mock。
- 主机密钥：

  | 场景 | 参数 | 落盘位置 |
  |---|---|---|
  | 8 台（默认持久） | `--host-key-dir <dir>` | `<dir>/<deviceId>.ser`；缺省 `~/.oecm/mock-device/switches/` |
  | 单台持久 | `--host-key <path>`（或 `--host-key-dir`） | 指定文件 / `<dir>/<deviceId>.ser` |
  | 临时密钥 | `--no-persistent-host-key` | 每次启动指纹都变（只适合一次性测试，OECM 无法配信任锚） |
  | 未给 | 无 | 默认目录，重启不变 |

  启动横幅会逐台打印 `host:port`、提示符、端口数、`flow-stat` 配置行、主导窗口、指纹与可直接追加的
  `known_hosts` 行（22 端口时是 `host ssh-…`，非 22 时按 OpenSSH 约定是 `[host]:port ssh-…`）。
- 凭据：`--username` / `--password`（缺省 `mockuser` / `mockpass` 是**合成测试值**）。
  横幅不打印口令；拓扑 JSON 不含口令/凭据。不要把这些默认值用于任何真实设备/生产配置。

### 6.3 库 API（app/test 进程内用）

```kotlin
import com.oecm.mockdevice.*

// 单台（端口 0 = 系统分配；host 必须是 127/8）
val sw = MockSwitchScenario.switchOf("leaf-1")             // 也接受 "127.0.0.21"
startMockSwitch(
    MockSwitchConfig(simulated = sw, host = sw.nodeId, port = 0, hostKeyPath = keyPath),
).use { dev ->
    println(dev.hostKeyFingerprint)       // 写设备表 fingerprint
    // 真实 SSH：dev.host:dev.port，用户名/口令 dev.username/dev.password
}

// 全拓扑 8 台并行（同一进程、各自 127/8 地址；任一启动失败会先关闭已启动的）
val topology = MockSwitchScenario.topology()                 // 4 Leaf / 4 Spine / 8 Server / 2 OXC
val configs = MockSwitchScenario.configs(port = 0, hostKeyDir = keysDir)
startMockSwitchFleet(configs, topology).use { fleet ->
    fleet.switches.forEach { h -> /* h.host / h.port / h.prompt / h.hostKeyFingerprint */ }
}

// 直接拿完整导入 JSON（不用起进程）
val importJson = MockSwitchScenario.importJson()
```

- 句柄：`MockSwitchHandle` 暴露 `host/port/username/password/prompt/simulated`、
  `hostKeyFingerprint/hostKeyPath/hostKeyCreated/hostKeyKnownHostsLine`、
  `receivedCommands`、`passwordAuthAttempts/publickeyAuthAttempts`、`clearReceived()`、
  `briefOutput()/detailOutput()/flowStatConfigOutput()`；`MockSwitchFleetHandle` 暴露
  `switches/byDeviceId/handleFor(id)`。`SimulatedSwitch.flowStatConfigText()` 与
  `effectiveWindowSec()` 同源，无有效窗口时抛出错误（不伪造默认 300）。
- 关闭：`handle.close()` / `fleet.close()` 幂等；关闭后再连会被拒绝（TCP 拒绝）。
- 原有 `MockDeviceConfig` / `startMockDevice` 签名与行为未动；`MockScenarios` 六个 NETCONF 场景也未动。

### 6.4 合成拓扑与确定性数据（测试/文档固定口径）

**节点与地址（全部 127/8 合成地址，不含 msg.txt 现场地址/凭据）**

| 设备 id | 角色 | nodeId = 设备表 host | 提示符 | 端口数 | 主导窗口 | 未知/缺行 |
|---|---|---|---|---|---|---|
| `leaf-1` | LEAF | `127.0.0.21` | `<mock-leaf-1>` | 24 | 10s | ordinal 24 未知（brief 全 `-`） |
| `leaf-2` | LEAF | `127.0.0.22` | `<mock-leaf-2>` | 24 | 60s | ordinal 23 在 brief 缺行 |
| `leaf-3` | LEAF | `127.0.0.23` | `<mock-leaf-3>` | 24 | 10s | — |
| `leaf-4` | LEAF | `127.0.0.24` | `<mock-leaf-4>` | 24 | 300s | — |
| `spine-1` | SPINE | `127.0.0.31` | `<mock-spine-1>` | 16 | 60s | — |
| `spine-2` | SPINE | `127.0.0.32` | `<mock-spine-2>` | 16 | 10s | — |
| `spine-3` | SPINE | `127.0.0.33` | `<mock-spine-3>` | 16 | 60s | — |
| `spine-4` | SPINE | `127.0.0.34` | `<mock-spine-4>` | 16 | 300s | — |

- Server：`127.0.0.101..108`（8 台）；OXC：`127.0.0.111/.112`（2 台，`port_num=272`）。
  这两类是拓扑端点，**不启动 SSH listener**（端口负载只采 Leaf/Spine）。
- 边：**128** 条 = **64** Leaf-Server + **32** Leaf-Spine + **32** Spine-OXC。
  交换机侧端口共 **160**（Leaf 4×24=96，Spine 4×16=64）。
  - Leaf-Server 用 Leaf 的 ordinal 1..16；Leaf-Spine 用 Leaf 的 17..24、Spine 的 1..8；
    Spine-OXC 用 Spine 的 9..16，OXC 端端口名与现场样例同形
    `Shelf0-1-P1OM256-1(R01/T01)`（偶数 pair 交替写成 `T../R..`）。
- 端口名：按每台设备的端口 ordinal（1 起）生成
  `400GE1/0/<ordinal>:<1|2>`，奇数 ordinal 用 `:1`、偶数用 `:2`。
  **冒号后缀原样保留**：明确样例 Leaf `400GE1/0/17:1`、`400GE1/0/18:2`，
  对应 Spine 侧也带 `:1` / `:2`（如 `400GE1/0/1:1`、`400GE1/0/2:2`）。
  主 fixture 的 brief 名**不带** `(200GE)` 速度后缀；`SwitchPortCliParser` 的
  `normalizeSwitchPortKey` 仍会把（若出现）`400GE1/0/17:1(200GE)` 归一到 `400GE1/0/17:1`。
- 窗口（**现行配置查询**）：每台设备的主导窗口固定为
  `leaf-1=10, leaf-2=60, leaf-3=10, leaf-4=300, spine-1=60, spine-2=10, spine-3=60, spine-4=300`，
  且 `display current-configuration | include flow-stat` 对该机返回
  `set flow-stat interval <effectiveWindowSec()>`（= 主导窗口，例如 leaf-1 返回 `set flow-stat interval 10`）。
  现行 `SwitchPortCliParser` 以该配置为全局窗口：该机 brief 里每个端口的 `windowSec` 都等于 N
  （**不再从 detail 逐口窗口推导**）。全局「一机一票」众数 = **10**
  （10/60 各 3 台、300 两台，平票取数值最小），所以 `leaf-1/3`、`spine-2` 的
  `windowStandard=true`，其余 5 台为 `false`（当全部 8 台都 FRESH 时）。
- 窗口（**旧 detail 兼容**）：`display interface` 仍按端口 ordinal 排序后
  `index % 4 == 0` 取「另一个窗口 A」、`index % 4 == 2` 取「另一个窗口 B」、其余取主导窗口
  （A/B 是两个剩余窗口升序）⇒ Leaf：主导 12、A 6、B 6；Spine：主导 8、A 4、B 4；每台都同时含 10/60/300。
  这只是旧路径的 detail 文本；现行采集器只发 brief + flow-stat 配置查询，**不会**从端口 detail
  推导全局配置窗口。旧 parser 收到 detail（无配置查询）时也仍可得到每台众数=主导窗口、全局众数=10。
- 未知/缺失分支（**null 不补 0**）：
  - `leaf-1` 的 `400GE1/0/24:2`：brief 行 `PHY/Protocol/InUti/OutUti` 全为 `-`；
    解析后 `inUti/outUti/phy/protocol` 为 null，状态为 DOWN；detail 仍给块与窗口。
  - `leaf-2` 的 `400GE1/0/23:1`：拓扑仍保留该端口、detail 仍有块，但 brief 表里**没有这一行**；
    API 里该端口行存在而利用率/状态（及该行 brief 数据）为 null，窗口取该机 flow-stat 配置窗口 60。
  - 其它 158 个端口为正常样本（up/up、两位小数百分比）。
- 数值：`FNV-1a64("deviceId|portId|in" / "|out") mod 9851 / 100.0` → `0.00..98.50`；
  速率按 200GE 拆分口换算：`0.01% = 20,000,000 bits/sec`。只依赖设备+端口，不看时钟、
  环境变量或随机数；同一个端口在任何进程里都是同一份输出。
- brief / detail 形态（节选）：

  ```
  display interface brief
  PHY: *down: administratively down; Stby: standby
  Interface                    PHY   Protocol   InUti  OutUti   inErrors  outErrors
  400GE1/0/1:1                 up    up        49.77%  22.94%          0          0
  ...
  400GE1/0/24:2                -     -             -       -          0          0
  ```

  ```
  display current-configuration | include flow-stat
  set flow-stat interval 10
  <mock-leaf-1>
  ```

  ```
  display interface
  400GE1/0/1:1 current state : UP
  Line protocol current state : UP
  Description: OECM mock synthetic port
  Switch Port, PVID : 1, TPID : 8100(Hex), The Maximum Frame Length is 9216
  Last 10 seconds input rate 99540000000 bits/sec, 194414062 packets/sec
  Last 10 seconds output rate 45880000000 bits/sec, 89609375 packets/sec
  ```

### 6.5 OECM isolated demo profile：配置 8 台交换机

> 以下全部在**仓库外的临时目录**（示例 `/tmp/oecm-switch-demo/`）完成；不要改仓库里的
> 生产配置，也不要把任何口令写进 git。下面的 `mockuser` / `mockpass` 是 mock 的
> **合成测试值**；真实环境请用自己的口令并通过环境变量/受控凭据库提供。
> ⚠️ 当前 OECM 版本**拒绝** `app.properties` 里的 `devices.<id>.*` 与 `admission.*` 键：
> 设备只有一个来源 —— `oecm.devices.dir` 指向的**设备表目录**（一台一个 0600 文件）。

**1) 先起 8 台 mock（终端 A）**：

```bash
./gradlew --offline :mock-device:installDist
mock-device/build/install/mock-device/bin/mock-device \
    --mode switch-cli \
    --username mockuser --password mockpass \
    --topology-out /tmp/oecm-switch-demo/mock-topology.json
```

从启动横幅抄下每台的 `host` 与 `指纹`（8 台各一把主机密钥；默认落盘在
`~/.oecm/mock-device/switches/leaf-1.ser` 等，重启指纹不变）。

**2) 准备 isolated demo profile 目录**：

```
/tmp/oecm-switch-demo/
├── app.properties
├── api-auth.tsv                 # 0600；HTTP Bearer 令牌（human 来源）
├── oecm-credentials.tsv         # 0600；设备凭据库（key = 设备 id）
├── oecm-devices/                # 0700；设备表，一台一个 0600 .properties
│   ├── leaf-1.properties        #   … leaf-1..4、spine-1..4 共 8 个
│   ├── ...
│   └── spine-4.properties
└── mock-topology.json           # mock --topology-out 生成的导入报文
```

`app.properties`（所有路径用绝对路径最稳；相对路径以配置文件所在目录为锚）：

```properties
oecm.audit.path=memory
oecm.plugins.dir=/tmp/oecm-switch-demo/plugins
oecm.store.db=/tmp/oecm-switch-demo/oecm.db
oecm.devices.dir=/tmp/oecm-switch-demo/oecm-devices
oecm.credentials.file=/tmp/oecm-switch-demo/oecm-credentials.tsv
oecm.web.enabled=true
oecm.web.port=3921
oecm.web.authFile=/tmp/oecm-switch-demo/api-auth.tsv
```

**3) 设备表 8 个文件**（格式是固定白名单键，权限必须 0600、目录 0700）：
每个文件按各自 mock 横幅填写：

```properties
# OECM 动态设备表项（非秘密事实；凭据不在这里 —— 见 0600 的凭据库）
id=leaf-1
host=127.0.0.21
port=22
fingerprint=SHA256:<leaf-1 启动横幅打印的指纹>
createdAt=2026-12-18T00:00:00Z
createdBy=demo
```

| 设备 id | host | port | 说明 |
|---|---|---|---|
| `leaf-1` | `127.0.0.21` | 22 | fingerprint 抄 leaf-1 的横幅 |
| `leaf-2` | `127.0.0.22` | 22 | 同上（leaf-2） |
| `leaf-3` | `127.0.0.23` | 22 | 同上 |
| `leaf-4` | `127.0.0.24` | 22 | 同上 |
| `spine-1` | `127.0.0.31` | 22 | 同上 |
| `spine-2` | `127.0.0.32` | 22 | 同上 |
| `spine-3` | `127.0.0.33` | 22 | 同上 |
| `spine-4` | `127.0.0.34` | 22 | 同上 |

> ⚠️ `host` 必须**逐字等于拓扑里的 `node_id`**（也用 `127.0.0.21` 等），`port` 写 22
> （交换机端口负载采集的 SSH 端口固定为 22）。指纹写错/漏写 ⇒ 该台 `trust_not_confirmed`
> / 无法建连（不会退回不校验）；设备表文件权限不是 0600 ⇒ OECM 拒绝加载。

**4) 凭据库**（`oecm-credentials.tsv`，0600，每行 `<设备id>\t<用户名>\t<口令>`）：

```bash
for d in leaf-1 leaf-2 leaf-3 leaf-4 spine-1 spine-2 spine-3 spine-4; do
  printf '%s\tmockuser\tmockpass\n' "$d"
done > /tmp/oecm-switch-demo/oecm-credentials.tsv
chmod 700 /tmp/oecm-switch-demo/oecm-devices
chmod 600 /tmp/oecm-switch-demo/oecm-devices/*.properties \
          /tmp/oecm-switch-demo/oecm-credentials.tsv
```

（这里的用户名/口令必须与 mock 启动参数一致；例如用 `--password` 换成测试专用口令。
不要用生产口令，也不要把该文件提交进版本库/备份。）

**5) HTTP 令牌**（`api-auth.tsv`，0600）：导入拓扑需要 `network.topology.import`，
只有 `source=human` 的令牌默认拥有；随便生成一个测试令牌写入文件（不要用固定值）：

```bash
TOKEN=$(openssl rand -hex 24)
printf '%s operator human\n' "$TOKEN" > /tmp/oecm-switch-demo/api-auth.tsv
chmod 600 /tmp/oecm-switch-demo/api-auth.tsv
```

**6) 起 OECM（终端 B）并导入拓扑 / 看端口负载**：

```bash
app/build/install/app/bin/app serve --config=/tmp/oecm-switch-demo/app.properties

# 导入 mock 生成的全拓扑（全量替换；需要 human 令牌）
curl -sS -X POST "http://127.0.0.1:3921/api/network/topology/import" \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  --data-binary @/tmp/oecm-switch-demo/mock-topology.json
# 预期摘要：switchCount=8、switchPortCount=160、linkCount=128、mappedPortCount=0
# （OXC 端是 Shelf…R/T 名称，按现有样例被视作 opaque OCS 端点并保留全部 32 条 Spine-OXC 边；
#   端口负载取的是全部 160 个交换机端端口与 128 条边。）

# 等一轮采集后读端口负载视图（device.read）
curl -sS -H "Authorization: Bearer $TOKEN" \
  "http://127.0.0.1:3921/api/network/topology/port-load"
```

预期（全部 8 台 FRESH、一机一票标准窗口 10）：

- `coverage.eligible=8`、`fresh=8`；`standardWindowSec=10`；
- `leaf-1/3`、`spine-2` 的 `windowSec=10, windowStandard=true`；
  `leaf-2/spine-1/spine-3=60`、`leaf-4/spine-4=300` 且 `windowStandard=false`；
- 现行采集器读 flow-stat 配置：每台全部端口窗口统一为该机间隔
  （10/60/10/300/60/10/60/300），不是按端口 detail 混出的逐口值；
- `leaf-1` 的 `400GE1/0/24:2` 在端口列表里 `inUti/outUti/phy/protocol` 为 `null`，窗口 10；
- `leaf-2` 的 `400GE1/0/23:1` 没有 brief 行（对应字段为 null，不补 0），窗口 60；
- 其余端口带两位小数利用率、`up/up` 与各自配置窗口。

失败语义（与既有端口负载实现一致，可用 mock 复现）：
- 错主机指纹/撤销锚 ⇒ `trust_not_confirmed`；错凭据 ⇒ `credential_unavailable`；
- 某台 mock 停机/不可达：先保留上次成功值标 **STALE**，超过旧值保留期后标 **UNAVAILABLE**
  （不再把旧值当当前值）；未知值始终 `null`，不会被当成 `0%`。
- 单台调试可只起一个 `--device-id`、换 `--bind-host`/`--port`；但要让 OECM 采到它，设备表
  `host` 必须与拓扑 nodeId 相同且 mock 必须听 22。

### 6.6 自动化验证（真实 SSH，不是接口 mock）

`mock-device` 新增测试都走真实 loopback SSH（MINA 客户端 + 服务端）：

| 用例 | 钉住的事实 |
|---|---|
| `SwitchSimulationTest` | 4+4+8+2、128 边 64/32/32、160 端口；breakout `:1/:2`；flow-stat 配置文本与 `effectiveWindowSec` 一致（10/60/10/300/60/10/60/300）、全局众数 10、无有效窗口拒绝伪造 300；精确白名单含 flow-stat 且拒绝近似/大小写/拼接；未知/缺失固定分支；确定性；导入 JSON 全 127/8 且不含凭据 |
| `SwitchCliServerTest` | 错口令/错用户名/错主机指纹被拒；公钥认证 0 次；每机独立持久主机密钥；仅 shell（无 exec/netconf subsystem）；初始化命令回显；brief/detail/flow-stat 完整到提示符（250ms 静默读法）；每台 flow-stat 响应逐字为 `set flow-stat interval N` 且无接口明细；白名单拒绝注入/分号/近似/带参数；8 台并行 160 端口完整；close 幂等与失败回滚 |
| `SwitchCliOptionsTest` | `--mode switch-cli` 缺省端口 22/默认 profile、单台与 8 台计划、每机 hostkey 路径、`--topology-out`、错误组合明确拒绝、`--help`/横幅纯文本且不打印口令（含 flow-stat 白名单/配置行） |
| southbound `MockSwitchFlowStatCliTest` | 真实 mock fleet → 生产 `SshSwitchCliSessionFactory`：发送 `screen-length 0 temporary` + brief + flow-stat，逐台回显并完整到提示符，`set flow-stat interval N` 与设备有效窗口一致（含 10/60/300 差异）、无 400GE 明细、全局众数 10；生产白名单拒绝近似/拼接命令 |
| app `MockSwitchFlowStatIntegrationTest` | 真实 mock fleet → 生产 `SshSwitchCliSessionFactory` → `SwitchPortCliParser` → `SwitchPortLoadViewBuilder`：每台配置窗口读取正确、每端口窗口=该机 N、全局众数 10、`windowStandard`（leaf-1/3、spine-2 为 true，其余 5 台 false）、unknown/缺行保持 null、128 条边/160 端口与 `READY` 视图 |

```bash
./gradlew --offline :mock-device:test :southbound:test :app:test
```

集成断言在真实 loopback SSH 上运行：8 台 mock 各自 127/8 地址（随机端口避免冲突）、
独立持久主机密钥；160 个端口中 158 个正常值、1 个未知（`leaf-1` `400GE1/0/24:2` 四列 null）、
1 个 brief 缺行（`leaf-2` `400GE1/0/23:1` 四列 null），全部提示符完整到达。
