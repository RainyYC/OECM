/*
 * OECM — plugin-checkitem
 * 检查项 1：单板配置/逻辑板（§2 表第 1 行）
 *
 * ============================================================================
 * 【§2 原文（逐字，不得改写判据）】
 *
 *   | 1 | 单板配置/逻辑板 ×6板型 / **10 个组件实例** |
 *     `components` / state/description（+config/name 存在） | == 板型码（§1.2 表） |
 *
 *   §1.2 的 6 板型 / 10 实例：
 *     TKP1OM256×1（OCS-1-1）· TKP1OMC×1（OCS-1-11）· TKP1CTU×2（MCU-1-71/72）·
 *     tkp1fanr×2（FAN-1-94/95）· tkp1fan×2（FAN-1-96/97）· tkp1pah×2（PSU-1-110/113）
 *   期望值形态 = `state/description` = 板型码（P1OM256 / P1OMC / P1CTU / P1FANR / P1FAN / P1PAH）。
 *
 * ============================================================================
 * 【判据为什么只能"按组件实例"给，而不能是一个 value】
 *
 * §14.3 给检查项 1 的写法是 `rule: { kind: equals, value: null }` 并注明
 * "value 由 §1.2 板型码表按槽位提供"。这是必然的：期望值有 6 种，实例有 10 个，
 * 而 §14.1 的 `equals` 只有一个字符串字段——单一 value 无法表达这张表。
 * 故本插件要求配置给出 `board_expectations[]`（组件名 → 期望板型码），并**拒绝**
 * `rule.value`：若静默采用一个 value，10 个实例里会有 9 个拿错的期望值比对，
 * 而报告只会显示"某几个板 FAIL"——看上去像设备问题，实际是配置被接受得不完整。
 *
 * ============================================================================
 * 【一处契约缺口：§2 的 "+config/name 存在" 目前无法实现】
 *
 * §13.2 的 `Component` 有 name/description/type/oper-status/properties…，
 * **没有** `config/name` 字段；解析器的 missingPaths 常量表里也没有
 * `config/name`（它只在读 property 名时被顺带用到，不作为独立叶记录）。
 * 故本项只实现"state/description == 板型码"这一半判据，并把这件事**显式**处理：
 *   - 配置里写 `require_config_name: true` → 当场拒绝运行，并说明缺口在哪，
 *     而不是"接受配置但静默不检查"（静默不检查的后果是运维以为子判据在生效）。
 * ============================================================================
 */
package com.oecm.checkitem

import com.oecm.plugin.CheckConfigView
import com.oecm.plugin.CheckContext
import com.oecm.southbound.model.CheckResult
import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.model.ComponentType
import com.oecm.southbound.model.DeviceSnapshot

/** 检查项 1 的插件身份（与本插件 jar 的清单文件逐字一致）。 */
object BoardConfigSpec {
    const val PLUGIN_ID: String = "plugin-checkitem-board-config"
    const val CHECK_ID: String = "1"
    const val CAPABILITY_NAME: String = "check-item.board-config"

    val PLUGIN: CheckItemPluginSpec = CheckItemPluginSpec(PLUGIN_ID, CHECK_ID, CAPABILITY_NAME)
}

/** 检查项 1 的配置键（`rule.kind` / `where.*` / `defaults.*` 复用 §14.3 的共用键）。 */
object BoardConfigKeys {
    const val WHERE = CheckConfigKeys.WHERE
    const val COMPONENT_TYPE = "component_type"

    /** 板型码表（**判据值的唯一来源**；§14.3 的 `value: null` 说的就是它）。 */
    const val EXPECTATIONS = "board_expectations"
    const val COMPONENT = "component"
    const val DESCRIPTION = "description"
    const val MODEL = "model"

    /** §14.4-6 的口径：实例数由"选出的组件集"决定，配置可显式钉住它以便自查。 */
    const val EXPECTED_COUNT = "expected_component_count"

    /** §2 点名的 `+config/name 存在` —— 见文件头"契约缺口"。 */
    const val REQUIRE_CONFIG_NAME = "require_config_name"
}

/** 一个板卡实例的期望（§1.2 表的一行）。 */
data class BoardExpectation(
    val component: String,
    /** 期望的板型码（`state/description`，如 P1OM256）。 */
    val expectedDescription: String,
    /** §1.2 的 MML 型号（TKP1OM256…）。可选：只用于报告可读性，不参与判定。 */
    val model: String? = null,
) {
    /** 报告里 `expected` 的文本。 */
    fun expectedText(): String = if (model == null) expectedDescription else "$expectedDescription（MML 型号 $model）"
}

/** 检查项 1 的配置（已校验）。 */
data class BoardConfig(
    /** 参与检查的组件类型（`where.component_type`）。空集 = 只查 `board_expectations` 点名的实例。 */
    val scopeTypes: Set<ComponentType>,
    /** 期望板型码表：组件名 → 期望。 */
    val expectations: Map<String, BoardExpectation>,
    /** 叶缺失时的处置策略（`missing_data_policy`）。 */
    val missingDataPolicy: MissingDataPolicy,
)

/** 检查项 1 的配置读取与校验（§14.4「启动即校验，失败即拒绝启动」）。 */
object BoardConfigReader {
    /**
     * `state/description` 的叶路径。
     *
     * ⚠️ 必须与解析器写入 `missingPaths` 的路径**逐字一致**
     *    （southbound-parse 的 `LeafPaths.STATE_DESCRIPTION = "state/description"`）。
     *    `LeafPaths` 是解析模块的 internal 常量，插件依赖不到（也不应依赖实现模块），
     *    故此处引用同一字面量并靠测试钉住（`BoardConfigCheckTest` 用它构造缺失）。
     */
    const val LEAF_DESCRIPTION: String = "state/description"

    /** §14.1 里本检查项实现的 kind（`equals`）。 */
    const val KIND: String = "equals"

    fun read(view: CheckConfigView): BoardConfig = read(view.raw())

    fun read(raw: Map<String, Any?>): BoardConfig {
        val defaults = raw[CheckConfigKeys.DEFAULTS].asMapOrNull()

        // ---- where（筛选）：本项是板卡粒度，故只认 component_type ----
        val where = raw[BoardConfigKeys.WHERE].asMapOrNull()
        ConfigCommon.rejectUnsupportedWhereKeys(
            where,
            supported = setOf(BoardConfigKeys.COMPONENT_TYPE),
            itemScopeText = "检查项 1 是板卡粒度（§14.2 subject=board），只支持 where.component_type。",
        )
        val scopeTypes =
            where
                ?.get(BoardConfigKeys.COMPONENT_TYPE)
                ?.let { parseComponentTypes(it, "${BoardConfigKeys.WHERE}.${BoardConfigKeys.COMPONENT_TYPE}") }
                ?.toSet()
                ?: emptySet()

        // ---- rule：本项只实现 equals，且期望值必须按实例给 ----
        val rule =
            raw[CheckConfigKeys.RULE].asMapOrNull()
                ?: throw CheckConfigException(
                    "缺少 ${CheckConfigKeys.RULE}：判据必须由配置给出（§15 红线 4）。" +
                        "检查项 1 的形态是 {kind: equals}，期望板型码按组件实例给在 " +
                        "${BoardConfigKeys.EXPECTATIONS}。",
                )
        val kindRaw = rule[CheckConfigKeys.KIND].asStringOrNull()?.trim().orEmpty()
        if (kindRaw.isEmpty()) {
            throw CheckConfigException(
                "${CheckConfigKeys.RULE}.${CheckConfigKeys.KIND} 不得为空。" +
                    "§14.1 词汇表全集=${Section14_1Kinds.ALL}；检查项 1 用 [$KIND]",
            )
        }
        if (kindRaw != KIND) {
            throw CheckConfigException(
                "${CheckConfigKeys.RULE}.${CheckConfigKeys.KIND}=$kindRaw 不是检查项 1 的判据形态（本项只实现 $KIND）。" +
                    "§14.1 词汇表全集=${Section14_1Kinds.ALL}——出现 all_false / equals_when_idle 等，" +
                    "通常是把别的检查项的配置抄错了行。",
            )
        }
        if (rule.containsKey(CheckConfigKeys.VALUE_DBM) || rule.containsKey(CheckConfigKeys.VALUE)) {
            throw CheckConfigException(
                "${CheckConfigKeys.RULE} 不得给出 value/value_dbm：检查项 1 的期望板型码是" +
                    "按组件实例的（§1.2 有 6 板型 / 10 实例），单一值只能表达其中一种。" +
                    "静默采用它会让其余实例拿错的期望值比对，报出来像设备问题、实际是配置问题。" +
                    "请用 ${BoardConfigKeys.EXPECTATIONS}[] 逐实例给出。",
            )
        }

        // ---- board_expectations（判据值的唯一来源）----
        val expectationsNode = raw[BoardConfigKeys.EXPECTATIONS].asListOrNull()
        if (expectationsNode.isNullOrEmpty()) {
            throw CheckConfigException(
                "缺少 ${BoardConfigKeys.EXPECTATIONS}：检查项 1 的期望板型码只能来自配置（§15 红线 4）。" +
                    "本实现【没有】任何代码内的板型码表——把 §1.2 的 P1OM256/P1OMC/… 写进代码的后果是" +
                    "换一台设备（板型不同）时全部误报，且改配置不生效。",
            )
        }
        val expectations = LinkedHashMap<String, BoardExpectation>()
        expectationsNode.forEachIndexed { i, item ->
            val path = "${BoardConfigKeys.EXPECTATIONS}[$i]"
            val node =
                item.asMapOrNull()
                    ?: throw CheckConfigException("$path 必须是对象（形如 {component: OCS-1-1, description: P1OM256}）")
            val component = node[BoardConfigKeys.COMPONENT].asStringOrNull()?.trim().orEmpty()
            if (component.isEmpty()) throw CheckConfigException("$path.${BoardConfigKeys.COMPONENT} 不得为空")
            val description = node[BoardConfigKeys.DESCRIPTION].asStringOrNull()?.trim().orEmpty()
            if (description.isEmpty()) {
                throw CheckConfigException(
                    "$path.${BoardConfigKeys.DESCRIPTION} 不得为空：期望板型码是本项的判据值，" +
                        "缺了它就等于「这个实例不判」——而「不判」与「通过」是不同结论（§15 红线 3）。",
                )
            }
            val model = node[BoardConfigKeys.MODEL].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            if (expectations.containsKey(component)) {
                throw CheckConfigException(
                    "$path.${BoardConfigKeys.COMPONENT}=$component 重复出现：同一实例两条期望值会让「哪条生效」" +
                        "取决于声明顺序（与 role_rules 的重复角色同类隐患）。",
                )
            }
            expectations[component] = BoardExpectation(component, description, model)
        }

        // §14.4-6：条数由"选出的组件实例"决定，配置可显式钉住它以便自查（不是硬编码 10）。
        val expectedCount = raw[BoardConfigKeys.EXPECTED_COUNT].asStringOrNull()?.trim()?.toIntOrNull()
        if (raw[BoardConfigKeys.EXPECTED_COUNT] != null && expectedCount == null) {
            throw CheckConfigException(
                "${BoardConfigKeys.EXPECTED_COUNT} 必须是整数（§14.4-6：按 §1.2 的组件实例计数，本机为 10）。",
            )
        }
        if (expectedCount != null && expectedCount != expectations.size) {
            throw CheckConfigException(
                "${BoardConfigKeys.EXPECTED_COUNT}=$expectedCount 与 ${BoardConfigKeys.EXPECTATIONS} 的" +
                    "实际条数 ${expectations.size} 不一致：这条键的作用就是让「少写了一行」当场暴露" +
                    "（§14.4-6 的静默失效：少一个实例 = 该板根本不被检查，而报告里没有任何 FAIL）。",
            )
        }

        // ---- 契约缺口：config/name 无法检查（见文件头）----
        if (raw[BoardConfigKeys.REQUIRE_CONFIG_NAME].asBoolOrNull() == true) {
            throw CheckConfigException(
                "${BoardConfigKeys.REQUIRE_CONFIG_NAME}=true 本插件无法执行：§2 检查项 1 的" +
                    "「+config/name 存在」子判据在 §13.2 的 Component 上没有可读字段" +
                    "（Component 只有 name/description/type/oper-status/properties…），" +
                    "解析器的 missingPaths 常量表里也没有 config/name。" +
                    "本项只实现「state/description == 板型码」。若该子判据要落地，" +
                    "需模型侧补字段或缺失路径常量——在此之前本插件拒绝接受一个它执行不了的配置。",
            )
        }

        return BoardConfig(
            scopeTypes = scopeTypes,
            expectations = expectations,
            missingDataPolicy = ConfigCommon.parseMissingDataPolicy(raw, defaults),
        )
    }

    /** `where.component_type` 的闭集校验（取值见 §1.2；`OTHER` 是未识别兜底，§11 B2）。 */
    private fun parseComponentTypes(
        node: Any?,
        pathPrefix: String,
    ): List<ComponentType> {
        val list =
            node.asListOrNull()
                ?: throw CheckConfigException("$pathPrefix 必须是组件类型列表（如 [OCS, CONTROLLER_CARD, FAN, POWER_SUPPLY]）")
        return list.mapIndexed { i, v ->
            val raw = v.asStringOrNull()?.trim().orEmpty()
            val parsed = ComponentType.fromYang(raw)
            if (parsed == null || raw.isEmpty()) {
                throw CheckConfigException(
                    "$pathPrefix[$i] 不是合法的组件类型：'$raw'。" +
                        "取值见 §1.2 与模型枚举 ComponentType=${ComponentType.entries.map { it.name }}。" +
                        "⚠️ OTHER 是「设备报了模型未收录的 type」的兜底（§11 B2）；" +
                        "把它写进 where.component_type 可以让这类组件进入检查范围，" +
                        "否则它们既不出现在结果里、也不报 FAIL。",
                )
            }
            parsed
        }
    }
}

/** 检查项 1 的判定（纯函数：只读快照与已校验配置）。 */
object BoardConfigJudge {
    const val CHECK_ID: String = BoardConfigSpec.CHECK_ID

    /**
     * 候选组件全集：`where.component_type` 选中的组件 ∪ `board_expectations` 点名的组件。
     *
     * ⚠️ 为什么要取并集：
     *  - 只看 type：某个板卡的 `state/type` 叶本次未返回时（解析层给 null 并记缺失），
     *    它会**整条消失**在结果里，而 §15 红线 3 要求"跳过/缺失"必须被记录；
     *  - 只看配置表：设备上多出来一块没在表里的板卡就永远不会被发现。
     */
    fun universe(
        snapshot: DeviceSnapshot,
        config: BoardConfig,
    ): List<String> =
        (
            snapshot.components.filter { it.type != null && it.type in config.scopeTypes }.map { it.name } +
                config.expectations.keys
        ).distinct()
            .sorted()

    fun run(
        snapshot: DeviceSnapshot,
        config: BoardConfig,
    ): List<CheckResult> = universe(snapshot, config).map { judge(it, snapshot, config) }

    fun judge(
        name: String,
        snapshot: DeviceSnapshot,
        config: BoardConfig,
    ): CheckResult {
        val expectation = config.expectations[name]
        val component = snapshot.component(name)

        // ---- 1. 配置期望的实例本次不在快照里 ----
        // ⚠️ 这是 DATA_MISSING 而不是 FAIL：§13.1 的口径是"节点不存在 = 未知"，
        //    与"读到值但值不对"是两回事（后者才是 FAIL）。整机快照也可能只取到一部分。
        if (component == null) {
            return ConfigCommon.applyMissingPolicy(
                config.missingDataPolicy,
                CHECK_ID,
                name,
                "配置在 ${BoardConfigKeys.EXPECTATIONS} 里点名了该实例，但本次快照里没有这个组件" +
                    "（期望板型码=${expectation?.expectedDescription}）。" +
                    "按 §13.1「节点不存在 = 未知」落缺失处置，而不是判 FAIL（FAIL 表示读到了值但值不对）",
            )
        }

        // ---- 2. 配置未覆盖该实例 → 本项无法判定期望值（显式记录，不静默）----
        if (expectation == null) {
            return CheckResult(
                checkId = CHECK_ID,
                subject = name,
                status = CheckStatus.SKIPPED_ROLE,
                detail =
                    "该组件被 ${BoardConfigKeys.WHERE}.${BoardConfigKeys.COMPONENT_TYPE} 选中，" +
                        "但 ${BoardConfigKeys.EXPECTATIONS} 里没有它的期望板型码 → 本项无法判定。" +
                        "⚠️ 必须显式记录而不是悄悄跳过（§15 红线 3）：少一个实例 = 该板根本不被检查，" +
                        "而报告里没有任何 FAIL。请补配置。",
            )
        }

        // ---- 3. 取 state/description ----
        val actual = component.description
        if (actual == null) {
            val recorded = snapshot.isMissing(name, BoardConfigReader.LEAF_DESCRIPTION)
            val reason =
                if (recorded) {
                    "叶 ${BoardConfigReader.LEAF_DESCRIPTION} 本次未返回（已记入 missingPaths）"
                } else {
                    "叶 ${BoardConfigReader.LEAF_DESCRIPTION} 的值为 null，但未记入 missingPaths" +
                        "（解析器与模型的缺失语义不一致，属需要上游修的观察）"
                }
            return ConfigCommon.applyMissingPolicy(
                config.missingDataPolicy,
                CHECK_ID,
                name,
                "数据缺失：$reason。期望板型码=${expectation.expectedDescription}。" +
                    "⚠️ 缺失【不得】用占位值代替（§13.1-2）：节点不存在与「值是某个板型码」是两回事。",
            )
        }

        // ---- 4. 比较（期望值来自配置，逐实例）----
        val pass = actual == expectation.expectedDescription
        return CheckResult(
            checkId = CHECK_ID,
            subject = name,
            status = if (pass) CheckStatus.PASS else CheckStatus.FAIL,
            expected = expectation.expectedText(),
            actual = actual,
            detail =
                "板型码判据来自配置的 ${BoardConfigKeys.EXPECTATIONS}（§15 红线 4：代码里没有 §1.2 的板型码表）" +
                    "；组件类型=${component.type?.name ?: "未返回"}；判据 kind=${BoardConfigReader.KIND}",
        )
    }
}

/**
 * 检查项 1 插件：单板配置/逻辑板。
 *
 * 只实现 [evaluate]；生命周期（半启动 onStop、未 STARTED 拒绝执行、卸载不留引用）
 * 由 [BaseCheckItemPlugin] 统一保证（§6.3）。
 */
class BoardConfigCheckItem : BaseCheckItemPlugin() {
    /**
     * 本项实现的 `rule.kind`（宿主据此放行 §14.4-2 的词汇表校验，见 [com.oecm.plugin.CheckItem.ruleKinds]）。
     *
     * 检查项 "1"：本项只实现 §14.1 的 `equals`（期望板型码逐实例给在 `board_expectations`）。
     *
     * ⚠️ 与 [configKeys] 同形的契约：**声明了就必须真的用**（否则宿主的校验会说谎）、
     *    **用了就必须声明**（否则合法配置在启动期被拒，插件装了却用不了自己的判据）。
     */
    override val ruleKinds: Set<String> = setOf("equals")

    /**
     * §14 check 节里本检查项会读取的键（`CheckItem.configKeys` 契约）。
     *
     * ⚠️ 由**实际读取**推导，不是凭印象：测试用记录视图跑一遍本检查项，
     *    断言"读到的 ⊆ 声明的"（见 `ConfigKeyDeclarationTest`）。
     *    漏报比多报糟——漏报会让宿主的 §14 校验把**合法键**报成「不认识」，
     *    而一旦未知键被收紧成错误，合法配置会在启动期被拒。
     */
    override val configKeys: Set<String> =
        setOf(
            "board_expectations", // 组件名 → 期望板型码（判据值的唯一来源，§14.3 检查项 1）
            "expected_component_count", // §14.4-6 的实例数校验（按选出的实例集比，不是硬编码 10）
            "require_config_name", // 要求 config/name 子判据（§2 的契约缺口，见该检查项 KDoc）
            "missing_data_policy", // 叶缺失时的处置策略（也可由 defaults 提供）
        )

    override val spec: CheckItemPluginSpec get() = BoardConfigSpec.PLUGIN

    override fun evaluate(ctx: CheckContext): List<CheckResult> =
        BoardConfigJudge.run(ctx.snapshot, BoardConfigReader.read(ctx.config))
}
