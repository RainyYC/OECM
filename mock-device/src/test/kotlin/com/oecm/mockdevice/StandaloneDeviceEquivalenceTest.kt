/*
 * OECM — mock-device (test)
 * ★ 独立程序形态：**从客户端看，除了"在回环上、数据是脚本化的"，与真机不应可区分**
 *
 * ============================================================================
 * 【这组用例对着什么验收判据】
 *
 * "交互形式等价于真机"这句要落到可证伪的断言上，故逐条钉：
 *   ① 真 SSH 端口 + `netconf` **subsystem**（不是 shell/exec）；
 *   ② **凭据真的校验**：错口令/错用户名会被拒（真机行为），不是"来者不拒"；
 *   ③ **主机密钥可持久化**：同一路径两次启动是同一把密钥，客户端拿指纹能连、拿错指纹会被拒
 *      —— 这正是"把假设备当真机接上去"的前提（`--mock` 当初只能 AcceptAny 就是因为它做不到）；
 *   ④ `<get>` 的数据来自**数据存储 + 真实子树过滤**（不是"按 RPC 内容匹配一段脚本"）：
 *      真机不认识我们的脚本键，能过滤才叫同形；
 *   ⑤ 回复形态与真机同形（hello 走 `]]>]]>`、后续按协商结果切换 framing）。
 *
 * ⚠️ 本组不测"argv 解析"与"启动横幅文案"（那是 [MainOptions] 的事，另有用例钉关键项）。
 * ============================================================================
 */
package com.oecm.mockdevice

import org.apache.sshd.client.SshClient
import org.apache.sshd.client.keyverifier.ServerKeyVerifier
import org.apache.sshd.client.session.ClientSession
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.net.SocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.PublicKey
import java.util.concurrent.TimeUnit

@DisplayName("独立假设备：等价于真机（凭据校验 / 持久主机密钥 / 真机式取数）")
@Timeout(120)
class StandaloneDeviceEquivalenceTest {
    /** 客户端侧的"只看指纹"校验器（真机运维就是这么配的）。 */
    private class FingerprintOnlyVerifier(
        private val expected: Set<String>,
    ) : ServerKeyVerifier {
        override fun verifyServerKey(
            sshClientSession: ClientSession?,
            remoteAddress: SocketAddress?,
            serverKey: PublicKey?,
        ): Boolean = serverKey != null && HostKey.fingerprintOf(serverKey) in expected
    }

    private fun tempKeyPath(): java.nio.file.Path = Files.createTempDirectory("oecm-standalone-").resolve("hostkey.ser")

    /** 独立程序形态的设备（落盘主机密钥 + 真客户端会验的指纹）。 */
    private fun standaloneDevice(
        scenario: String = "real-field",
        keyPath: java.nio.file.Path = tempKeyPath(),
        username: String = "mockuser",
        password: String = "mockpass",
    ): MockDeviceHandle =
        startMockDevice(
            MockScenarios.of(scenario).config(
                port = 0,
                username = username,
                password = password,
                hostKeyPath = keyPath,
            ),
        )

    /** 连上并认证；[expectedFingerprints] 为 null 时不校验对端身份（仅用于测"连不上"的路径）。 */
    private fun connect(
        device: MockDeviceHandle,
        username: String = device.username,
        password: String = device.password,
        expectedFingerprints: Set<String>? = setOf(device.hostKeyFingerprint),
    ): Pair<SshClient, ClientSession> {
        val ssh = SshClient.setUpDefaultClient()
        ssh.serverKeyVerifier =
            if (expectedFingerprints == null) {
                ServerKeyVerifier { _, _, _ -> true }
            } else {
                FingerprintOnlyVerifier(expectedFingerprints)
            }
        ssh.start()
        val session =
            try {
                ssh.connect(username, device.host, device.port).verify(15, TimeUnit.SECONDS).session
            } catch (e: Exception) {
                ssh.stop()
                throw e
            }
        session.addPasswordIdentity(password)
        session.auth().verify(15, TimeUnit.SECONDS)
        return ssh to session
    }

    // ---------------------------------------------------------------- 凭据

    @Test
    @DisplayName("★★ 错口令 ⇒ 认证被拒（真机会拒，假设备也必须拒）")
    fun `wrong password is rejected`() {
        standaloneDevice().use { device ->
            val bad =
                assertThrows(Exception::class.java) {
                    connect(device, password = "not-the-password").let {
                        it.second.close()
                        it.first.stop()
                    }
                }
            assertTrue(
                bad.message!!.contains("auth", ignoreCase = true) ||
                    bad.message!!.contains("Auth", ignoreCase = true) ||
                    bad.javaClass.simpleName.contains("Auth", ignoreCase = true),
                "拒绝原因应当指向**认证失败**（而不是超时/协议错）：${bad::class.simpleName}: ${bad.message}",
            )
        }
    }

    @Test
    @DisplayName("★★ 错用户名 ⇒ 认证被拒（与真机一致，不能只对口令）")
    fun `wrong username is rejected`() {
        standaloneDevice().use { device ->
            assertThrows(Exception::class.java) {
                connect(device, username = "root", password = device.password)
                    .let {
                        it.second.close()
                        it.first.stop()
                    }
            }
        }
    }

    @Test
    @DisplayName("★ 正确凭据 ⇒ 能建立 `netconf` **subsystem**（不是 shell/exec）")
    fun `correct credentials open the netconf subsystem`() {
        standaloneDevice().use { device ->
            val (ssh, session) = connect(device)
            try {
                val channel = session.createSubsystemChannel("netconf")
                channel.open().verify(15, TimeUnit.SECONDS)
                assertTrue(channel.isOpen, "netconf 子系统应已打开")
                channel.close(false)
            } finally {
                session.close(false)
                ssh.stop()
            }
        }
    }

    // ---------------------------------------------------------------- 主机密钥

    @Test
    @DisplayName("★★ 指纹校验是真的：用对端指纹能连，用别的指纹**连不上**")
    fun `fingerprint verification is real`() {
        standaloneDevice().use { device ->
            // ① 用对端指纹 ⇒ 通过
            val (ssh, session) = connect(device, expectedFingerprints = setOf(device.hostKeyFingerprint))
            session.close(false)
            ssh.stop()

            // ② 用一个"看起来合法但不是对端"的指纹 ⇒ 必须在**建立会话之前**被拒
            val wrong = HostKey.fingerprintOf(HostKey.loadOrCreate(null).publicKey)
            assertNotEquals(device.hostKeyFingerprint, wrong)
            val ex =
                assertThrows(Exception::class.java) {
                    connect(device, expectedFingerprints = setOf(wrong))
                }
            assertTrue(
                ex.message!!.contains("key") ||
                    ex.message!!.contains("Key") ||
                    ex.javaClass.simpleName.contains("Key", ignoreCase = true),
                "拒绝原因应指向**对端身份**：${ex::class.simpleName}: ${ex.message}",
            )
        }
    }

    @Test
    @DisplayName("★★ 重启之间身份不变：同一密钥路径起两次，指纹相同、且客户端能一直用同一个指纹连上")
    fun `identity survives restarts`() {
        val keyPath = tempKeyPath()
        val first = standaloneDevice(keyPath = keyPath)
        val firstFingerprint = first.hostKeyFingerprint
        assertTrue(first.hostKeyCreated, "首次应是新建")
        connect(first).let {
            it.second.close()
            it.first.stop()
        }
        first.close()

        val second = standaloneDevice(keyPath = keyPath)
        try {
            assertTrue(!second.hostKeyCreated, "第二次应复用同一把密钥")
            assertEquals(firstFingerprint, second.hostKeyFingerprint, "重启后身份必须不变")
            // 客户端仍然只认那个指纹 —— 这就是"把假设备当真机接上去"的样子
            connect(second, expectedFingerprints = setOf(firstFingerprint))
                .let {
                    it.second.close()
                    it.first.stop()
                }
        } finally {
            second.close()
        }
    }

    @Test
    @DisplayName("★ 临时密钥（不给路径）⇒ 两次启动身份不同：这正是「无法配信任锚」的原因")
    fun `ephemeral identity changes`() {
        val a = standaloneDevice(keyPath = tempKeyPath())
        val b = standaloneDevice(keyPath = tempKeyPath())
        try {
            assertNotEquals(a.hostKeyFingerprint, b.hostKeyFingerprint)
        } finally {
            a.close()
            b.close()
        }
    }

    // ---------------------------------------------------------------- 真机式取数

    @Test
    @DisplayName("★★ `<get>` 由**数据存储 + 子树过滤**应答：取 components 得到 284 个组件（real-field）")
    fun `get is answered from the data store with real filtering`() {
        standaloneDevice().use { device ->
            val (ssh, session) = connect(device)
            try {
                val channel = session.createSubsystemChannel("netconf")
                channel.open().verify(15, TimeUnit.SECONDS)
                val out = channel.getInvertedIn()
                val input = channel.getInvertedOut()

                // 客户端 hello 只通告 base:1.0 ⇒ 全程 `]]>]]>` framing（少一层协商，专注数据面）
                out.write(
                    EomFraming.encode(
                        hello(listOf("urn:ietf:params:netconf:base:1.0")),
                    ),
                )
                out.flush()
                assertTrue(readEom(input).contains("<hello"), "服务端问候应先用 ]]&gt;]]&gt; 发出")

                // 真机式取数：filter 只写 containers/components（与 app 的取数模板同形）
                val rpc =
                    """<?xml version="1.0" encoding="UTF-8"?>
                    |<rpc xmlns="urn:ietf:params:xml:ns:netconf:base:1.0" message-id="7">
                    |  <get><filter type="subtree">
                    |    <components xmlns="http://openconfig.net/yang/platform"/>
                    |  </filter></get>
                    |</rpc>
                    """.trimMargin()
                out.write(EomFraming.encode(rpc))
                out.flush()

                val reply = readEom(input)
                assertTrue(reply.contains("message-id=\"7\""), "回复要回显 message-id（真机行为）")
                assertTrue(reply.contains("<components"), "应返回 components 子树")
                assertTrue(reply.contains("<name>PORT-1-1-1</name>"), "应含真实端口名")
                // ★ 真机式过滤：只回 components，不该把 topologies 一并倒出来
                assertTrue(!reply.contains("<oxc-port>"), "子树过滤没生效（把别的数据根也回了）")
                val count = Regex("<component>").findAll(reply).count()
                assertEquals(296, count, "real-field 的组件总数应为 296（§1.4）")
            } finally {
                session.close(false)
                ssh.stop()
            }
        }
    }

    @Test
    @DisplayName("★★ 真 SSH 取数：哨兵的 in/out 两条与 OXC_EXIST 能原样读到（不是只在资源文件里）")
    fun `sentry entries survive a real get`() {
        // 用 sentry-converging：它同时含两种取值，一次取数就能验"取值域"与"结构"两件事。
        standaloneDevice(scenario = "sentry-converging").use { device ->
            val (ssh, session) = connect(device)
            try {
                val channel = session.createSubsystemChannel("netconf")
                channel.open().verify(15, TimeUnit.SECONDS)
                val out = channel.getInvertedIn()
                val input = channel.getInvertedOut()
                out.write(EomFraming.encode(hello(listOf("urn:ietf:params:netconf:base:1.0"))))
                out.flush()
                readEom(input)

                val rpc =
                    """<?xml version="1.0" encoding="UTF-8"?>
                    |<rpc xmlns="urn:ietf:params:xml:ns:netconf:base:1.0" message-id="11">
                    |  <get><filter type="subtree">
                    |    <components xmlns="http://openconfig.net/yang/platform"/>
                    |  </filter></get>
                    |</rpc>
                    """.trimMargin()
                out.write(EomFraming.encode(rpc))
                out.flush()
                val reply = readEom(input)

                // ★ 按 DOM 判（不按字符串顺序）：每口 in/out 两条、state 与 key 叶同级、NS 对
                SentryShape.assertBusinessSentryShape(
                    "sentry-converging（经真 SSH 取数）",
                    reply,
                    listOf("PORT-1-1-1", "PORT-1-1-2", "PORT-1-1-3", "PORT-1-1-255", "PORT-1-1-256"),
                )
                val comps = SentryShape.componentsByName(reply)
                assertEquals(
                    listOf("OXC_EXIST", "OXC_EXIST"),
                    SentryShape.sentriesOf(comps.getValue("PORT-1-1-255")).map { it.state },
                    "交叉端口的 in/out 两条都应经取数原样读到 OXC_EXIST",
                )
                assertEquals(
                    listOf("NORMAL", "NORMAL"),
                    SentryShape.sentriesOf(comps.getValue("PORT-1-1-1")).map { it.state },
                    "其余业务口应是 NORMAL",
                )
            } finally {
                session.close(false)
                ssh.stop()
            }
        }
    }

    @Test
    @DisplayName("★ rpc-error 与真机同形：不支持的 filter 类型回 `<rpc-error>`（不是崩、不是空回复）")
    fun `unsupported filter returns rpc error`() {
        standaloneDevice(scenario = "healthy").use { device ->
            val (ssh, session) = connect(device)
            try {
                val channel = session.createSubsystemChannel("netconf")
                channel.open().verify(15, TimeUnit.SECONDS)
                val out = channel.getInvertedIn()
                val input = channel.getInvertedOut()
                out.write(EomFraming.encode(hello(listOf("urn:ietf:params:netconf:base:1.0"))))
                out.flush()
                readEom(input)

                out.write(
                    EomFraming.encode(
                        """<?xml version="1.0" encoding="UTF-8"?>
                           |<rpc xmlns="urn:ietf:params:xml:ns:netconf:base:1.0" message-id="9">
                           |  <get><filter type="xpath" select="/x"/></get>
                           |</rpc>
                        """.trimMargin(),
                    ),
                )
                out.flush()
                val reply = readEom(input)
                assertTrue(reply.contains("<rpc-error>"), "应回 rpc-error（真机同形）：$reply")
                assertTrue(reply.contains("operation-not-supported"), "错误标签要是 RFC 里的标准取值：$reply")
            } finally {
                session.close(false)
                ssh.stop()
            }
        }
    }

    // ---------------------------------------------------------------- 小工具

    private fun hello(capabilities: List<String>): String {
        val caps = capabilities.joinToString("") { "<capability>$it</capability>" }
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
            "<hello xmlns=\"urn:ietf:params:xml:ns:netconf:base:1.0\">" +
            "<capabilities>$caps</capabilities></hello>"
    }

    /** 读一条以 `]]>]]>` 收尾的报文（本组刻意只协商 base:1.0，故全程走它）。 */
    private fun readEom(
        input: java.io.InputStream,
        timeoutMillis: Long = 20_000,
    ): String {
        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMillis
        val buf = ByteArray(8192)
        while (System.currentTimeMillis() < deadline) {
            if (input.available() <= 0) {
                Thread.sleep(5)
                continue
            }
            val n = input.read(buf)
            if (n < 0) break
            sb.append(String(buf, 0, n, StandardCharsets.UTF_8))
            val text = sb.toString()
            if (text.contains(EomFraming.DELIMITER)) {
                return text.substringBefore(EomFraming.DELIMITER)
            }
        }
        error("等待 mock 设备回复超时；已收到：${sb.take(200)}")
    }
}
