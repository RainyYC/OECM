/*
 * OECM — plugin-checkitem
 * 检查项 5：TKP1OMC 激光器开关（§2 表第 5 行）
 *
 * ============================================================================
 * 【§2 原文（逐字，不得改写判据）】
 *
 *   | 5 | TKP1OMC 激光器开关 | `components` / **transceiver**
 *       （ns=http://openconfig.net/yang/platform/transceiver）/state/laser-bias-current/instant
 *       （**mA，不归一化**） | ST1-4 全部 > 0（= LASER open；=0 = close） |
 *
 * ============================================================================
 * ⚠️⚠️ 【两处最容易被做错的地方，都在本文件里】
 *
 * ① **`transceiver` 与 `optical-port` 是兄弟节点，不是父子**（§1.4 实测）。
 *    在模型里它对应 [com.oecm.southbound.model.Component.laserBiasCurrentMa]
 *    （**挂在 Component 上**，不在 OpticalPort 上）——这正是"兄弟关系"的代码化。
 *    若按"optical-port/state/…"的直觉去 OpticalPort 上找，永远读不到值。
 *
 * ② **量纲是 mA，不是 dBm 族 ⇒ 绝不做 0.1 单位归一化**（§1.4-6 点名的两个非 dBm 叶之一，
 *    另一个是 temperatureC）。解析层已按原样保留（`UnitNormalizer` 只对 dBm 类叶 ÷10）。
 *    本项的判据是 `> 0`，**除以 10 不会改变符号**——也就是说做错了仍然"看起来是对的"，
 *    只有当报告里的 `actual` 从 5.3 变成 0.53 时才看得出来。
 *    故本项把"mA、不归一化"写进三处：文件头、校验消息、**每条结果的 detail**，
 *    并用 `actual = "<值> mA"` 让量纲错误在断言里现形。
 *
 * ⚠️ [待验]：§13.2 对 `laserBiasCurrentMa` 的单位标注为"属【待验】：真机仅见
 *    5.3/2.7/7.3/8.1 mA 量级，与激光器偏置电流相符"。若真机单位不是 mA，
 *    本项的 `> 0` 判据仍成立（符号不变），但报告里的量纲要跟着改。
 * ============================================================================
 */
package com.oecm.checkitem

import com.oecm.plugin.CheckConfigView
import com.oecm.plugin.CheckContext
import com.oecm.southbound.model.CheckResult
import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.model.DeviceSnapshot

/** 检查项 5 的插件身份（与本插件 jar 的清单文件逐字一致）。 */
object LaserBiasSpec {
    const val PLUGIN_ID: String = "plugin-checkitem-laser-bias-current"
    const val CHECK_ID: String = "5"
    const val CAPABILITY_NAME: String = "check-item.laser-bias-current"

    val PLUGIN: CheckItemPluginSpec = CheckItemPluginSpec(PLUGIN_ID, CHECK_ID, CAPABILITY_NAME)
}

/** 检查项 5 的配置键。 */
object LaserBiasKeys {
    const val WHERE = CheckConfigKeys.WHERE

    /** §14.1 的 kind：`greater_than_zero`（mA，**不归一化**）。 */
    const val KIND_GREATER_THAN_ZERO: String = "greater_than_zero"

    /** [待验] 标注（§13.2 对 laser-bias-current 单位的说明）。 */
    const val PENDING_UNIT: String =
        "[待验] §13.2：laser-bias-current 的单位（mA）未在真机核对——" +
            "真机仅见 5.3/2.7/7.3/8.1 量级，与激光器偏置电流相符"
}

/** 检查项 5 的配置（已校验）。 */
data class LaserBiasConfig(
    val scopeRoles: Set<PortRole>,
    val roleRules: List<RoleRule>,
    val notApplicablePorts: Set<String>,
    val missingDataPolicy: MissingDataPolicy,
) {
    val scopeText: String get() = scopeRoles.map { it.wireName }.sorted().joinToString(",")

    fun roleOf(port: String): PortRole? = ConfigCommon.roleOf(port, roleRules)
}

/** 检查项 5 的配置读取与校验（§14.4「启动即校验，失败即拒绝启动」）。 */
object LaserBiasReader {
    /**
     * `transceiver/state/laser-bias-current` 的叶路径。
     *
     * ⚠️ 必须与解析器写入 `missingPaths` 的路径**逐字一致**
     *    （southbound-parse 的 `LeafPaths.LASER_BIAS_CURRENT`）。`LeafPaths` 是解析模块的
     *    internal 常量，插件依赖不到（也不应依赖实现模块），故此处引用同一字面量并由测试钉住。
     */
    const val LEAF_PATH: String = "transceiver/state/laser-bias-current"

    /** 量纲（报告用）。mA —— **不是** dBm 族，不得做 0.1 归一化（§1.4-6）。 */
    const val UNIT: String = "mA"

    fun read(view: CheckConfigView): LaserBiasConfig = read(view.raw())

    fun read(raw: Map<String, Any?>): LaserBiasConfig {
        val defaults = raw[CheckConfigKeys.DEFAULTS].asMapOrNull()

        val where = raw[LaserBiasKeys.WHERE].asMapOrNull()
        ConfigCommon.rejectUnsupportedWhereKeys(
            where,
            supported = setOf(CheckConfigKeys.PORT_ROLE),
            itemScopeText = "检查项 5 是端口粒度（§14.2 subject=port），只支持 where.port_role。",
            knownGaps = mapOf("board_model" to ConfigCommon.BOARD_MODEL_GAP),
        )
        val scopeRoles =
            where
                ?.get(CheckConfigKeys.PORT_ROLE)
                ?.let { ConfigCommon.parseRoleList(it, "${LaserBiasKeys.WHERE}.${CheckConfigKeys.PORT_ROLE}") }
                ?.toSet()
                ?: emptySet()

        // ---- rule：本项只实现 greater_than_zero（§14.1）----
        val ruleNode =
            raw[CheckConfigKeys.RULE].asMapOrNull()
                ?: throw CheckConfigException(
                    "缺少 ${CheckConfigKeys.RULE}：判据必须由配置给出（§15 红线 4）。" +
                        "检查项 5 的形态是 {kind: ${LaserBiasKeys.KIND_GREATER_THAN_ZERO}}（判据本身无阈值字段）。",
                )
        val kindRaw = ruleNode[CheckConfigKeys.KIND].asStringOrNull()?.trim().orEmpty()
        if (kindRaw != LaserBiasKeys.KIND_GREATER_THAN_ZERO) {
            throw CheckConfigException(
                "${CheckConfigKeys.RULE}.${CheckConfigKeys.KIND}='$kindRaw' 不是检查项 5 的判据形态" +
                    "（本项只实现 ${LaserBiasKeys.KIND_GREATER_THAN_ZERO}：ST1-4 的激光器偏置电流 > 0）。" +
                    "§14.1 词汇表全集=${Section14_1Kinds.ALL}——" +
                    "⚠️ 若这里出现 equals_when_idle / not_equals 等 dBm 类 kind，说明把别的检查项的配置" +
                    "抄错了行：laser-bias-current 的量纲是 $UNIT，不是 dBm 族，也不做 0.1 归一化（§1.4-6）。",
            )
        }
        val strayThreshold =
            listOf(CheckConfigKeys.VALUE_DBM, CheckConfigKeys.VALUE)
                .firstOrNull { ruleNode.containsKey(it) }
        if (strayThreshold != null) {
            throw CheckConfigException(
                "${CheckConfigKeys.RULE}.$strayThreshold 对检查项 5 无意义：" +
                    "${LaserBiasKeys.KIND_GREATER_THAN_ZERO} 按 §14.1 没有取值字段（判据是固定的 > 0）。" +
                    "写上阈值只会让运维以为改它有效——而实际改不动。",
            )
        }

        val roleRules = ConfigCommon.parseRoleRules(raw[CheckConfigKeys.ROLE_RULES], CheckConfigKeys.ROLE_RULES)
        ConfigCommon.assertRolesProducible(scopeRoles, roleRules)

        return LaserBiasConfig(
            scopeRoles = scopeRoles,
            roleRules = roleRules,
            notApplicablePorts =
                ConfigCommon.parseNotApplicablePorts(
                    raw[CheckConfigKeys.NOT_APPLICABLE_PORTS],
                    CheckConfigKeys.NOT_APPLICABLE_PORTS,
                ),
            missingDataPolicy = ConfigCommon.parseMissingDataPolicy(raw, defaults),
        )
    }
}

/** 检查项 5 的判定（纯函数：只读快照与已校验配置）。 */
object LaserBiasJudge {
    const val CHECK_ID: String = LaserBiasSpec.CHECK_ID

    /** 判据文本（进 `expected`）。 */
    const val EXPECTED_TEXT: String = "> 0 ${LaserBiasReader.UNIT}（= 激光器 open）"

    /**
     * 候选端口全集：组件名以 `PORT-` 开头 ∪ 有 optical-port 容器的组件
     * ∪ **`role_rules` 精确点名的口**。
     *
     * ⚠️ 第三项不能省：若某个口被配置点名（判了角色）却不在本次快照里，
     *    只看"快照里有什么"会让它**整条消失**——而 §15 红线 3 要求
     *    "跳过/缺失必须被记录"。并进候选集后它落 DATA_MISSING，
     *    运维能立刻区分"没读到"与"这项没查"。
     */
    fun universe(
        snapshot: DeviceSnapshot,
        config: LaserBiasConfig,
    ): List<String> =
        (PortPowerJudge.portUniverse(snapshot) + config.roleRules.flatMap { it.exactPorts })
            .distinct()
            .sorted()

    fun run(
        snapshot: DeviceSnapshot,
        config: LaserBiasConfig,
    ): List<CheckResult> = universe(snapshot, config).map { judge(it, snapshot, config) }

    fun judge(
        port: String,
        snapshot: DeviceSnapshot,
        config: LaserBiasConfig,
    ): CheckResult {
        // ---- 1. 配置声明"本项对适用" / 2. 角色判定不了 / 3. 角色不在范围内 ----
        // 顺序与检查项 3/4/10 一致：范围判定先于"叶在不在快照里"。
        if (port in config.notApplicablePorts) {
            return CheckResult(
                checkId = CHECK_ID,
                subject = port,
                status = CheckStatus.SKIPPED_ROLE,
                detail = "配置声明本检查项对该口不适用（${CheckConfigKeys.NOT_APPLICABLE_PORTS}）",
            )
        }
        val role =
            config.roleOf(port)
                ?: return CheckResult(
                    checkId = CHECK_ID,
                    subject = port,
                    status = CheckStatus.SKIPPED_ROLE,
                    detail =
                        "没有任何 ${CheckConfigKeys.ROLE_RULES} 能判定该口的角色。" +
                            "按 §15 红线 5，代码不得按名字前缀猜角色，故本项对它不作判定",
                )
        if (config.scopeRoles.isNotEmpty() && role !in config.scopeRoles) {
            return CheckResult(
                checkId = CHECK_ID,
                subject = port,
                status = CheckStatus.SKIPPED_ROLE,
                detail =
                    "角色 ${role.wireName} 不在本检查项的 where.port_role=[${config.scopeText}] 内" +
                        "（§2 检查项 5 的范围是 ST1-4：只有这 4 个口带 transceiver 容器）。" +
                        "⚠️ 跳过是结论，必须如实进报告（§15 红线 3）",
            )
        }

        // ---- 4. 取激光器偏置电流（**兄弟节点**：transceiver 不在 optical-port 之下）----
        val component =
            snapshot.component(port)
                ?: return ConfigCommon.applyMissingPolicy(
                    config.missingDataPolicy,
                    CHECK_ID,
                    port,
                    "配置点名了该口（角色=${role.wireName}），但本次快照里没有这个组件。" +
                        "按 §13.1「节点不存在 = 未知」落缺失处置，而不是判 FAIL",
                )
        val currentMa = component.laserBiasCurrentMa
        if (currentMa == null) {
            val recorded = snapshot.isMissing(port, LaserBiasReader.LEAF_PATH)
            val reason =
                if (recorded) {
                    "叶 ${LaserBiasReader.LEAF_PATH} 本次未返回（已记入 missingPaths）"
                } else {
                    "叶 ${LaserBiasReader.LEAF_PATH} 的值为 null，但未记入 missingPaths" +
                        "（解析器与模型的缺失语义不一致，属需要上游修的观察）"
                }
            return ConfigCommon.applyMissingPolicy(
                config.missingDataPolicy,
                CHECK_ID,
                port,
                "数据缺失：$reason。⚠️ 该叶来自 transceiver 容器——它与 optical-port 是兄弟" +
                    "（同在 component 下，§1.4 实测），不是它的子节点；查错地方会永远读不到。" +
                    "缺失【不得】当作 0（§13.1-2：读不到 ≠ 激光器关闭）",
            )
        }

        // ---- 5. 比较：> 0（§2：>0 = LASER open；=0 = close）----
        // ⚠️ 用原值比较，**不做任何单位换算**：mA 不经 UnitNormalizer（§1.4-6）。
        //    若这里误按 0.1dBm ÷10，5.3 会变成 0.53 —— 判据（>0）不变，
        //    但报告里的量纲错了，故障排查会以十倍之差去核对设备读数。
        val pass = currentMa > 0.0
        return CheckResult(
            checkId = CHECK_ID,
            subject = port,
            status = if (pass) CheckStatus.PASS else CheckStatus.FAIL,
            expected = EXPECTED_TEXT,
            actual = "$currentMa ${LaserBiasReader.UNIT}",
            detail =
                "角色 ${role.wireName}；判据 kind=${LaserBiasKeys.KIND_GREATER_THAN_ZERO}；" +
                    "量纲 ${LaserBiasReader.UNIT}（不归一化：非 dBm 族，§1.4-6）；" +
                    "叶 ${LaserBiasReader.LEAF_PATH}（transceiver 是 optical-port 的兄弟节点，§1.4）。" +
                    LaserBiasKeys.PENDING_UNIT,
        )
    }
}

/**
 * 检查项 5 插件：TKP1OMC 激光器开关。
 *
 * 只实现 [evaluate]；生命周期由 [BaseCheckItemPlugin] 统一保证（§6.3）。
 */
class LaserBiasCheckItem : BaseCheckItemPlugin() {
    /**
     * 本项实现的 `rule.kind`（宿主据此放行 §14.4-2 的词汇表校验，见 [com.oecm.plugin.CheckItem.ruleKinds]）。
     *
     * 检查项 "5"：§14.1 的 `greater_than_zero`（mA，不归一化）。
     *
     * ⚠️ 与 [configKeys] 同形的契约：**声明了就必须真的用**（否则宿主的校验会说谎）、
     *    **用了就必须声明**（否则合法配置在启动期被拒，插件装了却用不了自己的判据）。
     */
    override val ruleKinds: Set<String> = setOf("greater_than_zero")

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
            "role_rules", // 端口 → 角色的判定规则（§15 红线 5）
            "not_applicable_ports", // 设计上就没有该叶的口（落 SKIPPED_ROLE）
            "missing_data_policy", // 叶缺失时的处置策略
        )

    override val spec: CheckItemPluginSpec get() = LaserBiasSpec.PLUGIN

    override fun evaluate(ctx: CheckContext): List<CheckResult> =
        LaserBiasJudge.run(ctx.snapshot, LaserBiasReader.read(ctx.config))
}
