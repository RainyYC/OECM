/*
 * NMLite — southbound / transport / netconf
 * SSH 通道抽象：把"拿两条字节流"与"协议行为"分开
 *
 * ⚠️ 【为什么要这一层抽象，而不是直接在传输类里 new SshClient】
 *    协议行为（hello / framing 协商 / message-id / 超时 / 重连）是最容易写错、
 *    也最需要测试的部分。若它与 MINA 的建连过程揉在一起，则本地必须起一个真的
 *    SSH 服务端才能测任何一条断言——包括"重连时 message-id 是否连续"这种纯逻辑。
 *    拆开后：
 *      - 协议行为用**内存管道**测（不需要 socket、不需要 SSH）；
 *      - 重连/降级用**假工厂**测（切换"坏通道 → 好通道"即可）；
 *      - MINA 那一层留给 mock-device 的联调测试（真实 SSH 握手 + subsystem）。
 *
 * ⚠️ 【netconf 走 subsystem，不是 shell/exec】（RFC6242 §3）
 *    用 exec 敲一个 netconf 命令是常见错误：真机不会注册那样的命令，
 *    症状是"认证成功但通道打开失败"。
 */
package com.nmlite.southbound.transport.netconf

import org.apache.sshd.client.SshClient
import org.apache.sshd.client.channel.ChannelSubsystem
import org.apache.sshd.client.channel.ClientChannel
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/** 一条已打开的 NETCONF 通道：给出两条字节流。 */
internal interface NetconfChannel : AutoCloseable {
    val input: InputStream
    val output: OutputStream
}

/** 打开一条 NETCONF 通道。测试可注入假实现。 */
internal fun interface NetconfChannelFactory {
    /** 阻塞直到通道可用；失败抛 [NetconfConnectException]。 */
    fun open(): NetconfChannel
}

/**
 * MINA SSHD 实现：SSH 建连 → 口令认证 → 打开 `netconf` subsystem 通道。
 *
 * ⚠️⚠️ 【对端身份校验：默认 fail-closed】
 *    主机密钥由 [HostKeyPolicy] 决定怎么校验（默认 `KnownHosts(~/.ssh/known_hosts)`，
 *    即**默认会校验**）。这条防线是必须的：§9.2（最小权限账号）限制的是认证后能做什么、
 *    §9.7（纳管白名单）限制的是连哪些地址，**都拦不住中间人**——
 *    而中间人拿到的是我们主动递过去的口令。
 *
 *    ⚠️ 校验失败时抛 [NetconfHostKeyException]（而不是笼统的"连接失败"）：
 *       它的正确处置是**停下核对**，与"超时重试""口令错了"完全不同。
 *
 * ⚠️ 每次 [open] 都新建一个 [SshClient]（也就是一个新的后台线程组）。
 *    不用共享单例的理由：共享客户端在 stop() 时会连带杀掉别人的会话，
 *    而"哪条会话该活"这件事的真相在本类之外（会话仲裁层）。
 */
internal class SshNetconfChannelFactory(
    private val config: NetconfConnectConfig,
    /** 告警出口：逃生口（[HostKeyPolicy.InsecureAcceptAnyHostKey]）启用时必须告警。测试可注入断言。 */
    private val warn: (String) -> Unit = HostKeyVerifiers.defaultWarn,
) : NetconfChannelFactory {

    override fun open(): NetconfChannel {
        val client = SshClient.setUpDefaultClient()
        // 按配置的策略校验对端公钥；拒绝的现场留在 verifier 里，由下面的 catch 转成专门异常。
        val hostKeyVerifier = HostKeyVerifiers.create(config.hostKeyPolicy, config.host, config.port, warn)
        client.serverKeyVerifier = hostKeyVerifier
        try {
            client.start()
        } catch (t: Throwable) {
            runCatching { client.stop() }
            throw NetconfConnectException("启动 SSH 客户端失败：${t.message}", t)
        }

        try {
            val session = client.connect(config.username, config.host, config.port)
                .verify(config.connectTimeoutMillis)
                .session
                ?: throw NetconfConnectException(
                    "SSH 建连未返回会话（${config.host}:${config.port}，${config.connectTimeoutMillis}ms 内）",
                )
            session.addPasswordIdentity(config.password)
            session.auth().verify(config.connectTimeoutMillis)

            val channel: ChannelSubsystem = session.createSubsystemChannel("netconf")
            channel.open().verify(config.connectTimeoutMillis)

            return SshNetconfChannel(client, session, channel)
        } catch (t: Throwable) {
            runCatching { client.stop() }
            // ⚠️ 先看是不是主机密钥被拒：MINA 把所有握手失败都包成笼统异常，
            //    不看现场就会把"身份可疑"误报成"连不上"，让人去重试一个可能是劫持者的对端。
            hostKeyVerifier.rejection()?.let { r ->
                throw NetconfHostKeyException(
                    host = r.host,
                    port = r.port,
                    fingerprint = r.fingerprint,
                    reason = r.reason,
                    knownHostsLine = r.knownHostsLine,
                    trustStore = r.trustStore,
                    policyDescription = r.policyDescription,
                    cause = t,
                )
            }
            // ⚠️ 凭据经 config.toString() 已被遮蔽（见 NetconfConnectConfig），
            //    此处也不得把 password 拼进任何消息。
            throw NetconfConnectException(
                "连接 NETCONF 设备失败（${config.host}:${config.port}，" +
                    "账号=${config.username}，subsystem=netconf）：${t.javaClass.simpleName}: ${t.message}",
                t,
            )
        }
    }
}

/** [SshNetconfChannelFactory] 打开的通道；close 时按 通道→会话→客户端 顺序收尾。 */
internal class SshNetconfChannel(
    private val client: SshClient,
    private val session: org.apache.sshd.client.session.ClientSession,
    private val channel: ClientChannel,
) : NetconfChannel {

    private val closed = AtomicBoolean(false)

    /**
     * ⚠️ invertedOut/invertedIn 是 MINA 的命名（inverted = 从"本端"视角的反向）：
     *    `invertedOut` = 从对端读到的数据；`invertedIn` = 写给对端的数据。
     *    写反了的症状是"发出去的报文被当成收到的"——本地测不出来，联调才炸。
     */
    override val input: InputStream get() = channel.invertedOut
    override val output: OutputStream get() = channel.invertedIn

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { channel.close(false) }
        runCatching { session.close(false) }
        runCatching { client.stop() }
    }
}
