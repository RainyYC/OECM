/*
 * OECM — app
 * 只读 HTTP 面的路由（**业务内容在 app，鉴权与审计在 host**）
 *
 * ============================================================================
 * 【本文件的端点（能力 → 路径）】
 *
 *   GET /api/inspection-report                    （inspection.read）最近**收到**的那份报告
 *   GET /api/inspection-report?id=<deviceId>      （inspection.read）该设备最近一次的报告
 *
 *   ★ 不带 `id` ⇒ 行为与加这个参数之前**不变**（仍然是最近收到的那份）。
 *   ★ `id` 的旧别名 `device` 保留（已发布的面板/脚本还在用）；两个都给时 `id` 优先。
 *   ★ 某台设备在 [ReportHub] 里没有报告 ⇒ 404 + 既有 `no_report` code。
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
 *
 * ============================================================================
 * 【两处"唯一事实来源"（避免前端/插件各自转述而漂移）】
 *
 *  1. **检查项名称** ← [CheckPlan.PLANNED]（§2 表格的原文，app 侧本来就有的计划表）。
 *     ⚠️ 刻意**不**在插件里给 `CheckItem` 加 name、也**不**在 host 或前端另存一张表：
 *        插件加 name 会与 §14.3 的配置节漂移（同一项在两处有名字），
 *        前端另存一张表则会在 §2 改名后继续显示旧名 —— 两种漂移都不会报错。
 *        `CheckPlan` 是"计划里有哪些项"的唯一出处，名称就跟着它走。
 *        ⚠️ 查不到名称的 checkId（理论上只会在有人绕过计划表时出现）⇒ 给 `null`，
 *        **不要**回退成"用 id 拼一个名字"（那会让漂移变成静默）。
 *
 *  2. **notRun 的口径** ← [com.oecm.engine.InspectionReport.NotRunReason] 的
 *     `meaning` / `owner` 两个字段（engine 的模型）。API 直接把它们**作为数据**给出，
 *     前端不再转述任何 KDoc 文本（转述必然漂移：文档改了、前端那句没改，面板就开始撒谎）。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.web.AccessPolicy
import com.oecm.host.web.ApiCapability
import com.oecm.host.web.WebResponse
import com.oecm.host.web.WebServer
import com.oecm.southbound.model.CheckStatus

/** 只读路由的注册与 JSON 渲染。 */
object WebApiRoutes {
    /** 巡检报告（只读、幂等）。 */
    const val PATH_INSPECTION_REPORT: String = "/api/inspection-report"

    /**
     * 查询参数：只取某台设备（缺省 = 最近收到的那份）。
     *
     * ★ 契约名是 `id`（面板按 `?id=<deviceId>` 写）；设备 id 不是秘密，查询串可以接受。
     */
    const val QUERY_ID: String = "id"

    /**
     * 查询参数 `id` 的**旧别名**（`?device=`）。
     *
     * ⚠️ 保留而不是改名：已经发布的面板/脚本在用 `device`，把同一含义改名会让它们
     *    静默变成"最近一份"。只新增 `id`，旧写法继续工作；两个都给时 `id` 优先。
     */
    const val QUERY_DEVICE: String = "device"

    /**
     * 把只读路由注册到 [server]。返回同一个 server（便于链式装配）。
     *
     * ⚠️ 注册**只发生一次**（server 在 start 之前只允许注册一次，重复注册会抛）。
     */
    internal fun register(
        server: WebServer,
        hub: ReportHub,
        /**
         * 读报告所需的能力（契约 §5.1）。默认 [ApiCapability.INSPECTION_READ]。
         *
         * ⚠️ 今天**所有**令牌都含它（`ceiling(human)` 与 `ceiling(agent)` 都含），
         *    故行为不变；但把要求**写下来**之后，"只读面需要什么能力"就不再靠口头约定——
         *    将来若有人给某个令牌收窄能力，这条会在 403 里明确说出来。
         */
        capability: ApiCapability = ApiCapability.INSPECTION_READ,
    ): WebServer {
        server.register("GET", PATH_INSPECTION_REPORT, AccessPolicy.fixed(ApiCapability.INSPECTION_READ)) { request ->
            if (capability !in request.caller.capabilities) {
                // 与触发路由同一形状的 403（能力不足是**对外可见**的代价，不回显令牌）。
                return@register WebResponse(
                    403,
                    """{"error":"missing_capability","message":"该令牌没有 ${capability.wire} 能力","required":${WebResponse.quote(
                        capability.wire,
                    )},"source":${WebResponse.quote(request.caller.source.wire)}}""",
                )
            }
            // `id` 是契约名；`device` 是旧别名（见常量 KDoc）。空串按"没给"处理 ⇒ 落回最近一份。
            val requestedDevice =
                request.query[QUERY_ID]?.trim()?.takeIf { it.isNotEmpty() }
                    ?: request.query[QUERY_DEVICE]?.trim()?.takeIf { it.isNotEmpty() }
            if (requestedDevice != null) {
                val stored =
                    hub.byDevice(requestedDevice)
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
     *
     * ★ **"设备 id 不存在"与"这台设备还没有报告"刻意给出同一个 404 `no_report`**：
     *   本路由的唯一事实来源是 [ReportHub]，而它只记得"收到过报告的设备"——
     *   "设备在纳管表里但没跑过"与"id 打错"在这里**不可区分**。要区分就得在路由里再接
     *   一份设备表，那会让只读面多一个数据源，也把"哪些设备存在"泄露给任何持
     *   `inspection.read` 的令牌。故两者响应相同，提示里列出已知设备 id，让调用方自己核对。
     */
    private fun missing(
        requestedDevice: String?,
        hub: ReportHub,
    ): WebResponse {
        val known = hub.deviceIds()
        val hint =
            if (known.isEmpty()) {
                "本次启动以来还没有跑过巡检（报告只在内存里，重启后需要重新跑一次）。"
            } else {
                "已知设备：${known.joinToString("、")}。"
            }
        val what = requestedDevice?.let { "设备 $it 还没有报告" } ?: "还没有任何巡检报告"
        return WebResponse.error(
            404,
            "no_report",
            "$what：$hint 请先执行一次 check run（HTTP 面不会替你触发巡检：" +
                "那会让任何持有令牌的人都能让设备被巡检）。",
        )
    }

    /** 报告 → JSON（手工拼装：本项目的离线约束下不引 JSON 库，见 host 的 `WebResponse.quote`）。 */
    internal fun renderReportJson(stored: ReportHub.Stored): String = renderReportJson(stored, emptyMap())

    /**
     * 同上，另加若干顶层字段。
     *
     * ⚠️ 给"实时结论"用：它要知道**这份结论基于哪一刻的数据**（`basedOn`）。
     *    用参数而不是事后拼字符串：那会让"JSON 是否合法"取决于拼接点，且极易漏逗号。
     */
    internal fun renderReportJson(
        stored: ReportHub.Stored,
        extras: Map<String, String>,
    ): String {
        val report = stored.report
        // ⚠️ 用**具名常量**比较，不用字符串 "FAIL"（t55）：字符串比较会在改名时静默失配，
        //    也会让"这个汇总依赖哪些状态"这件事变得不可搜索。
        val failCount = report.reports.sumOf { r -> r.results.count { it.status == CheckStatus.FAIL } }
        return buildString {
            append("{")
            append("\"device\":").append(quote(report.device.opaqueId)).append(',')
            append("\"startedAt\":").append(quote(report.startedAt.toString())).append(',')
            append("\"receivedAt\":").append(quote(stored.receivedAt.toString())).append(',')
            // ★ 这一轮前置哨兵的结局（与报告**同一轮**，见 `ReportHub.Stored.sentry`）：
            //    #9 的结论可能只是设备遗留值，读报告的人必须能看出"这轮到底测没测"。
            append("\"sentry\":").append(InspectionProgressRoutes.sentryJson(stored.sentry)).append(',')
            append("\"counts\":{")
            append("\"checksWithResults\":").append(report.reports.size).append(',')
            append("\"results\":").append(report.reports.sumOf { it.results.size }).append(',')
            append("\"fail\":").append(failCount).append(',')
            append("\"notRun\":").append(report.notRun.size)
            append("},")
            extras.forEach { (k, v) -> append(quote(k)).append(':').append(v).append(',') }
            append("\"reports\":[")
            report.reports.forEachIndexed { i, r ->
                if (i > 0) append(',')
                append("{\"checkId\":").append(quote(r.checkId))
                append(",\"name\":").append(quote(nameOfCheck(r.checkId)))
                append(",\"results\":[")
                r.results.forEachIndexed { j, c ->
                    if (j > 0) append(',')
                    append("{\"subject\":").append(quote(c.subject))
                    append(",\"status\":").append(quote(c.status.name))
                    append(",\"expected\":").append(quote(c.expected))
                    append(",\"actual\":").append(quote(c.actual))
                    append(",\"detail\":").append(quote(c.detail))
                    // ★ 判据来源（`post_trigger` / `snapshot` / null）：巡检含写操作，
                    //   同一口的两份值必须在**结构上**分得开，不能让面板去解析 detail 文本。
                    append(",\"source\":").append(quote(c.source))
                    append("}")
                }
                append("]}")
            }
            append("],")
            append("\"notRun\":[")
            report.notRun.forEachIndexed { i, n ->
                if (i > 0) append(',')
                append("{\"checkId\":").append(quote(n.checkId))
                append(",\"name\":").append(quote(nameOfCheck(n.checkId)))
                append(",\"reason\":").append(quote(n.reason.name))
                // ★ 口径与责任人**来自 engine 的枚举字段**（唯一事实来源），不是这里另写一段文本
                append(",\"meaning\":").append(quote(n.reason.meaning))
                append(",\"owner\":").append(quote(n.reason.owner))
                append(",\"detail\":").append(quote(n.detail))
                append("}")
            }
            append("]}")
        }
    }

    /**
     * 检查项名称（§2 表格里的原文）。
     *
     * ⚠️ 唯一来源 = [CheckPlan.PLANNED]（见文件头）。查不到 ⇒ `null`：
     *    宁可让前端显示"检查项 <id>"，也不要在这里拼一个看起来很正式的名字。
     */
    internal fun nameOfCheck(checkId: String): String? = CheckPlan.PLANNED.firstOrNull { it.id == checkId }?.name

    /** `null` 必须落成 JSON 的 `null`（不是空串：两者在消费侧含义相反）。 */
    private fun quote(value: String?): String = if (value == null) "null" else WebResponse.quote(value)
}
