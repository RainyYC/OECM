/*
 * OECM — mock-device / subtree filter
 * RFC 6241 §6.4.1 的子集过滤（subtree filtering），按**真实设备的能力边界**裁剪：
 *   - 支持：按节点名逐层选中（containment node），返回被选中的子树；
 *   - 支持：叶子按名选中（content match node 的**值被忽略**）；
 *   - 不支持：XPath（`<filter type="xpath">`）—— 由协议层直接回 rpc-error；
 *   - 不支持：叶子**值**过滤（§「只支持 subtree、不支持叶子值过滤」）。
 *
 * ⚠️ 为什么不支持"值过滤"这件事必须显式表达，而不是"顺手支持一下"：
 *    若 mock 比真机更宽松，客户端写 `<filter><name>PORT-1-1-1</name></filter>`
 *    期望只回一个口，在 mock 上能过、到真机上会回 284 个口 —— 那正是最容易被
 *    "环境差异"掩盖的一类缺陷。故 mock 必须与真机一样：值不参与匹配，
 *    filter 写叶子值等于只按名字选（返回全部同名实例）。
 *
 * ⚠️ 同样地，"filter 里出现 `nc:select`" 是真机上不被支持的能力，
 *    本文件提供 [usesSelectionNode] 供协议层拒绝，而不是悄悄按子树处理。
 */
package com.oecm.mockdevice

import org.w3c.dom.Document
import org.w3c.dom.Element

internal object SubtreeFilter {
    /**
     * 对 `data` 应用 `filter`，产出新的 `<data>` 元素。
     *
     * @param filter `<filter>` 元素本身（其子节点是选择条件）；null/空 = 不过滤，返回全部。
     * @return 新的 `<data>` 元素（挂在 `doc` 上）。
     */
    fun apply(
        data: Element,
        filter: Element?,
        doc: Document,
    ): Element {
        val out = NetconfXml.baseElement(doc, "data")
        val filterChildren = NetconfXml.childElements(filter)
        if (filter == null || filterChildren.isEmpty()) {
            NetconfXml.childElements(data).forEach { out.appendChild(NetconfXml.copyOf(doc, it)) }
            return out
        }
        selectInto(data, filter, out, doc)
        return out
    }

    /** filter 里是否用了 `nc:select`（XPath 风格的选择节点）——本设备不支持。 */
    fun usesSelectionNode(filter: Element?): Boolean {
        filter ?: return false
        if (filter.hasAttributeNS(NetconfXml.BASE_NS, "select")) return true
        return NetconfXml.childElements(filter).any { usesSelectionNode(it) }
    }

    private fun selectInto(
        dataParent: Element,
        filterParent: Element,
        outParent: Element,
        doc: Document,
    ) {
        for (condition in NetconfXml.childElements(filterParent)) {
            val candidates = NetconfXml.childElements(dataParent).filter { NetconfXml.namesMatch(condition, it) }
            for (dataChild in candidates) {
                val conditionIsLeaf = NetconfXml.childElements(condition).isEmpty()
                if (conditionIsLeaf) {
                    // content match node（叶子）：**只按名字选**，值不参与比对。
                    // 故数据侧无论什么值都返回（这正是"不支持叶子值过滤"的表现）。
                    outParent.appendChild(NetconfXml.copyOf(doc, dataChild))
                    continue
                }
                if (NetconfXml.childElements(dataChild).isEmpty()) continue // 数据是叶子、filter 要深入 -> 选不中
                val shell = doc.importNode(dataChild, false) as Element
                selectInto(dataChild, condition, shell, doc)
                // 一个子节点都没选中 -> 不返回空壳（RFC 6241 的 containment 语义：
                // 只有"选到了内容"的容器才出现在结果里）。
                if (NetconfXml.childElements(shell).isNotEmpty()) outParent.appendChild(shell)
            }
        }
    }
}
