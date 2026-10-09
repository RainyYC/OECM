// ============================================================================
// plugin-checkitem — 检查项插件（可热插拔）
//
// ⚠️ 本模块刻意做成**独立发布物**的形态：构建产物是一个带
//    META-INF/services/com.nmlite.plugin.Plugin 声明的 jar，
//    由核心的 plugin-loader 在运行时装载——用于验证 §6.3 的热插拔链路
//    真的能把一个"外部插件"插进来跑。
//
//    生产形态下插件在独立仓/独立发布（§6.1）；此处作为本仓子项目，
//    仅为让"构建 → 投放 plugins/ → 热装载 → 跑出报告"这条链路可端到端复现。
//
// ⚠️ 只依赖 plugin-api（§6.2：插件只应依赖稳定 SPI 这一小块）。
//    不得依赖 plugin-loader / host / session / southbound 的实现。
// ============================================================================
plugins { alias(libs.plugins.kotlin.jvm) }

dependencies {
    // 编译期需要 SPI；运行期由核心提供（故 compileOnly 语义更准确，
    // 但为便于单测直接实例化，这里用 implementation 并保证不与核心冲突）。
    implementation(project(":plugin-api"))
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

// 产出一个可直接投放到 plugins/ 目录的 jar
tasks.named<Jar>("jar") {
    archiveBaseName.set("nmlite-plugin-checkitem")
    manifest {
        attributes(
            "Implementation-Title" to "NMLite checkitem plugin",
            "Implementation-Version" to project.version,
        )
    }
}
