/*
 * OECM — app (test)
 * 交换机端口负载后端：现场格式兼容、全边端口提取、解析/未知值、状态机、并发与只读安全
 */
package com.oecm.app

import com.oecm.host.device.FileDeviceTable
import com.oecm.host.security.CredentialStore
import com.oecm.host.security.DeviceCredential
import com.oecm.host.security.Secret
import com.oecm.host.store.SqliteStore
import com.oecm.plugin.Reply
import com.oecm.plugin.Rpc
import com.oecm.southbound.transport.NetconfTransport
import com.oecm.southbound.transport.cli.CliCommandOutput
import com.oecm.southbound.transport.cli.SshCliConfig
import com.oecm.southbound.transport.cli.SwitchCliCommands
import com.oecm.southbound.transport.cli.SwitchCliSession
import com.oecm.southbound.transport.cli.SwitchCliSessionFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@Timeout(60)
class SwitchPortLoadTest {
    @AfterEach
    fun cleanup() {
        runCatching { CredentialStore.clear() }
    }

    private class MutableClock(
        var now: Instant,
    ) : Clock() {
        override fun instant(): Instant = now

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this
    }

    private val briefFixture =
        """
        <SW> display interface brief
        PHY: *down: administratively down; Stby: standby
        Interface                   PHY   Protocol  InUti OutUti   inErrors  outErrors
        400GE1/0/1:1(200GE)         up    up        0.84% 0.84%          0          0
        400GE1/0/2:1                up    up        -     0.00%          0          0
        400GE1/0/3:1                down  down      -     -              0          0
        400GE1/0/4:1                up    down      12.50% --             0          0
        <SW>
        """.trimIndent()

    private val detailFixture =
        """
        <SW> display interface
        400GE1/0/1:1 current state : UP
        Line protocol current state : UP
        Last 300 seconds input rate 100 bits/sec, 1 packets/sec
        Last 300 seconds output rate 200 bits/sec, 2 packets/sec
        400GE1/0/2:1 current state : UP
        Last 300 seconds input rate 10 bits/sec, 0 packets/sec
        400GE1/0/3:1 current state : DOWN
        Last 30 seconds input rate 0 bits/sec, 0 packets/sec
        <SW>
        """.trimIndent()

    private val configFixture =
        """
        <SW> display current-configuration | include flow-stat
        set flow-stat interval 300
        <SW>
        """.trimIndent()

    private fun outputsFor(
        brief: String = briefFixture,
        config: String = configFixture,
    ): List<CliCommandOutput> =
        listOf(
            CliCommandOutput(SwitchCliCommands.DISPLAY_INTERFACE_BRIEF, brief),
            CliCommandOutput(SwitchCliCommands.DISPLAY_FLOW_STAT_CONFIG, config),
        )

    private fun legacyDetailOutputs(
        brief: String = briefFixture,
        detail: String = detailFixture,
    ): List<CliCommandOutput> =
        listOf(
            CliCommandOutput(SwitchCliCommands.DISPLAY_INTERFACE_BRIEF, brief),
            CliCommandOutput(SwitchCliCommands.DISPLAY_INTERFACE, detail),
        )

    private fun liveFormatBody(portSuffix: String = "400GE1/0/1:1"): String =
        """
        {
          "version":"v4.0.261230",
          "request_id":0,
          "message_type":"IMPORT_FULL_TOPO",
          "topology":{
            "super_pod_id":"NULL",
            "ocs_nodes":[
              {"node_id":"192.0.2.10","port_num":272},
              {"node_id":"192.0.2.11","port_num":272}
            ],
            "server_nodes":[{"node_id":"192.0.2.50"},{"node_id":"192.0.2.51"}],
            "leaf_nodes":[
              {"node_id":"192.0.2.21","group_id":"1"},
              {"node_id":"192.0.2.22","group_id":"2"}
            ],
            "spine_nodes":[
              {"node_id":"192.0.2.31","group_id":"1"},
              {"node_id":"192.0.2.32","group_id":"2"}
            ],
            "edges":[
              {"a_node_id":"192.0.2.21","a_node_port_id":"$portSuffix","b_node_id":"192.0.2.50","b_node_port_id":"eth0"},
              {"a_node_id":"192.0.2.22","a_node_port_id":"400GE1/0/2:1","b_node_id":"192.0.2.51","b_node_port_id":"eth1"},
              {"a_node_id":"192.0.2.22","a_node_port_id":"400GE1/0/9:1","b_node_id":"192.0.2.51","b_node_port_id":"eth2"},
              {"a_node_id":"192.0.2.21","a_node_port_id":"400GE1/0/3:1","b_node_id":"192.0.2.31","b_node_port_id":"400GE1/0/4:1"},
              {"a_node_id":"192.0.2.31","a_node_port_id":"400GE1/0/5:1","b_node_id":"192.0.2.10","b_node_port_id":"Shelf0-1-P1OM256-1(R01/T01)"},
              {"a_node_id":"192.0.2.32","a_node_port_id":"400GE1/0/6:1","b_node_id":"192.0.2.11","b_node_port_id":"Shelf0-1-P1OM256-1(T02/R02)"}
            ],
            "full_ocs_crosses":[{"node_id":"192.0.2.10","marker":"OCS_CROSS_SECRET_MARKER"}]
          }
        }
        """.trimIndent()

    // ========================================================================
    // 导入与持久化
    // ========================================================================

    @Test
    @DisplayName("现场原始字段：ocs_nodes / 数字 request_id / full_ocs_crosses / OCS R-T 端口；全部 Leaf/Spine 边端口保留")
    fun liveShapeImportPreservesAllSwitchPorts() {
        val r = OxcTopologyImport.parse(liveFormatBody())
        assertInstanceOf(ImportParseResult.Ok::class.java, r, "$r")
        val p = (r as ImportParseResult.Ok).value
        assertEquals("0", p.requestId)
        assertEquals(2, p.oxcs.size)
        assertEquals(4, p.switches.size)
        assertEquals(NodeRole.LEAF, p.nodes.first { it.nodeId == "192.0.2.21" }.role)
        assertEquals(NodeRole.SPINE, p.nodes.first { it.nodeId == "192.0.2.31" }.role)
        assertEquals(NodeRole.SERVER, p.nodes.first { it.nodeId == "192.0.2.50" }.role)
        assertEquals(6, p.links.size)
        val index =
            TopologyIndex(
                NormalizedTopology(
                    1,
                    p.version,
                    "d",
                    Instant.parse("2026-12-17T11:00:00Z"),
                    p.oxcs,
                    p.attachments,
                    p.nodes,
                    p.links,
                    p.switches,
                ),
            )
        assertEquals(
            listOf("400GE1/0/1:1", "400GE1/0/3:1"),
            index.switchPortsBySwitch.getValue("192.0.2.21").map { it.portId },
        )
        assertEquals(
            listOf("400GE1/0/2:1", "400GE1/0/9:1"),
            index.switchPortsBySwitch.getValue("192.0.2.22").map { it.portId },
        )
        assertEquals(
            listOf("400GE1/0/4:1", "400GE1/0/5:1"),
            index.switchPortsBySwitch.getValue("192.0.2.31").map { it.portId },
        )
        // Server / OXC 端口仅作对端，不进入交换机负载端口集合。
        val allSwitchPorts =
            index.switchPortsBySwitch.values
                .flatten()
                .map { it.portId }
        assertFalse(allSwitchPorts.any { it == "eth0" || it == "eth1" })
        assertFalse(allSwitchPorts.any { it.startsWith("Shelf") })
        // R/T 配对规范化（T02/R02 归一为 R02/T02）。
        val links = index.links
        assertTrue(links.any { it.aNodeId == "192.0.2.11" && it.aPortId == "Shelf0-1-P1OM256-1(R02/T02)" }, "$links")
        // Leaf-Server 端口的对端角色为 SERVER，Spine-OCS 对端为 OXC。
        val leaf1Port0 = index.switchPortsBySwitch.getValue("192.0.2.21").first { it.portId == "400GE1/0/1:1" }
        assertEquals(NodeRole.SERVER, leaf1Port0.peers.single().role)
        val spinePort = index.switchPortsBySwitch.getValue("192.0.2.31").first { it.portId == "400GE1/0/5:1" }
        assertEquals(NodeRole.OXC, spinePort.peers.single().role)
        assertEquals("Shelf0-1-P1OM256-1(R01/T01)", spinePort.peers.single().portId)
        assertNull(OxcTopologyImport.normalizeOcsPortId("PORT-1-1-1"))
        assertEquals("Shelf0-1-P1OM256-1(R01/T01)", OxcTopologyImport.normalizeOcsPortId("Shelf0-1-P1OM256-1(T01/R01)"))

        // 摘要对 A/B 对调/字段顺序/full_ocs_crosses 不敏感，对 Leaf-Server 端口变化敏感。
        val d1 = topologySemanticDigest(p.version, p.oxcs, p.attachments, p.nodes, p.links)
        val swapped =
            OxcTopologyImport.parse(
                liveFormatBody()
                    .replace(
                        """{"a_node_id":"192.0.2.21","a_node_port_id":"400GE1/0/1:1","b_node_id":"192.0.2.50","b_node_port_id":"eth0"}""",
                        """{"b_node_id":"192.0.2.50","b_node_port_id":"eth0","a_node_id":"192.0.2.21","a_node_port_id":"400GE1/0/1:1"}""",
                    ).replace("""{"node_id":"192.0.2.10","marker":"OCS_CROSS_SECRET_MARKER"}""", "[]"),
            ) as ImportParseResult.Ok
        val q = swapped.value
        assertEquals(d1, topologySemanticDigest(q.version, q.oxcs, q.attachments, q.nodes, q.links))
        val changed =
            (
                OxcTopologyImport.parse(
                    liveFormatBody(portSuffix = "400GE1/0/9:1"),
                ) as ImportParseResult.Ok
            ).value
        assertFalse(
            d1 ==
                topologySemanticDigest(
                    changed.version,
                    changed.oxcs,
                    changed.attachments,
                    changed.nodes,
                    changed.links,
                ),
        )
    }

    @Test
    @DisplayName("旧规范化拓扑仍可导入并保留 OXC 映射；Leaf-Server 边同时进入完整拓扑")
    fun legacyShapeStillWorksAndKeepsExtraEdges() {
        val body =
            """
            {"version":"v4.0.261230","request_id":"Send_Alg_Topo","message_type":"IMPORT_FULL_TOPO",
             "topology":{
               "oxc_nodes":[{"node_id":"192.0.2.10","port_num":272}],
               "server_nodes":[{"node_id":"192.0.2.50"}],
               "leaf_nodes":[{"node_id":"192.0.2.21","group_id":"1"}],
               "edges":[
                 {"a_node_id":"192.0.2.10","a_node_port_id":"1","b_node_id":"192.0.2.21","b_node_port_id":"400GE1/0/17"},
                 {"a_node_id":"192.0.2.21","a_node_port_id":"400GE1/0/2:1","b_node_id":"192.0.2.50","b_node_port_id":"eth0"}
               ]}}
            """.trimIndent()
        val p = (OxcTopologyImport.parse(body) as ImportParseResult.Ok).value
        assertEquals(1, p.attachments.size)
        assertEquals(1, p.attachments.single().portNo)
        assertEquals(2, p.links.size)
        assertEquals(1, p.summary.ignoredEdgeCount)
        val index =
            TopologyIndex(
                NormalizedTopology(
                    1,
                    p.version,
                    "d",
                    Instant.parse("2026-12-17T11:00:00Z"),
                    p.oxcs,
                    p.attachments,
                    p.nodes,
                    p.links,
                    p.switches,
                ),
            )
        assertEquals(
            listOf("400GE1/0/2:1", "400GE1/0/17"),
            index.switchPortsBySwitch.getValue("192.0.2.21").map { it.portId },
        )
    }

    @Test
    @DisplayName("现场规模脱敏样本：4 Leaf / 4 Spine / 8 Server / 2 OCS，128 边，160 个交换机端口全部保留")
    fun liveScaleSampleCounts() {
        val leaves = (1..4).map { "192.0.2.21$it" }
        val spines = (1..4).map { "192.0.2.31$it" }
        val servers = (1..8).map { "192.0.2.5$it" }
        val ocs = listOf("192.0.2.10", "192.0.2.11")
        val edges = ArrayList<String>()
        // 64 条 Leaf-Server：每个 Leaf 16 个不同端口。
        for ((li, leaf) in leaves.withIndex()) {
            for (k in 1..16) {
                val server = servers[(li * 4 + k - 1) % servers.size]
                edges +=
                    """{"a_node_id":"$leaf","a_node_port_id":"400GE1/0/$k","b_node_id":"$server","b_node_port_id":"eth${li}_$k"}"""
            }
        }
        // 32 条 Leaf-Spine：每个 Leaf 8 个不同端口；每个 Spine 8 个端口。
        for ((li, leaf) in leaves.withIndex()) {
            for (k in 1..8) {
                val spineIndex = (k - 1) % 4
                val spine = spines[spineIndex]
                val spinePort = li * 2 + ((k - 1) / 4) + 1
                edges +=
                    """{"a_node_id":"$leaf","a_node_port_id":"400GE1/0/${16 + k}","b_node_id":"$spine","b_node_port_id":"400GE1/0/$spinePort"}"""
            }
        }
        // 32 条 Spine-OCS：每个 Spine 8 个端口；OCS 端口带 R/T 对（部分倒序书写）。
        for ((si, spine) in spines.withIndex()) {
            for (k in 1..8) {
                val ocsIndex = (k - 1) / 4
                val pair = si * 8 + k
                val r = "%02d".format(pair)
                val t = "%02d".format(pair)
                val port = if (pair % 2 == 0) "Shelf0-1-P1OM256-1(T$t/R$r)" else "Shelf0-1-P1OM256-1(R$r/T$t)"
                edges +=
                    """{"a_node_id":"$spine","a_node_port_id":"400GE1/0/${8 + k}","b_node_id":"${ocs[ocsIndex]}","b_node_port_id":"$port"}"""
            }
        }
        assertEquals(128, edges.size)
        val body =
            """
            {"version":"v4.0.261230","request_id":0,"message_type":"IMPORT_FULL_TOPO",
             "topology":{
               "ocs_nodes":[{"node_id":"${ocs[0]}","port_num":272},{"node_id":"${ocs[1]}","port_num":272}],
               "server_nodes":[${servers.joinToString(",") { """{"node_id":"$it"}""" }}],
               "leaf_nodes":[${leaves.joinToString(",") { """{"node_id":"$it","group_id":"1"}""" }}],
               "spine_nodes":[${spines.joinToString(",") { """{"node_id":"$it","group_id":"2"}""" }}],
               "edges":[${edges.joinToString(",")}],
               "full_ocs_crosses":[{"secret":"SHOULD_NOT_BE_STORED"}]
             }}
            """.trimIndent()
        val parsed = OxcTopologyImport.parse(body)
        assertInstanceOf(ImportParseResult.Ok::class.java, parsed, "$parsed")
        val p = (parsed as ImportParseResult.Ok).value
        assertEquals(4, p.switches.count { it.kind == SwitchKind.LEAF })
        assertEquals(4, p.switches.count { it.kind == SwitchKind.SPINE })
        assertEquals(8, p.nodes.count { it.role == NodeRole.SERVER })
        assertEquals(2, p.nodes.count { it.role == NodeRole.OXC })
        assertEquals(128, p.links.size)
        assertEquals(160, p.summary.switchPortCount)
        assertEquals(8, p.summary.switchCount)
        val index =
            TopologyIndex(
                NormalizedTopology(
                    1,
                    p.version,
                    "d",
                    Instant.parse("2026-12-17T11:00:00Z"),
                    p.oxcs,
                    p.attachments,
                    p.nodes,
                    p.links,
                    p.switches,
                ),
            )
        assertEquals(160, index.switchPortsBySwitch.values.sumOf { it.size })
        // R/T 倒序书写已归一（T02/R02 -> R02/T02）。
        assertTrue(
            index.links.any {
                it.aPortId == "Shelf0-1-P1OM256-1(R01/T01)" ||
                    it.bPortId == "Shelf0-1-P1OM256-1(R01/T01)"
            },
        )
        assertTrue(
            index.links.any {
                it.aPortId == "Shelf0-1-P1OM256-1(R02/T02)" ||
                    it.bPortId == "Shelf0-1-P1OM256-1(R02/T02)"
            },
        )
        assertFalse(index.links.any { it.aPortId.contains("(T") || it.bPortId.contains("(T") })
        // full_ocs_crosses 不进入摘要与模型。
        val d1 = topologySemanticDigest(p.version, p.oxcs, p.attachments, p.nodes, p.links)
        val p2 = (OxcTopologyImport.parse(body.replace("SHOULD_NOT_BE_STORED", "OTHER")) as ImportParseResult.Ok).value
        assertEquals(d1, topologySemanticDigest(p2.version, p2.oxcs, p2.attachments, p2.nodes, p2.links))
    }

    // ========================================================================
    // 解析与未知值
    // ========================================================================

    @Test
    @DisplayName("VRP brief + flow-stat 配置解析：拆分口 :1/:2 保留、-(缺值)保持 null、窗口来自配置")
    fun parserNormalizesBriefAndWindows() {
        val parsed = SwitchPortCliParser.parse(outputsFor())
        assertEquals(4, parsed.briefRowCount)
        val p1 = parsed.rows.getValue("400GE1/0/1:1")
        assertEquals("up", p1.phy)
        assertEquals("up", p1.protocol)
        assertEquals(0.84, p1.inUti)
        assertEquals(0.84, p1.outUti)
        assertEquals(300, p1.windowSec)
        val p2 = parsed.rows.getValue("400GE1/0/2:1")
        assertNull(p2.inUti, "- 不得被伪装成 0")
        assertEquals(0.0, p2.outUti)
        val p3 = parsed.rows.getValue("400GE1/0/3:1")
        assertNull(p3.inUti)
        assertNull(p3.outUti)
        assertEquals("down", p3.phy)
        assertEquals("down", p3.protocol)
        assertEquals(300, p3.windowSec)
        val p4 = parsed.rows.getValue("400GE1/0/4:1")
        assertEquals(12.5, p4.inUti)
        assertNull(p4.outUti)
    }

    @Test
    @DisplayName("flow-stat 配置窗口：读取 10/60；无配置行默认 300；报错/空/截断保持未知不回退 300")
    fun configFlowStatWindowsDefaultsAndErrors() {
        fun parsedWith(config: String) = SwitchPortCliParser.parse(outputsFor(config = config))

        val p10 =
            parsedWith(
                """
                <SW> display current-configuration | include flow-stat
                set flow-stat interval 10
                <SW>
                """.trimIndent(),
            )
        assertEquals(10, p10.globalWindowSec)
        assertEquals(10, p10.rows.getValue("400GE1/0/1:1").windowSec)
        assertEquals(10, p10.rows.getValue("400GE1/0/3:1").windowSec)

        val p60 =
            parsedWith(
                """
                <SW> display current-configuration | include flow-stat
                set flow-stat interval 60
                <SW>
                """.trimIndent(),
            )
        assertEquals(60, p60.globalWindowSec)
        assertTrue(p60.rows.values.all { it.windowSec == 60 })

        val default300 =
            parsedWith(
                """
                <SW> display current-configuration | include flow-stat
                <SW>
                """.trimIndent(),
            )
        assertEquals(300, default300.globalWindowSec)
        assertEquals(300, default300.rows.getValue("400GE1/0/1:1").windowSec)

        // 配置查询给出的窗口优先于旧 brief 行自带的 Window 列（显式配置与缺省 300 都优先）。
        val briefWithOldWindows =
            """
            Interface PHY Protocol InUti OutUti Window
            400GE1/0/1:1 up up 0.10% 0.20% 10s
            400GE1/0/3:1 up up 0.10% 0.20% 30s
            """.trimIndent()

        fun parsedWithBriefAndConfig(config: String) =
            SwitchPortCliParser.parse(
                listOf(
                    CliCommandOutput(SwitchCliCommands.DISPLAY_INTERFACE_BRIEF, briefWithOldWindows),
                    CliCommandOutput(SwitchCliCommands.DISPLAY_FLOW_STAT_CONFIG, config),
                ),
            )
        val overriddenByExplicit =
            parsedWithBriefAndConfig(
                """
                <SW> display current-configuration | include flow-stat
                set flow-stat interval 60
                <SW>
                """.trimIndent(),
            )
        assertEquals(60, overriddenByExplicit.globalWindowSec)
        assertEquals(60, overriddenByExplicit.rows.getValue("400GE1/0/1:1").windowSec)
        assertEquals(60, overriddenByExplicit.rows.getValue("400GE1/0/3:1").windowSec)
        val overriddenByDefault =
            parsedWithBriefAndConfig(
                """
                <SW> display current-configuration | include flow-stat
                <SW>
                """.trimIndent(),
            )
        assertEquals(300, overriddenByDefault.globalWindowSec)
        assertEquals(300, overriddenByDefault.rows.getValue("400GE1/0/1:1").windowSec)
        assertEquals(300, overriddenByDefault.rows.getValue("400GE1/0/3:1").windowSec)

        val commandError =
            parsedWith(
                """
                <SW> display current-configuration | include flow-stat
                Error: Unrecognized command found at '^' position.
                <SW>
                """.trimIndent(),
            )
        assertNull(commandError.globalWindowSec)
        assertTrue(commandError.rows.values.all { it.windowSec == null })

        // 看到 flow-stat 配置行但数值非法/≤0 属于配置异常，不得误判为"无配置行"而默认 300。
        for (badLine in listOf(
            "set flow-stat interval 0",
            "set flow-stat interval bad",
            "set flow-stat interval -1",
            "set flow-stat interval",
        )) {
            val bad =
                parsedWith(
                    """
                    <SW> display current-configuration | include flow-stat
                    $badLine
                    <SW>
                    """.trimIndent(),
                )
            assertNull(bad.globalWindowSec, "非法配置行应保持窗口未知：$badLine")
            assertTrue(bad.rows.values.all { it.windowSec == null }, "非法配置行不得给端口窗口：$badLine")
        }

        val emptyResponse = parsedWith("")
        assertNull(emptyResponse.globalWindowSec)
        assertTrue(emptyResponse.rows.values.all { it.windowSec == null })

        val truncatedResponse =
            parsedWith(
                "<SW> display current-configuration | include flow-stat\r\n",
            )
        assertNull(truncatedResponse.globalWindowSec)
        assertTrue(truncatedResponse.rows.values.all { it.windowSec == null })

        // 任意非提示符/不可识别输出（没有 Error/Unrecognized 字样）也不得被当作
        // "命令成功但无配置行"而默认 300。
        for (arbitrary in listOf(
            "Failure: something went wrong",
            "unrelated output without prompt",
            "<SW> display current-configuration | include flow-stat\r\nFailure: partial output",
        )) {
            val unknown = parsedWith(arbitrary)
            assertNull(unknown.globalWindowSec, "任意非完整输出应保持窗口未知：$arbitrary")
            assertTrue(unknown.rows.values.all { it.windowSec == null }, "任意非完整输出不得给端口窗口：$arbitrary")
        }
    }

    @Test
    @DisplayName("旧 detail 输出兼容：没有配置查询命令时仍从 Last N seconds 解析窗口")
    fun legacyDetailOutputStillParses() {
        val parsed = SwitchPortCliParser.parse(legacyDetailOutputs())
        assertEquals(300, parsed.rows.getValue("400GE1/0/1:1").windowSec)
        assertEquals(30, parsed.rows.getValue("400GE1/0/3:1").windowSec)
    }

    @Test
    @DisplayName("窗口众数：并列为最小数值；空/缺失为 null；没有 brief 表是解析失败")
    fun windowModeAndParseFailure() {
        assertEquals(10, modeWindow(listOf(300, 10)))
        assertEquals(300, modeWindow(listOf(300, 300, 10)))
        assertEquals(10, modeWindow(listOf(300, 300, 10, 10, 60)))
        assertNull(modeWindow(listOf(null, null)))
        assertNull(modeWindow(emptyList()))
        assertThrows(SwitchCliParseException::class.java) {
            SwitchPortCliParser.parse(
                listOf(
                    CliCommandOutput(
                        SwitchCliCommands.DISPLAY_INTERFACE_BRIEF,
                        "<SW> display interface brief\nError: bad\n<SW>",
                    ),
                ),
            )
        }
        // 数字窗口列也支持。
        val briefWithWindow =
            """
            Interface PHY Protocol InUti OutUti Window
            400GE1/0/1:1 up up 0.10% 0.20% 10s
            400GE1/0/1:2 up up - 0.30% 300
            """.trimIndent()
        val parsed =
            SwitchPortCliParser.parse(
                listOf(CliCommandOutput(SwitchCliCommands.DISPLAY_INTERFACE_BRIEF, briefWithWindow)),
            )
        assertEquals(10, parsed.rows.getValue("400GE1/0/1:1").windowSec)
        assertEquals(300, parsed.rows.getValue("400GE1/0/1:2").windowSec)
    }

    private fun buildLoadView(switchWindows: List<Int?>): SwitchLoadView {
        val switches =
            switchWindows.mapIndexed { i, _ ->
                TopologySwitch("192.0.2.2${i + 1}", SwitchKind.LEAF, "1")
            }
        val nodes =
            switches.map { TopologyNode(it.nodeId, NodeRole.LEAF, it.groupId) } +
                TopologyNode("192.0.2.50", NodeRole.SERVER)
        val links = switches.map { TopologyLink(it.nodeId, "p1", "192.0.2.50", "eth0") }
        val topology =
            NormalizedTopology(
                revision = 1,
                version = "v4.0.261230",
                digest = "d",
                importedAt = Instant.parse("2026-12-17T11:00:00Z"),
                oxcs = emptyList(),
                attachments = emptyList(),
                nodes = nodes,
                links = links,
                switches = switches,
            )
        val index = TopologyIndex(topology)
        val now = Instant.parse("2026-12-17T11:00:00Z")
        val inputs = LinkedHashMap<String, SwitchViewInput>()
        switches.forEachIndexed { i, sw ->
            val window = switchWindows[i]
            val row =
                CliPortRow(
                    port = "p1",
                    phy = "up",
                    protocol = "up",
                    inUti = 1.0,
                    outUti = 2.0,
                    windowSec = window,
                )
            val parsed = ParsedSwitchCli(rows = mapOf("p1" to row), globalWindowSec = window, briefRowCount = 1)
            inputs[sw.nodeId] =
                SwitchViewInput(
                    lastSuccess = SwitchLoadSuccess(takenAt = now, parsed = parsed),
                    lastErrorCode = null,
                    bindingInvalid = false,
                    refreshing = false,
                )
        }
        return SwitchPortLoadViewBuilder.build(
            topology = topology,
            index = index,
            inputs = inputs,
            now = now,
            snapshotSeq = 1,
            pollIntervalMs = 10_000,
            freshnessMs = 20_000,
            staleRetentionMs = 60_000,
        )
    }

    private fun switchJsonFor(
        json: String,
        switchId: String,
    ): String = json.substringAfter("\"switchId\":\"$switchId\"", "").substringBefore("\"ports\":[", "")

    @Test
    @DisplayName("动态标准窗口：全体交换机已知窗口众数（10/60 等非 300 也可）、并列取最小、未知不投票且保持 null")
    fun dynamicStandardWindowSemantics() {
        // 全局众数 10（2 票）> 300（1 票）；未知窗口不投票；与固定 300 无关。
        val v10 = buildLoadView(listOf(10, 10, 300, null))
        assertEquals(10, v10.standardWindowSec)
        assertEquals(10, v10.windowSec)
        assertEquals(true, v10.windowStandard)
        assertEquals(listOf(true, true, false, null), v10.switches.map { it.windowStandard })
        val j10 = SwitchPortLoadViewBuilder.render(v10)
        assertTrue(j10.contains("\"standardWindowSec\":10,\"windowSec\":10,\"windowStandard\":true"), j10)
        assertTrue(switchJsonFor(j10, "192.0.2.21").contains("\"windowSec\":10,\"windowStandard\":true"), j10)
        assertTrue(switchJsonFor(j10, "192.0.2.22").contains("\"windowSec\":10,\"windowStandard\":true"), j10)
        assertTrue(switchJsonFor(j10, "192.0.2.23").contains("\"windowSec\":300,\"windowStandard\":false"), j10)
        assertTrue(switchJsonFor(j10, "192.0.2.24").contains("\"windowSec\":null,\"windowStandard\":null"), j10)

        // 全局众数 60（非 300）同样成为唯一标准。
        val v60 = buildLoadView(listOf(60, 60, 10))
        assertEquals(60, v60.standardWindowSec)
        assertEquals(listOf(true, true, false), v60.switches.map { it.windowStandard })
        val j60 = SwitchPortLoadViewBuilder.render(v60)
        assertTrue(j60.contains("\"standardWindowSec\":60,"), j60)
        assertTrue(switchJsonFor(j60, "192.0.2.21").contains("\"windowSec\":60,\"windowStandard\":true"), j60)
        assertTrue(switchJsonFor(j60, "192.0.2.23").contains("\"windowSec\":10,\"windowStandard\":false"), j60)

        // 并列时稳定取较小值 10；两台交换机窗口分别标 true/false。
        val vTie = buildLoadView(listOf(60, 10))
        assertEquals(10, vTie.standardWindowSec)
        assertEquals(listOf(false, true), vTie.switches.map { it.windowStandard })
        val jTie = SwitchPortLoadViewBuilder.render(vTie)
        assertTrue(jTie.contains("\"standardWindowSec\":10,"), jTie)
        assertTrue(switchJsonFor(jTie, "192.0.2.21").contains("\"windowSec\":60,\"windowStandard\":false"), jTie)
        assertTrue(switchJsonFor(jTie, "192.0.2.22").contains("\"windowSec\":10,\"windowStandard\":true"), jTie)

        // 只有 30 秒窗口时，30 秒即全局标准（不因不是 300 判为非标准）。
        val v30 = buildLoadView(listOf(30))
        assertEquals(30, v30.standardWindowSec)
        assertEquals(true, v30.switches.single().windowStandard)
        assertTrue(SwitchPortLoadViewBuilder.render(v30).contains("\"standardWindowSec\":30,"))

        // 所有交换机窗口均未知：全局标准与各交换机标志都显式 null，不伪造 0/300/false。
        val vNull = buildLoadView(listOf(null, null))
        assertNull(vNull.standardWindowSec)
        assertNull(vNull.windowSec)
        assertNull(vNull.windowStandard)
        assertTrue(vNull.switches.all { it.windowStandard == null })
        val jNull = SwitchPortLoadViewBuilder.render(vNull)
        assertTrue(jNull.contains("\"standardWindowSec\":null,\"windowSec\":null,\"windowStandard\":null"), jNull)
        assertTrue(switchJsonFor(jNull, "192.0.2.21").contains("\"windowSec\":null,\"windowStandard\":null"), jNull)
        assertTrue(switchJsonFor(jNull, "192.0.2.22").contains("\"windowSec\":null,\"windowStandard\":null"), jNull)
    }

    // ========================================================================
    // 服务：状态机、绑定、缓存、并发
    // ========================================================================

    private class FakeSessionFactory(
        var handler: (SshCliConfig, List<String>) -> List<CliCommandOutput>,
    ) : SwitchCliSessionFactory {
        val opens = AtomicInteger()
        val configs = CopyOnWriteArrayList<SshCliConfig>()
        val commands = CopyOnWriteArrayList<String>()

        @Volatile var onRun: (() -> Unit)? = null

        override fun open(config: SshCliConfig): SwitchCliSession {
            opens.incrementAndGet()
            configs += config
            return object : SwitchCliSession {
                override fun runCommands(commands: List<String>): List<CliCommandOutput> {
                    onRun?.invoke()
                    this@FakeSessionFactory.commands += commands
                    return handler(config, commands)
                }

                override fun close() {}
            }
        }
    }

    private inner class Fixture(
        dir: Path,
        val clock: MutableClock = MutableClock(Instant.parse("2026-12-17T11:00:00Z")),
    ) : AutoCloseable {
        val store: SqliteStore = SqliteStore.open(dir.resolve("oecm.db"))
        val devices: FileDeviceTable = FileDeviceTable.open(dir.resolve("devices"))
        val catalog = DeviceCatalog(devices)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val factory = FakeSessionFactory { _, _ -> outputsFor() }
        val topology =
            OxcTopologyService(
                store = store,
                catalog = { catalog },
                env = emptyMap(),
                clock = clock,
                transportFactory = { _, _, _ ->
                    object : NetconfTransport {
                        override val protocol: String get() = "fake"

                        override suspend fun rpc(request: Rpc): Reply = Reply("<data/>")

                        override fun close() {}
                    }
                },
                parentScope = scope,
                autoSchedule = false,
            )

        fun newSwitchService(
            pollIntervalMs: Long = 10_000,
            freshnessMs: Long = 20_000,
            staleRetentionMs: Long = 60_000,
            readTimeoutMs: Long = 2_000,
            maxConcurrentReads: Int = 4,
            autoSchedule: Boolean = false,
            parent: CoroutineScope = scope,
        ): SwitchPortLoadService =
            SwitchPortLoadService(
                topologyProvider = { topology.currentTopologyOrNull() },
                catalog = { catalog },
                env = emptyMap(),
                clock = clock,
                sessionFactory = factory,
                parentScope = parent,
                pollIntervalMs = pollIntervalMs,
                freshnessMs = freshnessMs,
                staleRetentionMs = staleRetentionMs,
                readTimeoutMs = readTimeoutMs,
                maxConcurrentReads = maxConcurrentReads,
                autoSchedule = autoSchedule,
            )

        fun addDevice(
            id: String,
            host: String,
            fingerprint: String? = "SHA256:ok",
            credential: Boolean = true,
        ) {
            devices.create(id, host, 830, fingerprint, "test")
            if (credential) {
                CredentialStore.store(
                    DeviceCredential(host = id, username = "u", password = Secret.of(SECRET_PASSWORD.toCharArray())),
                )
            }
        }

        fun waitFor(
            timeoutMs: Long = 5_000,
            condition: () -> Boolean,
        ) {
            val deadline = System.nanoTime() + timeoutMs * 1_000_000
            while (!condition()) {
                if (System.nanoTime() > deadline) error("等待条件超时（${timeoutMs}ms）")
                Thread.sleep(10)
            }
        }

        override fun close() {
            runCatching { topology.close() }
            scope.cancel()
        }
    }

    @Test
    @DisplayName("服务：采集只走只读 display 命令；不查 Server/OXC；响应无凭据；全拓扑端口表正确")
    fun serviceCollectsReadOnlyAndNeverLeaksCredentials(
        @TempDir dir: Path,
    ) {
        val f = Fixture(dir)
        try {
            for (host in listOf("192.0.2.21", "192.0.2.22", "192.0.2.31", "192.0.2.32")) {
                f.addDevice("sw-${host.takeLast(2)}", host)
            }
            val load = f.newSwitchService()
            f.topology.onTopologyInstalled = { load.onTopologyChanged(it) }
            val imp = f.topology.importJson(liveFormatBody()) as TopologyImportOutcome.Success
            assertEquals(1, imp.revision)
            // 持久化包含完整节点与边（含 Leaf-Server / Spine-OCS）。
            assertEquals(
                6,
                f.store.networkTopology
                    .links()
                    .size,
            )
            assertTrue(
                f.store.networkTopology
                    .nodes()
                    .any { it.nodeId == "192.0.2.50" && it.role == "SERVER" },
            )
            f.waitFor { Regex("\"status\":\"FRESH\"").findAll(load.viewJson()).count() == 4 }
            val json = load.viewJson()
            assertTrue(json.contains("\"state\":\"READY\""), json)
            assertTrue(json.contains("\"standardWindowSec\":300,\"windowSec\":300,\"windowStandard\":true"), json)
            assertTrue(json.contains("\"windowSec\":300"), json)
            assertTrue(json.contains("\"standardWindowSec\":300"), json)
            assertTrue(json.contains("\"switchId\":\"192.0.2.21\""), json)
            assertTrue(json.contains("\"port\":\"400GE1/0/1:1\""), json)
            assertTrue(json.contains("\"port\":\"400GE1/0/3:1\""), "Leaf-Spine 交换机端口也要进负载表：$json")
            assertTrue(json.contains("\"port\":\"400GE1/0/5:1\""), json)
            val switchPart = json.substringBefore("],\"links\":[")
            assertFalse(switchPart.contains("eth0"), "Server 端口不得进入交换机负载表")
            assertFalse(switchPart.contains("eth1"), "Server 端口不得进入交换机负载表")
            assertFalse(switchPart.contains("Shelf0-1"), "OCS 端口不得进入交换机负载表")
            // 连线曲线数据（links）保留到 Server / OXC 的完整连接。
            assertTrue(json.contains("\"nodeId\":\"192.0.2.50\",\"role\":\"SERVER\",\"port\":\"eth0\""), json)
            assertTrue(
                json.contains("\"nodeId\":\"192.0.2.10\",\"role\":\"OXC\",\"port\":\"Shelf0-1-P1OM256-1(R01/T01)\""),
                json,
            )
            assertTrue(json.contains("\"inUti\":0.84,\"outUti\":0.84"), json)
            // 拓扑中存在的端口但设备输出里缺失 / '-' 都必须是 null，而不是 0。
            assertTrue(json.contains("\"port\":\"400GE1/0/9:1\""), "缺失于设备输出的拓扑端口仍列出")
            assertTrue(json.contains("\"windowStandard\":true"), "配置统一 300 时各机均为标准窗口")
            assertTrue(
                json.contains(
                    "\"port\":\"400GE1/0/9:1\",\"phy\":null,\"protocol\":null,\"inUti\":null,\"outUti\":null",
                ),
                json,
            )
            val openedHosts =
                f.factory.configs
                    .map { it.host }
                    .toSet()
            assertEquals(setOf("192.0.2.21", "192.0.2.22", "192.0.2.31", "192.0.2.32"), openedHosts)
            assertTrue(f.factory.commands.all { SwitchCliCommands.isAllowed(it) }, "${f.factory.commands}")
            assertTrue(f.factory.commands.any { it == SwitchCliCommands.DISPLAY_INTERFACE_BRIEF })
            assertTrue(f.factory.commands.any { it == SwitchCliCommands.DISPLAY_FLOW_STAT_CONFIG })
            assertFalse(f.factory.commands.any { it == SwitchCliCommands.DISPLAY_INTERFACE })
            assertFalse(f.factory.commands.any { it == SwitchCliCommands.SCREEN_LENGTH_TEMPORARY })
            // 连接配置 22 端口、toString 遮蔽口令；API 响应不出现口令或令牌。
            assertTrue(f.factory.configs.all { it.port == 22 })
            assertTrue(f.factory.configs.none { it.toString().contains(SECRET_PASSWORD) })
            assertFalse(json.contains(SECRET_PASSWORD))
            assertFalse(json.contains("OCS_CROSS_SECRET_MARKER"))
            // 采集时间与轮询间隔、窗口分开表达。
            assertTrue(json.contains("\"takenAt\":\"2026-12-17T11:00:00Z\""), json)
            assertTrue(json.contains("\"pollIntervalSec\":10"), json)
            load.close()
        } finally {
            f.close()
        }
    }

    @Test
    @DisplayName("服务：各机配置窗口 10/10/60/报错，动态众数取 10；未知窗口不投票且 windowStandard=null")
    fun serviceDynamicWindowFromFlowStatConfigAndUnknown(
        @TempDir dir: Path,
    ) {
        val f = Fixture(dir)
        val load = f.newSwitchService()
        try {
            for (host in listOf("192.0.2.21", "192.0.2.22", "192.0.2.31", "192.0.2.32")) {
                f.addDevice("sw-${host.takeLast(2)}", host)
            }
            f.factory.handler = { config, _ ->
                val flowLine =
                    when (config.host) {
                        "192.0.2.21", "192.0.2.22" -> "set flow-stat interval 10"
                        "192.0.2.31" -> "set flow-stat interval 60"
                        "192.0.2.32" -> "Error: Unrecognized command found at '^' position."
                        else -> error("unexpected host ${config.host}")
                    }
                outputsFor(
                    config =
                        """
                        <SW> display current-configuration | include flow-stat
                        $flowLine
                        <SW>
                        """.trimIndent(),
                )
            }
            f.topology.onTopologyInstalled = { load.onTopologyChanged(it) }
            f.topology.importJson(liveFormatBody())
            f.waitFor {
                Regex("\"status\":\"FRESH\"").findAll(load.viewJson()).count() == 4
            }
            val json = load.viewJson()
            assertTrue(json.contains("\"standardWindowSec\":10,\"windowSec\":10"), json)
            assertTrue(json.contains("\"windowStandard\":true"), json)
            assertTrue(switchJsonFor(json, "192.0.2.21").contains("\"windowSec\":10,\"windowStandard\":true"), json)
            assertTrue(switchJsonFor(json, "192.0.2.22").contains("\"windowSec\":10,\"windowStandard\":true"), json)
            assertTrue(switchJsonFor(json, "192.0.2.31").contains("\"windowSec\":60,\"windowStandard\":false"), json)
            assertTrue(switchJsonFor(json, "192.0.2.32").contains("\"windowSec\":null,\"windowStandard\":null"), json)
            assertEquals(8, f.factory.commands.size, "${f.factory.commands}")
            assertTrue(
                f.factory.commands.all {
                    it == SwitchCliCommands.DISPLAY_INTERFACE_BRIEF ||
                        it == SwitchCliCommands.DISPLAY_FLOW_STAT_CONFIG
                },
                "${f.factory.commands}",
            )
        } finally {
            load.close()
            f.close()
        }
    }

    @Test
    @DisplayName("状态机：PENDING→FRESH；失败保留上次成功并标 STALE；超保留期 UNAVAILABLE；恢复后更新")
    fun statusLifecycleKeepsLastSuccessOnFailure(
        @TempDir dir: Path,
    ) {
        val f = Fixture(dir)
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        val load = f.newSwitchService()
        try {
            for (host in listOf("192.0.2.21", "192.0.2.22", "192.0.2.31", "192.0.2.32")) {
                f.addDevice("sw-${host.takeLast(2)}", host)
            }
            // 只保留一台交换机，便于观察状态机。
            val oneSwitch =
                """
                {"version":"v4.0.261230","request_id":"r","message_type":"IMPORT_FULL_TOPO",
                 "topology":{"oxc_nodes":[{"node_id":"192.0.2.10","port_num":272}],
                   "leaf_nodes":[{"node_id":"192.0.2.21","group_id":"1"}],
                   "edges":[{"a_node_id":"192.0.2.21","a_node_port_id":"400GE1/0/1:1","b_node_id":"192.0.2.10","b_node_port_id":"Shelf0-1-P1OM256-1(R01/T01)"}]}}
                """.trimIndent()
            f.factory.handler = { _, _ ->
                started.countDown()
                gate.await(3, TimeUnit.SECONDS)
                outputsFor()
            }
            f.topology.onTopologyInstalled = { load.onTopologyChanged(it) }
            f.topology.importJson(oneSwitch)
            assertTrue(started.await(3, TimeUnit.SECONDS))
            val pending = load.viewJson()
            assertTrue(pending.contains("\"state\":\"LOADING\""), pending)
            assertTrue(pending.contains("\"status\":\"PENDING\""), pending)
            assertTrue(pending.contains("\"refreshing\":true"), pending)
            assertTrue(pending.contains("\"inUti\":null"), "未完成采集时不得显示 0：$pending")
            gate.countDown()
            f.waitFor { load.viewJson().contains("\"status\":\"FRESH\"") }
            val fresh = load.viewJson()
            assertTrue(fresh.contains("\"state\":\"READY\""), fresh)
            assertTrue(fresh.contains("\"inUti\":0.84"), fresh)
            val takenAt1 = "\"takenAt\":\"${f.clock.now}\""
            assertTrue(fresh.contains(takenAt1), fresh)

            // 仅时间流逝超过新鲜阈值（无失败）：STALE，仍保留上次成功。
            f.clock.now = f.clock.now.plusSeconds(25)
            val staleAge = load.viewJson()
            assertTrue(staleAge.contains("\"status\":\"STALE\""), staleAge)
            assertTrue(staleAge.contains(takenAt1), staleAge)
            assertTrue(staleAge.contains("\"inUti\":0.84"), staleAge)

            // 采集失败：保留上次成功（takenAt 不变），错误码可区分。
            f.factory.handler = { _, _ -> throw IllegalStateException("boom " + SECRET_PASSWORD) }
            load.triggerRefresh()
            f.waitFor { load.viewJson().contains("\"errorCode\":\"cli_unavailable\"") }
            val failed = load.viewJson()
            assertTrue(failed.contains("\"status\":\"STALE\""), failed)
            assertTrue(failed.contains(takenAt1), "失败不得刷新成功时间：$failed")
            assertTrue(failed.contains("\"inUti\":0.84"), failed)
            assertFalse(failed.contains(SECRET_PASSWORD), "异常消息不得泄漏到响应：$failed")

            // 超过保留期：UNAVAILABLE，不再把旧值当当前值。
            f.clock.now = Instant.parse("2026-12-17T11:01:01Z")
            val expired = load.viewJson()
            assertTrue(expired.contains("\"status\":\"UNAVAILABLE\""), expired)
            assertTrue(expired.contains("\"state\":\"UNAVAILABLE\""), expired)
            assertTrue(expired.contains("\"inUti\":null"), expired)
            assertFalse(expired.contains("\"inUti\":0.84"), expired)
            assertTrue(expired.contains(takenAt1), expired)

            // 恢复成功：新时间与新值。
            val newBrief = briefFixture.replace("0.84% 0.84%", "1.25% 1.25%")
            f.factory.handler = { _, _ -> outputsFor(brief = newBrief) }
            load.triggerRefresh()
            f.waitFor { load.viewJson().contains("\"status\":\"FRESH\"") }
            val recovered = load.viewJson()
            assertTrue(recovered.contains("\"inUti\":1.25"), recovered)
            assertTrue(recovered.contains("\"takenAt\":\"2026-12-17T11:01:01Z\""), recovered)
        } finally {
            load.close()
            f.close()
        }
    }

    @Test
    @DisplayName("绑定门槛：未纳管/缺信任/缺凭据不打开 SSH 会话；绑定不唯一给出稳定错误码")
    fun bindingGateNeverOpensSession(
        @TempDir dir: Path,
    ) {
        val f = Fixture(dir)
        val load = f.newSwitchService()
        try {
            f.addDevice("untrusted", "192.0.2.21", fingerprint = null)
            f.addDevice("nocred", "192.0.2.22", credential = false)
            f.addDevice("dup1", "192.0.2.31")
            f.addDevice("dup2", "192.0.2.31")
            val body =
                """
                {"version":"v4.0.261230","request_id":"r","message_type":"IMPORT_FULL_TOPO",
                 "topology":{"oxc_nodes":[{"node_id":"192.0.2.10","port_num":272}],
                   "leaf_nodes":[{"node_id":"192.0.2.99","group_id":"1"},{"node_id":"192.0.2.21","group_id":"2"},
                                 {"node_id":"192.0.2.22","group_id":"3"}],
                   "spine_nodes":[{"node_id":"192.0.2.31","group_id":"4"}],
                   "edges":[
                     {"a_node_id":"192.0.2.99","a_node_port_id":"p1","b_node_id":"192.0.2.10","b_node_port_id":"Shelf0-1-P1OM256-1(R01/T01)"},
                     {"a_node_id":"192.0.2.21","a_node_port_id":"p1","b_node_id":"192.0.2.10","b_node_port_id":"Shelf0-1-P1OM256-1(R02/T02)"},
                     {"a_node_id":"192.0.2.22","a_node_port_id":"p1","b_node_id":"192.0.2.10","b_node_port_id":"Shelf0-1-P1OM256-1(R03/T03)"},
                     {"a_node_id":"192.0.2.31","a_node_port_id":"p1","b_node_id":"192.0.2.10","b_node_port_id":"Shelf0-1-P1OM256-1(R04/T04)"}
                   ]}}
                """.trimIndent()
            f.topology.onTopologyInstalled = { load.onTopologyChanged(it) }
            f.topology.importJson(body)
            f.waitFor {
                val v = load.viewJson()
                Regex("\"status\":\"UNAVAILABLE\"").findAll(v).count() == 4
            }
            val json = load.viewJson()
            assertTrue(json.contains("\"errorCode\":\"not_managed\""), json)
            assertTrue(json.contains("\"errorCode\":\"trust_not_confirmed\""), json)
            assertTrue(json.contains("\"errorCode\":\"credential_unavailable\""), json)
            assertTrue(json.contains("\"errorCode\":\"binding_not_unique\""), json)
            assertEquals(0, f.factory.opens.get(), "绑定不满足时绝不能打开 SSH 会话")
        } finally {
            load.close()
            f.close()
        }
    }

    @Test
    @DisplayName("并发：设备间不超过 maxConcurrent，单设备不并发；轮询间隔来自配置")
    fun boundedConcurrencyAndPollingConfig(
        @TempDir dir: Path,
    ) {
        val f = Fixture(dir)
        val load = f.newSwitchService(pollIntervalMs = 5_000, maxConcurrentReads = 2)
        try {
            val hosts = listOf("192.0.2.21", "192.0.2.22", "192.0.2.23", "192.0.2.24")
            for (host in hosts) f.addDevice("sw-${host.takeLast(2)}", host)
            val edges =
                hosts.joinToString(",") { host ->
                    """{"a_node_id":"$host","a_node_port_id":"400GE1/0/1:1","b_node_id":"192.0.2.50","b_node_port_id":"eth0"}"""
                }
            val leaves = hosts.joinToString(",") { host -> """{"node_id":"$host","group_id":"1"}""" }
            val body =
                """
                {"version":"v4.0.261230","request_id":"r","message_type":"IMPORT_FULL_TOPO",
                 "topology":{"oxc_nodes":[{"node_id":"192.0.2.10","port_num":272}],
                   "server_nodes":[{"node_id":"192.0.2.50"}],
                   "leaf_nodes":[$leaves],"edges":[$edges]}}
                """.trimIndent()
            val activeGlobal = AtomicInteger()
            val maxGlobal = AtomicInteger()
            val activePer = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
            val maxPer = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
            val completed = AtomicInteger()
            f.factory.handler = { config, _ ->
                val g = activeGlobal.incrementAndGet()
                maxGlobal.accumulateAndGet(g, Math::max)
                val per = activePer.computeIfAbsent(config.host) { AtomicInteger() }
                val p = per.incrementAndGet()
                maxPer.computeIfAbsent(config.host) { AtomicInteger() }.accumulateAndGet(p, Math::max)
                try {
                    Thread.sleep(80)
                    outputsFor()
                } finally {
                    activeGlobal.decrementAndGet()
                    per.decrementAndGet()
                    completed.incrementAndGet()
                }
            }
            f.topology.onTopologyInstalled = { load.onTopologyChanged(it) }
            f.topology.importJson(body)
            f.waitFor { Regex("\"status\":\"FRESH\"").findAll(load.viewJson()).count() == 4 }
            assertTrue(maxGlobal.get() <= 2, "设备间并发不得超过 maxConcurrentReads=${maxGlobal.get()}")
            assertTrue(maxGlobal.get() >= 2, "有界并发应真的并发：${maxGlobal.get()}")
            assertTrue(maxPer.values.all { it.get() <= 1 }, "单设备不得并发：$maxPer")
            assertTrue(load.viewJson().contains("\"pollIntervalSec\":5"))
            assertTrue(load.viewJson().contains("\"windowSec\":300"), "窗口来自设备输出，不是轮询间隔")
            assertEquals(4, completed.get())
        } finally {
            load.close()
            f.close()
        }
    }

    @Test
    @DisplayName("单设备互斥：在途时重复触发不会打开第二个 SSH 会话")
    fun singleDeviceMutualExclusion(
        @TempDir dir: Path,
    ) {
        val f = Fixture(dir)
        val load = f.newSwitchService()
        try {
            f.addDevice("sw-21", "192.0.2.21")
            val body =
                """
                {"version":"v4.0.261230","request_id":"r","message_type":"IMPORT_FULL_TOPO",
                 "topology":{"oxc_nodes":[{"node_id":"192.0.2.10","port_num":272}],
                   "leaf_nodes":[{"node_id":"192.0.2.21","group_id":"1"}],
                   "edges":[{"a_node_id":"192.0.2.21","a_node_port_id":"400GE1/0/1:1","b_node_id":"192.0.2.10","b_node_port_id":"Shelf0-1-P1OM256-1(R01/T01)"}]}}
                """.trimIndent()
            val gate = CountDownLatch(1)
            val started = CountDownLatch(1)
            f.factory.handler = { _, _ ->
                started.countDown()
                gate.await(3, TimeUnit.SECONDS)
                outputsFor()
            }
            f.topology.onTopologyInstalled = { load.onTopologyChanged(it) }
            f.topology.importJson(body)
            assertTrue(started.await(3, TimeUnit.SECONDS))
            repeat(3) { load.triggerRefresh() }
            Thread.sleep(60)
            assertEquals(1, f.factory.opens.get(), "单设备在途时不得并发新会话")
            gate.countDown()
            f.waitFor { load.viewJson().contains("\"status\":\"FRESH\"") }
            assertEquals(1, f.factory.opens.get())
        } finally {
            load.close()
            f.close()
        }
    }

    @Test
    @DisplayName("轮询可配置：autoSchedule 按配置间隔重复采集；env 配置解析")
    fun autoScheduleUsesConfiguredInterval(
        @TempDir dir: Path,
    ) {
        val cfg =
            SwitchPortLoadService.configFromEnv(
                mapOf(
                    SwitchPortLoadService.ENV_POLL_INTERVAL_MS to "1234",
                    SwitchPortLoadService.ENV_FRESHNESS_MS to "5000",
                    SwitchPortLoadService.ENV_STALE_RETENTION_MS to "9000",
                    SwitchPortLoadService.ENV_READ_TIMEOUT_MS to "4000",
                    SwitchPortLoadService.ENV_MAX_CONCURRENT to "3",
                    "BOGUS" to "x",
                ),
            )
        assertEquals(1234, cfg.pollIntervalMs)
        assertEquals(5000, cfg.freshnessMs)
        assertEquals(9000, cfg.staleRetentionMs)
        assertEquals(4000, cfg.readTimeoutMs)
        assertEquals(3, cfg.maxConcurrentReads)
        val f = Fixture(dir)
        val load =
            f.newSwitchService(
                pollIntervalMs = 100,
                freshnessMs = 60_000,
                staleRetentionMs = 120_000,
                autoSchedule = true,
            )
        try {
            f.addDevice("sw-21", "192.0.2.21")
            val body =
                """
                {"version":"v4.0.261230","request_id":"r","message_type":"IMPORT_FULL_TOPO",
                 "topology":{"oxc_nodes":[{"node_id":"192.0.2.10","port_num":272}],
                   "leaf_nodes":[{"node_id":"192.0.2.21","group_id":"1"}],
                   "edges":[{"a_node_id":"192.0.2.21","a_node_port_id":"400GE1/0/1:1","b_node_id":"192.0.2.10","b_node_port_id":"Shelf0-1-P1OM256-1(R01/T01)"}]}}
                """.trimIndent()
            f.topology.onTopologyInstalled = { load.onTopologyChanged(it) }
            load.start()
            f.topology.importJson(body)
            f.waitFor(3_000) { f.factory.opens.get() >= 2 }
        } finally {
            load.close()
            f.close()
        }
    }

    @Test
    @DisplayName("持久化表：完整节点/边随事务整体替换；重开数据库后仍可重建")
    fun persistenceRoundTrip(
        @TempDir dir: Path,
    ) {
        val f = Fixture(dir)
        try {
            val p = (OxcTopologyImport.parse(liveFormatBody()) as ImportParseResult.Ok).value
            val meta =
                com.oecm.host.store
                    .NetworkTopologyMetaRow(1, "d", p.version, 1L, p.requestId)
            f.store.networkTopology.replace(
                meta,
                p.oxcs.map {
                    com.oecm.host.store
                        .NetworkOxcRow(it.oxcIp, it.portNum)
                },
                p.attachments.map {
                    com.oecm.host.store.NetworkAttachmentRow(
                        it.oxcIp,
                        it.portNo,
                        it.switchId,
                        it.switchPortId,
                        it.switchKind.name,
                        it.groupId,
                    )
                },
                p.nodes.map {
                    com.oecm.host.store
                        .NetworkTopologyNodeRow(it.nodeId, it.role.name, it.groupId)
                },
                p.links.map {
                    com.oecm.host.store.NetworkTopologyLinkRow(
                        it.aNodeId,
                        it.aPortId,
                        it.bNodeId,
                        it.bPortId,
                    )
                },
            )
            assertEquals(
                6,
                f.store.networkTopology
                    .links()
                    .size,
            )
            assertEquals(
                p.nodes.size,
                f.store.networkTopology
                    .nodes()
                    .size,
            )
        } finally {
            f.close()
        }
        val reopened = SqliteStore.open(dir.resolve("oecm.db"))
        assertEquals(6, reopened.networkTopology.links().size)
        assertNotNull(reopened.networkTopology.nodes().firstOrNull { it.nodeId == "192.0.2.31" && it.role == "SPINE" })
    }

    companion object {
        private const val SECRET_PASSWORD = "S3cr3t-Pass-For-Test!"
    }
}
