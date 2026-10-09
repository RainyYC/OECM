// ============================================================================
// plugin-loader — 热插拔 + 能力注册表（§6.1 / §6.3）
//
// 核心五项中的第 1、2 项：
//   1. SPI 类型与能力注册表（接口定义在 plugin-api，注册表与裁决在本模块）
//   2. 插件生命周期与版本校验（加载/卸载/重载、依赖拓扑排序、不兼容拒绝）
//
// 热插拔机制（§6.3）：
//   每插件独立 URLClassLoader(parent-first) + WatchService 监听 plugins/ 增/删/改
//   → load/unload/reload；ServiceLoader 发现（插件 jar 内 META-INF/services）。
//
// 卸载时序（§6.3 定稿）：onStop → 取消该插件任务/关闭其经核心申请的资源
//                        → onUnload → 关 URLClassLoader
// ============================================================================
plugins { alias(libs.plugins.kotlin.jvm) }

dependencies {
    api(project(":plugin-api"))
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
