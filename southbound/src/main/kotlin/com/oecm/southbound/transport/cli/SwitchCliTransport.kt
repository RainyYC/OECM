/*
 * OECM — southbound / transport / cli
 * 交换机只读交互式 SSH shell（端口负载采集用）
 *
 * ============================================================================
 * 【硬边界：只读 display 命令白名单】
 *
 *   本模块只允许执行 [SwitchCliCommands.ALLOWED] 里的固定只读命令：
 *     · display interface brief   —— 全端口 PHY/协议/InUti/OutUti brief 表
 *     · display interface         —— 逐口统计窗口（Last N seconds，兼容旧输出）
 *     · display current-configuration | include flow-stat —— 全局采样窗口配置
 *   任何其它字符串（配置模式、undo、reboot、带换行/分号拼接的命令）在发出前即被拒绝。
 *   白名单是**精确集合**，不是"以 display 开头"这种可被 `display ... ; reboot` 绕过的前缀判断。
 *   `screen-length 0 temporary` 只作为会话初始化命令，不进入业务白名单。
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
import com.oecm.southbound.transport.netconf.NetconfHostKeyException
import com.oecm.southbound.transport.netconf.SshHandshake
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.session.ClientSession
import java.io.InputStream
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
data class CliCommandOutput(
    val command: String,
    val output: String,
)

/** 只读命令白名单。 */
object SwitchCliCommands {
    const val DISPLAY_INTERFACE_BRIEF: String = "display interface brief"
    const val DISPLAY_INTERFACE: String = "display interface"

    /** 全局采样窗口来源：VRP 的 flow-stat 间隔（只读配置查询）。 */
    const val DISPLAY_FLOW_STAT_CONFIG: String = "display current-configuration | include flow-stat"

    /** 关闭分页的会话初始化命令；仅由传输层内部发送，不作为业务命令暴露。 */
    const val SCREEN_LENGTH_TEMPORARY: String = "screen-length 0 temporary"

    val ALLOWED: Set<String> = setOf(DISPLAY_INTERFACE_BRIEF, DISPLAY_INTERFACE, DISPLAY_FLOW_STAT_CONFIG)

    fun isAllowed(command: String): Boolean = command in ALLOWED

    /** 不在白名单里就抛 [IllegalArgumentException]（绝不发到设备上）。 */
    fun requireAllowed(command: String): String {
        require(isAllowed(command)) { "拒绝非白名单只读 display 命令" }
        return command
    }
}

/**
 * 交互式 VRP shell 的读取协议。
 *
 * 独立于 SSH 连接，便于用分片输入/输出流测试：
 *   · 业务命令先过白名单，再初始化会话（校验失败时绝不写任何字节）；
 *   · 先收掉 shell 打开后的欢迎提示符，避免把 startup prompt 误当 screen-length 的回复；
 *   · 发送 `screen-length 0 temporary` 关闭分页，并等待该命令的提示符；
 *   · 读取回复时识别 `---- More ----` / `--More--`，每个新提示只补一个空格；
 *   · 业务命令必须读到真正的提示符才返回；未完整结束（含未分页的前半截回显/brief）
 *     直接抛出 [SwitchCliIncompleteResponseException]，绝不返回部分输出当成功；
 *   · 欢迎提示符允许为空；其读取可用 250ms 静默兜底快速收敛，且不混入命令回复。
 */
internal class SwitchCliIncompleteResponseException(
    message: String,
) : Exception(message)

internal class SwitchCliShell(
    private val input: InputStream,
    private val writer: java.io.OutputStream,
    private val commandTimeoutMillis: Long,
    private val initialPromptTimeoutMillis: Long = minOf(commandTimeoutMillis, INITIAL_PROMPT_TIMEOUT_MS),
    private val quietFallbackMillis: Long = QUIET_FALLBACK_MS,
    private val pollMillis: Long = 10L,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private var pagingDisabled = false

    fun runCommands(commands: List<String>): List<String> {
        // 白名单在会话初始化之前校验：非法命令不得触发 screen-length 或任何网络写入。
        val allowed = commands.map { SwitchCliCommands.requireAllowed(it) }
        if (allowed.isEmpty()) return emptyList()
        ensurePagingDisabled()
        return allowed.map { command ->
            writeLine(command)
            readResponse()
        }
    }

    private fun ensurePagingDisabled() {
        if (pagingDisabled) return
        // shell 打开后设备通常先输出首个提示符；先收掉它，避免与 screen-length 回复串帧。
        if (initialPromptTimeoutMillis > 0) {
            // 欢迎提示符允许为空：未收到/不完整不视为业务失败，也不得把其残留当命令回复。
            readResponse(
                timeoutMillis = initialPromptTimeoutMillis,
                requirePrompt = false,
                allowQuietFallback = true,
            )
        }
        writeLine(SwitchCliCommands.SCREEN_LENGTH_TEMPORARY)
        readResponse()
        pagingDisabled = true
    }

    private fun writeLine(line: String) {
        writer.write((line + "\n").toByteArray(StandardCharsets.UTF_8))
        writer.flush()
    }

    private fun readResponse(
        timeoutMillis: Long = commandTimeoutMillis,
        requirePrompt: Boolean = true,
        allowQuietFallback: Boolean = false,
    ): String {
        val out = StringBuilder()
        val deadline = nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        var lastData = nanoTime()
        var lastHandledMoreIndex = -1
        val buf = ByteArray(4096)
        while (nanoTime() < deadline) {
            val n = if (input.available() > 0) input.read(buf) else -1
            if (n > 0) {
                out.append(String(buf, 0, n, StandardCharsets.UTF_8))
                lastData = nanoTime()
                // 提示符优先：已经到提示符就结束，避免在提示符之后再补空格。
                if (endsWithPrompt(out)) return out.toString()
                val moreIndex = pendingMoreIndex(out, lastHandledMoreIndex)
                if (moreIndex >= 0) {
                    writer.write(' '.code)
                    writer.flush()
                    lastHandledMoreIndex = moreIndex
                    lastData = nanoTime()
                    continue
                }
                continue
            }
            if (allowQuietFallback &&
                out.isNotEmpty() &&
                nanoTime() - lastData >= TimeUnit.MILLISECONDS.toNanos(quietFallbackMillis)
            ) {
                break
            }
            Thread.sleep(pollMillis)
        }
        if (requirePrompt) {
            throw SwitchCliIncompleteResponseException(
                "CLI 回复未在 ${timeoutMillis}ms 内到达提示符（疑似截断或设备未完成响应）",
            )
        }
        return out.toString()
    }

    /** 返回尾部未处理过的 More 标记绝对下标；同一标记只补一次空格。 */
    private fun pendingMoreIndex(
        text: StringBuilder,
        lastHandled: Int,
    ): Int {
        val start = maxOf(0, text.length - MORE_MARKER_TAIL_CHARS)
        val tail = text.substring(start)
        val idx = maxOf(tail.lastIndexOf(MORE_LONG), tail.lastIndexOf(MORE_SHORT))
        if (idx < 0) return -1
        val absolute = start + idx
        return if (absolute > lastHandled) absolute else -1
    }

    private fun endsWithPrompt(text: StringBuilder): Boolean {
        var i = text.length - 1
        while (i >= 0 && text[i].isWhitespace()) i--
        if (i < 0) return false
        val last = text[i]
        if (last != '>' && last != ']' && last != '#' && last != '$') return false
        val tail = text.substring(maxOf(0, i - 120), i + 1)
        if (tail.contains("\n") || tail.contains("\r")) return true
        // 欢迎/极简回复可能只是单行裸提示符（如 `<SW>`），不含空格且长度有限。
        val trimmed = text.substring(0, i + 1).trim()
        return trimmed.isNotEmpty() && trimmed.length <= 120 && trimmed.none { it.isWhitespace() }
    }

    companion object {
        const val INITIAL_PROMPT_TIMEOUT_MS: Long = 1_000
        const val QUIET_FALLBACK_MS: Long = 250
        private const val MORE_MARKER_TAIL_CHARS: Int = 120
        private const val MORE_LONG: String = "---- More ----"
        private const val MORE_SHORT: String = "--More--"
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
    private val shell = SwitchCliShell(pipeIn, writer, config.commandTimeoutMillis)

    override fun runCommands(commands: List<String>): List<CliCommandOutput> {
        check(!closed) { "CLI 会话已关闭" }
        val outputs = shell.runCommands(commands)
        return commands.mapIndexed { index, command -> CliCommandOutput(command, outputs[index]) }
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
            val (client, verifier) =
                SshHandshake.startClient(
                    config.host,
                    config.port,
                    config.hostKeyPolicy,
                )
            try {
                val session =
                    SshHandshake.handshake(
                        client = client,
                        verifier = verifier,
                        host = config.host,
                        port = config.port,
                        timeoutMillis = config.connectTimeoutMillis,
                        userPlaceholder = config.username,
                    )
                SshHandshake.authenticatePassword(
                    session,
                    config.password,
                    config.host,
                    config.port,
                    config.connectTimeoutMillis,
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
