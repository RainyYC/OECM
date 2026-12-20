/*
 * OECM — session (test)
 * 会话仲裁器断言（§6.2 / §6.4 / §9.6）
 *
 * ============================================================================
 * 这批断言的写法约束（每一条都对应一种"看起来覆盖了其实没覆盖"的失效）
 * ============================================================================
 * 1. 【复用断言必须断言身份】：同设备多次 RPC → 必须是**同一个会话对象**。
 *    只断言"都成功"的话，每次重建会话的实现照样绿。
 * 2. 【串行断言必须断言区间不重叠】：不能断言"最终结果对"——
 *    并发下发同一 OXC 在本机会各自成功，只在真机上报 21001899。
 * 3. 【串行断言必须有对照】：必须同时证明"跨设备确实并行"，
 *    否则一个"全局串行"的实现会让串行断言假通过。
 * 4. 【变异验证】：把锁去掉后断言必须变红（[SimulationMode.BROKEN_PER_DEVICE_LOCK]）。
 *    若不变红，说明压力不够或测法无效。
 *
 * ⚠️ 全部测试用 [runBlocking] + 真实线程（Dispatchers.IO）：
 *    kotlinx-coroutines-test 的虚拟时间调度器会把"并发"变成"依次执行"，
 *    那正好把本文件要验证的东西（真实的并发重叠）抹掉。故刻意不用它。
 *
 * ⚠️ fake 的延迟用 [delay]（挂起）而不是 Thread.sleep：
 *    阻塞式 sleep 会在并发数超过线程池上限时让"并发"退化为"排队"，
 *    于是串行断言假通过、跨设备对照断言假失败。挂起式延迟没有这个问题。
 */
package com.oecm.session

import com.oecm.plugin.Reply
import com.oecm.plugin.Rpc
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class SessionArbiterTest {
    private fun rpc(label: String = "get-components-full") = Rpc(xml = "<rpc><get/></rpc>", label = label)

    // ========================================================================
    // I1 —— 每设备单会话复用
    // ========================================================================

    @Test
    @DisplayName("I1 同设备多次 RPC 必须复用【同一个】会话对象（断言身份，不只是成功）")
    fun sameDeviceReusesSameSessionObject() =
        runBlocking {
            val factory = FakeSessionFactory(latencyMillis = 5)
            val arbiter = SessionArbiter(factory, SessionConfig.DEFAULT)
            val a = dev("OXC-A")

            val first = arbiter.rpc(a, rpc())
            val second = arbiter.rpc(a, rpc())
            val third = arbiter.rpc(a, rpc())

            assertEquals(first.call.sessionId, second.call.sessionId)
            assertEquals(second.call.sessionId, third.call.sessionId)

            // ⚠️ 关键断言：**对象身份**相同（工厂只建过一条会话）
            assertSame(
                factory.all().single(),
                arbiter.currentSessionForTest(a),
                "同设备的多次 RPC 必须复用同一会话对象",
            )
            assertEquals(1, factory.openCountOf(a), "同设备只允许建链一次")
            assertEquals(1, factory.all().size)

            // message-id 必须逐次不同（否则审计无法区分同一会话内的多次写）
            assertEquals(
                3,
                setOf(first.call.messageId, second.call.messageId, third.call.messageId).size,
            )

            arbiter.close()
        }

    @Test
    @DisplayName("I1 不同设备必须各自建链（不能共用一个会话）")
    fun differentDevicesGetDifferentSessions() =
        runBlocking {
            val factory = FakeSessionFactory(latencyMillis = 5)
            val arbiter = SessionArbiter(factory, SessionConfig.DEFAULT)
            val a = dev("OXC-A")
            val b = dev("OXC-B")

            val r1 = arbiter.rpc(a, rpc())
            val r2 = arbiter.rpc(b, rpc())

            assertNotSame(r1.call.sessionId, r2.call.sessionId)
            assertEquals(1, factory.openCountOf(a))
            assertEquals(1, factory.openCountOf(b))
            assertNotSame(arbiter.currentSessionForTest(a), arbiter.currentSessionForTest(b))

            arbiter.close()
        }

    @Test
    @DisplayName("I1 会话失效后必须重建（不能复用已死会话）")
    fun deadSessionIsRebuilt() =
        runBlocking {
            val factory = FakeSessionFactory(latencyMillis = 5)
            val arbiter = SessionArbiter(factory, SessionConfig.DEFAULT)
            val a = dev("OXC-A")

            arbiter.rpc(a, rpc())
            val first = factory.all().single()
            first.close() // 模拟设备踢会话 / 连接断开

            arbiter.rpc(a, rpc())
            assertEquals(2, factory.openCountOf(a), "会话已死时必须重建")
            assertTrue(
                factory
                    .all()
                    .first()
                    .closeCount
                    .get() >= 1,
                "旧会话必须被关闭",
            )

            arbiter.close()
        }

    // ========================================================================
    // I2 —— 单设备严格串行（本模块最要紧的一条）
    // ========================================================================

    @Test
    @DisplayName("I2 同设备并发 N 个请求：执行区间【不重叠】，在飞峰值恒为 1")
    fun sameDeviceRequestsAreStrictlySerial() =
        runBlocking {
            val factory = FakeSessionFactory(latencyMillis = 20) // 有延迟才有并发窗口
            val arbiter = SessionArbiter(factory, SessionConfig.DEFAULT)
            val a = dev("OXC-A")
            val n = 8

            // ⚠️ 先做一次调用把会话建起来，再并发提交 N 个。
            //    否则 N 个并发请求会各自建链（首次调用时 session 尚为 null），
            //    每个会话只处理一次调用 —— 那就永远测不出"同一会话被并发使用"，
            //    串行断言会因为"每个会话只有一次调用"而假通过。
            arbiter.rpc(a, rpc("warmup"))

            val results =
                coroutineScope {
                    (1..n).map { i -> async(Dispatchers.IO) { arbiter.rpc(a, rpc("call-$i")) } }.awaitAll()
                }

            assertEquals(n, results.size)
            val session = factory.all().single()

            // ⚠️ 核心断言 1：区间不重叠（"不并发"的直接证据）
            assertFalse(
                session.hasOverlappingCalls(),
                "同设备出现重叠执行区间（${session.overlapCount()} 对）——违反 §6.4 单设备严格串行",
            )
            // ⚠️ 核心断言 2：会话内与仲裁器侧的在飞峰值都必须是 1
            assertEquals(1, session.peakInFlight.get(), "会话内同设备在飞峰值必须为 1")
            assertEquals(1L, arbiter.peakInFlight(a), "仲裁器观测的同设备在飞峰值必须为 1")
            assertEquals(0L, arbiter.serializationViolations)
            assertEquals(n + 1, session.calls.size, "热身 + N 次调用都必须落在同一会话上")
            assertEquals(1, factory.openCountOf(a), "并发提交期间也不得额外建链")
            assertEquals(n, results.map { it.call.messageId }.distinct().size, "message-id 必须唯一")

            arbiter.close()
        }

    @Test
    @DisplayName("I2 变异验证：去掉每设备锁后，串行断言【必须变红】")
    fun serializationAssertionIsFalsifiable() =
        runBlocking {
            val factory = FakeSessionFactory(latencyMillis = 25)
            // ⚠️ 刻意用退化模式构造：验证"这条断言真的能失败"。
            //    不变红就说明测法无效（压力不足或区间记录无效），
            //    那么正常模式下的串行断言绿了也不代表串行真的生效。
            val broken =
                SessionArbiter(
                    factory,
                    SessionConfig.DEFAULT,
                    mode = SimulationMode.BROKEN_PER_DEVICE_LOCK,
                )
            val a = dev("OXC-A")
            val n = 8

            // ⚠️ 同样先热身：必须先有一条会话，且 N 个请求应当复用它。
            //    否则并发请求各建一条各跑一次，"重叠"永远不可能出现
            //    —— 那样的变异验证会因为构造问题而假红，等于什么都没验证。
            broken.rpc(a, rpc("warmup"))

            coroutineScope {
                (1..n).map { i -> async(Dispatchers.IO) { broken.rpc(a, rpc("call-$i")) } }.awaitAll()
            }

            // 退化模式下 acquire 失去设备锁保护，并发进入时可能各建一条会话，
            // 故跨全部会话聚合统计重叠。
            val sessions = factory.all()
            val overlapped = sessions.filter { it.hasOverlappingCalls() }
            val peakAny = sessions.maxOf { it.peakInFlight.get() }

            assertTrue(
                overlapped.isNotEmpty(),
                "变异验证失败：跳过设备锁后仍未观察到重叠区间（会话数=${sessions.size}），" +
                    "说明并发压力不足或区间记录无效 —— 那么正常模式下的串行断言也不可信",
            )
            assertTrue(peakAny > 1, "变异后同设备在飞峰值必须 > 1，实际=$peakAny")
            assertTrue(broken.serializationViolations > 0, "变异后串行违规计数必须非零")

            broken.close()
        }

    // ========================================================================
    // I3 —— 跨设备并发（I2 的对照组，缺了它 I2 会假通过）
    // ========================================================================

    @Test
    @DisplayName("I3 对照：不同设备确实并行（会合栅栏证明，不靠时序猜测）")
    fun differentDevicesRunInParallel() =
        runBlocking {
            // ⚠️ 用"会合栅栏"证明并行：两台设备的 RPC 必须【同时】在飞，各自等对方。
            //    若实现是全局串行，第二个永远到不了 => 超时 => 明确失败。
            //    这比"看耗时"可靠，也不依赖调度器时序。
            //
            // ⚠️ 两边都要装栅栏（早期版本只装了 B，A 直接跑完，B 永远等不到人）。
            val meetup = MeetupFactory(expected = 2, timeoutMillis = 5000)
            val arbiter = SessionArbiter(meetup, SessionConfig.DEFAULT)
            val deviceA = dev("OXC-A")
            val deviceB = dev("OXC-B")

            val a = async(Dispatchers.IO) { arbiter.rpc(deviceA, rpc()) }
            val b = async(Dispatchers.IO) { arbiter.rpc(deviceB, rpc()) }
            a.await()
            b.await()

            assertNull(
                meetup.error.get(),
                "跨设备未并行：等待另一台设备同时进入 RPC 超时 —— " +
                    "若实现是全局串行，则'同设备串行'断言会假通过（缺少对照组）",
            )
            assertEquals(2, meetup.arrived.get(), "两台设备都必须到达会合点")
            arbiter.close()
        }

    @Test
    @DisplayName("I3 对照（采样版）：跨设备并发时全局在飞数确实 > 1")
    fun crossDeviceConcurrencyIsObservable() =
        runBlocking {
            val factory = FakeSessionFactory(latencyMillis = 40)
            val arbiter = SessionArbiter(factory, SessionConfig(maxConcurrent = 4))
            val devices = (1..4).map { dev("OXC-$it") }

            // 每个设备一个采样协程，与请求并发跑
            val peakLive = AtomicInteger(0)
            coroutineScope {
                val samplers =
                    devices.map {
                        launch(Dispatchers.IO) {
                            repeat(30) {
                                val live = devices.count { d -> arbiter.inFlight(d) > 0 }
                                peakLive.accumulateAndGet(live, ::maxOf)
                                delay(3)
                            }
                        }
                    }
                devices.map { d -> async(Dispatchers.IO) { arbiter.rpc(d, rpc()) } }.awaitAll()
                samplers.forEach { it.cancel() }
            }

            assertTrue(
                peakLive.get() > 1,
                "从未观察到两台设备同时在飞 —— 跨设备没有并发（那么串行断言不可信）",
            )
            arbiter.close()
        }

    // ========================================================================
    // §9.6 —— 有界并发
    // ========================================================================

    @Test
    @DisplayName("§9.6 有界并发上限生效：真正进入设备的 RPC 数不得超过 maxConcurrent")
    fun boundedConcurrencyIsEnforced() =
        runBlocking {
            val limit = 3
            val latency = 30L
            // ⚠️ 度量点必须在【会话的 rpc 内部】（真正占用设备的那一段），
            //    而不是在 launch 外面。后者量的是"启动了几个协程"，
            //    它恒等于提交数，与上限无关 —— 那样的断言即使实现完全没有上限也会红，
            //    是"错得恒假"而非"能证伪"。
            val factory = MeteredFactory(latency)
            val arbiter = SessionArbiter(factory, SessionConfig(maxConcurrent = limit))
            val devices = (1..12).map { dev("OXC-$it") }

            withContext(Dispatchers.IO) {
                coroutineScope {
                    devices.forEach { d -> launch { arbiter.rpc(d, rpc()) } }
                }
            }

            assertTrue(
                factory.peakInFlight.get() > 1,
                "峰值必须 > 1，否则无法区分'上限生效'与'全部串行'（对照不足）",
            )
            assertTrue(
                factory.peakInFlight.get() <= limit,
                "并发峰值 ${factory.peakInFlight.get()} 超过上限 $limit —— 有界并发未生效",
            )
            assertEquals(12, factory.completed.get(), "全部 12 个请求最终都必须完成")
            arbiter.close()
        }

    @Test
    @DisplayName("§9.6 同设备排队不得占满全局许可（许可在设备锁内获取）")
    fun sameDeviceQueueDoesNotExhaustPermits() =
        runBlocking {
            val factory = FakeSessionFactory(latencyMillis = 25)
            val arbiter = SessionArbiter(factory, SessionConfig(maxConcurrent = 2))
            val busy = dev("OXC-BUSY")
            val other = dev("OXC-OTHER")
            val busyDone = AtomicInteger(0)
            // ⚠️ 用"其它设备能否进行"来证明许可没被排队者占满。
            //    若实现是"先拿许可再排队等设备锁"，6 个同设备排队者会占满全部许可，
            //    other 必须等到它们全跑完 —— 这里就用时间窗口把它钉死。
            val otherFinishedEarly = AtomicReference(false)

            withContext(Dispatchers.IO) {
                coroutineScope {
                    repeat(6) { i ->
                        launch {
                            arbiter.rpc(busy, rpc("busy-$i"))
                            busyDone.incrementAndGet()
                        }
                    }
                    delay(10) // 让同设备队列成型
                    launch {
                        arbiter.rpc(other, rpc("other"))
                        otherFinishedEarly.set(busyDone.get() < 6)
                    }
                }
            }

            assertEquals(6, busyDone.get())
            assertFalse(factory.all().first { it.device == busy }.hasOverlappingCalls(), "同设备仍须串行")
            assertTrue(
                otherFinishedEarly.get(),
                "其它设备被同设备的排队者饿死 —— 许可应在设备锁之内获取",
            )
            arbiter.close()
        }

    // ========================================================================
    // §9.6 —— 单设备失败降级
    // ========================================================================

    @Test
    @DisplayName("§9.6 单设备失败不影响其它设备（一台不可达，其它照常）")
    fun oneDeadDeviceDoesNotAffectOthers() =
        runBlocking {
            val factory = FakeSessionFactory(latencyMillis = 5)
            val arbiter = SessionArbiter(factory, SessionConfig.DEFAULT)
            val dead = dev("OXC-DEAD")
            factory.unreachable.add(dead)
            val healthy = (1..3).map { dev("OXC-OK-$it") }

            assertNull(arbiter.rpcOrNull(dead, rpc()), "不可达设备应降级为 null，而不是中断整轮")

            val results =
                coroutineScope {
                    healthy.map { d -> async(Dispatchers.IO) { arbiter.rpcOrNull(d, rpc()) } }.awaitAll()
                }
            assertTrue(results.all { it != null }, "健康设备不应受不可达设备影响")
            assertTrue(factory.all().none { it.device == dead }, "不可达设备不应留下会话")
            assertNull(arbiter.rpcOrNull(dead, rpc()), "再次调用仍应降级")
            assertTrue(arbiter.deviceCount >= 1)

            arbiter.close()
        }

    @Test
    @DisplayName("§9.6 一次 RPC 失败后仅丢弃该设备会话，其它设备会话不受影响")
    fun rpcFailureDiscardsOnlyThatDeviceSession() =
        runBlocking {
            val factory = FakeSessionFactory(latencyMillis = 5)
            val arbiter = SessionArbiter(factory, SessionConfig.DEFAULT)
            val flaky = dev("OXC-FLAKY")
            val stable = dev("OXC-STABLE")

            arbiter.rpc(stable, rpc()) // 先建立 stable 的会话
            val stableSession = arbiter.currentSessionForTest(stable)

            arbiter.rpc(flaky, rpc())
            factory.all().first { it.device == flaky }.failOnLabel = "boom"
            assertNull(arbiter.rpcOrNull(flaky, rpc("boom")))

            assertNull(arbiter.currentSessionForTest(flaky), "失败设备的会话必须被丢弃（不留半开连接）")
            assertSame(stableSession, arbiter.currentSessionForTest(stable), "其它设备的会话不得被牵连")

            arbiter.close()
        }

    @Test
    @DisplayName("§9.6 rpcOrNull 不得吞掉协程取消（取消不是设备故障）")
    fun rpcOrNullDoesNotSwallowCancellation() =
        runBlocking {
            val factory = FakeSessionFactory(latencyMillis = 500)
            val arbiter = SessionArbiter(factory, SessionConfig.DEFAULT)
            val a = dev("OXC-A")
            val observed = AtomicReference<Throwable?>()

            val job =
                launch(Dispatchers.IO) {
                    try {
                        arbiter.rpcOrNull(a, rpc())
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        observed.set(e)
                        throw e
                    }
                }
            delay(50)
            job.cancel()
            job.join()

            assertNotNull(observed.get(), "CancellationException 必须继续抛出，不得被 rpcOrNull 吞掉")
            arbiter.close()
        }

    // ========================================================================
    // §9.6 —— 空闲重连（阈值 [待验]，故断言"可配置 + 生效"，不断言默认值）
    // ========================================================================

    @Test
    @DisplayName("§9.6 空闲超过阈值后重连；未超过则复用（阈值可配置）")
    fun idleTimeoutTriggersReconnect() =
        runBlocking {
            val factory = FakeSessionFactory(latencyMillis = 1)
            var fakeNanos = 0L
            val arbiter =
                SessionArbiter(
                    factory,
                    SessionConfig(idleTimeout = Duration.ofSeconds(30)),
                    nanoTime = { fakeNanos },
                )
            val a = dev("OXC-A")

            arbiter.rpc(a, rpc())
            val first = arbiter.currentSessionForTest(a)

            // 未超时 → 复用
            fakeNanos += Duration.ofSeconds(10).toNanos()
            arbiter.rpc(a, rpc())
            assertSame(first, arbiter.currentSessionForTest(a), "未超时应复用同一会话")
            assertEquals(1, factory.openCountOf(a))

            // 超时 → 重连（并关闭旧会话）
            fakeNanos += Duration.ofSeconds(31).toNanos()
            arbiter.rpc(a, rpc())
            assertEquals(2, factory.openCountOf(a), "空闲超时后必须重连")
            assertNotSame(first, arbiter.currentSessionForTest(a))
            assertTrue(
                factory
                    .all()
                    .first()
                    .closeCount
                    .get() >= 1,
                "旧会话必须被关闭（不得泄漏连接）",
            )

            arbiter.close()
        }

    @Test
    @DisplayName("§9.6 墙钟被回拨（NTP 调整）不得导致疯狂重连")
    fun clockSkewDoesNotCauseReconnectStorm() =
        runBlocking {
            val factory = FakeSessionFactory(latencyMillis = 1)
            val shift = AtomicReference(Duration.ZERO)
            val base = Clock.systemUTC()
            val skewed =
                object : Clock() {
                    override fun instant(): Instant = base.instant().minus(shift.get())

                    override fun getZone(): ZoneId = base.zone

                    override fun withZone(zone: ZoneId): Clock = this
                }
            var fakeNanos = 0L
            val arbiter =
                SessionArbiter(
                    factory,
                    SessionConfig(idleTimeout = Duration.ofSeconds(30)),
                    clock = skewed,
                    nanoTime = { fakeNanos },
                )
            val a = dev("OXC-A")
            arbiter.rpc(a, rpc())
            val first = arbiter.currentSessionForTest(a)

            // 墙钟被回拨（会话的 lastUsedAt 变成"未来"），单调时钟只前进 1 秒
            shift.set(Duration.ofMinutes(30))
            fakeNanos += Duration.ofSeconds(1).toNanos()
            arbiter.rpc(a, rpc())

            assertSame(first, arbiter.currentSessionForTest(a), "时钟回拨后不得误判为空闲而重连")
            assertEquals(1, factory.openCountOf(a))

            arbiter.close()
        }

    @Test
    @DisplayName("§9.6 墙钟停滞时仍能判出空闲（空闲判定依赖单调时钟，不依赖墙钟）")
    fun idleDetectionUsesMonotonicClock() =
        runBlocking {
            val factory = FakeSessionFactory(latencyMillis = 1)
            var fakeNanos = 0L
            val frozen = Clock.fixed(Instant.parse("2024-01-01T00:00:00Z"), ZoneOffset.UTC)
            val arbiter =
                SessionArbiter(
                    factory,
                    SessionConfig(idleTimeout = Duration.ofSeconds(30)),
                    clock = frozen,
                    nanoTime = { fakeNanos },
                )
            val a = dev("OXC-A")
            arbiter.rpc(a, rpc())
            assertEquals(1, factory.openCountOf(a))

            fakeNanos += Duration.ofSeconds(31).toNanos()
            arbiter.rpc(a, rpc())
            assertEquals(2, factory.openCountOf(a), "墙钟停滞时仍须能判出空闲（必须用单调时钟）")

            arbiter.close()
        }

    // ========================================================================
    // 整体关闭与配置校验
    // ========================================================================

    @Test
    @DisplayName("close() 关闭全部会话且幂等")
    fun closeClosesEverySession() =
        runBlocking {
            val factory = FakeSessionFactory(latencyMillis = 1)
            val arbiter = SessionArbiter(factory, SessionConfig.DEFAULT)
            val devices = (1..3).map { dev("OXC-$it") }
            devices.forEach { arbiter.rpc(it, rpc()) }
            assertEquals(0, factory.all().count { !it.isOpen })

            arbiter.close()
            assertEquals(3, factory.all().count { !it.isOpen }, "close() 必须关闭全部会话")
            arbiter.close() // 幂等，不得抛异常
            assertTrue(factory.all().all { it.closeCount.get() >= 1 })
        }

    @Test
    @DisplayName("SessionConfig 拒绝非法值（避免把'上限 0'这类配置带到生产）")
    fun configRejectsInvalidValues() {
        val bad: List<() -> Any> =
            listOf(
                { SessionConfig(maxConcurrent = 0) },
                { SessionConfig(idleTimeout = Duration.ZERO) },
                { SessionConfig(requestTimeout = Duration.ofSeconds(-1)) },
                { SessionConfig(confirmedTimeout = Duration.ZERO) },
            )
        bad.forEach { ctor ->
            try {
                ctor()
                throw AssertionError("期望 IllegalArgumentException，但构造成功")
            } catch (e: IllegalArgumentException) {
                // 期望路径
            }
        }
    }
}

/**
 * 计量工厂：把"真正在飞"的度量点放在**会话 rpc 内部**。
 *
 * ⚠️ 为什么必须这样度量有界并发（这是一个很容易写错的点）：
 *    如果在 `launch { ... }` 外面计数，量到的是"提交了多少个协程"，
 *    它恒等于提交数 —— 那么即使实现**完全没有并发上限**，断言也会红；
 *    反过来若只在外面限流，实现没有上限也会绿。
 *    两种错法都让断言失去意义。正确的度量点是"有多少个 RPC 正在占用设备"。
 */
private class MeteredFactory(
    private val latencyMillis: Long,
) : SessionFactory {
    val inFlight = AtomicInteger(0)
    val peakInFlight = AtomicInteger(0)
    val completed = AtomicInteger(0)

    override suspend fun open(device: com.oecm.southbound.model.DeviceRef): NetconfSession {
        val base = FakeSession(device, "sess-${device.opaqueId}", 0)
        return object : NetconfSession by base {
            override suspend fun rpc(request: Rpc): Reply {
                val now = inFlight.incrementAndGet()
                peakInFlight.accumulateAndGet(now, ::maxOf)
                try {
                    delay(latencyMillis)
                    return Reply(xml = "<ok/>", elapsedMillis = latencyMillis)
                } finally {
                    inFlight.decrementAndGet()
                    completed.incrementAndGet()
                }
            }
        }
    }
}

/**
 * 会合工厂：**两台设备**的每次 RPC 都必须等到"双方都已进入 RPC"才返回。
 *
 * ⚠️ 为什么两边都要装：如果只给一台装栅栏，另一台会直接跑完，
 *    前者永远等不到人 —— 那样的失败是测试自身构造错误，不是实现有问题。
 *
 * ⚠️ 超时必须记到 [error] 而不是就地抛：仲裁器会捕获 RPC 异常并丢弃会话，
 *    异常在那里被吞掉，测试反而会"绿"。把失败信号外置是这条对照组生效的前提。
 */
private class MeetupFactory(
    private val expected: Int,
    private val timeoutMillis: Long,
) : SessionFactory {
    val arrived = AtomicInteger(0)
    val error = AtomicReference<Throwable?>(null)

    override suspend fun open(device: com.oecm.southbound.model.DeviceRef): NetconfSession {
        val base = FakeSession(device, "sess-${device.opaqueId}", 0)
        return object : NetconfSession by base {
            override suspend fun rpc(request: Rpc): Reply {
                arrived.incrementAndGet()
                // 自旋等待另一方到达（挂起式，不占线程）
                val deadline = System.nanoTime() + timeoutMillis * 1_000_000
                while (arrived.get() < expected && System.nanoTime() < deadline) {
                    delay(2)
                }
                if (arrived.get() < expected) {
                    val e =
                        AssertionError(
                            "等待其它设备进入 RPC 超时（已到达 ${arrived.get()}/$expected）：不同设备没有并行",
                        )
                    error.compareAndSet(null, e)
                    throw e
                }
                return base.rpc(request)
            }
        }
    }
}
