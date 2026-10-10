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
 * ⚠️ 数据源**不是** `components`，也**不再是** `links`：本项读
 *    [DeviceSnapshot.topologies]（`huawei-dc-oxc-topology` 的 `topologies/topology/oxc-port`）。
 *
 *    为什么从 links 改过来（维护侧裁决 + 真机证据）：
 *      · "已使用 / 已布纤"的正确语义是 **topologies 成员**；
 *      · 以 links 判"使用"会让极性选择的**爆炸半径失真**：现场 `links`=0 而 `topologies`=126，
 *        用 links 判会把 126 个"已布纤未开通"的口全判成"未使用"——126 倍的失真。
 *
 * ⚠️ 但 links **仍然是本项的一个观测维度**（不再是否判据依据）：两个事实互相独立，
 *    合起来才有运维含义（见 [UsageFact]）——现场正是"已布纤、无交叉"这个形态。
 *
 * ⚠️ "topologies 不可用"不由本项处理：引擎在取不到它时**拒绝产出快照**
 *    （第 4 个数据源的失败语义与 links 同规），本项拿到的快照里它是确定事实。
 *    而 **topologies 为空表**是"设备没有布纤登记"这个**正常态**（本项按它判，并在 detail 里说明）。
 *
 * ============================================================================
 * ⚠️ 【口径：**缺省仅报告观测值**，不据此判故障（DOC-EXCHANGE R15 已裁决）】
 *
 *   §2 只说"在任一 link 中即视为已使用"，**没说**"不在任何 link 中"该判什么。
 *   这个问题曾作为 R15 上报；裁决结果是维护侧建议、用户确认的口径：
 *     **默认仅报告 USED / UNUSED 的观测值，不据此判故障。**
 *     **未使用并不天然意味着 FAIL，也不天然意味着不适用。**
 *
 *   故本项缺省产出 `CheckStatus.OBSERVED`（§13.4 的新增取值，见该取值的 KDOC）：
 *   每个口一条"观测事实"，`actual = USED | UNUSED`，**不判通过、不判故障、也不算跳过**
 *   ——"跳过"的语义是"没评估"，而本项**评估了**。
 *
 *   ⚠️ 完整的解法是"给出**期望占用端口集**，再比缺失/意外占用"（维护侧原话）；
 *      那需要一份配置里的期望集，本项**没有**实现它——现在的观察口径不需要期望集，
 *      而任何"未使用 ⇒ FAIL"的判据都需要。这一点在配置里写清（见 [PortUsageKeys.WHEN_UNUSED]）。
 *
 *   ⚠️ `rule.when_unused: fail` 保留为**可选的严格模式**（显式选择才生效）：
 *      它的语义是"在册光口都应被交叉使用"，缺省路径**不经过它**。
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

    /**
     * 本项的 kind：`present_in_topologies`（插件对 §14.1 的扩展，见 [RuleKind.PRESENT_IN_TOPOLOGIES]）。
     *
     * ⚠️ §14.1 里那个 `present_in_any_link` **不是**同一个判据（它判"在不在交叉里"）。
     *    本项曾经用它 + links 数据源，裁决后改为按 topologies 成员判；
     *    旧 kind 在本项会被**明确拒绝**并说明改判理由（而不是静默当成同一回事）。
     */
    const val KIND_PRESENT_IN_TOPOLOGIES: String = "present_in_topologies"

    /** 旧 kind（曾用于本项，判的是 links）——保留常量只为把拒绝消息说清楚。 */
    const val KIND_LEGACY_PRESENT_IN_ANY_LINK: String = "present_in_any_link"

    /**
     * **插件侧补充的键**（可选）：`rule.when_unused` —— 显式的**严格模式**。
     *
     * ⚠️ 缺省**不写**这个键 = 仅报告观测值（口径已由用户裁决，见文件头）。
     *    写 `fail` ⇒ 未使用的口判 FAIL（语义："在册光口都应被交叉使用"）。
     *    ⚠️ 旧的 `skip` 取值**已删除**：观测口径下它语义更弱（SKIPPED_* 表示"没评估"，
     *    而本项评估了），留着会让人以为"跳过"仍是可选的正确口径。
     */
    const val WHEN_UNUSED: String = "when_unused"

    /** 严格模式的取值：未使用 ⇒ FAIL。 */
    const val UNUSED_FAIL: String = "fail"

    /** 已删除的旧取值（保留常量只为把错误消息说清楚——它曾被写入示例配置）。 */
    const val UNUSED_SKIP_LEGACY: String = "skip"

    /** 口径说明（校验消息与结果 detail 共用同一段文案，避免两处措辞分叉）。 */
    const val POLICY_DECIDED: String =
        "口径已裁决（DOC-EXCHANGE R15）：**缺省仅报告观测值（布纤登记 × 交叉），不据此判故障**" +
            "——未布纤不天然意味着 FAIL，也不天然意味着不适用。"
}

/**
 * 未使用端口在**严格模式**下的处置。
 *
 * ⚠️ 缺省是 [OBSERVE]（不写 `rule.when_unused` 就是它）：仅报告观测值。
 *    [FAIL] 必须由配置**显式**选择，缺省路径不经过它。
 */
enum class UnusedPolicy(val wire: String) {
    /** 仅报告观测值：`OBSERVED` + `actual = UNUSED`，不判故障。 */
    OBSERVE("observe"),

    /** 严格模式：未使用 ⇒ FAIL（显式配置 `rule.when_unused: fail`）。 */
    FAIL(PortUsageKeys.UNUSED_FAIL),
    ;

    companion object {
        val WIRE_NAMES: List<String> = entries.map { it.wire }
    }
}

/**
 * 一个光口在"布纤登记 × 交叉"这两个**独立事实**上的形态。
 *
 * ⚠️ 为什么把两个维度都报出来，而不是只报"在不在 topologies 里"：
 *    维护侧建议"观测里区分**已布纤但无交叉**"，而现场（`links`=0、`topologies`=126）
 *    正是这个形态 —— "布了纤但没开通业务"有明确的运维含义（可开通 / 待开通），
 *    与"压根没布纤"在处置上完全不同。
 *    两个事实取自两个独立数据源（topologies / links），互相**推不出来**：
 *    带光（光纤已插且远端有光）与交叉（矩阵内导通）互相独立。
 *
 * ⚠️ 全部是**观测值**（`OBSERVED`），**都不是结论**：本项不判故障（R15 裁决）。
 *    尤其 [UNPATCHED_BUT_CROSSED]（交叉引用了未布纤的口）——它看起来像异常，
 *    但"交叉是否允许预配在未布纤的口上"没有文档结论，故**只如实记录，不判**。
 */
enum class UsageFact(val wire: String, val note: String) {
    PATCHED_AND_CROSSED(
        "PATCHED_AND_CROSSED",
        "已布纤（在 topologies 中）**且**已有交叉：正常在用",
    ),
    PATCHED_NOT_CROSSED(
        "PATCHED_NOT_CROSSED",
        "**已布纤但无交叉**：布了纤、未开通业务（现场 126 口的形态）——可开通/待开通",
    ),
    UNPATCHED_BUT_CROSSED(
        "UNPATCHED_BUT_CROSSED",
        "未布纤（不在 topologies 中）却有交叉：只如实记录。⚠️「交叉是否允许预配在未布纤的口上」" +
            "没有文档结论（§11 B3 类待确认项），故本项不判它",
    ),
    UNPATCHED("UNPATCHED", "未布纤、也无交叉：完全未使用"),
    PATCHED_NOT_IN_COMPONENTS(
        "PATCHED_NOT_IN_COMPONENTS",
        "topologies 登记了该口，但本次 `components` 里**没有**这个组件（悬空登记）：只如实记录。" +
            "可能是设备保留了已下电板的登记，也可能是本次少返了组件（后者会同时命中 missingPaths）",
    ),
    ;

    companion object {
        /** 该形态是否"已布纤"（= 在 topologies 登记中）。 */
        fun of(patched: Boolean, crossed: Boolean, inComponents: Boolean): UsageFact = when {
            patched && !inComponents -> PATCHED_NOT_IN_COMPONENTS
            patched && crossed -> PATCHED_AND_CROSSED
            patched -> PATCHED_NOT_CROSSED
            crossed -> UNPATCHED_BUT_CROSSED
            else -> UNPATCHED
        }
    }
}

/** 检查项 11 的配置（已校验）。 */
data class PortUsageConfig(
    /** 可选：只判这些角色（缺省 = 全部光口）。 */
    val scopeRoles: Set<PortRole>,
    /** 角色判定规则（仅当 [scopeRoles] 非空时必需）。 */
    val roleRules: List<RoleRule>,
    val notApplicablePorts: Set<String>,
    /** 未使用端口的处置（**缺省 = 仅报告观测值**，见 [UnusedPolicy]）。 */
    val unusedPolicy: UnusedPolicy = UnusedPolicy.OBSERVE,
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
                    "检查项 11 的形态是 {kind: ${PortUsageKeys.KIND_PRESENT_IN_TOPOLOGIES}}" +
                    "（可选 ${PortUsageKeys.WHEN_UNUSED}: ${UnusedPolicy.WIRE_NAMES.first()} 走严格模式）。",
            )
        val kindRaw = ruleNode[CheckConfigKeys.KIND].asStringOrNull()?.trim().orEmpty()
        if (kindRaw == PortUsageKeys.KIND_LEGACY_PRESENT_IN_ANY_LINK) {
            // ⚠️ 旧 kind 必须**明确拒绝**，不能当成同一回事：它判的是 links（交叉成员），
            //    而本项已按裁决改为判 topologies（布纤登记）。两者的爆炸半径差 126 倍
            //    （现场 links=0 而 topologies=126）。
            throw CheckConfigException(
                "${CheckConfigKeys.RULE}.${CheckConfigKeys.KIND}=" +
                    "${PortUsageKeys.KIND_LEGACY_PRESENT_IN_ANY_LINK} 已不再用于本项：" +
                    "它判的是 **links**（在不在交叉里），而「已使用 / 已布纤」的正确语义是 " +
                    "**topologies 成员**。以 links 判会让极性选择的爆炸半径失真" +
                    "（现场 links=0 而 topologies=126 ⇒ 126 个已布纤口会被判成「未使用」）。" +
                    "请改用 ${PortUsageKeys.KIND_PRESENT_IN_TOPOLOGIES}。",
            )
        }
        if (kindRaw != PortUsageKeys.KIND_PRESENT_IN_TOPOLOGIES) {
            throw CheckConfigException(
                "${CheckConfigKeys.RULE}.${CheckConfigKeys.KIND}='$kindRaw' 不是检查项 11 的判据形态" +
                    "（本项只实现 ${PortUsageKeys.KIND_PRESENT_IN_TOPOLOGIES}）。" +
                    "§14.1 词汇表全集=${Section14_1Kinds.ALL}——出现 all_false / equals_when_idle 等，" +
                    "通常是**把别的检查项的配置抄错了行**。",
            )
        }

        // ⚠️ 严格模式是**可选**的：缺省（不写这个键）= 仅报告观测值。
        //    §2 未定义的"未使用该判什么"已由用户裁决为"不判故障"，故这里**不再要求必填**；
        //    显式写 fail 才是严格模式，且缺省路径不经过它。
        val policyRaw = ruleNode[PortUsageKeys.WHEN_UNUSED].asStringOrNull()?.trim()
        val policy = when (policyRaw) {
            null -> UnusedPolicy.OBSERVE
            UnusedPolicy.FAIL.wire -> UnusedPolicy.FAIL
            PortUsageKeys.UNUSED_SKIP_LEGACY -> throw CheckConfigException(
                "${CheckConfigKeys.RULE}.${PortUsageKeys.WHEN_UNUSED}=" +
                    "${PortUsageKeys.UNUSED_SKIP_LEGACY} 已删除：它当初只是「极性未定」时的临时措施。" +
                    PortUsageKeys.POLICY_DECIDED +
                    "观测口径下「跳过」反而更弱也更误导（SKIPPED_* 的语义是「没评估」，而本项评估了）。" +
                    "请删掉这个键（缺省就是观测），或改成 ${UnusedPolicy.FAIL.wire}（严格模式：未使用 ⇒ FAIL）。",
            )

            else -> throw CheckConfigException(
                "${CheckConfigKeys.RULE}.${PortUsageKeys.WHEN_UNUSED}='$policyRaw' 不是合法取值；" +
                    "只接受 ${UnusedPolicy.FAIL.wire}（严格模式），或不写这个键（缺省 = 仅报告观测值）。" +
                    PortUsageKeys.POLICY_DECIDED,
            )
        }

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
            unusedPolicy = policy,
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
     * ⚠️ 也并入**布纤登记里的口**：它们是本项判据依据的来源，悬空登记（组件里没有）
     *    同样必须有观测结论（否则那两个集合的差集报告里看不出来）。
     */
    fun universe(snapshot: DeviceSnapshot, config: PortUsageConfig): List<String> =
        (snapshot.components.map { it.name }.filter { it.startsWith(PortPowerJudge.PORT_NAME_PREFIX) } +
            config.roleRules.flatMap { it.exactPorts } +
            // ⚠️ 并入 topologies 登记里的口：悬空登记（登记了但 components 里没有）也必须
            //    得到一条**观测结论**，否则"设备与台账不一致"这件事会从报告里整条消失
            //    （§15 红线 3：跳过与缺失都不得静默丢弃）。
            snapshot.topologies.map { it.oxcPort })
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

        // ---- 事实 ①：布纤登记（topologies 成员）——**本项的判据依据** ----
        val patched = snapshot.topology(port) != null
        // ---- 事实 ②：交叉（links）——本项**不再**用它判"使用"，只作为观测维度 ----
        val crossed = CrossClassifier.isPortUsed(port, snapshot.crossLinks)
        // ---- 事实 ③：本次组件里有没有这个口（悬空登记）----
        val inComponents = snapshot.component(port) != null
        val fact = UsageFact.of(patched, crossed, inComponents)

        val expected = "在布纤登记（topologies）中"
        // ⚠️ 逐行 detail 保持**短**：一份报告里同一句解释重复 12 遍会淹掉真正的差异
        //    （"两个数据源互相推不出来"这类说明属于**每项一次**的层级，已由 [POLICY_DECIDED]
        //    与报告的状态口径一节承担）。行内只留：形态含义 + 三个计数。
        val detailOf = buildString {
            append(fact.note)
            append("（①布纤登记=${if (patched) "在" else "不在"}/topologies ${snapshot.topologies.size} 条；")
            append("②交叉=${if (crossed) "有" else "无"}/links ${snapshot.crossLinks.size} 条；")
            append("③组件=${if (inComponents) "在" else "不在"}）")
        }

        return when (config.unusedPolicy) {
            // ---- 缺省：仅报告观测值（不判故障，R15 裁决）----
            UnusedPolicy.OBSERVE -> CheckResult(
                checkId = CHECK_ID,
                subject = port,
                status = CheckStatus.OBSERVED,
                expected = expected,
                actual = fact.wire,
                detail = "观测值（**不是结论**）：$detailOf" +
                    PortUsageKeys.POLICY_DECIDED +
                    "⚠️ 因此本项对「已布纤/未布纤」一律落 OBSERVED：不得读成通过（不是 PASS），" +
                    "不得读成故障（不是 FAIL），也不得读成跳过（不是 SKIPPED_*——本项评估了，" +
                    "而 SKIPPED_* 的语义是「没评估」）。",
            )

            // ---- 显式严格模式：在册光口都应已布纤 ----
            UnusedPolicy.FAIL -> if (patched) {
                CheckResult(
                    checkId = CHECK_ID,
                    subject = port,
                    status = CheckStatus.PASS,
                    expected = expected,
                    actual = fact.wire,
                    detail = "严格模式（配置 ${CheckConfigKeys.RULE}.${PortUsageKeys.WHEN_UNUSED}=" +
                        "${UnusedPolicy.FAIL.wire}）：该口**已在布纤登记中** ⇒ 满足判据。$detailOf",
                )
            } else {
                CheckResult(
                    checkId = CHECK_ID,
                    subject = port,
                    status = CheckStatus.FAIL,
                    expected = expected,
                    actual = fact.wire,
                    detail = "严格模式（配置 ${CheckConfigKeys.RULE}.${PortUsageKeys.WHEN_UNUSED}=" +
                        "${UnusedPolicy.FAIL.wire}）：**不在布纤登记中** ⇒ FAIL。$detailOf" +
                        "⚠️ 这个 FAIL 是**配置选择**的结果，不是 §2 的默认口径" +
                        "（§2 只说「在任一 link 的 src 或 dst 中即视为已使用」，「未布纤不天然意味着 FAIL」）。" +
                        "若要看真正的验收判据，需要给出**期望占用端口集**再比缺失/意外占用（尚未实现）。" +
                        "缺省（不写该键）时为仅报告观测值。",
                )
            }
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
    /**
     * 本项实现的 `rule.kind`（宿主据此放行 §14.4-2 的词汇表校验，见 [com.nmlite.plugin.CheckItem.ruleKinds]）。
     *
     * 检查项 "11"：本插件补充的 `present_in_topologies`（是否在**布纤登记**中）。
     * ⚠️ 与 §14.1 的 `present_in_any_link` **不是**同一个判据：后者判"在不在交叉里"，
     *    而"已使用/已布纤"的正确语义是 topologies 成员（维护侧裁决 + 真机证据）。
     *
     * ⚠️ 与 [configKeys] 同形的契约：**声明了就必须真的用**（否则宿主的校验会说谎）、
     *    **用了就必须声明**（否则合法配置在启动期被拒，插件装了却用不了自己的判据）。
     */
    override val ruleKinds: Set<String> = setOf("present_in_topologies")

    override val configKeys: Set<String> = setOf(
        // ⚠️ 路径形态：这个键在宿主**已解释的** `rule` 对象**内部**
        //    （`rule` 是 §14.1 `kind` 闭集词汇表所在地）。声明它**不会**把整个 `rule`
        //    变成透传：`rule.kind` 仍是宿主已知键，§14.4-2 的闭集校验照旧生效。
        "rule.when_unused", // 可选：显式严格模式（fail）。缺省不写 = 仅报告观测值
        "role_rules", // 端口 → 角色的判定规则（§15 红线 5）
        "not_applicable_ports", // 不走光口的口不参与"是否在用"的判定（落 SKIPPED_ROLE）
    )

    override val spec: CheckItemPluginSpec get() = PortUsageSpec.PLUGIN

    override fun evaluate(ctx: CheckContext): List<CheckResult> =
        PortUsageJudge.run(ctx.snapshot, PortUsageReader.read(ctx.config))
}
