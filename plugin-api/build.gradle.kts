// ============================================================================
// plugin-api — 唯一 SPI + 能力接口（§6.2 / §6.3）
//
// 【依赖方向（P2 定稿，必须遵守）】
//
//     southbound-model  ←  plugin-api  ←  southbound
//            ↑                  ↑
//            └── plugin-loader / host / session（核心实现）
//
//  - plugin-api 依赖 southbound-model：SPI 需要 DeviceRef（不透明设备引用）
//    与 DeviceSnapshot（检查项拿到的一次巡检快照，§15）。
//  - **plugin-api 不得依赖 southbound**：SPI 是契约，实现模块依赖契约，
//    绝不能反过来。Rpc / Reply 因此从 southbound 移入 plugin-api（见 Spi.kt 说明）。
//  - 插件只应依赖 plugin-api 这一小块（§6.2：SPI 升级意味着所有已装插件过期，
//    故插件必须依赖稳定 SPI，务实的做法就是只依赖这一小块）。
// ============================================================================
plugins { alias(libs.plugins.kotlin.jvm) }

dependencies {
    // api 而非 implementation：插件要能直接看到 DeviceRef / DeviceSnapshot /
    // CrossLink 等类型来编写自己的实现，故必须传递暴露。
    api(project(":southbound-model"))

    implementation(libs.kotlinx.coroutines.core)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
