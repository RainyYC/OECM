// ============================================================================
// plugin-checkitem — 检查项插件（可热插拔）
//
// ⚠️ 本模块刻意做成**独立发布物**的形态：构建产物是一个带
//    META-INF/services/com.oecm.plugin.Plugin 声明的 jar，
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
    archiveBaseName.set("oecm-plugin-checkitem")
    manifest {
        attributes(
            "Implementation-Title" to "OECM checkitem plugin",
            "Implementation-Version" to project.version,
        )
    }
}

// ============================================================================
// 每个检查项一个插件 jar（本次新增 #1 / #2 / #10 的打包）
//
// 【为什么不能只打一个 jar】
//   plugin-loader 的裁决规则是「**一个 jar 一个插件**」：
//   jar 里若发现多个 Plugin 实现且无清单指定 id，会被判 DISABLED（"无法裁决应当加载哪一个"）。
//   而有清单时它按清单 id 过滤实例——也就是说：**一个 jar 只能声明一个插件 id**。
//   于是"12 项检查引擎"的正确打包形态是"每项一个 jar，各带自己的清单与 SPI 声明"，
//   这也是加载器错误信息里给的建议（"若确需多插件，请各打成独立 jar"）。
//
// 【主 jar 不变】
//   `oecm-plugin-checkitem-<version>.jar` 仍是检查项 3（id=plugin-checkitem），
//   清单与 SPI 声明一字未改——app 侧的集成测试按名字找它，行为不受影响。
//
// 【资源从哪来】
//   每个插件的清单/SPI 声明放在 `src/plugin-jars/<slug>/META-INF/...`，
//   **不在** `src/main/resources` 里（否则它们会一起被打进主 jar，出现"一个 jar 里三份清单"
//   这种自己制造歧义的形态）。`CheckItemPluginWiringTest` 会读回这些文件与代码里的
//   描述符逐个比对——清单与描述符不一致的失败形态是"装配计划与实际不符"，最难查。
//
// 【输出目录】
//   额外 jar 落在 `build/plugin-jars/`，**不**与主 jar 混在 build/libs/：
//   app 侧的集成测试会扫描 build/libs 取"第一个 jar"，混入会让它取到不确定的产物。
// ============================================================================
data class ExtraPluginJar(val slug: String, val taskName: String, val baseName: String)

val extraPluginJars = listOf(
    // ---- 组件级（检查项 1 / 2 / 10）----
    ExtraPluginJar("board-config", "boardConfigPluginJar", "oecm-plugin-checkitem-board-config"),
    ExtraPluginJar("board-status", "boardStatusPluginJar", "oecm-plugin-checkitem-board-status"),
    ExtraPluginJar("port-fault-led", "portFaultLedPluginJar", "oecm-plugin-checkitem-port-fault-led"),
    // ---- 光口级（检查项 4 / 5 / 6 / 11）----
    ExtraPluginJar("output-power", "outputPowerPluginJar", "oecm-plugin-checkitem-output-power"),
    ExtraPluginJar("source-output-power", "sourceOutputPowerPluginJar", "oecm-plugin-checkitem-source-output-power"),
    ExtraPluginJar("laser-bias-current", "laserBiasPluginJar", "oecm-plugin-checkitem-laser-bias-current"),
    ExtraPluginJar("port-usage", "portUsagePluginJar", "oecm-plugin-checkitem-port-usage"),
    // ---- 设备级（检查项 7 当前告警）----
    // ⚠️ 黑名单来自公司清单、**从未在真机上核对过**（§11 B1）：本项因此把黑名单做成配置，
    //    并对"清单外的告警"判 PASS（产品口径：大部分告警可忽略）。
    ExtraPluginJar("alarm", "alarmPluginJar", "oecm-plugin-checkitem-alarm"),
    // ---- 哨兵两件套（检查项 8 下发结果 / 检查项 9 逐口状态）----
    // ⚠️ #8 在 t21 之后**不再自己下发**：它读的是巡检前置那次下发的结果（`CheckContext.sentry`）。
    //    与 #9 同构（同一份判据输入），但仍各打一个 jar：一个 jar 只能声明一个插件 id。
    ExtraPluginJar("sentry-start", "sentryStartPluginJar", "oecm-plugin-checkitem-sentry-start"),
    ExtraPluginJar("sentry-state", "sentryStatePluginJar", "oecm-plugin-checkitem-sentry-state"),
)

val extraJarTasks = extraPluginJars.map { spec ->
    tasks.register<Jar>(spec.taskName) {
        group = "build"
        description = "打包检查项插件 jar：${spec.slug}"
        archiveBaseName.set(spec.baseName)
        archiveVersion.set(project.version.toString())
        destinationDirectory.set(layout.buildDirectory.dir("plugin-jars"))
        // 类照常全量打进每个 jar（同一份代码），但 META-INF 换成该插件自己的清单与 SPI 声明：
        // 这是"一个 jar 一个插件"的关键——其余实现类只是同模块的代码，不参与本 jar 的声明。
        from(sourceSets.main.get().output) {
            exclude("META-INF/oecm-plugin.properties")
            exclude("META-INF/services/com.oecm.plugin.Plugin")
        }
        from(layout.projectDirectory.dir("src/plugin-jars/${spec.slug}"))
    }
}

tasks.register("pluginJars") {
    group = "build"
    description = "打包全部检查项插件 jar（主 jar + 各单项 jar，投放 plugins/ 用）"
    dependsOn(tasks.named("jar"))
    dependsOn(extraJarTasks)
}
