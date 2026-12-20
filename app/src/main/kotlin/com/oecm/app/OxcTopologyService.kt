/*
 * OECM — app
 * OXC 组网交叉视图的后端服务：拓扑持久化 / 10 秒只读调度 / 状态机 / 视图缓存
 *
 * ============================================================================
 * 【取数只走既有只读链路】
 *
 *   每台有映射的 OXC 独立读取：
 *     设备表按管理 IP 精确绑定（唯一）→ DeviceRegistry.decide 准入闸（信任锚/凭据）
 *     → 与现有单设备交叉查询同一个建传输入口 → NetconfSnapshotLoader.loadCrossLinks
 *     （一次 NETCONF get，命名空间 urn:huawei:params:xml:ns:yang:oxc-cross）
 *
 *   不调用整轮巡检、不触发哨兵、不写设备；只读失败不降级成空表。
 *   每次任务携带 (revision, 绑定标识, attemptSeq)。写回前在锁内重查当前 revision 与
 *   当前绑定标识：旧版本/旧绑定的晚到结果一律丢弃；旧请求释放后才为新版本发新读。
 *
 *   状态命名与阈值（建议默认值）：首读未完成 PENDING；成功且 20 秒内 FRESH；
 *   失败但保留 60 秒内上次成功读数（或成功读数超过 20 秒）STALE；
 *   从未成功且失败/距成功 60 秒/绑定或授权失效 UNAVAILABLE；无有效映射 NOT_APPLICABLE。
 *
 *   ⚠️ 未实现：与巡检/写操作/现有单设备交叉 GET 的全仓共享互斥（当前只保证本服务内
 *   每设备单飞与最多 maxConcurrentReads 台并发）。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.engine.CrossLinksReading
import com.oecm.engine.CrossLinksUnavailableException
import com.oecm.engine.NetconfSnapshotLoader
import com.oecm.host.device.ConnectDecision
import com.oecm.host.device.CredentialRef
import com.oecm.host.device.DeviceProfile
import com.oecm.host.device.DeviceRegistry
import com.oecm.host.device.RefusalReason
import com.oecm.host.security.DeviceCredential
import com.oecm.host.security.Log
import com.oecm.host.security.Logs
import com.oecm.host.store.NetworkAttachmentRow
import com.oecm.host.store.NetworkOxcRow
import com.oecm.host.store.NetworkTopologyLinkRow
import com.oecm.host.store.NetworkTopologyMetaRow
import com.oecm.host.store.NetworkTopologyNodeRow
import com.oecm.host.store.SqliteStore
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.transport.NetconfTransport
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** 导入响应 summary 之外的绑定提示（不阻断拓扑保存）。 */
internal data class ImportWarning(
    val oxcIp: String,
    val code: String,
)

internal sealed interface TopologyImportOutcome {
    data class Success(
        val requestId: String,
        val revision: Long,
        val changed: Boolean,
        val summary: ImportSummary,
        val warnings: List<ImportWarning>,
    ) : TopologyImportOutcome

    data class Failure(
        val status: Int,
        val code: String,
        val message: String,
        val path: String? = null,
        val requestId: String? = null,
        val revision: Long? = null,
    ) : TopologyImportOutcome
}

internal data class RefreshAccepted(
    val status: Int,
    val revision: Long,
    val refreshId: String,
    val accepted: Boolean,
    val coalesced: Boolean,
)

internal sealed interface RefreshOutcome {
    data class Accepted(
        val value: RefreshAccepted,
    ) : RefreshOutcome

    data object NotImported : RefreshOutcome
}

internal class OxcTopologyService(
    private val store: SqliteStore,
    private val catalog: () -> DeviceCatalog,
    private val env: Map<String, String>,
    private val clock: Clock,
    private val transportFactory: (DeviceProfile, DeviceCredential, HostKeyPolicy) -> NetconfTransport =
        { profile, credential, policy -> CheckRunCommand.buildTransport(profile, credential, policy) },
    parentScope: CoroutineScope,
    private val refreshIntervalMs: Long = DEFAULT_REFRESH_INTERVAL_MS,
    private val freshnessMs: Long = DEFAULT_FRESHNESS_MS,
    private val staleRetentionMs: Long = DEFAULT_STALE_RETENTION_MS,
    private val readTimeoutMs: Long = DEFAULT_READ_TIMEOUT_MS,
    private val maxConcurrentReads: Int = DEFAULT_MAX_CONCURRENT_READS,
    private val autoSchedule: Boolean = true,
) : AutoCloseable {
    private val log: Log = Logs.logger("app.oxc-topology")
    private val stateLock = Any()
    private val importLock = Any()
    private val serviceJob: Job = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope: CoroutineScope = CoroutineScope(parentScope.coroutineContext + serviceJob)
    private val readPermits: Semaphore = Semaphore(maxConcurrentReads.coerceAtLeast(1))
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    /** 进程内实例标识：前端用它区分进程重启/重载。 */
    val instanceId: String = "boot-" + UUID.randomUUID()

    private var manualCounter: Long = 0

    private class DeviceRuntime(
        val attachments: List<OxcAttachment>,
        var lastSuccess: LinksSuccess? = null,
        var lastErrorCode: String? = null,
        var lastErrorBindingInvalid: Boolean = false,
        var attemptSeq: Int = 0,
        var lastAttemptSucceeded: Boolean? = null,
        var lastPublishedStatus: DeviceStatus = DeviceStatus.PENDING,
    )

    private class ManualRoundState(
        val id: String,
        val revision: Long,
        val targetAttempts: Map<String, Int>,
        var status: String = "RUNNING",
        var finishedAt: Instant? = null,
    )

    private class ServiceState(
        val topology: NormalizedTopology,
        val index: TopologyIndex,
        val devices: LinkedHashMap<String, DeviceRuntime>,
        var snapshotSeq: Long,
        var manualRound: ManualRoundState? = null,
    )

    private class DeviceSlot {
        var active: ActiveRead? = null
    }

    private class ActiveRead(
        val revision: Long,
        val attemptId: Long,
    )

    private val slots = HashMap<String, DeviceSlot>()

    @Volatile
    private var current: ServiceState? = loadStateFromStore()

    /**
     * 拓扑发布后的通知（供交换机端口负载服务在新版本后立即发起采集）。
     * 不在持锁期间调用，避免与负载服务的锁形成反向嵌套。
     */
    internal var onTopologyInstalled: ((NormalizedTopology) -> Unit)? = null

    /** 当前拓扑只读快照（供端口负载服务按同一个版本取交换机与端口）。 */
    internal fun currentTopologyOrNull(): NormalizedTopology? = current?.topology

    /** 视图响应里附加的端口负载 JSON（由 SwitchPortLoadService 提供；未装配时为 null）。 */
    internal var switchLoadJsonProvider: (() -> String)? = null

    /** 最近一次设备成功/失败读数的尝试序号（测试/诊断用）。 */
    private val attemptCounter =
        java.util.concurrent.atomic
            .AtomicLong(0)

    // ========================================================================
    // 生命周期
    // ========================================================================

    /** 载入已持久化拓扑（构造时已读）并启动首轮读取与 10 秒调度。 */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        synchronized(stateLock) {
            current?.let { launchRoundLocked(it) }
        }
        if (autoSchedule) {
            scope.launch {
                while (isActive && !closed.get()) {
                    delay(refreshIntervalMs)
                    if (closed.get()) break
                    runCatching { triggerAutomaticRound() }
                        .onFailure { log.warn("组网拓扑定时刷新调度失败（不中断后续周期）：${it::class.simpleName}") }
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        serviceJob.cancel()
    }

    // ========================================================================
    // 导入
    // ========================================================================

    fun importJson(
        body: String,
        expectedRevision: Long? = null,
    ): TopologyImportOutcome {
        val parsed =
            when (val r = OxcTopologyImport.parse(body)) {
                is ImportParseResult.Failed -> return TopologyImportOutcome.Failure(
                    status = r.status,
                    code = r.code,
                    message = r.message,
                    path = r.path,
                    requestId = r.requestId,
                )
                is ImportParseResult.Ok -> r.value
            }
        val warnings =
            parsed.oxcs.mapNotNull { oxc ->
                val code = runCatching { resolveBinding(oxc.oxcIp).errorCode }.getOrNull()
                code?.let { ImportWarning(oxc.oxcIp, it) }
            }
        synchronized(importLock) {
            val existing =
                try {
                    store.networkTopology.meta()
                } catch (e: Throwable) {
                    log.error("读取当前组网拓扑元数据失败", e)
                    return TopologyImportOutcome.Failure(
                        500,
                        "persist_failed",
                        "读取当前组网版本失败，未替换",
                        requestId = parsed.requestId,
                    )
                }
            val existingRevision = existing?.revision ?: 0L
            if (expectedRevision != null && expectedRevision != existingRevision) {
                return TopologyImportOutcome.Failure(
                    status = 409,
                    code = "revision_mismatch",
                    message = "If-Match 指定的 revision 已过时（当前 revision=$existingRevision）",
                    requestId = parsed.requestId,
                    revision = existingRevision,
                )
            }
            val digest =
                topologySemanticDigest(
                    parsed.version,
                    parsed.oxcs,
                    parsed.attachments,
                    parsed.nodes,
                    parsed.links,
                )
            val unchanged = existing != null && existing.digest == digest && existing.version == parsed.version
            if (unchanged) {
                runCatching { store.networkTopology.touchRequestId(parsed.requestId) }
                    .onFailure { log.warn("更新最近请求标识失败（拓扑与 revision 未变）：${it::class.simpleName}") }
                log.info(
                    "组网拓扑语义未变：revision=${existing!!.revision} oxc=${parsed.oxcs.size} ports=${parsed.attachments.size}",
                )
                return TopologyImportOutcome.Success(
                    requestId = parsed.requestId,
                    revision = existing!!.revision,
                    changed = false,
                    summary = parsed.summary,
                    warnings = warnings,
                )
            }
            val newRevision = existingRevision + 1
            val nowMs = clock.millis()
            val meta =
                NetworkTopologyMetaRow(
                    revision = newRevision,
                    digest = digest,
                    version = parsed.version,
                    importedAt = nowMs,
                    lastRequestId = parsed.requestId,
                )
            val oxcRows = parsed.oxcs.map { NetworkOxcRow(it.oxcIp, it.portNum) }
            val attRows =
                parsed.attachments.map {
                    NetworkAttachmentRow(
                        oxcIp = it.oxcIp,
                        portNo = it.portNo,
                        switchId = it.switchId,
                        switchPortId = it.switchPortId,
                        switchKind = it.switchKind.name,
                        groupId = it.groupId,
                    )
                }
            val nodeRows =
                parsed.nodes.map {
                    NetworkTopologyNodeRow(it.nodeId, it.role.name, it.groupId)
                }
            val linkRows =
                parsed.links.map {
                    NetworkTopologyLinkRow(it.aNodeId, it.aPortId, it.bNodeId, it.bPortId)
                }
            try {
                store.networkTopology.replace(meta, oxcRows, attRows, nodeRows, linkRows)
            } catch (e: Throwable) {
                log.error("组网拓扑持久化失败（revision 未切换，旧快照保持不变）", e)
                return TopologyImportOutcome.Failure(
                    500,
                    "persist_failed",
                    "组网拓扑持久化失败，未替换当前组网",
                    requestId = parsed.requestId,
                    revision = existingRevision,
                )
            }
            val topology =
                NormalizedTopology(
                    revision = newRevision,
                    version = parsed.version,
                    digest = digest,
                    importedAt = Instant.ofEpochMilli(nowMs),
                    oxcs = parsed.oxcs,
                    attachments = parsed.attachments,
                    nodes = parsed.nodes,
                    links = parsed.links,
                    switches = parsed.switches,
                )
            synchronized(stateLock) {
                installTopologyLocked(topology, bumpSeq = true)
            }
            runCatching { onTopologyInstalled?.invoke(topology) }
                .onFailure { log.warn("通知端口负载服务拓扑变化失败：${it::class.simpleName}") }
            log.info(
                "组网拓扑已替换：revision=$newRevision oxc=${parsed.oxcs.size} " +
                    "ports=${parsed.attachments.size} groups=${parsed.summary.groupCount}",
            )
            return TopologyImportOutcome.Success(
                requestId = parsed.requestId,
                revision = newRevision,
                changed = true,
                summary = parsed.summary,
                warnings = warnings,
            )
        }
    }

    // ========================================================================
    // 手动刷新与视图
    // ========================================================================

    fun requestRefresh(): RefreshOutcome {
        synchronized(stateLock) {
            val st = current ?: return RefreshOutcome.NotImported
            val running =
                st.manualRound?.takeIf {
                    it.status == "RUNNING" && it.revision == st.topology.revision
                }
            if (running != null) {
                return RefreshOutcome.Accepted(
                    RefreshAccepted(202, st.topology.revision, running.id, accepted = true, coalesced = true),
                )
            }
            val id = "r-${++manualCounter}"
            val targets = st.devices.mapValues { (_, rt) -> rt.attemptSeq + 1 }
            val round = ManualRoundState(id, st.topology.revision, targets)
            st.manualRound = round
            for (ip in targets.keys) launchDeviceLocked(st, ip)
            if (targets.isEmpty()) {
                round.status = "DONE"
                round.finishedAt = clock.instant()
                st.snapshotSeq++
            }
            return RefreshOutcome.Accepted(
                RefreshAccepted(202, st.topology.revision, id, accepted = true, coalesced = false),
            )
        }
    }

    /** GET /api/network/topology/view 的完整 JSON（只读缓存；不触发 NETCONF）。 */
    fun viewJson(): String {
        val rendered =
            synchronized(stateLock) {
                val st = current ?: return """{"state":"NOT_IMPORTED","revision":0}"""
                val now = clock.instant()
                var statusChanged = false
                val inputs = LinkedHashMap<String, DeviceViewInput>(st.devices.size)
                for ((ip, rt) in st.devices) {
                    val state =
                        DeviceSnapshotState(
                            attachments = rt.attachments,
                            lastSuccess = rt.lastSuccess,
                            lastErrorCode = rt.lastErrorCode,
                            lastErrorBindingInvalid = rt.lastErrorBindingInvalid,
                        )
                    val status = OxcTopologyStatus.compute(state, now, freshnessMs, staleRetentionMs)
                    if (status != rt.lastPublishedStatus) {
                        rt.lastPublishedStatus = status
                        statusChanged = true
                    }
                    inputs[ip] = DeviceViewInput(state, slots[ip]?.active != null)
                }
                if (statusChanged) st.snapshotSeq++
                val manual = st.manualRound?.let { ManualRefreshView(it.id, it.status, it.finishedAt) }
                val view =
                    OxcTopologyViewBuilder.build(
                        topology = st.topology,
                        inputs = inputs,
                        now = now,
                        instanceId = instanceId,
                        snapshotSeq = st.snapshotSeq,
                        refreshIntervalMs = refreshIntervalMs,
                        freshnessMs = freshnessMs,
                        staleRetentionMs = staleRetentionMs,
                        manualRefresh = manual,
                    )
                OxcTopologyViewBuilder.render(view)
            }
        val loadJson = switchLoadJsonProvider?.invoke() ?: return rendered
        return if (rendered.endsWith("}")) {
            rendered.dropLast(1) + ",\"switchLoad\":" + loadJson + "}"
        } else {
            rendered
        }
    }

    /** 单独读取交换机端口负载缓存（独立批量 API 用；不触发设备采集）。 */
    internal fun switchLoadJson(): String =
        switchLoadJsonProvider?.invoke() ?: """{"state":"NOT_IMPORTED","revision":0}"""

    // ========================================================================
    // 持久化载入/发布
    // ========================================================================

    private fun loadStateFromStore(): ServiceState? {
        val meta = store.networkTopology.meta() ?: return null
        val oxcs =
            store.networkTopology
                .oxcs()
                .map { OxcNode(it.oxcIp, it.portNum) }
                .sortedBy { it.oxcIp }
        val attachments =
            store.networkTopology
                .attachments()
                .map {
                    OxcAttachment(
                        oxcIp = it.oxcIp,
                        portNo = it.portNo,
                        switchId = it.switchId,
                        switchPortId = it.switchPortId,
                        switchKind = runCatching { SwitchKind.valueOf(it.switchKind) }.getOrDefault(SwitchKind.LEAF),
                        groupId = it.groupId,
                    )
                }.sortedWith(compareBy<OxcAttachment> { it.oxcIp }.thenBy { it.portNo })
        val topology =
            NormalizedTopology(
                revision = meta.revision,
                version = meta.version,
                digest = meta.digest,
                importedAt = Instant.ofEpochMilli(meta.importedAt),
                oxcs = oxcs,
                attachments = attachments,
                nodes =
                    store.networkTopology
                        .nodes()
                        .map { row ->
                            val role = runCatching { NodeRole.valueOf(row.role) }.getOrDefault(NodeRole.UNKNOWN)
                            TopologyNode(row.nodeId, role, row.groupId)
                        }.sortedWith(compareBy<TopologyNode> { it.nodeId }),
                links =
                    store.networkTopology
                        .links()
                        .map {
                            TopologyLink(it.aNodeId, it.aPortId, it.bNodeId, it.bPortId)
                        }.map { canonicalLink(it) }
                        .distinct()
                        .sortedWith(
                            compareBy<TopologyLink> { it.aNodeId }
                                .thenBy(UTF8_ORDER) { it.aPortId }
                                .thenBy(UTF8_ORDER) { it.bNodeId }
                                .thenBy(UTF8_ORDER) { it.bPortId },
                        ),
                switches =
                    store.networkTopology
                        .nodes()
                        .mapNotNull { row ->
                            when (row.role) {
                                NodeRole.LEAF.name -> TopologySwitch(row.nodeId, SwitchKind.LEAF, row.groupId ?: "")
                                NodeRole.SPINE.name -> TopologySwitch(row.nodeId, SwitchKind.SPINE, row.groupId ?: "")
                                else -> null
                            }
                        }.sortedWith(compareBy<TopologySwitch> { it.nodeId }),
            )
        return buildState(topology, snapshotSeq = 0)
    }

    private fun buildState(
        topology: NormalizedTopology,
        snapshotSeq: Long,
    ): ServiceState {
        val index = TopologyIndex(topology)
        val devices = LinkedHashMap<String, DeviceRuntime>()
        for ((ip, atts) in index.attachmentsSortedByOxc) {
            devices[ip] = DeviceRuntime(atts)
        }
        return ServiceState(topology, index, devices, snapshotSeq)
    }

    /** 切换拓扑：替换当前只读状态，并立即为新版本有映射的设备发起首轮读取。 */
    private fun installTopologyLocked(
        topology: NormalizedTopology,
        bumpSeq: Boolean,
    ) {
        val seq = (current?.snapshotSeq ?: 0L) + if (bumpSeq) 1 else 0
        val newState = buildState(topology, seq)
        current = newState
        launchRoundLocked(newState)
    }

    // ========================================================================
    // 调度与单设备读取
    // ========================================================================

    private fun triggerAutomaticRound() {
        synchronized(stateLock) {
            val st = current ?: return
            launchRoundLocked(st)
        }
    }

    private fun launchRoundLocked(st: ServiceState) {
        for (ip in st.devices.keys.toList()) launchDeviceLocked(st, ip)
    }

    private fun launchDeviceLocked(
        st: ServiceState,
        oxcIp: String,
    ) {
        if (closed.get()) return
        if (!st.devices.containsKey(oxcIp)) return
        val slot = slots.getOrPut(oxcIp) { DeviceSlot() }
        if (slot.active != null) return
        val revision = st.topology.revision
        val active = ActiveRead(revision, attemptCounter.incrementAndGet())
        slot.active = active
        scope.launch {
            val outcome =
                try {
                    performAttempt(oxcIp)
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Throwable) {
                    log.warn("组网设备读取任务异常（oxc=$oxcIp revision=$revision）：${e::class.simpleName}")
                    AttemptOutcome.Failure(
                        token = ERROR_TOKEN,
                        code = "cross_links_unavailable",
                        bindingInvalid = false,
                    )
                }
            finishAttempt(oxcIp, revision, active, outcome)
        }
    }

    private sealed interface AttemptOutcome {
        val token: String

        data class Success(
            override val token: String,
            val reading: CrossLinksReading,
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

    private suspend fun performAttempt(oxcIp: String): AttemptOutcome {
        val binding =
            try {
                resolveBinding(oxcIp)
            } catch (e: Throwable) {
                log.warn("组网设备绑定检查失败（oxc=$oxcIp）：${e::class.simpleName}")
                return AttemptOutcome.Failure(ERROR_TOKEN, "cross_links_unavailable", bindingInvalid = false)
            }
        if (binding.errorCode != null || binding.allowed == null) {
            return AttemptOutcome.Failure(
                token = binding.token,
                code = binding.errorCode ?: "not_managed",
                bindingInvalid = binding.bindingInvalid,
            )
        }
        val allowed = binding.allowed
        val transport =
            try {
                transportFactory(allowed.profile, allowed.credential, allowed.hostKey)
            } catch (e: Throwable) {
                log.warn("组网设备建传输失败（oxc=$oxcIp）：${e::class.simpleName}")
                return AttemptOutcome.Failure(binding.token, "cross_links_unavailable", bindingInvalid = false)
            }
        return try {
            readPermits.withPermit {
                val reading =
                    withTimeout(readTimeoutMs) {
                        NetconfSnapshotLoader(transportFor = { transport }, clock = clock)
                            .loadCrossLinks(DeviceRef(allowed.profile.id))
                    }
                AttemptOutcome.Success(binding.token, reading)
            }
        } catch (_: TimeoutCancellationException) {
            AttemptOutcome.Failure(binding.token, "timeout", bindingInvalid = false)
        } catch (e: CancellationException) {
            throw e
        } catch (_: CrossLinksUnavailableException) {
            AttemptOutcome.Failure(binding.token, "cross_links_unavailable", bindingInvalid = false)
        } catch (e: Throwable) {
            log.warn("组网设备交叉取数失败（oxc=$oxcIp）：${e::class.simpleName}")
            AttemptOutcome.Failure(binding.token, "cross_links_unavailable", bindingInvalid = false)
        } finally {
            runCatching { transport.close() }
        }
    }

    private fun finishAttempt(
        oxcIp: String,
        revision: Long,
        active: ActiveRead,
        outcome: AttemptOutcome,
    ) {
        var scheduleCurrent = false
        synchronized(stateLock) {
            val slot = slots[oxcIp]
            if (slot?.active === active) slot?.active = null
            val st = current
            if (st != null && st.topology.revision == revision) {
                val rt = st.devices[oxcIp]
                if (rt != null) {
                    val currentBinding = runCatching { resolveBinding(oxcIp) }.getOrNull()
                    val currentToken = currentBinding?.token ?: ERROR_TOKEN
                    if (currentToken == outcome.token) {
                        // 写回前按当前绑定的准入结论再核一次（例如凭据在读取期间被删除）。
                        val bindingError = currentBinding?.errorCode
                        if (bindingError != null) {
                            rt.lastErrorCode = bindingError
                            rt.lastErrorBindingInvalid = true
                            rt.lastAttemptSucceeded = false
                        } else {
                            when (outcome) {
                                is AttemptOutcome.Success -> {
                                    rt.lastSuccess =
                                        LinksSuccess(
                                            takenAt = outcome.reading.takenAt,
                                            links = outcome.reading.links,
                                            missingPaths =
                                                outcome.reading.missingPaths
                                                    .map { it.value }
                                                    .sorted(),
                                        )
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
                        val now = clock.instant()
                        rt.lastPublishedStatus =
                            OxcTopologyStatus.compute(
                                DeviceSnapshotState(
                                    attachments = rt.attachments,
                                    lastSuccess = rt.lastSuccess,
                                    lastErrorCode = rt.lastErrorCode,
                                    lastErrorBindingInvalid = rt.lastErrorBindingInvalid,
                                ),
                                now,
                                freshnessMs,
                                staleRetentionMs,
                            )
                        st.snapshotSeq++
                        updateManualRoundLocked(st, now)
                    } else {
                        // 绑定在读取期间变化：旧绑定结果丢弃，按当前绑定重读。
                        scheduleCurrent = true
                    }
                }
            } else if (st != null && st.devices.containsKey(oxcIp)) {
                // 旧 revision 的晚到结果丢弃；若新版本仍映射该设备，旧请求释放后再启动新读。
                scheduleCurrent = true
            }
            if (scheduleCurrent) {
                val cur = current
                if (cur != null && cur.devices.containsKey(oxcIp)) launchDeviceLocked(cur, oxcIp)
            }
        }
    }

    private fun updateManualRoundLocked(
        st: ServiceState,
        now: Instant,
    ) {
        val round = st.manualRound ?: return
        if (round.status != "RUNNING" || round.revision != st.topology.revision) return
        val complete =
            round.targetAttempts.all { (ip, target) ->
                val rt = st.devices[ip]
                rt != null && rt.attemptSeq >= target
            }
        if (!complete) return
        val outcomes =
            round.targetAttempts.keys.mapNotNull { ip ->
                st.devices[ip]?.takeIf { it.attemptSeq >= (round.targetAttempts[ip] ?: 0) }?.lastAttemptSucceeded
            }
        val success = outcomes.count { it == true }
        round.status =
            when {
                outcomes.isEmpty() -> "DONE"
                success == outcomes.size -> "DONE"
                success == 0 -> "FAILED"
                else -> "PARTIAL"
            }
        round.finishedAt = now
        st.snapshotSeq++
    }

    private fun resolveBinding(oxcIp: String): Binding {
        val cat = catalog()
        val profiles = cat.profiles()
        val matches = profiles.filter { it.host == oxcIp }
        if (matches.isEmpty()) {
            return Binding("none|$oxcIp", "not_managed", bindingInvalid = true, allowed = null)
        }
        if (matches.size > 1) {
            val token = "multi|" + matches.map { it.id }.sorted().joinToString(",")
            return Binding(token, "binding_not_unique", bindingInvalid = true, allowed = null)
        }
        val p = matches.single()
        val rec = cat.dynamicOf(p.id)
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
        const val DEFAULT_REFRESH_INTERVAL_MS: Long = 10_000
        const val DEFAULT_FRESHNESS_MS: Long = 20_000
        const val DEFAULT_STALE_RETENTION_MS: Long = 60_000
        const val DEFAULT_READ_TIMEOUT_MS: Long = 30_000
        const val DEFAULT_MAX_CONCURRENT_READS: Int = 4
        private const val ERROR_TOKEN: String = "<error>"
    }
}
