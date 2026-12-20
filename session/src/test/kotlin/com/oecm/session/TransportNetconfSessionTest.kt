/*
 * OECM — session (test)
 * NetconfSession 的传输层实现（t14 归位后的断言）
 *
 * ============================================================================
 * 【本文件要防的四类错，每一类都"不会报错"】
 *
 *  1. **关闭语义**：重复 close 不得第二次触碰传输层（重连路径与整体关闭路径都会碰到它），
 *     而"关两次"在真实传输层上表现为重复释放/重复发 close 报文 —— 不报错，但状态错。
 *  2. **sessionId 退化成设备名**：一旦被"简化"成设备地址，§9.1 的 who 就在
 *     长会话复用的场景下掩盖发起方；报告照样全绿，审计却查不出"是谁"。
 *  3. **时间戳语义**：失败的那次 RPC 若刷新 lastUsedAt，"设备已不可达"会看起来像
 *     "最近刚用过"，从而推迟 §9.6 的重建 —— 表现为偶发失败拖很久才自愈。
 *  4. **关闭后静默成功**：在死连接上继续收发会让 §9.5 的写记账把操作记成成功。
 *
 * ⚠️ 全部用例都用**可注入时钟**而不是真实时间：时间语义必须能被断言，
 *    不允许实现里 [java.time.Instant.now] 硬编码（否则测试要么靠 sleep，要么测不了）。
 * ============================================================================
 */
package com.oecm.session

import com.oecm.plugin.Reply
import com.oecm.plugin.Rpc
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.transport.NetconfTransport
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class TransportNetconfSessionTest {
    // ========================================================================
    // 一、建链与关闭的时序 / 幂等
    // ========================================================================

    @Test
    @DisplayName("★ 构造即建链：openedAt 取自**注入时钟**，isOpen=true，传输层尚未被关")
    fun constructionEstablishesTheSession() {
        val clock = FakeClock(Instant.parse("2024-06-01T00:00:00Z"))
        val transport = FakeTransport()
        val session = TransportNetconfSession(dev("OXC-1"), transport, clock)

        assertEquals(clock.instant(), session.openedAt, "建链时刻必须来自注入的时钟")
        assertEquals(session.openedAt, session.lastUsedAt, "刚建链时'最后一次收包'= 建链时刻")
        assertTrue(session.isOpen)
        assertEquals(0, transport.closeCount, "构造不得顺手关掉传输层")
    }

    @Test
    @DisplayName("★ close 幂等：连续两次 close 只触碰传输层一次，且第二次不抛")
    fun closeIsIdempotent() {
        val transport = FakeTransport()
        val session = TransportNetconfSession(dev("OXC-1"), transport, FakeClock(Instant.EPOCH))

        session.close()
        session.close()
        session.close()

        assertEquals(1, transport.closeCount, "重复 close 不得重复关闭传输层（重连与整体关闭都会碰到它）")
        assertFalse(session.isOpen)
    }

    @Test
    @DisplayName("★ 传输层 close 抛异常：异常上抛（不静默吞），但状态已关闭、下一次 close 不再触碰传输层")
    fun closeFailureIsPropagatedButStateIsClosed() {
        val transport = FakeTransport().apply { closeError = RuntimeException("模拟：传输层关闭失败") }
        val session = TransportNetconfSession(dev("OXC-1"), transport, FakeClock(Instant.EPOCH))

        val ex = assertThrows(RuntimeException::class.java) { session.close() }
        assertTrue(ex.message!!.contains("关闭失败"), "异常应原样上抛：${ex.message}")
        assertFalse(session.isOpen, "关不掉也必须记成'已关闭'，否则重复 close 会反复尝试")
        assertEquals(1, transport.closeCount)

        // 第二次 close 必须是空操作（不得因为上一次抛异常而再关一次）
        session.close()
        assertEquals(1, transport.closeCount)
    }

    // ========================================================================
    // 二、sessionId：进程内唯一 + 可归因（§9.1）
    // ========================================================================

    @Test
    @DisplayName("★ 两个会话的 sessionId 必然不同（含同一设备重连：新会话≠旧会话）")
    fun sessionIdsAreProcessUnique() {
        val sameDevice = dev("OXC-1")
        val a = TransportNetconfSession(sameDevice, FakeTransport(), FakeClock(Instant.EPOCH))
        val b = TransportNetconfSession(sameDevice, FakeTransport(), FakeClock(Instant.EPOCH))

        assertNotEquals(
            a.sessionId,
            b.sessionId,
            "同一设备重连后必须拿到**不同**的 sessionId —— 否则审计看不出'这条 RPC 走了哪个连接'（§9.1）",
        )
        assertNotEquals(
            TransportNetconfSession.allocateSessionId(dev("OXC-1")),
            TransportNetconfSession.allocateSessionId(dev("OXC-1")),
        )
    }

    @Test
    @DisplayName("★ sessionId 可归因且**不只是设备标识**：含设备名 + 进程内序号，且不等于设备名")
    fun sessionIdIsAttributableAndNotJustTheDevice() {
        val device = dev("OXC-1")
        val id = TransportNetconfSession(device, FakeTransport(), FakeClock(Instant.EPOCH)).sessionId

        assertNotEquals(device.opaqueId, id, "sessionId 不得退化成设备地址（长会话复用会掩盖发起方）")
        assertTrue(id.contains(device.opaqueId), "应能从 id 看出是哪台设备：$id")
        assertTrue(
            Regex("""^sess-\d+@.+$""").matches(id),
            "id 形态应为 sess-<进程内序号>@<设备>（序号是'本进程内唯一'的那一部分）：$id",
        )
        assertFalse(id.isBlank())
    }

    @Test
    @DisplayName("allocateSessionId 的序号严格递增（重构不得把自增简化掉）")
    fun allocatedSequenceIsStrictlyIncreasing() {
        fun seqOf(id: String): Long = id.removePrefix("sess-").substringBefore('@').toLong()

        val first = TransportNetconfSession.allocateSessionId(dev("A"))
        val second = TransportNetconfSession.allocateSessionId(dev("B"))
        assertTrue(seqOf(second) > seqOf(first), "序号必须递增：$first → $second")
    }

    @Test
    @DisplayName("显式 sessionId 被接受（导入既有会话）；空白 sessionId 当场拒绝")
    fun explicitSessionIdIsHonoured() {
        val session =
            TransportNetconfSession(
                dev("OXC-1"),
                FakeTransport(),
                FakeClock(Instant.EPOCH),
                sessionId = "sess-external-7",
            )
        assertEquals("sess-external-7", session.sessionId)

        val ex =
            assertThrows(IllegalArgumentException::class.java) {
                TransportNetconfSession(dev("OXC-1"), FakeTransport(), FakeClock(Instant.EPOCH), sessionId = "  ")
            }
        assertTrue(ex.message!!.contains("sessionId"), ex.message!!)
    }

    // ========================================================================
    // 三、时间戳：openedAt 与"最后一次成功收包"（§9.6 的判定输入）
    // ========================================================================

    @Test
    @DisplayName("★ 成功收包后 lastUsedAt 前进（用注入时钟证明：不是现在时刻，而是时钟时刻）")
    fun lastUsedAtAdvancesOnSuccessfulReply() {
        val clock = FakeClock(Instant.parse("2024-06-01T00:00:00Z"))
        val session = TransportNetconfSession(dev("OXC-1"), FakeTransport(), clock)
        val opened = session.openedAt

        clock.advanceSeconds(30)
        runBlocking { session.rpc(Rpc("<rpc/>", "read")) }

        assertEquals(
            clock.instant(),
            session.lastUsedAt,
            "lastUsedAt 必须来自注入时钟；若实现里写 Instant.now() 本断言会红（时间语义不可断言）",
        )
        assertEquals(opened.plusSeconds(30), session.lastUsedAt)
    }

    @Test
    @DisplayName("★ 失败的那次 RPC **不得**刷新 lastUsedAt（失败不算'用过'，否则会推迟 §9.6 的重建）")
    fun lastUsedAtDoesNotAdvanceOnFailure() {
        val clock = FakeClock(Instant.parse("2024-06-01T00:00:00Z"))
        val transport = FakeTransport().apply { rpcError = RuntimeException("模拟：设备不可达") }
        val session = TransportNetconfSession(dev("OXC-1"), transport, clock)
        val opened = session.openedAt

        clock.advanceSeconds(120)
        assertThrows(RuntimeException::class.java) {
            runBlocking { session.rpc(Rpc("<rpc/>", "read")) }
        }

        assertEquals(
            opened,
            session.lastUsedAt,
            "失败的调用不得刷新'最后一次收包'——那会让不可达的设备看起来'最近刚用过'",
        )
        assertEquals(1, transport.requests.size, "但请求确实发出去了（失败是传输层报的）")
    }

    @Test
    @DisplayName("连续多次成功后 lastUsedAt 跟随最后一次（单调前进，不回退）")
    fun lastUsedAtFollowsTheLatestSuccess() {
        val clock = FakeClock(Instant.parse("2024-06-01T00:00:00Z"))
        val session = TransportNetconfSession(dev("OXC-1"), FakeTransport(), clock)

        clock.advanceSeconds(10)
        runBlocking { session.rpc(Rpc("<a/>", "read")) }
        val afterFirst = session.lastUsedAt

        clock.advanceSeconds(10)
        runBlocking { session.rpc(Rpc("<b/>", "read")) }
        val afterSecond = session.lastUsedAt

        assertTrue(afterSecond.isAfter(afterFirst), "lastUsedAt 必须前进：$afterFirst → $afterSecond")
        assertEquals(clock.instant(), afterSecond)
    }

    // ========================================================================
    // 四、关闭后：明确失败，而不是静默成功
    // ========================================================================

    @Test
    @DisplayName("★ 关闭后 rpc 抛 SessionClosedException（明确失败），且**不触达传输层**")
    fun rpcAfterCloseFailsLoudlyAndDoesNotReachTransport() {
        val transport = FakeTransport()
        val session = TransportNetconfSession(dev("OXC-1"), transport, FakeClock(Instant.EPOCH))

        session.close()

        val ex =
            assertThrows(SessionClosedException::class.java) {
                runBlocking { session.rpc(Rpc("<rpc/>", "read")) }
            }
        assertTrue(ex.message!!.contains(session.sessionId), "错误信息应带上会话标识：${ex.message}")
        assertTrue(
            ex.message!!.contains("已关闭"),
            "必须说明是'会话已关闭'而不是设备故障 —— 否则调用方的 bug 会伪装成设备抖动：${ex.message}",
        )
        assertFalse(session.isOpen)
        assertTrue(transport.requests.isEmpty(), "已关闭的会话上不得再发出任何请求")
    }

    @Test
    @DisplayName("关闭后 isOpen=false；关闭前的正常收发不受影响")
    fun isOpenTracksLifecycle() {
        val transport = FakeTransport()
        val session = TransportNetconfSession(dev("OXC-1"), transport, FakeClock(Instant.EPOCH))

        assertTrue(session.isOpen)
        runBlocking { session.rpc(Rpc("<rpc/>", "read")) }
        assertEquals(1, transport.requests.size)

        session.close()
        assertFalse(session.isOpen)
    }

    // ========================================================================
    // 五、正常收发（是"适配器"就得真的转发）
    // ========================================================================

    @Test
    @DisplayName("rpc 原样转发请求并原样返回回复（适配器不得改写报文或回复）")
    fun rpcDelegatesVerbatim() {
        val transport = FakeTransport(reply = Reply(xml = "<rpc-reply><ok/></rpc-reply>", elapsedMillis = 7))
        val session = TransportNetconfSession(dev("OXC-1"), transport, FakeClock(Instant.EPOCH))
        val request = Rpc(xml = "<rpc message-id=\"1\"><get/></rpc>", label = "read")

        val reply = runBlocking { session.rpc(request) }

        assertEquals(request, transport.requests.single(), "请求必须原样交给传输层")
        assertEquals("<rpc-reply><ok/></rpc-reply>", reply.xml)
        assertEquals(7, reply.elapsedMillis)
    }

    @Test
    @DisplayName("toString 带会话标识与开关状态（排障时不必反射）")
    fun toStringCarriesIdentity() {
        val session = TransportNetconfSession(dev("OXC-1"), FakeTransport(), FakeClock(Instant.EPOCH))
        val text = session.toString()
        assertTrue(text.contains(session.sessionId), text)
        assertTrue(text.contains("OXC-1"), text)
        assertNotNull(session.device)
    }

    // ========================================================================
    // 测试替身
    // ========================================================================

    /** 可控传输层：记录请求、统计关闭次数、可注入收发/关闭失败。 */
    private class FakeTransport(
        private val reply: Reply = Reply(xml = "<ok/>"),
    ) : NetconfTransport {
        override val protocol: String = "fake"

        val requests: MutableList<Rpc> = mutableListOf()

        var rpcError: Throwable? = null
        var closeError: Throwable? = null
        var closeCount: Int = 0

        override suspend fun rpc(request: Rpc): Reply {
            requests.add(request)
            rpcError?.let { throw it }
            return reply
        }

        override fun close() {
            closeCount++
            closeError?.let { throw it }
        }
    }

    /** 可推进的时钟（时间语义必须可断言，不允许实现硬编码 Instant.now）。 */
    private class FakeClock(
        private var now: Instant,
    ) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now

        fun advanceSeconds(seconds: Long) {
            now = now.plusSeconds(seconds)
        }
    }

    private fun dev(name: String): DeviceRef = DeviceRef(name)
}
