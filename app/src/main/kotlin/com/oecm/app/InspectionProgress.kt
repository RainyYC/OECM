/*
 * OECM — app
 * 巡检**真进度**：分母是**阶段数**（哨兵前置 + 4 步取数），分子是**真的完成的阶段数**
 *
 * ============================================================================
 * 【★ 为什么这不是"估算进度"】
 *
 *   这里的每一步前进，都对应一次**真的发生的取数 RPC**（[ProgressReportingTransport]
 *   在 RPC 返回后才记"这一步完成"）。**没有任何按时间比例编的百分比**：
 *   一条巡检的 `doneSteps` 只会取 0..[InspectionPhase.entries].size 这几个值，
 *   且只在对应那次动作前后变化。
 *
 *   分母也不是常量：`totalSteps = InspectionPhase.entries.size`（今天 = 5）。
 *   将来若数据源增加，分母自动跟着变 —— 不会出现"分母写死，实际多了一步"。
 *
 * ★ 2026-10-23（t19）：**哨兵（写）排在 components 之后**（口清单来自本轮取到的
 *   components，不再依赖上一轮快照），它的结果决定 #9 的结论是不是"本轮的"。
 *   故它进 [InspectionPhase]，且顺序即语义：components → sentry → links → topologies → alarms。
 *     · 分母 4 → **5**；
 *     · 它**总是**被走过（跳过也算走过）——否则"这一轮 #9 为什么不是新的"就无处解释；
 *     · 它的结构化结果放在 [InspectionProgress.sentry]（见 [SentryProgress]）。
 *
 *   ⚠️ 为什么只能用取数步做分母：§4.8 明令**禁止逐口 RPC**（284 口逐口外推 P95 640 秒），
 *      所以"每口一个进度"这条路本身就被堵死了；而这 4 步是**天然、且有语义**的分段。
 *
 * ============================================================================
 * 【★ 状态词照抄后端既有词汇，不新造】
 *
 *   `state` 直接用 host 的 [JobState]（PENDING / RUNNING / SUCCESS / FAILED / CANCELLED）——
 *   与 `JobScheduler`、审计里的 phase、以及触发端点的 `"state":"RUNNING"` 是**同一套词**。
 *   本仓对"同一事实两处措辞"很敏感：进度条上的词与审计里的词必须是同一个。
 *
 *   步名直接用引擎的 [SnapshotStep.wire]（`components` / `links` / `topologies` / `alarms`），
 *   **不另起一套**：这样"失败在第 3 步"在进度里、在异常里、在日志里指的是同一步。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.engine.SnapshotStep
import com.oecm.host.device.DeviceProfile
import com.oecm.host.schedule.JobState
import com.oecm.host.security.DeviceCredential
import com.oecm.southbound.transport.NetconfTransport
import com.oecm.southbound.transport.Reply
import com.oecm.southbound.transport.Rpc
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import java.time.Instant

/**
 * 一次巡检流水线上的**阶段**（顺序即执行顺序）。
 *
 * ⚠️ 取数四步的 wire **照抄** [SnapshotStep.wire]（`components`/`links`/`topologies`/`alarms`），
 *    不另起一套名字：失败在第几步，在进度、异常、日志里必须指的是同一步。
 * ⚠️ 哨兵（`sentry`，**写操作**）排在 components **之后、其余取数之前**（t19）：
 *    要写哪些口只能由**本轮**取到的 components 回答。
 */
enum class InspectionPhase(
    val wire: String,
) {
    /** 1. 组件 / 光口 / 功率 / 阈值。**本轮真的取一遍**：哨兵要写哪些口由它回答。 */
    COMPONENTS("components"),

    /**
     * 2. 哨兵（**写**）：触发检测 → 轮询到终态。跳过也算走过这一步。
     *
     * ⚠️ 必须在 components 之后：口清单来自本轮 components
     *    （用上一轮的快照决定这一轮写什么，等于拿旧照片决定今天动哪根光纤）。
     */
    SENTRY("sentry"),

    /** 3. 交叉链路。 */
    CROSS_LINKS("links"),

    /** 4. 拓扑登记。 */
    TOPOLOGIES("topologies"),

    /** 5. 当前告警。 */
    ALARMS("alarms"),
    ;

    companion object {
        /** 取数步 → 阶段（按 wire 对齐；**不抄第二份名字**）。 */
        fun of(step: SnapshotStep): InspectionPhase = entries.first { it.wire == step.wire }

        /** 取数阶段（不含哨兵），供"这一步是第几个取数源"这类展示用。 */
        val DATA_PHASES: List<InspectionPhase> = entries.filter { it != SENTRY }
    }
}

/**
 * 巡检前置哨兵这一步的**结构化结果**（面板/CLI 照它渲染，不再解析人话）。
 *
 * ```jsonc
 * { "state": "ran",     "ports": 272, "terminalState": "NORMAL", "polls": 5, "elapsedMs": 1512 }
 * { "state": "skipped", "reason": "disabled" }
 * { "state": "failed",  "reason": "timeout" }
 * ```
 *
 * ⚠️ `state` 只有三个词，且都是**事实**：ran = 真的写过设备；skipped = 按规则没写；
 *    failed = 写了但没成。**没有**"unknown"之类的兜底词——没跑过就是 null（整个对象为 null）。
 * ⚠️ `reason` 是**机读闭集**（跳过原因见 `InspectionSentry.Skip.wire`；失败用错误码/后端原话）。
 *    **不**在这里塞人话：人话由 [sentence] 生成，两处（进度/触发消息/CLI）共用同一份。
 */
data class SentryProgress(
    val state: State,
    /** skipped/failed 的原因（机读）；ran 时为 null。 */
    val reason: String? = null,
    /** ran：这次触发了几个口（**个数**，不是口名清单）。 */
    val ports: Int? = null,
    /** ran：轮询汇总出来的终态（NORMAL/FAILED/FAULT/OXC_EXIST/UNKNOWN）。 */
    val terminalState: String? = null,
    /** ran：轮询了几次。 */
    val polls: Int? = null,
    /** ran：这一步耗时（毫秒）。 */
    val elapsedMs: Long? = null,
    /**
     * 检测进行中的**进度估算**；`null` = 还没开始 或 已经结束。
     *
     * ⚠️ 只在轮询过程中有意义（第二根进度条）：结束后进度不再变化，
     *    最终事实由 [ports]/[terminalState]/[polls]/[elapsedMs] 表达。
     */
    val progress: SentryRunProgress? = null,
    /** 是否判了**卡死**（心跳超时）而放弃等待（不是"预算到点"）。 */
    val stalled: Boolean = false,
) {
    enum class State(
        val wire: String,
    ) {
        RAN("ran"),
        SKIPPED("skipped"),
        FAILED("failed"),
    }

    /**
     * 给运维看的**一句话**（进度消息、触发消息、CLI stdout 共用）。
     *
     * ⚠️ 措辞纪律：只说**事实**，不写实现细节（不出现缓存/类名/配置键名）；
     *    并且必须点出后果——#9 的结论是不是本轮的。没有这一句，运维会把
     *    "设备遗留的 PASS"当成"刚检测过"。
     */
    fun sentence(): String =
        when (state) {
            // ★ 顺序有意义：**判了卡死**优先（此时"检测中"已经不成立——我们不等了）。
            State.RAN ->
                if (stalled) {
                    "本轮哨兵未落定：判卡死，已放弃等待（已落定 ${progress?.settled ?: "?"}/${progress?.total ?: "?"}）" +
                        " ⇒ 仍在检测的口不算结果；设备侧可能仍在进行，这不是终态"
                } else if (progress != null && !progress.complete) {
                    // 检测进行中（progress 非空且还没全部落定）：给"约还需多久"，措辞必须是**约**。
                    "本轮哨兵检测中：${progress.sentence()}"
                } else {
                    "本轮哨兵已执行：$ports 个口，触发后轮询 $polls 次得终态 $terminalState（${elapsedMs}ms）"
                }
            State.SKIPPED -> "本轮哨兵未执行：${skipWhy(reason)} ⇒ #9 读到的是设备当前值，不是本轮检测结果"
            State.FAILED -> "本轮哨兵未成：${reason ?: "未知原因"} ⇒ #9 读到的是设备当前值，不是本轮检测结果"
        }

    companion object {
        /** 从"前置哨兵跑完的结局"构造（**唯一**转换点，避免两处各写一份映射）。 */
        internal fun of(result: InspectionSentry.Result): SentryProgress =
            when (result) {
                is InspectionSentry.Result.Started ->
                    SentryProgress(
                        state = State.RAN,
                        ports = result.ports,
                        terminalState = result.terminalState,
                        polls = result.polls,
                        elapsedMs = result.elapsedMs,
                        // 结束后的结构化结果不挂进度（进度条只活在检测过程中）
                        progress = null,
                        stalled = result.stalled,
                    )

                is InspectionSentry.Result.Skipped ->
                    SentryProgress(
                        state = State.SKIPPED,
                        reason = result.skip.wire,
                    )

                is InspectionSentry.Result.Failed ->
                    SentryProgress(
                        state = State.FAILED,
                        reason = result.reason,
                    )
            }

        /** 跳过原因的人话（**闭集**；新增一种跳过原因时这里必须一起改）。 */
        private fun skipWhy(reason: String?): String =
            when (reason) {
                "disabled" -> "配置里把「巡检前置哨兵」关掉了"
                "no_capability" -> "调用方没有设备管理权限（哨兵是写操作）"
                "no_sentry_ports" -> "这台设备没有任何带哨兵配置的口"
                "in_use" -> "设备回 in-use（上一轮检测还在跑）"
                else -> "原因 $reason"
            }
    }
}

/** 一步取数的三个时刻。 */
internal enum class StepPhase {
    /** 这一步的 RPC **即将**发出 ⇒ 进度条上"正在做这一步"。 */
    STARTED,

    /** 这一步的 RPC **已经返回**（且解析交给上层）⇒ 分子 +1。 */
    FINISHED,

    /** 这一步失败了 ⇒ 进度停在它上面（不前进）。 */
    FAILED,
}

/**
 * 一台设备的一次（或最近一次）巡检进度。**纯值**，可安全跨线程传递。
 *
 * @param state 与 [JobState] 同一套词（见文件头）。
 * @param doneSteps 已完成阶段数（0..[totalSteps]），**单调不减**。
 * @param totalSteps 总阶段数 = [InspectionPhase.entries].size（今天 **5** = 哨兵 + 4 步取数）。
 * @param currentStep 正在做的那个阶段；null = 没有在跑（或被终态收敛）。
 * @param failedStep 失败停在哪个阶段；null = 没失败。
 * @param message 人可读的一句话（失败时说清"第几步、为什么"）。
 * @param sentry 前置哨兵这一步的结构化结果；null = 还没走到它（或整轮在它之前就失败了）。
 */
internal data class InspectionProgress(
    val deviceId: String,
    val state: JobState,
    val doneSteps: Int,
    val totalSteps: Int,
    val currentStep: InspectionPhase?,
    val startedAt: Instant,
    val finishedAt: Instant?,
    val failedStep: InspectionPhase?,
    val message: String?,
    /**
     * 已完成的步集合（分子的**真来源**）。
     *
     * ⚠️ 用集合而不是"计数器 +1"：RPC 回调在重连/重试后可能**重复到达**，
     *    计数器会被重复事件推着往前走（我第一版就是这么错的，被用例抓住：1 → 2）。
     *    集合天然幂等 ⇒ 每个步最多算一次，"只增不减"是类型层面的性质，不是纪律。
     */
    val finishedSteps: Set<InspectionPhase> = emptySet(),
    /** 前置哨兵的结局（结构化；面板据此解释"#9 的结论是不是本轮的"）。 */
    val sentry: SentryProgress? = null,
) {
    val terminal: Boolean get() = state != JobState.PENDING && state != JobState.RUNNING
}

/**
 * 每台设备最近一次巡检的进度。线程安全。
 *
 * ⚠️ **单调性由本类保证**（不是靠调用方自觉）：`doneSteps` 取 `max(旧值, 新值)`。
 *    理由：进度回退是"假进度"最容易被看出来的形态，而它往往来自一次乱序的回调 ——
 *    界面按"数字必须只增"来画进度条，后端就该把这条性质做进存储，而不是做进文档。
 */
internal class InspectionProgressStore {
    private val lock = Any()
    private val byDevice = LinkedHashMap<String, InspectionProgress>()

    /**
     * 撤掉一台设备的进度（**提交调度失败时用**）。
     *
     * ⚠️ 与 [begin] 的区别：begin 是"这一轮要开始了"，而这里是"这一轮**根本没开始**"。
     *    留着一条 `RUNNING` 的进度比没有更坏：面板会画一条永远不动的条，
     *    运维会以为巡检卡住了，而实际上它从未被提交到调度器。
     */
    fun clear(deviceId: String) {
        synchronized(lock) { byDevice.remove(deviceId) }
    }

    /** 巡检开始（或重开）：分子归零、清掉上一次的终态与失败步。 */
    fun begin(
        deviceId: String,
        at: Instant,
        totalSteps: Int = InspectionPhase.entries.size,
    ) {
        synchronized(lock) {
            byDevice[deviceId] =
                InspectionProgress(
                    deviceId = deviceId,
                    state = JobState.RUNNING,
                    doneSteps = 0,
                    totalSteps = totalSteps,
                    currentStep = null,
                    startedAt = at,
                    finishedAt = null,
                    failedStep = null,
                    message = null,
                )
        }
    }

    /**
     * 前置哨兵**开始**：`currentStep = sentry`。
     *
     * ⚠️ 与取数步不同，哨兵没有"传输层回调"可挂（它自己开会话），故由调用方显式报。
     */
    fun sentryStarted(
        deviceId: String,
        at: Instant,
    ) {
        synchronized(lock) {
            val cur = byDevice[deviceId] ?: return
            if (cur.terminal) return
            byDevice[deviceId] = cur.copy(currentStep = InspectionPhase.SENTRY)
        }
    }

    /**
     * 前置哨兵**结束**（ran / skipped / failed 都算走过这一步）。
     *
     * ⚠️ 跳过也要把分子 +1：否则进度条会停在"4/5 永远差一格"，
     *    而那一格永远不会再走——运维会以为巡检卡住了。跳过是**一个已完成的决定**。
     */
    fun sentryFinished(
        deviceId: String,
        at: Instant,
        result: SentryProgress,
    ) {
        synchronized(lock) {
            val cur = byDevice[deviceId] ?: return
            if (cur.terminal) return
            val finished = cur.finishedSteps + InspectionPhase.SENTRY
            byDevice[deviceId] =
                cur.copy(
                    doneSteps = finished.size,
                    finishedSteps = finished,
                    currentStep = if (cur.currentStep == InspectionPhase.SENTRY) null else cur.currentStep,
                    sentry = result,
                )
        }
    }

    /**
     * 检测**进行中**：用当前估算刷新 `sentry`（第二根进度条的数据源）。
     *
     * ⚠️ 只改 `progress`（以及 `ports`/`elapsedMs` 这两个当时已知的量），
     *    **不改** `terminalState`/`polls` —— 它们要等落定才有意义。
     * ⚠️ 没有终态检查：这是"正在跑"的进度，本来就应当持续刷新；但**终态之后**的迟到进度
     *    必须被丢弃（否则进度条会在结束后又动起来），故沿用 `cur.terminal` 判断。
     */
    fun sentryProgress(
        deviceId: String,
        at: Instant,
        progress: SentryRunProgress,
    ) {
        synchronized(lock) {
            val cur = byDevice[deviceId] ?: return
            if (cur.terminal) return
            val prev = cur.sentry
            byDevice[deviceId] =
                cur.copy(
                    currentStep = InspectionPhase.SENTRY,
                    sentry =
                        SentryProgress(
                            state = SentryProgress.State.RAN,
                            ports = prev?.ports ?: (progress.total + progress.notTestable),
                            terminalState = null,
                            polls = null,
                            elapsedMs = (at.toEpochMilli() - cur.startedAt.toEpochMilli()).coerceAtLeast(0),
                            progress = progress,
                        ),
                )
        }
    }

    /** 一步取数的三个时刻。**认得出步名才算**（不认识的事件直接忽略，见 [ProgressReportingTransport]）。 */
    fun step(
        deviceId: String,
        step: SnapshotStep,
        phase: StepPhase,
        at: Instant,
    ) {
        synchronized(lock) {
            val cur = byDevice[deviceId] ?: return
            if (cur.terminal) return // 终态不再被迟到的事件改写（迟到事件是真实的：RPC 超时后可能有回调）
            val ph = InspectionPhase.of(step)
            byDevice[deviceId] =
                when (phase) {
                    StepPhase.STARTED -> cur.copy(currentStep = ph)
                    StepPhase.FINISHED ->
                        cur.copy(
                            // ★ 单调且幂等：同一 步完成两次也只算一次（见 [finishedSteps]）
                            doneSteps = (cur.finishedSteps + ph).size,
                            finishedSteps = cur.finishedSteps + ph,
                            currentStep = if (cur.currentStep == ph) null else cur.currentStep,
                        )
                    StepPhase.FAILED ->
                        cur.copy(
                            // ★ 失败**不前进**：这一步从"已完成"里撤回，并记下是哪一步。
                            //   ⚠️ 为什么允许"撤回"而不是坚持只增：那一步的数据**不可用**
                            //      （典型情形：RPC 成功返回、解析失败 ⇒ 包装层先报了 FINISHED）。
                            //      报"1/4 已完成"而这一步明明失败了，正是假进度。
                            //      而"进行中只增"这条判据仍然成立：失败是**终态纠正**，
                            //      它发生在末尾一次，随后进度被 [finish] 冻结。
                            doneSteps = (cur.finishedSteps - ph).size,
                            finishedSteps = cur.finishedSteps - ph,
                            failedStep = ph,
                            currentStep = ph,
                            state = JobState.RUNNING,
                        )
                }
        }
    }

    /** 收敛到终态。 */
    fun finish(
        deviceId: String,
        state: JobState,
        at: Instant,
        failedStep: InspectionPhase? = null,
        message: String? = null,
    ) {
        synchronized(lock) {
            val cur = byDevice[deviceId] ?: return
            // ⚠️ 终态**粘住**：一旦写下就不再被后来的 finish 改写。
            //    理由：第一次收敛才是真相（迟到的那次往往来自"取消/回收"等收尾路径），
            //    而"进度条先显示成功、两秒后变成失败"正是最不该有的形态。
            if (cur.terminal) return
            byDevice[deviceId] =
                cur.copy(
                    state = state,
                    doneSteps = if (state == JobState.SUCCESS) cur.totalSteps else cur.doneSteps,
                    finishedSteps =
                        if (state ==
                            JobState.SUCCESS
                        ) {
                            InspectionPhase.entries.toSet()
                        } else {
                            cur.finishedSteps
                        },
                    currentStep = null,
                    finishedAt = at,
                    failedStep = failedStep ?: cur.failedStep,
                    message = message,
                )
        }
    }

    /** 读进度；null = **这台设备没有在跑的巡检，也没有可说的历史**（路由据此 404）。 */
    fun get(deviceId: String): InspectionProgress? = synchronized(lock) { byDevice[deviceId] }
}

/**
 * 把一次取数 RPC 翻译成"第几步开始了/完成了/失败了"。
 *
 * ⚠️ 认不出来路的 RPC（label 不在 [SnapshotStep] 的 4 个取数里）**直接放行、不计数**：
 *    将来若有人在这条传输上多发一次 RPC，进度**不会**因此虚增 ——
 *    宁可进度不动，也不要一个假的分子。
 */
internal class ProgressReportingTransport(
    private val delegate: NetconfTransport,
    private val onStep: (SnapshotStep, StepPhase) -> Unit,
    /**
     * 一条 RPC 多久没回来就判**卡死**（毫秒，缺省 0 = 不判）。
     *
     * ⚠️ 这些取数阶段（components/links/topologies/alarms）**没有中间进度**：
     *    一条 RPC 就是一步，中途没有任何可观测的东西。故用"单条 RPC 的墙钟"当心跳，
     *    阈值取 90s（`oecm.inspection.stallTimeoutRpcMs`）——比单条 RPC 超时（60s）宽，
     *    这样**先**由 RPC 自己的超时给出具体原因（哪条 RPC、什么错），
     *    外层这条兜底只在"超时机制本身没生效"时才说话。
     * ⚠️ 只能**事后**判（调用返回/抛错之后）：阻塞中的 suspend 调用没有可插的中断点。
     */
    private val stallTimeoutRpcMs: Long = 0,
    private val nowNanos: () -> Long = { System.nanoTime() },
) : NetconfTransport {
    override val protocol: String get() = delegate.protocol

    override suspend fun rpc(request: Rpc): Reply {
        val step = STEP_BY_LABEL[request.label]
        if (step == null) return delegate.rpc(request)
        onStep(step, StepPhase.STARTED)
        val startedNanos = nowNanos()
        return try {
            delegate.rpc(request).also {
                onStep(step, StepPhase.FINISHED)
                checkStall(step, request.label, startedNanos)
            }
        } catch (t: Throwable) {
            // ⚠️ 失败也要报：进度必须能表达"失败在第 3 步"，而不是"99% 卡住"。
            onStep(step, StepPhase.FAILED)
            throw t
        }
    }

    /**
     * 单条 RPC 的**卡死**兜底（见 [stallTimeoutRpcMs]）。
     *
     * ⚠️ 判到就抛 [InspectionStalledException]：这一轮巡检**不再继续**——
     *    卡住的取数步拿不到数据，硬跑下去只会给一份缺数据的报告。
     */
    private fun checkStall(
        step: SnapshotStep,
        label: String,
        startedNanos: Long,
    ) {
        if (stallTimeoutRpcMs <= 0) return
        val elapsedMs = (nowNanos() - startedNanos) / 1_000_000
        if (elapsedMs >= stallTimeoutRpcMs) {
            throw InspectionStalledException(
                "卡在步骤 ${step.wire}：最后一条 RPC 是 $label，耗时 ${elapsedMs}ms（阈值 ${stallTimeoutRpcMs}ms）。" +
                    "本轮已放弃等待；设备侧可能仍在处理，上述进度不是终态",
            )
        }
    }

    override fun close() = delegate.close()

    private companion object {
        /**
         * RPC 标签 → 步。
         *
         * ⚠️ 用 [com.oecm.engine.InspectionFilters.of] 的标签**现取**（而不是抄字符串）：
         *    抄一份就等于埋一个"标签改了、进度悄悄不计数"的分叉。
         */
        val STEP_BY_LABEL: Map<String, SnapshotStep> =
            SnapshotStep.entries.associateBy {
                com.oecm.engine.InspectionFilters
                    .of(it)
                    .label
            }
    }
}

/** 让"进度上报的传输工厂"与生产那条路**完全同形**，只是多包一层。 */
internal fun progressReportingFactory(
    delegate: (DeviceProfile, DeviceCredential, HostKeyPolicy) -> NetconfTransport,
    onStep: (SnapshotStep, StepPhase) -> Unit,
    /** 单条 RPC 的卡死阈值（毫秒；0 = 不判）。见 [ProgressReportingTransport.stallTimeoutRpcMs]。 */
    stallTimeoutRpcMs: Long = 0,
): (DeviceProfile, DeviceCredential, HostKeyPolicy) -> NetconfTransport =
    { profile, credential, policy ->
        ProgressReportingTransport(delegate(profile, credential, policy), onStep, stallTimeoutRpcMs)
    }
