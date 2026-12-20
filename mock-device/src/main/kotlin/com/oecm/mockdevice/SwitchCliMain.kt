/*
 * OECM — mock-device / `--mode switch-cli` 的命令行装配与启动
 *
 * 与 Main.kt 的 netconf 路径分开：原模式的参数/横幅/行为保持原样，只有显式
 * `--mode switch-cli` 才走到这里。本文件只做"参数 → 配置 → 启动 → 横幅/等待"，
 * 协议与数据分别在 MinaSwitchDevice / SwitchSimulation。
 */
package com.oecm.mockdevice

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess

/** switch-cli 模式解析后的启动计划（便于测试参数到配置的映射）。 */
internal data class SwitchCliPlan(
    val profile: String,
    val topology: MockSwitchTopology,
    val configs: List<MockSwitchConfig>,
    val fleet: Boolean,
    val topologyOut: Path?,
)

/** 把命令行参数解析成一份启动计划（不启动任何监听）。 */
internal fun switchCliPlan(opts: MainOptions): SwitchCliPlan {
    val topology =
        try {
            MockSwitchScenario.topology(opts.profile)
        } catch (e: IllegalArgumentException) {
            throw UsageException(e.message ?: "未知 profile：${opts.profile}")
        }
    val topologyOut = opts.topologyOut
    if (opts.deviceId != null) {
        val sw =
            try {
                MockSwitchScenario.switchOf(opts.deviceId, opts.profile)
            } catch (e: IllegalArgumentException) {
                throw UsageException(e.message ?: "未知设备：${opts.deviceId}")
            }
        val bindHost = opts.bindHost ?: sw.nodeId
        if (!isLoopbackIpv4(bindHost)) {
            throw UsageException("--bind-host 必须是 127/8 回环 IPv4 字面地址（收到 '$bindHost'）")
        }
        val hostKey: Path? =
            when {
                opts.noPersistentHostKey -> null
                opts.hostKeyPath != null -> opts.hostKeyPath
                opts.hostKeyDir != null -> MockSwitchScenario.defaultHostKeyPath(sw.deviceId, opts.hostKeyDir)
                else -> MockSwitchScenario.defaultHostKeyPath(sw.deviceId)
            }
        val cfg =
            MockSwitchConfig(
                simulated = sw,
                host = bindHost,
                port = opts.port,
                username = opts.username,
                password = opts.password,
                hostKeyPath = hostKey,
            )
        return SwitchCliPlan(
            profile = topology.profile,
            topology = topology,
            configs = listOf(cfg),
            fleet = false,
            topologyOut = topologyOut,
        )
    }
    if (opts.hostKeyPath != null) {
        throw UsageException("8 台并行时每台独立主机密钥，请用 --host-key-dir；单台请加 --device-id 后用 --host-key")
    }
    if (opts.bindHost != null) {
        throw UsageException("--bind-host 需要同时指定 --device-id 选择单台交换机（8 台并行时各用固定的 127/8 地址）")
    }
    val keyDir: Path? =
        when {
            opts.noPersistentHostKey -> null
            opts.hostKeyDir != null -> opts.hostKeyDir
            else -> MockSwitchScenario.defaultHostKeyDir()
        }
    val configs =
        MockSwitchScenario.configs(
            profile = opts.profile,
            port = opts.port,
            username = opts.username,
            password = opts.password,
            hostKeyDir = keyDir,
        )
    return SwitchCliPlan(
        profile = topology.profile,
        topology = topology,
        configs = configs,
        fleet = true,
        topologyOut = topologyOut,
    )
}

/** `--mode switch-cli` 的入口：启动、打印横幅、等待信号。 */
internal fun runSwitchCliMode(opts: MainOptions) {
    val plan =
        try {
            switchCliPlan(opts)
        } catch (e: UsageException) {
            System.err.println(e.message)
            System.err.println()
            System.err.println(MainOptions.USAGE)
            exitProcess(MockDeviceExit.USAGE)
        }

    var fleetHandle: MockSwitchFleetHandle? = null
    var singleHandle: MockSwitchHandle? = null
    val handles: List<MockSwitchHandle>
    try {
        if (plan.fleet) {
            val f = startMockSwitchFleet(plan.configs, plan.topology)
            fleetHandle = f
            handles = f.switches
        } else {
            val h = startMockSwitch(plan.configs.single())
            singleHandle = h
            handles = listOf(h)
        }
    } catch (e: Exception) {
        System.err.println("启动失败：${e::class.simpleName}: ${e.message}")
        System.err.println(
            "处置：① 22 端口是特权端口：非 root 可在隔离开发机设 sysctl net.ipv4.ip_unprivileged_port_start=22，" +
                "或用 --port 0 测试（OECM 侧固定连 22）；② 端口被占用时换端口/地址。",
        )
        exitProcess(MockDeviceExit.START_FAILED)
    }

    val closeAll: () -> Unit = {
        runCatching { fleetHandle?.close() }
        runCatching { singleHandle?.close() }
    }

    val outPath = plan.topologyOut
    if (outPath != null) {
        try {
            outPath.toAbsolutePath().parent?.let { Files.createDirectories(it) }
            Files.writeString(outPath, plan.topology.importJson())
        } catch (e: Exception) {
            System.err.println("写拓扑导入 JSON 失败：${e::class.simpleName}: ${e.message}")
            closeAll()
            exitProcess(MockDeviceExit.START_FAILED)
        }
    }

    switchBannerLines(handles, plan.topology, outPath).forEach(::println)

    val stopped = CountDownLatch(1)
    Runtime.getRuntime().addShutdownHook(
        Thread {
            println()
            println("正在停止交换机 mock（关闭监听端口与会话）…")
            closeAll()
            println("已停止。")
            stopped.countDown()
        },
    )
    stopped.await()
}

/** 启动横幅的每一行（纯文本；与测试/文档共用同一口径）。 */
internal fun switchBannerLines(
    handles: List<MockSwitchHandle>,
    topology: MockSwitchTopology,
    topologyOut: Path?,
    fleetOverride: Boolean? = null,
): List<String> =
    buildList {
        val fleet = fleetOverride ?: (handles.size > 1)
        add("=".repeat(78))
        add("OECM 交换机 SSH 假设备（mock-device --mode switch-cli）—— 只绑 127/8 回环，数据是合成的")
        add("=".repeat(78))
        add("profile   : ${topology.profile}")
        add(
            "拓扑      : ${topology.leafCount} Leaf / ${topology.spineCount} Spine / " +
                "${topology.servers.size} Server / ${topology.oxcs.size} OXC；" +
                "${topology.edges.size} 条边；${topology.switchPortCount} 个交换机端口",
        )
        add("数据来源  : 合成拓扑 + 确定性端口样本（同输入永远同输出；不含现场地址或生产凭据）")
        add("模式      : ${if (fleet) "全拓扑并行（${handles.size} 台）" else "单台（--device-id）"}")
        add("监听      : 每台交换机一个独立 127/8 地址；只绑回环")
        add(
            "命令白名单: screen-length 0 temporary / display interface brief / display interface / display current-configuration | include flow-stat；其余命令回 Error",
        )
        add("")
        for (h in handles) {
            val ports = h.simulated.ports
            val unknowns = ports.filter { it.inUtiPercent == null }.map { it.portId }
            val briefMissing = ports.filter { !it.presentInBrief }.map { it.portId }
            add("设备      : ${h.deviceId}  ${h.host}:${h.port}  prompt=${h.prompt}")
            add(
                "  端口    : ${ports.size} 个；flow-stat 配置 ${h.flowStatConfigOutput()}；" +
                    "主导窗口 ${h.simulated.dominantWindowSec}s；" +
                    "未知=${if (unknowns.isEmpty()) "无" else unknowns.joinToString(",")}；" +
                    "brief 缺行=${if (briefMissing.isEmpty()) "无" else briefMissing.joinToString(",")}",
            )
            val keyDesc =
                if (h.hostKeyPath == null) {
                    "临时（--no-persistent-host-key）⇒ 重启后指纹会变"
                } else {
                    "${h.hostKeyPath}（${if (h.hostKeyCreated) "本次新建并落盘" else "复用已有"} ⇒ 重启不变）"
                }
            add("  主机密钥: $keyDesc")
            add("  指纹    : ${h.hostKeyFingerprint}")
            add("  known_hosts 一行: ${h.hostKeyKnownHostsLine}")
        }
        add("")
        add("OECM 侧设备表（oecm-devices/<设备id>.properties，一台一个文件；profile.host 必须等于上面的设备地址）：")
        add("  例：host=${handles.first().nodeId}")
        add("      port=22")
        add("      fingerprint=${handles.first().hostKeyFingerprint}")
        add("  （SSH 端口在端口负载采集里固定为 22；每台都写各自 host 与指纹，完整步骤见 mock-device/README.md）")
        if (topologyOut != null) {
            add("拓扑导入 JSON: $topologyOut")
        } else {
            add("拓扑导入 JSON: 加 --topology-out <path> 导出（POST /api/network/topology/import 的请求体）")
        }
        add("凭据      : 用户名 ${handles.first().username}（口令按启动参数；错误凭据会被拒绝，与真机一致）")
        add("=".repeat(78))
        add("按 Ctrl-C 停止。")
        add("")
    }
