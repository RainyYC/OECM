/*
 * NMLite — plugin-checkitem
 * 检查项 11：TKP1OMC 光口使用（§2 表第 11 行）
 *
 * ============================================================================
 * 【§2 原文（逐字，不得改写判据）】
 *
 *   | 11 | TKP1OMC 光口使用 | **`links`**（ns=urn:huawei:params:xml:ns:yang:oxc-cross，
 *        独立数据根，与 components 并列） | 在任一 link 的 src 或 dst 中即视为"已使用" |
 *
 * ⚠️ 数据源**不是** `components`：本项读 [DeviceSnapshot.crossLinks]（§2 的"数据根说明"
 *    明确写了 3 个数据根，检查项 7 在 system、检查项 11 在 links）。
 *    判定复用 southbound-model 的 [CrossClassifier.isPortUsed]（§13.2 已为此定义了它，
 *    并要求建双向索引——list 的 key 是 src-port，只按 key 索引会漏掉"仅作 dst 出现"的口）。
 *
 * ⚠️ "links 不可用"不由本项处理：引擎在 links 取不到时**拒绝产出快照**
 *    （CrossLinksUnavailableException），本项拿到的快照里 links 一定是确定事实。
 *    但 **links 为空表**是确定事实（= 无任何交叉），本项必须给出明确结论而不是崩。
 *
 * ============================================================================
 * ⚠️⚠️ 【判据极性：§2 没有定义，本实现不自行裁决】
 *
 *   §2 只说"在任一 link 中即视为已使用"，**没说**"不在任何 link 中"该判什么：
 *   是 `FAIL`（发现闲置/误配）还是"跳过"？两种解释都会改变报告结论的语义：
 *   当前生产设备 `links=0`（§4.5），选 `fail` 会产出 284 条 FAIL，
 *   选 `skip` 会产出 284 条 SKIPPED_ROLE —— 都不是"看起来中性"的结果。
 *
 *   故本项把它做成**必填配置** `rule.when_unused: fail | skip`：缺了就**拒绝运行**
 *   （不猜、不回落默认值），并在三处标注 `[待验] §2 未定义"未使用"的处置`：
 *   文件头、校验消息、每条结果的 detail。文档侧裁决后再收窄 schema。
 * ============================================================================
 */
package com.nmlite.checkitem

import com.nmlite.plugin.CheckConfigView
import com.nmlite.plugin.CheckContext
import com.nmlite.southbound.model.CheckResult
import com.nmlite.southbound.model.CheckStatus
import com.nmlite.southbound.model.CrossClassifier
import com.nmlite.southbound.model.DeviceSnapshot

/** 检查项 11 的插件身份（与本插件 jar 的清单文件逐字一致）。 */
object PortUsageSpec {
    const val PLUGIN_ID: String = "plugin-checkitem-port-usage"
    const val CHECK_ID: String = "11"
    const val CAPABILITY_NAME: String = "check-item.port-usage"

    val PLUGIN: CheckItemPluginSpec = CheckItemPluginSpec(PLUGIN_ID, CHECK_ID, CAPABILITY_NAME)
}

/** 检查项 11 的配置键。 */
object PortUsageKeys {
    const val WHERE = CheckConfigKeys.WHERE

    /** §14.1 的 kind：`present_in_any_link`。 */
    const val KIND_PRESENT_IN_ANY_LINK: String = "present_in_any_link"

    /**
     * **插件侧补充的键**（§2 未定义，见文件头）：`rule.when_unused` ∈ {fail, skip}。
     *
     * ⚠️ [待验] §2 只说"在任一 link 的 src/dst 中即已使用"，未定义"未使用"的处置；
     *    本实现不自行裁决，要求配置显式给出。
     */
    const val WHEN_UNUSED: String = "when_unused"

    /** 未使用 ⇒ FAIL（把它当作闲置/误配来发现）。 */
    const val UNUSED_FAIL: String = "fail"

    /** 未使用 ⇒ SKIPPED_ROLE（只记录"未使用"这一事实，不判故障）。 */
    const val UNUSED_SKIP: String = "skip"

    /** [待验] 标注（三处共用同一段文案）。 */
    const val PENDING_POLARITY: String =
        "[待验] §2 未定义「未使用」的处置：原文只说「在任一 link 的 src 或 dst 中即视为已使用」。"
}

/** 未使用端口的处置（**必须**由配置给出，见 [PortUsageKeys.WHEN_UNUSED]）。 */
enum class UnusedPolarity(val wire: String) {
    FAIL(PortUsageKeys.UNUSED_FAIL),
    SKIP(PortUsageKeys.UNUSED_SKIP),
    ;

    companion object {
        val WIRE_NAMES: List<String> = entries.map { it.wire }

        fun of(raw: String?): UnusedPolarity? = entries.firstOrNull { it.wire == raw?.trim() }
    }
}

/** 检查项 11 的配置（已校验）。 */
data class PortUsageConfig(
    /** 可选：只判这些角色（缺省 = 全部光口）。 */
    val scopeRoles: Set<PortRole>,
    /** 角色判定规则（仅当 [scopeRoles] 非空时必需）。 */
    val roleRules: List<RoleRule>,
    val notApplicablePorts: Set<String>,
    /** 未使用端口的处置（**必填**，见文件头的 [待验] 说明）。 */
    val unusedPolarity: UnusedPolarity,
) {
    val scopeText: String get() = scopeRoles.map { it.wireName }.sorted().joinToString(",")

    fun roleOf(port: String): PortRole? = ConfigCommon.roleOf(port, roleRules)
}

/** 检查项 11 的配置读取与校验（§14.4「启动即校验，失败即拒绝启动」）。 */
object PortUsageReader {

    fun read(view: CheckConfigView): PortUsageConfig = read(view.raw())

    fun read(raw: Map<String, Any?>): PortUsageConfig {
        val where = raw[PortUsageKeys.WHERE].asMapOrNull()
        ConfigCommon.rejectUnsupportedWhereKeys(
            where,
            supported = setOf(CheckConfigKeys.PORT_ROLE),
            itemScopeText = "检查项 11 是**端口粒度**（§14.2 subject=port），只支持 where.port_role。",
            knownGaps = mapOf("board_model" to ConfigCommon.BOARD_MODEL_GAP),
        )
        val scopeRoles = where?.get(CheckConfigKeys.PORT_ROLE)
            ?.let { ConfigCommon.parseRoleList(it, "${PortUsageKeys.WHERE}.${CheckConfigKeys.PORT_ROLE}") }
            ?.toSet()
            ?: emptySet()

        val ruleNode = raw[CheckConfigKeys.RULE].asMapOrNull()
            ?: throw CheckConfigException(
                "缺少 ${CheckConfigKeys.RULE}：判据必须由配置给出（§15 红线 4）。" +
                    "检查项 11 的形态是 {kind: ${PortUsageKeys.KIND_PRESENT_IN_ANY_LINK}, " +
                    "${PortUsageKeys.WHEN_UNUSED}: ${UnusedPolarity.WIRE_NAMES}}。",
            )
        val kindRaw = ruleNode[CheckConfigKeys.KIND].asStringOrNull()?.trim().orEmpty()
        if (kindRaw != PortUsageKeys.KIND_PRESENT_IN_ANY_LINK) {
            throw CheckConfigException(
                "${CheckConfigKeys.RULE}.${CheckConfigKeys.KIND}='$kindRaw' 不是检查项 11 的判据形态" +
                    "（本项只实现 ${PortUsageKeys.KIND_PRESENT_IN_ANY_LINK}）。" +
                    "§14.1 词汇表全集=${Section14_1Kinds.ALL}——出现 all_false / equals_when_idle 等，" +
                    "通常是**把别的检查项的配置抄错了行**。",
            )
        }

        // ⚠️ 极性必须显式给出：§2 未定义，不猜、不回落默认值。
        val polarityRaw = ruleNode[PortUsageKeys.WHEN_UNUSED].asStringOrNull()
        val polarity = UnusedPolarity.of(polarityRaw) ?: throw CheckConfigException(
            "${CheckConfigKeys.RULE}.${PortUsageKeys.WHEN_UNUSED} 必须是 " +
                "${UnusedPolarity.WIRE_NAMES} 之一（实际：'${polarityRaw ?: "缺省"}'）。" +
                PortUsageKeys.PENDING_POLARITY +
                "本实现不自行选择极性：选 fail 会让当前设备（links=0，§4.5）产出全部光口 FAIL，" +
                "选 skip 会让它们全部落 SKIPPED_ROLE —— 两者语义完全不同，" +
                "故必须由配置显式给出，文档侧裁决后再收窄 schema。",
        )

        // 角色规则：只在"限定角色"时才有意义；给了却不限定角色 = 死配置（§14.4-5 同类）。
        val roleRulesNode = raw[CheckConfigKeys.ROLE_RULES]
        val roleRules = if (scopeRoles.isEmpty()) {
            if (roleRulesNode != null) {
                throw CheckConfigException(
                    "给了 ${CheckConfigKeys.ROLE_RULES} 但 ${CheckConfigKeys.WHERE}." +
                        "${CheckConfigKeys.PORT_ROLE} 未限定角色 → 这些规则永远不会生效（死配置）。" +
                        "检查项 11 的缺省范围是**全部光口**（§14.2：条数 284），" +
                        "若要按角色收窄，请补上 where.port_role（并对齐 role_rules 的产出）。",
                )
            }
            emptyList()
        } else {
            val parsed = ConfigCommon.parseRoleRules(roleRulesNode, CheckConfigKeys.ROLE_RULES)
            ConfigCommon.assertRolesProducible(scopeRoles, parsed)
            parsed
        }

        return PortUsageConfig(
            scopeRoles = scopeRoles,
            roleRules = roleRules,
            notApplicablePorts = ConfigCommon.parseNotApplicablePorts(
                raw[CheckConfigKeys.NOT_APPLICABLE_PORTS],
                CheckConfigKeys.NOT_APPLICABLE_PORTS,
            ),
            unusedPolarity = polarity,
        )
    }
}

/** 检查项 11 的判定（纯函数：只读快照与已校验配置）。 */
object PortUsageJudge {

    const val CHECK_ID: String = PortUsageSpec.CHECK_ID

    /**
     * 候选端口全集：组件名以 `PORT-` 开头 ∪ `role_rules` 精确点名的口。
     *
     * ⚠️ 不加角色过滤：§14.3 给本项的 where 是空的，§14.2 的表说条数 **284**
     *    （§1.3：284 个 `PORT-*` 口，含网管口）。限定角色是可选收窄，不是缺省行为。
     */
    fun universe(snapshot: DeviceSnapshot, config: PortUsageConfig): List<String> =
        (snapshot.components.map { it.name }.filter { it.startsWith(PortPowerJudge.PORT_NAME_PREFIX) } +
            config.roleRules.flatMap { it.exactPorts })
            .distinct()
            .sorted()

    fun run(snapshot: DeviceSnapshot, config: PortUsageConfig): List<CheckResult> =
        universe(snapshot, config).map { judge(it, snapshot, config) }

    fun judge(port: String, snapshot: DeviceSnapshot, config: PortUsageConfig): CheckResult {
        if (port in config.notApplicablePorts) {
            return CheckResult(
                checkId = CHECK_ID,
                subject = port,
                status = CheckStatus.SKIPPED_ROLE,
                detail = "配置声明本检查项对该口不适用（${CheckConfigKeys.NOT_APPLICABLE_PORTS}）",
            )
        }

        // 可选的角色收窄（缺省不限角色 → 全部光口）
        if (config.scopeRoles.isNotEmpty()) {
            val role = config.roleOf(port)
                ?: return CheckResult(
                    checkId = CHECK_ID,
                    subject = port,
                    status = CheckStatus.SKIPPED_ROLE,
                    detail = "没有任何 ${CheckConfigKeys.ROLE_RULES} 能判定该口的角色，" +
                        "而本项的 where.port_role=[${config.scopeText}] 限定了一组角色 → 无法判断它是否在范围内。" +
                        "按 §15 红线 5 代码不得猜角色，故不作判定",
                )
            if (role !in config.scopeRoles) {
                return CheckResult(
                    checkId = CHECK_ID,
                    subject = port,
                    status = CheckStatus.SKIPPED_ROLE,
                    detail = "角色 ${role.wireName} 不在本检查项的 where.port_role=[${config.scopeText}] 内",
                )
            }
        }

        // ---- 数据源：links（独立数据根）----
        // ⚠️ 复用 CrossClassifier.isPortUsed（§13.2 的 isPortUsed / §13.3 的双向索引），
        //    不自己写一遍"是否出现在 src 或 dst"——那份"双向"要求极易漏（key 是 src-port）。
        val links = snapshot.crossLinks
        val used = CrossClassifier.isPortUsed(port, links)

        if (used) {
            return CheckResult(
                checkId = CHECK_ID,
                subject = port,
                status = CheckStatus.PASS,
                expected = "出现在任一 link 的 src 或 dst",
                actual = "已使用",
                detail = "在本次快照的 ${links.size} 条 links 中，该口出现在某条 link 的 src 或 dst。" +
                    "⚠️ 本项只看**存在性**：方向 state（src-dst / dst-src）与 UP/DOWN 不参与判定——" +
                    "那是检查项 3/4 的交叉三分类（§13.3），两件事不得互相推导",
            )
        }

        val linksNote = if (links.isEmpty()) {
            "本次快照的 links 为**空表** = 设备上没有任何交叉（§4.5 的存在性语义：整条 link 缺席 = 无交叉）"
        } else {
            "该口未出现在本次快照的 ${links.size} 条 links 中的任何 src/dst"
        }
        return when (config.unusedPolarity) {
            UnusedPolarity.FAIL -> CheckResult(
                checkId = CHECK_ID,
                subject = port,
                status = CheckStatus.FAIL,
                expected = "出现在任一 link 的 src 或 dst",
                actual = "未使用",
                detail = "未使用（按配置 ${CheckConfigKeys.RULE}.${PortUsageKeys.WHEN_UNUSED}=" +
                    "${UnusedPolarity.FAIL.wire} 判 FAIL）：$linksNote。" +
                    PortUsageKeys.PENDING_POLARITY,
            )

            UnusedPolarity.SKIP -> CheckResult(
                checkId = CHECK_ID,
                subject = port,
                status = CheckStatus.SKIPPED_ROLE,
                expected = "出现在任一 link 的 src 或 dst",
                actual = "未使用",
                detail = "未使用，但按配置 ${CheckConfigKeys.RULE}.${PortUsageKeys.WHEN_UNUSED}=" +
                    "${UnusedPolarity.SKIP.wire} 不判故障（只记录事实）：$linksNote。" +
                    "⚠️ 跳过是**结论**，必须如实进报告（§15 红线 3）——" +
                    "尤其 links 为空表时，全部光口都会走到这一档。" +
                    PortUsageKeys.PENDING_POLARITY,
            )
        }
    }
}

/**
 * 检查项 11 插件：TKP1OMC 光口使用。
 *
 * 只实现 [evaluate]；生命周期由 [BaseCheckItemPlugin] 统一保证（§6.3）。
 */
class PortUsageCheckItem : BaseCheckItemPlugin() {

    /**
     * §14 check 节里本检查项会读取的键（`CheckItem.configKeys` 契约）。
     *
     * ⚠️ 由**实际读取**推导，不是凭印象：测试用记录视图跑一遍本检查项，
     *    断言"读到的 ⊆ 声明的"（见 `ConfigKeyDeclarationTest`）。
     *    漏报比多报糟——漏报会让宿主的 §14 校验把**合法键**报成「不认识」，
     *    而一旦未知键被收紧成错误，合法配置会在启动期被拒。
     */
    override val configKeys: Set<String> = setOf(
        // ⚠️ 路径形态：这个键在宿主**已解释的** `rule` 对象**内部**
        //    （`rule` 是 §14.1 `kind` 闭集词汇表所在地）。声明它**不会**把整个 `rule`
        //    变成透传：`rule.kind` 仍是宿主已知键，§14.4-2 的闭集校验照旧生效。
        "rule.when_unused", // 未使用端口的处置（fail | skip），本项**必填**
        "role_rules", // 端口 → 角色的判定规则（§15 红线 5）
        "not_applicable_ports", // 不走光口的口不参与"是否在用"的判定（落 SKIPPED_ROLE）
    )

    override val spec: CheckItemPluginSpec get() = PortUsageSpec.PLUGIN

    override fun evaluate(ctx: CheckContext): List<CheckResult> =
        PortUsageJudge.run(ctx.snapshot, PortUsageReader.read(ctx.config))
}
