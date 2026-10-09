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

// ============================================================================
// loaderTest —— 加载器自检测试（task-4 作者自己的测试）
//
// ⚠️⚠️ 【为什么另起一个 source set，而不是直接用 src/test】
//
//  P2 的写范围把 plugin-loader 切成了两半：
//    - task-4（本人）：src/main/**   —— 加载器实现
//    - task-7（成员 fakeplugins）：src/test/** —— 假插件夹具
//  两方**不得越界**（Lead 两次提醒过）。但 task-4 的验收里有一条硬性要求：
//  "断言要变异验证——改坏实现，确认对应断言真的会红"。这条必须由**能跑通加载器
//  的测试**来支撑，不能等 task-7 落地后再回头补——那时实现已冻结，
//  "红不红"的证据链就断了。
//
//  故本目录是**独立 source set**，与 fakeplugins 的 src/test 完全不相交：
//    - 不违反任何一方的写范围（build.gradle.kts 本身就在 task-4 的范围内）；
//    - 职责互补：task-7 提供"预置 jar 形态"的通用夹具；本目录提供
//      "就地编译、专测加载器不变量（尤其卸载不变量与资源回收）"的夹具；
//    - 若 Lead 判定应当合并，删除本节是纯机械操作（删 build 片段 + 删目录）。
//
// ⚠️ 【internal 可见性】：loaderTest 需要直接观察 main 里的 internal 类型
//  （资源登记计数、探查结果）。走公开 API 测不到"资源真的被回收了"，
//  而那恰是本模块最需要钉死的一条。故用 associateWith(main) 建立
//  Kotlin 的"关联编译"关系——internal 在关联编译内可见。
// ============================================================================
val loaderTest: SourceSet = sourceSets.create("loaderTest") {
    kotlin.srcDir("src/loaderTest/kotlin")
    resources.srcDir("src/loaderTest/resources")
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().output
}

configurations[loaderTest.implementationConfigurationName]
    .extendsFrom(configurations.testImplementation.get())
configurations[loaderTest.runtimeOnlyConfigurationName]
    .extendsFrom(configurations.testRuntimeOnly.get())

dependencies {
    add(loaderTest.implementationConfigurationName, platform(libs.junit.bom))
    add(loaderTest.implementationConfigurationName, libs.junit.jupiter)
}

kotlin.target.compilations.getByName("loaderTest").associateWith(
    kotlin.target.compilations.getByName("main"),
)

val loaderTestTask = tasks.register<Test>("loaderTest") {
    description = "加载器自检测试（task-4：装卸重载 / 拓扑 / 版本拒绝 / 坏 jar / " +
        "卸载不变量 / 受管资源回收）"
    group = "verification"
    testClassesDirs = loaderTest.output.classesDirs
    classpath = loaderTest.runtimeClasspath
    useJUnitPlatform()
}

// ⚠️ 与常规 test 任务的关系：**不**把它挂进 check。
//    理由：task-7 的 src/test 由 fakeplugins 负责，本 source set 由 task-4 负责，
//    两者若有重名测试类或互相依赖，挂进 check 会让一方的失败看起来像另一方的。
//    需要时显式跑 ./gradlew :plugin-loader:loaderTest。
//    （若 Lead 要求统一入口，把 check 改成 dependsOn(loaderTestTask) 即可。）
tasks.named("check") { dependsOn(tasks.named("test")) }
