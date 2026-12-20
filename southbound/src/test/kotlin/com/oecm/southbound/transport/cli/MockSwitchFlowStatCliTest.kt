/*
 * OECM — southbound / transport / cli (test)
 * 现行采集链路：真实 mock-device 交换机 SSH 服务 → 生产 SshSwitchCliSessionFactory
 *
 * 钉住 t4 finding（SWMOCK-FLOW-STAT-CMD）：
 *   · mock 的 shell 接受现行采集器固定命令 `display current-configuration | include flow-stat`；
 *   · 回显完整命令并在每台返回与其有效窗口一致的 `set flow-stat interval N`（不靠 detail 推导）；
 *   · 真实会话经由生产白名单/分页初始化（screen-length 0 temporary）后完整读到提示符；
 *   · 生产白名单仍拒绝近似/拼接的命令。
 */
package com.oecm.southbound.transport.cli

import com.oecm.mockdevice.MockSwitchCommands
import com.oecm.mockdevice.MockSwitchScenario
import com.oecm.mockdevice.startMockSwitchFleet
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

@Timeout(120)
class MockSwitchFlowStatCliTest {
    private val expectedIntervals =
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

    @Test
    @DisplayName("★★ 真实 SSH：生产 sessionFactory 对 8 台 mock 读 flow-stat 配置，逐台回显并返回该机有效窗口")
    fun `reads per device flow-stat interval over real ssh`(
        @TempDir dir: Path,
    ) {
        val fleet =
            startMockSwitchFleet(
                MockSwitchScenario.configs(port = 0, hostKeyDir = dir.resolve("keys")),
                MockSwitchScenario.topology(),
            )
        try {
            val factory = SshSwitchCliSessionFactory()
            val observed = LinkedHashMap<String, Int>()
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
                factory.open(config).use { session ->
                    val outputs =
                        session.runCommands(
                            listOf(
                                SwitchCliCommands.DISPLAY_INTERFACE_BRIEF,
                                SwitchCliCommands.DISPLAY_FLOW_STAT_CONFIG,
                            ),
                        )
                    assertEquals(2, outputs.size)
                    assertEquals(
                        listOf(
                            SwitchCliCommands.DISPLAY_INTERFACE_BRIEF,
                            SwitchCliCommands.DISPLAY_FLOW_STAT_CONFIG,
                        ),
                        outputs.map { it.command },
                    )
                    // 生产 shell 先在真实通道上发 screen-length 初始化，再按白名单发业务命令。
                    assertEquals(
                        listOf(
                            SwitchCliCommands.SCREEN_LENGTH_TEMPORARY,
                            SwitchCliCommands.DISPLAY_INTERFACE_BRIEF,
                            SwitchCliCommands.DISPLAY_FLOW_STAT_CONFIG,
                        ),
                        sw.receivedCommands,
                        "${sw.deviceId} 实际收到的命令序列",
                    )

                    val interval = expectedIntervals.getValue(sw.deviceId)
                    assertEquals(interval, sw.simulated.effectiveWindowSec(), "${sw.deviceId} 有效窗口")

                    val brief = outputs[0].output
                    assertTrue(brief.contains("Interface"), brief)
                    assertTrue(brief.trimEnd().endsWith(sw.prompt), "brief 必须完整到提示符：$brief")
                    assertFalse(brief.contains("Error: Unrecognized"), brief)

                    val flow = outputs[1].output
                    assertTrue(flow.contains(SwitchCliCommands.DISPLAY_FLOW_STAT_CONFIG), "必须回显完整命令：$flow")
                    assertTrue(flow.contains("set flow-stat interval $interval"), "${sw.deviceId}: $flow")
                    assertFalse(flow.contains("400GE"), "flow-stat 配置查询不得带回接口正文：$flow")
                    assertFalse(flow.contains("Error: Unrecognized"), flow)
                    assertTrue(flow.trimEnd().endsWith(sw.prompt), "flow-stat 必须完整到提示符：$flow")
                    val configLines = flow.lines().map { it.trim() }.filter { it.startsWith("set flow-stat interval") }
                    assertEquals(listOf("set flow-stat interval $interval"), configLines)
                    observed[sw.deviceId] = interval
                }
            }
            assertEquals(expectedIntervals, observed)
            // 一机一票的全局动态众数：10/60 各 3 台，平票取数值小者 = 10。
            val counts = observed.values.groupingBy { it }.eachCount()
            val best = counts.values.max()
            assertEquals(10, counts.filterValues { it == best }.keys.min())
        } finally {
            fleet.close()
        }
    }

    @Test
    @DisplayName("★ 生产白名单仍拒绝近似/拼接 flow-stat 命令（不发送任何字节）")
    fun `production whitelist rejects near flow-stat commands`() {
        assertTrue(SwitchCliCommands.isAllowed(SwitchCliCommands.DISPLAY_FLOW_STAT_CONFIG))
        assertEquals(
            "display current-configuration | include flow-stat",
            MockSwitchCommands.DISPLAY_FLOW_STAT_CONFIG,
        )
        for (bad in listOf(
            "display current-configuration",
            "display current-configuration|include flow-stat",
            " display current-configuration | include flow-stat",
            "display current-configuration | include flow-stat ",
            "display current-configuration | include flow-stat; reboot",
            "display current-configuration | include flow-stat | include up",
            "display current-configuration | include flow-stat\nsystem-view",
            "DISPLAY CURRENT-CONFIGURATION | INCLUDE FLOW-STAT",
        )) {
            assertFalse(SwitchCliCommands.isAllowed(bad), "白名单不应允许 $bad")
            assertThrows(IllegalArgumentException::class.java) { SwitchCliCommands.requireAllowed(bad) }
        }
    }
}
