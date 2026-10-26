# mock 改动需求 v3 —— 按 2026-10-26 真机实测对齐（4 项 + 4 条反向验收）

> 给维护 `~/oecm-netconf-mock` 的人/AI。
> 依据：内网 2026-10-26 在真机 `141.61.93.156:830`（OCS `5.103.24.56`）的实测报告，
> 报文、错误码、计时齐全。**所有数字都是真机实测值，不是我推算的。**
>
> 一句话：**这一批改动的作用，是让"今天在真机上炸掉的那类 bug"在 mock 上也能炸。**
> ——我们的哨兵下发连续失败多轮，最后发现是报文多包了一层 `<config>`；而 mock 一路回 `ok`。
> mock 太宽容，等于把我们的 bug 藏起来了。

---

## 0. 为什么必须改（先看这个，否则会改错方向）

真机实测暴露了三件事，mock 现在**一条都没模拟**：

| 真机事实 | mock 现状 | 后果 |
|---|---|---|
| `<config>` 里再嵌一个 `<config>` ⇒ `unknown-element`/`6890776` 整条被拒 | **只取第一个 `<config>` 直接 merge**，照样回 `<ok/>` | 我们报文双层嵌套，mock 全绿、真机全红 |
| 272 口触发后**串行**检测（~1.2s/口），`TESTING` 持续 **4~6 分钟** | 所有口**同时** 1.2s 落定 | 我们以为轮询 1.5s 就够，真机上报告读到一堆 `TESTING` |
| 按口名单过滤的子树 `get`：272 个名字 **~56s**；只选 `components` 整棵 **~4s** | 过滤很便宜，随便过滤 | 我们把 272 个口名塞进轮询过滤器，真机上直接撞 RPC 超时 |

---

## 1. 改动一（最重要）：拒绝嵌套 `<config>`

### 行为
`edit-config` 的 `<config>` 直接子元素里，如果**再出现一个 `config` 元素**，整条拒绝：

```xml
<rpc-reply message-id="…">
  <rpc-error>
    <error-type>protocol</error-type>
    <error-tag>unknown-element</error-tag>
    <error-severity>error</error-severity>
    <error-app-tag>6890776</error-app-tag>
    <error-path>Line number 2.</error-path>
    <error-message xml:lang="en">Node "config" not found in the "ietf-netconf" module.</error-message>
  </rpc-error>
</rpc-reply>
```

- **必须逐字**用上面这句 `error-message`（我们从它认出根因的）。
- `error-tag` = `unknown-element`，`error-app-tag` = **`6890776`**。
- 拒绝后**不得落任何数据**（candidate 保持原样）。

### 为什么不能"宽容一点"
如果把双层 `<config>` 容错掉（比如自动取出内层），我们就**永远发现不了自己的报文错**——
这正是今天发生的事：mock 一路 `<ok/>`，真机整条拒。**mock 的宽容会变成我们的盲区。**

### 反向验收（必须能红）
| 用例 | 期望 |
|---|---|
| `edit-config` payload 双层 `<config>` | `unknown-element` + `6890776` + 上面那句原话；candidate 未被修改 |
| 同一 payload 去掉外层 `<config>` | `<ok/>`，且 `sentry-state` 被置为 `START` 意图 |

---

## 2. 改动二：哨兵检测**串行**落定，不是同时

### 真机实测
- 3 口：约 **1s** 全部落定；
- 272 口：`TESTING` **串行排队**——约 56s 时 544 个状态里仍有 238 个 `TESTING`；
  部分口在 60~120s 仍在 `TESTING`；**约 4~6 分钟全部回 `NORMAL`**；期间无 `FAILED`。
- 即：设备按 **~1.2s/口** 串行执行。

### 要求
```
每个口的 TESTING 持续 testingPerPortMs（默认 1200ms），
但**起点依次错开**：第 i 个口在 i * testingPerPortMs 之后才开始，
总耗时 ≈ 口数 * testingPerPortMs。
```
- 配置：`sentry.serialQueued = true`（默认 true）、`sentry.testingPerPortMs = 1200`；
- 保留 `sentry.testingMs`（同时落定）作为 **fast 档**，供单测用；
- 批量触发时按 `<component>` 出现顺序排队（真机就是按报文顺序）。

### ★ 总耗时：这是**必填**的模拟项，不是"顺手"
客户端要据此给运维**预计耗时**，所以 mock 必须让"总时长随口数线性增长"这件事可被观测、可被断言：

```
总时长 ≈ 触发口数 × testingPerPortMs        （单方向）
        + 报文与切换开销（真机 272 口实测多出 ~10s 量级，可忽略不计）
```
| 口数 | 期望总时长（秒） |
|---|---|
| 1 | ~1.2 |
| 3 | ~3.6（真机实测 ~1s，量级一致） |
| 32 | ~38 |
| **272** | **~5.4 分钟**（真机实测 **4~6 分钟**，含排队抖动） |

⚠️ **不要把"同时落定"当默认**：默认 `serialQueued=true`。
只有显式 `timing.profile=fast` 或单测里才允许同时落定（那是为了跑得快，不是真机行为）。

### ★ 追加要求：中途必须**可观测**（我们要用它探进度）
真机没有"检测作业进度"这类 API，**唯一可观测量就是各口的 `sentry-state`**：
已离开 `TESTING` 的口 / 触发总口数 = 已完成的近似比例。

所以 mock 必须保证：
1. 任意时刻 `get` 能读到**部分口已落定、部分仍在 `TESTING`** 的中间态（这正是串行落定的自然结果，但要确保**每一口的状态独立推进**，不是整批原子翻转）；
2. 落定的口**不再回到 `TESTING`**（单调，客户端据此可判"已落定数只增不减"）；
3. 提供 `GET /api/v1/devices/{id}` 之类的旁路接口**不必要**——我们只从 NETCONF 的 `sentry-state` 读，请以它为准。

**反向验收（新增）**：
| 用例 | 期望 |
|---|---|
| 触发 8 口（serialQueued，每口 1.2s） | 在 t≈2.5s 读一次：应有 **2~3 个口已落定、其余仍 `TESTING`**（不是 0 个、也不是全部） |
| 同上，t≈5s 再读 | 已落定数**严格大于** t≈2.5s 时的数（单调） |
| 已落定的口再读 3 次 | 始终保持终态，**不得回退**到 `TESTING` |

### 为什么
它决定了客户端**只能**把 `TESTING` 当作"进行中"（`PENDING_CONVERGENCE`），
而不能等它变绿。mock 若同时落定，我们会误以为"等 1.5 秒就有终态"。


### 反向验收
| 用例 | 期望 |
|---|---|
| 触发 10 口（serialQueued） | 第 0 口 ~1.2s 落定；第 9 口 ~12s 才落定；期间先落定的口不再回 `TESTING` |
| 触发 272 口 | 触发后立即读：绝大多数仍 `TESTING`；10 分钟内应全落定 |

---

## 3. 改动三：RPC 延迟要像真机（可缩放，默认关）

真机实测（272 口一批）：

| RPC | 3 口 | 272 口 |
|---|---|---|
| `edit-config`（candidate，`out=START`） | 2.2s | **4.8s** |
| `commit confirmed`（confirm-timeout=60） | 0.4s | **13.8s** |
| 子树 `get`：`<components><component><name>×272` | 1.0s | **56.3s** |
| 子树 `get`：`<components/>`（整棵） | — | **4.0s**（677KB） |
| 全量 `<get/>`（无过滤） | — | **5.0s**（865KB） |
| 空 `<commit/>`（确认 pending） | 0.2s | 0.2s |

### 要求
- 配置 `timing.profile = fast | real`，**默认 `fast`**（否则我们跑测试太慢）；
- `real` 档按上表给延迟（延迟 = 基础值 + 口数相关项），至少覆盖三处：
  1. **`commit confirmed` 随口数线性增长**（272 口 ≈ 13.8s）——这一条能抓住"客户端把 RPC 超时设成 10s"这类错；
  2. **按名过滤的 `get` 很慢、整棵 `get` 很快**（56s vs 4s）——抓住"客户端把 272 个口名塞进过滤器"；
  3. `edit-config` 随口数增长（272 口 ≈ 4.8s）。
- ⚠️ 这是**有意的**：mock 变慢不是缺陷，是让客户端的时间预算经得起真机。

### 反向验收
| 用例 | 期望 |
|---|---|
| `timing.profile=real`，客户端 RPC 超时 10s，触发 272 口 | `commit` 阶段**超时**（真机 13.8s）——逼客户端把上限调对 |
| 同上，客户端轮询过滤器带 272 个口名 | 一次轮询 ~56s ⇒ 超出轮询预算 ⇒ 客户端必须改成整棵过滤 |
| 同上，客户端用整棵 `<components/>` | 一次轮询 ~4s ⇒ 正常 |

---

## 4. 改动四：错误码表补 app-tag（逐字）

| 场景 | error-tag | error-app-tag | error-message（逐字） |
|---|---|---|---|
| `<config>` 嵌套 | `unknown-element` | **`6890776`** | `Node "config" not found in the "ietf-netconf" module.` |
| `TESTING` 期间重复触发 `START` | `in-use` | **`6890829`** | `The request requires a resource that already is in use` |
| 织构占用口写 `NORMAL` | `operation-failed` | **`41610`** | （真机原文未取到，先用占位并在日志标注） |
| 尝试删织构占用的交叉 | `data-missing` | **`6890760`** | （同上） |

⚠️ 我们**按 `error-app-tag` 分流**（`6890829` 判"上一次还在跑"），所以 app-tag 必须逐字；
`error-message` 也请照抄——我们用它做人工核对。

---

## 5. 参数汇总（照这个初始化）

| 参数 | 默认 | 说明 |
|---|---|---|
| `sentry.serialQueued` | `true` | 串行落定（改动二） |
| `sentry.testingPerPortMs` | `1200` | 每口检测时长，真机实测值 |
| `sentry.testingMs` | `1200` | fast 档：同时落定 |
| `timing.profile` | `fast` | `real` 时启用改动三的延迟表 |
| `sentry.logEdits` | `off` | 生产别开；排查时临时开 |
| `error.appTags.enabled` | `true` | 改动四 |
| `noSentryPorts` | 已知 6 个 | `PORT-1-11-ST1..4 / MONT / MONR`；**另 6 个待内网确认**，只计数不伪造 |

---

## 6. 与其他需求的关系（别重复做）

已经做过、本次**不用重做**的（见 v1/v2 文档）：
- 会话级 candidate（跨会话 commit 静默不生效）；
- `commit confirmed` 立即落到 running、断会话**不**自动回滚；
- `START → TESTING → NORMAL` 状态机；`OXC_EXIST` 织构态；空 `<commit/>` 确认；`cancel-commit`；
- 272 口 × in/out = 544 条 `sentry-config`；`ST1..4/MONT/MONR` 无 sentry。

本次**只加**上面四项（嵌套 `<config>` 校验、串行落定、延迟档、app-tag 表）。

---

## 7. 交回时请说明
1. 四项各自完成情况，`timing.profile=real` 下三处延迟的实测值；
2. **反向验收 A/B/C 是否真的会红**（贴出"故意做错时失败"的输出）——这一条最重要：
   如果你的实现让"双层 `<config>`"也能过，那这次改动就没意义；
3. 哪些数字是照抄真机、哪些是你推算的（分开列）；
4. 新增/变更的配置键与默认值；
5. 你**没做**或不确定的部分。

---

## 8. 我们的配套改动（已完成，供你联调对照）

- `SentryStart.renderPayload`：**去掉**外层 `<config>`（这正是本次根因）；
- `MAX_RPC_TIMEOUT` 与轮询预算：10s → **60s**（真机 272 口 `commit` 13.8s）；
- 轮询过滤器：改为 `<components xmlns="…"/>`（整棵），不再下发 272 个口名；
- `mock-device`（仓内那份）已按改动一加了同样的嵌套校验——**外部 mock 请对齐同一行为**。

基准提交：`9bc0062`。

---

## 9. ⚠️ 联调发现的不一致（2026-10-26 21:10，待 mock 侧确认）

我们在 `oxc-d`（272 口）上真跑了一轮巡检，观测到的序列：

```
t+15s  progress={"settled":10,"total":272,"notTestable":0,"etaMs":327762}
t+30s  progress={"settled":24,...}
t+45s  progress={"settled":36,...}
t+60s  progress={"settled":48,...}
t+75s  巡检 SUCCESS，报告 sentry={"terminalState":"NORMAL","polls":30,"elapsedMs":60496}
       #9 = PASS 272（全部"本轮触发后轮询=NORMAL"）
```

**矛盾**：若按文档 §2 的模型（每口 1.2s 串行、272 口 ≈ 5.4 分钟），60s 时只该有 ~50 口落定、
其余应仍是 `TESTING`。但我们的最后一次轮询拿到了**全部 272 口 `NORMAL`**，于是判定"已落定"收工。

三种可能，需要 mock 侧确认是哪一种：
1. **尾部批量 flush**：排队到底时一次性把剩余口置为终态（那 §2 的"线性总时长"就不成立）；
2. **每口的 deadline 用的是绝对时刻**（如"触发时刻 + 1.2s"），而不是"轮到自己 + 1.2s"，
   于是前面的口先落定、后面的口到点一起落定；
3. 我们对"未出现在回复里的口"的处理有偏差（我们按 `UNKNOWN` 兜底，不会算成 `NORMAL`，
   所以这条可能性最低，但请一并核对）。

**为什么必须查清**：第二个进度条与 ETA 全部建立在"线性落定"这个假设上。
如果是 flush 型的，那么"约还需 N 分钟"在最后一段会**严重高估**；如果是绝对 deadline，
那么"串行"这个前提本身就不成立，我们在真机上观察到的 4~6 分钟可能另有原因。

请回一句"是哪一种 + 预期的中间态序列"，我们据此决定要不要改 ETA 模型。
