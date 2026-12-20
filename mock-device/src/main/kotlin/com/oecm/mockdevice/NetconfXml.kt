/*
 * OECM — mock-device / XML 辅助
 * mock 内部的 DOM 读写工具：解析、序列化、子元素遍历、message-id 改写。
 *
 * 为什么用 JDK 原生 DOM 而不是引第三方库：
 *   ① 与 southbound 的解析层保持一致（本项目约束是「不引第三方 XML 库」）；
 *   ② mock 要构造的 XML 很简单（rpc-reply / data / rpc-error），DOM 足够且无依赖。
 *
 * ⚠️ 硬约束：mock 是**对端**，不是解析器。它刻意不做宽松容错：
 *    客户端发来的 XML 若不合法，真实设备会回 `malformed-message`，
 *    mock 必须同样回，否则客户端永远不会发现自己的报文坏了。
 */
package com.oecm.mockdevice

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.StringReader
import java.io.StringWriter
import javax.xml.parsers.DocumentBuilderFactory

internal object NetconfXml {
    /** NETCONF base 1.0 命名空间（§3 报文都用它）。 */
    const val BASE_NS: String = "urn:ietf:params:xml:ns:netconf:base:1.0"

    /** NETCONF base 1.0 的惯例前缀（`nc:operation` 等属性用）。 */
    const val NC_PREFIX: String = "nc"

    fun newDocument(): Document = newBuilder().newDocumentBuilder().newDocument()

    /** 严格解析：报文不合法时抛异常（由调用方转成 `malformed-message`）。 */
    fun parse(xml: String): Document {
        // 去掉 UTF-8 BOM：它是编码产物、不属于文档内容，但以字符流喂给解析器时
        // U+FEFF 会被当成"文档里有非法字符"而拒收。所有解析入口统一在这里剥，避免各处漏剥。
        val text = xml.removePrefix("\uFEFF")
        val builder = newBuilder().newDocumentBuilder()
        builder.setErrorHandler(null) // 默认即抛异常；显式写出来表明"不忽略"
        return builder.parse(InputSource(StringReader(text)))
    }

    /**
     * 尽力解析：不是合法 XML 时返回 null，**不抛异常**。
     *
     * ⚠️ 这专门给"判定/探测"用途（如"这个值是完整回复还是数据片段"）：判定函数在任何
     *    输入下都不得炸，否则一条配错的夹具会把整个会话线程带走，而调用方只会看到"连接断了"。
     */
    fun parseOrNull(xml: String): Document? =
        try {
            parse(xml)
        } catch (e: Exception) {
            null
        }

    /**
     * 取一段文本的**根元素 localName**；不是合法 XML 时返回 null（不抛异常）。
     *
     * 为什么要有它：任何"这段文本是什么形态"的判断都必须按 XML 结构走。
     * 用字符串前缀猜（`startsWith("<rpc-reply")`）只对"作者心里的那种写法"成立——
     * 声明、注释、处理指令、前导空白、命名空间前缀，任意一种合法写法都会让猜测落空，
     * 而落空的后果不是"报错"，是**静默走错分支**（详见 ResponseRules.isFullReply 的注释）。
     */
    fun rootElementName(xml: String): String? = parseOrNull(xml)?.documentElement?.let { name(it) }

    /**
     * 解析一段**片段**（可能没有唯一根元素、可能带 XML 声明）。
     *
     * 用途：`responses` 里配的 data 片段、`dataXml` 数据存储。
     * 若片段带 `<?xml ...?>` 声明，先剥掉——声明只能出现在文档开头，
     * 直接塞进包装元素会解析失败（且报错信息看不出是声明的位置问题）。
     */
    fun parseFragment(xml: String): List<Element> {
        val stripped = xml.trim().replace(Regex("^<\\?xml[^>]*\\?>\\s*"), "")
        if (stripped.isBlank()) return emptyList()
        val wrapped = "<oecm-fragment>$stripped</oecm-fragment>"
        val doc = parse(wrapped)
        return childElements(doc.documentElement)
    }

    /** 创建带 base 命名空间的元素。 */
    fun baseElement(
        doc: Document,
        localName: String,
    ): Element = doc.createElementNS(BASE_NS, localName)

    fun childElements(parent: Element?): List<Element> {
        parent ?: return emptyList()
        val out = mutableListOf<Element>()
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val n = nodes.item(i)
            if (n.nodeType == Node.ELEMENT_NODE) out += n as Element
        }
        return out
    }

    fun childElements(parent: Document): List<Element> = childElements(parent.documentElement)

    fun firstChild(
        parent: Element?,
        localName: String,
    ): Element? = childElements(parent).firstOrNull { it.localName == localName }

    fun childrenNamed(
        parent: Element,
        localName: String,
    ): List<Element> = childElements(parent).filter { it.localName == localName }

    /** 元素名字：命名空间感知解析器给出 localName，非感知时退回 tagName 去前缀。 */
    fun name(e: Element): String = e.localName ?: e.tagName.substringAfterLast(':')

    /**
     * 名字匹配（mock 的宽松度）：localName 必须相同；命名空间按 [namespacesCompatible] 判。
     */
    fun namesMatch(
        filter: Element,
        data: Element,
    ): Boolean {
        if (name(filter) != name(data)) return false
        return namespacesCompatible(filter.namespaceURI, data.namespaceURI)
    }

    /**
     * 命名空间兼容性：null 或 NETCONF base 命名空间都当作"未指定"（通配）。
     *
     * 为什么这样放宽：客户端的 `<filter>` 在 `<rpc xmlns="netconf-base">` 里，
     * 其子元素会**隐式继承** base 命名空间；而数据树里的同名节点在设备自己的
     * 命名空间（如 huawei 专有模型）里。若严格比对，测试里每个 filter 都要手抄
     * 长 URI，且失败信息只是"没匹配到"，看不出是命名空间问题。
     *
     * ⚠️ 代价说清：mock 因此**无法**用来验证"客户端把 filter 的命名空间写错了"——
     *    那是真机的职责（真机会返回空 data）。mock 只验证协议/行为，不验证模型命名空间。
     */
    fun namespacesCompatible(
        a: String?,
        b: String?,
    ): Boolean {
        val wildcardA = a == null || a == BASE_NS
        val wildcardB = b == null || b == BASE_NS
        return wildcardA || wildcardB || a == b
    }

    /** `nc:operation` 属性（base 命名空间）。 */
    fun operationOf(e: Element): String? = e.getAttributeNS(BASE_NS, "operation").takeIf { it.isNotBlank() }

    fun setOperation(
        e: Element,
        op: String,
    ) {
        e.setAttributeNS(BASE_NS, "$NC_PREFIX:operation", op)
    }

    fun serialize(
        node: Node,
        withDeclaration: Boolean = false,
    ): String {
        val factory =
            javax.xml.transform.TransformerFactory
                .newInstance()
        val transformer = factory.newTransformer()
        transformer.setOutputProperty(
            javax.xml.transform.OutputKeys.OMIT_XML_DECLARATION,
            if (withDeclaration) "no" else "yes",
        )
        transformer.setOutputProperty(javax.xml.transform.OutputKeys.ENCODING, "UTF-8")
        transformer.setOutputProperty(javax.xml.transform.OutputKeys.INDENT, "no")
        val out = StringWriter()
        transformer.transform(
            javax.xml.transform.dom
                .DOMSource(node),
            javax.xml.transform.stream
                .StreamResult(out),
        )
        return out.toString()
    }

    /** 序列化一个元素的**子节点**（用于把 filter 原文交给脚本化匹配）。 */
    fun innerXml(e: Element): String = childElements(e).joinToString("") { serialize(it) }

    /** 深拷贝元素（跨文档拷贝必须先 import）。 */
    fun copyOf(
        doc: Document,
        e: Element,
    ): Element = doc.importNode(e, true) as Element

    /**
     * 把 `message-id` 改成设备端看到的那个。
     *
     * ⚠️ 真实设备**回显**客户端的 message-id；mock 必须同样回显，否则
     *    "客户端在校验 message-id"这件事永远测不出来（客户端收什么就是什么）。
     */
    fun withMessageId(
        replyXml: String,
        messageId: String?,
    ): String {
        if (messageId == null) return replyXml
        return try {
            val doc = parse(replyXml)
            val root = doc.documentElement ?: return replyXml
            root.setAttribute("message-id", messageId)
            // ⚠️ 一律补上 XML 声明，**不再**用 `replyXml.contains("<?xml")` 猜"输入里有没有声明"：
            //    那是和前一个缺陷同类的"用文本猜结构"（注释里写一句 `<?xml` 就能骗过它）。
            //    真机回复本来就带声明，补上是更接近真机的行为。
            serialize(doc, withDeclaration = true)
        } catch (e: Exception) {
            // 脚本化回复本身不是合法 XML —— 那是夹具写错了，直接抛比静默返回更容易发现。
            throw IllegalArgumentException("脚本文回复不是合法 XML，无法回显 message-id：${e.message}", e)
        }
    }

    private fun newBuilder(): DocumentBuilderFactory =
        DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
            // 关掉 DTD/外部实体：mock 不需要，且这是"默认安全"的做法。
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
}
