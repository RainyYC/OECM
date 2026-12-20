/*
 * OECM — app
 * OXC 组网交叉视图：由"同一份规范化拓扑 + 每台设备最后一份成功读数"生成左右两侧
 *
 * ============================================================================
 * 【不变量（左右两侧由同一批弧线同时生成）】
 *
 *   · 每条有效交叉先按端口号查 attachment（本机 OXC）；任一端缺失或超范围，整条排除。
 *   · 完全相同的记录只计一次；同一源端出现冲突记录时，全部隔离并给出质量提示。
 *   · 方向、模式、两向状态原样保留，不因排序或单向而改写。
 *   · 同组交叉只计入右图 intraGroupCount，不进左侧组对；跨组弧线按无序组对聚合。
 *   · 左侧逻辑边计数 = 所有设备该筛选弧线数之和；staleCount 仅统计来自 STALE 设备的弧线。
 *
 *   这里只做聚合与渲染，不读取设备、不写设备、不访问导入报文的交叉字段。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.web.WebResponse
import com.oecm.southbound.model.CrossLink
import com.oecm.southbound.model.CrossMode
import com.oecm.southbound.model.LinkState
import java.time.Instant

internal enum class TopologyViewState { NOT_IMPORTED, LOADING, READY, PARTIAL, UNAVAILABLE }

internal data class TopologyCoverage(
    val eligible: Int,
    val fresh: Int,
    val stale: Int,
    val unavailable: Int,
    val pending: Int,
)

internal data class TopologyGroupView(
    val id: String,
)

internal data class TopologyEdgeView(
    val groupA: String,
    val groupB: String,
    val count: Int,
    val staleCount: Int,
)

internal data class TopologyPortView(
    val no: Int,
    val groupId: String,
    val switchId: String,
    val switchKind: String,
    val switchPort: String,
)

internal data class TopologyArcView(
    val src: Int,
    val dst: Int,
    val crossMode: CrossMode?,
    val srcDstState: LinkState?,
    val dstSrcState: LinkState?,
)

internal data class TopologyDeviceView(
    val oxcIp: String,
    val status: DeviceStatus,
    val refreshing: Boolean,
    val takenAt: Instant?,
    val errorCode: String?,
    val ports: List<TopologyPortView>,
    val arcs: List<TopologyArcView>,
    val intraGroupCount: Int,
    val qualityWarnings: List<String>,
)

internal data class ManualRefreshView(
    val id: String,
    val status: String,
    val finishedAt: Instant?,
)

internal data class TopologyView(
    val state: TopologyViewState,
    val instanceId: String,
    val revision: Long,
    val snapshotSeq: Long,
    val generatedAt: Instant,
    val refreshIntervalSec: Int,
    val coverage: TopologyCoverage,
    val groups: List<TopologyGroupView>,
    val edges: List<TopologyEdgeView>,
    val devices: List<TopologyDeviceView>,
    val manualRefresh: ManualRefreshView?,
)

/** 一台设备在视图构建时的输入。 */
internal data class DeviceViewInput(
    val state: DeviceSnapshotState,
    val refreshing: Boolean,
)

/** 计算出来的弧线（带两端 Group，供左侧聚合）。 */
internal data class ComputedArc(
    val src: Int,
    val dst: Int,
    val crossMode: CrossMode?,
    val srcDstState: LinkState?,
    val dstSrcState: LinkState?,
    val srcGroup: String,
    val dstGroup: String,
) {
    val intraGroup: Boolean get() = srcGroup == dstGroup
}

internal data class DeviceArcResult(
    val arcs: List<ComputedArc>,
    val warnings: List<String>,
) {
    val intraGroupCount: Int get() = arcs.count { it.intraGroup }
}

internal object OxcTopologyViewBuilder {
    /** 设备返回的交叉表 → 本机有效弧线（严格端口匹配、去重、冲突隔离）。 */
    fun computeDeviceArcs(
        attachments: List<OxcAttachment>,
        links: List<CrossLink>,
    ): DeviceArcResult {
        val byPort = attachments.associateBy { it.portNo }
        val warnings = LinkedHashSet<String>()

        // 完全同一记录只计一次（保留设备返回顺序中的第一次）。
        val seen = HashSet<CrossLink>()
        val unique = ArrayList<CrossLink>()
        for (link in links) {
            if (!seen.add(link)) {
                warnings += "duplicate_cross_record"
                continue
            }
            unique += link
        }
        // 同一源端多条不同记录 = 冲突，全部隔离。
        val bySrc = unique.groupBy { it.srcPort }
        val result = ArrayList<ComputedArc>()
        for (link in unique) {
            if (link.srcPort.isEmpty() || link.dstPort.isEmpty()) {
                warnings += "missing_cross_endpoint"
                continue
            }
            if ((bySrc[link.srcPort]?.size ?: 0) > 1) {
                warnings += "conflicting_source"
                continue
            }
            val srcNo = parseLinePortName(link.srcPort)
            val dstNo = parseLinePortName(link.dstPort)
            if (srcNo == null || dstNo == null) {
                warnings += "unmapped_cross_endpoint"
                continue
            }
            val srcAtt = byPort[srcNo]
            val dstAtt = byPort[dstNo]
            if (srcAtt == null || dstAtt == null) {
                warnings += "unmapped_cross_endpoint"
                continue
            }
            result +=
                ComputedArc(
                    src = srcNo,
                    dst = dstNo,
                    crossMode = link.crossMode,
                    srcDstState = link.srcDstState,
                    dstSrcState = link.dstSrcState,
                    srcGroup = srcAtt.groupId,
                    dstGroup = dstAtt.groupId,
                )
        }
        return DeviceArcResult(result, warnings.sortedWith(UTF8_ORDER))
    }

    fun build(
        topology: NormalizedTopology,
        inputs: Map<String, DeviceViewInput>,
        now: Instant,
        instanceId: String,
        snapshotSeq: Long,
        refreshIntervalMs: Long,
        freshnessMs: Long,
        staleRetentionMs: Long,
        manualRefresh: ManualRefreshView?,
    ): TopologyView {
        val index = TopologyIndex(topology)
        val devices = ArrayList<TopologyDeviceView>(topology.oxcs.size)
        val coverageCounter = HashMap<DeviceStatus, Int>()
        val edgeCounts = HashMap<Pair<String, String>, Int>()
        val edgeStale = HashMap<Pair<String, String>, Int>()

        val sortedOxcs = topology.oxcs.sortedWith(compareBy(UTF8_ORDER) { it.oxcIp })
        for (oxc in sortedOxcs) {
            val defaultState =
                DeviceSnapshotState(
                    attachments = index.attachmentsSortedByOxc[oxc.oxcIp] ?: emptyList(),
                )
            val input = inputs[oxc.oxcIp]
            val state = input?.state ?: defaultState
            val status = OxcTopologyStatus.compute(state, now, freshnessMs, staleRetentionMs)
            coverageCounter.merge(status, 1, Int::plus)

            val usable =
                (status == DeviceStatus.FRESH || status == DeviceStatus.STALE) &&
                    state.lastSuccess != null
            val computed =
                if (usable) {
                    computeDeviceArcs(state.attachments, state.lastSuccess!!.links)
                } else {
                    DeviceArcResult(emptyList(), emptyList())
                }

            val errorCode =
                when (status) {
                    DeviceStatus.FRESH, DeviceStatus.PENDING, DeviceStatus.NOT_APPLICABLE -> null
                    DeviceStatus.STALE -> state.lastErrorCode
                    DeviceStatus.UNAVAILABLE ->
                        state.lastErrorCode
                            ?: if (state.lastSuccess != null) "stale_expired" else null
                }
            val ports =
                state.attachments.sortedBy { it.portNo }.map {
                    TopologyPortView(
                        no = it.portNo,
                        groupId = it.groupId,
                        switchId = it.switchId,
                        switchKind = it.switchKind.name,
                        switchPort = it.switchPortId,
                    )
                }
            val arcViews =
                computed.arcs.map {
                    TopologyArcView(
                        src = it.src,
                        dst = it.dst,
                        crossMode = it.crossMode,
                        srcDstState = it.srcDstState,
                        dstSrcState = it.dstSrcState,
                    )
                }
            devices +=
                TopologyDeviceView(
                    oxcIp = oxc.oxcIp,
                    status = status,
                    refreshing = input?.refreshing ?: false,
                    takenAt = state.lastSuccess?.takenAt,
                    errorCode = errorCode,
                    ports = ports,
                    arcs = arcViews,
                    intraGroupCount = if (usable) computed.intraGroupCount else 0,
                    qualityWarnings = if (usable) computed.warnings else emptyList(),
                )

            if (usable) {
                for (arc in computed.arcs) {
                    if (arc.intraGroup) continue
                    val pair = normalizedGroupPair(arc.srcGroup, arc.dstGroup)
                    edgeCounts.merge(pair, 1, Int::plus)
                    if (status == DeviceStatus.STALE) edgeStale.merge(pair, 1, Int::plus)
                }
            }
        }

        val edges =
            edgeCounts.entries
                .sortedWith(
                    Comparator { a, b ->
                        val c = UTF8_ORDER.compare(a.key.first, b.key.first)
                        if (c != 0) c else UTF8_ORDER.compare(a.key.second, b.key.second)
                    },
                ).map { (pair, count) ->
                    TopologyEdgeView(
                        groupA = pair.first,
                        groupB = pair.second,
                        count = count,
                        staleCount = edgeStale[pair] ?: 0,
                    )
                }

        val eligible = coverageCounter.filterKeys { it != DeviceStatus.NOT_APPLICABLE }.values.sum()
        val coverage =
            TopologyCoverage(
                eligible = eligible,
                fresh = coverageCounter[DeviceStatus.FRESH] ?: 0,
                stale = coverageCounter[DeviceStatus.STALE] ?: 0,
                unavailable = coverageCounter[DeviceStatus.UNAVAILABLE] ?: 0,
                pending = coverageCounter[DeviceStatus.PENDING] ?: 0,
            )
        val anyUsable = coverage.fresh + coverage.stale > 0
        val allFresh = eligible > 0 && coverage.fresh == eligible
        val noWarnings = devices.all { it.qualityWarnings.isEmpty() }
        val viewState =
            when {
                eligible == 0 -> TopologyViewState.READY
                allFresh && noWarnings -> TopologyViewState.READY
                anyUsable -> TopologyViewState.PARTIAL
                coverage.unavailable > 0 -> TopologyViewState.UNAVAILABLE
                coverage.pending == eligible -> TopologyViewState.LOADING
                else -> TopologyViewState.UNAVAILABLE
            }
        return TopologyView(
            state = viewState,
            instanceId = instanceId,
            revision = topology.revision,
            snapshotSeq = snapshotSeq,
            generatedAt = now,
            refreshIntervalSec = (refreshIntervalMs / 1000).toInt(),
            coverage = coverage,
            groups = index.groups.map { TopologyGroupView(it) },
            edges = edges,
            devices = devices,
            manualRefresh = manualRefresh,
        )
    }

    /** 渲染 GET 响应 JSON。未导入拓扑的极简响应由调用方单独给出。 */
    fun render(view: TopologyView): String =
        buildString {
            append('{')
            append("\"state\":").append(WebResponse.quote(view.state.name)).append(',')
            append("\"instanceId\":").append(WebResponse.quote(view.instanceId)).append(',')
            append("\"revision\":").append(view.revision).append(',')
            append("\"snapshotSeq\":").append(view.snapshotSeq).append(',')
            append("\"generatedAt\":").append(WebResponse.quote(view.generatedAt.toString())).append(',')
            append("\"refreshIntervalSec\":").append(view.refreshIntervalSec).append(',')
            append("\"coverage\":{")
            append("\"eligible\":").append(view.coverage.eligible).append(',')
            append("\"fresh\":").append(view.coverage.fresh).append(',')
            append("\"stale\":").append(view.coverage.stale).append(',')
            append("\"unavailable\":").append(view.coverage.unavailable).append(',')
            append("\"pending\":").append(view.coverage.pending).append('}')
            append(",\"groups\":[")
            view.groups.forEachIndexed { i, g ->
                if (i > 0) append(',')
                append("{\"id\":").append(WebResponse.quote(g.id)).append('}')
            }
            append("],\"edges\":[")
            view.edges.forEachIndexed { i, e ->
                if (i > 0) append(',')
                append("{\"groupA\":").append(WebResponse.quote(e.groupA))
                append(",\"groupB\":").append(WebResponse.quote(e.groupB))
                append(",\"count\":").append(e.count)
                append(",\"staleCount\":").append(e.staleCount).append('}')
            }
            append("],\"devices\":[")
            view.devices.forEachIndexed { i, d ->
                if (i > 0) append(',')
                append("{\"oxcIp\":").append(WebResponse.quote(d.oxcIp))
                append(",\"status\":").append(WebResponse.quote(d.status.name))
                append(",\"refreshing\":").append(d.refreshing)
                append(",\"takenAt\":").append(d.takenAt?.let { WebResponse.quote(it.toString()) } ?: "null")
                append(",\"errorCode\":").append(d.errorCode?.let { WebResponse.quote(it) } ?: "null")
                append(",\"ports\":[")
                d.ports.forEachIndexed { pi, p ->
                    if (pi > 0) append(',')
                    append("{\"no\":").append(p.no)
                    append(",\"groupId\":").append(WebResponse.quote(p.groupId))
                    append(",\"switchId\":").append(WebResponse.quote(p.switchId))
                    append(",\"switchKind\":").append(WebResponse.quote(p.switchKind))
                    append(",\"switchPort\":").append(WebResponse.quote(p.switchPort)).append('}')
                }
                append("],\"arcs\":[")
                d.arcs.forEachIndexed { ai, a ->
                    if (ai > 0) append(',')
                    append("{\"src\":").append(a.src)
                    append(",\"dst\":").append(a.dst)
                    append(",\"crossMode\":").append(a.crossMode?.let { WebResponse.quote(it.name) } ?: "null")
                    append(",\"srcDstState\":").append(a.srcDstState?.let { WebResponse.quote(it.name) } ?: "null")
                    append(",\"dstSrcState\":").append(a.dstSrcState?.let { WebResponse.quote(it.name) } ?: "null")
                    append('}')
                }
                append("],\"intraGroupCount\":").append(d.intraGroupCount)
                append(",\"qualityWarnings\":[")
                d.qualityWarnings.forEachIndexed { wi, w ->
                    if (wi > 0) append(',')
                    append(WebResponse.quote(w))
                }
                append("]}")
            }
            append(']')
            view.manualRefresh?.let { m ->
                append(",\"manualRefresh\":{\"id\":").append(WebResponse.quote(m.id))
                append(",\"status\":").append(WebResponse.quote(m.status))
                append(",\"finishedAt\":").append(m.finishedAt?.let { WebResponse.quote(it.toString()) } ?: "null")
                append('}')
            }
            append('}')
        }
}
