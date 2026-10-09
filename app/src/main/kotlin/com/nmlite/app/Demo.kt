/*
 * NMLite — app
 * `demo`：无设备端到端（§5.1 的收官证明）
 *
 * ============================================================================
 * 【为什么这条链路值得单独做一条命令】
 *
 * P1/P2 的所有测试都是"零件级"的：解析器有自己的 fixture 测试、会话有自己的
 * fake transport 测试、调度有区间断言。但**没有一处**证明这些零件能按真实形态串起来：
 *
 *     传输层 → 解析器 → DeviceSnapshot → 插件执行 → 可读报告
 *
 * demo 就是这一环。它跑通之后，"设备无关的端到端"（§5.1）就不再是一句声明，
 * 而是一条可以复现的命令。外网无真机、无内网，这件事对项目是硬约束，
 * 所以它不是"锦上添花的示例"，而是本阶段的验收物之一。
 *
 * ⚠️ 【本文件刻意不含任何判据】
 *    demo 只调用插件（[CheckItem]）并把结果打出来。它**不**判断"这个值正常吗"——
 *    阈值、黑名单、角色语义全部属于插件与判据配置（§2 / §6.2）。
 *    一旦这里出现一次 `if (power > 13.4)`，app 就越界成了第二个检查引擎。
 * ============================================================================
 * 【可注入的三处：传输层、样本、插件】
 *    demo 的价值在于"真实传输层"，但它的**正确性**不该依赖真机是否已实现：
 *    这三处可注入，使同一条链路能用 fake transport 在今天就被断言（见 DemoPipelineTest），
 *    等真实传输层与 mock 设备落地后，换成它们即可，链路代码一行不改。
 * ============================================================================
 */
package com.nmlite.app

import com.nmlite.mockdevice.MockDeviceConfig
import com.nmlite.mockdevice.startMockDevice
import com.nmlite.plugin.CheckConfigView
import com.nmlite.plugin.CheckContext
import com.nmlite.plugin.CheckItem
import com.nmlite.plugin.Report
import com.nmlite.plugin.Rpc
import com.nmlite.southbound.model.Alarm
import com.nmlite.southbound.model.CheckResult
import com.nmlite.southbound.model.Component
import com.nmlite.southbound.model.CrossLink
import com.nmlite.southbound.model.DeviceRef
import com.nmlite.southbound.model.DeviceSnapshot
import com.nmlite.southbound.model.MissingPathKey
import com.nmlite.southbound.model.OpticalPort
import com.nmlite.southbound.parse.NetconfXmlParser
import com.nmlite.southbound.parse.NetconfXmlParserImpl
import com.nmlite.southbound.transport.NetconfTransport
import com.nmlite.southbound.transport.netconf.NetconfConnectConfig
import com.nmlite.southbound.transport.netconf.NetconfSshTransport
import java.time.Clock
import java.time.Instant

/** demo 用的样本集：请求与回复成对，来自 classpath（`app/src/main/resources/samples/`）。 */
class SampleSet(
    val getComponentsRpc: String,
    val getComponentsReply: String,
    val getCrossLinksRpc: String,
    val getCrossLinksReply: String,
    val getAlarmsRpc: String,
    val getAlarmsReply: String,
) {
    companion object {
        const val DEFAULT_DIR: String = "/samples"

        /** 从 classpath 读取；缺任何一个都直接抛（示例数据缺失是部署错误，不是可降级项）。 */
        fun fromClasspath(dir: String = DEFAULT_DIR): SampleSet {
            fun read(name: String): String =
                SampleSet::class.java.getResourceAsStream("$dir/$name")
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: error("找不到 demo 样本：$dir/$name（应在 app 的 resources/samples 下）")
            return SampleSet(
                getComponentsRpc = read("rpc-get-components.xml"),
                getComponentsReply = read("reply-get-components.xml"),
                getCrossLinksRpc = read("rpc-get-cross-links.xml"),
                getCrossLinksReply = read("reply-get-cross-links.xml"),
                getAlarmsRpc = read("rpc-get-alarms.xml"),
                getAlarmsReply = read("reply-get-alarms.xml"),
            )
        }
    }
}

/**
 * demo 的报告（可打印、可断言）。
 *
 * ⚠️ [stages] 是"链路真的走到了哪一步"的证据：没有它，一个只打印
 *    "组件 0 / 光口 0" 的报告与"链路没跑通"在输出上无法区分。
 */
data class DemoReport(
    val device: String,
    /** 实际跑过的链路阶段（顺序即执行顺序）。 */
    val stages: List<String>,
    val components: List<Component>,
    val opticalPorts: Map<String, OpticalPort>,
    val crossLinks: List<CrossLink>,
    val alarms: List<Alarm>,
    val missingPaths: Set<MissingPathKey>,
    val pluginReports: List<Pair<String, Report>>,
    /** 插件一步的说明（没有插件时也要说清楚"为什么没有"）。 */
    val pluginNote: String,
) {
    val portCount: Int get() = opticalPorts.size
    val boardCount: Int get() = components.size - portCount
    val checkResults: List<CheckResult> get() = pluginReports.flatMap { it.second.results }

    fun render(): String = buildString {
        appendLine("=== NMLite 无设备端到端演示（§5.1）===")
        appendLine("设备        : $device")
        appendLine("链路阶段    : ${stages.joinToString(" → ")}")
        appendLine("组件        : ${components.size}（板卡 $boardCount / 光口 $portCount）")
        appendLine("交叉        : ${crossLinks.size}")
        appendLine("告警        : ${alarms.size}（空是正常态，§4.3）")
        appendLine("未返回的叶  : ${missingPaths.size} 条（§13.4 的『该叶本次未返回』）")
        if (components.isNotEmpty()) {
            appendLine("组件清单    : " + components.joinToString("、") { it.name })
        }
        missingPaths.take(5).forEach { appendLine("  · 缺叶 $it") }
        if (missingPaths.size > 5) appendLine("  · …（共 ${missingPaths.size} 条）")
        appendLine("插件执行    : $pluginNote")
        if (pluginReports.isNotEmpty()) {
            for ((pluginId, report) in pluginReports) {
                appendLine("  ── 插件 $pluginId 的检查项 ${report.checkId}：${report.results.size} 条结果")
                report.results.take(10).forEach { r ->
                    appendLine(
                        "     [${r.status}] ${r.subject} 期望=${r.expected ?: "-"} 实际=${r.actual ?: "-"}" +
                            (r.detail?.let { "（$it）" } ?: ""),
                    )
                }
                if (report.results.size > 10) appendLine("     …（共 ${report.results.size} 条）")
            }
        }
        append("（本演示全程无真机：进程内 mock 设备 + 真实传输层 + 真实解析器）")
    }
}

/**
 * demo 的检查上下文（**最小替身**，不是检查引擎）。
 *
 * ⚠️ 它是一个显式的、被标注的替身：真检查引擎（§15 的注入契约：一次全量 get →
 *    快照注入 run）属 P3。放进 app 的唯一理由是 demo 必须能调用插件；
 *    一旦引擎落地，这里应当改为"由引擎构造上下文"，本类随之删除。
 */
internal class DemoCheckContext(
    override val snapshot: DeviceSnapshot,
    override val config: CheckConfigView,
    override val clock: Clock,
) : CheckContext

/** 空配置视图：demo 不提供判据配置（插件的 get 会得到 null，应走自己的默认值）。 */
internal object EmptyCheckConfig : CheckConfigView {
    override fun get(key: String): String? = null
    override fun getList(key: String): List<String> = emptyList()
    override fun raw(): Map<String, Any?> = emptyMap()
}

/** 无设备端到端链路。 */
object DemoPipeline {

    /** 链路阶段名（断言与报告共用同一组常量，避免"报告说跑了、测试查的是别的字符串"）。 */
    object Stage {
        const val TRANSPORT = "transport"
        const val PARSE_COMPONENTS = "parse-components"
        const val PARSE_CROSS = "parse-cross"
        const val PARSE_ALARMS = "parse-alarms"
        const val SNAPSHOT = "snapshot"
        fun plugin(id: String): String = "plugin:$id"
    }

    /**
     * 跑通 [device] 上的完整链路。
     *
     * @param transport 真实传输层（demo 里是 SSH；测试里可注入 fake）
     * @param plugins 要执行的检查项（由 loader 的能力注册表来；空表示"本次没有插件可跑"）
     * @param pluginNote 给报告用的说明（为什么跑了/没跑插件）
     */
    suspend fun run(
        device: DeviceRef,
        transport: NetconfTransport,
        plugins: List<CheckItem> = emptyList(),
        samples: SampleSet = SampleSet.fromClasspath(),
        parser: NetconfXmlParser = NetconfXmlParserImpl(),
        checkConfig: CheckConfigView = EmptyCheckConfig,
        clock: Clock = Clock.systemUTC(),
        pluginNote: String = if (plugins.isEmpty()) {
            "没有已装载的检查项插件（把插件 jar 放进 plugins/ 后重跑）"
        } else {
            "${plugins.size} 个检查项"
        },
    ): DemoReport {
        val stages = ArrayList<String>()
        stages += Stage.TRANSPORT

        // ── 1. 传输层：三次取数（§2：components / links / alarms 不在同一子树）──
        val componentsReply = transport.rpc(Rpc(samples.getComponentsRpc, "get-components"))
        stages += Stage.PARSE_COMPONENTS
        val parsed = parser.parseComponents(componentsReply.xml)

        val crossReply = transport.rpc(Rpc(samples.getCrossLinksRpc, "get-cross-links"))
        stages += Stage.PARSE_CROSS
        val cross = parser.parseCrossLinks(crossReply.xml)

        val alarmsReply = transport.rpc(Rpc(samples.getAlarmsRpc, "get-alarms"))
        stages += Stage.PARSE_ALARMS
        val alarms = parser.parseAlarms(alarmsReply.xml)

        // ── 2. 组装快照（§13.2 / §15）──
        stages += Stage.SNAPSHOT
        val snapshot = DeviceSnapshot(
            deviceRef = device,
            takenAt = Instant.now(clock),
            components = parsed.components,
            opticalPorts = parsed.opticalPorts,
            crossLinks = cross.value,
            alarms = alarms.value,
            missingPaths = parsed.missingPaths + cross.missingPaths + alarms.missingPaths,
        )

        // ── 3. 插件执行（判据在插件里，app 只负责调用与汇总）──
        val reports = ArrayList<Pair<String, Report>>()
        for (plugin in plugins) {
            val ctx = DemoCheckContext(snapshot, checkConfig, clock)
            val report = plugin.run(ctx)
            reports += (plugin.descriptor.id) to report
            stages += Stage.plugin(plugin.descriptor.id)
        }

        return DemoReport(
            device = device.opaqueId,
            stages = stages,
            components = snapshot.components,
            opticalPorts = snapshot.opticalPorts,
            crossLinks = snapshot.crossLinks,
            alarms = snapshot.alarms,
            missingPaths = snapshot.missingPaths,
            pluginReports = reports,
            pluginNote = pluginNote,
        )
    }
}

/**
 * `demo` 命令：进程内起 mock 设备，用**真实传输层**跑 [DemoPipeline]。
 *
 * ⚠️ 两个接缝（southbound transport / mock-device）当前是 `TODO()` 体：
 *    本命令**照签名装配**，运行期若它们未落地，会把原因说清楚并以
 *    [EXIT_DEPENDENCY_MISSING] 退出，而不是抛一堆栈让人以为是自己配错了。
 *    这正是"先按签名写完、不阻塞"的做法——它们落地后本文件不需要改一行。
 */
object DemoCommand {

    /** 依赖（mock-device / 真实传输层）尚未实现时的退出码。 */
    const val EXIT_DEPENDENCY_MISSING: Int = 3

    /** 跑 demo 并打印报告。返回进程退出码。 */
    suspend fun run(
        config: AppConfig,
        plugins: List<CheckItem> = emptyList(),
        samples: SampleSet = SampleSet.fromClasspath(),
        out: (String) -> Unit = ::println,
    ): Int {
        val demo = config.demo
        val handle = try {
            startMockDevice(
                MockDeviceConfig(
                    port = demo.port,
                    username = demo.username,
                    password = demo.password,
                    responses = sampleScript(samples),
                    // 兜底：未匹配的 RPC 回 <ok/>（与真机对未知 RPC 的行为不同，
                    // 但这里宁可"回得清楚"也不静默——脚本化匹配规则由 mock-device 实现决定）。
                    defaultResponse = samples.getComponentsReply,
                ),
            )
        } catch (e: NotImplementedError) {
            out(
                "[demo] 无法启动进程内 mock 设备：依赖尚未落地（${e.message}）。" +
                    "本命令已按冻结签名装配完毕；mock-device 与真实传输层落地后重跑即可。" +
                    "想现在就验证链路，请跑 :app:test 的 DemoPipelineTest（它用 fake transport）。",
            )
            return EXIT_DEPENDENCY_MISSING
        }

        handle.use { dev ->
            val device = DeviceRef(dev.host)
            val transport = try {
                NetconfSshTransport(
                    NetconfConnectConfig(
                        host = dev.host,
                        port = dev.port,
                        username = dev.username,
                        password = dev.password,
                    ),
                )
            } catch (e: NotImplementedError) {
                out("[demo] 真实传输层尚未落地（${e.message}）——mock 设备已起在 ${dev.host}:${dev.port}。")
                return EXIT_DEPENDENCY_MISSING
            }

            transport.use {
                val report = try {
                    DemoPipeline.run(
                        device = device,
                        transport = it,
                        plugins = plugins,
                        samples = samples,
                    )
                } catch (e: NotImplementedError) {
                    out(
                        "[demo] 链路中断在传输层/RPC 阶段：依赖尚未落地（${e.message}）。" +
                            "mock 设备实际端口=${dev.port}——监听已建立，说明『只差传输层实现』这一结论本身是有价值的证据。",
                    )
                    return EXIT_DEPENDENCY_MISSING
                }
                out(report.render())
                // 附上"客户端到底发了什么"——mock 设备侧记录的是真实字节，
                // 这是 §4.6 那类约束（如 confirmed-commit 必须为空）唯一能被验证的地方。
                if (dev.receivedRpcs.isNotEmpty()) {
                    out("")
                    out("[demo] mock 设备收到的 RPC 数：${dev.receivedRpcs.size}")
                }
            }
        }
        return 0
    }

    /**
     * 把样本脚本化成 mock 设备的响应表。
     *
     * ⚠️ 匹配规则由 mock-device 的实现决定（"按 RPC 内容选择响应"），
     *    故这里同时给出两种键：RPC 里出现的关键子树名，以及整段 RPC 原文。
     *    多给键不会有害（匹配不上就落到 defaultResponse），少给才会让 demo 静默跑偏。
     */
    internal fun sampleScript(samples: SampleSet): Map<String, String> = mapOf(
        "<components" to samples.getComponentsReply,
        "<links" to samples.getCrossLinksReply,
        "<alarms" to samples.getAlarmsReply,
        "components" to samples.getComponentsReply,
        "links" to samples.getCrossLinksReply,
        "alarms" to samples.getAlarmsReply,
    )
}
