# engine — 检查引擎

**只做编排**：取一份设备快照 → 逐个跑检查项 → 聚合成巡检报告。

- 冻结接缝：`CheckEngine.kt`（`SnapshotLoader` / `CheckRun` / `InspectionReport` / `CheckEngine`）
- 真实快照实现：`NetconfSnapshotLoader`（待实现，用传输层 + 解析器）
- **不含任何判据**：阈值只在检查项插件里（§15 红线 4）

## 为什么单独一个模块

§6.1 的模块表里没有 `engine`，这是一处**已知偏离**（已报 DOC-EXCHANGE）：

- §11 把"12 项检查引擎"列为 P3 交付物，它是有实质内容的组件，不是胶水
- 它需要 `southbound`（取快照），而 `host` 不依赖 `southbound`
- 放进 `app` 会破坏 app "只装配、不含业务"的定位
- 放进 `host` 会让 host 同时获得 `southbound` 与 `plugin-loader` 两条新依赖边

## 取数：四个数据源（第 4 个是 later 补的）

| # | RPC 过滤 | 命名空间 | 用途 |
|---|---|---|---|
| 1 | `<components/>` | `http://openconfig.net/yang/platform` | 组件 / 光口 / 功率 / 阈值 |
| 2 | `<links/>` | `urn:huawei:params:xml:ns:yang:oxc-cross` | **交叉感知的唯一数据源** |
| 3 | `<topologies/>` | `urn:huawei:params:xml:ns:yang:oxc-topology` | **已布纤端口的唯一数据源** |
| 4 | `<alarms/>` | `http://openconfig.net/yang/system` | 告警 |

⚠️ **禁止逐口 RPC**（§2 / §4.8）：284 口逐口过滤外推 P95 **640s**，且压满设备 RPC 队列。
一次巡检**只允许**这四个数据源各一次全量取数；"条数固定、不随端口数增长"由
engine 与 app 各自的计数断言钉住（改数字时不得削弱这一半）。

⚠️ **第 4 个数据源为什么必须补**（内网真机只读核查）：现场 `links` = 0 而 `topologies` = 126，
且带光 130 口里的 126 个业务口与拓扑 126 口**完全重合** —— 即"**已布纤、未开通**"。
只从 links 推"空闲"会让交叉口全部被当成空闲口，检查项 3 因此产生 **126 条误报**。
带光（光纤已插且远端有光）与交叉（矩阵内导通）是**两个独立事实**，缺一不可。

⚠️ **取不到就拒绝产出**：任一步失败都抛 `SnapshotUnavailableException`（links 步是专用子类
`CrossLinksUnavailableException`）。把 topologies 降级成空表会让检查层拿到
"这个口没有任何拓扑登记"这个**看起来是事实**的输入 —— 126 条误报会原样重现（方向相反）。
边界：**RPC 成功但没有容器** = "设备没有该数据"（不是"取不到"），故不抛。

### 已知缺口 / 待验（不在本模块内，另行处置）

1. **真机第 4 次 RPC 的成本是 [待验]**：§4.8 的 4.6s / 652KB 只覆盖第 1 次 RPC。
   mock 上的量测（50 口 + 50 条拓扑，回环 SSH）仅供参考、**不得外推真机**：
   components 44ms / links 6ms / **topologies 16ms**（11571 B）/ alarms 4ms，整轮 320ms
   （含首次 SSH 建连）。内网复测后请把数值与响应体积补进 §1.4。
2. ~~**app 的 demo/check-run 演示路径尚未接第 4 对样本**~~ —— **已接（t30）**：
   `SampleSet` / `DemoCommand.sampleScript(SampleSet)` 现在读**四**对样本（含 `topologies`），
   样本就在 `mock-device` 侧（`src/main/resources/scenarios/sample/` 的
   `rpc-get-topologies.xml` / `reply-get-topologies.xml`，`SampleSet.DEFAULT_DIR = "/scenarios/sample"`）。
   依据：`app` 的 `DemoPipelineTest` 的那条「样本集有**四**对（含 topologies）」用例
   （`fun sample set covers four data sources`）—— 它断言四对请求/回复**都非空**
   （缺失即 `error`，不是降级）、请求各自打的是自己的数据根，
   且 `sampleScript` **同时**给出子树名与原文两种键。
   ⇒ 原缺口（"topologies 那次 RPC 落到 mock 默认回复 `<ok/>` ⇒ 引擎按『设备没有拓扑登记』处理"）
     **不再存在**；真机路径本来就取设备、不受影响。
