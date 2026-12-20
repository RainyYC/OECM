/*
 * OECM — host.device
 * **设备表进库**（替换 `FileDeviceTable`）
 *
 * 行为与原文件实现逐条对齐（`list` 按 id 排序 / `create` 独家创建 / `delete` 返回"本来有没有"），
 * 但多了一条文件做不到的性质：**设备与它的当前数据/凭据在同一事务语义下**
 * （外键 CASCADE），不会出现"设备删了、数据目录还在"。
 */
package com.oecm.host.device

import com.oecm.host.store.DeviceRow
import com.oecm.host.store.DeviceTableDao
import com.oecm.host.store.SqliteStore
import java.time.Instant

class SqliteDeviceTable(
    private val store: SqliteStore,
    private val clock: java.time.Clock = java.time.Clock.systemUTC(),
) : DeviceTable {
    private val dao: DeviceTableDao get() = store.devices

    override fun list(): List<DeviceRecord> = dao.all().map { it.toRecord() }.sortedBy { it.id }

    override fun get(id: String): DeviceRecord? = dao.find(id)?.toRecord()

    override fun create(
        id: String,
        host: String,
        port: Int,
        fingerprint: String?,
        createdBy: String,
    ): DeviceCreateResult {
        require(DeviceTable.ID_PATTERN.matches(id)) {
            "设备 id 形状非法：$id（只允许字母数字下划线短横线，1..32 字符）"
        }
        require(createdBy.isNotBlank()) { "createdBy 不得为空（审计要能追到人）" }
        val row =
            DeviceRow(
                id = id,
                host = host,
                port = port,
                fingerprint = fingerprint,
                generation = 1,
                createdAt = clock.instant().toEpochMilli(),
                createdBy = createdBy,
            )
        val inserted = dao.insert(row) ?: return DeviceCreateResult.Exists(existing = get(id)!!)
        return DeviceCreateResult.Created(inserted.toRecord())
    }

    override fun delete(id: String): Boolean = dao.delete(id)

    override fun setFingerprint(
        id: String,
        fingerprint: String?,
    ): Boolean = dao.updateFingerprint(id, fingerprint)

    private fun DeviceRow.toRecord(): DeviceRecord =
        DeviceRecord(
            id = id,
            host = host,
            port = port,
            fingerprint = fingerprint,
            createdAt = Instant.ofEpochMilli(createdAt),
            createdBy = createdBy,
        )
}
