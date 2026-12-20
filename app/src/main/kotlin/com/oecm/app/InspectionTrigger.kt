/*
 * OECM — app
 * 巡检触发服务：把"跑一次巡检"变成可调用、可限流、可审计的一次操作
 *
 * ============================================================================
 * 【本笔的范围：只做【人】的直接触发】
 *
 *   用户已拍定：同设备同时只允许一次（在跑 ⇒ 409）；一个可配的最短间隔（太快 ⇒ 429）。
 *   **审批链不在本笔**（t63 在设计中）。故这条路径只服务"人已在场"的触发
 *   （令牌属于 human 来源），Agent 触发要等审批链落地后再接。
 *
 * ============================================================================
 * 【不做第二份闸口：一切都经过 InspectionRunner】
 *
 *   本类**不碰**设备档案、白名单、凭据、传输层——它只做四件事：
 *     ① 限流判定（单飞 / 最短间隔）；② 异步提交；③ 记录结果；④ 落审计。
 *   真正"跑一次巡检"是 [InspectionRunner.inspect]，与 CLI 逐字同一份实现。
 *   ⇒ 任何试图从这条路径绕过准入闸的想法，都得先绕过 [InspectionRunner]，
 *     而那意味着自己重建档案+白名单+凭据+传输层（复制必然分叉）。
 *
 * ============================================================================
 * 【为什么复用 JobScheduler，而不是自己写一把锁】
 *
 *   `host` 的 [com.oecm.host.schedule.JobScheduler] 已经给了我们要的三件事：
 *     · **每设备串行**（deviceCapacity 默认 1 = §6.4 严格串行）⇒ 天然的"单飞"底座；
 *     · `submit` **不阻塞**（立即返回 Job 句柄）⇒ 异步与"立即返回"；
 *     · 任务状态迁移**已落审计**，且 `shutdown` 回收已被 t53 修过。
 *   ⚠️ 但它的"串行"是**排队**语义：第二次提交会排队，而不是被拒绝。
 *     用户的裁定是"在跑就 409"，所以**拒绝必须发生在提交之前**——
 *     这就是本类那本 [inFlight] 账本的唯一职责（它在锁内判+记，故两个并发触发里
 *     必然只有一个拿到 409 之外的结局）。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.audit.Actor
import com.oecm.host.audit.AuditRecord
import com.oecm.host.audit.Subject
import com.oecm.host.device.DeviceProfile
import com.oecm.host.schedule.Job
import com.oecm.host.schedule.JobState
import com.oecm.host.security.DeviceCredential
import com.oecm.host.web.AuthenticatedCaller
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.transport.NetconfTransport
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** 一次触发请求的结局（HTTP 层据此选状态码）。 */
internal sealed interface TriggerResult {
    /** 已受理（任务在后台跑）。 */
    data class Accepted(
        val deviceId: String,
        val jobId: String,
        val startedAt: Instant,
    ) : TriggerResult

    /** 该设备**正在跑**（同设备同时只允许一次）⇒ 409。 */
    data class Busy(
        val deviceId: String,
        val jobId: String,
        val by: String,
        val startedAt: Instant,
    ) : TriggerResult

    /** 距上次触发**太近**（最短间隔未到）⇒ 429。 */
    data class TooSoon(
        val deviceId: String,
        val retryAfterMillis: Long,
    ) : TriggerResult
}

/** 可轮询的状态：**失败也有明确结果**（"提交了但永远不知道结果"是不允许的）。 */
internal sealed interface TriggerStatus {
    data class Running(
        val deviceId: String,
        val jobId: String,
        val by: String,
        val startedAt: Instant,
    ) : TriggerStatus

    /**
     * 已到终态。
     *
     * @param ok 巡检查到东西（`Reported`）时为 true —— ⚠️ 报告里**有 FAIL 也算 true**：
     *           FAIL 是业务结论（"查了，有问题"），不是"这次触发失败"。
     * @param message 人可读的一句话：成功给报告条数，失败/拒绝给原因与处置方向。
     */
    data class Finished(
        val deviceId: String,
        val jobId: String,
        val by: String,
        val startedAt: Instant,
        val finishedAt: Instant,
        val ok: Boolean,
        val message: String,
    ) : TriggerStatus
}

/**
 * 巡检触发服务。线程安全。
 *
 * @param minIntervalMillis 同设备两次触发的**最短间隔**（0 = 不限）。
 *        取自配置 [ConfigKeys.INSPECTION_MIN_INTERVAL_MS]，默认 0。
 * @param runner 真正跑巡检的入口（默认 [InspectionRunner.inspect]；测试注入用）。
 */
internal class InspectionTrigger(
    private val config: AppConfig,
    /** 运行期取用 AppRuntime（装配期还没有它：HTTP 面要在 runtime 之前建）。 */
    private val runtimeProvider: () -> AppRuntime,
    /** 凭据引用的取值环境（与 CLI 同源：`check run` 也是从 env 取引用）。 */
    private val env: Map<String, String>,
    minIntervalOverride: Long? = null,
    private val clock: Clock = Clock.systemUTC(),
    /**
     * 真正跑巡检的那一步。默认 = [InspectionRunner.inspect]（**唯一**生产实现）。
     *
     * ⚠️ 留成参数只为**可确定性测试**：409（在飞）要求"第一次真的还在跑"，
     *    429（间隔）要求"第一次立刻结束"——两者都不能靠 sleep 去碰运气。
     *    生产路径永远用默认值 ⇒ 闸口不会被替换掉。
     *
     * 取数传输的构造覆盖（测试用；null = 用生产默认）。
     *
     * ⚠️ 留成参数只为**可确定性测试**：要证明"进度真的跟着那 4 步走"，
     *    测试需要一个**可以在两步之间被卡住**的取数替身（不靠 sleep 撑节奏）。
     *    生产路径永远用默认值 ⇒ 闸口不会被替换掉。
     */
    transportFactoryOverride: ((DeviceProfile, DeviceCredential, HostKeyPolicy) -> NetconfTransport)? = null,
    /**
     * 整个"跑一次巡检"的替身（测试用；null = 用生产默认）。
     *
     * ⚠️ 生产路径永远用默认值：默认值 = [InspectionRunner.inspect]（唯一生产实现），
     *    并挂上**真进度**上报。
     */
    pipelineOverride: ((AuthenticatedCaller, String, (String) -> Unit, (String) -> Unit) -> InspectionOutcome)? = null,
) {
    /** 每台设备最近一次巡检的**真进度**（读进度路由从这里读）。 */
    val progress = InspectionProgressStore()

    /** 生产默认 = 真实 SSH 传输（**唯一**生产实现）。 */
    private val transportFactory: (DeviceProfile, DeviceCredential, HostKeyPolicy) -> NetconfTransport =
        transportFactoryOverride
            ?: { profile, credential, policy -> CheckRunCommand.buildTransport(profile, credential, policy) }

    /** 生产默认 = 走唯一那条闸口，并挂**真进度**上报。 */
    private val pipeline: (AuthenticatedCaller, String, (String) -> Unit, (String) -> Unit) -> InspectionOutcome =
        pipelineOverride ?: { caller, id, out, err ->
            InspectionRunner.inspect(
                config,
                runtimeProvider(),
                id,
                false,
                env,
                out,
                err,
                clock,
                // ★ 运行期目录：否则「刚加的设备」在这条真执行路径上看不见
                catalog = runtimeProvider().deviceCatalog,
                // ★★ 真进度：每一步取数的开始/完成/失败都落在进度库上
                onStep = { step, phase -> progress.step(id, step, phase, Instant.now(clock)) },
                transportFactory = transportFactory,
                // ★ 前置哨兵是**写操作**：只有同时具备 device.manage 的调用方才做（见 InspectionSentry）
                caller = caller,
                // ★ 哨兵也是流水线上的一步（排在取数之前）：进度里要能看到"正在做哨兵"，
                //   结束后要带上结构化结果——否则运维无法判断"这一轮的 #9 是不是刚检测出来的"。
                onSentryStart = { progress.sentryStarted(id, Instant.now(clock)) },
                onSentry = { result -> progress.sentryFinished(id, Instant.now(clock), SentryProgress.of(result)) },
                // ★ 检测**进行中**：每次轮询刷新一次进度（第二根进度条的数据源）。
                onSentryProgress = { p -> progress.sentryProgress(id, Instant.now(clock), p) },
            )
        }

    /** 最短间隔：默认取配置；构造时显式给了就以它为准（测试用来把 429 变成确定性的）。 */
    private val minIntervalMillis: Long = minIntervalOverride ?: config.inspectionMinIntervalMs

    private val lock = Any()

    /** 在飞的触发：设备 id → 那次触发的记载。**唯一**的单飞判据。 */
    private val inFlight = LinkedHashMap<String, Flight>()

    /** 最近一次**被受理**的时刻（间隔判据）。 */
    private val lastAcceptedAt = ConcurrentHashMap<String, Instant>()

    /** 每设备最近一次触发的状态（供轮询；内存态，重启即清）。 */
    private val statuses = ConcurrentHashMap<String, TriggerStatus>()

    private data class Flight(
        val jobId: String,
        val by: String,
        val startedAt: Instant,
        /** 自由文本（reason）只带**长度**进审计；正文不落库（契约 §6）。 */
        val reasonLength: Int,
        /** 审批引用：本笔是"Agent 获批后执行"时那条申请 id；人直接触发时为 null。 */
        val approvalRef: String?,
    )

    /**
     * **只判定、不提交**：现在能不能触发这台设备？
     *
     * @return null = 可以；[TriggerResult.Busy] / [TriggerResult.TooSoon] = 现在不行（原因与状态码都在这）。
     *
     * ⚠️ 存在的理由（契约 §3.4 的执行顺序）：`/execute` 要先确认"设备现在打得动"，
     *    再去 `claim` 消费那张**单次票**。否则设备正在跑（409）会把票烧掉 ——
     *    而"设备忙"不是申请人的错，票该留给他。⚠️ 这与"执行失败不归还"**不矛盾**：
     *    那条说的是**已经跑起来之后**的失败（分不清设备有没有被碰到）；"设备忙"根本没开始跑。
     * ⚠️ 与 [trigger] 之间存在一个极小的 TOCTOU 窗口（precheck 之后、claim 之前别人抢了位）
     *    —— 那个极窄窗口里票会被烧掉，且**留审计**。契约里从不把限流当安全边界。
     */
    fun precheck(deviceId: String): TriggerResult? =
        synchronized(lock) {
            val running = inFlight[deviceId]
            if (running != null) {
                return@synchronized TriggerResult.Busy(deviceId, running.jobId, running.by, running.startedAt)
            }
            val last = lastAcceptedAt[deviceId]
            if (last != null && minIntervalMillis > 0) {
                val elapsed = Instant.now(clock).toEpochMilli() - last.toEpochMilli()
                if (elapsed < minIntervalMillis) {
                    return@synchronized TriggerResult.TooSoon(deviceId, minIntervalMillis - elapsed)
                }
            }
            null
        }

    /**
     * 触发一次巡检。
     *
     * ⚠️ **判定是同步的**（在锁内）：HTTP 线程立刻知道 409/429/受理，任务在后台跑。
     *    这样"同设备并发触发 ⇒ 只有一个被受理"是**确定性**的（不靠 sleep/重试）。
     */
    fun trigger(
        deviceId: String,
        caller: AuthenticatedCaller,
        reasonLength: Int = 0,
        /** 审批引用（契约 §6 的 `approval_ref`）：Agent 获批执行时带那条申请 id。 */
        approvalRef: String? = null,
    ): TriggerResult {
        val actor = Actor(Subject.User(caller.userId))
        val by = "${caller.subjectId}(${caller.source.wire})"
        val now = Instant.now(clock)

        val decision: TriggerResult =
            synchronized(lock) {
                val running = inFlight[deviceId]
                if (running != null) {
                    return@synchronized TriggerResult.Busy(deviceId, running.jobId, running.by, running.startedAt)
                }
                val last = lastAcceptedAt[deviceId]
                if (last != null && minIntervalMillis > 0) {
                    val elapsed = now.toEpochMilli() - last.toEpochMilli()
                    if (elapsed < minIntervalMillis) {
                        return@synchronized TriggerResult.TooSoon(deviceId, minIntervalMillis - elapsed)
                    }
                }
                lastAcceptedAt[deviceId] = now
                // 先占坑再提交：提交是异步的，若先提交再记账，另一个线程可能插到中间看到"没人跑"。
                val placeholder =
                    Flight(
                        jobId = "(提交中)",
                        by = by,
                        startedAt = now,
                        reasonLength = reasonLength,
                        approvalRef = approvalRef,
                    )
                inFlight[deviceId] = placeholder
                statuses[deviceId] = TriggerStatus.Running(deviceId, "(提交中)", by, now)
                TriggerResult.Accepted(deviceId, "(提交中)", now)
            }

        // 被拒绝的两种情形：留痕（refused 也要进审计，见 §9.1 与 t53 的纪律）
        if (decision is TriggerResult.Busy) {
            audit(
                caller,
                "busy",
                approvalRef,
                "device" to deviceId,
                "jobId" to decision.jobId,
                "by" to decision.by,
                "reasonLength" to reasonLength.toString(),
            )
            return decision
        }
        if (decision is TriggerResult.TooSoon) {
            audit(
                caller,
                "too_soon",
                approvalRef,
                "device" to deviceId,
                "retryAfterMillis" to decision.retryAfterMillis.toString(),
                "minIntervalMillis" to minIntervalMillis.toString(),
                "reasonLength" to reasonLength.toString(),
            )
            return decision
        }

        val accepted = decision as TriggerResult.Accepted
        progress.begin(deviceId, now)
        // ⚠️⚠️ 提交本身可能抛（调度器已关闭 = 进程在关；队列满 = 资源耗尽）。
        //    上面的 `(提交中)` 是**先占坑后提交**（防并发插入），所以提交失败时
        //    必须把坑清掉：否则这台设备此后一直 `Busy`，直到进程重启。
        //    症状极难查——接口说"有巡检在跑"，而实际什么都没跑。
        val job: Job =
            try {
                runtimeProvider().scheduler.submit(
                    device = DeviceRef(deviceId),
                    actor = actor,
                    label = "inspection:$deviceId",
                ) {
                    runOnce(deviceId, caller, now, reasonLength, approvalRef)
                }
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                synchronized(lock) {
                    // 只清**属于本次请求**的占位：并发下别人可能已经接手这台设备。
                    val cur = inFlight[deviceId]
                    if (cur != null && cur.jobId == accepted.jobId) {
                        inFlight.remove(deviceId)
                        statuses.remove(deviceId)
                    }
                }
                // 失败也要留痕（§9.1）：否则"点了巡检但没跑"在审计里是一片空白。
                audit(
                    caller,
                    "submit_failed",
                    approvalRef,
                    "device" to deviceId,
                    "error" to (t.javaClass.simpleName + ": " + t.message),
                    "reasonLength" to reasonLength.toString(),
                )
                // 进度也要回到"没在跑"：否则面板会显示一条永远不动的进度。
                progress.clear(deviceId)
                return TriggerResult.Busy(deviceId, accepted.jobId, by, now)
            }
        synchronized(lock) {
            inFlight[deviceId] = Flight(job.id, by, now, reasonLength, approvalRef)
            statuses[deviceId] = TriggerStatus.Running(deviceId, job.id, by, now)
        }
        audit(
            caller,
            "accepted",
            approvalRef,
            "device" to deviceId,
            "jobId" to job.id,
            "reasonLength" to reasonLength.toString(),
        )
        return TriggerResult.Accepted(deviceId, job.id, now)
    }

    /**
     * 记录一次**未进入触发流程**的拒绝（路由侧的 404：档案里没有 / 不在白名单）。
     *
     * @param reason 形如 `unknown_device:NotWhitelisted` —— 取值受限于枚举名，
     *               **不是**自由文本（契约 §4.3 的"取值"那条）。
     */
    fun auditRefusal(
        deviceId: String,
        caller: AuthenticatedCaller,
        reason: String,
        reasonLength: Int,
    ) {
        audit(
            // ⚠️ approvalRef 显式给 null：这条是**路由侧**的 404 留痕，不属于任何一次批准执行。
            caller,
            "refused",
            null,
            "device" to deviceId,
            "reason" to reason,
            "reasonLength" to reasonLength.toString(),
        )
    }

    /** 当前设备目录（路由做预检时用同一个视图，避免「预检看得见、执行看不见」）。 */
    fun catalog(): DeviceCatalog = runtimeProvider().deviceCatalog

    /** 最近一次触发的状态（没触发过 ⇒ null）。 */
    fun status(deviceId: String): TriggerStatus? = statuses[deviceId]

    /** 当前是否在跑（观测/测试用）。 */
    fun isRunning(deviceId: String): Boolean = synchronized(lock) { inFlight.containsKey(deviceId) }

    // ========================================================================
    // 任务体：跑巡检 + 记账 + 落审计
    // ========================================================================

    private fun runOnce(
        deviceId: String,
        caller: AuthenticatedCaller,
        startedAt: Instant,
        reasonLength: Int,
        approvalRef: String?,
    ) {
        val out = StringBuilder()
        val err = StringBuilder()
        var ok = false
        var message = ""
        var failedStep: InspectionPhase? = null
        try {
            // ⚠️ useMockDevice 恒 false：远程可达的面绝不能走"不校验信任锚"那条路。
            val outcome = pipeline(caller, deviceId, { out.appendLine(it) }, { err.appendLine(it) })
            when (outcome) {
                is InspectionOutcome.Reported -> {
                    ok = true
                    val fails =
                        outcome.report.reports.sumOf { r ->
                            r.results.count {
                                it.status ==
                                    com.oecm.southbound.model.CheckStatus.FAIL
                            }
                        }
                    message = "巡检完成：${outcome.report.reports.size} 项结论，其中 FAIL=$fails"
                }
                is InspectionOutcome.Stalled -> {
                    // ★ 卡死：**具体**原因整段进消息（它是给人看的操作事实），
                    //   并强调"设备侧可能仍在检测"——否则运维会以为设备那边已经停了。
                    message = "巡检卡死，已放弃等待：${outcome.message}"
                    failedStep = InspectionPhase.SENTRY
                }
                is InspectionOutcome.Unavailable -> {
                    message = "巡检未产出结论（退出码约定 ${outcome.exitCode}）：${firstLine(err.toString())}"
                    // ★ 失败停在哪一步：异常里带着步名（`SnapshotUnavailableException.step`），
                    //   进度据此把分子停在它上面，而不是给一个"99% 卡住"。
                    failedStep = progress.get(deviceId)?.failedStep
                }
            }
        } catch (t: Throwable) {
            // ⚠️ 失败**也**要留痕（t53 的纪律）：异常在调度器里会被转成 JobState.FAILED，
            //    但那条审计只说"作业失败了"，说不清"巡检为什么没成"。
            message = "巡检触发执行异常：${t.javaClass.simpleName}: ${t.message}"
        }
        // ★ 把"哨兵这一步"的一句话拼进触发消息：面板/审计只看得到 message，
        //   而"这一轮 #9 是不是刚检测出来的"必须能从消息里读出来（否则遗留的 PASS 会被误读）。
        progress.get(deviceId)?.sentry?.let { message = "$message · ${it.sentence()}" }

        val finishedAt = Instant.now(clock)
        val jobId = synchronized(lock) { inFlight[deviceId]?.jobId } ?: "(unknown)"
        // ★ 终态收敛：成功 = 满格（哨兵 + 4 步）；失败 = 停在失败那一步并说清是哪一步。
        progress.finish(
            deviceId = deviceId,
            state = if (ok) JobState.SUCCESS else JobState.FAILED,
            at = finishedAt,
            failedStep = failedStep,
            message = message,
        )
        statuses[deviceId] =
            TriggerStatus.Finished(
                deviceId,
                jobId,
                caller.subjectId + "(" + caller.source.wire + ")",
                startedAt,
                finishedAt,
                ok,
                message,
            )
        synchronized(lock) {
            // ⚠️ 只清**自己那次**：否则"两次触发先后完成"会互相清掉对方的账。
            if (inFlight[deviceId]?.jobId == jobId) inFlight.remove(deviceId)
        }
        audit(
            caller,
            if (ok) "success" else "failed",
            approvalRef,
            "device" to deviceId,
            "jobId" to jobId,
            "message" to message,
            "reasonLength" to reasonLength.toString(),
        )
    }

    /** 只取第一行：审计里不堆长文本，也**不放**任何可能含凭据的原文（本管线从不打印口令）。 */
    private fun firstLine(text: String): String =
        text.lineSequence().firstOrNull { it.isNotBlank() }?.take(200) ?: "(无输出)"

    /**
     * 写一条 `inspection.trigger` 审计。
     *
     * @param approvalRef 审批引用：Agent 获批执行时带那条申请 id（契约 §6 的 `approval_ref`）。
     *        ⚠️ 有值时**必须**写进去：否则同一台设备上两次「获批执行」的审计长一样，
     *        事后分不出哪次是哪个批准 —— 那正是审批链要能回答的问题。
     */
    private fun audit(
        caller: AuthenticatedCaller,
        result: String,
        approvalRef: String? = null,
        vararg detail: Pair<String, String>,
    ) {
        runtimeProvider().audit.append(
            AuditRecord(
                at = Instant.now(clock),
                actor = Actor(Subject.User(caller.userId)),
                action = "inspection.trigger",
                result = result,
                detail =
                    buildMap {
                        put("source", caller.source.wire)
                        put("subject", caller.subjectId)
                        if (approvalRef != null) put("approval_ref", approvalRef)
                        detail.forEach { (k, v) -> put(k, v) }
                    },
            ),
        )
    }
}
