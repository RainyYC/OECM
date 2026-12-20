/*
 * OECM — host.store (test)
 * 完整拓扑节点/物理边持久化：整体替换、旧调用兼容、重开数据库仍在
 */
package com.oecm.host.store

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class NetworkTopologySchemaTest {
    @Test
    @DisplayName("节点/边随拓扑事务整体替换；默认参数仍兼容旧三表调用")
    fun replaceNodesAndLinksAtomically(
        @TempDir dir: Path,
    ) {
        val db = dir.resolve("oecm.db")
        val store = SqliteStore.open(db)
        assertEquals(3, store.schemaVersion())
        val meta = NetworkTopologyMetaRow(1, "d1", "v4.0.261230", 1000L, "r1")
        store.networkTopology.replace(
            meta,
            listOf(NetworkOxcRow("192.0.2.10", 272)),
            emptyList(),
            nodes =
                listOf(
                    NetworkTopologyNodeRow("192.0.2.10", "OXC", null),
                    NetworkTopologyNodeRow("192.0.2.21", "LEAF", "1"),
                    NetworkTopologyNodeRow("192.0.2.50", "SERVER", null),
                ),
            links =
                listOf(
                    NetworkTopologyLinkRow("192.0.2.21", "400GE1/0/1:1", "192.0.2.50", "eth0"),
                    NetworkTopologyLinkRow("192.0.2.10", "Shelf0-1-P1OM256-1(R01/T01)", "192.0.2.21", "400GE1/0/2:1"),
                ),
        )
        assertEquals(3, store.networkTopology.nodes().size)
        assertEquals(2, store.networkTopology.links().size)
        assertTrue(
            store.networkTopology.nodes().any {
                it.nodeId == "192.0.2.21" &&
                    it.role == "LEAF" &&
                    it.groupId == "1"
            },
        )

        // 旧调用（不传 nodes/links）仍可编译运行，并清空旧节点/边。
        store.networkTopology.replace(
            NetworkTopologyMetaRow(2, "d2", "v4.0.261230", 2000L, "r2"),
            listOf(NetworkOxcRow("192.0.2.10", 272)),
            emptyList(),
        )
        assertEquals(0, store.networkTopology.nodes().size)
        assertEquals(0, store.networkTopology.links().size)

        store.networkTopology.replace(
            NetworkTopologyMetaRow(3, "d3", "v4.0.261230", 3000L, "r3"),
            emptyList(),
            emptyList(),
            nodes = listOf(NetworkTopologyNodeRow("192.0.2.31", "SPINE", "2")),
            links = listOf(NetworkTopologyLinkRow("192.0.2.31", "400GE1/0/4:1", "192.0.2.22", "400GE1/0/5:1")),
        )
    }

    @Test
    @DisplayName("重新打开数据库后完整节点/边仍可读")
    fun reopenKeepsFullTopology(
        @TempDir dir: Path,
    ) {
        val db = dir.resolve("oecm.db")
        val store = SqliteStore.open(db)
        store.networkTopology.replace(
            NetworkTopologyMetaRow(1, "d1", "v4.0.261230", 1000L, "r1"),
            emptyList(),
            emptyList(),
            nodes = listOf(NetworkTopologyNodeRow("192.0.2.21", "LEAF", "1")),
            links = listOf(NetworkTopologyLinkRow("192.0.2.21", "400GE1/0/1:1", "192.0.2.50", "eth0")),
        )
        val reopened = SqliteStore.open(db)
        assertEquals(listOf("192.0.2.21"), reopened.networkTopology.nodes().map { it.nodeId })
        assertEquals(
            listOf(NetworkTopologyLinkRow("192.0.2.21", "400GE1/0/1:1", "192.0.2.50", "eth0")),
            reopened.networkTopology.links(),
        )
    }
}
