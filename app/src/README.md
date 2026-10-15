# app — 启动层

装配核心五项并启动，**不含业务逻辑**（任何判据/设备域语义都属于插件与检查引擎）。

- 入口：`com.oecm.app.MainKt`
- 依赖：plugin-api / plugin-loader / host / session / southbound / southbound-model / mock-device
- 示例数据：**`mock-device` 的 `src/main/resources/scenarios/sample/`**（无设备演示用；
  app 侧只是按 classpath 路径读它，见 `SampleSet`）

详见 goal-V2.2.md §6.1 / §5.2。

---

## 怎么跑

```bash
cd <worktree>/app        # 或仓库根，加 :app 前缀

# 1) 常驻（默认命令）：装配 → 监听 plugins/ → 等退出信号（Ctrl-C 走 §6.3 的回收）
./gradlew --offline :app:run

# 2) 有限等待（演练/冒烟；到点即优雅关闭）
OECM_PLUGINS_DIR=$PWD/.run/plugins OECM_AUDIT_PATH=memory \
  ./gradlew --offline :app:run --args="serve --wait-millis=500"

# 3) 看插件与能力（插件没起来时，这是定位依赖问题的第一现场）
OECM_PLUGINS_DIR=$PWD/.run/plugins OECM_AUDIT_PATH=memory \
  ./gradlew --offline :app:run --args="plugins list"

# 3b) 插件运维三条命令（**Windows 上换版本的正解**：先卸再装，不必去覆盖被占用的文件）
JAR=../plugin-checkitem/build/libs/oecm-plugin-checkitem-0.1.0-P1.jar
OECM_PLUGINS_DIR=$PWD/.run/plugins ./gradlew --offline :app:run --args="plugins install $JAR"
OECM_PLUGINS_DIR=$PWD/.run/plugins ./gradlew --offline :app:run --args="plugins unload plugin-checkitem"
OECM_PLUGINS_DIR=$PWD/.run/plugins ./gradlew --offline :app:run --args="plugins reload plugin-checkitem $JAR"
#    重载不给 jar ⇒ 重读原路径：plugins reload plugin-checkitem

# 4) 看生效配置（含"待设备侧确认"的会话项；凭据永不打印）
OECM_PLUGINS_DIR=$PWD/.run/plugins ./gradlew --offline :app:run --args="config show"

# 5) demo：§1 插件热插拔证据（不需要设备/引擎）+ §2 无设备链路
#    5a) 先把插件 jar 放进插件目录（装配时自动装载）——这是 P2 的演示主路径
mkdir -p .run/plugins && cp ../checkitem/plugin-checkitem/build/libs/oecm-plugin-checkitem-*.jar .run/plugins/
OECM_PLUGINS_DIR=$PWD/.run/plugins OECM_AUDIT_PATH=$PWD/.run/audit.jsonl \
  ./gradlew --offline :app:run --args="plugins list"     # 期望：STARTED + 能力 check-item.input-power@1.0.0

#    5b) 或者不拷文件，用配置指一个 jar 路径让 demo 装载
OECM_PLUGINS_DIR=$PWD/.run/plugins OECM_AUDIT_PATH=$PWD/.run/audit.jsonl \
  OECM_DEMO_PLUGIN_JAR=$PWD/../checkitem/plugin-checkitem/build/libs/oecm-plugin-checkitem-0.1.0-P1.jar \
  ./gradlew --offline :app:run --args="demo"

# 6) 测试
./gradlew --offline :app:test --rerun-tasks
```

> ⚠️ **`:app:run` 的退出码**：app 自己的退出码会被 Gradle 转成构建失败（非 0 即 FAILED）。
> `demo` 在 mock-device / 真实传输层尚未落地时**故意**退出 3（见下），
> 所以那条命令现在会看到 `BUILD FAILED` —— 这是预期，不是回归。
> 想推进它，看 `DemoPipelineTest`（用 fake transport 跑同一条链路）。

### 退出码（接口，别改语义）

| 码 | 含义 | 下一步动作 |
|---|---|---|
| 0 | 正常（含 `help`） | 无需动作 |
| 1 | 装配失败（启动异常） | 看日志/配置 |
| 2 | 参数错 / 配置错（含 `plugins unload <不存在的 id>`、jar 不存在或不是 `.jar`） | **改命令行** |
| 3 | `demo` 的依赖尚未落地（mock-device / 真实传输层是 `TODO()` 接缝时的兜底） | 等接缝落地 |
| 4 | **插件操作被拒**：`Blocked`（有活着的依赖方，输出里列出是谁）或 `Rejected`（坏 jar / id 冲突，等不会好） | **改系统状态**：先卸依赖方 / 去修 jar |

⚠️ 2 与 4 的分界是刻意保留的：脚本据此能区分"重试到条件具备"（4；卸掉依赖方后重试有意义）与"改完再说"（2）。
`plugins install` 若装载登记成功但因缺依赖无法启动，也算 **4**（"装上了但没跑起来"对运维不是成功）。

### ⚠️ 这三条命令的**作用域**（务必先读）

它们作用于**本进程的加载器**。而 `:app:run --args="plugins install X"` 是**一次性进程**：
装完、报告、退出，插件状态随之消失——**正在服务的那台进程并没有被打到**
（两个进程之间目前没有任何通道）。所以真实的运维路径分两种：

| 目标 | 做法 |
|---|---|
| 让**运行中的服务**生效 | 把 jar 放进 `oecm.plugins.dir`（服务的目录监听会装载它）。这也是 Windows 上换版本唯一可行的做法：**新的用一个新文件名放进去**，不必覆盖那个被占用的旧文件；卸载同理——等"加载副本"改造落地后原文件可删，删了即卸载 |
| **本进程内**生效（控制台 / CI 诊断 / 未来接进程内命令通道） | 直接敲这三条命令 |

已上报 lead：要让命令对运行中的服务生效，需要一个设计决策（进程内命令通道，
或让 install 同时把 jar 落盘到插件目录）。app 模块不擅自选。

### 插件运维命令的输出

三条命令都按**结局**分别说话（不压成一句"成功/失败"）：

| 结局 | 输出要点 | 退出码 |
|---|---|---|
| `Ok` | 插件 id、最终状态、是否已推到稳态 | 0（`unload` 期望终态是"已卸载"，同样 0） |
| `Blocked` | 原因 + **列出阻塞它的依赖方**（区分"活着的阻塞方"与"仅作提示的未启动依赖方"）+ 下一步 | 4 |
| `Rejected` | 原因（id 冲突 / 坏 jar）+ 在册插件状态未变（继续服务） | 4 |
| `NotFound` | 明确说"没有这个目标" + **列出当前在册 id** 便于对照 | 2 |

## 配置

形态：`.properties` 扁平键值 + `OECM_*` 环境变量覆盖（环境变量优先）。
默认读工作目录下的 `app.properties`（存在才读），或用 `--config=<文件>` / `OECM_CONFIG` 指定。

| 键 | 环境变量 | 默认 | 说明 |
|---|---|---|---|
| `oecm.plugins.dir` | `OECM_PLUGINS_DIR` | `plugins` | 插件目录（会被监听，自动装/卸/重载） |
| `oecm.audit.path` | `OECM_AUDIT_PATH` | 内存 | 审计落盘路径；`memory`/`none` = 显式不落盘 |
| `oecm.scheduler.maxConcurrent` | `OECM_MAX_CONCURRENT` | 4 | **跨设备**并发上限（§9.6） |
| `oecm.scheduler.deviceCapacity` | `OECM_DEVICE_CAPACITY` | 1 | **每设备**容量（§6.4）。1 = 严格串行 |
| `oecm.session.hostKey.knownHosts` | `OECM_SESSION_HOSTKEY_KNOWN_HOSTS` | — | **插件会话（写通道）**的对端主机密钥锚（与 OpenSSH 一致，推荐）。⚠️ **不是设备的锚** |
| `oecm.session.hostKey.fingerprints` | `OECM_SESSION_HOSTKEY_FINGERPRINTS` | — | 同上，改用指纹白名单（`SHA256:…`，逗号分隔）。与上一个互斥 |
| `oecm.session.hostKey.tofu` | `OECM_SESSION_HOSTKEY_TOFU` | — | 同上，首次信任并落盘。与上面两个互斥 |
| `admission.segments` | `OECM_ADMISSION_SEGMENTS` | 空 | 允许纳管的 IP 段（CSV，如 `10.1.0.0/16`） |
| `admission.vendors.<厂商>.models` | — | 空 | 该厂商允许的型号（CSV） |
| `session.*` | — | session 模块默认 | 交给 `SessionConfigLoader` 解析（如 `session.idleTimeout=30m`） |
| `plugin.<插件 id>.<键>` | — | 空 | 插件配置（命名空间由 loader 的读侧隔离） |
| `oecm.demo.port` / `oecm.demo.username` / `oecm.demo.samplesDir` | `OECM_DEMO_*` | 0 / mockuser / 内置样本 | 仅 demo 用 |

⚠️ **对端身份校验（t12）**：真机路径**必须**配上面三个信任锚之一，否则 app **拒绝建连**并说明原因
（不会悄悄退回"不校验"）。§9.2 的最小权限账号与 §9.7 的纳管白名单都拦不住中间人——把口令交给谁，只能靠这项校验回答。
被拒绝时抛的是 `NetconfHostKeyException`（**独立异常类型**，不继承"连不上"）：消息里带对端指纹与
**可直接粘进 `known_hosts` 的一行**，照抄即可；处置是"停下核对"（按中间人处置），**不要重试**。
`demo` 走的是 mock 设备（临时主机密钥），故**显式**用 `InsecureAcceptAnyHostKey` 并在输出里标注
"本段演示未校验对端身份"——它只用于演示，不是 app 的默认。

⚠️ **两条安全默认值刻意"不友好"**：
- 白名单为空 ⇒ `denyAll`，**拒绝一切设备接入**（§9.7）。误配必须表现为"连不上"，而不是"全放行"。
- `deviceCapacity > 1` ⇒ 装配期**大声警告**：它放宽了 §6.4，而"读侧是否容忍并发"仍是未验证项（§11.3-C2）。

⚠️ **凭据不进配置文件、不进命令行**（§9.2）。任何看起来像凭据的键（`password`/`secret`/`token`/
`credential`/`private-key`…）都会让**启动失败**并指路正确做法。设备口令经
`OECM_DEVICE_<HOST>_USERNAME` / `_PASSWORD` 注入（HOST 中的 `. : -` 换成 `_` 并大写，
见 `CredentialStore.fromEnvironment`；该命名约定本身是 host 模块的**待确认项**）。

## 手工验收：`check run <设备> --mock`（八个已实现项跑全）

```bash
# 1) 八个插件 jar：主 jar(#3) + 每项一个的额外 jar(#1/#2/#4/#5/#6/#10/#11)
./gradlew --offline :plugin-checkitem:pluginJars
RUN=$PWD/app/build/checkrun && rm -rf $RUN && mkdir -p $RUN/plugins
cp ../plugin-checkitem/build/libs/*.jar ../plugin-checkitem/build/plugin-jars/*.jar $RUN/plugins/

# 2) app.properties（示例；判据用 app 自带的 checks-sample.yaml）
cat > $RUN/app.properties <<EOF
oecm.plugins.dir=$RUN/plugins
oecm.checks.config=$PWD/app/src/main/resources/checks-sample.yaml
admission.segments=127.0.0.0/8
admission.vendors.Huawei.models=TKP1OM256
devices.PORT1.host=127.0.0.1
devices.PORT1.vendor=Huawei
devices.PORT1.model=TKP1OM256
devices.PORT1.credential.env=PORT1
devices.PORT1.hostKey.tofu=$RUN/known-hosts
EOF

# 3) 凭据只从环境变量注入（§9.2；`credential.env=PORT1` ⇒ 键名用 PORT1）
OECM_DEVICE_PORT1_USERNAME=mockuser OECM_DEVICE_PORT1_PASSWORD=mockpass \
  ./gradlew --offline :app:run --args="--config=$RUN/app.properties check run PORT1 --mock"
```

⚠️ **环境变量键名由 `credential.env=<X>` 决定**（不是由 `devices.PORT1.host` 决定）：
键名 = `OECM_DEVICE_` + `<X>` 大写且 `. : -` 换 `_`。上面写 `credential.env=PORT1`
就要用 `OECM_DEVICE_PORT1_*`；写 `credential.env=127.0.0.1` 才用 `OECM_DEVICE_127_0_0_1_*`。
⚠️ 不要用 `credential.storeKey=<k>`：那条路走**进程内凭据库**（测试用它），命令行里库是空的
——会以退出码 5（`CREDENTIAL_UNAVAILABLE`）被拒接入。

**期望输出**（本仓实测）：`已跑 : 8  未跑：4`，退出码 **6**（跑完但有 FAIL 结论）。
未跑的四项必须如实分两类：`[7]`/`[12]` = `NO_IMPLEMENTATION`（待补齐实现），
`[8]`/`[9]` = `DISABLED_BY_CONFIG`（写路径默认关闭）。⚠️ Gradle 会把非 0 退出码转成
`BUILD FAILED` —— 退出码 6 是**正常完成**，不是回归。

### 报告尾部为什么有"本次判据来源"一节

引擎只在 **FAIL 行**里带 `expected`/`actual`，故**全部通过**的项看不出自己用的是哪条判据。
而 `checks-sample.yaml` 里恰好有一对最需要看的配置：检查项 4 与 6 读**同一个叶**
（`optical-port/state/output-power`）而判据方向**相反**（#4 空闲业务口 `== -60.0`；
#6 的 ST1-4 `!= -60.0`）。方向抄反会让**两份报告同时全反**且不报错，
故 `CriteriaView` 在报告之后逐项摊开 `metric / kind / 取值 / 范围 / cross_aware / …`：

```
[判据 4] 判据 kind=equals_when_idle value_dbm=-60.0；metric=…output-power.instant；范围=port_role=[BUSINESS]；cross_aware=true
[判据 6] 判据 kind=not_equals        value_dbm=-60.0；metric=…output-power.instant；范围=port_role=[ST1, ST2, ST3, ST4]
```

这一段**只呈现不解释**（语义在各检查项 README 与 §2 原文里，复述一遍必然分叉），
也**不重复实现配置校验**（那是插件的事，§14.4）。未跑的项不列：它们永远不会读配置。

### 报告文本是**纯文本**（含 CLI 与 `GET /api/inspection-report`）

`check run` 的终端输出与只读 HTTP 面的响应体里，那些说明文字（`detail` / 处置口径 /
notRun 的 `meaning`·`owner`）都是**纯文本**，不含 markdown 记号。契约在 engine 的
`DisplayText`（含"要强调怎么办"：靠**状态**与**字段**，不靠 `**`）。

守卫：`DisplayTextContractTest` 按**用户实际拿到的产物**断言——`check run`（进程内 mock）、
`check run`（独立假设备的 `real-field` 场景，284 个光口）、以及
`/api/inspection-report` 的**整个响应体**；引擎与插件侧各有自己的单元守卫。
⚠️ 本仓**别的模块**也把记号写进过运维可见的文本（已上报，不在本笔写范围内）——
故守卫只覆盖 engine / plugin-checkitem / app 三个产出方。

### 插件声明接进 `check run`：配置键 + 判据 kind（一条通路，两个声明）

`check run` 用**同一批在册检查项**取两份声明并一起交给配置层：

```kotlin
val declaredKeys  = ChecksConfigYaml.declaredKeysOf(available.values)   // §14.4 未知键警告
val declaredKinds = ChecksConfigYaml.declaredKindsOf(available.values)  // §14.4-2 词汇表放行
ChecksConfigYaml.parseFile(checksPath, declaredPluginKeys = declaredKeys, declaredPluginKinds = declaredKinds)
```

⚠️ **为什么必须一条通路**：两条通路必然分叉，而分叉的症状是"某一份声明没生效"——
表现是**合法配置被误拒**（插件装了却用不了）或**笔误被误放**（检查项根本不判它）。
⚠️ 曾经的状态：`declaredKeysOf` 有了（t26）、`ruleKinds` 没有 ⇒ `checks-sample.yaml` 里
#3/#11 的新 kind 在启动期被 §14.4-2 拒掉（退出码 2）。**现已接通**，示例配置可以直接用
插件扩展的 kind。

### 观测值（OBSERVED）在报告里怎么读

§13.4 的 `CheckStatus` 有一个**不是结论**的取值：`OBSERVED`（观测值）。
它用于"本项对对象做了观测并如实记下，但**未据此判故障**"——检查项 11「光口使用」的缺省口径
就是它（见上）。

报告里它被刻意与结论分开：
- 计数行里它是独立的 `OBSERVED=n`，**不混进** `PASS`/`FAIL`；
- 逐条打印用**中性**标记 `· OBSERVED <口>：USED|UNUSED`（**不用** ✓，会被读成通过；**不用** ✗，会被读成故障）；
- 报告有一节「状态口径」逐条说明每个状态怎么读，并在结论行提醒"另有 N 条观测值，它们不是结论"。

⚠️ 读报告的人最容易犯的错是把 `OBSERVED` 当成"通过"或"跳过"：
它不是 PASS（本项没判），也不是 `SKIPPED_*`（那表示"没评估"，而本项评估了）。
它出现在**已跑**的项里，与 `notRun` 无关。

### 示例数据的边界（与 `checks-sample.yaml` 配套）

样本文本里凡是"数字"都有出处，**没有为了好跑而编造设备形态**：

| 样本内容 | 出处 |
|---|---|
| 业务口 PORT-1-1-255 / 256（input/output 均 -60.0） | §4.5"TWO_WAY 跨端口（255 → 256），两口均无外光" + §4.1（256 的 input-power=-60.0） |
| ST2/3/4 的 `laser-bias-current` = 2.7 / 7.3 / 8.1 mA 与 output-power | §1.3"哨兵光源 ST1..ST4：有 transceiver*laser-bias-current（5.3/2.7/7.3/8.1 mA）+ output-power（3.5~6.1 dBm），无 input" |
| ST2/3/4 **没有** temperature、255/256 **没有** link-state/衰耗 | 文档未给出这些口的值 → **故意留空**（编一个值会被后来的人当成实测数据） |
| 板卡 oper-status 只有 `ACTIVE` | §11.2-B2 里唯一观测到的取值（故 #2 只有 PASS，这是真机事实的边界） |

⚠️ 检查项 11 的**数据源已从 `links` 改为 `topologies`**（维护侧裁决）："已使用/已布纤"
的正确语义是**布纤登记成员**；以 links 判会让极性选择的爆炸半径失真 126 倍。
⚠️ 检查项 11 的口径（曾作为 **DOC-EXCHANGE R15** 上报）**已裁决**：
§2-11 只说"在任一 link 的 src 或 dst 中即视为已使用"，未说"不在任何 link 中"判什么。
用户裁决 = **只检查已在用的口**；真·空口逐条 **`SKIPPED_UNUSED`**
（范围跳过；**可见**：计数行会显示有多少口没被检查）。
★ 它与 `SKIPPED_ROLE`（按**角色**跳过）分开，是为了让运维的**筛选**有意义（t52）。
在范围内的口**缺省仅报告观测值**（不据此判故障）。
故示例配置里**不写** `when_unused`（缺省 `skip`）；另有 `observe`（空口也报观测，旧缺省）与
`fail`（空口 ⇒ FAIL，严格口径）两个显式取值——**三个取值都保留**：删键会让既有配置在启动期被拒。

★★ **用户后续裁决（本笔）——本项只按自己的数据源判**：原话「现在所有关于织构的问题，
即，可能存在的配置态与物理态不同步，我们不应关心，而是只按照对应巡检项的数据来源采集
数据后直接工作。」⇒ "已在用" = **在布纤登记（`topologies`）中**，就这一条；
`links`（交叉）与 `components`（组件树）**不再参与本项的判定**（连"观测维度"也不是）。
于是取值只剩两个：`IN_REGISTRY`（在登记里，缺省落 `OBSERVED`）/
`NOT_IN_REGISTRY`（不在登记里，按 `when_unused` 口径处置）。
⚠️ **被删掉的信号（如实记）**：旧口径下"有交叉但无登记"（`UNPATCHED_BUT_CROSSED`）
被当作"最像真故障的信号"保留在范围内；现在它**不再是可表述的形态** ——
没有登记就是"未使用"。这与 R15/R21 当初的理由相反，是**用户明确改的口径**，不是实现漏做。
⚠️ 同理，`PATCHED_NOT_IN_COMPONENTS`（登记里有、组件树里没有）也不再由本项表达：
那属于**本次取数完整性**，由既有的 `missingPaths` 机制承担。

### 本轮变异验证（改坏 → 完整 `:app:test` 必须变红 → `git checkout` 还原）

| # | 变异 | 变红的用例 |
|---|---|---|
| M1 | 示例配置删掉 #4 的配置节 | 3 条（闸门拒绝整轮 ⇒ 端到端全红）★闸门有效 |
| M2 | #6 的 kind 抄成 #4 的 `equals_when_idle` | 2 条 ★方向防线 |
| M3 | #6 打开 `cross_aware` | 2 条 ★方向防线 |
| M4 | #5 给 `greater_than_zero` 加 `value_dbm` | 3 条 |
| M5 | #11 缺 `when_unused` | 2 条 ★（当时该键必填；现已降级为可选，缺省 `skip`） |
| M6 | #11 极性由 `skip` 改成 `fail` | 1 条（报告里 `when_unused` 可见） |
| M7 | 判据来源不打印 `metric` | 1 条（#4/#6"同一个叶"的对照消失） |
| M8 | 样本删掉 255/256 | 1 条（#11 变成"没有任何口在使用"） |
| M9 | 样本删掉 ST2-4 | 1 条（#5/#6 各自只剩 1 条结论） |
| M10 | `check run` 不输出判据来源小节 | 1 条（接线断掉） |

⚠️ 上表是**当时那一轮**的记录：那时检查项 11 的口径还是"`when_unused` 必填
（缺了就拒绝运行）"。该口径已被裁决取代（见上文"观测值在报告里怎么读"与 DOC-EXCHANGE R15）：
**缺省仅报告观测值**，`when_unused` 降级为可选；再往后（t44）用户裁决了**范围**：
**只检查已在用的口**（缺省 `when_unused: skip`）。保留这张表是因为
"旧口径下这些变异确实被抓住了"这件事仍是证据；但不要照着它去写配置。

结论：10 个变异全部被捕获，没有一个逃逸。驱动器是临时脚本（跑完即删），
还原一律 `git checkout --` 并逐个校验工作区干净。

### 本轮变异验证（t30：`topologies` 取不到**不得降级成空表**）

> 这一组打的不是"算错"，而是**最隐蔽的那个失败形态**：取不到拓扑时不当作"没查成"，
> 而当作"设备没有布纤登记" ⇒ 每个口都"不在拓扑中" ⇒ 期望无光 ⇒ **126 条误报原样重现**，
> 且报告看起来完全正常（"设备没有布纤登记"本身还是个**正常态**）。
> 驱动器 `tools/mutate.py`，判据读**测试结果 XML**（不做文本匹配），跑完自动还原。

| # | 变异 | 变红的用例 |
|---|---|---|
| M9b | 引擎取数失败时 `TOPOLOGIES` 步不再抛异常，改为拿一份**非法**空回复去解析 | **2 条**：`NetconfSnapshotLoaderTest`「topologies 取不到 → SnapshotUnavailableException(step=TOPOLOGIES)」＋ `CheckRunTest` 新增的「★★★ t30 的陷阱…退出码 7」 |
| M9c | 同一步改为返回**合法但空**的回复（**静默**降级成空表——正是 126 误报那个形状） | **同上 2 条**；app 那条的失败信息就是"取不到拓扑 ⇒ 无法产出结论（退出码 7），不是 6" ⇒ 也就是"报告照样被产出了" |
| M9d | 只把 app 处置提示里的**陷阱那句**删掉（**仍退 7、仍不产出报告**） | **1 条**：只有新增的 app 边界用例（它钉的是"用户看到的那句话"） |

★ 结论：**引擎那一层原本就够**（M9b/M9c 都被它抓住）；但 **app 边界此前是空的**——
既没有用例断言"用户看到的是**拒绝**，而不是一份看起来正常的报告"，
也没有用例钉住陷阱提示的措辞。M9d 证明补上这一层**不是重复**：
它是**唯一**抓住"把危险说明悄悄删掉"的断言。
（此前两处退出码 7 的用例都不在 `TOPOLOGIES` 步上：`DisplayTextContractTest` 走的是
**主机密钥**拒绝路径；`ServeCheckTest` 构造的是 `CrossLinksUnavailableException`。）

### 配置层为什么能区分"合法键"与"笔误"（插件声明）

`check run` 输出里的 `[判据配置] 警告：… 含本层不认识的键 …` 是**发现配置笔误**的唯一防线。
它成立的前提是：宿主知道**每个检查项会读哪些键**——那件事宿主不可能靠人工维护一张表搞定
（漏一个 ⇒ 合法键被报成笔误；多一个 ⇒ 拼错的键检测不到，报告全绿但没查）。

故机制是**插件自己声明**（`CheckItem.configKeys`，路径相对 check 节，如 `rule.when_unused`），
`check run` 在**解析配置之前**先从在册插件收集声明：

```kotlin
val available = runtime.loader.registry.snapshot().mapNotNull { it.provider as? CheckItem }.associateBy { it.id }
ChecksConfigYaml.parseFile(checksPath, declaredPluginKeys = ChecksConfigYaml.declaredKeysOf(available.values))
```

⚠️ **顺序是有理由的，不是风格**：先解析配置、后解析插件时，声明传不进去，配置层只能退回
**过渡兜底集**（只有 `role_rules` / `not_applicable_ports`），于是 `board_expectations` /
`properties` / `rule.when_unused` 被当作笔误报出来（实测三条假警报就是这么来的——
host 层早已修好、host 的测试全绿，而命令的输出全错）。
⚠️ 插件**未启动/未提供**时声明集为空 ⇒ 退回兜底集，行为与接线前**完全一致**；此时会额外打一行
`提示：… 是靠过渡兜底集识别的`——它是"某个在册插件忘了声明"的唯一运行时信号，
也是"兜底集何时可以删"的判据（`passedThroughByFallback` 为空即可删）。

键分三类（宿主解释的 / 插件声明的 / 未知的），与 §14.4 的校验口径见
`host/src/main/kotlin/com/oecm/host/config/ChecksConfigYaml.kt` 的文件头。

## 插件怎么放

把带 `META-INF/services/com.oecm.plugin.Plugin` 的插件 jar 放进 `oecm.plugins.dir`，
启动时自动装载，运行中放入会被目录监听自动装载（`plugin-checkitem` 子项目产出的 jar 即是）。

`plugins list` 的每一行是 `STATE  ID  REASON`：
`BLOCKED` = 等依赖（可自愈，原因写明缺哪个能力），`DISABLED` = 要人工修（spiVersion 不兼容 / 坏 jar）。

## demo 模式：两段，各自独立可跑

### §1 插件热插拔证据（P2 的演示目标；不需要设备、不需要引擎）

```
插件 jar（plugins/ 目录，或 oecm.demo.pluginJar 指定）
   ↓ PluginLoader.install → reconcile（加载 → 依赖校验 → onLoad → onStart）
状态走到 STARTED  +  能力注册表出现 check-item.input-power@1.0.0  +  审计落 check-item.start
   ↓ 关闭时：onStop → onStop 审计 check-item.stop → 回收受管资源（必须归零）
```

`demo` 的 §1 段与 `plugins list` 打印的就是这条证据（P2 验收用）。

### §2 设备无关链路（§5.1 的收官；需要 mock 设备 + 真实传输层）

```
进程内 mock 设备（MINA SSHD 服务端，见 mock-device）
   ↓ 真实 NetconfSshTransport（SSH + RFC6242 chunked framing）
三次 RPC：components / links / alarms   ← §2：三者不在同一子树
   ↓ NetconfXmlParserImpl（单位归一化在解析层完成，§1.4-6）
DeviceSnapshot（§13.2 / §15）→ 可读报告（组件/光口/交叉/告警/缺叶）
```

### ⚠️ demo **不**执行检查项（`CheckItem.run`）

"跑出检查结果"需要**检查引擎**（§11：P3 纳管 + 12 项检查引擎），它负责按 §15 构造
`CheckContext` 并注入快照与判据配置。而 `CheckConfigView` 目前只有接口定义、没有提供方
（归属与接线已列入 DOC-EXCHANGE R11）。故本进程**不**自造一个 CheckContext 去凑"能跑出结果"的样子——
那只会用替身掩盖"引擎尚不存在"的事实，且必然返工。若有人觉得"得有个东西把快照喂给插件"：
那正是引擎该做的事，请报 lead。

⚠️ mock-device 与 `NetconfSshTransport` 当前是 `TODO()` 体：本模块**按冻结签名装配**，
依赖落地后 §2 自然打通，`demo` 不需要改一行。`DemoCommand` 会说明"卡在哪一段"并以 3 退出
（此时 §1 证据照常打印）。

## 设计约束（写给改这里的人）

1. **不做业务**：这里出现判据就是放错了层。发现"只能在 app 做"的事，报 lead——它通常该在 host/session。
2. **装配顺序由依赖方向决定**：host → session → loader → 插件；关闭顺序反向（§6.3）。
3. **可注入点集中在 `AssemblyOverrides`**：生产装配不传任何覆盖，这一点应当一眼可见。
4. **接缝缺口写在代码注释里**（`Adapters.kt`）：三条（`NetconfSession` 无实现、
   `SessionProvider` 不带 pluginId、`WriteSubject.Plugin.jobId` 可空 vs `Subject.Plugin` 必填）；
   补上之后这些适配器应当退化成一行转发。

## `serve --check=<设备id>`：常驻进程怎么拿到报告

`t32` 的只读 HTTP 面（`GET /api/inspection-report`）读的是**进程内内存**里的最近一次报告
（`ReportHub`）。而 `check run` 打印完就退出、`serve` 从不跑巡检 —— 于是**运维面板永远是
`NO_REPORT`**（`t33` 定位的缺口；它当时是用"把 stdout 用管道停住"的验收夹具才留住那份报告的，
那不是运维手段）。

修法是最小的一个：给常驻那条命令加一个可选的启动时跑一次。

```
oecm serve [--check=<设备id>] [--mock] [--wait-millis=N]
```

- 给了 `--check` ⇒ 启动后先跑一次该设备的巡检，报告进 `ReportHub`，**再进入常驻**；
- 不给 ⇒ 行为与从前**完全一致**（不跑巡检、不碰设备）；
- **没能产出报告**（档案缺 / 准入被拒 / 配置错 / 取不到快照）⇒ 退出码**沿用 `check run` 的既有约定**
  （2 / 5 / 7），并明确说"不会带着空面板常驻"；
- ⚠️ **报告有 FAIL ⇒ 不退出**：FAIL 是**业务结论**（面板照样显示），而"服务该不该跑"是另一件事。
  `check run` 那边 6 是**终态**；同一条退出码在常驻命令里语义不同是刻意的 ——
  把业务结论当启动失败，等于设备一有问题服务就挂，而那正是最需要看面板的时候。

### 留待后续（**别把 `serve --check` 当成调度**）

- **周期巡检**（§15 的 `interval` + 既有 `JobScheduler`）**尚未实现**：
  `--check` 只跑**一次**，常驻期间报告**不会自动刷新**。需要周期巡检时重启进程。
  真要做调度，要单独设计（间隔来源、与 `interval` 的关系、失败重试、与设备队列容量的配合）。
- **HTTP 触发巡检**：**刻意不做**。`t32` 保证过"任何请求下会话工厂调用数恒为 0"——
  那是"HTTP 面**不替你触发设备访问**"的保证（否则任何持令牌者都能让设备被巡检）。
  要放开它必须先有审批链（用户已裁定"Agent 可写但每次单次审批"）。

## ★ `tools/` 下的 JS 是 `:app:test` 的输入（t59：这里曾经给出假绿）

本模块的测试里有**三张扫描网**读的是"仓库里的非 Kotlin 文件"：

| 网 | 读什么 |
|---|---|
| `StatusConsumerNetTest` 的 **N2/N3** | `tools/dsh-spike-plugin/src/client.js`：面板 `STATUS_STYLE` 必须覆盖 `CheckStatus.entries` 每一个；「跳过族」合计不得漏 |
| `MarkerWhitelistScanTest`、`StatusConsumerNetTest`(N5/N6)、`PropertiesPathLintTest` | 走 `TrackedSources`：`git ls-files` 列出**本仓库跟踪的**文件，再**逐份读内容**判断 |

而 Gradle 默认只把 `.kt` 与 classpath 当输入 ⇒ **只改 JS（不动任何 Kotlin）** 时：

```
$ ./gradlew :app:test            # 不带 --rerun-tasks
> Task :app:test UP-TO-DATE      # ← ★ 假绿：网没跑，却报 BUILD SUCCESSFUL
```

⚠️ **CI 上更隐蔽**：构建缓存会把上一次的 PASS 直接还回来（`FROM-CACHE`），
而"同一个提交、JS 变了、Kotlin 没变"正是缓存认为可以复用的情形。
⇒ 结论：那张网在**"只改 JS"这个正是它要防的场景**下，恰恰不会生效。

**修法**（`app/build.gradle.kts`，`:app:test` 专属）：把"测试真读的文件"声明成输入 ——
`inputs.file(tools/dsh-spike-plugin/src/client.js)` + `inputs.files(git ls-files 的跟踪清单)`
+ 两个通过系统属性喂给测试的**插件 jar**。

⚠️ **为什么是"跟踪清单"而不是几条路径**：那三张网读的是**清单里的每一个文件**，
"声明少了等于没修"（改别的 JS、或改一个 `.kt` 让 N6 的消费者清单变化时，网照样不会跑）。
清单是**读什么就声明什么**，且**不复制规则**（规则写两份必然分叉）。
⚠️ **不要**改成 `inputs.dir("tools")`：目录级输入会把 `node_modules`、构建产物一起卷进来，
于是"无关改动触发重跑"，增量能力被废掉。
⚠️ **改动本网读取的 JS 后，必须 `--rerun-tasks`** —— 除非上面的 inputs 声明还在
（它若被删掉，`:app:test` 会重新变成 UP-TO-DATE，而 `TestInputsNetTest` 会红着提醒你）。
