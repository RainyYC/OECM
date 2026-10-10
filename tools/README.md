# tools/mutate.py —— 变异驱动

把一条**反复被违反的纪律**（"先提交再变异"）从"人记得"改成**工具强制**。
本会话同一类事故发生过四次（变异还原时 `git checkout --` 把未提交的改动一起抹掉，
其中一次丢了 511 行）。

---

## 四句话（先看这个）

**① 为什么必须"先提交"**
本工具用 `git checkout --` 还原变异，而它只还原**已提交**的内容。
工作区里任何未提交的改动都会被一起抹掉——本会话已经这样丢过四次。
故工具把它变成**前置条件**：`git status --porcelain` 非空就**拒绝运行**（退出码 2），
并把当前改动列出来，而不是"提醒一句然后照跑"。

**② 编译失败为什么不算"被捕获"**
变异写错（引用不存在的成员、括号不配对）会让**编译**失败，测试根本没跑；
此时的"红"只会来自**残留的旧结果**，而不是"断言有牙"。把它记成"被捕获"是假读数
（本会话踩过）。故工具**先编译再跑测试**，编译不过判 `invalid`、明确写"不计入结果"、
并且**不跑**测试命令。

**③ "绿"（变异存活）为什么是**有价值的结果**
测试全绿意味着：把这行代码改坏，**没人发现** ⇒ **断言没覆盖到这条路径**。
这是发现缺口的信号，不是工具失败。故工具给它一条显著横幅，并说明处置
（补一条会红的断言；补不上就问"它真的被测到了吗"）。
⚠️ 一处**例外**要说明：**改注释/改文案**这类变异存活是**预期的**——本来就没有断言该覆盖它
（t36 就是拿"只改一行注释"复现旧缺陷的：它**应当**报存活）。故 `--what` 要写清"这条变异想验什么"，
判断存活是否有价值时看它，而不是只看"绿"。
退出码上默认也算"正常完成"（0）；CI 想抓它就用 `--fail-on-survived`（那时返回 1）。

**④ 怎么读那个日志**
每次调用往 **`<git 目录>/mutate-log.jsonl`** **追加一行 JSON**（只追加、不改写：
它是"这些变异真的跑过"的证据）。"git 目录"由 `git rev-parse --absolute-git-dir` 给出——
**在 `git worktree` 里它是 `/主仓库/.git/worktrees/<名字>`，不是 `<仓库>/.git`**
（worktree 里 `.git` 是**文件**）。这样每个 worktree 有自己的日志，且日志不弄脏工作区
（否则下一次调用会被它自己的工作区检查拒掉）。读法：

```bash
python3 tools/mutate.py log            # 打成表，并单独点出"存活"的那些（= 待补的缺口）
cat .git/mutate-log.jsonl              # 原始行（每行一条：ts/name/what/test/files/compile/verdict/failures/executed）
```

---

## 调用形态（真实例子）

```bash
# 1) 单处替换（最常用）：把实现改坏，看断言抓不抓得住
python3 tools/mutate.py run \
  --name "AM6 命令在引擎之外额外发 RPC" \
  --what "端到端只允许三次 RPC（§2/§4.8 禁止逐口）" \
  --file app/src/main/kotlin/com/nmlite/app/CheckRun.kt \
  --replace 'val report = try {' \
  --with 'runBlocking { plan.runs.forEach { transport.rpc(Rpc("x", "y")) } } // MUTATION
            val report = try {' \
  --test ':app:test'

# 2) 多处/多文件：用补丁脚本（脚本自己去改；**还原仍由本工具负责**）
python3 tools/mutate.py run --name CM7b --patch build/clpatch-CM7b.py --test ':plugin-loader:loaderTest'

# 3) 给非 Gradle 的测试用（本工具自己的测试就是这么跑它自己的）
python3 tools/mutate.py run --name T-guard --file tools/mutate.py \
  --replace 'if dirty:' --with 'if False:' \
  --test-cmd 'python3 -m unittest discover -s tools/tests' \
  --compile-cmd 'python3 -m py_compile tools/mutate.py'
```

⚠️ **调用者不要写"还原"那一步**——还原由工具负责（这正是事故来源）。
工具用 `git diff --name-only` 自己算出改过哪些文件，还原后还会**校验**工作区是否干净。

### 参数

| 参数 | 说明 |
|---|---|
| `--name` | 变异名（写进日志；建议自带出处，如 `AM6`/`t28`） |
| `--what` | 这次变异想验什么（写进日志给人看） |
| `--file` + `--replace` + `--with` | 单处替换。⚠️ 原文必须**恰好出现一次**，否则拒绝（出现两次说明你描述的位置不唯一，改了别处而报告说改了这处） |
| `--edit FILE OLD NEW` | 多处变异，可重复 |
| `--patch <脚本.py>` | 复杂变异；脚本以仓库根为工作目录执行（相对路径按仓库根解析） |
| `--test ':app:test'` | 测试任务；自动加 `--offline … --rerun-tasks`，并推导编译门 `:app:compileTestKotlin` |
| `--test-cmd '<命令>'` | 覆盖 `--test`（非 Gradle 的测试用） |
| `--compile-cmd '<命令>'` | 编译门，可重复（覆盖自动推导） |
| `--results-dir <目录>` | 测试结果目录（XML 判据的来源，可重复）。默认按 `:模块:任务` 推 `模块/build/test-results/任务`；跑之前会**删掉里面的旧结果** |
| `--verdict-source {'{auto,xml,text}'}` | 裁决依据：`auto`（默认）=有 `--test` 读结果 XML、否则读收窄后的文本；`xml` 只认 XML；`text` 只读文本（非 Gradle 场景） |
| `--fail-on-survived` | 变异存活时返回 1（CI 用） |
| `--repo` / `--log` | 仓库路径（默认当前仓库）／日志路径（默认 `.git/mutate-log.jsonl`） |

### 退出码

| 码 | 含义 |
|---|---|
| 0 | 工具正常完成（结局看输出/日志的 `verdict`：`captured` 红 / `survived` 绿 / `invalid` 无效） |
| 1 | **变异存活**（仅在 `--fail-on-survived` 时）——它是**发现**，不是工具失败 |
| 2 | 拒绝运行：工作区不干净（**先提交再变异**）★ 本工具存在的首要理由 |
| 3 | 变异无效：编译失败，不计入结果 |
| 4 | 还原后工作区仍不干净（`git checkout --` 管不到未跟踪文件） |
| 5 | 用法错误（缺参数、替换文本不唯一等） |

---

## 它挡住了哪些坑（与事故一一对应）

| 坑（真实发生过） | 挡它的那一条行为 |
|---|---|
| 还原时抹掉**未提交**的改动（4 次，含一次 511 行） | 开工前 `git status --porcelain` 非空 ⇒ 拒绝运行（退出 2，并列出改动） |
| **过期 XML**：没重跑就读到上次结果，得出"声明数≠执行数"或"被捕获"的假结论 | 强制 `--rerun-tasks` **且**跑前删掉结果目录；输出里标注"本次结果非缓存" |
| **编译失败被当成"被捕获"**：那一轮的红来自残留结果（t30 记录过） | 先编译；编译失败 ⇒ `invalid`（退出 3）、**不跑测试**、明写"不计入结果" |
| **测试没跑起来的红被当成"被捕获"**（本工具自己在 t34 踩过：`unittest discover` 的默认 pattern 是 `test*.py`，文件名不匹配就发现 0 条并以非零码退出） | 识别 `Ran 0 tests` / `no tests found` / `NO-SOURCE` / `Test events were not received` ⇒ 判 `invalid`，"不计入结果" |
| **裸 `NO-SOURCE` 子串 ⇒ 对任何 Gradle 目标恒报"无效"**（t36：内网成员报告 + Lead 实测复现。Gradle 给每个"没有 Java 源"的任务都打 `> Task :x:processResources NO-SOURCE`，于是任何 Gradle 运行都命中它） | 判据改读**机器可读**的结果 XML（`tests` 求和，0 条 ⇒ invalid），并区分"XML 不存在"与"XML 里 tests=0"；文本判据收窄（裸 NO-SOURCE 已删，只认 `> Task …:test… NO-SOURCE`） |
| **在 git worktree 里写日志崩掉**（本工具自己在 t34 踩过：worktree 的 `.git` 是文件，拼 `<repo>/.git/...` 会 `FileExistsError`，而它发生在 finally 里 ⇒ 退出码变 1、日志一行没写） | 日志路径由 `git rev-parse --absolute-git-dir` 决定；并有专门的 worktree 用例 |
| 还原"看起来做了"但工作区其实没干净 | 还原后**断言** `porcelain` 为空；不干净 ⇒ 退出 4 并指出哪些是未跟踪残留 |
| "这次变异真的跑过吗"没有证据 | 日志只追加不改写（放在 `.git/` 里，不弄脏工作区） |

---

## 判据的已知易错点（**同一处栽了三次**，读之前请先读这节）

裁决"这次变异算不算被捕获"这件事，本工具**三次**栽在同一个病灶上：
**判据靠读文本，而文本里有无关的噪声**。

| 第几次 | 症状 | 方向 | 改法 |
|---|---|---|---|
| ① | `unittest discover` 的默认 pattern 是 `test*.py`，文件名不匹配 ⇒ 发现 0 条 ⇒ 退出非零 | 假**红**（报"被捕获"而什么都没验） | 识别 `Ran 0 tests` 等标志 ⇒ 判 `invalid` |
| ② | `git worktree` 里 `.git` 是**文件** ⇒ 日志路径的 `mkdir` 抛 `FileExistsError`（还发生在 `finally`） | 崩（退出码变 1、日志没写） | 日志路径改由 `git rev-parse --absolute-git-dir` 决定 |
| ③ | 判据里有裸 `NO-SOURCE`，而 Gradle **每个"没有 Java 源"的任务**都打它 | 假**无效**（对**任何** Gradle 目标恒报"变异无效"） | Gradle 判据改读**结果 XML**；文本判据收窄 |

**今后的方向（写在这里当约束）**：
1. **优先机器可读信号**。Gradle 结果读 `build/test-results/**/*.xml` 的 `tests`/`failures`/`errors`；
   退出码、XML 的存在性与 `tests=0` 是三个**不同**的事实，要分开报。
2. **文本启发式只在没有机器可读信号时用**，且必须**收窄到不易被无关噪声命中的形状**
   （例如必须匹配"**测试任务自己**被标 NO-SOURCE"，而不是裸 `NO-SOURCE`）。
3. **任何新的判据都要配一份真实样本 + 一份负向对照**（见下节的覆盖表）。

### 覆盖表：哪些路径有**真实**覆盖，哪些只有 shim 覆盖

| 路径 | 覆盖方式 | 证据 |
|---|---|---|
| **Gradle 判据（XML 求和）** | ✅ **真实** | `tools/tests/fixtures/` 里是**真实 Gradle 产物**：`gradle-plugin-api-test-ok.txt`（含 6 处 `NO-SOURCE` 噪声）、`gradle-plugin-api-test-red.txt`（真实的 `32 tests completed, 4 failed`）、`gradle-no-tests-ran.txt`（真实的 `No tests found for given includes`，且**不产出 XML**）、`xml-ok/`、`xml-red/`。判据用例直接喂这些样本，另有一次**真跑** `:plugin-api:test` 的端到端 |
| **文本判据（非 Gradle）** | ✅ 真实输出样本 + shim 触发 | 同一批 fixture 走 `--verdict-source text` |
| **工作区检查 / 编译门 / 清旧结果 / 还原校验 / 日志** | ⚠️ 只有 **shim** 覆盖 | 用 `red.sh`/`green.sh`/`badcompile.sh` 冒充测试与编译命令。它们验的是**驱动自身的行为**，与"跑哪个测试框架"无关；⚠️ 但它们**不会**产生真实 Gradle 输出——**不要**把它们当成"Gradle 路径已验证" |
| **git worktree 模式** | ✅ 真实 | 用例真的 `git worktree add` 一个 worktree 再跑 |
| **默认命令形态（`--test` 推导 + `--rerun-tasks` + XML 判据）** | ⚠️ 假 `gradlew` shim | 它记录收到的参数并写出结果 XML。验的是"驱动传了什么、读了什么"，不是 Gradle 本身 |

> ⚠️ 上一轮 29 例里有 19 例全是 shim 覆盖，于是**"Gradle 输出里有 `NO-SOURCE` 噪声"这件事在测试环境里根本不存在**——
> 19 例全绿，而那工具对任何 Gradle 目标不可用。**测试环境的保真度决定它能发现什么。**

## 测试它自己

```bash
python3 -m unittest discover -s tools/tests -v      # 29 例，秒级（文件名以 test_ 开头，默认 pattern 即可发现）
```

⚠️ **每条用例都在独立的临时 git 仓库里跑**（`git init` 到临时目录并提交），
不用主仓库：这个工具会执行 `git checkout --`，拿它去动真仓库就是在用"会丢工作"的工具
测它自己——某条用例写错就赔上别人的未提交代码。
测试用几个 shim 脚本冒充测试/编译命令（被测的是**驱动的行为**，与跑哪个测试框架无关），
另有一条用例用假的 `gradlew` 验证真实默认路径（`--rerun-tasks` 与编译任务推导）。
