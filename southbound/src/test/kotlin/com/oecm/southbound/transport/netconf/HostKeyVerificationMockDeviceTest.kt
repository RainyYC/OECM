/*
 * OECM — southbound / transport / netconf
 * 主机密钥校验的**端到端**测试（真实 SSH + mock 设备）
 *
 * ⚠️ 【不需要改动 mock-device 就够用的一条技巧】
 *    拒绝信息里带着**对端实际指纹**与一行可直接粘贴的 known_hosts 条目
 *    （见 [NetconfHostKeyException]）。于是测试可以：
 *      先用一个必然不匹配的策略连一次 → 从异常里取出真实指纹/公钥行
 *      → 用它构造"正确的"配置/信任库 → 再连一次应当成功。
 *    这条路顺带验证了那条错误信息**真的够用**：如果运维照着它配不出来，
 *    说明信息写得不够——这本身就是要测的东西。
 *
 * ⚠️ 【默认行为的断言（最重要的一条）】
 *    `NetconfConnectConfig` 不给 hostKeyPolicy 时，默认是严格 known_hosts：
 *    **默认会校验**，未登记的设备连不上。下面第一条用例就是这个断言。
 */
package com.oecm.southbound.transport.netconf

import com.oecm.mockdevice.MockDeviceConfig
import com.oecm.mockdevice.MockDeviceHandle
import com.oecm.mockdevice.startMockDevice
import com.oecm.plugin.Rpc
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator

class HostKeyVerificationMockDeviceTest {
    private val tempDirs = ArrayList<Path>()

    @AfterEach
    fun cleanup() {
        tempDirs.forEach { d ->
            runCatching {
                Files.walk(d).use { s ->
                    s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
                }
            }
        }
        tempDirs.clear()
    }

    private fun tempDir(): Path = Files.createTempDirectory("oecm-hostkey-e2e-").also { tempDirs.add(it) }

    private val dataXml = "<components><component><name>PORT-1-1-1</name></component></components>"

    private fun configFor(
        dev: MockDeviceHandle,
        policy: HostKeyPolicy,
    ) = NetconfConnectConfig(
        host = dev.host,
        port = dev.port,
        username = dev.username,
        password = dev.password,
        connectTimeoutMillis = TestBudget.WALL_CLOCK_TOLERANCE_MS,
        idleTimeoutMillis = TestBudget.WALL_CLOCK_TOLERANCE_MS,
        hostKeyPolicy = policy,
    )

    private fun getRpc() = Rpc(NetconfRpcTemplates.get(), "get-all")

    /** 用"必然不匹配"的指纹连一次，从异常里取回对端真实指纹与可粘贴的 known_hosts 行。 */
    private fun probeRejection(dev: MockDeviceHandle): NetconfHostKeyException {
        val bogus = HostKeyPolicy.Fingerprints(setOf(HostKeyFingerprint.dummy("bogus-${System.nanoTime()}")))
        val transport = NetconfSshTransport(configFor(dev, bogus))
        try {
            return assertThrows(NetconfHostKeyException::class.java) {
                runBlocking { transport.rpc(getRpc()) }
            }
        } finally {
            transport.close()
        }
    }

    // ========================================================================
    // 1. ★ 默认行为：会校验（fail-closed）
    // ========================================================================

    @Test
    fun `★ 默认配置会校验主机密钥：未登记的设备被拒绝，且错误信息能直接照做`() {
        // 把默认 known_hosts 指到一个空文件：不污染开发机的 ~/.ssh/known_hosts，且结果确定。
        val emptyKnownHosts = tempDir().resolve("known_hosts")
        Files.write(emptyKnownHosts, "# 空\n".toByteArray())
        val old = System.getProperty(HostKeyPolicy.KNOWN_HOSTS_PROPERTY)
        System.setProperty(HostKeyPolicy.KNOWN_HOSTS_PROPERTY, emptyKnownHosts.toString())
        try {
            startMockDevice(MockDeviceConfig(port = 0, dataXml = dataXml)).use { dev ->
                // ⚠️ 刻意**不传** hostKeyPolicy —— 验的就是默认行为
                val transport =
                    NetconfSshTransport(
                        NetconfConnectConfig(
                            host = dev.host,
                            port = dev.port,
                            username = dev.username,
                            password = dev.password,
                            connectTimeoutMillis = TestBudget.WALL_CLOCK_TOLERANCE_MS,
                            idleTimeoutMillis = TestBudget.WALL_CLOCK_TOLERANCE_MS,
                        ),
                    )
                try {
                    val e =
                        assertThrows(NetconfHostKeyException::class.java) {
                            runBlocking { transport.rpc(getRpc()) }
                        }
                    assertTrue(e.fingerprint.startsWith("SHA256:"), "必须给出对端实际指纹：${e.fingerprint}")
                    assertTrue(e.knownHostsLine.contains(dev.host), "必须给出可粘贴的 known_hosts 行")
                    val msg = e.message!!
                    assertTrue(
                        msg.contains("不是**超时") || msg.contains("不是**超时，也**不是**认证失败") || msg.contains("超时"),
                        "错误信息必须点明这不是超时/认证失败：$msg",
                    )
                    assertEquals(HostKeyPolicy.DEFAULT.describe(), e.policyDescription)
                } finally {
                    transport.close()
                }
            }
        } finally {
            if (old == null) {
                System.clearProperty(HostKeyPolicy.KNOWN_HOSTS_PROPERTY)
            } else {
                System.setProperty(HostKeyPolicy.KNOWN_HOSTS_PROPERTY, old)
            }
        }
    }

    // ========================================================================
    // 2. 拒绝路径 → 用错误信息里给的东西就能配好（信息是否够用的验证）
    // ========================================================================

    @Test
    fun `拒绝信息里给出的指纹可直接用于 Fingerprints 策略并连上`() {
        startMockDevice(MockDeviceConfig(port = 0, dataXml = dataXml)).use { dev ->
            val rejection = probeRejection(dev)
            val transport =
                NetconfSshTransport(
                    configFor(dev, HostKeyPolicy.Fingerprints(setOf(rejection.fingerprint))),
                )
            try {
                runBlocking {
                    val reply = transport.rpc(getRpc())
                    assertTrue(reply.xml.contains("PORT-1-1-1"), "指纹对上后应正常取回数据")
                }
            } finally {
                transport.close()
            }
        }
    }

    @Test
    fun `拒绝信息里给出的那一行写进 known_hosts 后即可连上`() {
        startMockDevice(MockDeviceConfig(port = 0, dataXml = dataXml)).use { dev ->
            val rejection = probeRejection(dev)
            val knownHosts = tempDir().resolve("known_hosts")
            Files.write(knownHosts, (rejection.knownHostsLine + "\n").toByteArray())

            val transport = NetconfSshTransport(configFor(dev, HostKeyPolicy.KnownHosts(knownHosts)))
            try {
                runBlocking {
                    val reply = transport.rpc(getRpc())
                    assertTrue(reply.xml.contains("PORT-1-1-1"))
                }
            } finally {
                transport.close()
            }
        }
    }

    @Test
    fun `known_hosts 里记的是别的密钥时被拒绝（密钥变更 = 可能是中间人）`() {
        startMockDevice(MockDeviceConfig(port = 0, dataXml = dataXml)).use { dev ->
            val knownHosts = tempDir().resolve("known_hosts")
            // 用另一把密钥冒充"上次记录的那把"
            val other =
                KeyPairGenerator
                    .getInstance("RSA")
                    .apply { initialize(2048) }
                    .generateKeyPair()
                    .public
            Files.write(
                knownHosts,
                (HostKeyFingerprint.knownHostsLine(dev.host, dev.port, other) + "\n").toByteArray(),
            )

            val transport = NetconfSshTransport(configFor(dev, HostKeyPolicy.KnownHosts(knownHosts)))
            try {
                val e =
                    assertThrows(NetconfHostKeyException::class.java) {
                        runBlocking { transport.rpc(getRpc()) }
                    }
                assertTrue(e.reason.contains("不一致"), "原因要指向密钥不一致：${e.reason}")
            } finally {
                transport.close()
            }
        }
    }

    // ========================================================================
    // 3. TOFU 端到端：首次信任落盘 → 复用成功 → 换密钥被拒
    // ========================================================================

    @Test
    fun `★ TOFU：首次信任并持久化，第二次连接成功，换成别的密钥后被拒绝`() {
        startMockDevice(MockDeviceConfig(port = 0, dataXml = dataXml)).use { dev ->
            val store = tempDir().resolve("tofu_known_hosts")
            val policy = HostKeyPolicy.TrustOnFirstUse(store)

            // 第一次：应接受并落盘
            val first = NetconfSshTransport(configFor(dev, policy))
            try {
                runBlocking { first.rpc(getRpc()) }
            } finally {
                first.close()
            }
            assertTrue(Files.exists(store), "★ 首次信任必须落盘（不落盘 = 假安全）")
            val persisted = Files.readString(store).trim()
            // ⚠️ 不断言具体密钥类型（mock 用 ECDSA，别的环境可能是 RSA/ED25519）：
            //    只断言它是一条**合法的 known_hosts 行**（主机模式 + 密钥类型 + base64）。
            assertTrue(persisted.startsWith("[${dev.host}]:${dev.port}"), "主机模式要按 OpenSSH 约定：$persisted")
            val fields = persisted.split(Regex("\\s+"))
            assertTrue(fields.size >= 3, "应是「主机 密钥类型 base64」三段：$persisted")
            assertTrue(fields[2].length > 40, "第三段应是公钥 base64：$persisted")

            // 第二次：应命中信任库并成功
            val second = NetconfSshTransport(configFor(dev, policy))
            try {
                val reply = runBlocking { second.rpc(getRpc()) }
                assertTrue(reply.xml.contains("PORT-1-1-1"))
            } finally {
                second.close()
            }

            // 把信任库里的密钥换成**另一把** → 必须拒绝（防"每次都重新信任"的假安全）
            val other =
                KeyPairGenerator
                    .getInstance("RSA")
                    .apply { initialize(2048) }
                    .generateKeyPair()
                    .public
            Files.write(
                store,
                (HostKeyFingerprint.knownHostsLine(dev.host, dev.port, other) + "\n").toByteArray(),
            )
            val third = NetconfSshTransport(configFor(dev, policy))
            try {
                val e =
                    assertThrows(NetconfHostKeyException::class.java) {
                        runBlocking { third.rpc(getRpc()) }
                    }
                assertTrue(e.reason.contains("不一致"), "密钥变更必须拒绝：${e.reason}")
            } finally {
                third.close()
            }
        }
    }

    // ========================================================================
    // 4. 逃生口：能连上，但必须告警
    // ========================================================================

    @Test
    fun `显式逃生口能连上，且启用时打出 WARN`() {
        val warnings = ArrayList<String>()
        startMockDevice(MockDeviceConfig(port = 0, dataXml = dataXml)).use { dev ->
            val config = configFor(dev, HostKeyPolicy.InsecureAcceptAnyHostKey)
            // 注入告警出口：生产走 slf4j，测试要能断言"确实告警了"
            val transport = NetconfSshTransport(config, SshNetconfChannelFactory(config) { m -> warnings.add(m) })
            try {
                runBlocking {
                    val reply = transport.rpc(getRpc())
                    assertTrue(reply.xml.contains("PORT-1-1-1"))
                }
            } finally {
                transport.close()
            }
        }
        assertTrue(warnings.isNotEmpty(), "启用逃生口必须告警，不能静默")
        assertTrue(warnings.any { it.contains("未校验") }, "告警要说清风险：$warnings")
    }

    @Test
    fun `严格 known_hosts 下密钥登记正确时连得上，且不产生任何告警`() {
        // 反向确认：加了校验之后，"正确配置"这条正常路径依然通畅——否则运维会干脆把校验关掉。
        // 同时断言**没有**告警：告警是给"不安全配置"用的，正常路径上响铃会让人对告警脱敏。
        val warnings = ArrayList<String>()
        startMockDevice(MockDeviceConfig(port = 0, dataXml = dataXml)).use { dev ->
            val rejection = probeRejection(dev)
            val knownHosts = tempDir().resolve("known_hosts")
            Files.write(knownHosts, (rejection.knownHostsLine + "\n").toByteArray())

            val config = configFor(dev, HostKeyPolicy.KnownHosts(knownHosts))
            val transport = NetconfSshTransport(config, SshNetconfChannelFactory(config) { m -> warnings.add(m) })
            try {
                runBlocking {
                    val reply = transport.rpc(getRpc())
                    assertTrue(reply.xml.contains("PORT-1-1-1"), "严格校验下正确登记应该能连上")
                }
            } finally {
                transport.close()
            }
        }
        assertTrue(warnings.isEmpty(), "正常的安全配置不应产生告警：$warnings")
    }
}
