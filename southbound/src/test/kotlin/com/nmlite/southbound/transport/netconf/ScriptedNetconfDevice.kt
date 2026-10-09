/*
 * NMLite — southbound / transport / netconf
 * 测试替身：跑在**内存管道**上的脚本化 NETCONF 设备
 *
 * ⚠️ 【为什么需要它，而不是只用 mock-device】
 *    mock-device 用真 SSH 服务端，验证的是"最后一公里"（MINA 通道、认证、subsystem）。
 *    但协议层的断言（message-id 递增、reply 的 message-id 校验、超时、framing 协商、
 *    1.0 降级）用内存管道测更快、更可控，也**能造出 mock 造不出的场景**：
 *      - 只支持 1.0 的设备（mock 固定通告 1.1）→ 验证 EOM 降级路径；
 *      - 故意不回（超时）、故意回错 message-id、故意回半条报文；
 *      - 精确控制"哪一次请求挂掉"，用于重连/不重放的断言。
 *    两者互补：本文件测协议行为，mock-device 测真实链路。
 *
 * ⚠️ 【本替身必须自己做 framing 协商】
 *    如果它永远用 EOM 回，客户端的分块编码就**一次都不会被执行**——测试全绿而
 *    分块路径从未运行（正是本项目反复踩到的"测试通过 ≠ 被测代码被执行过"）。
 *    故它按客户端 hello 与自身能力**真的**切到分块，并把协商结果暴露出来供断言。
 */
package com.nmlite.southbound.transport.netconf

import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class ScriptedNetconfDevice(
    /** 设备通告的能力。默认含 base:1.1（与 mock-device 一致）。 */
    private val capabilities: List<String> = listOf(
        "urn:ietf:params:netconf:base:1.0",
        "urn:ietf:params:netconf:base:1.1",
        "urn:ietf:params:netconf:capability:candidate:1.0",
        "urn:ietf:params:netconf:capability:confirmed-commit:1.1",
    ),
    private val sessionId: Int = 4242,
    /**
     * 是否支持分块。false = 模拟只支持 1.0 的老设备：**全程 `]]>]]>`**。
     * 这条路径必须测——真机未必支持 1.1，只测 1.1 等于把现场失败留给运维。
     */
    private val supportsChunked: Boolean = true,
    /** 设备 hello 是否带 session-id（false 用于验证"缺 session-id 要报错"）。 */
    private val helloHasSessionId: Boolean = true,
    /**
     * 处理一条 RPC：返回回复 XML（message-id 由设备回显），返回 null = **故意不回**（测超时）。
     */
    private val responder: (ReceivedRpc) -> String? = { rpc -> okReply(rpc.messageId) },
) : AutoCloseable {

    internal data class ReceivedRpc(
        val xml: String,
        val operation: String?,
        val messageId: Int?,
    )

    private val pipeCap = 1 shl 20

    /** 客户端 → 设备（测试把协议层的 output 接到这里）。 */
    private val clientToDeviceOut = PipedOutputStream()
    private val clientToDeviceIn = PipedInputStream(clientToDeviceOut, pipeCap)

    /** 设备 → 客户端（测试把协议层的 input 接到这里）。 */
    private val deviceToClientOut = PipedOutputStream()
    private val deviceToClientIn = PipedInputStream(deviceToClientOut, pipeCap)

    /** 给 [NetconfSessionProtocol] 用的两条流。 */
    val clientInput get() = deviceToClientIn
    val clientOutput get() = clientToDeviceOut

    val receivedHellos: MutableList<String> = CopyOnWriteArrayList()
    val receivedRpcs: MutableList<ReceivedRpc> = CopyOnWriteArrayList()

    /** 设备侧最终协商到的 framing（null = 还没看到客户端 hello）。 */
    @Volatile
    var negotiatedFraming: NetconfFraming? = null
        private set

    private val decoderRef = AtomicReference<MessageFramingDecoder>()
    private val deviceEncoder = AtomicReference<(String) -> ByteArray>()
    private val closed = AtomicBoolean(false)
    private val thread: Thread

    init {
        decoderRef.set(NetconfFraming.EOM.newDecoder())
        deviceEncoder.set { xml -> EomFraming.encode(xml) }
        thread = Thread({ runDevice() }, "scripted-netconf-device").apply {
            isDaemon = true
            start()
        }
    }

    private fun runDevice() {
        // 设备在 subsystem 建立后**立刻**发 hello（与 mock-device 行为一致）。
        writeRaw(EomFraming.encode(helloXml()))
        val buf = ByteArray(8192)
        try {
            while (!closed.get()) {
                val n = clientToDeviceIn.read(buf)
                if (n < 0) break
                if (n == 0) continue
                val decoder = decoderRef.get()
                decoder.feed(buf, 0, n)
                while (true) {
                    val msg = decoder.pollMessageBytes() ?: break
                    handle(msg.toString(Charsets.UTF_8))
                }
            }
        } catch (_: Throwable) {
            // 测试收尾时管道会断开，属正常。
        }
    }

    private fun handle(message: String) {
        val trimmed = message.trim()
        if (trimmed.contains("<hello")) {
            receivedHellos.add(trimmed)
            val clientAdvertises11 = trimmed.contains(NetconfFraming.CAP_BASE_11)
            val framing = NetconfFraming.negotiate(clientAdvertises11, capabilities)
            negotiatedFraming = framing
            decoderRef.set(framing.newDecoder())
            deviceEncoder.set { xml ->
                when (framing) {
                    NetconfFraming.CHUNKED -> Rfc6242Framing.encodeMessage(xml)
                    NetconfFraming.EOM -> EomFraming.encode(xml)
                }
            }
            return
        }
        val rpc = ReceivedRpc(
            xml = trimmed,
            operation = NetconfMessages.operationName(trimmed),
            messageId = NetconfMessages.extractMessageId(trimmed),
        )
        receivedRpcs.add(rpc)
        val reply = responder(rpc) ?: return
        writeRaw(deviceEncoder.get()(reply))
    }

    private fun helloXml(): String = buildString {
        append("""<hello xmlns="$NS_NETCONF_BASE"><capabilities>""")
        capabilities.forEach { append("<capability>").append(it).append("</capability>") }
        append("</capabilities>")
        if (helloHasSessionId) append("<session-id>").append(sessionId).append("</session-id>")
        append("</hello>")
    }

    /** 直接往客户端写一段**原始**字节（用于造半条报文、坏 framing 等病态输入）。 */
    fun writeRaw(bytes: ByteArray) {
        if (closed.get()) return
        deviceToClientOut.write(bytes)
        deviceToClientOut.flush()
    }

    /** 手工发一条回复（供"迟到回复"之类的用例）。 */
    fun writeReply(xml: String) = writeRaw(deviceEncoder.get()(xml))

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { clientToDeviceOut.close() }
        runCatching { deviceToClientOut.close() }
        runCatching { clientToDeviceIn.close() }
        runCatching { deviceToClientIn.close() }
        runCatching { thread.join(500) }
    }

    companion object {
        fun okReply(messageId: Int?): String =
            """<?xml version="1.0" encoding="UTF-8"?>
<rpc-reply xmlns="$NS_NETCONF_BASE" message-id="${messageId ?: 0}"><ok/></rpc-reply>"""

        fun dataReply(messageId: Int?, data: String): String =
            """<?xml version="1.0" encoding="UTF-8"?>
<rpc-reply xmlns="$NS_NETCONF_BASE" message-id="${messageId ?: 0}"><data>$data</data></rpc-reply>"""

        fun errorReply(messageId: Int?, tag: String, message: String): String =
            """<?xml version="1.0" encoding="UTF-8"?>
<rpc-reply xmlns="$NS_NETCONF_BASE" message-id="${messageId ?: 0}">
  <rpc-error>
    <error-type>application</error-type>
    <error-tag>$tag</error-tag>
    <error-severity>error</error-severity>
    <error-message>$message</error-message>
  </rpc-error>
</rpc-reply>"""
    }
}
