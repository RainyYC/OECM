# host 模块交接说明（task-5）

> 交接人：host（实现成员）  ·  工作树：`/home/rainy/NMLite/.worktrees/host`  ·  分支：`p2-host`
> 交接时刻的 HEAD：`20ad88e`  ·  基线：`4529bb2`（lead 提交的模块骨架）
> 本文件**未提交**，按 lead 要求留在磁盘上。

---

## 0. ⚠️ 先读这一节：提交历史被改写过一次

我在第 4 笔提交后做了一次 `git reset --soft HEAD~1`（原因见 §6-踩坑 4），
**那次提交的代码现在不在历史里**。接手者若只看 `git log` 会以为配置层没做。
真实状态如下（已用 `git reflog` 核对，不是凭记忆）：

| 提交 | 状态 | 内容 |
|---|---|---|
| `99c89a6` | **已从历史移除**（soft reset 掉），但**代码以未跟踪文件形式完整留在磁盘上** | 配置校验 + 命名空间隔离（含 350 行测试） |
| `20ad88e` | 在历史里（当前 HEAD） | 凭据与脱敏 |
| `21547f9` | 在历史里 | 审计主体化 |
| `d866654` | 在历史里 | 审计落盘层 |
| `4529bb2` | 在历史里（lead 的） | P2 模块骨架 + settings 注册 |

**为什么代码没丢**：我做的是 `--soft` reset（只移动 HEAD，不动工作区与索引），
随后又执行了一次 `git reset`（不带参数，只清索引）——两步都不删除文件。
`99c89a6` 的改动现在表现为 4 个 untracked 目录（见 §2），内容完整。
`git reflog` 里 `99c89a6` 仍可恢复：`git merge 99c89a6` 或 `git cherry-pick 99c89a6`
（但它没进任何分支，会随 reflog 过期而变得不可达，**尽快处理**）。

**接手者第一步建议**：直接 `git add host/src && git commit` 把 §2 的未跟踪文件收进历史，
不要依赖 reflog。

---

## 1. 已完成且已提交（3 笔，均在本分支历史中）

### `d866654` — feat(host): 审计落盘层——append-only 三层保证 + 哈希链 + 尾部锚点（§9.1）
894 行（`AuditRecord.kt` / `AuditLog.kt` / `AuditCodec.kt`）。
做了什么：append-only 的三层保证（类型层无修改入口 / 数据层 APPEND-only 打开选项 /
证据层哈希链 + 尾部锚点）、并发安全的单锁追加、JSON Lines 编解码、篡改检测、重启接续。

### `21547f9` — feat(host): 审计主体化——who 泛化为 Subject，补上 §9.1 的设计缺口
657 行（`Subject.kt` / `CoreAuditSink.kt` / `AuditTest.kt` 427 行测试）。
做了什么：把 §9.1 的 who 从"人"泛化为 `Subject.User / Plugin / System`；
`Actor`（subject + sessionId + rpcMessageId）用 `init` 强制"会话与 message-id 同进同出"；
插件的 `AuditSink` 实现（who 由核心补全，插件无法伪造）；16 条测试。

### `20ad88e` — feat(host): 凭据与脱敏——脱敏收口在日志框架层，并钉住"不递刀≠安全边界"（§9.2）
953 行（`Redactor.kt` / `Logging.kt` / `CredentialStore.kt` / `SecurityTest.kt`）。
做了什么：`Logs`/`Log` 作为唯一日志收口点（后端 `LogBackend` 是 internal，
插件接不出第二条出口）、三种脱敏机制（按值/按键名/按形态）、
`SanitizedThrowable` 覆盖全部三个 `printStackTrace` 重载并逐环脱敏、
`Secret`（CharArray + zeroize，toString=REDACTED）、凭据只从环境变量或凭据库回调注入。

---

## 2. 已完成但**未提交**（4 个 untracked 目录，共 1447 行）

**全部能编译**（`./gradlew --offline :host:test` 绿，见 §3；`host/build/classes/` 下
有 `JobScheduler*.class` / `DeviceWhitelist*.class` 等产物，可自证已参与编译）。

| 文件 | 行数 | 状态 |
|---|---|---|
| `host/src/main/kotlin/com/nmlite/host/config/ChecksConfigValidator.kt` | 300 | 已实现，21 条测试已通过 |
| `host/src/main/kotlin/com/nmlite/host/config/PluginConfigRegistry.kt` | 96 | 已实现，测试已通过 |
| `host/src/test/kotlin/com/nmlite/host/config/ConfigValidationTest.kt` | 350 | 已实现，已通过 |
| `host/src/main/kotlin/com/nmlite/host/schedule/JobScheduler.kt` | 434 | 已实现，**能编译，但零测试** |
| `host/src/main/kotlin/com/nmlite/host/whitelist/DeviceWhitelist.kt` | 267 | 已实现，**能编译，但零测试** |

> ⚠️ `JobScheduler.kt` / `DeviceWhitelist.kt` 是**未验证**代码。
> 它们编译通过不等于行为正确——本项目的纪律是"变异验证过的断言才算覆盖"，
> 这两个文件连一行测试都没有。**不要因为"编译过了"就当它们是可信的**。

---

## 3. 当前构建与测试状态（真实输出，非记忆）

命令：`cd /home/rainy/NMLite/.worktrees/host && ./gradlew --offline :host:test --rerun-tasks`

```
BUILD SUCCESSFUL in 27s
8 actionable tasks: 8 executed
```

从输出中逐行统计：

```
PASSED 行数：52
FAILED 行数：0
```

分布（按测试类）：

| 测试类 | 用例数 | 结果 |
|---|---|---|
| `AuditTest`（§9.1） | 16 | 全通过 |
| `SecurityTest`（§9.2） | 15 | 全通过 |
| `ConfigValidationTest`（§14.4 + §9.3） | 21 | 全通过 |
| **合计** | **52** | **0 失败** |

> 说明：Gradle 未打印 "N tests completed" 汇总行（因为无失败时它不打印），
> 上表是按输出里的 `PASSED` 行逐条统计的。
> 本次运行用了 `--rerun-tasks` 强制重跑，不是拿缓存结果冒充。

**构建环境备注**：本机 `~/.gradle` 只读，必须走 `./gradlew`（它会把
`GRADLE_USER_HOME` 重定向到工作区内）。多 worktree 共享缓存 → **同一时刻只允许一人构建**，
锁冲突等 30 秒重试，**不要** `./gradlew --stop`。

---

## 4. 未完成（对照 task-5 五项逐条）

| # | task-5 要求 | 状态 | 缺口 |
|---|---|---|---|
| 1 | **审计（§9.1）** | ✅ 基本完成 | 缺"审计落盘路径的端到端装配"（`FileAuditLog` + `CoreAuditSink` 的组合未接进任何启动流程，本阶段无启动器，尚可） |
| 2 | **凭据（§9.2）** | ✅ 基本完成 | ① `fromEnvironment` 的**命名约定未测**（见 §6-踩坑 3）② 与真实会话层的对接未做（P3 才有会话）③ 凭据库回调的真实实现（Vault 等）未接 |
| 3 | **配置（§9.3 + §14.4）** | ⚠️ 仅校验，**缺 YAML 解析** | 校验器已完成且测试通过；但**没有 YAML→`ChecksConfig` 的解析器**，所以"读配置文件"这条端到端链没通。见 §5-优先级 1 |
| 4 | **纳管白名单（§9.7）** | ⚠️ 已实现，**零测试** | 代码在（`DeviceWhitelist.kt` 267 行），但没有任何测试证明"超范围拒绝"真的生效 |
| 5 | **调度（§6.4）** | ⚠️ 已实现，**零测试** | 代码在（`JobScheduler.kt` 434 行）。§6.4 的核心要求"并发提交同设备任务必须观察到不排队重叠"**完全没测**——这是本任务最要紧的一条验收，**目前没有任何证据** |

另外未做：`task-5` 提到的"§14.4-7 每条配置变更落审计"（`CoreAuditSink` 已提供原语，
但 apply 路径未接）；`host/build.gradle.kts` 未改动（沿用 lead 的版本，够用）。

---

## 5. 后续计划（按优先级，含理由）

1. **给 `JobScheduler` 补测试，重点是"单设备严格串行"** —— 这是 §6.4 的核心、
   也是 task-5 验收里唯一"必须真测"的一条。理由：`21001899` 是**设备侧硬约束**
   （同轮并发操作同一 OXC 会被设备拒绝），即正确性问题而非性能问题。
   要求的测法：并发提交 N 个同设备任务，**记录每个任务的实际执行区间**，
   断言区间两两不重叠（不是断言"最终都成功"——那在串行与并发下都通过，是恒真断言）。
   另需补：跨设备确实并行、有界并发上限生效、单设备失败不影响其它设备、
   取消（排队中/执行中两种）、状态机非法迁移被拒。
2. **给 `DeviceWhitelist` 补测试** —— §9.7 是"真正的凭据防线"之一（§9.2 只降低泄漏概率，
   白名单降低**泄漏后的杀伤半径**）。必须钉住的：三段条件的 AND 语义、
   空白名单 fail-closed（误配必须表现为"连不上"而非"全放行"）、
   域名/前导零 IP 被拒、非法配置条目进 `invalidEntries` 而不静默丢弃。
3. **补 YAML→`ChecksConfig` 解析器** —— 否则 §14.4 的校验器只能被测试或
   手工构造调用，**没有真实入口**。可用极简递归下降（本机无 YAML 库可用；
   `kaml-jvm:0.79.0` 在离线缓存里，但它是 southbound 的 testImplementation，
   若要复用需在 `host/build.gradle.kts` 加依赖——那属于我的写范围，可以加）。
   建议同时加一条"读 `goal-V2.2.md` §14.3 的 YAML 并校验"的测试
   （`southbound` 的 `ConfigComplianceTest` 已有同型实现可参考思路，但**不要照抄**）。
4. **收编未跟踪文件进 git**（见 §0）—— 优先级实际是第 0 位，因为 reflog 会过期。
5. 补 `CredentialStore` 环境变量路径的测试（可用 `ProcessBuilder` 起子进程，
   或把 `envKey` 提取出来单测）。

---

## 6. 踩坑与判断（含不确定处）

### 坑 1：`data class` 的"不可变"是假象（已修，有断言）
`AuditRecord` 原本用 `data class` + `val detail: Map<...>`。字段全 `val` 看起来不可变，
但**引用**拷贝意味着调用方仍能改写已落库的审计证据：
`val d = mutableMapOf(...); log.append(rec(detail=d)); d["k"]="v"` → 记录被改了。
改为普通 class + 类体内 `java.util.Map.copyOf(detail)`（同时做到"拷贝内容"与"外部不可写"；
用 `toMap()` 不够，它返回的仍是可变 map）。
`data class` 要求主构造参数全是属性，做不到这件事，故手写 `equals`/`hashCode`/`toString`，
并用 `withSeq`/`withDetail` 替代万能的 `copy`。
**这个 bug 是测试抓出来的**，不是我审出来的。

### 坑 2：哈希链堵不住"删末尾"，需要尾部锚点（已修，有断言）
哈希链能抓改行与删中间行，但**删掉文件末尾若干行完全不被察觉**——
剩下的前缀自身是自洽的链、序号也连续。而删末尾恰恰最划算（最后几条往往最敏感）。
故加 `<path>.anchor`（末行 seq+hash）。
且必须区分两种"对不上"：锚点落后于文件 = 进程在更新锚点前崩溃的**良性**特征；
锚点指向文件中不存在的 seq = 真被截断。不区分的话，一次正常崩溃会被报成篡改，
而**总在报警的警报等于没有警报**。

### 坑 3：`fromEnvironment` 的环境变量命名约定，我不确定
我定的约定是 `NMLITE_DEVICE_<HOST>_USERNAME` / `_PASSWORD`，
`<HOST>` 做 `uppercase` + `.`/`:`/`-` → `_` 替换。
**这是我自拟的，不是文档规定**（§9.2 只说"经环境变量注入"，没给命名）。
风险：运维侧可能已有约定；且替换规则会让 `10.1.0.1` 与 `10-1-0-1` 撞名。
**接手者应向 lead/运维确认命名约定**，必要时改。
另外这条路径**没有测试**（`System.getenv` 在进程内不可注入，
常规做法是 `ProcessBuilder` 起子进程或用可注入的 `Map<String,String>` 环境视图）——
我倾向后者（把 `env` 抽成构造参数），但**没来得及做，未验证**。

### 坑 4：为什么我做了一次 soft reset（解释，不是辩解）
第 4 笔提交（配置层，`99c89a6`）提交后我发现它**本应和"白名单+调度"合成一笔**更合逻辑
（task-5 的"五项"里配置与白名单/调度是相邻的交付单元），于是想重排。
用 `--soft HEAD~1` 撤回了提交准备重新组织，随后收到 lead 的停工指令，
**没有继续提交**，于是留下 §2 的未跟踪状态。
教训：**提交历史的重排应当在确认不会中断之前完成**；
中途被打断就会留下"代码在磁盘、不在历史"的状态——这正是交接最易丢东西的地方。

### 坑 5：`SanitizedThrowable` 只覆盖 `getMessage` 是无效的（已修，有断言）
`Throwable.printStackTrace()` 打印的**不是**本对象的 message，而是遍历整个 cause 链、
对每一环调它自己的 `toString()`。所以**"包装一层"这个动作本身不解决问题**——
它只改了链头，而泄漏几乎总是发生在**链尾**（底层库抛的异常才带上下文）。
修法：覆盖全部三个 `printStackTrace` 重载，自己遍历链。
**紧接着又踩了一次**：遍历时图省事写了 `emit(t.toString())` —— 链尾的 `t` 是别人的
异常对象，它的 `toString` 不认识脱敏器，明文照样打出来。
**这个 bug 是测试抓出来的**，且失败输出里恰好把明文打了出来
（也就是说这个 bug 的形态就是它要防的那件事本身）。

### 坑 6：`kaml` 不在 host 的依赖里
`southbound` 用 `testImplementation("com.charleskorn.kaml:kaml-jvm:0.79.0")`。
`host` 没有这个依赖。若要解析 §14.3 的 YAML，二选一：
在 `host/build.gradle.kts` 加（离线缓存里有，含 snakeyaml-engine/okio/serialization-core
全部传递依赖，**已核实可离线解析**），或自写极简解析器。
**没有为"将来可能复用"提前抽象**（lead 明确要求），故现在没加。

### 坑 7：不确定——`JobScheduler` 的并发许可获取时机
我的设计是**在设备队列内部、真正要执行时才获取全局信号量**
（`globalPermits.withPermit { ... }` 包住 `item.block(...)`）。
理由：若在提交时获取，100 个排队任务会把并发额度吃光，完全空闲的其它设备也无法执行
（尾延迟放大）。
**但这条我没有测试验证**，且它有一个潜在副作用我没想透：
由于"设备队列的 worker 协程在 `withPermit` 里挂起"，
一台设备的排队任务**不会**占用许可（好），
但队首任务等待许可时，**它后面的同设备任务也无法执行**（这符合串行语义，没问题）。
**建议接手者为此写一条断言**：设备 A 提交 1 个慢任务 + 设备 B 提交多个快任务，
断言 B 不被 A 阻塞（§9.6 单设备失败降级/隔离的相邻性质）。

### 坑 8：`AuditLog.snapshot()` 不是全量（语义陷阱）
`FileAuditLog.snapshot()` 只返回**本进程**追加的记录（因为启动时不全量载入内存——
审计文件可能很大，全量载入会把启动时间绑到历史长度上）。
需要历史全量时用 `snapshotFromFile()`。
**把二者混用会让"重启后审计历史消失"成为必然**，故两个方法都有注释说明，
接手者注意不要在 P6 的审计查询接口里用错。

---

## 7. 契约依赖

### 依赖 `plugin-api` 的类型（**未做任何修改**，遵守写范围）
- `com.nmlite.plugin.AuditSink` —— `CoreAuditSink` 实现它（`append(event)`）
- `com.nmlite.plugin.AuditEvent`（`action` / `result` / `detail`）—— 被转成 `AuditRecord`
- `com.nmlite.plugin.PluginConfig`（`get` / `getOrDefault` / `keys`）—— `NamespacedPluginConfig` 实现它
- `com.nmlite.plugin.CoreContext` —— **只读参考**，未实现（属 plugin-loader 的 task-4）
- `com.nmlite.southbound.model.DeviceRef` —— `JobScheduler` 用它做每设备队列的 key
  （用 `opaqueId` 作 map key）

### 发现但**未上报**的契约问题（现在补报给 lead）

1. **`AuditEvent` 没有 `device` / `jobId` 字段**。
   插件的审计事件只能挂在 `detail: Map<String,String>` 上。
   这本身不算缺陷（detail 是逃生舱），但意味着
   **"按设备查审计"没有类型保障**——每个插件各写各的 key 名
   （`device` / `deviceName` / `dev`），P6 的审计查询会很难做。
   我的 `CoreAuditSink` 统一用 `"device"` 作键，但**这只是我的约定，plugin-api 未强制**。
   建议：若要"按设备/按作业查审计"成为一等能力，需在 `AuditEvent`（或 `CoreContext`）
   上加结构化字段；这属 plugin-api 变更，**我没有动**。

2. **`AuditSink.append` 没有返回句柄/序号**。
   审计落盘失败（磁盘满）时，插件**无法感知**——`append` 无返回值、无异常声明。
   我的实现里写盘失败会抛 `IOException` 冒泡给插件，但契约上没写"允许抛"，
   插件作者会以为它是 fire-and-forget。
   建议：契约上明确"append 可能抛"，或改为返回结果类型。
   **我没有改契约**，但接手者若在 P3 接真实写通道，这条会变成真问题
   （写操作记账不能"记不上还继续写"）。

3. **`Subject.parseOrNull` 与 `id` 的往返是我自定的格式**（`user:` / `plugin:a#b` / `system:`）。
   §9.1 未规定审计里 who 的**线级编码**。若将来要对接外部审计系统（SIEM），
   格式需要双方约定。我选了可读的短格式并保证往返，但**这是本模块的私有决定**，
   未与文档维护侧确认（也没来得及写进 DOC-EXCHANGE）。

### 我**没有**改动的东西（确认遵守写范围）
`plugin-api/`、`southbound*/`、`plugin-loader/`、`session/`、`goal-V2.2.md`、
`settings.gradle.kts` 全部未动。`host/build.gradle.kts` 也**未改动**（沿用 lead 的版本）。

---

## 8. 接手者 5 分钟上手清单

```bash
cd /home/rainy/NMLite/.worktrees/host
git log --oneline -4          # 只有 3 笔是我的
git status --short            # 4 个 ?? 目录 = 未提交的配置/调度/白名单代码
./gradlew --offline :host:test --rerun-tasks   # 应当 52 passed / 0 failed
```

要恢复被我 reset 掉的提交（若想保留它的提交信息）：
`git cherry-pick 99c89a6`（该 commit 仍在 reflog 中，但**会过期**）。
否则直接 `git add host/src && git commit -F - <<'MSG' ... MSG` 即可。
