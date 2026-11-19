/*
 * OECM — app
 * **分步巡检**的 HTTP 面：建会话 / 执行一步 / 看状态 / 丢弃
 *
 * ============================================================================
 * 【路径形态：runId 与 step 走**查询串**（一），不是路径参数】
 *
 *   契约里写的是 `POST /api/inspection/runs/{runId}/steps/{step}`，但本仓的 WebServer
 *   **只有精确匹配**（`HttpApiServer.routes` 是 `RouteKey(method, path)` 的 map，见那里的
 *   `register`）。要为一条新路由加通配匹配，等于改**所有**既有路由的匹配与鉴权路径
 *   （"先鉴权后路由"那条次序也要跟着重新论证）——影响面远大于这一笔。
 *
 *   ⇒ 采用契约里给的替代形态：
 *     `POST /api/inspection/runs/steps?runId=<id>&step=<wire>`
 *   其余三条本来就是"路径 + 查询串"（GET/DELETE 用 `?runId=`）。
 *
 * ============================================================================
 * 【能力：读的用 read，写的用 trigger，建/丢用 request】
 *
 *   · 建会话 / 丢弃：`inspection.request`（**发起**一件事，但不打设备）
 *   · 执行取数步（components/links/topologies/alarms）：`inspection.read`
 *   · 执行 `sentry` 步：`inspection.trigger`（**写设备**，与整轮巡检同一条门槛）
 *   · 执行 `conclude` 步：`inspection.read`（只算，不碰设备）
 *
 *   ⚠️ `sentry` 用 `inspection.trigger` 是**故意的**：agent 令牌的上限里没有它
 *      （`ApiCapability.ceilingOf`）⇒ agent 无法借分步巡检去写设备，这是**能力**上的
 *      不可达，不是流程约定。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.web.AccessPolicy
import com.oecm.host.web.ApiCapability
import com.oecm.host.web.WebRequest
import com.oecm.host.web.WebResponse
import com.oecm.host.web.WebServer
import kotlinx.coroutines.runBlocking

internal object InspectionRunRoutes {

    const val PATH_RUNS: String = "/api/inspection/runs"
    const val PATH_RUN_STEPS: String = "/api/inspection/runs/steps"

    /**
     * **无会话**单步执行（C 批次）：
     * `POST /api/inspection/steps?device=<id>&step=<components|links|topologies|alarms|sentry|conclude>`。
     *
     * ⚠️ 它是目标形态；`PATH_RUN_STEPS`（带 runId）是兼容壳，面板迁移后删除。
     */
    const val PATH_STEPS: String = "/api/inspection/steps"

    private const val QUERY_RUN_ID: String = "runId"
    private const val QUERY_STEP: String = "step"

    /** 按设备列会话 / 逐出（不带 runId 时用）。 */
    private const val QUERY_DEVICE: String = "device"

    /** 明确放弃执行中的会话（默认拒绝）。 */
    private const val QUERY_FORCE: String = "force"

    /** 每条路由的能力门槛（见文件头）。 */
    private fun capabilityOf(step: RunStep): ApiCapability = when (step) {
        RunStep.SENTRY -> ApiCapability.INSPECTION_TRIGGER
        RunStep.CONCLUDE -> ApiCapability.INSPECTION_READ
        else -> ApiCapability.INSPECTION_READ
    }

    /**
     * 注册四条路由。
     *
     * ⚠️ `runs`/`steps` 用**惰性访问器**（不是直接对象）：装配期 `AppRuntime` 还没构造完，
     *    在注册这一行就去取它会抛"仍未装配完成"——而这会连累**所有** HTTP 路由（启动即崩）。
     */
    /** 无会话执行一步：读 body/query → 调 [InspectionRunSteps.runStepOnCurrentData] → 回结果。 */
    private fun runOnCurrentData(
        request: com.oecm.host.web.WebRequest,
        steps: InspectionRunSteps,
        clock: java.time.Clock,
    ): com.oecm.host.web.WebResponse {
        val query = (request as? com.oecm.host.web.WebRequest)?.query ?: emptyMap()
        val device = query["device"]?.trim().orEmpty()
        val stepWire = query["step"]?.trim()?.lowercase().orEmpty()
        if (device.isEmpty()) return conflict("bad_request", "缺少查询参数 device")
        val step = RunStep.ofWire(stepWire)
            ?: return conflict("bad_request", "未知的 step：$stepWire")
        val outcome = kotlinx.coroutines.runBlocking {
            steps.runStepOnCurrentData(device, step, request.caller)
        }
        return when (outcome) {
            is StepOutcome.MissingData -> conflict(
                "missing_data",
                "这台设备还没取过这一步需要的数据：${outcome.missing.joinToString("、")}",
                "missing" to outcome.missing.joinToString(",", "[", "]") { quote(it) },
            )
            is StepOutcome.Ok -> {
                val slice = when (step) {
                    RunStep.COMPONENTS -> DeviceDataStore.Kind.COMPONENTS
                    RunStep.LINKS -> DeviceDataStore.Kind.LINKS
                    RunStep.TOPOLOGIES -> DeviceDataStore.Kind.TOPOLOGIES
                    RunStep.ALARMS -> DeviceDataStore.Kind.ALARMS
                    RunStep.SENTRY -> DeviceDataStore.Kind.SENTRY
                    RunStep.CONCLUDE -> null
                }
                val fetchedAt = slice?.let { outcome.run.snapshot.let { _ -> null } }
                val extra = buildString {
                    if (fetchedAt != null) append(",\"fetchedAt\":").append(quote(fetchedAt))
                }
                com.oecm.host.web.WebResponse(
                    202,
                    "{\"device\":" + quote(device) +
                        ",\"step\":" + quote(step.wire) +
                        ",\"state\":\"done\"" +
                        (outcome.run.reportId?.let { ",\"reportId\":" + quote(it) } ?: "") +
                        extra + "}",
                )
            }
            is StepOutcome.Failed -> conflict(outcome.code, outcome.message,
                "step" to step.wire, "device" to device)
            is StepOutcome.PrerequisiteMissing -> conflict(
                "step_prerequisite_missing",
                "这一步的前置还没完成：${outcome.missing.joinToString("、") { it.wire }}",
                "missing" to outcome.missing.joinToString(",", "[", "]") { quote(it.wire) },
            )
            is StepOutcome.RunNotFound -> conflict("no_request", "没有这一轮（无会话模式不该出现）")
        }
    }

    internal fun register(
        server: WebServer,
        runs: () -> InspectionRunStore,
        steps: () -> InspectionRunSteps,
        config: AppConfig,
        clock: java.time.Clock,
        /** 运行期设备目录（惰性）：建会话的准入判定必须与执行步骤看**同一份**设备表。 */
        catalog: () -> DeviceCatalog? = { null },
    ) {
        // catalog 用惰性访问器：装配期 AppRuntime 还没构造完。
        server.register("POST", PATH_RUNS, AccessPolicy.fixed(ApiCapability.INSPECTION_REQUEST)) { r -> create(r, runs(), config, clock, catalog()) }
        server.register("GET", PATH_RUNS, AccessPolicy.fixed(ApiCapability.INSPECTION_READ)) { r -> read(r, runs(), clock) }
        server.register("DELETE", PATH_RUNS, AccessPolicy.fixed(ApiCapability.INSPECTION_REQUEST)) { r -> discard(r, runs(), clock) }
        // ★ 无会话单步（C 批次目标形态）：不给 runId，直接对设备当前数据跑一步。
        server.register(
            "POST", PATH_STEPS,
            AccessPolicy.custom("steps:by-step") { caller, r ->
                val needed = when (r.query["step"]) {
                    "conclude" -> ApiCapability.INSPECTION_READ
                    else -> ApiCapability.INSPECTION_TRIGGER
                }
                if (needed in caller.capabilities) {
                    com.oecm.host.web.AccessDecision.Allow
                } else {
                    com.oecm.host.web.AccessDecision.Deny(
                        status = 403, code = "missing_capability",
                        message = "该令牌没有 ${needed.wire} 能力（来源 ${caller.source.wire}）",
                        required = needed.wire,
                    )
                }
            },
        ) { r -> runOnCurrentData(r, steps(), clock) }
        // ⚠️ 按 query 选能力：`sentry` 步是**写设备**，其余步只读。
            //    这正是"一个 required=CAP 参数不够"的那类路由（见 AccessPolicy 的说明）。
            server.register(
                "POST", PATH_RUN_STEPS,
                AccessPolicy.byQuery(
                    "step",
                    mapOf("sentry" to ApiCapability.INSPECTION_TRIGGER),
                    fallback = ApiCapability.INSPECTION_READ,
                ),
            ) { r -> steps(r, steps(), runs(), clock) }
    }

    // ========================================================================
    // POST /api/inspection/runs  —— 建会话
    // ========================================================================

    private fun create(
        r: WebRequest,
        runs: InspectionRunStore,
        config: AppConfig,
        clock: java.time.Clock,
        catalog: com.oecm.app.DeviceCatalog? = null,
    ): WebResponse {
        missingCapability(r, ApiCapability.INSPECTION_REQUEST)?.let { return it }
        val body = InspectionTriggerRoutes.parseFlatJson(r.body)
            ?: return WebResponse.error(400, "bad_request", "请求体必须是扁平的 {字段:字符串} 对象")
        val device = body["device"]?.trim().orEmpty()
        if (device.isEmpty()) return WebResponse.error(400, "bad_request", "缺少 device 字段")
        if (device.any { it.isISOControl() }) {
            return WebResponse.error(400, "bad_request", "device 字段含控制字符")
        }
        // 前置闸口与执行步**同一份**：建会话时就拒绝不存在的设备（否则会在第一步才报 404，
        // 而那一步可能已经让用户等了一次建链）。
        // ⚠️ 必须传**运行期目录**：不传的话只看 `config.devices`（启动那一刻的静态快照），
        //    于是"启动之后用 POST /api/devices 加的设备"在建会话时被 404 拒绝，
        //    而执行步骤走的是动态 catalog —— 同一台设备"建不了会话却能跑步骤"，自相矛盾。
        when (val pre = InspectionPreflight.check(config, device, emptyMap(), catalog)) {
            is PreflightResult.Ok -> Unit
            is PreflightResult.UnknownDevice ->
                return WebResponse.error(404, "unknown_device", "设备不在纳管名单里（或档案里没有这台设备）")
            is PreflightResult.NotTrusted ->
                return conflict("trust_not_confirmed", "设备的信任锚还没确认：先取指纹并人工核对", "device" to quote(device))
        }
        val now = java.time.Instant.now(clock)
        val run = runs.create(device, now)
            ?: return conflict("run_in_progress", "这台设备已经有一个未结束的分步会话", "device" to quote(device))
        return WebResponse(
            status = 202,
            body = json(
                "runId" to quote(run.runId),
                "device" to quote(run.device),
                "steps" to RunStep.entries.joinToString(",", "[", "]") { quote(it.wire) },
                "done" to "[]",
                "createdAt" to quote(run.createdAt.toString()),
                "idleExpiresAt" to quote(runs.idleExpiresAt(run).toString()),
            ),
        )
    }

    // ========================================================================
    // GET /api/inspection/runs?runId=…  —— 看状态
    // ========================================================================

    private fun read(r: WebRequest, runs: InspectionRunStore, clock: java.time.Clock): WebResponse {
        missingCapability(r, ApiCapability.INSPECTION_READ)?.let { return it }
        val runId = r.query[QUERY_RUN_ID]?.trim()?.takeIf { it.isNotEmpty() }
        if (runId == null) {
            // ★ 不带 runId ⇒ **列会话**。分步会话是有状态的、同设备只允许一个；
            //   没有列表能力时，脚本中途放弃会让这台设备在空闲超时前谁也别想再建
            //   （错误只说"已经有一个"，不说"是哪个、多久了"）。
            val device = r.query[QUERY_DEVICE]?.trim()?.takeIf { it.isNotEmpty() }
            val now = java.time.Instant.now(clock)
            val all = runs.list(device, now)
            return WebResponse(
                status = 200,
                body = json(
                    "count" to all.size.toString(),
                    "runs" to all.joinToString(",", "[", "]") { run ->
                        json(
                            "runId" to quote(run.runId),
                            "device" to quote(run.device),
                            "done" to array(run.doneWires()),
                            "next" to quote(nextOf(run)),
                            "createdAt" to quote(run.createdAt.toString()),
                            "idleExpiresAt" to quote(runs.idleExpiresAt(run).toString()),
                        )
                    },
                ),
            )
        }
        val run = runs.get(runId, java.time.Instant.now(clock))
            ?: return runNotFound(runId)
        return WebResponse(status = 200, body = renderRun(run, runs))
    }

    // ========================================================================
    // DELETE /api/inspection/runs?runId=…  —— 丢弃
    // ========================================================================

    private fun discard(r: WebRequest, runs: InspectionRunStore, clock: java.time.Clock): WebResponse {
        missingCapability(r, ApiCapability.INSPECTION_REQUEST)?.let { return it }
        // ★ `force=1` = **明确放弃**（在飞的那一步结果作废，且它可能仍在设备上跑）。
        //   默认**拒绝**执行中的会话：否则会释放同设备的会话槽位，
        //   紧接着就能建新会话 ⇒ 两个步骤并发访问同一台设备（正是 run_busy 要防的事）。
        val force = r.query[QUERY_FORCE]?.trim()?.let { it == "1" || it.equals("true", true) } == true

        val runId = r.query[QUERY_RUN_ID]?.trim()?.takeIf { it.isNotEmpty() }
        if (runId == null) {
            // ★ 按设备逐出（不带 runId）：运维清掉"卡住的遗留会话"的手段。
            //   与 GET 的列会话配对：先看见，再赶走。
            val device = r.query[QUERY_DEVICE]?.trim()?.takeIf { it.isNotEmpty() }
                ?: return WebResponse.error(
                    400, "bad_request", "缺少查询参数 runId（或 device：按设备逐出）",
                )
            val eviction = runs.discardDevice(device, java.time.Instant.now(clock), force)
            if (eviction.busy > 0) {
                return conflict(
                    "run_busy",
                    "这台设备的分步会话正在执行，未逐出：等它返回，或加 force=1 明确放弃",
                    "device" to quote(device),
                )
            }
            return WebResponse(
                status = 200,
                body = json("device" to quote(device), "evicted" to eviction.evicted.toString()),
            )
        }
        return when (runs.discard(runId, java.time.Instant.now(clock), force)) {
            InspectionRunStore.DiscardOutcome.DISCARDED ->
                WebResponse(status = 200, body = json("runId" to quote(runId), "discarded" to "true"))
            InspectionRunStore.DiscardOutcome.BUSY -> conflict(
                "run_busy",
                "这个分步会话正在执行，未丢弃：等它返回，或加 force=1 明确放弃",
                "runId" to quote(runId),
            )
            InspectionRunStore.DiscardOutcome.NOT_FOUND -> runNotFound(runId)
        }
    }

    // ========================================================================
    // POST /api/inspection/runs/steps?runId=…&step=…  —— 同步执行一步
    // ========================================================================

    private fun steps(
        r: WebRequest,
        steps: InspectionRunSteps,
        runs: InspectionRunStore,
        clock: java.time.Clock,
    ): WebResponse {
        val runId = r.query[QUERY_RUN_ID]?.trim()?.takeIf { it.isNotEmpty() }
            ?: return WebResponse.error(400, "bad_request", "缺少查询参数 runId")
        val stepWire = r.query[QUERY_STEP]?.trim()?.takeIf { it.isNotEmpty() }
            ?: return WebResponse.error(400, "bad_request", "缺少查询参数 step")
        val step = RunStep.ofWire(stepWire)
            ?: return WebResponse.error(
                400, "bad_request",
                "不认识的步骤 '$stepWire'：只接受 ${RunStep.entries.joinToString("/") { it.wire }}",
            )
        // 能力按**这一步**判定（见文件头：读步用 read、sentry 用 trigger、conclude 用 read）
        missingCapability(r, capabilityOf(step))?.let { return it }

        val now = java.time.Instant.now(clock)
        // ⚠️⚠️ **同会话同一时刻只允许一步**：执行是"读整个会话 → 长时间设备操作 → 整体覆盖写回"，
        //    两个请求并发时会用旧快照覆盖前者（先完成的步骤消失、快照字段回退，
        //    甚至让 conclude 永远缺前置）。HTTP 是线程池，调用方保证不了这件事。
        //    冲突时明确回 409，让调用方自己排队——不要在这里默默串行化（那会让超时看起来像卡住）。
        if (!runs.tryBegin(runId)) {
            return conflict(
                "run_busy",
                "这个分步会话正在执行另一步：等它返回后再试",
                "runId" to quote(runId),
            )
        }
        val outcome = try {
            val run = runs.get(runId, now) ?: return runNotFound(runId)
            runBlocking { steps.runStep(run, step, r.caller) }
        } finally {
            // ★ 必须在 finally：异常/提前 return 也要归还，否则会话永久 busy。
            runs.end(runId)
        }
        return when (outcome) {
            is StepOutcome.PrerequisiteMissing -> conflict(
                "step_prerequisite_missing",
                "这一步的前置还没完成：${outcome.missing.joinToString("、") { it.wire }}",
                "missing" to outcome.missing.joinToString(",", "[", "]") { quote(it.wire) },
            )
            is StepOutcome.MissingData -> conflict(
                "missing_data",
                "这台设备还没取过这一步需要的数据：${outcome.missing.joinToString("、")}",
                "missing" to outcome.missing.joinToString(",", "[", "]") { quote(it) },
            )
            is StepOutcome.RunNotFound -> runNotFound(runId)
            is StepOutcome.Failed -> {
                // ⚠️ 失败**不是** 500：这是"这一步没成"，会话还在、可重试（文件头）。
                runs.update(runId, java.time.Instant.now(clock)) { outcome.run }
                WebResponse(
                    status = 200,
                    body = json(
                        "runId" to quote(runId),
                        "step" to quote(step.wire),
                        "state" to quote("failed"),
                        "code" to quote(outcome.code),
                        "message" to quote(outcome.message),
                        "done" to array(outcome.run.doneWires()),
                        "next" to quote(nextOf(outcome.run)),
                        "rerun" to renderRerun(RerunEffect(false, emptyList(), emptyList())),
                    ),
                )
            }
            is StepOutcome.Ok -> {
                val saved = runs.update(runId, java.time.Instant.now(clock)) { outcome.run } ?: outcome.run
                val rec = saved.steps[step]
                WebResponse(
                    status = 200,
                    body = json(
                        "runId" to quote(runId),
                        "step" to quote(step.wire),
                        "state" to quote("ok"),
                        "durationMs" to (rec?.durationMs ?: 0).toString(),
                        "summary" to renderSummary(rec?.summary ?: emptyList()),
                        "done" to array(saved.doneWires()),
                        "next" to quote(nextOf(saved)),
                        "rerun" to renderRerun(outcome.rerun),
                        "reportId" to (saved.reportId?.let { quote(it) } ?: "null"),
                    ),
                )
            }
        }
    }

    // ========================================================================
    // 渲染
    // ========================================================================

    private fun renderRun(run: InspectionRun, runs: InspectionRunStore): String = json(
        "runId" to quote(run.runId),
        "device" to quote(run.device),
        "done" to array(run.doneWires()),
        "failed" to run.steps.values
            .filter { it.state == StepState.FAILED }
            .joinToString(",", "[", "]") { json("step" to quote(it.step.wire), "code" to quote(it.code ?: ""), "message" to quote(it.message ?: "")) },
        "steps" to RunStep.entries.joinToString(",", "[", "]") { s ->
            json("step" to quote(s.wire), "state" to quote(run.stateOf(s).wire))
        },
        "reportId" to (run.reportId?.let { quote(it) } ?: "null"),
        "createdAt" to quote(run.createdAt.toString()),
        "idleExpiresAt" to quote(runs.idleExpiresAt(run).toString()),
    )

    private fun renderSummary(pairs: List<Pair<String, String>>): String =
        pairs.joinToString(",", "{", "}") { (k, v) -> "${quote(k)}:${quote(v)}" }

    private fun renderRerun(effect: RerunEffect): String = json(
        "changed" to effect.changed.toString(),
        "cleared" to array(effect.cleared),
        "kept" to array(effect.kept),
    )

    /** 下一步建议：第一个"前置已满足且还没完成"的步骤（都完成 ⇒ `null`）。 */
    private fun nextOf(run: InspectionRun): String {
        val next = RunStep.entries.firstOrNull { s ->
            run.stateOf(s) != StepState.DONE && s.prerequisites.all { run.stateOf(it) == StepState.DONE }
        }
        return next?.wire ?: ""
    }

    private fun array(values: List<String>): String = values.joinToString(",", "[", "]") { quote(it) }

    private fun quote(v: String): String = WebResponse.quote(v)

    /** 拼对象，值**原样**（调用方保证已是合法 JSON 片段）。 */
    private fun json(vararg pairs: Pair<String, String>): String {
        // ⚠️⚠️ 值必须是**合法 JSON 片段**。裸字面量（如未加引号的 `oxc-d`）会让整个响应体
        //    解析失败，而调用方（面板代理）只会显示"宿主路由没有返回 JSON"——
        //    真正的错处离症状很远。2026-10-28 实测踩到：409 里 `"device" to device`
        //    少了 `quote()`，面板报"没有返回 JSON"，后端一切正常。
        //    这里**当场断言**：把线上事故变成测试期的失败（只在构造响应时多一次线性扫描）。
        pairs.forEach { (k, v) ->
            require(isJsonValue(v)) { "字段 $k 的值不是合法 JSON 片段：'$v'（是不是忘了 quote()？）" }
        }
        return pairs.joinToString(",", "{", "}") { (k, v) -> "${quote(k)}:$v" }
    }

    /** 值是不是一个合法 JSON 片段：以 `"`（字符串）或数字/`true`/`false`/`null`/`[`/`{` 开头即可。 */
    private fun isJsonValue(v: String): Boolean {
        val t = v.trim()
        if (t.isEmpty()) return false
        val c = t[0]
        return c == '"' || c == '[' || c == '{' || c == '-' || c.isDigit() ||
            t == "true" || t == "false" || t == "null"
    }

    private fun conflict(code: String, message: String, vararg extra: Pair<String, String>): WebResponse =
        WebResponse(status = 409, body = json(*arrayOf("error" to quote(code), "message" to quote(message)), *extra))

    /** ⚠️ 会话不存在 = 404：**重启后一律如此**（文件头：半份数据跨重启没有意义，这是刻意的）。 */
    private fun runNotFound(runId: String): WebResponse = WebResponse.error(
        404, "run_not_found",
        "没有这个分步会话（$runId）：可能已被丢弃、空闲过期，或后端重启过" +
            "（分步会话只存内存：半份数据跨重启没有意义，报告才是耐久产物）。请重新建一个会话。",
    )

    private fun missingCapability(r: WebRequest, capability: ApiCapability): WebResponse? =
        if (capability in r.caller.capabilities) {
            null
        } else {
            WebResponse(
                status = 403,
                body = json(
                    "error" to quote("missing_capability"),
                    "message" to quote("该令牌没有 ${capability.wire} 能力（来源：${r.caller.source.wire}）"),
                    "required" to quote(capability.wire),
                    "source" to quote(r.caller.source.wire),
                ),
            )
        }
}
