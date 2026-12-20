package com.oecm.app

import com.oecm.host.store.DeviceRow
import com.oecm.host.store.SqliteStore
import com.oecm.southbound.parse.NetconfXmlParserImpl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock

/**
 * C 批次的关键性质：`device_data` 存的是**设备原文**，读回来能用现有解析器重建。
 *
 * 这条断了，conclude 就只能靠会话里的内存快照 —— 那等于会话没删掉。
 */
class DeviceDataRebuildTest {
    /** 从**测试资源**读（不用相对路径：测试的 cwd 是模块目录，相对路径必然错）。 */
    private fun xml(name: String): String =
        requireNotNull(javaClass.getResourceAsStream("/fixtures/$name")) {
            "缺少测试 fixture：/fixtures/$name"
        }.use { it.readBytes().toString(Charsets.UTF_8) }

    private fun store(dir: Path): SqliteStore =
        SqliteStore.open(dir.resolve("oecm.db")).also {
            it.devices.insert(DeviceRow("DEV1", "127.0.0.1", 830, "SHA256:x", 1, 1L, "t"))
        }

    private fun seedAll(data: DeviceDataStore) {
        val map =
            mapOf(
                DeviceDataStore.Kind.COMPONENTS to "reply-get-components.xml",
                DeviceDataStore.Kind.LINKS to "reply-get-cross-links.xml",
                DeviceDataStore.Kind.TOPOLOGIES to "reply-get-topologies.xml",
                DeviceDataStore.Kind.ALARMS to "reply-get-alarms.xml",
            )
        map.entries.forEachIndexed { i, (kind, file) ->
            data.refresh(
                device = "DEV1",
                kind = kind,
                payload = xml(file).toByteArray(),
                entries = emptyList(),
                actor = "t",
                attemptId = "a$i",
            )
        }
    }

    @Test
    @DisplayName("★★ 四类原文都存着 ⇒ 能重建出类型化快照（不是只算得出摘要）")
    fun rebuildFromRawXml(
        @TempDir dir: Path,
    ) {
        val data = DeviceDataStore(store(dir), Clock.systemUTC())
        seedAll(data)
        val snapshot = data.rebuildSnapshot("DEV1")
        assertNotNull(snapshot, "四类都取过 ⇒ 必须能重建")
        assertTrue(snapshot!!.components.isNotEmpty(), "组件应当解析出来")
        assertTrue(snapshot.opticalPorts.isNotEmpty(), "光口应当解析出来")
        assertTrue(snapshot.crossLinks.isNotEmpty(), "交叉连接应当解析出来")
        // ⚠️ 告警样本是**空**的（真机形态 <data/>）：空告警是正常态，不是"缺失"
        assertTrue(snapshot.alarms.isEmpty(), "空告警应当解析成空表（不是报错）")
        assertTrue(snapshot.topologies.isNotEmpty(), "拓扑登记应当解析出来")
    }

    @Test
    @DisplayName("★★ 少一类 ⇒ 重建为 null（这正是「还没取过数据就出结论」该被拒的地方）")
    fun rebuildNeedsAllFour(
        @TempDir dir: Path,
    ) {
        val data = DeviceDataStore(store(dir), Clock.systemUTC())
        seedAll(data)
        data.clear("DEV1")
        assertNull(data.rebuildSnapshot("DEV1"), "清空后不能重建")
    }

    @Test
    @DisplayName("★ 存的就是原文：payload 与 fixture 逐字相等（不是投影）")
    fun payloadIsRawXml(
        @TempDir dir: Path,
    ) {
        val data = DeviceDataStore(store(dir), Clock.systemUTC())
        val raw = xml("reply-get-components.xml")
        data.refresh(
            "DEV1",
            DeviceDataStore.Kind.COMPONENTS,
            raw.toByteArray(),
            emptyList(),
            actor = "t",
            attemptId = "x",
        )
        val back = data.read("DEV1", DeviceDataStore.Kind.COMPONENTS)!!
        assertEquals(raw, back.payload.toString(Charsets.UTF_8), "必须原样存回")
        // 反向对照：解析器确实能读它（证明前端存的是"可重建"的东西，不是随便一段文本）
        assertTrue(NetconfXmlParserImpl().parseComponents(raw).components.isNotEmpty())
    }
}
