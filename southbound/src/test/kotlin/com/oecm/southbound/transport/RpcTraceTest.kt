/*
 * OECM — southbound (test)
 * 原始报文旁路：钩子在**传输层**，读写两条路都覆盖
 *
 * ============================================================================
 * 【这张网防的正是 t32 那个缺陷】
 *
 *   第一版钩子挂在 `session.TransportNetconfSession.rpc`，真机实测**一条报文都没有**：
 *   读路径（`NetconfSnapshotLoader.step()` / 交叉连接）拿到的是 `NetconfTransport`，
 *   直接调 `transport.rpc(...)`，从不经过会话对象。
 *   ⇒ 只测会话路径的用例**永远抓不到它**。故本文件的第一条用例走的是
 *      **真实的 `NetconfSshTransport` + 假通道**，并且**通过 `NetconfTransport` 接口**调用
 *      （`NetconfSnapshotLoader` 手里拿的正是这个接口，它只做 `transport.rpc(...)`——
 *      见 `NetconfSnapshotLoader.step()`）。
 *   ⚠️ 为什么不在本用例里直接 new 一个 `NetconfSnapshotLoader`：本模块**不依赖** engine
 *      （engine 依赖 southbound），跨不过来。故补一条**源码级**守卫放在 engine 侧
 *      （`NetconfSnapshotLoaderTest`），断言 loader 的取数确实走 `transport.rpc(`。
 *
 * 【其它三条】
 *   ② **每次物理发送都要有自己的一对**：只读重试 N 次 ⇒ N+1 条 OUT（写操作不重试 ⇒ 1 条）；
 *   ③ **不许双份**：会话路径（`TransportNetconfSession`）走一次 RPC ⇒ 恰好 2 条（OUT+IN），
 *      不是 4 条 —— 这条钉住"钩子只在传输层一处"；
 *   ④ message-id 抠取与失败事件（设备没回时不能是空白）。
 * ============================================================================
 */
package com.oecm.southbound.transport

import com.oecm.southbound.transport.netconf.NetconfChannel
import com.oecm.southbound.transport.netconf.NetconfChannelFactory
import com.oecm.southbound.transport.netconf.NetconfConnectConfig
import com.oecm.southbound.transport.netconf.NetconfSshTransport
import com.oecm.southbound.transport.netconf.ScriptedNetconfDevice
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.InputStream
import java.io.OutputStream

class RpcTraceTest {
    /** sink 是**全局**的：漏清会污染其它用例（本文件最容易出的事故）。 */
    @AfterEach
    fun clearSink() {
        RpcTrace.sink = null
    }

    private fun config() = NetconfConnectConfig(host = "10.9.9.9", port = 830, username = "u", password = "p")

    /** 把一条 [ScriptedNetconfDevice] 当成一条"通道"（与既有的传输层测试同一做法）。 */
    private class Chan(
        private val device: ScriptedNetconfDevice,
    ) : NetconfChannel {
        override val input: InputStream get() = device.clientInput
        override val output: OutputStream get() = device.clientOutput

        override fun close() = device.close()
    }

    private class Factory(
        vararg devices: ScriptedNetconfDevice,
    ) : NetconfChannelFactory {
        private val remaining = devices.toMutableList()

        override fun open(): NetconfChannel = Chan(remaining.removeFirst())
    }

    // ========================================================================
    // ① 读路径（真正的那条）⇒ 必须有 OUT/IN
    // ========================================================================

    @Test
    @DisplayName("★★ 读路径（NetconfSnapshotLoader → 真 NetconfSshTransport）⇒ 每条取数都有 OUT/IN，peer 是 host:port")
    fun readPathEmitsEvents() =
        runBlocking {
            val events = mutableListOf<RpcTrace.Event>()
            RpcTrace.sink = { events += it }

            val device =
                ScriptedNetconfDevice(responder = { rpc ->
                    ScriptedNetconfDevice.dataReply(rpc.messageId, "<components/>")
                })
            val transport = NetconfSshTransport(config(), Factory(device))
            try {
                // ★ 与读路径**同一个类型入口**：loader 手里就是这个接口，它只做 transport.rpc(...)
                val asReadPath: NetconfTransport = transport
                asReadPath.rpc(Rpc("<rpc message-id=\"9\"><get/></rpc>", "components"))
            } finally {
                transport.close()
            }

            val outs = events.filter { it.direction == RpcTrace.Direction.OUT }
            val ins = events.filter { it.direction == RpcTrace.Direction.IN }
            assertEquals(1, outs.size, "读路径必须打出一条 OUT（这正是 t32 漏掉的那条）：$events")
            assertEquals(1, ins.size, "读路径必须打出一条 IN")
            assertEquals("10.9.9.9:830", outs[0].peer, "peer 是 host:port（southbound 眼里的'是谁'）")
            assertTrue(outs[0].xml.contains("<rpc"), "OUT 是原始下发报文：${outs[0].xml}")
            assertTrue(ins[0].xml.contains("<rpc-reply"), "IN 是原始回复报文：${ins[0].xml}")
            assertEquals(outs[0].messageId, ins[0].messageId, "同一次往返的 message-id 必须相同")
            assertNull(outs[0].error)
            assertTrue(ins[0].elapsedMs != null, "IN 必须带 elapsed")
        }

    // ========================================================================
    // ② 只读重试：每次物理发送一条 OUT
    // ========================================================================

    @Test
    @DisplayName("★★ 只读重试：首次失败后重试成功 ⇒ **两条** OUT（每次物理发送一条），一失败一成功")
    fun readRetryEmitsOneOutPerPhysicalSend() =
        runBlocking {
            val events = mutableListOf<RpcTrace.Event>()
            RpcTrace.sink = { events += it }

            // 第一台设备：在第一条数据报文上直接断开 ⇒ 触发只读重试；第二台设备正常应答。
            val flaky = ScriptedNetconfDevice(responder = { throw IllegalStateException("模拟：连接断了") })
            val healthy =
                ScriptedNetconfDevice(responder = { rpc ->
                    ScriptedNetconfDevice.dataReply(rpc.messageId, "<components/>")
                })
            val transport = NetconfSshTransport(config(), Factory(flaky, healthy))
            try {
                transport.rpc(Rpc("<rpc message-id=\"1\"><get/></rpc>", "components"))
            } finally {
                transport.close()
            }

            val outs = events.filter { it.direction == RpcTrace.Direction.OUT }
            val ins = events.filter { it.direction == RpcTrace.Direction.IN }
            assertEquals(2, outs.size, "重试一轮 ⇒ 两次物理发送 ⇒ 两条 OUT：$events")
            assertEquals(1, ins.size, "只有成功那一次有 IN（失败不编空回复）")
            // 第一条 OUT 带 error（那是失败的那次），第二条没有
            assertTrue(outs[0].error != null, "失败的那次必须带 error：${outs[0]}")
            assertNull(outs[1].error, "重试成功的那次不该有 error：${outs[1]}")
        }

    @Test
    @DisplayName("★ 写操作不重试 ⇒ 恰好一条 OUT（失败即抛）")
    fun writeFailureEmitsSingleOut() {
        val events = mutableListOf<RpcTrace.Event>()
        RpcTrace.sink = { events += it }
        val flaky = ScriptedNetconfDevice(responder = { throw IllegalStateException("模拟：连接断了") })
        val transport = NetconfSshTransport(config(), Factory(flaky))
        try {
            runCatching { runBlocking { transport.rpc(Rpc("<rpc message-id=\"2\"><edit-config/></rpc>", "edit")) } }
        } finally {
            transport.close()
        }
        val outs = events.filter { it.direction == RpcTrace.Direction.OUT }
        assertEquals(1, outs.size, "写路径不重试 ⇒ 一条 OUT（带 error）：$events")
        assertTrue(outs[0].error != null)
        assertTrue(events.none { it.direction == RpcTrace.Direction.IN }, "失败时不该有 IN")
    }

    // ========================================================================
    // ③ 不许双份
    // ========================================================================

    @Test
    @DisplayName("★★ 会话路径不再双份：TransportNetconfSession 走一次 ⇒ 恰好 2 条（钩子只在传输层一处）")
    fun sessionPathDoesNotDoubleCount() =
        runBlocking {
            val events = mutableListOf<RpcTrace.Event>()
            RpcTrace.sink = { events += it }
            val device =
                ScriptedNetconfDevice(responder = { rpc ->
                    ScriptedNetconfDevice.dataReply(rpc.messageId, "<ok/>")
                })
            val transport = NetconfSshTransport(config(), Factory(device))
            try {
                // ⚠️ southbound 看不到 session 模块（依赖方向）⇒ 这里验的是"传输层只有一处打点"：
                //    一次 rpc（无论谁调）只产生 OUT+IN 两条。会话层是否重复挂，由 app 侧的
                //    `RpcLoggingTest.会话路径不再双份` 端到端钉住（那一侧能看到全部模块）。
                transport.rpc(Rpc("<rpc message-id=\"3\"><get/></rpc>", "components"))
            } finally {
                transport.close()
            }
            assertEquals(
                listOf(RpcTrace.Direction.OUT, RpcTrace.Direction.IN),
                events.map { it.direction },
                "会话路径只经过传输层一次 ⇒ 恰好 2 条（会话层若还挂一份就会是 4 条）：$events",
            )
        }

    // ========================================================================
    // ④ 未启用 / message-id / 失败事件
    // ========================================================================

    @Test
    @DisplayName("★★ sink 为 null（未启用）：零事件，返回值照旧")
    fun noSinkMeansNoEvents() =
        runBlocking {
            RpcTrace.sink = null
            val device =
                ScriptedNetconfDevice(responder = { rpc ->
                    ScriptedNetconfDevice.dataReply(rpc.messageId, "<ok/>")
                })
            val transport = NetconfSshTransport(config(), Factory(device))
            try {
                val reply = transport.rpc(Rpc("<rpc message-id=\"4\"><get/></rpc>", "components"))
                assertTrue(reply.xml.contains("<ok/>"))
            } finally {
                transport.close()
            }
        }

    @Test
    @DisplayName("★ message-id 抠取：单/双引号都认；没有就 null；畸形报文也不抛")
    fun messageIdParsing() {
        assertEquals("7", RpcTrace.messageIdOf("<rpc message-id=\"7\"><get/></rpc>"))
        assertEquals("abc", RpcTrace.messageIdOf("<rpc-reply message-id='abc'/>"))
        assertEquals("9", RpcTrace.messageIdOf("<rpc\n  xmlns=\"x\"\n  message-id=\"9\">"))
        assertNull(RpcTrace.messageIdOf("<ok/>"), "没有 message-id ⇒ null（不是空串）")
        assertNull(RpcTrace.messageIdOf("<rpc message-id=\"\">"), "空值 ⇒ null")
        assertNull(RpcTrace.messageIdOf("not xml at all"), "畸形报文不许抛异常（旁路不能把请求搞挂）")
    }
}
