/*
 * OECM — app
 * **每设备一份当前巡检数据**（C 批次的数据层）
 *
 * ============================================================================
 * 【模型：没有"会话"，只有"设备当前数据"】
 *
 *   旧模型是 `InspectionRun`（runId、同设备唯一、30 分钟过期、force 丢弃）+ 累积快照。
 *   新模型只有一件事：**每台设备每类数据各一份**（components/links/topologies/alarms/sentry）。
 *
 *   · 每一步都可以**独立跑**，独立跑时只刷新**这一步涉及的那类数据**；
 *   · 不存在"跨会话/跨请求"的概念 —— 所有单步巡检直接作用在设备当前数据上；
 *   · 唯一不允许跑的情况：**当前设备还没有取过这一步需要的数据**。
 *
 *   ⇒ 每类数据都必须带 `fetchedAt`（取自设备的时刻）：用户可以据此判断"是否可能已过时"。
 *
 * ============================================================================
 * 【原子性：换数据与记变化必须同生同死】
 *
 *   一次刷新做两件事：覆盖 `device_data` 的该 kind、追加一条 `data_changes`。
 *   它们必须在一个事务里 —— 否则会出现"数据变了但没有记录"或反过来，
 *   而这两者都会让"发生过什么"变成罗生门。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.store.ChangeRecord
import com.oecm.host.store.DeviceDataRow
import com.oecm.host.store.SqliteStore
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant

/** 一类当前数据（值语义；`payload` 是原始字节，编码由调用方决定）。 */
data class DataSlice(
    val kind: String,
    val payload: ByteArray,
    val fetchedAt: Instant,
    val digest: String,
    val partial: Boolean,
) {
    override fun equals(other: Any?): Boolean =
        other is DataSlice &&
            kind == other.kind &&
            payload.contentEquals(other.payload) &&
            fetchedAt == other.fetchedAt &&
            digest == other.digest &&
            partial == other.partial

    override fun hashCode(): Int {
        var r = kind.hashCode()
        r = 31 * r + payload.contentHashCode()
        r = 31 * r + fetchedAt.hashCode()
        r = 31 * r + digest.hashCode()
        r = 31 * r + partial.hashCode()
        return r
    }
}

/**
 * 刷新一类数据的结果。
 *
 * @param added/removed/changed 与**上一次**取的同一类数据比较出来的结构/值变化
 * @param firstFetch true = 这台设备**从没取过**这一类（不是"取到了空的"）
 */
data class RefreshResult(
    val slice: DataSlice,
    val firstFetch: Boolean,
    val added: List<String> = emptyList(),
    val removed: List<String> = emptyList(),
    val changed: List<ChangeRecord.FieldChange> = emptyList(),
    val changeId: Long? = null,
)

class DeviceDataStore(
    private val store: SqliteStore,
    private val clock: Clock = Clock.systemUTC(),
) {
    /** 五类数据的 kind 名（与步骤名一致，避免两套命名漂移）。 */
    object Kind {
        const val COMPONENTS = "components"
        const val LINKS = "links"
        const val TOPOLOGIES = "topologies"
        const val ALARMS = "alarms"
        const val SENTRY = "sentry"
    }

    /** 读一类当前数据；null = **从未取过**（与"取到了空"不同）。 */
    fun read(
        device: String,
        kind: String,
    ): DataSlice? =
        store.deviceData.read(device, kind)?.let {
            DataSlice(it.kind, it.payload, Instant.ofEpochMilli(it.fetchedAt), it.digest, it.partial)
        }

    fun readAll(device: String): List<DataSlice> =
        store.deviceData.readAll(device).map {
            DataSlice(it.kind, it.payload, Instant.ofEpochMilli(it.fetchedAt), it.digest, it.partial)
        }

    /**
     * 覆盖写该 kind，并在**同一事务**里追加一条变化记录。
     *
     * @param entries 拿来算 diff 的"结构/值条目"（键 → 渲染文本）。调用方按 kind 给出；
     *                传空列表表示这一类不做 diff（仍然记一条"刷新"）。
     */
    fun refresh(
        device: String,
        kind: String,
        payload: ByteArray,
        entries: List<Pair<String, String>>,
        partial: Boolean = false,
        step: String = kind,
        actor: String,
        attemptId: String,
        generation: Int = 1,
    ): RefreshResult =
        store.tx {
            val before = read(device, kind)
            // 条目表单独存（`kind.__entries`）：payload 是业务编码，不能塞进我们的 diff 元数据
            val beforeEntries =
                store.deviceData
                    .read(device, "$kind.__entries")
                    ?.let { decodeEntries(it.payload) } ?: emptyMap()
            val after = entries.toMap()

            val added = (after.keys - beforeEntries.keys).sorted()
            val removed = (beforeEntries.keys - after.keys).sorted()
            val changed =
                (after.keys intersect beforeEntries.keys).sorted().mapNotNull { key ->
                    val b = beforeEntries[key]!!
                    val a = after[key]!!
                    if (b == a) null else ChangeRecord.FieldChange(key, key, b, a)
                }

            val digest = digestOf(payload)
            val now = clock.instant()
            store.deviceData.upsert(
                DeviceDataRow(
                    device = device,
                    kind = kind,
                    payload = payload,
                    fetchedAt = now.toEpochMilli(),
                    digest = digest,
                    partial = partial,
                ),
            )
            // 保存条目表，供下一次 diff（放在同一 payload 里会污染业务编码 ⇒ 单独一行）
            store.deviceData.upsert(
                DeviceDataRow(
                    device = device,
                    kind = "$kind.__entries",
                    payload = encodeEntries(after),
                    fetchedAt = now.toEpochMilli(),
                    digest = digestOf(encodeEntries(after)),
                    partial = false,
                ),
            )
            val changeId =
                store.changes.append(
                    ChangeRecord(
                        device = device,
                        generation = generation,
                        at = now.toEpochMilli(),
                        step = step,
                        attemptId = attemptId,
                        actor = actor,
                        outcome = if (partial) ChangeRecord.Outcome.PARTIAL else ChangeRecord.Outcome.OK,
                        kind = kind,
                        beforeDigest = before?.digest,
                        afterDigest = digest,
                        added = added,
                        removed = removed,
                        changed = changed,
                    ),
                )
            RefreshResult(
                slice = DataSlice(kind, payload, now, digest, partial),
                firstFetch = before == null,
                added = added,
                removed = removed,
                changed = changed,
                changeId = changeId,
            )
        }

    /**
     * 用**现有的**数据重建快照；缺的那几类按空处理，并把缺了哪些一并返回。
     *
     * ⚠️ 这是给"结论是视图"用的：只要**有一类**数据，结论就该显示出来（缺的部分标出来），
     *    而不是整块变成"还没有报告"。全都没有时返回 `null`。
     *
     * @return (快照, 缺失的 kind 列表)；一类都没有 ⇒ null
     */
    fun rebuildPartial(device: String): Pair<com.oecm.southbound.model.DeviceSnapshot, List<String>>? {
        val parser =
            com.oecm.southbound.parse
                .NetconfXmlParserImpl()
        val componentsXml = read(device, Kind.COMPONENTS)
        val linksXml = read(device, Kind.LINKS)
        val topologiesXml = read(device, Kind.TOPOLOGIES)
        val alarmsXml = read(device, Kind.ALARMS)
        if (componentsXml == null && linksXml == null && topologiesXml == null && alarmsXml == null) return null

        val missing = ArrayList<String>(4)
        if (componentsXml == null) missing += Kind.COMPONENTS
        if (linksXml == null) missing += Kind.LINKS
        if (topologiesXml == null) missing += Kind.TOPOLOGIES
        if (alarmsXml == null) missing += Kind.ALARMS

        val components =
            componentsXml
                ?.let { parser.parseComponents(it.payload.toString(Charsets.UTF_8)) }
        val links = linksXml?.let { parser.parseCrossLinks(it.payload.toString(Charsets.UTF_8)) }
        val topologies = topologiesXml?.let { parser.parseTopologies(it.payload.toString(Charsets.UTF_8)) }
        val alarms = alarmsXml?.let { parser.parseAlarms(it.payload.toString(Charsets.UTF_8)) }
        val taken = listOfNotNull(componentsXml, linksXml, topologiesXml, alarmsXml).minOf { it.fetchedAt }
        return com.oecm.southbound.model.DeviceSnapshot(
            deviceRef =
                com.oecm.southbound.model
                    .DeviceRef(device),
            takenAt = taken,
            components = components?.components ?: emptyList(),
            opticalPorts = components?.opticalPorts ?: emptyMap(),
            crossLinks = links?.value ?: emptyList(),
            topologies = topologies?.value ?: emptyList(),
            alarms = alarms?.value ?: emptyList(),
            missingPaths = emptySet(),
        ) to missing
    }

    /**
     * 用**存的原文**重建类型化快照（C 批次：conclude 变视图的基础）。
     *
     * @return null = 有某类数据**从未取过**（这时不能下结论 —— 唯一该拒绝的情形）
     */
    fun rebuildSnapshot(device: String): com.oecm.southbound.model.DeviceSnapshot? {
        val parser =
            com.oecm.southbound.parse
                .NetconfXmlParserImpl()
        val componentsXml = read(device, Kind.COMPONENTS) ?: return null
        val linksXml = read(device, Kind.LINKS) ?: return null
        val topologiesXml = read(device, Kind.TOPOLOGIES) ?: return null
        val alarmsXml = read(device, Kind.ALARMS) ?: return null

        val components = parser.parseComponents(componentsXml.payload.toString(Charsets.UTF_8))
        val links = parser.parseCrossLinks(linksXml.payload.toString(Charsets.UTF_8))
        val topologies = parser.parseTopologies(topologiesXml.payload.toString(Charsets.UTF_8))
        val alarms = parser.parseAlarms(alarmsXml.payload.toString(Charsets.UTF_8))
        return com.oecm.southbound.model.DeviceSnapshot(
            deviceRef =
                com.oecm.southbound.model
                    .DeviceRef(device),
            takenAt = componentsXml.fetchedAt,
            components = components.components,
            opticalPorts = components.opticalPorts,
            crossLinks = links.value,
            topologies = topologies.value,
            alarms = alarms.value,
            missingPaths = emptySet(),
        )
    }

    /**
     * 清掉一台设备的**当前数据**（历史变化记录保留）。
     * @return 清掉了几类
     */
    fun clear(device: String): Int {
        val kinds =
            listOf(
                Kind.COMPONENTS,
                Kind.LINKS,
                Kind.TOPOLOGIES,
                Kind.ALARMS,
                Kind.SENTRY,
            )
        var n = 0
        store.tx {
            kinds.forEach { kind ->
                if (store.deviceData.read(device, kind) != null) n += 1
                store.deviceData.delete(device, kind)
                store.deviceData.delete(device, "$kind.__entries")
            }
        }
        return n
    }

    /** 最近一次结论（没有就是 null）。 */
    fun lastOutcome(device: String): com.oecm.host.store.OutcomeRow? = store.outcomes.recent(device, 1).firstOrNull()

    fun history(
        device: String,
        limit: Int = 50,
    ): List<ChangeRecord> = store.changes.recent(device, limit)

    private fun encodeEntries(entries: Map<String, String>): ByteArray =
        entries.entries
            .sortedBy { it.key }
            .joinToString("\u001E") { it.key + "\u001F" + it.value }
            .toByteArray(Charsets.UTF_8)

    private fun decodeEntries(raw: ByteArray): Map<String, String> {
        val text = raw.toString(Charsets.UTF_8)
        if (text.isEmpty()) return emptyMap()
        return text
            .split("\u001E")
            .mapNotNull { part ->
                val i = part.indexOf('\u001F')
                if (i < 0) null else part.substring(0, i) to part.substring(i + 1)
            }.toMap()
    }

    companion object {
        fun digestOf(bytes: ByteArray): String =
            "sha256:" +
                MessageDigest
                    .getInstance("SHA-256")
                    .digest(bytes)
                    .joinToString("") { "%02x".format(it) }
                    .take(16)
    }
}
