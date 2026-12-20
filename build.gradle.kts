// ============================================================================
// OECM 根构建脚本
// 硬约束（§0）：禁止 Spring / Spring Boot，禁止 CCAE 生态。此处不引任何 Spring 依赖。
//
// ⚠️ 版本目录访问器（libs.*）【不能】在 subprojects/allprojects 块里使用——
//    Gradle 只为各模块自己的 build 脚本生成类型安全访问器。故依赖声明下放到各模块，
//    本文件只做与版本目录无关的全局设定。
// ============================================================================
plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.ktlint) apply false
}

allprojects {
    group = "com.oecm"
    version = "0.1.0-P1"
}

// ============================================================================
// 测试框架统一为 JUnit 5 平台。
// ⚠️ 缺了 useJUnitPlatform() 的后果具有迷惑性：测试类【正常编译】，但 Gradle 用
//    JUnit4 引擎去发现，一个都找不到，报错是
//        test task did not discover any tests to execute
//    看起来像"测试没写对"，实际是引擎没选对。故在根脚本统一设定，避免各模块漏配。
// ============================================================================
subprojects {
    // ------------------------------------------------------------------------
    // ktlint：统一代码风格检查（规则配置见根 .editorconfig）
    // 只挂到声明了 Kotlin/JVM 插件的子项目：根项目没有 Kotlin 源码，不扫描；
    // 各模块的 main / test / 自定义 source set（如 loaderTest）由插件自动发现。
    // 版本来自 gradle/libs.versions.toml；filter 显式排除派生工作树与打包产物。
    // ------------------------------------------------------------------------
    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
        apply(plugin = "org.jlleitschuh.gradle.ktlint")
        extensions.configure<org.jlleitschuh.gradle.ktlint.KtlintExtension> {
            version.set(libs.versions.ktlint.engine.get())
            outputToConsole.set(true)
            ignoreFailures.set(false)
            filter {
                exclude("**/.worktrees/**")
                exclude("**/.bundle-out/**")
                exclude("**/build/**")
                exclude("**/.gradle/**")
                exclude("**/.gradle-home/**")
                exclude("**/node_modules/**")
            }
        }
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        testLogging {
            events("passed", "skipped", "failed")
            showStandardStreams = false
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }
}

