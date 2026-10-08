// ============================================================================
// plugin-api — 唯一 SPI + 能力接口（§6.2 / §6.3）
// P1 只落类型声明，无实现。§13.2 的 CrossLink 被 CrossService 引用，
// 纯类型先落定可避免 P4 返工。
// ============================================================================
plugins { alias(libs.plugins.kotlin.jvm) }

dependencies {
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
