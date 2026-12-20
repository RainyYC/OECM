/*
 * OECM — session (test)
 * 主动会话健康巡检（HANDOFF §4.1 第二条缺口的证据）
 *
 * ============================================================================
 * 这条缺口的本质是**发现时机**，不是"少了一个方法"
 * ============================================================================
 * 旧实现只在下次使用时判空闲：设备静默踢掉会话后，那次失败会落在
 * **一个真实业务请求**上，表现为"偶发失败、重试即好"——最容易被当成设备抖动。
 * 故这批断言要证明三件事：
 *  1. 探针能**提前**发现死会话（且失败落在可丢弃的探针上）
 *  2. 探针**不为没有会话的设备建链**（巡检不得把空闲设备变成被打搅的设备）
 *  3. 探针与业务 RPC 同一套串行/并发约束（它同样是 RPC，不得绕过 I2/I3）
 * ============================================================================
 */
package com.oecm.session

import com.oecm.plugin.Rpc
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Duration

class SessionHealthTest {
    private fun probeRpc() =
        Rpc(xml = "<rpc><get-config><source><running/></source></get-config></rpc>", label = "health-probe")

    private fun businessRpc() = Rpc(xml = "<rpc><get/></rpc>", label = "get-components-full")

    @Test
    @DisplayName("巡检不得为没有会话的设备建链（空闲设备不该被我们周期性打搅）")
    fun probeDoesNotOpenSessions() =
        runBlocking {
            val factory = FakeSessionFactory(latencyMillis = 1)
            val arbiter = SessionArbiter(factory)
            val a = dev("OXC-A")

            val r = arbiter.probe(a, probeRpc())

            assertSame(SessionProbeResult.NoSession, r, "没有会话时应返回 NoSession，而不是为巡检建链")
            assertEquals(0, factory.all().size, "巡检不得建链：建链本身有代价（§11 C3）")
            assertEquals(0, arbiter.deviceCount, "从未使用过的设备不得因巡检出现在设备表里")
            arbiter.close()
        }

    @Test
    @DisplayName("存活会话：探针成功并刷新闲置计时（不触发多余重连）")
    fun probeKeepsLiveSessionAndRefreshesIdleTimer() =
        runBlocking {
            val factory = FakeSessionFactory(latencyMillis = 1)
            var nanos = 0L
            val arbiter =
                SessionArbiter(
                    factory,
                    SessionConfig(idleTimeout = Duration.ofSeconds(30)),
                    nanoTime = { nanos },
                )
            val a = dev("OXC-A")
            arbiter.rpc(a, businessRpc())
            val first = arbiter.currentSessionForTest(a)!!

            nanos += Duration.ofSeconds(20).toNanos()
            val r = arbiter.probe(a, probeRpc())
            assertTrue(r is SessionProbeResult.Alive, "会话可用时探针必须成功，实际=$r")
            assertEquals(first.sessionId, (r as SessionProbeResult.Alive).call.sessionId)

            // 探针刷新了闲置计时：再等 20 秒（距上次使用 20 秒 < 30 秒阈值）→ 仍复用
            nanos += Duration.ofSeconds(20).toNanos()
            arbiter.rpc(a, businessRpc())
            assertSame(first, arbiter.currentSessionForTest(a), "探针刷新后不得误判为空闲而重连")
            assertEquals(1, factory.openCountOf(a))
            assertEquals(1L, arbiter.peakInFlight(a), "探针同样是 RPC，必须计入在飞峰值（不得绕过 I2 的度量）")
            arbiter.close()
        }

    @Test
    @DisplayName("死会话：探针失败 → 丢弃会话；下一次真实调用重建（失败提前到探针上）")
    fun probeDetectsSilentlyKilledSession() =
        runBlocking {
            val factory = FakeSessionFactory(latencyMillis = 1)
            val arbiter = SessionArbiter(factory)
            val a = dev("OXC-A")
            arbiter.rpc(a, businessRpc())
            val first = arbiter.currentSessionForTest(a) as FakeSession

            // 设备静默踢掉会话：会话对象仍以为自己开着，但任何 RPC 都失败
            first.failOnLabel = "health-probe"
            first.failure = { RuntimeException("SSH 会话已被设备关闭") }

            val r = arbiter.probe(a, probeRpc())
            assertTrue(r is SessionProbeResult.Dead, "探针失败必须判为死会话，实际=$r")
            assertEquals(first.sessionId, (r as SessionProbeResult.Dead).sessionId, "死会话凭证要能进审计")
            assertTrue(r.error.contains("已被设备关闭"), "死因必须留在结果里：${r.error}")
            assertNull(arbiter.currentSessionForTest(a), "死会话必须被丢弃，不得留在表里被复用")

            // 下次业务调用重建 —— 业务请求本身不再承担那次失败
            arbiter.rpc(a, businessRpc())
            assertEquals(2, factory.openCountOf(a), "死会话被丢弃后应重建")
            arbiter.close()
        }

    @Test
    @DisplayName("巡检间隔：未达间隔的会话不探，无探针的设备跳过（一台设备的问题不影响整轮）")
    fun sweepOnlyProbesIdleSessionsAndSkipsDevicesWithoutProbe() =
        runBlocking {
            val factory = FakeSessionFactory(latencyMillis = 1)
            var nanos = 0L
            val arbiter =
                SessionArbiter(
                    factory,
                    SessionConfig(
                        idleTimeout = Duration.ofMinutes(10),
                        healthProbeInterval = Duration.ofMinutes(5),
                    ),
                    nanoTime = { nanos },
                )
            val a = dev("OXC-A")
            val b = dev("OXC-B")
            arbiter.rpc(a, businessRpc())
            arbiter.rpc(b, businessRpc())

            // 未达巡检间隔 → 谁都不探
            nanos += Duration.ofSeconds(60).toNanos()
            val noneProbed = mutableListOf<String>()
            arbiter.sweepIdleSessions { d ->
                noneProbed += d.opaqueId
                probeRpc()
            }
            assertTrue(noneProbed.isEmpty(), "未达巡检间隔不得探针，实际探了 $noneProbed")

            // 达间隔 → 两台都进入候选，但 B 返回 null（该设备无可用探针）
            nanos += Duration.ofMinutes(5).toNanos()
            val considered = mutableListOf<String>()
            val dead =
                arbiter.sweepIdleSessions { d ->
                    considered += d.opaqueId
                    if (d == b) null else probeRpc()
                }
            assertEquals(setOf("OXC-A", "OXC-B"), considered.toSet(), "两台都闲置达间隔，都应进入候选")
            assertTrue(dead.isEmpty())
            // ⚠️ 关键：无探针的设备必须**真的没被下发**，而不是被下发了别的报文
            assertTrue(
                factory.all().any { it.device == a && it.xmlsOf("health-probe").isNotEmpty() },
                "A 必须收到探针",
            )
            assertTrue(
                factory.all().filter { it.device == b }.none { it.xmlsOf("health-probe").isNotEmpty() },
                "B 无可用探针时不得下发任何探针报文",
            )
            arbiter.close()
        }

    @Test
    @DisplayName("巡检结果：静默被踢的设备必须被报出来（非空即告警）")
    fun sweepReportsDeadSessions() =
        runBlocking {
            val factory = FakeSessionFactory(latencyMillis = 1)
            var nanos = 0L
            val arbiter =
                SessionArbiter(
                    factory,
                    SessionConfig(idleTimeout = Duration.ofMinutes(10)),
                    nanoTime = { nanos },
                )
            val a = dev("OXC-A")
            arbiter.rpc(a, businessRpc())
            (arbiter.currentSessionForTest(a) as FakeSession).failOnLabel = "health-probe"

            nanos += Duration.ofMinutes(6).toNanos()
            val dead = arbiter.sweepIdleSessions { probeRpc() }

            assertEquals(1, dead.size, "静默死会话必须被报出来")
            assertEquals("sess-${a.opaqueId}-1", dead.single().sessionId)
            // 报出来之后，下一次业务调用是干净的重建，而不是"偶发失败"
            arbiter.rpc(a, businessRpc())
            assertEquals(2, factory.openCountOf(a))
            arbiter.close()
        }

    @Test
    @DisplayName("探针不得吞掉协程取消（取消不是设备故障，与 rpcOrNull 同一条口径）")
    fun probeDoesNotSwallowCancellation() =
        runBlocking {
            val factory = FakeSessionFactory(latencyMillis = 300)
            val arbiter =
                SessionArbiter(
                    factory,
                    SessionConfig(requestTimeout = Duration.ofSeconds(30)),
                )
            val a = dev("OXC-A")
            arbiter.rpc(a, businessRpc())

            val observed =
                java.util.concurrent.atomic
                    .AtomicReference<Throwable?>()
            val job =
                launch(Dispatchers.Default) {
                    try {
                        arbiter.probe(a, probeRpc())
                    } catch (e: Throwable) {
                        observed.set(e)
                    }
                }
            delay(80)
            job.cancelAndJoin()

            assertTrue(
                observed.get() is CancellationException,
                "取消必须继续抛 CancellationException，实际=${observed.get()}",
            )
            arbiter.close()
        }
}
