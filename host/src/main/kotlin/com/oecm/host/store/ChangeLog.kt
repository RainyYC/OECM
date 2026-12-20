/*
 * OECM — host.store
 * **变化记录**（追加）+ **每设备当前数据**（覆盖写）
 *
 * 两者都在 Exposed 的 DSL 上；关键性质见各方法注释：
 *   · 原子（与业务变更同事务，由调用方用 `SqliteStore.tx {}` 包住）；
 *   · 防重（`(attempt_id, kind)` 唯一索引）；
 *   · "从未取过"与"取过但空"可区分（`read` 返回 null vs 空 payload）。
 */
package com.oecm.host.store

import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.greaterEq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.upsert

data class ChangeRecord(
    val device: String,
    val at: Long,
    val step: String,
    val attemptId: String,
    val actor: String,
    val outcome: Outcome,
    val kind: String,
    val beforeDigest: String?,
    val afterDigest: String?,
    val added: List<String> = emptyList(),
    val removed: List<String> = emptyList(),
    val changed: List<FieldChange> = emptyList(),
    val truncated: Boolean = false,
    val generation: Int = 1,
) {
    enum class Outcome { OK, PARTIAL, FAILED }

    data class FieldChange(
        val key: String,
        val field: String,
        val before: String,
        val after: String,
    )

    val countAdded: Int get() = added.size
    val countRemoved: Int get() = removed.size
    val countChanged: Int get() = changed.size

    fun summary(): String =
        "device=$device step=$step kind=$kind outcome=${outcome.name.lowercase()} " +
            "+$countAdded -$countRemoved ~$countChanged " +
            "digest=${beforeDigest ?: "(none)"}→${afterDigest ?: "(unchanged)"}" +
            (if (truncated) " truncated=true" else "")
}

class ChangeLog(
    private val db: Database,
) {
    fun append(record: ChangeRecord): Long =
        transaction(db) {
            DataChanges.insert {
                it[deviceId] = record.device
                it[generation] = record.generation
                it[at] = record.at
                it[step] = record.step
                it[attemptId] = record.attemptId
                it[actor] = record.actor
                it[outcome] = record.outcome.name
                it[kind] = record.kind
                it[beforeDigest] = record.beforeDigest
                it[afterDigest] = record.afterDigest
                it[added] = encodeList(record.added)
                it[removed] = encodeList(record.removed)
                it[changed] = encodeChanges(record.changed)
                it[nAdded] = record.countAdded
                it[nRemoved] = record.countRemoved
                it[nChanged] = record.countChanged
                it[truncated] = if (record.truncated) 1 else 0
            } get DataChanges.id
        }

    fun recent(
        device: String,
        limit: Int = 50,
    ): List<ChangeRecord> =
        transaction(db) {
            DataChanges
                .selectAll()
                .where { DataChanges.deviceId eq device }
                .orderBy(DataChanges.at to SortOrder.DESC)
                .limit(limit)
                .map { it.toRecord() }
        }

    fun since(
        device: String,
        sinceMillis: Long,
    ): List<ChangeRecord> =
        transaction(db) {
            DataChanges
                .selectAll()
                .where { DataChanges.deviceId eq device and (DataChanges.at greaterEq sinceMillis) }
                .orderBy(DataChanges.at to SortOrder.ASC)
                .map { it.toRecord() }
        }

    fun countFor(device: String): Int =
        transaction(db) {
            DataChanges
                .selectAll()
                .where { DataChanges.deviceId eq device }
                .count()
                .toInt()
        }

    private fun ResultRow.toRecord() =
        ChangeRecord(
            device = this[DataChanges.deviceId],
            at = this[DataChanges.at],
            step = this[DataChanges.step],
            attemptId = this[DataChanges.attemptId],
            actor = this[DataChanges.actor],
            outcome = ChangeRecord.Outcome.valueOf(this[DataChanges.outcome]),
            kind = this[DataChanges.kind],
            beforeDigest = this[DataChanges.beforeDigest],
            afterDigest = this[DataChanges.afterDigest],
            added = decodeList(this[DataChanges.added]),
            removed = decodeList(this[DataChanges.removed]),
            changed = decodeChanges(this[DataChanges.changed]),
            truncated = this[DataChanges.truncated] != 0,
            generation = this[DataChanges.generation],
        )

    private fun encodeList(items: List<String>): String = items.joinToString(SEP)

    private fun decodeList(raw: String): List<String> = if (raw.isEmpty()) emptyList() else raw.split(SEP)

    private fun encodeChanges(items: List<ChangeRecord.FieldChange>): String =
        items.joinToString(GROUP_SEP) { it.key + SEP + it.field + SEP + it.before + SEP + it.after }

    private fun decodeChanges(raw: String): List<ChangeRecord.FieldChange> {
        if (raw.isEmpty()) return emptyList()
        return raw.split(GROUP_SEP).mapNotNull { part ->
            val f = part.split(SEP)
            if (f.size < 4) null else ChangeRecord.FieldChange(f[0], f[1], f[2], f[3])
        }
    }

    private companion object {
        const val SEP = "\u001F"
        const val GROUP_SEP = "\u001E"
    }
}

// ============================================================================
// 每设备一份当前巡检数据
// ============================================================================

data class DeviceDataRow(
    val device: String,
    val kind: String,
    val payload: ByteArray,
    val fetchedAt: Long,
    val digest: String,
    val partial: Boolean,
) {
    override fun equals(other: Any?): Boolean =
        other is DeviceDataRow &&
            device == other.device &&
            kind == other.kind &&
            payload.contentEquals(other.payload) &&
            fetchedAt == other.fetchedAt &&
            digest == other.digest &&
            partial == other.partial

    override fun hashCode(): Int {
        var r = device.hashCode()
        r = 31 * r + kind.hashCode()
        r = 31 * r + payload.contentHashCode()
        r = 31 * r + fetchedAt.hashCode()
        r = 31 * r + digest.hashCode()
        r = 31 * r + partial.hashCode()
        return r
    }
}

class DeviceDataTable(
    private val db: Database,
) {
    fun upsert(row: DeviceDataRow) {
        transaction(db) {
            DeviceData.upsert {
                it[deviceId] = row.device
                it[kind] = row.kind
                it[payload] = row.payload
                it[fetchedAt] = row.fetchedAt
                it[digest] = row.digest
                it[partial] = if (row.partial) 1 else 0
            }
        }
    }

    fun read(
        device: String,
        kind: String,
    ): DeviceDataRow? =
        transaction(db) {
            DeviceData
                .selectAll()
                .where { DeviceData.deviceId eq device and (DeviceData.kind eq kind) }
                .map { it.toRow() }
                .singleOrNull()
        }

    fun readAll(device: String): List<DeviceDataRow> =
        transaction(db) {
            DeviceData
                .selectAll()
                .where { DeviceData.deviceId eq device }
                .orderBy(DeviceData.kind to SortOrder.ASC)
                .map { it.toRow() }
        }

    fun delete(
        device: String,
        kind: String,
    ): Int =
        transaction(db) {
            DeviceData.deleteWhere { DeviceData.deviceId eq device and (DeviceData.kind eq kind) }
        }

    fun delete(device: String): Int =
        transaction(db) {
            DeviceData.deleteWhere { DeviceData.deviceId eq device }
        }

    private fun ResultRow.toRow() =
        DeviceDataRow(
            device = this[DeviceData.deviceId],
            kind = this[DeviceData.kind],
            payload = this[DeviceData.payload],
            fetchedAt = this[DeviceData.fetchedAt],
            digest = this[DeviceData.digest],
            partial = this[DeviceData.partial] != 0,
        )
}
