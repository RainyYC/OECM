# DC-OXC 多 QP 方案 · 现场验证报告（q.txt 执行结果）

> 执行者：本机 AI（外网 Windows 工作站，经 SSH / NETCONF 进入现场设备）
> 执行日期：2026-11-09
> 依据：`q.txt` 验证清单 v1.0（E/V/S/C/O/L 六组 + H1–H10 假设）
> 本报告是最终汇总版；逐步原始证据保留在 `.scratch/evidence/`。

---

## 0. 执行摘要（一页）

**一句话**：本轮把现场环境摸清、把两条写路径（交换机 ACL、OXC 交叉）跑通并安全回滚，同时用设备与源码证据纠正了规格里的**三个关键假设错误**；剩余未验证项全部卡在"跨 leaf 流量源"或"控制器/设备权限"，不是卡在方法上。

### 已完成（有证据）

| 类别 | 结论 |
|---|---|
| 环境基线 | 交换机 CE9855-32DQ / YunShan OS 1.24.0.1；服务器 EulerOS 2.0 SP12 + 910B3×8 + HCCL 8.0.0 + NetMind 1.0.0 + libc3engine 247,840 B |
| 现网 ACL/PBR | **0 条 ACL、0 条 PBR 应用记录** ⇒ 细调 ACL 属全新能力 |
| **H4（OXC 口地址族）** | **成立**：spine-spine（OXC 互联）口是 `ip address unnumbered LoopBack0` + IPv6 link-local-only；IPv6 路由只有 4 条 DIRECT、无 BGP |
| OXC 访问 | **NETCONF 830 完全可用**（candidate / confirmed-commit / validate / rollback-on-error）；SSH 22 是厂商自定义壳，无命令通道 |
| OXC 数据 | 283 个 PORT（**74 LINK_UP / 198 LINK_DOWN**）、74 条 topology 绑定（23 个模块 SN）、**11 条交叉**（10 TWO_WAY + 1 ONE_WAY） |
| 端口映射 | **打通**：OXC topology 的 `sn-id` = 对端**光模块序列号** ⇒ 已把 8/11 条交叉端点映射到 S5 `400GE1/0/9–16` |
| 交换机 ACL 能力（批次 A） | 区间规则 `source-port range 4800 4815` **可配**；精确+区间可共存；重复下发**幂等**；无 `match-order` 切换 |
| PBR 语法 | `redirect nexthop <IPv4>` 存在、`redirect ipv6 nexthop <IPv6>` 存在（**不存在** `redirect ip-nexthop`） |
| **OXC 交叉写路径（批次 E）** | **全流程验证通过**：edit→validate→commit(confirmed)→cancel，测试交叉创建可见、回滚干净 |
| HCCL 多QP 配置格式 | **源码级确认**：`sip,dip=sport0,sport1,...`（≤32 端口/对），文件 `$HCCL_RDMA_QP_PORT_CONFIG_PATH/MultiQpSrcPort.cfg` |
| RoCE 端口实测 | `hccn_tool`：NPU0 IP `10.1.1.10`，**udp_port=10000（custom）**，无按 IP 对的 UDP 端口表 ⇒ **规格里的 4800 是错的逻辑编号** |
| 现成推理服务 | vLLM（`qwen3_32b_mw_split`）`:8000` 可用；Ray 2 节点、NPU 10/10 占用 |
| 设备复位 | 交换机 `restored=True`；OXC 交叉终态 11 条、无候选残留 |

### 未完成（已定位原因）

| 项 | 卡点 |
|---|---|
| V1–V4（哈希是否吃 sport、分布均匀度） | 现成推理流量**不走 leaf-spine 上行**（T2 实测字节增量为 0）⇒ 需跨 leaf 流量源 |
| T3（ACL 按 sport 计数） | 同上（没有跨上行流量可计） |
| S2（区间真实 TCAM 开销） | 需把 ACL 绑定到转发面才有资源计数 |
| S5（fail-open 行为） | 需流量 + ACL 探测 |
| C1–C5（控制器报文） | 无控制器权限（CCAE/NCE-Fabric） |
| E6/E9 完整 74 端口映射 | S4 密码过期、S1/S2/S3 管理面不可达 |
| E10 真实任务规模 | 无运行中的训练任务（只有推理服务） |

### 三条最重要的结论（会影响方案本身）

1. **配置文件格式与规格不符**：真实格式是"**按 `sip,dip` 对给 sport 列表**"，不是"每卡一段连续端口" ⇒ 规格 §10 与裁定 R2/R4 需改写。
2. **端口基数不是 4800**：现场 HCCL/HCCN 侧 `udp_port=10000` ⇒ ACL 三元组里的 `sport` 必须来自 HCCL 实际配置，不能按规格常量生成。
3. **OXC 交叉写入必须同一会话**：`edit-config` 与 `commit` 分属两个 session 会**静默无效**（都回 `<ok/>`、运行配置不变）；confirmed-commit 在会话关闭时会被设备撤销。这条必须写进接口契约。

---

## 1. 执行边界与合规

- **只读为主**；写操作仅在两次明确的批次授权下发生：
  - **批次 A**（用户授权）：L1 交换机 ACL/traffic behavior —— 全程不绑定接口、每步 undo+commit，终态 `restored=True`。
  - **批次 E**（用户授权）：OXC 单条测试交叉 —— `PORT-1-1-1 ↔ PORT-1-1-10`（均 LINK_DOWN、无拓扑绑定），confirmed-commit 60s，`cancel-commit` 回滚，终态 11 条交叉、无候选残留。
- 全程未执行 `save`（交换机）/ 未执行任何 OXC 以外的光层改动。
- 本地改动仅限：`answer.md`、`.scratch/**`（只读执行器与证据）；另 `pip install paramiko`（本机 SSH 客户端）。
- 日志/记录不含任何口令。

---

## 2. 环境基线事实（E 组）

| ID | 观测 | 结论 |
|---|---|---|
| E1 | CE9855-32DQ / YunShan OS 1.24.0.1 (CE9800 V300R024C00SPC500) / Patch V300R024SPH127；EulerOS 2.0 SP12 / kernel 5.10.0-136 / npu-smi 25.2.3 / 910B3×8；NetMind 1.0.0；HCCL 8.0.0；libc3engine 247,840 B | PARTIAL（缺网卡固件、OXC 版本） |
| E2 | RoCE 设备 `rocep195s0f0/f1`、`rocep67s0f0/f1`；host netdev DOWN（NPU 侧在容器/设备网内）；host `ip_local_port_range=32768–60999`；`hccn_tool -udp` = **10000/custom、无按 IP 对条目** | NA/PARTIAL（未抓到包；但拿到了真实基端口） |
| E3 | MultiQpSrcPort.cfg 实物未取到；**源码确认**文件路径/格式/约束 | **PASS（格式层面）** |
| E4 | libc3engine 错误串 `cannot find available port for spineIndex %u` ⇒ 端口按 spineIndex 分桶 | PARTIAL（方向成立） |
| E5 | spine-spine 口 `ip address unnumbered LoopBack0` + `ipv6 address auto link-local`；IPv6 路由仅 4 条 DIRECT、无 BGP ⇒ **H4 成立**；leaf-spine 口才有 IPv4 /30 | PASS（OXC 本体 CLI 不可用，属间接验证） |
| E6 | LLDP：L1 400GE1/0/25–32 ↔ Spine1 17–20（8 条）；Spine2 9–16 ↔ Spine3 同号（8 条）；Spine2 25–32 ↔ Leaf4 同号（8 条）⇒ 未见 1:N 扇出 | PARTIAL（倾向 1:1） |
| E7 | `display acl resource` 命令不存在；`display acl hardware statistics` 存在但需绑定才有输出；现网 ACL=0 | NA |
| E8 | `display acl all` = 0 条；`display traffic-policy applied-record` 空 | **PASS（结论为"未部署"）** |
| E9 | 三层拓扑可重建（LLDP + interface brief + OXC topology/NETCONF）；缺端口级完整映射（已打通方法，覆盖 8/11 交叉） | PARTIAL→方法已解 |
| E10 | 无运行中训练任务；Ray 集群仅承载推理服务（NPU 10/10 占用） | NA |

---

## 3. 核心机制实测（本轮最重要的四件事）

### 3.1 OXC NETCONF 通道（读 + 写）

```
SSH 22  : banner "SSH-2.0--"，认证成功但 channel 立即关闭（厂商自定义壳，无命令通道）
NETCONF 830 : root/*** 认证 OK，subsystem=netconf
能力集 : base 1.0/1.1、writable-running、candidate、confirmed-commit 1.0/1.1、
         rollback-on-error、validate、startup、notification、interleave
```

客户端关键规则（参考仓库 `southbound/.../MessageFraming.kt`、`Rfc6242Framing.kt`）：
hello 必须用 EOM（`]]>]]>`）；客户端必须通告 `base:1.1`；hello 之后切 **chunked framing**（`\n#<len>\n<chunk>`，块大小按**字节**）；增量解码（半块头/跨多次读）。
按此实现后一次取全：components 677,664 B / topology 22,533 B / interfaces 1,967 B。

### 3.2 OXC 端口与交叉真相

```
端口组件 : 283 个 PORT-1-1-x → LINK_UP 74 / LINK_DOWN 198 / null 11
          每端口带 rx/tx-port-fault、input/output-power、sentry-state(in/out)
topology : 74 条绑定（与 74 个 UP 口一致），oxc-port ↔ switch-port.sn-id（23 个不同 SN）
          但 ne-ip/slot/subcard/port-id 全 0 ⇒ 端口级绑定未配置
交叉表   : 11 条 = 10 TWO_WAY + 1 ONE_WAY；
          8 条对口 offset=10（PORT-1-1-51↔61 … 58↔68）；
          另有 18↔169、41↔132、131↔177
```

### 3.3 端口映射方法（已打通）

```
① 交换机 ESN          : display device esn           → S5=10254C358490，L1=102545435415
② 光模块序列号        : display interface X transceiver verbose
                        → "Manu. Serial Number" = 035TYQ10R3000998
③ OXC topology sn-id  : PORT-1-1-61 ↔ 035TYQ10R3000998  ← 与②一致
⇒ PORT-1-1-61 = S5 400GE1/0/9；…62→…10；…68→…16
```

已映射 8/11 条交叉端点；剩余卡在 S4（密码过期）与若干不可达交换机。

### 3.4 写路径与"必须同一会话"教训

```
[批次 E 实测]
before            : running 11 条交叉，candidate 同为 11
edit-config       : candidate → 12 条（端点对可见）              OK
validate          : <ok/>                                        OK
commit(confirmed) : 同一 session 内 reading running → 12 条（+1） OK
cancel-commit     : 回到 11 条，端点对消失                        OK
新会话独立复核     : running=11、candidate=11（无残留）           OK
```

第一次尝试失败的根因（用户提供的现场经验，本轮实测证实）：
`edit-config` 与 `commit` **必须处于同一 NETCONF session**；且 confirmed-commit 在会话关闭（EOF）时会被设备撤销 —— 于是"新会话读运行配置"看到的是回滚后的状态，表现为"edit/validate/commit 全 `<ok/>` 但配置不变"。

---

## 4. 假设裁决（H1–H10）

| 假设 | 裁决 | 依据 |
|---|---|---|
| **H1** 源端口由 HCCL 显式绑定，不是网卡按 QPN 派生 | **倾向成立（无法完全判定）** | HCCL 源码有 `HCCL_RDMA_QP_PORT_CONFIG_PATH`/`HCCL_MULTI_QP_THRESHOLD`/`HCCL_RDMA_QPS_PER_CONNECTION` 与 `TransportIbverbs::CreateMultiQp`；`hccn_tool` 有按 IP 对的 UDP 端口配置能力（当前为空）；未抓到实际 sport |
| **H2** 端口按上行链路分组（16 个/组） | **无法判定** | `cannot find available port for spineIndex %u` 支持"按 spineIndex 分桶"；真实格式是"按 sip,dip 对的 sport 列表"，未见"每段 16 个"实物 |
| **H3** 本地 spine → 对端 group 是 1:1，hop2 冗余 | **倾向成立** | LLDP 8 条对口；OXC 74 条绑定/23 个 SN；未见 1:N 扇出 |
| **H4** OXC 口只有 IPv6，spine 只支持 IPv4 目的路由 | **成立（强证据）** | spine-spine 口 unnumbered + IPv6 link-local-only；IPv6 路由表无 BGP；IPv4 下一跳在该口不可表达 |
| **H5** PBR 下一跳不可达时 fail-open | **无法判定** | 需 ACL + 探测流量（未做流量探测） |
| **H6** changeList 只报单向，反向链路残留 | **无法判定** | 需真实拓扑变更记录（O1） |
| **H7** 细调重建不按 L 截断，候选集膨胀 | **倾向成立** | 符号 `OxcTurbo::BuildOxcLinks(TopoInfo, set<OxcChannel>)` / `UpdateTopo(...)` 均无 L/pathPerLink 参数 |
| **H8** 端口空间上限约 15184 卡（qpNum=4） | **成立（数学事实）** | 4800–65535 共 60,736 ⇒ qpNum=4 上限 15,184；qpNum=8 上限 7,592；96K×4=384,000 ≫ 60,736 |
| **H9** ACL 数量在 96K 规模不可接受 | **无法判定（倾向成立）** | 公式 2×Σ(pairs×qpNum)；全互联估算 3.07M 条；需真实通信对规模 + C6 容量 |
| **H10** 失败 Polish 未完整回滚 | **无法判定** | 参考实现有快照回滚（本地测试通过）；设备侧行为需设计方/实测确认 |

---

## 5. V / S / C / O / L 组状态

| 组 | 已验证 | 未验证（原因） |
|---|---|---|
| **V** | V8 端口上限（PASS）、V9 参考实现黄金自检（PARTIAL）、V12 公式（PARTIAL）、V11 倾向成立 | V1–V7 需跨 leaf 流量源；V10 需变更记录 |
| **S** | S1 区间可配（PASS）、S6 无 match-order（PARTIAL）、S7 幂等（PASS）、S3/S4 语法存在（PARTIAL） | S2 TCAM 实测、S5 fail-open、S8 中断窗口 |
| **C** | nm.cfg 暴露接口：NCE 9898 / CCAE 7890 / NCE-T 9999 / REST 8077；ACL 下发走交换机 NETCONF | C1–C5 需控制器权限 |
| **O** | O3 PARTIAL（spine-spine 为三层邻居）；O1/O2/O4/O5 未做 | 需变更记录/窗口/设计口径 |
| **L** | L4 成立（384,000 端口需求）；L2 公式校验 PASS；L1 离线参考实现 0.06ms/0.12ms | L3/L5 需运行任务；L2 真实规模需 E10 |

---

## 6. 对方案的影响（需要改规格的地方）

1. **§10 配置文件格式改写**：`sip,dip=sport0,sport1,...`（≤32/对、端口 1–65535、`#` 注释、空格剔除、重复 ip 对报错 EI0001）。原"每卡连续端口块"的写法与真实实现不符。
2. **端口基数改为可配 / 现场口径**：`hccn_tool` 显示 `udp_port=10000`；ACL 的 `sport` 必须来自 HCCL 实际配置文件，不能按常量 4800 生成。
3. **新增契约：同一会话完成 edit+commit**；confirmed-commit 不要在关闭会话后观测（会被撤销）。这条应写进接口设计与测试用例。
4. **H4 证实 ⇒ hop2 的两条路**：删 hop2（若 E6 确认 1:1）或改用 IPv6 下一跳/出接口重定向（`redirect ipv6 nexthop` 语法已确认存在）。
5. **ACL 区间压缩可行**（S1 PASS），但真实 TCAM 开销未测（S2）。

---

## 7. 阻塞清单与待授权事项

| 阻塞 | 需要什么 |
|---|---|
| V 组（哈希/sport/分布） | **跨 leaf 流量源**：① 允许改推理 Rank 拓扑（T4'）；或 ② 提供另一 leaf 服务器的 SSH 凭据（T5）；或 ③ 跑 xlsx benchmark 流程（T6） |
| S2 / S5 | ACL 绑定转发面 + 探测流量（R1/R2） |
| C1–C5 | CCAE（10.118.242.117/118）、NCE-Fabric（10.118.242.120）、NCE-T（10.118.242.119）权限 |
| 完整 74 端口映射 | S4 密码重置（用户可代办）；S1/S2/S3 管理面可达性 |
| E10/L 组 | 一次真实训练任务窗口 |

仍未授权的写操作：ACL 绑定接口做 TCAM/sport 计数（S2/T3）、PBR 不可达下一跳探测（S5）、控制器侧下发验证（C 组）。

---

## 8. 后续建议路线（按性价比）

1. **先改规格**（零风险、立刻可做）：按 §6 的三处修正更新 `docs/handoff/多QP方案-复现规格.md`（格式、端口口径、同会话契约）。
2. **T5（最轻）**：给一台**不同 leaf** 的服务器凭据 → 用可控 sport 的 UDP + L1 临时 ACL 计数，一次拿到 V1/V2/V4 结论。
3. **批次 C**：拿控制器权限抓 REST/NETCONF 报文，补规格 G7 缺口。
4. **补 S4**（密码重置后）：收尾 74 端口映射，形成"交叉↔交换机口"完整台账。

---

## 9. 证据索引（`.scratch/evidence/`）

| 文件 | 内容 |
|---|---|
| `q_L1_readonly.json` / `q_S5_readonly.json` | 交换机版本、接口、LLDP、ACL/PBR、BGP、spine-spine 口配置 |
| `q_C1_server_readonly.json` / `q_C1_c3engine_readonly.json` / `q_C1_c3engine_strings2.json` / `q_C1_hccl_readonly.json` / `q_C1_config_readonly.json` | 服务器/NPU/HCCL/libc3engine 符号/nm.cfg |
| `q_OXC_netconf_probe.json` / `q_OXC_netconf_getconfig.xml` | OXC NETCONF 能力与运行配置（376 KB） |
| `q_OXC_read_components.xml` / `q_OXC_read_topology.xml` / `q_OXC_ports_link_topology.json` | OXC 端口清单与拓扑绑定 |
| `q_OXC_cross_summary.json` / `q_OXC_endpoint_mapping.json` | 交叉表与端口映射 |
| `q_OXC_schema_huawei-dc-oxc-cross.yang` | 交叉 YANG 模型（可写节点/key） |
| `batchA_*` / `batchE2_result.json` | 批次 A/E 的执行与回滚证据 |
| `q_workload_inventory.json` / `q_inference_env.json` / `q_traffic_counter_probe.json` | 现成推理服务与 T1/T2 流量观测 |

可复跑脚本（`.scratch/`）：`ssh_ro_v2.py`（交换机只读）、`ssh_server_ro.py` 等（服务器只读）、`netconf_ro_client.py`（OXC 只读，RFC6242 chunked）、`batchA_*`（交换机写+回滚模板）、`batchE2_oxc_same_session.py`（OXC 写+回滚模板）、`traffic_counter_probe.py`（流量观测）。
