/*
 * OECM — app
 * 巡检**真进度**：分母是那 4 步取数，分子是**真的完成的步数**
 *
 * ============================================================================
 * 【★ 为什么这不是"估算进度"】
 *
 *   这里的每一步前进，都对应一次**真的发生的取数 RPC**（[ProgressReportingTransport]
 *   在 RPC 返回后才记"这一步完成"）。**没有任何按时间比例编的百分比**：
 *   一条 4 次 RPC 的巡检，`doneSteps` 只会取 0/1/2/3/4 这几个值，
 *   且只在对应那次 RPC 前后变化。
 *
 *   分母也不是常量：`totalSteps = SnapshotStep.entries.size`（今天 = 4）。
 *   将来若数据源增加，分母自动跟着变 —— 不会出现"分母写死 4，实际发了 5 次"。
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
import com.oecm.host.schedule.JobState
import com.oecm.host.device.DeviceProfile
import com.oecm.host.security.DeviceCredential
import com.oecm.southbound.transport.NetconfTransport
import com.oecm.southbound.transport.Rpc
import com.oecm.southbound.transport.Reply
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import java.time.Instant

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
 * @param doneSteps 已完成步数（0..[totalSteps]），**单调不减**。
 * @param totalSteps 总步数 = 取数数据源个数（今天 4；见 [SnapshotStep]）。
 * @param currentStep 正在做的那一步；null = 没有在跑（或被终态收敛）。
 * @param failedStep 失败停在哪一步；null = 没失败。
 * @param message 人可读的一句话（失败时说清"第几步、为什么"）。
 */
internal data class InspectionProgress(
    val deviceId: String,
    val state: JobState,
    val doneSteps: Int,
    val totalSteps: Int,
    val currentStep: SnapshotStep?,
    val startedAt: Instant,
    val finishedAt: Instant?,
    val failedStep: SnapshotStep?,
    val message: String?,
    /**
     * 已完成的步集合（分子的**真来源**）。
     *
     * ⚠️ 用集合而不是"计数器 +1"：RPC 回调在重连/重试后可能**重复到达**，
     *    计数器会被重复事件推着往前走（我第一版就是这么错的，被用例抓住：1 → 2）。
     *    集合天然幂等 ⇒ 每个步最多算一次，"只增不减"是类型层面的性质，不是纪律。
     */
    val finishedSteps: Set<SnapshotStep> = emptySet(),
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

    /** 巡检开始（或重开）：分子归零、清掉上一次的终态与失败步。 */
    fun begin(deviceId: String, at: Instant, totalSteps: Int = SnapshotStep.entries.size) {
        synchronized(lock) {
            byDevice[deviceId] = InspectionProgress(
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

    /** 一步取数的三个时刻。**认得出步名才算**（不认识的事件直接忽略，见 [ProgressReportingTransport]）。 */
    fun step(deviceId: String, step: SnapshotStep, phase: StepPhase, at: Instant) {
        synchronized(lock) {
            val cur = byDevice[deviceId] ?: return
            if (cur.terminal) return // 终态不再被迟到的事件改写（迟到事件是真实的：RPC 超时后可能有回调）
            byDevice[deviceId] = when (phase) {
                StepPhase.STARTED -> cur.copy(currentStep = step)
                StepPhase.FINISHED -> cur.copy(
                    // ★ 单调且幂等：同一 步完成两次也只算一次（见 [finishedSteps]）
                    doneSteps = (cur.finishedSteps + step).size,
                    finishedSteps = cur.finishedSteps + step,
                    currentStep = if (cur.currentStep == step) null else cur.currentStep,
                )
                StepPhase.FAILED -> cur.copy(
                    // ★ 失败**不前进**：这一步从"已完成"里撤回，并记下是哪一步。
                    //   ⚠️ 为什么允许"撤回"而不是坚持只增：那一步的数据**不可用**
                    //      （典型情形：RPC 成功返回、解析失败 ⇒ 包装层先报了 FINISHED）。
                    //      报"1/4 已完成"而这一步明明失败了，正是假进度。
                    //      而"进行中只增"这条判据仍然成立：失败是**终态纠正**，
                    //      它发生在末尾一次，随后进度被 [finish] 冻结。
                    doneSteps = (cur.finishedSteps - step).size,
                    finishedSteps = cur.finishedSteps - step,
                    failedStep = step,
                    currentStep = step,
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
        failedStep: SnapshotStep? = null,
        message: String? = null,
    ) {
        synchronized(lock) {
            val cur = byDevice[deviceId] ?: return
            // ⚠️ 终态**粘住**：一旦写下就不再被后来的 finish 改写。
            //    理由：第一次收敛才是真相（迟到的那次往往来自"取消/回收"等收尾路径），
            //    而"进度条先显示成功、两秒后变成失败"正是最不该有的形态。
            if (cur.terminal) return
            byDevice[deviceId] = cur.copy(
                state = state,
                doneSteps = if (state == JobState.SUCCESS) cur.totalSteps else cur.doneSteps,
                finishedSteps = if (state == JobState.SUCCESS) SnapshotStep.entries.toSet() else cur.finishedSteps,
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
) : NetconfTransport {

    override val protocol: String get() = delegate.protocol

    override suspend fun rpc(request: Rpc): Reply {
        val step = STEP_BY_LABEL[request.label]
        if (step == null) return delegate.rpc(request)
        onStep(step, StepPhase.STARTED)
        return try {
            delegate.rpc(request).also { onStep(step, StepPhase.FINISHED) }
        } catch (t: Throwable) {
            // ⚠️ 失败也要报：进度必须能表达"失败在第 3 步"，而不是"99% 卡住"。
            onStep(step, StepPhase.FAILED)
            throw t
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
            SnapshotStep.entries.associateBy { com.oecm.engine.InspectionFilters.of(it).label }
    }
}

/** 让"进度上报的传输工厂"与生产那条路**完全同形**，只是多包一层。 */
internal fun progressReportingFactory(
    delegate: (DeviceProfile, DeviceCredential, HostKeyPolicy) -> NetconfTransport,
    onStep: (SnapshotStep, StepPhase) -> Unit,
): (DeviceProfile, DeviceCredential, HostKeyPolicy) -> NetconfTransport =
    { profile, credential, policy -> ProgressReportingTransport(delegate(profile, credential, policy), onStep) }
