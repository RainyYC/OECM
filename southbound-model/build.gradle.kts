// ============================================================================
// southbound-model — §13 南向数据模型（冻结版 v1）
//
// 本模块是 §13「字段叫什么、单位是什么、缺失怎么表示」的代码化载体，唯一权威。
// 被解析器（southbound）、检查引擎（P3）、前端（P6）共同依赖，故独立于解析器。
//
// 依赖方向红线：southbound-model 【不得】依赖 southbound。
//   模型是契约，解析器是实现；反过来就成环，且会迫使引擎拖入传输层。
// 本模块【不】依赖 plugin-api：DeviceRef 在 §13.2 里是不透明引用，
//   模型层不应对插件 SPI 产生依赖，否则 P2 插件框架一动就牵动模型重编译。
// ============================================================================
plugins { alias(libs.plugins.kotlin.jvm) }

dependencies {
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
