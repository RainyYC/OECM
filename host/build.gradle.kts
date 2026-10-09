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

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
