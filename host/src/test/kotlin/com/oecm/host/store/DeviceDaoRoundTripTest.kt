package com.oecm.host.store

import com.oecm.host.device.SqliteDeviceTable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** "先写库、再装配进程、再看得到" —— 这条断掉会让所有夹具静默失效。 */
class DeviceDaoRoundTripTest {
    @Test
    @DisplayName("★★ 写入后**重开**同一个文件仍能读到（跨连接/跨进程语义）")
    fun writtenDeviceSurvivesReopen(
        @TempDir dir: Path,
    ) {
        val path = dir.resolve("oecm.db")
        SqliteDeviceTable(SqliteStore.open(path)).create("managed", "10.1.2.3", 830, "SHA256:x", "test")
        val again = SqliteDeviceTable(SqliteStore.open(path))
        assertEquals(listOf("managed"), again.list().map { it.id })
    }
}
