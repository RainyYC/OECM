/*
 * OECM — app
 * OXC 组网交叉视图的领域模型与规范化规则（只含主路径需要的最小子集）
 *
 * ============================================================================
 * 【本文件只表达"组网视图需要什么"】
 *
 *   · 外部 JSON 回答"哪个 OXC 线路口接到哪台 Leaf/Spine、属于哪个 Group"；
 *   · 设备实时交叉读数（现有只读链路）回答"哪两个端口做了交叉"。
 *   两者在视图构建时按 (oxcIp, 线路口号) 关联；导入报文里的 full_oxc_crosses
 *   不进入本文件、不进入数据库、不进入日志或响应。
 *
 *   端口范围严格为 1..256（与 PORT-1-1-1..PORT-1-1-256 一一对应）。
 *   Group ID 是字符串，不做数值归一化（"01" 与 "1" 不合并）。
 *   组对顺序按区分大小写的 UTF-8 字节序确定，不交换方向。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.southbound.model.CrossLink
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant

/** 交换机角色：只用直连 OXC 的 Leaf/Spine 决定 Group；两者同等处理。 */
internal enum class SwitchKind { LEAF, SPINE }

/** 声明过的 OXC（管理 IP 与声明端口数）。 */
internal data class OxcNode(
    val oxcIp: String,
    val portNum: Int,
)

/** 一条有效的 OXC 线路口映射。 */
internal data class OxcAttachment(
    val oxcIp: String,
    val portNo: Int,
    val switchId: String,
    val switchPortId: String,
    val switchKind: SwitchKind,
    val groupId: String,
)

/** 规范化后的物理拓扑投影（不含导入交叉列表）。 */
internal data class NormalizedTopology(
    val revision: Long,
    val version: String,
    val digest: String,
    val importedAt: Instant,
    val oxcs: List<OxcNode>,
    val attachments: List<OxcAttachment>,
)

/** 组网视图的只读索引（每次替换拓扑时整体重建，发布后不再修改）。 */
internal class TopologyIndex(topology: NormalizedTopology) {
    val oxcByIp: Map<String, OxcNode> = topology.oxcs.associateBy { it.oxcIp }
    val attachmentsByOxc: Map<String, Map<Int, OxcAttachment>> = topology.attachments
        .groupBy { it.oxcIp }
        .mapValues { (_, list) -> list.associateBy { it.portNo } }
    val attachmentsSortedByOxc: Map<String, List<OxcAttachment>> = topology.attachments
        .groupBy { it.oxcIp }
        .mapValues { (_, list) -> list.sortedBy { it.portNo } }

    /** 有效映射里出现的全部 Group（按 UTF-8 字节序稳定排序）。 */
    val groups: List<String> = topology.attachments.map { it.groupId }.distinct().sortedWith(UTF8_ORDER)

    /** 有至少一条有效映射的 OXC（这些设备才进入覆盖率分母）。 */
    val mappedOxcs: Set<String> = topology.attachments.map { it.oxcIp }.toSet()
}

/** 区分大小写、按 UTF-8 无符号字节序比较字符串。 */
internal val UTF8_ORDER: Comparator<String> = Comparator { a, b ->
    val ab = a.toByteArray(Charsets.UTF_8)
    val bb = b.toByteArray(Charsets.UTF_8)
    val n = minOf(ab.size, bb.size)
    var i = 0
    while (i < n) {
        val x = ab[i].toInt() and 0xff
        val y = bb[i].toInt() and 0xff
        if (x != y) return@Comparator x - y
        i++
    }
    ab.size - bb.size
}

/** 组对按无序归一化（只归一化组对，不交换设备方向/状态）。 */
internal fun normalizedGroupPair(a: String, b: String): Pair<String, String> =
    if (UTF8_ORDER.compare(a, b) <= 0) a to b else b to a

/**
 * 对 OXC 清单与有效映射计算语义摘要。
 *
 * 只包含影响组网视图的业务内容：版本、OXC 清单、有效映射。请求 ID、字段顺序、
 * 无关边、导入的 full_oxc_crosses、super_pod_id 等都不参与摘要。
 */
internal fun semanticDigest(version: String, oxcs: List<OxcNode>, attachments: List<OxcAttachment>): String {
    val sb = StringBuilder()
    sb.append("version=").append(version).append('\n')
    oxcs.sortedWith(Comparator { a, b ->
        val c = UTF8_ORDER.compare(a.oxcIp, b.oxcIp)
        if (c != 0) c else a.portNum.compareTo(b.portNum)
    }).forEach {
        sb.append("oxc|").append(it.oxcIp).append('|').append(it.portNum).append('\n')
    }
    attachments.sortedWith(compareBy<OxcAttachment> { it.oxcIp }.thenBy { it.portNo }).forEach {
        sb.append("att|").append(it.oxcIp)
            .append('|').append(it.portNo)
            .append('|').append(it.switchId)
            .append('|').append(it.switchPortId)
            .append('|').append(it.switchKind.name)
            .append('|').append(it.groupId)
            .append('\n')
    }
    val md = MessageDigest.getInstance("SHA-256")
    val bytes = md.digest(sb.toString().toByteArray(Charsets.UTF_8))
    return bytes.joinToString("") { "%02x".format(it) }
}

/** 从设备返回的端口名完整解析线路口编号；不是 PORT-1-1-1..PORT-1-1-256 一律返回 null。 */
internal fun parseLinePortName(portName: String): Int? {
    if (!portName.startsWith("PORT-1-1-")) return null
    val suffix = portName.substring("PORT-1-1-".length)
    if (suffix.isEmpty() || suffix.length > 3) return null
    if (suffix.any { it !in '0'..'9' }) return null
    if (suffix.length > 1 && suffix[0] == '0') return null
    val n = suffix.toIntOrNull() ?: return null
    return if (n in 1..256) n else null
}

internal enum class DeviceStatus { PENDING, FRESH, STALE, UNAVAILABLE, NOT_APPLICABLE }

/** 一台设备最近一次成功读到的交叉表（整表替换语义）。 */
internal data class LinksSuccess(
    val takenAt: Instant,
    val links: List<CrossLink>,
    val missingPaths: List<String>,
)

/** 一台设备在某个拓扑版本下的运行状态输入。 */
internal data class DeviceSnapshotState(
    val attachments: List<OxcAttachment>,
    val lastSuccess: LinksSuccess? = null,
    val lastErrorCode: String? = null,
    val lastErrorBindingInvalid: Boolean = false,
)

/** 由时钟与固定阈值推导设备状态（纯函数，便于固定时钟测试）。 */
internal object OxcTopologyStatus {

    fun compute(
        state: DeviceSnapshotState,
        now: Instant,
        freshnessMs: Long,
        staleRetentionMs: Long,
    ): DeviceStatus {
        if (state.attachments.isEmpty()) return DeviceStatus.NOT_APPLICABLE
        val success = state.lastSuccess
        if (state.lastErrorBindingInvalid) return DeviceStatus.UNAVAILABLE
        if (success == null) {
            return if (state.lastErrorCode == null) DeviceStatus.PENDING else DeviceStatus.UNAVAILABLE
        }
        val ageMs = Duration.between(success.takenAt, now).toMillis().coerceAtLeast(0)
        if (state.lastErrorCode != null) {
            // 读失败但保留同一版本上次成功读数：60 秒内标旧。
            return if (ageMs <= staleRetentionMs) DeviceStatus.STALE else DeviceStatus.UNAVAILABLE
        }
        return when {
            ageMs <= freshnessMs -> DeviceStatus.FRESH
            ageMs <= staleRetentionMs -> DeviceStatus.STALE
            else -> DeviceStatus.UNAVAILABLE
        }
    }
}
