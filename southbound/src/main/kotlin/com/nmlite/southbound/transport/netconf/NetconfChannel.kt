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
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier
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
 * ⚠️⚠️ 【已知缺口：不校验主机密钥】
 *    这里用 [AcceptAllServerKeyVerifier]，即**不校验**设备公钥 → 理论上可被中间人。
 *    之所以这样定，是因为冻结的 [NetconfConnectConfig] 里**没有**known_hosts/指纹字段，
 *    本层无从校验；而"先连上"是 P3 打通真实路径的前提。
 *    真正要闭掉它，需要给 config 加一个"期望指纹/known_hosts 路径"（**改冻结签名，
 *    需 lead 批准**）。在此之前，防线只有 §9.2（最小权限账号）与 §9.7（纳管白名单）——
 *    这两条都拦不住中间人，故本缺口**必须**在集成时上报，不能当成已解决。
 *
 * ⚠️ 每次 [open] 都新建一个 [SshClient]（也就是一个新的后台线程组）。
 *    不用共享单例的理由：共享客户端在 stop() 时会连带杀掉别人的会话，
 *    而"哪条会话该活"这件事的真相在本类之外（会话仲裁层）。
 */
internal class SshNetconfChannelFactory(
    private val config: NetconfConnectConfig,
) : NetconfChannelFactory {

    override fun open(): NetconfChannel {
        val client = SshClient.setUpDefaultClient()
        client.serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE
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
