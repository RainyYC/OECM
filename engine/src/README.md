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
