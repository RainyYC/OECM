# app — 启动层

装配核心五项并启动，**不含业务逻辑**（任何判据/设备域语义都属于插件与检查引擎）。

- 入口：`com.nmlite.app.MainKt`
- 依赖：plugin-api / plugin-loader / host / session / southbound / southbound-model / mock-device
- 示例数据：`src/main/resources/samples/`（无设备演示用）

详见 goal-V2.2.md §6.1 / §5.2。

---

## 怎么跑

```bash
cd <worktree>/app        # 或仓库根，加 :app 前缀

# 1) 常驻（默认命令）：装配 → 监听 plugins/ → 等退出信号（Ctrl-C 走 §6.3 的回收）
./gradlew --offline :app:run

# 2) 有限等待（演练/冒烟；到点即优雅关闭）
NMLITE_PLUGINS_DIR=$PWD/.run/plugins NMLITE_AUDIT_PATH=memory \
  ./gradlew --offline :app:run --args="serve --wait-millis=500"

# 3) 看插件与能力（插件没起来时，这是定位依赖问题的第一现场）
NMLITE_PLUGINS_DIR=$PWD/.run/plugins NMLITE_AUDIT_PATH=memory \
  ./gradlew --offline :app:run --args="plugins list"

# 3b) 插件运维三条命令（**Windows 上换版本的正解**：先卸再装，不必去覆盖被占用的文件）
JAR=../plugin-checkitem/build/libs/nmlite-plugin-checkitem-0.1.0-P1.jar
NMLITE_PLUGINS_DIR=$PWD/.run/plugins ./gradlew --offline :app:run --args="plugins install $JAR"
NMLITE_PLUGINS_DIR=$PWD/.run/plugins ./gradlew --offline :app:run --args="plugins unload plugin-checkitem"
NMLITE_PLUGINS_DIR=$PWD/.run/plugins ./gradlew --offline :app:run --args="plugins reload plugin-checkitem $JAR"
#    重载不给 jar ⇒ 重读原路径：plugins reload plugin-checkitem

# 4) 看生效配置（含"待设备侧确认"的会话项；凭据永不打印）
NMLITE_PLUGINS_DIR=$PWD/.run/plugins ./gradlew --offline :app:run --args="config show"

# 5) demo：§1 插件热插拔证据（不需要设备/引擎）+ §2 无设备链路
#    5a) 先把插件 jar 放进插件目录（装配时自动装载）——这是 P2 的演示主路径
mkdir -p .run/plugins && cp ../checkitem/plugin-checkitem/build/libs/nmlite-plugin-checkitem-*.jar .run/plugins/
NMLITE_PLUGINS_DIR=$PWD/.run/plugins NMLITE_AUDIT_PATH=$PWD/.run/audit.jsonl \
  ./gradlew --offline :app:run --args="plugins list"     # 期望：STARTED + 能力 check-item.input-power@1.0.0

#    5b) 或者不拷文件，用配置指一个 jar 路径让 demo 装载
NMLITE_PLUGINS_DIR=$PWD/.run/plugins NMLITE_AUDIT_PATH=$PWD/.run/audit.jsonl \
  NMLITE_DEMO_PLUGIN_JAR=$PWD/../checkitem/plugin-checkitem/build/libs/nmlite-plugin-checkitem-0.1.0-P1.jar \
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
| 让**运行中的服务**生效 | 把 jar 放进 `nmlite.plugins.dir`（服务的目录监听会装载它）。这也是 Windows 上换版本唯一可行的做法：**新的用一个新文件名放进去**，不必覆盖那个被占用的旧文件；卸载同理——等"加载副本"改造落地后原文件可删，删了即卸载 |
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

形态：`.properties` 扁平键值 + `NMLITE_*` 环境变量覆盖（环境变量优先）。
默认读工作目录下的 `app.properties`（存在才读），或用 `--config=<文件>` / `NMLITE_CONFIG` 指定。

| 键 | 环境变量 | 默认 | 说明 |
|---|---|---|---|
| `nmlite.plugins.dir` | `NMLITE_PLUGINS_DIR` | `plugins` | 插件目录（会被监听，自动装/卸/重载） |
| `nmlite.audit.path` | `NMLITE_AUDIT_PATH` | 内存 | 审计落盘路径；`memory`/`none` = 显式不落盘 |
| `nmlite.scheduler.maxConcurrent` | `NMLITE_MAX_CONCURRENT` | 4 | **跨设备**并发上限（§9.6） |
| `nmlite.scheduler.deviceCapacity` | `NMLITE_DEVICE_CAPACITY` | 1 | **每设备**容量（§6.4）。1 = 严格串行 |
| `nmlite.device.hostKey.knownHosts` | `NMLITE_HOSTKEY_KNOWN_HOSTS` | **必配** | 真机路径的对端主机密钥信任锚（t12，fail-closed）。与 OpenSSH 一致，推荐 |
| `nmlite.device.hostKey.fingerprints` | `NMLITE_HOSTKEY_FINGERPRINTS` | — | 改用指纹白名单（`SHA256:…`，逗号分隔）。与上一个互斥 |
| `nmlite.device.hostKey.tofu` | `NMLITE_HOSTKEY_TOFU` | — | 首次信任并**落盘**（适合首次纳管）。与上面两个互斥 |
| `admission.segments` | `NMLITE_ADMISSION_SEGMENTS` | 空 | 允许纳管的 IP 段（CSV，如 `10.1.0.0/16`） |
| `admission.vendors.<厂商>.models` | — | 空 | 该厂商允许的型号（CSV） |
| `session.*` | — | session 模块默认 | 交给 `SessionConfigLoader` 解析（如 `session.idleTimeout=30m`） |
| `plugin.<插件 id>.<键>` | — | 空 | 插件配置（命名空间由 loader 的读侧隔离） |
| `nmlite.demo.port` / `nmlite.demo.username` / `nmlite.demo.samplesDir` | `NMLITE_DEMO_*` | 0 / mockuser / 内置样本 | 仅 demo 用 |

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
`NMLITE_DEVICE_<HOST>_USERNAME` / `_PASSWORD` 注入（HOST 中的 `. : -` 换成 `_` 并大写，
见 `CredentialStore.fromEnvironment`；该命名约定本身是 host 模块的**待确认项**）。

## 插件怎么放

把带 `META-INF/services/com.nmlite.plugin.Plugin` 的插件 jar 放进 `nmlite.plugins.dir`，
启动时自动装载，运行中放入会被目录监听自动装载（`plugin-checkitem` 子项目产出的 jar 即是）。

`plugins list` 的每一行是 `STATE  ID  REASON`：
`BLOCKED` = 等依赖（可自愈，原因写明缺哪个能力），`DISABLED` = 要人工修（spiVersion 不兼容 / 坏 jar）。

## demo 模式：两段，各自独立可跑

### §1 插件热插拔证据（P2 的演示目标；不需要设备、不需要引擎）

```
插件 jar（plugins/ 目录，或 nmlite.demo.pluginJar 指定）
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
