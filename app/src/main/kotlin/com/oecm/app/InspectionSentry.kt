/*
 * OECM — app
 * 巡检**前置**的哨兵启动（§2-8 的"哨兵是巡检的前置动作"）
 *
 * ============================================================================
 * 【产品决定与它带来的顺序】
 *
 *   `触发巡检` ⇒ ① 对**哨兵能力口**下发 `sentry-state=START`
 *            ⇒ ② 等它们离开 `TESTING`（≤10s、300ms 轮询）
 *            ⇒ ③ 再取巡检快照 ⇒ ④ #9 读到的就是**刚检测完的终态**。
 *
 *   没有这一步时 #9 读的是上一轮巡检留下的旧值 —— 那会让"哨兵没跑"看起来像"哨兵正常"。
 *
 * ============================================================================
 * 【口清单只能来自设备自己说过的快照】
 *
 *   见 [SnapshotCache] 的文件头：全量盲发会捅到 12 个没有 `sentry-config` 的口。
 *   口清单**只来自本轮**巡检取到的 components（t19 起）：不再读上一轮快照——
 *   用旧快照决定这一轮写哪些口，等于拿旧照片决定今天动哪根光纤。
 *   ⇒ 因而"没有历史快照 ⇒ 跳过"这条路径**不存在了**（`no_snapshot` 已删除）。
 *
 * ============================================================================
 * 【失败语义：哨兵失败**不得**让整轮巡检失败】
 *
 *   这是本文件最要紧的一条，且它是**产品的判断**，不是实现偏好：
 *   巡检的价值是"把计划内的项查完并给出结论"；哨兵只是让 #9 更鲜。若哨兵起不来就把整轮判失败，
 *   运维会因为一个辅助动作拿不到主结论 —— 那是把"信息不全"升级成"没有信息"。
 *   ⇒ 任何哨兵失败都只记一条（审计 + 输出一行），然后**继续按原流程取快照**。
 *      #9 会读到设备当前的真实状态（可能是旧值/仍 TESTING）——**如实反映，不掩盖**。
 *
 *   ⚠️ `in-use`（app-tag 6890829）单独算一档：它是"上一轮检测还在跑"，**不是故障**。
 *      处置是**不等它**（真机行为是不排队、不重启），记 `in_use` 后直接进入取快照。
 *
 * ============================================================================
 * 【权限：哨兵是写操作，不能"因为巡检被触发了"就替审批去写】
 *
 *   巡检触发方可能只有 `inspection.trigger` / `inspection.request`。
 *   ⇒ 只有调用方**同时**具备 `device.manage` 时才做；否则记 `no_capability` 跳过。
 *   命令行（[InspectionRunner] 的 caller = null = 运维本地 shell）按"操作者本人"处理：
 *   那一侧本来就能改设备表与凭据库，不存在"令牌能力"这层。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.audit.Actor
import com.oecm.host.audit.AuditLog
import com.oecm.host.audit.AuditRecord
import com.oecm.host.audit.Subject
import com.oecm.host.device.ConnectDecision
import com.oecm.host.security.DeviceCredential
import com.oecm.host.security.Log
import com.oecm.host.security.Logs
import com.oecm.host.web.ApiCapability
import com.oecm.host.web.AuthenticatedCaller
import com.oecm.plugin.SentryObservation
import com.oecm.southbound.model.SentryDirection
import com.oecm.southbound.transport.NetconfTransport
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import java.time.Clock
import java.time.Instant

internal object InspectionSentry {
    /** 审计动作名：与"人点的启动按钮"**同一条** action（`device.sentry.start`），靠 detail 区分来源。 */
    internal const val ACTION: String = SentryStartRoutes.ACTION_START

    /** detail 里标记"这次不是人点的按钮，而是巡检带出来的"。 */
    internal const val TRIGGERED_BY_VALUE: String = "inspection"

    /**
     * 跳过原因（**机读闭集**）。
     *
     * ⚠️ 不做自由文本：这五种处置**完全不同**（改配置 / 换令牌 / 先跑一轮 / 查设备 / 等一会），
     *    用一句话糊起来的后果是运维看不出该做哪一步。
     */
    internal enum class Skip(
        val wire: String,
        val why: String,
    ) {
        /** `oecm.sentry.startOnInspection=false`：本轮不触发（零额外 RPC）。 */
        DISABLED(
            "disabled",
            "配置 oecm.sentry.startOnInspection=false：本轮巡检不触发哨兵（与没有该功能时行为一致）",
        ),

        /** 调用方没有写权限。 */
        NO_CAPABILITY(
            "no_capability",
            "调用方没有 device.manage 能力：哨兵是写操作，不能因为「巡检被触发了」就替审批去写",
        ),

        /** 本轮取的 components 里没有任何带 sentry-config 的口。 */
        NO_SENTRY_PORTS(
            "no_sentry_ports",
            "本轮取到的组件数据里没有任何带哨兵配置的口 —— 该设备可能没有哨兵能力（先看设备型号/配置）",
        ),

        /** 上一轮检测还在跑（设备回 in-use）。**不是故障**。 */
        IN_USE(
            "in_use",
            "设备回 in-use（上一轮哨兵检测还在跑）：按真机行为不等它、不排队，直接进入取快照",
        ),
    }

    /** 前置哨兵的结局（供巡检输出与测试断言）。 */
    internal sealed interface Result {
        /** 真的写下去了（不管终态是什么）。 */
        data class Started(
            val ports: Int,
            /** 本轮轮询到的**逐口**终态（口 → wire 名）；`#9` 的 post_trigger 来源就是它。 */
            val statesByPort: Map<String, String>,
            val terminalState: String,
            val seenTesting: Boolean,
            /** 是否判了**卡死**（心跳超时）而放弃等待（不是"预算到点"）。 */
            val stalled: Boolean,
            /** 卡死时最后一条完成的 RPC（人话）；没卡死时为空串。 */
            val lastRpcLabel: String,
            /** 卡死时距上次心跳多久（毫秒）。 */
            val sinceHeartbeatMs: Long,
            val polls: Int,
            val elapsedMs: Long,
            val confirmed: Boolean,
            /** 最后一次观测到的进度（**估算**：已落定/可测总数/不可测/ETA）。 */
            val progress: SentryRunProgress,
        ) : Result

        /** 没写（含"配置关了"与"能力/快照不够"）。 */
        data class Skipped(
            val skip: Skip,
        ) : Result

        /** 试了但失败（不中断巡检）。 */
        data class Failed(
            val reason: String,
            val message: String,
        ) : Result

        /**
         * 渲染成一行给巡检输出（CLI 与人可读）。
         *
         * ⚠️ 这一行与进度/触发消息里的那句话**必须一致**：故它直接复用
         *    [SentryProgress.sentence]（结构化结果的唯一人话出口），本处只补两个
         *    只有这里知道的细节（是否观察到 TESTING、确认 commit 是否发出）。
         */
        fun render(): String {
            val base = SentryProgress.of(this).sentence()
            return when (this) {
                is Started ->
                    base +
                        (if (seenTesting) "（观察到 TESTING）" else "（未观察到 TESTING——可能是口本来就已落定）") +
                        (if (confirmed) "" else "；⚠️ 确认 commit 未发出")
                is Skipped -> base
                is Failed -> base
            }
        }
    }

    /**
     * 把巡检侧的三类结局翻成**判定层**能读的观察值（`CheckContext.sentry`）。
     *
     * ⚠️ 这是唯一的转换点：`#8`（下发结果）与 `#9`（逐口状态）都读同一份
     *    `SentryObservation`——两处各翻一次的话，"ran/skipped/failed"的措辞
     *    迟早会分叉，而分叉的症状是"#8 说成功、#9 说是遗留值"。
     */
    internal fun observationOf(result: Result): SentryObservation =
        when (result) {
            is Result.Started ->
                SentryObservation(
                    state = SentryObservation.STATE_RAN,
                    ports = result.ports,
                    statesByPort = result.statesByPort,
                    polls = result.polls,
                    elapsedMs = result.elapsedMs,
                    stalled = result.stalled,
                    // ★ 进度是**估算**（设备没有作业进度 API）：已落定/可测总数/不可测/ETA。
                    settledPorts = result.progress.settled,
                    totalPorts = result.progress.total,
                    notTestablePorts = result.progress.notTestable,
                    etaMs = result.progress.etaMs,
                )

            is Result.Skipped ->
                SentryObservation(
                    state = SentryObservation.STATE_SKIPPED,
                    reason = result.skip.wire,
                )

            is Result.Failed ->
                SentryObservation(
                    state = SentryObservation.STATE_FAILED,
                    reason = result.reason,
                )
        }

    private val log: Log = Logs.logger("app.inspection.sentry")

    /**
     * 跑一次前置哨兵。
     *
     * @param caller HTTP 调用方；**null = 运维本地命令行**（见文件头的权限那节）
     * @param allowed 准入结论（档案+凭据+信任锚）：与取快照**同一份**，不重新判定
     * @param capablePorts **本轮** components 里"带 sentry-config 的口"（由调用方从刚取到的
     *   components 解析得出，走 `SentryPorts.capablePorts` 这一份规则）。空表 = 该设备没有能力口。
     * @param onLine 输出一行（CLI 打到 stdout；HTTP 侧进触发任务自己的输出缓冲）
     */
    internal fun run(
        config: AppConfig,
        runtime: AppRuntime,
        deviceId: String,
        caller: AuthenticatedCaller?,
        allowed: ConnectDecision.Allowed,
        capablePorts: List<String>,
        clock: Clock,
        transportFactory: (com.oecm.host.device.DeviceProfile, DeviceCredential, HostKeyPolicy) -> NetconfTransport,
        onLine: (String) -> Unit,
        /** 每次轮询报一次进度（估算）；null = 不报（CLI 只关心结局）。 */
        onProgress: ((SentryRunProgress) -> Unit)? = null,
    ): Result {
        val result: Result =
            when {
                // ① 开关（默认开）。关掉 = 零额外 RPC，行为与没有该功能时一字不差。
                !config.sentryStartOnInspection -> Result.Skipped(Skip.DISABLED)

                // ② 权限：只有**同时**具备 device.manage 的调用方才做写。
                caller != null && ApiCapability.DEVICE_MANAGE !in caller.capabilities ->
                    Result.Skipped(Skip.NO_CAPABILITY)

                // ③ 口清单：**本轮** components 的解析结果（调用方传入；规则只在
                //    `SentryPorts.capablePorts` 里写一次，与手动触发那条路由共用同一份判据）。
                else -> {
                    val ports = capablePorts
                    run {
                        if (ports.isEmpty()) {
                            Result.Skipped(Skip.NO_SENTRY_PORTS)
                        } else {
                            val outcome =
                                SentryStart.start(
                                    deviceRef =
                                        com.oecm.southbound.model
                                            .DeviceRef(allowed.profile.id),
                                    profile = allowed.profile,
                                    credential = allowed.credential,
                                    hostKey = allowed.hostKey,
                                    ports = ports,
                                    // 方向：`out` 是 R2 实测过的（`in` 机制同、未单独实测）。
                                    // ⚠️ 产品口径是"把哨兵打一遍"，不是"精确控制某个方向"——
                                    //    每口 in/out 各一条 sentry-config，打 out 是已实测的那条。
                                    dir = SentryDirection.OUT,
                                    sessionConfig = config.sessionConfig(),
                                    clock = clock,
                                    transportFactory = transportFactory,
                                    // ★ 巡检前置**没有总预算**：一直等到落定；唯一判异常的是"卡死"。
                                    //   阈值来自配置（默认 60s 无心跳）：心跳 = 任一条 RPC 完成，
                                    //   或 settled 计数增加。真机 ~1.2s/口 ⇒ 60s 连一个口都没落定就是卡住。
                                    stallTimeoutMs = config.stallTimeoutSettleMs,
                                    onProgress = onProgress,
                                )
                            mapOutcome(outcome, ports.size)
                        }
                    }
                }
            }

        val line = result.render()
        onLine(line)
        if (result is Result.Failed) log.warn(line) else log.info(line)
        audit(runtime.audit, clock, deviceId, caller, result)
        return result
    }

    /** 把核心流程的结局翻成巡检侧的三类（**只有 in-use 是"跳过"，其余失败都记 Failed**）。 */
    private fun mapOutcome(
        outcome: SentryStart.Outcome,
        portCount: Int,
    ): Result =
        when (outcome) {
            is SentryStart.Outcome.Settled ->
                Result.Started(
                    ports = portCount,
                    statesByPort = outcome.statesByPort,
                    terminalState =
                        SentryStart.terminalStateOf(
                            statesByPort = outcome.statesByPort,
                            stalled = outcome.stalled,
                            ports = outcome.statesByPort.keys.sorted(),
                        ),
                    seenTesting = outcome.seenTesting,
                    stalled = outcome.stalled,
                    lastRpcLabel = outcome.lastRpcLabel,
                    sinceHeartbeatMs = outcome.sinceHeartbeatMs,
                    polls = outcome.polls,
                    elapsedMs = outcome.elapsedMs,
                    confirmed = outcome.confirmed,
                    progress = outcome.progress,
                )

            // ★ in-use = "上一轮还在跑"，按设计**跳过**（不是失败）
            is SentryStart.Outcome.InUse -> Result.Skipped(Skip.IN_USE)

            is SentryStart.Outcome.Rejected ->
                Result.Failed(
                    "device_rejected",
                    "设备拒绝：${outcome.errorTag}${outcome.deviceMessage.let { if (it.isBlank()) "" else "（$it）" }}",
                )

            is SentryStart.Outcome.SessionChanged ->
                Result.Failed(
                    "session_changed",
                    "会话在确认前被更换（期望 ${outcome.expectedSessionId}，实际 ${outcome.actualSessionId}）",
                )

            is SentryStart.Outcome.TimedOut -> Result.Failed("timeout", outcome.message)

            is SentryStart.Outcome.Failed -> Result.Failed(outcome.reason, outcome.message ?: "（无消息）")
        }

    /**
     * 落一条审计（`device.sentry.start`，`triggeredBy=inspection`）。
     *
     * ⚠️ `ports` 记**个数**而不是 272 个口名的长串：审计是给"事后回答发生了什么"看的，
     *    272 个名字既读不出信息、又会把一条记录撑到几 KB。口名清单在设备侧与快照里都有。
     */
    private fun audit(
        audit: AuditLog,
        clock: Clock,
        deviceId: String,
        caller: AuthenticatedCaller?,
        result: Result,
    ) {
        val (resultText, extra) =
            when (result) {
                is Result.Started ->
                    "ok" to
                        mapOf(
                            "ports" to result.ports.toString(),
                            "terminal_state" to result.terminalState,
                            "seen_testing" to result.seenTesting.toString(),
                            "polls" to result.polls.toString(),
                            "elapsed_ms" to result.elapsedMs.toString(),
                            "confirmed" to result.confirmed.toString(),
                        )

                is Result.Skipped -> "skipped:${result.skip.wire}" to mapOf("reason" to result.skip.wire)

                is Result.Failed -> "failed:${result.reason}" to mapOf("reason" to result.reason)
            }
        audit.append(
            AuditRecord(
                at = Instant.now(clock),
                actor = Actor(Subject.User(caller?.userId ?: "cli")),
                action = ACTION,
                result = resultText,
                detail =
                    buildMap {
                        put("device", deviceId)
                        put("dirs", "out")
                        put("triggeredBy", TRIGGERED_BY_VALUE)
                        put("via", "inspection")
                        caller?.let { put("source", it.source.wire) }
                        putAll(extra)
                    },
            ),
        )
    }
}
