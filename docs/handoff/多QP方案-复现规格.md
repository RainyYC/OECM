# 【DC-OXC】NetMind 多 QP 方案 · 可复现规格（v1.0）

> **一句话**：本文把"粗调（多 QP 源端口分配）+ 细调（拓扑变更后按带宽重排路径并生成 ACL）"这套设计，写成**外部实现者不需要任何原始文档即可从零实现**的确定性规格：数据模型、接口语义、算法伪代码、文本格式、状态模型、异常矩阵、**可校验的测试向量与黄金输出哈希**都在本文内。
>
> **本文的来源**：两份华为内部设计文档（《【DC-OXC】多QP方案-粗调》《【DC-OXC】多QP 细调方案详细设计》）的描述与幻灯片。原文未闭合之处，本文以 **[裁定 Rn]** 标记并给出确定性取值；实现者只需按本文实现，不得自行发挥。
>
> **验证方式**：实现完成后跑 §15 的测试向量，逐字节比对 §15.3–§15.6 的黄金输出并用 §15.7 的 SHA-256 自校验。全部通过且 §16 清单逐项勾选，即视为复现完成。

> **⚠️ 修订说明（2026-11-09，现场实测后）**：§10 的配置文本格式、裁定 R2 的端口分配模型已被现场证据证伪；§11 的 hop2 在现网地址族下不可直接实现；§15 的黄金输出属于**旧模型基线**。全部修订集中在文末 **附录 C（E1–E5）**，实现前必须先读。附录 C.5 列出的未闭合项，不得用假设补齐。

---

## 目录

```
1  背景与非目标          8  全局常量与前缀规则
2  术语                  9  粗调算法（含伪代码）
3  系统上下文与时序      10 多 QP 配置文件文本格式
4  数据模型（头文件）    11 细调算法（含伪代码）
5  输入 JSON 规格        12 ACL 文本格式
6  运行时状态模型        13 并发与生命周期
7  接口语义              14 异常矩阵
                         15 测试向量（含黄金输出）
                         16 验收清单
                         17 裁定表（与原文档的差异）
                         18 附录：参考实现（可直接运行）
                         19 附录 C：勘误与修订（现场实测，必读）
```

---

## 1. 背景与非目标

### 1.1 问题

训练集群的 NPU 之间用 RoCE 传输。交换机对报文做 ECMP：取报文头部若干字段做哈希 → 对可用下一跳个数取余 → 选路。哈希只取决于字段值、不感知负载，因此**单一连接永远走同一条上行链路**；若干对 NPU 之间的超大流量（AllReduce 等）会把少数链路打满，其余链路空闲。

### 1.2 两级解法

**多 QP**：一对 NPU 之间建立 `qpNum` 对 QP，每对 QP 绑定一个**不同的 UDP 源端口**。交换机哈希结果随之不同 ⇒ 一条"大象流"被拆成 `qpNum` 条流，分散到不同上行链路。

**粗调**：任务启动前一次性完成。① 计算两个 group 之间应打通多少条 OXC 光通道、挂在哪些 spine 上；② 为每张 NPU 分配一段 UDP 源端口（多 QP 用）。产出**文本配置文件**，由 HCCL 在数据面生效。

**细调**：运行中 OXC 拓扑变化后触发。以粗调分配的源端口为前提，遍历受影响任务的通信对，按"当前链路带宽占用最少"重新指派路径，产出**ACL 规则**（入口 TOR 一跳 + 跨组 spine 一跳），交由交换机的策略路由下发。

### 1.3 非目标（明确不做，避免实现者过度设计）

1. **不做真实流量测量**：带宽占用是"记账"（分配时累加），不是交换机实测利用率。
2. **不作为 NetMind 的替代**：本规格只覆盖 c3engine 侧（`C3Turbo*` 接口 + 算路 + 生成 ACL），上游"受影响任务列表"由调用方给定。
3. **不下发 OXC 光通道配置**：只输出 ACL；光通道由 NCE-T 侧负责（原文职责划分如此）。
4. **不持久化**：全部状态在进程内存（原文未定义持久化，§17-R9）。
5. **不模拟真实报文/拓扑收益**：任何"带宽提升 x%"之类指标不在本规格范围。

---

## 2. 术语

| 术语 | 含义 |
|---|---|
| **group** | 一个内部完整 Leaf-Spine 两层互联的域（约等于一个 POD/Segment）。group 之间必须经 OXC 光通道穿越。文中 `groupId` 为其字符串标识（如 `"0"`、`"1"`）。 |
| **TOR / tor** | 服务器侧接入交换机；NPU ↔ TOR ↔ Spine。 |
| **spine** | 汇聚交换机；跨 group 流量在本侧 spine 经 OXC 通道到对端 spine。 |
| **OXC 通道** | 一条定向的 spine→spine 光连接，由 `spineList` 条目给出；其"出端口 IP"是 ACL 的下一跳。 |
| **QP** | RDMA 队列对；本规格关心的是它绑定的 UDP 源端口。 |
| **三元组** | `<sip, dip, sport>`：ACL 的匹配条件。 |
| **粗调 / 细调** | 任务启动前的静态分配 / 拓扑变更后的动态重排。 |
| **Link** | 细调算路的最小资源单位：一条定向 OXC 通道 + 当前已占用带宽记账。 |

---

## 3. 系统上下文与时序

```
任务开始          NetMind ── C3TurboRawStart(taskInfo, topoInfo, qpNum) ──▶ c3engine
                  c3engine ── map<serverIp, 配置文本> ──▶ NetMind ── CCAE ──▶ HCCL（数据面生效）
训练运行          HCCL ── 通信对(commPairList)、流量 ──▶ NetMind（分钟级聚合）
OXC 拓扑变更      NetMind ── 计算受影响任务列表 involvedTasks / 变更组对 topoChangeList
                  NetMind ── 批量删除旧 ACL（调用方职责） ──▶ ACL 管理模块
                  NetMind ── C3TurboPolish(taskInfo, topoInfo, topoChangeList, involvedTasks) ──▶ c3engine
                  c3engine ── vector<AclRule> ──▶ NetMind ──▶ NCE-Fabric → 交换机
任务结束          NetMind ── C3TurboRawStop(taskId) ──▶ c3engine
异常兜底          NetMind ── C3TurboReset() ──▶ c3engine
```

**关键约束（不可违反）**：细调使用的 `sport` 必须是粗调为对应 NPU 分配的端口；粗调的配置未生效时，细调生成的 ACL 没有意义。因此实现必须维护"任务 → 端口块"的缓存（§6）。

---

## 4. 数据模型（等价 C++ 头文件）

实现语言不限；下列字段名与语义必须一一对应。字符串一律按 UTF-8 字节序比较（"字典序"以下均指此）。

```cpp
namespace umdk {

enum ErrorCode { SUCCESS = 0, INVALID_VALUE = -1, INNER_ERR = -2 };

struct DeviceInfo {              // 一张 NPU
    std::string deviceIp;        // NPU 的数据面 IP（唯一键）
    uint32_t    rankId;          // 全局 rank（用于排序）
    std::string serverIp;        // 所属服务器 IP
};

struct TopoPort {                // 一条链路端点描述
    std::string peerNodeIp;      // 对端设备管理 IP
    std::string peerPortIp;      // 对端端口 IP（ACL 下一跳候选值）
    std::string peerGroupId;     // 对端所属 groupId
};

struct NodeInfo {                // 一个节点及其上行
    std::string nodeId;          // 节点标识：NPU 用 deviceIp / TOR、spine 用管理 IP
    std::string groupId;         // 所属 group
    std::vector<TopoPort> portList;
};

struct TopoInfo {                // 参数面拓扑（调用方提供）
    uint32_t spineNum;           // 每个 group 预期的 spine 数量（仅统计用途）
    uint32_t pathPerLink;        // 带宽比参数，≥1（§8）
    std::vector<NodeInfo> nodeList;   // NPU → TOR
    std::vector<NodeInfo> torList;    // TOR → spine
    std::vector<NodeInfo> spineList;  // spine → spine（定向 OXC 通道，§17-R14）
};

struct TaskInfo {
    std::string taskId;
    std::vector<DeviceInfo> deviceList;   // 本任务全部 NPU；sequence 不保证有序
    std::vector<std::pair<std::string,std::string>> commPairList; // 通信对 (srcDeviceIp, dstDeviceIp)
};

using OxcChannel = std::pair<std::string, std::string>; // (srcGroupId, dstGroupId)

struct QpTuple {
    std::string srcDeviceIp, dstDeviceIp;
    uint32_t    srcPort;
    uint32_t    qpNum;           // 该 srcDevice 的 QP 总量（便于审计）
};

struct AclRule {
    QpTuple     qp;
    std::string nextHopIp;       // 下一跳 IP
    std::string mngIp;           // 该规则要下发到的交换机管理 IP
    std::string taskId;
};

using RawResult = std::unordered_map<std::string, std::string>; // serverIp → 配置文本

} // namespace umdk
```

**不变量**

1. `deviceIp` 全局唯一；同一 `deviceIp` 同时只能属于一个活跃(taskId)（§14-N3 抢占）。
2. `groupId` 是纯字符串，不假设可数值化。
3. `spineList` 的每个条目代表**一条定向通道**；反向通道必须单独出现（§17-R14）。
4. `pathPerLink ≥ 1`；`qpNum ≥ 1`。

---

## 5. 输入 JSON 规格

c3engine 的契约是 C++ 结构体；本文为便于跨语言复现，规定一种**输入 JSON 映射**（字段名与 §4 一一对应）。参考实现（§18）直接消费这种 JSON。

### 5.1 `topo.json`

```jsonc
{
  "spineNum": 2,            // 可选，统计用
  "pathPerLink": 1,         // 必填，≥1
  "nodeList":  [ { "nodeId": "...", "groupId": "...", "portList": [ {"peerNodeIp","peerPortIp","peerGroupId"} ] } ],
  "torList":   [ ... ],
  "spineList": [ ... ]
}
```

### 5.2 `task.json`

```jsonc
{
  "taskId": "task1",
  "qpNum": 4,
  "deviceList":   [ {"deviceIp","rankId","serverIp"} ],
  "commPairList": [ ["deviceIp0","deviceIp16"], ... ]   // 可为空；Polish 用它恢复三元组
}
```

### 5.3 校验（不满足即失败，见 §14）

`topo.pathPerLink ≥ 1`；`nodeList` 中每条记录的 `nodeId` 唯一；`torList/nodeList` 的每条 `portList` 条目三个字段均非空；`spineList/nodeId` 非空且不重复；`spineList` 每个 `peerNodeIp` 必须能在 `torList` 或 `spineList` 中找到（§14-N7）；`task.deviceList` 的 `deviceIp` 不得重复且必须在 `nodeList` 中能找到。

---

## 6. 运行时状态模型（进程内存）

```
EngineState
├── mu: std::mutex                          // 单全局互斥锁（§13）
├── tasks: map<taskId, TaskState>           // 活跃任务注册表
├── links: map<LinkKey, Link>               // OXC 链路池（OxcLinksMap 的扁平化实现）
└── assignments: map<taskId, vector<AssignRecord>>  // 历史分配，用于退带宽与重建 ACL

TaskState { qpNum; ports: map<deviceIp, vector<uint32>>; pairs: vector<pair<sip,dip>>; }
LinkKey   = (srcGroupId, dstGroupId, srcMngIp, dstMngIp, dstPortIp)      // 五元组唯一
Link      { srcGroupId, dstGroupId, srcMngIp, dstMngIp, dstPortIp, used, capacity }
AssignRecord { taskId, sip, dip, sport, linkKey }
```

`OxcLinksMap`（原文的 `map<pair<src,dst>, priority_queue<Link>>`）在语义上等价于 `links` 按 `(srcGroupId,dstGroupId)` 分组后的集合；本规格要求实现**按需扫描取最小**而非依赖堆顺序，以保证确定性（§17-R6）。

---

## 7. 接口语义

### 7.1 `RawResult C3TurboRawStart(const TaskInfo& taskInfo, const TopoInfo& topoInfo, int qpNum)`

* **前置**：`qpNum ≥ 1`；`taskInfo.taskId` 非空；`deviceList` 非空且 deviceIp 无重复。
* **后置（成功）**：返回 map，key = 该任务涉及的每个 serverIp，value = §10 定义的配置文本；`EngineState` 中注册该任务、建立/复用 Link、把该任务的 NPU 端口块缓存。
* **失败**：返回**空 map**（不抛异常、不返回错误码）。失败清单见 §14-N1/N2/N11/N12。
* **副作用顺序**：先做"同 deviceIp 旧任务抢占"（§14-N3），再做端口分配与链路构建。

### 7.2 `int C3TurboRawStop(const std::string& taskId)`

* 命中：从 `tasks` 移除；把该任务所有 `AssignRecord` 的 `used -= QP_COST`（下限 0）；移除 `assignments`；返回 `SUCCESS(0)`。
* 未命中：返回 `INVALID_VALUE(-1)`，状态不变。

### 7.3 `int C3TurboReset()`

* 清空 `tasks`、`links`、`assignments`；返回 `SUCCESS(0)`。**未先 Stop 直接 Reset 是合法调用**（幂等，等价于全体 Stop）。

### 7.4 `std::vector<AclRule> C3TurboPolish(const TaskInfo& taskInfo, const TopoInfo& topoInfo, const std::set<OxcChannel>& topoChangeList, const std::vector<std::string>& involvedTasks)`

* **前置**：`taskInfo.taskId` 与 `involvedTasks` 中每个 taskId 都必须在 `tasks` 中存在且已由 RawStart 建立端口块；`taskInfo.commPairList` 中每个 deviceIp 必须属于对应任务（§14-N6）。
* **后置（成功）**：返回按 §12 排序的 ACL 列表；受影响任务的 `assignments` 被整体替换；`links` 已按变更后的拓扑重建并更新 `used`。
* **失败**：返回**空 vector**（§14）。
* **幂等**：同一 `taskId` 连续调用是合法的（§17-R11），结果覆盖上一次。

---

## 8. 全局常量与前缀规则

> ⚠️ 本节 `PORT_BASE = 4800` 及由端口总数推导的卡数上限，已在 [附录 C · E3] 中废止。

| 常量 | 值 | 依据 |
|---|---|---|
| `PORT_BASE` | `4800` | 原文样例中出现的首个源端口 |
| `PORT_MAX` | `65535` | UDP 端口上界；越界 ⇒ 失败（§14-N11） |
| `QP_COST` | `1` | 每个 QP 占 1 个带宽单位 |
| `PATH_BW_UNITS` | `16` | 每条 link 的基础容量单位（× pathPerLink） |
| `Link.capacity` | `PATH_BW_UNITS * pathPerLink` | §17-R4 |

**确定性规则（实现必须遵守）**

1. 所有集合遍历前先排序：字符串按 UTF-8 字节序，数值按大小。
2. 端口块分配顺序：`deviceList` 按 `rankId` 升序；`rankId` 相同则按 `deviceIp` 字节序。
3. 三元组枚举顺序：`taskId` 字节序 → `commPairList` 保持输入顺序 → 源端口升序。
4. 选路 tie-break：`(used/capacity)` 最小；相等时按键 `(srcMngIp, dstMngIp, dstPortIp)` 字节序最小。
5. ACL 排序：`sport` 升序 → `hop` 升序（1 在前）→ `sip` → `dip`。

---

## 9. 粗调算法 `C3TurboRawStart`

### 9.1 辅助函数

```
groupOf(dev)                = nodeList[dev.nodeId].groupId
torOf(dev)                  = nodeList[dev.nodeId].portList[0].peerNodeIp
torUplinkIp(tor, spine)     = torList[tor].portList 中 peerNodeIp==spine 的 peerPortIp（不存在→null）
spinesOfGroup(g)            = sorted( {torList[t].portList[*].peerNodeIp | groupOf(t)==g}
                                    ∪ {spineList[s].nodeId | groupOf(spineList[s])==g} )
dirEdges(gA, gB)            = sorted( {(spineList[s].nodeId, p.peerNodeIp, p.peerPortIp)
                                     | groupOf(spineList[s])==gA, p∈spineList[s].portList,
                                       spineGroup(p.peerNodeIp)==gB} )
```
`spineGroup(x)` = `spineList[x].groupId`（x 不在 spineList 中则为 `null`）。

### 9.2 算法

```
RAW_START(task, topo, qpNum):
  validate(task, topo, qpNum)                     # §14
  if exists active task T' with deviceSet(T') ∩ deviceSet(task) ≠ ∅:
      RAW_STOP(T')                                # 抢占，§14-N3
  devs ← sort(task.deviceList, by rankId, deviceIp)
  # 1) 端口块
  for i, d in enumerate(devs):
      base = PORT_BASE + i * qpNum
      if base + qpNum - 1 > PORT_MAX: return EMPTY
      tasks[task.taskId].ports[d.deviceIp] ← [base .. base+qpNum-1]
  tasks[task.taskId].qpNum ← qpNum
  # 2) 链路池（group 两两）
  groups ← sorted(unique(groupOf(d)))
  for (gA, gB) in combinations(groups, 2):
      nA ← |{d : groupOf(d)==gA}| ; nB ← |{d : groupOf(d)==gB}|
      L  ← max(1, min(nA,nB) DIV topo.pathPerLink)          # 整除；§17-R3
      SA ← spinesOfGroup(gA) ; SB ← spinesOfGroup(gB)
      avail ← dirEdges(gA, gB)
      if SA == [] or SB == []: continue                   # 组内无 spine ⇒ 该组对无链路（§14-N9）
      chosen ← []
      for i in 0..L-1:                                       # 循环均匀配对
          cand ← (SA[i mod |SA|], SB[i mod |SB|])
          if ∃ e∈avail with (e.src,e.dst)==cand and e∉chosen: chosen.append(e)
      for e in avail:                                        # 通道不足时按字典序补足
          if |chosen| >= L: break
          if e ∉ chosen: chosen.append(e)
      for e in chosen:
          key ← (gA, gB, e.src, e.dst, e.dstPortIp)
          if key ∉ links:
              links[key] ← {gA,gB,e.src,e.dst,e.dstPortIp, used=0, capacity=PATH_BW_UNITS*pathPerLink}
  # 3) 产出配置文本（§10）
  return map over sorted(serverIp) of renderConfig(task, serverIp, tasks[task.taskId].ports)
```

**要点**

* `L` 是"应打通条数"的**上界**：可用定向通道少于 L 时按字典序补齐，最多补到 `|avail|`；不能凭空造通道。
* 同一 `(gA,gB)` 的链路容量相同；如需表达非对称带宽（如 3:4:5:4×400G），在输入 `spineList` 中给出**平行条目**（同一对 spine、不同 `peerPortIp`），通道条数比例即带宽比例（§17-R15）。
* 粗调**不修改** `used`（初始占用由细调记账）。

---

## 10. 多 QP 配置文件文本格式

> ⚠️ **本节已废止**：现场实测的真实格式是**按有向通信对**给出端口列表（`sip,dip=sport0,sport1,...`，每对 ≤32 个），不是「每个 server 一份、每张卡一行」。规范性替代文本见 **[附录 C · E1]**；以下正文仅保留为历史基线，供复跑 §15 的旧黄金向量。

每个 server 一份文本，字节级定义如下（LF 换行，UTF-8，**末尾必须有一个 LF**）：

```
# c3engine multi-qp source port config v1
taskId=<taskId>
serverIp=<serverIp>
npu=<deviceIp> rank=<rankId> ports=<p1,p2,...,pqpNum> rank_tor=<tor 管理 IP>
```

* 第 4 行起每个属于该 server 的 NPU 一行，**按 rankId 升序**（同 rankId 按 deviceIp 字节序）。
* `ports` 逗号分隔、升序、十进制无空格。
* server 之间不共享文本；`RawResult` 的 key 为 `serverIp`。
* `<tor 管理 IP>` 取 `torOf(npu)`。

⚠️ 文件名以 `# ... v1` 开头是**格式版本标记**，解析方可据此拒绝未知版本。

---

## 11. 细调算法 `C3TurboPolish`

### 11.1 输入语义

* `topoChangeList`：发生变更的**组对**集合（`(srcGroupId,dstGroupId)`）。
* `involvedTasks`：调用方判定的受影响任务列表（判定规则由上游负责：某方向上 spine 上行链路数量或位置有变化 ⇒ 该方向上**有流量**的老任务受影响）。
* **裁定**：本次参与重算的任务集合 `workSet = sorted(unique(involvedTasks ∪ {taskInfo.taskId}))`（§17-R7）。

### 11.2 算法（六步，对应原始设计）

```
POLISH(task, topo, changeList, involvedTasks):
  validate(task, topo, changeList, involvedTasks)          # §14
  for (gA,gB) in changeList:                               # §14-N9：变更组对必须有定向通道
      if dirEdges(gA,gB) == []: return EMPTY
  workSet ← sorted(unique(involvedTasks ∪ {task.taskId}))
  # 步1 退还带宽
  for t in workSet:
      for rec in assignments[t]: links[rec.linkKey].used -= QP_COST   # 下限 0；link 不存在则跳过
  # 步2 删除变更组对涉及的链路
  for (gA,gB) in sorted(changeList):
      for key in links where key.srcGroupId==gA and key.dstGroupId==gB: delete links[key]
  # 步3 按最新拓扑重建这些组对的链路
  for (gA,gB) in sorted(changeList):
      for e in dirEdges(gA,gB):                              # 来自本次传入的 topo（新拓扑）
          key ← (gA,gB,e.src,e.dst,e.dstPortIp)
          if key ∉ links: links[key] ← {...新建, used=0, capacity=PATH_BW_UNITS*pathPerLink}
  # 步4 恢复三元组
  triples ← []
  for t in workSet:
      for (sip,dip) in tasks[t].pairs:                        # 保持输入顺序
          for sport in sorted(tasks[t].ports[sip]):
              triples.append((t, sip, dip, sport))
  # 步5 贪心分配最少负载路径
  assign ← []; acl ← []
  for (t,sip,dip,sport) in triples:
      gA ← groupOf(sip) ; gB ← groupOf(dip)
      cands ← [k in links : k.srcGroupId==gA and k.dstGroupId==gB]
      if cands == []: return EMPTY                            # §14-N12
      k ← argmin cands by (links[k].used / links[k].capacity, k.srcMngIp, k.dstMngIp, k.dstPortIp)
      links[k].used += QP_COST
      tor ← torOf(sip)
      hop1.NextHopIp ← torUplinkIp(tor, k.srcMngIp)           # 必存在，否则视为拓扑错误 ⇒ EMPTY
      append acl(hop=1, sip,dip,sport, nextHopIp=hop1.NextHopIp, mngIp=tor, task=t)
      append acl(hop=2, sip,dip,sport, nextHopIp=k.dstPortIp, mngIp=k.srcMngIp, task=t)
      append assign(t, sip,dip,sport, linkKey=k)
  # 步6 产出
  sort acl by (sport, hop, sip, dip)
  for t in workSet: assignments[t] ← [r in assign where r.taskId==t]
  return acl
```

### 11.3 语义说明（实现者必读）

1. **ACL 是逐跳的**：同一个三元组产生两条规则——第 1 跳下到入口 TOR（把流量锁定到本侧 spine 上行端口），第 2 跳下到该 spine（把跨组流量锁定到 OXC 通道出端口）。
2. `hop1.mngIp` = `torOf(sip)`；`hop2.mngIp` = `link.srcMngIp`（本侧 spine 管理 IP）。
3. `capacity` 是**软约束**：允许超载（`used > capacity`），但选路永远选 `used/capacity` 最小者；只有"无可用链路"才失败。
4. `used` 是记账值，不是实测值（§1.3）。
5. 只有 `changeList` 中的组对会被重建；未被变更的组对沿用现有链路池（其 `used` 已因步 1／步 5 更新）。

---

## 12. ACL 文本格式

```
ACL#<index> sip:<sip> dip:<dip> sport:<port> nextHop:<ip> mngIp:<ip> task:<taskId>
```

* `<index>`：从 `0` 起，按 §8 规则 5 排序后的序号。
* 字段间**单空格**分隔；文本行以 LF 连接，**末尾无 LF**。
* `sport` 十进制无前导零。
* 与结构体映射：`sip/dip/sport → AclRule.qp`，`nextHop → nextHopIp`，`mng Ip → mngIp`，`task → taskId`。
* 该文本格式是**审计/验证用**的规范化序列化；下发到 NCE-Fabric 的真实报文格式不在本规格范围（§1.3）。

---

## 13. 并发与生命周期

* 内部**单线程**；四个接口共用一把**全局互斥锁**，**不加超时**（等待方阻塞至锁释放）。
* `Polish` 视为**长事务**：它在持锁期间遍历所有受影响任务的全部三元组；调用方须预期其可能占用较长时间并阻塞 `RawStart`。
* 状态生命周期：`RawStart` 建立 → `RawStop` 释放 → `Reset` 全清；**不做持久化**（§17-R9）。进程重启后必须重新 `RawStart` 才能 `Polish`。

---

## 14. 异常矩阵

| 编号 | 场景 | 接口 | 期望行为 |
|---|---|---|---|
| N1 | `taskId` 为空 / `deviceList` 为空 / deviceIp 重复 / `qpNum ≤ 0` / 端口越界 | RawStart | 返回空 map，状态不变 |
| N2 | 活跃任务中已有相同 `taskId` | RawStart | 返回空 map，**不改动**已有任务 |
| N3 | 新任务 deviceIp 与某活跃任务重叠 | RawStart | **抢占**：对该旧任务执行 `RawStop` 语义，再为新任务分配；正常返回 |
| N4 | `RawStop` 的 taskId 不存在 | RawStop | 返回 `-1` |
| N5 | `involvedTasks` 中有不存在的 taskId | Polish | 返回空 vector |
| N6 | `commPairList` 中 deviceIp 不属于对应任务 | Polish | 返回空 vector |
| N7 | `spineList` 中 spine IP 在 `torList`/`spineList` 中找不到 | Polish/RawStart | 返回空 |
| N8 | `spineList` 中 spine IP 为空串或重复 | Polish/RawStart | 返回空 |
| N9 | `topoChangeList` 中的组对在拓扑中不存在任何定向通道 | Polish | 返回空 vector |
| N10 | `topoInfo.pathPerLink == 0` | 两者 | 返回空 |
| N11 | 端口块超过 `PORT_MAX` | RawStart | 返回空 map；且**不注册**该任务（避免半成品状态） |
| N12 | 某三元组找不到任何可用链路 | Polish | 返回空 vector；**已发生的磁盘/内存变更需回滚**（实现须先记账后提交，或先复制再替换） |
| N13 | 重复 `Polish` 同一 taskId | Polish | 合法，覆盖上一次结果（幂等） |
| N14 | 未 `RawStop` 直接 `Reset` | Reset | 合法，全体清空 |

**实现纪律**：任何返回"失败"的调用都必须保持可观察状态与调用前**一致**（原子性）。参考实现（§18）用"副本上计算、成功后替换"满足该要求。

---

## 15. 测试向量

以下输入/输出是**判定基准**。实现必须逐字节复现 §15.3–§15.5 的黄金输出。

> ⚠️ 本节向量属于**旧模型基线**（每卡连续端口 + `PORT_BASE=4800`）。现场实测已证伪该模型，故这些黄金值只能证明「旧规格实现自洽」，**不能作为新格式的验收依据**；重新基线的条件见 [附录 C · E4]。

### 15.1 `topo.json`（记为 T1 拓扑）

```json
{"spineNum":2,"pathPerLink":1,
 "nodeList":[
  {"nodeId":"deviceIp0","groupId":"0","portList":[{"peerNodeIp":"torIp0","peerPortIp":"torIp0-p00","peerGroupId":"0"}]},
  {"nodeId":"deviceIp1","groupId":"0","portList":[{"peerNodeIp":"torIp0","peerPortIp":"torIp0-p01","peerGroupId":"0"}]},
  {"nodeId":"deviceIp8","groupId":"0","portList":[{"peerNodeIp":"torIp0","peerPortIp":"torIp0-p08","peerGroupId":"0"}]},
  {"nodeId":"deviceIp9","groupId":"0","portList":[{"peerNodeIp":"torIp0","peerPortIp":"torIp0-p09","peerGroupId":"0"}]},
  {"nodeId":"deviceIp16","groupId":"1","portList":[{"peerNodeIp":"torIp1","peerPortIp":"torIp1-p16","peerGroupId":"1"}]},
  {"nodeId":"deviceIp17","groupId":"1","portList":[{"peerNodeIp":"torIp1","peerPortIp":"torIp1-p17","peerGroupId":"1"}]},
  {"nodeId":"deviceIp18","groupId":"1","portList":[{"peerNodeIp":"torIp1","peerPortIp":"torIp1-p18","peerGroupId":"1"}]},
  {"nodeId":"deviceIp19","groupId":"1","portList":[{"peerNodeIp":"torIp1","peerPortIp":"torIp1-p19","peerGroupId":"1"}]}],
 "torList":[
  {"nodeId":"torIp0","groupId":"0","portList":[
    {"peerNodeIp":"spineIp0-3","peerPortIp":"spine0-3Ip0","peerGroupId":"0"},
    {"peerNodeIp":"spineIp0-5","peerPortIp":"spine0-5Ip0","peerGroupId":"0"}]},
  {"nodeId":"torIp1","groupId":"1","portList":[
    {"peerNodeIp":"spineIp1-3","peerPortIp":"spine1-3Ip0","peerGroupId":"1"},
    {"peerNodeIp":"spineIp1-5","peerPortIp":"spine1-5Ip0","peerGroupId":"1"}]}],
 "spineList":[
  {"nodeId":"spineIp0-3","groupId":"0","portList":[{"peerNodeIp":"spineIp1-3","peerPortIp":"spine1-3Ip1000","peerGroupId":"1"}]},
  {"nodeId":"spineIp0-5","groupId":"0","portList":[{"peerNodeIp":"spineIp1-5","peerPortIp":"spine1-5Ip1000","peerGroupId":"1"}]},
  {"nodeId":"spineIp1-3","groupId":"1","portList":[{"peerNodeIp":"spineIp0-3","peerPortIp":"spine0-3Ip1000","peerGroupId":"0"}]},
  {"nodeId":"spineIp1-5","groupId":"1","portList":[{"peerNodeIp":"spineIp0-5","peerPortIp":"spine0-5Ip1000","peerGroupId":"0"}]}]}
```

### 15.2 `task.json`（记为 task1，qpNum=4）

```json
{"taskId":"task1","qpNum":4,
 "deviceList":[{"deviceIp":"deviceIp0","rankId":0,"serverIp":"sIp0"},
   {"deviceIp":"deviceIp1","rankId":1,"serverIp":"sIp0"},
   {"deviceIp":"deviceIp8","rankId":8,"serverIp":"sIp0"},
   {"deviceIp":"deviceIp9","rankId":9,"serverIp":"sIp0"},
   {"deviceIp":"deviceIp16","rankId":16,"serverIp":"sIp1"},
   {"deviceIp":"deviceIp17","rankId":17,"serverIp":"sIp1"},
   {"deviceIp":"deviceIp18","rankId":18,"serverIp":"sIp1"},
   {"deviceIp":"deviceIp19","rankId":19,"serverIp":"sIp1"}],
 "commPairList":[["deviceIp0","deviceIp16"],["deviceIp1","deviceIp17"],
                 ["deviceIp8","deviceIp18"],["deviceIp9","deviceIp19"]]}
```

### 15.3 T1 黄金输出：`RawStart(task1, topo, 4)` 的配置文本

`serverIp = sIp0`（末尾含一个 LF）：

```
# c3engine multi-qp source port config v1
taskId=task1
serverIp=sIp0
npu=deviceIp0 rank=0 ports=4800,4801,4802,4803 rank_tor=torIp0
npu=deviceIp1 rank=1 ports=4804,4805,4806,4807 rank_tor=torIp0
npu=deviceIp8 rank=8 ports=4808,4809,4810,4811 rank_tor=torIp0
npu=deviceIp9 rank=9 ports=4812,4813,4814,4815 rank_tor=torIp0
```

`serverIp = sIp1`：

```
# c3engine multi-qp source port config v1
taskId=task1
serverIp=sIp1
npu=deviceIp16 rank=16 ports=4816,4817,4818,4819 rank_tor=torIp1
npu=deviceIp17 rank=17 ports=4820,4821,4822,4823 rank_tor=torIp1
npu=deviceIp18 rank=18 ports=4824,4825,4826,4827 rank_tor=torIp1
npu=deviceIp19 rank=19 ports=4828,4829,4830,4831 rank_tor=torIp1
```

### 15.4 T1 黄金输出：`Polish(task1, topo, {("0","1")}, {})`

（先在同一个 EngineState 上按顺序执行 `RawStart` → `Polish`；ACL 文本 32 行，末尾无 LF）

```
ACL#0 sip:deviceIp0 dip:deviceIp16 sport:4800 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#1 sip:deviceIp0 dip:deviceIp16 sport:4800 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#2 sip:deviceIp0 dip:deviceIp16 sport:4801 nextHop:spine0-5Ip0 mngIp:torIp0 task:task1
ACL#3 sip:deviceIp0 dip:deviceIp16 sport:4801 nextHop:spine1-5Ip1000 mngIp:spineIp0-5 task:task1
ACL#4 sip:deviceIp0 dip:deviceIp16 sport:4802 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#5 sip:deviceIp0 dip:deviceIp16 sport:4802 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#6 sip:deviceIp0 dip:deviceIp16 sport:4803 nextHop:spine0-5Ip0 mngIp:torIp0 task:task1
ACL#7 sip:deviceIp0 dip:deviceIp16 sport:4803 nextHop:spine1-5Ip1000 mngIp:spineIp0-5 task:task1
ACL#8 sip:deviceIp1 dip:deviceIp17 sport:4804 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#9 sip:deviceIp1 dip:deviceIp17 sport:4804 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#10 sip:deviceIp1 dip:deviceIp17 sport:4805 nextHop:spine0-5Ip0 mngIp:torIp0 task:task1
ACL#11 sip:deviceIp1 dip:deviceIp17 sport:4805 nextHop:spine1-5Ip1000 mngIp:spineIp0-5 task:task1
ACL#12 sip:deviceIp1 dip:deviceIp17 sport:4806 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#13 sip:deviceIp1 dip:deviceIp17 sport:4806 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#14 sip:deviceIp1 dip:deviceIp17 sport:4807 nextHop:spine0-5Ip0 mngIp:torIp0 task:task1
ACL#15 sip:deviceIp1 dip:deviceIp17 sport:4807 nextHop:spine1-5Ip1000 mngIp:spineIp0-5 task:task1
ACL#16 sip:deviceIp8 dip:deviceIp18 sport:4808 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#17 sip:deviceIp8 dip:deviceIp18 sport:4808 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#18 sip:deviceIp8 dip:deviceIp18 sport:4809 nextHop:spine0-5Ip0 mngIp:torIp0 task:task1
ACL#19 sip:deviceIp8 dip:deviceIp18 sport:4809 nextHop:spine1-5Ip1000 mngIp:spineIp0-5 task:task1
ACL#20 sip:deviceIp8 dip:deviceIp18 sport:4810 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#21 sip:deviceIp8 dip:deviceIp18 sport:4810 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#22 sip:deviceIp8 dip:deviceIp18 sport:4811 nextHop:spine0-5Ip0 mngIp:torIp0 task:task1
ACL#23 sip:deviceIp8 dip:deviceIp18 sport:4811 nextHop:spine1-5Ip1000 mngIp:spineIp0-5 task:task1
ACL#24 sip:deviceIp9 dip:deviceIp19 sport:4812 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#25 sip:deviceIp9 dip:deviceIp19 sport:4812 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#26 sip:deviceIp9 dip:deviceIp19 sport:4813 nextHop:spine0-5Ip0 mngIp:torIp0 task:task1
ACL#27 sip:deviceIp9 dip:deviceIp19 sport:4813 nextHop:spine1-5Ip1000 mngIp:spineIp0-5 task:task1
ACL#28 sip:deviceIp9 dip:deviceIp19 sport:4814 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#29 sip:deviceIp9 dip:deviceIp19 sport:4814 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#30 sip:deviceIp9 dip:deviceIp19 sport:4815 nextHop:spine0-5Ip0 mngIp:torIp0 task:task1
ACL#31 sip:deviceIp9 dip:deviceIp19 sport:4815 nextHop:spine1-5Ip1000 mngIp:spineIp0-5 task:task1
```

分配后的链路池应为：`(0,1,spineIp0-3,spineIp1-3,spine1-3Ip1000) used=8 cap=16`、`(0,1,spineIp0-5,spineIp1-5,spine1-5Ip1000) used=8 cap=16`。

### 15.5 T2 黄金输出：拓扑变更后重建（通道数从 2 降到 1）

输入：`topo2` = T1 拓扑**双向删除** `0↔5` 这条 OXC 通道——即删除 `spineList` 中 `nodeId == "spineIp0-5"` 的条目**以及** `peerNodeIp == "spineIp0-5"` 的条目（`spineIp1-5 → spineIp0-5`）；`changeList = {("0","1")}`；`involvedTasks = {}`；在**新的** EngineState 上先 `RawStart(task1, topo2, 4)` 再 `Polish(task1, topo2, ...)`。

⚠️ 只删一侧会留下悬空引用，触发 §14-N7 ⇒ 返回空 vector。测试向量要求双向删除。

期望：`dirEdges("0","1")` 只剩 `(spineIp0-3, spineIp1-3, spine1-3Ip1000)`；链路池唯一链路 `(0,1,spineIp0-3,spineIp1-3,spine1-3Ip1000)`，`used=16 cap=16`（容量软约束，允许恰好满载）；ACL 32 行全部指向该链路：

```
ACL#0 sip:deviceIp0 dip:deviceIp16 sport:4800 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#1 sip:deviceIp0 dip:deviceIp16 sport:4800 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#2 sip:deviceIp0 dip:deviceIp16 sport:4801 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#3 sip:deviceIp0 dip:deviceIp16 sport:4801 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#4 sip:deviceIp0 dip:deviceIp16 sport:4802 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#5 sip:deviceIp0 dip:deviceIp16 sport:4802 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#6 sip:deviceIp0 dip:deviceIp16 sport:4803 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#7 sip:deviceIp0 dip:deviceIp16 sport:4803 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#8 sip:deviceIp1 dip:deviceIp17 sport:4804 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#9 sip:deviceIp1 dip:deviceIp17 sport:4804 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#10 sip:deviceIp1 dip:deviceIp17 sport:4805 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#11 sip:deviceIp1 dip:deviceIp17 sport:4805 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#12 sip:deviceIp1 dip:deviceIp17 sport:4806 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#13 sip:deviceIp1 dip:deviceIp17 sport:4806 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#14 sip:deviceIp1 dip:deviceIp17 sport:4807 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#15 sip:deviceIp1 dip:deviceIp17 sport:4807 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#16 sip:deviceIp8 dip:deviceIp18 sport:4808 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#17 sip:deviceIp8 dip:deviceIp18 sport:4808 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#18 sip:deviceIp8 dip:deviceIp18 sport:4809 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#19 sip:deviceIp8 dip:deviceIp18 sport:4809 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#20 sip:deviceIp8 dip:deviceIp18 sport:4810 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#21 sip:deviceIp8 dip:deviceIp18 sport:4810 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#22 sip:deviceIp8 dip:deviceIp18 sport:4811 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#23 sip:deviceIp8 dip:deviceIp18 sport:4811 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#24 sip:deviceIp9 dip:deviceIp19 sport:4812 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#25 sip:deviceIp9 dip:deviceIp19 sport:4812 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#26 sip:deviceIp9 dip:deviceIp19 sport:4813 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#27 sip:deviceIp9 dip:deviceIp19 sport:4813 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#28 sip:deviceIp9 dip:deviceIp19 sport:4814 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#29 sip:deviceIp9 dip:deviceIp19 sport:4814 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#30 sip:deviceIp9 dip:deviceIp19 sport:4815 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#31 sip:deviceIp9 dip:deviceIp19 sport:4815 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
```

### 15.6 T3 黄金输出：拓扑非对称（同一 spine 对上 2 条通道 vs 1 条）

输入：`topo3` = T1 拓扑，在 `spineList` 中 `nodeId == "spineIp0-3"` 的 `portList` 里**追加一条平行条目**：

```json
{"peerNodeIp":"spineIp1-3","peerPortIp":"spine1-3Ip1001","peerGroupId":"1"}
```

即在 `(spineIp0-3 → spineIp1-3)` 这条物理方向上存在 **2 条** OXC 通道（出端口 `spine1-3Ip1000` 与 `spine1-3Ip1001`），而 `(spineIp0-5 → spineIp1-5)` 只有 1 条。`changeList = {("0","1")}`、`involvedTasks = {}`，新 EngineState 上先 `RawStart` 再 `Polish`。

**这正是"拓扑非对称"的建模方式**（§17-R15）：带宽差异用平行通道条数表达，QP 应按通道条数比例分布，而不是按 spine 平均分。

期望链路池（正向）：

```
(0,1,spineIp0-3,spineIp1-3,spine1-3Ip1000) used=6 cap=16
(0,1,spineIp0-3,spineIp1-3,spine1-3Ip1001) used=5 cap=16
(0,1,spineIp0-5,spineIp1-5,spine1-5Ip1000) used=5 cap=16
```

⇒ `spineIp0-3` 方向共 11 个 QP、`spineIp0-5` 方向 5 个，接近 2:1，与通道条数比一致（检验"按带宽而非按 spine 平均"）。

期望 ACL（32 行，末尾无 LF）：

```
ACL#0 sip:deviceIp0 dip:deviceIp16 sport:4800 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#1 sip:deviceIp0 dip:deviceIp16 sport:4800 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#2 sip:deviceIp0 dip:deviceIp16 sport:4801 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#3 sip:deviceIp0 dip:deviceIp16 sport:4801 nextHop:spine1-3Ip1001 mngIp:spineIp0-3 task:task1
ACL#4 sip:deviceIp0 dip:deviceIp16 sport:4802 nextHop:spine0-5Ip0 mngIp:torIp0 task:task1
ACL#5 sip:deviceIp0 dip:deviceIp16 sport:4802 nextHop:spine1-5Ip1000 mngIp:spineIp0-5 task:task1
ACL#6 sip:deviceIp0 dip:deviceIp16 sport:4803 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#7 sip:deviceIp0 dip:deviceIp16 sport:4803 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#8 sip:deviceIp1 dip:deviceIp17 sport:4804 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#9 sip:deviceIp1 dip:deviceIp17 sport:4804 nextHop:spine1-3Ip1001 mngIp:spineIp0-3 task:task1
ACL#10 sip:deviceIp1 dip:deviceIp17 sport:4805 nextHop:spine0-5Ip0 mngIp:torIp0 task:task1
ACL#11 sip:deviceIp1 dip:deviceIp17 sport:4805 nextHop:spine1-5Ip1000 mngIp:spineIp0-5 task:task1
ACL#12 sip:deviceIp1 dip:deviceIp17 sport:4806 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#13 sip:deviceIp1 dip:deviceIp17 sport:4806 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#14 sip:deviceIp1 dip:deviceIp17 sport:4807 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#15 sip:deviceIp1 dip:deviceIp17 sport:4807 nextHop:spine1-3Ip1001 mngIp:spineIp0-3 task:task1
ACL#16 sip:deviceIp8 dip:deviceIp18 sport:4808 nextHop:spine0-5Ip0 mngIp:torIp0 task:task1
ACL#17 sip:deviceIp8 dip:deviceIp18 sport:4808 nextHop:spine1-5Ip1000 mngIp:spineIp0-5 task:task1
ACL#18 sip:deviceIp8 dip:deviceIp18 sport:4809 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#19 sip:deviceIp8 dip:deviceIp18 sport:4809 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#20 sip:deviceIp8 dip:deviceIp18 sport:4810 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#21 sip:deviceIp8 dip:deviceIp18 sport:4810 nextHop:spine1-3Ip1001 mngIp:spineIp0-3 task:task1
ACL#22 sip:deviceIp8 dip:deviceIp18 sport:4811 nextHop:spine0-5Ip0 mngIp:torIp0 task:task1
ACL#23 sip:deviceIp8 dip:deviceIp18 sport:4811 nextHop:spine1-5Ip1000 mngIp:spineIp0-5 task:task1
ACL#24 sip:deviceIp9 dip:deviceIp19 sport:4812 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#25 sip:deviceIp9 dip:deviceIp19 sport:4812 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
ACL#26 sip:deviceIp9 dip:deviceIp19 sport:4813 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#27 sip:deviceIp9 dip:deviceIp19 sport:4813 nextHop:spine1-3Ip1001 mngIp:spineIp0-3 task:task1
ACL#28 sip:deviceIp9 dip:deviceIp19 sport:4814 nextHop:spine0-5Ip0 mngIp:torIp0 task:task1
ACL#29 sip:deviceIp9 dip:deviceIp19 sport:4814 nextHop:spine1-5Ip1000 mngIp:spineIp0-5 task:task1
ACL#30 sip:deviceIp9 dip:deviceIp19 sport:4815 nextHop:spine0-3Ip0 mngIp:torIp0 task:task1
ACL#31 sip:deviceIp9 dip:deviceIp19 sport:4815 nextHop:spine1-3Ip1000 mngIp:spineIp0-3 task:task1
```

### 15.7 自校验哈希（SHA-256，UTF-8 字节）

| 对象 | 文本范围 | SHA-256 |
|---|---|---|
| T1 `sIp0` 配置 | §15.3 第一段，含末尾 LF | `cbf632e66026bb407846ae98a53dbe3aaaef685b838dfba8fe081875c6bfcbd4` |
| T1 `sIp1` 配置 | §15.3 第二段，含末尾 LF | `92a99b106c494e7f7926c83255171240c71eadbb4f134026d0ce9ffd85c99c0a` |
| T1 ACL | §15.4，行以 LF 连接、末尾无 LF | `7f04e18d7a7c5ceceb405429e6accc1a7d1ebce8173e31904a95339847dfba5b` |
| T2 ACL | §15.5，行以 LF 连接、末尾无 LF | `98adace547235105c00a63dd5002e69b8735695903de8600b1cbeed1de61e3b4` |
| T3 ACL | §15.6，行以 LF 连接、末尾无 LF | `279f326d587d27a77e62560b04b9e987659a5b0c89b13164a87a674dccab69d3` |

### 15.8 负向向量（对应 §14）

| 用例 | 操作 | 期望 |
|---|---|---|
| NEG-1 | `RawStart` 用 task.json 但 `qpNum=0` | 空 map；`tasks` 无该 taskId |
| NEG-2 | 连续两次 `RawStart` 相同 taskId | 第二次为空 map；第一次结果仍可用 |
| NEG-3 | 新 task 的 deviceIp 与 task1 重叠 | 返回非空；task1 已被移除（后续 `RawStop("task1")` 返回 -1） |
| NEG-4 | `Polish` 传入 `involvedTasks={"noSuchTask"}` | 空 vector；无状态变更 |
| NEG-5 | `Polish` 传入 `changeList={("9","9")}` | 空 vector |
| NEG-6 | `Polish` 传入 commPair `("deviceIp0","deviceIp99")` | 空 vector |
| NEG-7 | `RawStop("noSuchTask")` | `-1` |
| NEG-8 | `Reset()` 后 `Polish` | 空 vector（任务已不存在） |

---

## 16. 验收清单

实现完成后逐项勾选（外部 AI 自测同样按此表）：

- [ ] 1. §15.3 两份配置文本与黄金输出**逐字节一致**，SHA-256 命中 §15.7。
- [ ] 2. §15.4 ACL 输出与黄金一致（32 行、顺序、字段），SHA-256 命中。
- [ ] 3. §15.5 拓扑变更后 ACL 全部收敛到剩余唯一链路，SHA-256 命中。
- [ ] 4. §15.8 八个负向用例全部符合期望，且失败调用**不留下状态**（§14 原子性纪律）。
- [ ] 5. `RawStop` 后对应链路 `used` 正确回退；`Reset` 后链路池清空。
- [ ] 6. 抢占（NEG-3）后旧任务的 `assignments` 与 `used` 均已释放。
- [ ] 7. 并发调用四个接口不出现数据竞争（持全局锁即可）。
- [ ] 8. 重复 `Polish` 同一 taskId 结果稳定（幂等；两次输出哈希相同）。
- [ ] 9. §15.6 拓扑非对称用例：平行通道场景下 QP 分布为 6/5/5（spineIp0-3 方向共 11、spineIp0-5 方向 5），ACL 逐字节一致并命中哈希 —— 即"按带宽比例而非按 spine 平均"。
- [ ] 10. 大输入烟测：把 `task1` 复制为 8 个 task（各 128 NPU）、`changeList` 含 3 个组对，验证单次 `Polish` 完成且无 O(n²) 爆炸（`links` 数量应远小于 task 数量 × 端口数）。

---

## 17. 裁定表（本文与原文档的差异）

原始文档（两份内部设计文档）在以下 15 处未闭合或未定义。表内给出本文的**规范性裁定**，标注"原始依据"以便追溯。

> ⚠️ 其中 **R2（端口分配）已被 [附录 C · E2] 修订**，改为按通信对给出端口列表；并新增 R16/R17，约束端口键的方向性与链路的有向建模。

| 编号 | 原始文档的说法 | 本文裁定 | 理由 |
|---|---|---|---|
| **R1** | 粗调版 `TopoPort{peerNodeIp,peerPortId,localPortIp,peerPortIp}`；细调版 `TopoPort{peerNodeIp,peerPortIp,peerGroupId}`，两者冲突，且原文写"以实际头文件为准" | 统一采用细调版的 `groupId` 体系（§4） | 细调是演进版本且引入了 group 语义 |
| **R2** | 只说"为每张 NPU 指定多 QP 源端口""端口按上行链路分段"，未给公式 | 每张 NPU 一段连续端口：`base = 4800 + index * qpNum`，`index` 为按 rankId 排序后的全局序号 | 与样例 `qpNum=4 → 4800..4803` 一致且全局确定 |
| **R3** | `链路数 = min(group1 卡数, group2 卡数) / path_per_link` | 整除，且 `L = max(1, ...)`；通道不足时按字典序补足到可用通道数 | 消除除零与"应连但无通道"的歧义 |
| **R4** | `Link.mBandWidth` 仅示意为 0，"负重最轻"未定义 | `QP_COST=1`；`capacity = 16 * pathPerLink`；软约束 | 使记账与选路可判定 |
| **R5** | ACL 样例中 `nextHopIp/mngIp` 有 TOR 与 spine 两种取值，规则未写 | 同一三元组产生两跳：hop1 下 TOR（下一跳=TOR→本侧 spine 上行口 IP），hop2 下 src spine（下一跳=OXC 对端出端口 IP） | 样例与 `localPortIp/peerPortIp` 语义一致 |
| **R6** | `priority_queue<Links>` | 取最小用**确定性扫描 + 显式 tie-break**，不依赖堆内部顺序 | 堆顺序对相等优先级不保证确定性 |
| **R7** | "遍历 currentTask + involvedTasks" | `workSet = involvedTasks ∪ {currentTask}`，去重排序 | 原文未说明两者关系 |
| **R8** | "受影响任务的判定"写在外部流程（NetMind 侧） | 引擎只接收 `involvedTasks` 并复核存在性，不自行判定 | 保持接口职责边界 |
| **R9** | 未提状态持久化；但流程要求"恢复历史三元组" | 内存缓存，不持久化；重启后必须重跑 `RawStart` | 无原文依据则不臆造持久化格式 |
| **R10** | Polish 失败仅说"空代表失败" | 所有校验/无路可走 ⇒ 返回空 vector，且状态原子回滚 | 实现可判定 |
| **R11** | DFX 列了"同一 taskId 重复调用"却未给行为 | 视为合法幂等重算，覆盖旧结果 | 符合"拓扑反复变化需重算"的实际语义 |
| **R12** | 样例 ACL 输出（`ACL#0..`）只是 `cout` 打印，未被断言 | **样例不作为判定基准**；以 §15 的黄金输出为准 | 原样例与其自身规则不自洽（同一 `sport` 映射到多条不同链路且无规则解释） |
| **R13** | 粗调文档声明单线程 + mutex 无超时；细调未声明 | 四个接口共用一把全局锁，任一接口都可能阻塞任意时长 | 与粗调文档保持一致，保守且可实现 |
| **R14** | `spineList` 注释为 OXС 场景下 Spine-Spine 连接，未说明方向性 | 每个条目是**定向通道**；反向须显式给出 | 避免实现者猜测双向语义 |
| **R15** | 幻灯片指出"拓扑非对称"是挑战（QP=8、上行 3/4/5/4×400G），正文无解法 | 用**平行通道条目**建模非对称：同一 spine 对上多条通道 ⇒ 容量按条数比例 | 在不引入带宽字段的前提下表达非对称 |

---

## 18. 附录：参考实现（Python 3，可直接运行）

> 该实现严格按 §4–§14 编写，已通过 §15 全部黄金输出校验（§15.7 哈希命中）。外部实现者可把它当"可执行的规格"；也建议独立实现后用它交叉验证。

```python
# -*- coding: utf-8 -*-
import json, itertools

PORT_BASE, PORT_MAX = 4800, 65535
PATH_BW_UNITS, QP_COST = 16, 1

def _maps(topo):
    return ({n["nodeId"]: n for n in topo["nodeList"]},
            {n["nodeId"]: n for n in topo["torList"]},
            {n["nodeId"]: n for n in topo["spineList"]})

def group_of(dev, topo):   return _maps(topo)[0][dev]["groupId"]
def tor_of(dev, topo):     return _maps(topo)[0][dev]["portList"][0]["peerNodeIp"]

def tor_uplink_ip(tor, spine, topo):
    for p in _maps(topo)[1][tor]["portList"]:
        if p["peerNodeIp"] == spine:
            return p["peerPortIp"]
    return None

def spine_group(sp, topo):
    n = _maps(topo)[2].get(sp)
    return n["groupId"] if n else None

def spines_of_group(g, topo):
    _, tors, spines = _maps(topo)
    s = set()
    for t in tors.values():
        if t["groupId"] == g:
            s |= {p["peerNodeIp"] for p in t["portList"]}
    for n in spines.values():
        if n["groupId"] == g:
            s.add(n["nodeId"])
    return sorted(s)

def dir_edges(gA, gB, topo):
    out = []
    for n in _maps(topo)[2].values():
        if n["groupId"] != gA:
            continue
        for p in n["portList"]:
            if spine_group(p["peerNodeIp"], topo) == gB:
                out.append((n["nodeId"], p["peerNodeIp"], p["peerPortIp"]))
    return sorted(out)

def validate(task, topo, qp_num=None):
    _, tors, spines = _maps(topo)
    if topo["pathPerLink"] < 1 or not task["taskId"]:
        return False
    ips = [d["deviceIp"] for d in task["deviceList"]]
    if not ips or len(set(ips)) != len(ips):
        return False
    nodes = _maps(topo)[0]
    for d in task["deviceList"]:
        if d["deviceIp"] not in nodes:
            return False
        tor = tor_of(d["deviceIp"], topo)
        if tor not in tors:
            return False
    seen = set()
    for n in spines.values():
        if not n["nodeId"] or n["nodeId"] in seen:
            return False
        seen.add(n["nodeId"])
        for p in n["portList"]:
            if p["peerNodeIp"] not in tors and p["peerNodeIp"] not in spines:
                return False
    if qp_num is not None and (qp_num < 1 or
            PORT_BASE + max(0, len(ips) - 1) * qp_num + qp_num - 1 > PORT_MAX):
        return False
    return True

class Engine:
    def __init__(self):
        self.tasks = {}      # taskId -> {"qpNum","ports","pairs"}
        self.links = {}      # (gA,gB,src,dst,dstPortIp) -> dict
        self.assign = {}     # taskId -> [record]

    # ---- 内部 ----
    def _release(self, task_id):
        for r in self.assign.get(task_id, []):
            k = r["linkKey"]
            if k in self.links:
                self.links[k]["used"] = max(0, self.links[k]["used"] - QP_COST)
        self.assign.pop(task_id, None)

    def _stop(self, task_id):
        if task_id not in self.tasks:
            return False
        self._release(task_id)
        del self.tasks[task_id]
        return True

    def _add_links_for_pair(self, gA, gB, topo, upper):
        avail = dir_edges(gA, gB, topo)
        SA, SB = spines_of_group(gA, topo), spines_of_group(gB, topo)
        if not SA or not SB:                     # 组内无 spine（如未知组对）⇒ 不建链路
            return
        chosen = []
        for i in range(upper):
            cand = (SA[i % len(SA)], SB[i % len(SB)])
            for e in avail:
                if (e[0], e[1]) == cand and e not in chosen:
                    chosen.append(e)
        for e in avail:
            if len(chosen) >= upper:
                break
            if e not in chosen:
                chosen.append(e)
        for e in chosen:
            k = (gA, gB, e[0], e[1], e[2])
            if k not in self.links:
                self.links[k] = {"srcGroup": gA, "dstGroup": gB, "srcMngIp": e[0],
                                 "dstMngIp": e[1], "dstPortIp": e[2], "used": 0,
                                 "capacity": PATH_BW_UNITS * topo["pathPerLink"]}

    # ---- 接口 ----
    def raw_start(self, task, topo, qp_num):
        if not validate(task, topo, qp_num):
            return {}
        tid = task["taskId"]
        if tid in self.tasks:
            return {}
        dev_ip = {d["deviceIp"] for d in task["deviceList"]}
        for other in list(self.tasks):
            if dev_ip & self.tasks[other]["devIps"]:
                self._stop(other)                      # 抢占
        devs = sorted(task["deviceList"], key=lambda d: (d["rankId"], d["deviceIp"]))
        ports = {}
        for i, d in enumerate(devs):
            base = PORT_BASE + i * qp_num
            ports[d["deviceIp"]] = list(range(base, base + qp_num))
        self.tasks[tid] = {"qpNum": qp_num, "ports": ports, "devIps": dev_ip,
                           "pairs": [tuple(p) for p in task.get("commPairList", [])]}
        groups = sorted({group_of(d["deviceIp"], topo) for d in devs})
        for gA, gB in itertools.combinations(groups, 2):
            nA = sum(1 for d in devs if group_of(d["deviceIp"], topo) == gA)
            nB = sum(1 for d in devs if group_of(d["deviceIp"], topo) == gB)
            upper = max(1, min(nA, nB) // topo["pathPerLink"])
            self._add_links_for_pair(gA, gB, topo, upper)
            self._add_links_for_pair(gB, gA, topo, upper)   # 反向同样需要
        # 配置文本
        out = {}
        servers = {}
        for d in devs:
            servers.setdefault(d["serverIp"], []).append(d)
        for sip in sorted(servers):
            lines = ["# c3engine multi-qp source port config v1",
                     "taskId=%s" % tid, "serverIp=%s" % sip]
            for d in sorted(servers[sip], key=lambda x: (x["rankId"], x["deviceIp"])):
                lines.append("npu=%s rank=%d ports=%s rank_tor=%s" % (
                    d["deviceIp"], d["rankId"],
                    ",".join(str(p) for p in ports[d["deviceIp"]]),
                    tor_of(d["deviceIp"], topo)))
            out[sip] = "\n".join(lines) + "\n"
        return out

    def raw_stop(self, task_id):
        return 0 if self._stop(task_id) else -1

    def reset(self):
        self.tasks.clear(); self.links.clear(); self.assign.clear()
        return 0

    def polish(self, task, topo, change_list, involved):
        if not validate(task, topo):
            return []
        tid = task["taskId"]
        work = sorted(set(involved) | {tid})
        for t in work:
            if t not in self.tasks:
                return []
        pairs = [tuple(p) for p in task.get("commPairList", [])]
        for (s, d) in pairs:
            if s not in self.tasks[tid]["ports"] or d not in self.tasks[tid]["ports"]:
                if not any(s in self.tasks[t]["ports"] and d in self.tasks[t]["ports"] for t in work):
                    return []
        # 快照（原子性：失败则不改动）
        snap_links = {k: dict(v) for k, v in self.links.items()}
        snap_assign = {t: list(v) for t, v in self.assign.items()}
        for (gA, gB) in change_list:              # §14-N9：变更组对必须在拓扑里有定向通道
            if not dir_edges(gA, gB, topo):
                return []
        try:
            self.tasks[tid]["pairs"] = pairs
            for t in work:
                self._release(t)
            for gA, gB in sorted(change_list):
                for k in [k for k in self.links
                          if self.links[k]["srcGroup"] == gA and self.links[k]["dstGroup"] == gB]:
                    del self.links[k]
            for gA, gB in sorted(change_list):
                upper = len(dir_edges(gA, gB, topo)) or 1
                self._add_links_for_pair(gA, gB, topo, upper)
            triples = []
            for t in work:
                for (s, d) in self.tasks[t]["pairs"]:
                    for sport in sorted(self.tasks[t]["ports"].get(s, [])):
                        triples.append((t, s, d, sport))
            acl, assign = [], []
            for (t, s, d, sport) in triples:
                gA, gB = group_of(s, topo), group_of(d, topo)
                cands = [k for k in self.links
                         if self.links[k]["srcGroup"] == gA and self.links[k]["dstGroup"] == gB]
                if not cands:
                    raise RuntimeError("no link")
                k = min(cands, key=lambda k: (self.links[k]["used"] / self.links[k]["capacity"],
                                              k[2], k[3], k[4]))
                self.links[k]["used"] += QP_COST
                tor = tor_of(s, topo)
                nhop1 = tor_uplink_ip(tor, self.links[k]["srcMngIp"], topo)
                if nhop1 is None:
                    raise RuntimeError("bad uplink")
                acl.append({"hops": 1, "sip": s, "dip": d, "sport": sport,
                            "nextHopIp": nhop1, "mngIp": tor, "taskId": t})
                acl.append({"hops": 2, "sip": s, "dip": d, "sport": sport,
                            "nextHopIp": self.links[k]["dstPortIp"],
                            "mngIp": self.links[k]["srcMngIp"], "taskId": t})
                assign.append({"taskId": t, "sip": s, "dip": d, "sport": sport, "linkKey": k})
            acl.sort(key=lambda r: (r["sport"], r["hops"], r["sip"], r["dip"]))
            for t in work:
                self.assign[t] = [r for r in assign if r["taskId"] == t]
            return acl
        except RuntimeError:
            self.links = snap_links
            self.assign = snap_assign
            return []

def acl_text(acl):
    return "\n".join("ACL#%d sip:%s dip:%s sport:%d nextHop:%s mngIp:%s task:%s" % (
        i, r["sip"], r["dip"], r["sport"], r["nextHopIp"], r["mngIp"], r["taskId"])
        for i, r in enumerate(acl))

# ---- 自测（比对 §15.7 哈希）----
if __name__ == "__main__":
    import hashlib, copy
    topo = json.load(open("topo.json"))
    task = json.load(open("task.json"))
    e = Engine()
    cfg = e.raw_start(task, topo, task["qpNum"])
    acl = e.polish(task, topo, [("0", "1")], [])
    for name, text in [("sIp0", cfg["sIp0"]), ("sIp1", cfg["sIp1"]), ("acl", acl_text(acl))]:
        print(name, hashlib.sha256(text.encode()).hexdigest())
    assert hashlib.sha256(cfg["sIp0"].encode()).hexdigest() == \
        "cbf632e66026bb407846ae98a53dbe3aaaef685b838dfba8fe081875c6bfcbd4"
    assert hashlib.sha256(cfg["sIp1"].encode()).hexdigest() == \
        "92a99b106c494e7f7926c83255171240c71eadbb4f134026d0ce9ffd85c99c0a"
    assert hashlib.sha256(acl_text(acl).encode()).hexdigest() == \
        "7f04e18d7a7c5ceceb405429e6accc1a7d1ebce8173e31904a95339847dfba5b"
    topo2 = copy.deepcopy(topo)
    topo2["spineList"] = [n for n in topo2["spineList"]
                          if n["nodeId"] != "spineIp0-5"
                          and all(p["peerNodeIp"] != "spineIp0-5" for p in n["portList"])]
    e2 = Engine(); e2.raw_start(task, topo2, task["qpNum"])
    acl2 = e2.polish(task, topo2, [("0", "1")], [])
    assert hashlib.sha256(acl_text(acl2).encode()).hexdigest() == \
        "98adace547235105c00a63dd5002e69b8735695903de8600b1cbeed1de61e3b4"
    topo3 = copy.deepcopy(topo)                       # §15.6 非对称：平行通道
    for n in topo3["spineList"]:
        if n["nodeId"] == "spineIp0-3":
            n["portList"].append({"peerNodeIp": "spineIp1-3",
                                  "peerPortIp": "spine1-3Ip1001", "peerGroupId": "1"})
    e3 = Engine(); e3.raw_start(task, topo3, task["qpNum"])
    acl3 = e3.polish(task, topo3, [("0", "1")], [])
    assert hashlib.sha256(acl_text(acl3).encode()).hexdigest() == \
        "279f326d587d27a77e62560b04b9e987659a5b0c89b13164a87a674dccab69d3"
    print("ALL GOLDEN CHECKS PASSED")
```

⚠️ 参考实现与原规格的两处实现细节差异（不影响黄金输出，允许实现者自由选择）：
1. `raw_start` 额外构建了反向组对链路（`gB→gA`），因为双向通信都需要 ACL；黄金向量只用到正向，故不影响哈希。
2. `Polish` 采用"快照 + 回滚"实现原子性（§14 纪律），而不是预计算。

---

## 附录 A：规模参考（非规范性）

原文幻灯片给出的组网前提，供压测设定规模用：总集群 98304 卡；POD 24576 卡；超节点 384 卡 / 48 台服务器；服务器 1 机 8 卡、8 轨接 8 台 Leaf；Leaf/Spine 8 通道组网、收敛比 1:1；Core 每 channel 4 台、每台 128×400G；Leaf 96 口（48 上/48 下）。

## 附录 B：术语对照（原文 ↔ 本文）

| 原文 | 本文 |
|---|---|
| 粗调 / `C3TurboRawStart` | §9 |
| 细调 / `C3TurboPolish` | §11 |
| `OxcLinksMap` / `priority_queue<Links>` | `EngineState.links`（§6） |
| `Link.mBandWidth` | `Link.used`（§17-R4） |
| `RawResult`（map<serverIp, 配置内容>） | §10 文本格式 |
| "ACL 规律列表" / `vector<AclRule>` | §12 文本格式 |
| "spine 上行链路数量或位置变化" | `topoChangeList`（§11.1） |
| "受影响的老任务" | `involvedTasks`（§17-R8） |

---

## 附录 C：勘误与修订（2026-11-09 现场实测）

> 来源：`docs/handoff/多QP方案-现场验证报告.md`（内网 AI 在真机执行 46 项验证后的实测记录）与 `docs/handoff/多QP方案-源码侧复核.md`（源码/接口侧复核）。
> 证据等级：**[实证]** 有现场观测或源码/文档原文；**[推断]** 由证据推出但未见原文；**[待证]** 需要现场或源码补齐。

### C.0 适用范围

- E1、E2 为**规范性替换**，效力高于正文 §10 与 §17-R2；二者冲突时以本附录为准。
- 本附录不修改 §9/§11 的算法骨架，只改端口来源与链路建模两处前提。
- **C.5 的未闭合项在补齐前，不得以假设充当规格**；据此实现的系统必须标注"未对齐现场"。

---

### E1（替换 §10）多 QP 配置文件的真实格式

**[实证] 文件与位置**：`$HCCL_RDMA_QP_PORT_CONFIG_PATH/MultiQpSrcPort.cfg`（环境变量名来自 libc3engine/HCCL 侧符号）。文件按**有向通信对**配置源端口，不存在"每个 server 一份、每张卡一行"的结构。

**[实证] 记录语法**：

```
sip,dip=sport0,sport1,...
```

- 左侧为源 IP 与目的 IP（有向，`(sip,dip)` 即记录键），右侧为该 IP 对可用的 UDP 源端口十进制列表。
- **每个 IP 对最多 32 个端口**；端口取值范围 **1–65535**。
- `#` 为注释；行内空格会被剔除；**重复 IP 对报 `EI0001`**。

**[推断] 确定性解析约束**（为实现一致而提出，未宣称原解析器如此）：

1. 逐行处理：去首尾空白 → 空行忽略 → 首个非空白字符为 `#` 的整行忽略 → 其余行剔除全部 ASCII 空格与制表符后解析。
2. 每行恰有一个 `=`；`=` 两侧各一个非空 IP 字段；右侧至少一个非空端口项；端口项为纯十进制。
3. **列表内部顺序不得重排**：该顺序可能承载 `spineIndex` 的分配次序（见 C.5-1）。
4. **允许跨 pair 复用同一端口值**，不得按 pair 之间去重，也不得假设"全任务端口唯一"。
5. 任一记录非法 → 拒绝整份配置，不得产生部分生效；除 `EI0001`（重复 pair）外，错误码**[待证]**，不得杜撰。

**规范性效果**：§10 原"每 server 一份文本 / `npu=… ports=… rank_tor=…` 行 / 末尾 LF / 按 rankId 排序"全部作废，仅作为历史样例保留。

---

### E2（修订 R2，新增 R16/R17）

> **R2（修订）**：现场证据确认 HCCL 配置按 `sip,dip=sport0,sport1,...` 表达，每对至多 32 个 sport；**不采用**按 rank 的每卡连续端口分配。现场报告称 `4800` 是错误逻辑编号。实际端口池、基址及 `spineIndex` → sport 的映射尚未闭合；在取得配置生成源码与已生效配置前，**不得指定固定基址或偏移公式**（不得把 4800 或 10000 当作 `base`）。

> **R16（新增）**：端口配置与 QP tuple 的关联键是**有向** `(sip,dip)`。列表内每个 sport 都是 ACL 的实际匹配值；`QpTuple.srcPort` 必须逐值取自该 pair 的已生效列表，不得由 rank/qpNum/常数推导。跨 pair 允许端口值复用；不得以"全任务端口唯一"或 `n×qpNum` 作为默认验收条件。列表顺序保持原样，直至证实顺序不携带 QP/Spine 映射语义。

> **R17（新增）**：OXC/Spine 链路是**有向物理资源**。每个方向单独入池、单独记账、单独撤销；反向边只有在输入拓扑中存在独立反向资源时才成立。拓扑变更按**旧/新拓扑的有向边集合求差**处理，不得按 `(srcGroup,dstGroup)` 粗粒度整体删除；任何 ACL 下一跳在生成前必须仍存在于当前有向拓扑。`ONE_WAY`/`TWO_WAY` 交叉类型不得隐式改变有向边集合。

---

### E3（连带修订 §8 / §9 / §11 / §12 / §15）

| 节 | 修订 |
| --- | --- |
| §8 | 删除 `PORT_BASE = 4800` 与由其推导的任务卡数上限；`PORT_MAX = 65535` 仅保留为解析范围约束，实际可用池**[待证]** |
| §9 | 粗调输入需要**有向通信对集合**（不只是 deviceList + qpNum）；删除"按 rankId 生成端口块"；端口来自 R16 的 pair-list；L 公式与链路规划部分不变，但其输出已是"每对端口 + 链路"，不再是"每卡端口段" |
| §11 | 三元组从配置 pair 展开（每个 sport 一条）；**hop2 无法按 IPv4 目的路由实现**（[实证] spine-spine 口为 `unnumbered LoopBack0` + IPv6 link-local only，IPv4 下一跳不可表达）⇒ 二选一：① 若本地 Spine→对端 group 为 1:1（现场 LLDP 倾向成立），**删除 hop2**；② 改用 IPv6 下一跳或出接口重定向（现场确认设备存在 `redirect ipv6 nexthop` 语法，但型号/版本适用性需现场复核） |
| §12 | ACL 的 `sport` 必须逐值来自生效列表；现场已证明交换机可配 `source-port range`，但**真实 sport 是否连续、区间语义是否等价，均未证实** ⇒ 在 C.5-1 闭合前，默认输出精确端口规则 |
| §15 | 黄金向量降级为"旧模型基线"，不得用于新格式验收（见 E4） |

---

### E4（§15 的状态与重新基线条件）

- 现有 5 条黄金哈希（T1 配置 ×2、T1/T2/T3 ACL）**仍然可复跑且全部命中**，其含义是"旧规格实现自洽"，**不是**"与 NetMind 原实现一致"。
- 重新基线的必要条件（三者缺一不可）：
  1. 一份真实的 `MultiQpSrcPort.cfg`（可脱敏）；
  2. 该任务对应的拓扑（NPU → TOR → Spine 映射，含 OXC 端点）；
  3. 一次真实 `C3TurboPolish` 输出的 ACL 全量。
- 在三者到位前，新增任何"黄金向量"都只是对推断的固话，不能作为验收依据。

---

### E5（未闭合项，阻断重新基线）

| # | 未闭合 | 缺什么证据 | 影响 |
| --- | --- | --- | --- |
| 1 | 端口分桶模型（spineIndex → 端口） | 真实 cfg + `CreateMultiQp` 调用点源码 | 决定 §9 分配算法；决定 ACL 能否用区间压缩 |
| 2 | 全局端口池的存在与耗尽行为 | 分配器源码 / 受控耗尽实验 | 决定规模上限（原"15184 卡"结论已撤回） |
| 3 | 端口基址的作用域 | **部分闭合**：实测为 `10000 + 8×节点序号`，每节点 8 个端口；与 pair-list（≤32/对）的映射仍未闭合 | 决定 §9 分配算法；决定 ACL 能否按节点块压缩 |
| 4 | spine-spine 地址族与 hop2 可行性 | OXC YANG + 交换机型号/版本能力矩阵 | 决定两跳还是单跳 |
| 5 | `topoChangeList` 的方向语义 | 一次真实拓扑变更记录 | 决定 R17 的落地方式（单向 / 双向上报） |
| 6 | ACL 下发报文与事务性 | CCAE / NCE-Fabric 权限 | 填 G7；决定幂等与回滚 |
| 7 | 哈希是否真的使用 UDP sport | 跨 leaf 流量源 + 交换机计数 | 决定整套方案的前提是否成立 |

---

### E6（新增事实）数据面基准与端口基址（2026-11-09 晚）

**[实证] 端口基址**：`base = 10000 + 8 × 节点序号`。实测 C13=10000–10007、C10=10008–10015、C2/C14/C15=10008–10015、C3/C11=10016–10023、C4/C8/C16=10024–10031。**"4800 起"与"全网单一 10000"两种说法均被证伪。**

**[推断] 结构**：每节点 8 个端口对应 8 个 NPU 的基端口；与 E1 的「每对 ≤32 个」之间尚未闭合（32 可能是 HCCL 侧数组上限，而非每对实际分配数）。在取得真实 `MultiQpSrcPort.cfg` 前，不得把"8 端口/节点"与"32 端口/对"任一当作规范。

**[实证] 端口对齐**：`10000+8k` 全部 8 对齐 ⇒ 每节点 8 端口块可用 3 位通配掩码（`0xFFF8`）表达，ACL 区间压缩在端口侧可行；这些基址均非 `0x200` 整数倍，未落入公开资料所述"取整值导致哈希劣化"的区间。

**[实证] 数据面已打通**：跨 OXC 的 16 rank HCCL，128 MB allreduce = 2.038 ms/轮 ≈ 988 Gbps；端到端 7.84 TB，8 条并行 200GE 逐口 max/min = 1.0000，各跳字节守恒。

**[待证] 关键归因**：8 口完全均匀，可能是 ① rail 静态绑定（NPU↔上行口 1:1，单 NPU 只能走一条路）或 ② ECMP 哈希恰好均分。**二者互斥，且直接决定本方案的收益前提**（若为 ①，则"多 QP 打散 ECMP 不均"不成立，方案价值退化为跨 OXC 段的路径编排）。判定实验与后果见 `多QP方案-交接与未闭合清单.md` §3–§4。**在该项闭合前，§1.3 与 §16 中任何"带宽收益"表述都不得引用。**

### C.6 变更记录

| 日期 | 版本 | 变更 |
| --- | --- | --- |
| 2026-11-05 | v1.0 | 初版（依据两份内部设计文档，含 R1–R15） |
| 2026-11-09 | v1.1-errata | 现场实测后追加 E1–E5：§10 格式替换、R2 修订、R16/R17 新增、hop2 地址族问题、§15 降级为历史基线 |
| 2026-11-09 晚 | v1.2-errata | 追加 E6：端口基址 `10000+8k`（证伪 4800/全局 10000）、8 口均匀度与 rail/hash 归因待定、数据面 988 Gbps 基准 |
