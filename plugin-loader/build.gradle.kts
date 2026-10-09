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
    // api 而非 implementation 的既有选择由 task-4 决定，本任务不动。
    api(project(":plugin-api"))
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)

    // ⚠️ 只加测试依赖，不动 main 的 dependencies（与 task-4 的写范围严格区分）。
    //    当前【不需要】任何新增测试依赖：
    //    假插件是 Java 源码，由测试运行时用 JDK 自带的 javax.tools.JavaCompiler
    //    编译（见 test/kotlin/.../JavaPluginPackager.kt），零联网、零下载。
    //    这条注释是刻意的——下一个人看到这块空着时，应当先看到"为什么空着"，
    //    而不是下意识补一个 kotlin-compiler-embeddable 进来。
}

// ============================================================================
// 假插件源码目录（task-7 的载体，供本模块的热插拔测试使用）
//
// ⚠️ 为什么放在 `src/test/resources/fake-plugins/`，而不是 `src/test/fake-plugins/`
//    并自己声明一个 resources.srcDir：
//
//    试过后者，结果是把每个插件目录【平铺】到了资源根（`build/resources/test/`
//    下直接就是 fake-broken-class/、fake-provider/ …，而不是 fake-plugins/ 下的子树），
//    于是打包器按 `/fake-plugins` 定位源码根必然落空。
//    要修就得再补一层目录或改定位逻辑——都是为了让一个本不必要的自定义配置成立。
//
//    `src/test/resources/fake-plugins/` 是 Gradle 的默认布局，
//    资源路径天然就是 `/fake-plugins`，零配置、零歧义。
//
// ⚠️ 放在 resources 下的 .java 文件【不会】被编译（test 源集只收 src/test/java
//    与 src/test/kotlin），这正是需要的：fake-broken-class 是刻意编译失败的，
//    若它被当测试源码编译，整个模块的测试编译会直接崩，且报错指向
//    「测试代码有语法错误」——与真实原因（载体被误当源码）完全无关。
//    这一点已被实测确认：compileTestJava 报 NO-SOURCE。
//
// ⚠️ 用 resources 而不是 java srcDir 的第二个理由：
//    打包器需要读 .java 的【源文本】（它用 javac 在运行时编译），
//    resources 会原样复制文本文件，正是所需；java srcDir 只产出 .class，
//    源文本在运行时不可得。
// ============================================================================
// ============================================================================
// ⚠️ Gradle 的 test 任务在「测试代码未变 / 输入未变」时会被判为 UP-TO-DATE，
//    测试【根本不再执行】，于是用上一次的结果「通过」。
//    这与 P1 期间 ConfigComplianceTest 踩到的坑同类（见 DOC-EXCHANGE R6 二）。
//
//    假插件源码位于 src/test/resources/fake-plugins，Gradle 已把它当作测试资源追踪，
//    改动会触发重跑。这里再显式声明一次输入，把「改了假插件就必须重跑」
//    变成显式契约而不是依赖默认行为：默认行为依赖 sourceSets 的配置，
//    而那个配置是最容易被后续改动无意破坏的东西。
// ============================================================================
tasks.withType<Test>().configureEach {
    inputs.dir(layout.projectDirectory.dir("src/test/resources/fake-plugins"))
        .withPropertyName("fakePlugins")
        .withPathSensitivity(org.gradle.api.tasks.PathSensitivity.RELATIVE)
}

// ============================================================================
// 与 loaderTest（p2-loader 分支的互补夹具）的关系 —— 结论与依据见 HANDOFF §9
//
// 决定：**保持两套 source set，不合并**（理由见 HANDOFF §9.2）。
//   - `src/test/`（本分支，task-7）：14 个预置假插件 jar 的 catalog + 载体自检，
//     刻意【不】依赖 plugin-loader 的实现，故也【不】做 associateWith(main)。
//   - `src/loaderTest/`（p2-loader 分支，task-4）：就地编译、专测加载器不变量的
//     夹具，需要 `associateWith(main)` 才看得见 main 里的 internal（资源回收断言）。
//
// ⚠️ 两套 source set 带来一个副作用：`./gradlew build` 默认只跑 `test`，
//    合并后 loaderTest 若不进 check，「构建绿」就覆盖不到加载器那 40 条——
//    这正是 loader HANDOFF §2.1/§6.2 自己标注的证据缺口（它也说"统一入口只需一行"）。
//
//    故这里在【loaderTest 任务存在时】把它挂进 check：
//      - 本分支（尚无常量）→ findByName 返回 null，这三行是惰性的，不改变任何行为；
//      - 合并后 → 一条 `./gradlew :plugin-loader:check` 同时覆盖两套夹具，
//        "构建绿≠全绿"这个缺口自动关闭。
//    若 loader 侧认为它仍应保持"显式跑"（其原意是避免两方失败互相混淆），
//    删掉下面的 tasks.named("check") 块即可，两套夹具的共存不受影响。
//    ⚠️ 用 findByName 而不是直接 dependsOn("loaderTest")：后者会在未合并时
//       让整个模块的构建因"未知任务"而失败，这正是必须避免的。
// ============================================================================
tasks.named("check") {
    tasks.findByName("loaderTest")?.let { dependsOn(it) }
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
