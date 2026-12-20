# OECM

LM-Plan **光网络管理面**（南向 NETCONF/SSH → 检查引擎 → 报告）。

> ## 📌 要在内网 / 真机上干活，先读这三份
>
> | 文档 | 什么时候看 |
> |---|---|
> | **[`docs/内网怎么测.md`](docs/内网怎么测.md)** | **★ 拿到代码第一件事。** 分两段：**不需要真机的部分**（构建 / 测试 / 假设备端到端 / 部署 / 界面 —— 立刻可做）与**需要真机的部分**。含三分钟快速版 |
> | **[`docs/内网验证清单.md`](docs/内网验证清单.md)** | ★ **自包含**：全部"**必须在真实设备上取得**"的事实项，每条都给了**可直接复制**的 `ssh` 取数片段（**只要 `ssh`**，不需要装任何东西）+"贴哪一段/怎么带回来"。开头是「**最短一轮**」表（先做哪几条、预计耗时、风险档）——**只拿这个仓库照它就能做完一轮** |
> | **[`docs/运行与运维.md`](docs/运行与运维.md)** | 怎么构建、怎么跑、运维模型、配置键、已知未闭合项 |
>
> 交付给现场的部署步骤见 **[`docs/现场部署-运维手册.md`](docs/现场部署-运维手册.md)**（随交付包发一份）。
> 其余文档索引见文末。

---

## 硬约束（不可协商）

1. **不用 Spring / Spring Boot，不用 CCAE** —— 技术选型红线
2. **Kotlin on JVM 21**
3. **运行时插件热插拔（不重启）** —— 唯一具有排除力的需求
4. **契约不依赖实现**：`plugin-api` 只依赖 `southbound-model`；插件只依赖 `plugin-api`

## 构建

需要 **JDK 21+**（仓库不钉死 JDK 路径，走 `JAVA_HOME` → `PATH`）。

```bash
./gradlew --offline build          # Linux / macOS
gradlew.bat build                  # Windows（务必用 .bat，见 .gitattributes 的 CRLF 说明）
```

首次构建需联网（MINA SSHD 等）；依赖预热后可全程 `--offline`。

### 代码风格（ktlint）

```bash
./gradlew ktlintCheck                    # 检查（CI 在构建/测试前执行）
./gradlew ktlintFormat                   # 自动格式化
```

- 规则集中在根 `.editorconfig`：4 空格、LF、UTF-8、最终换行、`ktlint_official`、120 列。
- 覆盖全部 Kotlin 模块的主代码与测试代码（含 `plugin-loader` 的 `loaderTest`）；排除 `.worktrees/`、`.bundle-out/` 等派生目录。
- 插件与 ktlint 引擎版本钉定在 `gradle/libs.versions.toml`。历史告警已全量清理（`ktlintFormat` + 手工修复）；后续仅对本次改动的 Kotlin 文件运行 `ktlintFormat`。
- 当前仅保留 4 份 baseline（共 15 条，均有可追溯理由）；`engine` / `host` / `mock-device` / `plugin-api` / `session` / `southbound-model` 已无违规，其 baseline 已删除：
  - `app/config/ktlint/baseline.xml`（4 条）：`app/build.gradle.kts` 第 94 行 `multiline-expression-wrapping` / `chain-method-continuation`、第 96 / 136 行 `chain-method-continuation`。
  - `plugin-checkitem/config/ktlint/baseline.xml`（7 条）：`plugin-checkitem/build.gradle.kts` 第 63 行 `class-signature` ×4、第 65 / 86 行 `multiline-expression-wrapping`；以及 `plugin-checkitem/src/main/kotlin/com/oecm/checkitem/CheckConfig.kt:89` 的 `class-naming`（`object Section14_1Kinds`）。
  - `plugin-loader/config/ktlint/baseline.xml`（3 条）：`plugin-loader/build.gradle.kts` 第 70 行 `chain-method-continuation`、第 125 / 146 行 `multiline-expression-wrapping`。
  - `southbound/config/ktlint/baseline.xml`（1 条）：`southbound/build.gradle.kts` 第 48 行 `chain-method-continuation`。
- 保留理由：上述 `*/build.gradle.kts` 条目均为 ktlint 插件自动检查的模块构建脚本（不属 Kotlin 主/测源码；本次不改构建配置），条目按行锁定，新增脚本违规仍会失败；`Section14_1Kinds` 按规格 §14.1 分节命名，是该插件主代码、测试与说明多处引用的公开标识符，重命名会改变公开 API 名称，故保留该单条 `class-naming` 例外。
- 维护方式：有意修复例外或消除旧告警后运行 `./gradlew ktlintGenerateBaseline` 重生成对应模块 baseline 并审查 diff；模块清零即删除其 baseline。不要用重生成基线来掩盖新增违规（baseline 之外的 `ktlintCheck` 失败照常阻断）。

⚠️ 本仓的 `gradlew` 是**手写脚本**（非官方 wrapper）：它把 `GRADLE_USER_HOME`
重定向到工作区内 `.gradle-home`；`gradlew.bat` **不**这么做（Windows 上没必要，
重定向只会让首次构建全部重下）。

## 跑起来

```bash
./gradlew --offline :app:run --args="help"                  # 用法
./gradlew --offline :app:run --args="demo"                  # 无设备端到端（进程内 mock）
./gradlew --offline :app:run --args="check run DEV1 --mock" # 对着 mock 跑一次完整巡检
./gradlew --offline :app:run --args="plugins list"          # 插件状态与能力注册表
```

`:app:installDist` 产出可分发包（`app/build/install/app/`）。
⚠️ 生产分包**不含 `mock-device`**，故生产包里 `demo` 不可用（会给可读说明并退出码 3）。

## 模块

```
契约层    southbound-model（§13 冻结数据模型）  plugin-api（唯一 SPI）
实现层    southbound（NETCONF 传输 + 解析器）
核心      plugin-loader（热插拔）  host（配置/凭据/审计/准入）  session（会话仲裁）
          engine（检查引擎：取快照 → 跑检查项 → 聚合报告）
启动层    app（装配 + CLI，唯一装配点）
工具      mock-device（模拟 NETCONF 设备，**不进生产包**）
插件      plugin-checkitem（§2 的检查项，**每项一个 jar**）
```

⚠️ `engine` 与 `mock-device` **不在** `goal-V2.2.md` §6.1 的模块表里，属**已知偏离**
（理由见各模块 README 与 `DOC-EXCHANGE.md`）。

## 检查项的当前覆盖

§2 共 12 项，已实现 **8** 项（#1/#2/#3/#4/#5/#6/#10/#11），每项一个插件 jar：

| 状态 | 项 | 说明 |
|---|---|---|
| 已实现 | 1 / 2 / 3 / 4 / 5 / 6 / 10 / 11 | #2 与 #11 各带一个 `[待验]`（见内网清单 F1 / F2） |
| 待补 | 7 | **阻塞于真机告警事实**（内网清单 B1） |
| 默认关闭 | 8 / 9 | 写路径（哨兵），配置入口在，`enabled=false` |
| 不映射 | 12 | §2 原文即为"不映射，仅告警兜底" |

## 测试

```bash
tools/verify.sh app host           # ★ 快路径：只跑受影响模块（实测 14s，428 用例）
tools/verify.sh --all              # 全量（合并前用）
./gradlew --offline test           # 全部（约 1000 例）
./gradlew --offline :app:test      # 单模块
```

★ **快路径的来历与实测数字**见 [`docs/测试快路径.md`](docs/测试快路径.md)：
`--rerun-tasks` 会把**编译**一起废掉重跑（`app host` 83s），而"删掉该模块的
`build/test-results` 再跑不带 `--rerun-tasks` 的定向任务"是它的**等价物**且只要 14s
（`tools/verify.sh` 自带"没有读到陈旧结果"的自检）。

⚠️ **一条纪律**：数"用例有没有静默消失"时，必须**先删旧结果或 `--rerun-tasks`**，
否则读到的是上一次的测试 XML（`tools/verify.sh` 已经把这件事做进脚本）：

```bash
# 声明数 == 执行数（含跳过）
grep -rhoE "^\s*@(Test|ParameterizedTest|RepeatedTest)\b" --include="*.kt" <模块>/src/test
```

⚠️ 模式必须是 **`@Test\b`**，**不是 `\b@Test\b`**（`@` 是非词字符，前面不构成词边界，会数出 0）。

## 这台机器上的三个已知坑

都是**人在这个环境里干活时**踩的，与被测代码无关；①②各已有两人独立踩过，③**骗过人一次**
（t30 的执行者一度以为是自己改坏了大面积功能），故一并记下来。

**① 变异/探针的输出放哪：gitignored 路径就够，不要求"工作区外"**

`tools/mutate.py` **自己不要求**输出落在哪（它内部捕获，日志写进 `.git/`）。
曾有一条口口相传的规矩说"要重定向到**工作区外**"——**那是错的，而且在这台机器上做不到**：

```bash
echo "$TMPDIR"      # /tmp 是 tmpfs，且【每次 bash 调用都重置】
```

⚠️ 曾经这里还写着"`$HOME` 只读"——**那是错的，已核实**：`$HOME` 的写权限
**取决于会话的文件策略**（`workspace-write` 下会被沙箱拒；`danger-full-access` 下可写）。
⇒ 所以"**放仓内 gitignored 路径**"才是**在任何策略下都成立**的写法，这也是本节结论。

⇒ 放到**仓库里 gitignored 的路径**（如 `<模块>/build/probe/`）即可，效果一样、还不丢。
⚠️ 但**别放到会被 `git checkout --` 波及的地方** —— 那正是本仓丢过四次改动的原因。

**② `pkill -f "<脚本名>"` 会把自己杀掉**

`pkill -f` 匹配的是**完整命令行**，而发这条命令的 shell **自己命令行里就含那个串** ⇒ 自杀。
已有**两人各踩过**（一次是把正在跑的会话打断）。

⇒ 要么用 `pgrep` 先看清楚再 `kill <pid>`，要么把模式写成 `[m]ock-device` 这种
**自不匹配**的形式。

**③ 旧 worktree 的过期构建产物会"伪造"一大批红灯**（★ 已骗过人一次）

**症状**：一次跑出**几十条红**，而且**看着像大面积回归** —— 逐条查下去才发现，
红的地方**不是你改的那些**。实测（`t30`，2026-10-12）：`app` 一次 **27 条失败**，
散在五个类里（`StandaloneMockAcceptanceTest` 7 / `ServeCheckTest` 7 /
`DisplayTextContractTest` 6 / `CheckRunTest` 6 / `PluginEvidenceTest` 1），
报的话是"额外插件 jar 应为 7 个（…）"与"jar 内未发现任何 Plugin 实现
（缺少 `META-INF/services/com.oecm.plugin.Plugin` 声明）"。

**真因**：**很久没构建过的旧 worktree** 的 `<模块>/build/` 里还躺着**重命名前**的产物 ——
`plugin-checkitem/build/plugin-jars/` 与 `build/libs/` 里**同时**有
`nmlite-plugin-checkitem-*.jar`（**改名前的名字**，且**没有 SPI 声明**）与新的
`oecm-plugin-checkitem-*.jar`。于是：
① 测试把旧 jar 一起算进"额外 jar 的数量"（7 个变 14 个）；
② 旧 jar 没有 `META-INF/services/com.oecm.plugin.Plugin` ⇒ 装载被判 `DISABLED`。

**处置**：**在【旧】worktree 上动手之前先 clean**：

```bash
./gradlew --offline :plugin-checkitem:clean :app:clean   # 或直接 clean（全仓）
```

实测：clean 之前 `app` **27 红**，clean 之后 **0 红**，**一条断言都没改**。

**★ 怎么分辨**："**红得又多、又不像自己改的**" ⇒ **先 clean 再跑**，
**别先怀疑自己的改动**。自查一条命令就够：

```bash
ls plugin-checkitem/build/plugin-jars/ | grep '^nmlite-'   # 有输出 = 旧产物在场
```

实测：`.worktrees/topo`（10-10 的旧工作树）里还有 **7 个** `nmlite-*`；
该清理过的 worktree（`.worktrees/criteria`，t30 里 clean 过）为 **0**。

## 文档索引

| 文档 | 内容 |
|---|---|
| **[`docs/内网验证清单.md`](docs/内网验证清单.md)** | **内网/真机待验证项**（怎么取、取回来改什么） |
| [`docs/运行与运维.md`](docs/运行与运维.md) | 跨平台构建、分发结构、运维模型、配置、未闭合项 |
| [`docs/Agent集成设计.md`](docs/Agent集成设计.md) | **DSH 作为 Agent 面**的集成设计（对规格的三条补充约束，待维护侧确认） |
| [`docs/P2-验收清单.md`](docs/P2-验收清单.md) | P2 验收标准、集成约束、基线数字、检查工具自身的坑 |
| [`docs/P1-一致性核对.md`](docs/P1-一致性核对.md) | P1 的 21 条一致性问题 |
| [`docs/HostKeyProbe-取指纹入口.md`](docs/HostKeyProbe-取指纹入口.md) | **「只做 KEX、不认证」的取指纹入口**（加设备时「先看指纹、再输密码」的接口与语义） |
| [`docs/Agent动态管理OXC-设计.md`](docs/Agent动态管理OXC-设计.md) | **前端动态管理 OXC 的契约设计**（设备表 / 凭据库 / 信任流 / 12 路由 / 删 §9.7 的替代说明） |
| [`docs/巡检进度-设计.md`](docs/巡检进度-设计.md) | 巡检**真进度**（分母 = 4 步取数）：进度路由规格、单调与收敛、为什么轮询不做 SSE |
| [`docs/handoff/`](docs/handoff/) | 各模块的交接记录 |
| `DOC-EXCHANGE.md` | 与文档维护侧的双向通道（**gitignore，不进仓库**） |
| `goal-V2.2.md` | **交付规格（唯一权威）**——由维护侧同步，勿直接改 |
