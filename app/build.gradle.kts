import org.gradle.jvm.application.tasks.CreateStartScripts

// ============================================================================
// app — 启动层（§6.1 / §5.2）
//
// 把核心五项（plugin-api / plugin-loader / host / session / southbound）装配成
// 一个可运行进程：读配置 → 起插件加载器 → 监听 plugins/ → 暴露最简命令入口。
//
// ⚠️ 定位说明：本模块**不做业务**。它只负责"把东西接起来并启动"。
//    任何判据、任何设备域语义都不应写在这里——那是插件与检查引擎的事。
// ============================================================================
plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

dependencies {
    implementation(project(":plugin-api"))
    implementation(project(":plugin-loader"))
    implementation(project(":host"))
    implementation(project(":session"))
    implementation(project(":southbound"))
    implementation(project(":southbound-model"))
    // 演示模式：无设备时在进程内起一个 mock 设备，跑真实传输层
    implementation(project(":mock-device"))
    implementation(libs.kotlinx.coroutines.core)

    // ⚠️ 显式声明 slf4j-api：上面那个"无操作绑定"（src/main/kotlin/org/slf4j/impl/StaticLoggerBinder.kt）
    //    需要编译期类型。mock-device 也依赖它，但那是 `implementation`（模块隔离）——
    //    app 的**编译期**类路径拿不到，只有运行期拿得到。显式声明才对得上"我确实引用了它的类型"。
    //
    // ⚠️ 为什么不用 slf4j-nop：本机构建走 --offline，而离线缓存里**没有**任何 binding artifact
    //    （只有 slf4j-api）。加一个缓存里没有的依赖 = 构建失败 + 需要联网。
    implementation(libs.slf4j.api)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

application {
    mainClass.set("com.nmlite.app.MainKt")
}

// ============================================================================
// ★ 生产分发包【排除】mock-device
// ============================================================================
// 为什么必须排除：
//   mock-device 是一个**能模拟 NETCONF 设备并响应任意脚本的服务端**。它依赖是
//   `implementation`，于是会连人带 jar 进 lib/。放在生产部署里不合适——
//   不只是 76K 体积问题，而是"生产包里含一个可以冒充设备的东西"。
//
// ⚠️ 只排除【分发内容】是不够的：Gradle 生成的启动脚本（bin/app）会把
//    runtimeClasspath 里每个 jar 显式写进 CLASSPATH。若只排除 lib/ 而不动脚本，
//    脚本就会引用一个不存在的 jar（JVM 会忽略该条，不致命，但属于自相矛盾的产物）。
//    故两处都要处理，保持产物自洽。
//
// ⚠️ 为什么不用别的办法：
//   - 把它降为 testImplementation：不行，demo 是 :app:run 的运行期路径。
//   - 拆成独立的 demo 分发：更干净，但改动面大；本项先取"一行 Gradle 配置"的最小代价。
//   - 用 configurations 过滤 runtimeClasspath：会同时打断 :app:run 的 demo（那是开发路径，
//     必须继续可用）。
//
// 于是结论：**开发路径（:app:run --args="demo"）不受影响，生产分发包不含模拟设备。**
tasks.named<CreateStartScripts>("startScripts") {
    // ⚠️ classpath 在 CreateStartScripts 上是可空的（FileCollection?），故用安全调用。
    classpath = classpath?.filter { !it.name.startsWith("mock-device-") }
}

distributions {
    main {
        contents {
            exclude("**/mock-device-*.jar")
        }
    }
}
