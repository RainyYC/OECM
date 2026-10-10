// ============================================================================
// engine — 检查引擎（§2 链路 / §11 的 P3 交付物）
//
// 职责：**只做编排**——取一份设备快照，逐个跑检查项，聚合成一份巡检报告。
//
// ⚠️ 为什么单独一个模块（§6.1 的模块表里没有它，这是一处【已知偏离】）：
//   · §11 把"12 项检查引擎"列为 P3 的交付物，它是一个有实质内容的组件，
//     不是一个函数能塞进别处的胶水。
//   · 它需要 southbound（取快照 + 解析），而 host **不依赖** southbound。
//   · 放进 app 会破坏 app 的定位（"只装配、不含业务"）；
//     放进 host 会让 host 同时获得 southbound 与 plugin-loader 两条新依赖边。
//   已按流程把该偏离写进 DOC-EXCHANGE 待文档侧确认。
//
// ⚠️ 本模块**不含任何判据**：判据在检查项插件里（§15 红线 4：阈值只能来自配置）。
//    引擎若出现"某个设备的某个阈值"，就是越界了。
// ============================================================================
plugins { alias(libs.plugins.kotlin.jvm) }

dependencies {
    implementation(project(":plugin-api"))
    implementation(project(":southbound-model"))
    // 取快照要用传输模板与解析器（§2：三次不同子树的 RPC）
    implementation(project(":southbound"))
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    // 真实取数链路的测试替身：mock-device 是 MINA SSHD 的服务端，
    // 让"三次 RPC → 解析 → 组装快照"能在**无真机**的情况下走完整条链路（§5.1）。
    // ⚠️ 只用于测试：生产路径的快照来自真设备的 SSH 传输。
    testImplementation(project(":mock-device"))
}
