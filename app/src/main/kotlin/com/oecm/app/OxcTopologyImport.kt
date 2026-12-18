/*
 * OECM — app
 * 上游全量拓扑导入的解析与校验（严格 JSON → 规范化投影）
 *
 * ============================================================================
 * 【硬边界：full_oxc_crosses 在解析阶段就丢弃】
 *
 *   `topology.full_oxc_crosses` 的值在 JSON 解析时用 skipValue() 流式跳过：
 *   不构造领域对象、不进规范化投影、不进摘要、不落库、不进日志或响应。
 *   字段缺失、为空、非空或内部条目不合法，都不改变业务结果；但整个 JSON 仍须
 *   语法合法、不重复键，并在嵌套深度/字符串长度/请求体大小限制内。
 *
 *   本文件只校验第 3 节首版契约（v3.0.260530 / v4.0.261230）。未知字段接受但不参与
 *   分组或交叉推导；不允许从任意字符串截取数字来猜端口。
 * ============================================================================
 */
package com.oecm.app

import java.net.InetAddress

/** 导入摘要（响应里的 summary）。 */
internal data class ImportSummary(
    val oxcCount: Int,
    val groupCount: Int,
    val mappedPortCount: Int,
    val ignoredEdgeCount: Int,
    val duplicateEdgeCount: Int,
)

/** 解析成功后的规范化投影（尚未落库）。 */
internal data class ParsedTopologyImport(
    val version: String,
    val requestId: String,
    val oxcs: List<OxcNode>,
    val attachments: List<OxcAttachment>,
    val summary: ImportSummary,
)

internal sealed interface ImportParseResult {
    data class Ok(val value: ParsedTopologyImport) : ImportParseResult
    data class Failed(
        val status: Int,
        val code: String,
        val message: String,
        val path: String? = null,
        val requestId: String? = null,
    ) : ImportParseResult
}

internal object OxcTopologyImport {

    val SUPPORTED_VERSIONS: Set<String> = setOf("v3.0.260530", "v4.0.261230")
    const val REQUIRED_MESSAGE_TYPE: String = "IMPORT_FULL_TOPO"

    /** 线路口范围（首版只做参数面 1..256；257..272 等备用口忽略）。 */
    const val MAX_LINE_PORT: Int = 256

    private const val MAX_DEPTH: Int = 64
    private const val MAX_STRING_CHARS: Int = 2 * 1024 * 1024
    private const val SKIP_FIELD: String = "full_oxc_crosses"

    private val IPV4_PART = Regex("^(0|[1-9][0-9]{0,2})$")
    private val BACKUP_PORT = Regex("^B([1-9]|1[0-6])$")
    private val DIGITS = Regex("^[0-9]+$")
    private val JSON_INTEGER = Regex("^-?(0|[1-9][0-9]*)$")

    private class JsonSyntaxError(message: String, val offset: Int) : RuntimeException(message)

    private sealed interface J {
        data class Obj(val values: LinkedHashMap<String, J>) : J
        data class Arr(val values: List<J>) : J
        data class Str(val value: String) : J
        data class Num(val raw: String) : J
        data class Bool(val value: Boolean) : J
        data object Null : J
    }

    private class StrictJsonParser(private val text: String) {
        private var pos: Int = 0

        fun parse(): J {
            skipWs()
            if (pos >= text.length) throw JsonSyntaxError("空 JSON", pos)
            val value = parseValue(0)
            skipWs()
            if (pos != text.length) throw JsonSyntaxError("JSON 末尾有多余内容", pos)
            return value
        }

        private fun skipWs() {
            while (pos < text.length) {
                when (text[pos]) {
                    ' ', '\t', '\n', '\r' -> pos++
                    else -> return
                }
            }
        }

        private fun parseValue(depth: Int): J {
            if (depth > MAX_DEPTH) throw JsonSyntaxError("JSON 嵌套过深（上限 $MAX_DEPTH）", pos)
            skipWs()
            if (pos >= text.length) throw JsonSyntaxError("JSON 意外结束", pos)
            return when (val c = text[pos]) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> J.Str(parseString())
                't' -> { expectLiteral("true"); J.Bool(true) }
                'f' -> { expectLiteral("false"); J.Bool(false) }
                'n' -> { expectLiteral("null"); J.Null }
                else -> if (c == '-' || c in '0'..'9') parseNumber() else {
                    throw JsonSyntaxError("非法 JSON 字符", pos)
                }
            }
        }

        private fun expectLiteral(literal: String) {
            if (!text.startsWith(literal, pos)) throw JsonSyntaxError("非法 JSON 字面量", pos)
            pos += literal.length
        }

        private fun parseObject(depth: Int): J.Obj {
            pos++ // {
            skipWs()
            val map = LinkedHashMap<String, J>()
            if (pos < text.length && text[pos] == '}') {
                pos++
                return J.Obj(map)
            }
            while (true) {
                skipWs()
                if (pos >= text.length || text[pos] != '"') {
                    throw JsonSyntaxError("对象键必须是字符串", pos)
                }
                val key = parseString()
                if (map.containsKey(key)) throw JsonSyntaxError("JSON 存在重复键", pos)
                skipWs()
                if (pos >= text.length || text[pos] != ':') throw JsonSyntaxError("对象缺少冒号", pos)
                pos++
                skipWs()
                val value = if (key == SKIP_FIELD) {
                    // 只验证语法/深度/重复键，不保留任何内容。
                    skipValue(depth + 1)
                    J.Null
                } else {
                    parseValue(depth + 1)
                }
                map[key] = value
                skipWs()
                if (pos >= text.length) throw JsonSyntaxError("对象未闭合", pos)
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> { pos++; return J.Obj(map) }
                    else -> throw JsonSyntaxError("对象成员之间缺少逗号", pos)
                }
            }
        }

        private fun parseArray(depth: Int): J.Arr {
            pos++ // [
            skipWs()
            val list = ArrayList<J>()
            if (pos < text.length && text[pos] == ']') {
                pos++
                return J.Arr(list)
            }
            while (true) {
                list += parseValue(depth + 1)
                skipWs()
                if (pos >= text.length) throw JsonSyntaxError("数组未闭合", pos)
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> { pos++; return J.Arr(list) }
                    else -> throw JsonSyntaxError("数组元素之间缺少逗号", pos)
                }
            }
        }

        /** 流式跳过值：仍校验完整 JSON 语法、嵌套深度、字符串长度与重复键。 */
        private fun skipValue(depth: Int) {
            if (depth > MAX_DEPTH) throw JsonSyntaxError("JSON 嵌套过深（上限 $MAX_DEPTH）", pos)
            skipWs()
            if (pos >= text.length) throw JsonSyntaxError("JSON 意外结束", pos)
            when (val c = text[pos]) {
                '{' -> {
                    pos++
                    skipWs()
                    if (pos < text.length && text[pos] == '}') { pos++; return }
                    val seen = HashSet<String>()
                    while (true) {
                        skipWs()
                        if (pos >= text.length || text[pos] != '"') throw JsonSyntaxError("对象键必须是字符串", pos)
                        val key = parseString()
                        if (!seen.add(key)) throw JsonSyntaxError("JSON 存在重复键", pos)
                        skipWs()
                        if (pos >= text.length || text[pos] != ':') throw JsonSyntaxError("对象缺少冒号", pos)
                        pos++
                        skipValue(depth + 1)
                        skipWs()
                        if (pos >= text.length) throw JsonSyntaxError("对象未闭合", pos)
                        when (text[pos]) {
                            ',' -> pos++
                            '}' -> { pos++; return }
                            else -> throw JsonSyntaxError("对象成员之间缺少逗号", pos)
                        }
                    }
                }
                '[' -> {
                    pos++
                    skipWs()
                    if (pos < text.length && text[pos] == ']') { pos++; return }
                    while (true) {
                        skipValue(depth + 1)
                        skipWs()
                        if (pos >= text.length) throw JsonSyntaxError("数组未闭合", pos)
                        when (text[pos]) {
                            ',' -> pos++
                            ']' -> { pos++; return }
                            else -> throw JsonSyntaxError("数组元素之间缺少逗号", pos)
                        }
                    }
                }
                '"' -> parseString()
                't' -> expectLiteral("true")
                'f' -> expectLiteral("false")
                'n' -> expectLiteral("null")
                else -> if (c == '-' || c in '0'..'9') parseNumber() else {
                    throw JsonSyntaxError("非法 JSON 字符", pos)
                }
            }
        }

        private fun parseString(): String {
            pos++ // opening quote
            val sb = StringBuilder()
            while (true) {
                if (pos >= text.length) throw JsonSyntaxError("字符串未闭合", pos)
                val c = text[pos++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (pos >= text.length) throw JsonSyntaxError("转义序列不完整", pos)
                        when (val e = text[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000c')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) throw JsonSyntaxError("Unicode 转义不完整", pos)
                                val hex = text.substring(pos, pos + 4)
                                if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                                    throw JsonSyntaxError("Unicode 转义非法", pos)
                                }
                                sb.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                            else -> throw JsonSyntaxError("未知转义序列", pos)
                        }
                    }
                    c < ' ' -> throw JsonSyntaxError("字符串含未转义控制字符", pos)
                    else -> sb.append(c)
                }
                if (sb.length > MAX_STRING_CHARS) throw JsonSyntaxError("字符串长度超限", pos)
            }
        }

        private fun parseNumber(): J.Num {
            val start = pos
            if (text[pos] == '-') pos++
            if (pos >= text.length) throw JsonSyntaxError("数字不完整", pos)
            if (text[pos] == '0') {
                pos++
                if (pos < text.length && text[pos] in '0'..'9') throw JsonSyntaxError("数字前导零非法", pos)
            } else if (text[pos] in '1'..'9') {
                while (pos < text.length && text[pos] in '0'..'9') pos++
            } else {
                throw JsonSyntaxError("数字格式非法", pos)
            }
            if (pos < text.length && text[pos] == '.') {
                pos++
                if (pos >= text.length || text[pos] !in '0'..'9') throw JsonSyntaxError("小数部分非法", pos)
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
                pos++
                if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
                if (pos >= text.length || text[pos] !in '0'..'9') throw JsonSyntaxError("指数部分非法", pos)
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            return J.Num(text.substring(start, pos))
        }
    }

    private class ValidationError(
        val status: Int,
        val code: String,
        override val message: String,
        val path: String? = null,
    ) : RuntimeException(message)

    private data class SwitchNode(val id: String, val kind: SwitchKind, val groupId: String)
    private data class EdgeFields(
        val index: Int,
        val aNode: String,
        val aPort: J,
        val bNode: String,
        val bPort: J,
    )

    private sealed interface OxcPort {
        data class Line(val no: Int) : OxcPort
        data object NonLine : OxcPort
        data class Invalid(val reason: String) : OxcPort
    }

    fun parse(body: String): ImportParseResult {
        val root: J.Obj = try {
            val parsed = StrictJsonParser(body).parse()
            parsed as? J.Obj ?: return ImportParseResult.Failed(400, "bad_request", "请求体必须是单个 JSON 对象")
        } catch (e: JsonSyntaxError) {
            return ImportParseResult.Failed(400, "bad_request", "非法 JSON：${e.message}（偏移 ${e.offset}）")
        }

        // 尽早拿到 request_id 以便失败审计/响应关联；它只是字符串，不含业务语义。
        val requestIdForErrors = (root.values["request_id"] as? J.Str)?.value?.takeIf { it.isNotBlank() }
        fun failed(e: ValidationError): ImportParseResult.Failed = ImportParseResult.Failed(
            status = e.status,
            code = e.code,
            message = e.message,
            path = e.path,
            requestId = requestIdForErrors,
        )

        return try {
            val parsed = validate(root)
            ImportParseResult.Ok(parsed)
        } catch (e: ValidationError) {
            failed(e)
        }
    }

    private fun validate(root: J.Obj): ParsedTopologyImport {
        val version = requireNonEmptyString(root, "version", "version")
        if (version !in SUPPORTED_VERSIONS) {
            throw ValidationError(
                422, "unsupported_version",
                "不支持的拓扑版本 $version（首版仅接受 ${SUPPORTED_VERSIONS.sorted().joinToString("、")}）",
                "version",
            )
        }
        val requestId = requireNonEmptyString(root, "request_id", "request_id")
        val messageType = requireNonEmptyString(root, "message_type", "message_type")
        if (messageType != REQUIRED_MESSAGE_TYPE) {
            throw ValidationError(422, "unsupported_message_type", "message_type 必须为 $REQUIRED_MESSAGE_TYPE", "message_type")
        }
        val topology = root.values["topology"] as? J.Obj
            ?: throw ValidationError(400, "bad_request", "缺少 topology 对象", "topology")

        // OXC 节点：非空数组，node_id 必须是合法管理 IP，port_num 正整数。
        val oxcArray = topology.values["oxc_nodes"] as? J.Arr
            ?: throw ValidationError(400, "bad_request", "缺少 topology.oxc_nodes 数组", "topology.oxc_nodes")
        if (oxcArray.values.isEmpty()) {
            throw ValidationError(400, "bad_request", "topology.oxc_nodes 不得为空", "topology.oxc_nodes")
        }
        val oxcs = ArrayList<OxcNode>(oxcArray.values.size)
        val oxcSeen = HashSet<String>()
        oxcArray.values.forEachIndexed { i, raw ->
            val path = "topology.oxc_nodes[$i]"
            val obj = raw as? J.Obj ?: throw ValidationError(400, "bad_request", "OXC 节点必须是对象", path)
            val nodeId = requireNonEmptyString(obj, "node_id", "$path.node_id")
            if (!isValidManagementIp(nodeId)) {
                throw ValidationError(422, "invalid_reference", "OXC node_id 不是合法管理 IP", "$path.node_id")
            }
            if (!oxcSeen.add(nodeId)) {
                throw ValidationError(422, "invalid_reference", "OXC node_id 重复", "$path.node_id")
            }
            val portNum = requirePositiveInt(obj, "port_num", "$path.port_num")
            oxcs += OxcNode(nodeId, portNum)
        }
        val oxcMap = oxcs.associateBy { it.oxcIp }

        // Leaf / Spine：可缺省或空数组；用于映射的节点必须有唯一 node_id 和非空 group_id。
        val switches = LinkedHashMap<String, SwitchNode>()
        fun readSwitches(field: String, kind: SwitchKind) {
            val raw = topology.values[field] ?: return
            val arr = raw as? J.Arr
                ?: throw ValidationError(400, "bad_request", "topology.$field 必须是数组", "topology.$field")
            arr.values.forEachIndexed { i, item ->
                val path = "topology.$field[$i]"
                val obj = item as? J.Obj ?: throw ValidationError(400, "bad_request", "交换机节点必须是对象", path)
                val nodeId = requireNonEmptyString(obj, "node_id", "$path.node_id")
                val groupRaw = (obj.values["group_id"] as? J.Str)?.value
                if (groupRaw.isNullOrEmpty()) {
                    throw ValidationError(422, "invalid_reference", "交换机缺少非空字符串 group_id", "$path.group_id")
                }
                val groupId = groupRaw
                if (oxcMap.containsKey(nodeId)) {
                    throw ValidationError(422, "invalid_reference", "交换机 node_id 与 OXC 重复", "$path.node_id")
                }
                if (switches.containsKey(nodeId)) {
                    throw ValidationError(422, "invalid_reference", "交换机 node_id 重复", "$path.node_id")
                }
                switches[nodeId] = SwitchNode(nodeId, kind, groupId)
            }
        }
        readSwitches("leaf_nodes", SwitchKind.LEAF)
        readSwitches("spine_nodes", SwitchKind.SPINE)

        // Server 节点：接受但不参与推导，仅用于判别"OXC–Server"属非目标边。
        val serverIds = HashSet<String>()
        (topology.values["server_nodes"] as? J.Arr)?.values?.forEach { raw ->
            val obj = raw as? J.Obj ?: return@forEach
            (obj.values["node_id"] as? J.Str)?.value?.let { if (it.isNotBlank()) serverIds += it }
        }

        val edgesArr = topology.values["edges"] as? J.Arr
            ?: throw ValidationError(400, "bad_request", "缺少 topology.edges 数组", "topology.edges")

        val edges = ArrayList<EdgeFields>(edgesArr.values.size)
        edgesArr.values.forEachIndexed { i, raw ->
            val path = "topology.edges[$i]"
            val obj = raw as? J.Obj ?: throw ValidationError(400, "bad_request", "边必须是对象", path)
            edges += EdgeFields(
                index = i,
                aNode = requireNonEmptyString(obj, "a_node_id", "$path.a_node_id"),
                aPort = obj.values["a_node_port_id"]
                    ?: throw ValidationError(400, "bad_request", "缺少 a_node_port_id", "$path.a_node_port_id"),
                bNode = requireNonEmptyString(obj, "b_node_id", "$path.b_node_id"),
                bPort = obj.values["b_node_port_id"]
                    ?: throw ValidationError(400, "bad_request", "缺少 b_node_port_id", "$path.b_node_port_id"),
            )
        }

        val attachments = ArrayList<OxcAttachment>()
        val attachmentByPort = HashMap<Pair<String, Int>, OxcAttachment>()
        val attachmentBySwitch = HashMap<Pair<String, String>, OxcAttachment>()
        val seenEdgeKeys = HashSet<String>()
        var ignored = 0
        var duplicates = 0

        for (edge in edges) {
            val path = "topology.edges[${edge.index}]"
            val aOxc = oxcMap.containsKey(edge.aNode)
            val bOxc = oxcMap.containsKey(edge.bNode)
            if (aOxc == bOxc) {
                // OXC–OXC、非 OXC–非 OXC：均不参与映射。
                ignored++
                continue
            }
            val oxcNode = if (aOxc) oxcMap.getValue(edge.aNode) else oxcMap.getValue(edge.bNode)
            val oxcPortRaw = if (aOxc) edge.aPort else edge.bPort
            val oxcPortPath = if (aOxc) "$path.a_node_port_id" else "$path.b_node_port_id"
            val otherNodeId = if (aOxc) edge.bNode else edge.aNode
            val otherPortRaw = if (aOxc) edge.bPort else edge.aPort
            val otherPortPath = if (aOxc) "$path.b_node_port_id" else "$path.a_node_port_id"
            val otherNodePath = if (aOxc) "$path.b_node_id" else "$path.a_node_id"

            val sw = switches[otherNodeId]
            if (sw == null) {
                if (serverIds.contains(otherNodeId)) {
                    ignored++
                    continue
                }
                // 未声明的对端：只有落在 OXC 线路口范围内才拒绝整次导入。
                when (val p = parseOxcPort(oxcPortRaw, oxcNode.portNum)) {
                    is OxcPort.Line -> throw ValidationError(
                        422, "invalid_reference",
                        "边的对端节点未声明，不能建立映射（未替换当前组网）", otherNodePath,
                    )
                    is OxcPort.NonLine -> { ignored++; continue }
                    is OxcPort.Invalid -> throw ValidationError(422, "invalid_port", p.reason, oxcPortPath)
                }
            }
            // 对端是已声明 Leaf/Spine：交换机端口必须是非空字符串。
            val switchPort = (otherPortRaw as? J.Str)?.value
            if (switchPort.isNullOrEmpty()) {
                throw ValidationError(422, "invalid_port", "交换机端端口必须是非空字符串", otherPortPath)
            }
            val oxcPort = when (val p = parseOxcPort(oxcPortRaw, oxcNode.portNum)) {
                is OxcPort.Line -> p.no
                is OxcPort.NonLine -> { ignored++; continue }
                is OxcPort.Invalid -> throw ValidationError(422, "invalid_port", p.reason, oxcPortPath)
            }
            val candidate = OxcAttachment(
                oxcIp = oxcNode.oxcIp,
                portNo = oxcPort,
                switchId = sw.id,
                switchPortId = switchPort,
                switchKind = sw.kind,
                groupId = sw.groupId,
            )
            // 同一条物理边的完全重复 / A-B 对调只保留一次。
            val oxcEnd = "O|${oxcNode.oxcIp}|$oxcPort"
            val swEnd = "S|${sw.id}|$switchPort"
            val edgeKey = if (oxcEnd <= swEnd) "$oxcEnd|$swEnd" else "$swEnd|$oxcEnd"
            if (!seenEdgeKeys.add(edgeKey)) {
                duplicates++
                continue
            }
            if (attachmentByPort.containsKey(oxcNode.oxcIp to oxcPort)) {
                throw ValidationError(
                    422, "port_mapping_conflict",
                    "该 OXC 端口已有不同对端，未替换当前组网", path,
                )
            }
            if (attachmentBySwitch.containsKey(sw.id to switchPort)) {
                throw ValidationError(
                    422, "port_mapping_conflict",
                    "该交换机物理端口已绑定到另一个 OXC 端点，未替换当前组网", path,
                )
            }
            attachments += candidate
            attachmentByPort[oxcNode.oxcIp to oxcPort] = candidate
            attachmentBySwitch[sw.id to switchPort] = candidate
        }

        if (attachments.isEmpty()) {
            throw ValidationError(422, "no_mapped_ports", "没有任何有效端口映射，拒绝用空映射替换当前组网", "topology.edges")
        }
        val sortedAttachments = attachments.sortedWith(compareBy<OxcAttachment> { it.oxcIp }.thenBy { it.portNo })
        val groupCount = sortedAttachments.map { it.groupId }.distinct().size
        return ParsedTopologyImport(
            version = version,
            requestId = requestId,
            oxcs = oxcs.sortedBy { it.oxcIp },
            attachments = sortedAttachments,
            summary = ImportSummary(
                oxcCount = oxcs.size,
                groupCount = groupCount,
                mappedPortCount = sortedAttachments.size,
                ignoredEdgeCount = ignored,
                duplicateEdgeCount = duplicates,
            ),
        )
    }

    private fun requireNonEmptyString(obj: J.Obj, field: String, path: String): String {
        val value = (obj.values[field] as? J.Str)?.value
            ?: throw ValidationError(400, "bad_request", "$field 必须是字符串", path)
        if (value.isEmpty()) throw ValidationError(400, "bad_request", "$field 不得为空", path)
        return value
    }

    private fun requirePositiveInt(obj: J.Obj, field: String, path: String): Int {
        val raw = (obj.values[field] as? J.Num)?.raw
            ?: throw ValidationError(400, "bad_request", "$field 必须是整数", path)
        if (!JSON_INTEGER.matches(raw)) throw ValidationError(400, "bad_request", "$field 必须是整数", path)
        val n = raw.toIntOrNull() ?: throw ValidationError(400, "bad_request", "$field 超出整数范围", path)
        if (n <= 0) throw ValidationError(422, "invalid_reference", "$field 必须为正整数", path)
        return n
    }

    /** OXC 端口值：十进制正整数（字符串或 JSON 整数）；B1..B16 与 257..272 视为非线路口忽略。 */
    private fun parseOxcPort(value: J, declaredPortNum: Int): OxcPort {
        val n: Long = when (value) {
            is J.Num -> {
                if (!JSON_INTEGER.matches(value.raw)) return OxcPort.Invalid("OXC 端口值格式无效")
                value.raw.toLongOrNull() ?: return OxcPort.Invalid("OXC 端口值超出范围")
            }
            is J.Str -> {
                val s = value.value
                when {
                    DIGITS.matches(s) -> s.toLongOrNull() ?: return OxcPort.Invalid("OXC 端口值超出范围")
                    BACKUP_PORT.matches(s) -> return OxcPort.NonLine
                    else -> return OxcPort.Invalid("OXC 端口值格式无效（只接受十进制正整数或已识别备用口）")
                }
            }
            else -> return OxcPort.Invalid("OXC 端口值必须是十进制正整数或整数")
        }
        if (n <= 0) return OxcPort.Invalid("OXC 端口值必须为正整数")
        if (n in 1..MAX_LINE_PORT.toLong()) {
            if (n > declaredPortNum) return OxcPort.Invalid("线路口编号 $n 超过声明的 port_num=$declaredPortNum")
            return OxcPort.Line(n.toInt())
        }
        if (n in (MAX_LINE_PORT + 1).toLong()..272L) return OxcPort.NonLine
        return OxcPort.Invalid("OXC 端口号 $n 超出可识别范围")
    }

    /** 严格管理 IP 校验（IPv4 点分十进制 / 字面 IPv6，不做 DNS 解析）。 */
    internal fun isValidManagementIp(text: String): Boolean {
        if (text.isEmpty() || text.length > 64) return false
        if (text.contains(':')) {
            if (!text.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) return false
            if (text.contains(":::")) return false
            return runCatching { InetAddress.getByName(text) }.isSuccess
        }
        val parts = text.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            part.isNotEmpty() && IPV4_PART.matches(part) && (part.toIntOrNull() ?: -1) in 0..255
        }
    }
}
