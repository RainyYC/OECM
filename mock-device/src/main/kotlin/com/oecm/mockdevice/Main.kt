/*
 * OECM — mock-device / 独立程序入口
 *
 * ============================================================================
 * 【这个入口为谁而存在】
 *
 * 用户在外网调 UI 效果时需要一台"能被当成真设备接上去"的东西：不经过 `--mock`
 * （那条路绕过对端身份校验，证明不了"档案 → 准入 → 信任锚 → 取数 → 报告"的完整链路），
 * 而是一个**独立进程**，在别的终端里跑着，OECM 用设备档案去连它。
 *
 * 故这里不做任何"聪明事"：
 *   · 参数就那么几个（端口/场景/凭据/主机密钥），打印的信息是运维真正要抄的两行：
 *     **监听地址**与**主机密钥指纹**（外加一行可直接粘进 known_hosts 的内容）；
 *   · 主机密钥**默认落盘**（重启之间不变）——这是"客户端能配出真实信任锚"的前提；
 *   · 口令**真的校验**（错凭据会被拒绝，与真机一致），不是"来者不拒"。
 *
 * ⚠️ 只绑回环（127.0.0.1）：假设备**不该**被外部网络访问到。要给别人用，
 *    请让对方连你自己机器上的 OECM，而不是把假设备暴露出去。
 * ============================================================================
 */
package com.oecm.mockdevice

import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess

/** 退出码（与 app 的约定同风格：能机读地区分失败原因）。 */
object MockDeviceExit {
    const val OK: Int = 0
    const val USAGE: Int = 2
    const val START_FAILED: Int = 3
}

fun main(args: Array<String>) {
    val opts =
        try {
            MainOptions.parse(args)
        } catch (e: UsageException) {
            System.err.println(e.message)
            System.err.println()
            System.err.println(MainOptions.USAGE)
            exitProcess(MockDeviceExit.USAGE)
        }

    if (opts.help) {
        println(MainOptions.USAGE)
        return
    }
    if (opts.listScenarios) {
        if (opts.mode == "switch-cli") {
            println(MockSwitchScenario.describe())
            return
        }
        println("可用场景（--scenario <name>）：")
        println(MockScenarios.describe())
        return
    }
    if (opts.mode == "switch-cli") {
        runSwitchCliMode(opts)
        return
    }

    val scenario =
        try {
            MockScenarios.of(opts.scenario)
        } catch (e: IllegalArgumentException) {
            System.err.println(e.message)
            exitProcess(MockDeviceExit.USAGE)
        }

    val hostKeyPath: Path? = if (opts.noPersistentHostKey) null else (opts.hostKeyPath ?: HostKey.defaultPath())
    val handle =
        try {
            startMockDevice(
                scenario.config(
                    port = opts.port,
                    username = opts.username,
                    password = opts.password,
                    hostKeyPath = hostKeyPath,
                ),
            )
        } catch (e: Exception) {
            System.err.println("启动失败：${e::class.simpleName}: ${e.message}")
            System.err.println("处置：端口被占用时换一个（--port），或用 --port=0 让系统分配。")
            exitProcess(MockDeviceExit.START_FAILED)
        }

    printBanner(handle, scenario)

    // 常驻：直到 Ctrl-C（SIGINT/SIGTERM 都会走到 shutdown hook）。
    val stopped = CountDownLatch(1)
    Runtime.getRuntime().addShutdownHook(
        Thread {
            println()
            println("正在停止假设备（关闭监听端口与会话）…")
            runCatching { handle.close() }
            println("已停止。")
            stopped.countDown()
        },
    )
    // ⚠️ 这里**不**用 handle.close() 之外的等待方式：主线程停在闩上，
    //    信号到来时由 hook 关设备（顺序不可颠倒——否则 MINA 的 IO 线程会与 JVM 退出竞争）。
    stopped.await()
}

/** 启动横幅：运维要抄的两行在最上面，其余是"这是什么、怎么接"的说明。 */
private fun printBanner(
    handle: MockDeviceHandle,
    scenario: MockScenario,
) {
    bannerLines(handle, scenario).forEach(::println)
}

/**
 * 横幅的**每一行**（与打印分开：这是**面向运维的展示文本**，必须有断言盯着它，
 * 而"直接 println"没法断言。见 `DisplayTextContractTest`）。
 *
 * ⚠️ 契约：纯文本，不得含 markdown 记号 —— 运维在终端里看到的 `**` 不是强调，是噪音。
 */
internal fun bannerLines(
    handle: MockDeviceHandle,
    scenario: MockScenario,
): List<String> =
    buildList {
        add("=".repeat(78))
        add("OECM 假设备（mock-device）—— 它不是真机：数据是脚本化的，只在回环上监听")
        add("=".repeat(78))
        add("场景      : ${scenario.name} —— ${scenario.headline}")
        add("数据来源  : ${scenario.provenance}")
        add("监听      : ${handle.host}:${handle.port}（SSH + netconf subsystem；只绑回环）")
        add("凭据      : 用户名 ${handle.username}（口令按启动参数；错误凭据会被拒绝，与真机一致）")
        add("")
        // ★ 主机密钥：这两行是"把假设备当真机接上去"的关键。
        if (handle.hostKeyPath == null) {
            add("⚠️ 主机密钥 : 临时（--no-persistent-host-key）⇒ 每次启动指纹都不同，")
            add("            客户端无法配置可信锚（只能用 AcceptAny）。要真机式用法请去掉该开关。")
        } else {
            val how = if (handle.hostKeyCreated) "本次新建并落盘" else "复用已有"
            add("主机密钥  : ${handle.hostKeyPath}（$how ⇒ 重启不变）")
        }
        add("指纹      : ${handle.hostKeyFingerprint}   ← 写 devices.<id>.hostKey.fingerprints")
        add("known_hosts 一行（可直接追加）:")
        add("  ${handle.hostKeyKnownHostsLine}")
        add("")
        add("OECM 侧（不加 --mock）：")
        add("  devices.MOCK1.host=${handle.host}")
        add("  devices.MOCK1.port=${handle.port}")
        add("  devices.MOCK1.credential.env=MOCK1     # 再给 OECM_DEVICE_MOCK1_USERNAME/PASSWORD")
        add("  devices.MOCK1.hostKey.fingerprints=${handle.hostKeyFingerprint}")
        add("（完整示例见 mock-device/README.md；指纹与 known_hosts 二选一即可）")
        add("=".repeat(78))
        add("按 Ctrl-C 停止。")
        add("")
    }

/** 命令行参数（刻意只有一个类：参数少，解析逻辑不值得再拆一层）。 */
internal data class MainOptions(
    val port: Int = MockScenarios.DEFAULT_PORT,
    val scenario: String = MockScenarios.DEFAULT,
    val username: String = MockScenarios.DEFAULT_USERNAME,
    val password: String = MockScenarios.DEFAULT_PASSWORD,
    val hostKeyPath: Path? = null,
    /** 临时密钥（每次启动都不同）——**故意**做成需要显式打开的开关。 */
    val noPersistentHostKey: Boolean = false,
    val listScenarios: Boolean = false,
    val help: Boolean = false,
    /** 运行模式：`netconf`（缺省，原 OXC 假设备语义）或 `switch-cli`（交换机 SSH shell 仿真）。 */
    val mode: String = "netconf",
    /** switch-cli 单台绑定地址（缺省 = 该设备合成的 127/8 nodeId 地址）。 */
    val bindHost: String? = null,
    /** switch-cli 单台设备 id（leaf-1..4 / spine-1..4，也接受 127/8 nodeId）；缺省 = 8 台并行。 */
    val deviceId: String? = null,
    /** switch-cli 仿真 profile（目前只有 full-topology）。 */
    val profile: String = MockSwitchScenario.DEFAULT_PROFILE,
    /** switch-cli 每机主机密钥目录（默认 ~/.oecm/mock-device/switches）。 */
    val hostKeyDir: Path? = null,
    /** 把合成拓扑导入 JSON 写到该路径（供 POST /api/network/topology/import 使用）。 */
    val topologyOut: Path? = null,
) {
    companion object {
        /** 解析参数：接受 `--k v` 与 `--k=v` 两种写法（运维两种都会写）。 */
        fun parse(args: Array<String>): MainOptions {
            var o = MainOptions()
            var portExplicit = false
            var scenarioExplicit = false
            var profileExplicit = false
            var i = 0

            fun valueFor(
                name: String,
                inline: String?,
            ): String {
                if (inline != null) return inline
                i++
                if (i >= args.size) throw UsageException("参数 $name 缺少取值")
                return args[i]
            }
            while (i < args.size) {
                val raw = args[i]
                val name = raw.substringBefore('=')
                val inline =
                    raw
                        .substringAfter('=', missingDelimiterValue = "")
                        .takeIf { raw.contains('=') }
                when (name) {
                    "--port" -> {
                        val v = valueFor(name, inline)
                        portExplicit = true
                        o = o.copy(port = v.toIntOrNull() ?: throw UsageException("--port 需要整数，收到 '$v'"))
                    }
                    "--scenario" -> {
                        scenarioExplicit = true
                        o = o.copy(scenario = valueFor(name, inline))
                    }
                    "--username" -> o = o.copy(username = valueFor(name, inline))
                    "--password" -> o = o.copy(password = valueFor(name, inline))
                    "--host-key" -> o = o.copy(hostKeyPath = Path.of(valueFor(name, inline)))
                    "--no-persistent-host-key" -> o = o.copy(noPersistentHostKey = true)
                    "--list-scenarios" -> o = o.copy(listScenarios = true)
                    "--help", "-h" -> o = o.copy(help = true)
                    "--mode" -> {
                        val v = valueFor(name, inline).trim().lowercase()
                        if (v != "netconf" && v != "switch-cli") {
                            throw UsageException("--mode 只支持 netconf 或 switch-cli，收到 '$v'")
                        }
                        o = o.copy(mode = v)
                    }
                    "--bind-host" -> o = o.copy(bindHost = valueFor(name, inline))
                    "--device-id" -> o = o.copy(deviceId = valueFor(name, inline))
                    "--profile" -> {
                        profileExplicit = true
                        o = o.copy(profile = valueFor(name, inline))
                    }
                    "--host-key-dir" -> o = o.copy(hostKeyDir = Path.of(valueFor(name, inline)))
                    "--topology-out" -> o = o.copy(topologyOut = Path.of(valueFor(name, inline)))
                    else -> throw UsageException("不认识的参数：$raw")
                }
                i++
            }
            // switch-cli 的默认端口是 22（SSH）；netconf 默认仍是 830（既有语义不变）。
            if (o.mode == "switch-cli" && !portExplicit) o = o.copy(port = 22)
            if (o.mode == "netconf") {
                if (o.bindHost != null ||
                    o.deviceId != null ||
                    o.hostKeyDir != null ||
                    o.topologyOut != null ||
                    profileExplicit
                ) {
                    throw UsageException(
                        "--bind-host / --device-id / --host-key-dir / --topology-out / --profile 只在 --mode switch-cli 下有效",
                    )
                }
            } else {
                if (scenarioExplicit) {
                    throw UsageException(
                        "--mode switch-cli 请用 --profile（不用 --scenario）；默认 profile=${MockSwitchScenario.DEFAULT_PROFILE}",
                    )
                }
                if (o.bindHost != null && o.deviceId == null) {
                    throw UsageException("--bind-host 需要同时指定 --device-id 选择单台交换机（8 台并行时各用固定的 127/8 地址）")
                }
                if (o.bindHost != null && !isLoopbackIpv4(o.bindHost!!)) {
                    throw UsageException("--bind-host 必须是 127/8 回环 IPv4 字面地址（收到 '${o.bindHost}'）")
                }
                if (o.deviceId == null && o.hostKeyPath != null) {
                    throw UsageException("8 台并行时每台独立主机密钥，请用 --host-key-dir；单台请加 --device-id 后用 --host-key")
                }
            }
            return o
        }

        val USAGE: String =
            """
mock-device —— 模拟 NETCONF 设备（把外网开发/UI 调效果当真机用）

用法：
  mock-device [--mode netconf] [--port <n>] [--scenario <name>]
              [--username <u>] [--password <p>]
              [--host-key <path>] [--no-persistent-host-key]
              [--list-scenarios] [--help]

交换机 SSH 仿真模式（--mode switch-cli；缺省仍是 netconf，语义不变）：
  mock-device --mode switch-cli [--profile full-topology] [--port 22]
              [--username <u>] [--password <p>] [--host-key-dir <dir>]
              [--device-id <leaf-1..leaf-4|spine-1..spine-4>] [--bind-host <127/8-IPv4>]
              [--host-key <path>] [--topology-out <path>]
              [--no-persistent-host-key] [--list-scenarios] [--help]

  --mode switch-cli       起 8 台合成交换机（4 Leaf + 4 Spine）的真实 SSH 交互 shell；
                          每台绑定各自 127/8 地址的 22 端口（缺省）；只接受
                          screen-length 0 temporary / display interface brief / display interface /
                          display current-configuration | include flow-stat
                          的精确白名单；现行采集器用 flow-stat 配置查询取全局窗口
                          （每台 set flow-stat interval <该机有效窗口>），输出经 SwitchPortCliParser
                          得到端口/利用率/状态/窗口
  --profile <name>        switch-cli 仿真 profile（默认 full-topology）
  --device-id <id>        只起一台（leaf-1..leaf-4 / spine-1..spine-4，也接受 127/8 nodeId）
  --bind-host <ip>        单台绑定地址（必须 127/8；缺省用该设备 nodeId 地址）
  --host-key-dir <dir>    每机主机密钥目录（默认 ~/.oecm/mock-device/switches/<deviceId>.ser）
  --host-key <path>       单台主机密钥文件路径（与 --device-id 连用）
  --topology-out <path>   导出完整合成拓扑 JSON（POST /api/network/topology/import 的请求体）

参数（netconf 模式）：
  --port <n>              监听端口（默认 ${MockScenarios.DEFAULT_PORT}，即 NETCONF 的标准端口；
                          <n>=0 表示由系统分配随机端口）
  --scenario <name>       数据场景（默认 ${MockScenarios.DEFAULT}；--list-scenarios 看全部）
  --username <u>          登录用户名（默认 ${MockScenarios.DEFAULT_USERNAME}）
  --password <p>          登录口令（默认 ${MockScenarios.DEFAULT_PASSWORD}）
  --host-key <path>       主机密钥文件路径（默认 ${'$'}{user.home}/.oecm/mock-device/hostkey.ser）
                          同一路径重启后指纹不变 ⇒ 客户端可以配真实信任锚
  --no-persistent-host-key 用临时主机密钥（每次启动都不同；只适合一次性演示）
  --list-scenarios        列出场景及各自演示什么
  --help                  显示本帮助

例：
  mock-device --port 8300 --scenario real-field --username mockuser --password mockpass
  mock-device --mode switch-cli --topology-out /tmp/mock-topology.json

⚠️ netconf 模式只绑 127.0.0.1；switch-cli 模式只绑 127/8 回环地址
   （假设备不该被外部网络访问到）。OECM 侧请按真机配置设备表，
   指纹取启动横幅打印的值并写入设备表项（与旧键 devices.<id>.hostKey.fingerprints 同一行指纹；
   不要用 --mock）。
            """.trimIndent()
    }
}

internal class UsageException(
    message: String,
) : Exception(message)
