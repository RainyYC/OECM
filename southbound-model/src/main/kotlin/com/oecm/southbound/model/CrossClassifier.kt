/*
 * OECM — southbound-model
 * §13.3 交叉三分类判据（方向 + cross-mode 感知）
 *
 * ⚠️ 本节实现是【巡检判据能否在线运行的前提】。若排到最后，上线即大面积误报（§2）。
 *
 * 分类规则（§2 / §13.3）：
 *  - 空闲口（不在任何 link 中）        → 套用无光判据（== -60.0 dBm）
 *  - TWO_WAY                          → 两端都判定
 *  - ONE_WAY                          → 【只判 src→dst 方向】
 *
 * 四条不可违反（§13.3）：
 *  1. ONE_WAY 只判 src-dst 方向——返向 dst-src-state=LINK_DOWN 是设计正常态，
 *     若一并判定会导致 ONE_WAY 业务【全量误报】。
 *  2. 只看 cross 的 state 叶——端口自身 optical-port/state/link-state 与光功率
 *     【不参与】UP/DOWN 判定（两者相互独立，已实测 §4.5）。
 *  3. 灭灯（rx-port-fault=true）不得作为 DOWN 的代理判据
 *     （故障口参与交叉仍可为 LINK_UP）。
 *  4. 多结果取最严重：端口同时处于多条 link 时，任一【应激活方向】为 DOWN 即上报。
 */
package com.oecm.southbound.model

/** 对某端口，依据其参与的 links 得出的交叉裁决。 */
sealed interface CrossVerdict {
    /** 空闲 → 套用无光判据（== -60.0 dBm） */
    data object Idle : CrossVerdict

    /** 应激活方向均 UP → 跳过无光判据 */
    data object ActiveCross : CrossVerdict

    /** 应激活方向存在 DOWN → 上报（不套用无光判据） */
    data class CrossDown(
        val reasons: List<String>,
    ) : CrossVerdict

    /** 数据缺失 → 报"数据缺失"，【不得】判定通过 */
    data class Unknown(
        val reasons: List<String>,
    ) : CrossVerdict
}

object CrossClassifier {
    /**
     * 对端口 [port] 依据其参与的 [links] 分类。
     *
     * @param port 端口名（如 "PORT-1-1-254"）
     * @param links 全量交叉链路（整条 link 缺席 = 无交叉）
     */
    fun classify(
        port: String,
        links: List<CrossLink>,
    ): CrossVerdict {
        val involved = links.filter { it.involves(port) }

        // 整条 link 缺席 = 无交叉（§4.5：存在性语义已实测确认）
        if (involved.isEmpty()) return CrossVerdict.Idle

        val downs = mutableListOf<String>()
        val unknowns = mutableListOf<String>()

        for (l in involved) {
            // ---- 应激活方向（§13.3 第 1 条）----
            //
            // ⚠️ 曾有一版实现按「端口在该 link 中的角色」裁剪方向：
            //    当 port 恰为 ONE_WAY 的 dst 时不判任何方向，直接返回 ActiveCross。
            //    【该做法是错的，已回退】——由独立核对（audit）指出并经重新推演确认：
            //
            //    设 ONE_WAY link A→B。src-dst-state 就是这条链路【唯一】应激活方向
            //    （A→B）的状态，而 【B 是该链路的收端，是唯一受损方】。
            //    前向 DOWN 时报 B 为 CrossDown 是正确结论，不是误报。
            //    若让 B 返回 ActiveCross（既跳过无光判据、又不上报），
            //    则当 A 侧未上报时该故障被【静默吞掉】。
            //    分类层问的是「这个口好不好」，让 B 对 A→B 免责等于对 B 的故障免疫。
            //
            //    至于 TWO_WAY 双端各报一次造成的 reasons 冗余，属展示层问题，
            //    应在引擎层按「同 link 同方向」去重，不该在分类层让某一端不负责。
            //
            // 故此处严格照 §13.3：ONE_WAY 只判 src→dst；TWO_WAY 两端都判。
            val directions: List<Boolean> =
                if (l.crossMode == CrossMode.ONE_WAY) listOf(true) else listOf(true, false)

            for (isForward in directions) {
                val state: LinkState? = if (isForward) l.srcDstState else l.dstSrcState
                // ⚠️ 文档 §13.3 伪码的 label 在返向分支仍写 "src->dst"（方向标错）。
                //    此处按真实方向标注：返向为 dst->src，便于人工定位故障。
                val dirLabel = if (isForward) "${l.srcPort}->${l.dstPort}" else "${l.dstPort}->${l.srcPort}"
                when (state) {
                    LinkState.LINK_DOWN -> downs += dirLabel
                    null -> unknowns += dirLabel // 读不到 ≠ DOWN（§4.5）
                    LinkState.LINK_UP -> Unit
                }
            }
        }

        // 多结果裁决：取最严重（§13.3 第 4 条）
        //
        // ⚠️ 已知 Down 优先于 Unknown：若某方向确知 DOWN 而另一方向读不到，
        //    报 CrossDown 而非 Unknown。理由——Down 是可行动的确定结论，
        //    若因另一条 link 读不到就降级成 Unknown，会【漏报真实故障】。
        //    Unknown 只用于"所有应激活方向都读不到"的情形。
        return when {
            downs.isNotEmpty() -> CrossVerdict.CrossDown(downs)
            unknowns.isNotEmpty() -> CrossVerdict.Unknown(unknowns)
            else -> CrossVerdict.ActiveCross
        }
    }

    /**
     * 端口使用判定（§13.2 检查项 11）。
     *
     * 某端口"已使用" ⟺ 出现在任一 CrossLink 的 src 或 dst。
     * ⚠️ key 是 src-port，作为 dst 的口不唯一 → 必须建双向索引。
     */
    fun isPortUsed(
        port: String,
        links: List<CrossLink>,
    ): Boolean = links.any { it.involves(port) }

    /**
     * 建双向索引，供检查项 11 与交叉感知共用。
     *
     * ⚠️ 不能只按 src-port 建索引：作为 dst 的口不唯一（list key 是 src-port），
     *    只按 key 索引会漏掉"仅作 dst 出现"的端口（§13.2）。
     */
    fun buildPortIndex(links: List<CrossLink>): Map<String, List<CrossLink>> {
        val index = mutableMapOf<String, MutableList<CrossLink>>()
        for (l in links) {
            index.getOrPut(l.srcPort) { mutableListOf() }.add(l)
            if (l.dstPort != l.srcPort) {
                index.getOrPut(l.dstPort) { mutableListOf() }.add(l)
            }
        }
        return index
    }

    /** 基于预建索引的分类，避免对每个口重复全量扫描。 */
    fun classifyWithIndex(
        port: String,
        index: Map<String, List<CrossLink>>,
    ): CrossVerdict {
        val involved = index[port] ?: return CrossVerdict.Idle
        return classify(port, involved)
    }
}
