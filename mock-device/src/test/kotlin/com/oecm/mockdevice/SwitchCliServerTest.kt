/*
 * OECM — mock-device (test)
 * 真实 loopback SSH 交换机 mock：认证/主机密钥、交互 shell 白名单、VRP 输出、
 * 8 台并行、每机独立持久主机密钥、生命周期与 250ms 静默兜底下的完整输出。
 *
 * ⚠️ 读取用与 southbound SshSwitchCliSession 相同的逻辑（完整提示符 + 250ms 静默兜底），
 *    不额外等待；若服务端输出被截断，这里会直接失败（而不是被"多等一会"掩盖）。
 */
package com.oecm.mockdevice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@DisplayName("交换机 SSH mock：真实 loopback shell / 安全 / 全拓扑并行")
@Timeout(180)
class SwitchCliServerTest {
    private fun leafConfig(
        id: String,
        dir: Path,
        port: Int = 0,
        host: String? = null,
        keyName: String = "$id.ser",
    ): MockSwitchConfig {
        val sw = MockSwitchScenario.switchOf(id)
        return MockSwitchConfig(
            simulated = sw,
            host = host ?: sw.nodeId,
            port = port,
            hostKeyPath = dir.resolve(keyName),
        )
    }

    private fun startLeaf(
        id: String,
        dir: Path,
        port: Int = 0,
    ): MockSwitchHandle = startMockSwitch(leafConfig(id, dir, port))

    // ========================================================================
    // 一、认证与主机密钥
    // ========================================================================

    @Test
    @DisplayName("★★ 错口令/错用户名被拒；正确凭据能开 shell；公钥认证恒为 0 次")
    fun `credentials are really checked`(
        @TempDir dir: Path,
    ) {
        startLeaf("leaf-1", dir).use { d ->
            val wrongPass =
                assertThrows(Exception::class.java) {
                    SwitchCliRawClient
                        .connect(d.host, d.port, d.username, "not-the-password", setOf(d.hostKeyFingerprint))
                        .let { (ssh, s) ->
                            s.close(true)
                            ssh.stop()
                        }
                }
            assertTrue(
                wrongPass.message!!.contains("auth", ignoreCase = true) ||
                    wrongPass.javaClass.simpleName.contains("Auth", ignoreCase = true),
                "拒绝原因应指向认证失败：${wrongPass::class.simpleName}: ${wrongPass.message}",
            )
            assertThrows(Exception::class.java) {
                SwitchCliRawClient
                    .connect(d.host, d.port, "root", d.password, setOf(d.hostKeyFingerprint))
                    .let { (ssh, s) ->
                        s.close(true)
                        ssh.stop()
                    }
            }
            // 正确凭据 + 正确指纹 ⇒ 能拿到交互 shell。
            SwitchCliTestClient.openHandle(d).use { c ->
                val out = c.send(MockSwitchCommands.DISPLAY_INTERFACE_BRIEF)
                assertEndsWithPrompt(out, d.prompt)
                assertTrue(out.contains("Interface"))
            }
            assertTrue(d.passwordAuthAttempts >= 2, "失败的口令认证也要被服务端数到：${d.passwordAuthAttempts}")
            assertEquals(0, d.publickeyAuthAttempts, "只认口令：公钥认证请求必须为 0")
            assertTrue(d.username == "mockuser")
        }
    }

    @Test
    @DisplayName("★★ 主机密钥是真的：用对端指纹能连，用别的指纹被拒在认证之前")
    fun `host key fingerprint is enforced by client verification`(
        @TempDir dir: Path,
    ) {
        startLeaf("leaf-1", dir).use { d ->
            val wrong = HostKey.fingerprintOf(HostKey.loadOrCreate(null).publicKey)
            assertNotEquals(d.hostKeyFingerprint, wrong)
            val ex =
                assertThrows(Exception::class.java) {
                    SwitchCliRawClient.connect(d.host, d.port, d.username, d.password, setOf(wrong))
                }
            assertTrue(
                ex.message!!.contains("key", ignoreCase = true) ||
                    ex.javaClass.simpleName.contains("Key", ignoreCase = true) ||
                    ex.message!!.contains("fingerprint", ignoreCase = true),
                "拒绝原因应指向对端身份：${ex::class.simpleName}: ${ex.message}",
            )
            // known_hosts 行在非 22 端口是 [host]:port。
            assertTrue(d.hostKeyKnownHostsLine.startsWith("[${d.host}]:${d.port} "), d.hostKeyKnownHostsLine)
            assertTrue(d.hostKeyKnownHostsLine.contains("ssh-") || d.hostKeyKnownHostsLine.contains("ecdsa-"))
            assertTrue(d.hostKeyFingerprint.startsWith("SHA256:"))
        }
    }

    @Test
    @DisplayName("★ 每机主机密钥落盘并跨重启不变（8 台各一把、互不相同）")
    fun `per device host keys persist across restarts`(
        @TempDir dir: Path,
    ) {
        val keyDir = dir.resolve("keys")
        val first = startMockSwitchFleet(MockSwitchScenario.configs(port = 0, hostKeyDir = keyDir))
        val firstFingerprints: Map<String, String>
        try {
            assertEquals(8, first.switches.size)
            assertTrue(first.switches.all { it.hostKeyCreated })
            firstFingerprints = first.switches.associate { it.deviceId to it.hostKeyFingerprint }
            assertEquals(8, firstFingerprints.values.toSet().size, "8 台必须各有独立密钥")
            for (sw in first.switches) {
                assertEquals(keyDir.resolve("${sw.deviceId}.ser"), sw.hostKeyPath)
                assertTrue(Files.isRegularFile(sw.hostKeyPath), "每机密钥文件应落盘：${sw.hostKeyPath}")
            }
        } finally {
            first.close()
        }
        val second = startMockSwitchFleet(MockSwitchScenario.configs(port = 0, hostKeyDir = keyDir))
        try {
            for (sw in second.switches) {
                assertFalse(sw.hostKeyCreated, "${sw.deviceId} 应复用已有密钥")
                assertEquals(firstFingerprints.getValue(sw.deviceId), sw.hostKeyFingerprint)
            }
            // 用第一轮指纹仍能连接第二轮（真实信任锚可用）。
            val sw = second.switches.first { it.deviceId == "spine-3" }
            SwitchCliTestClient
                .open(
                    sw.host,
                    sw.port,
                    sw.username,
                    sw.password,
                    expectedFingerprints = setOf(firstFingerprints.getValue("spine-3")),
                ).use { c ->
                    assertEndsWithPrompt(c.send(MockSwitchCommands.DISPLAY_INTERFACE), sw.prompt)
                }
        } finally {
            second.close()
        }
    }

    @Test
    @DisplayName("★ 交换机模式只提供 shell：不提供 exec 命令通道，也不提供 netconf subsystem")
    fun `switch mode exposes shell only`(
        @TempDir dir: Path,
    ) {
        startLeaf("leaf-1", dir).use { d ->
            val (ssh, session) =
                SwitchCliRawClient.connect(
                    d.host,
                    d.port,
                    d.username,
                    d.password,
                    setOf(d.hostKeyFingerprint),
                )
            try {
                d.clearReceived()
                // exec：服务端没有 commandFactory ⇒ exec 请求被拒。客户端 open() 可能先返回通道打开，
                // 但绝不会有任何输出，也不会有一条命令到达 shell 服务端。
                val ch = session.createExecChannel(MockSwitchCommands.DISPLAY_INTERFACE_BRIEF)
                val execOpened = runCatching { ch.open().verify(5, TimeUnit.SECONDS) }.isSuccess
                if (execOpened) {
                    Thread.sleep(400)
                    val outputBytes = runCatching { ch.getInvertedOut().available() }.getOrDefault(0)
                    assertEquals(0, outputBytes, "exec 通道不得产生任何 display 输出")
                    assertTrue(d.receivedCommands.isEmpty(), "exec 不得执行任何命令：${d.receivedCommands}")
                    runCatching { ch.close(true) }
                }
                // netconf subsystem：switch-cli 只提供 shell，subsystem 列表为空 ⇒ 请求被拒/通道关闭。
                val sub = session.createSubsystemChannel("netconf")
                val subOpened = runCatching { sub.open().verify(5, TimeUnit.SECONDS) }.isSuccess
                if (subOpened) {
                    val deadline = System.currentTimeMillis() + 2_000
                    while (sub.isOpen && System.currentTimeMillis() < deadline) Thread.sleep(20)
                    assertFalse(sub.isOpen, "switch-cli 模式不应保持 netconf subsystem 打开")
                    val outputBytes = runCatching { sub.getInvertedOut().available() }.getOrDefault(0)
                    assertTrue(outputBytes <= 0, "netconf subsystem 不应产生任何输出（available=$outputBytes）")
                    assertTrue(d.receivedCommands.isEmpty(), "netconf subsystem 不得执行任何命令")
                    runCatching { sub.close(true) }
                }
            } finally {
                session.close(true)
                ssh.stop()
            }
        }
    }

    // ========================================================================
    // 二、交互 shell 命令 / VRP 输出
    // ========================================================================

    @Test
    @DisplayName("★★ 真实 shell：回显初始化/display 命令并以唯一 VRP 提示符结束；brief/detail 全量到 prompt")
    fun `shell echoes commands and returns complete vrp output`(
        @TempDir dir: Path,
    ) {
        startLeaf("leaf-1", dir).use { d ->
            SwitchCliTestClient.openHandle(d).use { c ->
                val init = c.send(MockSwitchCommands.SCREEN_LENGTH)
                assertTrue(init.contains("screen-length 0 temporary"), "必须回显初始化命令：$init")
                assertFalse(init.contains("Error: Unrecognized"), init)
                assertEndsWithPrompt(init, "<mock-leaf-1>")

                val brief = c.send(MockSwitchCommands.DISPLAY_INTERFACE_BRIEF)
                assertTrue(brief.contains("display interface brief"), "必须回显只读命令：$brief")
                assertFalse(brief.contains("Error: Unrecognized"), brief)
                assertEndsWithPrompt(brief, "<mock-leaf-1>")
                assertTrue(brief.contains("Interface") && brief.contains("InUti") && brief.contains("OutUti"))
                val briefRows = brief.lines().filter { Regex("^\\s*400GE1/0/\\d+:[12]\\s+").containsMatchIn(it) }
                assertEquals(24, briefRows.size, "leaf-1 的 24 个端口都应出现在 brief（含 1 个未知行）")
                // 未知分支：400GE1/0/24:2 的 PHY/Protocol/In/Out 都是 "-"，不代表 0。
                val row24 = briefRows.single { it.trim().startsWith("400GE1/0/24:2 ") }.trim().split(Regex("\\s+"))
                assertEquals(listOf("400GE1/0/24:2", "-", "-", "-", "-", "0", "0"), row24)
                // 正常行：数值可解析（两位小数百分比，单位与 parser 一致）。
                val row1 = briefRows.single { it.trim().startsWith("400GE1/0/1:1 ") }.trim().split(Regex("\\s+"))
                assertEquals("up", row1[1])
                assertEquals("up", row1[2])
                assertTrue(Regex("^\\d+\\.\\d{2}%$").matches(row1[3]), row1[3])
                assertTrue(Regex("^\\d+\\.\\d{2}%$").matches(row1[4]), row1[4])

                val detail = c.send(MockSwitchCommands.DISPLAY_INTERFACE)
                assertTrue(detail.contains("display interface"), "必须回显只读命令")
                assertFalse(detail.contains("Error: Unrecognized"), detail)
                assertEndsWithPrompt(detail, "<mock-leaf-1>")
                val blocks =
                    detail.lines().filter {
                        Regex("^400GE1/0/\\d+:[12] current state : (UP|DOWN)$").matches(it.trim())
                    }
                assertEquals(24, blocks.size)
                assertEquals(24 * 2, detail.lines().count { it.trim().startsWith("Last ") })
                for (port in d.simulated.ports) {
                    assertTrue(detail.contains("${port.portId} current state : "), "detail 缺端口块 ${port.portId}")
                }
                // 冒号后缀保留。
                assertTrue(detail.contains("400GE1/0/17:1 current state : UP"))
                assertTrue(detail.contains("400GE1/0/18:2 current state : UP"))
                assertTrue(detail.contains("400GE1/0/24:2 current state : DOWN"))
            }
        }
    }

    @Test
    @DisplayName("★ leaf-2 的 brief 缺行（400GE1/0/23:1）经真实 shell 仍缺失；detail 保留该端口")
    fun `missing brief row survives over ssh`(
        @TempDir dir: Path,
    ) {
        startLeaf("leaf-2", dir).use { d ->
            SwitchCliTestClient.openHandle(d).use { c ->
                val brief = c.send(MockSwitchCommands.DISPLAY_INTERFACE_BRIEF)
                assertEndsWithPrompt(brief, "<mock-leaf-2>")
                val rows = brief.lines().filter { Regex("^\\s*400GE1/0/\\d+:[12]\\s+").containsMatchIn(it) }
                assertEquals(23, rows.size)
                assertFalse(brief.contains("400GE1/0/23:1 "), "leaf-2 ordinal23 必须在 brief 缺行")
                val detail = c.send(MockSwitchCommands.DISPLAY_INTERFACE)
                assertEndsWithPrompt(detail, "<mock-leaf-2>")
                assertTrue(detail.contains("400GE1/0/23:1 current state : UP"))
                assertEquals(
                    24,
                    detail.lines().count { Regex("^400GE1/0/\\d+:[12] current state :").containsMatchIn(it.trim()) },
                )
            }
        }
    }

    @Test
    @DisplayName("★★ flow-stat 配置查询：每台回显并输出与 effectiveWindowSec 一致的 set flow-stat interval N；无端口明细")
    fun `flow-stat config query returns per device interval`(
        @TempDir dir: Path,
    ) {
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
        val fleet =
            startMockSwitchFleet(
                MockSwitchScenario.configs(port = 0, hostKeyDir = dir.resolve("keys")),
                MockSwitchScenario.topology(),
            )
        try {
            for (sw in fleet.switches) {
                val interval = expected.getValue(sw.deviceId)
                assertEquals(interval, sw.simulated.effectiveWindowSec(), sw.deviceId)
                assertEquals("set flow-stat interval $interval", sw.simulated.flowStatConfigText())
                SwitchCliTestClient.openHandle(sw).use { c ->
                    assertEndsWithPrompt(c.send(MockSwitchCommands.SCREEN_LENGTH), sw.prompt)
                    val out = c.send(MockSwitchCommands.DISPLAY_FLOW_STAT_CONFIG)
                    assertEndsWithPrompt(out, sw.prompt)
                    assertTrue(out.contains(MockSwitchCommands.DISPLAY_FLOW_STAT_CONFIG), "必须回显完整配置命令：$out")
                    assertFalse(out.contains("Error: Unrecognized"), out)
                    val configLines = out.lines().map { it.trim() }.filter { it.startsWith("set flow-stat interval") }
                    assertEquals(listOf("set flow-stat interval $interval"), configLines, out)
                    assertFalse(out.contains("400GE"), "配置查询不得带回接口正文：$out")
                    assertFalse(out.contains("Last "), "配置查询不得以端口 detail 窗口作答：$out")
                }
            }
            // 一机一票的全局动态众数 = 10（10/60 各 3 台，平票取小）。
            assertEquals(10, modeOfWindows(fleet.switches.map { it.simulated.effectiveWindowSec() }))
        } finally {
            fleet.close()
        }
    }

    @Test
    @DisplayName("★★ 白名单精确：只接受固定只读命令（含 flow-stat 配置查询）；分号/注入/近似/带参数一律 Error")
    fun `whitelist rejects everything else`(
        @TempDir dir: Path,
    ) {
        startLeaf("leaf-1", dir).use { d ->
            SwitchCliTestClient.openHandle(d).use { c ->
                val rejected =
                    listOf(
                        "reboot",
                        "system-view",
                        "undo terminal monitor",
                        "display current-configuration",
                        "display current-configuration | include flow-user",
                        "display current-configuration|include flow-stat",
                        "display current-configuration | include flow-stat ",
                        " display current-configuration | include flow-stat",
                        "display current-configuration | include flow-stat; reboot",
                        "display current-configuration | include flow-stat | include up",
                        "display current-configuration | include flow-stat && reboot",
                        "DISPLAY CURRENT-CONFIGURATION | INCLUDE FLOW-STAT",
                        "display interface 400GE1/0/1:1",
                        "display interface brief; reboot",
                        "display interface brief | include up",
                        "display interface brief && reboot",
                        " display interface brief",
                        "display interface brief ",
                        "DISPLAY INTERFACE BRIEF",
                        "quit",
                    )
                d.clearReceived()
                for (cmd in rejected) {
                    val out = c.send(cmd)
                    assertTrue(out.contains(cmd), "应回显被拒命令：$cmd => $out")
                    assertTrue(
                        out.contains("Error: Unrecognized command found at '^' position."),
                        "命令 '$cmd' 必须以 Error 拒绝：$out",
                    )
                    assertFalse(out.contains("PHY:") || out.contains("current state"), "被拒命令不得产生接口正文：$cmd")
                    assertEndsWithPrompt(out, d.prompt)
                }
                assertEquals(rejected, d.receivedCommands, "命令记录应与收到的逐字一致")
                // 空行只回提示符，不报错。
                val empty = c.send("")
                assertFalse(empty.contains("Error: Unrecognized"), empty)
                assertEndsWithPrompt(empty, d.prompt)
                // 拒绝后 shell 仍然可用，且三条业务只读命令正常。
                val brief = c.send(MockSwitchCommands.DISPLAY_INTERFACE_BRIEF)
                assertEndsWithPrompt(brief, d.prompt)
                assertTrue(brief.contains("Interface"))
                val detail = c.send(MockSwitchCommands.DISPLAY_INTERFACE)
                assertEndsWithPrompt(detail, d.prompt)
                assertTrue(detail.contains("current state"))
                val flow = c.send(MockSwitchCommands.DISPLAY_FLOW_STAT_CONFIG)
                assertEndsWithPrompt(flow, d.prompt)
                assertTrue(flow.contains("set flow-stat interval 10"), flow)
                // 分行注入：一次写入两行，第一行合法、第二行必须被拒。
                // 读法按行结束提示符：两行可能在同一批到达（一次读到两个提示符），也可能分两次读到。
                var two = c.sendRaw("display interface brief\nreboot\n")
                if (!two.contains("Error: Unrecognized")) two += c.readResponse()
                assertTrue(two.contains("PHY:"), "第一行合法命令应正常执行")
                assertTrue(two.contains("Error: Unrecognized command found at '^' position."), "第二行注入必须被拒：$two")
                assertEndsWithPrompt(two, d.prompt)
                var injectedConfig = c.sendRaw("${MockSwitchCommands.DISPLAY_FLOW_STAT_CONFIG}\nsystem-view\n")
                if (!injectedConfig.contains("Error: Unrecognized")) injectedConfig += c.readResponse()
                assertTrue(injectedConfig.contains("set flow-stat interval 10"), injectedConfig)
                assertTrue(
                    injectedConfig.contains("Error: Unrecognized command found at '^' position."),
                    injectedConfig,
                )
                assertEndsWithPrompt(injectedConfig, d.prompt)
            }
        }
    }

    // ========================================================================
    // 三、多实例并行 / 生命周期
    // ========================================================================

    @Test
    @DisplayName("★★ 8 台交换机并行：各自独立 127/8 地址:随机端口；同时连接读 brief/detail 全部完整到 prompt")
    fun `eight switches run in parallel with complete output`(
        @TempDir dir: Path,
    ) {
        val topology = MockSwitchScenario.topology()
        val fleet =
            startMockSwitchFleet(MockSwitchScenario.configs(port = 0, hostKeyDir = dir.resolve("keys")), topology)
        try {
            assertEquals(8, fleet.switches.size)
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
                fleet.switches.map { it.host },
            )
            assertTrue(fleet.switches.all { it.port > 0 })
            assertEquals(
                8,
                fleet.switches
                    .map { it.host to it.port }
                    .toSet()
                    .size,
            )
            assertNotNull(fleet.handleFor("leaf-1"))
            assertNotNull(fleet.handleFor("127.0.0.34"))
            assertEquals(8, fleet.byDeviceId.size)

            val pool = Executors.newFixedThreadPool(8)
            val gate = CountDownLatch(1)
            try {
                val futures =
                    fleet.switches.map { sw ->
                        pool.submit(
                            Callable {
                                gate.await(10, TimeUnit.SECONDS)
                                SwitchCliTestClient.openHandle(sw).use { c ->
                                    val init = c.send(MockSwitchCommands.SCREEN_LENGTH)
                                    assertEndsWithPrompt(init, sw.prompt)
                                    val brief = c.send(MockSwitchCommands.DISPLAY_INTERFACE_BRIEF)
                                    assertEndsWithPrompt(brief, sw.prompt)
                                    assertFalse(brief.contains("Error: Unrecognized"), "${sw.deviceId} brief 有 Error")
                                    // 用 250ms 静默兜底的读法：能到 prompt 且行数完整 ⇒ 没被截断。
                                    val expectedRows = sw.simulated.ports.count { it.presentInBrief }
                                    assertEquals(
                                        expectedRows,
                                        brief.lines().count {
                                            Regex(
                                                "^\\s*400GE1/0/\\d+:[12]\\s+",
                                            ).containsMatchIn(it)
                                        },
                                        "${sw.deviceId}: brief 行数不完整（被 250ms 静默截断？）\n$brief",
                                    )
                                    val detail = c.send(MockSwitchCommands.DISPLAY_INTERFACE)
                                    assertEndsWithPrompt(detail, sw.prompt)
                                    assertFalse(detail.contains("Error: Unrecognized"), "${sw.deviceId} detail 有 Error")
                                    assertEquals(
                                        sw.simulated.ports.size,
                                        detail.lines().count {
                                            Regex("^400GE1/0/\\d+:[12] current state : (UP|DOWN)$").matches(it.trim())
                                        },
                                        "${sw.deviceId}: detail 块数不完整（被 250ms 静默截断？）\n${detail.takeLast(300)}",
                                    )
                                    // detail 最后一个端口也必须在（整份输出完整到达）。
                                    val lastPort =
                                        sw.simulated.ports
                                            .last()
                                            .portId
                                    assertTrue(
                                        detail.contains("$lastPort current state : "),
                                        "${sw.deviceId} 缺最后一个端口 $lastPort",
                                    )
                                    // 现行生产采集器使用的 flow-stat 配置查询：完整到 prompt 且与设备窗口一致。
                                    val flow = c.send(MockSwitchCommands.DISPLAY_FLOW_STAT_CONFIG)
                                    assertEndsWithPrompt(flow, sw.prompt)
                                    assertFalse(
                                        flow.contains("Error: Unrecognized"),
                                        "${sw.deviceId} flow-stat 有 Error",
                                    )
                                    val expectedInterval = sw.simulated.effectiveWindowSec()
                                    assertTrue(
                                        flow.contains("set flow-stat interval $expectedInterval"),
                                        "${sw.deviceId}: flow-stat 配置窗口应为 $expectedInterval：$flow",
                                    )
                                    // 提示符必须与设备一一对应。
                                    val expectedPrompt =
                                        "<mock-${sw.simulated.role.name.lowercase()}-" +
                                            "${sw.simulated.deviceId.substringAfter('-')}>"
                                    assertEquals(
                                        expectedPrompt,
                                        sw.prompt,
                                    )
                                }
                            },
                        )
                    }
                gate.countDown()
                for (f in futures) f.get(60, TimeUnit.SECONDS)
            } finally {
                pool.shutdownNow()
            }
            // 8 台总端口数 = 160（全拓扑端口都在各自的设备数据里）。
            assertEquals(160, fleet.switches.sumOf { it.simulated.ports.size })
        } finally {
            fleet.close()
        }
    }

    @Test
    @DisplayName("★★ 生命周期：close 关闭监听、幂等；部分启动失败会回滚已启动实例")
    fun `lifecycle close is idempotent and failed fleet start rolls back`(
        @TempDir dir: Path,
    ) {
        val d = startMockSwitch(leafConfig("leaf-1", dir))
        val host = d.host
        val port = d.port
        assertTrue(port > 0)
        SwitchCliTestClient.openHandle(d).use { c ->
            assertEndsWithPrompt(c.send(MockSwitchCommands.DISPLAY_INTERFACE_BRIEF), d.prompt)
        }
        d.close()
        d.close() // 幂等
        awaitTcpRefused(host, port, 3_000)

        // 第二台占住 127.0.0.22 的端口 ⇒ 8 台并行在 leaf-2 失败；leaf-1 必须被回滚关闭。
        val failureDir = dir.resolve("rollback")
        ServerSocket().use { blocker ->
            blocker.bind(InetSocketAddress("127.0.0.22", 0))
            val blockedPort = blocker.localPort
            val configs = MockSwitchScenario.configs(port = blockedPort, hostKeyDir = failureDir)
            val ex =
                assertThrows(Exception::class.java) {
                    startMockSwitchFleet(configs).also { it.close() }
                }
            assertTrue(ex.message != null && ex.message!!.isNotEmpty())
            // leaf-1 先启动过，失败后必须被关闭 ⇒ 127.0.0.21:blockedPort 不再监听。
            awaitTcpRefused("127.0.0.21", blockedPort, 3_000)
            // 空 fleet 配置直接拒绝（不静默启动 0 台）。
            assertThrows(IllegalArgumentException::class.java) { startMockSwitchFleet(emptyList()) }
        }
    }
}
