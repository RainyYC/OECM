/*
 * OECM — southbound / transport / netconf
 * NETCONF over SSH 传输实现（§8）
 *
 * §8 指定的技术栈：Apache MINA SSHD + RFC6242 chunked framing + hello/message-id。
 * 协议面窄：hello/capabilities 交换、subtree get、edit-config、candidate + confirmed-commit。
 *
 * 分工（本文件是**装配与策略**层，协议细节在别处）：
 *   Rfc6242Framing.kt   分块 framing 编解码（纯函数 + 状态机）
 *   MessageFraming.kt   两种 framing 的协商（1.1 分块 / 1.0 `]]>]]>`）
 *   NetconfMessages.kt  message-id 注入、hello 解析、回复判定、RPC 模板
 *   NetconfChannel.kt   "两条字节流"的来源（MINA subsystem / 测试假工厂）
 *   本文件             会话生命周期、串行化、重连策略、对外 Reply
 *
 * ⚠️⚠️ 【本文件的三条硬约束，都来自实测，不是推测】
 *
 * 1. **成功 `<get>` 回复没有 `<ok/>`**（§1.4）
 *    `<ok/>` 是 edit-config/commit 这类操作回复的形态。判成功只看"有没有 rpc-error"
 *    （[NetconfMessages.requireSuccess]），**不找 `<ok/>`**——否则每次全量 get 都被判失败，
 *    而失败信息看起来像"设备不支持该操作"，排查方向完全错。
 *
 * 2. **写路径绝不自动重放**
 *    重连是必须的（§9.6：空闲重连），但"重连后把刚才那条 RPC 再发一次"对写操作是
 *    **危险**的：设备可能已经执行了（回包丢了），重放会变成执行两次。
 *    故本类的规则是：
 *      - 建连失败 → 允许重试（建连不改设备状态）；
 *      - RPC 已经发出后传输层故障 → **只对只读操作**（get / get-config）重试一次；
 *        写操作（edit-config / commit / lock …）直接抛给上层，由上层按"结果未知"处置。
 *    §4.6 说 confirmed-commit 是兜底安全网（超时自动回滚）——**不能**因为有了它，
 *    就认为重放写操作是安全的：commit 被重放两次会把超时窗口重置，反而让回滚失效。
 *
 * 3. **写路径走 candidate + confirmed-commit，报文必须是【空】`<confirmed/>`**（§4.6）
 *    本层不组装业务报文，但把这条形态约束固化在 [NetconfRpcTemplates.commitConfirmed]，
 *    并用 `receivedRpcs` 断言客户端真的发的是空元素（见联调测试）。
 *
 * ⚠️ 【不用它做逐口 RPC】（§4.8 实测：284 口逐口过滤外推 P95 640s / 10.7 分钟）
 *    检查路径只允许**一次全量 get**，客户端侧过滤。本层不强制（那属于检查引擎的编排），
 *    但 [NetconfRpcTemplates.get] 默认就是一次全量，且没有"按口循环"的 API。
 *
 * ### 给 app / 上层的最小用法
 *
 * ```kotlin
 * // 1) 构造（凭据来自环境变量/凭据库，不落配置文件）
 * val transport = NetconfSshTransport(
 *     NetconfConnectConfig(
 *         host = "10.0.0.1",
 *         port = NetconfConnectConfig.DEFAULT_PORT,   // 830（不是 SSH 的 22）
 *         username = "netconf-ro",                    // §9.2：最小权限账号
 *         password = System.getenv("NETCONF_PASSWORD")!!,
 *     ),
 * )
 * try {
 *     // 2) 一次全量 get（§4.8：禁止逐口）
 *     val reply = transport.rpc(Rpc(NetconfRpcTemplates.get(), label = "get-all"))
 *     // 3) §9.1 的审计 who = 发起方 + 会话 id + RPC message-id
 *     val who = "session=${transport.deviceSessionId} rpc=${transport.lastRpcMessageId}"
 *     // 4) 交给解析器：parser.parse(reply.xml)
 * } finally {
 *     transport.close()          // 幂等；不关会留下 SSH 线程
 * }
 * ```
 *
 * 写路径（§4.6：candidate + confirmed-commit，报文必须**空** `<confirmed/>`）：
 * ```kotlin
 * transport.rpc(Rpc(NetconfRpcTemplates.editConfigCandidate("<links/>")))
 * transport.rpc(Rpc(NetconfRpcTemplates.commitConfirmed(120)))   // 120s 内不确认即自动回滚
 * // … 校验通过后确认；校验失败则等超时回滚
 * transport.rpc(Rpc(NetconfRpcTemplates.commitConfirming()))
 * ```
 *
 * ⚠️ 写路径的失败语义：传输层**不会**自动重放写 RPC（见文件头的约束 2），
 *    抛出 [NetconfTimeoutException] / [NetconfTransportException] 表示**结果未知**，
 *    由上层按 §4.6 的 confirmed-commit 兜底处置（超时会回滚：宁可少改，不要多改）。
 *
 * @param config 连接参数（含凭据，核心内部类型，见 [NetconfConnectConfig] 的说明）
 */
package com.oecm.southbound.transport.netconf

import com.oecm.southbound.transport.NetconfTransport
import com.oecm.southbound.transport.Reply
import com.oecm.southbound.transport.Rpc
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class NetconfSshTransport internal constructor(
    private val config: NetconfConnectConfig,
    private val channelFactory: NetconfChannelFactory,
) : NetconfTransport {
    /** 生产装配入口：用 MINA SSHD 建连。 */
    constructor(config: NetconfConnectConfig) : this(config, SshNetconfChannelFactory(config))

    override val protocol: String get() = PROTOCOL

    // ========================================================================
    // 会话状态
    // ========================================================================

    private val mutex = Mutex()
    private val closed = AtomicBoolean(false)

    /** 保护 `session` 的"发布 / 关闭"这一对动作（见 close 与 ensureSession 的注释）。 */
    private val sessionLock = Any()
    private val connectCount = AtomicInteger(0)

    @Volatile
    private var session: Session? = null

    private class Session(
        val channel: NetconfChannel,
        val protocol: NetconfSessionProtocol,
    )

    /** 已成功建立连接的次数（诊断与测试：证明"重连真的发生了"）。 */
    val connectionCount: Int get() = connectCount.get()

    /**
     * 最近一次 RPC 的 message-id。
     *
     * ⚠️ §9.1 的审计 who = 发起方 + **会话 id** + **RPC message-id**，后两者在这里：
     *    审计层在写完 RPC 后立刻取 [lastRpcMessageId] 与 [deviceSessionId]。
     *    RPC 由本类的互斥锁串行化，故"刚返回的那次"就是刚取到的值。
     *    另一条取法是从 [Reply.xml] 的 `rpc-reply/@message-id` 解析
     *    （[NetconfMessages.extractMessageId]）——两条路都能拿到，且**必须相等**。
     */
    val lastRpcMessageId: Int? get() = session?.protocol?.lastRpcMessageId

    /** 设备在 hello 里给的会话 id（§9.1 的 who 三要素之一）。null = 尚未建连。 */
    val deviceSessionId: Int? get() = session?.protocol?.deviceHello?.sessionId

    /** 本次会话实际协商到的 framing（诊断：真机是否支持 1.1）。 */
    val framing: NetconfFraming? get() = session?.protocol?.framing

    /** 设备 hello 的完整解析结果（能力清单，供上层判断 candidate/confirmed-commit 是否可用）。 */
    val deviceHello: NetconfHello? get() = session?.protocol?.deviceHello

    // ========================================================================
    // RPC
    // ========================================================================

    /**
     * 发起一次 RPC 并等待回复。
     *
     * 一次会话内**严格串行**：§4.6 实测多会话并发写会触发设备 21001899，
     * 故同一传输实例上的 RPC 用互斥锁排队，不并发使用同一条 subsystem 通道。
     */
    override suspend fun rpc(request: Rpc): Reply =
        withContext(Dispatchers.IO) {
            check(!closed.get()) { "传输已关闭：$PROTOCOL@${config.host}:${config.port}" }
            mutex.withLock {
                // ⚠️⚠️ **拿到锁之后必须再查一次**：上面的检查发生在等锁之前，
                //    而这个协程可能在锁外等了几秒；期间 close() 完全可能已经执行完。
                //    少了这一行，症状是"服务已关闭/设备已删除，却仍有新 SSH 连接出现"——
                //    ensureSession() 会老老实实再建一条（2026-11-02 审计发现）。
                check(!closed.get()) { "传输已关闭（等待锁期间被关闭）：$PROTOCOL@${config.host}:${config.port}" }
                rpcLocked(request)
            }
        }

    private fun rpcLocked(request: Rpc): Reply {
        // ⚠️ 判据是"明确只读的白名单"，不是"看起来不像写"的黑名单：
        //    解析失败或遇到没见过的操作 → 按写处理（不重试）。宁可多失败一次，
        //    也不要把一条会改设备状态的报文重放出去。
        val readOnly = NetconfRpcKind.isReadOnly(request.xml)
        var retriesLeft = if (readOnly) MAX_READ_RETRIES else 0
        var connectAttempts = 0

        while (true) {
            val s =
                try {
                    ensureSession()
                } catch (e: NetconfConnectException) {
                    // 建连不改设备状态 → 可以重试。
                    if (connectAttempts++ < MAX_CONNECT_RETRIES) continue else throw e
                }

            try {
                // ★ 原始报文的打点在**协议层**（`NetconfSessionProtocol.rpc`）：
                //   只有那里同时知道**注入后的** message-id 与真正写出去的报文，
                //   日志里的 msg-id 才能和设备侧日志对得上。
                //   ⚠️ 重试循环在本层 ⇒ 每轮 `protocol.rpc(...)` 就是一次物理发送，
                //      各自会打一对 OUT/IN。
                val r = s.protocol.rpc(request.xml, config.idleTimeoutMillis)
                return Reply(xml = r.xml, elapsedMillis = r.elapsedMillis)
            } catch (e: NetconfRpcErrorException) {
                // 设备明确拒绝：不是"对话失败"，重试只会再被拒一次。
                throw e
            } catch (e: NetconfProtocolException) {
                // 报文/协议层面的错（message-id 不回显、framing 坏）→ 重试也不会变好，
                // 而且可能说明对端不是我们以为的设备。
                throw e
            } catch (e: NetconfTransportException) {
                dropSession(s)
                if (retriesLeft-- <= 0) throw e
                // 只读操作重试一次（重新建连后重发）。
            } catch (e: NetconfTimeoutException) {
                // 超时 = **结果未知**。连接状态不可信（可能半死），故丢弃重建；
                // 但绝不重发——即便只读，重复请求也会给设备加不必要的负载，
                // 而写操作更是可能已生效。由上层决定是否重试。
                dropSession(s)
                throw e
            }
        }
    }

    // ========================================================================
    // 会话建立 / 丢弃
    // ========================================================================

    private fun ensureSession(): Session {
        // ★ 最后一道闸：任何调用路径想建会话，都得先过这个检查。
        check(!closed.get()) { "传输已关闭，拒绝建立新会话：$PROTOCOL@${config.host}:${config.port}" }
        session?.let { return it }
        val channel = channelFactory.open()
        // peer 只用于报文日志（`host:port`）：southbound 眼里的"是谁"。
        val protocol = NetconfSessionProtocol(channel.input, channel.output, peer = "${config.host}:${config.port}")
        try {
            protocol.open(config.connectTimeoutMillis)
        } catch (t: Throwable) {
            runCatching { protocol.close() }
            runCatching { channel.close() }
            // hello 阶段的问题多半是"对端不是 NETCONF"→ 归为建连失败更利于上层分流。
            throw NetconfConnectException(
                "NETCONF hello 交换失败（${config.host}:${config.port}）：${t.message}",
                t,
            )
        }
        val s = Session(channel, protocol)
        // ⚠️⚠️ 建连期间（可能好几秒）close() 完全可能已经跑过：
        //    它看到 `session == null` 就返回了，什么也没关。
        //    若这里不加检查直接把新会话发布出去，就会出现"**已关闭的传输上留了一条活的 SSH 连接**"，
        //    没人再关它（close 已经返回），进程退出/设备删除后它仍在。
        //    故发布前后都要看 closed：命中就把刚建的连接就地关掉并抛关闭异常。
        if (closed.get()) {
            runCatching { s.protocol.close() }
            runCatching { s.channel.close() }
            throw IllegalStateException(
                "传输在建立会话期间被关闭：$PROTOCOL@${config.host}:${config.port}（已丢弃刚建的连接）",
            )
        }
        synchronized(sessionLock) {
            if (closed.get()) {
                runCatching { s.protocol.close() }
                runCatching { s.channel.close() }
                throw IllegalStateException(
                    "传输在建立会话期间被关闭：$PROTOCOL@${config.host}:${config.port}（已丢弃刚建的连接）",
                )
            }
            session = s
        }
        connectCount.incrementAndGet()
        return s
    }

    private fun dropSession(s: Session) {
        // 只丢弃"就是它"的那条会话：避免把别的协程刚建好的会话误关。
        if (session !== s) return
        session = null
        runCatching { s.protocol.close() }
        runCatching { s.channel.close() }
    }

    /** 关闭传输：幂等。 */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // ⚠️ 与 ensureSession 的"发布"互斥：否则 close 读到 session==null 提前返回，
        //    而建连方随后把新会话发布出来 —— 关闭之后仍有一条活连接（见 ensureSession 的注释）。
        synchronized(sessionLock) { session }?.let { s ->
            session = null
            runCatching { s.protocol.close() }
            runCatching { s.channel.close() }
        }
    }

    companion object {
        const val PROTOCOL = "netconf-ssh"

        /** 建连失败的重试次数（建连无副作用，重试是安全的）。 */
        internal const val MAX_CONNECT_RETRIES: Int = 1

        /** 传输层故障后，**只读** RPC 允许的重试次数。写操作恒为 0（见文件头）。 */
        internal const val MAX_READ_RETRIES: Int = 1
    }
}

/**
 * 一条 RPC 是只读还是写。
 *
 * ⚠️ 【为什么用"只读白名单"而不是"写黑名单"】
 *    黑名单的失败方向是**危险**的：出现一个没列进来的新操作（设备厂商扩展、
 *    未来新增的 RFC）就会被当成只读，于是在传输层故障后被重放。
 *    白名单的失败方向是**保守**的：未知操作按写处理，不重放。
 *    §4.6 的写路径要"预演/回滚/确认"配合，重放会破坏它的语义。
 */
internal object NetconfRpcKind {
    /** 明确只读、可安全重试的操作。 */
    private val READ_ONLY_OPERATIONS = setOf("get", "get-config")

    fun isReadOnly(rpcXml: String): Boolean = NetconfMessages.operationName(rpcXml) in READ_ONLY_OPERATIONS
}
