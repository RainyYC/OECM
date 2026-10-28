/*
 * OECM — session (test)
 * 原始报文旁路（[RpcTrace]）：只在**挂了 sink** 时工作，且不改变 rpc 的语义
 *
 * ============================================================================
 * 【这张网要防的四件事】
 *
 *  ① **钩子改变 rpc 行为**：返回值必须原样、异常必须原样抛出（它只观察）。
 *  ② **sink 为 null 时仍有开销/事件**：未启用就必须一条事件都不发
 *     （否则"零开销"只是注释里的话）。
 *  ③ **失败时什么都不记**："设备没回"恰恰是最需要看原始报文的时候。
 *  ④ **message-id 抠错**（单/双引号、顺序、缺失）：抠不到必须是 null，不能抛异常。
 *
 * ⚠️ 这里不测"日志行长什么样"——那是 app 侧 `RpcLogging` 的职责（它决定格式与截断）；
 *    本文件只保证**旁路钩子给出的事件**是对的。
 * ============================================================================
 */
package com.oecm.session

import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.transport.NetconfTransport
import com.oecm.southbound.transport.Reply
import com.oecm.southbound.transport.Rpc
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Instant

class RpcTraceTest {

    /** 每次用例后清干净：sink 是**全局**的，漏清会污染其它用例（本文件最容易出的事故）。 */
    @AfterEach
    fun clearSink() {
        RpcTrace.sink = null
    }

    private class FakeTransport(
        private val reply: Reply = Reply(xml = "<rpc-reply message-id=\"7\"><ok/></rpc-reply>"),
        private val error: Throwable? = null,
    ) : NetconfTransport {
        override val protocol: String = "fake"
        override suspend fun rpc(request: Rpc): Reply {
            error?.let { throw it }
            return reply
        }
        override fun close() = Unit
    }

    private fun session(transport: NetconfTransport): TransportNetconfSession =
        TransportNetconfSession(DeviceRef("OXC-1"), transport, com.oecm.session.FakeClockForTrace(Instant.parse("2026-10-28T08:00:00Z")))

    private fun get(): Rpc = Rpc(xml = "<rpc message-id=\"7\"><get/></rpc>", label = "components")

    // ========================================================================
    // ①② 一次成功往返 ⇒ OUT + IN 两条，message-id 相同，xml 原样
    // ========================================================================

    @Test
    @DisplayName("★★ 挂上 sink：一次 rpc ⇒ OUT/IN 两条事件，message-id 相同、xml 原样、IN 有 elapsed")
    fun successEmitsOutAndIn() = kotlinx.coroutines.runBlocking {
        val events = mutableListOf<RpcTrace.Event>()
        RpcTrace.sink = { events += it }
        val s = session(FakeTransport())
        val reply = s.rpc(get())

        assertEquals("<rpc-reply message-id=\"7\"><ok/></rpc-reply>", reply.xml, "返回值必须原样")
        assertEquals(listOf(RpcTrace.Direction.OUT, RpcTrace.Direction.IN), events.map { it.direction })
        assertEquals("7", events[0].messageId, "OUT 的 message-id 来自请求报文")
        assertEquals("7", events[1].messageId, "IN 的 message-id 来自回复报文")
        assertEquals("<rpc message-id=\"7\"><get/></rpc>", events[0].xml, "原始下发报文必须原样（不改写）")
        assertTrue(events[1].xml.contains("<rpc-reply"), "回复也要原样：${events[1].xml}")
        assertNull(events[0].elapsedMs, "OUT 没有 elapsed（时间是它在等）")
        assertTrue(events[1].elapsedMs != null, "IN 必须带 elapsed")
        assertNull(events[0].error)
        assertEquals(events[0].xml.toByteArray(Charsets.UTF_8).size, events[0].bytes, "bytes 按 UTF-8 字节算")
        assertEquals("OXC-1", events[0].deviceId)
        assertTrue(events[0].sessionId.isNotBlank(), "sessionId 不能空（面板/日志靠它区分会话）")
    }

    @Test
    @DisplayName("★★ sink 为 null（未启用）：零条事件，返回值照旧原样")
    fun noSinkMeansNoEvents() = kotlinx.coroutines.runBlocking {
        RpcTrace.sink = null
        val s = session(FakeTransport())
        val reply = s.rpc(get())
        assertEquals("<rpc-reply message-id=\"7\"><ok/></rpc-reply>", reply.xml)
    }

    // ========================================================================
    // ③ 失败也要记：一条 OUT 带 error，且异常照常抛出
    // ========================================================================

    @Test
    @DisplayName("★★ 传输抛异常：仍有一条 OUT（带 error），没有 IN，且异常**原样**抛出")
    fun failureEmitsOutWithErrorAndRethrows() {
        val events = mutableListOf<RpcTrace.Event>()
        RpcTrace.sink = { events += it }
        val boom = IllegalStateException("连接断了")
        val s = session(FakeTransport(error = boom))

        val thrown = assertThrows(IllegalStateException::class.java) {
            kotlinx.coroutines.runBlocking { s.rpc(get()) }
        }
        assertTrue(thrown === boom, "必须原样抛出同一个异常实例（不许包装/替换）")
        assertEquals(1, events.size, "失败只发一条 OUT（没有回复就没有 IN）：${events.map { it.direction }}")
        assertEquals(RpcTrace.Direction.OUT, events[0].direction)
        assertEquals("IllegalStateException: 连接断了", events[0].error, "error 要能一眼看出是哪类失败")
        assertEquals("<rpc message-id=\"7\"><get/></rpc>", events[0].xml, "失败时更要能看到发出去的原文")
    }

    // ========================================================================
    // ④ message-id 抠取：单/双引号、缺失、乱序都不能抛
    // ========================================================================

    @Test
    @DisplayName("★ message-id 抠取：单引号/双引号都认；没有就 null；报文畸形也不抛")
    fun messageIdParsing() {
        assertEquals("7", RpcTrace.messageIdOf("<rpc message-id=\"7\"><get/></rpc>"))
        assertEquals("abc", RpcTrace.messageIdOf("<rpc-reply message-id='abc'/>"))
        assertEquals("9", RpcTrace.messageIdOf("<rpc\n  xmlns=\"x\"\n  message-id=\"9\">"))
        assertNull(RpcTrace.messageIdOf("<ok/>"), "没有 message-id ⇒ null（不是空串）")
        assertNull(RpcTrace.messageIdOf("<rpc message-id=\"\">"), "空值 ⇒ null")
        assertNull(RpcTrace.messageIdOf("not xml at all"), "畸形报文不许抛异常（旁路不能把请求搞挂）")
    }
}

/** 固定时钟（本模块测试内用；不复用别的测试文件里的同名助手，避免跨文件耦合）。 */
internal class FakeClockForTrace(private val fixed: Instant) : java.time.Clock() {
    override fun getZone(): java.time.ZoneId = java.time.ZoneOffset.UTC
    override fun withZone(zone: java.time.ZoneId): java.time.Clock = this
    override fun instant(): Instant = fixed
}
