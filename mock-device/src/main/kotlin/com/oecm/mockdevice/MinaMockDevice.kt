/*
 * OECM — mock-device / MINA SSHD 服务端
 *
 * 这一层只做三件事，别的都不做：
 *   ① 起一个**真的** SSH 服务（SshServer），注册 `netconf` **subsystem**
 *      （NETCONF over SSH 走 subsystem，不是 shell —— RFC 6242 §3）；
 *   ② 把 socket 上的字节按 RFC 6242 解码成报文、把回复编码回字节（framing 台账在 Framing.kt）；
 *   ③ 把每条收到的 RPC 原文记进 `receivedRpcs`（测试断言的关键）。
 *
 * 协议侧行为全部在 MockDeviceProtocol 里，本层不掺业务判断。
 *
 * ⚠️ 为什么不 mock 掉 NetconfTransport 接口：那样 SSH 握手、subsystem 协商、
 *    framing、message-id 全都不经过真实字节流，"客户端发出的字节"也就无从断言。
 *    这两条工作线（传输层测试、app 演示）要的恰恰是真实对端。
 */
package com.oecm.mockdevice

import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.subsystem.SubsystemFactory
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal class MinaMockDevice(
    private val config: MockDeviceConfig,
) : MockDeviceHandle {
    private val sshd: SshServer = SshServer.setUpDefaultServer()

    /** 收到的 RPC 原文（跨会话共享，按到达顺序）。 */
    private val rpcLog = Collections.synchronizedList(mutableListOf<String>())

    /** 收到的客户端 hello 原文（t7 可据此断言客户端通告了 base:1.1）。 */
    private val helloLog = Collections.synchronizedList(mutableListOf<String>())

    private val sessionCounter = AtomicInteger(0)

    /** 认证观测（见 [MockDeviceHandle.publickeyAuthAttempts] 的说明：`0` 才是那条性质的证据）。 */
    private val pubkeyAttempts = AtomicInteger(0)
    private val passwordAttempts = AtomicInteger(0)

    /** 主机密钥（在 [start] 时加载/生成；指纹与路径都从这里对外报出）。 */
    private lateinit var hostKey: HostKey.Loaded

    private val timer: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "mock-device-timer").apply { isDaemon = true }
        }

    private val rollbackScheduler =
        RollbackScheduler { seconds, action ->
            val future = timer.schedule(Runnable { action() }, seconds, TimeUnit.SECONDS)
            val cancel: () -> Unit = { future.cancel(false) }
            cancel
        }

    override val host: String get() = HOST

    override val port: Int get() = sshd.port

    override val username: String get() = config.username

    override val password: String get() = config.password

    override val hostKeyFingerprint: String get() = hostKey.fingerprint

    override val hostKeyType: String get() = hostKey.keyType

    override val hostKeyPath: java.nio.file.Path? get() = hostKey.path

    override val hostKeyCreated: Boolean get() = hostKey.created

    override val hostKeyKnownHostsLine: String
        get() = HostKey.knownHostsLine(HOST, port, hostKey.publicKey)

    override val receivedRpcs: List<String> get() = rpcLog.toList()

    override val receivedHellos: List<String> get() = helloLog.toList()

    override val publickeyAuthAttempts: Int get() = pubkeyAttempts.get()

    override val passwordAuthAttempts: Int get() = passwordAttempts.get()

    override fun clearReceived() {
        rpcLog.clear()
    }

    fun start() {
        sshd.host = HOST
        sshd.port = config.port
        // 主机密钥：给了路径就**落盘复用**（真机形态——同一台设备的身份长期不变），
        // 没给就内存生成（测试替身形态：每次都是新设备）。
        // ⚠️ 落盘是"客户端能配出真实信任锚"的前提，见 HostKey 的文件头。
        hostKey = HostKey.loadOrCreate(config.hostKeyPath)
        sshd.keyPairProvider = hostKey.provider
        sshd.passwordAuthenticator =
            PasswordAuthenticator { user, pass, _ ->
                passwordAttempts.incrementAndGet()
                user == config.username && pass == config.password
            }
        // 只认口令：公钥路径对 mock 没有价值，关掉可减少"意外连上"的路径。
        // ⚠️ 仍然**计数**：OECM 侧的"只用口令认证"这条性质，唯一的证据就是这里恒为 0。
        sshd.publickeyAuthenticator =
            PublickeyAuthenticator { _, _, _ ->
                pubkeyAttempts.incrementAndGet()
                false
            }
        sshd.subsystemFactories = listOf(NetconfSubsystemFactory(this))
        sshd.shellFactory = null // 只提供 netconf subsystem，不给 shell/exec
        sshd.commandFactory = null
        sshd.start()
        // port=0 时由系统分配：SshServer.start() 会把 port 更新为实际绑定端口。
        check(sshd.port != 0) { "mock 设备启动后仍未拿到实际端口（port=0 的系统分配失败）" }
    }

    override fun close() {
        runCatching { sshd.stop(true) }
        timer.shutdownNow()
    }

    // ------------------------------------------------------------- 会话侧接口

    internal fun newSession(): MockDeviceProtocol =
        MockDeviceProtocol(config, sessionCounter.incrementAndGet(), rollbackScheduler)

    internal fun recordRpc(xml: String) {
        rpcLog += xml
    }

    internal fun recordHello(xml: String) {
        helloLog += xml
    }

    companion object {
        /** 监听地址：只绑回环，mock 绝不能被外部网络访问到。 */
        const val HOST: String = "127.0.0.1"
    }
}

/** `netconf` subsystem 工厂（SSH 子系统名必须是 `netconf`）。 */
internal class NetconfSubsystemFactory(
    private val device: MinaMockDevice,
) : SubsystemFactory {
    override fun getName(): String = SUBSYSTEM_NAME

    override fun createSubsystem(channel: ChannelSession): Command = NetconfSubsystem(device, channel)

    companion object {
        const val SUBSYSTEM_NAME: String = "netconf"
    }
}

/**
 * 一条 `netconf` 子系统通道的服务端实现。
 *
 * MINA 会在调用 [start] 之前先注入三个流（[setInputStream]/[setOutputStream]），
 * 并在通道关闭时调用 [destroy]；报文处理跑在自己的守护线程上，
 * 避免阻塞 MINA 的 IO 线程。
 */
internal class NetconfSubsystem(
    private val device: MinaMockDevice,
    private val channel: ChannelSession,
) : Command {
    private var input: InputStream? = null
    private var output: OutputStream? = null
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
        // NETCONF over SSH 不使用 stderr：协议与诊断信息都走 rpc-reply。
    }

    override fun setExitCallback(callback: ExitCallback?) {
        exitCallback = callback
    }

    override fun start(
        channel: ChannelSession,
        env: Environment,
    ) {
        running = true
        val protocol = device.newSession()
        worker =
            Thread({ serve(protocol) }, "mock-device-netconf").apply {
                isDaemon = true
                start()
            }
    }

    override fun destroy(channel: ChannelSession) {
        running = false
        worker?.interrupt()
    }

    private fun serve(protocol: MockDeviceProtocol) {
        val inS = input ?: return
        val outS = output ?: return
        val eom = EomDecoder()
        val chunkedDecoder = ChunkedDecoder()
        var chunked = false
        var helloSeen = false
        val buf = ByteArray(16 * 1024)
        try {
            // RFC 6242 §3.1：hello 由服务端在子系统建立时**主动**发出（双方可能同时发）。
            // 客户端若"先等设备 hello 再发自己的"，这个顺序是唯一能工作的顺序。
            write(outS, protocol.hello(), chunked = false)

            while (running) {
                val n =
                    try {
                        inS.read(buf)
                    } catch (e: IOException) {
                        break
                    }
                if (n < 0) break
                if (n == 0) continue

                val messages = if (chunked) chunkedDecoder.feed(buf, 0, n) else eom.feed(buf, 0, n)
                for (message in messages) {
                    val text = String(message, StandardCharsets.UTF_8)
                    if (!helloSeen) {
                        helloSeen = true
                        device.recordHello(text)
                        val result = protocol.onClientHello(text)
                        chunked = result.chunkedFraming
                        if (chunked) {
                            // hello 之前的解码器里可能还压着后续分块报文的字节（客户端连发），
                            // 必须原样交棒，否则那些字节会被静默丢掉。
                            val leftover = eom.drainPending()
                            if (leftover.isNotEmpty()) {
                                for (late in chunkedDecoder.feed(leftover)) {
                                    if (!deliver(protocol, String(late, StandardCharsets.UTF_8), outS, chunked)) return
                                }
                            }
                        }
                        continue
                    }
                    if (!deliver(protocol, text, outS, chunked)) return
                }
            }
        } catch (e: FramingException) {
            // RFC 6242 §4.2：framing 解码失败 -> 关闭通道（不得跳过坏块继续）。
        } catch (e: IOException) {
            // 对端断开：正常路径之一，不需要报错。
        } catch (e: IllegalArgumentException) {
            // hello 不合法（onClientHello 抛出）：RFC 6242 §3.1 要求终止会话。
        } finally {
            running = false
            // 会话收尾：pending confirmed-commit 立即回滚（等价于真机的超时回滚）。
            runCatching { protocol.onChannelClosed() }
            runCatching { channel.close(false) }
            runCatching { exitCallback?.onExit(0, null, false) }
        }
    }

    /** @return false = 本次已决定关闭会话（close-session），调用方应立刻退出读循环。 */
    private fun deliver(
        protocol: MockDeviceProtocol,
        rpcXml: String,
        outS: OutputStream,
        chunked: Boolean,
    ): Boolean {
        // ⚠️ 先记账再处理：即便后续处理抛异常，"客户端发了什么"也必须留下证据。
        device.recordRpc(rpcXml.trim())
        val outcome = protocol.handleRpc(rpcXml)
        write(outS, outcome.reply, chunked)
        return !outcome.closeChannel
    }

    private fun write(
        outS: OutputStream,
        reply: String,
        chunked: Boolean,
    ) {
        val bytes = reply.toByteArray(StandardCharsets.UTF_8)
        if (chunked) {
            ChunkedFraming.write(bytes, outS)
        } else {
            EomFraming.write(bytes, outS)
        }
    }
}
