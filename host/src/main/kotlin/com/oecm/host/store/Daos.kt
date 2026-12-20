/*
 * OECM — host.store
 * 设备 / 凭据 / 结论快照三张表的 DAO（Exposed）
 *
 * ⚠️ 这一层**不**做领域判断（不决定"能不能加设备"）—— 它只负责存取。
 *    业务规则仍在 app 侧，保持"存储薄、规则集中"。
 */
package com.oecm.host.store

import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update

/** 设备表的一行（与 `host.device.DeviceRecord` 同形，但**不**依赖它：host.store 保持底层）。 */
data class DeviceRow(
    val id: String,
    val host: String,
    val port: Int,
    val fingerprint: String?,
    val generation: Int,
    val createdAt: Long,
    val createdBy: String,
)

class DeviceTableDao(
    private val db: Database,
) {
    fun all(): List<DeviceRow> =
        transaction(db) {
            Devices.selectAll().orderBy(Devices.createdAt to SortOrder.ASC).map { it.toRow() }
        }

    fun find(id: String): DeviceRow? =
        transaction(db) {
            Devices
                .selectAll()
                .where { Devices.id eq id }
                .map { it.toRow() }
                .singleOrNull()
        }

    /**
     * 插入一台设备；已存在 ⇒ null（**由调用方决定**是不是 409）。
     *
     * ⚠️ 用"查一次再插"会有竞态 —— 这里靠 `Devices.id` 的主键约束兜底：
     *    并发插入时第二个会抛约束异常，调用方转成"已存在"。
     */
    fun insert(row: DeviceRow): DeviceRow? =
        transaction(db) {
            val exists = Devices.selectAll().where { Devices.id eq row.id }.any()
            if (exists) return@transaction null
            Devices.insert {
                it[id] = row.id
                it[host] = row.host
                it[port] = row.port
                it[fingerprint] = row.fingerprint
                it[generation] = row.generation
                it[createdAt] = row.createdAt
                it[createdBy] = row.createdBy
            }
            row
        }

    fun updateFingerprint(
        id: String,
        fingerprint: String?,
    ): Boolean =
        transaction(db) {
            Devices.update({ Devices.id eq id }) { it[Devices.fingerprint] = fingerprint } > 0
        }

    /** 删设备；CASCADE 负责清当前数据与凭据（历史表**不**跟着删）。 */
    fun delete(id: String): Boolean =
        transaction(db) {
            Devices.deleteWhere { Devices.id eq id } > 0
        }

    private fun ResultRow.toRow() =
        DeviceRow(
            id = this[Devices.id],
            host = this[Devices.host],
            port = this[Devices.port],
            fingerprint = this[Devices.fingerprint],
            generation = this[Devices.generation],
            createdAt = this[Devices.createdAt],
            createdBy = this[Devices.createdBy],
        )
}

/** 一条**密文**凭据。明文永不经过这一层以外的任何地方。 */
data class CredentialRow(
    val deviceId: String,
    val keyId: String,
    val secret: ByteArray,
    val updatedAt: Long,
) {
    override fun equals(other: Any?): Boolean =
        other is CredentialRow &&
            deviceId == other.deviceId &&
            keyId == other.keyId &&
            secret.contentEquals(other.secret) &&
            updatedAt == other.updatedAt

    override fun hashCode(): Int =
        (((deviceId.hashCode() * 31 + keyId.hashCode()) * 31 + secret.contentHashCode()) * 31) + updatedAt.hashCode()
}

class CredentialDao(
    private val db: Database,
) {
    fun find(deviceId: String): CredentialRow? =
        transaction(db) {
            DeviceCredentials
                .selectAll()
                .where { DeviceCredentials.deviceId eq deviceId }
                .map {
                    CredentialRow(
                        it[DeviceCredentials.deviceId],
                        it[DeviceCredentials.keyId],
                        it[DeviceCredentials.secret],
                        it[DeviceCredentials.updatedAt],
                    )
                }.singleOrNull()
        }

    /** 覆盖写（一台设备一份凭据）。 */
    fun upsert(row: CredentialRow) {
        transaction(db) {
            val exists =
                DeviceCredentials
                    .selectAll()
                    .where { DeviceCredentials.deviceId eq row.deviceId }
                    .any()
            if (exists) {
                DeviceCredentials.update({ DeviceCredentials.deviceId eq row.deviceId }) {
                    it[keyId] = row.keyId
                    it[secret] = row.secret
                    it[updatedAt] = row.updatedAt
                }
            } else {
                DeviceCredentials.insert {
                    it[deviceId] = row.deviceId
                    it[keyId] = row.keyId
                    it[secret] = row.secret
                    it[updatedAt] = row.updatedAt
                }
            }
        }
    }

    /** 全部凭据行（启动装载用；**只含密文**）。 */
    fun all(): List<CredentialRow> =
        transaction(db) {
            DeviceCredentials.selectAll().map {
                CredentialRow(
                    it[DeviceCredentials.deviceId],
                    it[DeviceCredentials.keyId],
                    it[DeviceCredentials.secret],
                    it[DeviceCredentials.updatedAt],
                )
            }
        }

    fun ids(): List<String> =
        transaction(db) {
            DeviceCredentials.selectAll().map { it[DeviceCredentials.deviceId] }
        }

    fun delete(deviceId: String): Boolean =
        transaction(db) {
            DeviceCredentials.deleteWhere { DeviceCredentials.deviceId eq deviceId } > 0
        }
}

/** 结论快照：只存"判定 + 依据摘要"，不存完整报告。 */
data class OutcomeRow(
    val deviceId: String,
    val generation: Int,
    val at: Long,
    val pass: Int,
    val fail: Int,
    val dataMissing: Int,
    val notRun: Int,
    val verdict: String,
    val rulesDigest: String,
    val inputsDigest: String,
    val actor: String,
    val reason: String?,
)

class OutcomeDao(
    private val db: Database,
) {
    fun append(row: OutcomeRow): Long =
        transaction(db) {
            InspectionOutcomes.insert {
                it[deviceId] = row.deviceId
                it[generation] = row.generation
                it[at] = row.at
                it[pass] = row.pass
                it[fail] = row.fail
                it[dataMissing] = row.dataMissing
                it[notRun] = row.notRun
                it[verdict] = row.verdict
                it[rulesDigest] = row.rulesDigest
                it[inputsDigest] = row.inputsDigest
                it[actor] = row.actor
                it[reason] = row.reason
            } get InspectionOutcomes.id
        }

    /** 某设备最近 [limit] 条（倒序）。 */
    fun recent(
        deviceId: String,
        limit: Int = 50,
    ): List<OutcomeRow> =
        transaction(db) {
            InspectionOutcomes
                .selectAll()
                .where { InspectionOutcomes.deviceId eq deviceId }
                .orderBy(InspectionOutcomes.at to SortOrder.DESC)
                .limit(limit)
                .map {
                    OutcomeRow(
                        it[InspectionOutcomes.deviceId],
                        it[InspectionOutcomes.generation],
                        it[InspectionOutcomes.at],
                        it[InspectionOutcomes.pass],
                        it[InspectionOutcomes.fail],
                        it[InspectionOutcomes.dataMissing],
                        it[InspectionOutcomes.notRun],
                        it[InspectionOutcomes.verdict],
                        it[InspectionOutcomes.rulesDigest],
                        it[InspectionOutcomes.inputsDigest],
                        it[InspectionOutcomes.actor],
                        it[InspectionOutcomes.reason],
                    )
                }
        }
}
