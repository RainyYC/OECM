/*
 * OECM — mock-device / framing
 * RFC 6242 §4 的两种 framing 的**纯函数**编解码。
 *
 * 为什么单独一个文件、且不碰任何 IO：
 *   分块长度算错（字符数 vs 字节数）、少写一个 LF、把结束标记写成 `##` 而不是
 *   `\n##\n` —— 这三类错误在"跑一遍端到端"里几乎看不出来（只有在跨 chunk 边界、
 *   或报文含多字节字符时才暴露）。把它们做成纯函数状态机后，可以对着 ABNF
 *   逐条喂字节断言，**并且**能做变异验证（改坏一行，断言必须变红）。
 *
 * RFC 6242 §4.2 的 ABNF（本文件严格照此实现，不照"我印象中的格式"）：
 *
 *     Chunked-Message = 1*chunk end-of-chunks
 *     chunk           = LF HASH chunk-size LF chunk-data
 *     chunk-size      = 1*DIGIT1 0*DIGIT          ; 首位不得为 0，上限 4294967295
 *     chunk-data      = 1*OCTET                   ; 至少 1 字节 => `#0` 非法
 *     end-of-chunks   = LF HASH HASH LF           ; 即 `\n##\n`
 *
 *   ⚠️ 注意 `chunk` 以 LF 开头：所以一条报文长成 `\n#<len>\n<data>...\n##\n`。
 *      任务书里写的 `\n#<len>\n<chunk>` + `\n##\n` 与 ABNF 一致。
 *
 * 另一种 framing 是 RFC 6242 §4.3 的 `]]>]]>`（EOM）。它**只**用于 hello
 * 交换阶段：hello 后双方各自发 `]]>]]>`，若双方都通告 base:1.1 才切到分块。
 * 报文的 framing 由协商决定，所以两种解码器都要有，且解码器必须支持
 * "一次只喂半个块头"（TCP 不保证消息边界）。
 */
package com.oecm.mockdevice

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/**
 * framing 层协议错误。
 *
 * ⚠️ RFC 6242 §4.2 末段：解码失败时对端 MUST 关闭 SSH 通道（不得"跳过坏块继续"）。
 *    故服务端捕获它之后的唯一正确动作是关通道，而不是回一条 rpc-error。
 */
class FramingException(
    message: String,
) : Exception(message)

/** RFC 6242 §4.3 的 end-of-message framing（`]]>]]>`），仅用于 hello 阶段。 */
object EomFraming {
    /** 兼容 framing 的消息分隔符。 */
    const val DELIMITER: String = "]]>]]>"
    internal val DELIMITER_BYTES = DELIMITER.toByteArray(StandardCharsets.US_ASCII)

    /** 给报文补上 `]]>]]>`。hello 必须用它收尾（§4.1）。 */
    fun encode(
        message: String,
        charset: Charset = StandardCharsets.UTF_8,
    ): ByteArray = encode(message.toByteArray(charset))

    fun encode(message: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(message.size + DELIMITER_BYTES.size)
        out.write(message)
        out.write(DELIMITER_BYTES)
        return out.toByteArray()
    }

    fun write(
        message: ByteArray,
        out: OutputStream,
    ) {
        out.write(message)
        out.write(DELIMITER_BYTES)
        out.flush()
    }
}

/**
 * EOM（`]]>]]>`）增量解码器。
 *
 * 只用于 hello：RFC 6242 §4.1 规定 hello 必须用 EOM 收尾，之后才可能切到分块。
 * 因为要把"协商前遗留的半条报文"交给分块解码器，所以提供 [drainPending]。
 */
class EomDecoder(
    private val maxMessageBytes: Int = NetconfFraming.DEFAULT_MAX_MESSAGE_BYTES,
) {
    private val pending = ByteArrayOutputStream()

    /**
     * 喂入一段字节，返回**完整**报文（已去掉分隔符、已去掉首尾空白）。
     * 不完整的报文留在内部缓冲，等下次 [feed] —— 分隔符可能被 TCP 切成两段。
     */
    fun feed(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): List<ByteArray> {
        pending.write(bytes, offset, length)
        if (pending.size() > maxMessageBytes) {
            throw FramingException(
                "EOM 缓冲超过上限 ${maxMessageBytes}B（分隔符未出现）：可能对端用了分块 framing",
            )
        }
        val all = pending.toByteArray()
        val result = mutableListOf<ByteArray>()
        var start = 0
        while (true) {
            val at = indexOfDelimiter(all, start)
            if (at < 0) break
            val message = trimAsciiWhitespace(all, start, at)
            // 空报文（连续两个分隔符）不产出，避免把探测字节当成 RPC。
            if (message.isNotEmpty()) result += message
            start = at + EomFraming.DELIMITER.length
        }
        pending.reset()
        if (start < all.size) pending.write(all, start, all.size - start)
        return result
    }

    /**
     * 取走尚未成报文的字节（清空缓冲）。
     *
     * 用途：hello 阶段结束、切到分块 framing 的那一刻，缓冲区里可能已经躺着
     * 后续分块报文的前几个字节（客户端把 hello 与第一条 RPC 一起发）。
     * 那些字节必须原样交给 [ChunkedDecoder]，否则会被静默吞掉。
     */
    fun drainPending(): ByteArray {
        val rest = pending.toByteArray()
        pending.reset()
        return rest
    }

    fun reset() = pending.reset()

    private fun indexOfDelimiter(
        buf: ByteArray,
        from: Int,
    ): Int {
        val d = EomFraming.DELIMITER_BYTES
        outer@ for (i in from..buf.size - d.size) {
            for (j in d.indices) if (buf[i + j] != d[j]) continue@outer
            return i
        }
        return -1
    }
}

/** RFC 6242 §4.2 的分块 framing：编码 + 增量解码。 */
object ChunkedFraming {
    /** 编码时的默认分块大小（解码端不关心，只是别把一条大报文塞进一个块）。 */
    const val DEFAULT_CHUNK_BYTES: Int = 16 * 1024

    val START: String = "\n#"
    val END: String = "\n##\n"

    /**
     * 按 ABNF 把一条报文切成 `\n#<len>\n<data>` 序列，并以 `\n##\n` 收尾。
     *
     * ⚠️ `<len>` 是**字节数**，不是字符数 —— 报文里有中文（设备名/描述）时两者不等，
     *    按字符数写会让对端读到一个被截断的 XML（然后报 malformed，且极难定位）。
     */
    fun encode(
        message: String,
        charset: Charset = StandardCharsets.UTF_8,
        chunkBytes: Int = DEFAULT_CHUNK_BYTES,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        write(message.toByteArray(charset), out, chunkBytes)
        return out.toByteArray()
    }

    fun encode(
        message: ByteArray,
        chunkBytes: Int = DEFAULT_CHUNK_BYTES,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        write(message, out, chunkBytes)
        return out.toByteArray()
    }

    /**
     * 直接写向输出流（避免为一条 652KB 的 get 回复再复制一份）。
     *
     * @throws IllegalArgumentException 空报文：ABNF 要求 `1*chunk`，空消息无合法编码。
     */
    fun write(
        message: ByteArray,
        out: OutputStream,
        chunkBytes: Int = DEFAULT_CHUNK_BYTES,
    ) {
        require(chunkBytes > 0) { "chunkBytes 必须为正：$chunkBytes" }
        require(message.isNotEmpty()) {
            "空报文没有合法的分块编码（ABNF 要求 1*chunk）；" +
                "要发空内容请发一个真正的 XML 文档"
        }
        var offset = 0
        while (offset < message.size) {
            val n = minOf(chunkBytes, message.size - offset)
            out.write(NetconfFraming.LF)
            out.write(NetconfFraming.HASH)
            out.write(n.toString().toByteArray(StandardCharsets.US_ASCII))
            out.write(NetconfFraming.LF)
            out.write(message, offset, n)
            offset += n
        }
        out.write(NetconfFraming.LF)
        out.write(NetconfFraming.HASH)
        out.write(NetconfFraming.HASH)
        out.write(NetconfFraming.LF)
        out.flush()
    }
}

/** framing 层的公共常量。 */
object NetconfFraming {
    const val LF: Int = 0x0A
    const val HASH: Int = 0x23

    /** RFC 6242 §4.2：chunk-size 上限 4294967295。 */
    const val MAX_CHUNK_SIZE: Long = 4_294_967_295L

    /** 单块上限（本实现自设的防御值，不是协议值）。 */
    const val DEFAULT_MAX_CHUNK_BYTES: Long = 16L * 1024 * 1024

    /** 单条报文上限（本实现自设的防御值）。 */
    const val DEFAULT_MAX_MESSAGE_BYTES: Int = 64 * 1024 * 1024
}

/**
 * 分块 framing 的增量解码器（RFC 6242 §4.2）。
 *
 * 设计要点：
 *  - **纯状态机**：只吃字节、吐完整报文，不碰 socket。可直接对着 ABNF 做单测。
 *  - **跨 feed 保持状态**：`\n#4` 与 `\n<rpc` 分两次到达也必须解出同一条报文。
 *  - **不做缓冲放大**：越界长度由 [maxChunkBytes] / [maxMessageBytes] 挡住
 *    （ABNF 注释明确要求"MUST ensure they are not vulnerable for a buffer overrun"）。
 */
class ChunkedDecoder(
    private val maxChunkBytes: Long = NetconfFraming.DEFAULT_MAX_CHUNK_BYTES,
    private val maxMessageBytes: Int = NetconfFraming.DEFAULT_MAX_MESSAGE_BYTES,
) {
    private enum class State {
        /** 等待下一块的起始 LF。 */
        EXPECT_LF,

        /** 已吃掉 LF，等待 `#`。 */
        EXPECT_HASH,

        /** 已吃掉 `\n#`：下一位要么是 `#`（结束标记），要么是非零数字。 */
        AFTER_HASH,

        /** 正在读 chunk-size 的十进制数字。 */
        CHUNK_SIZE,

        /** 正在读满 chunk-size 个字节。 */
        CHUNK_DATA,

        /** 已读到 `\n##`，等待收尾的那个 LF。 */
        END_LF,
    }

    private var state = State.EXPECT_LF
    private var chunkSize = 0L
    private var digits = 0
    private var remaining = 0L
    private val message = ByteArrayOutputStream()
    private val completed = mutableListOf<ByteArray>()

    /** 喂入字节，返回**本段中新完成**的报文（可能 0 条、也可能多条）。 */
    fun feed(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): List<ByteArray> {
        completed.clear()
        var i = offset
        val end = offset + length
        while (i < end) {
            val b = bytes[i].toInt() and 0xFF
            when (state) {
                State.EXPECT_LF -> {
                    if (b != NetconfFraming.LF) fail("块起始必须是 LF(0x0A)，收到 0x${hex(b)}")
                    state = State.EXPECT_HASH
                    i++
                }

                State.EXPECT_HASH -> {
                    if (b != NetconfFraming.HASH) fail("\\n 之后必须是 #，收到 0x${hex(b)}")
                    state = State.AFTER_HASH
                    i++
                }

                State.AFTER_HASH -> {
                    when {
                        b == NetconfFraming.HASH -> state = State.END_LF
                        b in 0x31..0x39 -> { // DIGIT1：首位不得为 0
                            digits = 1
                            chunkSize = (b - 0x30).toLong()
                            state = State.CHUNK_SIZE
                        }

                        b == 0x30 -> fail("chunk-size 不得有前导 0（ABNF: 1*DIGIT1 0*DIGIT）")
                        else -> fail("非法 chunk-size 起始字节 0x${hex(b)}")
                    }
                    i++
                }

                State.CHUNK_SIZE -> {
                    when (b) {
                        in 0x30..0x39 -> {
                            digits++
                            chunkSize = chunkSize * 10 + (b - 0x30)
                            if (digits > 10 || chunkSize > NetconfFraming.MAX_CHUNK_SIZE) {
                                fail("chunk-size 超上限 4294967295")
                            }
                            i++
                        }

                        NetconfFraming.LF -> {
                            if (chunkSize > maxChunkBytes) {
                                fail("单块 $chunkSize 字节超过本实现上限 $maxChunkBytes")
                            }
                            if (chunkSize == 0L) fail("chunk-data 至少 1 字节，#0 非法")
                            remaining = chunkSize
                            state = State.CHUNK_DATA
                            i++
                        }

                        else -> fail("chunk-size 之后必须是 LF，收到 0x${hex(b)}")
                    }
                }

                State.CHUNK_DATA -> {
                    val n = minOf(remaining, (end - i).toLong()).toInt()
                    message.write(bytes, i, n)
                    if (message.size() > maxMessageBytes) {
                        fail("单条报文超过上限 $maxMessageBytes 字节")
                    }
                    remaining -= n
                    i += n
                    if (remaining == 0L) state = State.EXPECT_LF
                }

                State.END_LF -> {
                    if (b != NetconfFraming.LF) fail("结束标记必须写成 \\n##\\n，缺收尾 LF")
                    completed += message.toByteArray()
                    message.reset()
                    // 复位：下一条报文又是从 `\n#` 开始。
                    chunkSize = 0
                    digits = 0
                    state = State.EXPECT_LF
                    i++
                }
            }
        }
        return completed.toList()
    }

    /** 清空状态（新会话开始时用）。 */
    fun reset() {
        state = State.EXPECT_LF
        chunkSize = 0
        digits = 0
        remaining = 0
        message.reset()
        completed.clear()
    }

    private fun fail(reason: String): Nothing = throw FramingException("分块 framing 解码失败：$reason")

    private fun hex(b: Int) = "%02x".format(b)
}

/** 去掉首尾 ASCII 空白（报文两侧的换行不属于 XML 文档内容）。 */
internal fun trimAsciiWhitespace(
    buf: ByteArray,
    from: Int,
    until: Int,
): ByteArray {
    var s = from
    var e = until
    while (s < e && isAsciiWhitespace(buf[s])) s++
    while (e > s && isAsciiWhitespace(buf[e - 1])) e--
    return buf.copyOfRange(s, e)
}

private fun isAsciiWhitespace(b: Byte): Boolean {
    val v = b.toInt() and 0xFF
    return v == 0x20 || v == 0x09 || v == 0x0A || v == 0x0D
}
