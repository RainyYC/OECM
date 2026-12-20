/*
 * OECM — app
 * 设备总览路由：`GET /api/devices/overview`
 *
 * ============================================================================
 * 【★ 为什么要有这条路由：它是"一次请求"，不是"N 次请求"】
 *
 *   面板的设备总览屏要在首屏回答三个问题：**纳管了几台 / 有没有问题 / 什么时候看的**。
 *   前两个能从 `GET /api/devices` + 逐台取报告拼出来 —— 但那是**每台设备一次请求**
 *   （契约里没有"按设备批量取报告"的路由）。设备一多，一次开屏就是几十个请求，
 *   而它们要回答的只是**几个计数**。
 *
 *   ⇒ 后端给一份**只读的汇总**（用户裁决：由后端提供汇总数据的接口）。
 *     数据源全部是**内存里已有的**、不需要新状态：
 *       · 设备表 `DeviceTable`（在册设备、信任锚）
 *       · 凭据库 `CredentialVault`（哪台有凭据）
 *       · `ReportHub`（**每台设备最近一份报告** —— 它本来就是这个形状）
 *       · 待批申请（`listPending()`，本来就是一次内存读）
 *
 * ============================================================================
 * 【★ 能力：路由要 `device.read`；两个子块各自**再要一个**能力，拿不到就 available=false】
 *
 *   "有哪些设备"与"巡检结果如何"是两个能力面：
 *     · `device.read`       —— 看设备表（人与 Agent 的 ceiling 都含它）
 *     · `inspection.read`   —— 看巡检结果（读面用读能力，与既有报告/进度路由同口径）
 *     · `approval.decide`   —— 看待批申请（Agent 的 ceiling **不含**它）
 *
 *   ⚠️ 拿不到子能力时**不返回 0**，返回 `{"available":"false","required":"…"}`：
 *      **0 是一个断言**（"确实没有未通过项"），而我们其实**没资格知道**。
 *      面板据此渲染「—」，而不是一个会被读成"没问题"的数字。
 *      这一条与本仓的措辞纪律同源：**宁可说不知道，不假装知道**。
 *
 * ============================================================================
 * 【★ 纪律③：这里只有计数，没有结论】
 *
 *   本路由**不做**健康度汇总、**不**根据 FAIL 数下结论、**不**推导严重级别 ——
 *   每个数字都是后端自己报出来的状态值的一次计数（`CheckStatus` 的每一项各多少条）。
 *   `devicesWithFail` 也是**计数**（"最近一份报告里有 FAIL 条目的设备数"），不是评分。
 *   判定仍然只属于每一项自己的判据；面板不得在此基础上再加工。
 *
 * ============================================================================
 * 【★ 计数覆盖的是**在册设备**；报告数与它能不一样（如实给出，不掩盖）】
 *
 *   `ReportHub` 可能存着**已删除设备**的报告（设备删了、报告还在内存里）。
 *   故 `inspection.reportsHeld`（hub 里存了几台）与 `byDevice` 的长度**允许不等** ——
 *   把它们都给出来，让"对不上"这件事在界面上**看得见**，而不是被悄悄对齐。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.engine.InspectionReport
import com.oecm.host.device.DeviceTable
import com.oecm.host.security.CredentialVault
import com.oecm.host.web.AccessPolicy
import com.oecm.host.web.ApiCapability
import com.oecm.host.web.WebHandler
import com.oecm.host.web.WebRequest
import com.oecm.host.web.WebResponse
import com.oecm.host.web.WebServer
import com.oecm.southbound.model.CheckStatus

object DeviceOverviewRoutes {
    /** `GET`：设备总览（只读汇总）。 */
    const val PATH_DEVICE_OVERVIEW: String = "/api/devices/overview"

    /** 本路由声明的全部路径（面板契约测试与宿主半边都按它对齐）。 */
    val ROUTES: List<Pair<String, String>> = listOf("GET" to PATH_DEVICE_OVERVIEW)

    /**
     * `CheckStatus` → JSON 键（`PASS` ⇒ `pass`、`SKIPPED_IDLE_CROSS` ⇒ `skippedIdleCross`）。
     *
     * ⚠️ 由 `CheckStatus.entries` **推导**，不写死清单：将来加一个状态值，
     *    这里自动多一个字段（`StatusConsumerNetTest` 会因此把本文件列入消费者清单，
     *    逼人来看一眼"新增的状态该怎么计数/怎么显示"）。
     */
    private val STATUS_KEY: Map<CheckStatus, String> =
        CheckStatus.entries.associateWith { s ->
            val parts = s.name.lowercase().split('_')
            parts.first() + parts.drop(1).joinToString("") { p -> p.replaceFirstChar { c -> c.uppercaseChar() } }
        }

    internal fun register(
        server: WebServer,
        store: DeviceTable,
        credentials: CredentialVault,
        reportHub: ReportHub,
        pendingRequests: () -> Int,
    ): WebServer {
        server.register(
            "GET",
            PATH_DEVICE_OVERVIEW,
            AccessPolicy.fixed(ApiCapability.DEVICE_READ),
            WebHandler { request -> handle(request, store, credentials, reportHub, pendingRequests) },
        )
        return server
    }

    private fun handle(
        request: WebRequest,
        store: DeviceTable,
        credentials: CredentialVault,
        reportHub: ReportHub,
        pendingRequests: () -> Int,
    ): WebResponse {
        // ---- 能力（403，先于任何数据）----
        val caps = request.caller.capabilities
        if (ApiCapability.DEVICE_READ !in caps) {
            return WebResponse.error(
                403,
                "missing_capability",
                "该令牌没有 ${ApiCapability.DEVICE_READ.wire} 能力（总览是读面）",
            )
        }

        val devices = store.list()
        val trustConfirmed = devices.count { it.trustConfirmed }

        val devicesBlock =
            InspectionTriggerRoutes.jsonObject(
                "total" to devices.size.toString(),
                "trustConfirmed" to trustConfirmed.toString(),
                "trustPending" to (devices.size - trustConfirmed).toString(),
                "credentialPresent" to devices.count { credentials.has(it.id) }.toString(),
                "credentialMissing" to devices.count { !credentials.has(it.id) }.toString(),
            )

        val body =
            InspectionTriggerRoutes.jsonRaw(
                "devices" to devicesBlock,
                "inspection" to inspectionBlock(devices.map { it.id }, caps, reportHub),
                "approvals" to approvalsBlock(caps, pendingRequests),
            )
        return WebResponse.json(body)
    }

    /**
     * 巡检汇总。没有 `inspection.read` ⇒ `available=false`（**不返回 0**，理由见文件头）。
     */
    private fun inspectionBlock(
        deviceIds: List<String>,
        caps: Set<ApiCapability>,
        hub: ReportHub,
    ): String {
        if (ApiCapability.INSPECTION_READ !in caps) {
            return InspectionTriggerRoutes.jsonObject(
                "available" to "false",
                "required" to ApiCapability.INSPECTION_READ.wire,
            )
        }

        val rows = deviceIds.mapNotNull { id -> hub.byDevice(id)?.let { id to it } }
        val withFail = rows.count { (_, stored) -> countOf(stored.report)[CheckStatus.FAIL] ?: 0 > 0 }

        return InspectionTriggerRoutes.jsonRaw(
            "available" to "\"true\"",
            "reportsHeld" to quote(hub.deviceCount()),
            "devicesWithReport" to quote(rows.size),
            "devicesWithFail" to quote(withFail),
            "latestReceivedAt" to (hub.latest()?.receivedAt?.let { WebResponse.quote(it.toString()) } ?: "null"),
            "byDevice" to rows.joinToString(prefix = "[", postfix = "]") { (id, stored) -> row(id, stored) },
        )
    }

    /**
     * 计数一律是**带引号的字符串**（`"3"`），与既有的列表路由（`/api/devices` 的 `count`）同形。
     *
     * ⚠️ 为什么在这里特意写一个 `quote`：本文件的子块走 [InspectionTriggerRoutes.jsonRaw]
     *    （因为要嵌数组与 `null`），而 `jsonRaw` 是**按原样嵌入**的 ——
     *    于是同一个响应里 `devices.total` 是 `"3"` 而 `inspection.reportsHeld` 会变成 `3`，
     *    **两种类型混在一个 body 里**。消费方不该被迫记住"哪个字段是哪种"，
     *    故这里显式统一：**计数全是字符串**，只有时间戳允许是 `null`。
     */
    private fun quote(n: Int): String = WebResponse.quote(n.toString())

    /** 一台设备一行：它**最近一份**报告的原始计数。 */
    private fun row(
        id: String,
        stored: ReportHub.Stored,
    ): String {
        val counts = countOf(stored.report)
        val total = counts.values.sum()
        return InspectionTriggerRoutes.jsonRaw(
            "id" to WebResponse.quote(id),
            "receivedAt" to WebResponse.quote(stored.receivedAt.toString()),
            "startedAt" to WebResponse.quote(stored.report.startedAt.toString()),
            "results" to quote(total),
            "counts" to
                InspectionTriggerRoutes.jsonObject(
                    *CheckStatus.entries
                        .map { s ->
                            STATUS_KEY.getValue(s) to (counts[s] ?: 0).toString()
                        }.toTypedArray(),
                ),
            "notRun" to quote(stored.report.notRun.size),
        )
    }

    /** 一份报告里**每个状态各多少条**（就是后端自己报出来的值的一次计数）。 */
    private fun countOf(report: InspectionReport): Map<CheckStatus, Int> {
        val out = HashMap<CheckStatus, Int>()
        for (r in report.reports) {
            for (result in r.results) {
                out[result.status] = (out[result.status] ?: 0) + 1
            }
        }
        return out
    }

    /**
     * 待批申请数。没有 `approval.decide` ⇒ `available=false`。
     *
     * ⚠️ 申请**能不能被批准**由后端在动作那一刻判定；这里只报"有几条在等"。
     */
    private fun approvalsBlock(
        caps: Set<ApiCapability>,
        pendingRequests: () -> Int,
    ): String {
        if (ApiCapability.APPROVAL_DECIDE !in caps) {
            return InspectionTriggerRoutes.jsonObject(
                "available" to "false",
                "required" to ApiCapability.APPROVAL_DECIDE.wire,
            )
        }
        return InspectionTriggerRoutes.jsonObject(
            "available" to "true",
            "pending" to pendingRequests().toString(),
        )
    }
}
