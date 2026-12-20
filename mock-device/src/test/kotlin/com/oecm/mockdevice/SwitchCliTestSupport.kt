/*
 * OECM — mock-device (test)
 * 交换机 SSH mock 的测试客户端：与 southbound SshSwitchCliSession 相同的真实交互方式
 *
 * 关键：读取响应用的是**与生产客户端逐字相同**的「完整提示符 + 250ms 静默兜底」循环，
 * 这样"输出是否完整到达提示符"不是靠测试里多等几秒掩盖的，而是真的能暴露截断。
 */
package com.oecm.mockdevice

import org.apache.sshd.client.SshClient
import org.apache.sshd.client.channel.ChannelShell
import org.apache.sshd.client.keyverifier.ServerKeyVerifier
import org.apache.sshd.client.session.ClientSession
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.SocketAddress
import java.nio.charset.StandardCharsets
import java.security.PublicKey
import java.util.concurrent.TimeUnit

internal class FingerprintVerifier(
    private val expected: Set<String>,
) : ServerKeyVerifier {
    override fun verifyServerKey(
        sshClientSession: ClientSession?,
        remoteAddress: SocketAddress?,
        serverKey: PublicKey?,
    ): Boolean = serverKey != null && HostKey.fingerprintOf(serverKey) in expected
}

/** 真实 MINA 客户端连接（用于认证/主机密钥/exec 负向测试）。 */
internal object SwitchCliRawClient {
    fun connect(
        host: String,
        port: Int,
        username: String,
        password: String,
        expectedFingerprints: Set<String>?,
    ): Pair<SshClient, ClientSession> {
        val ssh = SshClient.setUpDefaultClient()
        ssh.serverKeyVerifier =
            if (expectedFingerprints == null) {
                ServerKeyVerifier { _, _, _ -> true }
            } else {
                FingerprintVerifier(expectedFingerprints)
            }
        ssh.start()
        try {
            val session = ssh.connect(username, host, port).verify(15, TimeUnit.SECONDS).session
            try {
                session.addPasswordIdentity(password)
                session.auth().verify(15, TimeUnit.SECONDS)
            } catch (t: Throwable) {
                runCatching { session.close(true) }
                throw t
            }
            return ssh to session
        } catch (t: Throwable) {
            runCatching { ssh.stop() }
            throw t
        }
    }
}

/** 一条已打开的交互式 shell：send 后按生产读法读到提示符（或 250ms 静默）。 */
internal class SwitchCliTestClient private constructor(
    private val ssh: SshClient,
    private val session: ClientSession,
    private val channel: ChannelShell,
    private val pipeIn: PipedInputStream,
    private val writer: java.io.OutputStream,
) : AutoCloseable {
    fun send(command: String): String = sendRaw("$command\n")

    fun sendRaw(raw: String): String {
        writer.write(raw.toByteArray(StandardCharsets.UTF_8))
        writer.flush()
        return readResponse()
    }

    /** 与 southbound `SshSwitchCliSession.readResponse` 同一逻辑（250ms 静默兜底）。 */
    fun readResponse(timeoutMs: Long = 15_000): String {
        val out = StringBuilder()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var lastData = System.nanoTime()
        val buf = ByteArray(4096)
        while (System.nanoTime() < deadline) {
            val n = if (pipeIn.available() > 0) pipeIn.read(buf) else -1
            if (n > 0) {
                out.append(String(buf, 0, n, StandardCharsets.UTF_8))
                lastData = System.nanoTime()
                if (endsWithPrompt(out)) break
                continue
            }
            if (out.isNotEmpty() && System.nanoTime() - lastData >= TimeUnit.MILLISECONDS.toNanos(250)) break
            Thread.sleep(10)
        }
        return out.toString()
    }

    private fun endsWithPrompt(text: StringBuilder): Boolean {
        var i = text.length - 1
        while (i >= 0 && text[i].isWhitespace()) i--
        if (i < 0) return false
        val last = text[i]
        if (last != '>' && last != ']' && last != '#' && last != '$') return false
        val tail = text.substring(maxOf(0, i - 120), i + 1)
        return tail.contains("\n") || tail.contains("\r")
    }

    override fun close() {
        runCatching { channel.close(true) }
        runCatching { session.close(true) }
        runCatching { pipeIn.close() }
        runCatching { ssh.stop() }
    }

    companion object {
        fun openHandle(device: MockSwitchHandle): SwitchCliTestClient =
            open(
                host = device.host,
                port = device.port,
                username = device.username,
                password = device.password,
                expectedFingerprints = setOf(device.hostKeyFingerprint),
            )

        fun open(
            host: String,
            port: Int,
            username: String,
            password: String,
            expectedFingerprints: Set<String>? = null,
        ): SwitchCliTestClient {
            val (ssh, session) =
                SwitchCliRawClient.connect(
                    host,
                    port,
                    username,
                    password,
                    expectedFingerprints,
                )
            try {
                val pipeOut = PipedOutputStream()
                val pipeIn = PipedInputStream(pipeOut, 64 * 1024)
                val channel = session.createShellChannel(null, mapOf("TERM" to "dumb"))
                channel.setOut(pipeOut)
                channel.setErr(pipeOut)
                channel.open().verify(15, TimeUnit.SECONDS)
                return SwitchCliTestClient(ssh, session, channel, pipeIn, channel.invertedIn)
            } catch (t: Throwable) {
                runCatching { session.close(true) }
                runCatching { ssh.stop() }
                throw t
            }
        }
    }
}

/** 断言文本以给定 VRP 提示符结尾（去掉尾部空白后）。 */
internal fun assertEndsWithPrompt(
    text: String,
    prompt: String,
) {
    org.junit.jupiter.api.Assertions.assertTrue(
        text.trimEnd().endsWith(prompt),
        "响应必须以完整提示符 '$prompt' 结束（否则就是被 250ms 静默截断或没到提示符）：\n${text.takeLast(400)}",
    )
}

/** 等 TCP 端口拒绝连接（用于证明 close 真的关了监听）。 */
internal fun awaitTcpRefused(
    host: String,
    port: Int,
    timeoutMs: Long = 3_000,
) {
    val deadline = System.currentTimeMillis() + timeoutMs
    var lastError: Exception? = null
    while (System.currentTimeMillis() < deadline) {
        try {
            java.net.Socket().use { s ->
                s.connect(java.net.InetSocketAddress(host, port), 300)
            }
            // 还能连上 ⇒ 还没关；稍等再试。
            Thread.sleep(50)
        } catch (e: Exception) {
            lastError = e
            return
        }
    }
    throw AssertionError("$host:$port 仍在监听（close 没有关闭监听？）last=$lastError")
}
