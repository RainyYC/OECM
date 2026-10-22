# mock 需求：哨兵启动/读取 + candidate 会话级 + MultiRPC

> 给**实现 mock server 的人/AI**。目标仓库：`~/oecm-netconf-mock`（外网这份；`NMLite/mock-device` 是冻结的旧 mock，不作数）。
> 依据：`2026-10-22` 内网真机（`141.61.93.155:830`）实测回报 + `goal-V2.2.md` §2-8/§2-9/§3/§4.6。
> **本文里的 XML 若标注「推断」，请以真机回报为准；标注「实测」的可直接当 fixture。**

---

## 0. 一句话

mock 必须复刻三件事，缺一件就抓不到我们真正的 bug：
1. **candidate 是会话级的**（跨会话 edit→commit 静默不生效）——这是最重要的一条；
2. **哨兵状态机**（写 `START` ⇒ `TESTING` ⇒ <1s 回 `NORMAL`）；
3. **一个会话里可以连续多条 RPC**（编辑 + 提交 + 连读），message-id 一一对应。

⚠️ 不要做成"只要收到 edit 就生效"的简化实现——**那样会让客户端的跨会话 bug 在 mock 上全绿、上真机全挂**。

---

## 0.5 ★ v2 修正摘要（2026-10-22 R2 真机回报后）

> 本节覆盖前文的**猜测**。凡与本节冲突的，**以本节为准**。

| 项目 | v1 文档写的 | **R2 真机实测** |
|---|---|---|
| `optical-port`/`config` 命名空间 | 我猜的 `dc-oxc-interface` | **`http://openconfig.net/yang/transport-line-common`** |
| `sentry-config` 命名空间 | 未写清 | **`urn:huawei:params:xml:ns:yang:dc-oxc-interface`** |
| confirmed-commit 超时回滚 | "超时未确认 ⇒ 自动回滚" | **断会话不自动回滚**（≈隐式确认）：断开后 2min / 11.5min 读值仍保持 |
| `cancel-commit` | 未广告、我们不敢依赖 | **可用**（`<ok/>`，与标准一致） |
| 空 `<commit/>` 确认 | `[待验]` | **可用**（confirmed 之后同会话发空 commit 即确认） |
| 重复触发 | 未知 | **`rpc-error protocol/in-use`，app-tag `6890829`**，不排队不重启 |
| 多口一次 edit | 未知 | **可行**，各口独立 `TESTING→NORMAL` |
| `dir=in` | 未测（织构占用） | **可触发**（干净口 1-1-1 实测） |
| 不接光口的检测结果 | 我以为是 `FAILED` | **仍是 `NORMAL`**（`LINK_DOWN` 口也一样）⇒ 状态叶很可能只是"瞬时状态"，不是"报告" |
| 检测时长 | 参数，默认 600ms | 默认 **~1.2s 回 NORMAL**（~0.4s/~0.8s 为 `TESTING`）；「约 6min」指**整轮巡检**，不是本叶 |

## 1. 必须复刻的设备行为（逐条，附实测依据）

### B1 ★ 会话级 candidate（最重要）
- `edit-config` 写 `<candidate/>` 只改**该会话**的候选配置；`commit` 只能提升**本会话**的候选。
- **跨会话**：会话 A 里 edit，会话 B 里 commit ⇒ **回 `<ok/>`，但 running 不变**（静默不生效）。
- 依据：真机三轮实测——跨会话全部 ok 不动；同会话立即生效。
- 会话关闭/断开时，候选配置**丢弃**（不跨会话保留）。

### B2 `edit-config` 语义
- 支持 `default-operation=merge`（默认）与 `replace`；支持 `operation="delete"`。
- 写入路径（augment 后）：`components/component/optical-port/config/sentry-config[dir]/sentry-state`。
- 同时支持 `writable-running`（`<target><running/></target>` 直写立即生效）——但**生产我们禁止用它**，
  mock 保留是为了能造对照组（真机实测：直写 running 立即生效）。
- **不广告 `discard-changes`**（真机未通告）：清理候选靠 `delete` + `commit`。

### B3 `commit` / `confirmed-commit`
- `<commit>` 立即提升。
- `<commit><confirmed/></commit>`（**空 confirmed**，不要 `true`）配合 `confirm-timeout`（秒）。
  ⚠️ **v2 修正（R2 实测）**：这台固件**断会话不会自动回滚**（断开后 2min / 11.5min 读值仍是改动后值），
  表现像「会话关闭 ≈ 隐式确认」，与 NETCONF 标准相反。
  ⇒ mock 默认按**真机行为**实现；另提供 `confirmed.rollbackOnDisconnect=true` 开关模拟**标准行为**，
  供我们测「不依赖设备回滚」的客户端代码。**默认必须关掉**（否则测不到真机风险）。
- pending confirmed 存活期内，对**同一设备**的 `delete`/重配 ⇒ 报错
  `The request requires a resource that already is in use`。
- 确认方式：同会话再发一次空 `<commit/>`（**必须同会话**，见 B1）。

### B4 ★ 哨兵状态机
- 可写叶：`…/optical-port/config/sentry-config[dir]/sentry-state`（`dir ∈ {in, out}`）。
- **写 `START` = 触发**：设备立刻把该 `dir` 的状态改为 `TESTING`，**约 0.4~1.2s 后**自动落：
  - 检测通过 ⇒ `NORMAL`
  - 检测失败 ⇒ `FAILED`
  - 硬件故障 ⇒ `FAULT`（真机**无样本**，可注入即可）
- 依据：真机同会话实测，commit 后 ~0.4s / ~0.8s 读到 `TESTING`，~1.2s 读到 `NORMAL`。
- **`sentry-period` 非必需**：不配置也能触发（真机现值 `1-0-0-0`，只是现值）。
- 触发范围：**任意带 `sentry-config` 的口**都能触发（真机实测 `PORT-1-1-2`），不是只有光源/接收口。
- 方向：**按条触发**（实测 `out`；`in` 机制同，未单独测）。
- 每个**业务口恒有 in/out 两条** `sentry-config`；`ST1..4 / MONT / MONR` **没有** `sentry-config`。

### B5 织构优先于配置写
- 当某口因交叉作业处于 `OXC_EXIST` 时，**写 `sentry-state=NORMAL` 不生效**（织构态覆盖配置写）。
- 真机实测：这会造成**孤儿残留**——写 `in=NORMAL` 清不掉，删两种路径分别报
  `operation-failed/41610`、`data-missing/6890760`，只能等织构自行收敛。
- ⇒ mock 必须能造出这种口：注入一个"被织构占用"的口，其 `sentry-state` 恒为 `OXC_EXIST`，
  且对其写 `NORMAL` 返回 `operation-failed`。

### B6 枚举与路径（权威）
```
sentry-state-type = { UNKNOWN(0), TESTING(1), NORMAL(2), FAILED(3), FAULT(4), OXC_EXIST(5), START(6) }
路径: components/component[name]/optical-port/config/sentry-config[dir={in|out}]/sentry-state
命名空间: components = http://openconfig.net/yang/platform
          optical-port / config / sentry-config = urn:huawei:params:xml:ns:yang:dc-oxc-interface
```
⚠️ `sentry-config` 是 **list，key = `dir`**；`sentry-state` 与 key 叶 `dir` **同级**。

### B7 `get` 语义
- 必须支持 **subtree filter**（我们只用一次全量 `<get>`，不做逐口 RPC）。
- 不匹配时回 `<data/>`（**空 data 是合法**，不要报错）。
- 回复的根必须是 `<rpc-reply>`，`message-id` **原样回显**。

### B8 ★ MultiRPC（一个会话内多条 RPC）
- 同一 NETCONF 会话上必须能**连续接收多条 `<rpc>`**，逐条回 `<rpc-reply>`，`message-id` 一一对应。
- **不得要求"一问一关"**；候选配置在该会话内跨多条 RPC 持续存在（这正是 B1 的另一面）。
- 真机实测形态：`[edit START] + [commit confirmed] + [get ×6]` 在**同一会话**内顺序执行。
- 并发：同一会话**串行**处理（我们不并发下发）；不同会话可并发，但**候选互不可见**。

---

## 2. 报文样本

### 2.1 触发（同会话，两步）
```xml
<!-- ① edit-config 写候选（R2 真机原文，命名空间是权威的） -->
<rpc message-id="902" xmlns="urn:ietf:params:xml:ns:netconf:base:1.0">
  <edit-config>
    <target><candidate/></target>
    <config>
      <components xmlns="http://openconfig.net/yang/platform">
        <component>
          <name>PORT-1-1-2</name>
          <optical-port xmlns="http://openconfig.net/yang/transport-line-common">
            <config>
              <sentry-config xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface">
                <dir>out</dir>
                <sentry-state>START</sentry-state>
              </sentry-config>
            </config>
          </optical-port>
        </component>
      </components>
    </config>
  </edit-config>
</rpc>

<!-- ② 提交（两种都被接受） -->
<rpc message-id="150" xmlns="urn:ietf:params:xml:ns:netconf:base:1.0"><commit><confirmed/></commit></rpc>
<rpc message-id="9002" xmlns="urn:ietf:params:xml:ns:netconf:base:1.0"><commit><confirmed/><confirm-timeout>60</confirm-timeout></commit></rpc>

<!-- ③ 确认 / 撤销（R2 均实测可用） -->
<rpc message-id="9003" xmlns="urn:ietf:params:xml:ns:netconf:base:1.0"><commit/></rpc>
<rpc message-id="9004" xmlns="urn:ietf:params:xml:ns:netconf:base:1.0"><cancel-commit/></rpc>
```

> ⚠️ v1 文档里我把 `optical-port` 的命名空间写成了 `dc-oxc-interface`，**那是错的**。
> `optical-port` / `config` 属于 `transport-line-common`，只有 `sentry-config` 属于 `dc-oxc-interface`。
> 三层命名空间必须像上面这样分别声明。

### 2.2 读取（轮询）
```xml
<rpc message-id="103" xmlns="urn:ietf:params:xml:ns:netconf:base:1.0">
  <get><filter type="subtree">
    <components xmlns="http://openconfig.net/yang/platform">
      <component><name>PORT-1-1-2</name></component>
    </components>
  </filter></get>
</rpc>
```
期望：commit 后 ~0.4s/0.8s 读到 `out=TESTING`，~1.2s 读到 `out=NORMAL`。

---

## 3. 必须能复现的反例（mock 的"抓 bug"能力）

| # | 场景 | 期望行为 |
|---|---|---|
| N1 | 会话 A edit，**会话 B** commit | commit 回 `<ok/>`，**running 不变**（静默不生效） |
| N2 | 跨会话 edit 后，会话 A 断开 | 候选**丢弃**，重连读仍是旧值 |
| N3 | `confirmed` 提交后不确认 | `confirm-timeout` 到点**自动回滚** |
| N4 | pending confirmed 期间对同设备 delete | 报 `resource ... already is in use` |
| N5 | 对 `sentry-state` 写非法值 | `operation-failed`（不要静默接受） |
| N6 | 对**被织构占用**的口写 `NORMAL` | `operation-failed`，读回仍是 `OXC_EXIST` |
| N7 | 写不存在的口 | `data-missing` |
| N8 | 一条会话里连发 6 条 get | 6 条回复，message-id 一一配对，顺序不乱 |
| N9 | 注入"检测失败" | `TESTING` → `FAILED` |
| N10 | `<get>` 过滤器不匹配 | `<data/>`（空，不是错误） |

---

## 4. 可注入参数（测试需要，别硬编码）

| 参数 | 用途 | 默认 |
|---|---|---|
| `sentry.testingMs` | `TESTING` 停留时长 | 600ms（真机 <1s） |
| `sentry.result` | `normal` / `failed` / `fault` | `normal` |
| `sentry.orphanPorts` | 被织构占用（恒 `OXC_EXIST`）的口清单 | 空 |
| `candidate.scope` | `session`（默认，正确）/ `global`（**仅用于对照，默认禁用**） | `session` |
| `confirmed.timeoutSeconds` | 未确认自动回滚 | 60 |

⚠️ `candidate.scope=global` 只能作为**故意做错的对照组**开关，且默认必须关闭、启动时大声告警；
否则我们会以为"客户端修好了"，其实是 mock 帮它兜了底。

---

## 5. 验收清单（mock 自己跑通这些才算完）

- [ ] A1 同会话 `edit(START out) + commit` ⇒ 读回 `TESTING`，<2s 内 `NORMAL`
- [ ] A2 **跨会话** edit + commit ⇒ ok 但**读回仍是 `NORMAL`**（N1 通过）
- [ ] A3 `confirmed` 超时未确认 ⇒ 回滚（N3）
- [ ] A4 pending 期间 delete ⇒ 报错（N4）
- [ ] A5 一条会话内连发 6 条 get ⇒ 6 条回复、id 配对（N8）
- [ ] A6 织构占用口写 `NORMAL` ⇒ `operation-failed` 且读回 `OXC_EXIST`（N6）
- [ ] A7 非法值 / 不存在口 ⇒ 分别 `operation-failed` / `data-missing`
- [ ] A8 全量 `<get>` 的 `components` 里：**业务口每口 in/out 两条**、`ST1..4/MONT/MONR` 无 sentry
- [ ] A9 把 `candidate.scope` 临时切成 `global` 后 **A2 必须变红**（证明这条网真的在抓事，而不是摆设）

最后一条是**反向自证**：如果切到 `global` 后 A2 仍绿，说明你的会话隔离根本没生效。

---

## 6. 不要做的事

- ❌ 不要发明命名空间（`http://example.com/…` 之类）——必须用 §5-B6 的两个。
- ❌ 不要把 candidate 做成**全局/进程级**（默认）。
- ❌ 不要在收到 `edit-config` 时**直接改 running**（那等于抹掉 B1，客户端跨会话 bug 再也抓不到）。
- ❌ 不要"简化"成只支持一问一关的会话（B8）。
- ❌ 不要对不匹配的过滤器返回 `rpc-error`（回空 `<data/>`）。

---

## 7. 与 OECM 的对接（联调用）

- 传输：SSH + `netconf` subsystem，`base:1.0` 的 `]]>]]>` 与 `1.1` 分块都要能收（我们默认 EOM）。
- 账号/口令/主机指纹：按 mock 现有设备模型下发；指纹必须**稳定**（我们有序言：信任锚已确认后指纹变了要停手）。
- 我们要跑通的端到端：**加设备 → 启动哨兵（若启用）→ 轮询到 `NORMAL` → 报告里 #9 判 PASS**。
- ⚠️ 我们**生产禁止**直写 running；mock 保留该能力只为做对照，请勿把它当推荐路径。

---

## 8. ⚠️ 本文**不能**让它 100% 复现的地方（先读这节）

诚实地说：下面三处是**未知或自相矛盾**的，实现者必须把它们当"待联调确认"，**不要自行编造**。

### 8.1 ★ 触发报文的 XML 形状是**推断**的
真机回报只写了"同会话 `edit-config candidate` 写 `out=START`"，**没有贴原始报文**。
所以 §2.1 那段 XML 是按 §3 的 augment 路径推出来的。
⇒ mock 侧要求：
- 对命名空间前缀位置**宽容**（`<sentry-config>` 可能在 `config` 下的任意层）；
- **把收到的 `edit-config` 原样打到日志**（含完整 XML），我们第一次联调就是靠对这份日志定形状；
- **不要**为了"让我们过"而放宽到接受任意结构 —— 若我们的形状错了，要能看出来。

### 8.2 ★ 「多久出结果」两份依据冲突
- 规格 §2 的 TODO：「触发后**约 6min** 巡检完成，结果用 #9 读」。
- 内网 2026-10-22 实测：「commit 后 ~0.4s/0.8s `TESTING`，**~1.2s 回 `NORMAL`**」。

两者可能说的是**不同的事**（6min 指整轮巡检周期；<1s 指哨兵检测本身）。
⇒ mock 必须把**检测时长做成参数**（`sentry.testingMs`），并**同时支持两种配置**；
别把 6 分钟写死，也别假设一定 <1s。

### 8.3 三个从未被观测的行为
| 未知 | 影响 | 建议做法 |
|---|---|---|
| `dir=in` 触发（真机因织构占用未测） | 我们可能只对 `out` 触发 | mock 要**两个方向都支持**，且能分别注入 |
| **重复触发**（`TESTING` 期间再写 `START`） | 是重启计时？排队？忽略？ | **默认 `in-use` 报错（R2 实测：不排队、不重启）**；可注入 `restart`/`queue` 仅供对照。⚠️ 本表 v1 写的「默认 restart」是猜的，以 R2 为准。 |
| **多口一次 edit**（同一 edit 里写多个口的 `START`） | 我们可能批量触发 | mock 必须支持，且各口独立计时 |

### 8.4 还有一处产品侧的未知（与 mock 有关）
我们的「pending confirmed 之后**用空 `<commit/>` 确认**」这条路径，规格里标着 `[待验]`：
设备是否接受空 `<commit/>` 作为确认、以及 `cancel-commit` 是否可用。
⇒ mock 请**两种都实现**，并在能力里如实广告/不广告，让我们能测出"依赖了不存在的能力"。

---

## 9. 能力通告（hello capabilities）——我们依赖这些

mock 的 `<hello>` 必须至少广告下列能力（真机 61 项，这里只列**我们代码会检查或依赖**的）：

```
urn:ietf:params:netconf:base:1.0
urn:ietf:params:netconf:base:1.1                     （分块 framing）
urn:ietf:params:netconf:capability:candidate:1.0     ★ 写路径前置
urn:ietf:params:netconf:capability:confirmed-commit:1.0   ★ 哨兵/交叉写前置
urn:ietf:params:netconf:capability:writable-running:1.0    （仅对照用）
urn:ietf:params:netconf:capability:validate:1.0
urn:ietf:params:netconf:capability:rollback-on-error:1.0
```

⚠️ 如果 mock **不广告** `candidate` / `confirmed-commit`，我们应当**拒绝写**（fail-closed），
而不是降级成直写 running。请让 mock 能一键关掉这两项，用来验证我们的 fail-closed 真的生效。

---

## 10. 完整 `components` 回复样本（读取端要对齐的形状）

我们跑 #9 时读的是**全量 components**，其中每个业务口应长这样（节选，只保留与本项相关的叶）：

```xml
<components xmlns="http://openconfig.net/yang/platform">
  <component>
    <name>PORT-1-1-2</name>
    <state>
      <name>PORT-1-1-2</name>
      <type xmlns:oc-platform-types="http://openconfig.net/yang/platform-types">oc-platform-types:PORT</type>
      <oper-status>UP</oper-status>
    </state>
    <optical-port xmlns="http://openconfig.net/yang/transport-line-common">
      <config>
        <sentry-config xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface"><dir>in</dir><sentry-state>NORMAL</sentry-state></sentry-config>
        <sentry-config xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface"><dir>out</dir><sentry-state>TESTING</sentry-state></sentry-config>
      </config>
      <state>
        <input-power><instant>-60.0</instant></input-power>
        <output-power><instant>-60.0</instant></output-power>
        <link-state>LINK_DOWN</link-state>
      </state>
    </optical-port>
  </component>
  <!-- 其余业务口同构；ST1..4 / MONT / MONR 不出现 sentry-config -->
</components>
```

关键点（与 §5-B6 呼应）：
- **`sentry-config` 在 `config` 下，不在 `state` 下**；`sentry-state` 与 key 叶 `dir` 同级。
- **每个业务口恒有 in/out 两条**；`ST1..4 / MONT / MONR` **没有**（mock 不要"补"给它们）。
- 触发后读这个口，`out` 会短暂是 `TESTING`，随后 `NORMAL`。

---

## 11. 验收清单补充（与 §5 合并使用）

- [ ] A10 `<hello>` 广告 `candidate` + `confirmed-commit`（且能一键关掉）
- [ ] A11 `sentry.testingMs` 分别设 600ms 与 6min 都能跑（对应 §8.2 的冲突）
- [ ] A12 重复触发按注入策略工作，且日志写明用了哪种
- [ ] A13 一个 edit 里同时触发 3 个口，各自独立计时
- [ ] A14 `dir=in` 与 `dir=out` 分别可触发、可注入失败
- [ ] A15 记录并打印收到的 `edit-config` 原文（供我们对形状）

---

## 12. R2 实测带来的新增要求（v2，必做）

### 12.1 错误载荷必须逐字同款（我们会按 app-tag 分流）

**重复触发**（`TESTING` 期间再写 `START`）——真机原文：
```xml
<rpc-reply message-id="…" xmlns="urn:ietf:params:xml:ns:netconf:base:1.0">
  <rpc-error>
    <error-type>protocol</error-type>
    <error-tag>in-use</error-tag>
    <error-severity>error</error-severity>
    <error-app-tag>6890829</error-app-tag>
    <error-message xml:lang="en">The request requires a resource that already is in use</error-message>
  </rpc-error>
</rpc-reply>
```
⚠️ **`error-app-tag` 必须是 `6890829`**，`error-tag` 必须是 `in-use`。我们会按这个组合判"重入"并做去重，
而不是当成普通失败。**不要**回一个泛化的 `<ok/>` 或普通 `operation-failed`。

**织构占用口拒写**（孤儿 `OXC_EXIST` 口写 `NORMAL`）——真机报：
- 写 `NORMAL`：`operation-failed`（app-tag `41610`）
- 删除尝试：`data-missing`（app-tag `6890760`）
⇒ mock 要能造这种口，并回同款 app-tag。

### 12.2 组件规模要像真机（不然我们的"每口恒两条"断言验不出东西）

真机 `get components` 全量（`676959 B`）：
| 类别 | 数量 |
|---|---|
| 组件总数 | **296** |
| 其中 `PORT` | **284**（262 数字口 + 16 个 `PORT-1-1-B*` + 6 个 `PORT-1-11-*`） |
| 带 `sentry-config` 的口 | **272**（每口 in/out 两条 ⇒ **544 条**） |
| 无 sentry 的口 | `PORT-1-11-ST1..4` / `MONT` / `MONR`（**6 口**） |
| 其余 | 1 CHASSIS + 1 OS + 2 MCU + 2 OCS + 4 FAN + 2 PSU |

⇒ mock 请至少给到 **272 口带 sentry（544 条）**；否则"每口恒两条"这条断言在 mock 上是空转。
（若嫌 676KB 大，可用 `sentry.mockPortCount` 缩容，但**默认值应为 272**，并在启动日志里打印实际条数。）

### 12.3 状态机的两种"完成"要分清

- **哨兵叶**：`START` → `TESTING`（~0.4s、~0.8s 各一次可观测） → `NORMAL`（~1.2s）。
- **整轮巡检**（产品侧）：规格说"约 6min"，与本叶无关。
⇒ mock 的 `sentry.testingMs` 默认 **1200**；另提供 `sentry.slowTestingMs=360000` 的**慢速模式**，
专供我们测"轮询超时/进度显示"，别把两者混成一个参数。

### 12.4 失败态：mock 要有，但要**明确标注真机未复现**

真机实测：**不接光口（`LINK_DOWN`）触发后仍回 `NORMAL`**，`FAILED`/`FAULT` 的条件至今未知。
⇒ mock：
- 默认沿用真机行为（**`LINK_DOWN` 不导致失败**）；
- 另提供 `sentry.result=failed|fault` 注入，**仅在显式开启时生效**；
- 启动时若开了注入，**大声告警**："失败态为注入，真机未复现，不得据此声称'失败路径已验证'"。

### 12.5 追加验收（并入 §5 / §11）

- [ ] **A16** `optical-port`/`config` 的命名空间 = `transport-line-common`；`sentry-config` = `dc-oxc-interface`
      （**故意发错命名空间时应回 `unknown-element`/`data-missing`，而不是静默成功**）
- [ ] **A17** 重复触发回 `in-use` + app-tag `6890829`（逐字）
- [ ] **A18** `cancel-commit` **真的撤销**（写 133 → confirmed → cancel → 读回 134）
- [ ] **A19** 空 `<commit/>` 确认后，值**保持**（不回滚）
- [ ] **A20** 断会话（默认配置）**不回滚**；把 `rollbackOnDisconnect=true` 后**回滚**（两种模式都要能跑）
- [ ] **A21** 272 口 × in/out 两条 = 544 条；`ST1..4/MONT/MONR` 为 0
- [ ] **A22** 孤儿口写 `NORMAL` ⇒ `operation-failed`/`41610`，读回仍 `OXC_EXIST`
- [ ] **A23** `sentry.slowTestingMs` 模式下，`TESTING` 能持续 ≥60s（供轮询/超时测试）
- [ ] **A24** **反向自证**：把命名空间改回 v1 那个错的（`optical-port` 用 `dc-oxc-interface`），
      客户端集成测试**必须红**——若仍绿，说明我们没在验命名空间。

### 12.5b 两条读侧/计数侧的补充（mock 提问后确认）

**过滤必须按 key 叶匹配，不要"返回全部组件"**
真机 R2 §3.1③ 的实测是：filter 写 `<component><name>PORT-1-1-2</name></component>`，
回来的就是**那一个**口（不是全部）。⇒ mock 必须按 **key 叶**（`components/component/name`、
`sentry-config/dir`）做**值匹配**。若为了"能读到哨兵叶"而放宽成"值不参与匹配"，
我们的单口断言会在 mock 上失真。

**无 `sentry-config` 的口是 12 个，不是 6 个**
真机：284 个 `PORT` 组件里，带 sentry 的 **272**（⇒ 无 sentry 的 **12**）；
已知的 6 个是 `PORT-1-11-ST1..4` / `MONT` / `MONR`，**另外 6 个尚未确认**（可能是 `PORT-1-71/72-NM` 一类）。
⇒ mock **不要硬编码成 6**：把名单做成**可配置清单**，默认填已知 6 个，
其余按"待内网确认"处理（见 `docs/内网验证清单.md §九`）。硬编码成 6 会让"272/544"这两个数字算不平。

### 12.6 一句话给实现者

> mock 的价值不在于"让 OECM 能跑通"，而在于**让 OECM 的错误在 mock 上就暴露**。
> 上面每一条 A16~A24 都是我们真实踩过或担心踩的坑；把它们做进去，我们上真机才不会靠运气。

---

## 13. 联合验收记录（2026-10-23，mock commit 5b7026d）

**环境**：设备 `oxc-a`（static，272 业务口）；OECM 3921 未重启；临时 `mock-access` 代理；`checks-sample.yaml` 未改（#9 仍 `enabled:false`），OECM 侧用临时配置跑 #8/#9。

| 项 | 结果 |
|---|---|
| #8 写路径 | HTTP **200**；`PORT-1-1-1` / `out` 单口 |
| `seenTesting` | **true** |
| `terminalState` | **NORMAL**（`timedOut=false`） |
| `polls` / `elapsedMs` | **5** / **1512ms** |
| `commitConfirmed` | **true** |
| #9 结论 | **PASS=272 · SKIPPED_ROLE=10 · FAIL=0 · PENDING=0** |
| #10 | `DISABLED_BY_CONFIG`（本轮关闭） |
| edit 原文日志 | **0 条**（默认 `off` 生效） |

**mock 侧读序列**（14 次独立读，每次 1 个 component）：66–1170ms 共 **11 次 `out=TESTING`**；
1281ms / 1391ms / 1501ms 为 `out=NORMAL` ⇒ **轮询确实抓得到 `TESTING`，不是"没触发"**。

### 13.1 验收中发现并修掉的 mock 真实缺陷
上一次 commit 在 running 里留下 `TESTING`，会让**下一次 commit 被"非法值"卡住**。
修法：提交路径只对 `START`/`NORMAL` 驱动状态机，**忽略设备自己写的瞬时态**；已加回归测试。
（这条值得记：状态机把"外部写入的瞬时态"当成输入，会把自己锁死。）

### 13.2 报告里两条 `#1` 的 FAIL —— **不是哨兵问题，也不要改 mock 数据来消掉**
`FAN-1-96` 期望 `P1FAN` 实际 `P1FANR`；`PSU-1-115` 期望 `P1PAH` 实际 `P1PSU`。
根因是 mock 默认模型与 `board_expectations`（我们示例配置里的板型码表）不对齐。

**结论：这是夹具错配，不是产品缺陷，也绝不是"把 mock 数据改成期望值"就能算修好。**
反过来说：**为了让我们绿而改 mock 数据，正是本项目一直在拒绝的做法**（等于把被测对象改成标准答案）。
处置建议（二选一，属产品决策）：
- 保留这两条 FAIL —— 它们正好是 FAIL 渲染与"未通过项"演示的**真实素材**；
- 或另出一个 `clean` 场景，其板型号与 `board_expectations` 对齐，供"全绿"截图使用。

### 13.3 仍欠内网确认
`noSentryPorts` 的完整名单：真机 284 `PORT` − 272 带 sentry = **12** 个无 sentry，
已知 6 个（`PORT-1-11-ST1..4`/`MONT`/`MONR`），**另 6 个未确认**。
mock 现按"可配 + 只计数告警、不伪造节点名"处理（正确）。名单待 `docs/内网验证清单.md §九` 回填。
