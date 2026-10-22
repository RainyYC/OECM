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
- `<commit><confirmed/></commit>`（**空 confirmed**，不要 `true`）配合 `confirm-timeout`（秒）：
  超时未确认 ⇒ **自动回滚**到提交前。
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
<!-- ① edit-config 写候选 -->
<rpc message-id="101" xmlns="urn:ietf:params:xml:ns:netconf:base:1.0">
  <edit-config>
    <target><candidate/></target>
    <config>
      <components xmlns="http://openconfig.net/yang/platform">
        <component>
          <name>PORT-1-1-2</name>
          <optical-port xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface">
            <config>
              <sentry-config>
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

<!-- ② 提交（空 confirmed） -->
<rpc message-id="102" xmlns="urn:ietf:params:xml:ns:netconf:base:1.0">
  <commit><confirmed/><confirm-timeout>60</confirm-timeout></commit>
</rpc>
```
> ① 的 XML 形状是**按 §3 的 augment 路径推断**（真机回报未贴原文）。请 mock 对命名空间前缀位置**宽容**，
> 并在日志里原样打印收到的 XML —— 我们第一次联调就靠这个对形状。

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
