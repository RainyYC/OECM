/*
 * NMLite — southbound-model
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
package com.nmlite.southbound.model

/** 对某端口，依据其参与的 links 得出的交叉裁决。 */
sealed interface CrossVerdict {

    /** 空闲 → 套用无光判据（== -60.0 dBm） */
    data object Idle : CrossVerdict

    /** 应激活方向均 UP → 跳过无光判据 */
    data object ActiveCross : CrossVerdict

    /** 应激活方向存在 DOWN → 上报（不套用无光判据） */
    data class CrossDown(val reasons: List<String>) : CrossVerdict

    /** 数据缺失 → 报"数据缺失"，【不得】判定通过 */
    data class Unknown(val reasons: List<String>) : CrossVerdict
}

object CrossClassifier {

    /**
     * 对端口 [port] 依据其参与的 [links] 分类。
     *
     * @param port 端口名（如 "PORT-1-1-254"）
     * @param links 全量交叉链路（整条 link 缺席 = 无交叉）
     */
    fun classify(port: String, links: List<CrossLink>): CrossVerdict {
        val involved = links.filter { it.involves(port) }

        // 整条 link 缺席 = 无交叉（§4.5：存在性语义已实测确认）
        if (involved.isEmpty()) return CrossVerdict.Idle

        val downs = mutableListOf<String>()
        val unknowns = mutableListOf<String>()

        for (l in involved) {
            // ---- 应激活方向的判定（§13.3 第 1 条）----
            //
            // ⚠️ 这里比 §13.3 伪码更严格：伪码只按 isForward 遍历，未校验端口自身
            //    在本 link 中的角色。若 port 恰是 ONE_WAY 的【dst】，伪码仍会去读
            //    srcDstState（即"该 link 的 src→dst 方向"）并据此为这个 dst 口上报——
            //    但该方向与这个口无关，会误报。
            //
            //    正确语义：一个口只对【以它为起点】的应激活方向负责。
            //      - port == srcPort：负责 src→dst 方向（无论 ONE_WAY 还是 TWO_WAY）
            //      - port == dstPort 且 TWO_WAY：负责 dst→src 方向
            //      - port == dstPort 且 ONE_WAY：该口是单向链路的【终点】，
            //        返向 src→dst 不经过它 → 无应激活方向 → 视为活跃（不套用无光判据）
            val directions: List<Boolean> = when {
                l.srcPort == port && l.crossMode == CrossMode.ONE_WAY -> listOf(true)
                l.srcPort == port -> listOf(true)
                l.dstPort == port && l.crossMode == CrossMode.ONE_WAY -> emptyList()
                else -> listOf(false)
            }

            for (isForward in directions) {
                val state: LinkState? = if (isForward) l.srcDstState else l.dstSrcState
                val dirLabel = if (isForward) "${l.srcPort}->${l.dstPort}" else "${l.dstPort}->${l.srcPort}"
                when (state) {
                    LinkState.LINK_DOWN -> downs += dirLabel
                    null -> unknowns += dirLabel   // 读不到 ≠ DOWN（§4.5）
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
    fun isPortUsed(port: String, links: List<CrossLink>): Boolean =
        links.any { it.involves(port) }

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
    fun classifyWithIndex(port: String, index: Map<String, List<CrossLink>>): CrossVerdict {
        val involved = index[port] ?: return CrossVerdict.Idle
        return classify(port, involved)
    }
}
