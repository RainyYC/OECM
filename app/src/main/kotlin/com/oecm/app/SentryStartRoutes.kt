/*
 * OECM — app
 * 写路径路由：`POST /api/devices/sentry/start` —— 启动哨兵光检测（§2-8）
 *
 * ============================================================================
 * 【这条路由为什么存在，以及它**不是**什么】
 *
 *   §2 的第 8 项是"主动开始哨兵检测"：往设备写 `sentry-state=START`，
 *   设备随即把该口切到 `TESTING`，约一秒后落 `NORMAL` / `FAILED` / `FAULT`
 *   （真机 2026-10-22 R2 实测；"约 6 分钟"说的是整轮巡检，不是这个叶）。
 *   本路由把这一件事做成**一次带确认的写**，并如实回报"看到了 TESTING 没有、落到了哪个终态"。
 *
 *   ⚠️ 它**不做**判据：`TESTING` 该算什么状态由检查项 #9 决定（PENDING_CONVERGENCE），
 *      这里只回报观察到的原始状态。也不做重试：写路径重放可能把已生效的报文再发一次。
 *
 *   ⚠️ 面板**不再提供入口**：哨兵已是巡检的前置动作（`oecm.sentry.startOnInspection`，默认开），
 *      常规路径由巡检自动触发；本路由保留为 API 级能力（有审计、有测试），但没有面板按钮。
 *
 * ============================================================================
 * 【真机铁律：edit 与 commit 必须在**同一条会话**（否则静默不生效）】
 *
 *   R2 实测：会话 A 里 `edit-config candidate`、会话 B 里 `commit` ⇒ 两条 RPC **都回 `<ok/>`**，
 *   但 running 一点没变。⇒ 本路由**不**用两次 `SessionArbiter.rpc` 拼，
 *   而是整条流程走 [SessionArbiter.rpcSequence]（它保证同一会话、逐条核对 sessionId）。
 *   并且：
 *     · 每请求**新建**一个 [SessionArbiter]（只服务这台设备这一次写），
 *       其工厂**只允许建一条会话**（第二次 open 直接失败）——序列中途重连会让
 *       edit 与 commit 分家，而那会"看起来成功"；
 *     · 轮询与最终确认前**再核一次** sessionId（`currentSessionId`），不一致就**不**发确认，
 *       并如实报 `sentry_session_changed`（此时设备上可能仍挂着 pending confirmed）。
 *
 * ============================================================================
 * 【为什么只写 candidate + confirmed-commit，绝不直写 running】
 *
 *   §9.5 / 用户裁定：生产路径禁止 `writable-running`。`NetconfXml.editConfigCandidate`
 *   在类型上就把 target 固定成 candidate（它没有 target 参数）——
 *   "写 running"在这条路上**无从表达**，而不是靠调用方记得别写。
 *
 * ============================================================================
 * 【不全量盲发，也不逼人填口】
 *
 *   272 个业务口一起触发是一次很大的设备动作，而"哪些口能收哨兵写"没有静态名单
 *   （真机 284 个 PORT 里 272 个带 sentry-config）。⇒ `ports` **可选**：
 *     · 不给 ⇒ 从该设备最近一份快照推导（`SentryPorts.fromSnapshot`，与巡检前置同一份逻辑）；
 *     · 没有快照 ⇒ **409** 让调用方先跑一次巡检（不猜口名、不盲发）；
 *     · 给了 ⇒ 按给的来（最多 284 个，逐个查字符集）。
 *   `dirs` 缺省 `["out"]`，且**一次只接受一个方向**：R2 只实测了 `out`（`in` 因织构占用未单独测），
 *   而响应里的 `statesByPort` 是"每口一个终态"——多方向会让这个形状无法忠实地表达。
 *
 * ============================================================================
 * 【`in-use`：重入不是故障，是"已经在测"】
 *
 *   设备在 `TESTING` 期间再收到 START 会回：
 *   `<error-tag>in-use</error-tag><error-app-tag>6890829</error-app-tag>`
 *   （R2 原文），⇒ 本路由映射成 **409 `sentry_in_use`** 并附设备原话，
 *   **不是** 500，也不自动重试/排队（真机行为是不排队不重启）。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.audit.AuditLog
import com.oecm.host.device.DeviceProfile
import com.oecm.host.security.DeviceCredential
import com.oecm.host.security.Log
import com.oecm.host.security.Logs
import com.oecm.host.web.AccessPolicy
import com.oecm.host.web.ApiCapability
import com.oecm.host.web.WebHandler
import com.oecm.host.web.WebRequest
import com.oecm.host.web.WebResponse
import com.oecm.host.web.WebServer
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.SentryDirection
import com.oecm.southbound.model.SentryState
import com.oecm.southbound.transport.NetconfTransport
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import java.time.Clock
import java.time.Duration

object SentryStartRoutes {
    /** `POST`：启动哨兵光检测（写路径）。 */
    const val PATH_SENTRY_START: String = "/api/devices/sentry/start"

    /** 本路由声明的路径（与其他 `*Routes.ROUTES` 同形）。 */
    val ROUTES: List<Pair<String, String>> = listOf("POST" to PATH_SENTRY_START)

    /** `portsFrom` 的取值：用户显式给了口清单。 */
    const val PORTS_FROM_EXPLICIT: String = "explicit"

    /** `portsFrom` 的取值：服务端从该设备最近一份快照推导（`sentryConfig` 非空的口）。 */
    const val PORTS_FROM_SNAPSHOT: String = "snapshot"

    /** 审计动作名（动作级那一条；HTTP 面另有一条 `http.post`，见 [HttpActionAudit]）。 */
    internal const val ACTION_START: String = "device.sentry.start"

    /** 请求体上限（272 个口 × 名字 + JSON 结构 ≈ 6KB；留足余量但不接受垃圾桶）。 */
    const val MAX_BODY_BYTES: Int = 16 * 1024

    /** 一次触发的口数上限（= 真机 PORT 组件总数 284；超过它一定是报文写错了）。 */
    const val MAX_PORTS: Int = SentryStart.MAX_PORTS

    /** 端口名的允许字符集（也是**防 XML 注入**的唯一一道：端口名会原样进报文）。 */
    private val PORT_NAME = Regex("""^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$""")

    /** 卡死阈值/间隔/确认超时（协议参数在 [SentryStart]，这里只为注入测试值）。 */
    val DEFAULT_STALL_TIMEOUT_MS: Long = SentryStart.DEFAULT_STALL_TIMEOUT_MS
    val DEFAULT_POLL_INTERVAL_MS: Long = SentryStart.DEFAULT_POLL_INTERVAL_MS
    val DEFAULT_CONFIRM_TIMEOUT: Duration = SentryStart.DEFAULT_CONFIRM_TIMEOUT

    private val log: Log = Logs.logger("app.sentry-start")

    internal fun register(
        server: WebServer,
        config: AppConfig,
        /** 运行期目录（含动态设备）—— 与其他设备路由**同一个**来源。 */
        catalog: () -> DeviceCatalog,
        /** 凭据引用的取值环境（与 CLI / 触发路由同源）。 */
        env: Map<String, String>,
        clock: Clock,
        /** 审计出口（与 `AppRuntime.audit` **同一个实例**）。 */
        audit: AuditLog,
        /**
         * 每设备最近一份快照 —— `ports` 缺省时由它推导"哪些口能收哨兵写"。
         * ⚠️ 与巡检前置**同一个**实例（`AppRuntime.snapshotCache`）、**同一个**推导函数
         *    （[SentryPorts.fromSnapshot]）：两个调用方必须对"能力口"有同一份答案。
         */
        snapshotCache: SnapshotCache = SnapshotCache(),
        /**
         * 建传输。默认 = 真实 SSH 传输（与 `check run` **同一个** `buildTransport`）。
         * 可注入只为测试；生产装配**不传**它。
         */
        transportFactory: (DeviceProfile, DeviceCredential, HostKeyPolicy) -> NetconfTransport =
            { profile, credential, policy -> CheckRunCommand.buildTransport(profile, credential, policy) },
        /** 轮询预算/间隔（测试传小值以验证超时那条路）。 */
        stallTimeoutMs: Long = DEFAULT_STALL_TIMEOUT_MS,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        confirmTimeout: Duration = DEFAULT_CONFIRM_TIMEOUT,
    ): WebServer {
        val handler =
            WebHandler { request ->
                handle(
                    request,
                    config,
                    catalog(),
                    env,
                    clock,
                    audit,
                    transportFactory,
                    stallTimeoutMs,
                    pollIntervalMs,
                    confirmTimeout,
                    snapshotCache,
                )
            }
        server.register("POST", PATH_SENTRY_START, AccessPolicy.fixed(ApiCapability.DEVICE_MANAGE), handler)
        return server
    }

    // ========================================================================
    // handler
    // ========================================================================
    internal fun handle(
        request: WebRequest,
        config: AppConfig,
        catalog: DeviceCatalog,
        env: Map<String, String>,
        clock: Clock,
        audit: AuditLog,
        transportFactory: (DeviceProfile, DeviceCredential, HostKeyPolicy) -> NetconfTransport,
        stallTimeoutMs: Long = DEFAULT_STALL_TIMEOUT_MS,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        confirmTimeout: Duration = DEFAULT_CONFIRM_TIMEOUT,
        /**
         * 快照缓存（`ports` 缺省时推导口清单用）。
         * ⚠️ 默认空缓存：显式给了 `ports` 时与它无关；不给 `ports` 时会得到 409（"还没有快照"）——
         *    那是**正确**的默认，不是"少传一个参数就盲发"。
         */
        snapshotCache: SnapshotCache = SnapshotCache(),
    ): WebResponse {
        val caller = request.caller

        // ---- ① 能力（403，先于 400/404：能力不够时连"这台设备在不在表里"都不该告诉他）----
        if (ApiCapability.DEVICE_MANAGE !in caller.capabilities) {
            return WebResponse(
                403,
                InspectionTriggerRoutes.jsonBody(
                    "missing_capability",
                    "该令牌没有 ${ApiCapability.DEVICE_MANAGE.wire} 能力（启动哨兵检测是写路径）",
                    "required" to ApiCapability.DEVICE_MANAGE.wire,
                    "source" to caller.source.wire,
                ),
            )
        }

        // ---- ② 请求体（400）----
        val body = request.body
        if (body.toByteArray(Charsets.UTF_8).size > MAX_BODY_BYTES) {
            return WebResponse.error(400, "bad_request", "请求体过大（上限 $MAX_BODY_BYTES 字节）")
        }
        val parsed =
            try {
                parseRequest(body)
            } catch (e: IllegalArgumentException) {
                return WebResponse.error(400, "bad_request", e.message ?: "请求体不合法")
            }

        // ---- ③ 准入（与巡检**同一条**闸；不通过就不建链）----
        val allowed =
            when (val pre = InspectionPreflight.check(config, parsed.id, env, catalog)) {
                is PreflightResult.Ok -> pre.allowed
                is PreflightResult.UnknownDevice -> {
                    HttpActionAudit.append(
                        audit,
                        clock,
                        caller,
                        ACTION_START,
                        "failed:no_device",
                        "device" to parsed.id,
                        "ports" to (parsed.explicitPorts?.size?.toString() ?: "(推导)"),
                        "dirs" to parsed.dirs.joinToString(","),
                    )
                    return WebResponse.error(
                        404,
                        "no_device",
                        "设备不在纳管名单里（不在设备表，或 id 打错）——两者刻意不区分，避免泄露设备存在性",
                    )
                }
                is PreflightResult.NotTrusted -> {
                    HttpActionAudit.append(
                        audit,
                        clock,
                        caller,
                        ACTION_START,
                        "failed:trust_not_confirmed",
                        "device" to parsed.id,
                        "ports" to (parsed.explicitPorts?.size?.toString() ?: "(推导)"),
                        "dirs" to parsed.dirs.joinToString(","),
                    )
                    return WebResponse(
                        409,
                        InspectionTriggerRoutes.jsonBody(
                            "trust_not_confirmed",
                            "该设备的信任锚还没确认：先探测指纹并与设备控制台核对，再确认信任（PENDING_TRUST）。" +
                                "⚠️ 本路由会往设备写配置，对端身份必须先核对过。",
                            "device" to parsed.id,
                            "required" to "trust.confirm",
                        ),
                    )
                }
            }

        // ---- ③.5 口清单：显式给的优先；没给就**从快照推导**（与巡检前置同一份逻辑）----
        //
        // ⚠️ 为什么不"缺省 = 全部口"：真机 284 个 PORT 里只有 272 个带 sentry-config
        //    （名单未全）。盲发会捅到 12 个没有该叶的口，设备回 unknown-element/data-missing 之类；
        //    而"猜一下"更坏——猜错时的报错与真故障长得一样。
        // ⚠️ 没有快照时**不猜**：409 让调用方先跑一次巡检（或显式给 ports）。
        val ports: List<String>
        val portsFrom: String
        if (parsed.explicitPorts != null) {
            ports = parsed.explicitPorts
            portsFrom = PORTS_FROM_EXPLICIT
        } else {
            when (val derived = SentryPorts.fromSnapshot(snapshotCache, parsed.id)) {
                null -> {
                    HttpActionAudit.append(
                        audit,
                        clock,
                        caller,
                        ACTION_START,
                        "failed:no_port_snapshot",
                        "device" to parsed.id,
                        "ports" to "(推导)",
                        "dirs" to parsed.dirs.joinToString(","),
                    )
                    return WebResponse(
                        409,
                        InspectionTriggerRoutes.jsonBody(
                            "sentry_no_port_snapshot",
                            "这台设备还没有巡检快照 ⇒ 不知道哪些口有哨兵能力。" +
                                "先跑一次巡检（快照会留在服务端），或者显式指定 ports。" +
                                "⚠️ 不会盲发全部口、也不会猜口名：猜错时的报错与真故障长得一样。",
                            "device" to parsed.id,
                            "required" to "先跑一次巡检，或显式给出 ports",
                        ),
                    )
                }

                else -> {
                    if (derived.isEmpty()) {
                        HttpActionAudit.append(
                            audit,
                            clock,
                            caller,
                            ACTION_START,
                            "failed:no_sentry_ports",
                            "device" to parsed.id,
                            "ports" to "0",
                            "dirs" to parsed.dirs.joinToString(","),
                        )
                        return WebResponse(
                            409,
                            InspectionTriggerRoutes.jsonBody(
                                "sentry_no_sentry_ports",
                                "快照里这台设备没有任何带哨兵配置的口 —— 它可能就没有哨兵能力。" +
                                    "请核对设备型号/配置；显式传 ports 也打不动没有 sentry-config 的口。",
                                "device" to parsed.id,
                                "required" to "核对设备是否支持哨兵",
                            ),
                        )
                    }
                    ports = derived
                    portsFrom = PORTS_FROM_SNAPSHOT
                }
            }
        }

        // ---- ④ 一次带确认的写：交给 [SentryStart]（HTTP 与巡检前置共用同一份流程）----
        //
        // ⚠️ 这里只做**映射**（结局 → 状态码/JSON/审计），流程本体在 `SentryStart`：
        //    同一个动作有两个调用方（人点的按钮 / 巡检前置），若各写一份，
        //    分叉的症状是"按钮能用、巡检前置不能用"。
        val deviceRef = DeviceRef(allowed.profile.id)
        val dir = directionOf(parsed.dirs)
        val outcome =
            SentryStart.start(
                deviceRef = deviceRef,
                profile = allowed.profile,
                credential = allowed.credential,
                hostKey = allowed.hostKey,
                ports = ports,
                dir = dir,
                sessionConfig = config.sessionConfig(),
                clock = clock,
                transportFactory = transportFactory,
                stallTimeoutMs = stallTimeoutMs,
                pollIntervalMs = pollIntervalMs,
                confirmTimeout = confirmTimeout,
            )
        val portsCount = ports.size.toString()
        return when (outcome) {
            is SentryStart.Outcome.Settled -> {
                val terminal = SentryStart.terminalStateOf(ports, outcome.statesByPort, outcome.stalled)
                HttpActionAudit.append(
                    audit,
                    clock,
                    caller,
                    ACTION_START,
                    "ok",
                    "device" to deviceRef.opaqueId,
                    "ports" to portsCount,
                    "ports_from" to portsFrom,
                    "dirs" to dir.name.lowercase(),
                    "terminal_state" to terminal,
                    "seen_testing" to outcome.seenTesting.toString(),
                    "confirmed" to outcome.confirmed.toString(),
                    "elapsed_ms" to outcome.elapsedMs.toString(),
                )
                WebResponse.json(
                    renderResponse(
                        id = deviceRef.opaqueId,
                        ports = ports,
                        dirs = parsed.dirs,
                        polled = outcome,
                        portsFrom = portsFrom,
                        terminalState = terminal,
                    ),
                )
            }

            is SentryStart.Outcome.InUse -> {
                HttpActionAudit.append(
                    audit,
                    clock,
                    caller,
                    ACTION_START,
                    "failed:in_use",
                    "device" to deviceRef.opaqueId,
                    "ports" to portsCount,
                    "ports_from" to portsFrom,
                    "dirs" to dir.name.lowercase(),
                    "error_tag" to outcome.errorTag,
                    "error_app_tag" to (outcome.errorAppTag ?: ""),
                )
                WebResponse(
                    409,
                    InspectionTriggerRoutes.jsonBody(
                        "sentry_in_use",
                        "设备拒绝：这些口此刻正在哨兵检测中（重入不排队、不重启）。稍后再看状态或等本轮结束。",
                        "device" to deviceRef.opaqueId,
                        "ports" to portsCount,
                        "ports_from" to portsFrom,
                        "error_tag" to outcome.errorTag,
                        "error_app_tag" to (outcome.errorAppTag ?: ""),
                        "device_message" to outcome.deviceMessage,
                    ),
                )
            }

            is SentryStart.Outcome.Rejected -> {
                HttpActionAudit.append(
                    audit,
                    clock,
                    caller,
                    ACTION_START,
                    "failed:device_rejected",
                    "device" to deviceRef.opaqueId,
                    "ports" to portsCount,
                    "ports_from" to portsFrom,
                    "dirs" to dir.name.lowercase(),
                    "error_tag" to outcome.errorTag,
                    "error_app_tag" to (outcome.errorAppTag ?: ""),
                )
                WebResponse(
                    502,
                    InspectionTriggerRoutes.jsonBody(
                        "sentry_start_failed",
                        "设备明确拒绝了这次写（重试同一个报文只会再被拒一次）。",
                        "device" to deviceRef.opaqueId,
                        "error_tag" to outcome.errorTag,
                        "error_app_tag" to (outcome.errorAppTag ?: ""),
                        "device_message" to outcome.deviceMessage,
                    ),
                )
            }

            is SentryStart.Outcome.SessionChanged -> {
                HttpActionAudit.append(
                    audit,
                    clock,
                    caller,
                    ACTION_START,
                    "failed:session_changed",
                    "device" to deviceRef.opaqueId,
                    "ports" to portsCount,
                    "ports_from" to portsFrom,
                    "dirs" to dir.name.lowercase(),
                    "expected_session" to outcome.expectedSessionId,
                    "actual_session" to outcome.actualSessionId,
                )
                log.warn(
                    "哨兵启动：会话在确认前被更换（device=${deviceRef.opaqueId}）：" +
                        "expected=${outcome.expectedSessionId} actual=${outcome.actualSessionId}",
                )
                WebResponse(
                    502,
                    InspectionTriggerRoutes.jsonBody(
                        "sentry_session_changed",
                        "会话在确认之前被更换，故没有发出确认 commit。" +
                            "按真机行为（断会话不回滚）这次改动很可能已经生效——请读一次该口状态确认，不要直接重发。",
                        "device" to deviceRef.opaqueId,
                        "expectedSessionId" to outcome.expectedSessionId,
                        "actualSessionId" to outcome.actualSessionId,
                        "ports" to portsCount,
                        "ports_from" to portsFrom,
                    ),
                )
            }

            is SentryStart.Outcome.TimedOut -> {
                HttpActionAudit.append(
                    audit,
                    clock,
                    caller,
                    ACTION_START,
                    "failed:timeout",
                    "device" to deviceRef.opaqueId,
                    "ports" to portsCount,
                    "ports_from" to portsFrom,
                    "dirs" to dir.name.lowercase(),
                )
                log.warn("哨兵启动：等待设备回复超时（device=${deviceRef.opaqueId}）：${outcome.message}")
                WebResponse(
                    502,
                    InspectionTriggerRoutes.jsonBody(
                        "sentry_timeout",
                        "等待设备回复超时：这次写的结果未知（设备可能已经执行了）。" +
                            "不要直接重发——请先读一次该口状态再决定。",
                        "device" to deviceRef.opaqueId,
                        "ports" to portsCount,
                        "ports_from" to portsFrom,
                    ),
                )
            }

            is SentryStart.Outcome.Failed -> {
                HttpActionAudit.append(
                    audit,
                    clock,
                    caller,
                    ACTION_START,
                    "failed:error",
                    "device" to deviceRef.opaqueId,
                    "ports" to portsCount,
                    "ports_from" to portsFrom,
                    "dirs" to dir.name.lowercase(),
                    "error" to outcome.reason,
                )
                log.warn("哨兵启动失败（device=${deviceRef.opaqueId}）：${outcome.reason}: ${outcome.message}")
                WebResponse(
                    502,
                    InspectionTriggerRoutes.jsonBody(
                        "sentry_start_failed",
                        "启动哨兵检测失败（设备/连接侧问题，细节见服务端日志与审计）。",
                        "device" to deviceRef.opaqueId,
                        "ports" to portsCount,
                        "ports_from" to portsFrom,
                        "reason" to outcome.reason,
                    ),
                )
            }
        }
    }

    /**
     * 成功响应体。
     *
     * 字段（全部是后端事实，不含推导）：
     * ```jsonc
     * {
     *   "id": "1",
     *   "ports": ["PORT-1-1-2"],
     *   "dirs": ["out"],
     *   "seenTesting": "true",            // 轮询里是否看到过 TESTING
     *   "terminalState": "NORMAL",        // 多口不一致/超时 ⇒ UNKNOWN（逐口看 statesByPort）
     *   "stalled": "false",               // 心跳超时被判卡死 = true（没有"预算到点"这种中间态）
     *   "polls": "4",                     // 轮询次数
     *   "elapsedMs": "1320",
     *   "commitConfirmed": "true",        // 是否已在同一会话发出确认 commit
     *   "statesByPort": { "PORT-1-1-2": "NORMAL" }
     * }
     * ```
     * ⚠️ 数值一律给**字符串**（与 `/api/devices*` 的既有形状一致）；
     *    `statesByPort` 里的状态名照抄后端词汇表。
     */
    private fun renderResponse(
        id: String,
        ports: List<String>,
        dirs: List<String>,
        polled: SentryStart.Outcome.Settled,
        terminalState: String,
        portsFrom: String,
    ): String =
        buildString {
            append('{')
            append("\"id\":").append(WebResponse.quote(id)).append(',')
            append("\"ports\":[").append(ports.joinToString(",") { WebResponse.quote(it) }).append("],")
            append("\"dirs\":[").append(dirs.joinToString(",") { WebResponse.quote(it) }).append("],")
            // ★ 口清单从哪来：snapshot = 服务端从快照推导；explicit = 调用方给的。
            //   读响应的人必须能一眼分清"这批口是谁选的"——它决定排查方向（去跑巡检 vs 看自己传的参数）。
            append("\"portsFrom\":").append(WebResponse.quote(portsFrom)).append(',')
            append("\"seenTesting\":").append(WebResponse.quote(polled.seenTesting.toString())).append(',')
            append("\"terminalState\":").append(WebResponse.quote(terminalState)).append(',')
            append("\"stalled\":").append(WebResponse.quote(polled.stalled.toString())).append(',')
            append("\"polls\":").append(WebResponse.quote(polled.polls.toString())).append(',')
            append("\"elapsedMs\":").append(WebResponse.quote(polled.elapsedMs.toString())).append(',')
            append("\"commitConfirmed\":").append(WebResponse.quote(polled.confirmed.toString())).append(',')
            append("\"statesByPort\":{")
            ports.forEachIndexed { i, port ->
                if (i > 0) append(',')
                append(WebResponse.quote(port))
                    .append(':')
                    .append(WebResponse.quote(polled.statesByPort[port] ?: SentryState.UNKNOWN.name))
            }
            append("}}")
        }

    // ========================================================================
    // 请求体
    // ========================================================================

    /** 一次触发的请求（已校验）。 */
    internal data class Request(
        val id: String,
        /**
         * 用户显式给的口；**null = 没给**（由服务端从快照推导）。
         * ⚠️ 空数组也算"没给"（两者对调用方的含义相同：请服务端决定）。
         */
        val explicitPorts: List<String>?,
        val dirs: List<String>,
    )

    /**
     * 解析并校验请求体。
     *
     * 形状：`{"id":"<设备id>","ports":["PORT-1-1-2"],"dirs":["out"]}`
     * （`dirs` 可选，缺省 `["out"]`；`ports` **必填**——见文件头"默认不全量触发"）。
     *
     * @throws IllegalArgumentException 400 用（消息是给调用方的操作事实，不回显原始报文）
     */
    internal fun parseRequest(body: String): Request {
        val fields = BodyJson.parse(body)
        val id = fields.text("id")?.trim().orEmpty()
        if (id.isEmpty()) throw IllegalArgumentException("缺少 id（设备 id）")
        if (id.any { it.isISOControl() }) throw IllegalArgumentException("id 含控制字符")

        // ★ `ports` **可选**（t11）：缺省/空数组 ⇒ 由服务端从该设备最近一份快照推导"哨兵能力口"。
        //   显式给出仍然是高级/排查路径（行为与 t8 一致），故这里只做校验、不填默认值。
        //   ⚠️ 缺省时**不猜、不全量盲发**：没有快照 ⇒ 上层回 409（见 handle 的 ③.5）。
        val explicitPorts: List<String>? =
            fields
                .texts("ports")
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.distinct()
                ?.takeIf { it.isNotEmpty() }
        if (explicitPorts != null) {
            if (explicitPorts.size > MAX_PORTS) throw IllegalArgumentException("ports 过多（上限 $MAX_PORTS 个）")
            explicitPorts.forEach { p ->
                if (!PORT_NAME.matches(p)) {
                    throw IllegalArgumentException(
                        "端口名不合法：'$p'（允许字母/数字开头，后接字母、数字、点、下划线、连字符，最长 64）",
                    )
                }
            }
        }

        val dirsRaw = fields.texts("dirs") ?: listOf("out")
        val dirs = dirsRaw.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        if (dirs.isEmpty()) throw IllegalArgumentException("dirs 不得为空（缺省 [\"out\"]）")
        if (dirs.size > 1) {
            throw IllegalArgumentException(
                "一次只接受一个方向（dirs=$dirs）：响应里的 statesByPort 是每口一个终态，" +
                    "多方向无法用这个形状如实表达；且真机目前只实测了 out。要两个方向请分两次调用。",
            )
        }
        if (dirs.single() !in
            setOf("in", "out")
        ) {
            throw IllegalArgumentException("dirs 只接受 in / out（收到 '${dirs.single()}'）")
        }

        return Request(id = id, explicitPorts = explicitPorts, dirs = dirs)
    }

    /** 解析出来的方向（`in`/`out` → 模型枚举）。 */
    internal fun directionOf(dirs: List<String>): SentryDirection =
        when (dirs.single()) {
            "in" -> SentryDirection.IN
            else -> SentryDirection.OUT
        }

    /**
     * 极小的 JSON 读取器：只接受 `{"key": "text" | ["text", …]}`。
     *
     * ⚠️ 为什么手写而不是引库：本构建**离线**（与 host 的 WebServer 同一取舍），
     *    而这里只需要一个"对象 + 字符串/字符串数组"的极窄子集。
     * ⚠️ 为什么**严格拒绝**其它形状（数字/嵌套/布尔/null）：本接口的字段全是有语义的标识，
     *    静默接受"看起来像"的形状会让拼错的请求变成默认值（例如 ports 写成字符串
     *    `"PORT-1-1-2"` 被当成数组 ⇒ 触发了一个口而调用方以为给了三个）。
     * ⚠️ 错误消息只报**位置**，不回显原始报文：请求体可能夹带任意内容，
     *    把它回显进错误响应或日志没有收益。
     */
    internal object BodyJson {
        /** 解析结果：只保留字符串与字符串数组两种值。 */
        internal class Values(
            private val map: Map<String, Any>,
        ) {
            fun text(key: String): String? = map[key] as? String

            fun texts(key: String): List<String>? = (map[key] as? List<*>)?.map { it as String }
        }

        fun parse(text: String): Values {
            val p = Parser(text)
            p.skipWs()
            if (p.peek() != '{') throw IllegalArgumentException("请求体必须是 JSON 对象（位置 ${p.pos}）")
            val map = LinkedHashMap<String, Any>()
            p.expect('{')
            p.skipWs()
            if (p.peek() == '}') {
                p.expect('}')
                p.skipWs()
                p.expectEnd()
                return Values(map)
            }
            while (true) {
                p.skipWs()
                val key = p.readString()
                p.skipWs()
                p.expect(':')
                p.skipWs()
                val value: Any =
                    if (p.peek() == '[') {
                        val list = ArrayList<String>()
                        p.expect('[')
                        p.skipWs()
                        if (p.peek() == ']') {
                            p.expect(']')
                        } else {
                            while (true) {
                                p.skipWs()
                                list += p.readString()
                                p.skipWs()
                                if (p.peek() == ',') {
                                    p.expect(',')
                                    continue
                                }
                                p.expect(']')
                                break
                            }
                        }
                        list
                    } else {
                        p.readString()
                    }
                if (map.put(key, value) != null) {
                    throw IllegalArgumentException("请求体里有重复的键（位置 ${p.pos}）")
                }
                p.skipWs()
                if (p.peek() == ',') {
                    p.expect(',')
                    continue
                }
                p.expect('}')
                break
            }
            p.skipWs()
            p.expectEnd()
            return Values(map)
        }

        private class Parser(
            private val s: String,
        ) {
            var pos: Int = 0

            fun peek(): Char = if (pos < s.length) s[pos] else '\u0000'

            fun expect(c: Char) {
                if (peek() != c) throw IllegalArgumentException("请求体第 $pos 个字符处期望 '$c'")
                pos++
            }

            fun expectEnd() {
                if (pos != s.length) throw IllegalArgumentException("请求体在第 $pos 个字符之后还有多余内容")
            }

            fun skipWs() {
                while (pos < s.length && s[pos].isWhitespace()) pos++
            }

            fun readString(): String {
                if (peek() != '"') throw IllegalArgumentException("请求体第 $pos 个字符处期望字符串（本接口只接受字符串与字符串数组）")
                pos++
                val sb = StringBuilder()
                while (true) {
                    if (pos >= s.length) throw IllegalArgumentException("请求体里的字符串没有闭合")
                    when (val c = s[pos]) {
                        '"' -> {
                            pos++
                            return sb.toString()
                        }
                        '\\' -> {
                            pos++
                            if (pos >= s.length) throw IllegalArgumentException("请求体里的转义序列不完整")
                            when (val e = s[pos]) {
                                '"', '\\', '/' -> sb.append(e)
                                'b' -> sb.append('\b')
                                'f' -> sb.append('\u000C')
                                'n' -> sb.append('\n')
                                'r' -> sb.append('\r')
                                't' -> sb.append('\t')
                                'u' -> {
                                    if (pos + 4 >= s.length) throw IllegalArgumentException("请求体里的 \\u 转义不完整")
                                    val hex = s.substring(pos + 1, pos + 5)
                                    val code =
                                        hex.toIntOrNull(16)
                                            ?: throw IllegalArgumentException("请求体里的 \\u 转义不是十六进制")
                                    sb.append(code.toChar())
                                    pos += 4
                                }
                                else -> throw IllegalArgumentException("请求体里的转义序列不合法（位置 $pos）")
                            }
                            pos++
                        }
                        else -> {
                            if (c < ' ') throw IllegalArgumentException("请求体里的字符串含控制字符（位置 $pos）")
                            sb.append(c)
                            pos++
                        }
                    }
                }
            }
        }
    }
}
