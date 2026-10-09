/*
 * NMLite — plugin-checkitem
 * §14 判据配置的读取与校验（本插件视角的"配置契约"）
 *
 * ============================================================================
 * 【这个文件为什么必须存在：把"配置"当契约，而不是当一袋参数】
 *
 * §15 红线 4 说"判据阈值只能来自 ctx.config，不得硬编码"。光把这句话写进注释
 * 是拦不住硬编码的——真正能拦住的是**代码里根本没有那个数**：
 * 本文件里没有任何 `-60.0`，阈值的唯一来源是配置；配置里没有它就直接抛
 * [CheckConfigException]，而不是回落到一个"看起来合理"的默认值。
 *
 * §14.4 要求"启动即校验，失败即拒绝启动"。本插件不是配置层（配置层的校验在
 * host），但它**必须拒绝执行自己无法忠实执行的配置**：把无法支持的 `where` 键
 * 静默忽略、把角色名写错当成"这个角色没有端口"，两者都会得到"报告全绿"——
 * 而全绿是最贵的一种错（它让人相信不需要再查）。
 *
 * ============================================================================
 * 【配置键与文档的对应关系（改动前请先读这段）】
 *
 * 逐字来自 §14.3 的键：
 *   rule.kind / rule.value_dbm / where.port_role / role_overrides / cross_aware
 *   defaults.power_no_light_dbm / defaults.missing_data_policy
 *
 * 文档 §14.3 的示例**没有**给出下列两个键，但没有它们本检查项无法正确落地
 * （原因逐条写在各自字段的注释里，也见 src/README.md）：
 *   role_rules[]             端口 → 角色的判定规则（§15 红线 5 要求"由配置给出"）
 *   not_applicable_ports[]   设计上就没有 input 叶的口（§2 检查项 3 点名
 *                            PORT-1-11-MONT/MONR，要求落 SKIPPED_ROLE）
 *
 * 这两条是**插件侧提出的 schema 补充**，需要引擎侧（CheckConfigView 的提供方）
 * 在 §14 配置里透传；缺了它们本插件会当场拒绝运行，而不是悄悄少检查一批端口。
 * ============================================================================
 */
package com.nmlite.checkitem

import com.nmlite.plugin.CheckConfigView

/**
 * 配置不可用 / 本插件无法忠实执行该配置。
 *
 * ⚠️ 继承 [IllegalArgumentException]：配置错误是"调用方给错了参数"，
 *    不是设备故障、也不是数据缺失。它与 [com.nmlite.southbound.model.CheckStatus]
 *    里的 DATA_MISSING 是不同的东西——那个是"设备没给数据"，这个是"配置本身错了"，
 *    后者重试一万次结果相同（同 plugin-api 对 BLOCKED/DISABLED 的区分口径）。
 */
class CheckConfigException(message: String) : IllegalArgumentException(message)

/** 本插件读取的配置键（**稳定契约**：引擎按此透传，文档按此书写）。 */
object CheckConfigKeys {
    const val RULE = "rule"
    const val KIND = "kind"
    const val VALUE_DBM = "value_dbm"

    const val WHERE = "where"
    const val PORT_ROLE = "port_role"

    const val ROLE_OVERRIDES = "role_overrides"
    const val CROSS_AWARE = "cross_aware"

    const val ROLE_RULES = "role_rules"
    const val ROLE = "role"
    const val PORTS = "ports"
    const val NAME_REGEX = "name_regex"

    const val NOT_APPLICABLE_PORTS = "not_applicable_ports"

    const val DEFAULTS = "defaults"
    const val POWER_NO_LIGHT_DBM = "power_no_light_dbm"
    const val MISSING_DATA_POLICY = "missing_data_policy"
}

/**
 * §14.1 `rule.kind` 词汇表（**闭集**），以及本检查项实现了其中哪几个。
 *
 * ⚠️ 分开列"全集"与"本项实现的子集"是刻意的：配置里出现 `all_false`（检查项 10 的
 *    kind）时，正确的反应是"这个 kind 不属于检查项 3"，而不是"未知的 kind"。
 *    错误信息里两类都列出来，运维一眼能看出是把别的检查项配置抄错了行。
 */
object Section14_1Kinds {
    /** §14.1 词汇表全集。 */
    val ALL: List<String> = listOf(
        "equals", "not_equals", "equals_when_idle",
        "blacklist_absent", "all_false", "present_in_any_link", "greater_than_zero",
    )

    /** 本检查项（3）实现的 kind。 */
    val IMPLEMENTED_BY_THIS_CHECK: List<String> = listOf("equals_when_idle", "not_equals")
}

/**
 * 本插件实现的判据种类（§14.1 的两个 dBm 类 kind）。
 *
 * - [EQUALS_WHEN_IDLE]：空闲口的"无光"判据（`== value_dbm`），交叉态由 cross_aware 接管。
 * - [NOT_EQUALS]：SR/MON 口的**分流**判据（`!= value_dbm`）——这些口本就是纯接收，
 *   必须一直有光，故不能用"无光"判据。
 */
enum class RuleKind(val wire: String) {
    EQUALS_WHEN_IDLE("equals_when_idle"),
    NOT_EQUALS("not_equals"),
    ;

    companion object {
        val WIRE_NAMES: List<String> = entries.map { it.wire }

        fun of(raw: String): RuleKind? = entries.firstOrNull { it.wire == raw.trim() }
    }
}

/**
 * §15 端口角色闭集。
 *
 * ⚠️ 刻意**不做**任何"前缀 → 角色"的映射：角色由配置的 `role_rules` 决定（§15 红线 5）。
 *    本枚举只保证"出现的角色名是合法的"，不回答"这个口是什么角色"。
 *    闭集外角色（含历史 bug 里的 `SR` / `MON` / `MGMT`）一律当场报错：
 *    放行一个零命中的合法值，正是 §14.4-4 点名要堵的静默失效。
 */
enum class PortRole(val wireName: String) {
    BUSINESS("BUSINESS"),
    SR1("SR1"),
    SR2("SR2"),
    MONT("MONT"),
    MONR("MONR"),
    ST1("ST1"),
    ST2("ST2"),
    ST3("ST3"),
    ST4("ST4"),
    ;

    companion object {
        val WIRE_NAMES: List<String> = entries.map { it.wireName }

        fun of(raw: String): PortRole? = entries.firstOrNull { it.wireName == raw.trim().uppercase() }
    }
}

/** §14.3 `defaults.missing_data_policy`：叶缺失时怎么处理。 */
enum class MissingDataPolicy(val wire: String) {
    /** 报 DATA_MISSING（§14.3 的强烈建议，也是本实现的缺省）。 */
    REPORT("report"),

    /** 按通过处理。 */
    PASS("pass"),

    /** 按失败处理。 */
    FAIL("fail"),
    ;

    companion object {
        val WIRE_NAMES: List<String> = entries.map { it.wire }

        fun of(raw: String): MissingDataPolicy? = entries.firstOrNull { it.wire == raw.trim().lowercase() }
    }
}

/** 一条判据规则（kind + 阈值）。阈值单位恒为 dBm（§1.4-6 已在解析层归一化）。 */
data class PortRule(val kind: RuleKind, val thresholdDbm: Double) {

    /** 人可读的期望形态，进 [com.nmlite.southbound.model.CheckResult.expected]。 */
    fun expectedText(): String = when (kind) {
        RuleKind.EQUALS_WHEN_IDLE -> "== ${dbmText(thresholdDbm)}"
        RuleKind.NOT_EQUALS -> "!= ${dbmText(thresholdDbm)}"
    }

    /** 判定单个实测值。 */
    fun accepts(actualDbm: Double): Boolean = when (kind) {
        RuleKind.EQUALS_WHEN_IDLE -> actualDbm == thresholdDbm
        RuleKind.NOT_EQUALS -> actualDbm != thresholdDbm
    }
}

/** dBm 的展示形式。集中一处，避免各处的格式漂移（`-60.0` / `-60` / `-60.0dBm`）。 */
internal fun dbmText(v: Double): String = "$v dBm"

/**
 * 端口角色的判定规则（**来自配置**，见 [CheckConfigKeys.ROLE_RULES]）。
 *
 * @param exactPorts 精确命中（优先级高于 [nameRegex]）
 * @param nameRegex 整串匹配（`Regex.matches`）——用整串而不是 `contains`，
 *   避免 `^PORT-1-1-1$` 这类规则被 `PORT-1-1-11` 命中而给出错误角色。
 */
data class RoleRule(
    val role: PortRole,
    val exactPorts: Set<String>,
    val nameRegex: Regex?,
) {
    fun matches(port: String): Boolean =
        port in exactPorts || (nameRegex?.matches(port) == true)
}

/** 角色 → 判据的替换（§14.3 `role_overrides`）。 */
data class RoleOverride(val roles: Set<PortRole>, val rule: PortRule)

/**
 * 本检查项一次运行所需的全部配置（已校验）。
 *
 * ⚠️ 全部字段都是不可变的：`run` 期间不会变，故判定器不需要锁。
 */
data class CheckConfig(
    /** 基础判据（`rule`），对未命中 override 的角色生效。 */
    val baseRule: PortRule,

    /** 本检查项覆盖的角色（`where.port_role`）。空集 = 不限定（全部角色都查）。 */
    val scopeRoles: Set<PortRole>,

    /** 角色级替换（`role_overrides`）。 */
    val overrides: List<RoleOverride>,

    /** 是否启用交叉感知（§2 / §13.3）。 */
    val crossAware: Boolean,

    /** 端口 → 角色的判定规则（**配置给出**，§15 红线 5）。 */
    val roleRules: List<RoleRule>,

    /** 明确声明"本检查项对该口不适用"的口（§2 点名的 1-11 板 MONT/MONR）。 */
    val notApplicablePorts: Set<String>,

    /** 叶缺失时的处置策略。 */
    val missingDataPolicy: MissingDataPolicy,
) {

    /** 覆盖角色的展示文本（进 detail，便于运维对照配置）。 */
    val scopeText: String get() = scopeRoles.map { it.wireName }.sorted().joinToString(",")

    /**
     * 判定端口角色。返回 null 表示"配置没有任何规则能判定它"。
     *
     * ⚠️ 判定顺序是**确定的**，且不依赖声明顺序的"运气"：
     *    先精确名单，再正则。两者都没有的端口返回 null，
     *    由判定器落 SKIPPED_ROLE（显式），绝不回落到"猜"或"默认业务口"。
     */
    fun roleOf(port: String): PortRole? {
        roleRules.firstOrNull { port in it.exactPorts }?.let { return it.role }
        roleRules.firstOrNull { it.nameRegex?.matches(port) == true }?.let { return it.role }
        return null
    }

    /** 该角色适用的判据（override 优先）。 */
    fun ruleFor(role: PortRole): PortRule =
        overrides.firstOrNull { role in it.roles }?.rule ?: baseRule
}

/**
 * 从 [CheckConfigView] 读取并校验配置。
 *
 * 只读 `raw()`：`get`/`getList` 是扁平视图，表达不了 `rule` / `role_overrides`
 * 这类嵌套结构，用它反而会把嵌套语义压平（"阈值来自哪条规则"就丢了）。
 */
object CheckConfigReader {

    fun read(view: CheckConfigView): CheckConfig = read(view.raw())

    fun read(raw: Map<String, Any?>): CheckConfig {
        val defaults = raw[CheckConfigKeys.DEFAULTS].asMapOrNull()
        val baseRule = parseRule(
            raw[CheckConfigKeys.RULE].asMapOrNull(),
            defaults,
            CheckConfigKeys.RULE,
        )

        // ---- where（筛选）----
        val where = raw[CheckConfigKeys.WHERE].asMapOrNull()
        if (where != null) {
            val unsupported = where.keys - setOf(CheckConfigKeys.PORT_ROLE)
            if (unsupported.isNotEmpty()) {
                throw CheckConfigException(
                    "where 含本检查项无法执行的筛选键：${unsupported.sorted()}。" +
                        "检查项 3 是**端口粒度**（§14.2 subject=port），只支持 where.port_role。" +
                        "静默忽略筛选键会让检查范围超出运维的意图（例如把 board_model 的限定丢掉），" +
                        "而报告里看不出来——故这里当场拒绝（§14.4「启动即校验」）。",
                )
            }
        }
        val scopeRoles = where?.get(CheckConfigKeys.PORT_ROLE).asListOrNull()
            ?.mapIndexed { i, v -> roleOf(v, "${CheckConfigKeys.WHERE}.${CheckConfigKeys.PORT_ROLE}[$i]") }
            ?.toSet()
            ?: emptySet()

        // ---- role_overrides ----
        val overrides = raw[CheckConfigKeys.ROLE_OVERRIDES].asListOrNull()
            .orEmpty()
            .mapIndexed { i, item ->
                val path = "${CheckConfigKeys.ROLE_OVERRIDES}[$i]"
                val node = item.asMapOrNull()
                    ?: throw CheckConfigException("$path 必须是对象（形如 {port_role: [...], rule: {...}}）")
                val roles = node[CheckConfigKeys.PORT_ROLE].asListOrNull()
                    ?.mapIndexed { j, v -> roleOf(v, "$path.${CheckConfigKeys.PORT_ROLE}[$j]") }
                    ?.toSet()
                    ?: throw CheckConfigException("$path 缺少 ${CheckConfigKeys.PORT_ROLE}")
                if (roles.isEmpty()) {
                    throw CheckConfigException("$path.${CheckConfigKeys.PORT_ROLE} 不得为空：空集永远不会命中任何端口")
                }
                RoleOverride(roles, parseRule(node[CheckConfigKeys.RULE].asMapOrNull(), defaults, "$path.rule"))
            }

        // §14.4-5 scope 一致性：override 的角色集必须被外层 where 覆盖，否则是死配置。
        if (overrides.isNotEmpty()) {
            if (scopeRoles.isEmpty()) {
                throw CheckConfigException(
                    "有 ${CheckConfigKeys.ROLE_OVERRIDES} 但 ${CheckConfigKeys.WHERE} 未限定 " +
                        "${CheckConfigKeys.PORT_ROLE} → override 永不触发（§14.4-5）。" +
                        "要么补上 where.port_role，要么删掉 override。",
                )
            }
            overrides.forEachIndexed { i, ov ->
                val uncovered = ov.roles - scopeRoles
                if (uncovered.isNotEmpty()) {
                    throw CheckConfigException(
                        "${CheckConfigKeys.ROLE_OVERRIDES}[$i] 的角色 " +
                            "${uncovered.map { it.wireName }.sorted()} 未被外层 " +
                            "where.port_role=${scopeRoles.map { it.wireName }.sorted()} 覆盖 " +
                            "→ 死配置，该 override 永远不会生效（§14.4-5）。",
                    )
                }
            }
        }

        // ---- role_rules（角色判定规则，本插件依赖它；**不得**在代码里猜前缀）----
        val rulesNode = raw[CheckConfigKeys.ROLE_RULES].asListOrNull()
        if (rulesNode.isNullOrEmpty()) {
            throw CheckConfigException(
                "缺少 ${CheckConfigKeys.ROLE_RULES}：端口角色判定规则必须由配置给出（§15 红线 5）。" +
                    "代码按端口名前缀猜角色在泛化性上不成立（§11 B3），且设备命名一变就会把整组" +
                    "端口静默判成别的角色——那正是 §14.4-4 点名的「报告全绿但其实没查」的失效。" +
                    "请在配置里给出形如 [{role: BUSINESS, name_regex: \"^PORT-1-1-\\\\d+$\"}, " +
                    "{role: SR1, ports: [PORT-1-1-SR1]}] 的规则。",
            )
        }
        val roleRules = rulesNode.mapIndexed { i, item -> parseRoleRule(item, i) }

        // 同一角色多条规则 → "哪条生效"取决于声明顺序，属于隐患，当场拒绝。
        val duplicated = roleRules.groupingBy { it.role }.eachCount().filterValues { it > 1 }.keys
        if (duplicated.isNotEmpty()) {
            throw CheckConfigException(
                "${CheckConfigKeys.ROLE_RULES} 对同一角色给了多条规则：" +
                    "${duplicated.map { it.wireName }.sorted()}。请合并为一条" +
                    "（同一条规则可同时给出 ports 与 name_regex）。",
            )
        }

        // §14.4-4：where 声明的角色必须"能产生"，否则该组端口永不被检查。
        if (scopeRoles.isNotEmpty()) {
            val producible = roleRules.map { it.role }.toSet()
            val impossible = scopeRoles - producible
            if (impossible.isNotEmpty()) {
                throw CheckConfigException(
                    "where.port_role 声明了 ${impossible.map { it.wireName }.sorted()}，" +
                        "但没有任何 ${CheckConfigKeys.ROLE_RULES} 能产生这些角色 → " +
                        "该组端口既不会被判定、也不会出现在结果里（§14.4-4 的静默失效）。",
                )
            }
        }

        // ---- not_applicable_ports（§2 检查项 3 点名的"设计上无 input 叶"）----
        val notApplicable = raw[CheckConfigKeys.NOT_APPLICABLE_PORTS].asListOrNull()
            .orEmpty()
            .mapIndexed { i, v ->
                val name = v.asStringOrNull()?.trim().orEmpty()
                if (name.isEmpty()) {
                    throw CheckConfigException("${CheckConfigKeys.NOT_APPLICABLE_PORTS}[$i] 是空字符串")
                }
                name
            }
            .toSet()

        // ---- defaults.missing_data_policy ----
        val policyRaw = raw[CheckConfigKeys.MISSING_DATA_POLICY].asStringOrNull()?.trim()
            ?: defaults?.get(CheckConfigKeys.MISSING_DATA_POLICY).asStringOrNull()?.trim()
        val policy = if (policyRaw == null) {
            // 缺省 report：这是 §14.3 的推荐值，也是**安全方向**——
            // 缺失绝不自动变成 PASS/FAIL，而是留下一条可查的 DATA_MISSING。
            MissingDataPolicy.REPORT
        } else {
            MissingDataPolicy.of(policyRaw) ?: throw CheckConfigException(
                "${CheckConfigKeys.MISSING_DATA_POLICY}=$policyRaw 不是合法取值 " +
                    "${MissingDataPolicy.WIRE_NAMES}（§14.3）",
            )
        }

        return CheckConfig(
            baseRule = baseRule,
            scopeRoles = scopeRoles,
            overrides = overrides,
            crossAware = raw[CheckConfigKeys.CROSS_AWARE].asBoolOrNull() ?: false,
            roleRules = roleRules,
            notApplicablePorts = notApplicable,
            missingDataPolicy = policy,
        )
    }

    // ========================================================================
    // 子节点解析
    // ========================================================================

    private fun parseRule(node: Map<String, Any?>?, defaults: Map<String, Any?>?, path: String): PortRule {
        if (node == null) {
            throw CheckConfigException(
                "缺少 $path：判据必须由配置给出（§15 红线 4）。本插件不提供代码内默认判据。",
            )
        }
        val kindRaw = node[CheckConfigKeys.KIND].asStringOrNull()?.trim().orEmpty()
        if (kindRaw.isEmpty()) {
            throw CheckConfigException(
                "$path.${CheckConfigKeys.KIND} 不得为空。§14.1 词汇表全集=${Section14_1Kinds.ALL}；" +
                    "检查项 3 用 ${Section14_1Kinds.IMPLEMENTED_BY_THIS_CHECK}",
            )
        }
        val kind = RuleKind.of(kindRaw) ?: throw CheckConfigException(
            "$path.${CheckConfigKeys.KIND}=$kindRaw 不在本检查项实现的 kind " +
                "${RuleKind.WIRE_NAMES} 内。§14.1 词汇表全集=${Section14_1Kinds.ALL}——" +
                "若这里出现 all_false / blacklist_absent 等，通常是**把别的检查项的配置抄错了行**。",
        )

        val fromRule = node[CheckConfigKeys.VALUE_DBM].asDoubleOrNull()
        val fromDefaults = defaults?.get(CheckConfigKeys.POWER_NO_LIGHT_DBM).asDoubleOrNull()
        val threshold = fromRule ?: fromDefaults ?: throw CheckConfigException(
            "$path.${CheckConfigKeys.VALUE_DBM} 缺省，且 defaults.${CheckConfigKeys.POWER_NO_LIGHT_DBM} " +
                "也没有值。判据阈值只能来自配置（§15 红线 4）——本实现【没有】代码内默认值：" +
                "把 -60.0 写进代码的后果是'改配置不生效'，而真机上判据值一旦不同，报出来的" +
                "结论会整体反过来，且没有任何错误信息。",
        )

        return PortRule(kind, threshold)
    }

    private fun parseRoleRule(item: Any?, index: Int): RoleRule {
        val path = "${CheckConfigKeys.ROLE_RULES}[$index]"
        val node = item.asMapOrNull()
            ?: throw CheckConfigException("$path 必须是对象（形如 {role: SR1, ports: [PORT-1-1-SR1]}）")
        val role = roleOf(node[CheckConfigKeys.ROLE], "$path.${CheckConfigKeys.ROLE}")

        val ports = node[CheckConfigKeys.PORTS].asListOrNull()
            .orEmpty()
            .mapIndexed { i, v ->
                val name = v.asStringOrNull()?.trim().orEmpty()
                if (name.isEmpty()) throw CheckConfigException("$path.${CheckConfigKeys.PORTS}[$i] 是空字符串")
                name
            }
            .toSet()

        val regexRaw = node[CheckConfigKeys.NAME_REGEX].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val regex = regexRaw?.let {
            runCatching { Regex(it) }.getOrElse { e ->
                throw CheckConfigException("$path.${CheckConfigKeys.NAME_REGEX} 不是合法正则：'$it'（${e.message}）")
            }
        }

        if (ports.isEmpty() && regex == null) {
            throw CheckConfigException(
                "$path 必须给出 ${CheckConfigKeys.PORTS} 或 ${CheckConfigKeys.NAME_REGEX} 之一：" +
                    "一条什么都不匹配的角色规则等于没写，而且它会通过闭集校验" +
                    "（§14.4-4 的静默失效）。",
            )
        }
        return RoleRule(role, ports, regex)
    }

    private fun roleOf(value: Any?, path: String): PortRole {
        val raw = value.asStringOrNull()?.trim().orEmpty()
        return PortRole.of(raw) ?: throw CheckConfigException(
            "$path 含闭集外角色：'$raw'。§15 闭集=${PortRole.WIRE_NAMES}。" +
                "注意：是 SR1/SR2 而**不是** SR，是 MONT/MONR 而**不是** MON，" +
                "ST1-4 要写成 ST1..ST4；网管口不属于本闭集（§15 红线 5）。" +
                "§14.4-4：角色名写错会让整组端口不被检查，而报告里看不到任何 FAIL。",
        )
    }

    // ========================================================================
    // 弱类型取值（配置来自 YAML/Map，两种来源都要吃得下）
    // ========================================================================

    private fun Any?.asMapOrNull(): Map<String, Any?>? =
        (this as? Map<*, *>)?.entries?.associate { (k, v) -> k.toString() to v }

    private fun Any?.asListOrNull(): List<Any?>? = this as? List<*>

    private fun Any?.asStringOrNull(): String? = when (this) {
        null -> null
        is String -> this
        else -> this.toString()
    }

    private fun Any?.asDoubleOrNull(): Double? = when (this) {
        null -> null
        is Number -> this.toDouble()
        is String -> this.trim().toDoubleOrNull()
        else -> null
    }

    private fun Any?.asBoolOrNull(): Boolean? = when (this) {
        null -> null
        is Boolean -> this
        // YAML 里写成字符串的布尔也算数（运维手写文件时很常见）
        is String -> when (this.trim().lowercase()) {
            "true" -> true
            "false" -> false
            else -> null
        }
        else -> null
    }
}
