// ============================================================================
// host — 宿主服务（§6.1 / §6.2 核心第 3 项）
//
// 核心五项中的第 3 项：配置、凭据、审计、调度、HTTP。
//
// ⚠️ 本模块是【审计与凭据】的唯一归属地，理由来自 §6.2 的约束推理：
//    审计挂在核心的写通道上，插件自己发的 RPC 核心看不见
//    → 故审计实现必须在核心侧，不能由插件提供。
//
// ⚠️ 凭据防线（§9.2 + §6.2 复核）：
//    本模块持有凭据的解析与内存保存。**它不把凭据类型暴露给 plugin-api**
//    ——换言之，插件即使 import 了 host 也拿不到凭据（host 不依赖 plugin-api
//    导出任何凭据类型；实际方向是 host → plugin-api，不是反过来）。
//    ⚠️ 但注意：这是"不递刀"，不是安全边界。同进程代码无法被阻止访问内存。
//       真正的防线在进程外（§9.2 最小权限账号 / §9.7 白名单 / §9.8 读写分级）。
// ============================================================================
plugins { alias(libs.plugins.kotlin.jvm) }

dependencies {
    implementation(project(":plugin-api"))
    implementation(project(":southbound-model"))
    implementation(libs.kotlinx.coroutines.core)

    // ★ §6 技术选型：「JDBI 或 Exposed + SQLite(WAL) 起步」。
    //   2026-11 补上 —— 在此之前实现是**纯文件**（设备表/凭据/审计），偏离了规格。
    //   本轮只让**新的**变化记录与设备数据进库；存量文件（设备表/凭据/审计）不动，
    //   避免一次性大迁移。
    implementation(libs.sqlite.jdbc)
    implementation(libs.exposed.core)
    implementation(libs.exposed.jdbc)
    implementation(libs.exposed.java.time)
    // JDBI 暂时保留（旧存储层未删完）：等 B 批次收尾一起移除
    implementation(libs.jdbi.core)
    implementation(libs.jdbi.kotlin)

    // ⚠️ 设备档案要携带**对端主机密钥策略**，而 `HostKeyPolicy` 定义在传输层
    //    （`southbound`，t12 落地的 fail-closed 修复）。刻意直接用它、不另造一套平行的
    //    "策略枚举"：两套命名必然漂移，而漂移的方向恰好是"档案说校验、传输层不校验"。
    implementation(project(":southbound"))

    // ⚠️ 判据配置（§14）用 kaml 的**树 API**（parseToYamlNode）解析：
    //    与 southbound 的 ConfigComplianceTest 同法，**不引入 kotlin serialization 编译器插件**
    //    （那会改动全项目的编译配置）。版本与 southbound 的测试依赖一致（离线缓存已有）。
    implementation("com.charleskorn.kaml:kaml-jvm:0.79.0")

    // ⚠️ **仅测试**依赖一个具体插件（plugin-checkitem），换取一条最强的契约验证：
    //    §14 的 `CheckConfigView.raw()` 到底对不对得上**真实消费者**。
    //    raw() 的形状（嵌套 Map / List<Map> / defaults 并入）只写在文档里是**不够的**：
    //    它是"插件读不到阈值就会拒绝运行 / 或更坏地静默用不到配置"的那条接缝。
    //    代价：host 的测试编译依赖 plugin-checkitem 能被编译（它是同级模块，构建里已包含）。
    //    取舍：这条接缝的价值高于"host 测试不依赖任何具体插件"的纯度——
    //    形状一旦漂移，本测试立刻变红，而不是等到引擎接线时才在真机上发现。
    testImplementation(project(":plugin-checkitem"))

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
