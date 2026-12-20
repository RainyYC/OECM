/*
 * OECM — southbound / parse
 * 命名空间感知的 DOM 遍历工具
 *
 * ⚠️ 本文件存在的唯一理由：契约约束 4 要求【不得只按 local name 匹配】。
 *    直接写 getElementsByTagName("state") 会同时命中：
 *      - 组件级 state（oc-platform 下：type/oper-status/description）
 *      - transceiver/state（platform/transceiver 下：laser-bias-current）
 *      - optical-port/state（line-common 下：input-power/output-power）
 *    三者 local name 全是 "state"，语义截然不同。同理 `link-state` 与 4 个
 *    atten 叶与 input-power 同处一个 state 容器，但来自【两个不同模块】。
 *
 * 设计要点：
 *  - 用 JDK 自带 DOM（javax.xml），不引第三方 XML 库（项目硬约束）。
 *  - 匹配 = local name 相等【且】命名空间相等。命名空间取 DOM 的
 *    getNamespaceURI()（即解析后的真实 URI，而非前缀字面量）——
 *    因此 <x:state xmlns:x="..."> 与 <state xmlns="..."> 等价，
 *    这是正确的：前缀只是书写形式。
 *  - 【宽松回退】：当元素没有声明任何命名空间（getNamespaceURI() 为 null）时，
 *    按 local name 匹配。理由见 [matches] 注释——这是为了容忍不带 xmlns 的
 *    片段样本（§4.5 的 <link> 片段就没有根命名空间），
 *    而不是为了放松真实响应的校验。
 */
package com.oecm.southbound.parse

import org.w3c.dom.Element
import org.w3c.dom.Node
import javax.xml.XMLConstants

/**
 * 一个"期望的 XML 元素"：命名空间 URI + local name。
 *
 * 用数据类而非字符串路径，是为了让调用点写成 `Q(NS_OC_PLATFORM, "component")`，
 * 无法退化成按 local name 匹配——本地名单独出现时无法通过类型检查拿到 URI。
 */
internal data class Q(
    val ns: String,
    val local: String,
) {
    override fun toString(): String = "{$ns}$local"
}

/** 直接子元素（跳过文本/注释节点）。 */
internal fun Element.childElements(): List<Element> {
    val out = ArrayList<Element>()
    val kids = childNodes
    for (i in 0 until kids.length) {
        val n = kids.item(i)
        if (n.nodeType == Node.ELEMENT_NODE) out += n as Element
    }
    return out
}

/** 首个匹配 [q] 的直接子元素；无则 null。 */
internal fun Element.child(q: Q): Element? = childElements().firstOrNull { it.matches(q) }

/** 全部匹配 [q] 的直接子元素（用于 list，如 sentry-config / thresholds）。 */
internal fun Element.children(q: Q): List<Element> = childElements().filter { it.matches(q) }

/**
 * 命名空间感知的匹配。
 *
 * ⚠️ 回退规则的边界（刻意收窄）：
 *    仅当元素【自身没有命名空间】时才允许按 local name 命中。
 *    若元素声明了命名空间但与 [q] 不同，则【一定不匹配】——
 *    因此同名叶来自不同模块时不可能互相串味。
 *
 *    这个回退存在的实际理由：§4.1/§4.2 样本中，`<optical-port xmlns=".../transport-line-common">`
 *    的【子元素】input-power 继承父命名空间，由 DOM 正确解析；但 §4.5 的交叉
 *    link 样本片段只有裸 <link>，若未来有人把样本裁成"无 xmlns 的最小片段"，
 *    严格匹配会让整棵树解析不出任何字段，且表现为"全部 null + 全部 missing"，
 *    与"设备真的没返回"无法区分。容忍无名空间片段可以避免这种自伤。
 */
internal fun Element.matches(q: Q): Boolean {
    if (localName != q.local && tagName != q.local) return false
    val actual = namespaceURI
    if (actual == null || actual.isEmpty()) return true // 无 ns 声明的片段：按 local name
    return actual == q.ns
}

/** 取匹配 [q] 的子元素文本（trim 后）；无元素返回 null；空文本返回 null【但不代表缺失】。 */
internal fun Element.childText(q: Q): String? = child(q)?.textContent?.trim()?.takeIf { it.isNotEmpty() }

/**
 * 取元素文本。空元素（<foo/>）返回 null。
 *
 * ⚠️ 语义提醒：返回 null 表示"值不可用"，【不】等于"该叶缺失"。
 *    是否记入 missingPaths 由调用方按【节点是否存在】判断——
 *    节点存在但值为空串属于设备异常，与节点不存在是两回事。
 */
internal fun Element.textOrNull(): String? = textContent?.trim()?.takeIf { it.isNotEmpty() }

/** 元素是否存在（用于区分"节点不存在"与"节点存在但值空"）。 */
internal fun Element.has(q: Q): Boolean = child(q) != null

// ============================================================================
// 文档解析
// ============================================================================

/**
 * 安全的 DocumentBuilderFactory。
 *
 * ⚠️ 必须显式关闭外部实体：输入来自设备（以及测试 fixtures），
 *    默认配置允许 DTD/外部实体引用，等于把 XXE 与"读到 /etc/passwd"的口子开在
 *    解析层。这里不是防御性编程洁癖——解析层的输入是网络数据。
 */
internal fun secureDocumentBuilderFactory(): javax.xml.parsers.DocumentBuilderFactory =
    javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true // 关掉它 = 契约约束 4 直接失效
        // 关闭 DTD 与外部实体（XXE）
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        setFeature("http://xml.org/sax/features/external-general-entities", false)
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
        setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        isXIncludeAware = false
        isExpandEntityReferences = false
    }
