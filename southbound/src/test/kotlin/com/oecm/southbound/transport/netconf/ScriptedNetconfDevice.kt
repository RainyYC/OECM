/*
 * OECM — southbound / transport / netconf
 * 测试替身：跑在**内存管道**上的脚本化 NETCONF 设备
 *
 * ⚠️ 【为什么需要它，而不是只用 mock-device】
 *    mock-device 用真 SSH 服务端，验证的是"最后一公里"（MINA 通道、认证、subsystem）。
 *    但协议层的断言（message-id 递增、reply 的 message-id 校验、超时、framing 协商、
 *    1.0 降级）用内存管道测更快、更可控，也**能造出 mock 造不出的场景**：
 *      - 只支持 1.0 的设备（mock 固定通告 1.1）→ 验证 EOM 降级路径；
 *      - 故意不回（超时）、故意回错 message-id、故意回半条报文；
 *      - 精确控制"哪一次请求挂掉"，用于重连/不重放的断言。
 *    两者互补：本文件测协议行为，mock-device 测真实链路。
 *
 * ⚠️ 【本替身必须自己做 framing 协商】
 *    如果它永远用 EOM 回，客户端的分块编码就**一次都不会被执行**——测试全绿而
 *    分块路径从未运行（正是本项目反复踩到的"测试通过 ≠ 被测代码被执行过"）。
 *    故它按客户端 hello 与自身能力**真的**切到分块，并把协商结果暴露出来供断言。
 */
package com.oecm.southbound.transport.netconf

import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class ScriptedNetconfDevice(
    /** 设备通告的能力。默认含 base:1.1（与 mock-device 一致）。 */
    private val capabilities: List<String> =
        listOf(
            "urn:ietf:params:netconf:base:1.0",
            "urn:ietf:params:netconf:base:1.1",
            "urn:ietf:params:netconf:capability:candidate:1.0",
            "urn:ietf:params:netconf:capability:confirmed-commit:1.1",
        ),
    private val sessionId: Int = 4242,
    /**
     * 是否支持分块。false = 模拟只支持 1.0 的老设备：**全程 `]]>]]>`**。
     * 这条路径必须测——真机未必支持 1.1，只测 1.1 等于把现场失败留给运维。
     */
    private val supportsChunked: Boolean = true,
    /** 设备 hello 是否带 session-id（false 用于验证"缺 session-id 要报错"）。 */
    private val helloHasSessionId: Boolean = true,
    /**
     * 处理一条 RPC：返回回复 XML（message-id 由设备回显），返回 null = **故意不回**（测超时）。
     */
    private val responder: (ReceivedRpc) -> String? = { rpc -> okReply(rpc.messageId) },
    /**
     * **测试专用的故障注入**：设备线程在处理客户端 hello **之前**会在这里等。
     *
     * ⚠️ 只用于"把偶发竞态变成可复现"的回归用例（把窗口撑开成确定的一段时间），
     *    默认 `null` = 不等待。生产/普通用例不受影响。
     */
    private val helloHandlingGate: CountDownLatch? = null,
    /**
     * **测试专用的故障注入**：设备线程在**开始读之前**会在这里等。
     *
     * 用途：确定性地构造"对端**连发**"——把 hello 与紧随其后的第一条报文在门开之前
     * 全部写进管道，于是设备的一次 read **必然**同时拿到两段（不靠运气）。
     * 这正是"切 framing 必须交棒"那条回归用例需要的前提。
     */
    private val beforeFirstReadGate: CountDownLatch? = null,
) : AutoCloseable {
    internal data class ReceivedRpc(
        val xml: String,
        val operation: String?,
        val messageId: Int?,
    )

    private val pipeCap = 1 shl 20

    /** 客户端 → 设备（测试把协议层的 output 接到这里）。 */
    private val clientToDeviceOut = PipedOutputStream()
    private val clientToDeviceIn = PipedInputStream(clientToDeviceOut, pipeCap)

    /** 设备 → 客户端（测试把协议层的 input 接到这里）。 */
    private val deviceToClientOut = PipedOutputStream()
    private val deviceToClientIn = PipedInputStream(deviceToClientOut, pipeCap)

    /** 给 [NetconfSessionProtocol] 用的两条流。 */
    val clientInput get() = deviceToClientIn
    val clientOutput get() = clientToDeviceOut

    val receivedHellos: MutableList<String> = CopyOnWriteArrayList()
    val receivedRpcs: MutableList<ReceivedRpc> = CopyOnWriteArrayList()

    /**
     * 设备侧最终协商到的 framing（null = 还没看到客户端 hello）。
     *
     * ⚠️ **裸读这个字段就是在断言另一个线程的状态**（见类注释）。
     *    `@Volatile` 只保证**可见性**，不保证**时序**——测试要断言 outcome 就得用
     *    [awaitHelloNegotiated]。这里保留它是为了让回归用例能演示"裸读为什么会红"。
     */
    @Volatile
    var negotiatedFraming: NetconfFraming? = null
        private set

    /** 设备线程处理完客户端 hello（并据此确定 framing）时放行。 */
    private val helloHandled = CountDownLatch(1)

    /**
     * `receivedRpcs` 的条件变量锁（配 [awaitRpcCount]）。
     *
     * ⚠️ 用**监视器 + wait/notify** 而不是"睡一会儿再看一眼"：后者是轮询，
     *    既可能睡不够（假失败）又可能白等（拖慢 CI），而且它把一个时序问题
     *    换成了另一个时序问题。等待只有在"事件已经通知我"或"截止时间到了"时才结束。
     */
    private val rpcMonitor = Object()
    private var rpcCount = 0

    private val decoderRef = AtomicReference<MessageFramingDecoder>()
    private val deviceEncoder = AtomicReference<(String) -> ByteArray>()
    private val closed = AtomicBoolean(false)

    /** 设备线程的异常（诊断用；见 runDevice 的 catch）。 */
    private val deviceFailureRef =
        java.util.concurrent.atomic
            .AtomicReference<Throwable?>(null)
    private val thread: Thread

    init {
        decoderRef.set(NetconfFraming.EOM.newDecoder())
        deviceEncoder.set { xml -> EomFraming.encode(xml) }
        thread =
            Thread({ runDevice() }, "scripted-netconf-device").apply {
                isDaemon = true
                start()
            }
    }

    private fun runDevice() {
        // 设备在 subsystem 建立后**立刻**发 hello（与 mock-device 行为一致）。
        writeRaw(EomFraming.encode(helloXml()))
        val buf = ByteArray(8192)
        try {
            beforeFirstReadGate?.await()
            while (!closed.get()) {
                val n = clientToDeviceIn.read(buf)
                if (n < 0) break
                if (n == 0) continue
                decoderRef.get().feed(buf, 0, n)
                // ⚠️ 每次 poll 都**重新取**解码器：handle() 处理完 hello 会换解码器，
                //    而"换"的时候必须把旧解码器手里的剩余字节交棒过来（见 handle）。
                //    这里若把 decoder 缓存在局部变量里，交棒过来的字节就取不出来了。
                while (true) {
                    val msg = decoderRef.get().pollMessageBytes() ?: break
                    handle(msg.toString(Charsets.UTF_8))
                }
            }
        } catch (t: Throwable) {
            // ⚠️⚠️ 【这个 catch 原来把一切都吞掉了 —— 它是最坏的一种测试替身行为】
            //    设备线程一旦因为**任何**异常退出，客户端就在那儿等到超时，
            //    而失败信息只会说"等待 RPC 回复超时" ⇒ 读者根本不知道设备已经死了、
            //    更不知道是怎么死的（t49 排查时正是卡在这一步：30 秒的停顿在整体只慢 30% 的运行里
            //    无法用"被抢"解释，却拿不到任何现场）。
            //    现在：① 记下异常；② 关掉管道，让等待方**立刻**看到一个明确的"设备断了"，
            //    而不是干等满超时——症状从"不明超时"变成"设备线程失败：<原因>"。
            if (!closed.get()) {
                deviceFailureRef.compareAndSet(null, t)
                runCatching { deviceToClientOut.close() }
            }
        } finally {
            // 设备线程退出 ⇒ 管道这一侧不再有写者：主动关闭，等价于"设备断了这条会话"。
            runCatching { deviceToClientOut.close() }
        }
    }

    /** 设备线程是否因异常退出（null = 正常活着/正常收尾）。诊断用。 */
    val deviceFailure: Throwable? get() = deviceFailureRef.get()

    /** 设备线程若已因异常退出，返回一句可读的成因（否则返回空串）。 */
    private fun deviceFailureHint(): String =
        deviceFailure?.let { "\n  ⚠️ 设备线程已因异常退出：${it::class.simpleName}: ${it.message}" } ?: ""

    private fun handle(message: String) {
        val trimmed = message.trim()
        if (trimmed.contains("<hello")) {
            // ⚠️ 故障注入点：把设备线程挡在这里，让"客户端已 open 完成、设备还没处理 hello"
            //    这个窗口从"偶发"变成"确定存在"。仅测试用（默认 null）。
            helloHandlingGate?.await()
            try {
                val clientAdvertises11 = trimmed.contains(NetconfFraming.CAP_BASE_11)
                val framing = NetconfFraming.negotiate(clientAdvertises11, capabilities)
                receivedHellos.add(trimmed)
                negotiatedFraming = framing
                val old = decoderRef.get()
                val fresh = framing.newDecoder()
                decoderRef.set(fresh)
                // ★★ 交棒：旧解码器里可能**已经**存着"紧接着 hello 的第一条报文"的字节。
                //    典型场景：客户端 `open()` 一返回就发第一条 RPC，两次写几乎同时到达，
                //    设备的一次 read 就把 hello + 那条 RPC 一起读了进来 —— 这是**合法**的连发。
                //    不交棒 ⇒ 那条 RPC 永久丢失 ⇒ 客户端干等到超时（**加多大超时都没用**）。
                //    ⚠️ 这正是 CI 上两次偶发失败的根因（message-id 永远是 1、设备线程还活着、
                //       30 秒预算也照样超时 —— 因为字节被丢了，不是慢）。
                val leftover = old.drainPending()
                if (leftover.isNotEmpty()) {
                    fresh.feed(leftover, 0, leftover.size)
                }
                deviceEncoder.set { xml ->
                    when (framing) {
                        NetconfFraming.CHUNKED -> Rfc6242Framing.encodeMessage(xml)
                        NetconfFraming.EOM -> EomFraming.encode(xml)
                    }
                }
            } finally {
                // ⚠️ 放行必须在 finally 里：否则处理中途抛异常时等待方会一直等到超时才报错，
                //    错误信息会指向"超时"而不是真正的失败原因（诊断方向被带偏）。
                helloHandled.countDown()
            }
            return
        }
        val rpc =
            ReceivedRpc(
                xml = trimmed,
                operation = NetconfMessages.operationName(trimmed),
                messageId = NetconfMessages.extractMessageId(trimmed),
            )
        receivedRpcs.add(rpc)
        synchronized(rpcMonitor) {
            rpcCount++
            (rpcMonitor as java.lang.Object).notifyAll()
        }
        val reply = responder(rpc) ?: return
        writeRaw(deviceEncoder.get()(reply))
    }

    // ========================================================================
    // 确定性等待（读**别的线程**写的状态时**必须**走这里）
    // ========================================================================

    /**
     * 等设备线程处理完客户端 hello，返回它协商到的 framing。
     *
     * ⚠️ 超时**明确失败**（抛 AssertionError 并带上诊断），不返回 null、不静默：
     *    "等不到"本身就是测试要看的结论，把它变成 null 只会让后面的断言更难懂。
     */
    fun awaitHelloNegotiated(timeoutMillis: Long = TestBudget.WALL_CLOCK_TOLERANCE_MS): NetconfFraming {
        if (!helloHandled.await(timeoutMillis, TimeUnit.MILLISECONDS)) {
            throw AssertionError(
                "设备线程未在 ${timeoutMillis}ms 内处理完客户端 hello（negotiatedFraming=" +
                    "$negotiatedFraming, receivedHellos=${receivedHellos.size}）。" +
                    "这通常说明：客户端根本没发出 hello，或设备线程卡住了——" +
                    deviceFailureHint() +
                    "**不要**改成 sleep/轮询，要查为什么这个事件没有发生。",
            )
        }
        return negotiatedFraming
            ?: throw AssertionError("设备已处理完 hello，但 negotiatedFraming 仍为 null（替身自身的缺陷）")
    }

    /** 等设备线程收到至少 [count] 条 hello，返回快照。 */
    fun awaitHellos(
        count: Int = 1,
        timeoutMillis: Long = TestBudget.WALL_CLOCK_TOLERANCE_MS,
    ): List<String> {
        awaitHelloNegotiated(timeoutMillis)
        val got = receivedHellos
        if (got.size < count) {
            throw AssertionError("设备只收到 ${got.size} 条 hello（期望 ≥$count）：$got")
        }
        return got.toList()
    }

    /**
     * 等设备线程收到至少 [count] 条 RPC。
     *
     * @return true = 在期限内到达；false = 期限到了还没到（**由调用方决定这算不算失败**：
     *         "设备没收到"在某些用例里正是要断言的结论）
     */
    fun awaitRpcCount(
        count: Int,
        timeoutMillis: Long = TestBudget.WALL_CLOCK_TOLERANCE_MS,
    ): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        synchronized(rpcMonitor) {
            while (rpcCount < count) {
                val remainNanos = deadline - System.nanoTime()
                if (remainNanos <= 0) return false
                // 余量 +1ms：`wait(0)` 是"无限等"，而纳秒余量不足 1ms 时会取整成 0。
                (rpcMonitor as java.lang.Object).wait(remainNanos / 1_000_000 + 1)
            }
            return true
        }
    }

    private fun helloXml(): String =
        buildString {
            append("""<hello xmlns="$NS_NETCONF_BASE"><capabilities>""")
            capabilities.forEach { append("<capability>").append(it).append("</capability>") }
            append("</capabilities>")
            if (helloHasSessionId) append("<session-id>").append(sessionId).append("</session-id>")
            append("</hello>")
        }

    /** 直接往客户端写一段**原始**字节（用于造半条报文、坏 framing 等病态输入）。 */
    fun writeRaw(bytes: ByteArray) {
        if (closed.get()) return
        deviceToClientOut.write(bytes)
        deviceToClientOut.flush()
    }

    /** 手工发一条回复（供"迟到回复"之类的用例）。 */
    fun writeReply(xml: String) = writeRaw(deviceEncoder.get()(xml))

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { clientToDeviceOut.close() }
        runCatching { deviceToClientOut.close() }
        runCatching { clientToDeviceIn.close() }
        runCatching { deviceToClientIn.close() }
        runCatching { thread.join(500) }
    }

    companion object {
        fun okReply(messageId: Int?): String =
            """<?xml version="1.0" encoding="UTF-8"?>
<rpc-reply xmlns="$NS_NETCONF_BASE" message-id="${messageId ?: 0}"><ok/></rpc-reply>"""

        fun dataReply(
            messageId: Int?,
            data: String,
        ): String =
            """<?xml version="1.0" encoding="UTF-8"?>
<rpc-reply xmlns="$NS_NETCONF_BASE" message-id="${messageId ?: 0}"><data>$data</data></rpc-reply>"""

        fun errorReply(
            messageId: Int?,
            tag: String,
            message: String,
        ): String =
            """<?xml version="1.0" encoding="UTF-8"?>
<rpc-reply xmlns="$NS_NETCONF_BASE" message-id="${messageId ?: 0}">
  <rpc-error>
    <error-type>application</error-type>
    <error-tag>$tag</error-tag>
    <error-severity>error</error-severity>
    <error-message>$message</error-message>
  </rpc-error>
</rpc-reply>"""
    }
}
