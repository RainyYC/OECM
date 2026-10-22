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
 * 【默认不全量触发】
 *
 *   272 个业务口一起触发是一次很大的设备动作。故 `ports` **必填**且最多 284 个；
 *   `dirs` 缺省 `["out"]`，且**一次只接受一个方向**：R2 只实测了 `out`（`in` 因织构占用未单独测），
 *   而响应里的 `statesByPort` 是"每口一个终态"——多方向会让这个形状无法忠实地表达。
 *   要两个方向请分两次调用（各自有各自的确认与审计）。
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
import com.oecm.host.security.DeviceCredential
import com.oecm.host.device.DeviceProfile
import com.oecm.host.security.Log
import com.oecm.host.security.Logs
import com.oecm.host.web.ApiCapability
import com.oecm.host.web.WebHandler
import com.oecm.host.web.WebRequest
import com.oecm.host.web.WebResponse
import com.oecm.host.web.WebServer
import com.oecm.session.NetconfSession
import com.oecm.session.NetconfXml
import com.oecm.session.SessionArbiter
import com.oecm.session.SessionChangedException
import com.oecm.session.SessionFactory
import com.oecm.session.TransportNetconfSession
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.SentryDirection
import com.oecm.southbound.model.SentryState
import com.oecm.southbound.parse.NetconfXmlParserImpl
import com.oecm.southbound.transport.NetconfTransport
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import com.oecm.southbound.transport.netconf.NetconfRpcErrorException
import com.oecm.southbound.transport.netconf.NetconfTimeoutException
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Duration

object SentryStartRoutes {

    /** `POST`：启动哨兵光检测（写路径）。 */
    const val PATH_SENTRY_START: String = "/api/devices/sentry/start"

    /** 本路由声明的路径（与其他 `*Routes.ROUTES` 同形）。 */
    val ROUTES: List<Pair<String, String>> = listOf("POST" to PATH_SENTRY_START)

    /** 审计动作名（动作级那一条；HTTP 面另有一条 `http.post`，见 [HttpActionAudit]）。 */
    internal const val ACTION_START: String = "device.sentry.start"

    /** 请求体上限（272 个口 × 名字 + JSON 结构 ≈ 6KB；留足余量但不接受垃圾桶）。 */
    const val MAX_BODY_BYTES: Int = 16 * 1024

    /** 一次触发的口数上限（= 真机 PORT 组件总数 284；超过它一定是报文写错了）。 */
    const val MAX_PORTS: Int = 284

    /** 轮询预算：设备实测 ~1.2s 落定；给 10s 是给"慢一点的设备/慢速测试模式"留的余量。 */
    const val DEFAULT_POLL_TIMEOUT_MS: Long = 10_000

    /** 轮询间隔：真机 TESTING 窗口 ~0.4~1.2s，300ms 足够看到它，又不会把设备打满。 */
    const val DEFAULT_POLL_INTERVAL_MS: Long = 300

    /** confirmed-commit 的 confirm-timeout（必须短：pending 期间设备拒绝同一设备的 delete）。 */
    val DEFAULT_CONFIRM_TIMEOUT: Duration = Duration.ofSeconds(60)

    /**
     * 本路由单条 RPC 的超时上限。
     *
     * ⚠️ 会话配置的缺省 `requestTimeout` 是 **30s**（那是给巡检的大报文留的）。
     *    本路由是**交互式**的：一次请求最多 4 步（edit → confirmed-commit → 轮询 → 空 commit），
     *    单条等 30s 的话，一个卡住的设备会把面板的请求挂住两分钟，
     *    而期间设备上还挂着一个 pending confirmed（更别提运维已经等到超时了）。
     *    10s 与整条轮询预算同量级：比它更久的单条等待，还不如早点把"结果未知"告诉调用方。
     */
    val MAX_RPC_TIMEOUT: Duration = Duration.ofSeconds(10)

    // ---- 报文里的命名空间（逐层如此；R2 实测，写错就是 unknown-element，见 mock 需求 A16）----

    /** `components`（openconfig platform）。 */
    const val NS_OC_PLATFORM: String = "http://openconfig.net/yang/platform"

    /** `optical-port` / `config`（openconfig transport-line-common）。 */
    const val NS_OC_TRANSPORT_LINE: String = "http://openconfig.net/yang/transport-line-common"

    /** `sentry-config`（huawei 私有）。 */
    const val NS_HW_DC_OXC_INTERFACE: String = "urn:huawei:params:xml:ns:yang:dc-oxc-interface"

    /** 端口名的允许字符集（也是**防 XML 注入**的唯一一道：端口名会原样进报文）。 */
    private val PORT_NAME = Regex("""^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$""")

    private val log: Log = Logs.logger("app.sentry-start")

    private val parser = NetconfXmlParserImpl()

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
         * 建传输。默认 = 真实 SSH 传输（与 `check run` **同一个** `buildTransport`）。
         * 可注入只为测试；生产装配**不传**它。
         */
        transportFactory: (DeviceProfile, DeviceCredential, HostKeyPolicy) -> NetconfTransport =
            { profile, credential, policy -> CheckRunCommand.buildTransport(profile, credential, policy) },
        /** 轮询预算/间隔（测试传小值以验证超时那条路）。 */
        pollTimeoutMs: Long = DEFAULT_POLL_TIMEOUT_MS,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        confirmTimeout: Duration = DEFAULT_CONFIRM_TIMEOUT,
    ): WebServer {
        val handler = WebHandler { request ->
            handle(
                request, config, catalog(), env, clock, audit, transportFactory,
                pollTimeoutMs, pollIntervalMs, confirmTimeout,
            )
        }
        server.register("POST", PATH_SENTRY_START, handler)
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
        pollTimeoutMs: Long = DEFAULT_POLL_TIMEOUT_MS,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        confirmTimeout: Duration = DEFAULT_CONFIRM_TIMEOUT,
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
        val parsed = try {
            parseRequest(body)
        } catch (e: IllegalArgumentException) {
            return WebResponse.error(400, "bad_request", e.message ?: "请求体不合法")
        }

        // ---- ③ 准入（与巡检**同一条**闸；不通过就不建链）----
        val allowed = when (val pre = InspectionPreflight.check(config, parsed.id, env, catalog)) {
            is PreflightResult.Ok -> pre.allowed
            is PreflightResult.UnknownDevice -> {
                HttpActionAudit.append(
                    audit, clock, caller, ACTION_START, "failed:no_device",
                    "device" to parsed.id, "ports" to parsed.ports.joinToString(","), "dirs" to parsed.dirs.joinToString(","),
                )
                return WebResponse.error(
                    404,
                    "no_device",
                    "设备不在纳管名单里（不在设备表，或 id 打错）——两者刻意不区分，避免泄露设备存在性",
                )
            }
            is PreflightResult.NotTrusted -> {
                HttpActionAudit.append(
                    audit, clock, caller, ACTION_START, "failed:trust_not_confirmed",
                    "device" to parsed.id, "ports" to parsed.ports.joinToString(","), "dirs" to parsed.dirs.joinToString(","),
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

        // ---- ④ 一次带确认的写：edit(candidate) + confirmed-commit → 轮询 → 显式 commit ----
        val deviceRef = DeviceRef(allowed.profile.id)
        val dir = directionOf(parsed.dirs)
        val startedNanos = System.nanoTime()
        val sessionConfig = config.sessionConfig().let { base ->
            if (base.requestTimeout > MAX_RPC_TIMEOUT) base.copy(requestTimeout = MAX_RPC_TIMEOUT) else base
        }
        val arbiter = SessionArbiter(
            factory = SingleSessionFactory(allowed.profile, allowed.credential, allowed.hostKey, clock, transportFactory),
            config = sessionConfig,
            clock = clock,
        )
        try {
            // ① 同一会话里：edit → confirmed-commit
            val opened = runBlocking {
                arbiter.rpcSequence(
                    deviceRef,
                    listOf(
                        NetconfXml.editConfigCandidate(renderPayload(parsed.ports, dir)),
                        NetconfXml.confirmedCommit(confirmTimeout),
                    ),
                )
            }
            val sessionId = opened.first().call.sessionId

            // ② 同一会话里轮询（设备实测 ~0.4s 可读到 TESTING，~1.2s 落定）
            val polled: Polled = try {
                pollUntilSettled(arbiter, deviceRef, parsed.ports, dir, pollTimeoutMs, pollIntervalMs)
            } catch (e: Throwable) {
                // ⚠️ 轮询失败 ≠ 改动没生效。且设备上此刻可能挂着 pending confirmed
                //    （R2：断会话不回滚；而活着但没确认的 pending 会在 confirm-timeout 后回滚）。
                //    故先**尽力补一次确认**，再把失败如实抛出（别把它吞成"成功"）。
                val confirmFailure = runCatching { confirmOnSameSession(arbiter, deviceRef, sessionId) }
                    .exceptionOrNull()
                log.warn("哨兵启动后轮询失败（device=${deviceRef.opaqueId}）：${e::class.simpleName}: ${e.message}", e)
                if (confirmFailure is SessionChangedException) {
                    // 会话已经不在了 ⇒ 这是对运维**最要紧**的那条事实（确认没发出、改动可能已生效）。
                    // 轮询的原始异常仍写日志，但响应要给"会话没了"，而不是一句笼统的"启动失败"。
                    throw confirmFailure
                }
                confirmFailure?.let { log.warn("轮询失败后补发确认也失败（device=${deviceRef.opaqueId}）：${it.message}", it) }
                throw e
            }

            // ③ 显式确认：**不依赖设备自动回滚**（R2 实测：断会话不回滚 = 隐式确认）
            val confirmed = confirmOnSameSession(arbiter, deviceRef, sessionId)

            val elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000
            val terminal = terminalStateOf(parsed.ports, polled.statesByPort, polled.timedOut)
            HttpActionAudit.append(
                audit, clock, caller, ACTION_START, "ok",
                "device" to deviceRef.opaqueId,
                "ports" to parsed.ports.joinToString(","),
                "dirs" to dir.name.lowercase(),
                "terminal_state" to terminal,
                "seen_testing" to polled.seenTesting.toString(),
                "confirmed" to confirmed.toString(),
                "elapsed_ms" to elapsedMs.toString(),
            )
            return WebResponse.json(
                renderResponse(
                    id = deviceRef.opaqueId,
                    ports = parsed.ports,
                    dirs = parsed.dirs,
                    polled = polled,
                    terminalState = terminal,
                    elapsedMs = elapsedMs,
                    commitConfirmed = confirmed,
                ),
            )
        } catch (e: NetconfRpcErrorException) {
            return deviceError(e, parsed, deviceRef, audit, clock, request)
        } catch (e: SessionChangedException) {
            HttpActionAudit.append(
                audit, clock, caller, ACTION_START, "failed:session_changed",
                "device" to deviceRef.opaqueId, "ports" to parsed.ports.joinToString(","), "dirs" to dir.name.lowercase(),
                "expected_session" to e.expectedSessionId, "actual_session" to e.actualSessionId,
            )
            log.warn("哨兵启动：会话在确认前被更换（device=${deviceRef.opaqueId}）：${e.message}", e)
            return WebResponse(
                502,
                InspectionTriggerRoutes.jsonBody(
                    "sentry_session_changed",
                    "会话在确认之前被更换，故没有发出确认 commit。" +
                        "⚠️ 按真机行为（断会话不回滚）这次改动很可能已经生效——请读一次该口状态确认，不要直接重发。",
                    "device" to deviceRef.opaqueId,
                    "expectedSessionId" to e.expectedSessionId,
                    "actualSessionId" to e.actualSessionId,
                    "ports" to parsed.ports.joinToString(","),
                ),
            )
        } catch (e: NetconfTimeoutException) {
            HttpActionAudit.append(
                audit, clock, caller, ACTION_START, "failed:timeout",
                "device" to deviceRef.opaqueId, "ports" to parsed.ports.joinToString(","), "dirs" to dir.name.lowercase(),
            )
            log.warn("哨兵启动：等待设备回复超时（device=${deviceRef.opaqueId}）：${e.message}", e)
            return WebResponse(
                502,
                InspectionTriggerRoutes.jsonBody(
                    "sentry_timeout",
                    "等待设备回复超时：「这次写的结果未知」（设备可能已经执行了）。" +
                        "不要直接重发——请先读一次该口状态再决定。",
                    "device" to deviceRef.opaqueId,
                    "ports" to parsed.ports.joinToString(","),
                ),
            )
        } catch (e: Throwable) {
            HttpActionAudit.append(
                audit, clock, caller, ACTION_START, "failed:error",
                "device" to deviceRef.opaqueId, "ports" to parsed.ports.joinToString(","), "dirs" to dir.name.lowercase(),
                "error" to (e::class.simpleName ?: "Throwable"),
            )
            log.warn("哨兵启动失败（device=${deviceRef.opaqueId}）：${e::class.simpleName}: ${e.message}", e)
            return WebResponse(
                502,
                InspectionTriggerRoutes.jsonBody(
                    "sentry_start_failed",
                    "启动哨兵检测失败（设备/连接侧问题，细节见服务端日志与审计）。",
                    "device" to deviceRef.opaqueId,
                    "ports" to parsed.ports.joinToString(","),
                    "reason" to (e::class.simpleName ?: "Throwable"),
                ),
            )
        } finally {
            // ⚠️ 会话必须关：本路由每请求一条短会话（不放进运行期会话池）。
            runCatching { runBlocking { arbiter.closeAll() } }
            arbiter.close()
        }
    }

    // ========================================================================
    // 流程细节
    // ========================================================================

    /** 轮询结果（供渲染与审计）。 */
    internal data class Polled(
        /** 每口最后一个观察到的状态（模型词汇；取不到时为 null）。 */
        val statesByPort: Map<String, String>,
        /** 是否**看到过** `TESTING`（看到了 = 触发确实进了测试态）。 */
        val seenTesting: Boolean,
        /** 是否在预算内没落定（仍为 TESTING）。 */
        val timedOut: Boolean,
        /** 轮询次数（运维判断"设备回得多快"的唯一线索）。 */
        val polls: Int,
    )

    private fun pollUntilSettled(
        arbiter: SessionArbiter,
        device: DeviceRef,
        ports: List<String>,
        dir: SentryDirection,
        timeoutMs: Long,
        intervalMs: Long,
    ): Polled {
        val filter = renderPortFilter(ports)
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        var seenTesting = false
        var polls = 0
        var latest: Map<String, String> = emptyMap()
        while (true) {
            val reply = runBlocking {
                arbiter.rpcSequence(device, listOf(NetconfXml.getSubtree(filter)))
            }.single().reply
            polls++
            val parsed = parser.parseComponents(reply.xml)
            latest = ports.associateWith { port ->
                parsed.opticalPorts[port]?.sentry(dir)?.sentryState?.name ?: SentryState.UNKNOWN.name
            }
            if (latest.values.any { it == SentryState.TESTING.name }) seenTesting = true
            if (latest.values.none { it == SentryState.TESTING.name }) {
                return Polled(latest, seenTesting, timedOut = false, polls = polls)
            }
            if (System.nanoTime() >= deadline) {
                return Polled(latest, seenTesting, timedOut = true, polls = polls)
            }
            Thread.sleep(intervalMs)
        }
    }

    /**
     * 在**同一条会话**上发一次空 `<commit/>` 确认。
     *
     * ⚠️ 先核 sessionId：换了会话就**不发**（那会把确认发到一条与 edit 无关的候选上，
     *    而设备会对它回 `<ok/>`——最坏的一种"成功"）。会话已不在时抛 [SessionChangedException]。
     *
     * @return true = 确认已发出（设备回了 ok）。
     */
    private fun confirmOnSameSession(
        arbiter: SessionArbiter,
        device: DeviceRef,
        expectedSessionId: String,
    ): Boolean {
        val current = arbiter.currentSessionId(device)
            ?: throw SessionChangedException(
                device = device,
                expectedSessionId = expectedSessionId,
                actualSessionId = SessionArbiter.CLOSED_SESSION,
                failedAtIndex = 2,
                detail = "确认前会话已不存在（第 3 条 RPC：空 commit 未下发）",
            )
        if (current != expectedSessionId) {
            throw SessionChangedException(
                device = device,
                expectedSessionId = expectedSessionId,
                actualSessionId = current,
                failedAtIndex = 2,
                detail = "确认前会话被更换（第 3 条 RPC：空 commit 未下发）",
            )
        }
        runBlocking {
            arbiter.rpcSequence(device, listOf(NetconfXml.plainCommit()))
        }
        return true
    }

    /** `in-use` / 其它设备侧拒绝的映射（409 vs 502；都不是 500）。 */
    private fun deviceError(
        e: NetconfRpcErrorException,
        parsed: Request,
        device: DeviceRef,
        audit: AuditLog,
        clock: Clock,
        request: WebRequest,
    ): WebResponse {
        val inUse = e.errors.any { it.errorTag?.equals("in-use", ignoreCase = true) == true }
        val appTag = Regex("""<error-app-tag>([^<]*)</error-app-tag>""")
            .find(e.replyXml)?.groupValues?.get(1)
        val userMessage = e.errors.filterNot { it.isWarning }
            .mapNotNull { it.message }.distinct().joinToString("；")
        val errorTags = e.errors.filterNot { it.isWarning }
            .mapNotNull { it.errorTag }.distinct().joinToString(",")

        if (inUse) {
            HttpActionAudit.append(
                audit, clock, request.caller, ACTION_START, "failed:in_use",
                "device" to device.opaqueId,
                "ports" to parsed.ports.joinToString(","),
                "dirs" to parsed.dirs.joinToString(","),
                "error_tag" to (errorTags.ifEmpty { "in-use" }),
                "error_app_tag" to (appTag ?: ""),
            )
            return WebResponse(
                409,
                InspectionTriggerRoutes.jsonBody(
                    "sentry_in_use",
                    "设备拒绝：这些口此刻正在哨兵检测中（重入不排队、不重启）。稍后再看状态或等本轮结束。",
                    "device" to device.opaqueId,
                    "ports" to parsed.ports.joinToString(","),
                    "error_tag" to (errorTags.ifEmpty { "in-use" }),
                    "error_app_tag" to (appTag ?: ""),
                    "device_message" to userMessage,
                ),
            )
        }

        HttpActionAudit.append(
            audit, clock, request.caller, ACTION_START, "failed:device_rejected",
            "device" to device.opaqueId,
            "ports" to parsed.ports.joinToString(","),
            "dirs" to parsed.dirs.joinToString(","),
            "error_tag" to errorTags,
            "error_app_tag" to (appTag ?: ""),
        )
        return WebResponse(
            502,
            InspectionTriggerRoutes.jsonBody(
                "sentry_start_failed",
                "设备明确拒绝了这次写（重试同一个报文只会再被拒一次）。",
                "device" to device.opaqueId,
                "error_tag" to errorTags.ifEmpty { "(未给出)" },
                "error_app_tag" to (appTag ?: ""),
                "device_message" to userMessage,
            ),
        )
    }

    // ========================================================================
    // 报文 / 响应渲染（纯函数，便于单测）
    // ========================================================================

    /**
     * 触发报文（真机原文形状；R2 实测的命名空间逐层如此）。
     *
     * ```xml
     * <config>
     *   <components xmlns="http://openconfig.net/yang/platform">
     *     <component><name>PORT-1-1-2</name>
     *       <optical-port xmlns="http://openconfig.net/yang/transport-line-common">
     *         <config>
     *           <sentry-config xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface">
     *             <dir>out</dir><sentry-state>START</sentry-state>
     *           </sentry-config>
     *         </config>
     *       </optical-port>
     *     </component>
     *   </components>
     * </config>
     * ```
     *
     * ⚠️ 一个口一个 `<component>`；多个口 = 多个 `<component>`（真机实测一个 edit 里多点可行）。
     * ⚠️ 端口名在 [parseRequest] 里已按字符集校验，故可安全拼进报文。
     */
    internal fun renderPayload(ports: List<String>, dir: SentryDirection): String = buildString {
        append("<config><components xmlns=\"").append(NS_OC_PLATFORM).append("\">")
        for (port in ports) {
            append("<component><name>").append(port).append("</name>")
            append("<optical-port xmlns=\"").append(NS_OC_TRANSPORT_LINE).append("\"><config>")
            append("<sentry-config xmlns=\"").append(NS_HW_DC_OXC_INTERFACE).append("\">")
            append("<dir>").append(dir.name.lowercase()).append("</dir>")
            append("<sentry-state>").append(SentryState.START.name).append("</sentry-state>")
            append("</sentry-config></config></optical-port></component>")
        }
        append("</components></config>")
    }

    /**
     * 轮询用的 subtree 过滤器（只带 list key）。
     *
     * ⚠️ 只用 `<name>` 作为内容匹配：真机对**叶子值过滤**的支持未确认（§1.4-2），
     *    故回复可能是整棵 `components`。调用方按名字从回复里取自己关心的口
     *    （[pollUntilSettled] 就是这么做的），不假设回复只含过滤项。
     */
    internal fun renderPortFilter(ports: List<String>): String = buildString {
        append("<components xmlns=\"").append(NS_OC_PLATFORM).append("\">")
        for (port in ports) {
            append("<component><name>").append(port).append("</name></component>")
        }
        append("</components>")
    }

    /**
     * 汇总终态。
     *
     * ⚠️ 多口时：**所有口一致**才给那个状态；不一致给 `UNKNOWN`
     *    （它是"没有单一终态"的如实表达，逐口真值在 `statesByPort` 里）。
     *    超时未落定同样是 `UNKNOWN`（此时看到的还是 TESTING——用 `timedOut` 区分）。
     */
    internal fun terminalStateOf(
        ports: List<String>,
        statesByPort: Map<String, String>,
        timedOut: Boolean,
    ): String {
        if (timedOut) return SentryState.UNKNOWN.name
        val states = ports.mapNotNull { statesByPort[it] }.distinct()
        return states.singleOrNull() ?: SentryState.UNKNOWN.name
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
     *   "timedOut": "false",              // 预算内没落定 = true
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
        polled: Polled,
        terminalState: String,
        elapsedMs: Long,
        commitConfirmed: Boolean,
    ): String = buildString {
        append('{')
        append("\"id\":").append(WebResponse.quote(id)).append(',')
        append("\"ports\":[").append(ports.joinToString(",") { WebResponse.quote(it) }).append("],")
        append("\"dirs\":[").append(dirs.joinToString(",") { WebResponse.quote(it) }).append("],")
        append("\"seenTesting\":").append(WebResponse.quote(polled.seenTesting.toString())).append(',')
        append("\"terminalState\":").append(WebResponse.quote(terminalState)).append(',')
        append("\"timedOut\":").append(WebResponse.quote(polled.timedOut.toString())).append(',')
        append("\"polls\":").append(WebResponse.quote(polled.polls.toString())).append(',')
        append("\"elapsedMs\":").append(WebResponse.quote(elapsedMs.toString())).append(',')
        append("\"commitConfirmed\":").append(WebResponse.quote(commitConfirmed.toString())).append(',')
        append("\"statesByPort\":{")
        ports.forEachIndexed { i, port ->
            if (i > 0) append(',')
            append(WebResponse.quote(port)).append(':')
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
        val ports: List<String>,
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

        val portsRaw = fields.texts("ports")
            ?: throw IllegalArgumentException("缺少 ports：本接口必须显式给出要触发的口（不会默认全量触发 272 口）")
        val ports = portsRaw.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (ports.isEmpty()) throw IllegalArgumentException("ports 不得为空：本接口不会默认全量触发")
        if (ports.size > MAX_PORTS) throw IllegalArgumentException("ports 过多（上限 $MAX_PORTS 个）")
        ports.forEach { p ->
            if (!PORT_NAME.matches(p)) {
                throw IllegalArgumentException(
                    "端口名不合法：'$p'（允许字母/数字开头，后接字母、数字、点、下划线、连字符，最长 64）",
                )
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
        if (dirs.single() !in setOf("in", "out")) throw IllegalArgumentException("dirs 只接受 in / out（收到 '${dirs.single()}'）")

        return Request(id = id, ports = ports, dirs = dirs)
    }

    /** 解析出来的方向（`in`/`out` → 模型枚举）。 */
    internal fun directionOf(dirs: List<String>): SentryDirection = when (dirs.single()) {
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
        internal class Values(private val map: Map<String, Any>) {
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
                val value: Any = if (p.peek() == '[') {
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

        private class Parser(private val s: String) {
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
                                    val code = hex.toIntOrNull(16)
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

    /**
     * 单会话工厂：**一次请求只允许建一条会话**。
     *
     * ⚠️ 存在的理由就是那条真机铁律：若仲裁器在序列中途决定重连（空闲/失败），
     *    edit 与 commit 就会落在两条会话上 —— 两者都回 `<ok/>` 而配置**静默不生效**。
     *    故这里第 2 次 [open] 直接失败（把"需要重连"变成一个响亮的错误），
     *    而不是悄悄给出一条新连接。
     */
    private class SingleSessionFactory(
        private val profile: DeviceProfile,
        private val credential: DeviceCredential,
        private val hostKey: HostKeyPolicy,
        private val clock: Clock,
        private val transportFactory: (DeviceProfile, DeviceCredential, HostKeyPolicy) -> NetconfTransport,
    ) : SessionFactory {
        private var opened = false

        override suspend fun open(device: DeviceRef): NetconfSession {
            check(!opened) {
                "本次哨兵启动只允许一条会话：序列中途换会话会让 edit 与 commit 分家" +
                    "（设备对两条 RPC 都回 <ok/>，但配置静默不生效——真机 2026-10-22 实测）"
            }
            opened = true
            return TransportNetconfSession(device, transportFactory(profile, credential, hostKey), clock)
        }
    }
}
