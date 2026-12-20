/*
 * OECM — southbound / transport / netconf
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
package com.oecm.southbound.transport.netconf

import org.apache.sshd.client.SshClient
import org.apache.sshd.client.channel.ChannelSubsystem
import org.apache.sshd.client.channel.ClientChannel
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.common.SshException
import org.apache.sshd.common.keyprovider.KeyIdentityProvider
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
        val (client, hostKeyVerifier) = SshHandshake.startClient(config.host, config.port, config.hostKeyPolicy, warn)
        try {
            // ★ 这一步**只**完成密钥交换与对端身份校验（KEX 在认证之前 —— 协议本来就是这个顺序）。
            val session =
                SshHandshake.handshake(
                    client = client,
                    verifier = hostKeyVerifier,
                    host = config.host,
                    port = config.port,
                    timeoutMillis = config.connectTimeoutMillis,
                    userPlaceholder = config.username,
                )
            // ↓↓↓ 到这里为止，对端身份已经校验过；下面才是"把凭据交出去"。
            SshHandshake.authenticatePassword(
                session,
                config.password,
                config.host,
                config.port,
                config.connectTimeoutMillis,
            )

            val channel: ChannelSubsystem = session.createSubsystemChannel("netconf")
            channel.open().verify(config.connectTimeoutMillis)

            return SshNetconfChannel(client, session, channel)
        } catch (t: Throwable) {
            runCatching { client.stop() }
            // ⚠️ 先看是不是主机密钥被拒：MINA 把所有握手失败都包成笼统异常，
            //    不看现场就会把"身份可疑"误报成"连不上"，让人去重试一个可能是劫持者的对端。
            SshHandshake.translateOrRethrow(t, hostKeyVerifier, config.host, config.port)
        }
    }
}

/**
 * **唯一的** SSH 建连 + 对端身份校验实现。
 *
 * ⚠️⚠️ 【为什么要把这两步抽出来（而不是让取指纹入口自己再写一遍）】
 *    `HostKeyVerifiers.create(...)` 的安装位置、`serverKeyVerifier` 的接法、
 *    以及"MINA 把手握失败包成笼统异常 ⇒ 必须回头查 [HostKeyVerifier.rejection] 才知道
 *    是不是身份可疑"这条**翻译规则**，一旦出现第二份拷贝，两份就会各自漂移：
 *    最典型的分叉是"某一份忘了把拒绝翻译成 [NetconfHostKeyException]" ——
 *    于是身份可疑又被报成"连接失败"，而这正是本层存在的全部理由。
 *
 *    ⇒ 生命周期的建连部分（起客户端 + 装校验器 + 做 KEX + 翻译失败）**只有这一处**；
 *      `open()` 与 [HostKeyProbe] 都调它，区别只在"校验之后要不要交出凭据"。
 */
internal object SshHandshake {
    /**
     * 起一个 SSH 客户端并装上**同一个** [HostKeyVerifier]。
     *
     * @return (client, verifier)：调用方负责在结束时 `client.stop()`。
     */
    fun startClient(
        host: String,
        port: Int,
        policy: HostKeyPolicy,
        warn: (String) -> Unit = HostKeyVerifiers.defaultWarn,
    ): Pair<SshClient, HostKeyVerifier> {
        val client = SshClient.setUpDefaultClient()
        // ★★ 【只允许"配置里那份口令"这一种身份】
        //    `SshClient.setUpDefaultClient()` 在 `start()`（checkConfig）时发现
        //    `keyIdentityProvider == null` 就自动装 `DefaultClientIdentitiesWatcher` ——
        //    它读 `~/.ssh/id_*` 与 ssh-agent。而 MINA 的默认认证顺序是
        //    `[publickey, keyboard-interactive, password]`，**publickey 排在口令前面**。
        //
        //    后果有两个，都是"静默"的：
        //      ① **凭据验证会说谎**：口令打错了，但只要**运行 OECM 的这个账号**的私钥
        //         被设备接受，认证就成功了 ⇒ 界面报"凭据可用"，而实际能用的根本不是它；
        //      ② **绕过最小权限账号**（§9.2）：审计里记的是配置的用户名，
        //         线上真正被认证的却是运维的个人密钥 —— 两者对不上，且没人看得出来。
        //
        //    ⇒ 显式置空（空 ⇒ 检查条件不成立 ⇒ 不装那个 watcher）。
        //    这不是"关掉一个功能"：`NetconfConnectConfig` 里**本来就只有** username/password，
        //    公钥认证从来不是一条被设计过的路径，它只是默认值带来的副作用。
        client.keyIdentityProvider = KeyIdentityProvider.EMPTY_KEYS_PROVIDER
        // 按配置的策略校验对端公钥；拒绝的现场留在 verifier 里，由调用方转成专门异常。
        val hostKeyVerifier = HostKeyVerifiers.create(policy, host, port, warn)
        client.serverKeyVerifier = hostKeyVerifier
        try {
            client.start()
        } catch (t: Throwable) {
            runCatching { client.stop() }
            throw NetconfConnectException("启动 SSH 客户端失败：${t.message}", t)
        }
        return client to hostKeyVerifier
    }

    /**
     * 完成**密钥交换**（含对端主机密钥校验）。**不认证**。
     *
     * ⚠️ [userPlaceholder] 只是 MINA 会话对象的 user 字段：**不调用 `auth()` 就不会发出
     *    任何 userauth 报文**（SSH 的用户名是在 userauth 请求里传的，不在 KEX 报文里）。
     *    "零次认证"由用例在**线缆层**断言（见 `HostKeyProbeTest` 的代理），不靠这句话。
     */
    fun handshake(
        client: SshClient,
        verifier: HostKeyVerifier,
        host: String,
        port: Int,
        timeoutMillis: Long,
        userPlaceholder: String,
    ): ClientSession {
        try {
            val session =
                client
                    .connect(userPlaceholder, host, port)
                    .verify(timeoutMillis)
                    .session
                    ?: throw NetconfConnectException(
                        "SSH 建连未返回会话（$host:$port，${timeoutMillis}ms 内）",
                    )
            // ⚠️ 必须显式等"密钥交换这一步有了结论"：MINA 的 `connect(...).verify()` 只保证
            //    **会话对象**建立，主机密钥校验回调可能在其**之后**才被调用 —— 踩过一次：
            //    取指纹入口在这一步就返回，于是"KEX 已完成"却拿不到指纹。
            //
            // ★★ 但**不能**等 `WAIT_AUTH`（t77 修的就是这里）：主机密钥被拒时 MINA **不会**
            //    把会话推进到 `WAIT_AUTH`（KEX 就中止了）⇒ 等待会一直吃满自己的超时。
            //    实测：拒绝路径的等待 = 恰好 30000ms，而"校验已判定"在 ~1ms 就落定了。
            //    ⇒ 等**校验器里那个门闩**（构造式唤醒），不是等状态机。
            //    ⚠️ [timeoutMillis] 一个数字都没改：它仍是环境容忍度，改的是"等什么"。
            val decided = verifier.awaitDecision(timeoutMillis)
            if (!decided) {
                throw NetconfConnectException(
                    // ⚠️ 不要在这里用 Markdown 记号（`**` 之类）：main 源里的记号有专门的
                    //    跨模块扫描（app 的 MarkerWhitelistScanTest），且它的白名单只认
                    //    "判据定义 / 正则" 两类可再推导的用途 —— 诊断文本不是其中之一。
                    "SSH 密钥交换未在 ${timeoutMillis}ms 内完成（$host:$port）——" +
                        "此时「对端身份未知」，故不继续（可能是超时，也可能是握手中断）",
                )
            }
            return session
        } catch (t: Throwable) {
            // 建连失败：客户端由调用方收尾；这里只负责把"被拒"翻译出来。
            translateOrRethrow(t, verifier, host, port)
        }
    }

    /**
     * 口令认证（唯一实现点：建连成功、主机密钥已核对之后才调用）。
     *
     * ⚠️ 认证失败必须在这里就分类成 [NetconfAuthException]（再往外一层就会被
     *    [translateOrRethrow] 裹成"连不上"，界面动作完全不同）。
     *    NETCONF 与只读 CLI shell 共用这一条认证路径，避免第二份实现分叉。
     */
    fun authenticatePassword(
        session: ClientSession,
        password: String,
        host: String,
        port: Int,
        timeoutMillis: Long,
    ) {
        session.addPasswordIdentity(password)
        try {
            session.auth().verify(timeoutMillis)
        } catch (t: Throwable) {
            throw asAuthFailure(t, host, port) ?: t
        }
    }

    /**
     * 把失败翻译成**专门**的异常：
     * 认证被拒 ⇒ [NetconfAuthException]（已在 [asAuthFailure] 里分好类，原样上抛）；
     * 主机密钥被拒 ⇒ [NetconfHostKeyException]；其余 ⇒ [NetconfConnectException]。
     *
     * ⚠️ 返回值是 `Nothing`：调用点写 `translateOrRethrow(...)` 就等于"这里一定会抛出"，
     *    不会有人误以为"它可能正常返回"而继续往下走。
     */
    fun translateOrRethrow(
        t: Throwable,
        verifier: HostKeyVerifier,
        host: String,
        port: Int,
    ): Nothing {
        // ★ 认证失败**已经**在认证那一步分好类了 —— 原样上抛，不要在这里重新裹成
        //   "连不上"：那会把一个必然可修的问题（口令打错了）说成环境问题（网络不通），
        //   于是用户去查防火墙，而真相只是少打了一个字符。
        if (t is NetconfAuthException) throw t
        verifier.rejection()?.let { r ->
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
        // ⚠️ 凭据经 config.toString() 已被遮蔽；此处也不得把 password 拼进任何消息。
        throw NetconfConnectException(
            "连接 NETCONF 设备失败（$host:$port）：${t.javaClass.simpleName}: ${t.message}",
            t,
        )
    }

    /**
     * `SSH_MSG_DISCONNECT` 的码 14：`NO_MORE_AUTH_METHODS_AVAILABLE`。
     *
     * ★ 为什么是这个码而不是"异常类名里有没有 Auth"：MINA **没有**专门的认证异常类型
     *   （sshd-common 2.20 里只有笼统的 [SshException]）。它把"所有客户端认证方式都被对端拒了"
     *   表达为 `new SshException(14, "No more authentication methods available")`
     *   （见 `ClientUserAuthService.tryNext` 的字节码）。⇒ 断这个**断开码**是**结构化**判据，
     *   断字符串才是"靠解析 message 猜"，而后者是 [NetconfErrors] 开头点名批评的做法。
     */
    private const val NO_MORE_AUTH_METHODS: Int = 14

    /** `cause` 链的深度上限：防病态链条把这里变成死循环。 */
    private const val MAX_CAUSE_DEPTH: Int = 8

    /**
     * 认证失败 ⇒ [NetconfAuthException]；不是认证失败 ⇒ `null`（调用方原样重抛，交给 [translateOrRethrow]）。
     *
     * ⚠️ 走 `cause` 链：MINA 的 future 有时把原异常再包一层。
     */
    fun asAuthFailure(
        t: Throwable,
        host: String,
        port: Int,
    ): NetconfAuthException? {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < MAX_CAUSE_DEPTH) {
            if (cur is SshException && cur.disconnectCode == NO_MORE_AUTH_METHODS) {
                return NetconfAuthException(
                    // ⚠️ 面向运维的文本里不许出现 Markdown 记号（见 handshake 里的同类提醒）：
                    //    强调用「」，不用星号。
                    "设备 $host:$port 拒绝了这个用户名/口令（对端主机密钥「已」核对通过，故这条路径不涉及" +
                        "中间人；请确认账号存在、口令正确、且该账号允许口令登录）。",
                    t,
                )
            }
            cur = cur.cause
            depth++
        }
        return null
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
