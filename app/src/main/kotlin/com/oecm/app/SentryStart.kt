/*
 * OECM — app
 * 「启动哨兵光」的**核心流程**（不是 HTTP 层）：一次带确认的写 + 同会话轮询
 *
 * ============================================================================
 * 【为什么要从路由里抽出来】
 *
 *   同一个动作有两个调用方，而它们对"失败"的处置**不同**：
 *     · `POST /api/devices/sentry/start`（人点的按钮）：失败要变成 HTTP 错误码（409/502）；
 *     · 巡检前置（`InspectionSentry`，产品决定"触发巡检就先打一遍哨兵光"）：
 *       哨兵失败**不得让整轮巡检失败**，只能记一条跳过/失败然后继续取快照。
 *   若两边各写一份流程，分叉是迟早的（而分叉的症状是"按钮能用、巡检前置不能用"）。
 *   ⇒ 传输层的动作只在这里做一次，两边各写自己的**映射**。
 *
 * ============================================================================
 * 【真机铁律：edit 与 commit 必须在**同一条会话**（否则静默不生效）】
 *
 *   R2 实测：会话 A 里 edit、会话 B 里 commit ⇒ 两条 RPC **都回 `<ok/>`**，running 一点没变。
 *   故整条流程走 [SessionArbiter.rpcSequence]（它保证同一会话、逐条核对 sessionId），
 *   并且 [SingleSessionFactory] **只允许建一条会话**（第 2 次 open 直接失败）——
 *   序列中途重连会让 edit 与 commit 分家，而分叉的样子是"看起来成功了"。
 *
 * ============================================================================
 * 【顺序与"必须显式确认"】
 *
 *   edit(candidate) → confirmed-commit → 同会话轮询 `<get>`（≤10s / 300ms）→ 同会话空 `<commit/>`。
 *   ⚠️ 最后那个空 commit **不能省**：R2 实测"断会话不会自动回滚"（≈隐式确认），
 *      也就是说"等它自己回滚"这条退路在真机上是假的。挂着的 pending confirmed
 *      在 confirm-timeout 到期前还会让同一设备的其它写被拒（§4.6-2）。
 *   ⚠️ 轮询失败时也要**尽力补一次确认**：改动可能已经生效，把 pending 留在设备上只会更糟。
 *
 * ============================================================================
 * 【只写 candidate，绝不直写 running】
 *
 *   §9.5 / 用户裁定：生产路径禁止 `writable-running`。`NetconfXml.editConfigCandidate`
 *   没有 target 参数 ⇒ "写 running"在这条路上**无从表达**（不是靠调用方记得别写）。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.security.DeviceCredential
import com.oecm.host.security.Log
import com.oecm.host.security.Logs
import com.oecm.session.NetconfSession
import com.oecm.session.NetconfXml
import com.oecm.session.SessionArbiter
import com.oecm.session.SessionChangedException
import com.oecm.session.SessionConfig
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

internal object SentryStart {

    // ---- 报文里的命名空间（逐层如此；R2 实测，写错就是 unknown-element，见 mock 需求 A16）----

    /** `components`（openconfig platform）。 */
    const val NS_OC_PLATFORM: String = "http://openconfig.net/yang/platform"

    /** `optical-port` / `config`（openconfig transport-line-common）。 */
    const val NS_OC_TRANSPORT_LINE: String = "http://openconfig.net/yang/transport-line-common"

    /** `sentry-config`（huawei 私有）。 */
    const val NS_HW_DC_OXC_INTERFACE: String = "urn:huawei:params:xml:ns:yang:dc-oxc-interface"

    /** 一次触发的口数上限（= 真机 PORT 组件总数 284；超过它一定是报文写错了）。 */
    const val MAX_PORTS: Int = 284

    /** 轮询预算：设备实测 ~1.2s 落定；给 10s 是给"慢一点的设备/慢速测试模式"留的余量。 */
    /** 轮询预算：3 口实测 ~1.2s 落定；272 口时一次轮询 get 就要 ~4s，故给 60s（真机 2026-10-26 实测）。 */
    val DEFAULT_POLL_TIMEOUT_MS: Long = 60_000

    /** 轮询间隔：真机 TESTING 窗口 ~0.4~1.2s，300ms 足够看到它，又不会把设备打满。 */
    val DEFAULT_POLL_INTERVAL_MS: Long = 300

    /** confirmed-commit 的 confirm-timeout（必须短：pending 期间设备拒绝同一设备的 delete）。 */
    val DEFAULT_CONFIRM_TIMEOUT: Duration = Duration.ofSeconds(60)

    /**
     * 本流程单条 RPC 的超时上限。
     *
     * ⚠️ 会话配置的缺省 `requestTimeout` 是 **30s**（那是给巡检的大报文留的）。
     *    这条流程是**交互式**的：最多 4 步（edit → confirmed-commit → 轮询 → 空 commit），
     *    单条等 30s 的话，一个卡住的设备会把请求挂住两分钟、
     *    期间设备上还挂着一个 pending confirmed（更别提运维早已等到超时）。
     *    10s 与整条轮询预算同量级：比它更久的单条等待，不如早点把"结果未知"告诉调用方。
     */
    /**
     * 单条 RPC 上限。
     *
     * ⚠️ 从 10s 提到 60s：真机 272 口 `commit confirmed` 的回复**实测 13.8s**（2026-10-26 .156），
     *    10s 上限必然超时，于是"设备其实成功了、我们却报失败"。
     */
    val MAX_RPC_TIMEOUT: Duration = Duration.ofSeconds(60)

    private val log: Log = Logs.logger("app.sentry-start")

    private val parser = NetconfXmlParserImpl()

    /** 一次流程的结局。**每一种**都要能被调用方映射成一个明确的处置（不是一句话）。 */
    internal sealed interface Outcome {

        /** 写下去了（终态可能是 NORMAL/FAILED/FAULT/OXC_EXIST/UNKNOWN，也可能没落定）。 */
        data class Settled(
            val sessionId: String,
            /** 是否已在同一会话发出确认 commit。 */
            val confirmed: Boolean,
            val seenTesting: Boolean,
            val timedOut: Boolean,
            val polls: Int,
            val statesByPort: Map<String, String>,
            val elapsedMs: Long,
        ) : Outcome

        /** 设备回 `in-use`（app-tag 6890829）：上一轮检测还在跑。**不是故障**。 */
        data class InUse(
            val errorTag: String,
            val errorAppTag: String?,
            val deviceMessage: String,
        ) : Outcome

        /** 设备明确拒绝了这次写（非 in-use）。 */
        data class Rejected(
            val errorTag: String,
            val errorAppTag: String?,
            val deviceMessage: String,
        ) : Outcome

        /** 会话在确认之前被更换/消失 ⇒ **确认没发出**（改动可能已生效）。 */
        data class SessionChanged(
            val expectedSessionId: String,
            val actualSessionId: String,
            val detail: String,
        ) : Outcome

        /** 等设备回复超时 ⇒ **这次写的结果未知**（设备可能已经执行了）。 */
        data class TimedOut(val message: String) : Outcome

        /** 其它失败（连接/解析等）。 */
        data class Failed(val reason: String, val message: String?) : Outcome
    }

    /**
     * 对若干口下发 `sentry-state=START`，等它们离开 `TESTING`，并显式确认。
     *
     * @param ports 要触发的口（调用方负责给出**确实带 sentry-config 的**口；本函数不猜）
     * @param dir 方向（`out` 是 R2 实测过的；`in` 机制同、未单独实测）
     * @param sessionConfig 会话配置（单条 RPC 超时会被压到 [MAX_RPC_TIMEOUT]）
     * @return 结局；**不抛异常**（除编程错误外），失败也是结局的一种——两个调用方的处置不同。
     */
    internal fun start(
        deviceRef: DeviceRef,
        profile: com.oecm.host.device.DeviceProfile,
        credential: DeviceCredential,
        hostKey: HostKeyPolicy,
        ports: List<String>,
        dir: SentryDirection,
        sessionConfig: SessionConfig,
        clock: Clock,
        transportFactory: (com.oecm.host.device.DeviceProfile, DeviceCredential, HostKeyPolicy) -> NetconfTransport,
        pollTimeoutMs: Long = DEFAULT_POLL_TIMEOUT_MS,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        confirmTimeout: Duration = DEFAULT_CONFIRM_TIMEOUT,
    ): Outcome {
        require(ports.isNotEmpty()) { "sentry 触发的口不得为空：空报文会让设备回一个语法错误的 edit" }
        require(ports.size <= MAX_PORTS) { "一次触发最多 $MAX_PORTS 个口（收到 ${ports.size}）" }

        val startedNanos = System.nanoTime()
        val capped = if (sessionConfig.requestTimeout > MAX_RPC_TIMEOUT) {
            sessionConfig.copy(requestTimeout = MAX_RPC_TIMEOUT)
        } else {
            sessionConfig
        }
        val arbiter = SessionArbiter(
            factory = SingleSessionFactory(profile, credential, hostKey, clock, transportFactory),
            config = capped,
            clock = clock,
        )
        try {
            // ① 同一会话里：edit → confirmed-commit
            val opened = runBlocking {
                arbiter.rpcSequence(
                    deviceRef,
                    listOf(
                        NetconfXml.editConfigCandidate(renderPayload(ports, dir)),
                        NetconfXml.confirmedCommit(confirmTimeout),
                    ),
                )
            }
            val sessionId = opened.first().call.sessionId

            // ② 同一会话里轮询（设备实测 ~0.4s 可读到 TESTING，~1.2s 落定）
            val polled = try {
                pollUntilSettled(arbiter, deviceRef, ports, dir, pollTimeoutMs, pollIntervalMs)
            } catch (e: NetconfRpcErrorException) {
                // 轮询被设备拒绝：先补一次确认（把 pending 收掉），再按设备错误分流。
                runCatching { confirmOnSameSession(arbiter, deviceRef, sessionId) }
                return deviceError(e)
            } catch (e: Throwable) {
                // ⚠️ 轮询失败 ≠ 改动没生效。且设备上此刻可能挂着 pending confirmed
                //    （R2：断会话不回滚；而活着但没确认的 pending 会在 confirm-timeout 后回滚）。
                //    故先**尽力补一次确认**，再把失败如实报出（别把它吞成"成功"）。
                val confirmFailure = runCatching { confirmOnSameSession(arbiter, deviceRef, sessionId) }
                    .exceptionOrNull()
                log.warn("哨兵启动后轮询失败（device=${deviceRef.opaqueId}）：${e::class.simpleName}: ${e.message}", e)
                if (confirmFailure is SessionChangedException) {
                    // 会话已经不在了 ⇒ 这是对调用方**最要紧**的那条事实（确认没发出、改动可能已生效）。
                    return confirmFailure.toOutcome()
                }
                confirmFailure?.let {
                    log.warn("轮询失败后补发确认也失败（device=${deviceRef.opaqueId}）：${it.message}", it)
                }
                return when (e) {
                    is NetconfTimeoutException -> Outcome.TimedOut(e.message ?: "等待设备回复超时")
                    is SessionChangedException -> e.toOutcome()
                    else -> Outcome.Failed(e::class.simpleName ?: "Throwable", e.message)
                }
            }

            // ③ 显式确认：**不依赖设备自动回滚**（R2 实测：断会话不回滚 = 隐式确认）
            val confirmed = try {
                confirmOnSameSession(arbiter, deviceRef, sessionId)
            } catch (e: SessionChangedException) {
                return e.toOutcome()
            } catch (e: NetconfRpcErrorException) {
                return deviceError(e)
            } catch (e: NetconfTimeoutException) {
                return Outcome.TimedOut(e.message ?: "等待确认 commit 回复超时")
            } catch (e: Throwable) {
                return Outcome.Failed(e::class.simpleName ?: "Throwable", e.message)
            }

            return Outcome.Settled(
                sessionId = sessionId,
                confirmed = confirmed,
                seenTesting = polled.seenTesting,
                timedOut = polled.timedOut,
                polls = polled.polls,
                statesByPort = polled.statesByPort,
                elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000,
            )
        } catch (e: NetconfRpcErrorException) {
            // edit / confirmed-commit 被设备拒绝（in-use 最常出现在这一步）
            return deviceError(e)
        } catch (e: SessionChangedException) {
            return e.toOutcome()
        } catch (e: NetconfTimeoutException) {
            return Outcome.TimedOut(e.message ?: "等待设备回复超时")
        } catch (e: Throwable) {
            return Outcome.Failed(e::class.simpleName ?: "Throwable", e.message)
        } finally {
            // ⚠️ 会话必须关：这是一次短会话（不放进运行期会话池）。
            runCatching { runBlocking { arbiter.closeAll() } }
            arbiter.close()
        }
    }

    // ========================================================================
    // 设备错误 → 结局
    // ========================================================================

    private fun deviceError(e: NetconfRpcErrorException): Outcome {
        val inUse = e.errors.any { it.errorTag?.equals("in-use", ignoreCase = true) == true }
        val appTag = Regex("""<error-app-tag>([^<]*)</error-app-tag>""")
            .find(e.replyXml)?.groupValues?.get(1)
        val tags = e.errors.filterNot { it.isWarning }.mapNotNull { it.errorTag }.distinct().joinToString(",")
        val message = e.errors.filterNot { it.isWarning }
            .mapNotNull { it.message }.distinct().joinToString("；")
        return if (inUse) {
            Outcome.InUse(tags.ifEmpty { "in-use" }, appTag, message)
        } else {
            Outcome.Rejected(tags.ifEmpty { "(未给出)" }, appTag, message)
        }
    }

    private fun SessionChangedException.toOutcome(): Outcome.SessionChanged = Outcome.SessionChanged(
        expectedSessionId = expectedSessionId,
        actualSessionId = actualSessionId,
        detail = detail,
    )

    // ========================================================================
    // 轮询 / 确认
    // ========================================================================

    /** 轮询结果。 */
    internal data class Polled(
        /** 每口最后一个观察到的状态（模型词汇；取不到时为 UNKNOWN）。 */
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
        val filter = renderPollFilter()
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

    // ========================================================================
    // 报文 / 过滤器 / 终态（纯函数，便于单测）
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
     * ⚠️ 一个口一个 `<component>`；多个口 = 多个 `<component>`（R2 实测一个 edit 里多点可行）。
     * ⚠️ 端口名由调用方校验过字符集（HTTP 路由在 [SentryStartRoutes.parseRequest] 里做；
     *    巡检前置用的名字来自**设备自己返回的快照**，不可能含 XML 元字符）。
     */
    fun renderPayload(ports: List<String>, dir: SentryDirection): String = buildString {
        append("<components xmlns=\"").append(NS_OC_PLATFORM).append("\">")
        for (port in ports) {
            append("<component><name>").append(port).append("</name>")
            append("<optical-port xmlns=\"").append(NS_OC_TRANSPORT_LINE).append("\"><config>")
            append("<sentry-config xmlns=\"").append(NS_HW_DC_OXC_INTERFACE).append("\">")
            append("<dir>").append(dir.name.lowercase()).append("</dir>")
            append("<sentry-state>").append(SentryState.START.name).append("</sentry-state>")
            append("</sentry-config></config></optical-port></component>")
        }
        append("</components>")
    }

    /**
     * 轮询用的 subtree 过滤器（只带 list key）。
     *
     * ⚠️ 只用 `<name>` 作为内容匹配：真机对**叶子值过滤**的支持未确认（§1.4-2），
     *    故回复可能是整棵 `components`。调用方按名字从回复里取自己关心的口
     *    （[pollUntilSettled] 就是这么做的），不假设回复只含过滤项。
     * ⚠️ 规格 §4.8 禁止"逐口 RPC"：多个口在**一个**过滤器里（`<component>` 重复），
     *    一次 get 读全部，不是每口一次。
     */
    /**
     * 轮询用的 subtree 过滤器：**不带口名单**，只选 `components` 整棵子树。
     *
     * ⚠️⚠️ 真机实测（2026-10-26 .156，272 口）决定了这个形态：
     *   · `<components><component><name>X</name>…×272`（按名单过滤）→ 设备求值 **~56s**；
     *   · `<components/>`（整棵子树，不带名字）→ **~4s**（677KB）。
     * 名字过滤让 272 口设备的轮询远超 RPC 超时；而"按名字只取关心的口"本来就是客户端的事
     * （[pollUntilSettled] 一直是这么从回复里取的），设备侧按名单过滤毫无收益。
     */
    fun renderPollFilter(): String = "<components xmlns=\"$NS_OC_PLATFORM\"/>"

    /**
     * 汇总终态。
     *
     * ⚠️ 多口时：**所有口一致**才给那个状态；不一致给 `UNKNOWN`
     *    （它是"没有单一终态"的如实表达，逐口真值在 `statesByPort` 里）。
     *    超时未落定同样是 `UNKNOWN`（此时看到的还是 TESTING——用 `timedOut` 区分）。
     */
    fun terminalStateOf(ports: List<String>, statesByPort: Map<String, String>, timedOut: Boolean): String {
        if (timedOut) return SentryState.UNKNOWN.name
        val states = ports.mapNotNull { statesByPort[it] }.distinct()
        return states.singleOrNull() ?: SentryState.UNKNOWN.name
    }

    /**
     * 单会话工厂：**一次流程只允许建一条会话**。
     *
     * ⚠️ 存在的理由就是那条真机铁律：若仲裁器在序列中途决定重连（空闲/失败），
     *    edit 与 commit 就会落在两条会话上 —— 两者都回 `<ok/>` 而配置**静默不生效**。
     *    故这里第 2 次 [open] 直接失败（把"需要重连"变成一个响亮的错误），
     *    而不是悄悄给出一条新连接。
     */
    private class SingleSessionFactory(
        private val profile: com.oecm.host.device.DeviceProfile,
        private val credential: DeviceCredential,
        private val hostKey: HostKeyPolicy,
        private val clock: Clock,
        private val transportFactory: (com.oecm.host.device.DeviceProfile, DeviceCredential, HostKeyPolicy) -> NetconfTransport,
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
