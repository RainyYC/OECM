/*
 * OECM — southbound / transport / netconf
 * 会话协议层单测（内存管道 + 脚本化设备，不需要 SSH）
 *
 * 本文件覆盖 §8 里**不需要真机**的全部协议行为：
 *   hello 交换与 session-id、framing 协商（1.1 分块 / 1.0 `]]>]]>` 降级）、
 *   message-id 递增与回显校验、`<get>` 无 `<ok/>` 的成功判定、rpc-error 抛出、
 *   超时、设备关会话、多字节内容的字节计数。
 *
 * ⚠️ 【两条最容易"测试全绿但代码没跑"的地方，本文件专门钉住】
 *    1. **hello 是否通告 base:1.1**：只通告 1.0 时对端永远用 `]]>]]>`，
 *       分块编解码一次都不会执行。故有断言直接看设备收到的 hello 原文。
 *    2. **分块路径是否真的走到**：`framing` 必须为 CHUNKED，且设备侧的解码器
 *       也必须真的按分块解出来（设备收到 RPC 这件事本身就是证据——
 *       客户端若用 EOM 编码而设备按分块解，会直接解不出 RPC）。
 *    1.0 降级路径同样有独立用例：只测 1.1 等于把"现场遇到老设备"的失败留给运维。
 */
package com.oecm.southbound.transport.netconf

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

class NetconfProtocolTest {
    private val base = NS_NETCONF_BASE

    private fun getRpc(): String = """<rpc xmlns="$base"><get/></rpc>"""

    private fun editConfigRpc(): String =
        """<rpc xmlns="$base"><edit-config><target><candidate/></target><config><links/></config></edit-config></rpc>"""

    private fun commitConfirmedRpc(): String =
        """<rpc xmlns="$base"><commit><confirmed/><confirm-timeout>120</confirm-timeout></commit></rpc>"""

    private fun <T> withSession(
        device: ScriptedNetconfDevice,
        block: (NetconfSessionProtocol) -> T,
    ): T {
        val protocol = NetconfSessionProtocol(device.clientInput, device.clientOutput)
        try {
            protocol.open(TestBudget.WALL_CLOCK_TOLERANCE_MS)
            return block(protocol)
        } finally {
            protocol.close()
            device.close()
        }
    }

    // ========================================================================
    // 1. hello 与 framing 协商
    // ========================================================================

    @Test
    fun `hello 交换拿到 session-id，且客户端通告了 base 1 1`() {
        val device = ScriptedNetconfDevice(sessionId = 9876)
        withSession(device) { protocol ->
            assertEquals(9876, protocol.deviceHello?.sessionId)
            // ⚠️ receivedHellos 由**设备线程**写。`open()` 返回只说明"客户端处理完了设备的 hello"，
            //    **不保证**设备处理完了客户端的 hello ⇒ 裸读 `single()` 会偶发 NoSuchElementException。
            val sentHello = device.awaitHellos(1).single()
            // ★ 关键断言：不通告 1.1，对端就永远不切分块 → 分块路径一行都不执行。
            assertTrue(
                sentHello.contains(NetconfFraming.CAP_BASE_11),
                "客户端 hello 必须通告 base:1.1，否则分块 framing 永远不会被执行：$sentHello",
            )
            assertTrue(
                sentHello.contains(NetconfFraming.CAP_BASE_10),
                "同时通告 1.0 以兼容只支持 1.0 的设备",
            )
            // hello 阶段的形态：设备**用 EOM 解码器**解出了我们的 hello（它在切分块之前），
            // 故 `receivedHellos` 非空本身就证明 hello 是用 `]]>]]>` 发的。
            assertEquals(
                1,
                device.awaitHellos(1).size,
                "hello 必须以 EOM（]]>]]>）收尾，而不是分块——RFC6242 §3.3",
            )
        }
    }

    @Test
    fun `双方都支持 1 1 时协商为分块 framing 且分块路径真的被执行`() {
        val device = ScriptedNetconfDevice(supportsChunked = true)
        withSession(device) { protocol ->
            assertEquals(
                NetconfFraming.CHUNKED,
                protocol.framing,
                "双方都通告 base:1.1 时必须切到分块 framing",
            )

            // ★ "分块路径确实被走到过"的证据：设备侧也切到了分块解码器，
            //   并且它**解出了**我们的 RPC。若客户端仍用 EOM 编码，
            //   分块解码器会解不出任何东西 → receivedRpcs 为空。
            // ⚠️⚠️ 这里曾经是裸读 `device.negotiatedFraming` —— **CI 上就是它挂的**
            //      （`expected: <CHUNKED> but was: <null>`）：设备线程还没处理我们的 hello。
            //      改成确定性等待：等到"设备已确定 framing"这个事件，或明确超时失败。
            assertEquals(NetconfFraming.CHUNKED, device.awaitHelloNegotiated())
            val reply = protocol.rpc(getRpc(), TestBudget.WALL_CLOCK_TOLERANCE_MS)
            assertEquals(
                1,
                device.receivedRpcs.size,
                "设备用分块解码器收到了 RPC —— 证明客户端真的用了分块编码",
            )
            assertEquals("get", device.receivedRpcs.single().operation)
            assertTrue(reply.xml.contains("<ok/>"))
        }
    }

    @Test
    fun `对端只支持 1 0 时降级为 EOM framing 也照样能收发`() {
        // ⚠️ 真机未必支持 1.1。只测 1.1 分支 = 把现场失败留给运维。
        val device =
            ScriptedNetconfDevice(
                capabilities =
                    listOf(
                        "urn:ietf:params:netconf:base:1.0",
                        "urn:ietf:params:netconf:capability:candidate:1.0",
                    ),
                supportsChunked = false,
            )
        withSession(device) { protocol ->
            assertEquals(NetconfFraming.EOM, protocol.framing, "对端不支持 1.1 → 必须退回 ]]>]]>")
            assertEquals(NetconfFraming.EOM, device.awaitHelloNegotiated())
            val reply = protocol.rpc(getRpc(), TestBudget.WALL_CLOCK_TOLERANCE_MS)
            assertEquals(1, device.receivedRpcs.size, "EOM 路径也必须能真的收发")
            assertTrue(reply.xml.contains("<ok/>"))
        }
    }

    // ========================================================================
    // ★ 报文身份校验：**没有 message-id 的报文不得被当成回复**（RFC 6241 §4.1）
    //
    // 修的是"**不该收下的收下了**"这一类：原来 `if (echoed != null && echoed != messageId)`
    // 意味着"没有 message-id 就**跳过**校验"，于是对端主动推来的通知会被静默收下、
    // 再经"无 rpc-error 即成功"当成某次 RPC 的回复返回给上层（数据混淆）。
    //
    // ⚠️ 三条一组才算证明"改的是那一件事"：
    //    ① 无 message-id ⇒ 拒绝；② 合法回复 ⇒ 仍然成功；③ id 不匹配 ⇒ 仍然报错（未被放宽/收紧）。
    // ⚠️ 与"成功 = 没有 rpc-error"（t13 定的，`<get>` 回复没有 `<ok/>`）**不冲突**：
    //    那条说的是**回复体**，本条说的是**报文身份**。
    // ========================================================================

    @Test
    fun `★ 设备回一条没有 message-id 的通知 ⇒ 明确拒绝，不得当成回复`() {
        // 对端在我方等待 RPC 回复期间，主动推一条通知（无 message-id）。
        // ⚠️ 严格说：我方 hello **没有通告** notification ⇒ 合规设备不会这么干；
        //    但**哪怕它是不合规的，我们也不能把它的内容当成自己的回复**。
        val notification =
            """<notification xmlns="$base"><eventTime>2026-01-01T00:00:00Z</eventTime>""" +
                """<event><alarm>PORT-1-1-1 DOWN</alarm></event></notification>"""
        val device = ScriptedNetconfDevice(responder = { _ -> notification })
        withSession(device) { protocol ->
            val e =
                assertThrows(NetconfProtocolException::class.java) {
                    protocol.rpc(getRpc(), TestBudget.WALL_CLOCK_TOLERANCE_MS)
                }
            val m = e.message!!
            // ① 说清"缺什么"与"依据是什么"
            assertTrue(m.contains("没有 message-id"), m)
            assertTrue(m.contains("RFC 6241 §4.1"), "错误信息要给出协议依据：$m")
            // ② 说清"收到的是什么"（含原文片段，运维才知道对端发了什么）
            assertTrue(m.contains("<notification"), "要说清收到的是什么：$m")
            assertTrue(m.contains("PORT-1-1-1 DOWN"), "要带上原文片段便于定位：$m")
            // ③ 说清"它不可能是谁的回复"
            assertTrue(m.contains("RPC(message-id=1)"), "要点名它不可能是哪条请求的回复：$m")
            // ④ 说清"我们没通告 notification，所以不该收到"
            assertTrue(m.contains("没有通告"), m)
            assertTrue(m.contains("notification"), m)
            // ⑤ 能直接告诉运维怎么办
            assertTrue(m.contains("处置建议"), "错误信息要能指导处置：$m")
            assertTrue(m.contains("抓包"), m)
        }
    }

    @Test
    fun `★ 设备回一条缺 message-id 的 rpc-reply ⇒ 同样拒绝（它本身就违规）`() {
        // ⚠️ 方法名里不能带"."（JVM 不允许）——故 §4.1 只出现在注释与断言消息里。
        val badReply = """<rpc-reply xmlns="$base"><ok/></rpc-reply>"""
        val device = ScriptedNetconfDevice(responder = { _ -> badReply })
        withSession(device) { protocol ->
            val e =
                assertThrows(NetconfProtocolException::class.java) {
                    protocol.rpc(getRpc(), TestBudget.WALL_CLOCK_TOLERANCE_MS)
                }
            assertTrue(e.message!!.contains("没有 message-id"), e.message!!)
            assertTrue(
                e.message!!.contains("违反 RFC 6241 §4.1"),
                "要点明『rpc-reply 却缺 id』本身就是违规：${e.message}",
            )
        }
    }

    @Test
    fun `★ 反向对照：带匹配 message-id 的合法回复仍然成功（没改坏）`() {
        val device =
            ScriptedNetconfDevice(responder = { rpc ->
                ScriptedNetconfDevice.dataReply(rpc.messageId, "<components/>")
            })
        withSession(device) { protocol ->
            val r = protocol.rpc(getRpc(), TestBudget.WALL_CLOCK_TOLERANCE_MS)
            assertTrue(r.xml.contains("<components/>"))
            assertEquals(1, r.messageId)
        }
    }

    @Test
    fun `★ 反向对照：message-id 不匹配仍然报错（既没放宽也没收紧）`() {
        val device =
            ScriptedNetconfDevice(responder = { _ ->
                """<rpc-reply xmlns="$base" message-id="99"><ok/></rpc-reply>"""
            })
        withSession(device) { protocol ->
            val e =
                assertThrows(NetconfProtocolException::class.java) {
                    protocol.rpc(getRpc(), TestBudget.WALL_CLOCK_TOLERANCE_MS)
                }
            assertTrue(e.message!!.contains("不一致"), e.message!!)
            assertTrue(e.message!!.contains("99"), e.message!!)
            assertFalse(
                e.message!!.contains("没有 message-id"),
                "id 不匹配与 id 缺失是两种错，信息不得混用：${e.message}",
            )
        }
    }

    // ========================================================================
    // ★★【产品侧】协商后换解码器必须交棒：不得把"hello 之后剩下的字节"丢掉
    //
    // t49 在**测试替身**里查到并修掉的镜像缺陷，这里修的是**产品**那一侧：
    // `NetconfSessionProtocol` 也在协商后直接 `decoder.set(新解码器)`，
    // 于是"读线程一次 read 把 hello 与对端随后发的字节一起收下"时，那些字节
    // 存在旧（EOM）解码器缓冲区里被**静默丢掉**。
    //
    // ⚠️ 这三条用例都**不依赖跑多少轮**：字节怎么到达由测试自己控制（自定义流）。
    // ========================================================================

    /** 按脚本分块吐出字节的输入流；数据吐完后**阻塞**（像真实连接），不返回 0 以免读线程空转。 */
    private class ChunkedInput(
        private val chunks: List<ByteArray>,
    ) : InputStream() {
        private var idx = 0
        private var pos = 0
        private val finished = CountDownLatch(1)

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int {
            if (idx >= chunks.size) {
                finished.await() // 数据发完就等着，直到测试收尾 close()
                return -1
            }
            val c = chunks[idx]
            val n = minOf(len, c.size - pos)
            System.arraycopy(c, pos, b, off, n)
            pos += n
            if (pos == c.size) {
                idx++
                pos = 0
            }
            return n
        }

        override fun read(): Int = throw UnsupportedOperationException("批读只用 read(b,off,len)")

        override fun close() {
            finished.countDown()
        }
    }

    /**
     * 受控输入流：**由测试决定何时**把字节推给读线程。
     *
     * ⚠️ 为什么需要它：`ChunkedInput` 的分块是"一开始就都在"，
     *    读线程很可能在 `open()` 完成交棒**之前**就把后面的字节读进来 ⇒ 那时它**确实**是残留字节。
     *    要验"没有残留 ⇒ 交棒是 no-op"，就必须让字节**在交棒之后**才到。
     */
    private class GatedInput : InputStream() {
        private val queue = java.util.concurrent.LinkedBlockingQueue<ByteArray>()

        /** 收尾哨兵：用**元素**唤醒阻塞中的 read，而不是让 read 轮询"是否该结束"。 */
        private val eof = ByteArray(0)
        private var cur: ByteArray? = null
        private var pos = 0

        fun push(bytes: ByteArray) {
            queue.put(bytes.copyOf())
        }

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int {
            while (true) {
                val c = cur
                if (c != null && pos < c.size) {
                    val n = minOf(len, c.size - pos)
                    System.arraycopy(c, pos, b, off, n)
                    pos += n
                    return n
                }
                val next = queue.take() // 阻塞直到测试推字节（或收尾）
                if (next === eof) return -1
                cur = next
                pos = 0
            }
        }

        override fun read(): Int = throw UnsupportedOperationException("批读只用 read(b,off,len)")

        override fun close() {
            queue.put(eof)
        }
    }

    /** 只收集写出的字节（hello/RPC 我们不看，但要有个真实的输出流）。 */
    private class SinkOutput : OutputStream() {
        val written = java.io.ByteArrayOutputStream()

        override fun write(b: Int) {
            written.write(b)
        }

        override fun write(
            b: ByteArray,
            off: Int,
            len: Int,
        ) {
            written.write(b, off, len)
        }
    }

    /** 计数解码器：用来证明"正常路径下交棒不产生任何多余的 feed"。 */
    private class CountingDecoder(
        private val delegate: MessageFramingDecoder,
    ) : MessageFramingDecoder {
        val feedCalls = AtomicInteger()
        val fedBytes = AtomicInteger()

        override fun feed(
            bytes: ByteArray,
            offset: Int,
            length: Int,
        ) {
            feedCalls.incrementAndGet()
            fedBytes.addAndGet(length)
            delegate.feed(bytes, offset, length)
        }

        override fun pollMessageBytes(): ByteArray? = delegate.pollMessageBytes()

        override fun drainPending(): ByteArray = delegate.drainPending()
    }

    private fun deviceHello11(sessionId: Int = 77): ByteArray =
        EomFraming.encode(
            """<hello xmlns="$base"><capabilities>""" +
                """<capability>${NetconfFraming.CAP_BASE_10}</capability>""" +
                """<capability>${NetconfFraming.CAP_BASE_11}</capability>""" +
                """</capabilities><session-id>$sessionId</session-id></hello>""",
        )

    @Test
    fun `★★ 产品侧：对端把 hello 与随后的分块字节放在同一次 read 里时不得丢掉它们`() {
        // 对端回复的<分块>报文，被**切成两段**：
        //   第一段与 hello 同一次 read 到达（这正是会触发旧缺陷的形态）；
        //   第二段随后到达。两段合起来才是完整回复。
        val reply = """<rpc-reply xmlns="$base" message-id="1"><data><components/></data></rpc-reply>"""
        val framed = Rfc6242Framing.encodeMessage(reply, Rfc6242Framing.DEFAULT_CHUNK_BYTES)
        val cut = framed.size / 2
        val input =
            ChunkedInput(listOf(deviceHello11() + framed.copyOfRange(0, cut), framed.copyOfRange(cut, framed.size)))
        val protocol = NetconfSessionProtocol(input, SinkOutput())
        try {
            protocol.open(2_000)
            // ⚠️ 修前：与 hello 同一次 read 到达的那半段被静默丢掉 ⇒ 这条 RPC 永远等不到回复 ⇒ 超时。
            val r = protocol.rpc(getRpc(), TestBudget.WALL_CLOCK_TOLERANCE_MS)
            assertTrue(
                r.xml.contains("<components/>"),
                "交棒丢了字节：回复只剩后半段。收到的是：${r.xml.take(200)}",
            )
        } finally {
            protocol.close()
        }
    }

    @Test
    fun `★★ 产品侧：残留字节里的完整报文必须在交棒时立刻投递（不能等到下一次 read）`() {
        // 极端形态：对端在 hello 同一次 read 里就把**一整条**分块报文也发来了。
        // 交棒只把字节挪到新解码器是不够的——还必须当场把能解出的报文投出去，
        // 否则要等"下一次 read"，而对端可能正等我们的 RPC、不再发任何东西 ⇒ 等于又丢了。
        val reply = """<rpc-reply xmlns="$base" message-id="1"><ok/></rpc-reply>"""
        val framed = Rfc6242Framing.encodeMessage(reply, Rfc6242Framing.DEFAULT_CHUNK_BYTES)
        val input = ChunkedInput(listOf(deviceHello11() + framed))
        val protocol = NetconfSessionProtocol(input, SinkOutput())
        try {
            protocol.open(2_000)
            assertTrue(protocol.rpc(getRpc(), 2_000).xml.contains("<ok/>"), "交棒时未投递那条完整报文")
        } finally {
            protocol.close()
        }
    }

    @Test
    fun `★ 正常路径无残留字节：交棒不得产生任何多余的 feed（行为不变的钉子）`() {
        // 正常形态：对端先只发 hello；我们的 RPC 出去之后它才回复。
        // 交付时必须**一个多余字节都没喂给新解码器**——
        // 这正是"没有残留时 drainPending 返回空 ⇒ 正常路径行为不变"的钉子。
        val reply = """<rpc-reply xmlns="$base" message-id="1"><ok/></rpc-reply>"""
        val framed = Rfc6242Framing.encodeMessage(reply, Rfc6242Framing.DEFAULT_CHUNK_BYTES)
        val made = java.util.Collections.synchronizedList(mutableListOf<CountingDecoder>())
        val input = GatedInput()
        input.push(deviceHello11()) // 先只给 hello：交棒时**没有**任何残留字节
        val protocol =
            NetconfSessionProtocol(input, SinkOutput()) { f ->
                CountingDecoder(f.newDecoder()).also { made.add(it) }
            }
        try {
            protocol.open(2_000)
            // 交棒刚刚发生（open 返回）：此刻分块解码器**不该**收到任何 feed
            val chunked = made.last()
            assertEquals(0, chunked.feedCalls.get(), "正常路径下交棒喂了字节——那不是 no-op")
            input.push(framed) // 交棒**之后**对端才发回复
            assertTrue(protocol.rpc(getRpc(), 2_000).xml.contains("<ok/>"))
            // 之后唯一的一次 feed = 那次回复本身，字节数分毫不差
            assertEquals(1, chunked.feedCalls.get(), "只应有『回复本身』这一次 feed")
            assertEquals(framed.size, chunked.fedBytes.get(), "喂进去的字节数必须恰好是回复的字节数")
        } finally {
            protocol.close()
        }
    }

    @Test
    fun `★ 对端不支持 1 1（协商仍是 EOM）时不得做无谓的替换`() {
        // 要求原文："若新解码器与旧同类（EOM→EOM）⇒ 可能根本不需要换，
        //          不要为了统一而制造无谓的替换"。
        // 替换会平白丢掉旧解码器的缓冲、并制造一次无意义的状态变化，故钉住"只有一个解码器"。
        val reply = """<rpc-reply xmlns="$base" message-id="1"><ok/></rpc-reply>"""
        val made = java.util.Collections.synchronizedList(mutableListOf<CountingDecoder>())
        val input = GatedInput()
        // 只通告 1.0 的设备 hello ⇒ 协商结果 EOM
        input.push(
            EomFraming.encode(
                """<hello xmlns="$base"><capabilities>""" +
                    """<capability>${NetconfFraming.CAP_BASE_10}</capability>""" +
                    """</capabilities><session-id>78</session-id></hello>""",
            ),
        )
        val protocol =
            NetconfSessionProtocol(input, SinkOutput()) { f ->
                CountingDecoder(f.newDecoder()).also { made.add(it) }
            }
        try {
            protocol.open(2_000)
            assertEquals(NetconfFraming.EOM, protocol.framing)
            assertEquals(1, made.size, "协商结果仍是 EOM ⇒ 不该换解码器（同类替换是无谓的状态变化）")
            input.push(EomFraming.encode(reply))
            assertTrue(protocol.rpc(getRpc(), 2_000).xml.contains("<ok/>"), "EOM 路径必须照样能用")
        } finally {
            protocol.close()
        }
    }

    // ========================================================================
    // ★★ 交棒回归：切 framing 时必须把"已经收下的剩余字节"交给新解码器
    //
    // CI 上两次偶发失败的**真正根因**（不是超时偏紧）：
    //   客户端 `open()` 一返回就发第一条 RPC，两次写几乎同时到 ⇒ 设备的一次 read
    //   同时拿到 `hello` + `那条分块 RPC`。设备切到分块解码器时**没交棒**，
    //   旧解码器里存着的那条 RPC 字节就被永久丢掉 ⇒ 客户端一直等到超时。
    //   症状之所以诡异（永远是 message-id=1、设备线程还活着、30 秒预算也照样超时），
    //   正是因为"字节丢了"而不是"慢"。
    // ========================================================================

    @Test
    fun `★★ 连发时切 framing 必须交棒——否则第一条 RPC 会被永久丢掉（CI 根因回归）`() {
        // 门挡在"开始读之前"：把 hello 与紧随其后的分块 RPC **都写进管道**再放行 ⇒
        // 设备的一次 read **必然**同时拿到两段（确定性构造"连发"，不靠运气）。
        val gate = CountDownLatch(1)
        val device = ScriptedNetconfDevice(supportsChunked = true, beforeFirstReadGate = gate)

        val hello =
            """<hello xmlns="$base"><capabilities>""" +
                """<capability>${NetconfFraming.CAP_BASE_10}</capability>""" +
                """<capability>${NetconfFraming.CAP_BASE_11}</capability>""" +
                """</capabilities></hello>"""
        val rpc = """<rpc xmlns="$base" message-id="1"><get/></rpc>"""
        device.clientOutput.write(EomFraming.encode(hello))
        // 连发的第二条：分块编码（客户端按协商结果发，但设备此刻还没开始读）
        device.clientOutput.write(Rfc6242Framing.encodeMessage(rpc, 1 shl 20))
        device.clientOutput.flush()
        gate.countDown()

        assertTrue(
            device.awaitRpcCount(1, TestBudget.WALL_CLOCK_TOLERANCE_MS),
            "设备没收到与 hello **连发**的那条 RPC —— 切分块解码器时丢了剩余字节。" +
                "这就是 CI 上 `等待 RPC 回复超时（…message-id=1…）` 的根因：" +
                "字节被永久丢掉，加大超时没有用。",
        )
        assertEquals(NetconfFraming.CHUNKED, device.awaitHelloNegotiated())
        assertEquals("get", device.receivedRpcs.single().operation)
    }

    @Test
    fun `★★ drainPending 交出的正是新解码器能解出的那条报文（纯函数级）`() {
        // 这一条不依赖线程与调度：直接把"连发"的字节喂给 EOM 解码器，
        // 取出 hello，再把剩余字节交棒给分块解码器 —— 断言它能解出那条 RPC。
        val hello = """<hello xmlns="$base"><capabilities></capabilities></hello>"""
        val rpc = """<rpc xmlns="$base" message-id="1"><get/></rpc>"""
        val decoder = NetconfFraming.EOM.newDecoder()
        // ⚠️ 两段必须**一次 feed 喂进去**：这才对应真实的"一次 read 拿到连发的两段"。
        //    （解码器内部有 `scanFrom` 增量扫描优化：它假定"喂一次就取一次"，
        //      所以分两次 feed 又不 poll 会漏掉分隔符 —— 那是调用约定，不是缺陷。）
        val both = EomFraming.encode(hello) + Rfc6242Framing.encodeMessage(rpc, 1 shl 20)
        decoder.feed(both)

        assertEquals(hello, decoder.pollMessage(), "先解出 hello")
        val leftover = decoder.drainPending()
        assertTrue(leftover.isNotEmpty(), "旧解码器手里必须还留着那条分块 RPC 的字节")

        val fresh = NetconfFraming.CHUNKED.newDecoder()
        fresh.feed(leftover, 0, leftover.size)
        assertEquals(rpc, fresh.pollMessage(), "交棒之后新解码器必须能解出那条 RPC")
        assertTrue(
            decoder.drainPending().isEmpty(),
            "drainPending 必须**取走**字节（幂等为空），否则会重复投递",
        )
    }

    // ========================================================================
    // ★ 竞态回归：'触发动作返回了' ≠ '它已经发生了'
    //
    // CI 上真实失败（用户上报）：
    //     NetconfProtocolTest > …协商为分块 framing… FAILED
    //     expected: <CHUNKED> but was: <null>
    // 根因：:84 断言的是**设备线程**写的字段，而客户端 `open()` 返回只说明
    //        "客户端处理完了设备的 hello"，**不保证**设备处理完了客户端的 hello。
    //
    // ⚠️ 这条用例的目的**不是**"再跑一遍看它绿不绿"，而是把那个偶发竞态
    //    变成**可复现**的对照：在注入的延迟（门）下，
    //    ① 旧写法（裸读）**必然**红 —— 并且用例显式断言它红；
    //    ② 新写法（确定性等待）**必然**绿。
    //    没有这个对照，"修好了"就只能靠"这次跑绿了"来背书，那是不可信的。
    // ========================================================================

    @Test
    fun `★ 设备延迟处理 hello 时：裸读必红、确定性等待必绿`() {
        // 门 = 测试专用的故障注入：设备线程会被挡在"处理客户端 hello"之前。
        val gate = CountDownLatch(1)
        val device = ScriptedNetconfDevice(supportsChunked = true, helloHandlingGate = gate)

        withSession(device) { protocol ->
            // 客户端侧的推论已经完成（它处理完了设备的 hello）——这一条与竞态无关：
            assertEquals(NetconfFraming.CHUNKED, protocol.framing, "客户端侧协商结果是确定的")

            // ---------- ① 旧写法：裸读设备线程的状态 ----------
            // 设备线程此刻**确定**还没处理我们的 hello（门是关着的）⇒ 必然是 null。
            // 这不是"碰巧"，而是由门保证的：这就是 CI 上那个 null 的来源。
            assertNull(
                device.negotiatedFraming,
                "设备被挡在 hello 之前，裸读必须是 null —— 否则本用例的前提不成立",
            )
            // 于是旧写法（无同步直接断言）在这段窗口里**必然**失败，且失败形态与 CI 一致：
            val oldWay =
                assertThrows(AssertionError::class.java) {
                    assertEquals(NetconfFraming.CHUNKED, device.negotiatedFraming) // ← 修前的那一行
                }
            assertTrue(
                oldWay.message!!.contains("null"),
                "旧写法的失败信息必须就是 CI 上那条（expected CHUNKED but was null）：${oldWay.message}",
            )

            // ---------- ② 新写法：确定性等待 ----------
            gate.countDown() // 放行设备线程（等价于"设备终于处理完了"）
            assertEquals(
                NetconfFraming.CHUNKED,
                device.awaitHelloNegotiated(TestBudget.WALL_CLOCK_TOLERANCE_MS),
                "确定性等待必须等到设备真正协商完成（而不是赌它已经完成）",
            )
            // 等待之后，同一个字段的读取才有依据；依赖它的其它断言也才有依据：
            assertEquals(1, device.awaitHellos(1).size, "等到之后 receivedHellos 必然已就位")
        }
    }

    @Test
    fun `★ 等待超时时明确失败而不是静默返回（否则又会退化成赌时序）`() {
        // 门一直关着 ⇒ 设备永远不会处理 hello ⇒ await 必须**明确失败**。
        // ⚠️ 这条钉的是"等待本身不能静默"：若 await 在超时时返回 null，
        //    调用方就会回到"拿一个 null 去断言"的老路上。
        val gate = CountDownLatch(1)
        val device = ScriptedNetconfDevice(supportsChunked = true, helloHandlingGate = gate)
        withSession(device) { _ ->
            val e =
                assertThrows(AssertionError::class.java) {
                    device.awaitHelloNegotiated(200)
                }
            assertTrue(e.message!!.contains("未在 200ms 内"), "要有明确的超时说明：${e.message}")
            assertTrue(
                e.message!!.contains("不要") && e.message!!.contains("轮询"),
                "超时信息要劝阻'改成 sleep/轮询'这种掩盖做法：${e.message}",
            )
            gate.countDown() // 收尾：别让设备线程一直挂着
        }
    }

    @Test
    fun `设备 hello 缺 session-id 时明确报错而不是静默少记审计要素`() {
        val device = ScriptedNetconfDevice(helloHasSessionId = false)
        val protocol = NetconfSessionProtocol(device.clientInput, device.clientOutput)
        try {
            val e =
                assertThrows(NetconfProtocolException::class.java) { protocol.open(TestBudget.WALL_CLOCK_TOLERANCE_MS) }
            assertTrue(e.message!!.contains("session-id"), "错误要指出缺什么：${e.message}")
        } finally {
            protocol.close()
            device.close()
        }
    }

    // ========================================================================
    // 2. message-id（§8 每个 RPC 递增；§9.1 审计 who 要用它）
    // ========================================================================

    @Test
    fun `message-id 从 1 开始逐次递增，且设备收到的与之一致`() {
        val device = ScriptedNetconfDevice()
        withSession(device) { protocol ->
            protocol.rpc(getRpc(), TestBudget.WALL_CLOCK_TOLERANCE_MS)
            protocol.rpc(getRpc(), TestBudget.WALL_CLOCK_TOLERANCE_MS)
            protocol.rpc(getRpc(), TestBudget.WALL_CLOCK_TOLERANCE_MS)

            assertEquals(3, protocol.lastRpcMessageId, "§9.1 的审计要能取到最近一次 message-id")
            assertEquals(
                listOf(1, 2, 3),
                device.receivedRpcs.map { it.messageId },
                "设备看到的 message-id 必须严格递增且从 1 开始",
            )
        }
    }

    @Test
    fun `审计可以从回复 XML 里取回同一个 message-id`() {
        val device = ScriptedNetconfDevice()
        withSession(device) { protocol ->
            val reply = protocol.rpc(getRpc(), TestBudget.WALL_CLOCK_TOLERANCE_MS)
            assertEquals(
                protocol.lastRpcMessageId,
                NetconfMessages.extractMessageId(reply.xml),
                "§9.1：who 里的 RPC message-id 有两条取法（传输层属性 / 回复 XML），两者必须一致",
            )
        }
    }

    @Test
    fun `回复的 message-id 与请求不一致时报协议错误——不得把别人的回复当成功`() {
        val device =
            ScriptedNetconfDevice(
                responder = { rpc ->
                    // 故意回一个错的 message-id（模拟迟到回复 / 会话串扰）
                    ScriptedNetconfDevice.dataReply((rpc.messageId ?: 1) + 100, "<components/>")
                },
            )
        withSession(device) { protocol ->
            val e =
                assertThrows(NetconfProtocolException::class.java) {
                    protocol.rpc(getRpc(), TestBudget.WALL_CLOCK_TOLERANCE_MS)
                }
            assertTrue(e.message!!.contains("message-id"), e.message!!)
        }
    }

    // ========================================================================
    // 3. 回复判定：★ 无 rpc-error 即成功（不是看 <ok/>）
    // ========================================================================

    @Test
    fun `★ 成功的 get 回复没有 ok 元素也必须判成功并原样返回数据`() {
        val device =
            ScriptedNetconfDevice(
                responder = { rpc ->
                    ScriptedNetconfDevice.dataReply(
                        rpc.messageId,
                        "<components><component><name>PORT-1-1-1</name></component></components>",
                    )
                },
            )
        withSession(device) { protocol ->
            val reply = protocol.rpc(getRpc(), TestBudget.WALL_CLOCK_TOLERANCE_MS)
            assertFalse(reply.xml.contains("<ok/>"), "前提：成功的 get 回复本来就没有 <ok/>")
            assertTrue(reply.xml.contains("PORT-1-1-1"), "数据必须原样返回")
        }
    }

    @Test
    fun `设备回 rpc-error 时抛异常并带上 message-id 与设备原因`() {
        val device =
            ScriptedNetconfDevice(
                responder = { rpc ->
                    ScriptedNetconfDevice.errorReply(
                        rpc.messageId,
                        "operation-failed",
                        "The request requires a resource that already is in use",
                    )
                },
            )
        withSession(device) { protocol ->
            val e =
                assertThrows(NetconfRpcErrorException::class.java) {
                    protocol.rpc(editConfigRpc(), TestBudget.WALL_CLOCK_TOLERANCE_MS)
                }
            assertEquals(1, e.messageId)
            assertTrue(e.message!!.contains("already is in use"), "设备原因必须原样透出：${e.message}")
            assertEquals("operation-failed", e.errors.single().errorTag)
        }
    }

    @Test
    fun `畸形回复报协议错误而不是当成成功`() {
        val device = ScriptedNetconfDevice(responder = { _ -> "<rpc-reply><data>未闭合" })
        withSession(device) { protocol ->
            assertThrows(NetconfProtocolException::class.java) {
                protocol.rpc(getRpc(), TestBudget.WALL_CLOCK_TOLERANCE_MS)
            }
        }
    }

    // ========================================================================
    // 4. 写路径的报文形态（§4.6）
    // ========================================================================

    @Test
    fun `confirmed-commit 发出去的是空 confirmed 元素`() {
        val device = ScriptedNetconfDevice()
        withSession(device) { protocol ->
            protocol.rpc(commitConfirmedRpc(), TestBudget.WALL_CLOCK_TOLERANCE_MS)
            val sent = device.receivedRpcs.single().xml
            assertTrue(sent.contains("<confirmed/>"), "§4.6 实测：必须空 <confirmed/>：$sent")
            assertFalse(
                sent.contains("<confirmed>true</confirmed>"),
                "写 true 会报 Invalid empty value length 4",
            )
            assertEquals("commit", device.receivedRpcs.single().operation)
        }
    }

    @Test
    fun `edit-config 的目标是 candidate 而不是 running`() {
        val device = ScriptedNetconfDevice()
        withSession(device) { protocol ->
            protocol.rpc(editConfigRpc(), TestBudget.WALL_CLOCK_TOLERANCE_MS)
            val sent = device.receivedRpcs.single().xml
            assertTrue(
                sent.contains("<target><candidate/></target>"),
                "§4.6：禁止直接写 running：$sent",
            )
            assertFalse(sent.contains("<running/>"))
        }
    }

    // ========================================================================
    // 5. 多字节内容（分块长度必须是字节数）
    // ========================================================================

    @Test
    fun `含中文的回复经分块 framing 也能完整还原`() {
        val data = "<ports><port><name>端口一</name><power>-60.0</power></port></ports>"
        val device =
            ScriptedNetconfDevice(responder = { rpc ->
                ScriptedNetconfDevice.dataReply(rpc.messageId, data)
            })
        withSession(device) { protocol ->
            val reply = protocol.rpc(getRpc(), TestBudget.WALL_CLOCK_TOLERANCE_MS)
            assertTrue(reply.xml.contains("端口一"), "多字节内容必须完整：${reply.xml}")
        }
    }

    // ========================================================================
    // 6. 失败与超时
    // ========================================================================

    @Test
    fun `设备不回时抛出超时异常——而不是一直挂着`() {
        val device = ScriptedNetconfDevice(responder = { _ -> null })
        withSession(device) { protocol ->
            val e =
                assertThrows(NetconfTimeoutException::class.java) {
                    // ⚠️ 这条用例的判据**就是**"超时会发生"，故用短超时（见 TestBudget）。
                    protocol.rpc(getRpc(), TestBudget.TIMEOUT_IS_THE_CRITERION_MS)
                }
            assertTrue(e.message!!.contains("超时"), e.message!!)
        }
    }

    @Test
    fun `设备关闭会话时等待方立刻得到明确异常`() {
        val device = ScriptedNetconfDevice(responder = { _ -> null })
        val protocol = NetconfSessionProtocol(device.clientInput, device.clientOutput)
        protocol.open(TestBudget.WALL_CLOCK_TOLERANCE_MS)
        try {
            device.close()
            val e =
                assertThrows(NetconfTransportException::class.java) {
                    protocol.rpc(getRpc(), TestBudget.WALL_CLOCK_TOLERANCE_MS)
                }
            assertTrue(e.message!!.contains("关闭") || e.message!!.contains("失败"), e.message!!)
        } finally {
            protocol.close()
        }
    }
}
