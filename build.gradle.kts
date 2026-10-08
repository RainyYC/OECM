// ============================================================================
// NMLite 根构建脚本
// 硬约束（§0）：禁止 Spring / Spring Boot，禁止 CCAE 生态。此处不引任何 Spring 依赖。
//
// ⚠️ 版本目录访问器（libs.*）【不能】在 subprojects/allprojects 块里使用——
//    Gradle 只为各模块自己的 build 脚本生成类型安全访问器。故依赖声明下放到各模块，
//    本文件只做与版本目录无关的全局设定。
// ============================================================================
plugins {
    alias(libs.plugins.kotlin.jvm) apply false
}

allprojects {
    group = "com.nmlite"
    version = "0.1.0-P1"
}
