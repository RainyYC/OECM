/*
 * OECM — mock-device (test)
 * `--mode switch-cli` 的参数解析 / 启动计划 / 横幅文本
 *
 * 这些是用户唯一直接接触的界面：模式/默认端口/设备选择/密钥路径/错误消息都不能静默。
 */
package com.oecm.mockdevice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class SwitchCliOptionsTest {
    @Test
    @DisplayName("缺省仍是 netconf（端口 830）；--mode switch-cli 缺省端口变 22，profile=full-topology")
    fun `mode defaults`() {
        val netconf = MainOptions.parse(emptyArray())
        assertEquals("netconf", netconf.mode)
        assertEquals(830, netconf.port)
        assertEquals(MockSwitchScenario.DEFAULT_PROFILE, netconf.profile)

        for (args in listOf(
            arrayOf("--mode", "switch-cli"),
            arrayOf("--mode=switch-cli"),
            arrayOf("--mode", "SWITCH-CLI"),
        )) {
            val o = MainOptions.parse(args)
            assertEquals("switch-cli", o.mode)
            assertEquals(22, o.port, "switch-cli 缺省端口必须是 22")
            assertEquals("full-topology", o.profile)
            assertNull(o.deviceId)
            assertNull(o.bindHost)
        }
        // 显式 --port 不被覆盖。
        assertEquals(0, MainOptions.parse(arrayOf("--mode", "switch-cli", "--port", "0")).port)
        assertEquals(2222, MainOptions.parse(arrayOf("--port=2222", "--mode=switch-cli")).port)
    }

    @Test
    @DisplayName("★ 缺省（无 --device-id）→ 8 台并行计划：固定 127/8 地址、默认每机独立持久密钥")
    fun `fleet plan`() {
        val o = MainOptions.parse(arrayOf("--mode", "switch-cli", "--port", "0"))
        val plan = switchCliPlan(o)
        assertTrue(plan.fleet)
        assertEquals("full-topology", plan.profile)
        assertEquals(8, plan.configs.size)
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
            plan.configs.map { it.host },
        )
        assertEquals(List(8) { 0 }, plan.configs.map { it.port })
        assertTrue(plan.configs.all { it.simulated.nodeId == it.host })
        assertTrue(plan.configs.all { it.hostKeyPath != null })
        assertEquals(
            8,
            plan.configs
                .map { it.hostKeyPath }
                .toSet()
                .size,
        )
        for (c in plan.configs) {
            assertTrue(c.hostKeyPath!!.toString().contains(c.simulated.deviceId), "${c.hostKeyPath}")
            assertTrue(c.hostKeyPath!!.toString().contains(".oecm"), "默认密钥在用户目录下：${c.hostKeyPath}")
        }
        assertEquals(128, plan.topology.edges.size)
        assertEquals(160, plan.topology.switchPortCount)
        assertNull(plan.topologyOut)

        // --host-key-dir / --topology-out / --no-persistent-host-key
        val dir = Path.of("/tmp/oecm-switch-keys-example")
        val o2 =
            MainOptions.parse(
                arrayOf(
                    "--mode",
                    "switch-cli",
                    "--host-key-dir",
                    dir.toString(),
                    "--topology-out",
                    "/tmp/oecm-topology.json",
                    "--username",
                    "u1",
                    "--password",
                    "p1",
                ),
            )
        val plan2 = switchCliPlan(o2)
        assertEquals(dir.resolve("leaf-1.ser"), plan2.configs.first().hostKeyPath)
        assertEquals(dir.resolve("spine-4.ser"), plan2.configs.last().hostKeyPath)
        assertEquals("/tmp/oecm-topology.json", plan2.topologyOut.toString())
        assertTrue(plan2.configs.all { it.username == "u1" && it.password == "p1" })

        val ephemeral =
            switchCliPlan(
                MainOptions.parse(arrayOf("--mode", "switch-cli", "--no-persistent-host-key")),
            )
        assertTrue(ephemeral.configs.all { it.hostKeyPath == null })
    }

    @Test
    @DisplayName("★ 单台计划：--device-id 接受别名或 nodeId；--bind-host/--host-key 按单台处理")
    fun `single plan`() {
        val o =
            MainOptions.parse(
                arrayOf(
                    "--mode",
                    "switch-cli",
                    "--device-id",
                    "leaf-1",
                    "--bind-host",
                    "127.0.0.21",
                    "--port",
                    "0",
                    "--host-key",
                    "/tmp/leaf1-key.ser",
                    "--topology-out",
                    "/tmp/topo.json",
                ),
            )
        val plan = switchCliPlan(o)
        assertFalse(plan.fleet)
        assertEquals(1, plan.configs.size)
        val c = plan.configs.single()
        assertEquals("leaf-1", c.simulated.deviceId)
        assertEquals("127.0.0.21", c.host)
        assertEquals(0, c.port)
        assertEquals(Path.of("/tmp/leaf1-key.ser"), c.hostKeyPath)
        assertEquals("<mock-leaf-1>", c.prompt)
        assertEquals("/tmp/topo.json", plan.topologyOut.toString())
        // 拓扑导出仍是完整拓扑（8 台），不是单台子集。
        assertEquals(8, plan.topology.switches.size)

        // 用 nodeId 也能选中同一台；不给 --bind-host 时默认用该设备 nodeId。
        val byNode =
            switchCliPlan(
                MainOptions.parse(arrayOf("--mode", "switch-cli", "--device-id", "127.0.0.21")),
            )
        assertEquals(
            "leaf-1",
            byNode.configs
                .single()
                .simulated.deviceId,
        )
        assertEquals("127.0.0.21", byNode.configs.single().host)
        assertEquals(22, byNode.configs.single().port)
        assertTrue(
            byNode.configs
                .single()
                .hostKeyPath!!
                .toString()
                .endsWith("leaf-1.ser"),
        )

        // 单台可用 --host-key-dir 推断路径。
        val viaDir =
            switchCliPlan(
                MainOptions.parse(
                    arrayOf("--mode", "switch-cli", "--device-id", "spine-2", "--host-key-dir", "/tmp/keys2"),
                ),
            )
        assertEquals(Path.of("/tmp/keys2/spine-2.ser"), viaDir.configs.single().hostKeyPath)
        assertEquals("127.0.0.32", viaDir.configs.single().host)
    }

    @Test
    @DisplayName("★ 参数错误明确拒绝（不静默忽略）：模式/选项归属/绑定/密钥/profile/设备")
    fun `invalid combinations are rejected`() {
        fun reject(
            vararg args: String,
            mustContain: String? = null,
        ) {
            val ex = assertThrows(UsageException::class.java) { MainOptions.parse(arrayOf(*args)) }
            if (mustContain != null) assertTrue(ex.message!!.contains(mustContain), "error=${ex.message}")
        }
        reject("--mode", "bogus", mustContain = "switch-cli")
        reject("--device-id", "leaf-1", mustContain = "switch-cli") // netconf 模式不接受
        reject("--bind-host", "127.0.0.21", mustContain = "switch-cli")
        reject("--host-key-dir", "/tmp/x", mustContain = "switch-cli")
        reject("--topology-out", "/tmp/x", mustContain = "switch-cli")
        reject("--profile", "full-topology", mustContain = "switch-cli")
        reject("--mode", "switch-cli", "--bind-host", "127.0.0.21", mustContain = "--device-id")
        reject("--mode", "switch-cli", "--host-key", "/tmp/x", mustContain = "--host-key-dir")
        reject("--mode", "switch-cli", "--scenario", "real-field", mustContain = "--profile")
        reject("--mode", "switch-cli", "--device-id", "leaf-1", "--bind-host", "10.0.0.1", mustContain = "127/8")

        // 未知 profile / 设备在计划阶段拒绝，并列出可选项。
        val badProfile =
            assertThrows(UsageException::class.java) {
                switchCliPlan(MainOptions.parse(arrayOf("--mode", "switch-cli", "--profile", "nope")))
            }
        assertTrue(badProfile.message!!.contains("full-topology"), badProfile.message)
        val badDevice =
            assertThrows(UsageException::class.java) {
                switchCliPlan(MainOptions.parse(arrayOf("--mode", "switch-cli", "--device-id", "leaf-9")))
            }
        assertTrue(badDevice.message!!.contains("leaf-1"), badDevice.message)
        assertTrue(badDevice.message!!.contains("127.0.0.21"), badDevice.message)

        // netconf 既有参数仍可用（不回归）：--host-key 在 netconf 下仍合法。
        val netconf = MainOptions.parse(arrayOf("--host-key=/tmp/n.ser", "--scenario=real-field"))
        assertEquals(Path.of("/tmp/n.ser"), netconf.hostKeyPath)
        assertEquals("real-field", netconf.scenario)
        assertEquals("netconf", netconf.mode)
    }

    @Test
    @DisplayName("★ --help 是纯文本并列出 switch-cli 关键开关；switch-cli 横幅逐行纯文本且不打印口令")
    fun `usage and banner text contracts`(
        @TempDir dir: Path,
    ) {
        val usage = MainOptions.USAGE
        PlainText.assertPlain("MainOptions.USAGE", usage)
        for (needle in listOf(
            "--mode switch-cli",
            "--device-id",
            "--bind-host",
            "--host-key-dir",
            "--topology-out",
            "--profile",
            "full-topology",
            "display interface brief",
            "display current-configuration | include flow-stat",
        )) {
            assertTrue(usage.contains(needle), "用法应说明 '$needle'")
        }
        assertTrue(usage.contains("--scenario") && usage.contains("--no-persistent-host-key"))

        val sw = MockSwitchScenario.switchOf("leaf-1")
        val cfg =
            MockSwitchConfig(
                simulated = sw,
                host = sw.nodeId,
                port = 0,
                hostKeyPath = dir.resolve("leaf-1.ser"),
            )
        startMockSwitch(cfg).use { h ->
            val topology = MockSwitchScenario.topology()
            val lines = switchBannerLines(listOf(h), topology, Path.of("/tmp/topo.json"), fleetOverride = false)
            PlainText.assertPlainLines("switch-cli 横幅", lines)
            val text = lines.joinToString("\n")
            assertTrue(text.contains("leaf-1"), text)
            assertTrue(text.contains("${h.host}:${h.port}"), text)
            assertTrue(text.contains(h.hostKeyFingerprint), text)
            assertTrue(text.contains(h.hostKeyKnownHostsLine), text)
            assertTrue(text.contains("4 Leaf / 4 Spine / 8 Server / 2 OXC"), text)
            assertTrue(text.contains("128 条边"), text)
            assertTrue(text.contains("160 个交换机端口"), text)
            assertTrue(text.contains("screen-length 0 temporary"), text)
            assertTrue(text.contains("display current-configuration | include flow-stat"), text)
            assertTrue(text.contains("set flow-stat interval 10"), text)
            assertTrue(text.contains("/tmp/topo.json"), text)
            assertTrue(text.contains("<mock-leaf-1>"), text)
            assertFalse(text.contains("mockpass"), "横幅不得打印口令")
            assertFalse(text.contains("password"), "横幅不得打印口令字段")
        }
        // switch-cli 模式 --list-scenarios 用 switch 说明（纯文本）。
        PlainText.assertPlain("MockSwitchScenario.describe()", MockSwitchScenario.describe())
    }
}
