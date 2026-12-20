/*
 * OECM — app
 * 交换机端口负载：CLI 输出解析、未知语义、采样窗口众数与只读视图模型
 *
 * ============================================================================
 * 【未知就是未知】
 *   · brief 表里的 "-"、"--"、空值、缺列、非数字 → null（绝不补 0）；
 *   · 拓扑端口没有出现在设备输出里 → 该端口行仍存在，但 In/Out/状态/窗口为 null；
 *   · 采集失败/过期不伪造利用率；失败时保留上次成功快照并标注 STALE，
 *     超过保留期标 UNAVAILABLE（不再把旧值当当前值）。
 *
 * 【采样窗口】
 *   · 窗口来自设备输出（"Last 300 seconds ..." 或窗口列/统计窗口字段），不由采集间隔推导；
 *   · 每台交换机的窗口 = 其有效端口窗口的众数；众数并列时按数值升序取最小，稳定可复现；
 *   · 标准窗口 = 全体当前拓扑交换机已知有效窗口的众数（一机一票，并列取最小，未知不投票）；
 *     每台交换机的 windowStandard 与该全局动态标准比较；窗口未知时保持 null，不伪造标准。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.web.WebResponse
import com.oecm.southbound.transport.cli.CliCommandOutput
import com.oecm.southbound.transport.cli.SwitchCliCommands
import java.time.Instant

/** brief 表解析出的一行端口（未知值保持 null）。 */
internal data class CliPortRow(
    val port: String,
    val phy: String?,
    val protocol: String?,
    val inUti: Double?,
    val outUti: Double?,
    val windowSec: Int?,
)

internal data class ParsedSwitchCli(
    val rows: Map<String, CliPortRow>,
    val globalWindowSec: Int?,
    val briefRowCount: Int,
)

internal class SwitchCliParseException(
    message: String,
) : Exception(message)

/** 采样窗口众数：众数并列时取最小值（按数值升序），不增设并列态。 */
internal fun modeWindow(windows: Iterable<Int?>): Int? {
    val counts = HashMap<Int, Int>()
    for (w in windows) {
        if (w == null || w <= 0) continue
        counts[w] = (counts[w] ?: 0) + 1
    }
    if (counts.isEmpty()) return null
    var best: Int? = null
    var bestCount = -1
    for ((window, count) in counts) {
        if (count > bestCount || (count == bestCount && (best == null || window < best))) {
            best = window
            bestCount = count
        }
    }
    return best
}

internal object SwitchPortCliParser {
    private val INTERFACE_TOKEN = Regex("^[A-Za-z0-9][A-Za-z0-9/_.:()\\-]*$")
    private val WINDOW_VALUE =
        Regex(
            """(\d+)\s*(seconds?|secs?|s|minutes?|mins?|m|秒|分钟)(?![A-Za-z])""",
            RegexOption.IGNORE_CASE,
        )
    private val BLOCK_HEADER =
        Regex(
            "^\\s*([A-Za-z0-9][A-Za-z0-9/_.:()\\-]*" + ")" +
                "\\s+(?:current\\s+state\\s*:|is\\s+(?:up|down)\\b|line\\s+protocol)",
            RegexOption.IGNORE_CASE,
        )
    private val FLOW_STAT_HINT =
        Regex(
            """set\s+flow-stat\s+interval\b""",
            RegexOption.IGNORE_CASE,
        )
    private val FLOW_STAT_DIRECTIVE =
        Regex(
            """^set\s+flow-stat\s+interval\b""",
            RegexOption.IGNORE_CASE,
        )
    private val FLOW_STAT_INTERVAL_LINE =
        Regex(
            """^set\s+flow-stat\s+interval\s+(\d+)$""",
            RegexOption.IGNORE_CASE,
        )
    private val CLI_ERROR = Regex("""(?:^|\s)(?:Error|Unrecognized)\b""", RegexOption.IGNORE_CASE)
    private const val DEFAULT_FLOW_STAT_WINDOW_SEC = 300

    /** 解析设备输出（brief + flow-stat 配置；兼容旧的 detail 输出）。 */
    fun parse(outputs: List<CliCommandOutput>): ParsedSwitchCli {
        val briefTexts = ArrayList<String>()
        val detailTexts = ArrayList<String>()
        val configTexts = ArrayList<String>()
        for (o in outputs) {
            when {
                o.command == SwitchCliCommands.DISPLAY_INTERFACE_BRIEF || looksLikeBrief(o.output) ->
                    briefTexts += o.output
                o.command == SwitchCliCommands.DISPLAY_FLOW_STAT_CONFIG ||
                    FLOW_STAT_HINT.containsMatchIn(o.output) ->
                    configTexts += o.output
                else -> detailTexts += o.output
            }
        }
        val rows = LinkedHashMap<String, CliPortRow>()
        var briefRows = 0
        val briefGlobalWindows = ArrayList<Int>()
        for (text in briefTexts) {
            val parsed = parseBrief(text)
            for ((port, row) in parsed.rows) rows[port] = row
            briefRows += parsed.rows.size
            briefGlobalWindows += parsed.windowSecs
        }
        val detail = parseDetailWindows(detailTexts.joinToString("\n"))
        val configuredWindows = ArrayList<Int>()
        var configMalformed = false
        for (text in configTexts) {
            for (rawLine in text.lines()) {
                val line = rawLine.trim()
                if (!FLOW_STAT_DIRECTIVE.containsMatchIn(line)) continue
                val value =
                    FLOW_STAT_INTERVAL_LINE
                        .matchEntire(line)
                        ?.groupValues
                        ?.get(1)
                        ?.toIntOrNull()
                        ?.takeIf { it > 0 }
                if (value == null) configMalformed = true else configuredWindows += value
            }
        }
        val configPresent = configTexts.isNotEmpty()
        val configFailed = configTexts.any { CLI_ERROR.containsMatchIn(it) }
        val configComplete =
            configTexts.any { text ->
                text.isNotBlank() && !CLI_ERROR.containsMatchIn(text) && isCompleteCliResponse(text)
            }
        // 配置查询是当前采集器的窗口来源。命令报错或响应不完整时保持未知，
        // 绝不回退到 300；非法/非正的 flow-stat 行同样属于配置异常，不能当成"缺行"默认 300。
        val rejectConfig = configPresent && (configFailed || !configComplete || configMalformed)
        val configuredWindow = modeWindow(configuredWindows)
        val globalWindow =
            when {
                rejectConfig -> null
                configPresent && configComplete -> configuredWindow ?: DEFAULT_FLOW_STAT_WINDOW_SEC
                else -> modeWindow(briefGlobalWindows + detail.globalWindows)
            }
        val merged = LinkedHashMap<String, CliPortRow>()
        for ((port, row) in rows) {
            // 配置查询完整时，其显式 flow-stat 配置（或确认缺行后的默认 300）优先于
            // 旧 brief 行/detail 窗口；仅在没有配置查询输出的旧路径才回退到行窗口。
            val window =
                when {
                    rejectConfig -> null
                    configPresent && configComplete -> globalWindow
                    else -> row.windowSec ?: detail.byPort[port] ?: globalWindow
                }
            merged[port] = row.copy(windowSec = window)
        }
        if (briefRows == 0) throw SwitchCliParseException("未在设备输出中找到接口 brief 表")
        return ParsedSwitchCli(merged, if (rejectConfig) null else globalWindow, briefRows)
    }

    private fun isCompleteCliResponse(text: String): Boolean {
        val trimmed = text.trimEnd()
        if (trimmed.isBlank()) return false
        // 配置查询成功必须是一段可识别的完整 shell 记录：含命令回显或以提示符开头，
        // 且以提示符收尾。纯任意文本/截断输出一律不算成功（不能据此默认 300）。
        val last = trimmed.last()
        if (last != '>' && last != ']' && last != '#' && last != '$') return false
        val lineStart = trimmed.lastIndexOfAny(charArrayOf('\n', '\r')) + 1
        val lastLine = trimmed.substring(lineStart).trim()
        if (lastLine.isEmpty() || lastLine.length > 120) return false
        if (trimmed.contains("display current-configuration", ignoreCase = true)) return true
        val firstLine = trimmed.lineSequence().first().trim()
        val firstToken = firstLine.takeWhile { !it.isWhitespace() }
        return firstToken.length <= 120 &&
            firstToken.lastOrNull() in setOf('>', ']', '#', '$')
    }

    private data class BriefResult(
        val rows: Map<String, CliPortRow>,
        val windowSecs: List<Int>,
    )

    internal fun looksLikeBrief(text: String): Boolean {
        val lines = text.lineSequence()
        var header = false
        for (line in lines) {
            val lower = line.lowercase()
            if (lower.contains("interface") &&
                lower.contains("phy") &&
                lower.contains("protocol") &&
                (lower.contains("inuti") || lower.contains("inutil"))
            ) {
                header = true
                break
            }
        }
        return header
    }

    private fun parseBrief(text: String): BriefResult {
        val rows = LinkedHashMap<String, CliPortRow>()
        val windows = ArrayList<Int>()
        var columns: BriefColumns? = null
        for (rawLine in text.lines()) {
            val line = rawLine.trimEnd()
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                continue
            }
            val lower = trimmed.lowercase()
            if (lower.startsWith("interface") &&
                lower.contains("phy") &&
                lower.contains("protocol") &&
                (lower.contains("inuti") || lower.contains("inutil"))
            ) {
                columns = parseHeaderColumns(trimmed)
                continue
            }
            findWindowSeconds(trimmed)?.let { windows += it }
            if (columns == null) {
                continue
            }
            val cols = columns ?: continue
            val tokens = trimmed.split(Regex("\\s+"))
            val needed = maxOf(cols.phy, cols.protocol, cols.inUti, cols.outUti)
            if (tokens.size <= needed) continue
            if (!INTERFACE_TOKEN.matches(tokens[0])) continue
            val phy = statusOrNull(tokens.getOrNull(cols.phy))
            val protocol = statusOrNull(tokens.getOrNull(cols.protocol))
            val inUti = percentOrNull(tokens.getOrNull(cols.inUti))
            val outUti = percentOrNull(tokens.getOrNull(cols.outUti))
            // 至少要有可识别的端口行形态（PHY/协议或利用率任一可解析，否则是说明文字）。
            if (phy == null &&
                protocol == null &&
                inUti == null &&
                outUti == null &&
                tokens.getOrNull(cols.inUti) == null &&
                tokens.getOrNull(cols.outUti) == null
            ) {
                continue
            }
            val rowWindow = cols.window?.let { idx -> parseWindowToken(tokens.getOrNull(idx)) }
            val portKey = normalizeSwitchPortKey(tokens[0])
            rows[portKey] =
                CliPortRow(
                    port = portKey,
                    phy = phy,
                    protocol = protocol,
                    inUti = inUti,
                    outUti = outUti,
                    windowSec = rowWindow,
                )
        }
        return BriefResult(rows, windows)
    }

    private data class BriefColumns(
        val phy: Int,
        val protocol: Int,
        val inUti: Int,
        val outUti: Int,
        val window: Int?,
    )

    private fun parseHeaderColumns(header: String): BriefColumns {
        val tokens = header.split(Regex("\\s+")).map { it.lowercase() }

        fun idx(vararg names: String): Int? =
            tokens
                .indexOfFirst { t ->
                    names.any { n -> t == n || t.startsWith(n) }
                }.takeIf { it >= 0 }
        val phy = idx("phy") ?: 1
        val protocol = idx("protocol") ?: 2
        val inUti = idx("inuti", "inutil") ?: 3
        val outUti = idx("oututi", "oututil") ?: 4
        val window = idx("window", "period", "统计窗口")
        return BriefColumns(phy, protocol, inUti, outUti, window)
    }

    private data class DetailWindows(
        val byPort: Map<String, Int>,
        val globalWindows: List<Int>,
    )

    private fun parseDetailWindows(text: String): DetailWindows {
        val byPort = LinkedHashMap<String, Int>()
        val globals = ArrayList<Int>()
        var current: String? = null
        for (rawLine in text.lines()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) {
                current = null
                continue
            }
            val header = BLOCK_HEADER.find(trimmed)
            if (header != null) {
                current = normalizeSwitchPortKey(header.groupValues[1])
            }
            val w = findWindowSeconds(trimmed) ?: continue
            if (current != null) {
                byPort.putIfAbsent(current, w)
            }
            globals += w
        }
        return DetailWindows(byPort, globals)
    }

    private fun findWindowSeconds(line: String): Int? {
        val lower = line.lowercase()
        val mentions =
            lower.contains("last") ||
                lower.contains("window") ||
                lower.contains("period") ||
                line.contains("统计窗口") ||
                line.contains("采样窗口")
        if (!mentions) return null
        val m = WINDOW_VALUE.find(line) ?: return null
        val n = m.groupValues[1].toIntOrNull() ?: return null
        if (n <= 0) return null
        val unit = m.groupValues[2].lowercase()
        return if (unit.startsWith("m") || unit.contains("分")) n * 60 else n
    }

    private fun parseWindowToken(token: String?): Int? {
        val t = token?.trim() ?: return null
        if (t.isEmpty() || t == "-" || t == "--") return null
        if (t.all { it in '0'..'9' }) return t.toIntOrNull()?.takeIf { it > 0 }
        return findWindowSeconds("window $t")
    }

    internal fun statusOrNull(token: String?): String? {
        val t = token?.trim() ?: return null
        if (t.isEmpty() || t == "-" || t == "--" || t.equals("N/A", true)) return null
        return t.lowercase()
    }

    internal fun percentOrNull(token: String?): Double? {
        val t = token?.trim() ?: return null
        if (t.isEmpty() || t == "-" || t == "--" || t.equals("N/A", true)) return null
        val body = t.removeSuffix("%").trim()
        if (body.isEmpty() || t.contains("%") && !t.endsWith("%")) return null
        val n = body.toDoubleOrNull() ?: return null
        if (!n.isFinite() || n < 0) return null
        return n
    }
}

/**
 * 端口匹配键：保留 VRP 拆分口的 `:1` / `:2` 后缀，只剥离输出里的速率标注（如 `(200GE)`）。
 * 拓扑端口名与设备 brief 行都用同一个键匹配，避免 `400GE1/0/1:1(200GE)` 被误截成 `400GE1/0/1`。
 */
internal fun normalizeSwitchPortKey(port: String): String = port.trim().replace(SWITCH_PORT_SPEED_SUFFIX, "")

private val SWITCH_PORT_SPEED_SUFFIX = Regex("""\(\d+(?:\.\d+)?\s*[A-Za-z/]*\)$""", RegexOption.IGNORE_CASE)

internal enum class SwitchLoadStatus { PENDING, FRESH, STALE, UNAVAILABLE }

internal data class SwitchLoadSuccess(
    val takenAt: Instant,
    val parsed: ParsedSwitchCli,
)

internal data class SwitchLoadStatusInput(
    val lastSuccess: SwitchLoadSuccess?,
    val lastErrorCode: String?,
    val bindingInvalid: Boolean,
)

internal object SwitchLoadStatusRules {
    fun compute(
        input: SwitchLoadStatusInput,
        now: Instant,
        freshnessMs: Long,
        staleRetentionMs: Long,
    ): SwitchLoadStatus {
        if (input.bindingInvalid) return SwitchLoadStatus.UNAVAILABLE
        val success = input.lastSuccess
        if (success == null) {
            return if (input.lastErrorCode == null) SwitchLoadStatus.PENDING else SwitchLoadStatus.UNAVAILABLE
        }
        val ageMs =
            java.time.Duration
                .between(success.takenAt, now)
                .toMillis()
                .coerceAtLeast(0)
        if (input.lastErrorCode != null) {
            return if (ageMs <= staleRetentionMs) SwitchLoadStatus.STALE else SwitchLoadStatus.UNAVAILABLE
        }
        return when {
            ageMs <= freshnessMs -> SwitchLoadStatus.FRESH
            ageMs <= staleRetentionMs -> SwitchLoadStatus.STALE
            else -> SwitchLoadStatus.UNAVAILABLE
        }
    }
}

internal data class SwitchLoadSuccessState(
    val takenAt: Instant,
    val parsed: ParsedSwitchCli,
)

internal data class SwitchPortRowView(
    val port: String,
    val phy: String?,
    val protocol: String?,
    val inUti: Double?,
    val outUti: Double?,
    val windowSec: Int?,
)

internal data class SwitchLoadSwitchView(
    val switchId: String,
    val kind: String,
    val groupId: String,
    val status: SwitchLoadStatus,
    val refreshing: Boolean,
    val takenAt: Instant?,
    val errorCode: String?,
    val windowSec: Int?,
    val windowStandard: Boolean?,
    val ports: List<SwitchPortRowView>,
)

internal data class SwitchLoadEndpointView(
    val nodeId: String,
    val role: String,
    val port: String,
)

internal data class SwitchLoadLinkView(
    val a: SwitchLoadEndpointView,
    val b: SwitchLoadEndpointView,
)

internal data class SwitchLoadCoverage(
    val eligible: Int,
    val fresh: Int,
    val stale: Int,
    val unavailable: Int,
    val pending: Int,
)

internal data class SwitchLoadView(
    val state: String,
    val revision: Long,
    val snapshotSeq: Long,
    val generatedAt: Instant,
    val pollIntervalSec: Int,
    val coverage: SwitchLoadCoverage,
    val windowSec: Int?,
    val standardWindowSec: Int?,
    val windowStandard: Boolean?,
    val switches: List<SwitchLoadSwitchView>,
    val links: List<SwitchLoadLinkView>,
)

internal object SwitchPortLoadViewBuilder {
    fun build(
        topology: NormalizedTopology,
        index: TopologyIndex,
        inputs: Map<String, SwitchViewInput>,
        now: Instant,
        snapshotSeq: Long,
        pollIntervalMs: Long,
        freshnessMs: Long,
        staleRetentionMs: Long,
    ): SwitchLoadView {
        val switches = ArrayList<SwitchLoadSwitchView>(index.switches.size)
        val counts = HashMap<SwitchLoadStatus, Int>()
        val allSwitches = index.switches
        for (sw in allSwitches) {
            val input = inputs[sw.nodeId] ?: SwitchViewInput(null, null, false, false)
            val status =
                SwitchLoadStatusRules.compute(
                    SwitchLoadStatusInput(input.lastSuccess, input.lastErrorCode, input.bindingInvalid),
                    now,
                    freshnessMs,
                    staleRetentionMs,
                )
            counts.merge(status, 1, Int::plus)
            val usable =
                (status == SwitchLoadStatus.FRESH || status == SwitchLoadStatus.STALE) &&
                    input.lastSuccess != null
            val parsed = if (usable) input.lastSuccess!!.parsed else null
            val topologyPorts = index.switchPortsBySwitch[sw.nodeId] ?: emptyList()
            val ports =
                topologyPorts.map { tp ->
                    val row =
                        parsed?.rows?.get(tp.portId)
                            ?: parsed?.rows?.get(normalizeSwitchPortKey(tp.portId))
                    SwitchPortRowView(
                        port = tp.portId,
                        phy = row?.phy,
                        protocol = row?.protocol,
                        inUti = row?.inUti,
                        outUti = row?.outUti,
                        windowSec = row?.windowSec ?: if (usable) parsed?.globalWindowSec else null,
                    )
                }
            val switchWindow = if (usable) modeWindow(ports.map { it.windowSec }) else null
            val errorCode =
                when (status) {
                    SwitchLoadStatus.FRESH -> null
                    SwitchLoadStatus.PENDING -> null
                    SwitchLoadStatus.STALE -> input.lastErrorCode
                    SwitchLoadStatus.UNAVAILABLE ->
                        input.lastErrorCode ?: if (input.lastSuccess != null) "stale_expired" else null
                }
            switches +=
                SwitchLoadSwitchView(
                    switchId = sw.nodeId,
                    kind = sw.kind.name,
                    groupId = sw.groupId,
                    status = status,
                    refreshing = input.refreshing,
                    takenAt = input.lastSuccess?.takenAt,
                    errorCode = errorCode,
                    windowSec = switchWindow,
                    windowStandard = null,
                    ports = ports,
                )
        }
        // 全局标准 = 全体当前拓扑交换机已知有效窗口的众数（一机一票，并列取最小，未知不投票）。
        val viewWindow = modeWindow(switches.map { it.windowSec })
        val finalSwitches =
            switches.map { sw ->
                sw.copy(
                    windowStandard =
                        if (sw.windowSec == null ||
                            viewWindow == null
                        ) {
                            null
                        } else {
                            sw.windowSec == viewWindow
                        },
                )
            }
        val eligible = allSwitches.size
        val coverage =
            SwitchLoadCoverage(
                eligible = eligible,
                fresh = counts[SwitchLoadStatus.FRESH] ?: 0,
                stale = counts[SwitchLoadStatus.STALE] ?: 0,
                unavailable = counts[SwitchLoadStatus.UNAVAILABLE] ?: 0,
                pending = counts[SwitchLoadStatus.PENDING] ?: 0,
            )
        val anyUsable = coverage.fresh + coverage.stale > 0
        val allFresh = eligible > 0 && coverage.fresh == eligible
        val state =
            when {
                eligible == 0 -> "READY"
                allFresh -> "READY"
                anyUsable -> "PARTIAL"
                coverage.pending == eligible -> "LOADING"
                coverage.unavailable > 0 -> "UNAVAILABLE"
                else -> "UNAVAILABLE"
            }
        val links =
            index.links.mapNotNull { link ->
                val aRole = index.nodeRoleById[link.aNodeId] ?: NodeRole.UNKNOWN
                val bRole = index.nodeRoleById[link.bNodeId] ?: NodeRole.UNKNOWN
                val aIsSwitch = aRole == NodeRole.LEAF || aRole == NodeRole.SPINE
                val bIsSwitch = bRole == NodeRole.LEAF || bRole == NodeRole.SPINE
                if (!aIsSwitch && !bIsSwitch) return@mapNotNull null
                SwitchLoadLinkView(
                    a = SwitchLoadEndpointView(link.aNodeId, aRole.name, link.aPortId),
                    b = SwitchLoadEndpointView(link.bNodeId, bRole.name, link.bPortId),
                )
            }
        return SwitchLoadView(
            state = state,
            revision = topology.revision,
            snapshotSeq = snapshotSeq,
            generatedAt = now,
            pollIntervalSec = (pollIntervalMs / 1000).toInt().coerceAtLeast(1),
            coverage = coverage,
            windowSec = viewWindow,
            standardWindowSec = viewWindow,
            windowStandard = if (viewWindow == null) null else true,
            switches = finalSwitches,
            links = links,
        )
    }

    fun render(view: SwitchLoadView): String =
        buildString {
            append('{')
            append("\"state\":").append(WebResponse.quote(view.state)).append(',')
            append("\"revision\":").append(view.revision).append(',')
            append("\"snapshotSeq\":").append(view.snapshotSeq).append(',')
            append("\"generatedAt\":").append(WebResponse.quote(view.generatedAt.toString())).append(',')
            append("\"pollIntervalSec\":").append(view.pollIntervalSec).append(',')
            append("\"standardWindowSec\":").append(view.standardWindowSec?.toString() ?: "null").append(',')
            append("\"windowSec\":").append(view.windowSec?.toString() ?: "null").append(',')
            append("\"windowStandard\":").append(view.windowStandard?.toString() ?: "null").append(',')
            append("\"coverage\":{")
            append("\"eligible\":").append(view.coverage.eligible).append(',')
            append("\"fresh\":").append(view.coverage.fresh).append(',')
            append("\"stale\":").append(view.coverage.stale).append(',')
            append("\"unavailable\":").append(view.coverage.unavailable).append(',')
            append("\"pending\":").append(view.coverage.pending).append('}')
            append(",\"switches\":[")
            view.switches.forEachIndexed { i, sw ->
                if (i > 0) append(',')
                append("{\"switchId\":").append(WebResponse.quote(sw.switchId))
                append(",\"kind\":").append(WebResponse.quote(sw.kind))
                append(",\"groupId\":").append(WebResponse.quote(sw.groupId))
                append(",\"status\":").append(WebResponse.quote(sw.status.name))
                append(",\"refreshing\":").append(sw.refreshing)
                append(",\"takenAt\":").append(sw.takenAt?.let { WebResponse.quote(it.toString()) } ?: "null")
                append(",\"errorCode\":").append(sw.errorCode?.let { WebResponse.quote(it) } ?: "null")
                append(",\"windowSec\":").append(sw.windowSec?.toString() ?: "null")
                append(",\"windowStandard\":").append(sw.windowStandard?.toString() ?: "null")
                append(",\"ports\":[")
                sw.ports.forEachIndexed { pi, p ->
                    if (pi > 0) append(',')
                    append("{\"port\":").append(WebResponse.quote(p.port))
                    append(",\"phy\":").append(p.phy?.let { WebResponse.quote(it) } ?: "null")
                    append(",\"protocol\":").append(p.protocol?.let { WebResponse.quote(it) } ?: "null")
                    append(",\"inUti\":").append(p.inUti?.let { numText(it) } ?: "null")
                    append(",\"outUti\":").append(p.outUti?.let { numText(it) } ?: "null")
                    append(",\"windowSec\":").append(p.windowSec?.toString() ?: "null")
                    append('}')
                }
                append("]}")
            }
            append("],\"links\":[")
            view.links.forEachIndexed { i, l ->
                if (i > 0) append(',')
                append("{\"a\":{")
                append("\"nodeId\":").append(WebResponse.quote(l.a.nodeId))
                append(",\"role\":").append(WebResponse.quote(l.a.role))
                append(",\"port\":").append(WebResponse.quote(l.a.port))
                append("},\"b\":{")
                append("\"nodeId\":").append(WebResponse.quote(l.b.nodeId))
                append(",\"role\":").append(WebResponse.quote(l.b.role))
                append(",\"port\":").append(WebResponse.quote(l.b.port))
                append("}}")
            }
            append("]}")
        }

    private fun numText(value: Double): String {
        if (!value.isFinite()) return "null"
        val text =
            java.math.BigDecimal
                .valueOf(value)
                .stripTrailingZeros()
                .toPlainString()
        return if (text == "-0") "0" else text
    }
}

/** 视图构建输入（每台交换机的最后成功/最后失败）。 */
internal data class SwitchViewInput(
    val lastSuccess: SwitchLoadSuccess?,
    val lastErrorCode: String?,
    val bindingInvalid: Boolean,
    val refreshing: Boolean,
)
