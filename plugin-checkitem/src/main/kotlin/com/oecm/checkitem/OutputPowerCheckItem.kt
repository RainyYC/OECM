/*
 * OECM — plugin-checkitem
 * 检查项 4：TKP1OM256 **输出**光功率（§2 表第 4 行）
 *
 * ============================================================================
 * 【§2 原文（逐字，不得改写判据）】
 *
 *   | 4 | TKP1OM256 输出光功率 | `components` / optical-port/state/output-power/instant |
 *     空闲**业务口**（272）全部 == -60.0；**ST1-4 归检查项 6，不在本项范围**；
 *     MONT/MONR 跳过；交叉口按三分类处理 |
 *
 *   ⚠️⚠️ 本项与检查项 6（TKP1OMC 输出光功率）的判据方向**【相反】**：
 *       #4 业务口要 `== -60.0`（空闲=无光才是正常），#6 的 ST1-4 要 `!= -60.0`（必须有光）。
 *       两者用的是**同一个叶**（output-power），抄错方向会得到一份**全反**的报告：
 *       全空的业务口会全判 FAIL、而不发光的哨兵口会全判 PASS。故本项在配置校验里
 *       **只允许 kind=equals_when_idle**（见 [PROFILE]），写 not_equals 会被当场拒绝。
 *
 * 【判定体是共用的，不是另一份】
 *   与检查项 3 逐字同构（只有叶不同）→ 复用 [PortPowerJudge]（叶 = OUTPUT）。
 *   分类本身只在 southbound-model 的 CrossClassifier（§13.3），本层只把裁决翻译成结果。
 * ============================================================================
 */
package com.oecm.checkitem

import com.oecm.plugin.CheckContext
import com.oecm.southbound.model.CheckResult

/**
 * 检查项 4：TKP1OM256 输出光功率（空闲业务口 == -60.0 dBm）。
 *
 * ============================================================================
 * ⚠️⚠️ 【脆弱点：本项是"**交叉 DOWN 单独立项上报**"这条检测的**唯一载体**】
 *
 * 交叉态的三分类（活跃 → 跳过 / DOWN → 单独立项 FAIL / 未知 → 缺失）由共用判定体
 * [PortPowerJudge] 在 `cross_aware && kind == equals_when_idle` 时执行。
 * 检查项 3（输入光功率）**已经不再走这条路**：它的判据改成按布纤登记分集合
 * （`power_by_fiber_presence`），而"空闲"当初是从交叉成员推出来的那条推导
 * 被真机证据证伪（现场 links=0 而 topologies=126）——故 #3 的 profile 连 `cross_aware`
 * 都拒绝。⇒ **今天只有本项还在覆盖"交叉 DOWN"**。
 *
 * 为什么这构成脆弱点："只剩一处覆盖"的检测，任何一次改动都可能把它**静默清空**——
 * 改的人只会看到"#4 的配置改了一下"，不会看到"交叉 DOWN 从此没人报"。
 * 故在此显式写明，并要求：
 *   · 改动本项的 kind / `cross_aware` / 范围（BUSINESS）时，先确认交叉 DOWN 仍有归属；
 *   · 将来 P4 的**交叉管理**（§2 的 #12）落地后，这条应有**独立归属**
 *     （它本来是设备域事实，寄生在"光功率"项下只是权宜）。
 *
 * ⚠️ 反过来，#4 的 `equals_when_idle` 语义**在真机上是对的**（与 #3 不同）：
 *    输出有光要求 OXC 真的把光切过去 ⇒ "不在交叉里 ⇒ 不输出"对**输出**成立
 *    （输入的光来自设备之外，故对输入不成立）。#4 实测 PASS=272 / SKIP_ROLE=12。
 * ============================================================================
 */
object OutputPowerSpec {
    const val PLUGIN_ID: String = "plugin-checkitem-output-power"
    const val CHECK_ID: String = "4"
    const val CAPABILITY_NAME: String = "check-item.output-power"

    val PLUGIN: CheckItemPluginSpec = CheckItemPluginSpec(PLUGIN_ID, CHECK_ID, CAPABILITY_NAME)

    /**
     * 本项的配置校验口径。
     *
     * ⚠️ `allowedKinds` 只留 `equals_when_idle`：判据方向是本项最容易错的地方（与 #6 相反），
     *    把另一方向的 kind 挡在校验阶段，比在报告里发现"结论全反"便宜得多。
     * ⚠️ `whereGaps`：§14.3 的 where 可写 board_model，但 §13.2 没有"端口 → 所属板卡"的关联
     *    （见 [ConfigCommon.BOARD_MODEL_GAP]）——指名到键地拒绝，而不是静默忽略。
     */
    val PROFILE: CheckConfigProfile =
        CheckConfigProfile(
            label = "检查项 4",
            allowedKinds = listOf(RuleKind.EQUALS_WHEN_IDLE),
            allowCrossAware = true,
            whereGaps = mapOf("board_model" to ConfigCommon.BOARD_MODEL_GAP),
        )
}

/**
 * 检查项 4 插件：TKP1OM256 输出光功率。
 *
 * 只实现 [evaluate]；生命周期由 [BaseCheckItemPlugin] 统一保证（§6.3）。
 */
class OutputPowerCheckItem : BaseCheckItemPlugin() {
    /**
     * 本项实现的 `rule.kind`（宿主据此放行 §14.4-2 的词汇表校验，见 [com.oecm.plugin.CheckItem.ruleKinds]）。
     *
     * 检查项 "4"：§14.1 的 `equals_when_idle`（"空闲 ⇒ 不输出"）。
     *
     * ⚠️ 与 [configKeys] 同形的契约：**声明了就必须真的用**（否则宿主的校验会说谎）、
     *    **用了就必须声明**（否则合法配置在启动期被拒，插件装了却用不了自己的判据）。
     */
    override val ruleKinds: Set<String> = setOf("equals_when_idle")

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

    override val spec: CheckItemPluginSpec get() = OutputPowerSpec.PLUGIN

    override fun evaluate(ctx: CheckContext): List<CheckResult> {
        val config = CheckConfigReader.read(ctx.config, OutputPowerSpec.PROFILE)
        val snapshot = ctx.snapshot
        val index = PortPowerJudge.crossIndex(snapshot)
        return PortPowerJudge.portUniverse(snapshot).map { port ->
            PortPowerJudge.judge(
                port = port,
                config = config,
                snapshot = snapshot,
                index = index,
                leaf = PortPowerLeaf.OUTPUT,
                checkId = OutputPowerSpec.CHECK_ID,
            )
        }
    }
}
