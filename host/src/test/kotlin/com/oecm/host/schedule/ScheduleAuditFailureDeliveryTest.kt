/*
 * OECM — host (test)
 * ★★ 审计出口在**回收途中**开始失败时，任务仍必须被交付终态（t68）
 *
 * ============================================================================
 * 【这条用例从哪来】
 *
 * `t68` 复核 §6.3 那条偶发（三个 `withTimeout(3_000)` 里挂了一次）时先证伪了"超时偏紧"：
 * 实测（50 次）`shutdown()` 返回时三个任务**已经**是终态、`completion` **已经**完成，
 * 三个 await 耗时 ≤6ms ⇒ **在已完成的 Deferred 上 await 不可能超时**
 * ⇒ 那个超时只能意味着"**某次交付没落地**"，即**静默挂起**——正是 §6.3 要防的形态。
 *
 * 顺着这条线读交付路径，找到一处**确定可达**的静默挂起：
 *   交付是 `transitionTo(终态) → auditTransition(…) → complete(…)` 三步，
 *   而 `auditTransition` **在两步之间**：
 *     · 审计出口抛异常（生产里最现实的形态：跑着跑着磁盘满 / IO 错）⇒ `complete` 被跳过；
 *     · 之后 `finishAsCancelled` 又因为 `job.state.isTerminal` **直接 return** ⇒ 再也没人补交付；
 *   ⇒ 任务**状态是终态、结果通道永不完成** ⇒ 调用方 `await` **永久挂起**，
 *     没有异常、没有日志、只有一个不返回的等待方（t2/t53 一直在治的同一族）。
 *
 * 【做法（t53 的手法）】不靠抢占、不靠多跑几轮：注入一个**"前 N 次正常、之后开始抛"**的审计出口，
 * 让失败**必然**落在回收途中（N = 提交 3 条 + 迁移 1 条 = 4）。断言用**有界等待**：
 * 等不到就**明确失败**（不是静默跳过），失败消息里带上"哪个任务、什么状态、通道是否完成"。
 * ============================================================================
 */
package com.oecm.host.schedule

import com.oecm.host.audit.Actor
import com.oecm.host.audit.AuditLog
import com.oecm.host.audit.AuditRecord
import com.oecm.host.audit.InMemoryAuditLog
import com.oecm.host.audit.Subject
import com.oecm.southbound.model.DeviceRef
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

class ScheduleAuditFailureDeliveryTest {
    private val actor = Actor(Subject.System("schedule-audit-failure-test"))

    /**
     * 审计出口：**前 [ok] 次正常，之后开始抛** —— 模拟"跑着跑着审计写不进去了"。
     *
     * ⚠️ 这不是"苛刻的替身"：磁盘满 / 权限变化 / IO 错都会是这个形态，
     *    而 §6.3 的回收**不该**因此变成静默挂起。
     */
    private class FailingAfter(
        private val ok: Int,
    ) : AuditLog {
        private val calls = AtomicInteger(0)
        private val delegate = InMemoryAuditLog()
        val seen: Int get() = calls.get()

        override fun append(record: AuditRecord): AuditRecord {
            if (calls.incrementAndGet() > ok) throw IllegalStateException("审计落地失败（注入，第 ${calls.get()} 次）")
            return delegate.append(record)
        }

        override fun snapshot(): List<AuditRecord> = delegate.snapshot()

        override val size: Int get() = delegate.size

        override fun verifyIntegrity() = delegate.verifyIntegrity()
    }

    @Test
    @DisplayName("★★ 审计在回收途中开始失败 ⇒ 任务仍必须被交付终态（不得静默挂起）")
    fun `回收不得因审计失败而静默挂起`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            // 提交 3 条（submitted×3）+ j1 迁移 RUNNING×1 = 4 次正常；之后（回收途中的迁移）开始失败。
            val audit = FailingAfter(ok = 4)
            val scheduler = JobScheduler(scope, maxConcurrent = 4, audit = audit)
            try {
                val device = DeviceRef("oxc-audit-fail")
                val gate = CompletableDeferred<Unit>()
                val j1 = scheduler.submit(device, actor, "holding") { gate.await() }
                awaitState(j1, JobState.RUNNING, 5_000)
                val j2 = scheduler.submit(device, actor, "queued-1") { }
                val j3 = scheduler.submit(device, actor, "queued-2") { }
                assertTrue(audit.seen >= 4, "夹具前提：回收之前审计是好的（实际 ${audit.seen} 次）")

                scheduler.shutdown()

                listOf("j1（执行中）" to j1, "j2（排队）" to j2, "j3（排队）" to j3).forEach { (name, job) ->
                    // ★ 有界等待 + **明确失败**：拿不到就报"状态/结果通道"三件事，而不是静默挂住。
                    val delivered = withTimeoutOrNull(2_000) { scheduler.await(job) }
                    assertTrue(
                        delivered is JobResult.Cancelled,
                        "$name 未被交付终态：交付=$delivered，state=${job.state}，" +
                            "completion.isCompleted=${job.completion.isCompleted}（§6.3：回收必须可观测，" +
                            "不得静默挂起；审计已调用 ${audit.seen} 次）",
                    )
                }
            } finally {
                scope.cancel()
            }
        }
}
