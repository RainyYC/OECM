/*
 * OECM — mock-device / 交换机 SSH shell（真实 MINA SSHD 服务端）
 *
 * ============================================================================
 * 【与 NETCONF mock 的关系】
 *
 *   完全独立的一条模式：默认 `mock-device` 仍然是**只提供 netconf subsystem** 的
 *   OXC 假设备（[MinaMockDevice]，行为一字不变）。本文件是新增的 `--mode switch-cli` /
 *   [startMockSwitch] 路径：
 *     · 只提供交互式 SSH **shell**（没有 netconf subsystem、没有 exec/commandFactory）；
 *     · 只绑 127/8 回环地址（[MockSwitchConfig.host] 构造期即校验）；
 *     · 口令真的校验（错误用户名/口令被拒）、公钥认证一律拒绝并计数；
 *     · 主机密钥与 [HostKey] 同一套持久化/指纹/known_hosts 语义；
 *     · 命令只接受精确白名单（[MockSwitchCommands]：三条业务只读命令 + 会话初始化命令），
 *       逐字匹配，其余一律回 Error。
 *
 * 【为什么回显与输出要一次写出】
 *
 *   southbound 的 SshSwitchCliSession 在 250ms 没有新数据时就会结束本次读取。
 *   若服务端把一份长输出分批写、中间还停顿（或先发 echo、sleep、再发正文），
 *   客户端会在 prompt 到达前截断。故这里**整条响应**（回显行 + 正文 + 提示符）
 *   拼成一个字符串一次 write/flush；提示符前面一定有换行，客户端能靠完整提示符判定结束。
 *   任何 display 命令的输出都用同一个写调用完成，不做 sleep。
 *
 * 【提示符】
 *
 *   初始提示符（`<mock-leaf-1>`）**不带换行**；命令响应以 `\r\n<prompt>` 结尾。
 *   这样客户端「打开 shell 后立刻发命令」时，读到的是初始提示符 + 回显 + 正文 + 提示符，
 *   最后的提示符前有换行 ⇒ endsWithPrompt 成立；而初始提示符本身不会让读取提前结束。
 * ============================================================================
 */
package com.oecm.mockdevice

import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.forward.RejectAllForwardingFilter
import org.apache.sshd.server.shell.ShellFactory
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 一台已启动的交换机 SSH mock。用完必须 [close]。 */
interface MockSwitchHandle : AutoCloseable {
    val simulated: SimulatedSwitch
    val deviceId: String get() = simulated.deviceId
    val nodeId: String get() = simulated.nodeId

    /** 实际监听地址（127/8 字面 IPv4）。 */
    val host: String

    /** 实际监听端口（`port=0` 时是系统分配的端口）。 */
    val port: Int
    val username: String
    val password: String
    val prompt: String

    val hostKeyFingerprint: String
    val hostKeyType: String
    val hostKeyPath: Path?
    val hostKeyCreated: Boolean
    val hostKeyKnownHostsLine: String

    /** 迄今收到的命令行（含被拒绝的；按到达顺序）——供白名单/测试断言。 */
    val receivedCommands: List<String>

    /** 迄今收到的口令认证请求次数（含被拒重试）。 */
    val passwordAuthAttempts: Int

    /** 迄今收到的公钥认证请求次数（必须恒为 0：只认口令）。 */
    val publickeyAuthAttempts: Int

    fun clearReceived()

    /** `display interface brief` 的正文（与 SSH 里返回的一致，不含回显/提示符）。 */
    fun briefOutput(): String = simulated.briefText()

    /** `display interface` 的正文（与 SSH 里返回的一致，不含回显/提示符）。 */
    fun detailOutput(): String = simulated.detailText()

    /** `display current-configuration | include flow-stat` 的正文：与 effectiveWindowSec 一致的配置行。 */
    fun flowStatConfigOutput(): String = simulated.flowStatConfigText()
}

/** 一组并行运行的交换机 SSH mock（一个进程内 8 台）。 */
class MockSwitchFleetHandle internal constructor(
    val switches: List<MockSwitchHandle>,
    val topology: MockSwitchTopology? = null,
) : AutoCloseable {
    /** 按设备 id（leaf-1 …）或 nodeId（127.0.0.21 …）取句柄。 */
    fun handleFor(idOrNodeId: String): MockSwitchHandle? =
        switches.firstOrNull { it.deviceId.equals(idOrNodeId, ignoreCase = true) || it.nodeId == idOrNodeId }

    val byDeviceId: Map<String, MockSwitchHandle> = switches.associateBy { it.deviceId }

    private val closed = AtomicBoolean(false)

    /** 关闭全部交换机（幂等；某台关闭失败不影响其余）。 */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        for (sw in switches) runCatching { sw.close() }
    }

    val isClosed: Boolean get() = closed.get()
}

/** 启动一台交换机 SSH mock。 */
fun startMockSwitch(config: MockSwitchConfig): MockSwitchHandle = MinaSwitchDevice(config).also { it.start() }

/**
 * 并行启动一组交换机 SSH mock（同进程 8 台、各自 127/8 地址、同一端口）。
 *
 * 任何一台启动失败 ⇒ 已启动的全部关闭后再抛出（不留半套监听）。
 */
fun startMockSwitchFleet(
    configs: List<MockSwitchConfig>,
    topology: MockSwitchTopology? = null,
): MockSwitchFleetHandle {
    require(configs.isNotEmpty()) { "至少需要一台交换机配置" }
    val duplicateIds = configs.groupBy { it.simulated.deviceId }.filterValues { it.size > 1 }.keys
    require(duplicateIds.isEmpty()) { "设备 id 重复：${duplicateIds.joinToString(", ")}" }
    val duplicateBinds = configs.groupBy { it.host to it.port }.filterValues { it.size > 1 }.keys
    require(duplicateBinds.isEmpty()) {
        "监听地址:端口重复：${duplicateBinds.joinToString(", ") { "${it.first}:${it.second}" }}"
    }
    val started = ArrayList<MockSwitchHandle>(configs.size)
    try {
        for (cfg in configs) started += startMockSwitch(cfg)
    } catch (t: Throwable) {
        for (h in started) runCatching { h.close() }
        throw t
    }
    return MockSwitchFleetHandle(started, topology)
}

internal class MinaSwitchDevice(
    private val config: MockSwitchConfig,
) : MockSwitchHandle {
    private val sshd: SshServer = SshServer.setUpDefaultServer()

    private val commandLog = Collections.synchronizedList(mutableListOf<String>())
    private val passwordAttempts = AtomicInteger(0)
    private val pubkeyAttempts = AtomicInteger(0)
    private val closed = AtomicBoolean(false)

    private lateinit var hostKey: HostKey.Loaded

    override val simulated: SimulatedSwitch get() = config.simulated
    override val host: String get() = config.host
    override val port: Int get() = sshd.port
    override val username: String get() = config.username
    override val password: String get() = config.password
    override val prompt: String get() = config.prompt

    override val hostKeyFingerprint: String get() = hostKey.fingerprint
    override val hostKeyType: String get() = hostKey.keyType
    override val hostKeyPath: Path? get() = hostKey.path
    override val hostKeyCreated: Boolean get() = hostKey.created
    override val hostKeyKnownHostsLine: String
        get() = HostKey.knownHostsLine(config.host, port, hostKey.publicKey)

    override val receivedCommands: List<String> get() = commandLog.toList()
    override val passwordAuthAttempts: Int get() = passwordAttempts.get()
    override val publickeyAuthAttempts: Int get() = pubkeyAttempts.get()

    override fun clearReceived() {
        commandLog.clear()
    }

    fun start() {
        sshd.host = config.host
        sshd.port = config.port
        hostKey = HostKey.loadOrCreate(config.hostKeyPath)
        sshd.keyPairProvider = hostKey.provider
        sshd.passwordAuthenticator =
            PasswordAuthenticator { user, pass, _ ->
                passwordAttempts.incrementAndGet()
                user == config.username && pass == config.password
            }
        sshd.publickeyAuthenticator =
            PublickeyAuthenticator { _, _, _ ->
                pubkeyAttempts.incrementAndGet()
                false
            }
        // 交换机模式只给交互式 shell：没有 netconf subsystem、没有 exec（commandFactory）。
        sshd.subsystemFactories = emptyList()
        sshd.shellFactory = ShellFactory { channel -> SwitchInteractiveShell(this, channel) }
        sshd.commandFactory = null
        // 不需要转发能力（假交换机只被 OECM 直接登录读 display）。
        runCatching { sshd.forwardingFilter = RejectAllForwardingFilter.INSTANCE }
        sshd.start()
        check(sshd.port != 0) { "交换机 mock 启动后仍未拿到实际端口（port=0 的系统分配失败）" }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { sshd.stop(true) }
    }

    internal fun recordCommand(raw: String) {
        commandLog += raw
    }

    internal fun stdoutFor(command: String): String =
        when (command) {
            MockSwitchCommands.DISPLAY_INTERFACE_BRIEF -> simulated.briefText()
            MockSwitchCommands.DISPLAY_INTERFACE -> simulated.detailText()
            MockSwitchCommands.DISPLAY_FLOW_STAT_CONFIG -> simulated.flowStatConfigText()
            else -> ""
        }
}

/**
 * 一条交互式 shell 通道。
 *
 * 读取按字节累积成行（接受 `\n` / `\r` / `\r\n`）；只把**完整行**交给白名单判断，
 * 因此分号拼接、带参数、换行注入都不会被当成合法命令。行内不做 shell 解释。
 */
internal class SwitchInteractiveShell(
    private val device: MinaSwitchDevice,
    private val channel: ChannelSession,
) : Command {
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private var error: OutputStream? = null
    private var exitCallback: ExitCallback? = null

    @Volatile
    private var running = false
    private var worker: Thread? = null

    override fun setInputStream(inputStream: InputStream) {
        input = inputStream
    }

    override fun setOutputStream(outputStream: OutputStream) {
        output = outputStream
    }

    override fun setErrorStream(errorStream: OutputStream) {
        error = errorStream
    }

    override fun setExitCallback(callback: ExitCallback?) {
        exitCallback = callback
    }

    override fun start(
        channel: ChannelSession,
        env: Environment,
    ) {
        running = true
        worker =
            Thread({ serve() }, "mock-switch-shell-${device.deviceId}").apply {
                isDaemon = true
                start()
            }
    }

    override fun destroy(channel: ChannelSession) {
        running = false
        worker?.interrupt()
    }

    private fun serve() {
        val inS = input ?: return
        val outS = output ?: return
        try {
            // 初始提示符不带换行（见文件头「提示符」说明）。
            writeLine(outS, device.prompt)
            val line = StringBuilder()
            var overflow = false
            var lastWasCr = false
            val buf = ByteArray(1024)
            while (running) {
                val n =
                    try {
                        inS.read(buf)
                    } catch (e: IOException) {
                        break
                    }
                if (n < 0) break
                if (n == 0) continue
                for (i in 0 until n) {
                    if (!running) break
                    val b = buf[i].toInt() and 0xff
                    when (b) {
                        '\r'.code -> {
                            lastWasCr = true
                            val raw = if (overflow) null else line.toString()
                            line.setLength(0)
                            overflow = false
                            respond(outS, raw)
                        }
                        '\n'.code -> {
                            if (lastWasCr) {
                                // CRLF 的第二个字节：已经处理过这一行。
                                lastWasCr = false
                                continue
                            }
                            val raw = if (overflow) null else line.toString()
                            line.setLength(0)
                            overflow = false
                            respond(outS, raw)
                        }
                        else -> {
                            lastWasCr = false
                            when {
                                b == 8 || b == 127 -> if (line.isNotEmpty()) line.setLength(line.length - 1)
                                b == 3 -> { // Ctrl-C：丢弃当前行，回到提示符
                                    line.setLength(0)
                                    overflow = false
                                    writeLine(outS, "\r\n${device.prompt}")
                                }
                                b < 32 -> Unit // 忽略其它控制字符
                                else ->
                                    if (line.length >= MAX_COMMAND_CHARS) {
                                        overflow = true
                                    } else {
                                        line.append(b.toChar())
                                    }
                            }
                        }
                    }
                }
            }
        } catch (_: IOException) {
            // 对端断开：正常路径。
        } finally {
            running = false
            runCatching { channel.close(false) }
            runCatching { exitCallback?.onExit(0, null, false) }
        }
    }

    /**
     * 处理完整一行：回显 + 正文/错误 + 提示符，**一次写出**（避免 250ms 静默截断）。
     * [raw] 为 null = 该行超过长度上限。
     */
    private fun respond(
        outS: OutputStream,
        raw: String?,
    ) {
        if (raw == null) {
            device.recordCommand(OVERFLOW_COMMAND)
            writeLine(outS, "\r\nError: Command line too long.\r\n${device.prompt}")
            return
        }
        device.recordCommand(raw)
        val echoed = raw + "\r\n"
        val body =
            when (raw) {
                "" -> ""
                MockSwitchCommands.SCREEN_LENGTH -> ""
                MockSwitchCommands.DISPLAY_INTERFACE_BRIEF,
                MockSwitchCommands.DISPLAY_INTERFACE,
                MockSwitchCommands.DISPLAY_FLOW_STAT_CONFIG,
                -> device.stdoutFor(raw).replace("\n", "\r\n") + "\r\n"
                else -> "Error: Unrecognized command found at '^' position.\r\n"
            }
        // 单次 write：回显、正文/错误、提示符一起到达。
        writeLine(outS, echoed + body + device.prompt)
    }

    private fun writeLine(
        outS: OutputStream,
        text: String,
    ) {
        outS.write(text.toByteArray(StandardCharsets.UTF_8))
        outS.flush()
    }

    private companion object {
        const val MAX_COMMAND_CHARS: Int = 512
        const val OVERFLOW_COMMAND: String = "<too-long>"
    }
}
