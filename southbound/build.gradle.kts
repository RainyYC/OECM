import org.gradle.api.tasks.PathSensitivity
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
    // NETCONF over SSH（§8 指定的技术栈：Apache MINA SSHD）
    // ⚠️ implementation 而非 api：MINA 是传输实现的内部细节，不应传递给消费方。
    implementation(libs.sshd.core)
    implementation(libs.slf4j.api)

    // 传输层测试需要真的对端：mock-device 提供 MINA SSHD 服务端
    testImplementation(project(":mock-device"))

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    // 仅测试：解析 goal-V2.2.md 里的 §14 YAML 配置块，以校验其合规性。
    // 用 kaml 的【树 API】(parseToYamlNode)，不用 @Serializable —— 避免引入
    // kotlin serialization 编译器插件（那会改动全项目的编译配置）。
    testImplementation("com.charleskorn.kaml:kaml-jvm:0.79.0")
}

// ============================================================================
// ConfigComplianceTest 会读取仓库根的 goal-V2.2.md。
//
// ⚠️ 必须把该文件声明为测试任务的【显式输入】。否则 Gradle 不知道测试依赖它，
//    文档改动后 test 任务会被判为 UP-TO-DATE 而【根本不再执行】——
//    于是测试用上一次的结果"通过"，而实际内容早已改变。
//    这比不写测试更危险：它会给出虚假的通过信号。
//
// ⚠️ 同时用系统属性下发绝对路径，而不是让测试自己向上找。
//    原因：Gradle 执行测试时的工作目录是模块目录（southbound/），
//    向上查找可能撞到仓库之外的同名文件，从而静默校验了错误的对象。
// ============================================================================
val specDoc = rootProject.file("goal-V2.2.md")

tasks.withType<Test>().configureEach {
    inputs.file(specDoc)
        .withPropertyName("specDoc")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("nmlite.specDoc", specDoc.absolutePath)
}
