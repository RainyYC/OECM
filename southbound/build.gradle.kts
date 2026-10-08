// ============================================================================
// southbound — NETCONF 传输抽象 + 解析器（P1 主体）
//
// XML 解析走 JDK 自带 DOM/SAX，【不引第三方 XML 库】。理由：
//   NETCONF 回复的命名空间处理是本阶段核心难点（§3 的 4 个华为模块 + OpenConfig 族
//   混在同一棵树，且同名叶在不同 ns 下语义不同），自控解析树比事后调库更可靠，
//   同时少一个联网依赖。
// ============================================================================
plugins { alias(libs.plugins.kotlin.jvm) }

dependencies {
    api(project(":southbound-model"))
    implementation(project(":plugin-api"))
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
