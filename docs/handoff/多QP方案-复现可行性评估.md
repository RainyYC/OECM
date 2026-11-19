# NetMind 多 QP 算法复现可行性评估

## 结论

**离线复现可行，但当前只能证明“与可复现规格及其参考实现一致”，不能证明与 NetMind 原始实现逐项一致。** 本次在仓库现有 Python 参考实现上实际复跑：五条 §15.7 SHA-256 全部命中；§15.8 的八条负向断言及脚本附加的 NEG-11 均显示 PASS；RawStop 回退记账、Reset 清空、设备抢占三项状态行为也通过独立检查。另构造合法唯一设备输入，确认端口越界会被拒绝且不注册任务。

发现四类值得阻止直接声称“原方案已被复现”的问题：§9.2 粗调伪代码漏写反向组对建链；参考实现 Polish 失败时未恢复当前任务的 pairs；现有 NEG-11 没有测到端口越界；粗调按 L 限制选链路而 Polish 会重建该组对全部定向通道。另有同组通信对行为未定义、但执行时走到无候选链路失败。原始实现、最终头文件、真实 ACL 下发契约及真机环境都不在仓库中，所以不能从这些离线结果推断端到端生产复现或带宽收益。

本报告独立检查了输入文件、运行脚本并与规范逐段对读。与主会话此前“算法层离线复现可能、真机端到端条件不足”的总体结论**没有方向性分歧**；但本次增加了可复跑的五哈希、状态回退与负向证据，并确认了上列缺陷。§17-R1 至 R15 是复现规格作者的规范性裁定，不应视为从原始 NetMind 实现取得的证据。

## 已验证事实

以下命令均从仓库 `.scratch` 目录执行；Python 3 标准库即可。`ref_impl.py` 依赖当前目录的 `topo.json`、`task.json`。

### 黄金输出

命令：

```sh
cd /home/rainy/NMLite/.scratch
python3 ref_impl.py
python3 statecheck.py
```

`ref_impl.py` 实际输出前三条哈希并执行断言；`statecheck.py` 单独重算并打印五条：

```text
PASS sIp0 cbf632e66026bb407846ae98a53dbe3aaaef685b838dfba8fe081875c6bfcbd4
PASS sIp1 92a99b106c494e7f7926c83255171240c71eadbb4f134026d0ce9ffd85c99c0a
PASS T1 7f04e18d7a7c5ceceb405429e6accc1a7d1ebce8173e31904a95339847dfba5b
PASS T2 98adace547235105c00a63dd5002e69b8735695903de8600b1cbeed1de61e3b4
PASS T3 279f326d587d27a77e62560b04b9e987659a5b0c89b13164a87a674dccab69d3
```

五条均与 `statecheck.py` 内的规格目标值一致。T2 与 T3 在 `ref_impl.py` 中也由断言覆盖；单独打印五条的辅助脚本为 `.scratch/statecheck.py`。

### 负向用例

命令：

```sh
cd /home/rainy/NMLite/.scratch
python3 negtest.py
```

实际输出：

```text
PASS NEG-1
PASS NEG-2
PASS NEG-3
PASS NEG-4
PASS NEG-5
PASS NEG-6
PASS NEG-7
PASS NEG-8
PASS NEG-11(越界不注册)
```

这表示脚本表达的断言通过，不代表每项都覆盖了其标签所称场景。`negtest.py` 的 NEG-11 用 `task['deviceList'] * 20` 构造 160 条记录，但仅有 8 个唯一 `deviceIp`，因此先命中重复 IP 校验。`statecheck.py` 输出：

```text
BOUNDARY existing NEG-11 is duplicate-IP rejection PASS devices=160, duplicate_ips=8
BOUNDARY unique-device PORT_MAX rejection PASS devices=16385, result_empty=True, registered=False
```

第二行用 16385 个唯一且在拓扑中的设备触发真实端口上界拒绝；该脚本还验证了不注册失败任务。因而规格要求的端口越界行为在参考实现上已另行验证，但原 NEG-11 回归本身不构成这项证据。

### 状态机

同一 `statecheck.py` 实际结果：

```text
STATE RawStop PASS used=16->0, rc=0
STATE Reset PASS tasks=0, links=0, assignments=0
STATE Preemption PASS new_result=True, tasks=['task2']
```

依据当前测试拓扑和任务，Polish 后占用合计为 16；RawStop 返回 0 并将占用降为 0。Reset 后三类状态容器皆空。抢占后 `task1` 不存在、新 `task2` 成功注册，随后旧 task 的 Stop 应返回 -1，这与 NEG-3 的检查一致。此处证明的是单进程参考模型的这些路径，不是 C++ 线程安全、持久化或设备侧实际释放行为。

### 测试断言缺陷与失败原子性

针对性命令：

```sh
cd /home/rainy/NMLite/.scratch
python3 statecheck.py
```

实际结果：

```text
ATOMIC failure preserves task pairs FAIL result_empty=True, cached_pairs=[('deviceIp0', 'deviceIp1')]
```

失败 Polish 确实返回空 ACL，但任务缓存从原始通信对变成了输入中的同组通信对。故参考实现只回滚 `links` 和 `assign`，没有回滚 `tasks[tid]['pairs']`；与 §14“失败调用的可观察状态与调用前一致”不符。该项为**复现发现，不是通过项**。

## 规格可判定性审查

等级定义：**阻塞**表示无法据规格完成同原实现的可证明复现或无法验收；**影响正确性**表示不同选择会产生不同状态、路径或失败语义；**仅影响可读性**表示不改变规范结果但容易误读。

| 位置 / 事项 | 等级 | 审查结论与证据 |
|---|---|---|
| §4、§17-R1：头文件版本 | 阻塞（原实现一致性） | 两份源设计的 `TopoPort` 字段和 `TaskInfo.commPairList` 不同；规格选择细调版，但没有最终 `c3engine.h` 佐证。可按规格重建模型，不能声称 ABI/字段与原库一致。仓库 glob 未找到 `c3engine.h`。 |
| §9.2、§17-R3：L 的计数基数 | 影响正确性 | `nA/nB` 在伪代码中称为本 task 的卡数，参考实现确实按该任务 `deviceList` 计数。原始解读只说 group 卡数，pathPerLink 还被称为链路带宽比。规格裁定能指导其自身复现，但不能证明与原始“基于权重”口径相同。 |
| §9.2：整除余数 | 影响正确性 | 规格现已写 `DIV` 整除、`max(1,…)`，余数丢弃；`min(nA,nB)<pathPerLink` 仍设 L=1。可复现规格内可判定；原始方案没有该公式定义，差异是裁定而非原始事实。 |
| §9.2：无 Spine / 无定向通道 | 影响正确性 | 无 spine 时 continue；有两侧 spine 但 `avail=[]` 时，端口和 RawStart 仍可能成功，只是不建 Link。之后对应流 Polish 才因无候选返回空。规格没有明确粗调是否应对“无通道组对”失败或仅接受部分拓扑。 |
| §9.2 与 §18：反向组对 | 影响正确性 | 伪代码用 `combinations(groups,2)` 且只调用 `dirEdges(gA,gB)`，只建字典序正向；参考实现额外调用 `gB,gA`。规格附录 §18 末尾承认该差异。运行参考实现得到链路组对 `[('0','1'),('1','0')]`，且当 `changeList={('0','1')}`、输入含 `1→0` 通信对时仍产出 8 条 ACL；若照伪代码字面生成初始状态，反向流没有候选。方向修正应成为正式规范而非隐藏实现选择。 |
| §9.2 与 §11.2：粗细调链路数量 | 影响正确性 | RawStart 只为每组对选最多 L 条；Polish 删除变更方向后却按 `dirEdges` 全量重建，未应用 L。`pathPerLink` 大于 1 且候选通道数大于 L 时，同一方向在拓扑变更后可能突然扩大候选集，改变选路。伪代码和参考实现一致执行该行为，但规格未解释这是有意放宽还是遗漏。 |
| §9.2：spine 轮转配对 | 影响正确性 | `spinesOfGroup` 是排序后的并集；同一 spine 对存在多个平行通道时，按 `avail` 顺序取第一个，然后再按排序列表补足。规则可复现，但“轮转配对”对候选缺失、平行边和可用通道少于 L 时的目标语义只由裁定代码细节定义，原文无权重目标函数。 |
| §5 / §9：拓扑引用校验 | 影响正确性 | 校验只对部分字段和 spine 引用完整性作硬约束；`nodeList`/`torList` 的引用一致性、空 peer 字段、同一 node 跨列表重复、端口 IP 唯一性等规则不完整。参考实现可能通过 `KeyError` 等异常暴露而非按接口返回空结果；不同实现的拒绝边界不同。 |
| §8、§9：端口边界 | 影响正确性 | `PORT_MAX=65535`，拒绝条件是最后一个端口大于上界，故等于 65535 应被接受。独立测试只实际验证超界拒绝，当前材料没有端点恰为 65535 的断言；极大 `qpNum` 在 C++ 的有符号/无符号乘法溢出处理未规定。 |
| §11.1/§11.2：方向与通信对范围 | 影响正确性 | commPair 是有向 `(sip,dip)`，Link 候选严格匹配 `(srcGroup,dstGroup)`。规格未明文限定只传跨 group 对，也未规定同 group 通信是忽略、走普通 ECMP，还是使整次 Polish 失败。对现有拓扑输入 `(deviceIp0,deviceIp1)`，参考实现 Polish 返回空，因为没有 `(0,0)` Link。 |
| §11.2：workSet 与输出顺序 | 仅影响可读性 | workSet 已裁定为排序去重；pairs 保持输入顺序，sport 升序；ACL 再按 sport/hop/sip/dip 排序。参考实现行为与这些规则一致。规格 ACL sort 未含 taskId，但在合法设备独占且不同源 IP 时通常由 sip 区分；重复完全相同 commPair 的规则可重复输出，去重语义未定义。 |
| §11.2/§14：事务原子性 | 影响正确性 | 规范要求任何失败不改变可观察状态；参考实现 snapshot 不含 `tasks`，失败时 pairs 已变更，实测失败。另，异常捕获只覆盖 `RuntimeError`，其他异常不是按空 vector 和回滚契约处理。 |
| §11.2：容量与 tie-break | 影响正确性 | `capacity=16×pathPerLink`、`QP_COST=1`、比例最小后按 Spine/端口字符串排序均已明示。参考实现使用浮点 `used/capacity`，而另一语言可用整数交叉乘法；大值时浮点舍入是否允许改变并列顺序未规定。 |
| §11.2：RawStart 复用 Link | 影响正确性 | Link key 不包含 capacity/pathPerLink。相同 key 已存在而新任务传入不同 `pathPerLink` 时，代码保留旧 capacity；规格只写“建立/复用”，未规定更新还是拒绝不一致拓扑。 |
| §13：线程/锁 | 阻塞（C++验收） | 规格要求全局锁、无超时，但 Python 参考实现没有并发模型；仅实现 Python 逻辑不能证明 C++ 接口的无数据竞争或锁范围符合契约。 |
| §15：黄金样例 | 阻塞（原实现等价性） | 五条黄金 hash 证明规格的自洽基准可复跑；原始 gtest 只断言结果非空且未提供原始 task/topology JSON 和完整受断言 ACL。黄金数据来自规格裁定，不是原 NetMind 运行结果。 |
| §15.8：NEG-11 | 影响正确性（测试有效性） | 现有脚本重复 8 个设备 20 次，触发重复 deviceIp，而非端口范围。真实唯一设备越界用例已另跑通过，但应修复 NEG-11 以防回归套件产生虚假覆盖。 |
| §10、§12：格式边界 | 仅影响可读性 | UTF-8/LF、配置末尾 LF、ACL 不带末尾 LF 已定义；配置中的 `rank_tor` 注释写管理 IP，但辅助函数取 nodeList 的 peerNodeIp，字段是否确为 TOR 管理 IP 由输入约定决定。真实下游解析兼容性仍无证据。 |

## 伪代码与参考实现偏差清单

| 偏差 | 实际判断 | 证据 / 后果 |
|---|---|---|
| RawStart 反向组对建链 | **属实，且会影响结果** | §9.2 只遍历无序组合的一个方向；§18 参考实现调用正向和反向函数。参考实例生成两个方向的 Link；反向流结果只有在参考实现的额外行为或 `topoChangeList` 恰好重建反向方向时才可用。 |
| Polish workSet 顺序 | 未发现偏差 | §17-R7 指定排序去重；参考实现 `sorted(set(involved)|{tid})`。 |
| assignments 覆盖 | 主路径一致，异常路径不一致 | 成功时参考实现为 workSet 中每个任务以本轮重算记录替换 assignment；失败时链接/assignment 快照恢复。但 `tasks[tid].pairs` 未快照，违反整体原子性。 |
| capacity 计算 | 未发现公式偏差 | 参考实现新建 Link 使用 `16 * pathPerLink`，与 §8/§11 一致；复用旧 key 时不更新旧 capacity，更新语义未定义。 |
| 端口段基数 | 与裁定规格一致 | 参考实现按 `(rankId,deviceIp)` 排序，以 `4800+i*qpNum` 生成连续端口；黄金配置哈希全命中。原始解读指出该映射在原始文档并未定义，此公式来自 R2 裁定。 |
| 粗调 L 与细调重建 | 伪代码和参考实现都一致，但两阶段策略不一致 | 粗调最多按 L 选边；Polish 在变更方向上遍历全部 dirEdges。拓扑变化后候选集可增加；需产品口径确认。 |
| NEG-11 覆盖 | 测试脚本与测试名称不符 | 160 条记录只有 8 个唯一 IP，重复项先失败；独立 16385 个有效唯一设备测试才触发 PORT_MAX 分支。 |

## 不可复现清单

| 缺项 | 缺失造成的后果 |
|---|---|
| G1：最终版 `c3engine.h` | `TopoPort`、`TaskInfo` 等字段签名冲突，无法保证与原库 ABI、真实输入模型一致。对仓库执行 `glob **/c3engine.h` 未找到文件。 |
| G7：ACL 字段语义及 NCE-Fabric 下发报文样例 | 只能复现规格中的规范化 ACL 文本与两跳模型，不能证明优先级、匹配顺序、REST 字段或交换机规则会被真实控制器接受。 |
| G14：原始 `task_info_3.json`、`topo_oxc_1.json` 与完整黄金 ACL | 无法用原始作者输入/输出验证“复现原算法”；当前 `.scratch/topo.json`、`task.json` 和 §15 hash 只能验证规格自带向量。仓库 glob 未找到两个原始 JSON。 |
| NCE-Fabric 凭据、接口权限与可用控制器 | 无法下发 ACL 或验证设备接受、安装、冲突处理及撤销；本评估未获得也未尝试使用凭据。 |
| OXC/交换机实机或对应仿真环境 | 无法核对拓扑方向、端口 IP、ACL 生效和故障拓扑迁移；离线模型不等价于网络联调。 |
| 真实性能基线和收益数据 | 无法给出带宽、时延、训练时间收益或分布改善数字。算法记账不是流量测量，规格 §1.3 也排除此类结论。 |

## 复现路线与工作量

以下均为**工程估算，不是工期承诺**；按熟悉 C++、能获取代码评审但暂不含外部等待时间估算。解决规格阻塞项或对方答复可能延长日历周期。

| 阶段 | 交付物 | 前置依赖 | 估算 | 主要风险 |
|---|---|---|---|---|
| 基准固化 | 修复 NEG-11；将五哈希、状态机、方向、同组通信、边界、原子回滚固化成可重复测试；记录规格裁定与原设计差异 | 当前规格向量；先决定反向 Link 和同组通信语义 | 2–4 人日 | 当前向量自证自洽，不代表原实现；规格口径需负责人确认 |
| C++ 内核 | 数据模型、RawStart/Stop/Reset/Polish、确定性序列化、错误原子性 | G1 头文件或明确宣布按复现规格自建接口；方向策略、L 与链路池规则确认 | 5–9 人日 | 端口/拓扑字段冲突，偏差在后续才澄清会返工 |
| 一致性测试 | 五黄金输出字节/hash、八个负向与真正端口越界、状态机、拓扑非对称、反向与失败回滚用例 | C++ 内核；将规格期望值转为独立断言 | 3–5 人日 | 现有测试没有原始作者黄金输出；SPEC hash 不能替代外部 oracle |
| 接口层 | C ABI/C++ 导出、参数适配、配置/ACL 序列化与调用方边界 | G1；G7 ACL 下发报文；HCCL 配置格式与生效回执 | 4–8 人日 | 没有真实头文件、NCE-Fabric 契约及配置确认接口，不能验收端到端契约 |
| 真机联调 | OXC 拓扑事件、受影响任务判定、ACL 与多 QP 下发、生效回读和故障回滚记录 | NCE-Fabric 凭据、OXC 与交换机环境、测试窗口、代表性拓扑/业务 | 5–12 人日（实验窗口可用后） | 环境和凭据不可用；实机差异、拓扑错误、ACL 下发责任边界 |

估算合计为 19–38 人日（阶段相加，仅供排期讨论）。不含等待头文件/控制器权限、跨团队对齐、性能测试平台建设，也不构成收益承诺。

## 风险与建议

1. 可以按当前规格开工做**离线原型或兼容实现**，但在对外命名和验收记录中应写“符合多 QP 复现规格 v1.0”，不要写“已证明与原 NetMind 算法一致”。
2. 先请规格维护方裁定反向通道、同组通信对、RawStart 与 Polish 的候选 Link 范围、失败时缓存原子性，再冻结对应测试。修复 NEG-11 并增加端口恰好等于上界的测试。
3. 获取 G1、G7、G14 后再冻结对外模型和适配层；在配置生效可确认前，不应将生成 ACL 视为可执行的多 QP 策略。
4. 把离线算法验证、控制器 API 验证、真机流量验证拆成三个验收门槛。无真实测量与基线时，不报告性能收益。

## 复跑命令

```sh
cd /home/rainy/NMLite/.scratch
python3 ref_impl.py
python3 negtest.py
python3 statecheck.py
python3 edgecheck.py
```

`statecheck.py` 输出五条 hash、三项状态机、方向、NEG-11有效性、唯一设备端口越界和失败原子性结果。`edgecheck.py` 验证同组通信对在当前实现返回空 ACL；第二个探针刻意跨任务设备构造通信对，当前校验拒绝，因此并未证明该场景可通过。所有脚本仅验证仓库参考实现，不是原 NetMind 二进制或交换机行为的验证。
