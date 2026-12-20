/*
 * OECM — session (test)
 * `SessionArbiter.rpcSequence`：**多条 RPC 落在同一条会话**的那条原语
 *
 * ============================================================================
 * 【这张网要防的三件事（各自对应用例）】
 *
 *  ① **序列中途换会话**（最贵的一条）：真机 R2 实测——会话 A 里 edit、会话 B 里 commit，
 *     两条都回 `<ok/>` 但配置**静默不生效**。若实现"每条 RPC 各自 acquire"，
 *     这里的断言会红；而生产上的症状是"写成功了但设备没变"。
 *  ② **发现换了还继续发**：后续报文会落在一条与 edit 无关的会话上，
 *     且设备照样回 ok —— 所以必须在**下发前**就停下。
 *  ③ **失败后留下半开会话**：沿用既有"失败即弃"，下一次调用必须重新建链
 *     （而不是在状态未知的连接上继续）。
 *
 * ⚠️ 断言用**会话侧的记录**（收到哪几条、几条被发出去）与**建链次数**，
 *    不用"结果正确"——"两条都成功但落在不同会话"恰恰是结果看起来正确的那种错。
 * ============================================================================
 */
package com.oecm.session

import com.oecm.plugin.Reply
import com.oecm.plugin.Rpc
import com.oecm.southbound.model.DeviceRef
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class RpcSequenceTest {
    private val device = DeviceRef("OXC-A")

    /**
     * 可编排的会话：记录收到的报文；可注入"第 N 条之后把 sessionId 换掉"与"第 N 条抛错"。
     */
    private class ScriptedSession(
        override val device: DeviceRef,
        initialSessionId: String,
    ) : NetconfSession {
        override var sessionId: String = initialSessionId

        override val openedAt: Instant = Instant.now()

        @Volatile
        override var lastUsedAt: Instant = openedAt

        @Volatile
        override var isOpen: Boolean = true
            private set

        val received: MutableList<String> = CopyOnWriteArrayList()
        val closeCount = AtomicInteger(0)

        /** 收到第 n 条（1 基）**之后**把 sessionId 换成这个值。 */
        var renameAfterCall: Int? = null
        var renamedTo: String = "sess-CHANGED"

        /** 收到第 n 条（1 基）时抛这个异常。 */
        var failOnCall: Int? = null
        var failure: Throwable = RuntimeException("模拟：设备/连接故障")

        override suspend fun rpc(request: Rpc): Reply {
            received += request.xml
            val n = received.size
            if (failOnCall == n) throw failure
            if (renameAfterCall == n) sessionId = renamedTo
            return Reply(xml = "<rpc-reply><ok/></rpc-reply>", elapsedMillis = 1)
        }

        override fun close() {
            isOpen = false
            closeCount.incrementAndGet()
        }
    }

    private class RecordingFactory(
        var session: ScriptedSession,
    ) : SessionFactory {
        val opens = AtomicInteger(0)

        override suspend fun open(device: DeviceRef): NetconfSession {
            opens.incrementAndGet()
            return session
        }
    }

    private fun rpc(n: Int): Rpc = Rpc(xml = """<rpc message-id="__MID__"><get-$n/></rpc>""", label = "get-$n")

    // ========================================================================
    // ① N 条落在同一会话，逐条凭证的 sessionId 一致
    // ========================================================================

    @Test
    @DisplayName("★★ N 条 RPC 落在**同一条**会话：只建链一次，逐条 sessionId 一致，顺序不变")
    fun allRequestsShareOneSession() =
        runBlocking {
            val session = ScriptedSession(device, "sess-1")
            val factory = RecordingFactory(session)
            val arbiter = SessionArbiter(factory = factory)

            val results = arbiter.rpcSequence(device, listOf(rpc(1), rpc(2), rpc(3)))

            assertEquals(3, results.size)
            assertEquals(listOf("sess-1", "sess-1", "sess-1"), results.map { it.call.sessionId })
            assertEquals(1, factory.opens.get(), "整个序列只允许建链一次（否则 edit 与 commit 会分家）")
            assertEquals(3, session.received.size, "三条都真的发出去了")
            assertTrue(session.received[0].contains("get-1"))
            assertTrue(session.received[2].contains("get-3"))
            // message-id 逐条分配且递增（§9.1 的 who 三要素之一）
            assertEquals(
                results.map { it.call.messageId }.sorted(),
                results.map { it.call.messageId },
                "message-id 应递增：${results.map { it.call.messageId }}",
            )
            assertTrue(session.received.all { it.contains("message-id=\"") }, "message-id 必须真的写进报文")
            assertEquals(0, session.closeCount.get(), "成功路径不得关会话（会话由 closeAll/close 收口）")
            assertEquals(1, arbiter.peakInFlight(device), "整个序列算一次在飞（不是 N 次并发）")
        }

    @Test
    @DisplayName("★ 单条 rpc 与序列语义等价：一条也一样只建链一次、凭证带同一 sessionId")
    fun singleRpcIsEquivalentToOneElementSequence() =
        runBlocking {
            val session = ScriptedSession(device, "sess-1")
            val factory = RecordingFactory(session)
            val arbiter = SessionArbiter(factory = factory)

            val result = arbiter.rpc(device, rpc(1))

            assertEquals("sess-1", result.call.sessionId)
            assertEquals(1, factory.opens.get())
            assertEquals(1, session.received.size)
        }

    // ========================================================================
    // ② 中途会话被换：抛专门异常、且**后续 RPC 未下发**
    // ========================================================================

    @Test
    @DisplayName("★★ 中途会话被换 ⇒ SessionChangedException（带期望/实际 id），且后续 RPC 一条都没发")
    fun sessionChangeAbortsTheSequence() =
        runBlocking {
            val session =
                ScriptedSession(device, "sess-1").apply {
                    renameAfterCall = 1 // 第 1 条之后会话"换了"
                    renamedTo = "sess-2"
                }
            val factory = RecordingFactory(session)
            val arbiter = SessionArbiter(factory = factory)

            val ex =
                assertThrows(SessionChangedException::class.java) {
                    runBlocking { arbiter.rpcSequence(device, listOf(rpc(1), rpc(2), rpc(3))) }
                }

            assertEquals("sess-1", ex.expectedSessionId)
            assertEquals("sess-2", ex.actualSessionId)
            // 本用例的"换 id"发生在第 1 条 RPC 的等待期间 ⇒ 由**收到回复后**的那次核对抓到（下标 0）。
            // ⚠️ 这正是"回复来源不可信"的处理：宁可把第 1 条的回复作废，也不在换了会话之后继续。
            //    "发送前发现已换"那条路径由下一个用例（会话被关闭）覆盖（下标 1）。
            assertEquals(0, ex.failedAtIndex, "第 1 条的回复已不可信，序列就此中止")
            assertEquals(1, session.received.size, "★ 第 2 条起一条都不许发：${session.received}")
            assertEquals(1, session.closeCount.get(), "会话被换后不可信 ⇒ 弃掉（而不是继续复用）")
            assertNull(arbiter.currentSessionId(device), "弃会话后不应残留 currentSessionId")
        }

    @Test
    @DisplayName("★ 发送前发现会话已关闭 ⇒ 同样是 SessionChangedException（不许在死会话上继续）")
    fun closedSessionMidSequenceAborts() =
        runBlocking {
            val session =
                object : NetconfSession {
                    override val device: DeviceRef = this@RpcSequenceTest.device
                    override val sessionId: String = "sess-1"
                    override val openedAt: Instant = Instant.now()

                    @Volatile override var lastUsedAt: Instant = openedAt
                    val calls = AtomicInteger(0)

                    @Volatile override var isOpen: Boolean = true

                    override suspend fun rpc(request: Rpc): Reply {
                        calls.incrementAndGet()
                        // 第一条回复后立刻"断线"（模拟：设备踢会话）
                        isOpen = false
                        return Reply(xml = "<rpc-reply><ok/></rpc-reply>", elapsedMillis = 1)
                    }

                    override fun close() {
                        isOpen = false
                    }
                }
            val arbiter = SessionArbiter(factory = SessionFactory { session })

            val ex =
                assertThrows(SessionChangedException::class.java) {
                    runBlocking { arbiter.rpcSequence(device, listOf(rpc(1), rpc(2))) }
                }
            assertEquals(SessionArbiter.CLOSED_SESSION, ex.actualSessionId)
            assertEquals(1, ex.failedAtIndex)
            assertEquals(1, session.calls.get(), "会话关闭后第 2 条不得下发")
        }

    // ========================================================================
    // ③ 失败即弃会话（沿用既有策略），异常原样抛出
    // ========================================================================

    @Test
    @DisplayName("★★ 任一条 RPC 失败 ⇒ 会话被弃（关闭），异常原样抛出；下一次调用重新建链")
    fun failureDiscardsTheSession() =
        runBlocking {
            val failure = IllegalStateException("模拟：设备拒绝")
            val session =
                ScriptedSession(device, "sess-1").apply {
                    failOnCall = 2
                    this.failure = failure
                }
            val factory = RecordingFactory(session)
            val arbiter = SessionArbiter(factory = factory)

            val thrown =
                assertThrows(IllegalStateException::class.java) {
                    runBlocking { arbiter.rpcSequence(device, listOf(rpc(1), rpc(2), rpc(3))) }
                }
            // ⚠️ 不断言"同一个对象"、也不断言"cause 为 null"：kotlinx.coroutines 的栈回溯恢复
            //    （stack trace recovery）会在协程边界**复制**异常——副本类型/消息不变，副本的 cause
            //    是原件（栈里可见 `_COROUTINE._BOUNDARY`）。那是库的行为，不是我们的包装。
            //    这里钉的是我们能控制的三件事：**类型原样**、**消息原样**、**失败真的抛出**（没被吞成"成功"）。
            assertEquals(failure::class.java, thrown::class.java, "异常类型不得被包装成别的东西")
            assertEquals(failure.message, thrown.message, "异常消息不得被改写")
            assertFalse(
                thrown is SessionChangedException,
                "失败不是「会话被换」：二者对调用方的含义完全不同（一个重读再决定，一个重下报文）",
            )
            assertEquals(2, session.received.size, "失败的那条已发出，第 3 条不再发")
            assertEquals(1, session.closeCount.get(), "失败即弃会话（半开连接不许留给下一次调用）")
            assertNull(arbiter.currentSessionId(device))

            // 下一次调用必须重新建链（证明真的弃了，而不是留着复用）
            val replacement = ScriptedSession(device, "sess-2")
            factory.session = replacement
            arbiter.rpc(device, rpc(9))
            assertEquals(2, factory.opens.get(), "弃会话后下一次调用应重新 open")
            assertEquals(1, replacement.received.size, "新报文落在新会话上（旧会话已弃，不再复用）")
            assertEquals(2, session.received.size, "旧会话上不得再多出第 3 条")
        }
}
