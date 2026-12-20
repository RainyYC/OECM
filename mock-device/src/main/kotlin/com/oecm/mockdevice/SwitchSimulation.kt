/*
 * OECM — mock-device / 交换机端口负载仿真（合成拓扑 + VRP CLI 输出）
 *
 * ============================================================================
 * 【这是什么】
 *
 * 给「交换机端口负载」这条取数链路（真实 SSH 交互 shell → display 命令 →
 * SwitchPortCliParser）提供一台**可当成真交换机接上去**的对端：
 *   · 4 Leaf + 4 Spine + 8 Server + 2 OXC 的**全合成**拓扑（128 条边、160 个交换机端口）；
 *   · 每台 Leaf/Spine 绑定一个独立的 127/8 回环地址（nodeId 与 OECM 设备表的 host 相同）；
 *   · 接口输出是 Huawei VRP 风格 `display interface brief` / `display interface`；
 *   · 所有数据只由「设备 + 端口」决定（确定性、可复现），不读环境、不看时钟、不用随机数。
 *
 * ============================================================================
 * 【硬边界】
 *
 *   · 地址全部落在 127.0.0.0/8：Leaf 127.0.0.21..24、Spine 127.0.0.31..34、
 *     Server 127.0.0.101..108、OXC 127.0.0.111..112。**不含任何现场地址/凭据**；
 *     默认口令 mockuser/mockpass 是既有的**测试值**，不是生产凭据。
 *   · 命令面只有精确白名单四条（见 [MockSwitchCommands]）；本文件只生成输出，不执行命令。
 *   · 数值单位与 SwitchPortCliParser 一致：`0.84%` 解析为数值 0.84（不除以 100）。
 *
 * ============================================================================
 * 【确定性数据规则（测试/文档据此断言）】
 *
 *   端口名：按每台交换机的端口 ordinal（1 起）生成
 *           `400GE1/0/<ordinal>:<channel>`，奇数 ordinal 是 `:1`、偶数是 `:2`
 *           ⇒ 明确样本 `400GE1/0/17:1`、`400GE1/0/18:2`，冒号后缀原样保留。
 *   窗口：  每台设备有一个主导窗口：
 *             leaf-1=10, leaf-2=60, leaf-3=10, leaf-4=300
 *             spine-1=60, spine-2=10, spine-3=60, spine-4=300
 *           端口按 ordinal 排序后，index % 4 == 0 取「另一个窗口 A」、
 *           index % 4 == 2 取「另一个窗口 B」、其余取主导窗口（A/B 升序）。
 *           ⇒ Leaf 24 口：主导 12、A 6、B 6；Spine 16 口：主导 8、A 4、B 4；
 *             每台都同时含 10/60/300。一机一票的全局众数 = 10（10/60 各 3 台，平票取小）。
 *   未知：  leaf-1 ordinal=24 的 brief 行 PHY/Protocol/InUti/OutUti 全为 `-`（解析为 null）。
 *   缺失：  leaf-2 ordinal=23 在 brief 里**故意缺行**（拓扑仍保留该端口）；detail 仍有块。
 *   数值：  由 FNV-1a(deviceId|portId) 决定，两位小数百分比 + 对应 200GE 速率；
 *           同样输入在任何进程/机器上得到同一份输出。
 * ============================================================================
 */
package com.oecm.mockdevice

import java.nio.file.Path
import java.util.Locale

/** 交换机角色（只有 LEAF / SPINE 是端口负载的被监控交换机）。 */
enum class MockSwitchRole { LEAF, SPINE }

/** 一台模拟交换机上的一个端口及其确定性样本（未知值用 null，绝不补 0）。 */
data class SimulatedSwitchPort(
    /** 拓扑里的端口名，也是 CLI detail 的块头名（保留 `:1` / `:2` 拆分口后缀）。 */
    val portId: String,
    /** brief 里的 PHY 列；null = 未知（输出 `-`）。 */
    val phy: String?,
    /** brief 里的 Protocol 列；null = 未知（输出 `-`）。 */
    val protocol: String?,
    /** InUti 数值（`0.84%` → 0.84）；null = 未知（输出 `-`）。 */
    val inUtiPercent: Double?,
    /** OutUti 数值；null = 未知（输出 `-`）。 */
    val outUtiPercent: Double?,
    /** 该端口的统计窗口（秒）；缺失分支在 brief 里不出现。 */
    val windowSec: Int?,
    val inRateBitsPerSec: Long,
    val outRateBitsPerSec: Long,
    /** false = 在 brief 里故意缺行（拓扑与 detail 仍保留该端口）。 */
    val presentInBrief: Boolean = true,
)

/** 一台模拟交换机：连接身份 + 端口样本 + VRP 文本渲染。 */
data class SimulatedSwitch(
    /** 稳定设备 id（如 `leaf-1`），也是主机密钥文件名的一部分。 */
    val deviceId: String,
    /** 拓扑 nodeId；同时是 OECM 设备表里应填的 host（127/8）。 */
    val nodeId: String,
    val role: MockSwitchRole,
    val groupId: String,
    /** VRP 提示符（如 `<mock-leaf-1>`，不含换行）。 */
    val prompt: String,
    val dominantWindowSec: Int,
    val ports: List<SimulatedSwitchPort>,
) {
    init {
        require(deviceId.matches(Regex("^[A-Za-z0-9_-]{1,32}$"))) { "设备 id 只允许 [A-Za-z0-9_-] 且长度 1..32：$deviceId" }
        require(isLoopbackIpv4(nodeId)) { "合成交换机 nodeId 必须是 127/8 回环地址：$nodeId" }
        require(prompt.isNotBlank() && !prompt.contains('\n') && !prompt.contains('\r')) {
            "VRP 提示符必须非空且不含换行：$prompt"
        }
        require(dominantWindowSec > 0) { "主导窗口必须为正：$dominantWindowSec" }
    }

    /** 该设备的主导窗口；端口窗口确实按 [dominantWindowSec] 的规则混合。 */
    val windowSec: Int get() = dominantWindowSec

    /** 该设备有效端口窗口的众数（与 SwitchPortCliParser 的口径一致；并列取小）。 */
    fun effectiveWindowSec(): Int? = modeOfWindows(ports.map { it.windowSec })

    /**
     * 现行采集器的全局窗口配置查询响应正文（不含回显/提示符）：
     * `set flow-stat interval <N>`，其中 N 与 [effectiveWindowSec] 一致。
     *
     * ⚠️ 现行生产采集器发的是 `display interface brief` + flow-stat 配置查询；
     *    端口 detail 的 `Last N seconds` 只作旧路径兼容，**不**用来推导全局配置窗口。
     */
    fun flowStatConfigText(): String {
        val interval =
            effectiveWindowSec()
                ?: error("设备 $deviceId 没有有效端口窗口，无法生成 flow-stat 配置")
        return "set flow-stat interval $interval"
    }

    fun portById(portId: String): SimulatedSwitchPort? = ports.firstOrNull { it.portId == portId }

    /** `display interface brief` 的正文（不含命令行回显与提示符）。 */
    fun briefText(): String {
        val lines = ArrayList<String>(ports.size + 2)
        lines += "PHY: *down: administratively down; Stby: standby"
        lines +=
            String.format(
                Locale.ROOT,
                "%-28s %-5s %-8s %7s %7s %10s %10s",
                "Interface",
                "PHY",
                "Protocol",
                "InUti",
                "OutUti",
                "inErrors",
                "outErrors",
            )
        for (p in ports) {
            if (!p.presentInBrief) continue
            lines +=
                String.format(
                    Locale.ROOT,
                    "%-28s %-5s %-8s %7s %7s %10d %10d",
                    p.portId,
                    p.phy ?: "-",
                    p.protocol ?: "-",
                    p.inUtiPercent?.let { String.format(Locale.ROOT, "%.2f%%", it) } ?: "-",
                    p.outUtiPercent?.let { String.format(Locale.ROOT, "%.2f%%", it) } ?: "-",
                    0,
                    0,
                )
        }
        return lines.joinToString("\n")
    }

    /** `display interface` 的正文（逐端口块 + `Last N seconds` 窗口；不含回显/提示符）。 */
    fun detailText(): String =
        ports.joinToString("\n\n") { p ->
            val up = p.phy == "up"
            val lines = ArrayList<String>(6)
            lines += "${p.portId} current state : ${if (up) "UP" else "DOWN"}"
            lines += "Line protocol current state : ${if (p.protocol == "up") "UP" else "DOWN"}"
            lines += "Description: OECM mock synthetic port"
            lines += "Switch Port, PVID : 1, TPID : 8100(Hex), The Maximum Frame Length is 9216"
            val window = p.windowSec ?: dominantWindowSec
            val inPackets = p.inRateBitsPerSec / (64L * 8L)
            val outPackets = p.outRateBitsPerSec / (64L * 8L)
            lines += "Last $window seconds input rate ${p.inRateBitsPerSec} bits/sec, $inPackets packets/sec"
            lines += "Last $window seconds output rate ${p.outRateBitsPerSec} bits/sec, $outPackets packets/sec"
            lines.joinToString("\n")
        }
}

/** 合成拓扑的一条物理边（两端节点 + 端口原样保留）。 */
data class MockTopologyEdge(
    val aNodeId: String,
    val aPortId: String,
    val bNodeId: String,
    val bPortId: String,
)

/** 合成拓扑节点（OXC / Leaf / Spine / Server）。 */
data class MockTopologyNode(
    val nodeId: String,
    val role: String,
    val groupId: String? = null,
    val portNum: Int? = null,
)

/**
 * 一份完整合成拓扑（可直接作为 `POST /api/network/topology/import` 的请求体）。
 *
 * `importJson()` 输出的 `node_id` 与各交换机绑定地址/设备表 host 完全相同。
 */
data class MockSwitchTopology(
    val profile: String,
    val version: String,
    val requestId: String,
    val leaves: List<MockTopologyNode>,
    val spines: List<MockTopologyNode>,
    val servers: List<MockTopologyNode>,
    val oxcs: List<MockTopologyNode>,
    val edges: List<MockTopologyEdge>,
    val switches: List<SimulatedSwitch>,
) {
    init {
        require(edges.isNotEmpty()) { "合成拓扑不得为空" }
    }

    val leafCount: Int get() = leaves.size
    val spineCount: Int get() = spines.size
    val switchPortCount: Int get() = switches.sumOf { it.ports.size }

    /** 一机一票的全局标准窗口（mode，平票取小）——仅用于文档/测试断言。 */
    val expectedGlobalWindowSec: Int? get() = modeOfWindows(switches.map { it.effectiveWindowSec() })

    fun switchByDeviceId(deviceId: String): SimulatedSwitch? =
        switches.firstOrNull { it.deviceId.equals(deviceId, ignoreCase = true) }

    fun switchByNodeId(nodeId: String): SimulatedSwitch? = switches.firstOrNull { it.nodeId == nodeId }

    /** 解析单台交换机（接受设备 id 如 `leaf-1` 或拓扑 nodeId 如 `127.0.0.21`）。 */
    fun switchOf(idOrNodeId: String): SimulatedSwitch? =
        switchByDeviceId(idOrNodeId) ?: switchByNodeId(idOrNodeId.trim())

    /** OECM 导入报文（IMPORT_FULL_TOPO，v4.0.261230）。 */
    fun importJson(): String {
        val sb = StringBuilder()
        sb.append("{\n")
        sb.append("  \"version\": ").append(jsonString(version)).append(",\n")
        sb.append("  \"request_id\": ").append(jsonString(requestId)).append(",\n")
        sb.append("  \"message_type\": \"IMPORT_FULL_TOPO\",\n")
        sb.append("  \"topology\": {\n")
        sb.append("    \"oxc_nodes\": [")
        sb.append(
            oxcs.joinToString(", ") { "{\"node_id\": ${jsonString(it.nodeId)}, \"port_num\": ${it.portNum ?: 272}}" },
        )
        sb.append("],\n")
        sb.append("    \"server_nodes\": [")
        sb.append(servers.joinToString(", ") { "{\"node_id\": ${jsonString(it.nodeId)}}" })
        sb.append("],\n")
        sb.append("    \"leaf_nodes\": [")
        sb.append(
            leaves.joinToString(", ") {
                "{\"node_id\": ${jsonString(it.nodeId)}, \"group_id\": ${jsonString(it.groupId ?: "1")}}"
            },
        )
        sb.append("],\n")
        sb.append("    \"spine_nodes\": [")
        sb.append(
            spines.joinToString(", ") {
                "{\"node_id\": ${jsonString(it.nodeId)}, \"group_id\": ${jsonString(it.groupId ?: "2")}}"
            },
        )
        sb.append("],\n")
        sb.append("    \"edges\": [\n")
        sb.append(
            edges.joinToString(",\n") { e ->
                "      {" +
                    "\"a_node_id\": ${jsonString(e.aNodeId)}, " +
                    "\"a_node_port_id\": ${jsonString(e.aPortId)}, " +
                    "\"b_node_id\": ${jsonString(e.bNodeId)}, " +
                    "\"b_node_port_id\": ${jsonString(e.bPortId)}}"
            },
        )
        sb.append("\n    ]\n")
        sb.append("  }\n")
        sb.append("}\n")
        return sb.toString()
    }

    private fun jsonString(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append(String.format(Locale.ROOT, "\\u%04x", c.code)) else sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }
}

/** 交换机 CLI 只读命令白名单（与服务端/客户端精确一致，逐字匹配）。 */
object MockSwitchCommands {
    /** 会话初始化命令（关闭分页）；不作为业务命令，但 mock shell 逐字接受并回显。 */
    const val SCREEN_LENGTH: String = "screen-length 0 temporary"
    const val DISPLAY_INTERFACE_BRIEF: String = "display interface brief"

    /** 旧采集器/legacy 读取逐端口 detail（含 `Last N seconds`）。 */
    const val DISPLAY_INTERFACE: String = "display interface"

    /** 现行采集器的全局采样窗口配置查询（与 southbound SwitchCliCommands 同名同字面值）。 */
    const val DISPLAY_FLOW_STAT_CONFIG: String = "display current-configuration | include flow-stat"

    val ALLOWED: List<String> =
        listOf(
            SCREEN_LENGTH,
            DISPLAY_INTERFACE_BRIEF,
            DISPLAY_INTERFACE,
            DISPLAY_FLOW_STAT_CONFIG,
        )

    fun isAllowed(command: String): Boolean = command in ALLOWED
}

/** 默认 SSH 端口（与 OECM 的 SwitchCliConfig.DEFAULT_SSH_PORT 相同）。 */
const val MOCK_SWITCH_DEFAULT_PORT: Int = 22
const val MOCK_SWITCH_DEFAULT_USERNAME: String = "mockuser"
const val MOCK_SWITCH_DEFAULT_PASSWORD: String = "mockpass"

/**
 * 一台交换机 SSH mock 的配置。
 *
 * ⚠️ [host] 必须是 127/8 的字面 IPv4（只绑回环；`localhost` 与其它地址一律拒绝）。
 * ⚠️ 与 OECM 联调时 [host] 必须等于 [SimulatedSwitch.nodeId]（拓扑 nodeId = 设备表 host）。
 */
data class MockSwitchConfig(
    val simulated: SimulatedSwitch,
    val host: String = simulated.nodeId,
    val port: Int = MOCK_SWITCH_DEFAULT_PORT,
    val username: String = MOCK_SWITCH_DEFAULT_USERNAME,
    val password: String = MOCK_SWITCH_DEFAULT_PASSWORD,
    /** 主机密钥文件；null = 临时密钥（每次启动不同，测试/一次性演示用）。 */
    val hostKeyPath: Path? = null,
    /** VRP 提示符（默认 `<mock-leaf-1>` 这类）。 */
    val prompt: String = simulated.prompt,
) {
    init {
        require(isLoopbackIpv4(host)) {
            "交换机 mock 只允许绑定 127/8 回环 IPv4 字面地址（收到 '$host'）"
        }
        require(port in 0..65535) { "端口非法：$port" }
        require(username.isNotBlank()) { "username 不得为空" }
        require(password.isNotEmpty()) { "password 不得为空" }
        require(prompt.isNotBlank() && !prompt.contains('\n') && !prompt.contains('\r')) {
            "VRP 提示符必须非空且不含换行：$prompt"
        }
    }

    /** 不把口令带进 toString。 */
    override fun toString(): String =
        "MockSwitchConfig(deviceId=${simulated.deviceId}, host=$host, port=$port, " +
            "username=$username, password=***, prompt=$prompt, hostKeyPath=$hostKeyPath)"
}

/**
 * 全拓扑交换机仿真场景（`--mode switch-cli` / `--profile full-topology`）。
 *
 * 固定 4 Leaf + 4 Spine + 8 Server + 2 OXC：
 *   64 Leaf-Server + 32 Leaf-Spine + 32 Spine-OXC = 128 edges；
 *   Leaf 每台 24 口、Spine 每台 16 口 ⇒ 160 个交换机端端口。
 */
object MockSwitchScenario {
    const val FULL_TOPOLOGY: String = "full-topology"
    const val DEFAULT_PROFILE: String = FULL_TOPOLOGY
    const val DEFAULT_PORT: Int = MOCK_SWITCH_DEFAULT_PORT
    const val DEFAULT_USERNAME: String = MOCK_SWITCH_DEFAULT_USERNAME
    const val DEFAULT_PASSWORD: String = MOCK_SWITCH_DEFAULT_PASSWORD

    val profiles: List<String> = listOf(FULL_TOPOLOGY)

    private val WINDOWS: List<Int> = listOf(10, 60, 300)

    /** 8 台交换机的稳定顺序（也是地址/端口 ordinal 的来源）。 */
    private val LEAF_DEVICES: List<Triple<String, String, Int>> =
        listOf(
            Triple("leaf-1", "127.0.0.21", 10),
            Triple("leaf-2", "127.0.0.22", 60),
            Triple("leaf-3", "127.0.0.23", 10),
            Triple("leaf-4", "127.0.0.24", 300),
        )
    private val SPINE_DEVICES: List<Triple<String, String, Int>> =
        listOf(
            Triple("spine-1", "127.0.0.31", 60),
            Triple("spine-2", "127.0.0.32", 10),
            Triple("spine-3", "127.0.0.33", 60),
            Triple("spine-4", "127.0.0.34", 300),
        )
    private val SERVER_HOSTS: List<String> = (101..108).map { "127.0.0.$it" }
    private val OXC_HOSTS: List<String> = listOf("127.0.0.111", "127.0.0.112")

    private const val LEAF_PORT_COUNT: Int = 24
    private const val SPINE_PORT_COUNT: Int = 16
    private const val LEAF_SERVER_PORTS: Int = 16
    private const val LEAF_SPINE_PORTS: Int = 8
    private const val SPINE_LEAF_PORTS: Int = 8
    private const val SPINE_OXC_PORTS: Int = 8

    /** 当前支持的 profile 的拓扑（懒加载一次；内容不可变）。 */
    fun topology(profile: String = DEFAULT_PROFILE): MockSwitchTopology {
        val key = profile.trim().lowercase()
        if (key != FULL_TOPOLOGY) {
            throw IllegalArgumentException(
                "不知道交换机仿真 profile '$profile'。可选：${profiles.joinToString(", ")}" +
                    "（默认 $DEFAULT_PROFILE）。",
            )
        }
        return fullTopology
    }

    fun importJson(profile: String = DEFAULT_PROFILE): String = topology(profile).importJson()

    fun switches(profile: String = DEFAULT_PROFILE): List<SimulatedSwitch> = topology(profile).switches

    /** 单台交换机（接受 `leaf-1` 或 `127.0.0.21`）。 */
    fun switchOf(
        idOrNodeId: String,
        profile: String = DEFAULT_PROFILE,
    ): SimulatedSwitch =
        topology(profile).switchOf(idOrNodeId)
            ?: throw IllegalArgumentException(
                "不知道交换机 '$idOrNodeId'。可选：${
                    switches(profile).joinToString(", ") { "${it.deviceId}(${it.nodeId})" }
                }",
            )

    /** 默认的每机主机密钥目录：`~/.oecm/mock-device/switches`（仓库外）。 */
    fun defaultHostKeyDir(): Path =
        Path.of(
            System.getProperty("user.home") ?: ".",
            ".oecm",
            "mock-device",
            "switches",
        )

    fun defaultHostKeyPath(
        deviceId: String,
        dir: Path = defaultHostKeyDir(),
    ): Path = dir.resolve("$deviceId.ser")

    /**
     * 单台配置。拓扑 nodeId 默认就是绑定地址（OECM 设备表 host 需与之一致）。
     */
    fun config(
        deviceIdOrNodeId: String,
        profile: String = DEFAULT_PROFILE,
        host: String? = null,
        port: Int = DEFAULT_PORT,
        username: String = DEFAULT_USERNAME,
        password: String = DEFAULT_PASSWORD,
        hostKeyPath: Path? = null,
    ): MockSwitchConfig {
        val sw = switchOf(deviceIdOrNodeId, profile)
        return MockSwitchConfig(
            simulated = sw,
            host = host ?: sw.nodeId,
            port = port,
            username = username,
            password = password,
            hostKeyPath = hostKeyPath,
        )
    }

    /**
     * 8 台交换机的并行配置（每台一个 127/8 地址；同一端口可相同，如 22）。
     *
     * @param hostKeyDir 每机密钥目录（默认 `~/.oecm/mock-device/switches`）；
     *                   null = 全部临时密钥（测试/一次性演示用）。
     */
    fun configs(
        profile: String = DEFAULT_PROFILE,
        port: Int = DEFAULT_PORT,
        username: String = DEFAULT_USERNAME,
        password: String = DEFAULT_PASSWORD,
        hostKeyDir: Path? = defaultHostKeyDir(),
    ): List<MockSwitchConfig> =
        switches(profile).map { sw ->
            MockSwitchConfig(
                simulated = sw,
                host = sw.nodeId,
                port = port,
                username = username,
                password = password,
                hostKeyPath = hostKeyDir?.let { defaultHostKeyPath(sw.deviceId, it) },
            )
        }

    /** `--list-scenarios` 在 switch-cli 模式下的说明（纯文本）。 */
    fun describe(): String =
        buildString {
            appendLine("交换机仿真 profile：$FULL_TOPOLOGY")
            appendLine(
                "  Leaf x4 + Spine x4 + Server x8 + OXC x2；128 条边（64 Leaf-Server / 32 Leaf-Spine / 32 Spine-OXC）",
            )
            appendLine("  160 个交换机端端口；现行采集器读 flow-stat 配置窗口（每台=有效窗口），一机一票全局众数=10；detail 保留 10/60/300 混合窗口兼容旧路径")
            for (sw in switches()) {
                val ports = sw.ports
                val unknown = ports.filter { it.inUtiPercent == null }.map { it.portId }
                val missing = ports.filter { !it.presentInBrief }.map { it.portId }
                appendLine(
                    "  ${sw.deviceId.padEnd(8)} host=${sw.nodeId.padEnd(11)} prompt=${sw.prompt.padEnd(15)} " +
                        "ports=${ports.size} flow-stat=${sw.flowStatConfigText().removePrefix(
                            "set flow-stat interval ",
                        )}s " +
                        "dominant=${sw.dominantWindowSec}s" +
                        (if (unknown.isNotEmpty()) " unknown=$unknown" else "") +
                        (if (missing.isNotEmpty()) " briefMissing=$missing" else ""),
                )
            }
        }.trimEnd()

    // ---------------------------------------------------------------- 合成数据

    private val fullTopology: MockSwitchTopology by lazy { buildFullTopology() }

    private fun buildFullTopology(): MockSwitchTopology {
        val leaves =
            LEAF_DEVICES.mapIndexed { index, (id, host, dominant) ->
                buildSwitch(
                    deviceId = id,
                    nodeId = host,
                    role = MockSwitchRole.LEAF,
                    groupId = "1",
                    dominantWindowSec = dominant,
                    portCount = LEAF_PORT_COUNT,
                    unknownOrdinals = if (id == "leaf-1") setOf(24) else emptySet(),
                    briefMissingOrdinals = if (id == "leaf-2") setOf(23) else emptySet(),
                    portIndex = index,
                )
            }
        val spines =
            SPINE_DEVICES.mapIndexed { index, (id, host, dominant) ->
                buildSwitch(
                    deviceId = id,
                    nodeId = host,
                    role = MockSwitchRole.SPINE,
                    groupId = "2",
                    dominantWindowSec = dominant,
                    portCount = SPINE_PORT_COUNT,
                    unknownOrdinals = emptySet(),
                    briefMissingOrdinals = emptySet(),
                    portIndex = index,
                )
            }
        val allSwitches = leaves + spines
        val edges = ArrayList<MockTopologyEdge>(128)

        // 64 Leaf-Server：每 Leaf 16 个不同端口（ordinal 1..16）。
        for ((li, leaf) in leaves.withIndex()) {
            for (k in 1..LEAF_SERVER_PORTS) {
                val serverIndex = (li * 4 + k - 1) % SERVER_HOSTS.size
                edges +=
                    MockTopologyEdge(
                        aNodeId = leaf.nodeId,
                        aPortId = leaf.ports[k - 1].portId,
                        bNodeId = SERVER_HOSTS[serverIndex],
                        bPortId = "eth${li}_$k",
                    )
            }
        }
        // 32 Leaf-Spine：每 Leaf 8 口（ordinal 17..24），每 Spine 8 口（ordinal 1..8）。
        for ((li, leaf) in leaves.withIndex()) {
            for (k in 1..LEAF_SPINE_PORTS) {
                val spineIndex = (k - 1) % spines.size
                val spine = spines[spineIndex]
                val leafOrdinal = LEAF_SERVER_PORTS + k
                val spineOrdinal = li * 2 + ((k - 1) / 4) + 1
                edges +=
                    MockTopologyEdge(
                        aNodeId = leaf.nodeId,
                        aPortId = leaf.ports[leafOrdinal - 1].portId,
                        bNodeId = spine.nodeId,
                        bPortId = spine.ports[spineOrdinal - 1].portId,
                    )
            }
        }
        // 32 Spine-OXC：每 Spine 8 口（ordinal 9..16）；OCX 端口带 R/T 对（交替书写方向）。
        for ((si, spine) in spines.withIndex()) {
            for (k in 1..SPINE_OXC_PORTS) {
                val oxcIndex = (k - 1) / 4
                val pair = si * 8 + k
                val r = "%02d".format(Locale.ROOT, pair)
                val t = "%02d".format(Locale.ROOT, pair)
                val oxcPort =
                    if (pair % 2 == 0) {
                        "Shelf0-1-P1OM256-1(T$t/R$r)"
                    } else {
                        "Shelf0-1-P1OM256-1(R$r/T$t)"
                    }
                val spineOrdinal = SPINE_LEAF_PORTS + k
                edges +=
                    MockTopologyEdge(
                        aNodeId = spine.nodeId,
                        aPortId = spine.ports[spineOrdinal - 1].portId,
                        bNodeId = OXC_HOSTS[oxcIndex],
                        bPortId = oxcPort,
                    )
            }
        }

        return MockSwitchTopology(
            profile = FULL_TOPOLOGY,
            version = "v4.0.261230",
            requestId = "oecm-mock-full-topology",
            leaves = leaves.map { MockTopologyNode(it.nodeId, "LEAF", it.groupId) },
            spines = spines.map { MockTopologyNode(it.nodeId, "SPINE", it.groupId) },
            servers = SERVER_HOSTS.map { MockTopologyNode(it, "SERVER") },
            oxcs = OXC_HOSTS.map { MockTopologyNode(it, "OXC", portNum = 272) },
            edges = edges,
            switches = allSwitches,
        )
    }

    private fun buildSwitch(
        deviceId: String,
        nodeId: String,
        role: MockSwitchRole,
        groupId: String,
        dominantWindowSec: Int,
        portCount: Int,
        unknownOrdinals: Set<Int>,
        briefMissingOrdinals: Set<Int>,
        portIndex: Int,
    ): SimulatedSwitch {
        val others = WINDOWS.filter { it != dominantWindowSec }.sorted()
        val otherA = others[0]
        val otherB = others[1]
        val ports =
            (1..portCount).map { ordinal ->
                val index = ordinal - 1
                val window =
                    when {
                        index % 4 == 0 -> otherA
                        index % 4 == 2 -> otherB
                        else -> dominantWindowSec
                    }
                val portId = "400GE1/0/$ordinal:${if (ordinal % 2 == 1) 1 else 2}"
                val unknown = ordinal in unknownOrdinals
                val showInBrief = ordinal !in briefMissingOrdinals
                val inHundredths = Math.floorMod(stableHash("$deviceId|$portId|in"), 9851)
                val outHundredths = Math.floorMod(stableHash("$deviceId|$portId|out"), 9851)
                // 拆分口按 200GE 计：0.01% = 20,000,000 bits/sec。
                val inRate = inHundredths.toLong() * 20_000_000L
                val outRate = outHundredths.toLong() * 20_000_000L
                SimulatedSwitchPort(
                    portId = portId,
                    phy = if (unknown) null else "up",
                    protocol = if (unknown) null else "up",
                    inUtiPercent = if (unknown) null else inHundredths / 100.0,
                    outUtiPercent = if (unknown) null else outHundredths / 100.0,
                    windowSec = window,
                    inRateBitsPerSec = if (unknown) 0L else inRate,
                    outRateBitsPerSec = if (unknown) 0L else outRate,
                    presentInBrief = showInBrief,
                )
            }
        return SimulatedSwitch(
            deviceId = deviceId,
            nodeId = nodeId,
            role = role,
            groupId = groupId,
            prompt = "<mock-${role.name.lowercase()}-${portIndex + 1}>",
            dominantWindowSec = dominantWindowSec,
            ports = ports,
        )
    }

    /** FNV-1a 64：跨进程/跨 JVM 稳定（不用 String.hashCode，也不用随机数）。 */
    private fun stableHash(text: String): Long {
        var h = -3750763034362895579L // 0xcbf29ce484222325
        for (b in text.toByteArray(Charsets.UTF_8)) {
            h = h xor (b.toLong() and 0xffL)
            h *= 1099511628211L // 0x100000001b3
        }
        return h
    }
}

/** 众数（只计正数窗口；并列取数值最小）。与 app 的采样窗口众数口径一致。 */
internal fun modeOfWindows(windows: Iterable<Int?>): Int? {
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

/** 严格 127/8 IPv4 字面地址判断（不接受主机名/`localhost`/IPv6）。 */
internal fun isLoopbackIpv4(host: String): Boolean {
    val m = Regex("^127\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$").matchEntire(host) ?: return false
    return m.groupValues.drop(1).all { part ->
        val n = part.toIntOrNull() ?: return@all false
        n in 0..255 && (part.length == 1 || !part.startsWith("0"))
    }
}
