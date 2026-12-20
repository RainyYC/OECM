/*
 * OECM — southbound / transport / netconf
 * 两种 framing 的公共抽象与协商（RFC6242 §4）
 *
 * NETCONF 在 wire 上有**两套** framing，且用哪一套是**协商**出来的：
 *   - `]]>]]>`（EOM，RFC6242 §4.3）：NETCONF 1.0 的 framing
 *   - `\n#<len>\n<chunk>` + `\n##\n`（chunked，RFC6242 §4.2）：NETCONF 1.1 的 framing
 *
 * ⚠️⚠️ 【hello 阶段【永远】用 EOM，哪怕双方都支持 1.1】
 *    RFC6242 §3.3：hello 还没交换完，双方都还不知道对方支不支持分块，故
 *    hello 必须用 `]]>]]>` 收尾；分块从**hello 之后的第一个报文**才开始。
 *    把 hello 就写成分块，对端会当成非法报文——而症状是"连上就卡住"，
 *    既没有错误也没有超时提示（除非我们自己的超时兜住）。
 *
 * ⚠️⚠️ 【协商失败必须能降级，不能只在 1.1 下工作】
 *    本层默认通告 1.1（否则永远走不到分块路径，分块代码一行都不会执行），
 *    但**必须**保留 1.0 的 EOM 路径：真机未必支持 1.1。
 *    只测 1.1 分支 = 把"现场遇到 1.0 设备"的失败留给运维。
 *    两条路径都有测试（见 NetconfProtocolTest 与 NetconfSshTransportTest）。
 */
package com.oecm.southbound.transport.netconf

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * 增量解码器的公共接口。
 *
 * ⚠️ 两种 framing 的**边界情形不同**，但上层（会话协议）不该关心用的是哪一种：
 *    它只问"有没有下一条完整报文"。把差异收在接口后面，会话协议就只写一份。
 */
interface MessageFramingDecoder {
    fun feed(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size,
    )

    fun pollMessageBytes(): ByteArray?

    fun pollMessage(): String? = pollMessageBytes()?.toString(StandardCharsets.UTF_8)

    /**
     * 交出"已经收下、但还没组成完整报文"的字节，并从解码器内部**移除**它们。
     *
     * ⚠️ 【为什么必须有它：切 framing 时**必须交棒**，否则字节被永久丢掉】
     *    hello 阶段用 EOM（`]]>]]>`）解码；协商出 1.1 之后要换成分块解码。
     *    而"客户端/对端**连发**"是完全合法的：一次 read 里可能同时含有
     *      hello 段 + 紧跟在它后面的第一条（分块）报文。
     *    此时旧解码器已经拿到了后面那段字节并**存在自己内部**；
     *    若只是 `decoder = 新解码器`，那些字节就**再也回不来了** ——
     *    症状是"对端永远不回"，而它会一直等到超时（**加大超时也没用：字节已经丢了**）。
     *    正确做法：切之前 `drainPending()`，把结果 `feed` 给新解码器。
     *    （`mock-device` 早就踩过并写了这一手，见 `MinaMockDevice` 的"原样交棒"注释；
     *      脚本化测试替身漏了它，于是 CI 上表现为偶发超时：见 docs/P2-验收清单.md §9.5.2。）
     *
     * 默认空实现：只有"会囤积跨报文字节"的解码器需要覆盖它。
     */
    fun drainPending(): ByteArray = EMPTY_BYTES

    companion object {
        private val EMPTY_BYTES = ByteArray(0)
    }
}

/** wire 上实际使用的 framing。 */
enum class NetconfFraming(
    val wireName: String,
) {
    /** RFC6242 §4.2：`\n#<len>\n<chunk>`，以 `\n##\n` 结束。NETCONF 1.1。 */
    CHUNKED("RFC6242 分块 framing"),

    /** RFC6242 §4.3：`]]>]]>` 分隔。NETCONF 1.0（也是 hello 阶段的规定形态）。 */
    EOM("]]>]]> 分隔（NETCONF 1.0）"),
    ;

    fun newDecoder(): MessageFramingDecoder =
        when (this) {
            CHUNKED -> ChunkedFramingDecoder()
            EOM -> EomFramingDecoder()
        }

    companion object {
        /** NETCONF 1.1 能力 URN。客户端**必须**通告它，否则对端不会切分块。 */
        const val CAP_BASE_11: String = "urn:ietf:params:netconf:base:1.1"

        /** NETCONF 1.0 能力 URN。 */
        const val CAP_BASE_10: String = "urn:ietf:params:netconf:base:1.0"

        /** 1.0 之上的**可选**分块能力（部分设备用它，不实现 1.1 也能分块）。 */
        const val CAP_BASE_10_CHUNKED: String = "urn:ietf:params:netconf:base:1.0#chunked"

        /**
         * 协商 framing。
         *
         * 规则（与 RFC6242 §3.3 及 mock-device 的实现一致）：
         *  1. 双方都通告 `base:1.1` → 分块；
         *  2. 否则双方都通告 `base:1.0#chunked` → 分块；
         *  3. 其余 → EOM（1.0 的兜底形态）。
         *
         * @param clientAdvertises11 本端 hello 是否通告了 `base:1.1`
         *        （本层默认通告；参数化只是为了能对"只支持 1.0"的部署做单测）
         */
        fun negotiate(
            clientAdvertises11: Boolean,
            deviceCapabilities: List<String>,
        ): NetconfFraming {
            val deviceSet = deviceCapabilities.map { it.trim() }.toSet()
            val device11 = CAP_BASE_11 in deviceSet
            val device10Chunked = CAP_BASE_10_CHUNKED in deviceSet
            return when {
                clientAdvertises11 && device11 -> CHUNKED
                device10Chunked && (clientAdvertises11 || CAP_BASE_10_CHUNKED in deviceSet) -> CHUNKED
                else -> EOM
            }
        }
    }
}

/**
 * RFC6242 §4.3 的 `]]>]]>` framing（NETCONF 1.0，以及 hello 阶段的规定形态）。
 */
object EomFraming {
    const val DELIMITER: String = "]]>]]>"

    private val DELIMITER_BYTES: ByteArray = DELIMITER.toByteArray(StandardCharsets.US_ASCII)

    /** 给报文补上 `]]>]]>`。 */
    fun encode(message: String): ByteArray = encode(message.toByteArray(StandardCharsets.UTF_8))

    fun encode(message: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(message.size + DELIMITER_BYTES.size)
        out.write(message)
        out.write(DELIMITER_BYTES)
        return out.toByteArray()
    }
}

/**
 * `]]>]]>` 的增量解码器。
 *
 * ⚠️ 【分隔符可能跨多次读】：`]]>` 与 `]]>` 分两次到达时必须照样识别。
 *    做法是"在累积缓冲里找分隔符"，而不是"每次 feed 独立判断"。
 *
 * ⚠️ 【容忍分隔符后的一个 LF】：部分实现对 `]]>]]>` 后会多补一个换行，
 *    不跳过它会让下一个报文以 LF 开头；虽然 XML 允许前导空白，
 *    但把 LF 留在缓冲里会让"报文之间"的边界判断变得依赖运气。
 */
class EomFramingDecoder(
    private val maxMessageBytes: Int = 64 * 1024 * 1024,
) : MessageFramingDecoder {
    private val buffer = ByteArrayOutputStream()
    private var scanFrom = 0

    override fun feed(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) {
            "feed 参数越界：offset=$offset length=$length size=${bytes.size}"
        }
        if (length == 0) return
        // 只从"上次扫描位置"往回退分隔符长度开始扫，避免每来一批就全文重扫。
        scanFrom = maxOf(0, buffer.size() - EomFraming.DELIMITER.length + 1)
        buffer.write(bytes, offset, length)
        if (buffer.size() > maxMessageBytes) {
            throw NetconfProtocolException(
                "EOM framing：累积 ${buffer.size()} 字节仍未见到分隔符 " +
                    "'${EomFraming.DELIMITER}'（上限 $maxMessageBytes）——对端可能不是 NETCONF，或忘了发分隔符",
            )
        }
    }

    override fun pollMessageBytes(): ByteArray? {
        val data = buffer.toByteArray()
        val at = indexOfDelimiter(data, scanFrom)
        if (at < 0) return null
        var end = at + EomFraming.DELIMITER.length
        // 容忍分隔符后的一个 LF。
        if (end < data.size && data[end] == 0x0A.toByte()) end++
        val message = data.copyOfRange(0, at)
        val rest = data.copyOfRange(end, data.size)
        buffer.reset()
        buffer.write(rest)
        scanFrom = 0
        return message
    }

    /**
     * 交出缓冲区里"还没见到分隔符"的字节（可能就是紧随 hello 之后的第一条报文）。
     * ⚠️ 必须连同 `scanFrom` 一起复位，否则下次扫描会从错误位置开始。
     */
    override fun drainPending(): ByteArray {
        val rest = buffer.toByteArray()
        buffer.reset()
        scanFrom = 0
        return rest
    }

    private fun indexOfDelimiter(
        data: ByteArray,
        from: Int,
    ): Int {
        val d = EomFraming.DELIMITER.toByteArray(StandardCharsets.US_ASCII)
        var i = maxOf(0, from)
        outer@ while (i + d.size <= data.size) {
            var j = 0
            while (j < d.size) {
                if (data[i + j] != d[j]) {
                    i++
                    continue@outer
                }
                j++
            }
            return i
        }
        return -1
    }
}
