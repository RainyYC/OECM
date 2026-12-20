/*
 * OECM — app
 * 巡检触发路由（**契约 §5**，t63 定稿）：`POST /api/inspection/triggers`
 *
 * ============================================================================
 * 【为什么单独一个文件，而不是塞进 WebApiRoutes】
 *
 *   `WebApiRoutes` 的文件头写着一条**性质**："本文件里的路由全部是 GET，
 *   handler 里没有任何能到达传输层/会话的引用"。那条性质值得原样保留：
 *   读面纯度本身就是一道断言（测试用它证明"只读面不可能写设备"）。
 *   触发路由放进本文件后，两者互不污染，各自的断言都能继续成立。
 *
 * ============================================================================
 * 【状态码的顺序（契约 §5.4，逐条都有理由）】
 *
 *   401 由 HttpApiServer **在路由查找之前**处理（未鉴权者不得从 404/405 的差别里
 *       枚举出存在哪些路径）——本文件不介入。
 *   403 在**路由命中之后**：未知路径一律 404，**不得**以 403 泄露存在性。
 *   403 先于 400/404：能力不够时连"这台设备在不在档"都不该告诉他。
 *   404 `unknown_device` 同时覆盖"档案里没有"与"不在纳管白名单里"——
 *       ⚠️ **不用 403 区分**：那会泄露"这台设备存在但不在名单里"（与 t32 同一纪律）。
 *       拒绝的**真原因**只进审计（运维查得到，客户端看不到）。
 *   409 优先于 429：**在跑**（现在不行）与**太快**（慢一点）是两件事。
 *
 * ============================================================================
 * 【⚠️ 本笔不含审批链】（那是另一笔）
 *   Agent 令牌打到这条路由**必 403**：`ceiling(agent)` 不含 `inspection.trigger`。
 *   Agent 只能走 `POST /api/inspection/requests`（下一笔），由人批准后执行。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.web.AccessPolicy
import com.oecm.host.web.ApiCapability
import com.oecm.host.web.WebHandler
import com.oecm.host.web.WebRequest
import com.oecm.host.web.WebResponse
import com.oecm.host.web.WebServer

/** 触发路由的路径与常量（**一处常量**：契约改名时只动这里）。 */
object InspectionTriggerRoutes {
    /** `POST`：人直接触发一次巡检（契约 §5.1）。 */
    const val PATH_INSPECTION_TRIGGERS: String = "/api/inspection/triggers"

    /** 请求体上限（契约 §5.2：未知字段忽略，但总长 ≤ 4KB，避免 body 当垃圾桶）。 */
    const val MAX_BODY_BYTES: Int = 4 * 1024

    /** `reason` 的记录上限（契约 §5.5 的 `oecm.inspection.maxReasonLength` 默认值）。 */
    const val MAX_REASON_LENGTH: Int = 200

    /**
     * 注册触发路由。
     *
     * @param env 凭据引用的取值环境（与 CLI 同源：`check run` 也从 env 取引用）。
     */
    internal fun register(
        server: WebServer,
        trigger: InspectionTrigger,
        config: AppConfig,
        env: Map<String, String>,
    ): WebServer {
        val handler = WebHandler { request -> handle(request, trigger, config, env) }
        server.register("POST", PATH_INSPECTION_TRIGGERS, AccessPolicy.fixed(ApiCapability.INSPECTION_TRIGGER), handler)
        return server
    }

    // ========================================================================
    // handler
    // ========================================================================

    private fun handle(
        request: WebRequest,
        trigger: InspectionTrigger,
        config: AppConfig,
        env: Map<String, String>,
    ): WebResponse {
        val caller = request.caller

        // ---- ① 能力（403，先于 400/404）----
        // ⚠️ 只有**路由命中之后**才会走到这里 ⇒ 未知路径仍然是 404，不以 403 泄露存在性。
        if (ApiCapability.INSPECTION_TRIGGER !in caller.capabilities) {
            // ⚠️ body 里带 required/source（**不回显令牌**）：这条 403 是"Agent 只能申请"
            //    这一约束的**对外可见**代价（契约 §5.4）。
            return WebResponse(
                403,
                jsonBody(
                    "missing_capability",
                    "该令牌没有 inspection.trigger 能力：${caller.source.wire} 来源只能申请" +
                        "（POST /api/inspection/requests），由人批准后执行。",
                    "required" to ApiCapability.INSPECTION_TRIGGER.wire,
                    "source" to caller.source.wire,
                ),
            )
        }

        // ---- ② 请求体（400）----
        if (request.body.toByteArray(Charsets.UTF_8).size > MAX_BODY_BYTES) {
            return WebResponse.error(400, "bad_request", "请求体过大（上限 ${MAX_BODY_BYTES} 字节）")
        }
        val fields =
            parseFlatJson(request.body)
                ?: return WebResponse.error(
                    400,
                    "bad_request",
                    "请求体必须是扁平的 {\"字段\":\"字符串\"} 对象（不支持嵌套/数组/数字）",
                )
        val device = fields["device"]?.trim().orEmpty()
        if (device.isEmpty()) {
            return WebResponse.error(400, "bad_request", "缺少 device 字段")
        }
        if (device.any { it.isISOControl() }) {
            return WebResponse.error(400, "bad_request", "device 字段含控制字符")
        }
        // ⚠️ reason 是**自由文本**：审计里只记长度，不记原文（契约 §6：
        //    运维在理由框里粘含口令的工单是常见失误，而审计是长期追加式的）。
        val reasonLength = fields["reason"]?.trim()?.length ?: 0
        if (reasonLength > MAX_REASON_LENGTH) {
            return WebResponse.error(400, "bad_request", "reason 超长（上限 $MAX_REASON_LENGTH 字）")
        }

        // ---- ③ 设备预检（404）----
        // ⚠️ 用的是**就是** CLI 那条闸的同一份实现（`DeviceRegistry.decide`），且与
        //    审批路由的 `/requests` **共用同一个函数**（[InspectionPreflight]）——
        //    两条路由各写一份"档案 → 白名单 → 凭据"必然分叉，而分叉的症状是
        //    "某条入口的 404 与另一条不一样"（最难发现的一类不一致）。
        when (val pre = InspectionPreflight.check(config, device, env, trigger.catalog())) {
            is PreflightResult.Ok -> Unit
            is PreflightResult.UnknownDevice -> {
                trigger.auditRefusal(device, caller, pre.reason, reasonLength)
                return unknownDevice()
            }
            is PreflightResult.NotTrusted -> {
                // ★ P7：在表里但锚未确认 ⇒ 409（不是 404 —— 持有人看得到它，404 只会让人以为"没保存"）
                trigger.auditRefusal(device, caller, "trust_not_confirmed", reasonLength)
                return WebResponse(
                    409,
                    InspectionTriggerRoutes.jsonBody(
                        "trust_not_confirmed",
                        "该设备的信任锚还没确认：先探测指纹并与设备控制台核对，再确认信任（PENDING_TRUST）。",
                        "device" to device,
                        "required" to "trust.confirm",
                    ),
                )
            }
        }

        // ---- ④ 单飞 / 间隔（409 优先于 429）→ 202 ----
        return when (val result = trigger.trigger(device, caller, reasonLength)) {
            is TriggerResult.Accepted ->
                WebResponse(
                    status = 202,
                    body =
                        jsonObject(
                            "requestId" to result.jobId,
                            "state" to "RUNNING",
                            "device" to device,
                            "startedAt" to result.startedAt.toString(),
                        ),
                )
            is TriggerResult.Busy ->
                WebResponse(
                    409,
                    jsonBody(
                        "inspection_running",
                        "该设备正在巡检（jobId=${result.jobId}，by=${result.by}）",
                        "runningRequestId" to result.jobId,
                        "runningSince" to result.startedAt.toString(),
                        "runningBy" to result.by,
                    ),
                )
            is TriggerResult.TooSoon ->
                WebResponse(
                    status = 429,
                    body =
                        jsonBody(
                            "too_frequent",
                            "距上次触发不足最短间隔（还需约 ${result.retryAfterMillis}ms）",
                            "retryAfterMillis" to result.retryAfterMillis.toString(),
                        ),
                    headers = mapOf("Retry-After" to retryAfterSeconds(result.retryAfterMillis)),
                )
        }
    }

    private fun unknownDevice(): WebResponse =
        WebResponse.error(
            404,
            "unknown_device",
            "设备不在纳管名单里（或档案里没有这台设备）——两者刻意不区分，避免泄露设备存在性",
        )

    /** `Retry-After` 按**秒**（HTTP 规定），向上取整；至少 1 秒（0 会被读成"立刻可以"）。 */
    private fun retryAfterSeconds(millis: Long): String = (((millis + 999) / 1000).coerceAtLeast(1)).toString()

    // ========================================================================
    // 手写扁平 JSON（契约 §5.2：不引 JSON 库；**不做**比"做一半"安全）
    // ========================================================================

    /** @return null = 不是扁平 `{字符串:字符串}` 对象。 */
    internal fun parseFlatJson(body: String): Map<String, String>? {
        val text = body.trim()
        if (text.isEmpty()) return emptyMap() // 空体 = 没有字段（由调用方判必需字段）
        if (!text.startsWith("{") || !text.endsWith("}")) return null
        val inner = text.substring(1, text.length - 1).trim()
        if (inner.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        var i = 0
        while (i < inner.length) {
            while (i < inner.length && (inner[i] == ',' || inner[i].isWhitespace())) i++
            if (i >= inner.length) break
            if (inner[i] != '"') return null // 键必须是字符串、且必须带引号
            val keyEnd = inner.indexOf('"', i + 1)
            if (keyEnd < 0) return null
            val key = unescape(inner.substring(i + 1, keyEnd)) ?: return null
            i = keyEnd + 1
            while (i < inner.length && inner[i].isWhitespace()) i++
            if (i >= inner.length || inner[i] != ':') return null
            i++
            while (i < inner.length && inner[i].isWhitespace()) i++
            if (i >= inner.length || inner[i] != '"') return null // 值必须是字符串（不接受数字/数组/嵌套）
            var j = i + 1
            val sb = StringBuilder()
            var closed = false
            while (j < inner.length) {
                val c = inner[j]
                if (c == '\\' && j + 1 < inner.length) {
                    sb.append(c).append(inner[j + 1])
                    j += 2
                    continue
                }
                if (c == '"') {
                    closed = true
                    break
                }
                sb.append(c)
                j++
            }
            if (!closed) return null
            val value = unescape(sb.toString()) ?: return null
            out[key] = value
            i = j + 1
        }
        return out
    }

    private fun unescape(raw: String): String? {
        val sb = StringBuilder()
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\') {
                if (i + 1 >= raw.length) return null
                when (val e = raw[i + 1]) {
                    '"', '\\', '/' -> sb.append(e)
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    'u' -> {
                        if (i + 5 >= raw.length) return null
                        val hex = raw.substring(i + 2, i + 6)
                        val code = hex.toIntOrNull(16) ?: return null
                        sb.append(code.toChar())
                        i += 4
                    }
                    else -> return null
                }
                i += 2
                continue
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    internal fun jsonObject(vararg pairs: Pair<String, String>): String =
        pairs.joinToString(prefix = "{", postfix = "}") { (k, v) -> "${WebResponse.quote(k)}:${WebResponse.quote(v)}" }

    /**
     * 拼一个 JSON 对象，但**值按原样嵌入**（调用方保证它已经是合法 JSON）。
     *
     * ★ 为什么必须有这个：数组/嵌套对象不能走 [jsonObject] —— 那条会把整串**转义成字符串**
     *   （`"devices":"[{…}]"` 而不是 `"devices":[{…}]`）。这个 bug 由 t74 的用例抓到过：
     *   响应"看起来有内容"，但客户端拿到的是一个**字符串**，解析必炸。
     */
    internal fun jsonRaw(vararg pairs: Pair<String, String>): String =
        pairs.joinToString(prefix = "{", postfix = "}") { (k, v) -> "${WebResponse.quote(k)}:$v" }

    internal fun jsonBody(
        code: String,
        message: String,
        vararg extra: Pair<String, String>,
    ): String = jsonObject(*arrayOf("error" to code, "message" to message), *extra)
}
