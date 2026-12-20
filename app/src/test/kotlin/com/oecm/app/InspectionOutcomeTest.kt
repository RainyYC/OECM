package com.oecm.app

import com.oecm.host.store.DeviceRow
import com.oecm.host.store.OutcomeRow
import com.oecm.host.store.SqliteStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** 结论快照：回答"上周三这台设备判过 PASS 吗"，且**不随设备删除消失**。 */
class InspectionOutcomeTest {
    private fun seed(dir: Path): SqliteStore =
        SqliteStore.open(dir.resolve("oecm.db")).also {
            it.devices.insert(DeviceRow("DEV1", "10.0.0.1", 830, null, 1, 1L, "t"))
        }

    private fun row(
        verdict: String,
        at: Long,
    ) = OutcomeRow(
        deviceId = "DEV1",
        generation = 1,
        at = at,
        pass = if (verdict == "PASS") 10 else 2,
        fail = if (verdict == "PASS") 0 else 3,
        dataMissing = 0,
        notRun = 0,
        verdict = verdict,
        rulesDigest = "sha256:abc",
        inputsDigest = "d1,d2",
        actor = "operator",
        reason = null,
    )

    @Test
    @DisplayName("★ 按时间倒序取回：最近的那次判定在最前")
    fun recentFirst(
        @TempDir dir: Path,
    ) {
        val s = seed(dir)
        s.outcomes.append(row("FAIL", 1000))
        s.outcomes.append(row("PASS", 2000))
        assertEquals(listOf("PASS", "FAIL"), s.outcomes.recent("DEV1").map { it.verdict })
    }

    @Test
    @DisplayName("★★ 删设备**不删**结论快照（历史要活过设备）")
    fun survivesDeviceDeletion(
        @TempDir dir: Path,
    ) {
        val s = seed(dir)
        s.outcomes.append(row("PASS", 1000))
        s.devices.delete("DEV1")
        assertEquals(1, s.outcomes.recent("DEV1").size, "历史必须还在")
        assertTrue(s.devices.all().isEmpty(), "设备确实删了")
    }
}
