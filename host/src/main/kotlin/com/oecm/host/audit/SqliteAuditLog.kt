/*
 * OECM — host.audit
 * **审计进库**（`audit_events`）——替换文件追加日志
 *
 * ============================================================================
 * 【为什么进库，而不是继续写文件】
 *
 *   产品裁定：**不要文件日志**。技术上还有一条更强的理由：
 *
 *   · 写操作要"审计与业务**同一事务**"——文件日志做不到（写完文件、事务回滚 ⇒ 审计撒谎）；
 *   · 库内追加 + 唯一序号天然是"单写者、有序"，与文件的 `O_APPEND` 是同一类保证；
 *   · 取证要**按主体/动作/时间查**，文件只能顺序扫。
 *
 *   ⚠️ 诚实边界：库内哈希链**防不了整库重写**。真要取证强度，需要外部锚点
 *      （定期把链尾摘要签出/存档）。这一点写在 `verifyIntegrity` 的注释里，不假装。
 *
 * ============================================================================
 * 【链怎么算】
 *
 *   复用 `AuditCodec.chainHash(record, prev)`：与文件实现**同一套算法**，
 *   所以两种实现的历史可以互相校验（迁移期/对照测试用得上）。
 *   序号仍由本实现分配（入参 `seq` 被忽略），因为序号连续性是篡改检测的一部分。
 * ============================================================================
 */
package com.oecm.host.audit

import com.oecm.host.store.AuditEvents
import com.oecm.host.store.SqliteStore
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction

/**
 * 库内审计日志。
 *
 * ⚠️ `snapshot()` 会读全表：它给**测试与取证导出**用，不在请求路径上。
 *    请求路径只走 [append]（单条插入 + 一次查询取链尾）。
 */
class SqliteAuditLog(
    private val store: SqliteStore,
) : AuditLog {
    private val lock = Any()

    override fun append(record: AuditRecord): AuditRecord =
        synchronized(lock) {
            transaction(store.db) {
                val last =
                    AuditEvents
                        .selectAll()
                        .orderBy(AuditEvents.seq to SortOrder.DESC)
                        .limit(1)
                        .map { it[AuditEvents.seq] to it[AuditEvents.hash] }
                        .singleOrNull()

                val nextSeq = (last?.first ?: 0L) + 1L
                val stamped = record.withSeq(nextSeq)
                val prevHash = last?.second ?: GENESIS
                val hash = AuditCodec.chainHash(stamped, prevHash)

                AuditEvents.insert {
                    it[seq] = nextSeq
                    it[at] = stamped.at.toString()
                    it[actor] = stamped.actor.subject.id
                    it[sessionId] = stamped.actor.sessionId
                    it[rpcMessageId] = stamped.actor.rpcMessageId
                    it[action] = stamped.action
                    it[result] = stamped.result
                    it[subject] = null
                    it[detail] = encodeDetail(stamped.detail)
                    it[this.prevHash] = prevHash
                    it[this.hash] = hash
                }
                stamped
            }
        }

    override fun snapshot(): List<AuditRecord> =
        transaction(store.db) {
            AuditEvents.selectAll().orderBy(AuditEvents.seq to SortOrder.ASC).map { row ->
                AuditRecord(
                    seq = row[AuditEvents.seq],
                    at = java.time.Instant.parse(row[AuditEvents.at]),
                    actor =
                        Actor(
                            subjectOf(row[AuditEvents.actor]),
                            row[AuditEvents.sessionId],
                            row[AuditEvents.rpcMessageId],
                        ),
                    action = row[AuditEvents.action],
                    result = row[AuditEvents.result],
                    detail = decodeDetail(row[AuditEvents.detail]),
                )
            }
        }

    override val size: Int
        get() = transaction(store.db) { AuditEvents.selectAll().count().toInt() }

    /**
     * 校验库内链。
     *
     * ⚠️ 它只能证明"库里的链自洽" —— 整库被重写（连同链一起）时它**发现不了**。
     *    这条边界必须说清，不能让 `OK` 被当成安全声明。
     */
    override fun verifyIntegrity(): TamperReport =
        transaction(store.db) {
            var prev = GENESIS
            var expectedSeq = 1L
            val rows = AuditEvents.selectAll().orderBy(AuditEvents.seq to SortOrder.ASC).toList()
            rows.forEachIndexed { i, row ->
                val seq = row[AuditEvents.seq]
                if (seq != expectedSeq) return@transaction TamperReport(i + 1, "序号不连续：期望 $expectedSeq 实际 $seq")
                val stored = row[AuditEvents.hash]
                val storedPrev = row[AuditEvents.prevHash] ?: GENESIS
                if (storedPrev != prev) return@transaction TamperReport(i + 1, "链断：第 $seq 条的 prev 与前一条的 hash 不符")
                val rebuilt =
                    AuditCodec.chainHash(
                        AuditRecord(
                            seq = seq,
                            at = java.time.Instant.parse(row[AuditEvents.at]),
                            actor =
                                Actor(
                                    subjectOf(row[AuditEvents.actor]),
                                    row[AuditEvents.sessionId],
                                    row[AuditEvents.rpcMessageId],
                                ),
                            action = row[AuditEvents.action],
                            result = row[AuditEvents.result],
                            detail = decodeDetail(row[AuditEvents.detail]),
                        ),
                        prev,
                    )
                if (rebuilt != stored) return@transaction TamperReport(i + 1, "内容被改：第 $seq 条的 hash 与重算不符")
                prev = stored
                expectedSeq += 1
            }
            TamperReport.OK
        }

    /**
     * 把落盘的 `subject.id` 还原成主体。
     *
     * ⚠️ 必须用 [Subject.parseOrNull]（`"system:x"` → `System("x")`），
     *    不能直接 `Subject.System(id)` —— 那会得到 `system:system:x`，
     *    链哈希随之不符（我们踩过：校验报"内容被改"，其实是自己的往返不对称）。
     */
    private fun subjectOf(id: String): Subject =
        Subject.parseOrNull(id) ?: throw IllegalStateException("审计行里的主体无法解析：$id")

    // 详情用 US/RS 分隔：值里可能出现逗号、等号、换行
    private fun encodeDetail(detail: Map<String, String>): String =
        detail.entries.joinToString("\u001E") { it.key + "\u001F" + it.value }

    private fun decodeDetail(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        return raw
            .split("\u001E")
            .mapNotNull { part ->
                val i = part.indexOf('\u001F')
                if (i < 0) null else part.substring(0, i) to part.substring(i + 1)
            }.toMap()
    }

    private companion object {
        const val GENESIS = "0000000000000000000000000000000000000000000000000000000000000000"
    }
}
