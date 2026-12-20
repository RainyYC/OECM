/*
 * OECM — app
 * 审批链的路由（契约 §5.1 里除"人直接触发"之外的那几条）
 *
 * ============================================================================
 * 【⚠️ 与契约 §5.1 的一处**路径形状**偏差（必须让 lead 知道）】
 *
 * 契约写的是 `POST /api/inspection/requests/{id}/approve` 这种**路径参数**形式。
 * 但 `WebServer.register(method, path, handler)` 是**精确匹配**（`host/…/WebServer.kt`），
 * 没有任何通配/前缀机制；而 `WebServer*` 属于**另一笔并行任务**的写范围（不许动）。
 * ⇒ 本笔把 id 放进**请求体**（`{"id":"req-…"}`）与**查询串**（`GET …requests?id=req-…`），
 *    **语义与状态码逐条不变**（能力 403、404、409 的六种 code、202/200 口径都一样），
 *    只是形状不同。契约一旦允许改 `WebServer`，把下面那张 [ROUTES] 表里的路径换成
 *    `{id}` 形式即可（**路径只写一处**，就是为了这一天的成本最小）。
 *
 * ============================================================================
 * 【状态码的顺序（契约 §5.4）】
 *
 *   401 由 `HttpApiServer` **在路由查找之前**处理（未鉴权者不得从 404/405 的差别里
 *       枚举出有哪些路径）——本文件不介入。
 *   403 在**路由命中之后**（未知路径一律 404，不以 403 泄露存在性），且**先于** 400/404：
 *       能力不够时连"这条申请在不在"都不该告诉他。
 *   404 `no_request` 同时覆盖"不存在"与"不属于你"（不区分 —— 403 会承认它存在）。
 *   409 **优先于** 429（"正在跑/状态不允许"比"太快"更具体）。
 *   202 只给**触发类**（开始一件异步的事）；**200 给状态变更类**（批准/拒绝/执行是同步完成的）
 *       —— 契约 §5.4：202 用在批准上会让人以为"还在处理"，而审批链最怕状态含糊。
 *
 * ============================================================================
 * 【Agent 看不到待批准列表，但**不是瞎的**（契约 §5.1）】
 *
 *   `GET /api/inspection/requests`（列表）要求 `approval.decide` ⇒ agent 令牌 403；
 *   而 `GET /api/inspection/requests?id=…`（**自己那一条**）本体或批准人都能查 ⇒ 它能看到
 *   "我这条还在等 / 被批了 / 被拒了 / 过期了"。少一个**诱导面**，不等于让人瞎等。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.approval.ApproverIdentity
import com.oecm.host.approval.DecideOutcome
import com.oecm.host.approval.InspectionRequest
import com.oecm.host.web.AccessPolicy
import com.oecm.host.web.ApiCapability
import com.oecm.host.web.WebRequest
import com.oecm.host.web.WebResponse
import com.oecm.host.web.WebServer

/** 审批链的路由与常量。 */
object InspectionApprovalRoutes {
    /** `POST` 发起申请 / `GET` 列出待批（或 `?id=` 单条）。 */
    const val PATH_REQUESTS: String = "/api/inspection/requests"

    /** `POST` 批准。 */
    const val PATH_APPROVE: String = "/api/inspection/requests/approve"

    /** `POST` 拒绝。 */
    const val PATH_REJECT: String = "/api/inspection/requests/reject"

    /** `POST` 申请人执行已批准的申请。 */
    const val PATH_EXECUTE: String = "/api/inspection/requests/execute"

    /** 查询参数：单条查询用。 */
    const val QUERY_ID: String = "id"

    /**
     * 全部路由的**唯一清单**（路径形状若要改成 `{id}` 形式，只动这里与三个 handle）。
     *
     * ⚠️ 这张表也是"非 GET 路由恰好是白名单"那条断言的输入之一（契约 §7.2 ①）。
     */
    val ROUTES: List<Pair<String, String>> =
        listOf(
            "POST" to PATH_REQUESTS,
            "GET" to PATH_REQUESTS,
            "POST" to PATH_APPROVE,
            "POST" to PATH_REJECT,
            "POST" to PATH_EXECUTE,
        )

    internal fun register(
        server: WebServer,
        approval: InspectionApproval,
        config: AppConfig,
        env: Map<String, String>,
    ): WebServer {
        server.register(
            "POST",
            PATH_REQUESTS,
            AccessPolicy.fixed(ApiCapability.INSPECTION_REQUEST),
        ) { r -> create(r, approval, config, env) }
        server.register(
            "GET",
            PATH_REQUESTS,
            AccessPolicy.listOrOwn("id", ApiCapability.APPROVAL_DECIDE),
        ) { r -> read(r, approval) }
        server.register(
            "POST",
            PATH_APPROVE,
            AccessPolicy.fixed(ApiCapability.APPROVAL_DECIDE),
        ) { r -> decide(r, approval, approve = true) }
        server.register(
            "POST",
            PATH_REJECT,
            AccessPolicy.fixed(ApiCapability.APPROVAL_DECIDE),
        ) { r -> decide(r, approval, approve = false) }
        server.register(
            "POST",
            PATH_EXECUTE,
            AccessPolicy.fixed(ApiCapability.INSPECTION_REQUEST),
        ) { r -> execute(r, approval) }
        return server
    }

    // ========================================================================
    // POST /requests —— 申请（202）
    // ========================================================================

    private fun create(
        request: WebRequest,
        approval: InspectionApproval,
        config: AppConfig,
        env: Map<String, String>,
    ): WebResponse {
        val caller = request.caller
        requireCapability(
            caller.capabilities.contains(ApiCapability.INSPECTION_REQUEST),
            caller,
            ApiCapability.INSPECTION_REQUEST,
        )?.let { return it }

        val fields = parseBody(request) ?: return badBody()
        val device = fields["device"]?.trim().orEmpty()
        if (device.isEmpty()) return WebResponse.error(400, "bad_request", "缺少 device 字段")
        if (device.any { it.isISOControl() }) return WebResponse.error(400, "bad_request", "device 字段含控制字符")
        val reason = fields["reason"]?.trim()?.takeIf { it.isNotEmpty() }
        if ((reason?.length ?: 0) > InspectionTriggerRoutes.MAX_REASON_LENGTH) {
            return WebResponse.error(
                400,
                "bad_request",
                "reason 超长（上限 ${InspectionTriggerRoutes.MAX_REASON_LENGTH} 字）",
            )
        }
        if ((reason ?: "").any { it.isISOControl() && it != '\n' && it != '\t' }) {
            return WebResponse.error(400, "bad_request", "reason 含控制字符")
        }

        // 设备预检（404）：与触发路由**共用同一个函数**（见 InspectionPreflight 的文件头）。
        when (val pre = InspectionPreflight.check(config, device, env, approval.catalog())) {
            is PreflightResult.Ok -> Unit
            is PreflightResult.UnknownDevice -> {
                approval.auditRefusal(caller, device, pre.reason, reason?.length ?: 0)
                return unknownDevice()
            }
            is PreflightResult.NotTrusted -> {
                // ★ P7 的一致性：**申请阶段也拒**（同一个 409）。
                //   否则会出现"申请成功 → 人批准 → 执行时才 409"—— 浪费一次人工审批，
                //   而申请人在最早的时刻就该知道"这台还没确认信任"。
                approval.auditRefusal(caller, device, "trust_not_confirmed", reason?.length ?: 0)
                return WebResponse(
                    409,
                    InspectionTriggerRoutes.jsonBody(
                        "trust_not_confirmed",
                        "该设备的信任锚还没确认（PENDING_TRUST）：先探测指纹并确认，再申请/触发巡检。",
                        "device" to device,
                        "required" to "trust.confirm",
                    ),
                )
            }
        }

        val created = approval.create(caller, device, reason)
        return WebResponse(
            status = 202,
            body =
                InspectionTriggerRoutes.jsonObject(
                    "id" to created.id,
                    "state" to created.state.wire,
                    "device" to created.deviceId,
                    "digest" to created.paramsDigest,
                    "expiresAt" to created.expiresAt.toString(),
                ),
        )
    }

    // ========================================================================
    // GET /requests —— 列待批（要 approval.decide）或 ?id= 单条（本人或批准人）
    // ========================================================================

    private fun read(
        request: WebRequest,
        approval: InspectionApproval,
    ): WebResponse {
        val caller = request.caller
        val id = request.query[QUERY_ID]?.trim()?.takeIf { it.isNotEmpty() }
        if (id != null) {
            // ⚠️ 单条查询**不**要求 approval.decide：申请人要能看自己那条（否则它是瞎的）。
            val stored = approval.find(id)
            if (stored == null || !approval.visibleTo(stored, caller)) return noRequest()
            return WebResponse(200, body = renderOne(stored))
        }
        requireCapability(
            caller.capabilities.contains(ApiCapability.APPROVAL_DECIDE),
            caller,
            ApiCapability.APPROVAL_DECIDE,
        )?.let { return it }
        val pending = approval.listPending()
        return WebResponse(
            200,
            body =
                InspectionTriggerRoutes.jsonObject(
                    "requests" to pending.joinToString(",", "[", "]") { renderOne(it) },
                    "count" to pending.size.toString(),
                ),
        )
    }

    // ========================================================================
    // POST /approve · /reject —— 只接受 ApproverIdentity（类型级保证）
    // ========================================================================

    private fun decide(
        request: WebRequest,
        approval: InspectionApproval,
        approve: Boolean,
    ): WebResponse {
        val caller = request.caller
        // ★ 这里就是"Agent 不得批准"的**使用点**：拿不到身份 ⇒ 403（契约 §3.3）。
        //   ⚠️ 注意 403 的 reason 是**能力**，不是"你不是人" —— 对外只说"缺哪个能力"，
        //      不把"来源判定"的细节讲给调用方（那是服务端的内部口径）。
        val identity =
            ApproverIdentity.of(caller)
                ?: return requireCapability(false, caller, ApiCapability.APPROVAL_DECIDE)!!

        val fields = parseBody(request) ?: return badBody()
        val id = fields["id"]?.trim().orEmpty()
        if (id.isEmpty()) return WebResponse.error(400, "bad_request", "缺少 id 字段")
        val digest = fields["digest"]?.trim()
        if (approve && digest.isNullOrEmpty()) {
            return WebResponse.error(400, "bad_request", "批准必须回传 digest（防盲签：见契约 §3.7）")
        }
        val note = fields["note"]?.trim()?.takeIf { it.isNotEmpty() }
        if ((note?.length ?: 0) > InspectionTriggerRoutes.MAX_REASON_LENGTH) {
            return WebResponse.error(400, "bad_request", "note 超长（上限 ${InspectionTriggerRoutes.MAX_REASON_LENGTH} 字）")
        }

        return when (val outcome = approval.decide(id, identity, approve, digest, note)) {
            is DecideOutcome.Approved ->
                WebResponse(
                    200,
                    body =
                        InspectionTriggerRoutes.jsonObject(
                            "id" to outcome.request.id,
                            "state" to outcome.request.state.wire,
                            "device" to outcome.request.deviceId,
                            "decidedBy" to (outcome.request.decidedBy ?: ""),
                            "approvedUntil" to (outcome.request.approvedUntil?.toString() ?: ""),
                            "digest" to outcome.request.paramsDigest,
                        ),
                )
            is DecideOutcome.Rejected ->
                WebResponse(
                    200,
                    body =
                        InspectionTriggerRoutes.jsonObject(
                            "id" to outcome.request.id,
                            "state" to outcome.request.state.wire,
                            "decidedBy" to (outcome.request.decidedBy ?: ""),
                        ),
                )
            is DecideOutcome.Failed -> failure(outcome.code, outcome.detail)
        }
    }

    // ========================================================================
    // POST /execute —— 申请人本人在票期内执行（202）
    // ========================================================================

    private fun execute(
        request: WebRequest,
        approval: InspectionApproval,
    ): WebResponse {
        val caller = request.caller
        requireCapability(
            caller.capabilities.contains(ApiCapability.INSPECTION_REQUEST),
            caller,
            ApiCapability.INSPECTION_REQUEST,
        )?.let { return it }

        val fields = parseBody(request) ?: return badBody()
        val id = fields["id"]?.trim().orEmpty()
        if (id.isEmpty()) return WebResponse.error(400, "bad_request", "缺少 id 字段")

        return when (val outcome = approval.execute(id, caller)) {
            is ExecuteOutcome.Accepted ->
                WebResponse(
                    status = 202,
                    body =
                        InspectionTriggerRoutes.jsonObject(
                            "requestId" to outcome.request.id,
                            "state" to "RUNNING",
                            "device" to outcome.request.deviceId,
                            "jobId" to outcome.jobId,
                            "startedAt" to outcome.startedAt.toString(),
                        ),
                )
            is ExecuteOutcome.Failed -> failure(outcome.code, outcome.detail)
        }
    }

    // ========================================================================
    // 共用的应答构造
    // ========================================================================

    /** 409 家族 / 403 not_requester / 404 no_request 的映射（契约 §5.4，逐个码定死）。 */
    private fun failure(
        code: String,
        detail: Map<String, String>,
    ): WebResponse =
        when (code) {
            "no_request" -> noRequest()
            // ⚠️ not_requester 用 403：他不是"看不见这条"，而是"这条不是给他执行的"（契约 §5.4）。
            "not_requester" -> WebResponse.error(403, "not_requester", "这条申请不是发给你的：执行只能由申请人发起")
            // ★ 自批：自己申请的自己批 —— 409 而不是 403（请求合法，"状态不允许"才是原因），
            //   与 digest_mismatch 同一档。审计里会记下这次尝试（见 decide 的调用方）。
            "self_approval" -> conflict("self_approval", "不能批自己发起的申请：审批的意义是另一个人看过", detail)
            "already_decided" -> conflict("already_decided", "这条申请已经被处理过（不重复处理）", detail)
            "expired" -> conflict("expired", "这条申请已经过了待批有效期（不复活，请重新申请）", detail)
            "ticket_expired" -> conflict("ticket_expired", "批准已过票期（批了但没执行）—— 请重新申请", detail)
            "already_consumed" -> conflict("already_consumed", "这张票已经被执行过（单次：一次批准只能执行一次）", detail)
            "not_approved" -> conflict("not_approved", "这条申请还没有被批准（先批准，再执行）", detail)
            "digest_mismatch" ->
                conflict(
                    "digest_mismatch",
                    "回传的摘要与申请里的不一致 —— 你看到的那份与要批的那份不是同一件事",
                    detail,
                )
            "inspection_running" -> conflict("inspection_running", "该设备正在巡检（409 优先于 429）", detail)
            "too_frequent" -> {
                val millis = detail["retryAfterMillis"]?.toLongOrNull() ?: 0L
                WebResponse(
                    status = 429,
                    body =
                        InspectionTriggerRoutes.jsonBody(
                            "too_frequent",
                            "距上次触发不足最短间隔",
                            *detail.map { (k, v) -> k to v }.toTypedArray(),
                        ),
                    headers = mapOf("Retry-After" to (((millis + 999) / 1000).coerceAtLeast(1)).toString()),
                )
            }
            else -> WebResponse.error(409, code, "状态不允许这次操作")
        }

    private fun conflict(
        code: String,
        message: String,
        detail: Map<String, String>,
    ): WebResponse =
        WebResponse(
            409,
            InspectionTriggerRoutes.jsonBody(
                code,
                message,
                *detail
                    .map { (k, v) ->
                        k to v
                    }.toTypedArray(),
            ),
        )

    private fun noRequest(): WebResponse = WebResponse.error(404, "no_request", "没有这条申请（不存在，或不属于你 —— 两者刻意不区分）")

    private fun unknownDevice(): WebResponse =
        WebResponse.error(
            404,
            "unknown_device",
            "设备不在纳管名单里（或档案里没有这台设备）——两者刻意不区分，避免泄露设备存在性",
        )

    private fun badBody(): WebResponse =
        WebResponse.error(
            400,
            "bad_request",
            "请求体必须是扁平的 {\"字段\":\"字符串\"} 对象（不支持嵌套/数组/数字）",
        )

    /** 能力不足 ⇒ 403（**在路由命中之后**，且**先于** 400/404）。 */
    private fun requireCapability(
        ok: Boolean,
        caller: com.oecm.host.web.AuthenticatedCaller,
        capability: ApiCapability,
    ): WebResponse? {
        if (ok) return null
        return WebResponse(
            403,
            InspectionTriggerRoutes.jsonBody(
                "missing_capability",
                "该令牌没有 ${capability.wire} 能力（来源：${caller.source.wire}）",
                "required" to capability.wire,
                "source" to caller.source.wire,
            ),
        )
    }

    private fun parseBody(request: WebRequest): Map<String, String>? {
        if (request.body.toByteArray(Charsets.UTF_8).size > InspectionTriggerRoutes.MAX_BODY_BYTES) return null
        return InspectionTriggerRoutes.parseFlatJson(request.body)
    }

    /** 单条申请的 JSON（**唯一的**一条渲染实现：列表与单条查询共用，避免两处漂移）。 */
    internal fun renderOne(r: InspectionRequest): String =
        InspectionTriggerRoutes.jsonObject(
            "id" to r.id,
            "state" to r.state.wire,
            "device" to r.deviceId,
            "requestedBy" to r.requestedBy,
            "requestedSource" to r.requestedSource.wire,
            "requestedAt" to r.requestedAt.toString(),
            // ⚠️ 自由文本（reason）**只在这里**出现（给批准人看）；审计里只有长度（契约 §6.4）。
            "reason" to (r.reason ?: ""),
            "digest" to r.paramsDigest,
            "expiresAt" to r.expiresAt.toString(),
            "decidedBy" to (r.decidedBy ?: ""),
            "decidedAt" to (r.decidedAt?.toString() ?: ""),
            "approvedUntil" to (r.approvedUntil?.toString() ?: ""),
            "consumedAt" to (r.consumedAt?.toString() ?: ""),
            "jobId" to (r.jobId ?: ""),
        )
}
