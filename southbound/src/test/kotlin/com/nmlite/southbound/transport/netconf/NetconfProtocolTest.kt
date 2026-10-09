/*
 * NMLite — southbound / transport / netconf
 * 会话协议层单测（内存管道 + 脚本化设备，不需要 SSH）
 *
 * 本文件覆盖 §8 里**不需要真机**的全部协议行为：
 *   hello 交换与 session-id、framing 协商（1.1 分块 / 1.0 `]]>]]>` 降级）、
 *   message-id 递增与回显校验、`<get>` 无 `<ok/>` 的成功判定、rpc-error 抛出、
 *   超时、设备关会话、多字节内容的字节计数。
 *
 * ⚠️ 【两条最容易"测试全绿但代码没跑"的地方，本文件专门钉住】
 *    1. **hello 是否通告 base:1.1**：只通告 1.0 时对端永远用 `]]>]]>`，
 *       分块编解码一次都不会执行。故有断言直接看设备收到的 hello 原文。
 *    2. **分块路径是否真的走到**：`framing` 必须为 CHUNKED，且设备侧的解码器
 *       也必须真的按分块解出来（设备收到 RPC 这件事本身就是证据——
 *       客户端若用 EOM 编码而设备按分块解，会直接解不出 RPC）。
 *    1.0 降级路径同样有独立用例：只测 1.1 等于把"现场遇到老设备"的失败留给运维。
 */
package com.nmlite.southbound.transport.netconf

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NetconfProtocolTest {

    private val base = NS_NETCONF_BASE

    private fun getRpc(): String = """<rpc xmlns="$base"><get/></rpc>"""

    private fun editConfigRpc(): String =
        """<rpc xmlns="$base"><edit-config><target><candidate/></target><config><links/></config></edit-config></rpc>"""

    private fun commitConfirmedRpc(): String =
        """<rpc xmlns="$base"><commit><confirmed/><confirm-timeout>120</confirm-timeout></commit></rpc>"""

    private fun <T> withSession(
        device: ScriptedNetconfDevice,
        block: (NetconfSessionProtocol) -> T,
    ): T {
        val protocol = NetconfSessionProtocol(device.clientInput, device.clientOutput)
        try {
            protocol.open(2_000)
            return block(protocol)
        } finally {
            protocol.close()
            device.close()
        }
    }

    // ========================================================================
    // 1. hello 与 framing 协商
    // ========================================================================

    @Test
    fun `hello 交换拿到 session-id，且客户端通告了 base 1 1`() {
        val device = ScriptedNetconfDevice(sessionId = 9876)
        withSession(device) { protocol ->
            assertEquals(9876, protocol.deviceHello?.sessionId)
            val sentHello = device.receivedHellos.single()
            // ★ 关键断言：不通告 1.1，对端就永远不切分块 → 分块路径一行都不执行。
            assertTrue(sentHello.contains(NetconfFraming.CAP_BASE_11),
                "客户端 hello 必须通告 base:1.1，否则分块 framing 永远不会被执行：$sentHello")
            assertTrue(sentHello.contains(NetconfFraming.CAP_BASE_10),
                "同时通告 1.0 以兼容只支持 1.0 的设备")
            // hello 阶段的形态：设备**用 EOM 解码器**解出了我们的 hello（它在切分块之前），
            // 故 `receivedHellos` 非空本身就证明 hello 是用 `]]>]]>` 发的。
            assertEquals(1, device.receivedHellos.size,
                "hello 必须以 EOM（]]>]]>）收尾，而不是分块——RFC6242 §3.3")
        }
    }

    @Test
    fun `双方都支持 1 1 时协商为分块 framing 且分块路径真的被执行`() {
        val device = ScriptedNetconfDevice(supportsChunked = true)
        withSession(device) { protocol ->
            assertEquals(NetconfFraming.CHUNKED, protocol.framing,
                "双方都通告 base:1.1 时必须切到分块 framing")

            // ★ "分块路径确实被走到过"的证据：设备侧也切到了分块解码器，
            //   并且它**解出了**我们的 RPC。若客户端仍用 EOM 编码，
            //   分块解码器会解不出任何东西 → receivedRpcs 为空。
            assertEquals(NetconfFraming.CHUNKED, device.negotiatedFraming)
            val reply = protocol.rpc(getRpc(), 3_000)
            assertEquals(1, device.receivedRpcs.size,
                "设备用分块解码器收到了 RPC —— 证明客户端真的用了分块编码")
            assertEquals("get", device.receivedRpcs.single().operation)
            assertTrue(reply.xml.contains("<ok/>"))
        }
    }

    @Test
    fun `对端只支持 1 0 时降级为 EOM framing 也照样能收发`() {
        // ⚠️ 真机未必支持 1.1。只测 1.1 分支 = 把现场失败留给运维。
        val device = ScriptedNetconfDevice(
            capabilities = listOf(
                "urn:ietf:params:netconf:base:1.0",
                "urn:ietf:params:netconf:capability:candidate:1.0",
            ),
            supportsChunked = false,
        )
        withSession(device) { protocol ->
            assertEquals(NetconfFraming.EOM, protocol.framing, "对端不支持 1.1 → 必须退回 ]]>]]>")
            assertEquals(NetconfFraming.EOM, device.negotiatedFraming)
            val reply = protocol.rpc(getRpc(), 3_000)
            assertEquals(1, device.receivedRpcs.size, "EOM 路径也必须能真的收发")
            assertTrue(reply.xml.contains("<ok/>"))
        }
    }

    @Test
    fun `设备 hello 缺 session-id 时明确报错而不是静默少记审计要素`() {
        val device = ScriptedNetconfDevice(helloHasSessionId = false)
        val protocol = NetconfSessionProtocol(device.clientInput, device.clientOutput)
        try {
            val e = assertThrows(NetconfProtocolException::class.java) { protocol.open(2_000) }
            assertTrue(e.message!!.contains("session-id"), "错误要指出缺什么：${e.message}")
        } finally {
            protocol.close()
            device.close()
        }
    }

    // ========================================================================
    // 2. message-id（§8 每个 RPC 递增；§9.1 审计 who 要用它）
    // ========================================================================

    @Test
    fun `message-id 从 1 开始逐次递增，且设备收到的与之一致`() {
        val device = ScriptedNetconfDevice()
        withSession(device) { protocol ->
            protocol.rpc(getRpc(), 3_000)
            protocol.rpc(getRpc(), 3_000)
            protocol.rpc(getRpc(), 3_000)

            assertEquals(3, protocol.lastRpcMessageId, "§9.1 的审计要能取到最近一次 message-id")
            assertEquals(listOf(1, 2, 3), device.receivedRpcs.map { it.messageId },
                "设备看到的 message-id 必须严格递增且从 1 开始")
        }
    }

    @Test
    fun `审计可以从回复 XML 里取回同一个 message-id`() {
        val device = ScriptedNetconfDevice()
        withSession(device) { protocol ->
            val reply = protocol.rpc(getRpc(), 3_000)
            assertEquals(protocol.lastRpcMessageId, NetconfMessages.extractMessageId(reply.xml),
                "§9.1：who 里的 RPC message-id 有两条取法（传输层属性 / 回复 XML），两者必须一致")
        }
    }

    @Test
    fun `回复的 message-id 与请求不一致时报协议错误——不得把别人的回复当成功`() {
        val device = ScriptedNetconfDevice(
            responder = { rpc ->
                // 故意回一个错的 message-id（模拟迟到回复 / 会话串扰）
                ScriptedNetconfDevice.dataReply((rpc.messageId ?: 1) + 100, "<components/>")
            },
        )
        withSession(device) { protocol ->
            val e = assertThrows(NetconfProtocolException::class.java) {
                protocol.rpc(getRpc(), 3_000)
            }
            assertTrue(e.message!!.contains("message-id"), e.message!!)
        }
    }

    // ========================================================================
    // 3. 回复判定：★ 无 rpc-error 即成功（不是看 <ok/>）
    // ========================================================================

    @Test
    fun `★ 成功的 get 回复没有 ok 元素也必须判成功并原样返回数据`() {
        val device = ScriptedNetconfDevice(
            responder = { rpc ->
                ScriptedNetconfDevice.dataReply(
                    rpc.messageId,
                    "<components><component><name>PORT-1-1-1</name></component></components>",
                )
            },
        )
        withSession(device) { protocol ->
            val reply = protocol.rpc(getRpc(), 3_000)
            assertFalse(reply.xml.contains("<ok/>"), "前提：成功的 get 回复本来就没有 <ok/>")
            assertTrue(reply.xml.contains("PORT-1-1-1"), "数据必须原样返回")
        }
    }

    @Test
    fun `设备回 rpc-error 时抛异常并带上 message-id 与设备原因`() {
        val device = ScriptedNetconfDevice(
            responder = { rpc ->
                ScriptedNetconfDevice.errorReply(
                    rpc.messageId,
                    "operation-failed",
                    "The request requires a resource that already is in use",
                )
            },
        )
        withSession(device) { protocol ->
            val e = assertThrows(NetconfRpcErrorException::class.java) {
                protocol.rpc(editConfigRpc(), 3_000)
            }
            assertEquals(1, e.messageId)
            assertTrue(e.message!!.contains("already is in use"), "设备原因必须原样透出：${e.message}")
            assertEquals("operation-failed", e.errors.single().errorTag)
        }
    }

    @Test
    fun `畸形回复报协议错误而不是当成成功`() {
        val device = ScriptedNetconfDevice(responder = { _ -> "<rpc-reply><data>未闭合" })
        withSession(device) { protocol ->
            assertThrows(NetconfProtocolException::class.java) {
                protocol.rpc(getRpc(), 3_000)
            }
        }
    }

    // ========================================================================
    // 4. 写路径的报文形态（§4.6）
    // ========================================================================

    @Test
    fun `confirmed-commit 发出去的是空 confirmed 元素`() {
        val device = ScriptedNetconfDevice()
        withSession(device) { protocol ->
            protocol.rpc(commitConfirmedRpc(), 3_000)
            val sent = device.receivedRpcs.single().xml
            assertTrue(sent.contains("<confirmed/>"), "§4.6 实测：必须空 <confirmed/>：$sent")
            assertFalse(sent.contains("<confirmed>true</confirmed>"),
                "写 true 会报 Invalid empty value length 4")
            assertEquals("commit", device.receivedRpcs.single().operation)
        }
    }

    @Test
    fun `edit-config 的目标是 candidate 而不是 running`() {
        val device = ScriptedNetconfDevice()
        withSession(device) { protocol ->
            protocol.rpc(editConfigRpc(), 3_000)
            val sent = device.receivedRpcs.single().xml
            assertTrue(sent.contains("<target><candidate/></target>"),
                "§4.6：禁止直接写 running：$sent")
            assertFalse(sent.contains("<running/>"))
        }
    }

    // ========================================================================
    // 5. 多字节内容（分块长度必须是字节数）
    // ========================================================================

    @Test
    fun `含中文的回复经分块 framing 也能完整还原`() {
        val data = "<ports><port><name>端口一</name><power>-60.0</power></port></ports>"
        val device = ScriptedNetconfDevice(responder = { rpc ->
            ScriptedNetconfDevice.dataReply(rpc.messageId, data)
        })
        withSession(device) { protocol ->
            val reply = protocol.rpc(getRpc(), 3_000)
            assertTrue(reply.xml.contains("端口一"), "多字节内容必须完整：${reply.xml}")
        }
    }

    // ========================================================================
    // 6. 失败与超时
    // ========================================================================

    @Test
    fun `设备不回时抛出超时异常——而不是一直挂着`() {
        val device = ScriptedNetconfDevice(responder = { _ -> null })
        withSession(device) { protocol ->
            val e = assertThrows(NetconfTimeoutException::class.java) {
                protocol.rpc(getRpc(), 300)
            }
            assertTrue(e.message!!.contains("超时"), e.message!!)
        }
    }

    @Test
    fun `设备关闭会话时等待方立刻得到明确异常`() {
        val device = ScriptedNetconfDevice(responder = { _ -> null })
        val protocol = NetconfSessionProtocol(device.clientInput, device.clientOutput)
        protocol.open(2_000)
        try {
            device.close()
            val e = assertThrows(NetconfTransportException::class.java) {
                protocol.rpc(getRpc(), 3_000)
            }
            assertTrue(e.message!!.contains("关闭") || e.message!!.contains("失败"), e.message!!)
        } finally {
            protocol.close()
        }
    }
}
