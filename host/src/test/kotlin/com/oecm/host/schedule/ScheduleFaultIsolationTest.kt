package com.oecm.host.schedule

import com.oecm.host.audit.Actor
import com.oecm.host.audit.AuditResult
import com.oecm.host.audit.InMemoryAuditLog
import com.oecm.host.audit.Subject
import com.oecm.southbound.model.DeviceRef
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * 调度的**失败与收尾**语义 —— §9.6 单设备失败降级 + §6.3 任务回收。
 *
 * ⚠️ 本文件的每一条都来自"可观测的坏结果"，不是抄一遍实现的行为：
 *    - 失败必须被**限制在单个任务 / 单台设备**内（§9.6"一台设备不可达不得影响
 *      其他设备的检查/纳管"）。若一次失败把整条设备队列带走，后果不是"少了一个结果"，
 *      而是"这台设备从此再也不能被调度，且调用方只是**永远不返回**"——
 *      没有异常、没有日志，比失败难排查得多。
 *    - 关闭（§6.3 插件卸载回收）必须交付**终态**，而不是留下挂起的等待方。
 *
 * ⚠️ 断言全部落在可观测状态与交付结果上：
 *    "任务最终是 SUCCESS/FAILED/CANCELLED" + "后续任务仍然真的被执行"。
 *    只断言"第一个任务失败了"是无法区分的——队列死掉时它同样满足。
 */
class ScheduleFaultIsolationTest {
    private val actor = Actor(Subject.System("schedule-fault-isolation-test"))

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Test
    @DisplayName("任务体内的 withTimeout 超时只让该任务 FAILED，设备队列必须继续服务下一个任务")
    fun `任务体内部超时不得杀死设备队列`() =
        runBlocking {
            val scope = newScope()
            val scheduler = JobScheduler(scope, maxConcurrent = 4)
            try {
                val device = DeviceRef("oxc-timeout")
                val oxc = FakeOxc(device.opaqueId)

                // job-1：任务体内部用 withTimeout 模拟一次 RPC 超时。
                // 这抛的是 TimeoutCancellationException —— 它**是** CancellationException，
                // 但语义是"这一个任务失败"，不是"调度器被关掉"（见 JobScheduler 的 catch 分支）。
                val j1 =
                    scheduler.submit(device, actor, "rpc-timeout") { ctx ->
                        oxc.execute(ctx.jobId) { withTimeout(50) { delay(5_000) } }
                    }

                // ★ 回归断言（本文件存在的首要理由）：
                //   同设备的**下一个**任务必须照常执行。
                //   若实现把任务体抛出的 CancellationException 一律重新抛出，
                //   该设备的 worker 协程随之结束 → j2 永远不会被交付（state 停在 PENDING），
                //   下面的 withTimeoutOrNull 返回 null → 测试失败，且消息直指"队列已死"。
                //   ⚠️ 刻意用 withTimeoutOrNull 而不是让 withTimeout 抛出超时异常：
                //      "拿不到结果"正是缺陷在真实调用方那里的形态，应该由断言自己说出来。
                val j2 =
                    scheduler.submit(device, actor, "after-timeout") { ctx ->
                        oxc.execute(ctx.jobId) { delay(20) }
                    }
                val r2 = withTimeoutOrNull(5_000) { scheduler.await(j2) }
                assertTrue(
                    r2 is JobResult.Success,
                    "任务体超时后设备队列已死亡：j2 未被执行（交付 $r2，state=${j2.state}，error=${j2.error}）",
                )
                assertEquals(JobState.SUCCESS, j2.state)

                val r1 = withTimeout(5_000) { scheduler.await(j1) }
                assertEquals(JobState.FAILED, j1.state, "任务体内的超时应记为 FAILED（队列仍在服务），实际交付 $r1")

                // 首个任务确实下发作过，且设备侧从未见过同轮并发
                assertEquals(1, oxc.maxInFlight(), "设备侧观察到并发在飞")
                assertTrue(oxc.rejections().isEmpty(), "设备侧拒绝过并发请求：${oxc.rejections()}")
                println("RFC-TIMEOUT-EVIDENCE j1=$r1 j2=$r2 maxInFlight=${oxc.maxInFlight()}")
            } finally {
                scheduler.shutdown()
                scope.cancel()
            }
        }

    @Test
    @DisplayName("§9.6 故障隔离：一台设备的任务异常不得影响其它设备，也不得毒化自己的队列")
    fun `单设备异常不影响其它设备且队列可继续`() =
        runBlocking {
            val scope = newScope()
            val scheduler = JobScheduler(scope, maxConcurrent = 4)
            try {
                val bad = DeviceRef("oxc-unreachable")
                val good = DeviceRef("oxc-healthy")

                val failing =
                    scheduler.submit(bad, actor, "unreachable") {
                        throw IllegalStateException("设备不可达（模拟）")
                    }
                val healthy =
                    (1..3).map { i ->
                        scheduler.submit(good, actor, "healthy-$i") { delay(10) }
                    }

                val rf = withTimeout(5_000) { scheduler.await(failing) }
                assertTrue(rf is JobResult.Failed, "抛异常的任务应交付 Failed，实际 $rf")

                // ★ 其它设备不受影响（并发上限 4 ≥ 4 个任务，本用例不涉及排队）
                healthy.forEachIndexed { idx, j ->
                    val r = withTimeout(5_000) { scheduler.await(j) }
                    assertTrue(r is JobResult.Success, "设备 $good 的第 ${idx + 1} 个任务被别的设备拖垮了：$r")
                }

                // ★ 自己的队列也没被毒化：同一台设备的下一个任务照常执行。
                //   （异常若冒泡到 scope.launch，SupervisorJob 只保住兄弟协程，
                //     但**本设备的队列**照样会死 —— 故必须单独断言。）
                val after = scheduler.submit(bad, actor, "after-failure") { }
                val ra = withTimeout(5_000) { scheduler.await(after) }
                assertTrue(ra is JobResult.Success, "失败任务之后，同一设备的队列已不可用：$ra")
                println("FAULT-ISOLATION-EVIDENCE failing=$rf healthy=${healthy.map { it.state }} after=$ra")
            } finally {
                scheduler.shutdown()
                scope.cancel()
            }
        }

    @Test
    @DisplayName("§6.3 回收：shutdown 后排队中的任务必须被交付 CANCELLED，而不是让 await 永久挂起")
    fun `shutdown 必须交付排队任务的终态`() =
        runBlocking {
            val scope = newScope()
            val scheduler = JobScheduler(scope, maxConcurrent = 4)
            try {
                val device = DeviceRef("oxc-shutdown")
                val gate = CompletableDeferred<Unit>()

                // 用闸门把设备串行窗口占住，保证 j2/j3 确实停在 PENDING
                val j1 = scheduler.submit(device, actor, "holding") { gate.await() }
                awaitState(j1, JobState.RUNNING, 5_000)
                val j2 = scheduler.submit(device, actor, "queued-1") { }
                val j3 = scheduler.submit(device, actor, "queued-2") { }
                assertEquals(JobState.PENDING, j2.state, "j2 本应还在排队")
                assertEquals(JobState.PENDING, j3.state, "j3 本应还在排队")

                scheduler.shutdown()

                // ★★ 判据（t68 澄清过语义）：`shutdown()` 的契约是"**返回时所有任务都已到终态**"
                //    （见 JobScheduler.shutdown 的 KDoc）⇒ 它一回来就该**立刻**看得到结果，
                //    不需要"等"。
                //    ⚠️ 这里原来写的是**三个各自的 `withTimeout(3_000)`** —— 它读起来像"每个 await 有 3 秒预算"
                //      （合计最多 9 秒），而真实契约里 3 秒是**环境容忍度**，不是判据。
                //      实测（50 次）：`shutdown()` 返回时三者**均已终态且 `completion` 已完成**，
                //      三个 await 合计 **≤6ms** ⇒ 3 秒有约 500 倍余量；也正因为"已完成的 Deferred
                //      上 await 不可能超时"，那次偶发（超时）**不能**用"预算偏紧"解释 —— 它意味着
                //      "某次交付没落地"（同族缺陷已由 `ScheduleAuditFailureDeliveryTest` 确定性钉住）。
                listOf("j1（执行中）" to j1, "j2（排队）" to j2, "j3（排队）" to j3).forEach { (name, job) ->
                    assertEquals(JobState.CANCELLED, job.state, "$name 在 shutdown 返回后不是 CANCELLED")
                    assertTrue(job.completion.isCompleted, "$name 的结果通道没有被交付（静默挂起）")
                }
                // ★ 再用**一个**边界兜住"不许挂"：三个 await **并发**等、**单一边界**。
                //   等价性（t68 的明确回答）：并发 + 单一边界比"三个各自 3 秒"**更严**
                //   （总量 3 秒 vs 最多 9 秒）⇒ **最强的那条没有被放宽**，反而收紧了。
                val delivered =
                    withTimeout(3_000) {
                        coroutineScope { listOf(j1, j2, j3).map { async { scheduler.await(it) } }.awaitAll() }
                    }
                delivered.forEachIndexed { i, r ->
                    assertTrue(r is JobResult.Cancelled, "第 ${i + 1} 个任务交付的不是 CANCELLED：$r")
                }
                listOf(j1, j2, j3).forEach {
                    assertTrue(it.state.isTerminal, "${it.id} 关闭后仍停在非终态 ${it.state}")
                }
                assertEquals(0, scheduler.pendingCount(), "关闭后不应再有排队/执行中的任务")
                println(
                    "SHUTDOWN-EVIDENCE j1=${j1.state} j2=${j2.state} j3=${j3.state} pending=${scheduler.pendingCount()}",
                )
            } finally {
                scope.cancel()
            }
        }

    /**
     * 【t53 确定性回归用例】——针对**第三种**回收交错（t2 修了两种，没人证明只有两种）。
     *
     * ⚠️ 它治的是什么（t53 实测抓到的原话）：
     *    `for (item in channel)` 的**迭代器**在等待下一个元素时，`trySend` 会把元素**直接交给
     *    迭代器的内部槽**（此时它已不在 channel 里）；若在此之前队列被取消，
     *    该续体被取消 ⇒ **那个元素既不在 channel、也不在 `dispatching`** ⇒
     *    派发器 `finally` 的两条兜底路径**都看不到它** ⇒ 任务永远停在 PENDING、
     *    调用方的 `await` **永不返回**（§6.3 要防的正是这种静默挂起）。
     *
     * ⚠️ 为什么它是确定性的（不靠多跑几轮、不轮询、不 sleep）：
     *    这里把调度器跑在 **runBlocking 的单线程事件循环**上 —— 于是
     *    "提交一个任务" 之后**不交棒**直接 `shutdown()`，那个交错是**必然发生**的：
     *    派发器的续体还没机会运行就被取消了。多核机器上要靠抢占才撞得出来的事，
     *    在单线程下是**顺序确定**的。
     */
    @Test
    @DisplayName("§6.3 回收：已发出但尚未被派发器认领的任务，shutdown 也必须交付 CANCELLED")
    fun `shutdown 必须交付尚未被认领的任务`() =
        runBlocking {
            // ★ 单线程：用 runBlocking 自己的事件循环（不是 Dispatchers.Default）。
            //   ⚠️ 但要挂一个**子** Job：直接 `CoroutineScope(coroutineContext)` 的话，
            //      收尾的 `scope.cancel()` 会把 runBlocking 自己取消掉（实测踩过）。
            // ⚠️ 必须写全 `kotlinx.coroutines.Job`：本包自己的 `Job` 会把它遮蔽掉（编译器实测报错）
            val queueJobParent = SupervisorJob(coroutineContext[kotlinx.coroutines.Job])
            val scope = CoroutineScope(coroutineContext + queueJobParent)
            val scheduler = JobScheduler(scope, maxConcurrent = 4)
            try {
                val device = DeviceRef("oxc-unclaimed")
                val entered = CompletableDeferred<Unit>()
                val hold = CompletableDeferred<Unit>()

                val j1 =
                    scheduler.submit(device, actor, "holding") {
                        entered.complete(Unit)
                        hold.await()
                    }
                entered.await() // 任务体真的开始跑了（单线程 ⇒ 此刻 j1 必为 RUNNING）
                assertEquals(JobState.RUNNING, j1.state, "前置条件：j1 应已占用设备窗口")

                // ★★ 关键一步：提交之后**不交棒**。此刻派发器正挂在"取下一个元素"上，
                //    而这一条已经被交到它手里（旧实现：落在迭代器内部槽里）。
                val j2 = scheduler.submit(device, actor, "sent-but-unclaimed") { }

                scheduler.shutdown()

                // 不变量：**任何被提交过的任务都必须有终态**（这才是 §6.3 的判据）。
                assertTrue(
                    j2.state.isTerminal,
                    "shutdown 返回后 j2 仍停在 ${j2.state}：说明它既没被派发器认领、也没被兜底收尾",
                )
                val r2 = withTimeoutOrNull(2_000) { scheduler.await(j2) }
                assertTrue(r2 is JobResult.Cancelled, "j2 未被交付终态：$r2（state=${j2.state}）")
                println("UNCLAIMED-EVIDENCE j1=${j1.state} j2=${j2.state} r2=$r2")
            } finally {
                queueJobParent.cancel()
            }
        }

    @Test
    @DisplayName("排队中取消：任务不得执行，也不得占用设备的串行窗口")
    fun `排队中取消的任务不得被执行`() =
        runBlocking {
            val scope = newScope()
            val scheduler = JobScheduler(scope, maxConcurrent = 4)
            try {
                val device = DeviceRef("oxc-cancel-pending")
                val oxc = FakeOxc(device.opaqueId)
                val gate = CompletableDeferred<Unit>()

                val j1 = scheduler.submit(device, actor, "holding") { ctx -> oxc.execute(ctx.jobId) { gate.await() } }
                awaitState(j1, JobState.RUNNING, 5_000)

                val j2 = scheduler.submit(device, actor, "to-cancel") { ctx -> oxc.execute(ctx.jobId) { delay(5) } }
                assertEquals(JobState.PENDING, j2.state)

                assertTrue(j2.cancel(), "排队中的任务应当可以被取消")
                gate.complete(Unit) // 放行 j1，队列推进到 j2

                assertTrue(withTimeout(5_000) { scheduler.await(j1) } is JobResult.Success)
                assertTrue(withTimeout(5_000) { scheduler.await(j2) } is JobResult.Cancelled, "被取消的排队任务应交付 Cancelled")
                assertEquals(JobState.CANCELLED, j2.state)

                // ★ 关键区分："没执行"与"执行到一半被停"不同：
                //   设备侧根本不应当看到 j2 的这一次下发（否则它已经占用了一次串行窗口）。
                assertEquals(listOf(j1.id), oxc.spans().map { it.jobId }, "被取消的排队任务仍然下发到了设备")
                assertEquals(1, oxc.maxInFlight())
                println("CANCEL-PENDING-EVIDENCE spans=${oxc.spans().map { it.jobId }} j2=${j2.state}")
            } finally {
                scheduler.shutdown()
                scope.cancel()
            }
        }

    @Test
    @DisplayName("状态机：非法迁移被拒绝且状态不变（终态不可再迁移）")
    fun `状态机拒绝非法迁移`() =
        runBlocking {
            val scope = newScope()
            val scheduler = JobScheduler(scope, maxConcurrent = 4)
            try {
                val device = DeviceRef("oxc-state-machine")
                val gate = CompletableDeferred<Unit>()
                val running = scheduler.submit(device, actor, "holding") { gate.await() }
                awaitState(running, JobState.RUNNING, 5_000)
                val pending = scheduler.submit(device, actor, "pending") { }
                assertEquals(JobState.PENDING, pending.state)

                // PENDING → SUCCESS 非法：跳过了 RUNNING，等于"没执行却报成功"。
                assertThrows(IllegalStateException::class.java) { pending.transitionTo(JobState.SUCCESS) }
                assertEquals(JobState.PENDING, pending.state, "迁移被拒后状态不得被改动")

                gate.complete(Unit)
                assertTrue(withTimeout(5_000) { scheduler.await(running) } is JobResult.Success)

                // SUCCESS → FAILED 非法：一旦发生，观测到的状态就取决于时序。
                assertThrows(IllegalStateException::class.java) { running.transitionTo(JobState.FAILED, "事后改写") }
                assertEquals(JobState.SUCCESS, running.state, "终态不得被改写")
                assertEquals(null, running.error, "成功任务不应留下 error")

                pending.cancel()
                withTimeout(5_000) { scheduler.await(pending) }
                println("STATE-MACHINE-EVIDENCE running=${running.state} pending=${pending.state}")
            } finally {
                scheduler.shutdown()
                scope.cancel()
            }
        }

    @Test
    @DisplayName("§9.1 一次提交的每次状态迁移都落审计，且失败可归因到设备与任务")
    fun `状态迁移落审计且失败可归因`() =
        runBlocking {
            val scope = newScope()
            val audit = InMemoryAuditLog()
            val scheduler = JobScheduler(scope, maxConcurrent = 4, audit = audit)
            try {
                val device = DeviceRef("oxc-audit")
                val job = scheduler.submit(device, actor, "audit-fail") { throw IllegalStateException("boom") }
                assertTrue(withTimeout(5_000) { scheduler.await(job) } is JobResult.Failed)

                val actions = audit.snapshot().map { it.action }
                // 三个阶段都要在：只记"失败"会让审计看不出这次操作**曾经开始过**，
                // 而"开始过但没结束"恰恰是写路径最需要发现的形态（§9.5）。
                assertTrue(
                    actions.containsAll(listOf("job.submitted", "job.running", "job.failed")),
                    "审计缺少状态迁移记录：$actions",
                )

                val failed = audit.snapshot().first { it.action == "job.failed" }
                assertEquals(device.opaqueId, failed.detail["device"], "失败无法归因到设备")
                assertEquals(job.id, failed.detail["job"], "失败无法归因到任务")
                assertEquals(AuditResult.FAILED, failed.result)
                assertEquals("system:schedule-fault-isolation-test", failed.subjectId)
                println("AUDIT-EVIDENCE actions=$actions detail=${failed.detail}")
            } finally {
                scheduler.shutdown()
                scope.cancel()
            }
        }
}
