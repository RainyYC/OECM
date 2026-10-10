rootProject.name = "nmlite"

// ============================================================================
// JDK 版本前置校验
// ----------------------------------------------------------------------------
// 为什么需要它：本仓库**不再**在 gradle.properties 里钉 org.gradle.java.home。
//   原先那里写着绝对路径 /usr/lib/java（Linux 开发机），后果是任何别的平台
//   clone 下来都得先手改一行才能构建——跨平台仓库不该这样。
//
//   改为信任 Gradle 的默认查找（JAVA_HOME → PATH）。代价是"用错 JDK"不再被
//   那一行挡住，所以在这里补一道**可读**的校验：
//   否则症状会是一堆 target 版本 / 字节码版本相关的编译错误，很难一眼归因到 JDK。
// ============================================================================
val requiredJdk = JavaVersion.VERSION_21
check(JavaVersion.current().isCompatibleWith(requiredJdk)) {
    """
    |本构建需要 JDK $requiredJdk 或更高，当前是 ${JavaVersion.current()}。
    |Gradle 正在使用的 JVM：${System.getProperty("java.home")}
    |
    |处理方式（任选其一）：
    |  1. 设环境变量 JAVA_HOME 指向 JDK $requiredJdk
    |  2. 在 <GRADLE_USER_HOME>/gradle.properties 里写：
    |       org.gradle.java.home=<JDK $requiredJdk 的路径>
    |     （本机 gradlew 把 GRADLE_USER_HOME 指到工作区内的 .gradle-home，已被 gitignore）
    """.trimMargin()
}

// ============================================================================
// 依赖源统一在 settings 声明，模块不得自建仓库。
// 理由：单一事实源 + 用 FAIL_ON_PROJECT_REPOS 强制约束（避免某个模块偷偷
// 引入内网仓库或镜像，破坏"依赖可复现"这一前提）。
// ============================================================================
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
    }
}

// ============================================================================
// P1 只落 3 个模块。§6.1 列的 8 个模块是【最终形态】，空模块只增加构建时间与
// 维护面，故 host / session / plugin-loader / web / persistence / app 留待 P2 建。
//
// ⚠️ southbound-model 是 §6.1 缺失的模块（§13「唯一权威」的代码化载体），
//    被解析器、检查引擎、前端共同依赖。已按 SYNC-NOTES 建议走同步流程回填，
//    在文档合并前不擅自改 goal-V2.2.md。
// ============================================================================
include(
    // ---- 契约层（零实现，只定类型）----
    "southbound-model",  // §13 冻结数据模型（字段/单位/存在性语义的唯一权威）
    "plugin-api",        // 唯一 SPI + 能力接口（§6.2 / §6.3）

    // ---- 实现层 ----
    "southbound",        // NETCONF 传输抽象 + 解析器（P1 主体）

    // ---- 核心（P2：§6.2 的"不可让渡的五项"）----
    "plugin-loader",     // 热插拔 + 能力注册表 + 依赖拓扑 + 版本校验
    "host",              // 宿主服务：配置 / 凭据 / 审计 / 调度
    "session",           // 会话仲裁：每设备单会话 + 串行化 + 写记账

    // ---- 开发/测试工具（不进生产部署）----
    "mock-device",       // 模拟 NETCONF 设备：外网无真机时验证传输层的唯一途径

    // ---- 检查引擎（P3）----
    // ⚠️ §6.1 的模块表里没有它，这是一处【已知偏离】（已报 DOC-EXCHANGE）。
    //    理由见 engine/src/README.md：它需要 southbound 而 host 不依赖它，
    //    放进 app 又会破坏 app「只装配、不含业务」的定位。
    "engine",            // 取快照 → 跑检查项 → 聚合巡检报告（只编排，无判据）

    // ---- 启动层（P2 收尾）----
    "app",               // 装配核心五项并启动，不含业务

    // ---- 插件（本仓子项目仅为让热插拔端到端可复现；生产形态在独立仓）----
    "plugin-checkitem",  // 检查项插件：一个真实的 CheckItem 实现，产出可热装 jar
)
