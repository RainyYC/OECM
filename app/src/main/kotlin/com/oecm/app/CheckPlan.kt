/*
 * OECM — app
 * §2 的 12 项检查计划（装配层）
 *
 * ============================================================================
 * 【为什么这个计划必须在装配层，而不是引擎或插件里】
 *   - 引擎只编排：它不知道"这个部署里有哪些插件、哪些项是写路径"；
 *   - 插件只认自己的 id：它不知道自己在 §2 的整张表里排第几、哪些同伴缺席。
 *   于是"12 项 → 逐项找实现"这件事只能由装配层做（本模块）。
 *
 * ============================================================================
 * 【两条硬约束，都在这里落地】
 *
 *  1. **缺席的项必须"显式登记为没有实现"，不得干脆不放**。
 *     §2 有 12 项，当前只有 1 项（#3 输入光功率）有插件提供。若计划里只放这一项，
 *     报告就会"看起来全绿"——而实际有 11 项**从没查过**。这类"少了几项没人知道"
 *     的报告比失败更危险，故缺席项一律用 [unimplementedCheck] 登记，
 *     由引擎归入 NO_IMPLEMENTATION 出现在 notRun 里（这正是那个入口存在的理由）。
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

/** §2 的 12 项检查计划。 */
internal object CheckPlan {

    /**
     * 一项检查的元信息。
     *
     * @param id §2 的编号（与插件 `CheckItem.id` 一致）
     * @param name §2 表格里的检查项名（原文，不改写）
     * @param writePath 是否写路径（§2 的 #8/#9）。写路径默认关闭，见文件头约束 2。
     */
    data class Spec(val id: String, val name: String, val writePath: Boolean = false) {
        /** 默认是否启用 = 非写路径（§2 的 #8/#9 默认 disabled）。 */
        val enabledByDefault: Boolean get() = !writePath
    }

    /**
     * §2 的全部 12 项，**顺序与编号即 §2**（打印时按它排，读者能对着文档看）。
     */
    val TWELVE: List<Spec> = listOf(
        Spec("1", "单板配置/逻辑板 ×6板型 / 10 个组件实例"),
        Spec("2", "单板工作状态 ×6板型 / 10 个组件实例"),
        Spec("3", "TKP1OM256 输入光功率"),
        Spec("4", "TKP1OM256 输出光功率"),
        Spec("5", "TKP1OMC 激光器开关"),
        Spec("6", "TKP1OMC 输出光功率"),
        Spec("7", "当前告警"),
        Spec("8", "主动开始哨兵检测", writePath = true),
        Spec("9", "哨兵检测状态", writePath = true),
        Spec("10", "哨兵/MON 灭灯"),
        Spec("11", "TKP1OMC 光口使用"),
        Spec("12", "N 项（温度门限/LOS/历史告警/光纤质量/连通性/发现/交叉管理/被动 FIBER_MISCONNECT）"),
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
        val runs = ArrayList<CheckRun>(TWELVE.size)
        val missing = ArrayList<String>()

        TWELVE.forEach { spec ->
            val view = configFor(spec.id)
            val enabled = enabledFor(spec, view)
            val item = available[spec.id]
            if (item != null && enabled && view == null) {
                // ⚠️ 只有"**有实现且将被执行**"的项才要求配置：
                //    没有实现的项永远不会读配置（引擎在 NO_IMPLEMENTATION 分支就返回了），
                //    对它们提要求只会让运维为了"让命令能跑"去编一份没用的配置。
                missing += spec.id
            }
            runs += if (item == null) {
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
internal class AbsentCheckConfigView(private val checkId: String) : CheckConfigView {
    override fun get(key: String): String? = null
    override fun getList(key: String): List<String> = emptyList()
    override fun raw(): Map<String, Any?> = emptyMap()

    override fun toString(): String = "AbsentCheckConfigView(check=$checkId，§14 里没有这一节)"
}
