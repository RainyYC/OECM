/*
 * OECM — plugin-checkitem
 * 检查项 2：单板工作状态（§2 表第 2 行）
 *
 * ============================================================================
 * 【§2 原文（逐字，不得改写判据）】
 *
 *   | 2 | 单板工作状态 ×6板型 / **10 个组件实例** |
 *     `components` / state/oper-status | == oc-platform-types:ACTIVE |
 *
 * ============================================================================
 * ⚠️⚠️ 【本项有一个真机阻塞，必须由配置裁决：§11.2-B2】
 *
 *   §11.2 未验证项 B2：「`oper-status` 全集未知 —— 仅见 `ACTIVE`。
 *     检查项 2 应判 `== ACTIVE` 还是 `∈ 白名单`？」
 *
 *   文档在**问**，不是在答。故本插件**不自行裁决**，而是把"判据值 + 比较方式"
 *   都做成配置项：
 *
 *     rule: { kind: equals,       value: "oc-platform-types:ACTIVE" }   # 判 == ACTIVE
 *     rule: { kind: in_whitelist, values: [oc-platform-types:ACTIVE] }  # 判 ∈ 白名单
 *
 *   两种写法在"设备只报 ACTIVE"时结论相同，但在设备报出其它合法状态时结论相反：
 *   `equals` 会 FAIL，`in_whitelist` 会 PASS。这正是 B2 未闭环前无法代为回答的地方。
 *   缺 `kind`（或对应的取值）→ **拒绝运行**，不猜、不回落默认值（§15 红线 4）。
 *
 *   ⚠️ `in_whitelist` 不在 §14.1 的 kind 闭集里（§14.1 给检查项 2 的只有 `equals`）。
 *      §14.3 的原文注释其实指明了方向：「若将来发现合法非 ACTIVE 值，改为白名单 kind」。
 *      故这里把它作为**插件侧提出的 schema 补充**（与检查项 3 的 role_rules 同类），
 *      需要引擎侧透传；B2 闭环后应把选定的形态回填进 §14.1/§14.3。
 *   ⚠️ 解析层的相关语义（读一下能少走弯路）：`oper-status` 取值**不被模型收录**时，
 *      解析器按 §11 B2 记缺失并给 null（不是 UNKNOWN）→ 本项落 DATA_MISSING。
 *      故"白名单里有、但模型不认识"的值不会误判成 PASS。这是刻意保住的防线。
 * ============================================================================
 */
package com.oecm.checkitem

import com.oecm.plugin.CheckConfigView
import com.oecm.plugin.CheckContext
import com.oecm.southbound.model.CheckResult
import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.model.ComponentType
import com.oecm.southbound.model.DeviceSnapshot
import com.oecm.southbound.model.OperStatus

/** 检查项 2 的插件身份（与本插件 jar 的清单文件逐字一致）。 */
object BoardStatusSpec {
    const val PLUGIN_ID: String = "plugin-checkitem-board-status"
    const val CHECK_ID: String = "2"
    const val CAPABILITY_NAME: String = "check-item.board-status"

    val PLUGIN: CheckItemPluginSpec = CheckItemPluginSpec(PLUGIN_ID, CHECK_ID, CAPABILITY_NAME)
}

/** 检查项 2 的配置键。 */
object BoardStatusKeys {
    const val WHERE = CheckConfigKeys.WHERE
    const val COMPONENT_TYPE = "component_type"

    /** 显式组件清单（可选）：用于把 `state/type` 叶本次未返回的板卡也纳入范围。 */
    const val COMPONENTS = "board_components"

    /** §14.4-6 的口径：实例数由"选出的组件集"决定，配置可显式钉住它以便自查。 */
    const val EXPECTED_COUNT = "expected_component_count"

    /** §14.1 的 kind：`equals`（判 == 单值）。 */
    const val KIND_EQUALS: String = "equals"

    /**
     * **插件侧补充的 kind**：`in_whitelist`（判 ∈ 白名单）。
     *
     * ⚠️ [待验] §11.2-B2：本项该用 `equals` 还是 `in_whitelist` 尚未由真机事实裁决，
     *    故两种都实现、由配置选择；`in_whitelist` 尚未进入 §14.1 闭集，需引擎侧透传。
     */
    const val KIND_IN_WHITELIST: String = "in_whitelist"

    const val VALUES: String = "values"
}

/** `state/oper-status` 的叶路径（与解析器 `LeafPaths.STATE_OPER_STATUS` 逐字一致）。 */
const val OPER_STATUS_LEAF_PATH: String = "state/oper-status"

/**
 * 检查项 2 的判据（比较方式由配置裁决，见文件头的 §11.2-B2 说明）。
 */
sealed interface OperStatusRule {
    /** 判定一个实测状态是否满足判据。 */
    fun accepts(status: OperStatus): Boolean

    /** 报告里的 `expected` 文本。 */
    fun expectedText(): String

    /** `== 单值`。 */
    data class Equals(
        val expected: OperStatus,
    ) : OperStatusRule {
        override fun accepts(status: OperStatus): Boolean = status == expected

        override fun expectedText(): String = "== ${yangOf(expected)}"
    }

    /** `∈ 白名单`（插件侧补充的判据形态；[待验] §11.2-B2）。 */
    data class InWhitelist(
        val allowed: Set<OperStatus>,
    ) : OperStatusRule {
        override fun accepts(status: OperStatus): Boolean = status in allowed

        override fun expectedText(): String = "∈ {${allowed.map { yangOf(it) }.sorted().joinToString(", ")}}"
    }

    companion object {
        /** 回显出配置里那种带命名空间前缀的写法（报告可读性；比较用枚举本身）。 */
        fun yangOf(status: OperStatus): String = "oc-platform-types:${status.name}"
    }
}

/** 检查项 2 的配置（已校验）。 */
data class BoardStatusConfig(
    val scopeTypes: Set<ComponentType>,
    val explicitComponents: Set<String>,
    val rule: OperStatusRule,
    val missingDataPolicy: MissingDataPolicy,
)

/** 检查项 2 的配置读取与校验（§14.4「启动即校验，失败即拒绝启动」）。 */
object BoardStatusReader {
    /** §14.1 中本检查项实现的 kind（含插件侧补充的一项）。 */
    val IMPLEMENTED_KINDS: List<String> = listOf(BoardStatusKeys.KIND_EQUALS, BoardStatusKeys.KIND_IN_WHITELIST)

    fun read(view: CheckConfigView): BoardStatusConfig = read(view.raw())

    fun read(raw: Map<String, Any?>): BoardStatusConfig {
        val defaults = raw[CheckConfigKeys.DEFAULTS].asMapOrNull()

        val where = raw[BoardStatusKeys.WHERE].asMapOrNull()
        ConfigCommon.rejectUnsupportedWhereKeys(
            where,
            supported = setOf(BoardStatusKeys.COMPONENT_TYPE),
            itemScopeText = "检查项 2 是板卡粒度（§14.2 subject=board），只支持 where.component_type。",
        )
        val scopeTypes =
            where
                ?.get(BoardStatusKeys.COMPONENT_TYPE)
                ?.let { parseComponentTypes(it, "${BoardStatusKeys.WHERE}.${BoardStatusKeys.COMPONENT_TYPE}") }
                ?.toSet()
                ?: emptySet()

        val explicit =
            raw[BoardStatusKeys.COMPONENTS]
                .asStringListOrNull("${BoardStatusKeys.WHERE}.${BoardStatusKeys.COMPONENTS}")
                .orEmpty()
                .toSet()

        val ruleNode =
            raw[CheckConfigKeys.RULE].asMapOrNull()
                ?: throw CheckConfigException(
                    "缺少 ${CheckConfigKeys.RULE}：判据必须由配置给出（§15 红线 4）。" +
                        "检查项 2 的形态是 {kind: equals, value: \"oc-platform-types:ACTIVE\"} 或 " +
                        "{kind: in_whitelist, values: [...]}。⚠️ [待验] §11.2-B2：oper-status 全集未知，" +
                        "用单值还是白名单必须由配置裁决——本实现不代为选择，也不提供默认值。",
                )
        val kindRaw = ruleNode[CheckConfigKeys.KIND].asStringOrNull()?.trim().orEmpty()
        if (kindRaw.isEmpty()) {
            throw CheckConfigException(
                "${CheckConfigKeys.RULE}.${CheckConfigKeys.KIND} 不得为空。" +
                    "§14.1 词汇表全集=${Section14_1Kinds.ALL}；检查项 2 用 $IMPLEMENTED_KINDS" +
                    "（⚠️ [待验] §11.2-B2：oper-status 全集未知，比较方式必须显式给出）",
            )
        }

        val rule =
            when (kindRaw) {
                BoardStatusKeys.KIND_EQUALS -> {
                    if (ruleNode.containsKey(BoardStatusKeys.VALUES)) {
                        throw CheckConfigException(
                            "${CheckConfigKeys.RULE}.${BoardStatusKeys.VALUES} 与 kind=$kindRaw 冲突：" +
                                "equals 只接受一个 ${CheckConfigKeys.VALUE}；同时给 values 会让「到底按哪个判」取决于实现" +
                                "（[待验] §11.2-B2 的两种形态必须二选一）。",
                        )
                    }
                    val rawValue = ruleNode[CheckConfigKeys.VALUE].asStringOrNull()?.trim().orEmpty()
                    if (rawValue.isEmpty()) {
                        throw CheckConfigException(
                            "${CheckConfigKeys.RULE}.${CheckConfigKeys.VALUE} 缺省（kind=$kindRaw 需要它）。" +
                                "判据值只能来自配置（§15 红线 4）——本实现【没有】代码内的 ACTIVE 常量：" +
                                "把 oc-platform-types:ACTIVE 写进代码的后果是「设备改了状态取值就改不动」，" +
                                "且报告结论会整体反过来而没有任何错误信息。",
                        )
                    }
                    OperStatusRule.Equals(parseStatus(rawValue, "${CheckConfigKeys.RULE}.${CheckConfigKeys.VALUE}"))
                }

                BoardStatusKeys.KIND_IN_WHITELIST -> {
                    if (ruleNode.containsKey(CheckConfigKeys.VALUE)) {
                        throw CheckConfigException(
                            "${CheckConfigKeys.RULE}.${CheckConfigKeys.VALUE} 与 kind=$kindRaw 冲突：" +
                                "in_whitelist 用 ${BoardStatusKeys.VALUES}[]；同时给 value 会导致「按哪个判」不确定。",
                        )
                    }
                    val allowed =
                        ruleNode[BoardStatusKeys.VALUES].asListOrNull()
                            ?: throw CheckConfigException(
                                "${CheckConfigKeys.RULE}.${BoardStatusKeys.VALUES} 缺省（kind=$kindRaw 需要它）。" +
                                    "⚠️ [待验] §11.2-B2：白名单的成员同样只能来自配置。",
                            )
                    if (allowed.isEmpty()) {
                        throw CheckConfigException(
                            "${CheckConfigKeys.RULE}.${BoardStatusKeys.VALUES} 不得为空：" +
                                "空白名单会让所有板卡都 FAIL（而运维以为自己只是「还没填」）。",
                        )
                    }
                    OperStatusRule.InWhitelist(
                        allowed
                            .mapIndexed { i, v ->
                                val s = v.asStringOrNull()?.trim().orEmpty()
                                if (s.isEmpty()) {
                                    throw CheckConfigException(
                                        "${CheckConfigKeys.RULE}.${BoardStatusKeys.VALUES}[$i] 是空字符串",
                                    )
                                }
                                parseStatus(s, "${CheckConfigKeys.RULE}.${BoardStatusKeys.VALUES}[$i]")
                            }.toSet(),
                    )
                }

                else -> throw CheckConfigException(
                    "${CheckConfigKeys.RULE}.${CheckConfigKeys.KIND}=$kindRaw 不在检查项 2 实现的 kind " +
                        "$IMPLEMENTED_KINDS 内。§14.1 词汇表全集=${Section14_1Kinds.ALL}——" +
                        "若这里出现 equals_when_idle / all_false 等，通常是把别的检查项的配置抄错了行；" +
                        "若出现 whitelist 之类的别名，请改用 ${BoardStatusKeys.KIND_IN_WHITELIST}。" +
                        "⚠️ [待验] §11.2-B2：本项的比较方式是待裁决项，不接受未实现的写法。",
                )
            }

        val expectedCount = raw[BoardStatusKeys.EXPECTED_COUNT].asStringOrNull()?.trim()?.toIntOrNull()
        if (raw[BoardStatusKeys.EXPECTED_COUNT] != null && (expectedCount == null || expectedCount <= 0)) {
            throw CheckConfigException(
                "${BoardStatusKeys.EXPECTED_COUNT} 必须是正整数（§14.4-6：按 §1.2 的组件实例计数，本机为 10）。",
            )
        }

        return BoardStatusConfig(
            scopeTypes = scopeTypes,
            explicitComponents = explicit,
            rule = rule,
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
                        "取值见 §1.2 与模型枚举 ComponentType=${ComponentType.entries.map { it.name }}。",
                )
            }
            parsed
        }
    }

    /**
     * 解析配置里的一个状态取值（容忍 `oc-platform-types:` 前缀，大小写不敏感）。
     *
     * ⚠️ 只接受模型 `OperStatus` 收录的值：写进配置却不在模型里的取值**不能**放行——
     *    解析层遇到这种取值会记缺失并给 null（§11 B2），于是配置里那条白名单条目
     *    永远无法命中，而报告里只看得到 DATA_MISSING。当场拒绝比让它静默失效好。
     */
    private fun parseStatus(
        raw: String,
        path: String,
    ): OperStatus =
        OperStatus.fromYang(raw) ?: throw CheckConfigException(
            "$path=$raw 不是模型 OperStatus 收录的取值 ${OperStatus.entries.map { it.name }}。" +
                "⚠️ [待验] §11.2-B2：设备侧 oper-status 全集未知；若真机上确实存在这个合法取值，" +
                "需先把它补进 §13.2 的 OperStatus（模型是唯一权威），再写进配置——" +
                "否则解析层会给 null（记缺失），本项的判据永远命不中它。",
        )
}

/** 检查项 2 的判定（纯函数：只读快照与已校验配置）。 */
object BoardStatusJudge {
    const val CHECK_ID: String = BoardStatusSpec.CHECK_ID

    /**
     * 候选组件全集：`where.component_type` 选中的组件 ∪ 显式点名的组件。
     *
     * ⚠️ 并集的意义：`state/type` 叶本次未返回的板卡（解析层给 null）不会被类型筛选命中，
     *    若只按类型选，它会**整条消失**——而 §15 红线 3 要求跳过/缺失必须被记录。
     *    把它的名字写进 `board_components` 就能让它落 DATA_MISSING 而不是消失。
     */
    fun universe(
        snapshot: DeviceSnapshot,
        config: BoardStatusConfig,
    ): List<String> =
        (
            snapshot.components.filter { it.type != null && it.type in config.scopeTypes }.map { it.name } +
                config.explicitComponents
        ).distinct()
            .sorted()

    fun run(
        snapshot: DeviceSnapshot,
        config: BoardStatusConfig,
    ): List<CheckResult> = universe(snapshot, config).map { judge(it, snapshot, config) }

    fun judge(
        name: String,
        snapshot: DeviceSnapshot,
        config: BoardStatusConfig,
    ): CheckResult {
        val component =
            snapshot.component(name)
                ?: return ConfigCommon.applyMissingPolicy(
                    config.missingDataPolicy,
                    CHECK_ID,
                    name,
                    "配置点名了该实例（${BoardStatusKeys.COMPONENTS}），但本次快照里没有这个组件。" +
                        "按 §13.1「节点不存在 = 未知」落缺失处置，而不是判 FAIL",
                )

        val status = component.operStatus
        if (status == null) {
            val recorded = snapshot.isMissing(name, OPER_STATUS_LEAF_PATH)
            val reason =
                if (recorded) {
                    "叶 $OPER_STATUS_LEAF_PATH 本次未返回，或取值不被模型收录" +
                        "（§11.2-B2：oper-status 全集未知；解析层对未识别取值记为缺失并给 null，" +
                        "以免把它当成一个正常状态比较）"
                } else {
                    "叶 $OPER_STATUS_LEAF_PATH 的值为 null，但未记入 missingPaths" +
                        "（解析器与模型的缺失语义不一致，属需要上游修的观察）"
                }
            return ConfigCommon.applyMissingPolicy(
                config.missingDataPolicy,
                CHECK_ID,
                name,
                "数据缺失：$reason。判据=${config.rule.expectedText()}（来自配置）",
            )
        }

        val pass = config.rule.accepts(status)
        return CheckResult(
            checkId = CHECK_ID,
            subject = name,
            status = if (pass) CheckStatus.PASS else CheckStatus.FAIL,
            expected = config.rule.expectedText(),
            actual = OperStatusRule.yangOf(status),
            detail =
                "判据来自配置（§15 红线 4：代码里没有 ACTIVE 常量）：" +
                    "kind=${kindWireOf(config.rule)}；⚠️ [待验] §11.2-B2——设备侧 oper-status 全集未知，" +
                    "比较方式（== 单值 / ∈ 白名单）由配置裁决，B2 闭环后应回填 §14.1/§14.3",
        )
    }

    private fun kindWireOf(rule: OperStatusRule): String =
        when (rule) {
            is OperStatusRule.Equals -> BoardStatusKeys.KIND_EQUALS
            is OperStatusRule.InWhitelist -> BoardStatusKeys.KIND_IN_WHITELIST
        }
}

/**
 * 检查项 2 插件：单板工作状态。
 *
 * 只实现 [evaluate]；生命周期由 [BaseCheckItemPlugin] 统一保证（§6.3）。
 */
class BoardStatusCheckItem : BaseCheckItemPlugin() {
    /**
     * 本项实现的 `rule.kind`（宿主据此放行 §14.4-2 的词汇表校验，见 [com.oecm.plugin.CheckItem.ruleKinds]）。
     *
     * 检查项 "2"：§14.1 给本项的是 `equals`；**`in_whitelist` 是本插件补充的 kind**（判 "oper-status ∈ 白名单"）。
     * ⚠️ 它此前**装不上**：宿主 §14.4-2 只认 §14.1 的已知集，于是"插件实现了 yet 配置写不出来"
     *    ——配置一旦写 `in_whitelist` 就在启动期被拒（插件自己的测试绕过了宿主，所以没暴露）。
     *    这正是本声明机制存在的第二个理由（第一个是 §3 要的新判据）。
     *
     * ⚠️ 与 [configKeys] 同形的契约：**声明了就必须真的用**（否则宿主的校验会说谎）、
     *    **用了就必须声明**（否则合法配置在启动期被拒，插件装了却用不了自己的判据）。
     */
    override val ruleKinds: Set<String> = setOf("equals", "in_whitelist")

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
            "board_components", // 参与检查的板卡组件名单（判据来源）
            "expected_component_count", // 实例数校验（§14.4-6）
            "missing_data_policy", // 叶缺失时的处置策略
        )

    override val spec: CheckItemPluginSpec get() = BoardStatusSpec.PLUGIN

    override fun evaluate(ctx: CheckContext): List<CheckResult> =
        BoardStatusJudge.run(ctx.snapshot, BoardStatusReader.read(ctx.config))
}
