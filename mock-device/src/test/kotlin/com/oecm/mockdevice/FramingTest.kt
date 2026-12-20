package com.oecm.mockdevice

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets

/**
 * RFC 6242 §4 framing 的纯函数断言（不需要起服务器）。
 *
 * ⚠️ 为什么这组断言必须存在，而且必须这么细：
 *    framing 是"错了也照样能跑通单条报文"的典型——长度按字符数算，在纯 ASCII 的
 *    `<rpc/>` 上看不出任何差别；少写一个 LF，只有在**跨 chunk 边界**或**对端严格
 *    按 ABNF 解析**时才炸。而一旦炸，症状是"设备返回 malformed XML"，排查方向
 *    会跑偏到 XML 层。故这里对着 ABNF 逐条喂字节，并在收尾做变异验证。
 *
 * ⚠️ 本组断言全部走纯函数入口（[ChunkedFraming] / [ChunkedDecoder] / [EomDecoder]），
 *    与 SSH 无关；起真服务端的那组在 MockDeviceServerTest。
 */
@DisplayName("RFC6242 framing：ABNF 一致性 + 跨读边界")
class FramingTest {
    private fun chunkedOf(
        message: String,
        chunkBytes: Int = ChunkedFraming.DEFAULT_CHUNK_BYTES,
    ) = ChunkedFraming.encode(message, StandardCharsets.UTF_8, chunkBytes)

    /** 把一段字节一条一条喂进去，模拟 TCP 把报文切碎。 */
    private fun feedByteByByte(
        decoder: ChunkedDecoder,
        bytes: ByteArray,
    ): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        for (b in bytes) out += decoder.feed(byteArrayOf(b))
        return out
    }

    @Nested
    @DisplayName("编码：必须是 `\\n#<字节数>\\n<data>` + `\\n##\\n`")
    inner class Encoding {
        @Test
        @DisplayName("RFC 6242 §4.2 的报文形态：`\\n#<len>\\n` 开头、`\\n##\\n` 收尾，len 是字节数")
        fun `wire shape follows the ABNF`() {
            val message = "<rpc/>"
            val encoded = chunkedOf(message)
            val text = String(encoded, StandardCharsets.US_ASCII)

            // 逐字断言，避免"看起来像"：ABNF 是 LF HASH 1*DIGIT LF chunk-data。
            assertEquals("\n#6\n<rpc/>\n##\n", text, "编码结果必须与 ABNF 逐字一致")
            assertTrue(text.startsWith(ChunkedFraming.START))
            assertTrue(text.endsWith(ChunkedFraming.END))
        }

        @Test
        @DisplayName("长度按【字节数】算：含中文时不得按字符数（否则对端读到截断的 XML）")
        fun `length counts bytes not chars`() {
            // “中文” 3 个字符 = 9 字节（UTF-8）；按字符数写会写出 #3，对端立刻断在半个字符上。
            val message = "<name>端口</name>"
            val bytes = message.toByteArray(StandardCharsets.UTF_8)
            val encoded = chunkedOf(message, chunkBytes = 1024)
            val header = "\n#${bytes.size}\n"
            assertEquals(
                header,
                String(encoded.copyOfRange(0, header.length), StandardCharsets.US_ASCII),
                "块头里的长度必须是 UTF-8 字节数 ${bytes.size}（字符数是 ${message.length}）",
            )
            // 长度写错时这条会红：按字符数解码出来的数据比原文短。
            val decoded = ChunkedDecoder().feed(encoded)
            assertEquals(1, decoded.size)
            assertArrayEquals(bytes, decoded[0], "解码结果必须与原始字节逐字节相等")
            assertEquals(message, String(decoded[0], StandardCharsets.UTF_8))
        }

        @Test
        @DisplayName("超长报文按 chunkBytes 切多块，且每块长度都对得上")
        fun `long message is split into well sized chunks`() {
            val message = (1..100).joinToString("") { "<leaf id=\"$it\">值$it</leaf>" }
            val encoded = chunkedOf(message, chunkBytes = 64)
            val text = String(encoded, StandardCharsets.US_ASCII)

            val chunkCount = Regex("\n#[0-9]+\n").findAll(text).count()
            assertTrue(chunkCount > 1, "100 个叶子按 64B 切块应产生多块，实际 $chunkCount 块")
            assertArrayEquals(
                message.toByteArray(StandardCharsets.UTF_8),
                ChunkedDecoder().feed(encoded).single(),
                "多块消息解码后必须完全还原",
            )
        }

        @Test
        @DisplayName("空报文没有合法编码（ABNF 要求 1*chunk）——必须显式报错而不是发个空块")
        fun `empty message cannot be encoded`() {
            val e = assertThrows(IllegalArgumentException::class.java) { ChunkedFraming.encode(ByteArray(0)) }
            assertTrue(e.message!!.contains("1*chunk"), "报错要说清 ABNF 依据，实际：${e.message}")
        }
    }

    @Nested
    @DisplayName("解码：合法输入")
    inner class Decoding {
        @Test
        @DisplayName("chunk-data 里出现 `\\n##\\n` 也必须原样还原（分块是长度制，不是分隔符制）")
        fun `data may contain the end marker`() {
            // 这正是 RFC 6242 换掉 `]]>]]>` 的理由：分隔符可能合法地出现在报文里。
            val message = "<description>含 \n##\n 与 ]]>]]> 的说明</description>"
            val encoded = chunkedOf(message, chunkBytes = 8)
            val decoded = ChunkedDecoder().feed(encoded)
            assertEquals(listOf(message), decoded.map { String(it, StandardCharsets.UTF_8) })
        }

        @Test
        @DisplayName("一次 feed 里的多条报文都要解出来，且顺序不变")
        fun `multiple messages in one feed`() {
            val a = "<rpc message-id=\"1\"/>"
            val b = "<rpc message-id=\"2\"/>"
            val stream = chunkedOf(a) + chunkedOf(b)
            val decoded = ChunkedDecoder().feed(stream).map { String(it, StandardCharsets.UTF_8) }
            assertEquals(listOf(a, b), decoded)
        }

        @Test
        @DisplayName("半个块头也要能续：逐字节喂入与整段喂入结果一致")
        fun `half a chunk header across feeds`() {
            val message = "<rpc message-id=\"7\"><get/></rpc>"
            val encoded = chunkedOf(message, chunkBytes = 5)

            val whole = ChunkedDecoder().feed(encoded)
            val drip = feedByteByByte(ChunkedDecoder(), encoded)
            assertEquals(whole.map { it.toList() }, drip.map { it.toList() }, "逐字节喂入必须解出同一条报文")

            // 更精确地钉住"半个块头"：先喂 `\n#6`（还没有 LF），不得产出任何报文。
            val decoder = ChunkedDecoder()
            assertTrue(decoder.feed("\n#6".toByteArray()).isEmpty(), "块头没读完就不得产出报文")
            assertTrue(decoder.feed("\n<rpc/".toByteArray()).isEmpty(), "chunk-data 只到了一半，不得产出报文")
            assertTrue(decoder.feed(">".toByteArray()).isEmpty(), "消息没收尾（缺 `\\n##\\n`）就不得产出报文")
            assertEquals(
                listOf("<rpc/>"),
                decoder.feed("\n##\n".toByteArray()).map { String(it, StandardCharsets.UTF_8) },
                "补齐结束标记后必须恰好产出这一条",
            )
        }

        @Test
        @DisplayName("结束标记被 TCP 切开（`\\n#6\\n<rpc/>` + `\\n##` + `\\n`）也必须解出")
        fun `end of chunks split across feeds`() {
            val decoder = ChunkedDecoder()
            assertTrue(decoder.feed("\n#6\n<rpc/>".toByteArray()).isEmpty())
            assertTrue(decoder.feed("\n##".toByteArray()).isEmpty())
            assertEquals(
                listOf("<rpc/>"),
                decoder.feed("\n".toByteArray()).map { String(it, StandardCharsets.UTF_8) },
            )
        }

        @Test
        @DisplayName("一条报文解完后，解码器能继续解下一条（状态正确复位）")
        fun `decoder resets between messages`() {
            val decoder = ChunkedDecoder()
            assertEquals(1, decoder.feed(chunkedOf("<a/>")).size)
            assertEquals(1, decoder.feed(chunkedOf("<b/>")).size)
        }
    }

    @Nested
    @DisplayName("解码：非法输入必须报错（RFC 6242 §4.2：关通道，不得跳过）")
    inner class InvalidInput {
        private fun expectFail(
            bytes: ByteArray,
            why: String,
            decoder: ChunkedDecoder = ChunkedDecoder(),
        ) {
            val e = assertThrows(FramingException::class.java) { decoder.feed(bytes) }
            assertTrue(e.message!!.contains("分块 framing 解码失败"), "$why —— 实际：${e.message}")
        }

        @Test
        @DisplayName("`#0` 空块必须被拒（ABNF：DIGIT1 禁前导 0，且 chunk-data = 1*OCTET）")
        fun `zero length chunk is invalid`() {
            // `#0` 在 ABNF 里同时违反两条：首位不得为 0；chunk-data 至少 1 字节。
            // 无论按哪条判，都不能"解出一个空报文"——空报文会让上层把探测字节当 RPC。
            val e = assertThrows(FramingException::class.java) { ChunkedDecoder().feed("\n#0\n\n##\n".toByteArray()) }
            assertTrue(e.message!!.contains("前导 0"), "应命中前导 0 禁令，实际：${e.message}")
        }

        @Test
        @DisplayName("chunk-size 前导 0 非法（ABNF: 1*DIGIT1 0*DIGIT）")
        fun `leading zero in chunk size is invalid`() {
            expectFail("\n#04\n<rpc/>\n##\n".toByteArray(), "前导 0 必须被拒")
        }

        @Test
        @DisplayName("块头缺 `#`、缺 LF 都必须被拒（这正是'少写一个 \\n'的形态）")
        fun `missing hash or LF in header is invalid`() {
            expectFail("#4\n<rpc/>\n##\n".toByteArray(), "块起始缺 LF 必须被拒")
            expectFail("\n#4<rpc/>\n##\n".toByteArray(), "chunk-size 后缺 LF 必须被拒")
        }

        @Test
        @DisplayName("结束标记缺收尾 LF 必须被拒，且此时不得产出报文")
        fun `end of chunks without trailing LF is invalid`() {
            // 块头/块体都合法，只有结束标记少了收尾 LF（`\n##` 后面直接跟了下一条报文的字节）。
            val decoder = ChunkedDecoder()
            val e =
                assertThrows(FramingException::class.java) {
                    decoder.feed("\n#5\n<rpc/\n##".toByteArray() + "x".toByteArray())
                }
            assertTrue(e.message!!.contains("##"), "报错要指向 `\\n##\\n`，实际：${e.message}")
        }

        @Test
        @DisplayName("chunk-size 超过 uint32 上限必须被拒（ABNF：上限 4294967295）")
        fun `chunk size beyond uint32 is rejected`() {
            expectFail("\n#99999999999\n".toByteArray(), "超 uint32 必须立刻拒，不能先分配内存")
        }

        @Test
        @DisplayName("单块超过实现上限必须被拒（不能先 buffer overrun 再说）")
        fun `chunk beyond implementation limit is rejected`() {
            val decoder = ChunkedDecoder(maxChunkBytes = 1024)
            val e = assertThrows(FramingException::class.java) { decoder.feed("\n#2048\n".toByteArray()) }
            assertTrue(e.message!!.contains("上限"), "实际：${e.message}")
        }

        @Test
        @DisplayName("报文超过实现上限必须被拒")
        fun `message beyond implementation limit is rejected`() {
            val decoder = ChunkedDecoder(maxMessageBytes = 16)
            expectFail(
                "\n#16\n0123456789abcdef\n#4\nabcd\n##\n".toByteArray(),
                "两条块拼起来超过 16B 就必须拒，而不是先攒满再说话",
                decoder,
            )
        }
    }

    @Nested
    @DisplayName("EOM（`]]>]]>`）：只用于 hello，且要能把遗留字节交给分块解码器")
    inner class Eom {
        @Test
        @DisplayName("hello + 分隔符能被解出，且分隔符跨 feed 切开也能识别")
        fun `delimited message across feeds`() {
            val hello = "<hello xmlns=\"urn:ietf:params:xml:ns:netconf:base:1.0\"/>"
            val encoded = EomFraming.encode(hello)
            val decoder = EomDecoder()
            val out = mutableListOf<ByteArray>()
            for (b in encoded) out += decoder.feed(byteArrayOf(b))
            assertEquals(listOf(hello), out.map { String(it, StandardCharsets.UTF_8) })
        }

        @Test
        @DisplayName("hello 与第一条分块 RPC 同段到达时，遗留字节必须可交棒（否则被静默吞掉）")
        fun `leftover bytes can be handed over to the chunked decoder`() {
            val hello = "<hello/>"
            val rpc = "<rpc message-id=\"1\"><get/></rpc>"
            val decoder = EomDecoder()
            val messages = decoder.feed(EomFraming.encode(hello) + chunkedOf(rpc))

            assertEquals(listOf(hello), messages.map { String(it, StandardCharsets.UTF_8) })
            val leftover = decoder.drainPending()
            assertEquals(chunkedOf(rpc).size, leftover.size, "遗留的正是那条分块报文")
            assertEquals(
                listOf(rpc),
                ChunkedDecoder().feed(leftover).map { String(it, StandardCharsets.UTF_8) },
                "交棒后必须能解出该 RPC",
            )
        }

        @Test
        @DisplayName("空白包夹的报文会被去掉首尾空白，避免把报文两侧的换行带进 XML")
        fun `surrounding whitespace is trimmed`() {
            val decoder = EomDecoder()
            val out = decoder.feed("\n\n<hello/>\n]]>]]>".toByteArray())
            assertEquals(listOf("<hello/>"), out.map { String(it, StandardCharsets.UTF_8) })
        }
    }
}
