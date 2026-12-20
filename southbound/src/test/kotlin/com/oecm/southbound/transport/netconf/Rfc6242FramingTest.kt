/*
 * OECM — southbound / transport / netconf
 * RFC6242 chunked framing 编解码单测（不依赖对端）
 *
 * ⚠️ 【本文件为什么可以完全没有设备/SSH】
 *    §5.1 要求"无设备即可开发"。framing 是纯函数与纯状态机，边界情形全部能用
 *    字节数组构造出来：半块头、跨多次读的超长块、空块、`##` 结束符、一次读多条消息。
 *    这些恰恰是真机上最难复现、也最容易写错的部分——把它们钉在这里，
 *    等 mock-device 落地后的联调测试就只需要验证"SSH 那一层把字节省略"。
 *
 * ⚠️ 【每条断言都做过变异验证】（改坏实现确认变红后还原，见 HANDOFF 的变异表）：
 *    - 把块长度算成**字符数**（`xml.length` 而不是字节数）→ 「中文」那条红；
 *    - 把结束标记写成 `\n#\n` 而不是 `\n##\n` → 结束符那条红；
 *    - 解码器假设"一次喂入即完整块头" → 半块头/跨多次读两条红。
 */
package com.oecm.southbound.transport.netconf

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets

class Rfc6242FramingTest {
    private val utf8 = StandardCharsets.UTF_8

    private fun decodeAll(vararg feeds: ByteArray): List<String> {
        val decoder = ChunkedFramingDecoder()
        feeds.forEach { decoder.feed(it) }
        val out = ArrayList<String>()
        while (true) {
            out.add(decoder.pollMessage() ?: break)
        }
        return out
    }

    // ========================================================================
    // 1. 编码形态
    // ========================================================================

    @Test
    fun `编码形态是 LF hash 长度 LF 块体，并以 LF hash hash LF 结束`() {
        val framed = Rfc6242Framing.encodeMessage("abc")
        assertEquals(
            "\n#3\nabc\n##\n",
            String(framed, StandardCharsets.US_ASCII),
            "RFC6242 的块形态与结束标记：块 = LF '#' size LF data，结束 = LF '##' LF",
        )
    }

    @Test
    fun `块长度是字节数而不是字符数——中文一个字符占 3 字节`() {
        val xml = "<d>中文端口</d>"
        val framed = Rfc6242Framing.encodeMessage(xml)

        val size = Rfc6242Framing.chunkSizes(framed).single()
        assertEquals(xml.toByteArray(utf8).size, size, "块头里的长度必须是字节数")
        // ⚠️ 这条是变异判据：把 length 改成 xml.length（字符数）时，它会红。
        //    中文一个字符 3 字节，二者必然不等；若测试数据只有 ASCII，
        //    这个变异会**存活**（两种算法结果相同），断言就白写了。
        assertNotEquals(xml.length, size, "测试数据必须含多字节字符，否则测不出字节/字符之差")

        assertEquals(xml, decodeAll(framed).single(), "编解码必须可逆")
    }

    @Test
    fun `超长消息按上限切成多块，且块边界落在多字节字符中间也能还原`() {
        // 每个"中"占 3 字节：7 字节的块上限必然把某个字符劈成两半。
        val xml = "<d>" + "中".repeat(200) + "</d>"
        val framed = Rfc6242Framing.encodeMessage(xml, maxChunkBytes = 7)

        val sizes = Rfc6242Framing.chunkSizes(framed)
        assertTrue(sizes.size > 1, "超过上限的消息必须切成多块，实际块数=${sizes.size}")
        assertTrue(sizes.all { it <= 7 }, "每块不得超过上限：$sizes")

        // ⚠️ 块边界允许落在字符中间：接收方先拼字节再整体 UTF-8 解码。
        //    若实现改成"按字符切块"，这条仍可能过；但若解码器对单块做解码，
        //    这里就会得到替换字符 U+FFFD——故断言的是**完整字符串相等**。
        assertEquals(xml, decodeAll(framed).single(), "跨块的多字节字符必须能还原")
    }

    @Test
    fun `空消息也编码为 0 长块加结束标记，解码得到空串`() {
        val framed = Rfc6242Framing.encodeMessage("")
        assertEquals("\n#0\n\n##\n", String(framed, StandardCharsets.US_ASCII))
        assertEquals(listOf(""), decodeAll(framed))
    }

    // ========================================================================
    // 2. 增量解码：真实 TCP/SSH 通道不会"一次读等于一条消息"
    // ========================================================================

    @Test
    fun `超长块跨多次读——每次只喂 1 字节也必须能拼回`() {
        val xml = "<data>" + "x".repeat(1000) + "</data>"
        val framed = Rfc6242Framing.encodeMessage(xml, maxChunkBytes = 64)

        val decoder = ChunkedFramingDecoder()
        // 逐字节喂：这是最苛刻的切分方式，能过就说明状态机真的跨调用保持。
        framed.forEach { b -> decoder.feed(byteArrayOf(b)) }
        assertEquals(xml, decoder.pollMessage())
        assertNull(decoder.pollMessage(), "只应产出一条消息")
    }

    @Test
    fun `半块头——在 LF hash 之后、数字中间断开也要能继续`() {
        // 手工切：`\n#12\n` 被切成 "\n#1" | "2\n" | 块体
        val framed = Rfc6242Framing.encodeMessage("0123456789ab")
        val part1 = framed.copyOfRange(0, 3) // "\n#1"
        val part2 = framed.copyOfRange(3, framed.size)

        val decoder = ChunkedFramingDecoder()
        decoder.feed(part1)
        assertNull(decoder.pollMessage(), "块头未读完不得产出消息")
        decoder.feed(part2)
        assertEquals("0123456789ab", decoder.pollMessage())
    }

    @Test
    fun `半块头——只读到 LF hash 就停下也不得报错`() {
        val decoder = ChunkedFramingDecoder()
        decoder.feed("\n#".toByteArray(StandardCharsets.US_ASCII))
        assertNull(decoder.pollMessage())
        decoder.feed("4\nabcd\n##\n".toByteArray(StandardCharsets.US_ASCII))
        assertEquals("abcd", decoder.pollMessage())
    }

    @Test
    fun `未收到结束标记前不得产出消息——半条消息不能吐给上层`() {
        val xml = "<data>half</data>"
        val framed = Rfc6242Framing.encodeMessage(xml)
        val withoutEnd = framed.copyOfRange(0, framed.size - Rfc6242Framing.END_MARKER.size)

        val decoder = ChunkedFramingDecoder()
        decoder.feed(withoutEnd)
        assertNull(decoder.pollMessage(), "结束标记之前不得产出消息（否则上层会解析半条 XML）")
        decoder.feed(Rfc6242Framing.END_MARKER)
        assertEquals(xml, decoder.pollMessage())
    }

    @Test
    fun `一次读里到达多条消息时逐条取出`() {
        val a = Rfc6242Framing.encodeMessage("<a/>")
        val b = Rfc6242Framing.encodeMessage("中")
        val decoder = ChunkedFramingDecoder()
        decoder.feed(a + b)
        assertEquals("<a/>", decoder.pollMessage())
        assertEquals("中", decoder.pollMessage())
        assertNull(decoder.pollMessage())
    }

    @Test
    fun `空块（长度 0）合法且不改变消息内容`() {
        // 真设备在"暂时没有数据"时会发 0 长块；把它当成结束标记会让消息被误判为完整。
        val decoder = ChunkedFramingDecoder()
        decoder.feed("\n#0\n".toByteArray(StandardCharsets.US_ASCII))
        decoder.feed("\n#5\nhello\n".toByteArray(StandardCharsets.US_ASCII))
        decoder.feed("\n#0\n".toByteArray(StandardCharsets.US_ASCII))
        decoder.feed(Rfc6242Framing.END_MARKER)
        assertEquals("hello", decoder.pollMessage())
    }

    @Test
    fun `多个块拼成一条消息——不以块为消息边界`() {
        val framed =
            Rfc6242Framing.encodeChunk("<a>".toByteArray(utf8)) +
                Rfc6242Framing.encodeChunk("b".toByteArray(utf8)) +
                Rfc6242Framing.encodeChunk("</a>".toByteArray(utf8)) +
                Rfc6242Framing.END_MARKER
        assertEquals("<a>b</a>", decodeAll(framed).single())
    }

    // ========================================================================
    // 3. 错误路径：坏输入必须报协议错误，不得静默返回半条消息
    // ========================================================================

    @Test
    fun `块大小超过上限时报协议错误而不是继续分配内存`() {
        val decoder = ChunkedFramingDecoder(maxChunkBytes = 1024)
        val e =
            assertThrows(NetconfProtocolException::class.java) {
                decoder.feed("\n#999999999\n".toByteArray(StandardCharsets.US_ASCII))
            }
        assertTrue(e.message!!.contains("上限"), "错误信息要指出上限：${e.message}")
    }

    @Test
    fun `块头里出现非数字时报协议错误`() {
        val decoder = ChunkedFramingDecoder()
        assertThrows(NetconfProtocolException::class.java) {
            decoder.feed("\n#1a\n".toByteArray(StandardCharsets.US_ASCII))
        }
    }

    @Test
    fun `块数据前不是块头时报协议错误`() {
        val decoder = ChunkedFramingDecoder()
        assertThrows(NetconfProtocolException::class.java) {
            decoder.feed("GET / HTTP/1.1\r\n".toByteArray(StandardCharsets.US_ASCII))
        }
    }

    @Test
    fun `结束标记后不是 LF 时报协议错误`() {
        val decoder = ChunkedFramingDecoder()
        assertThrows(NetconfProtocolException::class.java) {
            decoder.feed("\n##X".toByteArray(StandardCharsets.US_ASCII))
        }
    }
}

/**
 * 单条消息的**总量**上限（2026-11-02 审计发现）。
 *
 * 独立成组：验的是"单块合法 ≠ 整条合法"，与编码形态无关。
 */
class ChunkedFramingMessageCapTest {
    @Test
    @DisplayName("★★ 跨 chunk 累计超限 ⇒ 立刻失败（不能一路吃到结束标记）")
    fun `单条消息总量超限立刻失败`() {
        // 每块 1KB（远小于 maxChunkBytes），上限压到 4KB ⇒ 第 5 块必须失败。
        val decoder = ChunkedFramingDecoder(maxChunkBytes = 1024, maxMessageBytes = 4096)
        val chunk = ByteArray(1000) { 'a'.code.toByte() }
        var failed = false
        try {
            repeat(10) {
                decoder.feed(("\n#" + chunk.size + "\n").toByteArray())
                decoder.feed(chunk)
            }
        } catch (e: Throwable) {
            failed = true
            assertTrue(
                (e.message ?: "").contains("上限") || (e.message ?: "").contains("超过"),
                "失败原因必须说清是'累计超限'，实际：" + e.message,
            )
        }
        assertTrue(failed, "10 个 1KB 块（共 10KB）超过 4KB 上限，必须失败而不是无限累积")
    }

    @Test
    @DisplayName("★ 正常报文（小块、总量在上限内）不受影响")
    fun `正常报文仍然解析`() {
        val decoder = ChunkedFramingDecoder(maxChunkBytes = 8, maxMessageBytes = 1024)
        val payload = "<rpc-reply><ok/></rpc-reply>"
        val encoded = Rfc6242Framing.encodeMessage(payload, maxChunkBytes = 8)
        decoder.feed(encoded)
        assertEquals(payload, decoder.pollMessage(), "切块编码后必须原样还原")
    }
}
