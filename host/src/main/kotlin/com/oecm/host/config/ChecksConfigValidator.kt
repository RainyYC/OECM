/*
 * OECM — host
 * §14.4 判据配置启动校验（启动即校验，失败即拒绝启动）
 *
 * ============================================================================
 * 【设计：借鉴 ConfigComplianceTest 的思路，但做成生产代码】
 *
 * southbound/src/test 里的 ConfigComplianceTest 读 goal-V2.2.md 的 §14.3 YAML
 * 来校验文档自合规。本文件的目标不同：
 *
 *   - 输入是**运行时加载的配置**（不是文档），可能是用户自定义的 checks.yaml
 *   - 必须在**启动时**执行（失败即拒绝启动，不是测试失败）
 *   - 错误必须**可机读**（[ValidationError] 列表），而不只是打日志
 *
 * 校验逻辑（§14.4 七条，本模块实现可离线验证的）：
 *
 *   §14.4-1  value_dbm 量纲校验（dBm 类 kind 必须有；非 dBm 类不得有）
 *   §14.4-2  rule.kind 校验（未在 §14.1 词汇表**且没有任何检查项声明**的 kind → 报错）
 *             ⚠️ 放行集 = **§14.1 的已知集 ∪ 插件声明的集**：带来新判据 kind 的插件
 *                必须能热装（§0 的唯一硬需求），"装插件要先改核心源码"不可接受。
 *                本意不变：**挡住打错的 kind**——"未知且未声明"照样报错。
 *   §14.4-3  未知 metric 报错（非空校验；完整闭集待文档补全）
 *   §14.4-4  port_role 闭集校验（§15 闭集：BUSINESS/SR1/SR2/MONT/MONR/ST1-4）
 *   §14.4-5  where 与 role_overrides 的 scope 一致性
 *   §14.4-6  subject 粒度校验（闭集：board/port/alarm/link）
 *   §14.4-7  配置变更落审计（不属于"校验"，在 apply 路径另处理）
 *
 * ⚠️ 本实现不依赖 kaml：kaml 是 southbound 的测试依赖，host 不引它。
 *    YAML 解析用极简递归下降（只需对象/字符串/列表/布尔，够了）。
 * ============================================================================
 */
package com.oecm.host.config

/**
 * §14.4 校验错误。
 *
 * @param checkId   出错的检查项 id（如 "3"），"GLOBAL" 表示全局配置问题。
 * @param field     出错字段路径（如 "where.port_role[1]"）。
 * @param message   人可读的错误说明。
 */
data class ValidationError(
    val checkId: String,
    val field: String,
    val message: String,
)

/**
 * §14.4 配置校验器（仅校验；不解析 YAML，入参是已解析的结构）。
 *
 * 调用方（ConfigLoader）负责 YAML → [ChecksConfig] 的解析，
 * 本类只做语义校验，这样两层各自可独立测试。
 */
class ChecksConfigValidator {
    // ========================================================================
    // §14.1 闭集
    // ========================================================================

    /**
     * §14.1 的 rule.kind 词汇表（**文档里已知的那些**）。
     *
     * ⚠️ 它**不再是**放行集的全部：实际放行集是「本集 ∪ 在册检查项声明的 kind」
     *    （见 [validate] 的 `declaredKinds`）。理由见 [com.oecm.plugin.CheckItem.ruleKinds]：
     *    核心硬编码一份只属于插件域的名字表，会让"装一个带新判据的插件"必须先改核心源码，
     *    与 §0 的"运行时热插拔"直接冲突（`configKeys` 那次修的是同一个病）。
     */
    val validKinds: Set<String> =
        setOf(
            "equals",
            "not_equals",
            "equals_when_idle",
            "blacklist_absent",
            "all_false",
            "present_in_any_link",
            "greater_than_zero",
        )

    /** §15 端口角色闭集（V2.2；MGMT 不在此集合）。 */
    val validPortRoles: Set<String> =
        setOf(
            "BUSINESS",
            "SR1",
            "SR2",
            "MONT",
            "MONR",
            "ST1",
            "ST2",
            "ST3",
            "ST4",
        )

    /**
     * §14.2 subject 取值闭集。
     *
     * ⚠️ `device` 是 t21 新增的一格：检查项 8（哨兵下发结果）判的是"**整台设备**这一次下发
     *    成功没有"，它的结果主体既不是板卡也不是端口。原闭集（board/port/alarm/link）
     *    里没有任何一个能如实表达它，硬套一个（比如 `board`）会让报告说假话。
     *    宿主只做闭集校验、不解释这个字段的语义，故增加一格不改任何行为。
     */
    val validSubjects: Set<String> = setOf("board", "port", "alarm", "link", "device")

    /** 需要 value_dbm（dBm 量纲）的 kind。 */
    private val dbmKinds: Set<String> = setOf("not_equals", "equals_when_idle")

    // ========================================================================
    // 校验入口
    // ========================================================================

    /**
     * 校验一份判据配置。
     *
     * @param declaredKinds **插件声明的 `rule.kind`**：`checkId → kind 集`
     *   （由 [ChecksConfigYaml.declaredKindsOf] 从在册的 [com.oecm.plugin.CheckItem] 得到）。
     *   这些 kind 与 §14.1 的已知集**并集**放行 —— 但"未知且未声明"仍然报错（§14.4-2 的本意）。
     * @return 全部错误列表；空列表 = 通过。
     */
    fun validate(
        config: ChecksConfig,
        declaredKinds: Map<String, Set<String>> = emptyMap(),
    ): List<ValidationError> {
        val errors = mutableListOf<ValidationError>()

        // 全局 defaults 校验
        config.defaults?.let { errors += validateDefaults(it) }

        // 逐条检查项校验
        val seenIds = mutableSetOf<String>()
        for (check in config.checks) {
            val id = check.id
            if (id == null) {
                errors += ValidationError("(unknown)", "id", "检查项缺少 id 字段")
                continue
            }
            if (id in seenIds) {
                errors += ValidationError(id, "id", "check id 重复：$id（§14.4 要求 id 唯一）")
            }
            seenIds += id
            errors += validateCheck(check, declaredKinds[id].orEmpty())
        }
        return errors
    }

    private fun validateDefaults(d: ChecksDefaultsConfig): List<ValidationError> {
        val errors = mutableListOf<ValidationError>()
        val noLight = d.powerNoLightDbm
        if (noLight != null) {
            // §14.4-1 量纲守卫：合理量级在光通信可达范围（§1.4-6 的物理论证）
            if (noLight < -200.0 || noLight > 50.0) {
                errors +=
                    ValidationError(
                        "GLOBAL",
                        "defaults.power_no_light_dbm",
                        "power_no_light_dbm=$noLight 超出合理光功率量级 [-200, 50] dBm。" +
                            "常见错误：把 0.1dBm 原值（如 -600.0）写成了 dBm，或把 dBm 再除了一次（-6.0）。",
                    )
            }
        }
        return errors
    }

    private fun validateCheck(
        c: CheckConfig,
        declaredKinds: Set<String>,
    ): List<ValidationError> {
        val errors = mutableListOf<ValidationError>()
        val id = c.id ?: return errors

        // §14.4-3 metric 非空（完整闭集待 §14 补充，暂只做非空校验）
        val enabled = c.enabled ?: true
        if (enabled) {
            if (c.metric.isNullOrBlank()) {
                errors += ValidationError(id, "metric", "已启用的检查项缺少 metric（§14.4-3）")
            }

            // §14.4-6 subject 闭集
            val subject = c.subject
            if (subject == null) {
                errors += ValidationError(id, "subject", "已启用的检查项缺少 subject（§14.4-6）")
            } else if (subject !in validSubjects) {
                errors +=
                    ValidationError(
                        id,
                        "subject",
                        "subject=$subject 不在 §14.2 闭集 $validSubjects 内",
                    )
            }
        }

        // §14.4-2 rule.kind 闭集（disabled 项的 rule 也校验，防止"disable 后不知道 kind 已非法"）
        val rule = c.rule
        if (rule != null) {
            val kind = rule.kind
            if (kind.isNullOrBlank()) {
                errors += ValidationError(id, "rule.kind", "rule 存在但 kind 为空")
            } else if (kind !in validKinds && kind !in declaredKinds) {
                errors +=
                    ValidationError(
                        id,
                        "rule.kind",
                        "rule.kind=$kind 不在 §14.1 词汇表 $validKinds 内，" +
                            "也没有任何检查项声明它（检查项 $id 声明的是 $declaredKinds）（§14.4-2）。" +
                            "⚠️ 本条防的是打错的 kind（如 equal_when_idle）：若这确实是本插件" +
                            "要用的新判据，请在插件的 CheckItem.ruleKinds 里声明它。",
                    )
            } else if (kind !in validKinds) {
                // §14.4-2 放行的是**插件声明的** kind：宿主不认识它的量纲约定，不猜。
                // ⚠️ §14.4-1 的量纲规则编码的是 §14.1 各 kind 的约定（谁该有 value_dbm），
                //    对插件自带的 kind 无从判断——那份约定的权威是**插件自己的配置校验**
                //    （它会拒绝"该有却没有 / 不该有却有"），故这里**不**套用 §14.1 的量纲规则。
                //    这不是放宽验收：判据仍然只能来自配置（§15 红线 4），只是校验的责任人换了。
            } else {
                // §14.4-1 量纲校验
                val hasDbm = rule.valueDbm != null
                if (kind in dbmKinds && !hasDbm && kind == "not_equals") {
                    // equals_when_idle 允许从 defaults.power_no_light_dbm 取默认值
                    errors +=
                        ValidationError(
                            id,
                            "rule.value_dbm",
                            "kind=$kind 属 dBm 类但缺少 value_dbm（§14.4-1）",
                        )
                }
                if (kind !in dbmKinds && hasDbm) {
                    errors +=
                        ValidationError(
                            id,
                            "rule.value_dbm",
                            "kind=$kind 非 dBm 类，不得写 value_dbm（§14.4-1 禁止非 dBm 量写进 value_dbm）",
                        )
                }
                // value_dbm 量级守卫
                rule.valueDbm?.let { v ->
                    if (v < -200.0 || v > 50.0) {
                        errors +=
                            ValidationError(
                                id,
                                "rule.value_dbm",
                                "value_dbm=$v 超出合理光功率量级 [-200, 50] dBm。" +
                                    "常见错误：写成了 0.1dBm 原值（-600.0）或进行了额外的 /10。",
                            )
                    }
                }
            }
        }

        // §14.4-4 where.port_role 闭集
        c.where?.portRole?.forEachIndexed { i, role ->
            if (role !in validPortRoles) {
                errors +=
                    ValidationError(
                        id,
                        "where.port_role[$i]",
                        "where.port_role 含闭集外角色：$role。" +
                            "§14.4-4：必须是 $validPortRoles 中的值。" +
                            "注意：是 SR1/SR2 不是 SR，是 MONT/MONR 不是 MON。",
                    )
            }
        }

        // §14.4-4 role_overrides.port_role 闭集
        c.roleOverrides?.forEachIndexed { oi, ov ->
            ov.portRole?.forEachIndexed { i, role ->
                if (role !in validPortRoles) {
                    errors +=
                        ValidationError(
                            id,
                            "role_overrides[$oi].port_role[$i]",
                            "role_overrides 含闭集外角色：$role（§14.4-4）",
                        )
                }
            }
        }

        // §14.4-5 scope 一致性：override 的角色集 ⊆ 外层 where.port_role
        val outerRoles = c.where?.portRole?.toSet()
        if (!c.roleOverrides.isNullOrEmpty()) {
            if (outerRoles == null) {
                errors +=
                    ValidationError(
                        id,
                        "role_overrides",
                        "有 role_overrides 但外层 where 未限定 port_role —— override 永不触发（§14.4-5）",
                    )
            } else {
                c.roleOverrides.forEachIndexed { oi, ov ->
                    val ovRoles = ov.portRole?.toSet() ?: emptySet()
                    val uncovered = ovRoles - outerRoles
                    if (uncovered.isNotEmpty()) {
                        errors +=
                            ValidationError(
                                id,
                                "role_overrides[$oi].port_role",
                                "override 的角色 $uncovered 未被外层 where.port_role=$outerRoles 覆盖 " +
                                    "→ 死配置（§14.4-5）",
                            )
                    }
                }
            }
        }

        return errors
    }
}

// ============================================================================
// 配置数据类（YAML 解析结果的内存模型）
// ============================================================================

/** §14.3 顶层配置。 */
data class ChecksConfig(
    val version: Int = 1,
    val defaults: ChecksDefaultsConfig? = null,
    val checks: List<CheckConfig> = emptyList(),
)

data class ChecksDefaultsConfig(
    val powerNoLightDbm: Double? = null,
    val missingDataPolicy: String? = null,
    val convergenceDelaySec: Int? = null,
)

data class CheckConfig(
    val id: String? = null,
    val name: String? = null,
    val enabled: Boolean? = null,
    val subject: String? = null,
    val where: WhereConfig? = null,
    val metric: String? = null,
    val rule: RuleConfig? = null,
    val roleOverrides: List<RoleOverrideConfig>? = null,
    val crossAware: Boolean? = null,
    val tolerateSentryStates: List<String>? = null,
)

data class WhereConfig(
    val portRole: List<String>? = null,
    val componentType: List<String>? = null,
    val boardModel: String? = null,
)

data class RuleConfig(
    val kind: String? = null,
    val value: String? = null,
    val valueDbm: Double? = null,
    val blacklist: List<String>? = null,
    val mode: String? = null,
)

data class RoleOverrideConfig(
    val portRole: List<String>? = null,
    val rule: RuleConfig? = null,
)
