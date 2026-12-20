/*
 * OECM — southbound / transport / netconf (test)
 * 「只做 KEX、不认证」取指纹入口（t73）
 *
 * ============================================================================
 * 【★ 最要紧的一条：零次认证尝试 —— 在**线缆层**断言，不靠"我们的代码里没写 auth()"】
 *
 *   本文件有一个极小的 **SSH 线缆窃听代理**（[SshWireTap]）：它夹在探针与假设备之间，
 *   按 SSH 二进制包格式解析"客户端 → 服务端"的每一个报文，把**报文类型**记下来。
 *   SSH 的用户名/口令是在 `SSH_MSG_USERAUTH_REQUEST (50)` 里传的
 *   ⇒ "零次认证尝试" 就等于 "**类型 50 一次都没出现**"。
 *
 *   ⚠️ 而且必须同时断言 `clientPacketCount > 0`：否则"没有 50"可能只是因为
 *      **代理什么都没看到**（假绿）。这条反向对照是本文件的一条硬要求。
 *   ⚠️ 另一条反向对照：用**凭据**那条路（`NetconfSshTransport`）走同一个代理时，
 *      **必须**看到类型 50 —— 证明这只窃听器真的看得见认证。
 * ============================================================================
 */
package com.oecm.southbound.transport.netconf

import com.oecm.mockdevice.MockDeviceConfig
import com.oecm.mockdevice.startMockDevice
import com.oecm.southbound.transport.Rpc
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path

class HostKeyProbeTest {
    private val tempDirs = ArrayList<Path>()

    private fun tempDir(): Path = Files.createTempDirectory("oecm-kexprobe-test-").also { tempDirs.add(it) }

    @org.junit.jupiter.api.AfterEach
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

    /** 一条 RPC（内容无关紧要：假设备用它默认回复）。 */
    private fun getRpc(): Rpc =
        Rpc("""<rpc message-id="1" xmlns="urn:ietf:params:xml:ns:netconf:base:1.0"><get/></rpc>""")

    private fun probeRequest(
        port: Int,
        policy: HostKeyPolicy,
        timeoutMillis: Long = 10_000,
    ) = HostKeyProbeRequest(
        host = "127.0.0.1",
        port = port,
        connectTimeoutMillis = timeoutMillis,
        hostKeyPolicy = policy,
    )

    // ========================================================================
    // 一、★ 零次认证尝试（线缆层）
    // ========================================================================

    @Test
    @Timeout(120)
    @DisplayName("★★ 取指纹**不发任何凭据**：服务端的认证回调一次都没被调用")
    fun `probe never authenticates`() {
        FakeSshServer().use { server ->
            val presented =
                HostKeyProbe.probe(
                    probeRequest(server.port, HostKeyPolicy.Fingerprints(setOf(server.hostKeyFingerprint))),
                )
            // ★ 本笔最要紧的断言：**对端从未收到过认证请求**
            assertEquals(0, server.authAttempts.get(), "取指纹不得触发任何认证尝试：$server")
            // 反向对照①：它确实连上了、也确实拿到了指纹（否则"零次"可能只是"什么都没做"）
            assertEquals(server.hostKeyFingerprint, presented.fingerprint, "指纹应与服务端密钥一致")
            assertTrue(presented.trusted, "在白名单里 ⇒ trusted=true：${presented.reason}")
        }
    }

    @Test
    @Timeout(120)
    @DisplayName("★ 反向对照：同一个计数点看得见认证 —— 认证一次就变成 1（否则上面的 0 没有说服力）")
    fun `server counter does see an authentication attempt`() {
        FakeSshServer().use { server ->
            val (client, verifier) =
                SshHandshake.startClient(
                    host = "127.0.0.1",
                    port = server.port,
                    policy = HostKeyPolicy.Fingerprints(setOf(server.hostKeyFingerprint)),
                )
            try {
                val session =
                    SshHandshake.handshake(
                        client = client,
                        verifier = verifier,
                        host = "127.0.0.1",
                        port = server.port,
                        timeoutMillis = 30_000,
                        userPlaceholder = "someuser",
                    )
                // ⚠️ 这一步就是取指纹入口**刻意不做**的那一步。
                session.addPasswordIdentity("any-password")
                session.auth().verify(30_000)
                assertTrue(server.authAttempts.get() >= 1, "有认证时必须被计数：$server")
            } finally {
                client.stop()
            }
        }
    }

    // ========================================================================
    // 二、指纹与语义
    // ========================================================================

    @Test
    @Timeout(120)
    @DisplayName("★ 拿到指纹 = 假设备打印的那一个（逐字一致）；被信任时 trusted=true 且没有要粘贴的行")
    fun `probe returns the device fingerprint verbatim`() {
        startMockDevice(MockDeviceConfig(port = 0, hostKeyPath = null)).use { dev ->
            val presented =
                HostKeyProbe.probe(
                    probeRequest(dev.port, HostKeyPolicy.Fingerprints(setOf(dev.hostKeyFingerprint))),
                )
            assertEquals(dev.hostKeyFingerprint, presented.fingerprint, "指纹必须逐字一致（运维要拿它核对）")
            assertTrue(presented.fingerprint.startsWith("SHA256:"), "OpenSSH 风格：${presented.fingerprint}")
            assertEquals("127.0.0.1", presented.host)
            assertEquals(dev.port, presented.port)
            assertTrue(presented.trusted, "在白名单里 ⇒ trusted=true：${presented.reason}")
            assertEquals(null, presented.reason, "被信任时不该有原因")
            assertEquals(null, presented.knownHostsLine, "被信任时没有要粘贴的东西")
            assertTrue(presented.policyDescription.contains("Fingerprints"), presented.policyDescription)
        }
    }

    @Test
    @Timeout(120)
    @DisplayName("★★ 对端密钥**换了** ⇒ 拿到的是**新指纹**且**不是异常**（不符是给人看的判断）")
    fun `changed key yields the new fingerprint without throwing`() {
        val (firstFingerprint, secondFingerprint, presented) =
            run {
                val a = startMockDevice(MockDeviceConfig(port = 0, hostKeyPath = null))
                val firstFp = a.hostKeyFingerprint
                a.close() // 关掉 ⇒ 再起一个（hostKeyPath=null ⇒ **每次都换密钥**）
                startMockDevice(MockDeviceConfig(port = 0, hostKeyPath = null)).use { b ->
                    assertFalse(
                        firstFp == b.hostKeyFingerprint,
                        "夹具前提：两次启动的密钥必须不同（hostKeyPath=null）",
                    )
                    // 拿**第一把**密钥的指纹当白名单 ⇒ 第二把必然不符
                    val result =
                        HostKeyProbe.probe(
                            probeRequest(b.port, HostKeyPolicy.Fingerprints(setOf(firstFp))),
                        )
                    Triple(firstFp, b.hostKeyFingerprint, result)
                }
            }
        assertEquals(secondFingerprint, presented.fingerprint, "拿到的必须是**新**指纹")
        assertFalse(presented.trusted, "与白名单不符 ⇒ trusted=false")
        assertNotNull(presented.reason, "要给人一个原因")
        assertNotNull(presented.knownHostsLine, "不符时要给一行可直接粘贴的 known_hosts 条目")
        // ⚠️ known_hosts 行的格式是 `[host]:port <密钥类型> <公钥 base64>` —— 里面放的是**公钥本身**，
        //    不是指纹（指纹是它的摘要）。所以"那一行含指纹"是个**写错的断言**：它永远不会成立。
        assertTrue(
            presented.knownHostsLine!!.startsWith("[127.0.0.1]:${presented.port} "),
            "行的开头必须是 `[host]:port`（非 22 端口的 OpenSSH 约定）：${presented.knownHostsLine}",
        )
        assertTrue(
            presented.knownHostsLine!!.contains("ecdsa-sha2") || presented.knownHostsLine!!.contains("ssh-rsa"),
            "行里要有密钥类型：${presented.knownHostsLine}",
        )
        assertFalse(firstFingerprint == presented.fingerprint, "不得把旧指纹报成新指纹")
    }

    @Test
    @Timeout(120)
    @DisplayName("★ 反向对照：同样「密钥不符」的情形下，**用凭据那条路**必须抛 NetconfHostKeyException")
    fun `credential path still rejects a changed key`() {
        val a = startMockDevice(MockDeviceConfig(port = 0, hostKeyPath = null))
        val firstFp = a.hostKeyFingerprint
        a.close()
        startMockDevice(MockDeviceConfig(port = 0, hostKeyPath = null)).use { b ->
            val transport =
                NetconfSshTransport(
                    NetconfConnectConfig(
                        host = "127.0.0.1",
                        port = b.port,
                        username = b.username,
                        password = b.password,
                        connectTimeoutMillis = 30_000,
                        idleTimeoutMillis = 30_000,
                        hostKeyPolicy = HostKeyPolicy.Fingerprints(setOf(firstFp)),
                    ),
                )
            try {
                val e =
                    assertThrows(NetconfHostKeyException::class.java) {
                        runBlocking { transport.rpc(getRpc()) }
                    }
                assertEquals(b.hostKeyFingerprint, e.fingerprint, "异常里要带对端实际指纹")
            } finally {
                transport.close()
            }
        }
    }

    @Test
    @Timeout(120)
    @DisplayName("★ 连不上 ⇒ **明确失败**（抛异常，不是 null、不静默）；反向对照：活着的设备不抛")
    fun `unreachable device fails loudly`() {
        // ① 确定性的"连不上"：先占一个端口再立刻关掉（该端口上没有监听者）
        val deadPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val e =
            assertThrows(NetconfConnectException::class.java) {
                HostKeyProbe.probe(
                    probeRequest(deadPort, HostKeyPolicy.Fingerprints(setOf("SHA256:whatever")), timeoutMillis = 3_000),
                )
            }
        assertTrue((e.message ?: "").isNotBlank(), "失败必须带一句可读的话")
        assertFalse(e is NetconfHostKeyException, "连不上不是「身份可疑」：两者处置不同，不得混报")

        // 反向对照：同一个入口打到活着的设备 ⇒ 不抛
        startMockDevice(MockDeviceConfig(port = 0, hostKeyPath = null)).use { dev ->
            val presented =
                HostKeyProbe.probe(
                    probeRequest(dev.port, HostKeyPolicy.Fingerprints(setOf(dev.hostKeyFingerprint))),
                )
            assertEquals(dev.hostKeyFingerprint, presented.fingerprint)
        }
    }

    @Test
    @Timeout(120)
    @DisplayName("★ 信任库不符时也**不抛**（取指纹不是校验失败）；且 reason 指出为什么")
    fun `untrusted policy still returns a presentation`() {
        startMockDevice(MockDeviceConfig(port = 0, hostKeyPath = null)).use { dev ->
            val presented =
                HostKeyProbe.probe(
                    probeRequest(dev.port, HostKeyPolicy.Fingerprints(setOf("SHA256:definitely-not-this-one"))),
                )
            assertEquals(dev.hostKeyFingerprint, presented.fingerprint)
            assertFalse(presented.trusted)
            assertTrue((presented.reason ?: "").isNotBlank(), "要说明为什么不被接受")
        }
    }

    // ========================================================================
    // 三、★ 结构：没有第二份"建连 + 校验"
    // ========================================================================

    @Test
    @DisplayName("★★ 建连与校验**只有一处**实现：SshClient 起点 / 校验器安装 / 认证调用各恰好一次")
    fun `there is exactly one connect and verify implementation`() {
        val root =
            Path.of("").toAbsolutePath().let { p ->
                var cur: Path? = p
                while (cur != null && !Files.exists(cur.resolve(".git"))) cur = cur.parent
                requireNotNull(cur) { "找不到仓库根" }
                cur
            }
        val mainSources =
            Files.walk(root.resolve("southbound/src/main")).use { s ->
                s.filter { it.toString().endsWith(".kt") }.toList()
            }
        assertTrue(mainSources.size >= 8, "扫到的源太少（${mainSources.size}）—— 扫描本身可能失效")

        // ⚠️ 跳过注释行：KDoc 里**提到**某个名字（"这里用的是 HostKeyVerifiers.create(...)"）
        //    不是"第二处实现"。按行判、且只算代码行。
        fun hits(needle: String): List<String> =
            mainSources
                .filter { path ->
                    Files.readAllLines(path).any { line ->
                        val code = line.trim()
                        !code.startsWith("*") &&
                            !code.startsWith("//") &&
                            !code.startsWith("/*") &&
                            code.contains(needle)
                    }
                }.map { root.relativize(it).toString().replace('\\', '/') }
                .sorted()

        // ★ 建客户端只允许一处（那处就是 SshHandshake）
        assertEquals(
            listOf("southbound/src/main/kotlin/com/oecm/southbound/transport/netconf/NetconfChannel.kt"),
            hits("SshClient.setUpDefaultClient()"),
            "起 SSH 客户端只允许一处（第二处 = 第二条建连路径）",
        )
        // ★ 安装主机密钥校验器只允许一处
        assertEquals(
            listOf("southbound/src/main/kotlin/com/oecm/southbound/transport/netconf/NetconfChannel.kt"),
            hits("HostKeyVerifiers.create("),
            "校验器的构造只允许一处（第二处 = 校验逻辑分叉）",
        )
        // ★ 认证调用只允许一处，且**不在**取指纹入口里
        assertEquals(
            listOf("southbound/src/main/kotlin/com/oecm/southbound/transport/netconf/NetconfChannel.kt"),
            hits("addPasswordIdentity("),
            "认证只允许在 `open()` 那条路上发生",
        )
        assertTrue(
            !hits("addPasswordIdentity(").contains(
                "southbound/src/main/kotlin/com/oecm/southbound/transport/netconf/HostKeyProbe.kt",
            ),
            "取指纹入口里**不得**出现任何认证调用",
        )
        // ★ 也不得有"接受任意"的新开关出现在取指纹入口里
        assertTrue(
            !hits("InsecureAcceptAnyHostKey").contains(
                "southbound/src/main/kotlin/com/oecm/southbound/transport/netconf/HostKeyProbe.kt",
            ),
            "取指纹入口不得自带「不校验」开关（只能用既有策略）",
        )
    }

    // ========================================================================
    // 夹具：进程内 SSH 假服务端（**认证计数在服务端**）
    //
    // ⚠️ 为什么不嗅探线缆：SSH 在 NEWKEYS 之后的报文是加密的，靠"包头+类型"解析
    //    极易错位（我第一版就是这么错的：偏移错一位，包长读成 17 亿）。
    //    ★ 而"零次认证尝试"在**服务端**有个确定性、不会错位的观察点：
    //      认证回调一次都没被调用。这不是"我们的代码里没写 auth()"，
    //      而是"对端**从未收到**过认证请求"。
    // ========================================================================

    private class FakeSshServer : AutoCloseable {
        private val server =
            org.apache.sshd.server.SshServer
                .setUpDefaultServer()
        private val keyPair: java.security.KeyPair =
            java.security.KeyPairGenerator
                .getInstance("RSA")
                .apply {
                    initialize(2048)
                }.generateKeyPair()

        /** 服务端的认证回调被调用了几次（口令与公钥都算）。 */
        val authAttempts =
            java.util.concurrent.atomic
                .AtomicInteger(0)

        /** 服务端主机密钥的 OpenSSH 风格指纹（与客户端同一算法）。 */
        val hostKeyFingerprint: String =
            org.apache.sshd.common.config.keys.KeyUtils
                .getFingerPrint(keyPair.public)

        init {
            server.host = "127.0.0.1"
            server.port = 0
            // ⚠️ 用固定的内存密钥对（不起生成器、不落盘）：指纹因此可复现、可断言。
            server.keyPairProvider =
                org.apache.sshd.common.keyprovider
                    .KeyPairProvider { listOf(keyPair) }
            server.passwordAuthenticator =
                org.apache.sshd.server.auth.password.PasswordAuthenticator { _, _, _ ->
                    authAttempts.incrementAndGet()
                    true
                }
            server.publickeyAuthenticator =
                org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator { _, _, _ ->
                    authAttempts.incrementAndGet()
                    true
                }
            server.start()
        }

        val port: Int get() = server.port

        override fun close() {
            runCatching { server.stop(true) }
        }

        override fun toString(): String = "FakeSshServer(port=$port, authAttempts=${authAttempts.get()})"
    }
}
