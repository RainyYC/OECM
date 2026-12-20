/*
 * OECM — plugin-checkitem
 * 检查项 8：主动开始哨兵检测（§2 表第 8 行）
 *
 * ============================================================================
 * 【本项判什么：**这一次下发**的结果，不是"设备现在亮不亮"】
 *
 *   产品口径（2026-10-26）：哨兵已由**巡检前置**自动触发（t19 之后的顺序是
 *   components（读）→ 哨兵（写）→ links/topologies/alarms（读））。因此 #8
 *   **不再自己发命令**（那会二次触发设备），它只回答一个问题：
 *
 *     「本轮那次下发，成功了没有？」→ 成功 `PASS`、失败 `FAIL`。
 *
 *   判据输入只有 `CheckContext.sentry`（[com.oecm.plugin.SentryObservation]）：
 *   它是巡检流程**自己**留下的结局（`state` / `reason` / 口数 / 轮询 / 耗时），
 *   与本项**同源同轮**——没有跨数据源调和，也没有"再发一次看看"。
 *
 * ============================================================================
 * 【★ 只有 PASS / FAIL 是结论（全项目红线）】
 *
 *   下表是产品给的**完整**判据，实现逐字照做，不自作主张：
 *
 *   | 本轮 state        | 本项结论               | 含义 |
 *   |-------------------|------------------------|------|
 *   | `ran`             | `PASS`                 | 命令真的写下去了（终态另行呈现） |
 *   | `failed`          | `FAIL`                 | 写下去了但失败（设备拒绝/会话变了/异常） |
 *   | `skipped`/`in_use`| `PENDING_CONVERGENCE`  | 上一轮检测还在跑，本轮**没重复下发**（不是失败） |
 *   | `skipped`/`disabled` | `DISABLED`             | 巡检前置被配置关闭（运维的显式选择） |
 *   | `skipped`/`no_capability` | `SKIPPED_ROLE` | 调用方没有写权限（哨兵是写操作） |
 *   | `skipped`/`no_sentry_ports` | `SKIPPED_ROLE` | 这台设备没有任何带哨兵配置的口 |
 *   | 无观察值（`sentry == null`） | `DATA_MISSING` | 本轮没有下发记录（单独跑某项/旧报告） |
 *
 *   ⚠️ 关于 `disabled` 那一格：产品表里写的是 `DISABLED_BY_CONFIG`，那是**未跑项的原因**
 *      （`InspectionReport.NotRunReason`）的词；本项**跑了**（它确实判了"没下发"这件事），
 *      故用 [CheckStatus] 词汇表里同一事实的那个值 —— `DISABLED`（"该检查项被配置为 disabled"）。
 *      **不新造枚举值**：加一个 `CheckStatus` 取值是一次跨模块走查（见该枚举的 KDoc），
 *      而这里没有任何新语义要表达。
 *   ⚠️ 除 PASS/FAIL 外**都不是结论**，更不许着绿：它们分别表示"等它落定"、
 *      "配置决定不开"、"没权限/没能力口"、"没记录"。把这几种判成 PASS 就是
 *      "没评估却着绿"，判成 FAIL 则是假故障。
 *   ⚠️ `PENDING_CONVERGENCE` 在这里的语义仍是"**等收敛**"：上一轮的 TESTING 还没落定，
 *      下一轮巡检自然会拿到结论——这与 §13.4 对 OXC_EXIST 的用法是同一个词、同一个意思。
 *
 * ============================================================================
 * 【本项不读什么（避免与邻项互为代理）】
 *
 *   · 不读 `sentry-state`：那是 #9 的事。本项只说"下发成没成"，不判设备检测得好不好。
 *   · 不读交叉/告警/布纤：与"命令有没有写下去"无关（§13.3 禁跨集合推导）。
 *   · 不自己发 RPC：`CheckContext` 在类型上就没有发 RPC 的能力（§15 红线 1），
 *     而"再发一次"在语义上也是错的——那会把一次巡检变成两次写。
 * ============================================================================
 */
package com.oecm.checkitem

import com.oecm.plugin.CheckContext
import com.oecm.plugin.SentryObservation
import com.oecm.southbound.model.CheckResult
import com.oecm.southbound.model.CheckStatus

/** 检查项 8 的插件身份（与本插件 jar 的清单文件逐字一致）。 */
object SentryStartSpec {
    const val PLUGIN_ID: String = "plugin-checkitem-sentry-start"
    const val CHECK_ID: String = "8"
    const val CAPABILITY_NAME: String = "check-item.sentry-start"

    val PLUGIN: CheckItemPluginSpec = CheckItemPluginSpec(PLUGIN_ID, CHECK_ID, CAPABILITY_NAME)
}

/** 检查项 8 的跳过原因（与巡检侧 `InspectionSentry.Skip.wire` 逐字一致）。 */
object SentryStartReasons {
    const val IN_USE: String = "in_use"
    const val DISABLED: String = "disabled"
    const val NO_CAPABILITY: String = "no_capability"
    const val NO_SENTRY_PORTS: String = "no_sentry_ports"
}

/**
 * 检查项 8 插件：哨兵下发结果。
 *
 * 只实现 [evaluate]（纯判定：输入来自 [CheckContext]）；生命周期由 [BaseCheckItemPlugin] 统一保证。
 */
class SentryStartCheckItem : BaseCheckItemPlugin() {
    /**
     * 本项**没有**可配置的判据（判据表由产品给定，见文件头）：故不声明任何 rule kind。
     *
     * ⚠️ 配置里若给本项写了 `rule`，宿主仍会按 §14.4-2 校验它——而本项没声明任何 kind，
     *    于是任何 kind 都会被拒。这是**刻意**的：本项的成功判据不来自配置，
     *    给人一个"可以调"的旋钮只会让配置撒谎。
     */
    override val ruleKinds: Set<String> = emptySet()

    /** 本项**一个配置键都不读**（判据表固定）。故声明为空集——声明与读取必须一致。 */
    override val configKeys: Set<String> = emptySet()

    override val spec: CheckItemPluginSpec get() = SentryStartSpec.PLUGIN

    override fun evaluate(ctx: CheckContext): List<CheckResult> =
        listOf(judge(ctx.snapshot.deviceRef.opaqueId, ctx.sentry))

    /**
     * 判据本体（**纯函数**：只读"本轮哨兵结局"，不发任何命令）。
     *
     * @param subject 结果主体 = **设备**（本项是设备级：一次下发覆盖整台设备）
     * @param observed 本轮哨兵结局；null = 没有记录
     */
    fun judge(
        subject: String,
        observed: SentryObservation?,
    ): CheckResult {
        // ---- ⑦ 没有记录：不猜（旧报告 / 单独跑某项 / 引擎没接线）----
        if (observed == null) {
            return result(
                subject = subject,
                status = CheckStatus.DATA_MISSING,
                actual = "（无下发记录）",
                detail =
                    "本轮没有哨兵下发记录：本项判的是'这一次下发的结果'，" +
                        "没有记录就无从判断（不等于'没下发'，也不等于'下发成功'）。",
            )
        }

        return when (observed.state) {
            // ---- ① 下发了 ⇒ PASS（只有这一格是绿）----
            SentryObservation.STATE_RAN ->
                result(
                    subject = subject,
                    status = CheckStatus.PASS,
                    actual = observed.summary(),
                    detail =
                        "本轮巡检已下发哨兵启动命令：${observed.ports} 个口 · 终态 " +
                            "${observed.statesByPort.values.distinct().sorted().joinToString(
                                "/",
                            ).ifEmpty { "未落定" }} · " +
                            "轮询 ${observed.polls} 次 · ${observed.elapsedMs} ms" +
                            (
                                if (observed.stalled) {
                                    "（⚠️ 判卡死、已放弃等待：未落定的口仍按 TESTING 处置，不算通过；" +
                                        "设备侧可能仍在检测）"
                                } else {
                                    ""
                                }
                            ) +
                            "。判据：下发成功即通过（本项判的是下发，不判设备检测结果的好坏——那是检查项 9）。",
                )

            // ---- ② 下发了但失败 ⇒ FAIL ----
            SentryObservation.STATE_FAILED ->
                result(
                    subject = subject,
                    status = CheckStatus.FAIL,
                    actual = observed.summary(),
                    detail =
                        "下发失败：${observed.reason ?: "原因未记录"}。" +
                            "处置：按原因处置（设备拒绝 → 看设备能力/告警；会话变化 → 重试本轮巡检；" +
                            "其余 → 看审计里 device.sentry.start 的 detail）。",
                )

            // ---- ③ 没下发：按原因分派（**没有一格是绿**）----
            SentryObservation.STATE_SKIPPED ->
                when (observed.reason) {
                    SentryStartReasons.IN_USE ->
                        result(
                            subject = subject,
                            status = CheckStatus.PENDING_CONVERGENCE,
                            actual = observed.summary(),
                            detail =
                                "上一轮检测仍在进行（设备回 in-use），本轮未重复下发。" +
                                    "按真机行为不排队、不等它：等它跑完，下一轮巡检会给出结论。",
                        )

                    SentryStartReasons.DISABLED ->
                        result(
                            subject = subject,
                            status = CheckStatus.DISABLED,
                            actual = observed.summary(),
                            detail =
                                "巡检前置哨兵被配置关闭（oecm.sentry.startOnInspection=false）：" +
                                    "本轮没有下发，也就没有下发结果可判。这是运维的显式选择，不是缺陷。",
                        )

                    SentryStartReasons.NO_CAPABILITY ->
                        result(
                            subject = subject,
                            status = CheckStatus.SKIPPED_ROLE,
                            actual = observed.summary(),
                            detail =
                                "调用方没有设备写权限（哨兵是写操作，需要 device.manage 能力）：" +
                                    "本轮没有下发，故本项对它不作判定。要拿到这一项，请用有写权限的令牌触发巡检。",
                        )

                    SentryStartReasons.NO_SENTRY_PORTS ->
                        result(
                            subject = subject,
                            status = CheckStatus.SKIPPED_ROLE,
                            actual = observed.summary(),
                            detail =
                                "这台设备没有任何带哨兵配置的口（本轮 components 里 sentry-config 为空）：" +
                                    "没有口可写，故本项对它不作判定（这不等于下发失败）。",
                        )

                    // ---- 未登记的跳过原因：不猜好坏（宁可 DATA_MISSING，也不给假结论）----
                    else ->
                        result(
                            subject = subject,
                            status = CheckStatus.DATA_MISSING,
                            actual = observed.summary(),
                            detail =
                                "本轮未下发哨兵，但跳过原因 " + (observed.reason ?: "（空）") +
                                    " 不在本项认识的闭集 [in_use, disabled, no_capability, no_sentry_ports] 内。" +
                                    "不知道原因就不下结论（既不判通过，也不判失败）。",
                        )
                }

            // ---- 未登记的 state：同样不猜 ----
            else ->
                result(
                    subject = subject,
                    status = CheckStatus.DATA_MISSING,
                    actual = observed.summary(),
                    detail =
                        "本轮哨兵结局 state=" + observed.state + " 不在闭集 [ran, skipped, failed] 内：" +
                            "不知道它是什么意思就不下结论。",
                )
        }
    }

    private fun result(
        subject: String,
        status: CheckStatus,
        actual: String,
        detail: String,
    ): CheckResult =
        CheckResult(
            checkId = SentryStartSpec.CHECK_ID,
            subject = subject,
            status = status,
            expected = "本轮巡检下发哨兵启动命令成功（PASS）/ 失败（FAIL）",
            actual = actual,
            detail = detail,
            // 本项的"来源"就是本轮的那次下发：只有真的下发过才标 post_trigger
            // （`CheckResult.source` 的闭集是 post_trigger / snapshot，这里**不新造**第三个值），
            // 否则如实标 null——不拿快照值冒充下发结果。
            source = if (status == CheckStatus.PASS || status == CheckStatus.FAIL) "post_trigger" else null,
        )
}
