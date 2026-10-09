// ============================================================================
// session — 会话仲裁（§6.1 / §6.2 核心第 4 项）
//
// 核心五项中的第 4 项：**每设备单会话、串行化、写操作记账**。
//
// ⚠️ 为什么它必须留在核心（§6.2 原文，这是约束推理而非设计偏好）：
//    若允许插件自建 SSH 连接，则 §9 的 NFR 会同时失效——
//      - 单设备单会话复用无法保证
//      - 串行化无法保证（两个插件同时打同一台 OXC 即触发 21001899）
//      - 写审计必然漏（审计挂核心的写通道，插件自己发的 RPC 核心看不见）
//
// ⚠️ §6.4：单设备【严格串行】，严禁同轮并发操作同一 OXC —— 设备端会报
//    "21001899 其他用户执行业务操作"。
//
// ⚠️ 写路径强制走 candidate + confirmed-commit（§9.5）：
//    报文必须空 <confirmed/>；禁止直接写 running；
//    pending confirmed 存活期内禁止对同一设备 delete。
// ============================================================================
plugins { alias(libs.plugins.kotlin.jvm) }

dependencies {
    implementation(project(":plugin-api"))
    implementation(project(":southbound-model"))
    implementation(project(":southbound"))
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
