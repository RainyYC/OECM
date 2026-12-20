/*
 * OECM — app
 * 巡检进度路由：`GET /api/inspection/progress?device=<id>`
 *
 * ============================================================================
 * 【★ 能力选 `inspection.read`：为什么】
 *
 *   "**能看进度**"与"**能发起巡检**"是两件事：
 *     · 看进度只暴露"这台设备正在被巡检 / 巡到第几步 / 结果如何"；
 *     · 发起巡检会让设备**真的被连接、被取数**（有副作用、有时序影响）。
 *   ⇒ 读进度按能力模型的最小集给：`inspection.read`（人、Agent 的 ceiling 都含它）。
 *     这与既有的 `GET /api/inspection-report` 同一条口径：**读面用读能力**。
 *     ⚠️ 若将来有人想"只有能触发的人才能看进度"，那是**收紧**，可以配置化；
 *        但默认不该把"看"绑在"做"上 —— 否则观测面被迫拿到写权限。
 *
 * ============================================================================
 * 【★ 纯读、立刻返回（不做长轮询、不 sleep、不 hold 连接）】
 *
 *   轮询间隔由**前端**定（Lead 裁决：先做轮询）。后端这条路由**永远是纯读**：
 *   它不订阅、不等待、不在服务端攒状态 —— 一次调用 = 一次快照读。
 *   ⇒ 因此它天然支持"前端 1 秒一问"，而服务端不为此持有任何连接或有定时器。
 *
 *   ⚠️ 诚实的措辞（本仓对"措辞精确"有硬纪律）：轮询 1 秒 ⇒ 界面上的数字
 *      **最坏晚 1 秒**。故界面文案应写「每 1 秒刷新」而不是「实时」。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.web.AccessPolicy
import com.oecm.host.web.ApiCapability
import com.oecm.host.web.WebHandler
import com.oecm.host.web.WebRequest
import com.oecm.host.web.WebResponse
import com.oecm.host.web.WebServer

object InspectionProgressRoutes {
    /** `GET`：读某台设备的巡检进度。 */
    const val PATH_INSPECTION_PROGRESS: String = "/api/inspection/progress"

    /** 查询参数名（与既有 `WebApiRoutes.QUERY_DEVICE` 同形：`device`）。 */
    const val QUERY_DEVICE: String = "device"

    internal fun register(
        server: WebServer,
        trigger: InspectionTrigger,
    ): WebServer {
        val handler = WebHandler { request -> handle(request, trigger) }
        server.register("GET", PATH_INSPECTION_PROGRESS, AccessPolicy.fixed(ApiCapability.INSPECTION_READ), handler)
        return server
    }

    private fun handle(
        request: WebRequest,
        trigger: InspectionTrigger,
    ): WebResponse {
        // ---- 能力（403，先于 404：不泄露"哪台设备在跑"）----
        if (ApiCapability.INSPECTION_READ !in request.caller.capabilities) {
            return WebResponse(
                403,
                errorBody(
                    "missing_capability",
                    "该令牌没有 ${ApiCapability.INSPECTION_READ.wire} 能力（读进度是读面）",
                    "required" to ApiCapability.INSPECTION_READ.wire,
                    "source" to request.caller.source.wire,
                ),
            )
        }
        val device = request.query[QUERY_DEVICE]?.trim().orEmpty()
        if (device.isEmpty()) {
            return WebResponse.error(400, "bad_request", "缺少 $QUERY_DEVICE 参数")
        }
        if (device.any { it.isISOControl() }) {
            return WebResponse.error(400, "bad_request", "$QUERY_DEVICE 含控制字符")
        }

        // ---- 纯读 ----
        val progress =
            trigger.progress.get(device)
                ?: return WebResponse.error(
                    404,
                    "no_progress",
                    "这台设备没有在跑的巡检，也没有可说的历史（⚠️ 这不是「进度 0%」）——" +
                        "巡检由 POST $PATH_INSPECTION_PROGRESS 之外的触发端点发起（见 InspectionTriggerRoutes）",
                )

        return WebResponse(200, json(progress))
    }

    /**
     * 进度响应体（**照抄后端既有词汇**）：
     *
     * ```jsonc
     * {
     *   "device": "MOCK2",
     *   "state": "RUNNING",          // JobState：PENDING/RUNNING/SUCCESS/FAILED/CANCELLED
     *   "doneSteps": 3,              // 已完成阶段数
     *   "totalSteps": 5,             // 总阶段数 = 哨兵 + 4 步取数（InspectionPhase 的个数）
     *   "currentStep": "topologies", // 正在做的那一步（可能是 "sentry"；null = 没有在跑）
     *   "startedAt": "2026-…Z",
     *   "finishedAt": null,          // 结束后才有
     *   "failedStep": null,          // 失败停在哪一步（null = 没失败）
     *   "message": null,             // 失败时说清"第几步、为什么"
     *   "sentry": {                  // ★ 前置哨兵这一步的结局（null = 还没走到它）
     *     "state": "ran",            //   ran | skipped | failed
     *     "reason": null,            //   skipped/failed 的原因（机读闭集）
     *     "ports": 272,              //   ran：触发了几个口（个数）
     *     "terminalState": "NORMAL", //   ran：轮询汇总的终态
     *     "polls": 5,                //   ran：轮询次数
     *     "elapsedMs": 1512          //   ran：这一步耗时
     *   }
     * }
     * ```
     *
     * ⚠️ `sentry.state=skipped` 时，`#9` 读到的是**设备当前值**（不是本轮检测结果）——
     *    面板要据此把 #9 的结论标成"非本轮"而不是直接显示 PASS。
     *
     * ⚠️ **不返回**品牌/型号等设备档案字段：进度只需要"哪台设备"，
     *    而设备档案那一侧正在被另一笔改动（去品牌型号），这里不与之耦合。
     */
    internal fun json(p: InspectionProgress): String =
        buildString {
            append('{')
            append("\"device\":").append(WebResponse.quote(p.deviceId)).append(',')
            append("\"state\":").append(WebResponse.quote(p.state.name)).append(',')
            append("\"doneSteps\":").append(p.doneSteps).append(',')
            append("\"totalSteps\":").append(p.totalSteps).append(',')
            append("\"currentStep\":").append(p.currentStep?.wire?.let { WebResponse.quote(it) } ?: "null").append(',')
            append("\"startedAt\":").append(WebResponse.quote(p.startedAt.toString())).append(',')
            append(
                "\"finishedAt\":",
            ).append(p.finishedAt?.let { WebResponse.quote(it.toString()) } ?: "null").append(',')
            append("\"failedStep\":").append(p.failedStep?.wire?.let { WebResponse.quote(it) } ?: "null").append(',')
            append("\"message\":").append(p.message?.let { WebResponse.quote(it) } ?: "null").append(',')
            append("\"sentry\":").append(sentryJson(p.sentry))
            append('}')
        }

    /**
     * 前置哨兵结局 → JSON（进度与报告**共用这一份**：两处形状必须一致，否则面板要写两套解析）。
     *
     * ```jsonc
     * null                                                // 还没走到这一步
     * {"state":"ran","ports":272,"terminalState":"NORMAL","polls":5,"elapsedMs":1512}
     * {"state":"skipped","reason":"no_capability"}
     * {"state":"failed","reason":"timeout"}
     * ```
     * ⚠️ 不输出 `null` 字段（只在有值时给键）：面板按"键在不在"就能区分 ran/skipped/failed，
     *    不必再判 null——少一层判空就少一处写错的机会。
     */
    internal fun sentryJson(s: SentryProgress?): String {
        if (s == null) return "null"
        return buildString {
            append('{')
            append("\"state\":").append(WebResponse.quote(s.state.wire))
            s.reason?.let { append(",\"reason\":").append(WebResponse.quote(it)) }
            s.ports?.let { append(",\"ports\":").append(it) }
            s.terminalState?.let { append(",\"terminalState\":").append(WebResponse.quote(it)) }
            s.polls?.let { append(",\"polls\":").append(it) }
            s.elapsedMs?.let { append(",\"elapsedMs\":").append(it) }
            s.stalled.takeIf { it }?.let { append(",\"stalled\":true") }
            // ★ 检测进行中的进度（估算）；结束后为 null（进度条该消失，最终事实看上面的字段）
            s.progress?.let { p ->
                append(",\"progress\":{")
                append("\"settled\":").append(p.settled).append(',')
                append("\"total\":").append(p.total).append(',')
                append("\"notTestable\":").append(p.notTestable).append(',')
                append("\"etaMs\":").append(p.etaMs)
                append('}')
            }
            append('}')
        }
    }

    private fun errorBody(
        code: String,
        message: String,
        vararg extra: Pair<String, String>,
    ): String =
        buildString {
            append('{')
            append("\"error\":").append(WebResponse.quote(code)).append(',')
            append("\"message\":").append(WebResponse.quote(message))
            extra.forEach { (k, v) ->
                append(',').append(WebResponse.quote(k)).append(':').append(WebResponse.quote(v))
            }
            append('}')
        }
}
