/*
 * OECM — host
 * 任务调度 —— §6.4 任务模型 + §9.6 有界并发 / 单设备失败降级
 *
 * ============================================================================
 * 【本文件的核心不变量：单设备严格串行（容量可配，*默认* 1）】
 *
 * §6.4 原文："单设备串行（**严禁同轮并发操作同一 OXC**——设备端会报
 *            '21001899 其他用户执行业务操作'）"
 *
 * 这不是"建议按顺序发"的性能优化，是**设备侧的硬约束**：
 * 同轮并发操作同一台 OXC 会让设备**拒绝**其中一个请求（报 21001899），
 * 也就是正确性直接受损。故本实现的目标是"在类型与结构上**无法**并发"，
 * 而不是"调用方记得加锁"。
 *
 * ⚠️ 但"并发到底可不可容忍"这件事，文档自己留了余地：
 *    §11.3-C2 记着"**21001899 已知是【写】冲突；读侧未探明**"。
 *    也就是说"读操作能否同轮并发"是**未验证项**，不是已知事实。
 *    若把"容量"写死成 1，将来查明读侧可并发时就得改结构；
 *    若把容量默认放大，则等于替设备侧拍板——在没有证据时就放宽 §6.4。
 *    故本实现取第三条路：[DeviceExecutionGate] 提供**可配容量**，
 *    而 [JobScheduler.deviceCapacity] 的**默认值固定为 1**。
 *    容量 1 与"每设备单执行者"逐条等价（见 [DeviceQueue] 的说明），
 *    §6.4 一条都没有放宽；提高容量是**显式配置**，且需要设备侧确认（§11.3-C2）。
 *
 * 实现选择：**每设备一个派发器 + 一个容量闸门（[DeviceQueue]）**。
 *
 *   提交任务 → 按 deviceRef 找到（或创建）该设备的队列 → 入队
 *            → 队列内**单派发协程按序**取出 → 取得一个容量许可后交给执行协程
 *            → 容量为 1 时：下一个许可要等这一条执行完才会释放 ⇒ 严格串行
 *
 * 为什么不是"一把大锁把同一设备的快速路径串起来"：
 *   加锁只能保证"不重叠"，但**不保证顺序**（谁先拿到锁是随机的），
 *   且会在锁上阻塞调用方线程。而队列同时给出：
 *     - 严格 FIFO 启动顺序（先提交先开始）—— 运维看到的顺序与提交顺序一致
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
 * ⚠️ 本文件里有**两个**信号量，不要弄混（它们的约束对象不同，不可互相替代）：
 *    - [JobScheduler] 的 `globalPermits`：**跨设备**，管"同时最多开多少条连接"（§9.6）
 *    - [DeviceExecutionGate] 的每设备许可：**同设备**，管"同轮能否并发操作"（§6.4）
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
package com.oecm.host.schedule

import com.oecm.host.audit.Actor
import com.oecm.host.audit.AuditLog
import com.oecm.host.audit.AuditRecord
import com.oecm.host.audit.AuditResult
import com.oecm.host.security.Log
import com.oecm.host.security.Logs
import com.oecm.southbound.model.DeviceRef
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Job as CoroutineJob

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
private val LEGAL_TRANSITIONS: Map<JobState, Set<JobState>> =
    mapOf(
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

    internal fun transitionTo(
        next: JobState,
        error: String? = null,
    ) {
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
    data class Success(
        val jobId: String,
    ) : JobResult

    data class Failed(
        val jobId: String,
        val error: String,
    ) : JobResult

    data class Cancelled(
        val jobId: String,
    ) : JobResult
}

/**
 * **每台设备**的执行资源（§6.4 的"一问一答"闸门）—— 容量可配置，**默认 1**。
 *
 * 它回答的问题是："同一台设备上，**同时最多有几个未完成的操作**？"
 *   - 容量 = 1（[DEFAULT_CAPACITY]）：同一时刻只有一个操作在飞 ⇒ 严格串行，
 *     即 §6.4 的现状语义（21001899 不会发生）
 *   - 容量 = N > 1：至多 N 个操作在飞。**提高容量需要设备侧确认**：
 *     §11.3-C2 明确记着"21001899 已知是【写】冲突；**读侧未探明**"，
 *     也就是"读操作能否同轮并发"尚无证据。容量旋钮存在，不等于可以随手拧。
 *
 * 【为什么用 kotlinx 的 [Semaphore]，而不是 JDK 线程池】
 *
 * 三种可选做法与取舍：
 *  1. `Executors.newFixedThreadPool(n).asCoroutineDispatcher()`（每设备一个线程池）
 *     —— **不用**。§6.4 的"一问一答"是 IO 型挂起（等 SSH/NETCONF 回包），
 *     执行期间**不需要线程**；每设备一个固定线程池意味着 300 台设备就常驻
 *     300×n 条 OS 线程，把"同时开多少条 SSH 连接"的资源问题换成了线程数问题，
 *     方向恰好相反（§9.6 的原文就是"不能同时开 300 条 SSH"）。
 *     更糟的是线程池的容量语义是"线程数"，与我们要表达的"在飞操作数"不是一回事。
 *  2. `CoroutineDispatcher.limitedParallelism(n)` —— 它限制的是**调度并行度**，
 *     语义近似但不精确（还会引入一个 dispatcher 视图的额外层级），
 *     且不像信号量那样能明确表达"许可在真正开始执行时才获取"。
 *  3. [Semaphore]（**本实现的选择**）—— 与既有的 `globalPermits`（跨设备上限）
 *     同构：都是"许可"而不是"线程"。等待许可的协程**不占线程**（挂起即可），
 *     许可数就是"未完成操作数"的字面含义，与 §6.4「每设备一问一答 = IO 协程」
 *     的模型自洽。它也天然满足"在真正要执行时才获取"（见文件头尾延迟说明）。
 *
 * ⚠️ 一个设备一个闸门实例（不是全局共享）：否则"同设备串行"又会退化成
 *    "全局串行"或"全局并发"，二者都不是 §6.4 + §9.6 要的东西。
 */
internal class DeviceExecutionGate(
    /** 容量（同时未完成的操作数上限）。 */
    val capacity: Int,
) {
    init {
        require(capacity > 0) {
            "每设备执行容量必须为正，实际=$capacity。" +
                "容量是「同一台设备同时最多几个未完成操作」——" +
                "0 会让该设备永远无法执行任何任务（没有许可可拿），" +
                "而负数没有意义。若要「不限制」，请显式给一个足够大的数：" +
                "默认值故意是 1（§6.4 严格串行），加大容量必须是有意识的决定，" +
                "且需要设备侧确认读侧是否容忍并发（§11.3-C2）。"
        }
    }

    private val permits = Semaphore(capacity)

    /** 取得一个执行许可（无许可时**挂起**，不占线程）。 */
    suspend fun acquire() = permits.acquire()

    /** 归还执行许可。 */
    fun release() = permits.release()

    companion object {
        /**
         * §6.4 的默认容量：**1 = 严格串行**。
         *
         * ⚠️ 这个常量不要"顺手"改大：它代表 §6.4 的硬约束，
         *    而放宽它需要的证据（读侧并发是否安全）目前不存在（§11.3-C2）。
         */
        const val DEFAULT_CAPACITY: Int = 1
    }
}

/**
 * 任务调度器（§6.4 + §9.6）。
 * @param scope       调度器自身的协程作用域。其生命周期决定调度器生命周期
 *                    （核心关闭时取消它，所有排队任务随之取消）。
 * @param maxConcurrent 有界并发上限（§9.6"并发上限可配置"）。**跨设备**的并发上限。
 * @param audit       审计出口（§9.1）。任务状态迁移会落审计。
 * @param clock       可注入时钟（测试用）。
 * @param deviceCapacity **每台设备**的执行容量（§6.4）。默认 [DeviceExecutionGate.DEFAULT_CAPACITY] = 1
 *                    = 严格串行。它管"同设备能否同轮并发"，与 `maxConcurrent`
 *                    （跨设备）正交（见文件头）。**加大它需要设备侧确认**：读侧是否
 *                    容忍并发尚未探明（§11.3-C2），不要把它当成绕过 §6.4 的后门。
 */
class JobScheduler(
    private val scope: CoroutineScope,
    private val maxConcurrent: Int,
    private val audit: AuditLog? = null,
    private val clock: Clock = Clock.systemUTC(),
    /** 每台设备的执行容量（§6.4）。默认 1。见类 KDoc 与本参数的说明。 */
    val deviceCapacity: Int = DeviceExecutionGate.DEFAULT_CAPACITY,
) {
    /**
     * 是否已关闭。
     *
     * ⚠️⚠️ 必须有这个标志：`shutdown()` 做的是 `queues.clear()` + 逐个 close，
     *    而 `submit()` 用 `computeIfAbsent` 取队列 —— 关闭之后再来一次提交会
     *    **新建一个全新的队列**（连带新的派发器），于是"已关闭的调度器"复活了：
     *    提交方拿到一个正常 Job，任务照跑，`pendingCount()` 也重新开始计数。
     *    2026-11-02 由审计发现，实测确认（关闭后 submit 仍返回 job-1）。
     */
    @Volatile
    private var closed: Boolean = false

    /**
     * 生命周期锁：`submit` 的"检查 → 取/建队列 → 入队"与 `shutdown` 的"置位 → 清空"
     * 互斥。锁内**不得挂起**（区间里只有内存操作与 `trySend`）。
     */
    private val lifecycleLock = Any()

    init {
        require(maxConcurrent > 0) {
            "有界并发上限必须为正，实际=$maxConcurrent。" +
                "若需要「不限并发」，请显式传一个足够大的数——" +
                "一个默认不限会让一次批量接入开出 N 条 SSH 连接。" +
                "注意：本上限是跨设备的（§9.6）；单设备串行由每设备队列保证（§6.4），" +
                "两者正交，不可互相替代。"
        }
        // 校验放在构造期（fail-fast）：一个非法的容量不应当等到第一次提交任务时
        // 才以"任务永远不执行"的形态暴露出来——那是最难排查的一类故障。
        require(deviceCapacity > 0) {
            "每设备执行容量必须为正，实际=$deviceCapacity（见 DeviceExecutionGate 的说明）。"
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
    ): Job =
        synchronized(lifecycleLock) {
            // ⚠️⚠️ 「检查 closed」与「取/建队列」必须在**同一临界区**，且与 shutdown 互斥。
            //    否则存在这个窗口：提交方通过了检查 → 关停清空 queues → 提交方
            //    `computeIfAbsent` **新建一个队列**并把任务塞进去 ⇒ 任务在"已关闭"的调度器上
            //    照跑（没人再关它），或者排进一个已被 close 的队列而永远拿不到终态。
            //    2026-11-03 由审计发现；这正是上一轮"加 closed 标志"没覆盖到的并发窗口。
            check(!closed) {
                "调度器已关闭，不能再提交任务（device=${device.opaqueId}）：" +
                    "这属于调用方用错生命周期（进程正在关 / 插件已卸载），不是设备故障。"
            }
            val id = "job-" + seq.incrementAndGet()
            val cancellation = CompletableDeferred<Unit>()
            val job = Job(id, device, actor, clock, cancellation)

            val queue = queues.computeIfAbsent(device.opaqueId) { DeviceQueue(it) }
            val ctx = TaskCtx(id, device, actor, cancellation)

            auditTransition(job, label, "submitted")
            queue.enqueue(EnqueuedJob(job, label, ctx, block))
            job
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
     *
     * ⚠️ 返回时**所有任务都已到终态**（排队中被取消的记为 CANCELLED 并交付结果）：
     *    这样调用方（卸载流程）可以立即断言"没有任务还挂在 PENDING"，
     *    而不必自己加 sleep 或重试。
     */
    suspend fun shutdown() {
        // ★ 置位 + 清空 + 快照必须在同一临界区内（与 submit 互斥）：
        //   只"先置位"是不够的 —— 通过了检查的提交方会在清空之后再建一个队列。
        //   close() 放到锁外做：它可能等任务收尾，不该占着生命周期锁。
        val all =
            synchronized(lifecycleLock) {
                closed = true
                val snapshot = queues.values.toList()
                queues.clear()
                snapshot
            }
        all.forEach { it.close() }
    }

    /** 排队中或执行中的任务数（观测用）。 */
    fun pendingCount(): Int = queues.values.sumOf { it.pendingCount() }

    // ========================================================================
    // 每设备队列
    // ========================================================================

    private inner class DeviceQueue(
        private val deviceId: String,
    ) {
        private val channel = Channel<EnqueuedJob>(Channel.UNLIMITED)
        private val pending = AtomicLong(0)

        /**
         * **本设备**的执行资源（§6.4）。容量默认 1 ⇒ 与"每设备单执行者"等价。
         *
         * ⚠️ 每个 [DeviceQueue] 各持一个实例：闸门是**设备粒度**的。
         *    若共用全局闸门，"同设备串行"就变成了"全局串行"（其它设备被白等）。
         */
        private val gate = DeviceExecutionGate(deviceCapacity)

        /**
         * 派发器**手上**的那一条：已出队、还没交给执行协程。
         *
         * ⚠️ 从"出队"到"有人负责"之间有一段窗口（等容量许可可能很久），
         *    这一段里条目既不在 [channel] 里、也没在跑。没有这个字段，
         *    此刻若队列被关闭，它就**永远停在 PENDING**（提交方 await 永不返回）。
         *    赋值与清空都发生在**无挂起点**的区间里，故不存在"两个收尾者"的竞态，
         *    见下面派发循环里的两处说明。
         */
        private val dispatching = AtomicReference<EnqueuedJob?>(null)

        /**
         * 唤醒**提示**（不是队列）：真值永远以 [channel] 为准，所以**不存在丢唤醒**。
         *
         * ⚠️ 为什么需要它、以及为什么不能用 `for (item in channel)` —— 见 [dispatcher] 的说明。
         */
        private val wakeup = AtomicReference(CompletableDeferred<Unit>())

        /**
         * 本设备的执行作用域 —— 容量 > 1 时会有多个执行协程同时存在，
         * 用一次 `cancel()` 就能把它们全部带走（结构化并发里"父子"关系天然如此），
         * 而不必自己维护一堆句柄、也不必让它们散落在全局 [scope] 上
         * （那会导致关闭时漏取消正在执行的任务）。
         */
        private val queueJob: CoroutineJob = SupervisorJob(scope.coroutineContext[CoroutineJob])
        private val queueScope = CoroutineScope(scope.coroutineContext + queueJob)

        /**
         * 派发循环：**唯一**从 [channel] 取任务的地方。
         *
         * 它保证两件事（容量 > 1 时也不会丢）：
         *   1. **启动顺序 == 提交顺序**：它逐条取、逐条启动，等上一条进入 RUNNING
         *      才启动下一条（`started.await()`）。没有这个握手，容量 > 1 时
         *      "谁先开始"就取决于调度器的随机性，而设备队列的语义正是"先提交先开始"。
         *   2. **容量闸门在真正要执行时才拿**（`gate.acquire()`）：排队中的任务不占许可
         *      （见文件头"尾延迟放大"）。容量为 1 时，下一轮必须先等这一条执行完
         *      才会拿到许可 ⇒ **严格串行**，与旧的"单执行者"逐条等价。
         *
         * ⚠️ [finally] 里的收尾不可省：队列被关闭（§6.3 插件卸载 / 进程收尾）时，
         *    仍在队列里、或正卡在等许可的任务必须被交付**终态**，
         *    否则它们的 await 会永久挂起。详见 [finishAsCancelled]。
         */
        private val dispatcher: CoroutineJob =
            queueScope.launch {
                try {
                    /**
                     * ⚠️⚠️ 这里**刻意不用** `for (item in channel)`（t53 查实的第三种回收交错）。
                     *
                     * `for` 走的是 `ChannelIterator`：它在等下一个元素时，`trySend` 会把元素
                     * **直接交给迭代器的内部槽**（那一刻它**已经不在 channel 里**了）。
                     * 若在此之前队列被取消，这个续体被取消 ⇒ **元素既不在 channel、
                     * 也不在 [dispatching]** ⇒ 下面 `finally` 的两条兜底路径**都看不到它**：
                     *   · `dispatching` 里是 null（还没轮到 set）
                     *   · `channel.tryReceive()` 也拿不到（已被迭代器取走）
                     * ⇒ 该任务永远停在 PENDING、调用方 `await` **永不返回** ——
                     *   正是 §6.3「回收必须是可观测的」要防的静默挂起。
                     *
                     * 改成"**非阻塞取货 + 就地认领**"后，不变量变成可证的：
                     *   **元素只有在"无挂起点区间"里才会离开 channel** ——
                     *   `tryReceive()` 不挂起，取到之后 `pending--` 与 `dispatching.set(item)`
                     *   也都不挂起，故取消只可能落在 `gate.acquire()`（此时 `dispatching` 已就位，
                     *   `finally` 看得见）或落在下面的提示挂起上（此时元素**仍在 channel 里**，
                     *   `finally` 的排空循环看得见）。**两头都有人负责，没有第三态。**
                     */
                    while (true) {
                        // ★ 先取提示、再读 channel：顺序不能反 ——
                        //   反了会丢唤醒（发送方在我们读 channel 之后才 complete 提示）。
                        val hint = wakeup.get()
                        val taken = channel.tryReceive()
                        val item = taken.getOrNull()
                        if (item == null) {
                            if (taken.isClosed) break // 已关闭且已排空 ⇒ 收工
                            hint.await() // 空但未关闭：挂起等提示（可取消；元素仍在 channel 里）
                            continue
                        }
                        pending.decrementAndGet()
                        // ★ 先记账、再等许可：从出队那一刻起就必须有人对它负责（见 dispatching 说明）
                        dispatching.set(item)
                        gate.acquire()
                        val started = CompletableDeferred<Unit>()
                        // ⚠️ UNDISPATCHED：让执行体**就地**开始跑到第一个挂起点。
                        //    两点好处：① try/finally 一定被执行（若用 DEFAULT，协程可能在
                        //    开始执行前就被取消，于是既没执行、也没收尾）；
                        //    ② 容量为 1 时"开始"仍发生在派发线程上，与旧实现的可观测时序一致。
                        queueScope.launch(start = CoroutineStart.UNDISPATCHED) {
                            try {
                                runOne(item, started)
                            } finally {
                                // 收尾责任在这里闭环：无论 runOne 是正常返回、抛异常，
                                // 还是被"卡在等全局许可时"取消（那种情形进不了 runOne 的 catch），
                                // 都要保证任务到达终态、并且**恰好归还一次**许可。
                                started.complete(Unit)
                                gate.release()
                                finishAsCancelled(item)
                            }
                        }
                        // ★ 交棒：上面这行到这里的**没有挂起点**，所以取消不可能落在这中间，
                        //   即"条目由派发器负责"与"条目由执行协程负责"不会同时成立、也不会都不成立。
                        dispatching.set(null)
                        started.await()
                    }
                } finally {
                    dispatching.getAndSet(null)?.let { finishAsCancelled(it) }
                    while (true) {
                        val left = channel.tryReceive().getOrNull() ?: break
                        pending.decrementAndGet()
                        finishAsCancelled(left)
                    }
                }
            }

        /**
         * ★★ **交付一个终态**（t68）：`迁移 → 审计 → 完成`，其中**审计失败不得吞掉交付**。
         *
         * 【为什么把它抽出来】原先这三个动作在 [runOne]/[finishAsCancelled] 里**各写了一遍**，
         * 而 `auditTransition` 夹在"迁移"与"完成"之间 ⇒ 审计出口一抛异常，
         * `complete()` 就被跳过 ⇒ 任务**状态是终态、结果通道永不完成** ⇒ 调用方 `await`
         * **永久挂起**（没有异常、没有日志，只有一个不返回的等待方）。
         * 生产里最现实的触发形态是"跑着跑着审计写不进去了"（磁盘满 / IO 错）。
         * 这正是 t2/t53 一直在治的同一族（§6.3「回收必须是**可观测**的」）——
         * t53 查实了三种交错，本笔查实第**四**种：**审计出口在交付途中失败**。
         *
         * 【不变量】
         *   · 幂等：`completion` 已完成 ⇒ 直接返回（**不重复交付**，也不重复迁态）；
         *   · 可修复：状态已是终态但通道没完成（历史遗留/异常路径）⇒ **补交付**，
         *     且交付的结果与**已有状态**一致（不会把 SUCCESS 报成 Cancelled）；
         *   · 审计失败**只降级为日志**（`log.error`，给足现场），绝不改变交付。
         */
        private fun deliverFinal(
            job: Job,
            label: String,
            phase: String,
            next: JobState,
            error: String? = null,
            startedAt: Instant? = null,
        ) {
            val state =
                if (job.state.isTerminal) {
                    job.state
                } else {
                    job.transitionTo(next, error)
                    next
                }
            if (job.completion.isCompleted) return
            // ⚠️ 审计**不许**再夹在迁移与完成之间改变交付：失败只记日志。
            runCatching { auditTransition(job, label, phase, startedAt, error ?: job.error) }
                .onFailure {
                    log.error(
                        "审计写入失败（任务交付不受影响）：job=${job.id} device=$deviceId phase=$phase",
                        it,
                    )
                }
            job.complete(
                when (state) {
                    JobState.CANCELLED -> JobResult.Cancelled(job.id)
                    JobState.SUCCESS -> JobResult.Success(job.id)
                    else -> JobResult.Failed(job.id, (error ?: job.error) ?: "未知错误")
                },
            )
        }

        /**
         * 把一条**尚未执行**的条目收尾为 [JobState.CANCELLED] 并交付结果。
         *
         * ⚠️ 不这样做的话，"关闭"表现为**静默的永久挂起**而不是一个失败：
         *    调用方拿不到异常、看不到日志，只有一个永不返回的 await。
         *    而 §6.3 要求"插件卸载时核心强制回收其任务"——回收必须是**可观测**的。
         */
        private fun finishAsCancelled(item: EnqueuedJob) {
            // ⚠️ 幂等判据是**通道是否已交付**，不是"状态是否终态"（t68）：
            //    状态终态而通道未完成 = 一个**静默挂起**的任务 ⇒ 这里必须**补交付**，
            //    早期版本用 `state.isTerminal` 直接 return，恰好把这种任务漏掉了。
            deliverFinal(item.job, item.label, "cancelled-at-shutdown", JobState.CANCELLED)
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
            // ⚠️ 发完再唤醒（顺序与派发器"先取提示"配对）；提示只是提示，重复唤醒无副作用。
            wakeup.getAndSet(CompletableDeferred())?.complete(Unit)
        }

        /**
         * 执行一个条目。
         *
         * @param started 与派发器的握手信号：进入 RUNNING 后置位，
         *                让派发器知道"这一条已经开始"（保持启动顺序 = 提交顺序）。
         *                它在执行协程的 `finally` 里也会被置位（幂等），确保不会挂住派发器。
         */
        private suspend fun runOne(
            item: EnqueuedJob,
            started: CompletableDeferred<Unit>,
        ) {
            val job = item.job

            // 取消检查点 1：入队后、开始前。排队期间被取消 → 直接终态，不占用并发许可。
            if (job.cancellation.isCompleted) {
                deliverFinal(job, item.label, "cancelled-before-start", JobState.CANCELLED)
                return
            }

            job.transitionTo(JobState.RUNNING)
            val startedAt = Instant.now(clock)
            auditTransition(job, item.label, "running")
            // ★ 与派发器的握手：本任务已经"开始"（RUNNING 已可观测），
            //   派发器可以启动下一条了（容量为 1 时，它拿不到许可，仍然要等本条结束）。
            started.complete(Unit)

            // ★ 并发许可在**真正执行时**才获取（见文件头的说明）
            globalPermits.withPermit {
                try {
                    item.block(item.ctx)
                    // ★ 任务体已返回。此时要区分两种"成功返回"：
                    //   - 期间**没有**人请求取消 → 正常完成，SUCCESS
                    //   - 期间**有人**请求取消（[Job.cancel] 置了标志），任务体按约定
                    //     在检查点看到 isCancelled 后正常 return → 必须记 CANCELLED。
                    //     否则运维看到的是"我取消了，它显示成功"，而写路径上
                    //     "已取消的写记为成功"会让 §9.5 的记账产生歧义。
                    if (job.cancellation.isCompleted) {
                        log.info("任务被取消（任务体在检查点协作退出）device=$deviceId job=${job.id} label=${item.label}")
                        deliverFinal(
                            job,
                            item.label,
                            "cancelled-cooperative",
                            JobState.CANCELLED,
                            startedAt = startedAt,
                        )
                    } else {
                        deliverFinal(job, item.label, "success", JobState.SUCCESS, startedAt = startedAt)
                    }
                } catch (c: kotlinx.coroutines.CancellationException) {
                    // ⚠️ CancellationException 必须**先于** Throwable 捕获。
                    //    若被下面的 catch(e: Throwable) 吞掉，协程的取消语义就被破坏——
                    //    父作用域的取消会"看起来"被正常处理，导致 shutdown 挂住。
                    //
                    // ⚠️⚠️ 但"凡是 CancellationException 就重新抛出"同样是错的：
                    //    它把**两种语义完全不同**的取消混为一谈，而第二种会导致设备队列死亡。
                    //
                    // ⚠️ 注意：这里判的是**本执行协程自身**是否还活着，不是"哪个对象被取消"：
                    //    任务体内的 withTimeout 只取消它自己的子作用域，本协程仍然 isActive。
                    if (currentCoroutineContext().isActive) {
                        // (2) 任务体**自己**制造的取消 —— 例如任务体内的 withTimeout 超时
                        //     （RPC 超时的常规写法）、或任务体内调用了一个被取消的子协程。
                        //     这是**任务级失败**，不是调度器被关闭。
                        //     若照 (1) 那样重新抛出，本设备的执行者会随之结束
                        //     → 队列从此死亡：后续任务永远停在 PENDING、await 永不返回
                        //     → 一次 RPC 超时等于"这台设备从此不可用"（比单次失败严重得多，
                        //       也直接违反 §9.6 单设备失败降级：失败必须被限制在单个任务内）。
                        //     故此处按任务失败处理，且**不重新抛出**。
                        val msg =
                            "任务被取消（来自任务体内部的超时/取消，非调度器关闭）：" +
                                (c.message ?: c::class.qualifiedName ?: "未知原因")
                        job.transitionTo(JobState.FAILED, msg)
                        auditTransition(job, item.label, "failed", startedAt, msg)
                        log.warn("任务因体内取消而失败 device=$deviceId job=${job.id} label=${item.label}（设备队列继续服务）", c)
                        job.complete(JobResult.Failed(job.id, msg))
                        return@withPermit
                    }
                    // (1) 真取消：本执行协程（或其父，如 shutdown/父作用域取消）已被取消。
                    //     任务记为 CANCELLED 并**继续传播** —— 不传播会让 shutdown 挂住。
                    deliverFinal(job, item.label, "cancelled", JobState.CANCELLED)
                    throw c
                } catch (e: Throwable) {
                    // ★ 故障隔离：任务异常在此终止，**不冒泡**。
                    //   若让它冒泡到 scope.launch，协程的默认行为会取消**整个作用域**
                    //   ——一台设备不可达会导致所有其它设备的任务一起被取消。
                    //   这正是 §9.6"单设备失败降级"要防的形态。
                    val msg = e.message ?: e::class.qualifiedName ?: "未知错误"
                    // ⚠️ 日志经 Log 门面 → 自动脱敏；异常经 SanitizedThrowable 逐环脱敏
                    log.error("任务失败 device=$deviceId job=${job.id} label=${item.label}", e)
                    deliverFinal(job, item.label, "failed", JobState.FAILED, error = msg, startedAt = startedAt)
                }
            }
        }

        fun pendingCount(): Int = pending.get().toInt()

        /**
         * 关闭队列：不再接受新任务，取消派发器与**所有**执行协程，并等它们收尾。
         *
         * ⚠️ `join()` 不能省：`cancel()` 是**异步**的，不 join 就返回会让
         *    `shutdown()` 的调用方以为"已经收尾完毕"，而任务还在从 PENDING 到
         *    CANCELLED 的路上（例如调用方紧接着去统计状态就会看到假的"仍在排队"）。
         *
         * ⚠️ 等的是 [queueJob]（本设备执行作用域的父 Job）而不是某一条协程：
         *    容量 > 1 时同时有多条执行协程，只取消"某一条"会漏掉其余在飞任务。
         *    父 Job 的 join 语义恰好是"等所有子协程结束"。
         *
         * 关停本队列：取消派发器、排空剩余条目并逐个交付终态。
         *
         * 【运行前提（写在这里，不写在测试里）】
         *   本方法依赖"已提交给调度器的 Runnable **最终会被执行**"。
         *   若上游调度器永不推进（例如测试里用了"只收不发"的 dispatcher），
         *   `queueJob.join()` 会**一直等待** —— 这是协程取消语义的固有前提，不是本类的缺陷。
         *   同理，一个**不响应取消**的任务（阻塞在不可中断的系统调用里）也会让 shutdown 等到它结束；
         *   那时"返回即全部终态"仍然是成立的，只是返回得晚。
         */
        suspend fun close() {
            channel.close()
            // 让停在提示上的派发器先醒一次，走"已关闭且已排空 ⇒ 收工"的正常出口。
            wakeup.getAndSet(CompletableDeferred())?.complete(Unit)
            queueJob.cancel()
            queueJob.join()

            // ⚠️⚠️⚠️ **排空与交付的责任必须落在 close() 自己身上**（2026-11 CI 间歇失败查出）。
            //
            //   反例时序（真实存在，不是理论）：
            //     1. `submit` 在线程 P 里建好队列，`queueScope.launch { … }` 只是**提交**了
            //        dispatcher，它还没被线程池真正执行（`launch` 不保证立刻开始）；
            //     2. 任务已 `trySend` 进 channel，`submit` 返回 ⇒ 调用方认为"已受理"；
            //     3. shutdown 在线程 M：`queueJob.cancel()`。此时 dispatcher **尚未进入协程体**
            //        ⇒ 协程体里的 `try/finally` **一次都不运行** ⇒ 下面那段"排空 channel"的
            //        兜底逻辑**根本不存在**；
            //     4. `join()` 正常返回（它只保证协程结束，不保证 channel 被排空）。
            //   ⇒ 任务永远留在 channel 里，`completion` 永不完成，调用方 `await` **永久挂起**：
            //      没有异常、没有日志，只有一个不返回的等待方。
            //
            //   ⚠️ `join()` 不能替代这一步：它是"协程结束了"，不是"队列里每个任务都交付了"。
            //   ⚠️ 幂等：`finishAsCancelled → deliverFinal` 按"通道是否已交付"判重，
            //      所以与 dispatcher finally 里那次排空**重复接手是安全的**（不会重复交付）。
            //   ⚠️ 顺序：`join()` 之后再排空 ⇒ dispatcher 已彻底结束，不存在两边同时取走同一条目。
            dispatching.getAndSet(null)?.let { finishAsCancelled(it) }
            while (true) {
                val left = channel.tryReceive().getOrNull() ?: break
                pending.decrementAndGet()
                finishAsCancelled(left)
            }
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
        val detail =
            buildMap {
                put("job", job.id)
                put("device", job.device.opaqueId)
                put("phase", phase)
                if (label.isNotEmpty()) put("label", label)
                startedAt?.let {
                    put(
                        "duration_ms",
                        (Instant.now(clock).toEpochMilli() - it.toEpochMilli()).toString(),
                    )
                }
                error?.let { put("error", it) }
            }
        sink.append(
            AuditRecord(
                at = Instant.now(clock),
                actor = job.actor,
                action = "job.$phase",
                // ⚠️ result 复用 [AuditResult] 的取值域，让外部工具能统一统计，
                //    而不是每个模块自造一套结果字符串。
                result =
                    when (phase) {
                        "failed" -> AuditResult.FAILED
                        "cancelled", "cancelled-before-start", "cancelled-cooperative",
                        "cancelled-at-shutdown",
                        -> AuditResult.SKIPPED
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
 *
 * ⚠️ **"请求了取消"必须体现在结果里**：执行中的任务体看到 [TaskContext.isCancelled]
 *    后通常**正常 return**（协作式退出，不抛异常）。若调度器只看"有没有抛异常"，
 *    这次取消就会被记成 SUCCESS —— 运维看到"我取消了，它显示成功"，
 *    而写路径上"已取消的写记为成功"会让 §9.5 的记账产生歧义。
 *    故调度器在任务体返回后会**再查一次**本标志：曾置位 ⇒ 记 [JobState.CANCELLED]
 *    （见 [JobScheduler] 内 DeviceQueue.runOne；审计相位 `cancelled-cooperative`）。
 *
 * ⚠️ 与"任务体自己抛 CancellationException"是**两条不同路径**，不要合并：
 *    后者（如体内 withTimeout 超时）记 [JobState.FAILED]，因为那是"任务失败"，
 *    不是"有人请求取消"。区分见 runOne 的 catch 分支。
 *
 * @return 是否受理了本次取消请求。false = 任务已到终态（取消来晚了，结果不会被改写）。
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
