/*
 * OECM — app
 * 设备变更申请的六条端点（t74 切片④/⑤）：申请 / 列待批 / 单条 / 批准 / 拒绝 / 执行
 *
 * ============================================================================
 * 【状态码沿用既有约定（与巡检那条链逐字一致）】
 *  · **202**：申请已排队、执行已开始（"触发类"）；
 *  · **200**：状态变更（批准/拒绝）与查询；
 *  · **403**：缺能力（**路由命中之后**；不确认存在性）；
 *  · **404**：不存在**或**不该给你看（细看由 `visibleTo` 决定）——
 *    两者刻意不区分，否则等于承认"这条存在、只是不给你看"；
 *  · **409**：状态/挑战冲突（`challenge_mismatch` / `digest_mismatch` / `not_approved` /
 *    `already_consumed` / `device_exists` / `host_key_mismatch` …）；
 *  · **400**：只收扁平 `{字符串:字符串}`；
 *  · **429**：只属于巡检的限流，本链不涉及（但 409 仍优先于它有朝一日出现的位置）。
 *
 * ============================================================================
 * 【★ 口令的两条入口与"审批人看不到口令"】
 *  本文件**不接收** `password`：申请时若出现口令形状的字段 ⇒ 400（口令只能走
 *  "直接写凭据"或"执行时提交"这两条路）。待批列表里 `device.credential.write` 这条
 *  只带 `approverNote`（见 [DeviceChangeRequests.APPROVER_NOTE_CREDENTIAL]）——
 *  这句说明**必须**跟着记录一起交出去，否则批准人会以为自己对那个口令把过关。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.approval.ApproverIdentity
import com.oecm.host.approval.DecideOutcome
import com.oecm.host.approval.InspectionRequest
import com.oecm.host.security.CredentialFieldLint
import com.oecm.host.web.AccessPolicy
import com.oecm.host.web.ApiCapability
import com.oecm.host.web.WebRequest
import com.oecm.host.web.WebResponse
import com.oecm.host.web.WebServer

object DeviceChangeRequestRoutes {
    /** `POST` 申请（202） / `GET` 列待批（200）。 */
    const val PATH_REQUESTS: String = "/api/device-requests"

    const val PATH_APPROVE: String = "/api/device-requests/approve"
    const val PATH_REJECT: String = "/api/device-requests/reject"
    const val PATH_EXECUTE: String = "/api/device-requests/execute"

    /** 查询参数：单条查询（`{id}` 形态做不到，见 t65 §11.6）。 */
    const val QUERY_ID: String = "id"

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
        requests: DeviceChangeRequests,
        config: AppConfig,
    ): WebServer {
        server.register(
            "POST",
            PATH_REQUESTS,
            AccessPolicy.fixed(ApiCapability.DEVICE_REQUEST),
        ) { r -> create(r, requests) }
        server.register("GET", PATH_REQUESTS, AccessPolicy.listOrOwn("id", ApiCapability.APPROVAL_DECIDE)) { r ->
            // 同一个路径两种行为：带 `?id=` ⇒ 单条（本人或批准人）；不带 ⇒ 待批列表（要 approval.decide）。
            if (r.query[QUERY_ID].isNullOrBlank()) list(r, requests) else one(r, requests)
        }
        server.register(
            "POST",
            PATH_APPROVE,
            AccessPolicy.fixed(ApiCapability.APPROVAL_DECIDE),
        ) { r -> decide(r, requests, approve = true) }
        server.register(
            "POST",
            PATH_REJECT,
            AccessPolicy.fixed(ApiCapability.APPROVAL_DECIDE),
        ) { r -> decide(r, requests, approve = false) }
        server.register(
            "POST",
            PATH_EXECUTE,
            AccessPolicy.fixed(ApiCapability.DEVICE_REQUEST),
        ) { r -> execute(r, requests) }
        return server
    }

    // ========================================================================
    // 申请
    // ========================================================================

    private fun create(
        request: WebRequest,
        requests: DeviceChangeRequests,
    ): WebResponse {
        capability(request.caller, ApiCapability.DEVICE_REQUEST)?.let { return it }
        val fields = parseBody(request) ?: return badBody()
        // ★ 口令不许走错门：申请里出现口令形状的键 ⇒ 400（口令只在"执行"时才提交）。
        CredentialFieldLint.firstOffendingBodyField(fields.keys)?.let {
            return WebResponse.error(
                400,
                "bad_request",
                "申请不接受凭据字段：口令与用户名在执行时才提交" +
                    "（审批人看不到口令，见待批列表里的 approverNote）",
            )
        }
        val kind = fields["kind"]?.trim().orEmpty()
        val device = fields["device"]?.trim().orEmpty()
        val reason = fields["reason"]?.trim()?.takeIf { it.isNotEmpty() }
        if (kind.isEmpty() || device.isEmpty()) return badField("缺少 kind 或 device")
        if ((reason?.length ?: 0) > InspectionTriggerRoutes.MAX_REASON_LENGTH) {
            return badField("reason 超长（上限 ${InspectionTriggerRoutes.MAX_REASON_LENGTH} 字）")
        }
        if ((reason ?: "").any { it.isISOControl() && it != '\n' && it != '\t' }) return badField("reason 含控制字符")
        // payload：**只允许在册字段**（绝不把任意键塞进申请记录）
        val payload =
            ALLOWED_PAYLOAD[fields["kind"]?.trim()]?.let { allowed ->
                fields.filterKeys { it in allowed }
            } ?: emptyMap()
        return when (val outcome = requests.create(request.caller, kind, device, reason, payload)) {
            is ChangeOutcome.Pending ->
                WebResponse(
                    202,
                    body =
                        InspectionTriggerRoutes.jsonRaw(
                            "id" to "\"${outcome.request.id}\"",
                            "state" to "\"${outcome.request.state.wire}\"",
                            "device" to "\"${outcome.request.deviceId}\"",
                            "kind" to "\"${outcome.request.kind}\"",
                            "paramsDigest" to "\"${outcome.request.paramsDigest}\"",
                            "expiresAt" to "\"${outcome.request.expiresAt}\"",
                        ),
                )
            is ChangeOutcome.Executed -> error("create 不可能执行")
            is ChangeOutcome.Failed -> failed(outcome)
        }
    }

    // ========================================================================
    // 查询
    // ========================================================================

    private fun list(
        request: WebRequest,
        requests: DeviceChangeRequests,
    ): WebResponse {
        capability(request.caller, ApiCapability.APPROVAL_DECIDE)?.let { return it }
        val pending = requests.listPending()
        return WebResponse(
            200,
            body =
                InspectionTriggerRoutes.jsonRaw(
                    "requests" to pending.joinToString(",", "[", "]") { render(it, requests) },
                    "count" to pending.size.toString(),
                ),
        )
    }

    /** 单条：`?id=`。本人或 `approval.decide` 可见；否则 404（不承认存在）。 */
    private fun one(
        request: WebRequest,
        requests: DeviceChangeRequests,
    ): WebResponse {
        val id = request.query[QUERY_ID]?.trim().orEmpty()
        if (id.isEmpty()) return badField("缺少查询参数 $QUERY_ID")
        val found = requests.get(id) ?: return noRequest()
        if (!requests.visibleTo(found, request.caller)) return noRequest()
        return WebResponse(200, body = render(found, requests))
    }

    // ========================================================================
    // 批准 / 拒绝
    // ========================================================================

    private fun decide(
        request: WebRequest,
        requests: DeviceChangeRequests,
        approve: Boolean,
    ): WebResponse {
        capability(request.caller, ApiCapability.APPROVAL_DECIDE)?.let { return it }
        // ★ 与巡检同一条类型级保证：只有**人**能拿到 ApproverIdentity（agent 即便手搓能力也拿不到）。
        val approver =
            ApproverIdentity.of(request.caller) ?: return WebResponse(
                403,
                InspectionTriggerRoutes.jsonBody(
                    "not_an_approver",
                    "批准必须是「人」：该令牌没有 approval.decide，或来源不是 human",
                    "required" to ApiCapability.APPROVAL_DECIDE.wire,
                    "source" to request.caller.source.wire,
                ),
            )
        val fields = parseBody(request) ?: return badBody()
        val id = fields["id"]?.trim().orEmpty()
        if (id.isEmpty()) return badField("缺少 id")
        val outcome =
            requests.decide(
                id = id,
                by = approver,
                approve = approve,
                digest = fields["digest"]?.trim()?.takeIf { it.isNotEmpty() },
                confirm = fields["confirm"]?.trim()?.takeIf { it.isNotEmpty() },
                note = fields["note"]?.trim()?.takeIf { it.isNotEmpty() },
            )
        return when (outcome) {
            is DecideOutcome.Approved -> WebResponse(200, body = render(outcome.request, requests))
            is DecideOutcome.Rejected -> WebResponse(200, body = render(outcome.request, requests))
            is DecideOutcome.Failed ->
                when (outcome.code) {
                    "no_request" -> noRequest()
                    else ->
                        WebResponse(
                            409,
                            InspectionTriggerRoutes.jsonBody(
                                outcome.code,
                                messageFor(outcome.code),
                                *outcome.detail.toList().toTypedArray(),
                            ),
                        )
                }
        }
    }

    // ========================================================================
    // 执行
    // ========================================================================

    private fun execute(
        request: WebRequest,
        requests: DeviceChangeRequests,
    ): WebResponse {
        capability(request.caller, ApiCapability.DEVICE_REQUEST)?.let { return it }
        val fields = parseBody(request) ?: return badBody()
        val id = fields["id"]?.trim().orEmpty()
        if (id.isEmpty()) return badField("缺少 id")
        return when (val outcome = requests.execute(id, request.caller, fields)) {
            is ChangeOutcome.Executed ->
                WebResponse(
                    202,
                    body =
                        InspectionTriggerRoutes.jsonRaw(
                            "id" to "\"${outcome.request.id}\"",
                            "state" to "\"${outcome.request.state.wire}\"",
                            "kind" to "\"${outcome.kind}\"",
                            // ★ 回执里只有"存下了 + 长度"（绝不含口令，也**连 username 都不回显**）
                            "detail" to
                                outcome.detail.entries.joinToString(",", "{", "}") { (k, v) ->
                                    "\"$k\":\"${v.replace("\\", "\\\\").replace("\"", "\\\"")}\""
                                },
                        ),
                )
            is ChangeOutcome.Pending -> error("execute 不可能排队")
            is ChangeOutcome.Failed ->
                when (outcome.code) {
                    // ★ 未找到与"不该给你看"都用 404（不确认存在性）
                    "no_request", "not_requester" -> noRequest()
                    else ->
                        WebResponse(
                            409,
                            InspectionTriggerRoutes.jsonBody(
                                outcome.code,
                                messageFor(outcome.code),
                                *outcome.detail.toList().toTypedArray(),
                            ),
                        )
                }
        }
    }

    // ========================================================================
    // 共用
    // ========================================================================

    /** 允许出现在申请 payload 里的键（**白名单**：其它键一律丢掉，绝不进申请记录）。 */
    private val ALLOWED_PAYLOAD: Map<String, Set<String>> =
        mapOf(
            "device.add" to setOf("host", "port", "fingerprint"),
            "device.delete" to emptySet(),
            "device.trust.confirm" to setOf("fingerprint"),
            // ★ 换凭据：**空的** —— 口令与用户名只在执行时提交（见文件头）
            "device.credential.write" to emptySet(),
        )

    private fun render(
        r: InspectionRequest,
        requests: DeviceChangeRequests,
    ): String =
        InspectionTriggerRoutes.jsonObject(
            "id" to r.id,
            "kind" to r.kind,
            "device" to r.deviceId,
            "state" to r.state.wire,
            "requestedBy" to r.requestedBy,
            "requestedSource" to r.requestedSource.wire,
            "requestedAt" to r.requestedAt.toString(),
            "expiresAt" to r.expiresAt.toString(),
            "paramsDigest" to r.paramsDigest,
            "reason" to (r.reason ?: ""),
            "reason_len" to r.reasonLength.toString(),
            "payload" to
                r.payload
                    .toSortedMap()
                    .entries
                    .joinToString(",", "{", "}") { (k, v) -> "\"$k\":\"$v\"" },
            // ★★ 这句是"审批人看不到口令"的**唯一出口**：没有它，批准人会以为自己对口令把过关。
            "approverNote" to (requests.noteFor(r.kind) ?: ""),
            "note" to (r.note ?: ""),
        )

    private fun messageFor(code: String): String =
        when (code) {
            "challenge_mismatch" ->
                "挑战不符：覆盖凭据必须回传 confirm=<设备 id>（防「批的是 A、执行的是 B」）。" +
                    "审批人看不到口令：他批准的是「让 Agent 为该设备换凭据」，不是某个具体口令。"
            "digest_mismatch" ->
                "回传的摘要与这条申请不符（先取待批列表，回传面板上显示的那一串）"
            "not_approved" -> "这条申请还没被批准（或批准已过期），不能执行"
            "already_consumed" -> "这张票已经用过了（单次消费：执行失败也不归还）"
            "already_decided" -> "这条申请已经被决定过了"
            // ★ 自批：自己申请的自己批 —— 审计里会记下这次尝试
            "self_approval" -> "不能批自己发起的申请：审批的意义是另一个人看过"
            "expired" -> "这条申请已过期（设备变更的待批窗口是 30 分钟）"
            "device_exists" -> "该设备 id 已被占用"
            "fingerprint_mismatch" -> "回传的指纹与申请里写的不一致"
            "host_key_mismatch" -> "对端指纹与已确认的锚不符（要改锚：撤销 → 重探 → 重确认）"
            "no_device" -> "设备不在纳管名单里"
            "bad_request" -> "请求内容不合法"
            // ★★ 凭据验证的四类：文案**取自** [ValidationResult.Kind] 本身，不在这里另抄一份。
            //    抄一份的代价是"手动录入说 A、走审批说 B" —— 同一件事两种说法；而默认那句
            //    （"该操作未被允许"）更糟：它把"这份凭据在这台设备上不成立"说成了**权限问题**，
            //    于是人去看令牌、找管理员，而真相只是口令错了或对端身份可疑。
            else ->
                ValidationResult.Kind.entries
                    .firstOrNull { it.code == code }
                    ?.message
                    ?: "该操作未被允许（$code）"
        }

    private fun parseBody(request: WebRequest): Map<String, String>? {
        if (request.body.toByteArray(Charsets.UTF_8).size > InspectionTriggerRoutes.MAX_BODY_BYTES) return null
        return InspectionTriggerRoutes.parseFlatJson(request.body)
    }

    private fun badBody(): WebResponse =
        WebResponse.error(
            400,
            "bad_request",
            "请求体必须是扁平的 {\"字段\":\"字符串\"} 对象（不支持嵌套/数组/数字）",
        )

    private fun badField(message: String): WebResponse = WebResponse.error(400, "bad_request", message)

    private fun noRequest(): WebResponse =
        WebResponse.error(
            404,
            "no_request",
            "申请不存在，或不该给你看（两者刻意不区分）",
        )

    private fun failed(outcome: ChangeOutcome.Failed): WebResponse {
        val status =
            when (outcome.code) {
                "no_device", "no_request" -> 404
                "bad_request" -> 400
                "device_exists" -> 409
                else -> 409
            }
        return WebResponse(
            status,
            InspectionTriggerRoutes.jsonBody(
                outcome.code,
                messageFor(outcome.code),
                *outcome.detail.toList().toTypedArray(),
            ),
        )
    }

    private fun capability(
        caller: com.oecm.host.web.AuthenticatedCaller,
        capability: ApiCapability,
    ): WebResponse? {
        if (capability in caller.capabilities) return null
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
}
