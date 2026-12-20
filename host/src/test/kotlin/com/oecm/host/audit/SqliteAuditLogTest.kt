package com.oecm.host.audit

import com.oecm.host.store.SqliteStore
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.update
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant

/** 库内审计：序号连续、链自洽、被改能被发现、重开进程仍在（比文件实现多出的那条）。 */
class SqliteAuditLogTest {
    private fun rec(
        action: String,
        detail: Map<String, String> = emptyMap(),
    ): AuditRecord =
        AuditRecord(
            at = Instant.ofEpochMilli(1000),
            actor = Actor(Subject.System("operator")),
            action = action,
            result = "ok",
            detail = detail,
        )

    @Test
    @DisplayName("★ 追加两条：序号连续、快照可读回")
    fun appendAndSnapshot(
        @TempDir dir: Path,
    ) {
        val log = SqliteAuditLog(SqliteStore.open(dir.resolve("oecm.db")))
        log.append(rec("device.create", mapOf("device" to "oxc-a")))
        log.append(rec("device.delete"))
        assertEquals(2, log.size)
        val snap = log.snapshot()
        assertEquals(listOf(1L, 2L), snap.map { it.seq })
        assertEquals("oxc-a", snap[0].detail["device"])
        assertEquals(TamperReport.OK, log.verifyIntegrity())
    }

    @Test
    @DisplayName("★★ 重开进程：审计仍在（文件实现能做到，但库实现必须同样做到）")
    fun survivesReopen(
        @TempDir dir: Path,
    ) {
        val path = dir.resolve("oecm.db")
        SqliteAuditLog(SqliteStore.open(path)).append(rec("device.create"))
        val again = SqliteAuditLog(SqliteStore.open(path))
        assertEquals(1, again.size)
        assertEquals("device.create", again.snapshot().single().action)
        assertEquals(TamperReport.OK, again.verifyIntegrity())
    }

    @Test
    @DisplayName("★★ 改内容 ⇒ 校验必须发现（链的存在意义）")
    fun tamperIsDetected(
        @TempDir dir: Path,
    ) {
        val store = SqliteStore.open(dir.resolve("oecm.db"))
        val log = SqliteAuditLog(store)
        log.append(rec("device.create"))
        log.append(rec("device.delete"))
        org.jetbrains.exposed.sql.transactions.transaction(store.db) {
            com.oecm.host.store.AuditEvents.update({ com.oecm.host.store.AuditEvents.seq eq 1L }) {
                it[com.oecm.host.store.AuditEvents.action] = "device.create.forged"
            }
        }
        val report = log.verifyIntegrity()
        assertNotEquals(TamperReport.OK, report, "改过内容还报 OK ⇒ 链是摆设")
        assertEquals(1, report.firstBadLine)
    }
}
