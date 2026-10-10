/*
 * NMLite — plugin-checkitem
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
package com.nmlite.checkitem

import com.nmlite.plugin.CheckContext
import com.nmlite.southbound.model.CheckResult

/** 检查项 4 的插件身份（与本插件 jar 的清单文件逐字一致）。 */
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
    val PROFILE: CheckConfigProfile = CheckConfigProfile(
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
     * §14 check 节里本检查项会读取的键（`CheckItem.configKeys` 契约）。
     *
     * ⚠️ 由**实际读取**推导，不是凭印象：测试用记录视图跑一遍本检查项，
     *    断言"读到的 ⊆ 声明的"（见 `ConfigKeyDeclarationTest`）。
     *    漏报比多报糟——漏报会让宿主的 §14 校验把**合法键**报成「不认识」，
     *    而一旦未知键被收紧成错误，合法配置会在启动期被拒。
     */
    override val configKeys: Set<String> = setOf(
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
