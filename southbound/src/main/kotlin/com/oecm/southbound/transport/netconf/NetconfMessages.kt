/*
 * OECM — southbound / transport / netconf
 * NETCONF 报文的构造与判定（§8 / §1.4 / §4.6）
 *
 * 本文件只做三件事，都是**纯函数**（不碰 IO、不碰 SSH），因此可以脱离设备单测：
 *   1. 给 RPC 注入/替换 message-id（§9.1 的审计三要素之一）
 *   2. 解析 hello（session-id 与 capabilities）
 *   3. 判定回复：**无 rpc-error 即成功**
 *
 * ⚠️⚠️ 【本文件最要紧的一条：成功 `<get>` 回复【没有】`<ok/>`】
 *    §1.4 实测：`<ok/>` 只出现在 edit-config / commit 这类**操作类**回复里；
 *    成功的 `<get>` 回复只有 `<data>`。若把 `<ok/>` 当成功标志，
 *    检查路径会**永远判失败**——而失败信息看起来像"设备不支持该操作"，
 *    排查方向完全错。故本文件只提供 [NetconfMessages.isSuccess]（无 rpc-error 即成功），
 *    并**刻意不提供任何 `hasOk` 之类的便捷方法**：没有那个入口，就没人会误用。
 *
 * ⚠️ 【XML 解析复用 parse 包的加固工厂】
 *    `secureDocumentBuilderFactory()` 已关闭 DTD/外部实体（XXE）。本层输入同样是
 *    网络数据，必须用同一份加固配置——再写一份就等于多一个漏配的机会。
 */
package com.oecm.southbound.transport.netconf

import com.oecm.southbound.parse.secureDocumentBuilderFactory
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

/** NETCONF base 1.0 的命名空间（`<rpc>` / `<rpc-reply>` / `<rpc-error>` 都在此下）。 */
const val NS_NETCONF_BASE: String = "urn:ietf:params:xml:ns:netconf:base:1.0"

/** 设备 hello 的解析结果。 */
data class NetconfHello(
    /** 设备分配的会话 id。§9.1 的 who 要记"会话 id"——长会话复用会掩盖发起方，故此值必须留存。 */
    val sessionId: Int?,
    /** 设备通告的能力 URN 列表（原样，便于诊断与调试）。 */
    val capabilities: List<String>,
) {
    /** 设备是否通告 candidate 数据存储（写路径的前提，§4.6：写走 candidate + confirmed-commit）。 */
    fun supportsCandidate(): Boolean =
        capabilities.any {
            // ⚠️ 通告形态是 `…capability:candidate:1.0`（**带版本号后缀**）。
            //    写成 endsWith(":candidate") 会永远判假——而症状是"明明支持 candidate，
            //    写路径却被判定为不可用"，排查方向会跑到设备能力上去。
            val c = it.trim()
            c == "urn:ietf:params:netconf:capability:candidate" ||
                c.startsWith("urn:ietf:params:netconf:capability:candidate:")
        }

    /** 设备是否通告 confirmed-commit（写路径的安全网）。 */
    fun supportsConfirmedCommit(): Boolean =
        capabilities.any { it.startsWith("urn:ietf:params:netconf:capability:confirmed-commit:") }

    /** 是否通告 NETCONF 1.1（chunked framing 的 1.1 形态）。 */
    fun supportsBase11(): Boolean = capabilities.any { it == "urn:ietf:params:netconf:base:1.1" }
}

/**
 * 一条 `rpc-error`（RFC6241 §4.3 的字段子集：够定位问题即可，不追求全字段）。
 *
 * @param errorType protocol / application / ...
 * @param errorTag in-use / invalid-value / operation-failed ...
 * @param severity error / warning（缺省视为 error）
 * @param message 设备给的人可读说明——**这是排查的主要线索，必须原样透出**
 * @param errorPath 出错的报文路径（设备常给）
 */
data class NetconfRpcError(
    val errorType: String?,
    val errorTag: String?,
    val severity: String,
    val message: String?,
    val errorPath: String?,
) {
    /** warning 不使 RPC 失败：RFC6241 明确 warning 表示"操作成功但有问题"。 */
    val isWarning: Boolean get() = severity.equals("warning", ignoreCase = true)

    override fun toString(): String =
        buildString {
            append("rpc-error[type=").append(errorType ?: "?").append(", tag=").append(errorTag ?: "?")
            append(", severity=").append(severity)
            message?.let { append(", message=\"").append(it).append('"') }
            errorPath?.let { append(", path=").append(it) }
            append(']')
        }
}

/**
 * 设备回了 `rpc-error`（severity=error）时抛出的异常。
 *
 * ⚠️ 刻意带 [messageId]：§9.1 的审计 who 三要素之一是 RPC message-id，
 *    出错路径同样要能把这个 id 记进审计/日志，否则"哪一次写失败了"说不清。
 */
class NetconfRpcErrorException(
    val messageId: Int?,
    val errors: List<NetconfRpcError>,
    val replyXml: String,
) : Exception(buildMessage(messageId, errors)) {
    private companion object {
        fun buildMessage(
            messageId: Int?,
            errors: List<NetconfRpcError>,
        ): String =
            "设备拒绝 RPC（message-id=${messageId ?: "?"}）：" +
                errors.filterNot { it.isWarning }.joinToString("；")
    }
}

/** 报文构造与判定。全部为纯函数。 */
object NetconfMessages {
    /** 数字字符集（message-id 注入用）。 */
    private const val XML_DECL_PREFIX = "<?xml"

    // ========================================================================
    // 1. message-id
    // ========================================================================

    /**
     * 给 RPC 报文注入/替换根元素上的 `message-id`。
     *
     * ⚠️⚠️ 【为什么是字符串级替换，而不是 DOM 解析后重新序列化】
     *    DOM 往返会重排属性、改引号、可能把 `<confirmed/>` 写成 `<confirmed></confirmed>`。
     *    而 §4.6 的实测约束恰恰是**报文形态**：confirmed-commit 必须是**空** `<confirmed/>`，
     *    写成 `<confirmed>true</confirmed>` 设备会报 `Invalid empty value length 4`。
     *    故本方法除 message-id 的值外，**逐字节保留**调用方给的报文（包括空白与自闭合形态）。
     *
     * 规则：
     *  - 报文必须以 `<rpc` 作为根元素（Rpc.xml 的契约是"完整 RPC 报文体"）；
     *    找不到根元素就**报错**，而不是猜着插入——猜错会发出一条语义不同的报文。
     *  - 根元素上已有 `message-id="…"` → 只替换该属性的值；
     *    没有 → 在开始标签结束前插入一个新属性。
     */
    fun injectMessageId(
        rpcXml: String,
        messageId: Int,
    ): String {
        val rootStart =
            findRpcRootStart(rpcXml)
                ?: throw NetconfProtocolException(
                    "RPC 报文缺少根元素 <rpc>，无法注入 message-id。契约是「完整 RPC 报文体」，" +
                        "例如：<rpc xmlns=\"$NS_NETCONF_BASE\"><get/></rpc>。" +
                        "报文前 120 字符：${rpcXml.take(120)}",
                )
        val tagEnd =
            findStartTagEnd(rpcXml, rootStart)
                ?: throw NetconfProtocolException("RPC 报文的 <rpc> 开始标签未闭合（缺少 '>'）：${rpcXml.take(120)}")

        val tag = rpcXml.substring(rootStart, tagEnd)
        val attrRegex = Regex("""message-id\s*=\s*("[^"]*"|'[^']*')""")
        val replaced =
            if (attrRegex.containsMatchIn(tag)) {
                tag.replace(attrRegex, "message-id=\"$messageId\"")
            } else {
                // 自闭合 `<rpc/>` 也要正确处理：插在 '/' 之前。
                // ⚠️ 判据必须看 **'>' 之前**的那段是否以 '/' 结尾——直接看整个 tag
                //    永远以 '>' 结尾，判据恒为假（真踩过：属性被插到了 '/' 之后，
                //    `.../>` 变成 `.../ message-id="5">`，设备会判非法报文）。
                val gt = tag.lastIndexOf('>')
                val selfClosing = tag.substring(0, gt).trimEnd().endsWith("/")
                if (selfClosing) {
                    // ⚠️ 还要限定在 '>' 之前找这个 '/'：xmlns 的 URI 本身就是一串 '/'。
                    val slash = tag.lastIndexOf('/', gt)
                    tag.substring(0, slash) + " message-id=\"$messageId\"" + tag.substring(slash)
                } else {
                    tag.substring(0, gt) + " message-id=\"$messageId\"" + tag.substring(gt)
                }
            }
        return rpcXml.substring(0, rootStart) + replaced + rpcXml.substring(tagEnd)
    }

    /** 找到 `<rpc` 的起始下标（跳过 XML 声明、注释与空白）。找不到返回 null。 */
    private fun findRpcRootStart(xml: String): Int? {
        var i = 0
        while (i < xml.length) {
            // 跳过空白
            while (i < xml.length && xml[i].isWhitespace()) i++
            if (i >= xml.length) return null
            if (xml.startsWith(XML_DECL_PREFIX, i)) {
                val end = xml.indexOf("?>", i)
                if (end < 0) return null
                i = end + 2
                continue
            }
            if (xml.startsWith("<!--", i)) {
                val end = xml.indexOf("-->", i)
                if (end < 0) return null
                i = end + 3
                continue
            }
            // 根元素必须叫 rpc（后随空白或 '>' 或 '/'）
            if (!xml.startsWith("<rpc", i)) return null
            val next = xml.getOrNull(i + 4)
            return if (next == null || next.isWhitespace() || next == '>' || next == '/') i else null
        }
        return null
    }

    /** 从 [from] 处的开始标签找到 '>' 的下标（含）。 */
    private fun findStartTagEnd(
        xml: String,
        from: Int,
    ): Int? {
        var i = from
        var quote: Char? = null
        while (i < xml.length) {
            val c = xml[i]
            when {
                quote != null -> if (c == quote) quote = null
                c == '"' || c == '\'' -> quote = c
                c == '>' -> return i + 1
            }
            i++
        }
        return null
    }

    /** 取回复报文根元素上的 `message-id`（设备会回带，见 §9.1）。取不到返回 null。 */
    fun extractMessageId(xml: String): Int? =
        runCatching {
            val doc = parse(xml)
            doc.documentElement
                .getAttribute("message-id")
                .trim()
                .toIntOrNull()
        }.getOrNull()

    /**
     * 取 `<rpc>` 下**第一条操作元素**的 localName（如 `get` / `edit-config`）。
     *
     * ⚠️ 用元素名而不是"报文里包含某子串"：后者会把 `<filter>` 里恰好出现的文字
     *    当成操作名（例如过滤条件里带 "commit"），从而把只读请求误判成写请求/
     *    或把写请求误判成只读——后者会引发重放（见 [NetconfRpcKind]）。
     *
     * @return 操作名；报文非法或根元素不是 `<rpc>` 时返回 null
     */
    fun operationName(rpcXml: String): String? =
        runCatching {
            val doc = parse(rpcXml)
            val root = doc.documentElement
            if (root.localName != "rpc") return@runCatching null
            childElements(root).firstOrNull()?.localName
        }.getOrNull()

    // ========================================================================
    // 2. hello
    // ========================================================================

    /**
     * 解析设备 hello。
     *
     * ⚠️ 设备 hello 不带 message-id（RFC6241：hello 不是 RPC），只带 `session-id` 与 `capabilities`。
     */
    fun parseHello(helloXml: String): NetconfHello {
        val doc = parse(helloXml)
        val root = doc.documentElement
        // ⚠️ session-id 是 hello 的**子元素**（RFC6241 §8.1），不是属性。
        //    先按子元素取，再容忍个别实现把它写成属性。
        val sessionId =
            childElements(root)
                .firstOrNull { it.localName == "session-id" }
                ?.textContent
                ?.trim()
                ?.toIntOrNull()
                ?: root.getAttribute("session-id").trim().toIntOrNull()
        val caps = ArrayList<String>()
        val nodes = root.getElementsByTagNameNS(NS_NETCONF_BASE, "capability")
        for (i in 0 until nodes.length) {
            val text = nodes.item(i).textContent?.trim()
            if (!text.isNullOrEmpty()) caps.add(text)
        }
        // 兜底：设备若用了别的 ns 前缀/未声明 ns，按 local name 再扫一遍（仅此一处放宽）。
        if (caps.isEmpty()) {
            childElements(root).filter { it.localName == "capabilities" }.forEach { capsEl ->
                childElements(capsEl).filter { it.localName == "capability" }.forEach { c ->
                    c.textContent
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { caps.add(it) }
                }
            }
        }
        return NetconfHello(sessionId = sessionId, capabilities = caps)
    }

    // ========================================================================
    // 3. 回复判定
    // ========================================================================

    /**
     * 取出回复里的全部 `rpc-error`。
     *
     * ⚠️ 报文**解析失败**时抛 [NetconfProtocolException]，**绝不当成"没有 rpc-error 所以成功"**：
     *    把畸形回复判成功，会让"设备返回了一堆乱码"表现为"检查通过"。
     */
    fun rpcErrors(replyXml: String): List<NetconfRpcError> {
        val doc = parse(replyXml)
        val result = ArrayList<NetconfRpcError>()
        val nodes = doc.getElementsByTagNameNS(NS_NETCONF_BASE, "rpc-error")
        if (nodes.length > 0) {
            for (i in 0 until nodes.length) result.add(fromElement(nodes.item(i) as Element))
            return result
        }
        // 兜底：未声明 base ns 的设备实现（按 local name 扫一遍）。
        allElements(doc.documentElement)
            .filter { it.localName == "rpc-error" }
            .forEach { result.add(fromElement(it)) }
        return result
    }

    /**
     * 成功判据：**没有任何 severity=error 的 rpc-error**。
     *
     * ⚠️ 这就是"无 rpc-error 即成功"。**不要**去找 `<ok/>`：成功的 `<get>` 回复里没有它。
     */
    fun isSuccess(replyXml: String): Boolean = rpcErrors(replyXml).none { !it.isWarning }

    /**
     * 判定一条回复；失败时抛 [NetconfRpcErrorException]（带 message-id 与设备原文原因）。
     *
     * 本方法被传输层在**每个** RPC 后调用——它是"不把错误当成功"的唯一收口点。
     */
    fun requireSuccess(
        replyXml: String,
        messageId: Int?,
    ) {
        val errors = rpcErrors(replyXml)
        val fatal = errors.filterNot { it.isWarning }
        if (fatal.isNotEmpty()) {
            throw NetconfRpcErrorException(
                messageId = extractMessageId(replyXml) ?: messageId,
                errors = fatal,
                replyXml = replyXml,
            )
        }
    }

    // ========================================================================
    // 内部：DOM 访问
    // ========================================================================

    private fun parse(xml: String): Document {
        val trimmed = xml.trim()
        if (trimmed.isEmpty()) throw NetconfProtocolException("报文为空，无法解析")
        return try {
            val factory: DocumentBuilderFactory = secureDocumentBuilderFactory()
            factory.newDocumentBuilder().parse(InputSource(StringReader(trimmed)))
        } catch (e: NetconfProtocolException) {
            throw e
        } catch (e: Exception) {
            throw NetconfProtocolException(
                "报文不是合法 XML：${e.javaClass.simpleName}: ${e.message}；" +
                    "前 200 字符：${trimmed.take(200)}",
                e,
            )
        }
    }

    private fun fromElement(el: Element): NetconfRpcError {
        fun childText(local: String): String? =
            childElements(el)
                .firstOrNull { it.localName == local }
                ?.textContent
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        return NetconfRpcError(
            errorType = childText("error-type"),
            errorTag = childText("error-tag"),
            severity = childText("error-severity") ?: "error",
            message = childText("error-message"),
            errorPath = childText("error-path"),
        )
    }

    private fun childElements(node: Node): List<Element> {
        val list = ArrayList<Element>()
        var child = node.firstChild
        while (child != null) {
            if (child.nodeType == Node.ELEMENT_NODE) list.add(child as Element)
            child = child.nextSibling
        }
        return list
    }

    private fun allElements(root: Element): List<Element> {
        val out = ArrayList<Element>()

        fun walk(el: Element) {
            out.add(el)
            childElements(el).forEach { walk(it) }
        }
        walk(root)
        return out
    }
}

/**
 * 常用 RPC 报文模板。
 *
 * ⚠️ 【为什么提供模板，而不是让每个调用方自己拼字符串】
 *    写路径的报文形态有一条**实测硬约束**（§4.6）：
 *    confirmed-commit 必须是**空** `<confirmed/>`。自己拼字符串时，
 *    "顺手写个 true"是极自然的动作，而后果是设备报 `Invalid empty value length 4`——
 *    一个从报错信息完全看不出原因的失败。把它固化成模板，这个错误就不存在了。
 *
 * ⚠️ 模板**不含** message-id：由传输层统一注入并递增（§8：每个 RPC 递增，
 *    且 §9.1 的审计 who 要靠它）。这样"两个地方各自编号"的分叉不可能发生。
 */
object NetconfRpcTemplates {
    /**
     * 一次全量 `<get>`（subtree 过滤）。
     *
     * ⚠️⚠️ 【禁止逐口 RPC】§4.8 实测：284 口逐口过滤外推 P95 **640 秒（10.7 分钟）**。
     *    检查路径只允许**一次全量 get**，然后在客户端侧过滤。
     *    本模板默认 `filter = null`（全量）；传 subtree 过滤是给"明确只要一小棵子树"的场景，
     *    不要用它把"一次全量"拆成 N 次按口请求。
     *
     * @param subtreeFilter 可选的 subtree 过滤报文（**只能 subtree，不支持 XPath**）。
     *        已校验：含 `xpath` 时直接报错，而不是把不支持的东西发给设备再收一个费解的 rpc-error。
     */
    fun get(subtreeFilter: String? = null): String {
        if (subtreeFilter == null) {
            return """<rpc xmlns="$NS_NETCONF_BASE"><get/></rpc>"""
        }
        require(!subtreeFilter.contains("xpath", ignoreCase = true)) {
            "只支持 subtree 过滤，不支持 XPath（§1.4 实测）：$subtreeFilter"
        }
        return """<rpc xmlns="$NS_NETCONF_BASE"><get><filter type="subtree">""" +
            subtreeFilter.trim() + "</filter></get></rpc>"
    }

    /** 一次 `<get-config>`（读 candidate/running 配置）。 */
    fun getConfig(
        source: String = "running",
        subtreeFilter: String? = null,
    ): String {
        require(source == "running" || source == "candidate" || source == "startup") {
            "非法的 <source>：$source"
        }
        val filter =
            subtreeFilter?.let {
                require(!it.contains("xpath", ignoreCase = true)) { "只支持 subtree 过滤，不支持 XPath" }
                """<filter type="subtree">${it.trim()}</filter>"""
            } ?: ""
        return """<rpc xmlns="$NS_NETCONF_BASE"><get-config><source><$source/></source>$filter</get-config></rpc>"""
    }

    /**
     * `<edit-config>` 到 **candidate**（§4.6：禁止直接写 running）。
     *
     * @param configContent 配置内容 XML（`<config>` 里的子内容）。
     */
    fun editConfigCandidate(configContent: String): String =
        """<rpc xmlns="$NS_NETCONF_BASE"><edit-config><target><candidate/></target>""" +
            "<config>" + configContent.trim() + "</config></edit-config></rpc>"

    /**
     * `<commit>` + **空** `<confirmed/>`（§4.6 实测硬约束）。
     *
     * ⚠️ 这里 `<confirmed/>` 是自闭合空元素，**没有** `true`。
     *    1.1 风格的 `<confirmed>true</confirmed>` 会被设备拒绝：
     *    `Invalid empty value length 4`。
     *
     * @param confirmTimeoutSeconds 未确认即回滚的超时（秒）。默认 120（2 分钟）——
     *        §4.6 说确认兜底可靠，但**创建用短超时自清理**，不要给一个几小时的窗口，
     *        否则崩溃后设备会长时间停在 pending 状态（期间同设备 delete 会报
     *        `The request requires a resource that already is in use`）。
     */
    fun commitConfirmed(confirmTimeoutSeconds: Int = 120): String {
        require(confirmTimeoutSeconds in 1..600) {
            "confirm-timeout 应在 1..600 秒之间（RFC6241 默认 600）：$confirmTimeoutSeconds"
        }
        return """<rpc xmlns="$NS_NETCONF_BASE"><commit><confirmed/>""" +
            "<confirm-timeout>$confirmTimeoutSeconds</confirm-timeout></commit></rpc>"
    }

    /** 确认刚才的 confirmed-commit（第二次 `<commit>`，不带 `<confirmed/>`）。 */
    fun commitConfirming(): String = """<rpc xmlns="$NS_NETCONF_BASE"><commit/></rpc>"""
}
