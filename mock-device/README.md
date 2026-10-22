# mock-device — 模拟 NETCONF 设备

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
./gradlew --offline :mock-device:test        # 117 例
./gradlew --offline :app:test                # 121 例（含 serve --check 的独立设备验收）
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
