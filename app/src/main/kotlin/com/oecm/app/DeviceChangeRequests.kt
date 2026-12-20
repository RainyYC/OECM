/*
 * OECM — app
 * **设备变更申请**：Agent 只能"申请"，人批准后才动设备表 / 凭据 / 信任锚（t74 切片④）
 *
 * ============================================================================
 * 【为什么要有这条链（而不是直接把 device.manage 发给 Agent）】
 *
 *  Agent 的能力上限里**没有** `device.manage` / `device.credential.write`（P10 的另一半：
 *  "别把能力默认发给 Agent"）。于是"Agent 想加一台设备"唯一合法的表达是：
 *  **写一条申请** ⇒ 人（持 `approval.decide` 的**人**）批准 ⇒ 申请人在票期内执行一次。
 *
 *  ★ 这套机制**复用 t65 的 [ApprovalStore] 与同一个 [ApproverIdentity] 类型**：
 *    不新开"设备批准人"，因为那就等于承认存在两种批准人 —— 而"谁能批准"这件事一旦有两份定义，
 *    迟早会出现"巡检的批准人被当成设备变更的批准人"这类越权。
 *
 * ============================================================================
 * 【两种窗口（P6）】巡检：待批 5min / 票 60s（不变）。设备变更：**待批 30min / 票 10min** ——
 *  理由是"核指纹要去机房"：把 5 分钟的窗口套在需要人走到机柜前的动作上，
 *  只会训练出"先把窗口调大"或"绕过确认去手填指纹"这两种坏习惯。
 *  ⇒ 实现上就是**同一类的两个实例**（TTL 不同），而不是给 store 再加一个维度。
 *
 * ============================================================================
 * 【★★ 那条必须说出口的诚实点：审批人看不到口令】
 *
 *  `device.credential.write` 这条申请的 payload **是空的**：口令与用户名在**执行时**才提交
 *  （两个入口：直接写凭据的路由 + 本链的执行路由；**申请本身不接收口令**，
 *   故它不可能出现在申请记录、待批列表或审计里）。
 *  ⇒ 批准人批准的是"**让 Agent 为该设备换凭据**"，**不是**"批准这个具体口令"。
 *  这条必须同时出现在：待批列表的 `approverNote`、执行后的审计、以及（切片⑨ 的）界面文案。
 *  ★ 不说出口的代价是**错误的安心感**：批准人会以为自己对那个口令把过关。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.approval.ApprovalStore
import com.oecm.host.approval.ApproverIdentity
import com.oecm.host.approval.DEVICE_CHANGE_KINDS
import com.oecm.host.approval.DecideOutcome
import com.oecm.host.approval.InspectionRequest
import com.oecm.host.audit.Actor
import com.oecm.host.audit.AuditRecord
import com.oecm.host.audit.Subject
import com.oecm.host.device.DeviceCreateResult
import com.oecm.host.device.DeviceTable
import com.oecm.host.security.CredentialVault
import com.oecm.host.security.Secret
import com.oecm.host.web.ApiCapability
import com.oecm.host.web.AuthenticatedCaller
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** 一条设备变更申请的结局（HTTP 层据此选状态码）。 */
internal sealed interface ChangeOutcome {
    /** 申请已排队（202）。 */
    data class Pending(
        val request: InspectionRequest,
    ) : ChangeOutcome

    /** 执行完了（202；`detail` 里是**不含秘密**的回执字段）。 */
    data class Executed(
        val request: InspectionRequest,
        val kind: String,
        val detail: Map<String, String>,
    ) : ChangeOutcome

    /** @param code ∈ no_device / no_request / not_requester / device_exists /
     *              challenge_mismatch / fingerprint_mismatch / host_key_mismatch / not_approved … */
    data class Failed(
        val code: String,
        val detail: Map<String, String> = emptyMap(),
    ) : ChangeOutcome
}

/** 设备变更申请服务。 */
internal class DeviceChangeRequests(
    private val runtimeProvider: () -> AppRuntime,
    private val store: DeviceTable,
    private val credentials: CredentialVault,
    private val trust: DeviceTrust,
    private val credentialValidator: CredentialValidator = RealCredentialValidator,
    private val clock: Clock = Clock.systemUTC(),
    /**
     * P6：设备变更用**另一套窗口**（待批 30min / 票 10min）。
     *
     * ★ 与巡检**复用同一个类**、同一个 `ApproverIdentity`，只是 TTL 不同 —— 见文件头。
     * ⚠️ 两个 TTL 由**装配处**从 config 传进来（而不是在这里 `runtimeProvider().config`）：
     *    本对象是在 AppRuntime 装配**之前**构造的（路由注册先于运行时），那时 provider 还取不到东西。
     */
    private val pendingTtlMs: Long = 1_800_000,
    private val ticketTtlMs: Long = 600_000,
    private val approvalStore: ApprovalStore =
        ApprovalStore(
            pendingTtl = Duration.ofMillis(pendingTtlMs),
            ticketTtl = Duration.ofMillis(ticketTtlMs),
            clock = clock,
        ),
) {
    companion object {
        /** ★ 审批人**看不到**口令的那句说明（待批列表与审计都用它，不许各写一份）。 */
        const val APPROVER_NOTE_CREDENTIAL: String =
            "审批人看不到口令：你批准的是「让 Agent 为该设备换凭据」，不是批准某个具体口令。" +
                "口令在执行时才由申请人提交，且经挑战（confirm）确认换的是这台设备。"

        /** 挑战字段名（P8）：值必须是设备 id 本身。 */
        const val FIELD_CONFIRM: String = "confirm"

        /** "内容只在执行时提交"的种类（payload 为空）。 */
        val ACTION_ONLY_KINDS: Set<String> = setOf("device.credential.write")
    }

    // ========================================================================
    // 申请
    // ========================================================================

    fun create(
        by: AuthenticatedCaller,
        kind: String,
        deviceId: String,
        reason: String?,
        payload: Map<String, String>,
    ): ChangeOutcome {
        if (kind !in DEVICE_CHANGE_KINDS) {
            return ChangeOutcome.Failed(
                "bad_request",
                mapOf(
                    "kind" to kind,
                    "allowed" to DEVICE_CHANGE_KINDS.sorted().joinToString(","),
                ),
            )
        }
        val runtime = runtimeProvider()
        // 在册判定：删设备 / 确认信任 / 换凭据 ⇒ 必须在册；加设备 ⇒ 必须**不在**册。
        // （t80 起没有「配置设备」这个特例：唯一来源就是设备表。）
        val inCatalog = runtime.deviceCatalog.find(deviceId) != null
        when (kind) {
            "device.add" ->
                if (inCatalog) {
                    audit(by, "device.request", "refused:device_exists", "device" to deviceId, "kind" to kind)
                    return ChangeOutcome.Failed("device_exists", mapOf("device" to deviceId))
                }
            else ->
                if (!inCatalog) {
                    audit(by, "device.request", "refused:no_device", "device" to deviceId, "kind" to kind)
                    return ChangeOutcome.Failed("no_device", mapOf("device" to deviceId))
                }
        }
        val request = approvalStore.create(by, deviceId, reason, kind = kind, payload = payload)
        audit(
            by,
            "device.request",
            "pending",
            "request_id" to request.id,
            "device" to deviceId,
            "kind" to kind,
            // ⚠️ 自由文本只记长度；payload 里**本来就没有秘密**（口令类 payload 为空，见文件头）。
            "reason_len" to request.reasonLength.toString(),
            "payload_keys" to
                request.payload.keys
                    .sorted()
                    .joinToString(","),
        )
        return ChangeOutcome.Pending(request)
    }

    // ========================================================================
    // 查询
    // ========================================================================

    /** 待批列表（调用方必须已具备 `approval.decide`）。顺手落定过期并留痕。 */
    fun listPending(): List<InspectionRequest> {
        approvalStore.sweepExpired().forEach { expired ->
            auditById(expired, "device.request", "expired", "device" to expired.deviceId, "kind" to expired.kind)
        }
        return approvalStore.pending()
    }

    fun get(id: String): InspectionRequest? = approvalStore.get(id)

    fun visibleTo(
        request: InspectionRequest,
        by: AuthenticatedCaller,
    ): Boolean = request.requestedBy == by.userId || ApiCapability.APPROVAL_DECIDE in by.capabilities

    // ========================================================================
    // 批准 / 拒绝（只接受 ApproverIdentity ⇒ 与巡检同一条类型级保证）
    // ========================================================================

    fun decide(
        id: String,
        by: ApproverIdentity,
        approve: Boolean,
        digest: String?,
        confirm: String?,
        note: String?,
    ): DecideOutcome {
        val current = approvalStore.get(id) ?: return DecideOutcome.Failed("no_request")
        // ★ 挑战（P8）：覆盖凭据这条路上，"批准"也要把设备 id 回传一遍 ——
        //   它防的是"批准人看的是 A、批的是 B"（请求 id 不可猜，但人手抄/面板串行时仍会错）。
        if (approve && current.kind == "device.credential.write" && confirm?.trim() != current.deviceId) {
            auditById(
                current,
                "device.request.approve",
                "failed:challenge_mismatch",
                "device" to current.deviceId,
                "kind" to current.kind,
            )
            return DecideOutcome.Failed(
                "challenge_mismatch",
                mapOf("expected" to current.deviceId, "note" to APPROVER_NOTE_CREDENTIAL),
            )
        }
        val outcome = approvalStore.decide(id = id, by = by, approve = approve, digest = digest, note = note)
        when (outcome) {
            is DecideOutcome.Approved ->
                auditById(
                    outcome.request,
                    "device.request.approve",
                    "ok",
                    "device" to outcome.request.deviceId,
                    "kind" to outcome.request.kind,
                    "digest" to outcome.request.paramsDigest,
                    "approved_until" to (outcome.request.approvedUntil?.toString() ?: ""),
                    // ★ 审计里也写清"批的是动作不是口令"
                    "approver_note" to (noteFor(outcome.request.kind) ?: ""),
                )
            is DecideOutcome.Rejected ->
                auditById(
                    outcome.request,
                    "device.request.reject",
                    "ok",
                    "device" to outcome.request.deviceId,
                    "kind" to outcome.request.kind,
                    "note_len" to outcome.request.noteLength.toString(),
                )
            is DecideOutcome.Failed ->
                auditById(
                    current,
                    if (approve) "device.request.approve" else "device.request.reject",
                    "failed:${outcome.code}",
                    "device" to current.deviceId,
                    "kind" to current.kind,
                )
        }
        return outcome
    }

    /** 待批列表里给审批人看的那句说明（口令类才有；别的种类返回 null）。 */
    fun noteFor(kind: String): String? = if (kind in ACTION_ONLY_KINDS) APPROVER_NOTE_CREDENTIAL else null

    // ========================================================================
    // 执行（申请人在票期内发起一次）
    // ========================================================================

    fun execute(
        id: String,
        by: AuthenticatedCaller,
        body: Map<String, String>,
    ): ChangeOutcome {
        val request = approvalStore.get(id) ?: return ChangeOutcome.Failed("no_request")
        if (request.requestedBy != by.userId) {
            return ChangeOutcome.Failed("not_requester") // 路由回 404（不承认存在）
        }
        // ★★ 先做**不碰设备**的校验，再烧票 —— 与巡检那条链"precheck 先于 claim"同一个道理：
        //   挑战错/缺字段是**客户端错误**（设备一次都没被碰过），烧掉票只会让"改对了再试一次"
        //   变成 409 already_consumed —— 那是在惩罚一次手滑，而不是在防越权。
        //   ⚠️ 与"执行失败不归还"**不矛盾**：那条针对的是"**已经跑起来之后**的失败"
        //      （分不清设备有没有被碰到）；这里根本没开始跑。
        precheckBeforeClaim(request, body)?.let { failed ->
            auditById(
                request,
                "device.request.execute",
                "failed:${failed.code}",
                "device" to request.deviceId,
                "kind" to request.kind,
                *failed.detail.entries
                    .map { it.key to it.value }
                    .toTypedArray(),
            )
            return failed
        }
        val claim = approvalStore.claim(id, by)
        if (claim is com.oecm.host.approval.ClaimOutcome.Failed) {
            auditById(
                request,
                "device.request.execute",
                "failed:${claim.code}",
                "device" to request.deviceId,
                "kind" to request.kind,
            )
            return ChangeOutcome.Failed(claim.code, claim.detail)
        }
        // ★ 票已烧掉（claim 成功）。**从此之后的失败都不归还**（契约 §3.4）——
        //   下面的每条失败分支都会留审计，故"票去哪了"永远查得到。
        val result = perform(request, by, body)
        return result
    }

    /** 烧票**之前**的校验（只看请求本身，不碰设备表/凭据/设备）。 */
    private fun precheckBeforeClaim(
        request: InspectionRequest,
        body: Map<String, String>,
    ): ChangeOutcome.Failed? =
        when (request.kind) {
            "device.credential.write" -> {
                // ★ 挑战（P8）：覆盖凭据**必须**回传 `confirm=<设备 id>`
                if (body[FIELD_CONFIRM]?.trim() != request.deviceId) {
                    ChangeOutcome.Failed(
                        "challenge_mismatch",
                        mapOf("expected" to request.deviceId, "note" to APPROVER_NOTE_CREDENTIAL),
                    )
                } else if (body["username"]?.trim().isNullOrEmpty() || body["password"].isNullOrEmpty()) {
                    ChangeOutcome.Failed("bad_request", mapOf("message" to "缺少 username / password"))
                } else {
                    null
                }
            }
            "device.trust.confirm" -> {
                val echoed = body["fingerprint"]?.trim().orEmpty()
                val planned = request.payload["fingerprint"].orEmpty()
                if (echoed.isEmpty() || echoed != planned) {
                    ChangeOutcome.Failed("fingerprint_mismatch", mapOf("planned" to planned, "echoed" to echoed))
                } else {
                    null
                }
            }
            else -> null
        }

    private fun perform(
        request: InspectionRequest,
        by: AuthenticatedCaller,
        body: Map<String, String>,
    ): ChangeOutcome {
        val id = request.deviceId
        val outcome: ChangeOutcome =
            when (request.kind) {
                "device.add" -> {
                    val res =
                        try {
                            store.create(
                                id = id,
                                host = request.payload["host"].orEmpty(),
                                port = request.payload["port"]?.toIntOrNull() ?: 830,
                                fingerprint = request.payload["fingerprint"],
                                createdBy = request.requestedBy,
                            )
                        } catch (e: IllegalArgumentException) {
                            return fail(request, by, "bad_request", mapOf("message" to (e.message ?: "字段非法")))
                        }
                    when (res) {
                        is DeviceCreateResult.Created -> {
                            auditById(request, "device.add", "ok", "device" to id, "via" to "device-request")
                            ChangeOutcome.Executed(
                                request,
                                request.kind,
                                mapOf(
                                    "state" to if (res.device.trustConfirmed) "CONFIRMED" else "PENDING_TRUST",
                                ),
                            )
                        }
                        is DeviceCreateResult.Exists -> return fail(request, by, "device_exists", mapOf("device" to id))
                    }
                }
                "device.delete" -> {
                    if (!store.delete(id)) return fail(request, by, "no_device", mapOf("device" to id))
                    val credentialRemoved = credentials.remove(id)
                    auditById(
                        request,
                        "device.delete",
                        "ok",
                        "device" to id,
                        "via" to "device-request",
                        "credential_deleted" to credentialRemoved.toString(),
                    )
                    ChangeOutcome.Executed(
                        request,
                        request.kind,
                        mapOf(
                            "deleted" to "true",
                            "credentialRemaining" to "false",
                        ),
                    )
                }
                "device.trust.confirm" -> {
                    val echoed = body["fingerprint"]?.trim().orEmpty()
                    val planned = request.payload["fingerprint"].orEmpty()
                    if (echoed.isEmpty() || echoed != planned) {
                        // 申请里写的是哪个，执行时就得回传哪个（防"批的是 A、执行的是 B"）。
                        return fail(
                            request,
                            by,
                            "fingerprint_mismatch",
                            mapOf("planned" to planned, "echoed" to echoed),
                        )
                    }
                    when (val c = trust.confirm(store, id, echoed, manual = true)) {
                        is ConfirmOutcome.Ok -> {
                            auditById(
                                request,
                                "device.trust.confirm",
                                "ok",
                                "device" to id,
                                "fingerprint" to c.fingerprint,
                                "source" to "manual",
                                "via" to "device-request",
                            )
                            ChangeOutcome.Executed(
                                request,
                                request.kind,
                                mapOf(
                                    "trust" to "CONFIRMED",
                                    "fingerprint" to c.fingerprint,
                                ),
                            )
                        }
                        is ConfirmOutcome.HostKeyMismatch -> return fail(
                            request,
                            by,
                            "host_key_mismatch",
                            mapOf("seen" to c.echoed, "anchored" to c.anchored),
                        )
                        is ConfirmOutcome.FingerprintMismatch -> return fail(
                            request,
                            by,
                            "fingerprint_mismatch",
                            mapOf("seen" to c.probed, "echoed" to c.echoed),
                        )
                        ConfirmOutcome.NotFound -> return fail(request, by, "no_device", mapOf("device" to id))
                    }
                }
                "device.credential.write" -> {
                    // ★★ 挑战（P8）：覆盖凭据**必须**回传 `confirm=<deviceId>`。
                    //    它防的是"这条票被用在了另一台设备上"（票本身只绑申请 id，不绑设备操作）。
                    if (body[FIELD_CONFIRM]?.trim() != id) {
                        return fail(
                            request,
                            by,
                            "challenge_mismatch",
                            mapOf("expected" to id, "note" to APPROVER_NOTE_CREDENTIAL),
                        )
                    }
                    val username = body["username"]?.trim().orEmpty()
                    val password = body["password"] ?: ""
                    if (username.isEmpty() || password.isEmpty()) {
                        return fail(request, by, "bad_request", mapOf("message" to "缺少 username / password"))
                    }
                    val device = store.get(id) ?: return fail(request, by, "no_device", mapOf("device" to id))
                    // ★★ 人在票上批的是"让这个发起者为该设备换凭据"，**不是**"这个口令是对的" ——
                    //    批准人看不到口令（后端只回长度），所以他批的时候**无法**判断口令对不对。
                    //    ⇒ "这份凭据现在能不能用"只能由**执行路径**自己验，且必须与录入路径
                    //    （`DeviceAdminRoutes.putCredential`）用**同一套**判定与同一个分类，
                    //    否则"手动录入能过、走审批写不进"会变成一条没人查得动的分叉。
                    //    ⚠️ 失败时票**不归还**（fail 的既有契约）：设备可能已经被碰到过，说不清。
                    (credentialValidator.validate(device, username, password) as? ValidationResult.Failed)?.let {
                        return fail(request, by, it.kind.code, mapOf("kind" to it.kind.name))
                    }
                    val overwrite = credentials.has(id)
                    try {
                        credentials.put(id, username, Secret.of(password.toCharArray()))
                    } catch (e: IllegalArgumentException) {
                        return fail(request, by, "bad_request", mapOf("message" to (e.message ?: "字段非法")))
                    }
                    auditById(
                        request,
                        "device.credential.write",
                        "ok",
                        "device" to id,
                        "key" to id,
                        // ★ 只记长度（原文与**散列**都不记）
                        "username_len" to username.length.toString(),
                        "password_len" to password.length.toString(),
                        "overwrite" to overwrite.toString(),
                        "via" to "device-request",
                        "approver_note" to APPROVER_NOTE_CREDENTIAL,
                    )
                    ChangeOutcome.Executed(
                        request,
                        request.kind,
                        mapOf(
                            "stored" to "true",
                            "username_len" to username.length.toString(),
                            "password_len" to password.length.toString(),
                        ),
                    )
                }
                else -> return fail(request, by, "bad_request", mapOf("kind" to request.kind))
            }
        auditById(
            request,
            "device.request.execute",
            "ok",
            "device" to id,
            "kind" to request.kind,
            "action" to request.kind,
        )
        return outcome
    }

    private fun fail(
        request: InspectionRequest,
        by: AuthenticatedCaller,
        code: String,
        detail: Map<String, String>,
    ): ChangeOutcome {
        // ⚠️ 失败也留痕；**票不归还**（契约 §3.4）—— 理由：失败分不清"设备有没有被碰到"。
        auditById(
            request,
            "device.request.execute",
            "failed:$code",
            "device" to request.deviceId,
            "kind" to request.kind,
            *detail.entries.map { it.key to it.value }.toTypedArray(),
        )
        return ChangeOutcome.Failed(code, detail)
    }

    // ========================================================================
    // 审计
    // ========================================================================

    private fun auditById(
        request: InspectionRequest,
        action: String,
        result: String,
        vararg detail: Pair<String, String>,
    ) {
        runtimeProvider().audit.append(
            AuditRecord(
                at = Instant.now(clock),
                actor = Actor(Subject.User(request.requestedBy)),
                action = action,
                result = result,
                detail =
                    buildMap {
                        put("request_id", request.id)
                        put("requested_by", request.requestedBy)
                        put("source", request.requestedSource.wire)
                        put("subject", request.requestedBy)
                        put("via", "http")
                        put("tool", "oecm-http-api")
                        put("api", "1")
                        detail.forEach { (k, v) -> put(k, v) }
                    },
            ),
        )
    }

    private fun audit(
        by: AuthenticatedCaller,
        action: String,
        result: String,
        vararg detail: Pair<String, String>,
    ) {
        runtimeProvider().audit.append(
            AuditRecord(
                at = Instant.now(clock),
                actor = Actor(Subject.User(by.userId)),
                action = action,
                result = result,
                detail =
                    buildMap {
                        put("source", by.source.wire)
                        put("subject", by.subjectId)
                        put("via", "http")
                        put("tool", "oecm-http-api")
                        put("api", "1")
                        detail.forEach { (k, v) -> put(k, v) }
                    },
            ),
        )
    }
}
