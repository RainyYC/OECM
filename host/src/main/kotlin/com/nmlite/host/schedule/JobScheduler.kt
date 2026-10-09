/*
 * NMLite — host
 * 任务调度 —— §6.4 任务模型 + §9.6 有界并发 / 单设备失败降级
 *
 * ============================================================================
 * 【本文件的核心不变量：单设备严格串行】
 *
 * §6.4 原文："单设备串行（**严禁同轮并发操作同一 OXC**——设备端会报
 *            '21001899 其他用户执行业务操作'）"
 *
 * 这不是"建议按顺序发"的性能优化，是**设备侧的硬约束**：
 * 同轮并发操作同一台 OXC 会让设备**拒绝**其中一个请求（报 21001899），
 * 也就是正确性直接受损。故本实现的目标是"在类型与结构上**无法**并发"，
 * 而不是"调用方记得加锁"。
 *
 * 实现选择：**每设备一个串行执行器（[DeviceQueue]）**。
 *
 *   提交任务 → 按 deviceRef 找到（或创建）该设备的队列 → 入队
 *            → 队列内**单协程按序**取出并执行 → 执行完再取下一个
 *
 * 为什么不是"一把大锁把同一设备的快速路径串起来"：
 *   加锁只能保证"不重叠"，但**不保证顺序**（谁先拿到锁是随机的），
 *   且会在锁上阻塞调用方线程。而队列同时给出：
 *     - 严格 FIFO（先提交先执行）—— 运维看到的顺序与提交顺序一致
 *     - 不阻塞提交方（提交是 O(1) 入队，立即拿到 [Job] 句柄）
 *     - 可取消（排队的任务取消时可以直接从队列摘掉，而不必等它拿到锁）
 *
 * ============================================================================
 * 【第二层：有界并发（§9.6）—— 与"单设备串行"是两个约束，不要合并】
 *
 *   - "单设备串行"管的是**跨任务、同设备**（§6.4，正确性约束）
 *   - "有界并发"管的是**跨设备、同时间**（§9.6，资源约束：不能同时开 300 条 SSH）
 *
 * 二者正交，必须分别实现。一个常见的错误合并是"用一个全局信号量限制并发"
 * 然后就声称满足了单设备串行——它并不满足：同一设备的两个任务会各自
 * 拿到信号量许可并**同时**执行。
 *
 * ⚠️ 一个容易忽略的细节：信号量应当在**设备队列内部、真正要执行时**获取，
 *    而不是在提交时。否则"排队中的任务"会占用许可，
 *    让 100 个排队任务把并发额度吃光，其它设备（完全空闲的）也无法执行。
 *    这是"尾延迟放大"的经典成因。
 *
 * ============================================================================
 * 【第三层：单设备失败降级（§9.6）】
 *
 * §9.6 原文："**单设备失败降级**（一台设备不可达不得影响其他设备的检查/纳管）"
 *
 * 关键的实现要求是**故障隔离**：一台设备超时/不可达/抛异常，
 * 不得让其它设备排队等待，也不得让调度器本身进入坏状态。
 * 这由两点保证：
 *   1. 每设备独立协程 —— 一台设备的失败只结束它自己的协程
 *   2. 每个任务的异常在**任务内**被捕获并转成 [JobState.FAILED]
 *      —— 不让异常冒泡到父作用域（那会取消兄弟任务，是协程里最经典的踩坑）
 * ============================================================================
 */
package com.nmlite.host.schedule

import com.nmlite.host.audit.Actor
import com.nmlite.host.audit.AuditLog
import com.nmlite.host.audit.AuditRecord
import com.nmlite.host.audit.AuditResult
import com.nmlite.host.security.Log
import com.nmlite.host.security.Logs
import com.nmlite.southbound.model.DeviceRef
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job as CoroutineJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** §6.4 的 Job 状态机。 */
enum class JobState {
    /** 已提交，尚未开始执行（排队中）。 */
    PENDING,

    /** 执行中。 */
    RUNNING,

    /** 正常结束。 */
    SUCCESS,

    /** 抛异常结束（含超时）。 */
    FAILED,

    /** 被取消（用户/上层主动取消，或所属插件卸载时被核心回收）。 */
    CANCELLED,
    ;

    /** 是否已到终态（不可再迁移）。 */
    val isTerminal: Boolean get() = this == SUCCESS || this == FAILED || this == CANCELLED
}

/**
 * 状态机迁移表。
 *
 * ⚠️ 把合法迁移**显式列出**，而不是靠调用方自觉：
 *    "已成功又变成失败"这类迁移一旦发生，观测到的状态就取决于时序，
 *    排查时无法复现。故 [Job.transitionTo] 会拒绝非法迁移并抛错。
 */
private val LEGAL_TRANSITIONS: Map<JobState, Set<JobState>> = mapOf(
    JobState.PENDING to setOf(JobState.RUNNING, JobState.CANCELLED),
    JobState.RUNNING to setOf(JobState.SUCCESS, JobState.FAILED, JobState.CANCELLED),
    JobState.SUCCESS to emptySet(),
    JobState.FAILED to emptySet(),
    JobState.CANCELLED to emptySet(),
)

/** 任务执行上下文 —— 传给任务体，让任务能知道自己的身份并检查取消。 */
interface TaskContext {
    val jobId: String
    val device: DeviceRef
    /** 本次任务的发起方（审计 who 用）。 */
    val actor: Actor
    /** 是否已被请求取消。长任务应当在每轮开始处检查它。 */
    val isCancelled: Boolean
}

/** 一个已提交任务的句柄。 */
class Job internal constructor(
    /** 全局唯一任务 id。 */
    val id: String,
    val device: DeviceRef,
    val actor: Actor,
    private val clock: Clock,
    /** 供 task 体检查取消。 */
    internal val cancellation: CompletableDeferred<Unit>,
) {
    private val lock = Any()
    private var _state: JobState = JobState.PENDING
    private var _finishedAt: Instant? = null
    private var _error: String? = null

    /**
     * 完成信号。
     *
     * ⚠️ 与 [_state] 分开：[JobState] 是**可观测状态**（随时可查），
     *    本条 [CompletableDeferred] 是**交付通道**（只被等待方取走一次）。
     *    两者若合并（如用 deferred 的状态表示 JobState），
     *    "状态已是 SUCCESS 但等待方还没被唤醒"这类竞态会难以推理；
     *    而若把完成信号放进一个**全局 Map**（本实现最初的做法），
     *    更会随着任务数无限增长——任务句柄被 GC 了，Map 里的条目还在。
     *    做成实例字段后，随 Job 一起被回收。
     */
    internal val completion = CompletableDeferred<JobResult>()

    /** 当前状态。 */
    val state: JobState get() = synchronized(lock) { _state }

    val finishedAt: Instant? get() = synchronized(lock) { _finishedAt }

    /** 失败原因（仅 [JobState.FAILED] 时非空）。 */
    val error: String? get() = synchronized(lock) { _error }

    /** 提交时刻（用于观测排队时延）。 */
    val submittedAt: Instant = Instant.now(clock)

    internal fun transitionTo(next: JobState, error: String? = null) {
        synchronized(lock) {
            val from = _state
            check(next in LEGAL_TRANSITIONS.getValue(from)) {
                "非法状态迁移：$from → $next（任务 $id）。" +
                    "合法后继为 ${LEGAL_TRANSITIONS.getValue(from)}"
            }
            _state = next
            if (next.isTerminal) {
                _finishedAt = Instant.now(clock)
                _error = error
            }
        }
    }

    override fun toString(): String = "Job($id, device=${device.opaqueId}, state=$state)"
}

/** 一次任务的执行结果。 */
sealed interface JobResult {
    /** ⚠️ 不用 `data object` 而用 `data class` 承载 attempt 计数，便于将来加重试。 */
    data class Success(val jobId: String) : JobResult
    data class Failed(val jobId: String, val error: String) : JobResult
    data class Cancelled(val jobId: String) : JobResult
}

/**
 * 任务调度器（§6.4 + §9.6）。
 *
 * @param scope       调度器自身的协程作用域。其生命周期决定调度器生命周期
 *                    （核心关闭时取消它，所有排队任务随之取消）。
 * @param maxConcurrent 有界并发上限（§9.6"并发上限可配置"）。**跨设备**的并发上限。
 * @param audit       审计出口（§9.1）。任务状态迁移会落审计。
 * @param clock       可注入时钟（测试用）。
 */
class JobScheduler(
    private val scope: CoroutineScope,
    private val maxConcurrent: Int,
    private val audit: AuditLog? = null,
    private val clock: Clock = Clock.systemUTC(),
) {
    init {
        require(maxConcurrent > 0) {
            "有界并发上限必须为正，实际=$maxConcurrent。" +
                "若需要「不限并发」，请显式传一个足够大的数——" +
                "一个默认不限会让一次批量接入开出 N 条 SSH 连接。" +
                "注意：本上限是跨设备的（§9.6）；单设备串行由每设备队列保证（§6.4），" +
                "两者正交，不可互相替代。"
        }
    }

    private val log: Log = Logs.logger("host.scheduler")

    /** 跨设备的并发上限（§9.6）。 */
    private val globalPermits = Semaphore(maxConcurrent)

    private val seq = AtomicLong(0)

    /** 每设备一个队列。key 是 DeviceRef 的不透明 id。 */
    private val queues = ConcurrentHashMap<String, DeviceQueue>()

    /**
     * 提交一个任务。
     *
     * ⚠️ **不阻塞**：立即返回 [Job] 句柄，任务在后台按设备串行执行。
     *    调用方若要等结果，用 [await] / [awaitResult]。
     *
     * @param block 任务体。**允许抛异常**——异常会被转成 [JobState.FAILED]，
     *              不会冒泡（见文件头"故障隔离"）。
     */
    fun submit(
        device: DeviceRef,
        actor: Actor,
        label: String = "",
        block: suspend (TaskContext) -> Unit,
    ): Job {
        val id = "job-" + seq.incrementAndGet()
        val cancellation = CompletableDeferred<Unit>()
        val job = Job(id, device, actor, clock, cancellation)

        val queue = queues.computeIfAbsent(device.opaqueId) { DeviceQueue(it) }
        val ctx = TaskCtx(id, device, actor, cancellation)

        auditTransition(job, label, "submitted")
        queue.enqueue(EnqueuedJob(job, label, ctx, block))
        return job
    }

    /** 等待任务到达终态。 */
    suspend fun await(job: Job): JobResult = job.completion.await()

    /**
     * 关闭调度器：取消所有排队与执行中的任务。
     *
     * ⚠️ 用于"插件卸载时核心强制回收其任务"（§6.3 泄漏防线）。
     *    这里按**设备**取消，另一个天然有用的维度是"按插件"——
     *    那需要 CoreContext 记录 jobId → pluginId 的映射，属于 plugin-loader 的职责，
     *    本类只提供 [cancel] 原语。
     */
    suspend fun shutdown() {
        queues.values.forEach { it.close() }
        queues.clear()
    }

    /** 排队中或执行中的任务数（观测用）。 */
    fun pendingCount(): Int = queues.values.sumOf { it.pendingCount() }

    // ========================================================================
    // 每设备队列
    // ========================================================================

    private inner class DeviceQueue(private val deviceId: String) {

        private val channel = Channel<EnqueuedJob>(Channel.UNLIMITED)
        private val pending = AtomicLong(0)

        /**
         * ⚠️ 启动时用 `CoroutineStart.DEFAULT`（立即开始执行）。
         *    这条协程就是该设备的**唯一**执行者——它是"严格串行"的全部实现。
         */
        private val worker: CoroutineJob = scope.launch {
            for (item in channel) {
                pending.decrementAndGet()
                runOne(item)
            }
        }

        fun enqueue(item: EnqueuedJob) {
            pending.incrementAndGet()
            // ⚠️ Channel.UNLIMITED：不接受背压。
            //    理由：背压会把"设备忙"传导回**提交方**（HTTP 请求线程/检查引擎），
            //    而提交方应当能立即拿到 Job 句柄去做别的事（§6.4 的长任务模型）。
            //    真实的上限控制由 globalPermits（有界并发）承担——
            //    那才是"防止开出过多连接"的正确位置。
            val r = channel.trySend(item)
            check(r.isSuccess) { "任务入队失败（设备队列已关闭）：$deviceId" }
        }

        private suspend fun runOne(item: EnqueuedJob) {
            val job = item.job

            // 取消检查点 1：入队后、开始前。排队期间被取消 → 直接终态，不占用并发许可。
            if (job.cancellation.isCompleted) {
                job.transitionTo(JobState.CANCELLED)
                auditTransition(job, item.label, "cancelled-before-start")
                job.complete(JobResult.Cancelled(job.id))
                return
            }

            job.transitionTo(JobState.RUNNING)
            val startedAt = Instant.now(clock)
            auditTransition(job, item.label, "running")

            // ★ 并发许可在**真正执行时**才获取（见文件头的说明）
            globalPermits.withPermit {
                try {
                    item.block(item.ctx)
                    job.transitionTo(JobState.SUCCESS)
                    auditTransition(job, item.label, "success", startedAt)
                    job.complete(JobResult.Success(job.id))
                } catch (c: kotlinx.coroutines.CancellationException) {
                    // ⚠️ CancellationException 必须**先于** Throwable 捕获并重新抛出/记为 CANCELLED。
                    //    若被下面的 catch(e: Throwable) 吞掉，协程的取消语义就被破坏——
                    //    父作用域的取消会"看起来"被正常处理，导致 shutdown 挂住。
                    job.transitionTo(JobState.CANCELLED)
                    auditTransition(job, item.label, "cancelled")
                    job.complete(JobResult.Cancelled(job.id))
                    throw c
                } catch (e: Throwable) {
                    // ★ 故障隔离：任务异常在此终止，**不冒泡**。
                    //   若让它冒泡到 scope.launch，协程的默认行为会取消**整个作用域**
                    //   ——一台设备不可达会导致所有其它设备的任务一起被取消。
                    //   这正是 §9.6"单设备失败降级"要防的形态。
                    val msg = e.message ?: e::class.qualifiedName ?: "未知错误"
                    job.transitionTo(JobState.FAILED, msg)
                    auditTransition(job, item.label, "failed", startedAt, msg)
                    // ⚠️ 日志经 Log 门面 → 自动脱敏；异常经 SanitizedThrowable 逐环脱敏
                    log.error("任务失败 device=$deviceId job=${job.id} label=${item.label}", e)
                    job.complete(JobResult.Failed(job.id, msg))
                }
            }
        }

        fun pendingCount(): Int = pending.get().toInt()

        fun close() {
            channel.close()
            worker.cancel()
        }
    }

    private class EnqueuedJob(
        val job: Job,
        val label: String,
        val ctx: TaskContext,
        val block: suspend (TaskContext) -> Unit,
    )

    private class TaskCtx(
        override val jobId: String,
        override val device: DeviceRef,
        override val actor: Actor,
        private val cancellation: CompletableDeferred<Unit>,
    ) : TaskContext {
        override val isCancelled: Boolean get() = cancellation.isCompleted
    }

    // ========================================================================
    // 审计（§9.1：每次状态迁移落审计）
    // ========================================================================

    private fun auditTransition(
        job: Job,
        label: String,
        phase: String,
        startedAt: Instant? = null,
        error: String? = null,
    ) {
        val sink = audit ?: return
        val detail = buildMap {
            put("job", job.id)
            put("device", job.device.opaqueId)
            put("phase", phase)
            if (label.isNotEmpty()) put("label", label)
            startedAt?.let { put("duration_ms", (Instant.now(clock).toEpochMilli() - it.toEpochMilli()).toString()) }
            error?.let { put("error", it) }
        }
        sink.append(
            AuditRecord(
                at = Instant.now(clock),
                actor = job.actor,
                action = "job.$phase",
                // ⚠️ result 复用 [AuditResult] 的取值域，让外部工具能统一统计，
                //    而不是每个模块自造一套结果字符串。
                result = when (phase) {
                    "failed" -> AuditResult.FAILED
                    "cancelled", "cancelled-before-start" -> AuditResult.SKIPPED
                    else -> AuditResult.OK
                },
                detail = detail,
            ),
        )
    }

    /** 供测试/观测：当前活跃的设备队列数。 */
    fun deviceQueueCount(): Int = queues.size
}

/**
 * 取消一个任务（§6.4"长任务 = 可取消协程"）。
 *
 * ⚠️ 两种情形要分别处理，且**都要处理**：
 *   - 排队中（PENDING）：它还没开始跑。取消必须让它**不要开始**——
 *     若只设标志而队列仍会执行它，那个任务会以"已取消"的状态白白占用一次
 *     设备串行窗口与一次并发许可，后面的任务继续等它。
 *   - 执行中（RUNNING）：置位取消信号，任务体在下一个检查点退出。
 *     **本方法不做强制中断** —— 协作式取消是唯一的正确做法：
 *     强杀一个正在与设备进行 RPC 的协程会留下"设备侧已下发、客户端不知情"
 *     的状态，而在写路径上那意味着一条未记账的写（§9.5）。
 */
fun Job.cancel(): Boolean {
    if (state.isTerminal) return false
    cancellation.complete(Unit)
    return true
}

/**
 * 内部：完成信号（见 [Job.completion] 的说明）。
 */
internal fun Job.complete(result: JobResult) {
    completion.complete(result)
}
