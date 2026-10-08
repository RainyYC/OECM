# P1 协作说明（A / B / C）

> 本文件是 P1 并行开发的**操作手册**。开工前必读，尤其「构建纪律」一节——
> 违反它不会报错，只会让别人的构建随机失败。

## 0. 你的工作树

三个成员各自在**独立 git worktree** 中工作，写范围物理隔离，不会互相踩：

| 成员 | 工作树 | 分支 | 写范围（严格遵守） |
|---|---|---|---|
| A 解析器 | `.worktrees/parser` | `p1-parser` | `southbound/src/main/kotlin/**/parse/`（+ 必要时 `transport/`） |
| B fixtures | `.worktrees/fixtures` | `p1-fixtures` | `southbound/src/test/**`、`southbound/src/test/resources/fixtures/**` |
| C 核对 | `.worktrees/audit` | `p1-audit` | `docs/` 仅此一处，**不碰任何代码** |

⚠️ **不要跨范围写文件**。若你认为必须改别人范围的文件，停下来发消息给 Lead，不要自行修改。
写范围重叠在 git 里不会报错，只会在合并时变成冲突和返工。

## 1. 构建纪律（最重要）

**三个 worktree 共享同一份 Gradle 缓存**（`.gradle-home` 软链到主工作区），
这样省去各自约 4 分钟的冷下载。代价是：

> ⚠️ **同一时刻只允许一个成员跑 `./gradlew`。**

共享缓存意味着 Gradle daemon 注册表、依赖缓存、文件锁都共享。两个进程同时构建会
争抢同一把锁，表现为随机失败或长时间卡住，**而且失败信息不会指向真正原因**。

具体做法：
- 动手写代码 → 随便并行，不影响任何人。
- 要跑构建 → 先跑 `./gradlew --stop` 会在别人构建时打断他，**不要这么做**。
  正确做法是**等**：若 `./gradlew build` 卡住或报锁相关错误，隔 30 秒重试一次，
  连续三次失败再找 Lead。
- 提交前**必须**至少成功跑过一次 `./gradlew :southbound:test`。

另外注意：**`~/.gradle`、`~/.kotlin`、`~/.cache` 在本机都是只读文件系统**，
所以 `gradlew` 被包装过（重定向 `GRADLE_USER_HOME`），且 `gradle.properties` 里
强制 `kotlin.compiler.execution.strategy=in-process`。若你看到
`Failed to load native library 'libnative-platform.so'` 或 Kotlin daemon 连接失败，
**不要去查 native 库、不要换 Gradle 版本**——那是包装层被绕过了，
应当通过 `./gradlew`（而非直接调 `gradle`）构建。

## 2. 契约已冻结，不要改

以下类型是 A/B 的**编译期契约**，已由 Lead 冻结。你们只消费，不改：

- `southbound-model`：`Component` / `OpticalPort` / `OpticalPower` / `Threshold` /
  `SentryConfig` / `CrossLink` / `Alarm` / `CheckResult` / `DeviceSnapshot` / `DeviceRef`
  及全部枚举（§13.2 冻结版）
- `southbound/parse/NetconfXmlParser.kt`：`NetconfXmlParser` / `ParseOutcome` /
  `ComponentsParseResult` / `ParseException`
- `southbound/transport/NetconfTransport.kt`：`Rpc` / `Reply` / `NetconfTransport`

**若契约有缺陷**：不要自行改动。发消息给 Lead 说明问题与建议，
由 Lead 统一改（因为改契约会让两边同时编译失败，必须一次改对）。

### `missingPaths` 键格式（A/B 的核心解耦点）

格式固定为 `"componentName|leafPath"`，例：

```
PORT-1-1-SR1|optical-port/state/input-power
```

**唯一构造入口**是 `MissingPathKey.of(componentName, leafPath)`。
⚠️ **禁止手写字符串拼接**——双方各自拼串就等于解耦点失效，
且 `of()` 会拒绝空值与含分隔符的输入，手写拼串会绕过这层保护。

## 3. 三条最容易做错的事（§13 / §4 反复强调）

### 3.1 单位：0.1dBm → dBm 必须走 BigDecimal

`thresholds` 的 high/low-threshold-val、`infiber/outfiber` 的 absolute/relative-atten
都是 **0.1dBm**，在**解析层**立即 ÷10。

⚠️ 必须用 `BigDecimal.movePointLeft(1)`，**不要先转 Double 再除**：
`60.0 → 6.0` 恰好可精确表示，但 **`134.0 → 13.4` 无法用二进制浮点精确表示**。
若走 Double，`assertThat(x).isEqualTo(13.4)` 会失败。

反例样本 `PORT-1-1-256`：`input-power = -60.0`（**dBm**）而同一响应中
`infiber-absolute-atten = 60.0`（**0.1dBm** = 6.0 dBm）。
**两者是不同物理量（功率 vs 衰减），数值相等属快照巧合**，不得据此断言同源、
也不得用同一个解析函数处理（§1.4-6）。

### 3.2 缺失语义：双向静默失效

这是本阶段**最危险**的失效模式，因为它**不抛异常**：

| 错误实现 | 后果 |
|---|---|
| 把「叶不存在」补成 `-60.0` | 检查项 3 全部「通过」——漏报 |
| 把「值 = `-60.0`」当成缺失 | 检查项 3 永远判不出异常——漏报 |

正确语义：
- 叶**节点不存在** → 模型字段 `null` **且**命中 `missingPaths`
- 叶**存在且值 = `-60.0`** → 这是**真实测量值**「无光」，原样保留，**不**命中 `missingPaths`

⚠️ 还有第三态：字段为 `null` 但**未**命中 `missingPaths` —— 表示该端口角色
**本就没有**这个叶（如 MON 口无 `output-power`，§13.1-3）。这与「本次未返回」不同，
检查项的处置也不同。

### 3.3 交叉：方向 + cross-mode 感知

`ONE_WAY` 的**返向 `dst-src-state=LINK_DOWN` 是设计正常态，不是故障**（§4.5 实测）。
不区分方向 → ONE_WAY 业务**全量误报**。

且 **absent ≠ LINK_DOWN**：整条 link 缺席 = 无交叉；link 存在时两个 state 叶恒在。

## 4. 提交规范

- **按逻辑单元提交，不要每步一 commit**；单笔控制在 **200~1000 行**。
- 提交信息用中文，写清**为什么**这么做，而不只是做了什么。
- ⚠️ 提交信息里**不要用反引号**——本机 shell 会把它们当命令替换执行，
  导致信息丢字（Lead 已踩过两次）。用「」或直接写。
- 提交前确认 `./gradlew :southbound:test` 通过。

## 5. 门禁（Gate）

| 阶段 | 门禁条件 |
|---|---|
| A 开始 | 契约已冻结（已完成） |
| B 开始 | 同上；B **不需要**等 A 写完——B 依赖的是契约，不是实现 |
| 提交前 | `./gradlew :southbound:test` 通过 |
| Lead 验收 | 离线全绿 + 缺失语义正反向 + 三分类 fixture + 端到端跑通 |

## 6. 有疑问时

- 契约/范围/冲突 → 找 Lead，不要自行决定
- 文档与实现冲突 → 记录到 `docs/` 下，不要改 `goal-V2.2.md`（那是交付物）
