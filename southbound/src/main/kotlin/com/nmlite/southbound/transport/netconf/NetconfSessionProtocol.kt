/*
 * NMLite — southbound / transport / netconf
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
package com.nmlite.southbound.transport.netconf

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** 一次 RPC 的结果（协议层内部类型；对外的 [com.nmlite.plugin.Reply] 见传输层）。 */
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
        val CLIENT_CAPABILITIES: List<String> = listOf(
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
        startReader(NetconfFraming.EOM.newDecoder())

        writeEom(clientHello(clientCapabilities))

        val helloBytes = awaitMessage(
            deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(helloTimeoutMillis),
            what = "设备 hello",
            timeoutMessage = "等待设备 hello 超时（${helloTimeoutMillis}ms）——" +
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
        //   hello 之后立刻切换解码器；此刻设备还在等我们的第一个 RPC，不会有字节在路上。
        val negotiated = NetconfFraming.negotiate(
            clientAdvertises11 = NetconfFraming.CAP_BASE_11 in clientCapabilities,
            deviceCapabilities = hello.capabilities,
        )
        framing = negotiated
        decoder.set(negotiated.newDecoder())
    }

    /**
     * 发一次 RPC 并等回复。
     *
     * 步骤：分配 message-id → 注入报文 → 按协商的 framing 编码 → 写 → 等一条报文 →
     * 校验 message-id 回显 → 判定（有 rpc-error 就抛）。
     */
    fun rpc(rpcXml: String, timeoutMillis: Long): ProtocolReply {
        check(!closed.get()) { "会话已关闭" }
        val started = System.nanoTime()
        val messageId = nextMessageId.getAndIncrement()
        lastRpcMessageId = messageId
        val sent = NetconfMessages.injectMessageId(rpcXml, messageId)

        val framed = when (val f = framing ?: error("尚未完成 hello 协商")) {
            NetconfFraming.CHUNKED -> Rfc6242Framing.encodeMessage(sent, maxChunkBytes)
            NetconfFraming.EOM -> EomFraming.encode(sent)
        }
        writeBytes(framed)

        val replyBytes = awaitMessage(
            deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis),
            what = "RPC(message-id=$messageId) 的回复",
            timeoutMessage = "等待 RPC 回复超时（${timeoutMillis}ms，message-id=$messageId，${sent.take(120)}...）",
        )
        val replyXml = replyBytes.toString(Charsets.UTF_8)

        // ⚠️ message-id 回显校验：对不上说明"这条回复不是我这次请求的"，
        //    可能是上一个请求的迟到回复，或设备/中间件串了会话。
        //    把它当成功返回，会让上层把别人的数据当自己的——比报错危险得多。
        val echoed = NetconfMessages.extractMessageId(replyXml)
        if (echoed != null && echoed != messageId) {
            throw NetconfProtocolException(
                "回复的 message-id=$echoed 与请求的 message-id=$messageId 不一致——" +
                    "这条回复不属于本次请求（迟到回复或会话串扰）。回复前 200 字符：${replyXml.take(200)}",
            )
        }

        // ★ "无 rpc-error 即成功"。**不要**在这里找 `<ok/>`：成功的 `<get>` 回复没有它。
        NetconfMessages.requireSuccess(replyXml, messageId)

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
        val thread = Thread({
            val buf = ByteArray(16 * 1024)
            try {
                while (!closed.get()) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    val d = decoder.get()
                    d.feed(buf, 0, n)
                    while (true) {
                        val msg = d.pollMessageBytes() ?: break
                        inbox.put(msg)
                    }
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

    private fun awaitMessage(deadlineNanos: Long, what: String, timeoutMessage: String): ByteArray {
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
