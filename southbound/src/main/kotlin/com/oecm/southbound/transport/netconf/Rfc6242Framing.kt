/*
 * OECM — southbound / transport / netconf
 * RFC6242 chunked framing 编解码（§8）
 *
 * 报文形态（RFC 6242 §4.2）：
 *      chunk          = LF "#" chunk-size LF chunk-data
 *      end-of-chunks  = LF "##" LF
 * 一条消息 = 若干 chunk 的 chunk-data **顺序拼接**，最后由 end-of-chunks 收尾。
 *
 * ⚠️⚠️ 【chunk-size 是**字节数**，不是字符数】
 *    这是本文件最要紧的一条事实。设备回复的 `input-power` 等叶值可能含非 ASCII
 *    内容（本项目的 fixture 里就有中文注释与全角符号），中文一个字符占 3 字节。
 *    把 size 算成字符串 length 会让设备按错误的偏移切分字节流——
 *    症状是 XML 解析在**下一个报文**才炸，且错误位置与真实原因毫无关系。
 *    故：编码用 `ByteArray.size`，解码按字节计数（见 ChunkedFramingDecoder）。
 *
 * ⚠️ 【为什么编解码是纯函数/纯状态机，而不是揉进 SSH 会话】
 *    §5.1 要求"无设备即可开发"：framing 的边界情形（半块头、跨多次读的超长块、
 *    空块、`##` 结束符）全部能用字节数组单测覆盖，不需要真机、不需要 SSH。
 *    把 IO 与协议分离开，才能让这批断言存在——而它们恰恰是最容易写错的部分。
 *
 * ⚠️ 【分块边界可以落在多字节字符中间】：chunk-data 是**字节**流，
 *    接收方先按 size 拼回完整字节序列，再整体做 UTF-8 解码（见 encodeMessage 的注释）。
 *    故解码器不得对单个 chunk 做字符串解码。
 */
package com.oecm.southbound.transport.netconf

import java.io.ByteArrayOutputStream

/**
 * RFC6242 framing 的编码端。
 *
 * 解码端是 [ChunkedFramingDecoder]（有状态：一次读到的字节可能只有半个块头）。
 */
object Rfc6242Framing {
    private const val LF: Byte = 0x0A
    private const val HASH: Byte = 0x23

    /** 结束标记 `\n##\n`（RFC6242 的 end-of-chunks）。 */
    val END_MARKER: ByteArray = byteArrayOf(LF, HASH, HASH, LF)

    /**
     * 默认单块上限。
     *
     * ⚠️ 8KB 的选择依据：本层发出去的都是**请求**（get / edit-config），
     *    实测报文都在 1KB 量级；分块小一点对端兼容性更好。
     *    设备回来的**全量 get 响应约 652KB**（§4.8 实测），那个方向是设备决定分块大小，
     *    与这里的值无关——解码器的上限另有 [ChunkedFramingDecoder] 的 maxChunkBytes 守护。
     */
    const val DEFAULT_CHUNK_BYTES: Int = 8 * 1024

    /**
     * 编码单个 chunk（块头 + 块体）。
     *
     * @param chunk 数据源
     * @param offset 起始偏移
     * @param length 长度（**字节数**，直接写进块头）
     */
    fun encodeChunk(
        chunk: ByteArray,
        offset: Int = 0,
        length: Int = chunk.size,
    ): ByteArray {
        require(offset >= 0 && length >= 0 && offset + length <= chunk.size) {
            "encodeChunk 参数越界：offset=$offset length=$length size=${chunk.size}"
        }
        // 块头用 US-ASCII：块头里只有 LF / '#' / 数字，ASCII 与 UTF-8 同字节，
        // 但显式写 ASCII 是为了让"块头绝不含多字节字符"这一点在代码里可见。
        val header = "\n#$length\n".toByteArray(Charsets.US_ASCII)
        val out = ByteArray(header.size + length)
        header.copyInto(out)
        chunk.copyInto(out, destinationOffset = header.size, startIndex = offset, endIndex = offset + length)
        return out
    }

    /**
     * 把一条完整消息编码为 chunked framing（含结束标记）。
     *
     * ⚠️ 分块可以落在**多字节字符中间**：RFC6242 的 chunk-data 是字节流，
     *    接收方先把所有 chunk 拼回完整字节序列再解码。这也是为什么本函数吃
     *    `ByteArray` 而不是 `String`——按字符切块会引入"块边界必须在字符边界"
     *    这一**协议里并不存在**的约束，且实现者极易顺手写成 `substring`（按字符）。
     */
    fun encodeMessage(
        payload: ByteArray,
        maxChunkBytes: Int = DEFAULT_CHUNK_BYTES,
    ): ByteArray {
        require(maxChunkBytes > 0) { "maxChunkBytes 必须为正：$maxChunkBytes" }
        val out = ByteArrayOutputStream(payload.size + 16)
        var off = 0
        // 空消息也要发一个 0 长块：否则接收方会认为"消息还没开始"。
        // （NETCONF 的报文不会是空的，但 framing 层的空消息语义要自洽。）
        if (payload.isEmpty()) {
            out.write(encodeChunk(payload, 0, 0))
        } else {
            while (off < payload.size) {
                val n = minOf(maxChunkBytes, payload.size - off)
                out.write(encodeChunk(payload, off, n))
                off += n
            }
        }
        out.write(END_MARKER)
        return out.toByteArray()
    }

    /** 便捷重载：UTF-8 编码后分块。 */
    fun encodeMessage(
        xml: String,
        maxChunkBytes: Int = DEFAULT_CHUNK_BYTES,
    ): ByteArray = encodeMessage(xml.toByteArray(Charsets.UTF_8), maxChunkBytes)

    // 供测试与诊断：把一条消息的**块大小序列**解出来（不依赖解码器）。
    // ⚠️ 存在的理由：断言"分块是按字节切的"最直接的方式就是看块头里的数字。
    internal fun chunkSizes(framed: ByteArray): List<Int> {
        val sizes = ArrayList<Int>()
        var i = 0
        while (i < framed.size) {
            if (framed[i] != LF || i + 1 >= framed.size || framed[i + 1] != HASH) {
                error("非法 framing：偏移 $i 处不是块头（应为 LF '#'）")
            }
            i += 2
            if (i < framed.size && framed[i] == HASH) { // end-of-chunks
                if (i + 1 >= framed.size || framed[i + 1] != LF) error("非法 framing：结束标记不完整")
                return sizes
            }
            val start = i
            while (i < framed.size && framed[i] != LF) i++
            if (i >= framed.size) error("非法 framing：块头未以 LF 结束")
            val size =
                String(framed, start, i - start, Charsets.US_ASCII).toIntOrNull()
                    ?: error("非法 framing：块大小不是十进制数")
            sizes.add(size)
            i += 1 + size
        }
        error("非法 framing：缺少结束标记")
    }
}

/** framing / 协议状态机层面的错误（与"设备拒绝了 RPC"区分开）。 */
class NetconfProtocolException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * RFC6242 chunked framing 的**增量解码器**。
 *
 * ⚠️⚠️ 【为什么是增量的，而不是"读满一条消息再解"】
 *    TCP/SSH 通道是字节流，**没有任何**"一次 read 恰好等于一条消息"的保证：
 *      - 半个块头（只读到 `\n#12`）——必须留着等下一批字节；
 *      - 一个块跨多次 read（652KB 的全量 get 响应）；
 *      - 一次 read 里含**多条**消息（设备抖动时会把两个回复连着发）。
 *    任何"假设一次读=一条消息"的实现都会在真机上偶发失败，且无法在本地复现。
 *
 * ⚠️ 本类**不是线程安全的**：约定只由读线程访问（见 NetconfSessionProtocol 的读线程）。
 *    这样解码热路径上没有锁，也不会出现"半条消息被两个线程各解一半"。
 *
 * @param maxChunkBytes 单块上限。超限**直接报协议错误**而不是继续分配内存：
 *        块大小来自对端字节流，无上限等于让对方决定我们的内存占用。
 */
class ChunkedFramingDecoder(
    private val maxChunkBytes: Int = 64 * 1024 * 1024,
    /**
     * **单条消息**的总字节上限（跨 chunk 累加）。
     *
     * ⚠️⚠️ 只限制单块大小是不够的：对端可以把一条消息切成任意多个"合法的小块"，
     *    内容持续累积在 [message] 里，直到结束标记前都不会触发任何限制。
     *    恶意或故障设备因此可以让我们一路吃内存（2026-11-02 审计发现）。
     *    ⚠️ 取值与 [maxChunkBytes] 同量级：本条只防"无限累积"，
     *       不改变任何正常报文的解析（真机 components 应答约 652KB）。
     */
    private val maxMessageBytes: Int = 64 * 1024 * 1024,
) : MessageFramingDecoder {
    private enum class State { EXPECT_LF_OR_HASH, SIZE_OR_END, SIZE_DIGITS, BODY, END_EXPECT_LF }

    private var state = State.EXPECT_LF_OR_HASH

    /** 未消费的输入字节（`start` 之前的是已消费的）。 */
    private var buf = ByteArray(4096)
    private var start = 0
    private var end = 0

    /** 当前消息已收的块体字节（跨块、跨 read 累积）。 */
    private var message = ByteArrayOutputStream()

    private var chunkRemaining = 0
    private val digits = StringBuilder()

    /** 已解出的完整消息（按到达顺序）。 */
    private val completed = ArrayDeque<ByteArray>()

    /** 缓冲区里是否还有未消费的输入（诊断用）。 */
    val hasPendingInput: Boolean get() = start < end

    /**
     * 喂入一段字节并尽量推进状态机。
     *
     * ⚠️ 允许一次喂入任意切分的字节（含 1 字节）：状态机必须能跨调用继续。
     *    这也正是"半块头"与"超长块跨多次读"两个用例的存在意义。
     */
    override fun feed(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) {
            "feed 参数越界：offset=$offset length=$length size=${bytes.size}"
        }
        push(bytes, offset, length)
        drain()
    }

    /** 取出下一条完整消息的**原始字节**（未做字符解码）；没有则 null。 */
    override fun pollMessageBytes(): ByteArray? = completed.removeFirstOrNull()

    /** 取出下一条完整消息（UTF-8 解码）。没有则 null。 */
    override fun pollMessage(): String? = pollMessageBytes()?.toString(Charsets.UTF_8)

    private fun push(
        src: ByteArray,
        off: Int,
        len: Int,
    ) {
        ensure(len)
        System.arraycopy(src, off, buf, end, len)
        end += len
    }

    private fun ensure(len: Int) {
        if (end + len <= buf.size) return
        // 先把已消费的部分丢掉，再决定是否扩容——否则长时间会话的缓冲区只增不减。
        val live = end - start
        if (live + len <= buf.size) {
            System.arraycopy(buf, start, buf, 0, live)
        } else {
            var cap = buf.size
            while (cap < live + len) cap *= 2
            val bigger = ByteArray(cap)
            System.arraycopy(buf, start, bigger, 0, live)
            buf = bigger
        }
        start = 0
        end = live
    }

    /**
     * 把状态机推到"当前输入已不足以继续"为止。
     *
     * ⚠️⚠️ 【为什么是"有进展才继续"，而不是 `while (true) + 各状态自己 return`】
     *    后者有一个致命的失效模式：**只要有一个状态在"输入不足"时忘了 return，
     *    外层 `while (true)` 就会空转——进程挂死、没有任何输出**。
     *    这不是假设：本实现最初就是这样，一次喂 1 字节的用例让整个测试 JVM 挂住，
     *    构建既不失败也不结束（表现为 CI 超时），排查成本极高。
     *
     *    改成"每步返回是否推进"后，**在结构上不可能死循环**：
     *    任何状态一旦没有可消费的字节就返回 false，循环立即结束。
     *    于是同类缺陷的表现从"挂死"变成"消息解不出来"——而那是**会变红**的断言。
     */
    private fun drain() {
        while (step()) {
            // 循环直到某一步没有推进（没有任何可消费的输入）
        }
    }

    /**
     * 推进一步状态机。
     *
     * ⚠️ 每个分支的返回值必须是"**这一步真的消费了字节**"，而不是"这段代码跑过了"。
     *    这是本类免疫死循环的关键：若某个状态在输入不足时仍然返回 true，
     *    `drain()` 就会空转——而漏掉一个 `if (start >= end) return false`
     *    正是最容易犯的错。故这里统一用"起始位置是否前进"来判断，而不是靠纪律。
     *
     * @return true = 消费了字节（还可能继续推进）；false = 输入不足，等下一次 feed
     */
    private fun step(): Boolean {
        val before = start
        return when (state) {
            State.EXPECT_LF_OR_HASH -> {
                if (start >= end) return false
                val b = buf[start]
                when (b) {
                    // 块之间的 LF 是被消费掉的（块头自身以 LF 开头）
                    0x0A.toByte() -> start++
                    0x23.toByte() -> {
                        start++
                        state = State.SIZE_OR_END
                    }
                    else -> fail("块头应以 LF '#' 开始，实际首字节 0x${hex(b)}")
                }
                start > before
            }

            State.SIZE_OR_END -> {
                if (start >= end) return false
                val b = buf[start]
                when {
                    0x23.toByte() == b -> {
                        start++
                        state = State.END_EXPECT_LF
                    }
                    b in 0x30..0x39 -> {
                        digits.setLength(0)
                        digits.append(b.toInt().toChar())
                        start++
                        state = State.SIZE_DIGITS
                    }
                    else -> fail("块大小应为十进制数字或 '#'（结束标记），实际 0x${hex(b)}")
                }
                start > before
            }

            State.SIZE_DIGITS -> {
                // digits 是**跨 feed 保留**的："数字只读到一半"是正常状态而非错误。
                if (start >= end) return false
                while (start < end) {
                    val b = buf[start]
                    if (b == 0x0A.toByte()) {
                        start++
                        val size =
                            digits.toString().toIntOrNull()
                                ?: fail("块大小不是合法十进制数：'$digits'")
                        if (size > maxChunkBytes) {
                            fail("块大小 $size 超过上限 $maxChunkBytes（对端异常或非 framing 数据）")
                        }
                        digits.setLength(0)
                        if (size == 0) {
                            // 空块：合法的 chunk-data 长度 0。消息内容不变，继续等下一块。
                            state = State.EXPECT_LF_OR_HASH
                        } else {
                            chunkRemaining = size
                            state = State.BODY
                        }
                        return true
                    }
                    if (b !in 0x30..0x39) fail("块大小里出现非数字字节 0x${hex(b)}")
                    digits.append(b.toInt().toChar())
                    start++
                }
                // 数字过长（远超 Int）在 toIntOrNull 处报错，不会无限增长。
                if (digits.length > 12) fail("块大小数字过长：'$digits'")
                start > before
            }

            State.BODY -> {
                val avail = end - start
                if (avail <= 0) return false
                val take = minOf(avail, chunkRemaining)
                if (take <= 0) return false // 理论上不可达（size==0 已在 SIZE_DIGITS 分支处理）
                // ★ 跨 chunk 的**总量**上限：单块合法 ≠ 整条合法（见构造参数的说明）。
                if (message.size().toLong() + take > maxMessageBytes) {
                    fail(
                        "单条消息累计超过上限 $maxMessageBytes 字节（已收到 ${message.size()} + $take）：" +
                            "对端在发一条永不结束的消息，按异常处理并关闭会话",
                    )
                }
                message.write(buf, start, take)
                start += take
                chunkRemaining -= take
                if (chunkRemaining == 0) state = State.EXPECT_LF_OR_HASH
                true
            }

            State.END_EXPECT_LF -> {
                if (start >= end) return false
                if (buf[start] != 0x0A.toByte()) {
                    fail("结束标记 '##' 之后应为 LF，实际 0x${hex(buf[start])}")
                }
                start++
                completed.add(message.toByteArray())
                message = ByteArrayOutputStream()
                state = State.EXPECT_LF_OR_HASH
                start > before
            }
        }
    }

    private fun hex(b: Byte): String = "%02X".format(b)

    private fun fail(reason: String): Nothing =
        throw NetconfProtocolException(
            "RFC6242 framing 解码失败：$reason（状态=$state，" +
                "已收块体=${message.size()}B，未消费输入=${end - start}B）",
        )
}
