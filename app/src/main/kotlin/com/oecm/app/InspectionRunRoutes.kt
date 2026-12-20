/*
 * OECM — app
 * **分步巡检路由**（C 批次后的目标形态：没有会话）
 *
 * 旧模型：建会话（runId）→ 逐步跑 → 丢弃/等 30 分钟过期。
 * 新模型（用户定的）：每一步都可以独立跑，直接作用在**设备的当前数据**上；
 * 唯一不允许跑的情况是"当前设备还没取过这一步需要的数据"。
 * ⇒ 没有跨请求状态，就没有 runId：设备 id + step 是全部输入。
 *
 *   GET    /api/inspection/steps?device=<id>              —— 当前数据到了哪一步
 *   POST   /api/inspection/steps?device=<id>&step=<wire>  —— 跑一步（同步）
 *   DELETE /api/inspection/steps?device=<id>              —— 清当前数据（历史保留）
 *
 * 并发：**同设备不允许两步并行**（设备端会报 21001899）；闸在服务端，不在客户端。
 */
package com.oecm.app

import com.oecm.host.web.AccessDecision
import com.oecm.host.web.AccessPolicy
import com.oecm.host.web.ApiCapability
import com.oecm.host.web.WebRequest
import com.oecm.host.web.WebResponse
import com.oecm.host.web.WebServer
import java.time.Clock
import java.time.Instant

internal object InspectionRunRoutes {
    const val PATH_STEPS: String = "/api/inspection/steps"

    /**
     * **实时结论**：`GET /api/inspection/conclusion?device=<id>`。
     *
     * ⚠️ 它不是一个"步骤"，而是当前数据的一个**纯函数**：每次读都重算，
     *    所以界面上的结论永远跟当前数据一致（没有"点了才刷新"、也没有"已过时"）。
     */
    const val PATH_CONCLUSION: String = "/api/inspection/conclusion"

    private const val QUERY_DEVICE = "device"
    private const val QUERY_STEP = "step"

    /** 同设备单飞：key = device id（进程内；一台设备只会被一个进程管）。 */
    private val inFlight: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap
            .newKeySet()

    internal fun register(
        server: WebServer,
        steps: () -> InspectionRunSteps,
        deviceData: () -> DeviceDataStore,
        /** 运行期设备目录：状态与执行都必须**同一份**设备表（否则"看起来能跑、其实不在册"）。 */
        catalog: () -> DeviceCatalog? = { null },
        /** 实时结论的计算入口（由装配处注入 config/runtime/env，见 [InspectionConclusion]）。 */
        conclusion: (String) -> InspectionConclusion.Outcome,
        clock: Clock,
    ) {
        server.register("GET", PATH_STEPS, AccessPolicy.fixed(ApiCapability.INSPECTION_READ)) { r ->
            status(r, deviceData(), catalog(), clock)
        }
        server.register(
            "POST",
            PATH_STEPS,
            // ⚠️ **所有**取数步骤（含只读的 components/links/topologies/alarms）都要 `inspection.trigger`：
            //    "读设备"本身就是要设备配合的动作，不是读 OECM 自己的数据。
            //    结论（GET …/conclusion）只要 `inspection.read`，agent 令牌也能读。
            AccessPolicy.custom("steps:by-step") { caller, r ->
                val needed = ApiCapability.INSPECTION_TRIGGER
                if (needed in caller.capabilities) {
                    AccessDecision.Allow
                } else {
                    AccessDecision.Deny(
                        status = 403,
                        code = "missing_capability",
                        message = "该令牌没有 ${needed.wire} 能力（来源 ${caller.source.wire}）",
                        required = needed.wire,
                    )
                }
            },
        ) { r -> run(r, steps(), deviceData()) }

        server.register("GET", PATH_CONCLUSION, AccessPolicy.fixed(ApiCapability.INSPECTION_READ)) { r ->
            conclusionOf(r, catalog(), conclusion)
        }

        server.register("DELETE", PATH_STEPS, AccessPolicy.fixed(ApiCapability.INSPECTION_REQUEST)) { r ->
            clear(r, deviceData())
        }
    }

    private fun status(
        r: WebRequest,
        data: DeviceDataStore,
        catalog: DeviceCatalog?,
        clock: Clock,
    ): WebResponse {
        val device = r.query[QUERY_DEVICE]?.trim().orEmpty()
        if (device.isEmpty()) return badRequest("缺少查询参数 $QUERY_DEVICE")
        // ⚠️ 不在册的设备不给"看起来正常"的状态：那会让人以为"跑一下就好了"
        if (catalog != null && catalog.find(device) == null) {
            return WebResponse.error(404, "unknown_device", "设备不在纳管名单里（或档案里没有这台设备）")
        }

        val slices = data.readAll(device).associateBy { it.kind }
        val steps =
            RunStep.entries.map { step ->
                val slice = kindOf(step)?.let { slices[it] }
                json(
                    "step" to quote(step.wire),
                    "state" to quote(if (slice != null) "done" else "pending"),
                    "fetchedAt" to (slice?.let { quote(it.fetchedAt.toString()) } ?: "null"),
                    "partial" to (slice?.partial?.toString() ?: "false"),
                )
            }
        val done = RunStep.entries.filter { kindOf(it)?.let { k -> k in slices } == true }
        // ⚠️ 这里**只说数据**：结论不在这个响应里（它是 `GET …/conclusion` 的实时结果）。
        //    曾经这里有 canConclude / concludedAt / verdict / conclusionStale —— 那是
        //    "结论是一步"的产物；现在结论随当前数据实时变化，把它们留着就是两套判据。
        return WebResponse(
            status = 200,
            body =
                json(
                    "device" to quote(device),
                    "steps" to steps.joinToString(",", "[", "]"),
                    "done" to done.joinToString(",", "[", "]") { quote(it.wire) },
                    "serverTime" to quote(Instant.now(clock).toString()),
                ),
        )
    }

    private fun run(
        r: WebRequest,
        steps: InspectionRunSteps,
        data: DeviceDataStore,
    ): WebResponse {
        val device = r.query[QUERY_DEVICE]?.trim().orEmpty()
        val stepWire =
            r.query[QUERY_STEP]
                ?.trim()
                ?.lowercase()
                .orEmpty()
        if (device.isEmpty()) return badRequest("缺少查询参数 $QUERY_DEVICE")
        val step = RunStep.ofWire(stepWire) ?: return badRequest("未知的 step：$stepWire")

        if (!inFlight.add(device)) {
            return conflict(
                "step_in_progress",
                "这台设备正在跑另一步：等它返回（同一台设备不允许两步并行）",
                "device" to quote(device),
            )
        }
        try {
            val outcome =
                kotlinx.coroutines.runBlocking {
                    steps.runStepOnCurrentData(device, step, r.caller)
                }
            return when (outcome) {
                is StepOutcome.MissingData ->
                    conflict(
                        "missing_data",
                        "这台设备还没取过这一步需要的数据：${outcome.missing.joinToString("、")}",
                        "missing" to outcome.missing.joinToString(",", "[", "]") { quote(it) },
                        "device" to quote(device),
                    )
                is StepOutcome.Ok -> {
                    val slice = kindOf(step)?.let { data.read(device, it) }
                    WebResponse(
                        status = 202,
                        body =
                            json(
                                "device" to quote(device),
                                "step" to quote(step.wire),
                                "state" to quote("ok"),
                                "fetchedAt" to (slice?.let { quote(it.fetchedAt.toString()) } ?: "null"),
                                // 这一步花了多久（面板直接显示；不是解释，是事实）
                                "durationMs" to (
                                    outcome.run.steps[step]
                                        ?.durationMs
                                        ?.toString() ?: "null"
                                ),
                                "reportId" to (outcome.run.reportId?.let { quote(it) } ?: "null"),
                            ),
                    )
                }
                is StepOutcome.Failed ->
                    conflict(
                        outcome.code,
                        outcome.message,
                        "device" to quote(device),
                        "step" to quote(step.wire),
                    )
                is StepOutcome.PrerequisiteMissing ->
                    conflict(
                        "missing_data",
                        "这一步需要的数据还没取：${outcome.missing.joinToString("、") { it.wire }}",
                        "device" to quote(device),
                    )
                is StepOutcome.RunNotFound -> conflict("missing_data", "没有这台设备的当前数据")
            }
        } finally {
            inFlight.remove(device)
        }
    }

    private fun clear(
        r: WebRequest,
        data: DeviceDataStore,
    ): WebResponse {
        val device = r.query[QUERY_DEVICE]?.trim().orEmpty()
        if (device.isEmpty()) return badRequest("缺少查询参数 $QUERY_DEVICE")
        if (device in inFlight) {
            return conflict("step_in_progress", "这台设备正在跑一步：等它返回再清", "device" to quote(device))
        }
        return WebResponse(
            status = 200,
            body = json("device" to quote(device), "cleared" to data.clear(device).toString()),
        )
    }

    private fun kindOf(step: RunStep): String? =
        when (step) {
            RunStep.COMPONENTS -> DeviceDataStore.Kind.COMPONENTS
            RunStep.LINKS -> DeviceDataStore.Kind.LINKS
            RunStep.TOPOLOGIES -> DeviceDataStore.Kind.TOPOLOGIES
            RunStep.ALARMS -> DeviceDataStore.Kind.ALARMS
            RunStep.SENTRY -> DeviceDataStore.Kind.SENTRY
        }

    private fun conclusionOf(
        r: WebRequest,
        catalog: DeviceCatalog?,
        compute: (String) -> InspectionConclusion.Outcome,
    ): WebResponse {
        val device = r.query[QUERY_DEVICE]?.trim().orEmpty()
        if (device.isEmpty()) return badRequest("缺少查询参数 $QUERY_DEVICE")
        if (catalog != null && catalog.find(device) == null) {
            return WebResponse.error(404, "unknown_device", "设备不在纳管名单里（或档案里没有这台设备）")
        }
        return when (val out = compute(device)) {
            is InspectionConclusion.Outcome.Ok -> {
                val stored = ReportHub.Stored(out.report, java.time.Instant.now())
                val extras =
                    mapOf(
                        // ★ 还没采到的数据类别：面板把它们画成灰条（不是"没有报告"）
                        "missing" to out.missing.joinToString(",", "[", "]") { quote(it) },
                        "verdict" to quote(out.verdict),
                        "pass" to out.pass.toString(),
                        "fail" to out.fail.toString(),
                        "basedOn" to
                            out.basedOn.entries.sortedBy { it.key }.joinToString(",", "{", "}") {
                                quote(it.key) + ":" + quote(it.value.toString())
                            },
                    )
                WebResponse(status = 200, body = WebApiRoutes.renderReportJson(stored, extras))
            }
            is InspectionConclusion.Outcome.MissingData ->
                conflict(
                    "missing_data",
                    "这台设备还没取过某些数据：${out.kinds.joinToString("、")}",
                    "missing" to out.kinds.joinToString(",", "[", "]") { quote(it) },
                    "device" to quote(device),
                )
            is InspectionConclusion.Outcome.BadConfig -> conflict("bad_config", out.message, "device" to quote(device))
            is InspectionConclusion.Outcome.Failed ->
                conflict(
                    "conclude_failed",
                    out.message,
                    "device" to quote(device),
                )
        }
    }

    private fun badRequest(message: String): WebResponse = WebResponse.error(400, "bad_request", message)

    private fun conflict(
        code: String,
        message: String,
        vararg extra: Pair<String, String>,
    ): WebResponse =
        WebResponse(
            409,
            json(
                "error" to quote(code),
                "message" to quote(message),
                *extra.toList().toTypedArray(),
            ),
        )

    private fun json(vararg fields: Pair<String, String>): String =
        fields.joinToString(",", "{", "}") { (k, v) -> quote(k) + ":" + v }

    private fun quote(v: String): String = WebResponse.quote(v)
}
