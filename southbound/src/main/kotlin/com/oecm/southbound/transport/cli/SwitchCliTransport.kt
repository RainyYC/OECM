/*
 * OECM — southbound / transport / cli
 * 交换机只读交互式 SSH shell（端口负载采集用）
 *
 * ============================================================================
 * 【硬边界：只读 display 命令白名单】
 *
 *   本模块只允许执行 [SwitchCliCommands.ALLOWED] 里的两条只读 display 命令：
 *     · display interface brief   —— 全端口 PHY/协议/InUti/OutUti brief 表
 *     · display interface         —— 逐口统计窗口（Last N seconds）
 *   任何其它字符串（配置模式、undo、reboot、带换行/分号拼接的命令）在发出前即被拒绝。
 *   白名单是**精确集合**，不是"以 display 开头"这种可被 `display ... ; reboot` 绕过的前缀判断。
 *
 * 【凭据纪律】
 *   · 口令只来自后端受控的凭据库/环境变量，经 [SshCliConfig] 传入；
 *   · [SshCliConfig.toString] 始终遮蔽口令；
 *   · 连接建立沿用既有 SshHandshake（host-key 校验失败 fail-closed，认证失败单独分类），
 *     不使用公钥/agent 身份（KeyIdentityProvider 已在 SshHandshake 里清空）。
 *
 * 【为什么走交互式 shell 而不是 exec】
 *   现场约束要求交互式 shell + display 类命令；不开放 exec 任意命令的入口。
 * ============================================================================
 */
package com.oecm.southbound.transport.cli

import com.oecm.southbound.transport.netconf.HostKeyPolicy
import com.oecm.southbound.transport.netconf.NetconfAuthException
import com.oecm.southbound.transport.netconf.NetconfConnectException
import com.oecm.southbound.transport.netconf.NetconfHostKeyException
import com.oecm.southbound.transport.netconf.SshHandshake
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.session.ClientSession
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/** 交换机 SSH CLI 连接参数（含口令；toString 遮蔽）。 */
data class SshCliConfig(
    val host: String,
    val port: Int = DEFAULT_SSH_PORT,
    val username: String,
    val password: String,
    val connectTimeoutMillis: Long = 10_000,
    val commandTimeoutMillis: Long = 15_000,
    val hostKeyPolicy: HostKeyPolicy = HostKeyPolicy.DEFAULT,
) {
    init {
        require(host.isNotBlank()) { "host 不得为空" }
        require(port in 1..65535) { "port 非法：$port" }
        require(username.isNotBlank()) { "username 不得为空" }
    }

    override fun toString(): String =
        "SshCliConfig(host=$host, port=$port, username=$username, password=***, " +
            "hostKey=${hostKeyPolicy.describe()})"

    companion object {
        const val DEFAULT_SSH_PORT: Int = 22
    }
}

/** 一条命令的原始回显（只读命令）。 */
data class CliCommandOutput(val command: String, val output: String)

/** 只读命令白名单。 */
object SwitchCliCommands {
    const val DISPLAY_INTERFACE_BRIEF: String = "display interface brief"
    const val DISPLAY_INTERFACE: String = "display interface"

    val ALLOWED: Set<String> = setOf(DISPLAY_INTERFACE_BRIEF, DISPLAY_INTERFACE)

    fun isAllowed(command: String): Boolean = command in ALLOWED

    /** 不在白名单里就抛 [IllegalArgumentException]（绝不发到设备上）。 */
    fun requireAllowed(command: String): String {
        require(isAllowed(command)) { "拒绝非白名单只读 display 命令" }
        return command
    }
}

/** 一条可执行的交换机只读 CLI 会话（测试可注入替身）。 */
interface SwitchCliSession : AutoCloseable {
    /** 在同一交互 shell 里顺序执行命令；实现必须拒绝非白名单命令。 */
    fun runCommands(commands: List<String>): List<CliCommandOutput>
}

fun interface SwitchCliSessionFactory {
    fun open(config: SshCliConfig): SwitchCliSession
}

/** MINA SSHD 交互式 shell 实现：建连 → 校验 host key → 口令认证 → 打开 shell → 顺序发只读命令。 */
class SshSwitchCliSessionFactory : SwitchCliSessionFactory {
    override fun open(config: SshCliConfig): SwitchCliSession = SshSwitchCliSession.open(config)
}

internal class SshSwitchCliSession private constructor(
    private val config: SshCliConfig,
    private val client: SshClient,
    private val session: ClientSession,
    private val channel: org.apache.sshd.client.channel.ChannelShell,
    private val pipeIn: PipedInputStream,
    private val writer: java.io.OutputStream,
) : SwitchCliSession {

    private var closed = false

    override fun runCommands(commands: List<String>): List<CliCommandOutput> {
        check(!closed) { "CLI 会话已关闭" }
        val allowed = commands.map { SwitchCliCommands.requireAllowed(it) }
        return allowed.map { command -> CliCommandOutput(command, runOne(command)) }
    }

    private fun runOne(command: String): String {
        writer.write((command + "\n").toByteArray(StandardCharsets.UTF_8))
        writer.flush()
        return readResponse()
    }

    private fun readResponse(): String {
        val out = StringBuilder()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.commandTimeoutMillis)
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
        if (closed) return
        closed = true
        runCatching { channel.close(true) }
        runCatching { session.close(true) }
        runCatching { pipeIn.close() }
        runCatching { client.stop() }
    }

    companion object {
        internal fun open(config: SshCliConfig): SshSwitchCliSession {
            val (client, verifier) = SshHandshake.startClient(
                config.host, config.port, config.hostKeyPolicy,
            )
            try {
                val session = SshHandshake.handshake(
                    client = client,
                    verifier = verifier,
                    host = config.host,
                    port = config.port,
                    timeoutMillis = config.connectTimeoutMillis,
                    userPlaceholder = config.username,
                )
                SshHandshake.authenticatePassword(
                    session, config.password, config.host, config.port, config.connectTimeoutMillis,
                )
                val pipeOut = PipedOutputStream()
                val pipeIn = PipedInputStream(pipeOut, 64 * 1024)
                val channel = session.createShellChannel(null, mapOf("TERM" to "dumb"))
                channel.setOut(pipeOut)
                channel.setErr(pipeOut)
                channel.open().verify(config.connectTimeoutMillis)
                val writer = channel.invertedIn
                return SshSwitchCliSession(config, client, session, channel, pipeIn, writer)
            } catch (t: Throwable) {
                runCatching { client.stop() }
                if (t is NetconfAuthException || t is NetconfHostKeyException) throw t
                SshHandshake.translateOrRethrow(t, verifier, config.host, config.port)
            }
        }
    }
}
