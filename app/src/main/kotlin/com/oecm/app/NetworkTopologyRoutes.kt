/*
 * OECM — app
 * OXC 组网拓扑 HTTP 端点：
 *   POST /api/network/topology/import   （network.topology.import；全量替换参数面拓扑）
 *   GET  /api/network/topology/view     （device.read；只读缓存，不触发 NETCONF）
 *   POST /api/network/topology/refresh  （network.topology.refresh + device.read；只读刷新）
 *
 * ============================================================================
 * 【边界】
 *   · 导入只写网管数据库，不写设备；请求体不回显、不进审计、不进日志。
 *   · 刷新只触发既有只读交叉取数（由 OxcTopologyService 调度），不传任意地址/命令。
 *   · 三条路由沿用项目既有能力模型（ApiCapability + AccessPolicy + HttpActionAudit）。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.audit.AuditLog
import com.oecm.host.security.Log
import com.oecm.host.security.Logs
import com.oecm.host.web.AccessPolicy
import com.oecm.host.web.ApiCapability
import com.oecm.host.web.AuthenticatedCaller
import com.oecm.host.web.WebHandler
import com.oecm.host.web.WebRequest
import com.oecm.host.web.WebResponse
import com.oecm.host.web.WebServer
import java.time.Clock

object NetworkTopologyRoutes {
    const val PATH_IMPORT: String = "/api/network/topology/import"
    const val PATH_VIEW: String = "/api/network/topology/view"
    const val PATH_REFRESH: String = "/api/network/topology/refresh"
    const val PATH_PORT_LOAD: String = "/api/network/topology/port-load"

    const val ACTION_IMPORT: String = "network.topology.import"
    const val ACTION_REFRESH: String = "network.topology.refresh"

    /** 导入请求体上限（与交接文档建议的 16 MiB 起步一致）。 */
    const val MAX_IMPORT_BODY_BYTES: Int = 16 * 1024 * 1024

    val ROUTES: List<Pair<String, String>> =
        listOf(
            "POST" to PATH_IMPORT,
            "GET" to PATH_VIEW,
            "POST" to PATH_REFRESH,
            "GET" to PATH_PORT_LOAD,
        )

    private val log: Log = Logs.logger("app.network-topology-routes")

    internal fun register(
        server: WebServer,
        service: OxcTopologyService,
        audit: AuditLog,
        clock: Clock,
        switchLoad: SwitchPortLoadService? = null,
    ): WebServer {
        server.register(
            method = "GET",
            path = PATH_VIEW,
            policy = AccessPolicy.fixed(ApiCapability.DEVICE_READ),
            handler = WebHandler { request -> handleView(request, service) },
        )
        server.register(
            method = "POST",
            path = PATH_IMPORT,
            policy = AccessPolicy.fixed(ApiCapability.NETWORK_TOPOLOGY_IMPORT),
            maxBodyBytes = MAX_IMPORT_BODY_BYTES,
            handler = WebHandler { request -> handleImport(request, service, audit, clock) },
        )
        server.register(
            method = "POST",
            path = PATH_REFRESH,
            policy = AccessPolicy.fixed(ApiCapability.NETWORK_TOPOLOGY_REFRESH),
            handler = WebHandler { request -> handleRefresh(request, service, audit, clock, switchLoad) },
        )
        server.register(
            method = "GET",
            path = PATH_PORT_LOAD,
            policy = AccessPolicy.fixed(ApiCapability.DEVICE_READ),
            handler = WebHandler { request -> handlePortLoad(request, service, switchLoad) },
        )
        return server
    }

    // ========================================================================
    // GET /api/network/topology/view
    // ========================================================================

    internal fun handleView(
        request: WebRequest,
        service: OxcTopologyService,
    ): WebResponse {
        if (ApiCapability.DEVICE_READ !in request.caller.capabilities) {
            return missingCapability(request.caller, ApiCapability.DEVICE_READ)
        }
        return WebResponse(
            status = 200,
            body = service.viewJson(),
            headers = mapOf("Cache-Control" to "no-store"),
        )
    }

    // ========================================================================
    // GET /api/network/topology/port-load
    // ========================================================================

    internal fun handlePortLoad(
        request: WebRequest,
        service: OxcTopologyService,
        switchLoad: SwitchPortLoadService? = null,
    ): WebResponse {
        if (ApiCapability.DEVICE_READ !in request.caller.capabilities) {
            return missingCapability(request.caller, ApiCapability.DEVICE_READ)
        }
        val body = switchLoad?.viewJson() ?: service.switchLoadJson()
        return WebResponse(
            status = 200,
            body = body,
            headers = mapOf("Cache-Control" to "no-store"),
        )
    }

    // ========================================================================
    // POST /api/network/topology/import
    // ========================================================================

    internal fun handleImport(
        request: WebRequest,
        service: OxcTopologyService,
        audit: AuditLog,
        clock: Clock,
    ): WebResponse {
        val caller = request.caller
        if (ApiCapability.NETWORK_TOPOLOGY_IMPORT !in caller.capabilities) {
            return missingCapability(caller, ApiCapability.NETWORK_TOPOLOGY_IMPORT)
        }
        val contentType = request.headers["content-type"].orEmpty()
        val mediaType = contentType.substringBefore(';').trim().lowercase()
        if (mediaType != "application/json") {
            auditImport(audit, clock, caller, "failed:unsupported_media_type", "errorCode" to "unsupported_media_type")
            return topologyError(415, "unsupported_media_type", "Content-Type 必须为 application/json")
        }
        val (expectedRevision, ifMatchInvalid) = parseIfMatch(request.headers["if-match"])
        if (ifMatchInvalid) {
            auditImport(audit, clock, caller, "failed:bad_request", "errorCode" to "bad_request")
            return topologyError(400, "bad_request", "If-Match 必须是十进制 revision")
        }
        val outcome =
            try {
                service.importJson(request.body, expectedRevision)
            } catch (e: Throwable) {
                // ⚠️ 不把请求体或异常消息写进日志/响应；只记录异常类型。
                log.error("组网拓扑导入处理异常（${e::class.simpleName}）")
                auditImport(audit, clock, caller, "failed:internal_error", "errorCode" to "internal_error")
                return topologyError(500, "internal_error", "组网拓扑导入失败（细节见服务端日志）")
            }
        return when (outcome) {
            is TopologyImportOutcome.Success -> {
                auditImport(
                    audit,
                    clock,
                    caller,
                    "ok",
                    "requestId" to outcome.requestId,
                    "revision" to outcome.revision.toString(),
                    "mappedPorts" to outcome.summary.mappedPortCount.toString(),
                    "changed" to outcome.changed.toString(),
                )
                WebResponse.json(renderImportSuccess(outcome))
            }
            is TopologyImportOutcome.Failure -> {
                val details = ArrayList<Pair<String, String>>()
                outcome.requestId?.let { details += "requestId" to it }
                outcome.revision?.let { details += "revision" to it.toString() }
                details += "errorCode" to outcome.code
                auditImport(audit, clock, caller, "failed:${outcome.code}", *details.toTypedArray())
                topologyError(
                    status = outcome.status,
                    code = outcome.code,
                    message = outcome.message,
                    path = outcome.path,
                    requestId = outcome.requestId,
                    revision = outcome.revision,
                )
            }
        }
    }

    private fun renderImportSuccess(s: TopologyImportOutcome.Success): String =
        buildString {
            append('{')
            append("\"requestId\":").append(WebResponse.quote(s.requestId)).append(',')
            append("\"revision\":").append(s.revision).append(',')
            append("\"changed\":").append(s.changed).append(',')
            append("\"summary\":{")
            append("\"oxcCount\":").append(s.summary.oxcCount).append(',')
            append("\"groupCount\":").append(s.summary.groupCount).append(',')
            append("\"mappedPortCount\":").append(s.summary.mappedPortCount).append(',')
            append("\"ignoredEdgeCount\":").append(s.summary.ignoredEdgeCount).append(',')
            append("\"duplicateEdgeCount\":").append(s.summary.duplicateEdgeCount).append('}')
            append(",\"warnings\":[")
            s.warnings.forEachIndexed { i, w ->
                if (i > 0) append(',')
                append("{\"oxcIp\":").append(WebResponse.quote(w.oxcIp))
                append(",\"code\":").append(WebResponse.quote(w.code)).append('}')
            }
            append("]}")
        }

    // ========================================================================
    // POST /api/network/topology/refresh
    // ========================================================================

    internal fun handleRefresh(
        request: WebRequest,
        service: OxcTopologyService,
        audit: AuditLog,
        clock: Clock,
        switchLoad: SwitchPortLoadService? = null,
    ): WebResponse {
        val caller = request.caller
        if (ApiCapability.DEVICE_READ !in caller.capabilities) {
            auditRefresh(audit, clock, caller, "failed:missing_capability", "errorCode" to "missing_capability")
            return missingCapability(caller, ApiCapability.DEVICE_READ)
        }
        val body = request.body.trim()
        if (body.isNotEmpty() && body != "{}") {
            auditRefresh(audit, clock, caller, "failed:bad_request", "errorCode" to "bad_request")
            return topologyError(400, "bad_request", "刷新请求体必须为空对象 {}")
        }
        return when (val outcome = service.requestRefresh()) {
            RefreshOutcome.NotImported -> {
                auditRefresh(
                    audit,
                    clock,
                    caller,
                    "failed:topology_not_imported",
                    "errorCode" to "topology_not_imported",
                )
                topologyError(409, "topology_not_imported", "尚未导入组网拓扑")
            }
            is RefreshOutcome.Accepted -> {
                val v = outcome.value
                runCatching { switchLoad?.triggerRefresh() }
                    .onFailure { log.warn("触发交换机端口负载刷新失败：${it::class.simpleName}") }
                auditRefresh(
                    audit,
                    clock,
                    caller,
                    "ok",
                    "refreshId" to v.refreshId,
                    "revision" to v.revision.toString(),
                    "coalesced" to v.coalesced.toString(),
                )
                WebResponse(
                    status = v.status,
                    body =
                        buildString {
                            append('{')
                            append("\"revision\":").append(v.revision).append(',')
                            append("\"refreshId\":").append(WebResponse.quote(v.refreshId)).append(',')
                            append("\"accepted\":").append(v.accepted).append(',')
                            append("\"coalesced\":").append(v.coalesced)
                            append('}')
                        },
                )
            }
        }
    }

    // ========================================================================
    // 公共响应/审计
    // ========================================================================

    private fun missingCapability(
        caller: AuthenticatedCaller,
        capability: ApiCapability,
    ): WebResponse =
        WebResponse(
            403,
            InspectionTriggerRoutes.jsonBody(
                "missing_capability",
                "该令牌没有 ${capability.wire} 能力",
                "required" to capability.wire,
                "source" to caller.source.wire,
                "subject" to caller.subjectId,
            ),
        )

    private fun topologyError(
        status: Int,
        code: String,
        message: String,
        path: String? = null,
        requestId: String? = null,
        revision: Long? = null,
    ): WebResponse =
        WebResponse(
            status,
            buildString {
                append('{')
                append("\"error\":").append(WebResponse.quote(code)).append(',')
                append("\"code\":").append(WebResponse.quote(code)).append(',')
                append("\"message\":").append(WebResponse.quote(message))
                path?.let { append(",\"path\":").append(WebResponse.quote(it)) }
                requestId?.let { append(",\"requestId\":").append(WebResponse.quote(it)) }
                revision?.let { append(",\"revision\":").append(it) }
                append('}')
            },
        )

    private fun parseIfMatch(raw: String?): Pair<Long?, Boolean> {
        if (raw == null) return null to false
        var text = raw.trim()
        if (text == "*") return null to false
        if (text.startsWith("W/")) text = text.substring(2).trim()
        if (text.length >= 2 && text.startsWith("\"") && text.endsWith("\"")) {
            text = text.substring(1, text.length - 1)
        }
        val n = text.toLongOrNull()
        if (n == null || n < 0) return null to true
        return n to false
    }

    private fun auditImport(
        audit: AuditLog,
        clock: Clock,
        caller: AuthenticatedCaller,
        result: String,
        vararg detail: Pair<String, String>,
    ) {
        HttpActionAudit.append(audit, clock, caller, ACTION_IMPORT, result, *detail)
    }

    private fun auditRefresh(
        audit: AuditLog,
        clock: Clock,
        caller: AuthenticatedCaller,
        result: String,
        vararg detail: Pair<String, String>,
    ) {
        HttpActionAudit.append(audit, clock, caller, ACTION_REFRESH, result, *detail)
    }
}
