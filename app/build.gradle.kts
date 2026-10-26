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
    // check run：检查引擎（装配层按 §2 建 12 项计划并跑巡检）
    // ⚠️ 只为在装配层建计划与调 inspect()；判据/阈值一律来自 §14 配置，不写在这里。
    implementation(project(":engine"))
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
    mainClass.set("com.oecm.app.MainKt")
}

// ============================================================================
// ★ 测试期：把 plugin-checkitem 的 jar 路径交给测试
// ============================================================================
// 为什么需要它：`check run` 的验收要求"有插件提供的检查项要用**真实例**"
//   ——即真的经过 loader 装载、ServiceLoader 发现、拿到 CheckItem。
//   若测试自己 new 一个 CheckItem 就算过，那测的是"我写的装配代码"，
//   而不是"插件真的能被发现并跑起来"。
//
// ⚠️ 用**系统属性**下发绝对路径，而不是让测试向上找目录：
//    Gradle 执行测试时的工作目录是模块目录（app/），向上查找可能撞到仓库之外
//    的同名文件，从而静默校验了错误的对象（同 southbound 的 specDoc 做法）。
// ⚠️ 依赖 jar 任务：没有这条，首次跑测试时 jar 不存在 →
//    测试只能"跳过"，而跳过会让"插件真被装载"这条证据消失。
// ============================================================================
// ⚠️ 用**任务路径字符串** dependsOn，而不是 `project(":plugin-checkitem").tasks.named("jar")`：
//    后者在配置期就要拿到另一个项目的任务模型，而此刻它可能还没被配置（实测炸过：
//    "Task with name 'jar' not found in project ':plugin-checkitem'"）。
//    路径字符串在**执行期**解析，跨项目配置顺序不再是问题。
// ⚠️ 同样地，jar 路径不通过另一个项目的模型拿，而是按约定的相对路径拼：
//    models 之间的交叉引用越少，构建脚本越不容易在某个顺序下炸。
// ============================================================================
// ★★ :app:test 的**真实输入**（t59：Gradle 原本不知道，于是给出过假绿）
//
// 【缺陷是什么】本模块的测试里有**三张扫描网**读的是"仓库里的**非 Kotlin**文件"：
//   · `StatusConsumerNetTest` 的 N2/N3 读 `tools/dsh-spike-plugin/src/client.js`
//     （断言面板的 `STATUS_STYLE` 覆盖 `CheckStatus.entries` 每一个、跳过族合计不漏）；
//   · `MarkerWhitelistScanTest` / `StatusConsumerNetTest`(N5/N6) / `PropertiesPathLintTest`
//     走 `TrackedSources`：`git ls-files` 列出**本仓库跟踪的**文件，再**读它们的内容**判断。
// ⇒ 而 Gradle 只把这些 `.kt` 与 classpath 当输入 ⇒ **只改 JS（不动 Kotlin）** 时：
//     `./gradlew :app:test` ⇒ **UP-TO-DATE / FROM-CACHE，BUILD SUCCESSFUL** ⇒ ★ 假绿：
//     网在"只改 JS"这个**正是它要防**的场景下不会跑。
//     （实测：把 `SKIPPED_UNUSED` 的 `STATUS_STYLE` 键改名 ⇒ 不带 `--rerun-tasks` 时
//       `:app:test` UP-TO-DATE 且绿；带 `--rerun-tasks` 才红。CI 上更隐蔽：构建缓存会把
//       上一次的 PASS 直接还回来 —— "同一个提交、JS 变了而 Kotlin 没变"。）
//
// 【为什么声明"跟踪清单"而不是几条路径】
//   那三张网读的是**跟踪清单里的每一个文件**，所以**正确的输入集就是跟踪清单本身**：
//   声明少了（只写 client.js）等于没修 —— 改别的 JS / 改一个 `.kt` 让 N6 的消费者清单
//   变化时，网照样不会跑。而且这份声明**不复制"哪些文件被读"的规则**（规则若写两份必然分叉）。
//   ⚠️ 不用 `inputs.dir("tools")`：目录级输入会把 `node_modules`、构建产物一起卷进来，
//      于是"无关改动触发重跑"，增量能力被废掉。
//   ⚠️ 也不要求 git 之外的依赖：`git ls-files` 与测试用的 `TrackedSources` 是**同一个机制**
//      （测试在 git 不可用时是**大声失败**，不是静默退化 —— 见 TrackedSources 的文件头）。
// ============================================================================
val repoRootDir = rootProject.layout.projectDirectory
val panelClientJs = repoRootDir.file("tools/dsh-spike-plugin/src/client.js")
val trackedSources = providers.exec {
    commandLine("git", "-C", repoRootDir.asFile.absolutePath, "ls-files", "-z")
}.standardOutput.asText.map { text ->
    text.split('\u0000').filter { it.isNotEmpty() }.map { repoRootDir.file(it) }
}
val checkItemMainJar = repoRootDir.file("plugin-checkitem/build/libs/oecm-plugin-checkitem-0.1.0-P1.jar")
val checkItemExtraJars = repoRootDir.dir("plugin-checkitem/build/plugin-jars")

tasks.withType<Test>().configureEach {
    // 九个检查项插件 jar：主 jar（#3）+ 每项一个的额外 jar（#1/#2/#4/#5/#6/#9/#10/#11）。
    // ⚠️ 「每项一个 jar」不是打包偏好，是**加载器的裁决规则**：一个 jar 只能声明一个插件 id
    //    （见 plugin-checkitem/build.gradle.kts 的说明）。故测试要验"示例跑得全"就必须九个都在
    //    —— 缺哪一个，那一项在报告里就变 NO_IMPLEMENTATION（或它对 §14 键的**声明**缺席，
    //    于是合法键被报成"靠兜底集识别"），而"示例跑全"这条证据会静默消失。
    // ⚠️ 这张清单**必须与新加 jar 的 gradle 任务同步**：漏加一个任务 ⇒ 该 jar 不产出 ⇒
    //    插件不启动 ⇒ 它的 configKeys 声明不存在 ⇒ `CheckRunTest` 那条"配置层不报不认识的键"
    //    会红（t6 就踩过这一次：加了 #9 的 jar 却漏了本清单）。
    dependsOn(
        ":plugin-checkitem:jar",
        ":plugin-checkitem:boardConfigPluginJar",
        ":plugin-checkitem:boardStatusPluginJar",
        ":plugin-checkitem:portFaultLedPluginJar",
        ":plugin-checkitem:outputPowerPluginJar",
        ":plugin-checkitem:sourceOutputPowerPluginJar",
        ":plugin-checkitem:laserBiasPluginJar",
        ":plugin-checkitem:portUsagePluginJar",
        ":plugin-checkitem:alarmPluginJar",
        ":plugin-checkitem:sentryStartPluginJar",
        ":plugin-checkitem:sentryStatePluginJar",
    )
    val jar = checkItemMainJar
    val extraJarsDir = checkItemExtraJars
    doFirst {
        systemProperty("oecm.checkitem.jar", jar.asFile.absolutePath)
        systemProperty("oecm.checkitem.pluginJarsDir", extraJarsDir.asFile.absolutePath)
    }

    // ★ 上面两个路径是通过**系统属性**喂给测试的：测试会**读到它们的内容**
    //    （`CheckFixtures` 拿 jar 装插件、`PluginEvidenceTest` 找 jar），
    //    但系统属性本身不是 Gradle 输入 ⇒ 插件 jar 变了而 `:app:test` 可能 UP-TO-DATE。
    //    这是同一族缺陷的第二处（③ 里逐条结论中的一条），故一并声明。
    inputs.file(jar).withPropertyName("checkItemMainJar")
    inputs.files(fileTree(extraJarsDir) { include("*.jar") })
        .withPropertyName("checkItemExtraJars")
}

// `:app:test` 专属：那三张扫描网读的**非 Kotlin** 文件（见文件头那大段说明）
tasks.named<Test>("test") {
    // ① 面板源：N2/N3 直读的那一份（显式列出：即使将来跟踪清单机制出问题，这条仍在）
    inputs.file(panelClientJs).withPropertyName("panelClientJs")
    // ② 跟踪清单：三张扫描网的**实际读取集**（`git ls-files` + 逐份读内容）
    inputs.files(trackedSources).withPropertyName("repoTrackedSources")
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
