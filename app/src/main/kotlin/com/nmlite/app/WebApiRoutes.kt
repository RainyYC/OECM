/*
 * NMLite — app
 * 只读 HTTP 面的路由（**业务内容在 app，鉴权与审计在 host**）
 *
 * ============================================================================
 * 【为什么路由在 app 而不在 host】
 *
 * host **不依赖 engine**，也就看不到 `InspectionReport`；而"报告长什么样、
 * 哪些字段能给出去"是业务问题。故 host 只提供注册式接缝（`WebServer.register`），
 * 由 app 装配时把这条路由接上去 —— 与 DSH 自己的做法同形。
 *
 * ============================================================================
 * 【本笔只有只读路由 —— 这不是"暂时没加"，而是刻意的边界】
 *
 * 用户已裁定"Agent 可写，但每次写需要单次审批"。那需要一条**审批链**
 * （谁能批、批什么、批了多久有效、批完怎么落审计），是**另一笔**的工作。
 * 在那之前，最稳妥的做法不是"先开个口子以后再加审批"，而是
 * **根本不注册任何能触发设备写的路由** —— 没有路由，就没有"忘了加审批"的可能。
 * 故本文件里的路由全部是 GET，且 handler 里**没有**任何能到达传输层/会话的引用
 * （`ReportHub` 是纯内存对象；这条性质由测试的"零 RPC"断言钉住）。
 * ============================================================================
 */
package com.nmlite.app

import com.nmlite.host.web.WebResponse
import com.nmlite.host.web.WebServer

/** 只读路由的注册与 JSON 渲染。 */
object WebApiRoutes {

    /** 巡检报告（只读、幂等）。 */
    const val PATH_INSPECTION_REPORT: String = "/api/inspection-report"

    /** 查询参数：只取某台设备（缺省 = 最近收到的那份）。 */
    const val QUERY_DEVICE: String = "device"

    /**
     * 把只读路由注册到 [server]。返回同一个 server（便于链式装配）。
     *
     * ⚠️ 注册**只发生一次**（server 在 start 之前只允许注册一次，重复注册会抛）。
     */
    fun register(server: WebServer, hub: ReportHub): WebServer {
        server.register("GET", PATH_INSPECTION_REPORT) { request ->
            val requestedDevice = request.query[QUERY_DEVICE]?.trim()?.takeIf { it.isNotEmpty() }
            if (requestedDevice != null) {
                val stored = hub.byDevice(requestedDevice)
                    ?: return@register missing(requestedDevice, hub)
                return@register WebResponse.json(renderReportJson(stored))
            }
            val stored = hub.latest() ?: return@register missing(null, hub)
            WebResponse.json(renderReportJson(stored))
        }
        return server
    }

    /**
     * 还没有报告时的响应。
     *
     * ⚠️ 400 系（而不是 200 + 空报告）：**"没跑过巡检"与"跑了但结论为空"必须分得开**。
     *    若返回 200 + `{"reports":[]}`，调用方会把"没数据"读成"没有任何问题"，
     *    而这两件事的处置完全相反（前者去跑一次巡检，后者才叫正常）。
     * ⚠️ 时态措辞也刻意说清："**本次启动以来**还没有跑过巡检" —— 报告不落盘，
     *    重启后旧报告不会冒充最近一次（见 [ReportHub] 的文件头）。
     */
    private fun missing(requestedDevice: String?, hub: ReportHub): WebResponse {
        val known = hub.deviceIds()
        val hint = if (known.isEmpty()) {
            "本次启动以来还没有跑过巡检（报告只在内存里，重启后需要重新跑一次）。"
        } else {
            "已知设备：${known.joinToString("、")}。"
        }
        val what = requestedDevice?.let { "设备 $it 还没有报告" } ?: "还没有任何巡检报告"
        return WebResponse.error(
            404,
            "no_report",
            "$what：$hint 请先执行一次 `check run`（HTTP 面**不会**替你触发巡检：" +
                "那会让任何持有令牌的人都能让设备被巡检）。",
        )
    }

    /** 报告 → JSON（手工拼装：本项目的离线约束下不引 JSON 库，见 host 的 `WebResponse.quote`）。 */
    internal fun renderReportJson(stored: ReportHub.Stored): String {
        val report = stored.report
        val failCount = report.reports.sumOf { r -> r.results.count { it.status.name == "FAIL" } }
        return buildString {
            append("{")
            append("\"device\":").append(quote(report.device.opaqueId)).append(',')
            append("\"startedAt\":").append(quote(report.startedAt.toString())).append(',')
            append("\"receivedAt\":").append(quote(stored.receivedAt.toString())).append(',')
            append("\"counts\":{")
            append("\"checksWithResults\":").append(report.reports.size).append(',')
            append("\"results\":").append(report.reports.sumOf { it.results.size }).append(',')
            append("\"fail\":").append(failCount).append(',')
            append("\"notRun\":").append(report.notRun.size)
            append("},")
            append("\"reports\":[")
            report.reports.forEachIndexed { i, r ->
                if (i > 0) append(',')
                append("{\"checkId\":").append(quote(r.checkId)).append(",\"results\":[")
                r.results.forEachIndexed { j, c ->
                    if (j > 0) append(',')
                    append("{\"subject\":").append(quote(c.subject))
                    append(",\"status\":").append(quote(c.status.name))
                    append(",\"expected\":").append(quote(c.expected))
                    append(",\"actual\":").append(quote(c.actual))
                    append(",\"detail\":").append(quote(c.detail))
                    append("}")
                }
                append("]}")
            }
            append("],")
            append("\"notRun\":[")
            report.notRun.forEachIndexed { i, n ->
                if (i > 0) append(',')
                append("{\"checkId\":").append(quote(n.checkId))
                append(",\"reason\":").append(quote(n.reason.name))
                append(",\"detail\":").append(quote(n.detail))
                append("}")
            }
            append("]}")
        }
    }

    /** `null` 必须落成 JSON 的 `null`（不是空串：两者在消费侧含义相反）。 */
    private fun quote(value: String?): String = if (value == null) "null" else WebResponse.quote(value)
}
