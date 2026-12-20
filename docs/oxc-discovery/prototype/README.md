# OXC 组级连纤发现：抽象模型原型

这是一个**算法抽象模型**，不是 NETCONF mock，也不模拟自环五元组。  
目的：先验证「2 个 OXC 口一组、对应同一 spine 上 1/2 个子口」的场景下，组码算法能否完整恢复所有仍可检的组和子口。

## 模型假设

- 4 台 OXC、1024 个 OXC 口，按 2 元组分成 512 个潜在组；
- 每组 2 个 OXC 口，对应同一台 spine 上的 1 或 2 个子口；
- 自环是逻辑原语：激活组内两个 OXC 口，对应子口 up；
- 端口/链路可随机失效；失效端口永不 up；
- 只看子口 up/down，不建模 LLDP、时延、NETCONF；
- 目标：输出仍有至少一条有效链路的组和子口；全 0 组跳过；
- 不要求恢复组内端口级 1:1 配对。

## 算法

给每个候选组分配唯一非零 \(T\) 位码：

\[
T = \lceil \log_2(G+1) \rceil
\]

- 512 个潜在组 → 10 轮；
- 已缩到 256 个候选组 → 9 轮。

第 \(t\) 轮激活码字第 \(t\) 位为 1 的所有组（组内两个 OXC 口同时自环），读取每个 spine 子口的 up/down。  
每个可检子口的 T 位签名应等于所属组码；离线反查即可恢复组和子口集合。

## 运行

```bash
# 单个 demo
python3 group_discovery_model.py --demo --groups 512 --fail 0.1 --fail-link 0.05

# 512 组 × 50 seeds × 10% 端口失效 + 5% 链路失效
python3 group_discovery_model.py --groups 512 --seeds 50 --fail 0.1 --fail-link 0.05

# 256 组 → 9 轮
python3 group_discovery_model.py --groups 256 --seeds 50 --fail 0.1 --fail-link 0.05
```

## 已跑结果

```text
groups=512 T=10 seeds=50 fail_port=0.1 fail_link=0.05
all_detectable_recovered=50/50
false_pos_total=0
missing_subports_total=0
```

```text
groups=256 T=9 seeds=50 fail_port=0.1 fail_link=0.05
all_detectable_recovered=50/50
false_pos_total=0
missing_subports_total=0
```

```text
groups=512 T=10 seeds=20 fail_port=0.2 fail_link=0.1
all_detectable_recovered=20/20
false_pos_total=0
missing_subports_total=0
```

## 这个模型证明了什么

- 在「组码 + 子口唯一归组 + 静态失效」模型下，组码能覆盖所有仍可检的组和子口；
- 失效端口不会造成误检，只造成对应的子口不可检；
- 轮数由候选组数决定，不受失效数量影响；
- 512 组需要 10 轮，256 组需要 9 轮。

## 这个模型没有证明什么

- 真实 NETCONF 下发、自环五元组、candidate/commit；
- LLDP 时延、TTL、端口 up 的 2.5–3.2 s、首次邻居 17.5 s；
- 组划分是否真的稳定为 `(155.p,156.p)` / `(157.p,158.p)`；
- 端口级 2 对 2 的配对；
- 动态/间歇故障；
- 生产环境的批量交叉原子性和错误回滚。

这些留给后续内网 AI / 真机 mock 细化。

---

## 1:1 方案对照模拟器

`scheme_simulator.py` 用同一张随机 1:1 映射、同一组失效端口，对比：

- **LLDP 边方案**：`b+1` 轮（b=0 为 2 轮）的圈 + 随机完美匹配，假设有一个已知健康锚点；
- **up/down 码方案**：`ceil(log2(N+1))` 轮；
- **混合**：`min(LLDP 轮数, 码轮数)`。

运行：

```bash
python3 scheme_simulator.py --n 1024 --seeds 20 --max-b 12
```

N=1024、20 个 seed 的结果：

```text
n=1024 code_rounds=11
  b  lldp_r  lldp_ok  good_edge  code_r  code_ok  hybrid_r
  0       2   20/20     20/20        11   20/20          2
  1       2   20/20     20/20        11   20/20          2
  2       3   20/20     20/20        11   20/20          3
  3       4   20/20     20/20        11   20/20          4
  4       5   20/20     20/20        11   20/20          5
  5       6   20/20     20/20        11   20/20          6
  6       7   20/20     20/20        11   20/20          7
  7       8   20/20     20/20        11   20/20          8
  8       9   20/20     20/20        11   20/20          9
  9      10   20/20     20/20        11   20/20         10
 10      11   20/20     20/20        11   20/20         11
 11      12   20/20     20/20        11   20/20         11
 12      13   20/20     20/20        11   20/20         11
```

结论：

- 在这个模型里，LLDP 方案从 b=0 的 2 轮增长到 b=12 的 13 轮；
- 码方案始终 11 轮；
- 混合在 b≥10 时被截断在 11 轮；
- `good_edge` 全部 20/20，说明最小度条件生效；
- 所有 seed 都成功恢复健康口（在“有已知健康锚点”的假设下）。

注意：这个模拟器没有模拟真实 NETCONF、LLDP 时延、自环五元组、组划分发现；它验证的是轮数/可检性，不是协议实现。
