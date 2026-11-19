/*
 * OECM — host
 * **变化记录**（每次巡检刷新设备数据，追加一条）
 *
 * ============================================================================
 * 【它回答什么问题】
 *
 *   · "刚才那一步改了什么？"                   ⇒ 直接读
 *   · "结论为什么从 PASS 变成 FAIL？"          ⇒ 看最后几条
 *   · "这台设备今天被谁刷新过几次？"           ⇒ 按 device+at 聚合
 *
 * 【它不回答什么】
 *
 *   · "重建三天前 10:03 的完整数据状态" —— 那需要"基线 + 连续 diff"，
 *     中间有缺口（重启/清理）就会失真。本轮**不做重放**，只做"变了什么"。
 *     要重放时，再加定期 checkpoint（这是有意的边界，不是遗漏）。
 *
 * ============================================================================
 * 【为什么不进审计日志】
 *
 *   审计日志是"谁做了什么"（哈希链、每次完整性校验要读全文件）；把每次巡检的
 *   几千条字段变化塞进去，会把完整性校验拖垮，也让两种信息互相污染。
 *   ⇒ 变化记录独立成表；审计里只留一条摘要（含 digest 对比）。
 * ============================================================================
 */
package com.oecm.host.store

import org.jdbi.v3.core.Handle
import org.jdbi.v3.core.Jdbi

/** 变化记录。字段含义见 [ChangeLog] 的说明。 */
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
) {
    enum class Outcome { OK, PARTIAL, FAILED }

    data class FieldChange(val key: String, val field: String, val before: String, val after: String)

    val countAdded: Int get() = added.size
    val countRemoved: Int get() = removed.size
    val countChanged: Int get() = changed.size

    /** 一句话摘要（进审计日志用）：`+3 −1 ~47 ab12→cd34`。 */
    fun summary(): String =
        "device=$device step=$step kind=$kind outcome=${outcome.name.lowercase()} " +
            "+$countAdded -$countRemoved ~$countChanged " +
            "digest=${beforeDigest ?: "(none)"}→${afterDigest ?: "(unchanged)"}" +
            (if (truncated) " truncated=true" else "")
}

class ChangeLog(private val jdbi: Jdbi) {

    /**
     * 追加一条。返回自增 id。
     *
     * ⚠️ 唯一索引 `(attempt_id, kind)`：同一 attempt 的同一类数据只允许一条。
     *    一次重试若重复写入，会**抛异常**而不是静默再多一条 —— 让"变化发生了两次"
     *    这种假象无法产生。（调用方在事务里，异常即整体回滚。）
     */
    fun append(record: ChangeRecord): Long = jdbi.open().use { append(it, record) }

    /**
     * 在**调用方的事务**里追加。
     *
     * ⚠️⚠️ 这是本类最容易被写错的地方：如果内部自己 `open()`，它会用**另一条连接**，
     *    于是"事务回滚"管不到它 —— 测试里出现的现象是"数据回滚了、记录还在"（或反之）。
     *    JDBI 的 Handle 是连接的载体，必须由事务方传进来。
     */
    fun append(h: Handle, record: ChangeRecord): Long {
            return h.createUpdate(
                """
                INSERT INTO data_changes
                  (device, at, step, attempt_id, actor, outcome, kind,
                   before_digest, after_digest, added, removed, changed,
                   n_added, n_removed, n_changed, truncated)
                VALUES
                  (:device, :at, :step, :attemptId, :actor, :outcome, :kind,
                   :beforeDigest, :afterDigest, :added, :removed, :changed,
                   :nAdded, :nRemoved, :nChanged, :truncated)
                """.trimIndent(),
            )
                .bind("device", record.device)
                .bind("at", record.at)
                .bind("step", record.step)
                .bind("attemptId", record.attemptId)
                .bind("actor", record.actor)
                .bind("outcome", record.outcome.name)
                .bind("kind", record.kind)
                .bind("beforeDigest", record.beforeDigest)
                .bind("afterDigest", record.afterDigest)
                .bind("added", encodeList(record.added))
                .bind("removed", encodeList(record.removed))
                .bind("changed", encodeChanges(record.changed))
                .bind("nAdded", record.countAdded)
                .bind("nRemoved", record.countRemoved)
                .bind("nChanged", record.countChanged)
                .bind("truncated", if (record.truncated) 1 else 0)
                .executeAndReturnGeneratedKeys("id")
                .mapTo(Long::class.java)
                .one()
    }

    /** 某设备最近 [limit] 条（按时间倒序）。 */
    fun recent(device: String, limit: Int = 50): List<ChangeRecord> =
        jdbi.open().use { recent(it, device, limit) }

    fun recent(h: Handle, device: String, limit: Int = 50): List<ChangeRecord> {
            return h.createQuery(
                "SELECT * FROM data_changes WHERE device = :device ORDER BY at DESC, id DESC LIMIT :limit",
            )
                .bind("device", device)
                .bind("limit", limit)
                .map { rs, _ -> fromRow(rs) }
                .list()
    }

    /** 某设备在 [sinceMillis] 之后的变化（按时间正序，用于"数据是怎么变成现在这样的"）。 */
    fun since(device: String, sinceMillis: Long): List<ChangeRecord> =
        jdbi.open().use { since(it, device, sinceMillis) }

    fun since(h: Handle, device: String, sinceMillis: Long): List<ChangeRecord> {
            return h.createQuery(
                "SELECT * FROM data_changes WHERE device = :device AND at >= :since ORDER BY at, id",
            )
                .bind("device", device)
                .bind("since", sinceMillis)
                .map { rs, _ -> fromRow(rs) }
                .list()
    }

    fun countFor(device: String): Int =
        jdbi.open().use { h ->
            h.createQuery("SELECT COUNT(*) FROM data_changes WHERE device = :device")
                .bind("device", device)
                .mapTo(Int::class.java)
                .one()
        }

    private fun fromRow(rs: java.sql.ResultSet): ChangeRecord = ChangeRecord(
        device = rs.getString("device"),
        at = rs.getLong("at"),
        step = rs.getString("step"),
        attemptId = rs.getString("attempt_id"),
        actor = rs.getString("actor"),
        outcome = ChangeRecord.Outcome.valueOf(rs.getString("outcome")),
        kind = rs.getString("kind"),
        beforeDigest = rs.getString("before_digest"),
        afterDigest = rs.getString("after_digest"),
        added = decodeList(rs.getString("added")),
        removed = decodeList(rs.getString("removed")),
        changed = decodeChanges(rs.getString("changed")),
        truncated = rs.getInt("truncated") != 0,
    )

    /**
     * 列表编码：用 **US（0x1F）** 分隔，不用逗号 —— 设备返回的字符串里可能有逗号
     * （`"a,b"` 这种口名少见但合法），用逗号会把一条劈成两条。
     */
    private fun encodeList(items: List<String>): String = items.joinToString(SEP)

    private fun decodeList(raw: String): List<String> =
        if (raw.isEmpty()) emptyList() else raw.split(SEP)

    /** `key\u001Ffield\u001Fbefore\u001Fafter` 一组，组间用 RS（0x1E）。 */
    private fun encodeChanges(items: List<ChangeRecord.FieldChange>): String =
        items.joinToString(GROUP_SEP) { it.key + SEP + it.field + SEP + it.before + SEP + it.after }

    private fun decodeChanges(raw: String): List<ChangeRecord.FieldChange> {
        if (raw.isEmpty()) return emptyList()
        return raw.split(GROUP_SEP).mapNotNull { part ->
            val f = part.split(SEP)
            if (f.size < 4) return@mapNotNull null
            ChangeRecord.FieldChange(f[0], f[1], f[2], f[3])
        }
    }

    private companion object {
        const val SEP = "\u001F"
        const val GROUP_SEP = "\u001E"
    }
}
