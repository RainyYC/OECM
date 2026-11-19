# 增量更新 · 多QP现场验证（对应 answer.md 第 12 节）

- 生成时间: 2026-11-09 20:19:28
- 性质: **增量**。只包含本次新增章节；此前已发出的报告与复现规格无需替换。
- 对应正文位置: `answer.md` → `## 12. 数据面打通：用 C10+C13 造出跨 OXC 的真实 HCCL 流量`
- 主要内容: 空闲节点盘点、交换机身份更正、NPU 平面网段/网关/基端口表、NPU 口与交换机端口绑定、跨 OXC 路径、16 卡跨节点 HCCL 实测、逐跳计数器证据、C13 服务停止与恢复流程。
- 同时更正两条此前口径: (1) 交换机别名按 hostname 校准；(2) UDP 基端口是 `10000 + 8k` 分段，不是文档假设的 4800 段。

---

## 12. 数据面打通：用 C10+C13 造出跨 OXC 的真实 HCCL 流量（2026-11-09 晚）

上一节的"V 组卡在无数据面流量"已解决。办法不是重启现网推理服务，而是**另起一个自有 HCCL 任务**；用户授权临时停用 C13 上空闲的 DSV4.1 服务。

### 12.1 空闲节点盘点结论

| 项 | 结果 |
|---|---|
| 全节点 NPU 占用扫描（16 台，14 台可登录） | 仅 **C10** 真正空闲：8 卡 AICore=0、HBM 3416MB 基线、**无 NPU 进程** |
| 其余节点 | HBM 约 60GB/卡（常驻推理服务），AICore 多为 0（服务空闲但显存占满），不可用 |
| 计算结果 | 只有 C10 可以无干扰起任务 ⇒ 需要第二台；C13 经用户授权临时停服后可用 |

### 12.2 交换机身份更正（这次按 hostname 校准，之前别名有误）

| IP | hostname | 角色 |
|---|---|---|
| 10.118.241.25 | 241_25_Leaf1 | 训练 leaf1 |
| 10.118.241.28 | 241_28_Leaf2 | 训练 leaf2 |
| 10.118.241.26 | 241_26_Leaf3 | 训练 leaf3 |
| 10.118.241.27 | 241_27_Leaf4 | 训练 leaf4 |
| 10.118.241.36 | 241_36_Spine1 | spine1 |
| 10.118.241.37 | 241_37_Spine2 | spine2 |
| 10.118.241.45 | 241_45_Spine3 | spine3 |
| 10.118.241.46 | 241_46_Spine4 | spine4 |

### 12.3 NPU 平面地址与网关（此前未记录，属新增事实）

- 4 个 NPU 网段（每段 4 节点、每节点连续 8 个 IP）：`10.1.1.0/24`(C1,C3,C4,C15)；`126.0.0.0/24`(C2,C13,C14,C16)；`20.1.1.0/24`(C5,C7,C12)；`125.0.0.0/24`(C8,C10,C11)。
- **网关在 leaf 的 VLANIF100 上**：Leaf4=Vlanif100 `125.0.0.1/24`；Leaf2=Vlanif100 `126.0.0.1/24`（`/etc/hccn.conf` 里 `gateway_N=x.0.0.1`）。
- **NPU RoCE 平面是路由式的**：C10(125.0.0.70) → C13(126.0.0.100/101/107) `hccn_tool ping` **0% 丢包、0.07–0.17ms**。⇒ 跨网段 RoCE 可行，不必强行同网段配对。
- **UDP 基端口按节点/设备递增**（推翻"全网 4800/10000"的简化认知）：

| 节点 | dev0..dev7 基端口 |
|---|---|
| C13 | 10000–10007 |
| C10 | 10008–10015 |
| C2/C14/C15 | 10008–10015 |
| C3/C11 | 10016–10023 |
| C4/C8/C16 | 10024–10031 |

  即 `base_port = 10000 + 8×节点序号`（C1/C5/C7 例外为 10000，疑为其节点分组序号为 0）。这条直接影响 V4"端口取整/对齐别名"分析的口径。

### 12.4 服务器 NPU 口与交换机的绑定（MAC 实测，权威）

| 服务器 | NPU 口落点 |
|---|---|
| C10 (worker-10) | **Leaf4 400GE1/0/5–8 的 :1/:2**（4×400GE 分叉成 8 条 200GE，每节点 8 链路） |
| C13 (worker-13) | **Leaf2 400GE1/0/1–4 的 :1/:2** |

节点·leaf·端口块对应关系与 xlsx 表一致（C10=L4:P5–P8，C13=L4:P1–P4 的表列名与实际 leaf 编号需按 hostname 对齐）。

### 12.5 跨 OXC 完整数据路径（本次实测确认）

```
C10 NPU(125.0.0.7x) → Leaf4 400GE1/0/5–8:1/:2 ingress
                   → Leaf4 400GE1/0/25–32 egress       ↔ Spine2 400GE1/0/25–32
                   → Spine2 400GE1/0/9–16 egress        ↔（光层 OXC 交叉）↔ Spine3 400GE1/0/9–16 ingress
                   → Spine3 400GE1/0/25–32 egress       ↔ Leaf2 400GE1/0/25–32
                   → Leaf2 400GE1/0/1–4:1/:2 egress     → C13 NPU(126.0.0.10x)
```

- 每跳都是 **8 条并行 200GE 链路**；Leaf4/Leaf2 上行口 IP 形如 `11.27.37.1/30`（Leaf4→Spine2）、`11.28.45.1/30`（Leaf2→Spine3）；Spine2–Spine3 互联口为 `ip address unnumbered LoopBack0 (5.0.0.2 / 5.0.0.3)`。
- ⇒ **跨 spine 的两跳 = 必经 OXC 交叉**，这正是 DC-OXC 多 QP 方案要优化的那条路径。

### 12.6 跨节点 HCCL 任务（替代重启现网服务）

- 两台各 8 卡，共 **16 rank**；镜像统一用 `quay.io/ascend/vllm-ascend:DeepSeekV4-flash-0731`（CANN 9.0.1 / torch 2.10.0 / torch_npu 2.10.0.post2），确保 HCCL 版本一致。
- torchrun `--nnodes=2 --nproc_per_node=8`，rendezvous 走管理网 IP；数据面自动跑在 NPU RoCE 口（125/126 网段）。
- 结果：**HCCL 建立成功**，128MB allreduce **2.038 ms/轮** ⇒ 等效总线带宽 ≈ **988 Gbps**（90000 轮连续跑 183 s 无抖动）。
- 同一作业连跑两次，逐口字节量复现到 ±0.5MB（HCCL 分块确定性极强）。

### 12.7 数据面计数器证据（交换机侧，V1/V3/V7 的定量基础）

基线(post3)→结束(post4)，单次 60000 轮×128MB，全程约 148 s：

| 链路区段 | 总量 | 逐口 MB（8 口） | max/min | 命中链路 |
|---|---|---|---|---|
| Leaf4 NPU 口 ingress | 7.84 TB | 980321.2 / 980320.9 / 980323.4 / 980323.0 / 980324.8 / 980323.3 / 980323.1 / 980321.0 | 1.0000 | 8/8 |
| Leaf4 上行→Spine2 egress | 7.84 TB | 980321.5 … 980325.1 | 1.0000 | 8/8 |
| Spine2 Leaf4 侧 ingress | 7.84 TB | 与上行口一致（守恒） | 1.0000 | 8/8 |
| Spine2 OXC 侧 egress（9–16） | 7.84 TB | 980321.1 … 980324.7 | 1.0000 | 8/8 |
| Spine3 OXC 侧 ingress（9–16） | 7.84 TB | 与 Spine2 一致（守恒） | 1.0000 | 8/8 |
| Spine3 Leaf2 侧 egress | 7.84 TB | 980321.1 … 980325.0 | 1.0000 | 8/8 |
| Leaf2 上行 ingress | 7.84 TB | 同上 | 1.0000 | 8/8 |
| Leaf2 NPU 口 egress | 7.84 TB | 980321.0 … 980324.8 | 1.0000 | 8/8 |

结论：
1. **流量确实全程穿过 OXC 交叉**（Spine2↔Spine3 的 9–16 口增量与两端 leaf 完全守恒），这是此前 V 组缺的那块证据。
2. **8 条并行上行链路被均匀使用（CV≈0，max/min=1.0000）**，16 个 NPU 口也均分 —— 说明现网 HCCL 默认形态下是按 **rail（NPU↔上行口 1:1）** 铺流量，而非"少量流靠 ECMP 哈希撒开"。这条对 V1(V3/V7) 的解读很关键：**用单 QP 默认配置测不出"hash 吃不吃 sport"**，必须显式制造多 sport 才能区分 rail 均衡与 hash 均衡。
3. 证据文件：`.scratch/evidence/q_counters_post3.json` / `post4.json` / `mid3.json`、汇总 `.scratch/evidence/q_hccl_counter_analysis.json`；采集器 `.scratch/hccl_test/swcli.py`（按提示符同步，已修掉"输出串包"与登录告警 `[Y/N]` 两个坑）。

### 12.8 现场操作与恢复

- C13 服务停止前存档：`.scratch/c13_restore/c13_dsv41_inspect.json`（docker inspect 全量）、`c13_restore.json`（结构化启动定义）、`c13_docker_run.txt`（原 ps 命令行）。
- **坑**：直接重放 `ps` 拿到的命令行会丢引号（vllm 的 JSON 参数被 shell 拆散）⇒ 容器起来 30 s 就退出。正确做法是用 `docker inspect` 的 `Config.Cmd` 列表 + `shlex.quote` 重建。
- **已恢复**：容器 `dsv41`（原容器名已改回）、镜像 `vllm-ascend:v0.30.0rc2`、`/health = 200`、8×VLLMWorker、served model `DeepSeek-V4.1-Flash`，恢复耗时约 6.5 分钟（加载 37.91 GiB/卡 + Triton warmup 41 s + DSpark 捕获）。恢复脚本 `.scratch/restore_c13_v2.py`、状态 `.scratch/evidence/q_C13_restore_status.json`。

### 12.9 下一步（V 组剩余）

| 项 | 现在能做的事 | 前置 |
|---|---|---|
| V1 改 sport 是否改变出端口 | 已具备打流与逐口观测能力；需让 HCCL 读 `MultiQpSrcPort.cfg`（`HCCL_RDMA_QP_PORT_CONFIG_PATH`，libhccl 8.0.0 内含 `LoadMultiQpSrcPortFromFile`），对比"默认 rail 均匀"与"指定多 sport 后"的出端口分布差异 | C10+C13 再次停服窗口（约 10 分钟） |
| V3 多 sport 分布均匀度 | 同上，取连续 sport 段做命中统计 | 同上 |
| V4 端口取整/对齐别名 | 基线端口已确认是 **10000+8k** 分段，不是文档假设的 4800 段 ⇒ 对齐块要按 100xx 重算 | 离线可先算 |
| V2 哈希字段矩阵 | 需变化 sip/dip/sport/dport/IPv6 flow_label；交换机侧只能观测"出端口集合"，建议配合 OXC/交换机 ACL 计数或 NPU 侧抓包 | 需额外工具授权 |

