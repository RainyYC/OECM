rootProject.name = "nmlite"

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
    "plugin-api",        // 唯一 SPI + 能力接口（§6.2 / §6.3）
    "southbound-model",  // §13 冻结数据模型（字段/单位/存在性语义的唯一权威）
    "southbound",        // NETCONF 传输抽象 + 解析器（P1 主体）
)
