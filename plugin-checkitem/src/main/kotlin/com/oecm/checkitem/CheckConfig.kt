/*
 * OECM — plugin-checkitem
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
package com.oecm.checkitem

import com.oecm.plugin.CheckConfigView

/**
 * 配置不可用 / 本插件无法忠实执行该配置。
 *
 * ⚠️ 继承 [IllegalArgumentException]：配置错误是"调用方给错了参数"，
 *    不是设备故障、也不是数据缺失。它与 [com.oecm.southbound.model.CheckStatus]
 *    里的 DATA_MISSING 是不同的东西——那个是"设备没给数据"，这个是"配置本身错了"，
 *    后者重试一万次结果相同（同 plugin-api 对 BLOCKED/DISABLED 的区分口径）。
 */
class CheckConfigException(
    message: String,
) : IllegalArgumentException(message)

/** 本插件读取的配置键（**稳定契约**：引擎按此透传，文档按此书写）。 */
object CheckConfigKeys {
    const val RULE = "rule"
    const val KIND = "kind"
    const val VALUE_DBM = "value_dbm"

    /**
     * §14.1 的**字符串/枚举**类取值字段（`equals` 用）。
     * ⚠️ 检查项 3 不用它（它只用 dBm 类 kind）；这是让检查项 1/2 复用同一 schema 键。
     *    §14.1 明确"严禁把字符串塞进 value_dbm"——这正是此前 schema 无法表达检查项 1/2 的成因。
     */
    const val VALUE = "value"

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
    /** §14.1 词汇表**原文**的全集（文档里已有的那些）。 */
    val DOC_VOCABULARY: List<String> =
        listOf(
            "equals",
            "not_equals",
            "equals_when_idle",
            "blacklist_absent",
            "all_false",
            "present_in_any_link",
            "greater_than_zero",
        )

    /**
     * 本插件对词汇表的**扩展**（属规格偏离，已上报 DOC-EXCHANGE）。
     *
     * ⚠️ 为什么必须扩：真机证据把两条既有语义都证伪了 ——
     *    · `equals_when_idle` 的"空闲"是从**交叉成员**推的；现场 links=0 而 topologies=126，
     *      "已布纤未开通"是常态 ⇒ 照旧判会得到 126 条误报；
     *    · `present_in_any_link` 判的是"在不在交叉里"，而"已使用/已布纤"的正确语义是
     *      **topologies 成员**（维护侧裁决）。
     *    ⚠️ 两条既有 kind 都**保留**在词汇表里：它们描述的事实没错，只是**不适用于这两项**。
     */
    val EXTENSIONS: List<String> =
        listOf(
            "power_by_fiber_presence", // #3：按布纤登记分集合判输入光功率
            "present_in_topologies", // #11：该口是否已在布纤登记中
            // ⚠️ #2 的 `in_whitelist`：它**一直是**插件侧扩展，但此前从没登记过，
            //    于是"插件实现了、配置却写不出来"（宿主 §14.4-2 只认 §14.1 已知集，
            //    配置一写就在启动期被拒）。声明机制落地后它才第一次真的可用。
            "in_whitelist",
        )

    /** 词汇表全集（原文 + 本插件扩展）——错误消息里列它，让运维知道能写什么。 */
    val ALL: List<String> = DOC_VOCABULARY + EXTENSIONS

    /** 本检查项（3）实现的 kind。 */
    val IMPLEMENTED_BY_THIS_CHECK: List<String> = listOf("power_by_fiber_presence", "not_equals")
}

/**
 * 本插件实现的判据种类（§14.1 的两个 dBm 类 kind）。
 *
 * - [EQUALS_WHEN_IDLE]：空闲口的"无光"判据（`== value_dbm`），交叉态由 cross_aware 接管。
 * - [NOT_EQUALS]：SR/MON 口的**分流**判据（`!= value_dbm`）——这些口本就是纯接收，
 *   必须一直有光，故不能用"无光"判据。
 */
enum class RuleKind(
    val wire: String,
) {
    EQUALS_WHEN_IDLE("equals_when_idle"),
    NOT_EQUALS("not_equals"),

    /**
     * **按布纤登记分集合判期望光功率**（本插件对 §14.1 的扩展，见文件头"规格扩展"）。
     *
     * 语义（判据值 = [thresholdDbm]，即"无光"哨兵值）：
     *   · 该口**在布纤登记中**（`snapshot.topologies` 的 `oxc-port`）⇒ 期望**有光**（≠ 阀值）；
     *     实测无光 ⇒ FAIL（**LOS / 断纤**）。
     *   · 该口**不在登记中** ⇒ 期望**无光**（== 阀值）；
     *     实测有光 ⇒ FAIL（**意外 / 误插**）。
     *
     * ⚠️ 为什么不能用 [EQUALS_WHEN_IDLE] 表达：它的"空闲"是从**交叉成员**推出来的
     *    （不在任何 link 里 ⇒ 空闲 ⇒ 应当无光）。真机只读核查证伪了该推导：
     *    现场 `links`=0 而 `topologies`=126，**拓扑 126 口与带光 126 口完全重合**
     *    —— "已布纤、未开通"是常态，而带光与交叉是**两个独立事实**。
     *    照旧口径判会得到 **126 条误报**。
     */
    POWER_BY_FIBER_PRESENCE("power_by_fiber_presence"),

    /**
     * **该口是否在布纤登记（topologies）中**（本插件对 §14.1 的扩展）。
     *
     * ⚠️ 与 §14.1 的 `present_in_any_link` **不是**同一个判据：后者判"在不在交叉里"。
     *    "已使用/已布纤"的正确语义是 topologies 成员（维护侧裁决）——
     *    以 links 判"使用"会让极性选择的爆炸半径失真（现场 links=0 而 topologies=126）。
     */
    PRESENT_IN_TOPOLOGIES("present_in_topologies"),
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
enum class PortRole(
    val wireName: String,
) {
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
enum class MissingDataPolicy(
    val wire: String,
) {
    /** 报 DATA_MISSING（缺省；也是唯一"不替设备下结论"的取值）。 */
    REPORT("report"),

    /**
     * 按失败处理（宁可误报，也不放过）。
     *
     * ⚠️ 原来还有 `PASS`（缺失按通过处理），2026-11 已按**产品裁决**移除：
     *    「数据缺失是异常，不应视作 PASS」。
     *    理由不是偏好：`goal-V2.2.md:792` 明写「DATA_MISSING：字段为 null →
     *    **不得算 PASS 或 FAIL**」，而把缺失判成 PASS 恰恰是最危险的一种——
     *    没取到数据却让报告看起来"全绿"，运维据此下结论会漏掉真实故障。
     *    规格 §14.3 的示例里曾列出 `pass` 选项（`goal-V2.2.md:842`），此处**有意偏离**
     *    并以此注释为准（与 #12 从计划移除同一处理方式：偏离写在这里，不改冻结规格）。
     *    ⚠️ 现场配置里写了 `pass` 的，现在会**启动失败**并给出明确原因——
     *    响亮失败优于静默把它当成 report 或 pass。
     */
    FAIL("fail"),
    ;

    companion object {
        val WIRE_NAMES: List<String> = entries.map { it.wire }

        fun of(raw: String): MissingDataPolicy? = entries.firstOrNull { it.wire == raw.trim().lowercase() }
    }
}

/** 一条判据规则（kind + 阈值）。阈值单位恒为 dBm（§1.4-6 已在解析层归一化）。 */
data class PortRule(
    val kind: RuleKind,
    val thresholdDbm: Double,
) {
    /** 人可读的期望形态，进 [com.oecm.southbound.model.CheckResult.expected]。 */
    fun expectedText(): String =
        when (kind) {
            RuleKind.EQUALS_WHEN_IDLE -> "== ${dbmText(thresholdDbm)}"
            RuleKind.NOT_EQUALS -> "!= ${dbmText(thresholdDbm)}"
            RuleKind.POWER_BY_FIBER_PRESENCE ->
                "在布纤登记中 != ${dbmText(thresholdDbm)}；不在登记中 == ${dbmText(thresholdDbm)}"
            RuleKind.PRESENT_IN_TOPOLOGIES -> "在布纤登记（topologies）中"
        }

    /**
     * 本判据在该口的"布纤登记"事实上**期望有光**吗？
     *
     * ⚠️ 只有 [RuleKind.POWER_BY_FIBER_PRESENCE] 依赖 [registered]；
     *    另两个 kind 的期望与它无关（故 [accepts] 的单参重载是安全的）。
     */
    fun expectsLit(registered: Boolean): Boolean =
        when (kind) {
            RuleKind.EQUALS_WHEN_IDLE -> false // 空闲 ⇒ 无光
            RuleKind.NOT_EQUALS -> true // 常亮 / 必须有光
            RuleKind.POWER_BY_FIBER_PRESENCE -> registered
            RuleKind.PRESENT_IN_TOPOLOGIES -> registered
        }

    /** 判定单个实测值（不依赖布纤登记的 kind 用这个重载）。 */
    fun accepts(actualDbm: Double): Boolean = accepts(actualDbm, registered = false)

    /** 判定单个实测值；[registered] = 该口是否在布纤登记中。 */
    fun accepts(
        actualDbm: Double,
        registered: Boolean,
    ): Boolean = if (expectsLit(registered)) actualDbm != thresholdDbm else actualDbm == thresholdDbm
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
    fun matches(port: String): Boolean = port in exactPorts || (nameRegex?.matches(port) == true)
}

/** 角色 → 判据的替换（§14.3 `role_overrides`）。 */
data class RoleOverride(
    val roles: Set<PortRole>,
    val rule: PortRule,
)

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
    fun ruleFor(role: PortRole): PortRule = overrides.firstOrNull { role in it.roles }?.rule ?: baseRule
}

/**
 * 一个检查项的配置profile：把"读取器与检查项无关的部分"参数化。
 *
 * ⚠️ 为什么要有它：检查项 4（输出光功率）与检查项 3 的配置形状逐字相同（dBm 类 rule +
 *    where.port_role + role_overrides + cross_aware），差别只有三处**校验口径**：
 *      - 错误信息里点名的检查项编号（运维要能定位到哪一项配错了）；
 *      - 允许的 `rule.kind`（检查项 4 只允许 equals_when_idle，检查项 6 只允许 not_equals
 *        —— 抄错方向会得到一份**全反**的报告，故按项收紧是必要的防线）；
 *      - 是否允许 cross_aware（交叉感知只对空光判据有意义）。
 *    用 profile 而不是复制一份读取器：读取器里那些 §14.4 校验（闭集、scope 一致性、
 *    角色可产出、缺失策略）是四条检查项共用的红线，复制必然分叉。
 */
data class CheckConfigProfile(
    /** 错误信息里点名的检查项（如"检查项 4"）。 */
    val label: String = "检查项 3",
    /** 本项实现的 `rule.kind`（其余 kind 一律拒绝，并列出 §14.1 全集）。 */
    val allowedKinds: List<RuleKind> = RuleKind.entries.toList(),
    /**
     * 是否允许 `cross_aware`。
     *
     * ⚠️ 交叉感知是"不在交叉里 ⇒ 空闲 ⇒ 应当无光"这套推导的配套开关。
     *    真机证据证伪了该推导（见 [RuleKind.POWER_BY_FIBER_PRESENCE]），
     *    故按布纤登记分集合的项（#3）**拒绝**它：两者会给出互相矛盾的期望。
     */
    val allowCrossAware: Boolean = true,
    /**
     * 基础判据（`rule`，不是 override）**必须**是哪个 kind；null = 不限定。
     *
     * ⚠️ 只对 `rule` 生效，`role_overrides` 仍可自由使用 [allowedKinds] 里的其它 kind ——
     *    #3 正是这个形状：基础判据必须"按布纤登记分集合"，而 SR/MON 这类**常亮**端口
     *    用 override 换成 `not_equals`（例外集来自配置，不硬编码）。
     */
    val requiredBaseKind: RuleKind? = null,
    /** `where` 里"判不了但有明确原因"的键 → 解释文本（如 board_model）。 */
    val whereGaps: Map<String, String> = emptyMap(),
)

/**
 * 从 [CheckConfigView] 读取并校验配置。
 *
 * 只读 `raw()`：`get`/`getList` 是扁平视图，表达不了 `rule` / `role_overrides`
 * 这类嵌套结构，用它反而会把嵌套语义压平（"阈值来自哪条规则"就丢了）。
 */
object CheckConfigReader {
    fun read(
        view: CheckConfigView,
        profile: CheckConfigProfile = CheckConfigProfile(),
    ): CheckConfig = read(view.raw(), profile)

    fun read(
        raw: Map<String, Any?>,
        profile: CheckConfigProfile = CheckConfigProfile(),
    ): CheckConfig {
        val defaults = raw[CheckConfigKeys.DEFAULTS].asMapOrNull()
        val baseRule =
            parseRule(
                raw[CheckConfigKeys.RULE].asMapOrNull(),
                defaults,
                CheckConfigKeys.RULE,
                profile,
            )

        // 基础判据的 kind 若被 profile 限定（如 #3 必须"按布纤登记分集合"），在这里把住。
        // ⚠️ 只查 `rule`：override 换成别的 kind 是**正常用法**（#3 的 SR/MON 常亮就是这样）。
        profile.requiredBaseKind?.let { required ->
            if (baseRule.kind != required) {
                throw CheckConfigException(
                    "${CheckConfigKeys.RULE}.${CheckConfigKeys.KIND}=${baseRule.kind.wire} 不是 " +
                        "${profile.label} 的基础判据形态（必须是 ${required.wire}）。" +
                        "⚠️ 另两个 kind 描述的事实没错，但不适用于本项：真机证据表明" +
                        "「交叉成员」推不出该口该不该有光（现场 links=0 而 topologies=126）。" +
                        "要对某类角色换判据（例如哨兵/监控口常亮），请用 " +
                        "${CheckConfigKeys.ROLE_OVERRIDES}——例外集必须来自配置（§15 红线 4/5）。",
                )
            }
        }

        // ---- where（筛选）----
        val where = raw[CheckConfigKeys.WHERE].asMapOrNull()
        ConfigCommon.rejectUnsupportedWhereKeys(
            where,
            supported = setOf(CheckConfigKeys.PORT_ROLE),
            itemScopeText = "${profile.label} 是端口粒度（§14.2 subject=port），只支持 where.port_role。",
            knownGaps = profile.whereGaps,
        )
        val scopeRoles =
            where
                ?.get(CheckConfigKeys.PORT_ROLE)
                ?.let { ConfigCommon.parseRoleList(it, "${CheckConfigKeys.WHERE}.${CheckConfigKeys.PORT_ROLE}") }
                ?.toSet()
                ?: emptySet()

        // ---- role_overrides ----
        val overrides =
            raw[CheckConfigKeys.ROLE_OVERRIDES]
                .asListOrNull()
                .orEmpty()
                .mapIndexed { i, item ->
                    val path = "${CheckConfigKeys.ROLE_OVERRIDES}[$i]"
                    val node =
                        item.asMapOrNull()
                            ?: throw CheckConfigException("$path 必须是对象（形如 {port_role: [...], rule: {...}}）")
                    val rolesNode =
                        node[CheckConfigKeys.PORT_ROLE]
                            ?: throw CheckConfigException("$path 缺少 ${CheckConfigKeys.PORT_ROLE}")
                    val roles = ConfigCommon.parseRoleList(rolesNode, "$path.${CheckConfigKeys.PORT_ROLE}")
                    if (roles.isEmpty()) {
                        throw CheckConfigException("$path.${CheckConfigKeys.PORT_ROLE} 不得为空：空集永远不会命中任何端口")
                    }
                    RoleOverride(
                        roles,
                        parseRule(node[CheckConfigKeys.RULE].asMapOrNull(), defaults, "$path.rule", profile),
                    )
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
        val roleRules = ConfigCommon.parseRoleRules(raw[CheckConfigKeys.ROLE_RULES], CheckConfigKeys.ROLE_RULES)

        // §14.4-4：where 声明的角色必须"能产生"，否则该组端口永不被检查。
        ConfigCommon.assertRolesProducible(scopeRoles, roleRules)

        // ---- not_applicable_ports（§2 各检查项点名的"设计上无该叶"的口）----
        val notApplicable =
            ConfigCommon.parseNotApplicablePorts(
                raw[CheckConfigKeys.NOT_APPLICABLE_PORTS],
                CheckConfigKeys.NOT_APPLICABLE_PORTS,
            )

        // ---- defaults.missing_data_policy ----
        val policy = ConfigCommon.parseMissingDataPolicy(raw, defaults)

        val crossAware = raw[CheckConfigKeys.CROSS_AWARE].asBoolOrNull() ?: false
        if (crossAware && !profile.allowCrossAware) {
            throw CheckConfigException(
                "${CheckConfigKeys.CROSS_AWARE}=true 对 ${profile.label} 无效：交叉感知只作用于" +
                    "空光判据（kind=equals_when_idle，见 §2 的交叉感知分类规则）；" +
                    "本项是 not_equals（该有光的口），把交叉态套上去会让一条活跃交叉把" +
                    "「该有光却没光」这个真故障也一并跳过。请删掉该键。",
            )
        }

        return CheckConfig(
            baseRule = baseRule,
            scopeRoles = scopeRoles,
            overrides = overrides,
            crossAware = crossAware,
            roleRules = roleRules,
            notApplicablePorts = notApplicable,
            missingDataPolicy = policy,
        )
    }

    // ========================================================================
    // 子节点解析
    // ========================================================================

    private fun parseRule(
        node: Map<String, Any?>?,
        defaults: Map<String, Any?>?,
        path: String,
        profile: CheckConfigProfile,
    ): PortRule {
        if (node == null) {
            throw CheckConfigException(
                "缺少 $path：判据必须由配置给出（§15 红线 4）。本插件不提供代码内默认判据。",
            )
        }
        val kindRaw = node[CheckConfigKeys.KIND].asStringOrNull()?.trim().orEmpty()
        val allowedWire = profile.allowedKinds.map { it.wire }
        if (kindRaw.isEmpty()) {
            throw CheckConfigException(
                "$path.${CheckConfigKeys.KIND} 不得为空。§14.1 词汇表全集=${Section14_1Kinds.ALL}；" +
                    "${profile.label} 用 $allowedWire",
            )
        }
        val kind =
            RuleKind.of(kindRaw)?.takeIf { it in profile.allowedKinds } ?: throw CheckConfigException(
                "$path.${CheckConfigKeys.KIND}=$kindRaw 不在 ${profile.label} 实现的 kind " +
                    "$allowedWire 内。§14.1 词汇表全集=${Section14_1Kinds.ALL}——" +
                    "若这里出现 all_false / blacklist_absent 等，通常是把别的检查项的配置抄错了行；" +
                    "若出现本项另一个方向的 kind（检查项 4 要 equals_when_idle / 检查项 6 要 not_equals），" +
                    "抄错方向会得到一份全反的报告，故按项收紧。",
            )

        val fromRule = node[CheckConfigKeys.VALUE_DBM].asDoubleOrNull()
        val fromDefaults = defaults?.get(CheckConfigKeys.POWER_NO_LIGHT_DBM).asDoubleOrNull()
        val threshold =
            fromRule ?: fromDefaults ?: throw CheckConfigException(
                "$path.${CheckConfigKeys.VALUE_DBM} 缺省，且 defaults.${CheckConfigKeys.POWER_NO_LIGHT_DBM} " +
                    "也没有值。判据阈值只能来自配置（§15 红线 4）——本实现【没有】代码内默认值：" +
                    "把 -60.0 写进代码的后果是'改配置不生效'，而真机上判据值一旦不同，报出来的" +
                    "结论会整体反过来，且没有任何错误信息。",
            )

        return PortRule(kind, threshold)
    }
}
