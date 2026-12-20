/*
 * OECM — app
 * `check run` 的"判据来源"小节：把**本次实际交给插件的判据**逐项打出来
 *
 * ============================================================================
 * 【为什么报告里还需要这一段】
 *   引擎的报告只在 **FAIL 行**里带 `expected`/`actual`。于是当一个检查项**全部通过**时，
 *   读者从报告里看不到它用的是哪条判据——而这恰恰是最需要看的一处：
 *
 *     检查项 4（TKP1OM256 输出光功率）与检查项 6（TKP1OMC 输出光功率）
 *     **读同一个叶**（`optical-port/state/output-power`），判据方向却相反：
 *       #4 空闲业务口要 `== -60.0`（无光）；#6 的 ST1-4 要 `!= -60.0`（必须有光）。
 *
 *   两项在这份样本上都是 PASS（样本设备在这两项上没有故障），若没有这一段，
 *   读者无法从报告里看出"两项的结论为什么可以不同"，更无法核对"是不是有人把方向抄反了"
 *   ——方向抄反会让**两份报告同时全反**，且不报错（这是本项最危险的失效形态）。
 *
 *   故这一段把**配置里的判据原样**摊开（kind / 阈值 / 范围 / cross_aware / 角色规则条数…），
 *   读者可以据此判读每一项的结论是怎么来的。
 *
 * ============================================================================
 * 【刻意不做的事】
 *   - **不解释语义**：这里只做"原样摊开"，判据的语义在各检查项的 README 与 §2 原文里。
 *     一旦在这里复述语义，它就会与实现分叉。
 *   - **不判定"配置对不对"**：配置校验是插件的事（§14.4「启动即校验」）。
 *     本段只呈现，不评判——重复一套校验只会多一处会分叉的真相。
 *   - **不打印未跑的项**：它们的配置永远不会被读（引擎在 NO_IMPLEMENTATION /
 *     DISABLED_BY_CONFIG 分支就返回了），列出来会让读者以为它们参与了判定。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.engine.CheckRun
import com.oecm.engine.InspectionReport

internal object CriteriaView {
    /** 判据里"值得摊开"的取值键（§14.1 的取值字段 + 各检查项的补充键）。 */
    private val VALUE_KEYS =
        listOf(
            "value",
            "value_dbm",
            "values",
            "when_unused",
        )

    /** 报告里"逐项判据来源"的小节标题（测试按它定位这一段）。 */
    const val TITLE: String = "=== 本次判据来源（逐项，只列跑过的项）==="

    /**
     * 渲染判据来源小节。
     *
     * @param report 引擎产出的报告（用它的 [InspectionReport.reports] 决定"哪些项真跑了"）
     * @param runs 计划里的执行项（提供每项拿到的 [com.oecm.plugin.CheckConfigView]）
     */
    fun render(
        report: InspectionReport,
        runs: List<CheckRun>,
    ): List<String> {
        val byId = runs.associateBy { it.checkId }
        return buildList {
            add(TITLE)
            report.reports.forEach { r ->
                val raw = byId[r.checkId]?.config?.raw()
                // ⚠️ 前缀用 `[判据 <id>]` 而不是 `[<id>]`：报告正文用 `[<id>] ` 作为
                //    "第 n 项"的行首标记（不重不漏那条断言按它数次数），两处撞车会让断言数重复。
                add("[判据 ${r.checkId}] ${describe(raw)}")
            }
            add(
                "（判据值一律来自配置——§15 红线 4；本段只摊开配置，不重复实现校验与语义。）",
            )
        }
    }

    /** 把一项的配置摊成一行。缺配置节时如实说明，而不是编一个"看起来有配置"的输出。 */
    private fun describe(raw: Map<String, Any?>?): String {
        if (raw == null) return "（本项没有配置节）"
        val parts = ArrayList<String>()

        val rule = raw["rule"] as? Map<*, *>
        if (rule == null) {
            parts += "判据=（配置里没有 rule）"
        } else {
            val ruleText = ArrayList<String>()
            (rule["kind"] as? String)?.let { ruleText += "kind=$it${kindGloss(it)}" }
            VALUE_KEYS.forEach { key ->
                rule[key]?.let { v -> ruleText += "$key=${renderValue(v)}" }
            }
            // §14.1 之外的键：原样列出（不解释），读者据此知道该项有插件侧补充键
            rule.keys
                .map { it.toString() }
                .filterNot { it == "kind" || it in VALUE_KEYS }
                .sorted()
                .forEach { key -> ruleText += "$key=${renderValue(rule[key])}" }
            parts += "判据 ${ruleText.joinToString(" ").ifEmpty { "（rule 里没有 kind）" }}"
        }

        // metric 必须摊开：#4 与 #6 的判据方向相反、却读**同一个叶**，
        // 只列 kind 会让读者无法核对"它俩是不是真的在判同一个量"。
        (raw["metric"] as? String)?.let { parts += "metric=$it" }

        val where = raw["where"] as? Map<*, *>
        parts +=
            if (where.isNullOrEmpty()) {
                "范围=不限定"
            } else {
                "范围=" + where.entries.joinToString("；") { (k, v) -> "$k=${renderValue(v)}" }
            }

        if (raw.containsKey("cross_aware")) parts += "cross_aware=${raw["cross_aware"]}"
        (raw["role_overrides"] as? List<*>)?.let { parts += "role_overrides=${it.size} 条" }
        (raw["role_rules"] as? List<*>)?.let { parts += "role_rules=${it.size} 条" }
        (raw["properties"] as? List<*>)?.let { parts += "properties=${renderValue(it)}" }
        (raw["board_expectations"] as? List<*>)?.let { parts += "board_expectations=${it.size} 条" }
        (raw["not_applicable_ports"] as? List<*>)?.let { parts += "not_applicable_ports=${renderValue(it)}" }
        return parts.joinToString("；")
    }

    /**
     * 判据 kind 的**一句话注解**（只给读者一个方向，不替代语义）。
     *
     * ⚠️ 为什么只注这几个、而且不写完整语义：判据的权威定义在**插件**（`plugin-checkitem` 的
     *    各检查项 README 与 KDoc）。这里重复一遍完整语义必然分叉，而分叉的后果是
     *    "报告里的解释与实现不一致"——比没有注解更坏。故只给"往哪个方向读"的提示，
     *    并**只给会让人误读的那几个 kind**：`power_by_fiber_presence` 与
     *    `present_in_topologies` 是新扩展（名字里没有"光功率/使用"这类常识线索），
     *    `equals_when_idle` 的"空闲"曾被真机证据证伪（不注一句容易被读成"交叉里的空闲"）。
     */
    private fun kindGloss(kind: String): String =
        when (kind) {
            "power_by_fiber_presence" -> "（在布纤登记中 ⇒ 期望有光；不在 ⇒ 期望无光）"
            "present_in_topologies" -> "（是否在布纤登记中；缺省仅报告观测值）"
            "equals_when_idle" -> "（空闲 ⇒ 期望无光）"
            else -> ""
        }

    /** 集合用 `[a, b]`，标量原样；**不做单位换算、不做数值格式化**（避免"看起来处理过"）。 */
    private fun renderValue(v: Any?): String =
        when (v) {
            null -> "null"
            is List<*> -> v.joinToString(", ", "[", "]") { renderValue(it) }
            is Map<*, *> -> v.entries.joinToString(", ", "{", "}") { (k, value) -> "$k=${renderValue(value)}" }
            else -> v.toString()
        }
}
