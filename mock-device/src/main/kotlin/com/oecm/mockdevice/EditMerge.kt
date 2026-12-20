/*
 * OECM — mock-device / edit-config 合并语义
 * RFC 6241 §7.2 的编辑操作子集：merge / replace / create / delete / remove。
 *
 * 为什么 mock 需要真的实现合并，而不是回个 `<ok/>` 了事：
 *   写路径（P4）要验证的是"下发之后设备状态真的变了"以及"改错了会被拒"。
 *   若 edit-config 只回 ok 不落状态，那么：
 *     - `<confirmed/>` 超时回滚就没有可观测的对象（回滚了个寂寞）；
 *     - `delete` 打到不存在的节点应当报 `data-missing`，mock 不实现就永远测不出来；
 *     - §4.6 的"pending confirmed 期间不能 delete"也无从复现。
 *   故这里实现一个**够用的**合并：只做子树级增删改，不做 YANG 校验（真机才校验）。
 *
 * ⚠️ 边界要说清：mock 不校验 YANG 模型（不检查叶子是否存在、类型是否合法）。
 *    它验证的是**协议侧行为**（谁的报文长什么样、设备怎么答），不是数据模型。
 */
package com.oecm.mockdevice

import org.w3c.dom.Element

internal object EditMerge {
    /** 合并失败（转成 rpc-error）。 */
    data class Failure(
        val errorTag: String,
        val message: String,
        val badElement: String?,
    )

    const val DEFAULT_OPERATION: String = "merge"

    /**
     * 把 `config` 的编辑内容合并进 `target`（原地修改）。
     *
     * @param defaultOperation `<default-operation>`（merge / replace / none），缺省 merge。
     * @return 失败时返回 [Failure]；成功返回 null。
     */
    fun apply(
        target: Element,
        config: Element,
        defaultOperation: String = DEFAULT_OPERATION,
    ): Failure? = applyChildren(target, config, defaultOperation)

    /** `config` 子树里是否含"删除类"操作（§4.6：pending confirmed 期间禁止 delete）。 */
    fun containsDelete(config: Element): Boolean {
        val op = NetconfXml.operationOf(config)
        if (op == "delete" || op == "remove") return true
        return NetconfXml.childElements(config).any { containsDelete(it) }
    }

    private fun applyChildren(
        target: Element,
        editParent: Element,
        defaultOperation: String,
    ): Failure? {
        for (edit in NetconfXml.childElements(editParent)) {
            val op = NetconfXml.operationOf(edit) ?: defaultOperation
            val byName = NetconfXml.childrenNamed(target, NetconfXml.name(edit))
            // 列表实例要靠"键"定位，不能把同名的实例一锅端：
            // delete PORT-1-1-1 只能删那一个，否则 data-missing 这类判断全是假的。
            val existing = instancesMatching(edit, byName)
            when (op) {
                "none" -> {
                    // RFC 6241 §7.2：none = 没有显式 nc:operation 的节点不动。
                    if (NetconfXml.operationOf(edit) == null) continue
                    mergeLike(target, edit, existing)?.let { return it }
                }

                "create" -> {
                    if (existing.isNotEmpty()) {
                        return Failure(
                            "data-exists",
                            "Data already exists for the requested node",
                            NetconfXml.name(edit),
                        )
                    }
                    target.appendChild(NetconfXml.copyOf(target.ownerDocument, edit))
                }

                "delete" -> {
                    if (existing.isEmpty()) {
                        return Failure(
                            "data-missing",
                            "Data does not exist for the requested node",
                            NetconfXml.name(edit),
                        )
                    }
                    existing.forEach { target.removeChild(it) }
                }

                "remove" -> existing.forEach { target.removeChild(it) }

                "replace" -> {
                    existing.forEach { target.removeChild(it) }
                    target.appendChild(stripOperation(target.ownerDocument, edit))
                }

                else -> mergeLike(target, edit, existing)?.let { return it }
            }
        }
        return null
    }

    /**
     * 按"键"从同名实例里定位被编辑的那些。
     *
     * ⚠️ mock **不解析 YANG 模型**，故键只能按形态推断：编辑元素里**第一个叶子**子元素
     *    当作键（YANG 的 key 在数据树里排在最前），用它的值筛选同名实例。
     *    推断不成立时（编辑里没有叶子 / 同名实例都没有这个叶子）退化为"按名匹配"。
     *
     * 为什么不能退化成"按名匹配"就完事：`<component nc:operation="delete"><name>PORT-9-9-9</name>`
     * 在真机上是"删一个不存在的实例 -> data-missing"，若 mock 把同名的 2 个实例都删掉，
     * 客户端就会以为路径写对了 —— 这正是"mock 比真机宽松"会掩盖的缺陷。
     *
     * 边界（有意为之，文档化）：真机会按 YANG 校验键的存在与类型，mock 不校验；
     * 因此 mock 上"少了键的编辑"可能被当成新建，而真机会报 missing-element。
     */
    private fun instancesMatching(
        edit: Element,
        byName: List<Element>,
    ): List<Element> {
        val key =
            NetconfXml.childElements(edit).firstOrNull { NetconfXml.childElements(it).isEmpty() }
                ?: return byName
        val keyName = NetconfXml.name(key)
        val withKey = byName.filter { NetconfXml.firstChild(it, keyName) != null }
        if (withKey.isEmpty()) return byName
        return withKey.filter { NetconfXml.firstChild(it, keyName)!!.textContent == key.textContent }
    }

    private fun mergeLike(
        target: Element,
        edit: Element,
        existing: List<Element>,
    ): Failure? {
        if (existing.isEmpty()) {
            target.appendChild(stripOperation(target.ownerDocument, edit))
            return null
        }
        val node = existing.first()
        if (NetconfXml.childElements(edit).isEmpty()) {
            // 叶子：用编辑值覆盖文本，并继承编辑侧属性（除 nc:operation）。
            node.textContent = edit.textContent
            copyAttributes(node, edit)
            return null
        }
        copyAttributes(node, edit)
        return applyChildren(node, edit, DEFAULT_OPERATION)
    }

    private fun copyAttributes(
        target: Element,
        from: Element,
    ) {
        val attrs = from.attributes
        for (i in 0 until attrs.length) {
            val a = attrs.item(i)
            if (a.localName == "operation" && a.namespaceURI == NetconfXml.BASE_NS) continue
            if (a.namespaceURI == null) {
                target.setAttribute(a.nodeName, a.nodeValue)
            } else {
                target.setAttributeNS(a.namespaceURI, a.nodeName, a.nodeValue)
            }
        }
    }

    private fun stripOperation(
        doc: org.w3c.dom.Document,
        edit: Element,
    ): Element {
        val copy = NetconfXml.copyOf(doc, edit)
        stripOperationInPlace(copy)
        return copy
    }

    private fun stripOperationInPlace(e: Element) {
        if (e.hasAttributeNS(NetconfXml.BASE_NS, "operation")) e.removeAttributeNS(NetconfXml.BASE_NS, "operation")
        NetconfXml.childElements(e).forEach { stripOperationInPlace(it) }
    }
}
