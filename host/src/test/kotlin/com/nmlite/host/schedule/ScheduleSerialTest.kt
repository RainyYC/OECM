package com.nmlite.host.schedule

import com.nmlite.host.audit.Actor
import com.nmlite.host.audit.Subject
import com.nmlite.southbound.model.DeviceRef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * §6.4 单设备严格串行 —— task-5 交接里"零测试"的两块之一。
 *
 * 正确性依据（goal-V2.2.md §6.4 原文）：
 *   "**单设备串行**（严禁同轮并发操作同一 OXC——设备端会报
 *     '21001899 其他用户执行业务操作'）"
 * §7-1 再次强调："任何时刻不得对同一 OXC 并发下发。"
 *
 * ⚠️ 本文件要防的**恒真断言**：
 *   只断言"全部任务最终 SUCCESS"在串行实现与并发实现下**都会通过**
 *   （设备 Mock 若不检查并发，N 个任务并发跑完也都是 SUCCESS）。
 *   故断言必须落在**可观测量**上：
 *     1. 每个任务的实际执行区间 [start, end) 两两不重叠（区间重叠数 == 0）；
 *     2. 设备侧的"同时在飞"计数从未超过 1（Mock 按 §6.4 的真机语义：
 *        >1 即抛 21001899，实现若并发则任务必然失败）；
 *     3. 每个任务确实各自执行过（区间数 == N、全部 SUCCESS）
 *        —— 否则"一个都没跑"也会让断言 1、2 空过。
 */
class ScheduleSerialTest {

    private val actor = Actor(Subject.System("schedule-serial-test"))

    @Test
    @DisplayName("§6.4 同设备并发提交：N 个任务的执行区间两两不重叠，且设备侧从未观察到并发在飞")
    fun `同设备并发提交的任务必须严格串行执行`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = JobScheduler(scope, maxConcurrent = 8)
        try {
            val device = DeviceRef("oxc-serial")
            val oxc = FakeOxc()
            val n = 6

            // 一次性并发提交 N 个任务到**同一设备**（不是串行提交，故"队列"确实是实现必须提供的东西）
            val jobs = (1..n).map { i ->
                scheduler.submit(device, actor, "same-device-$i") { ctx ->
                    oxc.execute(ctx.jobId) { delay(60) }
                }
            }

            // 每个任务都要真的跑完（否则下面的断言会因"没跑"而空过）
            val results = jobs.map { withTimeout(10_000) { scheduler.await(it) } }
            results.forEachIndexed { idx, r ->
                assertTrue(r is JobResult.Success, "任务 ${idx + 1} 未成功：$r")
            }
            jobs.forEach { assertEquals(JobState.SUCCESS, it.state) }

            // ★ 核心断言 1：设备侧"同时在飞"计数从未超过 1
            assertEquals(1, oxc.maxInFlight(), "设备侧观察到过并发在飞 —— §6.4 单设备串行被违反")

            // ★ 核心断言 2：从未触发设备侧的错误码 21001899
            assertTrue(
                oxc.rejections().isEmpty(),
                "设备侧按 §6.4 拒绝过并发请求（21001899）：${oxc.rejections()}",
            )

            // ★ 核心断言 3：每个任务的实际执行区间两两不重叠
            val spans = oxc.spans()
            assertEquals(n, spans.size, "执行区间数应为 $n（每个任务各一段），实际 ${spans.size}")
            val overlaps = mutableListOf<String>()
            for (a in spans.indices) {
                for (b in a + 1 until spans.size) {
                    val x = spans[a]
                    val y = spans[b]
                    val disjoint = x.endNanos <= y.startNanos || y.endNanos <= x.startNanos
                    if (!disjoint) overlaps += "$x 与 $y 重叠"
                }
            }
            assertEquals(emptyList<String>(), overlaps, "存在重叠的执行区间：$overlaps")

            // ★ 顺序（本实现的文档化性质）：设备队列 FIFO，执行顺序 == 提交顺序
            assertEquals(
                (1..n).map { "job-$it" },
                spans.sortedBy { it.startNanos }.map { it.jobId },
                "同设备任务的执行顺序应等于提交顺序（§6.4 队列语义）",
            )

            println(
                "SERIAL-EVIDENCE n=$n maxInFlight=${oxc.maxInFlight()} " +
                    "spans=${spans.sortedBy { it.startNanos }.map { "${it.jobId}[${it.startNanos}..${it.endNanos}]" }}",
            )
        } finally {
            scheduler.shutdown()
            scope.cancel()
        }
    }
}

/** 一次设备操作的执行区间。 */
data class DeviceSpan(val jobId: String, val startNanos: Long, val endNanos: Long) {
    val durationNanos: Long get() = endNanos - startNanos
}

/**
 * 假 OXC —— 按 §6.4 的真机语义实现"禁止同轮并发操作同一台设备"：
 * 进入时在飞计数 >1 即抛出 21001899（不等价于真机全貌，但**错误方向一致**：
 * 实现若并发下发，这里必须失败，而不会因为 Mock 宽容而假通过）。
 */
class FakeOxc {
    private val inFlight = AtomicInteger(0)
    private val highWaterMark = AtomicInteger(0)
    private val recorded = ConcurrentLinkedQueue<DeviceSpan>()
    private val rejected = ConcurrentLinkedQueue<String>()

    fun maxInFlight(): Int = highWaterMark.get()

    fun spans(): List<DeviceSpan> = recorded.toList()

    fun rejections(): List<String> = rejected.toList()

    suspend fun execute(jobId: String, body: suspend () -> Unit) {
        val now = inFlight.incrementAndGet()
        highWaterMark.accumulateAndGet(now) { a, b -> maxOf(a, b) }
        if (now > 1) {
            inFlight.decrementAndGet()
            rejected += jobId
            throw IllegalStateException("21001899 其他用户执行业务操作（job=$jobId）")
        }
        val start = System.nanoTime()
        try {
            body()
        } finally {
            recorded += DeviceSpan(jobId, start, System.nanoTime())
            inFlight.decrementAndGet()
        }
    }
}
