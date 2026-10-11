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
// ⚠️ `application`：本模块**同时**是库（app 的 demo / check run --mock 进程内用它）
//    与**独立程序**（用户在外网调 UI 时，把它当成一台真设备接上去）。
//    两件事共用一个模块是刻意的：数据与协议行为只能有一份实现，
//    否则"进程内的假设备"和"独立跑的假设备"迟早分叉——而用户看的正是后者。
plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

dependencies {
    implementation(libs.sshd.core)
    implementation(libs.slf4j.api)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

// ============================================================================
// 独立程序的入口与分发包
// ============================================================================
// 用法：`./gradlew --offline :mock-device:run --args="--scenario real-field"`，
//      或 `:mock-device:installDist` 拷到别处单独跑（不依赖仓库、不依赖 app）。
//
// ⚠️ 它**不进 app 的生产分发包**（既有决定不变，见 app/build.gradle.kts 的排除逻辑）：
//    生产部署里不该出现"能冒充 NETCONF 设备"的东西。
//    但反过来是成立的：这个分发包**自带**一切（本模块自己的 installDist）。
application {
    mainClass.set("com.nmlite.mockdevice.MainKt")
    applicationName = "mock-device"
}

// 启动脚本里的 `MOCKDEVICE_OPTS` 与 `--scenario` 的提示语都由 applicationName 派生，
// 故这里不再额外配置；`installDist` 产物在 build/install/mock-device/。
