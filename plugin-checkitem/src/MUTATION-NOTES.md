# 变异验证记录（plugin-checkitem）

> "断言看起来完全正确、实际什么都没验证"是这类模块最常见的失效。故本文件记录：
> **把实现改坏 → 确认断言真的会红 → 还原**。表格里的"变红的断言"是从
> `plugin-checkitem/build/test-results/test/*.xml` 与 Gradle 输出里逐条抄下来的，不是推断。

驱动器：`python3 .mut/driver.py`（跑完即删，见文末"过程纪律"）。基准：**65 用例全绿**。

| # | 变异（把实现改坏的方式） | 违反的红线 | 变红的断言（条数） |
|---|---|---|---|
| M1 | 判据阈值硬编码：`val threshold = -60.0`（取代"从配置取、缺了就抛"） | §15 红线 4 | 4（`配置里没有阈值 → 当场拒绝`、`改配置能改变结论`、`override 阈值同样来自配置`、`override 规则缺阈值 → 拒绝`） |
| M2 | 把 `CrossVerdict.CrossDown` 的结果状态由 `FAIL` 改成 `SKIPPED_IDLE_CROSS` | §2 / §13.3-4 | 3（`交叉 DOWN → 单独立项上报`、`TWO_WAY 一端 DOWN 即上报`、`ONE_WAY 前向 DOWN 上报`） |
| M3 | 不分方向、不看 `cross-mode` 的朴素判定（任一方向 `DOWN` 即上报） | §13.3-1（方向感知） | 5（含 ★`ONE_WAY 返向 dst-src=LINK_DOWN 不得误报`、`交叉活跃 → 跳过`、`交叉读不到 → DATA_MISSING`、`本口 link-state 不参与判定`） |
| M4 | `opticalPort?.inputPower ?: OpticalPower(-60.0)`（把缺失当成"无光"） | §13.1-2 | 2（★`叶缺失 != 无光`、`missing_data_policy 三种处置可切换`） |
| M5 | `run` 里 `filter { it.status != SKIPPED_ROLE }`（把跳过静默丢掉） | §15 红线 3 | 4（★`候选端口一个都不能消失`、`ST1-4 → SKIPPED_ROLE`、`1-11 MONT/MONR → SKIPPED_ROLE`、`SR/MON 分流`） |
| M6 | `roleOf` 里按名字猜角色（`if (port.contains("-SR")) SR1`） | §15 红线 5 | 2（★`角色判定来自配置…未知口返回 null（不猜）`、`SR/MON 分流`） |
| M7 | 清空 `META-INF/services/com.nmlite.plugin.Plugin` | §6.3 热插拔 | 2（★`ServiceLoader 能在运行时发现本插件`、`SPI 声明内容逐字正确`） |
| M8 | `onStop` 里加 `check(lifecycle == STARTED)`（假设 onStart 成功过） | §6.3 半启动 | 1（★`onStop 必须能在【半启动】状态被调用`） |

结论：**8 个变异全部被现有断言捕获，没有一个逃逸**。其中 M3 是最关键的一条——
朴素的"任一方向 DOWN 即上报"写法看起来完全合理，但它会让 `ONE_WAY` 业务的返向
`dst-src-state=LINK_DOWN`（设计正常态）变成全量误报（§13.3-1 的原话：
"若不区分方向，ONE_WAY 业务会全量误报"）。

## 过程纪律（两条都是踩过的坑）

1. **备份放在工作区内的 `.mut/`，不放 `/tmp`**。本沙箱的 `/tmp` 在 bash 调用之间会被清掉，
   曾导致"`cp` 还原静默失败、两个变异叠加运行"——那次得到的"变异结果"是无意义的
   （session 模块交接记录的坑 2）。驱动器在每次变异后都会：
   - `grep MUTATION` 确认残留数为 0；
   - `cmp` 逐字节比对还原后的文件与备份。
2. **变异必须一次只施加一个，且每个变异都跑完整测试任务**（而不是只跑"它应该影响的那一条"）。
   只跑一条会让"变异顺带破坏了别处"这件事看不出来。上表里 M1/M2/M3/M5 各自红了 2~5 条断言，
   正是这种连带影响的记录。

## 没有做变异验证的部分（明确声明）

- `southbound-model` 的 `CrossClassifier` 本身：分类逻辑的变异验证属该模块的责任，
  本插件**复用**它而不重写（§13.3 的实现是唯一依据）。本插件的变异 M3 证明了
  "只要不绕开它，方向感知就是有效的"。
- 真机行为（§11 C1/C2/A6 的待验项）：与设备相关的事实，测试里没有真机样本可依赖，
  本文件不假装验证过。

---

# 第二轮：检查项 1 / 2 / 10（2026-10）

基准：**144 用例全绿**（本轮新增 79 条）。驱动器：`plugin-checkitem/build/mut/driver.py`
（跑完即删；还原一律 `git checkout --`，每个变异后校验 `git status --porcelain` 对相关文件干净，
且每个变异都跑**完整**的 `:plugin-checkitem:test` 而不是只跑"它应该影响的那一条"）。

| # | 变异（把实现改坏的方式） | 违反的红线 | 变红的断言（条数） |
|---|---|---|---|
| M1 | 检查项 1：把 §1.2 的板型码表写进代码，配置表被旁路 | §15 红线 4 | 1（★`换掉配置里的期望板型码 → 结论随之改变`） |
| M2 | 检查项 1：`state/description` 缺失当 PASS | §13.1-2 | 2（`缺失 → DATA_MISSING`、`缺失处置可由配置改变`） |
| M3 | 检查项 2：把 `ACTIVE` 写死进代码（忽略配置的比较方式） | §15 红线 4 / §11.2-B2 | 2（★`同一快照、只改比较方式 → 结论相反`、`白名单含 STANDBY → 由 FAIL 变 PASS`） |
| M4 | 检查项 2：`oper-status` 缺失当 PASS（忽略 missing_data_policy） | §13.1-2 | 3（`缺失 → DATA_MISSING`、`policy 改变处置`、`显式名单的板不消失`） |
| M5 | 检查项 10：缺失的灭灯 property 当 PASS | §13.1-2 | 4（★`交叉活跃+属性缺失 → DATA_MISSING`、两条缺失用例、`policy 改变处置`） |
| M6 | 检查项 10：未知取值静默当 false（"0" 算灭灯正常） | §13.1-2（§13.2 的 properties 注释点名） | 1（★`取值既不是 true 也不是 false → FAIL`） |
| M7 | 检查项 10：没有角色规则的口判 FAIL（而不是 SKIPPED_ROLE） | §15 红线 3 / §1.3 | 3（★`网管口 → SKIPPED_ROLE，绝不 FAIL`、`无角色规则 → SKIPPED_ROLE`、`改 role_rules 改范围`） |
| M8 | 检查项 10：顺手把交叉感知接进来（用交叉状态改判灭灯结论） | §2 / §13.3（不得互为代理） | 2（★两条交叉独立性用例） |
| M9 | `BaseCheckItemPlugin.onStop` 加 `check(lifecycle == STARTED)` | §6.3 半启动 | 1（★`onStop 在半启动状态可用`） |
| M10 | 把三个新插件塞进主 jar 的 SPI 声明（一个 jar 声明四个插件） | §6.3 热插拔 | 2（★`主 jar 的 SPI 声明仍只有一行`、检查项 3 的 SPI 逐字断言） |

结论：**10 个变异全部被现有断言捕获，没有一个逃逸**。两条最值得记的：
- **M3**：把 `ACTIVE` 写进代码看上去完全合理（§14.3 的示例里就是这么写的），
  但它让"判 == ACTIVE 还是 ∈ 白名单"这个待验问题**无法由配置裁决**——
  而这正是 §11.2-B2 卡住检查项 2 可验收性的原因。
- **M8**：把交叉状态接进灭灯项会让"两套独立检测"在实现里退化成一套，
  且症状是静默的（灭灯正常但交叉 DOWN 的口被判 SKIPPED，报告里只是少了几条）。

## 本轮未做变异验证的部分（明确声明）

- **`in_whitelist` 这一 kind 是否该进 §14.1 闭集**：属文档/schema 决策（§11.2-B2 的前提），
  不是实现缺陷；本实现两种形态都提供，由配置选择。
- **`role_rules`/`not_applicable_ports` 的解析**：已在第一轮（M6 等）与本轮 M7 间接覆盖
  （角色来自配置、闭集外角色拒绝）；其逐条拒绝路径由 `CheckConfigValidationTest` 覆盖。
