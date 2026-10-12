# HANDOFF — t56「静态扫描的范围：只认本仓库跟踪的文件」

> 成员：`scan-dev`　分支：`p6-scannet`（基于 `e20c958`，**已并入** `master` `e2ad089`）
> 工作树：`/home/rainy/NMLite/.worktrees/scannet`
> 写范围（未越界）：`app/src/test/**` + `docs/**`；**没动 `tools/**`，没改任何 `src/main`**。

---

## 0. 一句话

两张"静态扫描网"原来用 `Files.walk(仓库根)` 找源码 —— **它不看 `.gitignore`**，
于是把 `.worktrees/<别的分支>` 的副本当成「本仓库的源」扫了进来，进而
**同一个提交：CI 绿、本地红**（结论取决于这台机器上恰好有哪些目录）。
⇒ 扫描范围改成 **`git ls-files`（本仓库跟踪的文件）**。

它是**假警报**，而本仓有明文纪律：**检查工具的假警报会训练人忽略警告**。
Lead 已经因此中过一次：连续几轮只看"声明数 == 执行数"，**没注意构建其实是失败的**。

---

## 1. 症状与复现

主工作区（`master` `e2ad089`）跑 `:app:test`，两条网都红（本次实测原文，截取）：

```
MarkerWhitelistScanTest > ★★ 全仓 main 源：带记号的字面量必须全被白名单解释 FAILED
  AssertionFailedError: main 源里出现**未被白名单解释**的记号…
      .worktrees/mockdev/plugin-checkitem/src/main/kotlin/com/nmlite/checkitem/PortUsageCheckItem.kt:393  "…**不在布纤登记中** ⇒ FAIL。…"
      .worktrees/copyload/session/src/main/kotlin/com/nmlite/session/NetconfXml.kt:192  """<([A-Za-z]…
      …（200+ 条，全部在 .worktrees/ 里）

StatusConsumerNetTest > ★★ main 源里的 CheckStatus 消费者清单是钉死的 FAILED
  expected: <[app, southbound-model, plugin-checkitem]>
  but was: <[app, southbound-model, .worktrees, plugin-checkitem]>
  at StatusConsumerNetTest.kt:324
```

★ 第二条的红法最直观：多出来的那个"**模块**"就叫 **`.worktrees`**。

---

## 2. 根因

```kotlin
// 旧（两处都这样，MarkerWhitelistScanTest 一处 + StatusConsumerNetTest 一处）
Files.walk(root)                       // ← 从仓库根【整棵】遍历，不看 .gitignore
    .filter { … endsWith(".kt") }
    .filter { … contains("/src/main/kotlin/") }   // ← 于是 .worktrees/<别的分支> 也收进来
```

`.worktrees/` 确实是 gitignore 的（`.gitignore` 的「git worktree」段）——
**但 `Files.walk` 不看 gitignore**。
不只是"不干净"：`.worktrees/<branch>` 是**另一个分支的内容**，
拿它判断"本分支的源干净"**在定义上就是错的**。

---

## 3. 选 A（跟踪清单），不选 B（排除目录清单）

| | A：`git ls-files` | B：`Files.walk` + 排除 `.worktrees`/`build`/… |
|---|---|---|
| 权威性 | ★ 它就是"本仓库的源"的定义 | 是"我以为的本地垃圾清单" |
| 新目录（`dist/`、`.probe-run/`、`.bundle-out/`、`.deploy-simXXX`、变异产物…） | 天然不在清单里 | **每加一个都要记得补**，漏了复发 |
| 漏了会怎样 | 不会漏 | **漏了不会有任何提示** ⇒ 又变回"本地红、CI 绿" |
| 代价 | 测试依赖 `git` 可用 | 无依赖 |

选 **A**。本仓历史上已经出现过 `dist/`、`.probe-run/`、`.bundle-out/`、`.deploy-simXXX`
这类新目录 ⇒ **B 的清单注定过时**，而且过时的后果与本次缺陷一模一样。

⚠️ 代价的处置：git 不可用 / 命令失败 / 超时 ⇒ **`AssertionError`（大声失败）**，
不静默退化回 `Files.walk`、也不 `skip`（"扫不到 ⇒ 恒绿"比红更糟）。
⚠️ 另加一道：跟踪清单规模 < 100 ⇒ 直接报"**清单不可信**"（防"空清单 ⇒ 假绿"）。

---

## 4. 「两边都成立」的原始输出（本次核心验收）

### 4.1 免疫侧：`.worktrees/` 里放**带记号**的 `*/src/main/kotlin/*.kt` ⇒ 仍绿

夹具（未跟踪、在仓内，`.worktrees/fake-branch/`）：

```
.worktrees/fake-branch/app/src/main/kotlin/com/oecm/app/FakeFromOtherBranch.kt
    const val TEXT = "这条文本里有**强调记号**，来自另一个分支的工作区副本"
.worktrees/fake-branch/app/src/main/kotlin/com/oecm/app/FakeConsumer.kt
    val status: CheckStatus = CheckStatus.PASS
```

```
$ ./gradlew --offline :app:test --tests 'com.oecm.app.MarkerWhitelistScanTest' \
                               --tests 'com.oecm.app.StatusConsumerNetTest' --rerun-tasks
MarkerWhitelistScanTest > ★★★ 扫描范围只认跟踪清单：仓内【未跟踪】的 src/main/kotlin 副本不得被扫进来 PASSED
MarkerWhitelistScanTest > ★★ 全仓 main 源：… PASSED
StatusConsumerNetTest  > ★★ main 源里的 CheckStatus 消费者清单是钉死的 PASSED
（11 例全 PASSED）
BUILD SUCCESSFUL in 54s
```

**反向对照**（证明夹具真的有牙、不是"扫不到所以绿"）：
把 `MarkerWhitelistScanTest` 换回 `master` 的旧版（`Files.walk`），**同一份夹具**下：

```
MarkerWhitelistScanTest > ★★ 全仓 main 源… FAILED
      .worktrees/fake-branch/app/src/main/kotlin/com/oecm/app/FakeFromOtherBranch.kt:5
      "这条文本里有**强调记号**，来自另一个分支的工作区副本" ==> expected: <true> but was: <false>
4 tests completed, 1 failed / BUILD FAILED in 13s
```

### 4.2 有牙侧：**真源**里放未白名单的记号 ⇒ 必红

**B-1 改一个已跟踪的 main 文件**（临时追加一行，跑完 `git checkout --` 还原）：

```
app/src/main/kotlin/com/oecm/app/Cli.kt:266  "t56 探针：真实 main 源里的**未白名单记号**"
    ==> expected: <true> but was: <false>
5 tests completed, 1 failed / BUILD FAILED in 22s
```

**B-2 新增文件并进跟踪清单**（`git add` 之后）⇒ **两条网都红**：

```
MarkerWhitelistScanTest > ★★ 全仓 main 源… FAILED
    app/src/main/kotlin/com/oecm/app/T56Probe.kt:8  "t56 探针：**未白名单记号**（新文件）"
StatusConsumerNetTest  > ★★ main 源里的 CheckStatus 消费者清单是钉死的 FAILED
    app 的 CheckStatus 消费者清单变了：新增文件必须分类并登记：
    多出来=[app/src/main/kotlin/com/oecm/app/T56Probe.kt]，登记了但不存在=[]
11 tests completed, 2 failed / BUILD FAILED in 48s
```

### 4.3 变异验证（`python3 tools/mutate.py run`）

| 变异 | 结果 |
|---|---|
| **M1**：把 `TrackedSources.trackedFiles` 改回 `Files.walk`（即**把本次修复退回原状**） | ★ 被捕获（红）：**1 条失败**，且正是那条**新增的常驻用例**（`scan ignores untracked copies inside the repo`）⇒ 扫描范围又退回文件系统遍历了 |
| **M2**：让跟踪清单**变空**（`return emptyList()`） | ★ 被捕获（红）：**4 条失败**，全部报"`git ls-files` 只列出 0 个文件 —— 跟踪清单不可信（本扫描会因此假绿）" |

M1 的失败原文（把夹具先挪出仓库，以证明**在干净 checkout 上**这条新用例一样有牙）：

```
★★★ 扫描范围只认跟踪清单：仓内【未跟踪】的 src/main/kotlin 副本不得被扫进来（t56 真因）
org.opentest4j.AssertionFailedError: 仓内**未跟踪**的副本被扫进来了：
  […/.scratch/t56-untracked-…/app/src/main/kotlin/com/oecm/app/FakeCopyFromOtherBranch.kt]
  —— 扫描范围又退回文件系统遍历了（t56） ==> expected: <true> but was: <false>
```

⇒ 这就是 **4.4** 那条常驻用例为什么必须存在：原缺陷**只在有 worktree 的机器上**发作，
而它**自己造一份"仓内未跟踪副本"** ⇒ 在干净 checkout 的 **CI 上也**能证明范围没退回去。

### 4.4 新增的常驻用例

`MarkerWhitelistScanTest.scan ignores untracked copies inside the repo`：
自己在 `.scratch/` 里造一份 `<模块>/src/main/kotlin/**/*.kt`（**带记号**、**未跟踪**），
断言它不得进入扫描范围；并反向自证"夹具真在、真带记号、清单真有 100+ main 源"。
用完 `finally` 删除。

---

## 5. 「什么时候开始红的」——结论

**没有"先绿后红"这个转折：该网自诞生起，只要在【主工作区】跑就是红的。**
变的不是代码，是**跑的地方**。

证据链：

| 时间 | 事实 |
|---|---|
| 2026-10-10 11:50 | `.worktrees/copyload/…/NetconfXml.kt` 的 mtime（即那批 worktree 的内容），**已带记号**；`.worktrees/cli` 10-10 12:09 注册 |
| 2026-10-11 21:01:07 | `1be3e62` **该网诞生**。`git show 1be3e62:…MarkerWhitelistScanTest.kt` 证实：**当时就是 `Files.walk` + 逐条精确路径白名单**（与今天同形，`expectedWhitelistSize` 当时就是 6） |
| 2026-10-11 21:38 / 21:58 | `2185af4` 并入 master（t43/t44 + 该网）、`a2489c7` 改名 OECM |
| 2026-10-12 14:35 → 14:38 | **t51** 报 `BUILD SUCCESSFUL in 3m 2s` / 全仓 1212 例 0 失败。它跑在**自己**的 worktree `.worktrees/flaketime` 里 —— **worktree 检出里没有嵌套的 `.worktrees/`** ⇒ 旧代码在那里本来就免疫 |
| 2026-10-12 17:09 | t56 建单（主工作区第一次被明确报告为红） |

⇒ **t51 的绿不是"那时没问题"，而是"那次跑的地方看不见这个问题"。**
CI 同理（干净 checkout，没有 `.worktrees/`）。
**未能找到** 10-11 21:01 ～ 10-12 17:09 之间"主工作区全量构建"的记录 ⇒ 只能证明
**机制上自 21:01 起就是红的**，不能证明"期间没人跑过主工作区构建"。

⚠️ 顺带一个反例，说明"worktree 免疫"只对**正常 checkout** 成立：
本次 t56 的 worktree 里就被人手工放过 `.worktrees/fake-branch/`（见 4.1）——
若不修，**那个 worktree 里的构建也会红**。

---

## 6. 同类扫描：逐条结论

判据：**测试是否从仓库根开始遍历文件系统**。

| # | 位置 | 扫什么 | 结论 |
|---|---|---|---|
| 1 | `MarkerWhitelistScanTest.main sources contain no unexplained markers` | 仓库根 | ★ **有病**（症状见 §1）⇒ **已修** |
| 2 | `MarkerWhitelistScanTest.checker copies match the canonical pattern` | 仓库根（测试源） | ★ **有病，同一个文件里的第二处** ⇒ **已修** |
| 3 | `StatusConsumerNetTest.main source consumers are pinned` | 仓库根 | ★ **有病**（主工作区实测红，多出一个 `.worktrees` 模块）⇒ **已修**。⚠️ 只修 1、2 的话，合并后**主工作区仍然是红的** |
| 4 | `StatusConsumerNetTest.engine does not consume check status` | `root.resolve("engine/src/main")` 固定子树 | 免疫（`.worktrees` 不在任何模块目录里）—— 未改 |
| 5 | `PropertiesPathLintTest.testSourceRoots` | `Files.walk(root, 3)` 找名为 `src` 的目录 | **当前免疫，但靠巧合**：`.worktrees/<branch>/<module>` 正好在第 3 层、且不叫 `src`（副本自己的 `src` 在第 4 层，超出 maxDepth）。⚠️ 谁把 maxDepth 调大、或在模块下加一层，它立刻变成"扫别的分支的测试源"。**未改**（不在本笔症状内）；加固方向：把"扫哪些目录"的依据从**深度**换成 **`settings.gradle.kts` 的模块表** |
| 6 | `AppRuntimeTest` 的 `Files.list(Path.of("."))` | **测试 JVM 的工作目录（模块目录 `app/`）** | 免疫（不是仓库根；且只按文件名筛 `audit.jsonl`） |
| 7 | `PluginEvidenceTest.findCheckItemJar()` | 从 cwd 上溯找 `plugin-checkitem/build/libs` | 免疫：它**故意**会看到兄弟 worktree 的 jar（那是"本机有没有构建过"的正常状态，找不到就跳过），不是"判断本仓库的源干净" |
| 8 | `CheckRunTest` / `CheckFixtures` / `DeviceProfilesTest` / `southbound` 两个 `HostKeyVerification*` | 测试自己的**临时目录** | 免疫 |
| 9 | `plugin-loader` 的 `LoaderTestBase` / `Fixtures` / `FakePluginCompiler` / `JavaPluginPackager` | 测试的**临时目录 / 输出目录** | 免疫 |
| 10 | `session`、`plugin-loader`、`plugin-api` 的 **main** 源里的 `WatchService` | 运行期目录监听（插件目录） | 不是扫描测试，无关 |

（全仓 `Files.walk|Files.find` 的完整清单见 `grep -rn "Files\.walk(\|Files\.find(" --include=*.kt .`，
排除 `.worktrees/` 后共 10 个文件 —— 上表逐条对应。`tools/tests/test_mutate.py` 只 `rglob` 自己的
临时输出目录，也是免疫的。）

---

## 7. 改动清单

| 提交 | 内容 |
|---|---|
| `4596986` | 【captain 代提，防丢】WIP：`mainSourceFiles` → 走 `git ls-files`（前一位执行者遭遇 TRANSPORT 时的落盘） |
| `9216bf7` | 新增 **`app/src/test/.../TrackedSources.kt`**（范围只有一处实现 + 三条理由）；两处扫描改调它；**新增常驻用例**（4.4）；摆平一处缩进 |
| `33d4551` | merge `master`（并入 t55 的 `StatusConsumerNetTest`） |
| `00f9a6d` | 修**第二处病**：`StatusConsumerNetTest` 的消费者清单改走跟踪清单 + 加"登记表必须都在跟踪清单里"的牙 |

新增测试：**1 条**（`scan ignores untracked copies inside the repo`）。
`app` 用例数：基线 **131** → 并入 master 带来的 t55 用例 **6** → 本次 **+1** = **138**（只增不减）。

---

## 8. 边界与残余风险（如实）

1. **未跟踪的新文件不在扫描范围内**（这是 A 方案的**故意**语义：未跟踪文件不属于
   "本仓库的源"，也不在 CI 里）。实测：新文件**未 `git add`** 时两条网保持绿，
   **`git add` 之后**立刻红（§4.2 B-2）。⇒ 若你在**新文件**里写了记号，
   `git add` 之前本网不会红；CI 与提交之后一定红。
2. `PropertiesPathLintTest` 仍是"靠深度巧合免疫"（§6 #5），未改。
3. `git` 缺失时这两张网会**红**（大声失败）而不是跳过 —— CI 里必须有 git（本仓 CI 本来就 checkout）。
