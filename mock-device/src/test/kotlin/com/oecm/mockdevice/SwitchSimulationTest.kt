/*
 * OECM — mock-device (test)
 * 全拓扑交换机仿真：合成拓扑规模/地址、端口名与 breakout 后缀、窗口分配、
 * 未知/缺失分支、确定性输出与导入 JSON（不启动 SSH；真实 shell 见 SwitchCliServerTest）
 */
package com.oecm.mockdevice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class SwitchSimulationTest {
    private val topology: MockSwitchTopology get() = MockSwitchScenario.topology()

    private fun leaf(n: Int): SimulatedSwitch = MockSwitchScenario.switchOf("leaf-$n")

    private fun spine(n: Int): SimulatedSwitch = MockSwitchScenario.switchOf("spine-$n")

    @Test
    @DisplayName("★ 固定拓扑：4 Leaf + 4 Spine + 8 Server + 2 OXC；128 边 = 64/32/32；160 个交换机端口")
    fun `topology shape and counts`() {
        val t = topology
        assertEquals(4, t.leafCount)
        assertEquals(4, t.spineCount)
        assertEquals(8, t.servers.size)
        assertEquals(2, t.oxcs.size)
        assertEquals(128, t.edges.size)
        assertEquals(160, t.switchPortCount)
        assertEquals(listOf(24, 24, 24, 24, 16, 16, 16, 16), t.switches.map { it.ports.size })

        val leafHosts = t.leaves.map { it.nodeId }
        val spineHosts = t.spines.map { it.nodeId }
        assertEquals(listOf("127.0.0.21", "127.0.0.22", "127.0.0.23", "127.0.0.24"), leafHosts)
        assertEquals(listOf("127.0.0.31", "127.0.0.32", "127.0.0.33", "127.0.0.34"), spineHosts)
        assertEquals((101..108).map { "127.0.0.$it" }, t.servers.map { it.nodeId })
        assertEquals(listOf("127.0.0.111", "127.0.0.112"), t.oxcs.map { it.nodeId })
        assertTrue((leafHosts + spineHosts).all { isLoopbackIpv4(it) })

        val switchIds = (t.leaves + t.spines).map { it.nodeId }.toSet()
        val leafServers = t.edges.count { it.aNodeId in switchIds && it.bNodeId.startsWith("127.0.0.10") }
        val leafSpines =
            t.edges.count {
                (it.aNodeId in t.leaves.map { n -> n.nodeId } && it.bNodeId in spineHosts) ||
                    (it.bNodeId in t.leaves.map { n -> n.nodeId } && it.aNodeId in spineHosts)
            }
        val spineOxcs = t.edges.count { it.aNodeId in spineHosts && it.bNodeId in setOf("127.0.0.111", "127.0.0.112") }
        assertEquals(64, leafServers)
        assertEquals(32, leafSpines)
        assertEquals(32, spineOxcs)
        assertEquals(128, leafServers + leafSpines + spineOxcs)

        // 拓扑边里的交换机侧端口与生成端口一一对应（不多不少）。
        val edgeSwitchPorts =
            t.edges.flatMap { e ->
                buildList {
                    if (e.aNodeId in switchIds) add(e.aNodeId to e.aPortId)
                    if (e.bNodeId in switchIds) add(e.bNodeId to e.bPortId)
                }
            }
        val generated = t.switches.flatMap { sw -> sw.ports.map { sw.nodeId to it.portId } }
        assertEquals(generated.size, edgeSwitchPorts.size)
        assertEquals(generated.toSet(), edgeSwitchPorts.toSet())
    }

    @Test
    @DisplayName("★ 端口名保留 breakout 冒号后缀：明确含 400GE1/0/17:1 与 400GE1/0/18:2（及对应 Spine 口）")
    fun `breakout port names are preserved`() {
        val l1 = leaf(1)
        val ports = l1.ports.map { it.portId }
        assertTrue("400GE1/0/17:1" in ports)
        assertTrue("400GE1/0/18:2" in ports)
        // 奇数 ordinal 是 :1、偶数是 :2，且没有丢冒号后缀。
        assertTrue(ports.all { Regex("^400GE1/0/\\d+:[12]$").matches(it) }, "$ports")
        assertEquals(24, ports.distinct().size)

        // 边端点里也逐字保留这些名字；Leaf 17:1 → Spine 1:1，Leaf 18:2 → Spine 1? 对应 Spine 2:2
        val edge17 =
            topology.edges.single {
                it.aNodeId == "127.0.0.21" && it.aPortId == "400GE1/0/17:1"
            }
        assertEquals("127.0.0.31", edge17.bNodeId)
        assertEquals("400GE1/0/1:1", edge17.bPortId)
        val edge18 =
            topology.edges.single {
                it.aNodeId == "127.0.0.21" && it.aPortId == "400GE1/0/18:2"
            }
        assertEquals("127.0.0.32", edge18.bNodeId)
        assertEquals("400GE1/0/1:1", edge18.bPortId)
        // 对应的 Spine 侧也有 :2 breakout 口（Leaf .21 的 ordinal21 → Spine .31 的 ordinal2）。
        val edgeSpineBreakout =
            topology.edges.single {
                it.aNodeId == "127.0.0.21" && it.aPortId == "400GE1/0/21:1"
            }
        assertEquals("127.0.0.31", edgeSpineBreakout.bNodeId)
        assertEquals("400GE1/0/2:2", edgeSpineBreakout.bPortId)
        // Spine 的端口也都有 :1/:2 后缀。
        for (s in (1..4).map { spine(it) }) {
            assertTrue(s.ports.all { Regex("^400GE1/0/\\d+:[12]$").matches(it.portId) })
        }
    }

    @Test
    @DisplayName("★ 窗口规则：每台主导窗口固定表；Leaf 12/6/6、Spine 8/4/4；每台含 10/60/300；全局众数=10")
    fun `window distribution is deterministic`() {
        val expectedDominant =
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
        for (sw in topology.switches) {
            val dom = expectedDominant.getValue(sw.deviceId)
            assertEquals(dom, sw.dominantWindowSec)
            assertEquals(dom, sw.effectiveWindowSec(), "众数应等于主导窗口（${sw.deviceId}）")
            assertEquals("set flow-stat interval $dom", sw.flowStatConfigText())
            val others = listOf(10, 60, 300).filter { it != dom }.sorted()
            val counts = sw.ports.groupingBy { it.windowSec }.eachCount()
            assertEquals(setOf(10, 60, 300), counts.keys, "${sw.deviceId} 必须同时含 10/60/300")
            if (sw.role == MockSwitchRole.LEAF) {
                assertEquals(12, counts[dom])
                assertEquals(6, counts[others[0]])
                assertEquals(6, counts[others[1]])
            } else {
                assertEquals(8, counts[dom])
                assertEquals(4, counts[others[0]])
                assertEquals(4, counts[others[1]])
            }
            // 固定分配：排序后 index%4==0 → A；index%4==2 → B；其余主导。
            sw.ports.forEachIndexed { i, p ->
                val expected =
                    when {
                        i % 4 == 0 -> others[0]
                        i % 4 == 2 -> others[1]
                        else -> dom
                    }
                assertEquals(expected, p.windowSec, "${sw.deviceId} ${p.portId} index=$i")
            }
        }
        // 一机一票：10/60 各 3 台、300 两台 ⇒ 平票取最小 = 10。
        assertEquals(10, topology.expectedGlobalWindowSec)
        assertEquals(10, modeOfWindows(topology.switches.map { it.effectiveWindowSec() }))
    }

    @Test
    @DisplayName("★ flow-stat 配置文本：每台与 effectiveWindowSec 一致、全局众数 10；无有效窗口时拒绝伪造 300")
    fun `flow-stat config text matches effective window and never invents a default`() {
        val expected =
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
        for (sw in topology.switches) {
            val interval = expected.getValue(sw.deviceId)
            assertEquals(interval, sw.effectiveWindowSec())
            assertEquals("set flow-stat interval $interval", sw.flowStatConfigText())
            assertEquals("set flow-stat interval ${sw.effectiveWindowSec()}", sw.flowStatConfigText())
            assertFalse(sw.flowStatConfigText().contains("Error"))
            assertEquals(1, sw.flowStatConfigText().lines().size)
        }
        // 一机一票动态众数 = 10（10/60 各 3 台，平票取小）。
        val intervals = topology.switches.map { it.effectiveWindowSec() }
        assertEquals(10, modeOfWindows(intervals))
        assertEquals(300, intervals.count { it == 300 }.let { if (it == 2) 300 else -1 })

        // 未知窗口（端口没有 windowSec）⇒ 不编造 300 默认值，明确失败。
        val noWindow =
            SimulatedSwitch(
                deviceId = "leaf-x",
                nodeId = "127.0.0.99",
                role = MockSwitchRole.LEAF,
                groupId = "1",
                prompt = "<mock-leaf-x>",
                dominantWindowSec = 10,
                ports =
                    listOf(
                        SimulatedSwitchPort(
                            portId = "400GE1/0/1:1",
                            phy = "up",
                            protocol = "up",
                            inUtiPercent = 1.0,
                            outUtiPercent = 2.0,
                            windowSec = null,
                            inRateBitsPerSec = 0L,
                            outRateBitsPerSec = 0L,
                        ),
                    ),
            )
        assertNull(noWindow.effectiveWindowSec())
        val ex = assertThrows(IllegalStateException::class.java) { noWindow.flowStatConfigText() }
        assertTrue(ex.message!!.contains("没有有效端口窗口"), ex.message)
    }

    @Test
    @DisplayName("★ 精确命令白名单：含生产 flow-stat 配置查询；同义近似/大小写/拼接均不在白名单")
    fun `flow-stat command whitelist is exact`() {
        assertEquals(
            "display current-configuration | include flow-stat",
            MockSwitchCommands.DISPLAY_FLOW_STAT_CONFIG,
        )
        assertEquals(
            setOf(
                "screen-length 0 temporary",
                "display interface brief",
                "display interface",
                "display current-configuration | include flow-stat",
            ),
            MockSwitchCommands.ALLOWED.toSet(),
        )
        assertTrue(MockSwitchCommands.isAllowed(MockSwitchCommands.DISPLAY_FLOW_STAT_CONFIG))
        for (bad in listOf(
            "display current-configuration",
            "display current-configuration | include flow-status",
            "display current-configuration|include flow-stat",
            "display current-configuration | include flow-stat ",
            " display current-configuration | include flow-stat",
            "display current-configuration | include flow-stat; reboot",
            "display current-configuration | include flow-stat | include up",
            "DISPLAY CURRENT-CONFIGURATION | INCLUDE FLOW-STAT",
        )) {
            assertFalse(MockSwitchCommands.isAllowed(bad), "不应允许近似命令：$bad")
        }
    }

    @Test
    @DisplayName("★ 未知/缺失分支：leaf-1 ordinal24 全是 '-'（null）；leaf-2 ordinal23 brief 缺行但拓扑保留")
    fun `unknown and missing branches are fixed`() {
        val l1 = leaf(1)
        val unknown = l1.portById("400GE1/0/24:2")!!
        assertNull(unknown.phy)
        assertNull(unknown.protocol)
        assertNull(unknown.inUtiPercent)
        assertNull(unknown.outUtiPercent)
        assertTrue(unknown.presentInBrief)
        assertNotNull(unknown.windowSec)
        val brief1 = l1.briefText()
        val row24 = brief1.lines().single { it.trimStart().startsWith("400GE1/0/24:2 ") }
        val tokens = row24.trim().split(Regex("\\s+"))
        assertEquals(listOf("400GE1/0/24:2", "-", "-", "-", "-", "0", "0"), tokens)
        // 其它端口（含其它设备的 ordinal 24）没有未知值。
        for (sw in topology.switches) {
            val unknownPorts = sw.ports.filter { it.inUtiPercent == null || it.outUtiPercent == null }
            if (sw.deviceId == "leaf-1") {
                assertEquals(listOf("400GE1/0/24:2"), unknownPorts.map { it.portId })
            } else {
                assertTrue(unknownPorts.isEmpty(), "${sw.deviceId} 不应有未知端口：$unknownPorts")
            }
        }

        val l2 = leaf(2)
        val missing = l2.portById("400GE1/0/23:1")!!
        assertFalse(missing.presentInBrief, "leaf-2 ordinal23 在 brief 里必须缺行")
        assertNotNull(missing.inUtiPercent, "样本仍有值，只是 brief 不输出")
        val brief2 = l2.briefText()
        assertFalse(brief2.lines().any { it.trimStart().startsWith("400GE1/0/23:1 ") }, brief2)
        assertEquals(23, brief2.lines().count { it.trimStart().startsWith("400GE1/0/") })
        // detail 仍有该端口块（拓扑/详情仍保留端口）。
        assertTrue(l2.detailText().contains("400GE1/0/23:1 current state : UP"))
        assertEquals(
            24,
            l2.detailText().lines().count {
                Regex("^400GE1/0/\\d+:[12] current state : (UP|DOWN)$").matches(it)
            },
        )
        // 其它设备没有 brief 缺行。
        for (sw in topology.switches.filter { it.deviceId != "leaf-2" }) {
            assertTrue(sw.ports.all { it.presentInBrief }, "${sw.deviceId} 不应有 brief 缺行")
        }
    }

    @Test
    @DisplayName("★ VRP 输出形态：brief 表头/行 7 列；detail 每个端口块含 current state 与 Last N seconds")
    fun `vrp output shapes`() {
        val sw = leaf(1)
        val briefLines = sw.briefText().lines()
        assertTrue(briefLines[0].startsWith("PHY:"))
        val header = briefLines[1].trim().split(Regex("\\s+"))
        assertEquals(listOf("Interface", "PHY", "Protocol", "InUti", "OutUti", "inErrors", "outErrors"), header)
        val rows = briefLines.drop(2)
        assertEquals(24, rows.size, "leaf-1 24 口全在 brief（含 1 个未知行）")
        for (row in rows) {
            val tokens = row.trim().split(Regex("\\s+"))
            assertEquals(7, tokens.size, "brief 行应有 7 列：$row")
            assertTrue(Regex("^400GE1/0/\\d+:[12]$").matches(tokens[0]), tokens[0])
            assertTrue(tokens[3] == "-" || Regex("^\\d+\\.\\d{2}%$").matches(tokens[3]), tokens[3])
            assertTrue(tokens[4] == "-" || Regex("^\\d+\\.\\d{2}%$").matches(tokens[4]), tokens[4])
        }

        val detail = sw.detailText()
        val headers = detail.lines().filter { Regex("^400GE1/0/\\d+:[12] current state : (UP|DOWN)$").matches(it) }
        assertEquals(24, headers.size)
        val windowLines = detail.lines().filter { it.startsWith("Last ") }
        assertEquals(24 * 2, windowLines.size)
        for (line in windowLines) {
            assertTrue(
                Regex("^Last (10|60|300) seconds (input|output) rate \\d+ bits/sec, \\d+ packets/sec$").matches(line),
                line,
            )
        }
        // 未知值端口 detail 状态 DOWN；其余 UP。
        assertTrue(detail.contains("400GE1/0/24:2 current state : DOWN"))
        assertTrue(detail.contains("400GE1/0/1:1 current state : UP"))
        // 无 speed 后缀作为主 fixture 名（避免与 parser 归一化混在一起）。
        assertFalse(sw.briefText().contains("(200GE)"))
    }

    @Test
    @DisplayName("★ 确定性：输出只由设备+端口决定（同一调用/新构造完全一致；不同端口值不同）")
    fun `outputs are deterministic`() {
        val a = MockSwitchScenario.topology()
        val b = MockSwitchScenario.topology()
        assertEquals(a.importJson(), b.importJson())
        for (sw in a.switches) {
            assertEquals(sw.briefText(), b.switchByDeviceId(sw.deviceId)!!.briefText())
            assertEquals(sw.detailText(), b.switchByDeviceId(sw.deviceId)!!.detailText())
        }
        // 同一端口重复渲染稳定；不同端口利用率不全相同。
        val l1 = a.switchByDeviceId("leaf-1")!!
        assertEquals(l1.briefText(), l1.briefText())
        val values = l1.ports.filter { it.inUtiPercent != null }.map { it.inUtiPercent!! }
        assertTrue(values.distinct().size > 10, "样本值应有足够差异：$values")
        assertTrue(values.all { it >= 0.0 && it <= 98.5 })
    }

    @Test
    @DisplayName("★ 导入 JSON：IMPORT_FULL_TOPO v4.0，全 127/8 节点、128 边、不含凭据/现场地址")
    fun `import json is synthetic and complete`() {
        val json = MockSwitchScenario.importJson()
        assertTrue(json.contains("\"version\": \"v4.0.261230\""))
        assertTrue(json.contains("\"message_type\": \"IMPORT_FULL_TOPO\""))
        assertTrue(json.contains("\"oxc_nodes\": [{\"node_id\": \"127.0.0.111\", \"port_num\": 272}"))
        assertTrue(json.contains("127.0.0.112"))
        assertEquals(8, Regex("\"node_id\": \"127\\.0\\.0\\.10[1-8]\"").findAll(json).count())
        assertEquals(4, Regex("\"node_id\": \"127\\.0\\.0\\.2[1-4]\"").findAll(json).count())
        assertEquals(4, Regex("\"node_id\": \"127\\.0\\.0\\.3[1-4]\"").findAll(json).count())
        assertEquals(128, Regex("\"a_node_id\"").findAll(json).count())
        // 不含任何非合成地址/凭据关键字。
        assertFalse(json.contains("192.0.2."))
        assertFalse(json.contains("10.0."))
        assertFalse(json.contains("mockpass"))
        assertFalse(json.contains("password"))
        assertTrue(json.contains("\"a_node_port_id\": \"400GE1/0/17:1\""))
        assertTrue(json.contains("\"a_node_port_id\": \"400GE1/0/18:2\""))
        assertTrue(json.contains("\"b_node_port_id\": \"400GE1/0/2:2\""))
        assertTrue(json.contains("Shelf0-1-P1OM256-1(R01/T01)"))
        assertTrue(json.contains("Shelf0-1-P1OM256-1(T02/R02)"), "偶数 pair 应交替为 T/R 写法")
    }

    @Test
    @DisplayName("★ 配置与默认值：8 台映射、每机独立 hostkey 路径、默认端口 22、未知 profile/设备被明确拒绝")
    fun `configs and defaults`(
        @TempDir dir: Path,
    ) {
        val configs = MockSwitchScenario.configs(hostKeyDir = dir)
        assertEquals(8, configs.size)
        assertEquals(
            listOf(
                "127.0.0.21",
                "127.0.0.22",
                "127.0.0.23",
                "127.0.0.24",
                "127.0.0.31",
                "127.0.0.32",
                "127.0.0.33",
                "127.0.0.34",
            ),
            configs.map { it.host },
        )
        assertEquals(configs.map { it.host }, configs.map { it.simulated.nodeId }, "host 必须等于拓扑 nodeId")
        assertEquals(List(8) { 22 }, configs.map { it.port })
        assertEquals(8, configs.map { it.hostKeyPath }.distinct().size)
        configs.forEach { c ->
            assertEquals(dir.resolve("${c.simulated.deviceId}.ser"), c.hostKeyPath)
        }
        assertEquals(
            listOf(
                "<mock-leaf-1>",
                "<mock-leaf-2>",
                "<mock-leaf-3>",
                "<mock-leaf-4>",
                "<mock-spine-1>",
                "<mock-spine-2>",
                "<mock-spine-3>",
                "<mock-spine-4>",
            ),
            configs.map { it.prompt },
        )
        // 临时密钥：hostKeyDir=null -> 每台 hostKeyPath 为 null。
        assertTrue(MockSwitchScenario.configs(hostKeyDir = null).all { it.hostKeyPath == null })
        // 单台解析别名与 nodeId 等价。
        val byAlias = MockSwitchScenario.switchOf("leaf-1")
        val byNode = MockSwitchScenario.switchOf("127.0.0.21")
        assertEquals(byAlias.deviceId, byNode.deviceId)
        val single = MockSwitchScenario.config("spine-2", port = 0, hostKeyPath = dir.resolve("x.ser"))
        assertEquals("127.0.0.32", single.host)
        assertEquals(0, single.port)
        assertEquals(dir.resolve("x.ser"), single.hostKeyPath)

        // 未知 profile / 设备：错误消息要列可选值（别让人猜）。
        val badProfile = assertThrows(IllegalArgumentException::class.java) { MockSwitchScenario.topology("nope") }
        assertTrue(badProfile.message!!.contains("full-topology"), badProfile.message)
        val badDevice = assertThrows(IllegalArgumentException::class.java) { MockSwitchScenario.switchOf("leaf-9") }
        assertTrue(badDevice.message!!.contains("leaf-1"), badDevice.message)
        assertTrue(badDevice.message!!.contains("127.0.0.21"), badDevice.message)
    }

    @Test
    @DisplayName("★ 只允许 127/8：非回环/主机名/IPv6/非法八位组一律在配置构造期拒绝")
    fun `config rejects non-loopback hosts`(
        @TempDir dir: Path,
    ) {
        val sw = MockSwitchScenario.switchOf("leaf-1")
        val badHosts =
            listOf("0.0.0.0", "10.0.0.1", "192.168.1.1", "localhost", "127.0.0.256", "127.0.0", "::1", "127.0.0.01", "")
        for (h in badHosts) {
            val ex =
                assertThrows(IllegalArgumentException::class.java) {
                    MockSwitchConfig(simulated = sw, host = h, port = 0)
                }
            assertTrue(ex.message!!.contains("127/8"), "$h: ${ex.message}")
        }
        // 合法回环（不仅是 127.0.0.1）。
        for (h in listOf("127.0.0.1", "127.0.0.21", "127.255.255.254")) {
            val c = MockSwitchConfig(simulated = sw, host = h, port = 0)
            assertEquals(h, c.host)
        }
        // 配置的 toString 不泄露口令。
        val cfg = MockSwitchConfig(simulated = sw, host = "127.0.0.21", port = 0, password = "not-printed-secret")
        assertFalse(cfg.toString().contains("not-printed-secret"))
        assertTrue(cfg.toString().contains("password=***"))
    }

    @Test
    @DisplayName("★ 说明文本是纯文本（--list-scenarios 在 switch-cli 下用）")
    fun `describe is plain text`() {
        val text = MockSwitchScenario.describe()
        PlainText.assertPlain("MockSwitchScenario.describe()", text)
        for (id in listOf("leaf-1", "leaf-4", "spine-1", "spine-4")) {
            assertTrue(text.contains(id), "说明应列出设备 $id：\n$text")
        }
        assertTrue(text.contains("400GE1/0/24:2") && text.contains("400GE1/0/23:1"), text)
        assertEquals("full-topology", MockSwitchScenario.profiles.single())
        assertNotEquals(0, text.length)
    }
}
