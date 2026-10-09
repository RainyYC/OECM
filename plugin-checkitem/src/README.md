# plugin-checkitem — 检查项插件

一个真实的 `CheckItem` 实现，构建产物为可热插拔的 jar。

- SPI 声明：`src/main/resources/META-INF/services/com.nmlite.plugin.Plugin`
- 产物：`nmlite-plugin-checkitem-<version>.jar`
- 投放：拷入核心的 `plugins/` 目录，由 plugin-loader 热装载

只依赖 `plugin-api`（§6.2）。
