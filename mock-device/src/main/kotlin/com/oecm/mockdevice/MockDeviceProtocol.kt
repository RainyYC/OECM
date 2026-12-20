/*
 * OECM — mock-device / NETCONF 协议侧状态机
 *
 * 本文件**不碰 socket**：输入一段 RPC 原文，输出一段回复原文。这样做的理由：
 *   - 协议侧行为（hello 协商 / message-id / 子树过滤 / candidate+confirmed-commit）
 *     可以写成快、稳的单测，不必每次都起 SSH；
 *   - SSH 层只剩下 framing 与 IO，两层各自可被独立验证（出问题时能立刻定位是哪层）。
 *
 * 与真机对齐的四个【实测约束】（goal-V2.2 §1.4 / §4.6，不是推测）：
 *   ① 成功 `<get>` 的回复里**没有** `<ok/>`（`<ok/>` 只属于 edit-config 一类）；
 *   ② `<commit><confirmed/></commit>` 的 `<confirmed/>` **必须是空元素**；
 *      写成 `<confirmed>true</confirmed>` 必须被拒，且错误信息里带
 *      `Invalid empty value length 4`（照抄真机字符串，客户端才有东西可断言）；
 *   ③ pending confirmed-commit 存活期内**禁止 delete**：
 *      报 `The request requires a resource that already is in use`；
 *   ④ `discard-changes` 未被通告 → 直接拒，不给"顺手支持一下"的假象。
 */
package com.oecm.mockdevice

import org.w3c.dom.Document
import org.w3c.dom.Element

/** 设备通告的能力（goal §4 记录的真机 61 项能力的子集：只保留本项目会用的）。 */
internal val MOCK_CAPABILITIES: List<String> =
    listOf(
        "urn:ietf:params:netconf:base:1.0",
        "urn:ietf:params:netconf:base:1.1",
        "urn:ietf:params:netconf:capability:writable-running:1.0",
        "urn:ietf:params:netconf:capability:candidate:1.0",
        "urn:ietf:params:netconf:capability:confirmed-commit:1.0",
        "urn:ietf:params:netconf:capability:confirmed-commit:1.1",
        "urn:ietf:params:netconf:capability:rollback-on-error:1.0",
        "urn:ietf:params:netconf:capability:validate:1.0",
        "urn:ietf:params:netconf:capability:validate:1.1",
        "urn:ietf:params:netconf:capability:startup:1.0",
        "urn:ietf:params:netconf:capability:notification:1.0",
        "urn:ietf:params:netconf:capability:interleave:1.0",
    )

/** confirmed-commit 的超时回滚调度口（可注入，便于不起真定时器地做单测）。 */
internal fun interface RollbackScheduler {
    /** @return 取消句柄。 */
    fun schedule(
        timeoutSeconds: Long,
        action: () -> Unit,
    ): () -> Unit
}

/** hello 交换结果。 */
internal data class HelloResult(
    /** 客户端通告的能力。 */
    val clientCapabilities: List<String>,
    /** 是否协商到 RFC 6242 分块 framing（双方都通告 base:1.1）。 */
    val chunkedFraming: Boolean,
)

/** 一次 RPC 处理结果。 */
internal data class RpcOutcome(
    val reply: String,
    /** `<close-session>` 之后服务端要关通道（RFC 6242 §5）。 */
    val closeChannel: Boolean = false,
)

internal class MockDeviceProtocol(
    private val config: MockDeviceConfig,
    private val sessionId: Int,
    private val scheduler: RollbackScheduler,
    private val capabilities: List<String> = MOCK_CAPABILITIES,
) {
    private class Pending(
        val snapshot: Document,
        val timeoutSeconds: Long,
        val cancel: () -> Unit,
    )

    private val rules = ResponseRules(config.responses)

    /** running 数据存储（`<data>` 的子节点 = 数据树）。 */
    private var running: Document = newStore()

    /** candidate 数据存储：edit-config 写它，commit 才落到 running。 */
    private var candidate: Document = copyOfStore(running)

    private var pending: Pending? = null

    // ---------------------------------------------------------------- hello

    fun hello(): String =
        buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            append("<hello xmlns=\"${NetconfXml.BASE_NS}\">\n")
            append("  <capabilities>\n")
            capabilities.forEach { append("    <capability>$it</capability>\n") }
            append("  </capabilities>\n")
            append("  <session-id>$sessionId</session-id>\n")
            append("</hello>\n")
        }

    /**
     * 处理客户端 hello。
     *
     * @throws IllegalArgumentException hello 不合法 —— RFC 6242 §3.1 要求此时**终止会话**，
     *   故这里是抛异常而不是回 rpc-error（hello 不是 RPC）。
     */
    fun onClientHello(helloXml: String): HelloResult {
        val doc = NetconfXml.parse(helloXml)
        val root =
            doc.documentElement
                ?: throw IllegalArgumentException("客户端 hello 没有根元素")
        if (NetconfXml.name(root) != "hello") {
            throw IllegalArgumentException("客户端首条报文不是 <hello>，而是 <${NetconfXml.name(root)}>")
        }
        val caps =
            NetconfXml
                .childElements(NetconfXml.firstChild(root, "capabilities"))
                .filter { NetconfXml.name(it) == "capability" }
                .map { it.textContent.trim() }
                .filter { it.isNotEmpty() }
        val both11 = caps.contains(BASE_11) && capabilities.contains(BASE_11)
        return HelloResult(caps, both11)
    }

    // ------------------------------------------------------------------ RPC

    fun handleRpc(rpcXml: String): RpcOutcome =
        synchronized(this) {
            val doc =
                try {
                    NetconfXml.parse(rpcXml)
                } catch (e: Exception) {
                    return@synchronized RpcOutcome(malformedMessage(rpcXml, e.message ?: "XML 解析失败"))
                }
            val rpc =
                doc.documentElement
                    ?: return@synchronized RpcOutcome(malformedMessage(rpcXml, "没有根元素"))
            if (NetconfXml.name(rpc) != "rpc") {
                return@synchronized RpcOutcome(
                    errorReply(
                        null,
                        "unknown-element",
                        "根元素必须是 <rpc>，实际是 <${NetconfXml.name(rpc)}>",
                        NetconfXml.name(rpc),
                    ),
                )
            }
            val messageId = rpc.getAttribute("message-id").takeIf { it.isNotBlank() }
            val operation =
                NetconfXml.childElements(rpc).firstOrNull()
                    ?: return@synchronized RpcOutcome(
                        errorReply(messageId, "missing-element", "Missing <rpc> operation", "rpc"),
                    )
            val opName = NetconfXml.name(operation)
            val filter = NetconfXml.firstChild(operation, "filter")

            // ① 脚本化响应优先：它承载"异常路径"（rpc-error、message-id 不匹配等）。
            rules.match(rpcXml.trim(), opName, filter?.let { NetconfXml.innerXml(it) })?.let { hit ->
                return@synchronized RpcOutcome(renderScripted(hit, messageId, opName, filter))
            }

            // ② 内建协议行为。
            return@synchronized builtin(opName, operation, filter, messageId)
        }

    /** 通道关闭时的收尾：pending confirmed-commit 立即回滚（= 真机的超时回滚）。 */
    fun onChannelClosed(): Unit =
        synchronized(this) {
            rollbackPendingLocked()
        }

    // ------------------------------------------------------------ 测试/诊断口

    fun runningXml(): String = synchronized(this) { NetconfXml.serialize(running.documentElement) }

    fun candidateXml(): String = synchronized(this) { NetconfXml.serialize(candidate.documentElement) }

    fun isPendingConfirmed(): Boolean = synchronized(this) { pending != null }

    // ------------------------------------------------------------- 内建行为

    private fun builtin(
        opName: String,
        op: Element,
        filter: Element?,
        messageId: String?,
    ): RpcOutcome =
        when (opName) {
            "get", "get-config" -> getReply(op, filter, messageId)
            "edit-config" -> editConfig(op, messageId)
            "commit" -> commit(op, messageId)
            "cancel-commit" -> cancelCommit(messageId)
            "delete-config" -> deleteConfig(op, messageId)
            "discard-changes" ->
                RpcOutcome(
                    errorReply(
                        messageId,
                        "operation-not-supported",
                        "discard-changes is not supported by this device",
                        "discard-changes",
                    ),
                )

            "validate" -> RpcOutcome(okReply(messageId))
            "close-session" -> RpcOutcome(okReply(messageId), closeChannel = true)
            "kill-session" ->
                RpcOutcome(
                    errorReply(
                        messageId,
                        "operation-not-supported",
                        "kill-session is not supported by this mock",
                        "kill-session",
                    ),
                )

            // 未实现的操作走 defaultResponse（冻结配置里给的语义就是"无匹配时的默认回复"）。
            else -> RpcOutcome(defaultResponseReply(messageId))
        }

    /**
     * `defaultResponse` 的渲染：配错了（不是合法 XML）要回 rpc-error 点名它，
     * 而不是让 IllegalArgumentException 把会话线程带走、客户端只看到"连接断了"。
     */
    private fun defaultResponseReply(messageId: String?): String =
        try {
            NetconfXml.withMessageId(config.defaultResponse, messageId)
        } catch (e: Exception) {
            errorReply(messageId, "operation-failed", "defaultResponse 不是合法 XML：${e.message}", null)
        }

    private fun getReply(
        op: Element,
        filter: Element?,
        messageId: String?,
    ): RpcOutcome {
        val filterType = filter?.getAttribute("type")?.takeIf { it.isNotBlank() }
        if (filterType != null && filterType != "subtree") {
            // 真机只支持 subtree；XPath 必须被拒，否则客户端会以为自己的 XPath 有效。
            return RpcOutcome(
                errorReply(
                    messageId,
                    "operation-not-supported",
                    "Filter type <$filterType> is not supported",
                    "filter",
                ),
            )
        }
        if (SubtreeFilter.usesSelectionNode(filter)) {
            return RpcOutcome(
                errorReply(
                    messageId,
                    "operation-not-supported",
                    "nc:select (XPath selection) is not supported",
                    "select",
                ),
            )
        }
        val source =
            NetconfXml.firstChild(op, "source")?.let { src ->
                NetconfXml.childElements(src).firstOrNull()?.let { NetconfXml.name(it) }
            } ?: "running"
        val store =
            when (source) {
                "candidate" -> candidate
                "running", "startup" -> running
                else -> return RpcOutcome(
                    errorReply(messageId, "invalid-value", "Unsupported source datastore: $source", "source"),
                )
            }
        val data = SubtreeFilter.apply(store.documentElement, filter, store)
        val reply = NetconfXml.newDocument()
        val root = replyElement(reply, messageId)
        root.appendChild(reply.adoptNode(data))
        return RpcOutcome(NetconfXml.serialize(reply, withDeclaration = true))
    }

    private fun editConfig(
        op: Element,
        messageId: String?,
    ): RpcOutcome {
        val target =
            NetconfXml.firstChild(op, "target")?.let {
                NetconfXml.childElements(it).firstOrNull()?.let { t -> NetconfXml.name(t) }
            }
                ?: return RpcOutcome(
                    errorReply(messageId, "missing-element", "Missing <target> in <edit-config>", "target"),
                )
        val config =
            NetconfXml.firstChild(op, "config")
                ?: return RpcOutcome(
                    errorReply(messageId, "missing-element", "Missing <config> in <edit-config>", "config"),
                )
        // 与真机一致的报文体校验：<config> 的直接子元素里若再出现一个 `config`，真机回
        // unknown-element(app-tag 6890776) "Node \"config\" not found in the \"ietf-netconf\" module"
        // （2026-10-26 .156 实测）。无真机环境时，这里是唯一能抓住"双层 <config>"的地方。
        if (NetconfXml.childElements(config).any { NetconfXml.name(it) == "config" }) {
            return RpcOutcome(
                errorReply(
                    messageId,
                    "unknown-element",
                    "Node \"config\" not found in the \"ietf-netconf\" module.",
                    "config",
                ),
            )
        }

        val defaultOperation =
            NetconfXml
                .firstChild(op, "default-operation")
                ?.textContent
                ?.trim()
                .orEmpty()
                .ifEmpty { EditMerge.DEFAULT_OPERATION }

        val store =
            when (target) {
                "candidate" -> candidate
                "running" -> running
                else -> return RpcOutcome(
                    errorReply(messageId, "invalid-value", "Unsupported target datastore: $target", "target"),
                )
            }

        // §4.6 实测 2：pending confirmed 存活期内不能 delete。
        if (pending != null && EditMerge.containsDelete(config)) {
            return RpcOutcome(
                errorReply(
                    messageId,
                    "in-use",
                    "The request requires a resource that already is in use",
                    NetconfXml.name(config),
                ),
            )
        }

        EditMerge.apply(store.documentElement, config, defaultOperation)?.let { f ->
            return RpcOutcome(errorReply(messageId, f.errorTag, f.message, f.badElement))
        }
        return RpcOutcome(okReply(messageId))
    }

    private fun commit(
        op: Element,
        messageId: String?,
    ): RpcOutcome {
        val confirmed = NetconfXml.firstChild(op, "confirmed")
        if (confirmed != null && confirmed.textContent.isNotEmpty()) {
            // §4.6 实测 3：真机对"有值的 <confirmed>"回的是这句原话（长度 = 值的字符数）。
            // ⚠️ 必须照抄：客户端若把 <confirmed/> 写成 1.1 风格的 <confirmed>true</confirmed>，
            //    只有在 mock 上被同样拒掉，这个错误才会在无真机的环境里暴露。
            val length = confirmed.textContent.length
            return RpcOutcome(
                errorReply(messageId, "invalid-value", "Invalid empty value length $length", "confirmed"),
            )
        }
        val timeoutSeconds =
            confirmed?.let {
                NetconfXml
                    .firstChild(op, "confirm-timeout")
                    ?.textContent
                    ?.trim()
                    ?.toLongOrNull() ?: DEFAULT_CONFIRM_TIMEOUT
            }
        if (timeoutSeconds != null && timeoutSeconds <= 0) {
            return RpcOutcome(
                errorReply(messageId, "invalid-value", "Invalid confirm-timeout: $timeoutSeconds", "confirm-timeout"),
            )
        }

        if (confirmed != null) {
            val snapshot = copyOfStore(running)
            val cancel = scheduler.schedule(timeoutSeconds!!) { rollbackPending() }
            pending = Pending(snapshot, timeoutSeconds, cancel)
        } else {
            // 普通 commit：确认掉（若有）pending，并清掉它。
            pending?.cancel?.invoke()
            pending = null
        }
        running = copyOfStore(candidate)
        return RpcOutcome(okReply(messageId))
    }

    private fun cancelCommit(messageId: String?): RpcOutcome =
        synchronized(this) {
            if (pending == null) {
                return@synchronized RpcOutcome(
                    errorReply(messageId, "operation-failed", "No confirmed commit is pending", "cancel-commit"),
                )
            }
            rollbackPendingLocked()
            RpcOutcome(okReply(messageId))
        }

    private fun deleteConfig(
        op: Element,
        messageId: String?,
    ): RpcOutcome {
        val target =
            NetconfXml.firstChild(op, "target")?.let {
                NetconfXml.childElements(it).firstOrNull()?.let { t -> NetconfXml.name(t) }
            }
                ?: return RpcOutcome(
                    errorReply(messageId, "missing-element", "Missing <target> in <delete-config>", "target"),
                )
        if (pending != null) {
            return RpcOutcome(
                errorReply(messageId, "in-use", "The request requires a resource that already is in use", target),
            )
        }
        when (target) {
            "candidate" -> candidate = newStore()
            "running" -> running = newStore()
            else -> return RpcOutcome(
                errorReply(messageId, "invalid-value", "Unsupported target datastore: $target", "target"),
            )
        }
        return RpcOutcome(okReply(messageId))
    }

    // --------------------------------------------------------------- 工具

    private fun rollbackPending() {
        synchronized(this) { rollbackPendingLocked() }
    }

    private fun rollbackPendingLocked() {
        val p = pending ?: return
        p.cancel.invoke()
        running = p.snapshot
        pending = null
    }

    private fun renderScripted(
        hit: ResponseRules.Match,
        messageId: String?,
        opName: String,
        filter: Element?,
    ): String {
        if (hit.verbatim) return hit.value // 故意不碰 message-id（测客户端校验用）
        if (ResponseRules.isFullReply(hit.value)) {
            return NetconfXml.withMessageId(hit.value, messageId)
        }
        // data 片段：包成 rpc-reply/data；<get> 的子树 filter 会真实生效。
        val fragment = NetconfXml.newDocument()
        val data = NetconfXml.baseElement(fragment, "data")
        val elements =
            try {
                NetconfXml.parseFragment(hit.value)
            } catch (e: Exception) {
                // ⚠️ 这是"判定函数不抛异常"的下游配套：值既不是完整 <rpc-reply>、又不是合法 XML 片段时，
                //    原实现会把异常抛出 RPC 处理循环（不是 FramingException/IOException，无人接），
                //    结果是会话线程死掉、通道被静默关闭——客户端只看到"连接断了"，根本不知道
                //    是自己配的回复脚本写错了。这里改成回一条带**规则 key** 的 rpc-error，把错误指回源头。
                return errorReply(
                    messageId,
                    "operation-failed",
                    "responses['${hit.rule}'] 的回复既不是完整 <rpc-reply>，也不是合法的 XML 片段：${e.message}",
                    null,
                )
            }
        elements.forEach { data.appendChild(fragment.importNode(it, true)) }
        val filtered =
            if (opName == "get" || opName == "get-config") {
                SubtreeFilter.apply(data, filter, fragment)
            } else {
                data
            }
        val reply = NetconfXml.newDocument()
        replyElement(reply, messageId).appendChild(reply.adoptNode(filtered))
        return NetconfXml.serialize(reply, withDeclaration = true)
    }

    private fun okReply(messageId: String?): String {
        val doc = NetconfXml.newDocument()
        replyElement(doc, messageId).appendChild(NetconfXml.baseElement(doc, "ok"))
        return NetconfXml.serialize(doc, withDeclaration = true)
    }

    private fun errorReply(
        messageId: String?,
        tag: String,
        message: String,
        badElement: String?,
    ): String {
        val doc = NetconfXml.newDocument()
        val root = replyElement(doc, messageId)
        val error = NetconfXml.baseElement(doc, "rpc-error")
        listOf(
            "error-type" to "protocol",
            "error-tag" to tag,
            "error-severity" to "error",
        ).forEach { (name, value) ->
            error.appendChild(NetconfXml.baseElement(doc, name).also { it.textContent = value })
        }
        error.appendChild(
            NetconfXml.baseElement(doc, "error-message").also {
                it.setAttribute("xml:lang", "en")
                it.textContent = message
            },
        )
        if (badElement != null) {
            val info = NetconfXml.baseElement(doc, "error-info")
            info.appendChild(NetconfXml.baseElement(doc, "bad-element").also { it.textContent = badElement })
            error.appendChild(info)
        }
        root.appendChild(error)
        return NetconfXml.serialize(doc, withDeclaration = true)
    }

    private fun malformedMessage(
        raw: String,
        why: String,
    ): String {
        val id = Regex("message-id\\s*=\\s*\"([^\"]*)\"").find(raw)?.groupValues?.get(1)
        return errorReply(id, "malformed-message", "Malformed message: $why", null)
    }

    private fun replyElement(
        doc: Document,
        messageId: String?,
    ): Element {
        val root = NetconfXml.baseElement(doc, "rpc-reply")
        if (messageId != null) root.setAttribute("message-id", messageId)
        doc.appendChild(root)
        return root
    }

    private fun newStore(): Document {
        val doc = NetconfXml.newDocument()
        val data = NetconfXml.baseElement(doc, "data")
        doc.appendChild(data)
        config.dataXml?.let { xml ->
            NetconfXml.parseFragment(xml).forEach { data.appendChild(doc.importNode(it, true)) }
        }
        return doc
    }

    private fun copyOfStore(store: Document): Document {
        val doc = NetconfXml.newDocument()
        val data = NetconfXml.baseElement(doc, "data")
        doc.appendChild(data)
        NetconfXml.childElements(store.documentElement).forEach { data.appendChild(doc.importNode(it, true)) }
        return doc
    }

    companion object {
        const val BASE_11: String = "urn:ietf:params:netconf:base:1.1"

        /** RFC 6241 的 confirmed-commit 缺省超时（600s）。 */
        const val DEFAULT_CONFIRM_TIMEOUT: Long = 600
    }
}
