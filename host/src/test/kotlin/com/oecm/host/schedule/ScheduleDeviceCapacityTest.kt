package com.oecm.host.schedule

import com.oecm.host.audit.Actor
import com.oecm.host.audit.Subject
import com.oecm.southbound.model.DeviceRef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * §6.4 的**容量旋钮** —— 每设备执行容量可配，默认 1（严格串行）。
 *
 * 背景（文档依据）：§11.3-C2 "**21001899 已知是【写】冲突；读侧未探明**"。
 * "读操作能否同轮并发"是未验证项。所以：
 *   - 把容量写死成 1 ⇒ 将来查明读侧可并发时要改结构；
 *   - 把容量默认放大 ⇒ 等于在没有证据时替设备侧拍板，放宽 §6.4。
 * 用户裁定取第三条路：**机制可配、默认 1**。本文件证明这个中间态不是空话：
 *   ① 默认容量 = 1 且行为与"每设备单执行者"逐条等价（区间两两不重叠 + 设备侧无并发在飞）
 *   ② 容量 = N > 1 时确实观察到 N 个在飞（机制真的可配，不是摆设），且不超过 N
 *   ③ 跨设备并行、跨设备上限（§9.6）不受容量旋钮影响
 *
 * ⚠️ ② 用的是 `FakeOxc(enforceSerial = false)`：它模拟的是**尚未探明的假设**
 *    （读侧容忍并发），只用来验证机制本身。**不得**据此声称设备允许并发。
 *    因此 ① 仍然用默认的"按 §6.4 拒绝并发"的假设备 —— 容量 1 的结论不依赖那个假设。
 */
class ScheduleDeviceCapacityTest {
    private val actor = Actor(Subject.System("schedule-capacity-test"))

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Test
    @DisplayName("默认容量 = 1：同设备执行区间两两不重叠、设备侧无并发在飞（§6.4 未被'可配'放宽）")
    fun `默认容量为 1 且严格串行`() =
        runBlocking {
            val scope = newScope()
            val scheduler = JobScheduler(scope, maxConcurrent = 8)
            try {
                // ★ 默认值本身是被钉住的：改大它必须让测试变红，而不是悄悄发生
                assertEquals(1, scheduler.deviceCapacity, "§6.4 的默认容量必须是 1")
                assertEquals(1, DeviceExecutionGate.DEFAULT_CAPACITY)

                val device = DeviceRef("oxc-cap-default")
                val oxc = FakeOxc(device.opaqueId) // enforceSerial = true：按 §6.4 拒绝并发
                val n = 5

                val jobs =
                    (1..n).map { i ->
                        scheduler.submit(device, actor, "cap1-$i") { ctx -> oxc.execute(ctx.jobId) { delay(30) } }
                    }
                jobs.forEachIndexed { idx, j ->
                    val r = withTimeout(10_000) { scheduler.await(j) }
                    assertTrue(r is JobResult.Success, "第 ${idx + 1} 个任务未成功：$r")
                }

                assertEquals(n, oxc.spans().size, "每个任务都应各留一段执行区间")
                assertEquals(emptyList<String>(), overlappingPairs(oxc.spans()), "容量 1 时区间不得重叠")
                assertEquals(1, oxc.maxInFlight(), "容量 1 时设备侧不得观察到并发在飞")
                assertTrue(oxc.rejections().isEmpty(), "容量 1 时不应触发 21001899：${oxc.rejections()}")
                assertEquals(
                    (1..n).map { "job-$it" },
                    oxc.spans().sortedBy { it.startNanos }.map { it.jobId },
                    "启动顺序仍必须等于提交顺序（容量旋钮不得改变队列语义）",
                )
                println("CAPACITY-1-EVIDENCE peak=${oxc.maxInFlight()} spans=${oxc.spans().size}")
            } finally {
                scheduler.shutdown()
                scope.cancel()
            }
        }

    @Test
    @DisplayName("容量 = N > 1：确实观察到同设备并发（在飞峰值 = N），证明容量可配不是摆设")
    fun `容量大于 1 时确实并发且不超过容量`() =
        runBlocking {
            val scope = newScope()
            val capacity = 3
            val scheduler = JobScheduler(scope, maxConcurrent = 8, deviceCapacity = capacity)
            try {
                assertEquals(capacity, scheduler.deviceCapacity)
                val device = DeviceRef("oxc-cap-$capacity")
                // ⚠️ 见文件头：enforceSerial=false 模拟的是"读侧容忍并发"这一**未探明假设**
                val oxc = FakeOxc(device.opaqueId, enforceSerial = false)
                val inFlight = AtomicInteger(0)
                val peak = AtomicInteger(0)
                val n = 6

                val jobs =
                    (1..n).map { i ->
                        scheduler.submit(device, actor, "capN-$i") { ctx ->
                            oxc.execute(ctx.jobId) {
                                val now = inFlight.incrementAndGet()
                                peak.accumulateAndGet(now) { a, b -> maxOf(a, b) }
                                try {
                                    // ★ 会合点：容量为 3 ⇒ 必须有 3 个任务同时在飞，否则超时失败。
                                    //   "并发"是被构造出来的，不是靠 sleep 撞运气撞出来的。
                                    awaitInFlight(inFlight, target = capacity)
                                    delay(40)
                                } finally {
                                    inFlight.decrementAndGet()
                                }
                            }
                        }
                    }
                jobs.forEachIndexed { idx, j ->
                    val r = withTimeout(10_000) { scheduler.await(j) }
                    assertTrue(r is JobResult.Success, "第 ${idx + 1} 个任务未成功：$r（容量未生效？）")
                }

                // ★ 核心断言 A：并发**真的发生了**（否则"容量可配"是空摆设）
                assertEquals(
                    capacity,
                    peak.get(),
                    "容量=$capacity 时在飞峰值应为 $capacity，实际 ${peak.get()}（容量没生效，或实现仍是串行）",
                )
                // ★ 核心断言 B：并发**不超过容量**（容量是上限，不是建议）
                assertTrue(peak.get() <= capacity, "在飞峰值 ${peak.get()} 超过容量 $capacity")
                // ★ 核心断言 C：区间层面也看得到重叠（不是"计数错了"）
                val overlaps = overlappingPairs(oxc.spans())
                assertTrue(overlaps.isNotEmpty(), "容量>1 时执行区间应当出现重叠，实际全不重叠")
                assertEquals(n, oxc.spans().size, "并发不应当丢任务：每个任务各留一段区间")
                println("CAPACITY-N-EVIDENCE capacity=$capacity peak=${peak.get()} overlaps=${overlaps.size}")
            } finally {
                scheduler.shutdown()
                scope.cancel()
            }
        }

    @Test
    @DisplayName("容量旋钮不得干扰 §9.6：跨设备并行仍在，且跨设备在飞仍受 maxConcurrent 约束")
    fun `容量大于 1 时跨设备上限仍然生效`() =
        runBlocking {
            val scope = newScope()
            val scheduler = JobScheduler(scope, maxConcurrent = 2, deviceCapacity = 3)
            try {
                val devices = (1..4).map { DeviceRef("oxc-cap-xdev-$it") }
                val oxcs = devices.associateWith { FakeOxc(it.opaqueId, enforceSerial = false) }
                val shared = AtomicInteger(0)
                val peak = AtomicInteger(0)

                val jobs =
                    devices.map { d ->
                        scheduler.submit(d, actor, "cap-xdev-${d.opaqueId}") { ctx ->
                            oxcs.getValue(d).execute(ctx.jobId) {
                                val now = shared.incrementAndGet()
                                peak.accumulateAndGet(now) { a, b -> maxOf(a, b) }
                                try {
                                    // maxConcurrent = 2 ⇒ 跨设备最多 2 个在飞（设备容量 3 不许绕过它）
                                    awaitInFlight(shared, target = 2)
                                    delay(120)
                                } finally {
                                    shared.decrementAndGet()
                                }
                            }
                        }
                    }
                jobs.forEachIndexed { idx, j ->
                    val r = withTimeout(15_000) { scheduler.await(j) }
                    assertTrue(r is JobResult.Success, "第 ${idx + 1} 个设备任务未成功：$r")
                }
                assertEquals(2, peak.get(), "跨设备在飞峰值应为 maxConcurrent=2，实际 ${peak.get()}")
                assertTrue(peak.get() <= 2, "跨设备在飞峰值 ${peak.get()} 超过 maxConcurrent=2（容量旋钮绕过了 §9.6？）")
                // 每台设备各自只有 1 个任务，故设备内在飞峰值为 1
                oxcs.values.forEach { assertEquals(1, it.maxInFlight()) }
                println("CAPACITY-XDEV-EVIDENCE peak=$peak devices=${devices.size}")
            } finally {
                scheduler.shutdown()
                scope.cancel()
            }
        }

    @Test
    @DisplayName("容量非法值在构造期被拒（fail-fast，而不是等到'任务永远不执行'才暴露）")
    fun `容量非法值被拒绝`() {
        val scope = newScope()
        try {
            for (bad in listOf(0, -1)) {
                val e = runCatching { JobScheduler(scope, maxConcurrent = 4, deviceCapacity = bad) }.exceptionOrNull()
                assertNotNull(e, "deviceCapacity=$bad 应在构造期被拒绝")
                assertTrue(e is IllegalArgumentException, "应为 IllegalArgumentException，实际 $e")
            }
            // 闸门自身的校验（0 许可 = 该设备永远无法执行任何任务）
            assertNotNull(runCatching { DeviceExecutionGate(0) }.exceptionOrNull())
            assertEquals(1, DeviceExecutionGate(1).capacity)
        } finally {
            scope.cancel()
        }
    }
}
