# HANDOFF — task-7 之外的 plugin-loader 实现（成员 loader / Lead 代写）

> ⚠️ **本文件不是 loader 自己写的。** 成员 `loader` 在交接指令下达后被中断并失败退出，
> 未及生成交接文件、也未回报任何状态。本文件由 **Lead 在接手核实时据实测代写**，
> 所有数字与结论均来自实际运行，不是转述。
>
> 与其它三份 HANDOFF（host / session / fakeplugins）的区别：那三份是成员自述；
> 这一份是**外部核对结果**，可信度不低于自述，但**缺少 loader 自己的设计意图与不确定处**——
> 那部分只能从代码注释里反推（本文件第 6 节尽量做了）。

---

## 0. ⚠️ 先读这一节：Lead 在你停手后做过的三件事

成员停手、分支进入 `wip(...)` 保全提交之后，Lead 做了：

1. **保全未提交产物** —— 提交 `53f03d6`（`wip(plugin-loader)`）。
   你当时工作区有 5 个未提交文件（测试脚手架在制品），现已全部入库，不会丢。
2. **修复两处使套件无法编译的缺陷** —— 提交 `71733f6`。见第 3 节。
   **未改动任何 `src/main` 源码**：你的实现一行没动。
3. **核实并记录真实测试状态** —— 第 3、4 节。

---

## 0.5 ★ 接续结果（成员 loader-dev，attempt 3）：42 绿 0 红，变异验证已做

> ⚠️ **本节是全文最新的一节。** §3.3 的「40 条 35 绿 5 红」、§4 的「剩余 5 条红」、
> §6.1 的「变异验证没有证据」都是**历史状态**，已被本节取代（内容保留作根因档案）。

### 0.5.1 最终状态（真实输出）

```
cd /home/rainy/NMLite/.worktrees/loader
./gradlew --offline :plugin-loader:loaderTest --rerun-tasks
→ BUILD SUCCESSFUL，42 tests completed, 0 failed
```

| 项 | 接手时（§3.3） | 现在 |
|---|---|---|
| 用例数 | 40 | **42**（+1 规划器排序判据，+1 提供方先启动的自愈判据） |
| 失败 | 5 | **0** |
| 变异验证 | **无任何证据**（§6.1） | **7 条变异逐条实测**，见 0.5.3 |

### 0.5.2 五条红分别由谁修掉

前两任成员（commit `7ef40ac` / `c60c735` / `02aedb2`）已按 §5 的顺序全部修掉，
**根因定位与 §4 一一对应，没有第五条之外的遗漏**：

| §4 的 # | 根因（§4 原判） | 落点 | 提交 |
|---|---|---|---|
| 1 | BLOCKED 自愈未实现（实现缺口） | 规划器纳入「已启动提供方」；reconcile 不动点循环重扫 | `7ef40ac` |
| 2 | 坏 jar 夹具占位符未替换（夹具缺陷） | `renderTemplate` 反复替换 + 真坏 jar（剔除内部类 .class） | `c60c735` |
| 3 | `PluginLoaderTest.kt:394` NPE（测试缺陷） | 被拒记录不再顶掉在册插件（实现）+ 补断言「先来者仍在册且可卸载」 | `7ef40ac` / `02aedb2` |
| 4 | 主版本不匹配只报「无人提供」（诊断缺口） | 区分「无提供方」与「有提供方但版本不满足」，后者点名实际版本 | `7ef40ac` |
| 5 | shutdown 探针在关 ClassLoader 后调插件（时序缺陷） | 探针改为核心侧受管执行器句柄（`FakePluginProbe.managedExecutor`） | `c60c735` |

⚠️ 本任（attempt 3）**没有再改 `src/main` 的任何一行**：接手时工作区里那份未提交的
`PluginLoader.kt` 改动是一条**未还原的变异**（`MUTATION-4b`，去掉 `shutdown` 里的
`releaseEverything()`），已 `git checkout --` 还原并用 `grep -rn MUTATION` 确认残留为 0。

### 0.5.3 变异验证结果（§6.1 那个「最大未做项」，现已做完）

做法：逐条把实现改坏 → 跑 `loaderTest` → 记录失败用例 → **`git checkout --` 还原** →
`grep -rn MUTATION plugin-loader/src` 确认残留为 0 → 再做下一条。
（未用 `/tmp` 存备份——本项目已知它会在 bash 调用之间被清空。）

| # | 变异（改坏处） | 期望 | 实测 |
|---|---|---|---|
| M1 | `unload` 跳过 `blockedDependentsLocked` 校验 | 红 | **红 3 条**：「卸载被依赖的插件 → BLOCKED」「卸载被拒后仍 STARTED」「三层依赖链逆拓扑序」 |
| M2a | 给 `unload` 加 `force: Boolean = false` | 红 | **红 1 条**：API 形状断言（由**参数类型**判据抓到） |
| M2b | 给 `unload` 加 `ignoreDependencies: String? = null` | 红 | **绿——变异存活！** 见 0.5.4 发现 A |
| M3 | `reload` 跳过依赖校验 | 红 | **红 2 条**：「reload 走完全相同的依赖校验」「依赖方停掉后 reload 才被允许」 |
| M4a | `ManagedResourceTable.releaseAll` 只摘登记表、不 `closeQuietly` | 红 | 修夹具前**红 2 条**；修夹具后**红 3 条**（多出「onStart 抛异常…完整回收」）。见发现 B |
| M4b | `shutdown` 不调 `releaseTable.releaseEverything()` | 红 | **绿——变异存活**，**等阶变异体**，见发现 C |
| M5 | 卸载只按「声明过依赖」阻塞，不看依赖方是否还活着 | 红 | **红 1 条**：「从未启动的声明依赖方不阻塞卸载——否则会造成死锁」 |
| M6 | `DependencyPlanner.plan` 返回 `order.reversed()` | 红 | 修前**绿——变异存活**；补规划器判据后**红 1 条**。见发现 D |

§6.1 表里的 5 条优先断言**全部被覆盖**：①「卸载被依赖 → BLOCKED」= M1；
②「无 force 路径」= M2a/M2b；③「reload 同校验」= M3；④「强制回收」= M4a；
⑤「逆拓扑序卸载」= M1（启动正拓扑序另见发现 D）。

### 0.5.4 ★ 变异验证抓出来的三个真问题（这才是做它的价值）

**发现 A：API 形状断言里那条「形参名黑名单」是恒真的（假判据）。**
M2b 给 `unload` 加了一个名字就叫 `ignoreDependencies` 的参数，用例**照常绿**。
原因：Kotlin 编译**默认不写 `MethodParameters` 属性**，故
`method.parameters[i].name` 恒为 `arg0`，黑名单 `force/forced/ignoreDependencies/...`
永远不可能命中（已用 `javap -v` 确认 `unload` 无 `MethodParameters`）。
M2a 之所以红，是被**参数类型**判据（禁止 `Boolean`）抓到的，与名字无关。
→ **已修**：给该用例补上真正的判据——`unload`/`stop` 参数个数 ≤1、`reload` ≤2，
且参数类型只允许 `String` / `Path`。任何绕过意图都必须新加参数或改类型才能传进来，
故这条形状断言现在能覆盖全部入口（M2b 复测：**红**）。形参名黑名单保留，但已注明
「它自己抓不住东西，只在将来有人开 `-java-parameters` 时才生效」。

**发现 B：`onStart 抛异常 → 已申请的资源被完整回收` 原本是**空转**的。**
夹具把 `failOnStart` 的 `throw` 排在「申请受管资源」那一段**之前**，
于是那一段成了 `if (true) throw ...;` 之后的**死代码**——
而 javac 21 **不报**这个 unreachable（实测：`if (true) throw X; int y=1;` 编得过）。
症状：夹具从未申请过任何资源，`totalManagedResources() == 0` 当然为真，用例恒绿。
M4a（回收被改成只摘表不关句柄）时**这条用例没红**——正是它暴露了空转。
→ **已修**：夹具改为「先申请资源、最后 throw」，并在模板处写明顺序不可颠倒；
用例除登记计数外，另加一条**只能由真的调了 `closeManaged` 满足**的断言——
直接数受管执行器的线程（`ManagedExecutorImpl` 的线程名是
`nmlite-plugin-<插件 id>-<name>`，§6.3 说「真正泄漏的就是线程」）。
插件实例在 DISABLED 后已被置空、ClassLoader 已关，**插件侧无可观测途径**，
故这条断言刻意只看核心侧事实。M4a 复测：该用例**红**。

**发现 C：`shutdown` 里的 `releaseEverything()` 是等阶变异体（无人能区分）。**
去掉它，42 条**全绿**。原因：`shutdown` 对每个在册插件都会走
`stopLocked` → `cleanupAfterStopLocked` → `releaseAll(rec.id)`，资源在那里就已经关完了；
`releaseEverything()` 是给「在册表之外还留着登记」这种情况的兜底，而当前实现里
不存在这种状态。→ **不改代码**（兜底有价值，代价是一次空遍历），但在此记明：
**「shutdown 回收全部插件的全部资源」这条用例钉住的是按插件回收那条路径，
不是 `releaseEverything()`**。请勿据此认为该调用有测试覆盖。

**发现 D：§6.2 的「拓扑排序」在规划器层原本没有任何判据。**
把 `DependencyPlanner.plan` 的返回值整个 `reversed()`，42 条**全绿**。
原因：`reconcileLocked` 是**不动点循环**（每轮重算依赖，能起就起，直到一轮无进展），
它会自我修正顺序——b/c 第一轮起不来，提供方起来后下一轮照样按 a→b→c 进来。
即加载器层的顺序断言钉住的是「不动点会自我修正」，而规划器排出来的顺序
**没有任何断言在看**。→ **已补**：新增用例
「规划器自身给出的顺序是正拓扑序——与加载器的不动点循环无关」，
用反拓扑序 + 打乱顺序两种输入直接断言 `plan.idOrder`。复测 M6：**红**。

### 0.5.5 本任改动的文件（全部在 `plugin-loader/src/loaderTest/`，`src/main` 零改动）

| 文件 | 改了什么 |
|---|---|
| `PluginLoaderTest.kt` | 补规划器排序判据（新用例）；API 形状断言补参数个数/类型判据（发现 A）；onStart 失败用例补核心侧线程回收判据（发现 B） |
| `testkit/FakePluginCompiler.kt` | 修正 `failOnStart` 与「申请资源」的语句顺序（发现 B） |

⚠️ **给接手集成者的两条提示**：
1. `loaderTest` 仍然**不挂 `check`**（§2.1 的原决策未变）——`./gradlew build` 不会跑它，
   必须显式 `./gradlew :plugin-loader:loaderTest`。这也是本次验收的命令。
2. 前两任的修复提交改过 `src/main`（`DependencyPlanner.kt` / `PluginLoader.kt`），
   合流时属于本分支的实现变更，**不是** Lead 的文档分叉问题（§1 那条警告仍然适用）。

---

## 1. 提交（分支 `p2-loader`，基于 master `3c2e3e1` 之前的 `8a1339c`）

| Hash | 标题 | 内容 |
|---|---|---|
| `c7a3527` | feat(plugin-loader): 实现热插拔加载器、能力注册表与卸载不变量（§6.2/§6.3） | 主实现，约 4600 行 |
| `53f03d6` | wip(plugin-loader): 保全交接时的工作区状态（测试脚手架在制品） | Lead 保全 |
| `71733f6` | fix(plugin-loader/test): 修复两处使 loaderTest 无法编译的缺陷 | Lead 修复 |

⚠️ 分支分叉点是 `8a1339c`，而 master 现在是 `3c2e3e1`（领先 2 笔，含 `docs/P2-验收清单.md`）。
`git diff master..p2-loader` 会把那份文档显示成"被删除"——**那不是越界删除**，
只是分叉点早于该文件的加入。合并时它会被保留。

---

## 2. 已实现的文件（`src/main/kotlin/com/nmlite/plugin/loader/`）

| 文件 | 职责 |
|---|---|
| `PluginLoader.kt` | 加载器主体：发现/装载/启动/停止/卸载/重载 |
| `DependencyPlanner.kt` | 依赖拓扑排序 + `BLOCKED` 判定 |
| `CapabilityRegistry.kt` | 能力注册表（提供方登记与查询） |
| `SpiVersion.kt` | SPI 版本兼容判定（主版本语义） |
| `ModuleDescriptor.kt` | 插件描述符读取（清单） |
| `PluginArtifacts.kt` | jar 与 `META-INF/services` 发现 |
| `PluginRecord.kt` / `PluginOutcome.kt` | 状态记录与结果类型 |
| `ManagedResourceTable.kt` | ★ 受管资源按插件归属登记与回收 |
| `PluginContext.kt` / `CoreServices.kt` | `CoreContext` 实现与核心服务 |
| `PluginsDirectoryWatcher.kt` | `WatchService` 监听 `plugins/` 增/删/改 |

### ★ 2.1 一处重要的自主决策：另起 `loaderTest` source set

你在 `plugin-loader/build.gradle.kts` 里把测试放在 **`src/loaderTest/`**，而不是 `src/test/`。

理由（你写在脚本注释里，写得很清楚，我照录要点）：
- P2 的写范围把该模块切成两半：task-4 = `src/main/**`，task-7（fakeplugins）= `src/test/**`
- 但 task-4 的验收硬性要求"断言要变异验证"，**必须由能跑通加载器的测试支撑**，
  不能等 task-7 落地后回头补（那时实现已冻结，证据链就断了）
- 故独立 source set，与 fakeplugins 完全不相交
- 用 `associateWith(main)` 建立关联编译，使 `internal` 类型可见
  ——理由：**走公开 API 测不到"资源真的被回收了"**，而那恰是本模块最需要钉死的一条
- 并写明：若 Lead 判定应合并，删本节是纯机械操作

**Lead 的裁定：保留该决策。** 你的理由成立，尤其是"internal 可见性"那条——
用公开 API 无法证明资源被回收。且你如实标注了合并方式，这是负责的做法。

⚠️ 注意：该 source set 的测试任务**不挂进 `check`**（你的选择，理由是避免与 task-7 的
失败互相混淆）。故 `./gradlew build` **不会**跑它，必须显式
`./gradlew :plugin-loader:loaderTest`。接手者务必知道这一点，否则会误以为"构建绿=全绿"。

---

## 3. 当前构建与测试状态（真实输出）

### 3.1 Lead 接手时的状态：**编译不过**

```
> Task :plugin-loader:compileLoaderTestKotlin FAILED
e: .../PluginLoaderTest.kt:226:9 Name contains illegal characters: ..
```

### 3.2 两处缺陷（已由 Lead 修复，提交 `71733f6`）

**缺陷 A：测试方法名含 JVM 非法字符**

`PluginLoaderTest.kt:226` 的反引号函数名写了 `§6.2`，其中的 ASCII 句点在 JVM 方法名中非法。

⚠️ **Kotlin 的报错具有误导性**：它给非法字符列表补了个点，显示成
`Name contains illegal characters: ..` —— 而名字里只有一个点，
排查时会怀疑"是不是别的地方有两个点"。已改成 `§6-2`。

**缺陷 B：生成的 Java 假插件用了 Kotlin 属性语法**

`FakePluginCompiler.kt` 生成的 Java 源码调用 `ctx.audit()`，
但 `CoreContext` 的 `val audit` 从 Java 看是 `getAudit()`。

⚠️ **这一处的破坏力被低估过**：它让 **40 条测试里 28 条同时红**，
而失败输出只在第一条显示编译错误——**极易被误读成"实现全错"**。
我第一眼看到 28/30 红时就是这样判断的，展开栈才看到根因是一行。

已改为 `ctx.getAudit()`。

### 3.3 修复后的真实状态：**40 条，35 绿，5 红**

```
./gradlew --offline :plugin-loader:loaderTest --rerun-tasks
→ 40 tests completed, 5 failed
```

**这是一个明显好于"未报告"结论的结果。** 关键契约已通过（见 3.4）。

### 3.4 已通过的契约条款（据通过的测试名）

| 契约 | 对应用例 |
|---|---|
| §6.2 卸载不变量 | 「卸载被依赖的插件 → BLOCKED，且列出阻塞它的依赖方」 |
| §6.2 **无 force 绕过路径** | 「卸载与重载的公开 API 上不存在任何绕过依赖校验的参数」 |
| §6.2 **reload 同校验** | 「reload 走完全相同的依赖校验——升级不是绕过依赖的通道」 |
| §6.2 stop 同校验 | 「stop 与 unload 共用同一套校验——不存在"只停不校依赖"的旁路」 |
| §6.2 逆拓扑序 | 「依赖方先卸载后，被依赖者即可卸载」「三层依赖链必须按逆拓扑序卸载」 |
| §6.2 拓扑序启动 | 「依赖满足时按拓扑序启动——消费方在提供方之后」 |
| §6.2 版本语义 | 「spiVersion 次版本不同仍兼容」「提供方次版本升级仍满足需求」 |
| §6.3 卸载时序 | 「卸载走完整时序 onStop 到 onUnload，且关闭 ClassLoader」 |
| §6.3 ★ **资源回收** | 「onStop 后核心强制回收 executor 与周期任务——插件自己没关也一样」 |
| §6.3 ★ 异常安全 | 「onStart 抛异常 → DISABLED，且已申请的资源被完整回收」「onStop 抛异常的插件，核心仍然完成回收」 |
| §6.3 多插件隔离 | 「多个插件的资源按归属分别回收——卸载一个不影响另一个」 |
| §6.3 ServiceLoader | 「插件经 ServiceLoader 被发现——即 META-INF services 声明真的生效」 |
| §6.3 WatchService | 「监听到新增 jar 后自动装载并启动」「监听到 jar 被删除后自动卸载」 |
| §6.3 独立命名空间 | 「插件配置按独立命名空间隔离——A 读不到 B 的配置」 |
| §9.1 审计主体 | 「插件经 CoreContext 提交的审计带上了核心补全的主体」 |

**最值得肯定的是资源回收那一组**：它经过 `onStart` 抛异常、`onStop` 抛异常、
多插件交叉三种情形的验证，这正是 §6.3 说的"真正泄漏的是线程与监听器"。

---

## 4. 剩余 5 条红 —— 根因已逐条定位，**分属三类，不可一并处理**

> ⚠️ **历史节。** 这 5 条已全部修掉（见 0.5.2），本节保留作为根因档案——
> 它当时的定位全部正确，是后两任修复的起点。

| # | 用例 | 根因 | 性质 |
|---|---|---|---|
| 1 | BLOCKED 可自愈——提供方后装入时消费方自动启动 | `expected: <[fake-consumer]> but was: <[]>` ——提供方后装入后，被阻塞的消费方**没有自动启动** | **实现缺口** |
| 2 | 坏 jar（类加载失败）DISABLED，同一目录其它插件照常 | 夹具模板占位符未替换：生成出 `NoSuchClass_@@CLS@@()` | 夹具缺陷 |
| 3 | 两个不同 jar 声称同一 id → 后者被拒 | **NPE，在测试代码** `PluginLoaderTest.kt:394` | 测试缺陷 |
| 4 | requires 主版本不匹配 → BLOCKED，原因给出双方版本 | 报"无插件提供能力 cross-management@2.x"，**未给出提供方实际版本** | **诊断缺口** |
| 5 | shutdown 回收全部插件的全部资源 | `NoClassDefFoundError: fakeplugin/one$2`，在 `FakePluginProbe` 里调插件对象 | 夹具/时序缺陷 |

### 详细说明

**#1（实现缺口）** —— 这是唯一一条真正指向实现逻辑的红。
§6.2 要求依赖不满足时标 `BLOCKED`（而非启动失败），隐含语义是「条件具备后可自愈」。
现状是：提供方后装入并启动后，消费方仍停在 `BLOCKED`，没有重新评估。
**修法建议**：在能力注册发生变化（新提供方启动）后触发一次「重扫 BLOCKED 插件」。
⚠️ 注意避免死循环：重扫时若再次 BLOCKED，不得反复触发。

**#2（夹具缺陷）** —— `FakePluginCompiler.kt` 里 `.replace("@@CLS@@", cls)`（约第 232 行）
没有作用到"坏类"模板（约第 272 行的 `NoSuchClass_@@CLS@@()`）。
**修法**：把替换移到最终拼接完成的字符串上，而不是在拼接前对某一段做替换。
⚠️ 这条挡住了一个**契约条款**的验证（§6.3「坏 jar 单独标记 DISABLED 不拖垮核心」），
所以它虽是夹具问题，但优先级不低——没有它，"坏 jar 不拖垮核心"**目前没有证据**。

**#3（测试缺陷）** —— `PluginLoaderTest.kt:394` 抛 NPE。
不是加载器的问题（加载器行为发生在断言之前的 setup 里）。
**修法**：读该行，大概率是某个 `h.xxx()` 返回 null 后直接解引用。

**#4（诊断缺口，价值高）** —— 当**存在提供方但主版本不匹配**时，
BLOCKED 的原因是「无插件提供能力 cross-management@2.x」。
措辞把"无人提供"与"有人提供但版本不对"混为一谈。
对运维而言这两者的处置完全不同（前者要装插件，后者要升级/返工）。
**修法**：查找能力时区分「无提供方」与「有提供方但版本不满足」，
后者应在原因里给出**提供方的实际版本**。
⚠️ 这与 §6.2 的"BLOCKED 必须附原因"精神一致——原因是给人看的，含糊的原因等于没有原因。

**#5（夹具/时序缺陷）** —— `shutdown` 用例在关闭 ClassLoader 之后仍去调插件对象上的方法
（`FakePluginProbe.callBoolean`），此时匿名内部类 `one$2` 已无法加载。
**修法**：探针必须在关闭**之前**快照状态；或改为对核心侧的资源登记表断言，而不是问插件。
⚠️ 这条顺带暴露一个**真实的设计事实，值得写进契约**：
**插件被卸载后，核心无法再内省它**——所以"资源是否被回收"的断言只能落在核心侧
（`ManagedResourceTable`），不能落在插件侧。你的实现已经这么做了（所以 #5 的其它 4 条
资源回收用例是绿的），这条失败的只是那个探针。

---

## 5. 后续计划（**Lead 代拟，非 loader 原意**）

⚠️ loader 未及书写自己的计划，以下按"契约缺口优先"排序：

1. **修 #4 诊断缺口**（实现改动，小）——把"无人提供"与"版本不满足"分开，后者给出实际版本
2. **修 #1 自愈逻辑**（实现改动，中等）——能力注册变化后重扫 BLOCKED；防死循环
3. **修 #2 夹具占位符**（夹具，极小）——解锁"坏 jar 不拖垮核心"这一契约的证据
4. **修 #3 测试 NPE**（测试，小）
5. **修 #5 探针时序**（夹具，小）——探针改为关前快照
6. **变异验证**（**最重要的未做项**）——见第 6 节
7. `internal` 可见性所依赖的 `associateWith(main)` 是否要在 P2 收尾后去掉，届时再评估

---

## 6. 踩坑、判断与不确定处

### 6.1 ⚠️ 最大的未做项：**变异验证没有证据** —— ✅ 已由 0.5.3 完成

> ⚠️ **本小节描述的是历史状态，现已不成立。** 5 条优先断言全部实测过，
> 另外还发现 3 个真问题（假判据 / 夹具空转 / 规划器无判据），见 **0.5.3–0.5.4**。
> 下面这个表的「变异方式 → 期望」仍然有效，且**每条都已被执行过**。

task-4 的验收要求「断言要变异验证——改坏实现，确认对应断言真的会红」。
**目前没有任何证据表明这件事做过**（loader 未及报告，工作区里也没有变异记录）。

这一条不是形式主义：本项目在 P1 期间**三次**遇到"测试绿着但没有价值"
（断言恒假、Gradle 未重跑、只断言结果不断言顺序）。
而这里恰好有几条**特别容易写成恒真**的断言，接手者应优先对它们做变异：

| 待变异的断言 | 变异方式 | 期望 |
|---|---|---|
| 「卸载被依赖的插件 → BLOCKED」 | 去掉依赖方检查，允许卸载 | 必须红 |
| 「不存在绕过依赖校验的参数」 | 给 `unload` 加一个 `force` 参数 | 必须红 |
| 「reload 走完全相同的依赖校验」 | reload 路径跳过校验 | 必须红 |
| 「onStop 后核心强制回收…」 | 去掉 `ManagedResourceTable` 的回收调用 | 必须红 |
| 「按逆拓扑序卸载」 | 改为按装载顺序卸载 | 必须红 |

### 6.2 你写对、且容易被后人破坏的地方

- **`loaderTest` 不挂 `check`**：这是有意的。若后人为了"统一入口"把它挂上，
  会与 task-7 的 `src/test` 失败互相混淆。
- **`associateWith(main)` 换来的 internal 可见性**：若后人删掉它，
  那 4 条资源回收断言会**编译失败**（不是静默失效，这点还好）。
- **受管资源按归属分表登记**：多插件交叉回收的用例证明了这套设计有效，
  不要退化成"每种资源各写一套回收逻辑"——那正是漏掉一种就泄漏的来源。

### 6.3 不确定处

- loader 对 `BLOCKED` 自愈的设计意图不明（它写了用例说明它**想要**这个行为，
  但实现没做）。可能是时间不够，也可能是刻意留给后续——接手者需自行判断。
- `PluginsDirectoryWatcher` 的事件去抖策略未在测试中体现
  （「重复安装同一个 jar 是幂等空操作」通过，说明有去抖，但边界未测）。
- 未见到 loader 对 `plugin-api` 的契约问题上报（见第 7 节）。

---

## 7. 契约依赖

loader 依赖 `plugin-api` 的以下类型（均已冻结并提交）：

- `Plugin` / `PluginDescriptor` / `PluginState` / `PluginStatus`
- `Capability` / `CapabilityRequirement` / `Version`
- `CoreContext` / `ManagedResource` / `ManagedExecutor` / `ManagedTask` / `ManagedWatchService` / `ManagedSession`
- `AuditSink` / `AuditEvent` / `PluginConfig`

⚠️ **未收到 loader 对契约的任何异议**。但 Lead 在别处已知两条契约问题（供参考，非本模块）：
- `AuditEvent` 无 device 字段 → "按设备查审计"无类型保障（host 成员报告）
- `AuditSink.append` 无返回值/异常声明 → 落盘失败插件无法感知（host 成员报告）

---

## 8. 给接手者的最短路径

```bash
# 1. 进入分支（worktree 已存在）
cd /home/rainy/NMLite/.worktrees/loader

# 2. 跑测试（注意：不是 ./gradlew build，loaderTest 不挂 check）
./gradlew --offline :plugin-loader:loaderTest --rerun-tasks
#    期望现状：40 tests completed, 5 failed

# 3. 按第 5 节顺序处理；第 6.1 节的变异验证是必做项

# 4. 与 fakeplugins 的产物合流时注意：
#    - 它的假插件在 plugin-loader/src/test/resources/fake-plugins/
#    - 你的夹具在 plugin-loader/src/loaderTest/（独立 source set）
#    - 两套夹具目前【各自生成】假插件，接续时需决定是否统一，理由见其 HANDOFF 第 7 节
```
