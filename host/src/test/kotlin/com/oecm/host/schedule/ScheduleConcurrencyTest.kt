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
 * §6.4 的第二半："单设备串行"与"有界并发"是**两个正交约束**，
 * 且必须有一条**对照断言**证明"跨设备确实并行"。
 *
 * ⚠️ 为什么对照断言不可省：
 *   一个"所有任务一律串行"的错误实现（比如全局一把大锁 / 单协程跑全部设备），
 *   会让 [ScheduleSerialTest] 的"区间两两不重叠"断言**照样通过**。
 *   串行断言单独存在时是可被"全都串行"的实现满足的 —— 故必须有一条断言
 *   要求跨设备重叠真的发生；两条断言合起来才把"单设备串行、跨设备并行"夹住。
 */
class ScheduleConcurrencyTest {

    private val actor = Actor(Subject.System("schedule-concurrency-test"))

    @Test
    @DisplayName("重叠检测器自检：喂它一对确实重叠的区间必须报重叠，否则串行断言是恒真的")
    fun `_detector_self_test 重叠检测器不能恒返回空`() {
        val a = DeviceSpan("oxc-A", "job-1", 0, 100)
        val b = DeviceSpan("oxc-B", "job-2", 50, 150) // 与 a 重叠 [50,100)
        val c = DeviceSpan("oxc-C", "job-3", 100, 200) // 与 a 恰好相接（不相交）
        assertEquals(1, overlappingPairs(listOf(a, b)).size, "重叠区间必须被检出")
        assertEquals(emptyList<String>(), overlappingPairs(listOf(a, c)), "仅相接（end==start）不算重叠")
        assertEquals(emptyList<String>(), overlappingPairs(listOf(a)), "单元素集合无重叠对")
        assertEquals(3, overlappingPairs(listOf(a, b, DeviceSpan("d", "job-4", 60, 80))).size)
    }

    @Test
    @DisplayName("§6.4 对照断言：不同设备的任务必须真的同时在执行（实测区间重叠）")
    fun `跨设备任务必须真正并行执行`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = JobScheduler(scope, maxConcurrent = 4)
        try {
            val devA = DeviceRef("oxc-A")
            val devB = DeviceRef("oxc-B")
            val oxcA = FakeOxc("oxc-A")
            val oxcB = FakeOxc("oxc-B")

            // 「同时在飞」由会合点**构造**出来：双方都在飞才会一起通过，
            // 否则先到的那个会（有界）超时并以普通异常失败。
            val bothInFlight = AtomicInteger(0)

            fun crossDeviceTask(oxc: FakeOxc): suspend (TaskContext) -> Unit = { ctx ->
                oxc.execute(ctx.jobId) {
                    bothInFlight.incrementAndGet() // 本任务"正在执行"
                    try {
                        awaitInFlight(bothInFlight, target = 2) // 等另一个设备的任务也进来
                        delay(40)
                    } finally {
                        bothInFlight.decrementAndGet()
                    }
                }
            }

            val jobA = scheduler.submit(devA, actor, "cross-A", crossDeviceTask(oxcA))
            val jobB = scheduler.submit(devB, actor, "cross-B", crossDeviceTask(oxcB))

            val rA = withTimeout(10_000) { scheduler.await(jobA) }
            val rB = withTimeout(10_000) { scheduler.await(jobB) }
            assertTrue(rA is JobResult.Success, "设备 A 的任务未成功：$rA")
            assertTrue(rB is JobResult.Success, "设备 B 的任务未成功：$rB")

            // ★ 核心断言：两个不同设备的执行区间实测重叠（不是"看起来都快"）
            val spansA = oxcA.spans()
            val spansB = oxcB.spans()
            assertEquals(1, spansA.size)
            assertEquals(1, spansB.size)
            val overlaps = overlappingPairs(spansA + spansB)
            assertEquals(1, overlaps.size, "跨设备未观察到执行区间重叠：$overlaps（实现把不同设备也串起来了）")

            // 且各自设备内部仍只有 1 个在飞（并行是"跨设备"的，不是"破戒"的）
            assertEquals(1, oxcA.maxInFlight())
            assertEquals(1, oxcB.maxInFlight())

            // 对照：会合点被用过即说明双方确实同时在飞
            println("CROSS-DEVICE-EVIDENCE overlap=$overlaps spans=${spansA + spansB}")
        } finally {
            scheduler.shutdown()
            scope.cancel()
        }
    }

    @Test
    @DisplayName("§9.6 有界并发：maxConcurrent 是跨设备的上限，且不超过即不排队、超过必须排队")
    fun `跨设备并发上限生效且不误伤`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = JobScheduler(scope, maxConcurrent = 2)
        try {
            val devices = (1..4).map { DeviceRef("oxc-limit-$it") }
            val oxcs = devices.associateWith { FakeOxc(it.opaqueId) }
            val sharedInFlight = AtomicInteger(0)
            val peak = AtomicInteger(0)

            fun body(oxc: FakeOxc): suspend (TaskContext) -> Unit = { ctx ->
                oxc.execute(ctx.jobId) {
                    val now = sharedInFlight.incrementAndGet()
                    peak.accumulateAndGet(now) { a, b -> maxOf(a, b) }
                    try {
                        // 与"上限恰好 2"一致：任意两个任务都必须能同时在飞。
                        // 若实现把上限硬编码成 1 / 退化成全局串行 → 这里超时失败（不是靠 sleep 撞运气）。
                        awaitInFlight(sharedInFlight, target = 2)
                        delay(120)
                    } finally {
                        sharedInFlight.decrementAndGet()
                    }
                }
            }

            val jobs = devices.map { d -> scheduler.submit(d, actor, "limit-${d.opaqueId}") { body(oxcs.getValue(d))(it) } }
            jobs.forEach { withTimeout(15_000) { scheduler.await(it) } }
            jobs.forEach { assertTrue(it.state == JobState.SUCCESS, "任务未成功：${it.state} ${it.error}") }

            // ★ 上限被遵守：跨设备的在飞峰值不得超过 maxConcurrent
            assertTrue(
                peak.get() <= 2,
                "跨设备在飞峰值 ${peak.get()} 超过 maxConcurrent=2 —— §9.6 有界并发未生效",
            )
            // ★ 上限是"有界"而不是"恰好 1"：4 个任务 / 上限 2 必须真的用到 2
            //   （否则把 maxConcurrent 硬编码成 1 的错误实现也会绿）
            assertEquals(2, peak.get(), "并发上限为 2 却从未有 2 个任务同时在飞（实现是否退化成了全局串行？）")
            println("BOUNDED-CONCURRENCY-EVIDENCE peak=${peak.get()} maxConcurrent=2")
        } finally {
            scheduler.shutdown()
            scope.cancel()
        }
    }

    @Test
    @DisplayName("maxConcurrent <= 0 必须被拒（否则'不限并发'会成为默认）")
    fun `非法并发上限被拒绝`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            for (bad in listOf(0, -1)) {
                val e = kotlin.runCatching { JobScheduler(scope, maxConcurrent = bad) }.exceptionOrNull()
                assertNotNull(e, "maxConcurrent=$bad 应被拒绝")
                assertTrue(e is IllegalArgumentException, "应为 IllegalArgumentException，实际 $e")
            }
            // 边界：1 是合法的（串行上限，不是"不限"）
            JobScheduler(scope, maxConcurrent = 1)
        } finally {
            scope.cancel()
        }
    }

    @Test
    @DisplayName("★★ 关闭之后不能再提交（computeIfAbsent 会新建队列 ⇒ 已关闭的调度器复活）")
    fun `关闭后提交被拒`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val scheduler = JobScheduler(scope, maxConcurrent = 2)
            kotlinx.coroutines.runBlocking { scheduler.shutdown() }
            val e = kotlin.runCatching {
                scheduler.submit(com.oecm.southbound.model.DeviceRef("dev-after-close"), actor) { }
            }.exceptionOrNull()
            assertNotNull(e, "关闭后提交必须失败，而不是静默新建一个队列让任务照跑")
            assertTrue(
                e is IllegalStateException,
                "应为 IllegalStateException（调用方用错生命周期），实际 $e",
            )
            // ★ 反向对照：关闭前提交是正常的（本用例不能把正常路径一起堵了）
            val fresh = JobScheduler(scope, maxConcurrent = 2)
            val job = fresh.submit(com.oecm.southbound.model.DeviceRef("dev-open"), actor) { }
            assertNotNull(job.id)
            kotlinx.coroutines.runBlocking { fresh.shutdown() }
        } finally {
            scope.cancel()
        }
    }
}

/**
 * 提交与关闭**并发**（2026-11-03 审计发现）。
 *
 * 上一轮只覆盖了"完全关闭之后提交"；这里覆盖"提交正在路上，关停同时发生"——
 * 那个窗口里 `computeIfAbsent` 会新建队列，任务在已关闭的调度器上照跑。
 *
 * 判据用**契约**而不是"任务有没有跑"：
 *   · 提交要么被拒，要么被受理；
 *   · 被受理的任务在 `shutdown()` 返回时**必须已到终态**（这是 shutdown 的承诺：
 *     返回即"没有任务还挂在 PENDING"）；
 *   · `shutdown()` 之后队列表必须为空、新的提交必须被拒（不得复活新队列）。
 */
class SchedulerSubmitShutdownRaceTest {

    @Test
    @DisplayName("★★ 提交与关停并发：受理的任务必须全部到终态，且关闭后不得复活队列")
    fun `并发关停不得留下未完成的任务`() {
        val problems = java.util.concurrent.ConcurrentLinkedQueue<String>()
        repeat(20) { round ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val scheduler = JobScheduler(scope, maxConcurrent = 4)
                val gate = java.util.concurrent.CountDownLatch(1)
                val accepted = java.util.concurrent.ConcurrentLinkedQueue<com.oecm.host.schedule.Job>()

                val producer = Thread {
                    gate.await()
                    repeat(20) {
                        runCatching {
                            scheduler.submit(
                                com.oecm.southbound.model.DeviceRef("race-$round-$it"),
                                Actor(Subject.System("race")),
                            ) { }
                        }.onSuccess { accepted.add(it) }
                    }
                }
                producer.start()
                gate.countDown()
                kotlinx.coroutines.runBlocking { scheduler.shutdown() }
                producer.join(10_000)

                // ① 被受理的任务：shutdown 返回时必须已到终态
                accepted.forEach { job ->
                    if (!job.completion.isCompleted) {
                        problems.add("round $round：已受理的任务 ${job.id} 在 shutdown 返回后仍未到终态")
                    }
                }
                // ② 队列表必须为空（不复活）
                if (scheduler.pendingCount() != 0) {
                    problems.add("round $round：shutdown 后 pendingCount=${scheduler.pendingCount()}（应为 0）")
                }
                // ③ 关闭后再提交必须被拒
                val afterClose = runCatching {
                    scheduler.submit(
                        com.oecm.southbound.model.DeviceRef("after-$round"),
                        Actor(Subject.System("race")),
                    ) { }
                }.exceptionOrNull()
                if (afterClose == null) problems.add("round $round：关闭后提交未被拒")
            } finally {
                scope.cancel()
            }
        }
        assertTrue(problems.isEmpty(), "并发关停窗口里出现了不该发生的事：" + problems.take(5))
    }
}

/**
 * **确定性**钉子：dispatcher 还没开始运行就被关停（2026-11 CI 间歇失败的真因）。
 *
 * 为什么需要它：`SchedulerSubmitShutdownRaceTest` 是概率型的 —— 它要等"某轮恰好赶上
 * dispatcher 尚未被线程池执行"这个窗口，CI 上偶发、本地几乎跑不出来（我本地 5 次里 1 次）。
 *
 * 做法：用一个"**手动泵**"调度器 —— 提交进来的 Runnable 只在测试说 `pump()` 时才执行。
 *   1. submit 之后**不泵** ⇒ dispatcher 的协程体一行都没跑；
 *   2. 另起线程调 shutdown（它会卡在 `queueJob.join()`）；
 *   3. 在 shutdown 进行中**泵一次** ⇒ 协程此时才被调度，而它已经被 cancel，
 *      于是**在进入协程体之前**就抛出取消异常 ⇒ 体内的 `finally` 一次都不执行；
 *   4. shutdown 返回后断言：任务已交付终态。
 *
 * ⚠️ 这正是生产里那条缝：`launch` 只负责"提交"，线程池可能晚一点才跑到它。
 * ⚠️ 若 `close()` 退回"只靠 dispatcher 的 finally 排空"，这条会**稳定红**（不是偶发）。
 * ⚠️ 上一版我用了"只收不发"的调度器 ⇒ `join()` 永远等不到（把"延迟"变成了"永不"），
 *    所以必须**泵**，不能不泵。
 */
class SchedulerShutdownBeforeDispatchTest {

    /** 手动泵：`dispatch` 只排队，`pump()` 时才真正执行（可反复调用）。 */
    private class ManualPumpDispatcher : kotlinx.coroutines.CoroutineDispatcher() {
        private val queued = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
            queued.add(block)
        }

        fun pump(): Int {
            var n = 0
            while (true) {
                val r = queued.poll() ?: return n
                r.run()
                n++
            }
        }
    }

    @Test
    @DisplayName("★★ dispatcher 尚未开始就被关停：已受理任务仍必须拿到终态（不得永久挂起）")
    fun `关停时未开始的派发器也不得漏交付`() = kotlinx.coroutines.runBlocking {
        val pump = ManualPumpDispatcher()
        val scope = CoroutineScope(SupervisorJob() + pump)
        val scheduler = JobScheduler(scope, maxConcurrent = 4)

        val job = scheduler.submit(
            com.oecm.southbound.model.DeviceRef("never-dispatched"),
            Actor(Subject.System("test")),
        ) { }

        assertTrue(
            !job.completion.isCompleted,
            "前置不成立：尚未泵过，任务本就不该已完成",
        )

        // shutdown 放到别的线程：它会停在 queueJob.join()，等我们把那次 launch 泵出来。
        val shutdownDone = java.util.concurrent.CountDownLatch(1)
        val shutdownError = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val t = Thread {
            try {
                kotlinx.coroutines.runBlocking { scheduler.shutdown() }
            } catch (e: Throwable) {
                shutdownError.set(e)
            } finally {
                shutdownDone.countDown()
            }
        }
        t.isDaemon = true
        t.start()

        // 在 shutdown 进行中泵：此刻协程已被 cancel ⇒ 它会在**进入协程体之前**结束，
        // 体内的 finally 不会运行（这就是那条缝）。
        val pumpDeadline = System.currentTimeMillis() + 5_000
        var pumped = 0
        while (!shutdownDone.await(20, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            pumped += pump.pump()
            if (System.currentTimeMillis() > pumpDeadline) break
        }
        pumped += pump.pump()

        assertTrue(shutdownDone.await(5, java.util.concurrent.TimeUnit.SECONDS), "shutdown 必须能返回（不得挂死）")
        shutdownError.get()?.let { throw AssertionError("shutdown 抛了异常：$it", it) }

        assertTrue(
            job.completion.isCompleted,
            "★ 关停返回后必须已交付终态（泵了 $pumped 个 Runnable 之后仍未完成）",
        )
    }
}
