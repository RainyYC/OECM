/*
 * OECM — app
 * 巡检申请的**审批服务**：把 host 的 [ApprovalStore] 接到审计、限流与执行上（契约 §3/§5/§6）
 *
 * ============================================================================
 * 【本类只做三件事，且刻意不做第四件】
 *
 *   ① 把 store 的状态迁移**配上一句审计**（申请/批准/拒绝/过期/执行/失败，契约 §6）；
 *   ② 把"执行"接到 [InspectionTrigger] 上 —— ⇒ 于是它**自动**继承了单飞（409）、
 *      最短间隔（429）、以及与 CLI 同一份闸口的执行（[InspectionRunner]）；
 *   ③ 判定"这条申请能不能给你看"（本人或 `approval.decide`）。
 *
 *   ⚠️ **不做**：不碰设备档案/白名单/凭据/传输层（那是 InspectionTrigger→InspectionRunner 的事）。
 *      本类里出现一次 `DeviceRegistry`/`NetconfTransport`，就说明有人在这里开了第二条闸口。
 *
 * ============================================================================
 * 【执行顺序：先 precheck，再 claim —— 这是对契约 §3.4 的一处**有意**细化】
 *
 *   契约说"claim 在发起执行之前"。字面照做会有一个对操作者不公平的后果：
 *   设备**正在跑**（409）时票会被烧掉 —— 而"设备忙"不是申请人的错。
 *   故这里是：`trigger.precheck(设备)` → 通过才 `store.claim(票)` → `trigger.trigger(...)`。
 *   ⚠️ 这与"执行失败不归还"**不矛盾**：那条说的是"**已经跑起来之后**的失败"
 *      （分不清设备有没有被碰到）；"设备忙"根本没开始跑 ⇒ 票留着。
 *   ⚠️ 两者之间有一个极小的 TOCTOU 窗口（precheck 后别人抢了位）：那个窗口里票会被烧掉，
 *      并且**留审计**（result = busy/too_soon）。契约从不把限流当安全边界，故不为它加锁。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.approval.ApprovalStore
import com.oecm.host.approval.ApproverIdentity
import com.oecm.host.approval.ClaimOutcome
import com.oecm.host.approval.DecideOutcome
import com.oecm.host.approval.InspectionRequest
import com.oecm.host.approval.RequestState
import com.oecm.host.audit.Actor
import com.oecm.host.audit.AuditRecord
import com.oecm.host.audit.Subject
import com.oecm.host.web.ApiCapability
import com.oecm.host.web.AuthenticatedCaller
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** `/execute` 的结局（HTTP 层据此选状态码）。 */
internal sealed interface ExecuteOutcome {
    data class Accepted(
        val request: InspectionRequest,
        val jobId: String,
        val startedAt: Instant,
    ) : ExecuteOutcome

    /**
     * 没跑成。
     *
     * @param code ∈ `no_request` / `not_requester` / `not_approved` / `ticket_expired` /
     *             `already_consumed` / `already_decided` / `inspection_running` / `too_frequent`
     */
    data class Failed(
        val code: String,
        val detail: Map<String, String> = emptyMap(),
    ) : ExecuteOutcome
}

/**
 * 审批服务。
 *
 * @param store 可注入（测试用假时钟 + 极短 TTL 把"过期"做成确定性的，不靠 sleep）。
 */
internal class InspectionApproval(
    private val config: AppConfig,
    private val runtimeProvider: () -> AppRuntime,
    private val trigger: InspectionTrigger,
    private val clock: Clock = Clock.systemUTC(),
    private val store: ApprovalStore =
        ApprovalStore(
            pendingTtl = Duration.ofMillis(config.approvalPendingTtlMs),
            ticketTtl = Duration.ofMillis(config.approvalTicketTtlMs),
            clock = clock,
        ),
) {
    // ========================================================================
    // 申请
    // ========================================================================

    /** 发起一条申请（**不执行**：契约 §3.2 —— 申请只排队等人批）。 */
    fun create(
        by: AuthenticatedCaller,
        deviceId: String,
        reason: String?,
    ): InspectionRequest {
        val request = store.create(by, deviceId, reason)
        audit(
            by,
            "inspection.request",
            "pending",
            "request_id" to request.id,
            "device" to deviceId,
            // ⚠️ 自由文本**只记长度**（契约 §6.4）：原文在记录里（面板显示），审计是长期追加式的。
            "reason_len" to request.reasonLength.toString(),
        )
        return request
    }

    /** 设备预检失败（404）时的留痕。取值受限于枚举名，**不是**自由文本（契约 §4.3）。 */
    fun auditRefusal(
        by: AuthenticatedCaller,
        deviceId: String,
        reason: String,
        reasonLength: Int,
    ) {
        audit(
            by,
            "inspection.request",
            "refused",
            "device" to deviceId,
            "reason" to reason,
            "reason_len" to reasonLength.toString(),
        )
    }

    // ========================================================================
    // 查询
    // ========================================================================

    /**
     * 单条查询的**可见性**：本人或 `approval.decide`（契约 §5.1）。
     *
     * ⚠️ 不可见时返回 null（路由回 404 `no_request`），**不**回 403：
     *    403 会告诉 Agent"这条存在、只是不给你看"——那等于承认它存在。
     */
    fun visibleTo(
        request: InspectionRequest,
        by: AuthenticatedCaller,
    ): Boolean = request.requestedBy == by.userId || ApiCapability.APPROVAL_DECIDE in by.capabilities

    /**
     * 待批准列表（调用方必须已具备 `approval.decide`，路由负责拦）。
     *
     * ⚠️ 顺手把过期的**落定**并落审计（契约 §6）：否则没人再碰的申请会永远停在 PENDING，
     *    既没被执行、也没留下"它过期了"的痕迹。
     */
    fun listPending(): List<InspectionRequest> {
        val expired = store.sweepExpired()
        expired.forEach { auditExpired(it) }
        return store.pending()
    }

    // ========================================================================
    // 批准 / 拒绝（只接受 ApproverIdentity）
    // ========================================================================

    fun decide(
        id: String,
        by: ApproverIdentity,
        approve: Boolean,
        digest: String?,
        note: String?,
    ): DecideOutcome {
        val outcome = store.decide(id, by, approve, digest, note)
        val action = if (approve) "inspection.approve" else "inspection.reject"
        val approver = approverCaller(by)
        when (outcome) {
            is DecideOutcome.Approved ->
                audit(
                    approver,
                    action,
                    "approved",
                    "request_id" to id,
                    "device" to outcome.request.deviceId,
                    "requested_by" to outcome.request.requestedBy,
                    "requested_source" to outcome.request.requestedSource.wire,
                    "digest" to outcome.request.paramsDigest,
                    "approved_until" to (outcome.request.approvedUntil?.toString() ?: ""),
                )
            is DecideOutcome.Rejected ->
                audit(
                    approver,
                    action,
                    "rejected",
                    "request_id" to id,
                    "device" to outcome.request.deviceId,
                    "requested_by" to outcome.request.requestedBy,
                    "requested_source" to outcome.request.requestedSource.wire,
                    "note_len" to outcome.request.noteLength.toString(),
                )
            // ★ 失败**也**留痕（t53 的纪律）：谁在哪一步没批成，事后要查得到。
            is DecideOutcome.Failed ->
                audit(
                    approver,
                    action,
                    "failed:${outcome.code}",
                    "request_id" to id,
                    *outcome.detail.map { (k, v) -> k to v }.toTypedArray(),
                )
        }
        return outcome
    }

    /**
     * 批准人的审计主体。
     *
     * ⚠️ [ApproverIdentity] 只带 userId（它刻意不持有整个 caller）⇒ 这里补一个**最小**的
     *    caller 视图用于写审计（来源恒为 human —— 这正是它被构造出来的前提条件）。
     */
    private fun approverCaller(by: ApproverIdentity): AuthenticatedCaller =
        AuthenticatedCaller(by.userId, com.oecm.host.web.CallerSource.HUMAN, setOf(ApiCapability.APPROVAL_DECIDE))

    // ========================================================================
    // 执行（申请人本人在票期内发起）
    // ========================================================================

    fun execute(
        id: String,
        by: AuthenticatedCaller,
    ): ExecuteOutcome {
        val request =
            store.get(id)
                ?: return ExecuteOutcome.Failed("no_request")
        if (request.requestedBy != by.userId) {
            audit(by, "inspection.execute", "failed:not_requester", "request_id" to id)
            return ExecuteOutcome.Failed("not_requester")
        }

        // ---- ⓪ 信任锚未确认 ⇒ 409（P7），且**在 claim 之前**判 ----
        // ⚠️ 与"设备忙"同一个道理：票不该烧在"这台压根还没确认信任"上（那是申请人可控的前置条件）。
        if (runtimeProvider().deviceCatalog.find(request.deviceId)?.hostKey == null) {
            audit(
                by,
                "inspection.execute",
                "failed:trust_not_confirmed",
                "request_id" to id,
                "device" to request.deviceId,
            )
            return ExecuteOutcome.Failed(
                "trust_not_confirmed",
                mapOf("device" to request.deviceId, "required" to "trust.confirm"),
            )
        }

        // ---- ⓪.5 票本身还能不能用？**必须先于**"设备忙"----
        // ⚠️ 反面情形（真实发生）：票已被消费（第一执行已发起、设备正在巡检），
        //    第二次 execute 会被 ① 的 `inspection_running` 抢先挡掉 —— 那会让调用方以为
        //    "等设备空了再重试"，而票**不可归还**，重试永远失败。
        //    ⇒ 终态票直接给出终态答案；只有仍 APPROVED 的票才去问设备忙不忙
        //      （"别把票烧在设备忙上"的本意只针对还没用过的票）。
        when (val st = store.peekState(id)) {
            RequestState.CONSUMED -> {
                val d = mapOf("state" to RequestState.CONSUMED.wire)
                audit(
                    by,
                    "inspection.execute",
                    "failed:already_consumed",
                    "request_id" to id,
                    "device" to request.deviceId,
                )
                return ExecuteOutcome.Failed("already_consumed", d)
            }
            RequestState.REJECTED -> {
                val d = mapOf("state" to RequestState.REJECTED.wire)
                audit(
                    by,
                    "inspection.execute",
                    "failed:already_decided",
                    "request_id" to id,
                    "device" to request.deviceId,
                )
                return ExecuteOutcome.Failed("already_decided", d)
            }
            RequestState.EXPIRED -> {
                val d = mapOf("state" to RequestState.EXPIRED.wire)
                audit(
                    by,
                    "inspection.execute",
                    "failed:ticket_expired",
                    "request_id" to id,
                    "device" to request.deviceId,
                )
                return ExecuteOutcome.Failed("ticket_expired", d)
            }
            // PENDING / APPROVED / null（不存在）⇒ 交给后面：① 判设备、② claim 再定（claim 会给出准确码）。
            else -> Unit
        }

        // ---- ① 先问设备能不能打（避免把票烧在"设备正忙"上，见文件头）----
        when (val pre = trigger.precheck(request.deviceId)) {
            is TriggerResult.Busy -> {
                audit(
                    by,
                    "inspection.execute",
                    "failed:inspection_running",
                    "request_id" to id,
                    "device" to request.deviceId,
                    "job_id" to pre.jobId,
                )
                return ExecuteOutcome.Failed(
                    "inspection_running",
                    mapOf("runningRequestId" to pre.jobId, "runningSince" to pre.startedAt.toString()),
                )
            }
            is TriggerResult.TooSoon -> {
                audit(
                    by,
                    "inspection.execute",
                    "failed:too_frequent",
                    "request_id" to id,
                    "device" to request.deviceId,
                    "retry_after_ms" to pre.retryAfterMillis.toString(),
                )
                return ExecuteOutcome.Failed(
                    "too_frequent",
                    mapOf("retryAfterMillis" to pre.retryAfterMillis.toString()),
                )
            }
            null -> Unit // 可以触发（precheck 只判定：null = 通过）
            // precheck 不会返回 Accepted（它只判定、不提交）；列出来只为 when 穷尽。
            is TriggerResult.Accepted -> Unit
        }

        // ---- ② 领票（CAS：APPROVED → CONSUMED）——**在执行之前**（契约 §3.4）----
        when (val claimed = store.claim(id, by)) {
            is ClaimOutcome.Failed -> {
                audit(
                    by,
                    "inspection.execute",
                    "failed:${claimed.code}",
                    "request_id" to id,
                    "device" to request.deviceId,
                    *claimed.detail.map { (k, v) -> k to v }.toTypedArray(),
                )
                return ExecuteOutcome.Failed(claimed.code, claimed.detail)
            }
            is ClaimOutcome.Granted -> Unit
        }

        // ---- ③ 真正跑（复用与 CLI 同一份闸口；带 approval_ref 供审计串联）----
        return when (val result = trigger.trigger(request.deviceId, by, request.reasonLength, approvalRef = id)) {
            is TriggerResult.Accepted -> {
                store.attachJob(id, result.jobId)
                val consumed = store.get(id) ?: request
                audit(
                    by,
                    "inspection.execute",
                    "accepted",
                    "request_id" to id,
                    "device" to request.deviceId,
                    "job_id" to result.jobId,
                )
                ExecuteOutcome.Accepted(consumed, result.jobId, result.startedAt)
            }
            is TriggerResult.Busy -> {
                // 极窄的 TOCTOU 窗口（precheck 之后别人抢了位）：票已消费，**不归还**。
                audit(
                    by,
                    "inspection.execute",
                    "failed:inspection_running",
                    "request_id" to id,
                    "device" to request.deviceId,
                    "job_id" to result.jobId,
                )
                ExecuteOutcome.Failed(
                    "inspection_running",
                    mapOf("runningRequestId" to result.jobId, "runningSince" to result.startedAt.toString()),
                )
            }
            is TriggerResult.TooSoon -> {
                audit(
                    by,
                    "inspection.execute",
                    "failed:too_frequent",
                    "request_id" to id,
                    "device" to request.deviceId,
                    "retry_after_ms" to result.retryAfterMillis.toString(),
                )
                ExecuteOutcome.Failed("too_frequent", mapOf("retryAfterMillis" to result.retryAfterMillis.toString()))
            }
        }
    }

    // ========================================================================
    // 审计
    // ========================================================================

    /** 过期落定（主体是**系统**：没有人做了这件事，是时间到了）。 */
    private fun auditExpired(request: InspectionRequest) {
        auditSystem(
            "inspection.expire",
            "expired",
            "request_id" to request.id,
            "device" to request.deviceId,
            "requested_by" to request.requestedBy,
            "requested_source" to request.requestedSource.wire,
            "state" to request.state.wire,
        )
    }

    private fun audit(
        caller: AuthenticatedCaller,
        action: String,
        result: String,
        vararg detail: Pair<String, String>,
    ) {
        runtimeProvider().audit.append(
            AuditRecord(
                at = Instant.now(clock),
                actor = Actor(Subject.User(caller.userId)),
                action = action,
                result = result,
                detail =
                    buildMap {
                        put("source", caller.source.wire)
                        put("subject", caller.subjectId)
                        put("via", "http")
                        put("tool", "oecm-http-api")
                        put("api", "1")
                        detail.forEach { (k, v) -> put(k, v) }
                    },
            ),
        )
    }

    private fun auditSystem(
        action: String,
        result: String,
        vararg detail: Pair<String, String>,
    ) {
        runtimeProvider().audit.append(
            AuditRecord(
                at = Instant.now(clock),
                actor = Actor(Subject.System("approval-store")),
                action = action,
                result = result,
                detail =
                    buildMap {
                        put("via", "http")
                        put("tool", "oecm-http-api")
                        put("api", "1")
                        detail.forEach { (k, v) -> put(k, v) }
                    },
            ),
        )
    }

    /**
     * 单条查询（路由用）。
     *
     * ⚠️ 可见性由调用方过 [visibleTo] —— 这里**不**做权限判定，
     *    因为"能不能看"与"这条是什么"是两件事，混在一起会让后续加规则时忘掉一条分支。
     */
    fun find(id: String): InspectionRequest? = store.get(id)

    /** 当前设备目录（路由做预检时用同一个视图）。 */
    fun catalog(): DeviceCatalog = runtimeProvider().deviceCatalog

    /** 供路由层做能力判定（**不**碰 `ApiCapability` 的既有语义：只读它）。 */
    companion object {
        fun can(
            caller: AuthenticatedCaller,
            capability: ApiCapability,
        ): Boolean = capability in caller.capabilities
    }
}
