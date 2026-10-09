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
    // 由启动层成员填入实际主类；先占位以便 :app:run 有明确目标
    mainClass.set("com.nmlite.app.MainKt")
}
