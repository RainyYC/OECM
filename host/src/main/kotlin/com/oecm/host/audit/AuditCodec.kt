/*
 * OECM — host
 * 审计落盘编解码（JSON Lines）+ 篡改检测的哈希链
 *
 * ============================================================================
 * 【为什么自己写编解码，而不是引 kotlinx.serialization】
 *
 * 1. 它需要**编译器插件**——那会改动全项目的编译配置（另两个模块已明确避免此路，
 *    见 southbound/build.gradle.kts 的注释）。
 * 2. 审计落盘格式是**长期兼容契约**（要留档、要被外部工具读），
 *    自己控制字段顺序与转义规则比"某个库的默认行为"更稳。
 * 3. 格式极小（8 个字段），自写成本远低于引入依赖的长期成本。
 *
 * 【为什么要哈希链】
 *
 * "append-only"在代码层面靠"不提供修改入口"保证，但**磁盘上的文件是可以被改的**
 * ——任何人用文本编辑器删掉一行即可。只靠"我们没有修改入口"是**代码**的不变量，
 * 不是**数据**的不变量。
 *
 * 故每行携带 `prev`（上一行的 hash）+ `hash`（本行内容 + prev 的摘要）：
 *   - 删掉中间任意一行 → 后续行的 prev 对不上
 *   - 改动任意一行     → 该行 hash 对不上
 *   - 追加伪造行       → 需要从被删/改处重算全部哈希
 *
 * ⚠️ 这是**篡改可检测**，不是**篡改不可行**。真正的不可篡改需要外部锚定
 *    （异地日志、WORM 存储、进程外持有的签名密钥）。本模块只做到"不递刀"那一层，
 *    与 §9.2 的凭据防线同一定位：**降低顺手作恶的机会，并让作恶留下痕迹**。
 * ============================================================================
 */
package com.oecm.host.audit

import java.security.MessageDigest
import java.time.Instant

/** 审计落盘的线级格式（JSON Lines：一行一条，便于追加与流式读取）。 */
object AuditCodec {
    /** 首行之前的虚拟前驱哈希。 */
    const val GENESIS: String = "0000000000000000000000000000000000000000000000000000000000000000"

    // ========================================================================
    // 编码
    // ========================================================================

    /** 把一条记录编码为一行 JSON（**不含** prev/hash，那两个字段由 [encodeLine] 补齐）。 */
    fun encodeBody(record: AuditRecord): String =
        buildString {
            append('{')
            field("seq", record.seq.toString())
            append(',')
            field("at", record.at.toString())
            append(',')
            field("subject", record.actor.subject.id)
            append(',')
            field("session", record.actor.sessionId ?: "")
            append(',')
            field("message", record.actor.rpcMessageId ?: "")
            append(',')
            field("action", record.action)
            append(',')
            field("result", record.result)
            append(',')
            append('"').append("detail").append('"').append(':')
            append('{')
            // ⚠️ 按键排序：哈希链的输入必须**确定**。若按 Map 的迭代顺序落盘，
            //    同一份 detail 在不同 JVM/不同调用下可能得到不同字节，链就断了
            //    —— 而且断得偶发，极难排查。
            record.detail.entries.sortedBy { it.key }.forEachIndexed { i, (k, v) ->
                if (i > 0) append(',')
                field(k, v)
            }
            append('}')
            append('}')
        }

    /**
     * 编码为完整的一行（含 `prev` / `hash`）。
     *
     * @param prev 上一行的 [hash]；首行为 [GENESIS]。
     */
    fun encodeLine(
        record: AuditRecord,
        prev: String,
    ): String {
        val h = chainHash(record, prev)
        return buildString {
            append(encodeBody(record))
            // 去掉结尾的 '}'，追加两个链字段后再闭合
            setLength(length - 1)
            append(",\"prev\":")
            quoted(prev)
            append(",\"hash\":")
            quoted(h)
            append('}')
        }
    }

    /**
     * 链式摘要。
     *
     * ⚠️ 用**长度前缀分帧**（`len:value`）而不是分隔符拼接。
     *    理由：内容是任意的（端口名、用户输入的 detail），
     *    任何"用 | 或 , 拼接"的方案都会遇到"值里恰好含分隔符"导致的
     *    **哈希碰撞形态**（不同的记录产生相同的哈希输入）。
     *    长度前缀使编码单射，与内容无关。
     */
    fun chainHash(
        record: AuditRecord,
        prev: String,
    ): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(frame(prev))
        md.update(frame(record.seq.toString()))
        md.update(frame(record.at.toString()))
        md.update(frame(record.actor.subject.id))
        md.update(frame(record.actor.sessionId ?: ""))
        md.update(frame(record.actor.rpcMessageId ?: ""))
        md.update(frame(record.action))
        md.update(frame(record.result))
        record.detail.entries.sortedBy { it.key }.forEach { (k, v) ->
            md.update(frame(k))
            md.update(frame(v))
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun frame(s: String): ByteArray {
        val b = s.toByteArray(Charsets.UTF_8)
        return "${b.size}:".toByteArray(Charsets.UTF_8) + b
    }

    private fun StringBuilder.field(
        name: String,
        value: String,
    ) {
        quoted(name)
        append(':')
        quoted(value)
    }

    private fun StringBuilder.quoted(s: String) {
        append('"')
        for (c in s) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                // 控制字符必须转义，否则 JSON Lines 的"一行一条"约定会被打破
                // （一条含 \n 的记录会变成两行，读取侧直接错位）
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
        }
        append('"')
    }

    // ========================================================================
    // 解码
    // ========================================================================

    /** 一行解析出的结果：记录本身 + 该行的链信息（校验时用）。 */
    data class ParsedLine(
        val record: AuditRecord,
        val prev: String,
        val hash: String,
        val body: String,
    )

    /**
     * 解析一行。格式非法则返回 null。
     *
     * ⚠️ 返回 null 而非抛异常：审计读取可能遇到**半行**（进程在写入中途被 kill，
     *    虽然单次 write 的原子性在小记录上基本可靠，但不能假设），
     *    读取侧应当跳过并计为损坏行数，而不是让整个读取失败。
     */
    fun decodeLine(line: String): ParsedLine? {
        if (line.isBlank()) return null
        val obj = runCatching { Json.parse(line) as? Map<*, *> }.getOrNull() ?: return null

        fun str(k: String): String? = obj[k] as? String
        // seq 是 JSON 数字，但我们自己写的是裸数字 → 解析成 Double，需转回 Long
        val seq = (obj["seq"] as? Double)?.toLong() ?: str("seq")?.toLongOrNull() ?: return null
        val at = str("at")?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return null
        val subjectRaw = str("subject") ?: return null
        val subject = Subject.parseOrNull(subjectRaw) ?: return null
        val action = str("action") ?: return null
        val result = str("result") ?: return null
        val prev = str("prev") ?: return null

        val detail =
            (obj["detail"] as? Map<*, *>)
                ?.entries
                ?.associate { (k, v) -> k.toString() to v.toString() }
                ?: emptyMap()

        val record =
            AuditRecord(
                seq = seq,
                at = at,
                actor =
                    Actor(
                        subject = subject,
                        // ⚠️ 空串 → null：落盘时空值写为空串（JSON 无 null 更易被外部工具消费），
                        //    但**内存模型里必须是 null**，否则 [Actor] 的
                        //    "会话与 message-id 同进同出"校验会在回读路径上失效。
                        sessionId = str("session")?.takeIf { it.isNotEmpty() },
                        rpcMessageId = str("message")?.takeIf { it.isNotEmpty() },
                    ),
                action = action,
                result = result,
                detail = detail,
            )
        return ParsedLine(record, prev, str("hash") ?: "", encodeBody(record))
    }

    /**
     * 校验一串行（按顺序）的哈希链是否完整。
     *
     * @return 首个损坏行的行号（1 基）与原因；全部通过则返回 null。
     */
    fun verify(lines: List<String>): TamperReport {
        var prev = GENESIS
        var expectedSeq = 1L
        lines.forEachIndexed { i, raw ->
            if (raw.isBlank()) return TamperReport(i + 1, "空行（审计文件中不应有空行）")
            val p = decodeLine(raw) ?: return TamperReport(i + 1, "无法解析为审计记录")
            if (p.prev != prev) {
                return TamperReport(
                    i + 1,
                    "链断裂：本行记录的 prev=${short(p.prev)} 与上一行实际 hash=${short(prev)} 不符" +
                        "（该行之前有记录被删除或被改写）",
                )
            }
            val recomputed = chainHash(p.record, prev)
            if (recomputed != p.hash) {
                return TamperReport(i + 1, "内容与哈希不符（该行被改写）")
            }
            // 序号必须连续递增：抓"删掉最后一行"这类**不破坏链**的篡改
            // （删尾行的 prev 依然对得上，但序号会跳）
            if (p.record.seq != expectedSeq) {
                return TamperReport(
                    i + 1,
                    "序号不连续：期望 $expectedSeq，实际 ${p.record.seq}" +
                        "（末尾记录可能被截断删除）",
                )
            }
            prev = p.hash
            expectedSeq++
        }
        return TamperReport.OK
    }

    private fun short(h: String) = if (h.length <= 8) h else h.take(8) + "…"
}

/** 篡改检测结果。 */
data class TamperReport(
    val firstBadLine: Int,
    val reason: String,
) {
    val isIntact: Boolean get() = this === OK

    companion object {
        val OK = TamperReport(0, "")
    }
}

/**
 * 极简 JSON 解析器（只支持审计格式用到的子集：对象 / 字符串 / 数字）。
 *
 * ⚠️ 刻意**不**支持数组：审计格式里没有数组。
 *    支持超出需要的语法只会扩大出错面，而这里每多一行代码都是安全相关的。
 */
internal object Json {
    fun parse(text: String): Any? {
        val p = P(text)
        p.skipWs()
        val v = p.value()
        p.skipWs()
        require(p.eof()) { "JSON 尾部有多余内容" }
        return v
    }

    private class P(
        val s: String,
    ) {
        var i = 0

        fun eof() = i >= s.length

        fun skipWs() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        fun value(): Any? {
            skipWs()
            if (eof()) error("期望一个值，但已到末尾")
            return when (s[i]) {
                '{' -> obj()
                '"' -> str()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> num()
            }
        }

        fun obj(): Map<String, Any?> {
            expect('{')
            val m = LinkedHashMap<String, Any?>()
            skipWs()
            if (peek() == '}') {
                i++
                return m
            }
            while (true) {
                skipWs()
                val k = str()
                skipWs()
                expect(':')
                m[k] = value()
                skipWs()
                when (val c = next()) {
                    ',' -> continue
                    '}' -> return m
                    else -> error("对象中期望 , 或 }，实际=$c")
                }
            }
        }

        fun str(): String {
            expect('"')
            val sb = StringBuilder()
            while (true) {
                val c = next()
                when (c) {
                    '"' -> return sb.toString()
                    '\\' ->
                        when (val e = next()) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000c')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val hex = s.substring(i, i + 4)
                                i += 4
                                sb.append(hex.toInt(16).toChar())
                            }
                            else -> error("非法转义 \\$e")
                        }
                    else -> sb.append(c)
                }
            }
        }

        fun num(): Double {
            val start = i
            if (!eof() && (s[i] == '-' || s[i] == '+')) i++
            while (i < s.length &&
                (
                    s[i].isDigit() ||
                        s[i] == '.' ||
                        s[i] == 'e' ||
                        s[i] == 'E' ||
                        ((s[i] == '-' || s[i] == '+') && (s[i - 1] == 'e' || s[i - 1] == 'E'))
                )
            ) {
                i++
            }
            return s.substring(start, i).toDouble()
        }

        fun lit(
            text: String,
            v: Any?,
        ): Any? {
            require(s.startsWith(text, i)) { "期望字面量 $text" }
            i += text.length
            return v
        }

        fun expect(c: Char) {
            val a = next()
            require(a == c) { "期望 $c，实际=$a" }
        }

        fun peek(): Char = if (eof()) '\u0000' else s[i]

        fun next(): Char {
            require(!eof()) { "意外的末尾" }
            return s[i++]
        }
    }
}
