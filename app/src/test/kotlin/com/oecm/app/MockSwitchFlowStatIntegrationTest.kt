/*
 * OECM — app (test)
 * 真实 mock-device 交换机 SSH fleet → 生产 SshSwitchCliSessionFactory → SwitchPortCliParser
 * → SwitchPortLoadViewBuilder 的端到端集成断言
 *
 * 钉住 t4 finding（SWMOCK-FLOW-STAT-CMD）：
 *   · mock 对每台输出 `set flow-stat interval N`，N 与该机有效窗口一致；
 *   · 生产 parser 从配置查询读取全局窗口（每台 brief 行窗口 = N，不再从 detail 推导）；
 *   · ViewBuilder 的每机 windowSec、全局动态众数（一机一票平票取小）与 windowStandard 正确；
 *   · 未知/缺行分支保持 null，不补 0；拓扑仍含 8 台/160 端口/128 边。
 */
package com.oecm.app

import com.oecm.mockdevice.MockSwitchRole
import com.oecm.mockdevice.MockSwitchScenario
import com.oecm.mockdevice.startMockSwitchFleet
import com.oecm.southbound.transport.cli.SshCliConfig
import com.oecm.southbound.transport.cli.SshSwitchCliSessionFactory
import com.oecm.southbound.transport.cli.SwitchCliCommands
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant

@Timeout(120)
class MockSwitchFlowStatIntegrationTest {
    private val expectedWindows =
        mapOf(
            "leaf-1" to 10,
            "leaf-2" to 60,
            "leaf-3" to 10,
            "leaf-4" to 300,
            "spine-1" to 60,
            "spine-2" to 10,
            "spine-3" to 60,
            "spine-4" to 300,
        )

    private fun normalizedTopology(
        topology: com.oecm.mockdevice.MockSwitchTopology,
        at: Instant,
    ): NormalizedTopology {
        val nodes = ArrayList<TopologyNode>()
        topology.leaves.forEach { nodes += TopologyNode(it.nodeId, NodeRole.LEAF, it.groupId) }
        topology.spines.forEach { nodes += TopologyNode(it.nodeId, NodeRole.SPINE, it.groupId) }
        topology.servers.forEach { nodes += TopologyNode(it.nodeId, NodeRole.SERVER) }
        topology.oxcs.forEach { nodes += TopologyNode(it.nodeId, NodeRole.OXC) }
        val oxcs = topology.oxcs.map { OxcNode(it.nodeId, it.portNum ?: 272) }
        val switches =
            topology.switches.map { sw ->
                TopologySwitch(
                    nodeId = sw.nodeId,
                    kind = if (sw.role == MockSwitchRole.LEAF) SwitchKind.LEAF else SwitchKind.SPINE,
                    groupId = sw.groupId,
                )
            }
        val links = topology.edges.map { TopologyLink(it.aNodeId, it.aPortId, it.bNodeId, it.bPortId) }
        return NormalizedTopology(
            revision = 1,
            version = topology.version,
            digest = "mock-full-topology",
            importedAt = at,
            oxcs = oxcs,
            attachments = emptyList(),
            nodes = nodes,
            links = links,
            switches = switches,
        )
    }

    @Test
    @DisplayName("★★ 真实 SSH mock fleet → 生产 parser → ViewBuilder：每机 flow-stat 窗口、全局众数 10 与 windowStandard")
    fun `real mock fleet flow-stat config drives production parser and dynamic window standard`(
        @TempDir dir: Path,
    ) {
        val topology = MockSwitchScenario.topology()
        val fleet =
            startMockSwitchFleet(
                MockSwitchScenario.configs(port = 0, hostKeyDir = dir.resolve("keys")),
                topology,
            )
        try {
            assertEquals(8, fleet.switches.size)
            val takenAt = Instant.parse("2026-12-18T12:00:00Z")
            val factory = SshSwitchCliSessionFactory()
            val parsedByNode = LinkedHashMap<String, ParsedSwitchCli>()

            for (sw in fleet.switches) {
                val config =
                    SshCliConfig(
                        host = sw.host,
                        port = sw.port,
                        username = sw.username,
                        password = sw.password,
                        connectTimeoutMillis = 10_000,
                        commandTimeoutMillis = 15_000,
                        hostKeyPolicy = HostKeyPolicy.Fingerprints(setOf(sw.hostKeyFingerprint)),
                    )
                val outputs =
                    factory.open(config).use { session ->
                        session.runCommands(
                            listOf(
                                SwitchCliCommands.DISPLAY_INTERFACE_BRIEF,
                                SwitchCliCommands.DISPLAY_FLOW_STAT_CONFIG,
                            ),
                        )
                    }
                assertEquals(2, outputs.size)
                val interval = expectedWindows.getValue(sw.deviceId)
                assertEquals(interval, sw.simulated.effectiveWindowSec(), "${sw.deviceId} 有效窗口")
                val flowOutput = outputs[1].output
                assertTrue(
                    flowOutput.contains("set flow-stat interval $interval"),
                    "${sw.deviceId} 配置查询应返回该机窗口 $interval：$flowOutput",
                )
                assertFalse(flowOutput.contains("400GE"), "不得以端口 detail 窗口冒充配置：$flowOutput")

                val parsed = SwitchPortCliParser.parse(outputs)
                parsedByNode[sw.nodeId] = parsed
                assertEquals(interval, parsed.globalWindowSec, "${sw.deviceId} flow-stat 配置窗口")
                val expectedRows = sw.simulated.ports.count { it.presentInBrief }
                assertEquals(expectedRows, parsed.briefRowCount)
                assertEquals(expectedRows, parsed.rows.size)
                // 现行链路：每行窗口都来自 flow-stat 配置（不是 brief/detail 推导的混合值）。
                for (row in parsed.rows.values) {
                    assertEquals(interval, row.windowSec, "${sw.deviceId}/${row.port} 应使用配置窗口 $interval")
                }
                // 未知/缺行分支保持 null、不补 0。
                if (sw.deviceId == "leaf-1") {
                    val unknown = parsed.rows.getValue("400GE1/0/24:2")
                    assertNull(unknown.phy)
                    assertNull(unknown.protocol)
                    assertNull(unknown.inUti)
                    assertNull(unknown.outUti)
                    assertEquals(10, unknown.windowSec)
                }
                if (sw.deviceId == "leaf-2") {
                    assertFalse(parsed.rows.containsKey("400GE1/0/23:1"), "leaf-2 ordinal23 在 brief 缺行")
                }
            }

            // 生产 ViewBuilder：构造与 mock 拓扑同源的规范化拓扑（只读）。
            val normalized = normalizedTopology(topology, takenAt)
            val index = TopologyIndex(normalized)
            assertEquals(8, index.switches.size)
            assertEquals(160, index.switchPortsBySwitch.values.sumOf { it.size })

            val inputs = LinkedHashMap<String, SwitchViewInput>(parsedByNode.size)
            for (sw in fleet.switches) {
                inputs[sw.nodeId] =
                    SwitchViewInput(
                        lastSuccess = SwitchLoadSuccess(takenAt, parsedByNode.getValue(sw.nodeId)),
                        lastErrorCode = null,
                        bindingInvalid = false,
                        refreshing = false,
                    )
            }
            val view =
                SwitchPortLoadViewBuilder.build(
                    topology = normalized,
                    index = index,
                    inputs = inputs,
                    now = takenAt.plusSeconds(1),
                    snapshotSeq = 1,
                    pollIntervalMs = 10_000,
                    freshnessMs = 20_000,
                    staleRetentionMs = 60_000,
                )
            assertEquals("READY", view.state)
            assertEquals(
                SwitchLoadCoverage(eligible = 8, fresh = 8, stale = 0, unavailable = 0, pending = 0),
                view.coverage,
            )
            assertEquals(128, view.links.size, "全部 128 条拓扑边都应保留（含 Spine-OXC）")
            // 一机一票：配置窗口 10/60 各 3 台、300 两台 ⇒ 平票取小 = 10。
            assertEquals(10, view.windowSec)
            assertEquals(10, view.standardWindowSec)
            assertEquals(true, view.windowStandard)

            for (sw in topology.switches) {
                val viewSwitch = view.switches.single { it.switchId == sw.nodeId }
                val interval = expectedWindows.getValue(sw.deviceId)
                assertEquals(SwitchLoadStatus.FRESH, viewSwitch.status)
                assertEquals(interval, viewSwitch.windowSec, "${sw.deviceId} view 窗口应等于配置 $interval")
                assertEquals(interval == 10, viewSwitch.windowStandard, "${sw.deviceId} windowStandard")
                assertEquals(sw.ports.size, viewSwitch.ports.size)
                for (portView in viewSwitch.ports) {
                    val sample = sw.ports.single { it.portId == portView.port }
                    assertEquals(interval, portView.windowSec, "${sw.deviceId}/${portView.port} 端口窗口")
                    if (!sample.presentInBrief || sample.inUtiPercent == null) {
                        // brief 缺行或未知值分支：利用率/状态必须为 null（不补 0），窗口仍为配置窗口。
                        assertNull(portView.phy, "${sw.deviceId}/${portView.port} phy")
                        assertNull(portView.protocol, "${sw.deviceId}/${portView.port} protocol")
                        assertNull(portView.inUti, "${sw.deviceId}/${portView.port} InUti")
                        assertNull(portView.outUti, "${sw.deviceId}/${portView.port} OutUti")
                    } else {
                        assertEquals(sample.inUtiPercent, portView.inUti, "${sw.deviceId}/${portView.port} InUti")
                        assertEquals(sample.outUtiPercent, portView.outUti, "${sw.deviceId}/${portView.port} OutUti")
                        assertEquals(sample.phy, portView.phy)
                        assertEquals(sample.protocol, portView.protocol)
                    }
                }
                if (sw.deviceId == "leaf-1") {
                    val unknown = viewSwitch.ports.single { it.port == "400GE1/0/24:2" }
                    assertNull(unknown.phy)
                    assertNull(unknown.protocol)
                    assertNull(unknown.inUti)
                    assertNull(unknown.outUti)
                    assertEquals(10, unknown.windowSec)
                }
                if (sw.deviceId == "leaf-2") {
                    val missing = viewSwitch.ports.single { it.port == "400GE1/0/23:1" }
                    assertNull(missing.phy)
                    assertNull(missing.protocol)
                    assertNull(missing.inUti)
                    assertNull(missing.outUti)
                    assertEquals(60, missing.windowSec)
                }
            }

            val json = SwitchPortLoadViewBuilder.render(view)
            assertTrue(json.contains("\"state\":\"READY\""), json.take(300))
            assertTrue(json.contains("\"standardWindowSec\":10,\"windowSec\":10"), json.take(400))
            assertTrue(json.contains("\"windowSec\":60,\"windowStandard\":false"), json)
            assertTrue(json.contains("\"windowSec\":300,\"windowStandard\":false"), json)
            assertTrue(json.contains("\"windowSec\":10,\"windowStandard\":true"), json)
            assertFalse(json.contains("mockpass"), "视图响应不得含口令")
        } finally {
            fleet.close()
        }
    }
}
