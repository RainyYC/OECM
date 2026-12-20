package com.oecm.host.schedule

import com.oecm.host.audit.Actor
import com.oecm.host.audit.AuditResult
import com.oecm.host.audit.InMemoryAuditLog
import com.oecm.host.audit.Subject
import com.oecm.southbound.model.DeviceRef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * "取消"必须体现在**结果**里 —— 用户对 [Job.cancel] 语义的裁定。
 *
 * 被修掉的形态（原话）：`Job.cancel()` 在 RUNNING 时只置取消标志，
 * 任务体协作式返回（正常 return）→ 任务被记为 **SUCCESS**，审计也是 `job.success`。
 * 运维视角是"我取消了，它显示成功"；写路径上"已取消的写记为成功"
 * 会让 §9.5 的记账产生歧义。
 *
 * 裁定后的语义：任务体正常返回后，**若取消标志曾置位** ⇒ 记 CANCELLED，
 * 审计写 `job.cancelled-cooperative`（result = skipped），**不得留下 `job.success`**。
 *
 * ⚠️ 本文件同时钉住"不要改过头"的两条边界：
 *   1. 没有取消请求时，正常完成仍然是 SUCCESS（不得"一律记取消"）；
 *   2. 任务体**自己**抛 CancellationException（如体内 withTimeout 超时）仍是 FAILED——
 *      那是"任务失败"，与"有人请求取消"是两条路径，不可合并。
 */
class ScheduleCancelSemanticsTest {
    private val actor = Actor(Subject.System("schedule-cancel-semantics-test"))

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Test
    @DisplayName("★ RUNNING 中请求取消、任务体协作返回 → 记 CANCELLED，审计为取消且不留 job.success")
    fun `执行中取消必须记为 CANCELLED`() =
        runBlocking {
            val scope = newScope()
            val audit = InMemoryAuditLog()
            val scheduler = JobScheduler(scope, maxConcurrent = 4, audit = audit)
            try {
                val device = DeviceRef("oxc-cancel-running")
                val job =
                    scheduler.submit(device, actor, "cooperative") { ctx ->
                        // 协作式长任务：每个检查点看 isCancelled，看到就当轮结束、**正常 return**
                        // （不抛异常 —— 这正是旧实现会把它记成 SUCCESS 的那条路径）
                        var rounds = 0
                        while (!ctx.isCancelled && rounds++ < 10_000) delay(5)
                    }
                awaitState(job, JobState.RUNNING, 5_000)
                assertTrue(job.cancel(), "执行中的任务应当受理取消请求")

                val result = withTimeout(5_000) { scheduler.await(job) }
                assertTrue(result is JobResult.Cancelled, "协作退出的取消必须交付 Cancelled，实际 $result")
                assertEquals(JobState.CANCELLED, job.state, "取消了却显示成功/失败都不可接受")
                assertEquals(null, job.error, "取消不是错误，不应留下 error")

                val actions = audit.snapshot().map { it.action }
                assertTrue(actions.contains("job.cancelled-cooperative"), "审计必须反映为取消：$actions")
                assertTrue(actions.none { it == "job.success" }, "已取消的任务不得留下 job.success：$actions")

                val cancelled = audit.snapshot().first { it.action == "job.cancelled-cooperative" }
                assertEquals(AuditResult.SKIPPED, cancelled.result, "取消属于「跳过」而不是「成功」")
                assertEquals(job.id, cancelled.detail["job"])
                assertEquals(device.opaqueId, cancelled.detail["device"])
                println("CANCEL-RUNNING-EVIDENCE actions=$actions result=$result")
            } finally {
                scheduler.shutdown()
                scope.cancel()
            }
        }

    @Test
    @DisplayName("对照：没有取消请求时正常返回仍是 SUCCESS（不得'一律记取消'）")
    fun `未取消的任务仍记 SUCCESS`() =
        runBlocking {
            val scope = newScope()
            val audit = InMemoryAuditLog()
            val scheduler = JobScheduler(scope, maxConcurrent = 4, audit = audit)
            try {
                val device = DeviceRef("oxc-no-cancel")
                val job = scheduler.submit(device, actor, "normal") { delay(20) }
                val result = withTimeout(5_000) { scheduler.await(job) }
                assertTrue(result is JobResult.Success, "正常完成的任务必须仍是 Success，实际 $result")
                assertEquals(JobState.SUCCESS, job.state)
                val actions = audit.snapshot().map { it.action }
                assertTrue(actions.contains("job.success"), "正常完成的审计相位应是 success：$actions")
                assertTrue(actions.none { it.startsWith("job.cancelled") }, "没有取消请求却写了取消审计：$actions")
                println("NO-CANCEL-EVIDENCE actions=$actions")
            } finally {
                scheduler.shutdown()
                scope.cancel()
            }
        }

    @Test
    @DisplayName("完成后 cancel() 返回 false：结果与审计都不得被改写（取消来晚了就是来晚了）")
    fun `完成后的取消不得改写结果`() =
        runBlocking {
            val scope = newScope()
            val audit = InMemoryAuditLog()
            val scheduler = JobScheduler(scope, maxConcurrent = 4, audit = audit)
            try {
                val device = DeviceRef("oxc-cancel-too-late")
                val job = scheduler.submit(device, actor, "already-done") { delay(10) }
                assertTrue(withTimeout(5_000) { scheduler.await(job) } is JobResult.Success)

                assertTrue(!job.cancel(), "已到终态的任务不应再受理取消（否则结果可被事后改写）")
                assertEquals(JobState.SUCCESS, job.state)
                assertEquals(JobResult.Success(job.id), job.completion.await(), "终态结果不得被改写")
                val actions = audit.snapshot().map { it.action }
                assertTrue(actions.none { it.startsWith("job.cancelled") }, "不得补写取消审计：$actions")
                println("CANCEL-TOO-LATE-EVIDENCE state=${job.state} actions=$actions")
            } finally {
                scheduler.shutdown()
                scope.cancel()
            }
        }

    @Test
    @DisplayName("边界：任务体忽略检查点跑到底，但取消标志曾置位 → 仍记 CANCELLED（不报成功）")
    fun `标志曾置位即记取消（即使任务体跑完了）`() =
        runBlocking {
            val scope = newScope()
            val scheduler = JobScheduler(scope, maxConcurrent = 4)
            try {
                val device = DeviceRef("oxc-ignores-checkpoint")
                val job =
                    scheduler.submit(device, actor, "ignores-checkpoint") {
                        // 故意**不**检查 ctx.isCancelled：模拟"调用方取消了，但任务体没理它"
                        delay(60)
                    }
                awaitState(job, JobState.RUNNING, 5_000)
                assertTrue(job.cancel())

                val result = withTimeout(5_000) { scheduler.await(job) }
                // 语义说明：调度器无法区分"任务体无视了检查点"与"任务体检查后刚好完成"；
                // 而"取消请求发生在它还在跑的时候"是**确定的事实**。此时报 SUCCESS 才是
                // 误导的方向（运维以为没取消，写路径以为写成功了）——故按取消记。
                assertTrue(result is JobResult.Cancelled, "标志曾置位即应记 Cancelled，实际 $result")
                assertEquals(JobState.CANCELLED, job.state)
                println("CANCEL-IGNORED-CHECKPOINT-EVIDENCE result=$result")
            } finally {
                scheduler.shutdown()
                scope.cancel()
            }
        }

    @Test
    @DisplayName("边界：任务体自己抛 CancellationException（体内超时）仍是 FAILED，不是取消")
    fun `任务体内部取消仍记 FAILED`() =
        runBlocking {
            val scope = newScope()
            val audit = InMemoryAuditLog()
            val scheduler = JobScheduler(scope, maxConcurrent = 4, audit = audit)
            try {
                val device = DeviceRef("oxc-body-cancel")
                val job =
                    scheduler.submit(device, actor, "body-timeout") {
                        withTimeout(30) { delay(5_000) }
                    }
                val result = withTimeout(5_000) { scheduler.await(job) }
                assertTrue(result is JobResult.Failed, "任务体内的超时应记 Failed（不是「有人取消」），实际 $result")
                assertEquals(JobState.FAILED, job.state)
                val actions = audit.snapshot().map { it.action }
                assertTrue(actions.contains("job.failed"), "审计应为 failed：$actions")
                assertTrue(
                    actions.none { it == "job.cancelled-cooperative" },
                    "不得把「任务体自己抛 CancellationException」也算成取消（两条路径必须分开）：$actions",
                )
                // 而且队列没有因此死掉：同设备的下一个任务照常完成
                val after = scheduler.submit(device, actor, "after") { delay(10) }
                val afterResult = withTimeoutOrNull(5_000) { scheduler.await(after) }
                assertTrue(afterResult is JobResult.Success, "队列被体内取消带死了：$afterResult")
                println("BODY-CANCEL-EVIDENCE result=$result after=$afterResult")
            } finally {
                scheduler.shutdown()
                scope.cancel()
            }
        }
}
