/*
 * OECM — app
 * 巡检**计划表**（装配层）：§2 的项里，**本仓做哪些**由这里定
 *
 * ============================================================================
 * 【★ 与规格的一处**产品裁决偏离**：#12 被移出计划（不是"没实现"，是"不做"）】
 *
 *   ⚠️ 巡检**不是只读**：它含一次写（触发哨兵检测，见 `InspectionRunner` 的文件头）。
 *      因此巡检需要 `device.manage`、会产生设备侧副作用（触发一次检测）、并且有审计。
 *      计划表里 #9 的结论是否"本轮的"，取决于那一轮哨兵有没有真的跑
 *      （结果带 `source=post_trigger` / `snapshot`，不要只看文案）。
 *
 *   `goal-V2.2.md` §2 列了 12 项。产品方 2026-10-23 裁决：**第 12 项
 *   「N 项（温度门限/LOS/历史告警/光纤质量/连通性/发现/交叉管理/被动 FIBER_MISCONNECT）」不做**，
 *   并且**不要**以"未实现"的形式出现在报告的"未跑"里——那会让读者以为"以后会补"。
 *
 *   ⇒ 本文件里**没有** #12 这个 Spec：它从计划里消失，报告里逐项清单也不会再出现 [12]。
 *     规格文本**不改**（`goal-V2.2.md` 是外部契约）：偏离只记在这段注释里，由代码承担。
 *   ⚠️ 这与"缺席项必须显式登记"（下面第 1 条约束）**不矛盾**：那条管的是"本仓计划内的项
 *      还没有插件实现"（如 #7），处置是"如实说没实现、要补插件"；
 *      #12 是**计划外的项**，它的处置是"不提它"，而不是"提一句没实现"。
 *   ⚠️ 反向守卫：`CheckRunTest` 里有一条"报告里不得出现 checkId=12"的断言。
 *      没有它，"删掉了"与"从没存在过"在测试上无法区分。
 *
 * ============================================================================
 * 【为什么这个计划必须在装配层，而不是引擎或插件里】
 *   - 引擎只编排：它不知道"这个部署里有哪些插件、哪些项是写路径"；
 *   - 插件只认自己的 id：它不知道自己在 §2 的整张表里排第几、哪些同伴缺席。
 *   于是"计划内的项 → 逐项找实现"这件事只能由装配层做（本模块）。
 *
 * ============================================================================
 * 【两条硬约束，都在这里落地】
 *
 *  1. **计划内缺席的项必须"显式登记为没有实现"，不得干脆不放**。
 *     计划表里（见 [PLANNED]）某项没有插件提供时（例如 #7 当前告警），若干脆不放进计划，
 *     报告就会"看起来全绿"——而实际那项**从没查过**。这类"少了几项没人知道"
 *     的报告比失败更危险，故缺席项一律用 [unimplementedCheck] 登记，
 *     由引擎归入 NO_IMPLEMENTATION 出现在 notRun 里（这正是那个入口存在的理由）。
 *     ⚠️ 但**计划外**的项（#12，见文件头）不进计划、也不登记——"不做"与"待补"是两回事。
 *
 *  2. **#8/#9 是写路径，默认 disabled**（§2 表格明确"本次不在范围内"）。
 *     走 `enabled=false` → 引擎归入 DISABLED_BY_CONFIG——
 *     这与"没实现"是**不同**的结论：配置入口在，只是运维选择不开。
 *     把写路径混进"没实现"，会让人以为"写能力不存在"，从而去重复造它。
 *
 * ============================================================================
 * 【配置缺失：宁可拒绝整轮，也不用空视图糊过去】
 *   有插件实现的检查项，其阈值**只能**来自 §14 的配置（§15 红线 4）。
 *   若某个**将被执行**的检查项在 YAML 里没有配置节，本计划**拒绝**整轮巡检
 *   （[PlanResult.missingConfigFor] 非空 ⇒ 调用方报错退出），而不是给它一个空视图：
 *   空视图会让插件"读不到阈值"却仍可能跑出全绿的结果——那是最坏的一类失败
 *   （读到了，但读到的是缺省的东西）。缺配置的执行结果没有任何可信度可言。
 *
 *   ⚠️ 只对**将被执行**的项要求配置：未实现/已关闭的项永远不会读配置，
 *      对它们提出配置要求只会让运维为了"让命令能跑"去编一份没用的配置。
 */
package com.oecm.app

import com.oecm.engine.CheckRun
import com.oecm.engine.unimplementedCheck
import com.oecm.plugin.CheckConfigView
import com.oecm.plugin.CheckItem

/** 巡检计划表（§2 里**本仓做**的那些项；#12 已被产品移出，见文件头）。 */
internal object CheckPlan {
    /**
     * 一项检查的元信息。
     *
     * @param id §2 的编号（与插件 `CheckItem.id` 一致）
     * @param name §2 表格里的检查项名（原文，不改写）
     * @param writePath 是否写路径（§2 的 #8/#9）。写路径默认关闭，见文件头约束 2。
     */
    data class Spec(
        val id: String,
        val name: String,
        val writePath: Boolean = false,
    ) {
        /** 默认是否启用 = 非写路径（§2 的 #8/#9 默认 disabled）。 */
        val enabledByDefault: Boolean get() = !writePath
    }

    /**
     * 本仓的检查计划（**11 项**：§2 的 12 项里去掉产品方不做的 #12）。
     *
     * **顺序与编号即 §2**（打印时按它排，读者能对着文档看）。
     * ⚠️ 名字不叫 TWELVE：§2 有 12 项，但计划只有 11 项——名字若还叫"十二"，
     *    下一个人会拿它当"§2 全集"，而"少了一项"这件事就又被藏起来了。
     */
    val PLANNED: List<Spec> =
        listOf(
            Spec("1", "单板配置/逻辑板 ×6板型 / 10 个组件实例"),
            Spec("2", "单板工作状态 ×6板型 / 10 个组件实例"),
            Spec("3", "TKP1OM256 输入光功率"),
            Spec("4", "TKP1OM256 输出光功率"),
            Spec("5", "TKP1OMC 激光器开关"),
            Spec("6", "TKP1OMC 输出光功率"),
            // ⚠️ #7 自 t22 起有实现（黑名单可配置；清单外告警判 PASS，见 AlarmCheckItem）。
            Spec("7", "当前告警"),
            // ⚠️ #8 自 t21 起**不再自己下发**：它报告"巡检前置那次下发"的结果
            //    （成功 PASS / 失败 FAIL / 未下发按原因分派）。故它不再是"写路径类、默认关"——
            //    示例配置里 `enabled: true`，它就会跑；`writePath` 标记保留（它依赖写动作，
            //    没有写权限时结论是 SKIPPED_ROLE，同样是"跑过"）。
            Spec("8", "哨兵下发结果", writePath = true),
            Spec("9", "哨兵检测状态", writePath = true),
            Spec("10", "哨兵/MON 灭灯"),
            Spec("11", "TKP1OMC 光口使用"),
            // ⚠️ 这里**故意没有** #12：产品裁决"不做"（见文件头）。
            //    不要"顺手补上"——那会让报告多出一条永远 NO_IMPLEMENTATION 的项，
            //    而读者会据此以为"以后会补"。反向断言在 CheckRunTest。
        )

    /** §14.3 的 check 级开关（宿主把它解析进模型；本层是**唯一**读它的地方）。 */
    const val KEY_ENABLED: String = "enabled"

    /** 计划结果。 */
    data class PlanResult(
        val runs: List<CheckRun>,
        /**
         * **将被执行却没有配置节**的检查项 id。
         * ⚠️ 非空 ⇒ 调用方必须**拒绝整轮巡检**（见文件头"配置缺失"）。
         */
        val missingConfigFor: List<String>,
    ) {
        val ok: Boolean get() = missingConfigFor.isEmpty()
    }

    /**
     * 建计划。
     *
     * @param available 插件提供的检查项，按 [CheckItem.id] 索引（装配层从能力注册表取）
     * @param configFor 取某项的 §14 配置节；null = 该 check 在 YAML 里没有节
     * @param enabledFor 是否启用。缺省 = **先看 §14 的 check 级 `enabled`，没写才回落 §2 的默认**
     *        （写路径 #8/#9 默认关闭，其余默认开启）。
     */
    fun build(
        available: Map<String, CheckItem>,
        configFor: (String) -> CheckConfigView?,
        enabledFor: (Spec, CheckConfigView?) -> Boolean = { spec, view ->
            // ★ §14.3 的 check 级 `enabled` **真的生效**（此前它被解析进模型却没人读：
            //   结果是"配置里写了 enabled: true 也跑不起来"——而 §2 对 #8/#9 的原话是
            //   "引擎仅保留配置入口，默认 disabled"。"入口"若点了没反应，比没有入口更坏：
            //   运维会以为已经打开了。故这里把"有没有写"与"写的是什么"分开处理：
            //     · 写了 → 以它为准（写路径也可以被显式打开）；
            //     · 没写（或该 check 没有配置节）→ 回落 §2 的默认（写路径关闭）。
            view?.get(KEY_ENABLED)?.trim()?.toBooleanStrictOrNull() ?: spec.enabledByDefault
        },
    ): PlanResult {
        val runs = ArrayList<CheckRun>(PLANNED.size)
        val missing = ArrayList<String>()

        PLANNED.forEach { spec ->
            val view = configFor(spec.id)
            val enabled = enabledFor(spec, view)
            val item = available[spec.id]
            if (item != null && enabled && view == null) {
                // ⚠️ 只有"**有实现且将被执行**"的项才要求配置：
                //    没有实现的项永远不会读配置（引擎在 NO_IMPLEMENTATION 分支就返回了），
                //    对它们提要求只会让运维为了"让命令能跑"去编一份没用的配置。
                missing += spec.id
            }
            runs +=
                if (item == null) {
                    // ⚠️ 缺席项**显式登记**（不是不放）：否则报告会"看起来全绿"。
                    //    它永远不会被执行，故这里的 config 只是占位——给一个显式的
                    //    "该 check 在配置里没有节"的视图，而不是空 Map 假装有配置。
                    unimplementedCheck(spec.id, view ?: AbsentCheckConfigView(spec.id), enabled = enabled)
                } else {
                    CheckRun(
                        checkId = spec.id,
                        item = item,
                        config = view ?: AbsentCheckConfigView(spec.id),
                        enabled = enabled,
                    )
                }
        }
        return PlanResult(runs, missing)
    }
}

/**
 * "该 check 在 §14 配置里没有对应节"的视图。
 *
 * ⚠️ 只在两种情况下用到，且都**不会**被插件真正读取：
 *   1. 未实现/已关闭的项（引擎在 NO_IMPLEMENTATION / DISABLED_BY_CONFIG 分支就返回了）；
 *   2. [CheckPlan.build] 拒绝整轮之前的占位（那时命令已经报错退出）。
 * 故它的 [get] 一律返回 null —— **绝不**返回"看起来像配置的空值"：
 * 后者若被某条路径读到，会让插件"读到缺省值"却以为读到了配置。
 */
internal class AbsentCheckConfigView(
    private val checkId: String,
) : CheckConfigView {
    override fun get(key: String): String? = null

    override fun getList(key: String): List<String> = emptyList()

    override fun raw(): Map<String, Any?> = emptyMap()

    override fun toString(): String = "AbsentCheckConfigView(check=$checkId，§14 里没有这一节)"
}
