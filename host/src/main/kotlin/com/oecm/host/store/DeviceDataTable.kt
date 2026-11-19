/*
 * OECM — host
 * **每设备一份当前巡检数据**（按 `device + kind` 唯一）
 *
 * ============================================================================
 * 【为什么是"覆盖写"而不是"追加"】
 *
 *   这是**当前值**：一台设备、一类数据、只有一份。历史在 `data_changes` 里。
 *   两者职责严格分开：
 *     · 本表 = "现在是什么"（永远只有一行）
 *     · 变更表 = "怎么变成现在这样的"
 *
 * 【payload 为什么是 BLOB】
 *
 *   本层不做领域序列化 —— 它属于 app（数据类是 `DeviceSnapshot` 的一部分，
 *   host 不该认识巡检模型）。这里只保证"字节进、字节出 + 摘要 + 时间戳"，
 *   编码方式由调用方决定（见 app 侧的 `DeviceDataCodec`）。
 * ============================================================================
 */
package com.oecm.host.store

import org.jdbi.v3.core.Handle
import org.jdbi.v3.core.Jdbi

/** 一类数据的当前值。 */
data class DeviceDataRow(
    val device: String,
    val kind: String,
    val payload: ByteArray,
    /** 这一类数据**实际取自设备**的时刻（不是写入时刻）。 */
    val fetchedAt: Long,
    val digest: String,
    /** 取到了但 `missingPaths` 非空 ⇒ true（"取到了"与"取全了"是两件事）。 */
    val partial: Boolean,
) {
    // ByteArray 的 equals/hashCode 默认按引用比较，data class 自动生成的不适用
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DeviceDataRow) return false
        return device == other.device && kind == other.kind &&
            payload.contentEquals(other.payload) && fetchedAt == other.fetchedAt &&
            digest == other.digest && partial == other.partial
    }

    override fun hashCode(): Int {
        var result = device.hashCode()
        result = 31 * result + kind.hashCode()
        result = 31 * result + payload.contentHashCode()
        result = 31 * result + fetchedAt.hashCode()
        result = 31 * result + digest.hashCode()
        result = 31 * result + partial.hashCode()
        return result
    }
}

class DeviceDataTable(private val jdbi: Jdbi) {

    /** 覆盖写该 kind。不存在则插入。 */
    fun upsert(row: DeviceDataRow) = jdbi.open().use { upsert(it, row) }

    /** 在**调用方的事务**里覆盖写（Handle 必须由事务方传入，理由见 ChangeLog.append）。 */
    fun upsert(h: Handle, row: DeviceDataRow) {
        run {
            h.createUpdate(
                """
                INSERT INTO device_data (device, kind, payload, fetched_at, digest, partial)
                VALUES (:device, :kind, :payload, :fetchedAt, :digest, :partial)
                ON CONFLICT(device, kind) DO UPDATE SET
                  payload = excluded.payload,
                  fetched_at = excluded.fetched_at,
                  digest = excluded.digest,
                  partial = excluded.partial
                """.trimIndent(),
            )
                .bind("device", row.device)
                .bind("kind", row.kind)
                .bind("payload", row.payload)
                .bind("fetchedAt", row.fetchedAt)
                .bind("digest", row.digest)
                .bind("partial", if (row.partial) 1 else 0)
                .execute()
        }
    }

    /** 读一类数据；不存在 ⇒ null（**"从未取过"与"取到了空值"必须可区分**）。 */
    fun read(device: String, kind: String): DeviceDataRow? =
        jdbi.open().use { read(it, device, kind) }

    fun read(h: Handle, device: String, kind: String): DeviceDataRow? {
        return h.createQuery("SELECT * FROM device_data WHERE device = :device AND kind = :kind")
                .bind("device", device)
                .bind("kind", kind)
                .map { rs, _ ->
                    DeviceDataRow(
                        device = rs.getString("device"),
                        kind = rs.getString("kind"),
                        payload = rs.getBytes("payload"),
                        fetchedAt = rs.getLong("fetched_at"),
                        digest = rs.getString("digest"),
                        partial = rs.getInt("partial") != 0,
                    )
                }
                .findOne()
                .orElse(null)
        }

    /** 读一台设备的全部类别（面板"数据时刻"用）。 */
    fun readAll(device: String): List<DeviceDataRow> =
        jdbi.open().use { h ->
            h.createQuery("SELECT * FROM device_data WHERE device = :device ORDER BY kind")
                .bind("device", device)
                .map { rs, _ ->
                    DeviceDataRow(
                        device = rs.getString("device"),
                        kind = rs.getString("kind"),
                        payload = rs.getBytes("payload"),
                        fetchedAt = rs.getLong("fetched_at"),
                        digest = rs.getString("digest"),
                        partial = rs.getInt("partial") != 0,
                    )
                }
                .list()
        }

    /** 删掉一台设备的全部数据（删设备时调用）。 */
    fun delete(device: String): Int =
        jdbi.open().use { h ->
            h.createUpdate("DELETE FROM device_data WHERE device = :device")
                .bind("device", device)
                .execute()
        }
}
