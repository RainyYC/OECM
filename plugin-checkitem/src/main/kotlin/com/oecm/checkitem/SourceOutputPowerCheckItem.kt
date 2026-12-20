/*
 * OECM — plugin-checkitem
 * 检查项 6：TKP1OMC **输出**光功率（§2 表第 6 行）
 *
 * ============================================================================
 * 【§2 原文（逐字，不得改写判据）】
 *
 *   | 6 | TKP1OMC 输出光功率 | `components` / optical-port/state/output-power/instant
 *     （ST1-4，dBm） | 全部 **!= -60.0**；MONT/MONR 纯接收跳过 |
 *
 *   ⚠️⚠️ 本项与检查项 4 的判据方向**【相反】**，而两者读的是**同一个叶**：
 *       #6 的 ST1-4 是**光源**口，正常态是"有光"（§2：ST1-4 全部 > 0 是检查项 5 的
 *       激光器判据；本项看的是它的输出光功率）；而 #4 的 272 业务口空闲时"无光"
 *       （== -60.0）才是正常。方向抄错会让**两份报告同时全反**。
 *       故本项在配置校验里**只允许 kind=not_equals**（`equals_when_idle` 会被拒绝并提示）。
 *
 *   ⚠️ ST1-4 不在任何交叉里（它们是测量用光源），故本项**不做交叉感知**：
 *       配置里写 cross_aware: true 会被当场拒绝——把交叉态套上去会让一条活跃交叉
 *       把"光源不出光"这个真故障一并跳过（[CheckConfigProfile.allowCrossAware] = false）。
 *
 * 【判定体与检查项 3/4 共用】复用 [PortPowerJudge]（叶 = OUTPUT）。
 * ============================================================================
 */
package com.oecm.checkitem

import com.oecm.plugin.CheckContext
import com.oecm.southbound.model.CheckResult

/** 检查项 6 的插件身份（与本插件 jar 的清单文件逐字一致）。 */
object SourceOutputPowerSpec {
    const val PLUGIN_ID: String = "plugin-checkitem-source-output-power"
    const val CHECK_ID: String = "6"
    const val CAPABILITY_NAME: String = "check-item.source-output-power"

    val PLUGIN: CheckItemPluginSpec = CheckItemPluginSpec(PLUGIN_ID, CHECK_ID, CAPABILITY_NAME)

    /**
     * 本项的配置校验口径。
     *
     * ⚠️ `allowedKinds` 只留 `not_equals`（§2：#6 要"必须有光"），
     *    与检查项 4 的 `equals_when_idle` 形成**互斥**的两道门：
     *    抄错方向的那份配置会在校验阶段就被拒绝，而不是产出全反的报告。
     * ⚠️ `allowCrossAware = false`：ST1-4 是光源口，不参与交叉（§1.3）。
     */
    val PROFILE: CheckConfigProfile =
        CheckConfigProfile(
            label = "检查项 6",
            allowedKinds = listOf(RuleKind.NOT_EQUALS),
            allowCrossAware = false,
            whereGaps = mapOf("board_model" to ConfigCommon.BOARD_MODEL_GAP),
        )
}

/**
 * 检查项 6 插件：TKP1OMC 输出光功率（ST1-4）。
 *
 * 只实现 [evaluate]；生命周期由 [BaseCheckItemPlugin] 统一保证（§6.3）。
 */
class SourceOutputPowerCheckItem : BaseCheckItemPlugin() {
    /**
     * 本项实现的 `rule.kind`（宿主据此放行 §14.4-2 的词汇表校验，见 [com.oecm.plugin.CheckItem.ruleKinds]）。
     *
     * 检查项 "6"：§14.1 的 `not_equals`（ST1-4 必须有光）。
     *
     * ⚠️ 与 [configKeys] 同形的契约：**声明了就必须真的用**（否则宿主的校验会说谎）、
     *    **用了就必须声明**（否则合法配置在启动期被拒，插件装了却用不了自己的判据）。
     */
    override val ruleKinds: Set<String> = setOf("not_equals")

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

    override val spec: CheckItemPluginSpec get() = SourceOutputPowerSpec.PLUGIN

    override fun evaluate(ctx: CheckContext): List<CheckResult> {
        val config = CheckConfigReader.read(ctx.config, SourceOutputPowerSpec.PROFILE)
        val snapshot = ctx.snapshot
        val index = PortPowerJudge.crossIndex(snapshot)
        return PortPowerJudge.portUniverse(snapshot).map { port ->
            PortPowerJudge.judge(
                port = port,
                config = config,
                snapshot = snapshot,
                index = index,
                leaf = PortPowerLeaf.OUTPUT,
                checkId = SourceOutputPowerSpec.CHECK_ID,
            )
        }
    }
}
