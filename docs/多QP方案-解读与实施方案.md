# 【DC-OXC】NetMind 多 QP 方案：解读、实施方案与缺口清单

> **本笔口径：只做文档解读 + 可实施方案 + 缺口清单，不写代码**（周雨辰 2026-11-02 收到朱国富转来的两份设计文档，口径确认为 C）。
>
> | 输入 | 位置 |
> |---|---|
> | 粗调文档 | `C:\Users\z00946627\AppData\Roaming\WeLink_Desktop\appdata\IM\z00946627\DownloadFiles\【DC-OXC】多QP方案-粗调.docx`（28 KB，1 张流程图） |
> | 细调文档 | 同目录 `【DC-OXC】多QP 细调方案详细设计.docx`（766 KB，6 张内嵌幻灯片/流程图） |
> | 正文提取（本文引用行号以此为准） | [`docs/evidence/multi-qp/粗调-正文提取.txt`](evidence/multi-qp/粗调-正文提取.txt)、[`细调-正文提取.txt`](evidence/multi-qp/细调-正文提取.txt) |
> | 内嵌图原件 | `docs/evidence/multi-qp/imgs/`（`coarse_image1` = RawStart 流程图；`fine_image1..6` = 组网/协同架构/非对称挑战/时序/Polish 流程/DFX 导图） |
> | 提取脚本 | `docs/evidence/multi-qp/extract_docx.py` |

---

## 0. 一句话结论

两份文档是**同一套机制的两个阶段**：

* **粗调**＝任务启动时的**静态/宏观**分配：OXC 端口把 group 两两打通 + 给每张 NPU 指定多 QP 的 **UDP 源端口**，产出配置文件交给 **HCCL** 在数据面生效。接口 `C3TurboRawStart / C3TurboRawStop / C3TurboReset`。
* **细调**＝运行中 **OXC 拓扑变化后**的**动态/微观**重排：基于粗调给定的 QP 三元组 `<sip,dip,sport>`，按带宽把每条流分配到**负载最轻**的 OXC/spine 路径，产出 **ACL 规则**经 **NCE-Fabric** 下发到交换机。接口 `C3TurboPolish`。
* **强依赖**：细调 ACL 的三元组**完全来自粗调的源端口配置**，文档原话是"ACL 方案要求粗调阶段对多 QP 的配置一定要生效，否则无法基于三元组为多 QP 配置 ACL 规则"。
* **能复现到哪一步**：算法层面的离线复现**可能**（文档给了接口、数据结构、流程图和一个 gtest 样例），但**关键算法与数据格式有 14 处缺口**（§6），其中 3 处在拿到之前写代码等于自嗨（§7）。端到端真机复现**在本机不具备条件**。

---

## 1. 方案定位与组件角色

来自细调文档内嵌幻灯片「OXC 算光网管协同整体逻辑架构」（`imgs/fine_image2.png`）：

| 组件 | 角色 | 与本方案的关系 |
|---|---|---|
| **MindX-DL / 调度器** | AI 调度平台，启动训练任务 | 提供 taskId、全局 ranklist / deviceIp、QP 数量 |
| **NetMind（NetMind Server）** | 网络侧算路大脑 | 本方案的主体：粗调/细调都在这里算；含"OXC 端口分配算法 / 通信对信息汇聚和还原 / 负载均衡引擎" |
| **CCAE / CCFE-Agent** | 算光网控制器（NetMind 的执行代理） | 把多 QP 配置下发到任务容器的 HCCL |
| **TrafficTurbo = c3engine** | 多 QP 配置模块 | 对外提供 `C3Turbo*` 接口（就是这两份文档的接口层） |
| **HCCL** | 集合通信库 | 数据面真正设置多 QP 源端口；第一轮迭代上报通信流量、通信对 |
| **NCE-Fabric** | 交换机控制器 | 接收 ACL（Restful 策略路由）并下发到交换机 |
| **NCE-T / OXC** | 光层控制器与光交叉 | 提供光交换机拓扑、下发 OXC 通道配置 |

**组网与规模事实**（`imgs/fine_image1.png`，方案前提，不是需求）：

* 总集群 **98304（96K）卡**；POD **24576（24K）卡/POD**；超节点 **384 卡（48 台服务器）**；POD = 64 个超节点/Segment。
* 910C 服务器 **1 机 8 卡、8 轨**接 8 台 Leaf；**Leaf/Spine 8 通道组网**，Leaf 收敛比 1:1、Spine 收敛比 1:1；Core 多通道组网（每 channel 4 台 Core，每台 128×400G）。
* Leaf 用 96 口、48 上/48 下行，**空余 32 口**（为保障超节点内服务器接入同一组 Leaf 交换机）。

**多 QP 的作用原理**（粗调文档 §1 原话）：src→dst 建立多对 QP，每对赋不同 udp src port；RoCE 包在交换机按 udp src port 做 hash，结果对 ECMP 数量取余选下一跳 ⇒ **改源端口 ≡ 改上行路径**，从而把 leaf→spine 上行流量打散、避免冲突。

---

## 2. 粗调（任务启动时）解读

### 2.1 做什么

粗调发生在"网络初始化接近 fullmesh、训练任务开始前"，包含两件事（粗调文档 §1）：

1. **基于权重的 OXC 端口分配**：把 group 两两打通；group1–group2 链路数 = `min(group1 卡数, group2 卡数) / path_per_link`；端口在 group 内各 spine 间接近均匀分布。
2. **HCCL 多 QP 源端口配置**：算出每张 NPU 的多 QP 源端口，产出配置内容。

### 2.2 对外接口（`c3engine.h` / `libc3engine.so` / namespace `umdk`）

| 接口 | 语义 | 返回 |
|---|---|---|
| `RawResult C3TurboRawStart(const TaskInfo&, const TopoInfo&, int qpNum)` | 粗调后开始路径规划 | `map<serverIp, 该 server 内 NPU 的源端口配置内容>`；失败返回空 map |
| `int C3TurboRawStop(const std::string& taskId)` | 任务结束，释放该任务的规划 | `0` 成功；`<0` 见错误码 |
| `int C3TurboReset()` | 清理全部内部资源、恢复未初始化态 | `0` / `-1` |

* `RawResult = unordered_map<string /*serverIp*/, string /*配置文件内容*/>` ⇒ **产出物是"文本型配置文件"，不是结构化对象**。
* 三级错误码：`SUCCESS=0 / INVALID_VALUE=-1 / INNER_ERR=-2`。

### 2.3 数据结构

| 结构 | 字段 → 含义 |
|---|---|
| `DeviceInfo` | `deviceIp` NPU 卡 IP / `rankId` 全局 rank / `serverIp` 所属 Server |
| `TaskInfo` | `taskId` / `deviceList`（本任务全部 NPU） |
| `TopoPort` | `peerNodeIp` 对端 IP / `peerPortId` 对端端口 ID / `localPortIp` ACL 需要的 TOR·SPINE 出端口 IP / `peerPortIp` 对端端口 IP |
| `NodeInfo` | `nodeId`（NPU 或 TOR）/ `portList`（NPU-TOR 或 TOR-SPINE 连接） |
| `TopoInfo` | `spineNum` / `pathPerLink`（Tor-Spine 与 NPU-Tor 带宽比）/ `nodeList`（Device-Tor）/ `torList`（Tor-Spine）/ `spineList`（OXC 下 Spine-Spine） |

⚠️ 数据结构里**没有任何带宽字段**，也没有"group"概念 —— 与细调版差异见 §3.3 / §6-G10。

### 2.4 内部流程（`imgs/coarse_image1.png`，文档 §4.1 标题下无正文，只有图）

```
C3TurboRawStart
  → 获取互斥锁（失败则重试同一节点，"否"分支自环 ⇒ 阻塞等待，非快速失败）
  → 检查入参
  → 更新状态
  → 算路
  → 获取多 QP 配置结果
  → 释放互斥锁
  → 返回结果
```

### 2.5 线程模型（文档 §5）

* 内部**单线程**实现，对外支持**多线程并发调用**，接口层已做并发保护。
* 用 `mutex` 保护，**未做超时处理**：持锁线程正常执行，等待线程阻塞到锁释放 ⇒ **调用方必须假设延迟无上界**（这与上面的"否"自环一致）。

### 2.6 异常语义（文档 §6，三条）

| 场景 | 行为 |
|---|---|
| 输入 taskId 与之前重复 | `C3TurboRawStart()` 返回**空 map** |
| taskId 合法但 deviceIp 重复 | 通过重复 deviceIp 反查之前的 taskId，**结束旧任务并释放资源**，用新 taskId 重新分配，返回有效结果（**隐含"设备独占"，抢占式**） |
| 未调 `RawStop` 直接调 `Reset` | **正常场景**，用于训练任务异常结束未通知时强制恢复初始状态 |

---

## 3. 细调（运行中拓扑变更）解读

### 3.1 目标

"细调阶段目标是**打散跨 group 通信上行流量**，该过程需感知 **OXC 的光电拓扑**、**跨 group 通信对关系**。"（细调文档 §1）

⇒ 粗调只保证"连通 + 大致均匀"，细调要按**实时流量与拓扑变更**做精细分配；相对粗调的增量输入是 `topoChangeList` 与 `involvedTasks`。

### 3.2 新增接口

```cpp
std::vector<AclRule> C3TurboPolish(
    const TaskInfo& taskInfo,               // deviceIp 列表 + commPairList（HCCL 上报）
    const TopoInfo& topoInfo,               // 网络拓扑（交换机和 OXC 提供）
    const std::set<OxcChannel>& topoChangeList,   // oxc 拓扑变动列表
    const std::vector<std::string>& involvedTasks);// oxc 拓扑变动影响任务列表
// 返回 ACL 规律列表；空代表失败
```

### 3.3 数据结构（相对粗调的演进）

```cpp
struct QpTuple { std::string srcDeviceIp, dstDeviceIp; uint32_t srcPort, qpNum; };
struct AclRule { QpTuple qp; std::string nextHopIp, mngIp, taskId; };
struct TaskInfo { std::string taskId; std::vector<DeviceInfo> deviceList;
                  std::vector<CommPair> commPairList; };            // ★ 新增
struct TopoPort { std::string peerNodeIp /*管理IP*/, peerPortIp, peerGroupId; };  // ★ 换字段
struct NodeInfo { std::string nodeId, groupId; std::vector<TopoPort> portList; };  // ★ 新增 groupId
using OxcChannel = std::pair<std::string /*srcGroupId*/, std::string /*dstGroupId*/>;
using CommPair   = std::pair<std::string, std::string>;   // 通信对（deviceIp ↔ deviceIp）
```

**与粗调版对照**：

| 项 | 粗调文档 | 细调文档 |
|---|---|---|
| `TaskInfo` | taskId + deviceList | **+ commPairList** |
| `TopoPort` | peerNodeIp / peerPortId / localPortIp / peerPortIp | peerNodeIp / peerPortIp / **peerGroupId**（无 localPortIp、peerPortId） |
| `NodeInfo` | nodeId + portList | nodeId + **groupId** + portList |
| 新增类型 | — | `QpTuple` / `AclRule` / `OxcChannel` / `CommPair` |

⚠️ 两份文档都写"以实际头文件为准"，但**给出的头文件内容互相冲突** ⇒ 见 §6-G1。

### 3.4 受影响老任务的判定规则（文档 §3 外部调用流程，原话）

> 对某个 srcGroup→DestGroup pair，srcGroup 中该方向 **spine 上行链路数量或位置有任何变化**，则所有在该方向**有流量的老任务**都会被影响。
> 老任务 ACL 规则需删除，OXC Links 需重构。

⇒ 判定粒度是 **(方向, 任务是否有流量)**，不是"任务是否在该 group"。**"有流量"的事实来源**是 HCCL 上报的 `commPairList`（§6-G11）。

### 3.5 OXC 链路池（文档 §3 内部处理流程）

```
OxcLinksMap: key = pair<srcGroupId, dstGroupId>
             value = priority_queue<Links>

class Link {
  Link(srcMngIp, dstMngIp, dstPortIp) : ..., mBandWidth(0) {}
  // 三个 IP 标识一条 OXC 通道；mBandWidth 为已占用带宽（排序键，语义未定义 → §6-G6）
};
```

### 3.6 `C3TurboPolish` 内部六步（`imgs/fine_image5.png`）

1. 批量删除 `involvedTasks` 占用的带宽；
2. 删除 OXC 拓扑变更涉及的 OXC Links；
3. 根据新拓扑**重建** OXC Links；
4. 遍历 `currentTask + involvedTasks`，恢复 QP 三元组 `List<sip,dip,sport>`；
5. 对每个三元组 `<sip,dip,sport>`，**根据带宽情况分配负载最轻的 OXC 路径**，更新带宽占用；
6. 将路径**转化为 ACL 规则**。

### 3.7 外部时序（`imgs/fine_image4.png`）

```
任务开始        NetMind → TrafficTurbo : 调用粗调 C3TurboRawStart
                TrafficTurbo → NetMind : 返回多 QP 配置
oxc 拓扑变更完成 oxc拓扑管理 → NetMind  : 变更完成通知
                NetMind 内部          : 计算受影响任务列表
                NetMind → ACL管理模块  : 批量删除受影响任务的 ACL
                NetMind → TrafficTurbo : 调用 C3TurboPolish
                TrafficTurbo → NetMind : 返回 ACL 规则列表
                NetMind → ACL管理模块  : 调用接口下发 ACL 规则
任务结束        NetMind → TrafficTurbo : 调用 C3TurboRawStop
```

### 3.8 ACL 生成的关键约束（**整个方案最硬的耦合点**，文档 §3 原话）

> ACL 规则生成：基于 **srcIP-destIP-UDPport 三元组**生成 ACL 规则，其中 **UDPport 是粗调时为每张 NPU 指定的源端口号**。因此，ACL 方案要求**粗调阶段对多 QP 的配置一定要生效**，否则无法基于三元组为多 QP 配置 ACL 规则。

⇒ 可以直接推出两条工程结论：
① 粗调"返回了配置"≠"配置生效"，中间隔着 CCAE → HCCL 的落地链路，**需要生效确认机制**（文档没有，§6-G7 附带）；
② 细调的输入 `sport` 不是自己算的，**必须与粗调结果逐位一致** —— 这是复现时最容易出错的地方。

### 3.9 DFX 参数异常校验（`imgs/fine_image6.png`，文档 §4 标题下只有这张导图，无正文）

| 分类 | 校验项 |
|---|---|
| **task** | taskId 未找到 / involved task 未找到 / commPair 中 device 未在相应 task 中 / 同一 taskId 重复调用 |
| **topo** | topoChangeList 中 oxcChannel 未找到 / spineList 中 spine IP 在 torList 中找不到 / spineList 中 spine IP 为空 / spineList 中 spine IP 重复 |

⚠️ 只有"校验哪些"，没有"校验失败怎么返回"（错误码？整单失败还是跳过该项？）⇒ §6-G9。

### 3.10 测试建议（文档 §5，唯一可当"比对基准"的东西）

样例流程：`GenerateTaskInfoFromFile("task_info_3.json")` + `GenerateTopoInfoFromFile("topo_oxc_1.json")` → `RawStart(..., qpNum=4)`（断言非空）→ 手工塞 4 条 `commPair`（deviceIp0→16 / 1→17 / 8→18 / 9→19）→ `topoChangeList = {("0","1")}` → `C3TurboPolish`（断言非空）→ 打印 ACL → `RawStop` → `Reset`。

期望输出（节选）：

```
ACL#0 sip:deviceIp0 dip:deviceIp16 sport:4800 nextHop:spine0-3Ip0    mngIp:torIp0      task:task1
ACL#1 sip:deviceIp0 dip:deviceIp16 sport:4800 nextHop:spine1-3Ip1000 mngIp:spineIp0-3  task:task1
ACL#2 sip:deviceIp0 dip:deviceIp16 sport:4801 nextHop:spine0-3Ip0    mngIp:torIp0      task:task1
ACL#3 sip:deviceIp0 dip:deviceIp16 sport:4801 nextHop:spine1-3Ip1000 mngIp:spineIp0-3  task:task1
ACL#4 sip:deviceIp0 dip:deviceIp16 sport:4802 nextHop:spine0-5Ip0    mngIp:torIp0      task:task1
ACL#5 sip:deviceIp0 dip:deviceIp16 sport:4802 nextHop:spine1-5Ip1000 mngIp:spineIp0-5  task:task1
ACL#6 sip:deviceIp0 dip:deviceIp16 sport:4803 nextHop:spine0-3Ip0    mngIp:torIp0      task:task1
ACL#7 sip:deviceIp0 dip:deviceIp16 sport:4803 nextHop:spine1-3Ip1000 mngIp:spineIp0-3  task:task1
```

⚠️ **这条样例的断言强度很弱**：`ASSERT_FALSE(polishResult.empty())` —— ACL 内容是 `cout` 打印出来的，**没有被断言**。它只能证明"能跑出东西"，不能证明"算得对"（§6-G14）。

从样例可以**反推出的信息**（标注为推断，不是文档结论）：
* 每张 NPU 的源端口按**上行链路分组**分配（粗调文档 §1）；配合 `imgs/fine_image3.png` 的 `Default: [4801,4802..4816] [4817,4818..4832] [4833,4802..4848]`，提示每组 16 个端口、端口段随 spine 递增 ⇒ `qpNum` 与端口号的映射规则可反推但**未见明确定义**（§6-G4）。
* 同一 `sport` 在**同一任务内跨多跳**产生多条 ACL（`nextHop` 指向 TOR 或 spine、`mngIp` 对应 `torIp0` 或 `spineIp0-x`）⇒ ACL 是**逐跳**规则，不是单跳（§6-G7）。

### 3.11 周边依赖（文档 §6，两条）

1. 依赖 NetMind 传入**参数面全量拓扑** + **拓扑变更列表** + **拓扑变更影响任务列表**；
2. 依赖 **HCCL 收集上报任务通信对信息**。

---

## 4. 两阶段对照（复现时按这张表切模块）

| 维度 | 粗调 | 细调 |
|---|---|---|
| 触发时机 | 训练任务**启动前** | 训练**运行中** OXC 拓扑变更后 |
| 时间尺度 | 任务级、一次性 | 事件驱动、可反复 |
| 输入 | taskInfo + topoInfo + qpNum | taskInfo(+commPairList) + topoInfo + topoChangeList + involvedTasks |
| 输出 | `map<serverIp, 配置文件文本>`（源端口） | `vector<AclRule>` |
| 作用对象 | **QP 源端口**（数据面） | **ACL 转发规则**（控制面） |
| 生效方 | CCAE → HCCL | NCE-Fabric（Restful → 交换机 ACL）；OXC 通道另由 NCE-T 下发 |
| 依赖方向 | 无前置 | **强依赖粗调已生效**（sport 来源） |
| 接口 | `C3TurboRawStart / RawStop / Reset` | `C3TurboPolish` |
| 并发 | 单线程 + mutex，无超时 | **文档未写**（§6-G12） |
| 状态留存 | taskId→资源映射（内存） | OxcLinksMap + 历史 QP 三元组（**文档未写持久化**，§6-G11） |

⇒ 复现的模块切口应当是：**模型层（拓扑/任务/QP/ACL）→ 粗调算路 → 细调算路 → 适配层（下发）**，其中细调算路可以**单独用文档的样例验证**，粗调算路必须先补算法口径才能做。

---

## 5. 可实施方案（口径 C 的第二部分：如果要做，怎么做）

### 5.1 四个切层（与现有代码的关系）

| 层 | 内容 | 依赖 | 备注 |
|---|---|---|---|
| **L1 模型** | `TopoInfo/TaskInfo/CommPair/QpTuple/AclRule/OxcChannel` + topo/task JSON 装载 | 无 | 建议**以细调版为准**（它是演进版）；字段冲突待头文件确认 |
| **L2 粗调算路** | group 两两打通 → 链路数 = `min(卡数)/pathPerLink` → spine 内均匀 → 每 NPU 源端口分配 → 配置文件文本 | 缺算法口径 §6-G2/G3/G4 | **不可直接开工** |
| **L3 细调算路** | 受影响任务判定 → OxcLinks 重建 → 最少负载选路 → ACL 生成 | 缺带宽模型与 ACL 字段语义 §6-G6/G7 | **可以先做骨架**，用样例当基准 |
| **L4 适配** | ACL 下发 / 多 QP 配置下发 | 缺报文格式 §6-G7 | 本仓南向是 **NETCONF/SSH 到 OXC 管理面**，与 NCE-Fabric 的 Restful 策略路由不同 ⇒ 即使复现也**不能直接复用现有 southbound** |

⚠️ 与现有仓的关系：本仓（OECM）是**光网络管理面巡检**（南向 NETCONF → 检查引擎 → 报告），**不含算路引擎**；`plugin-api` 是巡检插件 SPI，不是算路插件。⇒ 若要做原型，建议**独立目录**（如 `prototypes/multi-qp/`，不进 `goal-V2.2.md` §6.1 的模块表）—— 本仓已经因为 `engine`/`mock-device` 有"已知偏离"的争论，不要再添一条。

### 5.2 里程碑（按"信息到位"为前置，不做无依据的工期承诺）

| 里程碑 | 产出 | 准入条件 |
|---|---|---|
| **M0 对齐**（1 次沟通） | 缺口清单答复 + `c3engine.h` + 两份 JSON + ACL 报文样例 | 对方答复 §7 的三件事 |
| **M1 骨架+L3** | topo/task 装载 + OxcLinks + 最少负载选路 + ACL 生成，跑通文档样例并**人工比对** ACL 文本 | 补 §6-G6/G7 的假设 |
| **M2 粗调 L2** | 端口分配 + 源端口分配 + 配置文本，与 `RawResult` 样例比对 | 补 §6-G2/G3/G4 |
| **M3 适配/联调** | ACL 下发（真交换机或模拟器）、生效确认 | 环境 + 凭据 |

### 5.3 验证策略（关键：把"弱断言样例"升级成"可判定"）

1. 文档样例的 ACL 输出**升级为断言**（原本只是 `cout`）—— 这是唯一现成的期望值；
2. 自造边界用例：受影响任务判定（同一任务在反方向有流量 → **不应**受影响）、拓扑非对称（`fine_image3.png` 的 3/4/5/4×400G）、`topoChangeList` 含不存在通道（对应 DFX 校验项）；
3. 一致性检查：Polish 用到的 `sport` 集合 ⊆ RawStart 产出的端口集合（防"粗调没生效"这一类错）；
4. **不做**的事：在没有真机前，任何"流量打散比例/时延收益"的数字都不写进结论 —— 幻灯片里的收益数字属于对方材料，不是我们的实测。

---

## 6. 缺口清单（G1–G14）

> 每条给：**缺什么 → 依据（文档原话/位置）→ 影响 → 找谁要**。
> 影响标注：🔴 = 阻塞开工；🟡 = 影响正确性但可先用假设推进；🟢 = 影响交付完整性。

### A. 接口与契约类

**G1 🔴 最终版 `c3engine.h`（含 `AclRule` / `QpTuple` / `TaskInfo` / `TopoPort` 的真实字段）**
依据：两份文档都写"以实际头文件为准"；且粗调版 `TopoPort{peerNodeIp, peerPortId, localPortIp, peerPortIp}` 与细调版 `TopoPort{peerNodeIp, peerPortIp, peerGroupId}` **字段不同**、`TaskInfo` 一个有 `commPairList` 一个没有。
影响：模型层（L1）字段一旦错，L2/L3 全部重写。
找谁要：朱国富 / NetMind 侧（c3engine 维护方）。

**G2 🔴 粗调"基于权重的 OXC 端口分配"里**权重**的定义与目标函数**
依据：粗调 §1 只有一句"基于权重的 OXC 端口分配"，无公式、无权重来源（卡数？带宽？任务优先级？）。
影响：L2 无法开工；这也是"粗调为什么能算对"的核心。
找谁要：同上。

**G3 🔴 拓扑非对称时的端口/QP 分配口径**
依据：`imgs/fine_image3.png` 标题即"**多 QP 方案面临挑战 1：拓扑非对称**"（QP=8，各 spine 上行 3/4/5/4×400G、源端口段随之不等），但**正文没有任何解法**。
影响：真实 OXC 组网几乎必然非对称 ⇒ 均匀分配的假设会直接给出错误结果。
找谁要：同上（这是文档**自己承认未闭合**的点，优先级最高）。

**G4 🟡 多 QP 源端口配置文件的**格式**（`RawResult` 的 value 长什么样）与 `qpNum → 端口号` 映射规则**
依据：接口只说是 `string`；样例输出只给了 `4800..4803`；`imgs/fine_image3.png` 给了 `[4801,4802..4816]/[4817..4832]/[4833,4802..4848]` 三类端口段。
影响：L2 产出物无法比对；且下游 HCCL 解析格式未知。
找谁要：c3engine 维护方 + HCCL 侧。

### B. 算法与语义类

**G5 🟡 `pathPerLink` 的精确语义**
依据：注释写"Tor-Spine 和 NPU-Tor 之间的**带宽比**"，但 §1 的链路数公式是 `min(卡数)/path_per_link`（除法）。
影响：链路数算错 ⇒ 端口分配整体偏移。
找谁要：NetMind 侧。

**G6 🟡 细调带宽模型与"负载最轻"的判据**
依据：`Link` 只有 `mBandWidth(0)` 一个数值字段，文档说 `priority_queue<Links>`、选"负载最轻"，但**没有**：带宽如何计量（报文计数？周期采样？HCCL 上报？）、排序键是占用最大还是剩余最大、`qpNum` 是否参与加权。
影响：L3 选路结果不同 ⇒ ACL 不同；不同实现无法对齐。
找谁要：NetMind 侧。

**G7 🔴 ACL 字段语义与下发报文格式**
依据：样例中 `nextHopIp` 既有 `spine0-3Ip0` 也有 `spine1-3Ip1000`，`mngIp` 既有 `torIp0` 也有 `spineIp0-3` ⇒ **逐跳规则**成立，但"哪一跳填 TOR、哪一跳填 spine"的规则、ACL 优先级/表项匹配顺序、以及"NCE-Fabric 收到的 Restful 报文格式"全部缺失。
影响：L3 的最终产出没法验收；L4 无从做起。
找谁要：NetMind + NCE-Fabric 侧。

**G8 🟡 ACL 与 OXC 通道下发职责边界**
依据：`C3TurboPolish` 只返回 ACL；但 §3 说"OXC Links 需重构"，时序图里 OXC 通道配置走 NCE-T、ACL 走 NCE-Fabric。⇒ **重构后的 OXC 通道是谁、什么时候下发的**？接口层面看不到。
影响：端到端链路有断点，可能缺一个"OXC 通道下发"环节的责任方。
找谁要：NetMind / OXC 拓扑管理侧。

**G9 🟢 DFX 校验失败的行为契约**
依据：`imgs/fine_image6.png` 只列 8 个校验项，无返回值语义（整单失败？跳过该三元组？返回空 vector？）。`C3TurboPolish` 注释只说"空代表失败"。
影响：异常路径无法实现/无法测。
找谁要：c3engine 维护方。

**G10 🟢 两版数据结构收敛结论**
依据：见 G1；另外 `TopoInfo.spineList` 注释写"OXC 场景下描述 Spine-Spine 间的连接"，与 `fine_image3.png` 里 spine 上行到 Core 的图示不完全对应。
影响：拓扑装载模型可能与真实拓扑表达不一致。
找谁要：同上。

### C. 状态与环境类

**G11 🔴 历史 QP 三元组的来源与状态留存**
依据：`C3TurboPolish` 入参里有 `taskInfo`（只有当前任务）和 `involvedTasks`（只有 taskId 列表），但流程第 4 步要"遍历 currentTask + involvedTasks **恢复** qp 三元组" ⇒ **必须依赖进程内缓存**；文档**未提**缓存结构、容量、以及**NetMind/TrafficTurbo 重启后如何恢复**（同一台机器上粗调结果是否落盘？）。
影响：一旦重启，Polish 无法重建 ACL ⇒ 生产可用性是硬伤；复现时也必须复制这套缓存语义。
找谁要：NetMind / c3engine 维护方。

**G12 🟡 Polish 与 RawStart/RawStop 的并发与生命周期**
依据：粗调文档 §5 声明"内部单线程 + mutex"，写的是 `C3TurboRawStart` 的场景；细调文档**完全没写**并发模型。而 Polish 显然会与其它任务启动/结束并发。
影响：锁粒度、长事务（遍历所有受影响任务）可能阻塞新任务启动 —— 这是真实风险点。
找谁要：c3engine 维护方。

**G13 🟢 规模与性能指标**
依据：96K 卡、64 POD、任务通信对可能上万；一次 Polish 的时延/内存 SLA 文档未写；而粗调文档明确"未做超时处理"、"等待线程阻塞"。
影响：无法判断现有算法能否在规模下成立；这也是"复现"要不要做性能优化的前提。
找谁要：NetMind 侧。

**G14 🔴 验证基准（`task_info_3.json` / `topo_oxc_1.json` + 期望 ACL 全量）**
依据：样例断言只有 `ASSERT_FALSE(...empty())`，ACL 内容仅 `cout`；两个 JSON 文件名出现但**未提供**。
影响：没有基准就无法判定"复现正确"，只能自证自洽。
找谁要：朱国富（文档作者侧）。

---

## 7. 风险与下一步建议

### 7.1 三条最大的风险

1. **"读完文档"被误当成"方案已对齐"**。文档里算法细节大量空缺（G2/G3/G4/G6/G7），**现在写代码只能写出"看起来像"的实现**，无法证明对。⇒ 第一轮沟通必须拿到 G1/G7/G14（头文件、ACL 报文样例、两个 JSON）——这三件不到，不要开工写算路。
2. **细调依赖粗调生效这条链没有闭合**（§3.8）。文档把风险甩给了"粗调必须生效"，但**生效确认机制没人写**。若我方复现，必须把"生效确认"作为方案的一部分提出来，否则 ACL 一定是基于幽灵三元组生成的。
3. **拓扑非对称是文档自认的未解挑战**（G3）。真实 OXC 组网（`fine_image3.png` 已经画出 3/4/5/4×400G）不是均匀的，均匀分配口径会在真实拓扑上出错。

### 7.2 建议的回复（可直接发，一段话）

> 收到，两份文档已读完（粗调接口规格 + 细调详细设计），方案我理解为**任务启动时粗调配多 QP 源端口 → 运行中 OXC 拓扑变更触发细调、按带宽重排路径并经 NCE-Fabric 下发 ACL**，细调强依赖粗调的源端口生效。
> 复现前有三个信息缺口会直接决定实现正确性，想先确认：
> ① 最终版 `c3engine.h`（两份文档的 `TaskInfo/TopoPort` 字段不一致）；
> ② ACL 的完整字段语义与 NCE-Fabric 下发报文样例（样例里 `nextHopIp`/`mngIp` 有 TOR 和 spine 两种取值，需要规则口径）；
> ③ 文档测试用例用的 `task_info_3.json` / `topo_oxc_1.json` 和期望 ACL 全量（现有用例只断言非空）。
> 另外想确认一句：**拓扑非对称**（QP=8、上行 3/4/5/4×400G，见文档第 3 页）当前是已有解法还是仍开放？这决定我们是"复现"还是"一起补算法"。
> 拿到这三件后我先出算法级离线原型（用样例当基准），真机端到端复现需要环境和 NCE-Fabric 凭据，另排。

### 7.3 我这边可以立刻接着做的（不依赖对方回复）

* 把 §5.3 的验证用例清单展开成**可评审的用例表**（输入/期望/依据缺口）；
* 起草 L3 细调算路的**接口与伪代码**（把 G6/G7 的假设显式写成可替换的策略接口，等口径到位直接替换）；
* 出一页**给非本领域同事看的图解**（把 `fine_image1.png` 组网 + 粗调/细调两阶段画成一张图）。

---

## 8. 附录：证据索引

| 证据 | 文件 | 说明 |
|---|---|---|
| 粗调正文（101 行提取） | `docs/evidence/multi-qp/粗调-正文提取.txt` | 含全部接口注释与异常处理 |
| 细调正文（120 行提取） | `docs/evidence/multi-qp/细调-正文提取.txt` | 含 Polish 签名、结构体、时序文字、gtest 样例 |
| RawStart 内部流程 | `docs/evidence/multi-qp/imgs/coarse_image1.png` | 取锁→校验→状态→算路→取配置→放锁 |
| 组网与规模 | `.../imgs/fine_image1.png` | 96K/POD 24K/超节点 384/Leaf-Spine-Core 收敛比 |
| 协同架构与关键需求 | `.../imgs/fine_image2.png` | 六步：初始化 fullmesh → 粗调 → 多 QP → 下发 → HCCL 上报流量（等 5 分钟）→ 细调 |
| 拓扑非对称挑战 | `.../imgs/fine_image3.png` | QP=8、上行 3/4/5/4×400G、源端口段 |
| 外部时序 | `.../imgs/fine_image4.png` | 任务开始/拓扑变更/下发/任务结束四个阶段 |
| Polish 内部六步 | `.../imgs/fine_image5.png` | 删带宽→删 Links→重建→恢复三元组→最轻路径→转 ACL |
| DFX 校验项 | `.../imgs/fine_image6.png` | task 4 项 + topo 4 项 |
| 提取脚本 | `.../extract_docx.py` | python-docx，按段落/表格顺序导出 |

⚠️ 未纳入本文的事实：两份 docx 的**外部调用流程图 / 内部实现流程图 / DFX 异常设计**正文均为空标题（只有图）；`C3TurboPolish` 的**ACL 优先级、下发时序细节、OXC 通道下发责任方**在文档中不存在 ⇒ 不是本文漏读，而是原文缺失。
