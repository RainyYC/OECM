/*
 * OECM — app
 * 交换机端口负载后端服务：只读 SSH CLI 采集 / 有界并发 / 单设备互斥 / 状态与缓存
 *
 * ============================================================================
 * 【取数与安全边界】
 *   · 只读取拓扑里声明的全部 Leaf/Spine；Server/OXC 仅作连线对端，不被采集；
 *   · 设备绑定沿用既有 DeviceRegistry 闸门（管理 IP 精确唯一匹配、host-key 信任锚、
 *     凭据引用）；任何绑定/认证/信任失败都不建立连接，只记录稳定错误码；
 *   · 凭据仅在建立 CLI 会话时从后端凭据库取出，用完即擦；不写日志、不进响应、不进文件名；
 *   · 只读业务命令固定为 brief 表与 flow-stat 配置查询（见 southbound SwitchCliCommands 白名单），
 *     不可传入任意命令；关闭分页由 CLI 会话初始化内部完成，不暴露为业务命令；
 *   · 设备之间最多 maxConcurrentReads 台并发；同一设备任何时刻最多一个在途会话；
 *   · 失败保留上次成功快照并标 STALE；超过保留期标 UNAVAILABLE，不把旧值/失败伪装成 0。
 *
 * 【轮询可配置】
 *   构造参数缺省与部署环境变量（见 companion ENV_*）均可配置：
 *   轮询间隔、新鲜阈值、旧值保留期、单次读取超时、最大并发设备数。
 *   采样窗口来自设备输出，与轮询间隔分开表达（API 同时返回 pollIntervalSec 与 windowSec）。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.device.ConnectDecision
import com.oecm.host.device.CredentialRef
import com.oecm.host.device.DeviceRegistry
import com.oecm.host.device.RefusalReason
import com.oecm.host.security.Log
import com.oecm.host.security.Logs
import com.oecm.southbound.transport.cli.CliCommandOutput
import com.oecm.southbound.transport.cli.SshCliConfig
import com.oecm.southbound.transport.cli.SshSwitchCliSessionFactory
import com.oecm.southbound.transport.cli.SwitchCliCommands
import com.oecm.southbound.transport.cli.SwitchCliSessionFactory
import com.oecm.southbound.transport.netconf.NetconfAuthException
import com.oecm.southbound.transport.netconf.NetconfHostKeyException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.time.Clock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal data class SwitchLoadConfig(
    val pollIntervalMs: Long,
    val freshnessMs: Long,
    val staleRetentionMs: Long,
    val readTimeoutMs: Long,
    val maxConcurrentReads: Int,
)

internal class SwitchPortLoadService(
    /** 当前拓扑快照（与 OXC 组网视图共用同一版本）。 */
    private val topologyProvider: () -> NormalizedTopology?,
    private val catalog: () -> DeviceCatalog,
    private val env: Map<String, String> = emptyMap(),
    private val clock: Clock,
    private val sessionFactory: SwitchCliSessionFactory = SshSwitchCliSessionFactory(),
    parentScope: CoroutineScope,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val freshnessMs: Long = DEFAULT_FRESHNESS_MS,
    private val staleRetentionMs: Long = DEFAULT_STALE_RETENTION_MS,
    private val readTimeoutMs: Long = DEFAULT_READ_TIMEOUT_MS,
    private val maxConcurrentReads: Int = DEFAULT_MAX_CONCURRENT_READS,
    private val autoSchedule: Boolean = true,
) : AutoCloseable {
    private val log: Log = Logs.logger("app.switch-port-load")
    private val stateLock = Any()
    private val serviceJob: Job = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope: CoroutineScope = CoroutineScope(parentScope.coroutineContext + serviceJob)
    private val readPermits: Semaphore = Semaphore(maxConcurrentReads.coerceAtLeast(1))
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val attemptCounter = AtomicLong(0)
    private val slots = HashMap<String, DeviceSlot>()

    @Volatile
    private var current: ServiceState? = null

    private class DeviceSlot {
        var active: ActiveRead? = null
    }

    private class ActiveRead(
        val revision: Long,
        val attemptId: Long,
    )

    private class SwitchRuntime(
        val sw: TopologySwitch,
        val ports: List<TopologySwitchPort>,
        var lastSuccess: SwitchLoadSuccess? = null,
        var lastErrorCode: String? = null,
        var lastErrorBindingInvalid: Boolean = false,
        var attemptSeq: Int = 0,
        var lastAttemptSucceeded: Boolean? = null,
    )

    private class ServiceState(
        val topology: NormalizedTopology,
        val index: TopologyIndex,
        val devices: LinkedHashMap<String, SwitchRuntime>,
        var snapshotSeq: Long,
    )

    // ========================================================================
    // 生命周期
    // ========================================================================

    fun start() {
        if (!started.compareAndSet(false, true)) return
        triggerRound()
        if (autoSchedule) {
            scope.launch {
                while (isActive && !closed.get()) {
                    delay(pollIntervalMs)
                    if (closed.get()) break
                    runCatching { triggerRound() }
                        .onFailure { log.warn("交换机端口负载轮询调度失败（不中断后续周期）：${it::class.simpleName}") }
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        serviceJob.cancel()
    }

    /** 拓扑切换后由拓扑服务调用：立即按新版本发起首轮采集。 */
    fun onTopologyChanged(topology: NormalizedTopology) {
        if (closed.get()) return
        synchronized(stateLock) {
            val st = syncTopologyLocked(topology) ?: return
            launchRoundLocked(st)
        }
    }

    /** 手动触发一轮只读采集（不要求等待完成）。 */
    fun triggerRefresh(): Boolean {
        if (closed.get()) return false
        synchronized(stateLock) {
            val st = syncTopologyLocked() ?: return false
            launchRoundLocked(st)
            return st.devices.isNotEmpty()
        }
    }

    private fun triggerRound() {
        synchronized(stateLock) {
            val st = syncTopologyLocked() ?: return
            launchRoundLocked(st)
        }
    }

    // ========================================================================
    // 拓扑索引同步
    // ========================================================================

    private fun syncTopologyLocked(provided: NormalizedTopology? = null): ServiceState? {
        val topo = provided ?: topologyProvider()
        if (topo == null) {
            current = null
            return null
        }
        val cur = current
        if (cur != null && cur.topology.revision == topo.revision && cur.topology.digest == topo.digest) {
            return cur
        }
        val index = TopologyIndex(topo)
        val devices = LinkedHashMap<String, SwitchRuntime>()
        for (sw in index.switches) {
            devices[sw.nodeId] = SwitchRuntime(sw, index.switchPortsBySwitch[sw.nodeId] ?: emptyList())
        }
        val state = ServiceState(topo, index, devices, (cur?.snapshotSeq ?: 0L) + 1)
        current = state
        return state
    }

    // ========================================================================
    // 调度与单设备读取
    // ========================================================================

    private fun launchRoundLocked(st: ServiceState) {
        for (id in st.devices.keys.toList()) launchDeviceLocked(st, id)
    }

    private fun launchDeviceLocked(
        st: ServiceState,
        switchId: String,
    ) {
        if (closed.get()) return
        if (!st.devices.containsKey(switchId)) return
        val slot = slots.getOrPut(switchId) { DeviceSlot() }
        if (slot.active != null) return
        val revision = st.topology.revision
        val active = ActiveRead(revision, attemptCounter.incrementAndGet())
        slot.active = active
        scope.launch {
            val outcome =
                try {
                    performAttempt(switchId)
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Throwable) {
                    log.warn("交换机端口负载读取任务异常（switch=$switchId revision=$revision）：${e::class.simpleName}")
                    AttemptOutcome.Failure(
                        token = ERROR_TOKEN,
                        code = "cli_unavailable",
                        bindingInvalid = false,
                    )
                }
            finishAttempt(switchId, revision, active, outcome)
        }
    }

    private sealed interface AttemptOutcome {
        val token: String

        data class Success(
            override val token: String,
            val success: SwitchLoadSuccess,
        ) : AttemptOutcome

        data class Failure(
            override val token: String,
            val code: String,
            val bindingInvalid: Boolean,
        ) : AttemptOutcome
    }

    private class Binding(
        val token: String,
        val errorCode: String?,
        val bindingInvalid: Boolean,
        val allowed: ConnectDecision.Allowed?,
    )

    private suspend fun performAttempt(switchId: String): AttemptOutcome {
        val binding =
            try {
                resolveBinding(switchId)
            } catch (e: Throwable) {
                log.warn("交换机端口负载绑定检查失败（switch=$switchId）：${e::class.simpleName}")
                return AttemptOutcome.Failure(ERROR_TOKEN, "cli_unavailable", bindingInvalid = false)
            }
        if (binding.errorCode != null || binding.allowed == null) {
            return AttemptOutcome.Failure(
                token = binding.token,
                code = binding.errorCode ?: "not_managed",
                bindingInvalid = binding.bindingInvalid,
            )
        }
        val allowed = binding.allowed
        val config =
            try {
                val chars = allowed.credential.password.revealForSessionUse()
                val plain =
                    try {
                        String(chars)
                    } finally {
                        chars.fill('\u0000')
                    }
                SshCliConfig(
                    host = allowed.profile.host,
                    port = SshCliConfig.DEFAULT_SSH_PORT,
                    username = allowed.credential.username,
                    password = plain,
                    connectTimeoutMillis = minOf(readTimeoutMs, 10_000L),
                    commandTimeoutMillis = readTimeoutMs,
                    hostKeyPolicy = allowed.hostKey,
                )
            } catch (e: Throwable) {
                log.warn("交换机端口负载凭据准备失败（switch=$switchId）：${e::class.simpleName}")
                return AttemptOutcome.Failure(binding.token, "credential_unavailable", bindingInvalid = false)
            }
        return try {
            readPermits.withPermit {
                val parsed =
                    withTimeout(readTimeoutMs) {
                        withContext(Dispatchers.IO) {
                            val session = sessionFactory.open(config)
                            try {
                                val outputs: List<CliCommandOutput> =
                                    session.runCommands(
                                        listOf(
                                            SwitchCliCommands.DISPLAY_INTERFACE_BRIEF,
                                            SwitchCliCommands.DISPLAY_FLOW_STAT_CONFIG,
                                        ),
                                    )
                                SwitchPortCliParser.parse(outputs)
                            } finally {
                                runCatching { session.close() }
                            }
                        }
                    }
                AttemptOutcome.Success(
                    binding.token,
                    SwitchLoadSuccess(takenAt = clock.instant(), parsed = parsed),
                )
            }
        } catch (_: TimeoutCancellationException) {
            AttemptOutcome.Failure(binding.token, "timeout", bindingInvalid = false)
        } catch (e: CancellationException) {
            throw e
        } catch (_: NetconfHostKeyException) {
            AttemptOutcome.Failure(binding.token, "trust_not_confirmed", bindingInvalid = false)
        } catch (_: NetconfAuthException) {
            AttemptOutcome.Failure(binding.token, "credential_unavailable", bindingInvalid = false)
        } catch (_: SwitchCliParseException) {
            AttemptOutcome.Failure(binding.token, "parse_failed", bindingInvalid = false)
        } catch (e: Throwable) {
            log.warn("交换机端口负载采集失败（switch=$switchId）：${e::class.simpleName}")
            AttemptOutcome.Failure(binding.token, "cli_unavailable", bindingInvalid = false)
        }
    }

    private fun finishAttempt(
        switchId: String,
        revision: Long,
        active: ActiveRead,
        outcome: AttemptOutcome,
    ) {
        var scheduleCurrent = false
        synchronized(stateLock) {
            val slot = slots[switchId]
            if (slot?.active === active) slot?.active = null
            val st = current
            if (st != null && st.topology.revision == revision) {
                val rt = st.devices[switchId]
                if (rt != null) {
                    val currentBinding = runCatching { resolveBinding(switchId) }.getOrNull()
                    val currentToken = currentBinding?.token ?: ERROR_TOKEN
                    if (currentToken == outcome.token) {
                        val bindingError = currentBinding?.errorCode
                        if (bindingError != null) {
                            rt.lastErrorCode = bindingError
                            rt.lastErrorBindingInvalid = true
                            rt.lastAttemptSucceeded = false
                        } else {
                            when (outcome) {
                                is AttemptOutcome.Success -> {
                                    rt.lastSuccess = outcome.success
                                    rt.lastErrorCode = null
                                    rt.lastErrorBindingInvalid = false
                                    rt.lastAttemptSucceeded = true
                                }
                                is AttemptOutcome.Failure -> {
                                    rt.lastErrorCode = outcome.code
                                    rt.lastErrorBindingInvalid = outcome.bindingInvalid
                                    rt.lastAttemptSucceeded = false
                                }
                            }
                        }
                        rt.attemptSeq++
                        st.snapshotSeq++
                    } else {
                        scheduleCurrent = true
                    }
                }
            } else if (st != null && st.devices.containsKey(switchId)) {
                // 旧 revision 晚到结果丢弃；释放旧请求后为新版本补发读取。
                scheduleCurrent = true
            }
            if (scheduleCurrent) {
                val cur = current
                if (cur != null && cur.devices.containsKey(switchId)) launchDeviceLocked(cur, switchId)
            }
        }
    }

    // ========================================================================
    // 只读缓存视图
    // ========================================================================

    /** GET 缓存视图 JSON；只读缓存，不触发设备采集。 */
    fun viewJson(): String {
        synchronized(stateLock) {
            val st = syncTopologyLocked() ?: return """{"state":"NOT_IMPORTED","revision":0}"""
            val now = clock.instant()
            val inputs = LinkedHashMap<String, SwitchViewInput>(st.devices.size)
            for ((id, rt) in st.devices) {
                inputs[id] =
                    SwitchViewInput(
                        lastSuccess = rt.lastSuccess,
                        lastErrorCode = rt.lastErrorCode,
                        bindingInvalid = rt.lastErrorBindingInvalid,
                        refreshing = slots[id]?.active != null,
                    )
            }
            val view =
                SwitchPortLoadViewBuilder.build(
                    topology = st.topology,
                    index = st.index,
                    inputs = inputs,
                    now = now,
                    snapshotSeq = st.snapshotSeq,
                    pollIntervalMs = pollIntervalMs,
                    freshnessMs = freshnessMs,
                    staleRetentionMs = staleRetentionMs,
                )
            return SwitchPortLoadViewBuilder.render(view)
        }
    }

    // ========================================================================
    // 设备绑定（与 OXC 组网视图同一准入门槛）
    // ========================================================================

    private fun resolveBinding(switchId: String): Binding {
        val profiles = catalog().profiles()
        val matches = profiles.filter { it.host == switchId }
        if (matches.isEmpty()) {
            return Binding("none|$switchId", "not_managed", bindingInvalid = true, allowed = null)
        }
        if (matches.size > 1) {
            val token = "multi|" + matches.map { it.id }.sorted().joinToString(",")
            return Binding(token, "binding_not_unique", bindingInvalid = true, allowed = null)
        }
        val p = matches.single()
        val rec = catalog().dynamicOf(p.id)
        val token =
            buildString {
                append(p.id)
                    .append('|')
                    .append(p.host)
                    .append('|')
                    .append(p.port)
                append('|').append(credentialToken(p.credential))
                append('|').append(rec?.fingerprint ?: "")
                append('|').append(rec?.createdAt?.toString() ?: "")
            }
        return when (val decision = DeviceRegistry.of(profiles).decide(p.id) { env[it] }) {
            is ConnectDecision.Refused -> {
                val code =
                    when (decision.reason) {
                        RefusalReason.HOST_KEY_UNCONFIGURED -> "trust_not_confirmed"
                        RefusalReason.CREDENTIAL_UNAVAILABLE -> "credential_unavailable"
                        RefusalReason.UNKNOWN_DEVICE -> "not_managed"
                    }
                Binding(token, code, bindingInvalid = true, allowed = null)
            }
            is ConnectDecision.Allowed -> Binding(token, null, bindingInvalid = false, allowed = decision)
        }
    }

    private fun credentialToken(ref: CredentialRef): String =
        when (ref) {
            is CredentialRef.Store -> "store:${ref.storeKey}"
            is CredentialRef.Env -> "env:${ref.host}"
        }

    companion object {
        const val DEFAULT_POLL_INTERVAL_MS: Long = 10_000
        const val DEFAULT_FRESHNESS_MS: Long = 20_000
        const val DEFAULT_STALE_RETENTION_MS: Long = 60_000
        const val DEFAULT_READ_TIMEOUT_MS: Long = 30_000
        const val DEFAULT_MAX_CONCURRENT_READS: Int = 4

        const val ENV_POLL_INTERVAL_MS: String = "OECM_SWITCH_LOAD_POLL_INTERVAL_MS"
        const val ENV_FRESHNESS_MS: String = "OECM_SWITCH_LOAD_FRESHNESS_MS"
        const val ENV_STALE_RETENTION_MS: String = "OECM_SWITCH_LOAD_STALE_RETENTION_MS"
        const val ENV_READ_TIMEOUT_MS: String = "OECM_SWITCH_LOAD_READ_TIMEOUT_MS"
        const val ENV_MAX_CONCURRENT: String = "OECM_SWITCH_LOAD_MAX_CONCURRENT"

        private const val ERROR_TOKEN: String = "<error>"

        /** 从部署环境读取轮询/状态阈值；缺失或非正数使用默认值。 */
        fun configFromEnv(env: Map<String, String>): SwitchLoadConfig =
            SwitchLoadConfig(
                pollIntervalMs = positiveLong(env[ENV_POLL_INTERVAL_MS], DEFAULT_POLL_INTERVAL_MS),
                freshnessMs = positiveLong(env[ENV_FRESHNESS_MS], DEFAULT_FRESHNESS_MS),
                staleRetentionMs = positiveLong(env[ENV_STALE_RETENTION_MS], DEFAULT_STALE_RETENTION_MS),
                readTimeoutMs = positiveLong(env[ENV_READ_TIMEOUT_MS], DEFAULT_READ_TIMEOUT_MS),
                maxConcurrentReads =
                    positiveLong(env[ENV_MAX_CONCURRENT], DEFAULT_MAX_CONCURRENT_READS.toLong())
                        .coerceAtMost(64L)
                        .toInt(),
            )

        private fun positiveLong(
            raw: String?,
            default: Long,
        ): Long = raw?.trim()?.toLongOrNull()?.takeIf { it > 0 } ?: default
    }
}
