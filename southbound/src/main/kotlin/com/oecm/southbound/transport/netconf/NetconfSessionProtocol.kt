/*
 * OECM — southbound / transport / netconf
 * NETCONF 会话协议层：hello 交换、framing 协商、message-id、回复等待
 *
 * 本层**只依赖两条字节流**（`InputStream` / `OutputStream`），不知道字节从哪来。
 * 这样拆分是刻意的：
 *   - SSH 那一层（MINA 的 subsystem 通道）只负责"给出两条流"；
 *   - 协议行为（hello / 分块协商 / message-id / 超时 / 回复判定）可以用**内存管道**
 *     完整测掉，不需要 socket、不需要 mock 服务端；
 *   - mock-device 的联调测试则专门验证"最后一公里"：MINA 通道 + 真实 SSH 握手。
 *
 * ⚠️⚠️ 【hello 用 `]]>]]>`，分块从 hello 之后才开始】
 *    RFC6242 §3.3：hello 交换阶段双方都还不知道对方支不支持分块，故 hello 必须用
 *    EOM 收尾。实测对齐的 mock-device 也是这么做的（"hello 阶段用 ]]>]]>"）。
 *    若把 hello 也分块发出，对端会把它当非法报文——症状是"连上就卡住"。
 *
 * ⚠️⚠️ 【客户端 hello 必须通告 base:1.1】
 *    分块 framing 是 1.1 的能力。只通告 1.0 时，对端（以及 mock）会**一直用 `]]>]]>`**，
 *    于是分块编解码**一行都不会被执行**——测试全绿，而分块路径从未运行过。
 *    这正是本项目反复踩到的"测试通过 ≠ 被测代码被执行过"。故：
 *      - [CLIENT_CAPABILITIES] 必含 `base:1.1`（有断言钉住，见 NetconfProtocolTest）；
 *      - [framing] 把**实际协商结果**暴露出来，测试可以断言"真的走了分块"。
 *
 * ⚠️ 【读线程 + 有界队列，而不是"发了就读"】
 *    阻塞读无法被协程取消（取消不会中断 `read`），直接在 `rpc` 里读会把超时变成
 *    "永久卡住 + 线程泄漏"。故：一个守护读线程持续读字节、喂解码器、把完整报文
 *    投进队列；`rpc` 只在队列上按截止时间等待。设备关会话时读线程退出，
 *    等待方立刻得到明确异常而不是一直等到超时。
 */
package com.oecm.southbound.transport.netconf

import com.oecm.southbound.transport.RpcTrace
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** 一次 RPC 的结果（协议层内部类型；对外的 [com.oecm.plugin.Reply] 见传输层）。 */
internal data class ProtocolReply(
    /** 设备回复的完整 XML。 */
    val xml: String,
    /** 本次 RPC 用的 message-id（§9.1 的审计 who 要用它）。 */
    val messageId: Int,
    /** 我们发出的 RPC 原文（含注入后的 message-id），便于诊断与测试断言。 */
    val sentXml: String,
    val elapsedMillis: Long,
)

internal class NetconfSessionProtocol(
    private val input: InputStream,
    private val output: OutputStream,
    private val clientCapabilities: List<String> = CLIENT_CAPABILITIES,
    private val maxChunkBytes: Int = Rfc6242Framing.DEFAULT_CHUNK_BYTES,
    /**
     * 对端标识（`host:port`）：只用于**报文日志**那一行的 `peer=`（见 `RpcTrace`）。
     *
     * 缺省空串 ⇒ 日志里显示 `peer=`（测试里不影响任何协议行为）。
     */
    private val peer: String = "",
    /**
     * 解码器工厂。默认就是 [NetconfFraming.newDecoder]（行为不变）。
     *
     * 之所以留成参数：测试需要**数一数解码器被 feed 了几次/几字节**来证明
     * "正常路径下交棒不产生任何多余动作"（见 `NetconfProtocolTest` 的计数解码器）。
     */
    private val decoderFactory: (NetconfFraming) -> MessageFramingDecoder = { it.newDecoder() },
) {
    companion object {
        /**
         * 客户端通告的能力。
         *
         * ⚠️ `base:1.1` **必须**在列表里：少了它，对端永远不切分块，
         *    分块编解码就成了永不执行的代码（见文件头）。
         *
         * ⚠️ 刻意**不**通告 `notification` / `interleave`：那等于声明"我处理交错的
         *    通知报文"，而本层只做请求-应答（收到非预期报文会按 message-id 校验拦住）。
         *    通告一个不实现的能力，比少通告一个更危险。
         *
         * ⚠️ 也**不**通告 `writable-running`：§4.6 明令禁止直接写 running，
         *    通告它等于对外声明我们有这条路径。
         */
        val CLIENT_CAPABILITIES: List<String> =
            listOf(
                NetconfFraming.CAP_BASE_10,
                NetconfFraming.CAP_BASE_11,
                NetconfFraming.CAP_BASE_10_CHUNKED,
                "urn:ietf:params:netconf:capability:candidate:1.0",
                "urn:ietf:params:netconf:capability:confirmed-commit:1.1",
                "urn:ietf:params:netconf:capability:rollback-on-error:1.0",
            )

        /** 客户端 hello 报文（无 session-id、无 message-id——hello 不是 RPC）。 */
        fun clientHello(capabilities: List<String> = CLIENT_CAPABILITIES): String =
            """<hello xmlns="$NS_NETCONF_BASE"><capabilities>""" +
                capabilities.joinToString("") { "<capability>$it</capability>" } +
                "</capabilities></hello>"
    }

    /** 实际使用的 framing（协商结果）。null = 尚未完成 hello 协商。 */
    @Volatile
    var framing: NetconfFraming? = null
        private set

    /** 设备在 hello 里给的会话 id。 */
    @Volatile
    var deviceHello: NetconfHello? = null
        private set

    /** 我们所在用的解码器（hello 之后会**换成**协商结果对应的那一个）。 */
    private val decoder = AtomicReference<MessageFramingDecoder>()

    /**
     * 保护 **decoder 这个对象的内部状态**（缓冲区、扫描位置）。
     *
     * ⚠️ 读线程在 `feed/poll`，而 [open] 在协商完成后要**换解码器并交棒**：
     *    交棒要读旧解码器的残留缓冲区，**不能与读线程的 feed/poll 并发**碰同一块内存
     *    （`EomFramingDecoder` 内部是 `ByteArrayOutputStream`，并发访问会读到半截/写坏）。
     *    故两边都进这把锁；锁内**不做阻塞操作**（读的阻塞在 `input.read`，投递在锁外）。
     */
    private val decoderLock = Any()

    private val inbox = LinkedBlockingQueue<ByteArray>(64)

    /** 读线程结束的哨兵。用**引用比较**识别：不能用"空数组"当哨兵——空报文是合法的。 */
    private val eofSentinel = ByteArray(0)
    private val readerFailure = AtomicReference<Throwable?>()
    private val eof = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val nextMessageId = AtomicInteger(1)
    private var reader: Thread? = null

    /** 最近一次发出的 RPC 的 message-id（供上层审计取用）。 */
    @Volatile
    var lastRpcMessageId: Int? = null
        private set

    /**
     * 建立会话：启动读线程 → 发客户端 hello → 收设备 hello → 协商 framing。
     *
     * @param helloTimeoutMillis 等待设备 hello 的上限
     */
    fun open(helloTimeoutMillis: Long = 10_000) {
        check(reader == null) { "会话已开启，不得重复 open" }
        // 先起读线程：设备在 subsystem 建立后可能**立刻**发 hello，此刻我们还没发。
        // （RFC6241 允许任一方先发；不等我们发完再读能避免"设备先发被丢掉"。）
        startReader(decoderFactory(NetconfFraming.EOM))

        writeEom(clientHello(clientCapabilities))

        val helloBytes =
            awaitMessage(
                deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(helloTimeoutMillis),
                what = "设备 hello",
                timeoutMessage =
                    "等待设备 hello 超时（${helloTimeoutMillis}ms）——" +
                        "对端可能不是 NETCONF over SSH，或 subsystem 'netconf' 未注册",
            )
        val helloXml = helloBytes.toString(Charsets.UTF_8)
        val hello = NetconfMessages.parseHello(helloXml)
        deviceHello = hello
        if (hello.sessionId == null) {
            // 不是致命错误（个别实现省略 session-id），但审计的 who 会缺一要素，
            // 故明确报出来，避免"静默地少记一个字段"。
            throw NetconfProtocolException(
                "设备 hello 里没有 session-id（§9.1 的 who 需要它）：${helloXml.take(300)}",
            )
        }

        // ★ 协商：双方都通告 1.1 → 分块；否则退回 `]]>]]>`。
        val negotiated =
            NetconfFraming.negotiate(
                clientAdvertises11 = NetconfFraming.CAP_BASE_11 in clientCapabilities,
                deviceCapabilities = hello.capabilities,
            )
        framing = negotiated

        // ★★ 换解码器时必须**交棒**：把旧（EOM）解码器里"hello 之后剩下"的字节
        //    交给新（分块）解码器，而不是丢掉。
        //
        // 【协议依据 — RFC 6242 §3.3】
        //   hello 报文**必须用 EOM（`]]>]]>`）收尾**——交换 hello 时双方还不知道对方是否支持分块；
        //   而**hello 交换完成之后**双方即改用协商出的 framing（本实现：支持 1.1 则分块）。
        //   ⇒ 对端在 hello **之后**发来的字节**都属于新 framing（分块）**，
        //     故把 EOM 解码器里"hello 之后剩下的字节"喂给分块解码器，**在协议上是对的**。
        //
        // 【为什么不能直接丢（原来的写法：decoder.set(...)）】
        //   读线程可能**一次 read 就把 hello 与紧随其后的字节一起收下**
        //   （对端连发、或管道里已有两段）。那些字节此刻存在 EOM 解码器的缓冲区里；
        //   直接换掉解码器 = **静默丢弃**（本项目一贯拒绝的那一类：宁可明确报错，
        //   也不要把不该丢的东西丢掉）。丢了的表现还很误导：对端"永远不回"，我们等到超时。
        //   ⚠️ 同类的坑在测试替身里已经踩过一次并修好（见 docs/P2-验收清单.md §9.5.2）。
        //
        // ⚠️ 同类（协商结果仍是 EOM，即对端不支持 1.1）就**不换**：
        //    换一个功能相同的解码器只会平白丢掉旧解码器缓冲、制造无谓的状态变化。
        if (negotiated != NetconfFraming.EOM) {
            // 锁内只做解码器状态操作；投递放到锁外——与读线程同一条纪律，
            // 免得"队列满时在锁里等"这种将来很难查的问题。
            val handedOver = ArrayList<ByteArray>(4)
            synchronized(decoderLock) {
                val old = decoder.get()
                val fresh = decoderFactory(negotiated)
                val leftover = old.drainPending()
                if (leftover.isNotEmpty()) {
                    fresh.feed(leftover, 0, leftover.size)
                }
                decoder.set(fresh)
                // ⚠️ 交棒过来的字节里可能**已经**含着一条完整报文（甚至多条），
                //    必须立刻投递，否则要等到"下一次 read"才被取出来——
                //    而对端可能正在等我们的 RPC，不再发任何东西 ⇒ 那条报文等于又丢了。
                while (true) {
                    val msg = fresh.pollMessageBytes() ?: break
                    handedOver.add(msg)
                }
            }
            for (msg in handedOver) inbox.put(msg)
        }
    }

    /**
     * 发一次 RPC 并等回复。
     *
     * 步骤：分配 message-id → 注入报文 → 按协商的 framing 编码 → 写 → 等一条报文 →
     * 校验 message-id 回显 → 判定（有 rpc-error 就抛）。
     */
    fun rpc(
        rpcXml: String,
        timeoutMillis: Long,
    ): ProtocolReply {
        check(!closed.get()) { "会话已关闭" }
        val started = System.nanoTime()
        val messageId = nextMessageId.getAndIncrement()
        lastRpcMessageId = messageId
        val sent = NetconfMessages.injectMessageId(rpcXml, messageId)

        val framed =
            when (val f = framing ?: error("尚未完成 hello 协商")) {
                NetconfFraming.CHUNKED -> Rfc6242Framing.encodeMessage(sent, maxChunkBytes)
                NetconfFraming.EOM -> EomFraming.encode(sent)
            }
        // ★ 原始报文旁路（见 RpcTrace 文件头）：
        //   打点在这里而不是传输层，因为只有本层同时知道**注入后的** message-id 与
        //   真正写出去的报文（`sent`）——日志里的 msg-id 要能和设备侧日志对上。
        //   ⚠️ sink 为 null 时只多一次 volatile 读（走下面那条原路径，一行额外工作都不做）。
        //   ⚠️ **发送与等待都算在内**：设备不回时失败发生在 `awaitMessage`，
        //      若只在 `writeBytes` 外面兜，那一类失败在报文层面仍然是空白。
        val trace = RpcTrace.sink
        val replyBytes =
            if (trace == null) {
                writeBytes(framed)
                awaitMessage(
                    deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis),
                    what = "RPC(message-id=$messageId) 的回复",
                    timeoutMessage = "等待 RPC 回复超时（${timeoutMillis}ms，message-id=$messageId，${sent.take(120)}...）",
                )
            } else {
                val outAt = java.time.Instant.now()
                val reply =
                    try {
                        writeBytes(framed)
                        awaitMessage(
                            deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis),
                            what = "RPC(message-id=$messageId) 的回复",
                            timeoutMessage = "等待 RPC 回复超时（${timeoutMillis}ms，message-id=$messageId，${sent.take(
                                120,
                            )}...）",
                        )
                    } catch (t: Throwable) {
                        // ⚠️ 失败也要留痕：设备没回 / 写不出去时，"报文层面"不能是一片空白。
                        //    只有**一条** OUT，带 error —— 不再另发一条无 error 的（那会让人以为发成功了）。
                        trace(
                            RpcTrace.Event(
                                direction = RpcTrace.Direction.OUT,
                                peer = peer,
                                messageId = messageId.toString(),
                                xml = sent,
                                bytes = sent.toByteArray(Charsets.UTF_8).size,
                                elapsedMs = null,
                                at = outAt,
                                error =
                                    "${t::class.simpleName}: ${t.message ?: ""}"
                                        .removeSuffix(
                                            ": ",
                                        ).removeSuffix(":"),
                            ),
                        )
                        throw t
                    }
                trace(
                    RpcTrace.Event(
                        direction = RpcTrace.Direction.OUT,
                        peer = peer,
                        messageId = messageId.toString(),
                        xml = sent,
                        bytes = sent.toByteArray(Charsets.UTF_8).size,
                        elapsedMs = null,
                        at = outAt,
                    ),
                )
                reply
            }
        val replyXml = replyBytes.toString(Charsets.UTF_8)

        // ⚠️⚠️ message-id 回显校验：这是**报文身份**校验，与"回复体是否成功"是两件事。
        //
        // 【协议依据 — RFC 6241 §4.1】
        //   `<rpc-reply>` **必须**带上与对应 `<rpc>` **相同的 message-id**。
        //   ⇒ **不带 message-id 的报文，根本不是合法的 `<rpc-reply>`**，
        //     它不可能属于本次请求。把它当作回复返回给上层 = **数据混淆**
        //     （上层会拿别人的数据/别人的结论当自己的），比报错危险得多。
        //
        // ⚠️ 这里曾经是 `if (echoed != null && echoed != messageId)` —— 即
        //     "**没有** id 就**跳过**校验"，于是对端主动推来的一条通知会被静默收下、
        //     再经"无 rpc-error 即成功"当成回复返回。**静默收下不该收的**与
        //     "静默丢弃不该丢的"是同一族错误（§4.5 / t29 / t50 的立场一致）。
        //
        // ⚠️ 我方 hello **没有通告** `notification`/`interleave`（见 CLIENT_CAPABILITIES），
        //     故合规设备**不应**主动发通知；真收到时，错误信息要把这一点与"怎么查"都写清楚。
        val echoed = NetconfMessages.extractMessageId(replyXml)
        if (echoed == null) {
            // ⚠️ 这段文本**刻意不带记号**（`**`／反引号／成对星号）：
            //    它是发给运维的错误信息，而全仓有静态网（MarkerWhitelistScanTest）
            //    钉住"main 源里带记号的字面量必须有**可重新推导的**类别与理由"，
            //    而"中文展示文本"**不是**合法类别（t40 的教训）——
            //    正确做法是把记号清掉（用「」这类中文标点做强调），而不是往白名单里塞条目。
            throw NetconfProtocolException(
                "收到的报文没有 message-id，不能当作 RPC(message-id=$messageId) 的回复。" +
                    "RFC 6241 §4.1 要求 <rpc-reply> 必须带与请求相同的 message-id；" +
                    "缺了它，这条报文在协议上就不是本次请求的回复。\n" +
                    "  它看起来是：${describeUnsolicited(replyXml)}\n" +
                    "  ⚠️ 我方 hello 没有通告 notification/interleave，" +
                    "合规设备不应主动推送此类报文 ⇒ 多半是对端固件/配置的问题（或中间件插话）。\n" +
                    "  收到的报文前 200 字符：${replyXml.take(200)}\n" +
                    "  处置建议：① 抓包确认对端是在「我们没有请求」时就发的（记下时间点与载荷）；" +
                    "② 确认对端型号/固件版本并上报，便于固化为已知问题；" +
                    "③ 若该设备确需主动推送，则需要先通告 notification 并实现交错（interleave）处理" +
                    "——本层只做请求-应答，不支持交错。",
            )
        }
        if (echoed != messageId) {
            throw NetconfProtocolException(
                "回复的 message-id=$echoed 与请求的 message-id=$messageId 不一致——" +
                    "这条回复不属于本次请求（迟到回复或会话串扰）。回复前 200 字符：${replyXml.take(200)}",
            )
        }

        // ★ "无 rpc-error 即成功"。**不要**在这里找 `<ok/>`：成功的 `<get>` 回复没有它。
        NetconfMessages.requireSuccess(replyXml, messageId)

        // 成功路径的 IN 事件（带 elapsed）：与上面那条 OUT 成对。
        RpcTrace.sink?.invoke(
            RpcTrace.Event(
                direction = RpcTrace.Direction.IN,
                peer = peer,
                messageId = messageId.toString(),
                xml = replyXml,
                bytes = replyXml.toByteArray(Charsets.UTF_8).size,
                elapsedMs = (System.nanoTime() - started) / 1_000_000,
                at = java.time.Instant.now(),
            ),
        )

        return ProtocolReply(
            xml = replyXml,
            messageId = messageId,
            sentXml = sent,
            elapsedMillis = (System.nanoTime() - started) / 1_000_000,
        )
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { output.flush() }
        runCatching { output.close() }
        runCatching { input.close() }
        // 读线程会因流关闭而退出；给它一小段时间，但不为此阻塞调用方。
        reader?.let { runCatching { it.join(500) } }
        reader = null
    }

    // ========================================================================
    // 读线程与等待
    // ========================================================================

    private fun startReader(initial: MessageFramingDecoder) {
        decoder.set(initial)
        val thread =
            Thread({
                val buf = ByteArray(16 * 1024)
                try {
                    while (!closed.get()) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        // ⚠️ feed + poll 必须在 decoderLock 里：open() 可能正并发地交棒
                        //    （它要读旧解码器的残留缓冲区）。消息**收集到锁外再投递**：
                        //    `inbox.put` 在队列满时会阻塞，不能占着锁阻塞。
                        val messages = ArrayList<ByteArray>(4)
                        synchronized(decoderLock) {
                            val d = decoder.get()
                            d.feed(buf, 0, n)
                            while (true) {
                                val msg = d.pollMessageBytes() ?: break
                                messages.add(msg)
                            }
                        }
                        for (msg in messages) inbox.put(msg)
                    }
                } catch (t: Throwable) {
                    if (!closed.get()) readerFailure.compareAndSet(null, t)
                } finally {
                    eof.set(true)
                    // 叫醒等待方：否则它们要一直等到自己的超时才醒。
                    inbox.offer(eofSentinel)
                }
            }, "netconf-reader")
        thread.isDaemon = true // 守护线程：即使某次 close 被漏掉，也不阻止 JVM 退出
        reader = thread
        thread.start()
    }

    private fun awaitMessage(
        deadlineNanos: Long,
        what: String,
        timeoutMessage: String,
    ): ByteArray {
        while (true) {
            val remaining = deadlineNanos - System.nanoTime()
            if (remaining <= 0) throw NetconfTimeoutException(timeoutMessage)
            val msg = inbox.poll(remaining, TimeUnit.NANOSECONDS)
            if (msg != null) {
                if (msg === eofSentinel) {
                    readerFailure.get()?.let { throw NetconfTransportException("读线程失败：${it.message}", it) }
                    if (closed.get()) throw NetconfTransportException("会话已关闭（等待 $what）")
                    throw NetconfTransportException("设备关闭了 NETCONF 会话（等待 $what 时读到流结束）")
                }
                return msg
            }
            // 队列空：要么还在路上，要么读线程已经死了——后者要立刻报出来。
            readerFailure.get()?.let { throw NetconfTransportException("读线程失败：${it.message}", it) }
            if (eof.get()) {
                if (closed.get()) throw NetconfTransportException("会话已关闭（等待 $what）")
                throw NetconfTransportException("设备关闭了 NETCONF 会话（等待 $what 时读到流结束）")
            }
        }
    }

    /**
     * 把"这条不该出现的报文"描述成人能读的一句话——只为**诊断**，不参与判据。
     *
     * 刻意不用 DOM 解析：连解析都失败的报文也要能说清它长什么样，
     * 而原文片段已经附在异常信息里。
     */
    private fun describeUnsolicited(xml: String): String =
        when {
            xml.contains("<notification") -> "一条 <notification>（通知/告警报文）"
            xml.contains("<rpc-reply") ->
                "一条 <rpc-reply> 却缺 message-id —— 这本身就违反 RFC 6241 §4.1"
            xml.contains("<hello") -> "另一条 <hello>（对端重复打招呼？）"
            else -> "不是 <rpc-reply> 的报文（见下方原文）"
        }

    private fun writeEom(xml: String) = writeBytes(EomFraming.encode(xml))

    @Synchronized
    private fun writeBytes(bytes: ByteArray) {
        try {
            output.write(bytes)
            output.flush()
        } catch (e: IOException) {
            throw NetconfTransportException("向设备写报文失败（${bytes.size}B）：${e.message}", e)
        }
    }
}
