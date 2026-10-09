// ============================================================================
// mock-device — 模拟 NETCONF 设备（**开发/测试工具，非生产代码**）
//
// 为什么需要它：本项目在外网开发，**没有可实际交互的设备**。而传输层要做的是
// SSH 握手、RFC6242 chunked framing、hello/capabilities、message-id 管理、
// subtree get、edit-config —— 这些**没有对端就无法验证**。
//
// ⚠️ 刻意做成"真服务端"而不是"mock 掉接口"：
//    若把 NetconfTransport 接口 mock 掉，framing/hello/message-id 全部测不到，
//    而那恰恰是最容易写错、且错了不会被发现的部分（编码边界、分块长度、
//    hello 协商失败的回退……）。故本模块用 MINA SSHD 的**服务端**跑一个真的
//    SSH 服务，在它上面实现 NETCONF 协议侧行为，让客户端对真实 socket 说话。
//
// ⚠️ 定位：本模块**不进生产部署**。它被 southbound 的测试与 app 的演示模式使用。
//    响应由 fixture XML 驱动，可脚本化各种场景（含错误分支）。
// ============================================================================
plugins { alias(libs.plugins.kotlin.jvm) }

dependencies {
    implementation(libs.sshd.core)
    implementation(libs.slf4j.api)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
