/*
 * OECM — app
 * `demo`：无设备端到端（§5.1 的收官证明）+ 插件热插拔证据（P2）
 *
 * ============================================================================
 * 【本命令有两段，各自独立可跑——不要把它们混成一段】
 *
 *  §1 插件热插拔证据：装载 → 能力注册 → 启动 → 落审计。
 *     这是 **P2 的演示目标**（§6.1/§6.3 的热插拔链路成立）。它不需要设备，
 *     也不需要检查引擎，今天就能给出可复现证据。
 *
 *  §2 设备无关链路：传输层 → 解析器 → DeviceSnapshot → 可读报告。
 *     这是 §5.1「无设备开发路径」的收官。它需要 mock-device 与真实传输层，
 *     两者当前是 `TODO()` 接缝 ⇒ 单独一段，落地后自动跑起来。
 *
 * ⚠️⚠️ 【为什么本文件**不**调用 CheckItem.run()】
 *    "跑出检查结果"需要**检查引擎**（§11 阶段计划：P3 纳管 + 检查引擎），
 *    引擎负责按 §15 的注入契约构造 CheckContext、注入一次全量 get 的快照与判据配置。
 *    那不属于 P2，也不属于 app（app 只装配与启动）。
 *    更实际的约束：CheckItem 的判据配置来自 plugin-api 的 `CheckConfigView`
 *    （`raw(): Map<String, Any?>`），而它目前**只有接口定义**、没有任何提供方
 *    （归属与接线方式已列入 DOC-EXCHANGE R11 待裁决）。
 *    故本进程**不**自造一个 CheckContext 去凑"能跑出结果"的样子：
 *    那样做会用 app 里的替身掩盖"引擎尚不存在"这一事实，且必然返工。
 *    若将来有人觉得"得有个东西把快照喂给插件"——那正是引擎该做的事，
 *    请报 lead（见本仓 DOC-EXCHANGE R11）。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.audit.AuditLog
import com.oecm.mockdevice.MockDeviceConfig
import com.oecm.mockdevice.MockDeviceHandle
import com.oecm.mockdevice.startMockDevice
import com.oecm.plugin.PluginState
import com.oecm.plugin.PluginStatus
import com.oecm.plugin.Rpc
import com.oecm.plugin.loader.CapabilityRegistration
import com.oecm.plugin.loader.PluginLoader
import com.oecm.southbound.model.Alarm
import com.oecm.southbound.model.Component
import com.oecm.southbound.model.CrossLink
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.DeviceSnapshot
import com.oecm.southbound.model.MissingPathKey
import com.oecm.southbound.model.OpticalPort
import com.oecm.southbound.parse.NetconfXmlParser
import com.oecm.southbound.parse.NetconfXmlParserImpl
import com.oecm.southbound.transport.NetconfTransport
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import com.oecm.southbound.transport.netconf.NetconfConnectConfig
import com.oecm.southbound.transport.netconf.NetconfSshTransport
import java.nio.file.Path
import java.time.Clock
import java.time.Instant

/**
 * demo / `check run --mock` 用的样本集：请求与回复成对，来自 classpath
 * （**`mock-device` 的 `scenarios/sample/`**，经由 app 对 mock-device 的依赖出现在运行时类路径上）。
 *
 * ⚠️ 为什么样本搬到了 mock-device 侧：它现在是**独立程序**（`mock-device --scenario …`），
 *    而独立程序不该依赖 app 的资源。数据只能有一份——否则"进程内的假设备"与"独立跑的
 *    假设备"迟早分叉，而用户在外网调 UI 时用的正是后者。
 *    本类因此只是"按 classpath 路径读同一批文件"的适配器（路径换了，形态没变）。
 *
 * ⚠️ 为什么是**四**对而不是三对：§1.4 的 `running` 顶层有 4 根，缺 `topologies` 会让
 *    "已布纤未开通"（现场：`links`=0 而 `topologies`=126）与"空闲口"无法区分 ——
 *    检查项 3 因此全量误报。少的这对曾让 mock 路径把 topologies 那次 RPC 落到
 *    mock 的默认回复（`<ok/>`），于是**引擎按"设备没有拓扑登记"处理**：
 *    真机路径不受影响（它直接读设备），但 mock 上端到端验不了新判据。
 */
class SampleSet(
    val getComponentsRpc: String,
    val getComponentsReply: String,
    val getCrossLinksRpc: String,
    val getCrossLinksReply: String,
    val getTopologiesRpc: String,
    val getTopologiesReply: String,
    val getAlarmsRpc: String,
    val getAlarmsReply: String,
) {
    companion object {
        /** 样本目录 = `sample` 场景的数据目录（与 `MockScenarios.of("sample")` 读的是同一批文件）。 */
        const val DEFAULT_DIR: String = "/scenarios/sample"

        /** 从 classpath 读取；缺任何一个都直接抛（示例数据缺失是部署错误，不是可降级项）。 */
        fun fromClasspath(dir: String = DEFAULT_DIR): SampleSet {
            fun read(name: String): String =
                SampleSet::class.java
                    .getResourceAsStream("$dir/$name")
                    ?.bufferedReader(Charsets.UTF_8)
                    ?.use { it.readText() }
                    ?: error(
                        "找不到 demo 样本：$dir/$name（应由 mock-device 的 " +
                            "resources/scenarios/sample/ 提供；生产分发包不含 mock-device，" +
                            "故生产包里 demo 不可用）",
                    )
            return SampleSet(
                getComponentsRpc = read("rpc-get-components.xml"),
                getComponentsReply = read("reply-get-components.xml"),
                getCrossLinksRpc = read("rpc-get-cross-links.xml"),
                getCrossLinksReply = read("reply-get-cross-links.xml"),
                getTopologiesRpc = read("rpc-get-topologies.xml"),
                getTopologiesReply = read("reply-get-topologies.xml"),
                getAlarmsRpc = read("rpc-get-alarms.xml"),
                getAlarmsReply = read("reply-get-alarms.xml"),
            )
        }
    }
}

/**
 * 设备无关链路的报告（可打印、可断言）。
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
) {
    val portCount: Int get() = opticalPorts.size
    val boardCount: Int get() = components.size - portCount

    fun render(): String =
        buildString {
            appendLine("=== §2 设备无关链路（§5.1）：传输层 → 解析器 → 快照 → 报告 ===")
            appendLine("设备        : $device")
            appendLine("链路阶段    : ${stages.joinToString(" → ")}")
            appendLine("组件        : ${components.size}（板卡 $boardCount / 光口 $portCount）")
            appendLine("交叉        : ${crossLinks.size}")
            appendLine("告警        : ${alarms.size}（空是正常态，§4.3）")
            appendLine("未返回的叶  : ${missingPaths.size} 条（§13.4 的『该叶本次未返回』）")
            if (components.isNotEmpty()) appendLine("组件清单    : " + components.joinToString("、") { it.name })
            missingPaths.take(5).forEach { appendLine("  · 缺叶 $it") }
            if (missingPaths.size > 5) appendLine("  · …（共 ${missingPaths.size} 条）")
            appendLine("说明        : 本段不执行检查项——「跑出检查结果」需要检查引擎（P3），")
            appendLine("              引擎负责按 §15 构造 CheckContext 并注入快照与判据配置。")
            append("（全程无真机：进程内 mock 设备 + 真实传输层 + 真实解析器）")
        }
}

/**
 * 插件热插拔证据（P2 的演示目标）：装载 → 能力注册 → 启动 → 落审计。
 *
 * ⚠️ 为什么把"证据"做成一个类型而不是几行 println：
 *    它是本阶段唯一能证明 §6.3 热插拔链路成立的**可断言**产物
 *    （测试断言同一份数据，人看的是它的渲染）。
 */
data class PluginEvidence(
    val pluginsDir: Path,
    val installedJar: String?,
    val statuses: List<PluginStatus>,
    val capabilities: List<CapabilityRegistration>,
    val auditActions: List<String>,
    val managedResources: Int,
) {
    val startedIds: List<String>
        get() = statuses.filter { it.state == PluginState.STARTED }.map { it.id }

    fun render(): String =
        buildString {
            appendLine("=== §1 插件热插拔证据（P2）：装载 → 能力注册 → 启动 → 落审计 ===")
            installedJar?.let { appendLine("本次装载的jar: $it") }
            appendLine("插件目录    : $pluginsDir")
            if (statuses.isEmpty()) {
                appendLine("插件状态    : （无已发现插件）")
                appendLine("              把插件 jar 放进上面的目录，或用 oecm.demo.pluginJar 指定一个路径")
            } else {
                statuses.forEach { s ->
                    appendLine("插件状态    : ${s.state}  ${s.id}  原因=${s.reason ?: "-"}")
                }
            }
            if (capabilities.isEmpty()) {
                appendLine("能力注册表  : （空：没有插件成功注册能力）")
            } else {
                capabilities.forEach { c ->
                    appendLine("能力注册表  : ${c.capability}  ← ${c.pluginId}")
                }
            }
            appendLine("审计动作    : ${auditActions.joinToString(", ").ifEmpty { "（无）" }}")
            appendLine("受管资源    : $managedResources 项（装载期不应持有；卸载后必须归零，§6.3）")
            if (statuses.any { it.state == PluginState.BLOCKED || it.state == PluginState.DISABLED }) {
                appendLine(
                    "⚠️ 有插件未启动：BLOCKED = 等依赖（可自愈），DISABLED = 需人工修（spiVersion/jar）。" +
                        "两者都必须带原因——只打状态名等于让人去翻日志。",
                )
            }
        }

    companion object {
        /** 从**活着的**加载器与审计出口收集（不重跑装配，看到的即进程真实状态）。 */
        fun collect(
            loader: PluginLoader,
            audit: AuditLog,
            installedJar: String? = null,
        ): PluginEvidence =
            PluginEvidence(
                pluginsDir = loader.pluginsDir,
                installedJar = installedJar,
                statuses = loader.statuses(),
                capabilities = loader.registry.snapshot().sortedBy { it.capability.name },
                auditActions =
                    audit
                        .snapshot()
                        .map { it.action }
                        .distinct()
                        .sorted(),
                managedResources = loader.totalManagedResources(),
            )
    }
}

/** 无设备端到端链路（§5.1）。 */
object DemoPipeline {
    /** 链路阶段名（断言与报告共用同一组常量，避免"报告说跑了、测试查的是别的字符串"）。 */
    object Stage {
        const val TRANSPORT = "transport"
        const val PARSE_COMPONENTS = "parse-components"
        const val PARSE_CROSS = "parse-cross"
        const val PARSE_ALARMS = "parse-alarms"
        const val SNAPSHOT = "snapshot"
    }

    /**
     * 跑通 [device] 上的完整链路。
     *
     * @param transport 真实传输层（demo 里是 SSH；测试里可注入 fake）
     */
    suspend fun run(
        device: DeviceRef,
        transport: NetconfTransport,
        samples: SampleSet = SampleSet.fromClasspath(),
        parser: NetconfXmlParser = NetconfXmlParserImpl(),
        clock: Clock = Clock.systemUTC(),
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
        val snapshot =
            DeviceSnapshot(
                deviceRef = device,
                takenAt = Instant.now(clock),
                components = parsed.components,
                opticalPorts = parsed.opticalPorts,
                crossLinks = cross.value,
                alarms = alarms.value,
                missingPaths = parsed.missingPaths + cross.missingPaths + alarms.missingPaths,
            )

        return DemoReport(
            device = device.opaqueId,
            stages = stages,
            components = snapshot.components,
            opticalPorts = snapshot.opticalPorts,
            crossLinks = snapshot.crossLinks,
            alarms = snapshot.alarms,
            missingPaths = snapshot.missingPaths,
        )
    }
}

/**
 * `demo` 命令。
 *
 * ⚠️ 两段的依赖不同，输出分开打印、结论分开说：
 *    §1 插件证据：不需要设备、不需要引擎。
 *    §2 链路：需要 mock-device + 真实传输层。
 *    退出码反映的是 §2（见 [EXIT_DEPENDENCY_MISSING]）；§1 的证据照常打印。
 *
 * ⚠️ [EXIT_DEPENDENCY_MISSING] 现在是什么状态：
 *    mock-device 与 `NetconfSshTransport` 都已落地，故**正常环境下这条分支不可达**。
 *    它保留为**诊断兜底**（将来新增的接缝若还是 `TODO()` 体，进程应当说清"卡在哪一段"
 *    而不是抛栈），并且为了不让它变成"死代码断言"，两个依赖都做成了可注入参数
 *    （[deviceFactory]/[transportFactory]）—— 测试可以显式注入一个抛
 *    `NotImplementedError` 的替身来驱动它。
 */
object DemoCommand {
    /** 依赖（mock-device / 真实传输层）尚未实现时的退出码。 */
    const val EXIT_DEPENDENCY_MISSING: Int = 3

    suspend fun run(
        config: AppConfig,
        runtime: AppRuntime,
        samples: SampleSet = SampleSet.fromClasspath(),
        out: (String) -> Unit = ::println,
        /** 启动 mock 设备的入口（注入点：测试用它驱动"依赖未落地"的分支）。 */
        deviceFactory: (MockDeviceConfig) -> MockDeviceHandle = ::startMockDevice,
        /** 建真实传输层的入口（同上）。 */
        transportFactory: (NetconfConnectConfig) -> NetconfTransport = ::NetconfSshTransport,
    ): Int {
        // ── §1 插件热插拔证据（P2 目标；不需要设备）──
        var installedJar: String? = null
        config.demo.pluginJar?.let { raw ->
            val jar = Path.of(raw)
            val outcome = runtime.loader.install(jar)
            installedJar = jar.toAbsolutePath().toString()
            out("插件装载请求：$outcome")
            // ⚠️ install() 只做"登记为 DISCOVERED"（不加载类、不调 onLoad/onStart）；
            //    "加载 → 依赖校验 → 启动"由 reconcile() 推动（与目录监听走的是同一条路径）。
            if (outcome.succeeded) {
                out("依赖调和后新启动：" + runtime.loader.reconcile())
            } else {
                // ⚠️ 最常见的原因不是"插件坏了"，而是**同一个插件 id 被两个 jar 提供**
                //    （plugins/ 里已经有一个，pluginJar 又指了一个不同路径的副本）。
                //    加载器的保护是对的（拒绝后者、在册的继续服务），但若不说清楚，
                //    那一行 "Rejected ... DISABLED" 会被误读成"插件起不来了"。
                out(
                    "（若原因是 id 冲突：同一个插件 id 同时由 plugins/ 里的 jar 与 oecm.demo.pluginJar 提供；" +
                        "在册的那个继续服务，上面『插件状态』即真实状态。）",
                )
            }
        }
        out(PluginEvidence.collect(runtime.loader, runtime.audit, installedJar).render())
        out("")

        // ── §2 设备无关链路（§5.1）──
        val demo = config.demo
        val handle =
            try {
                deviceFactory(
                    MockDeviceConfig(
                        port = demo.port,
                        username = demo.username,
                        password = demo.password,
                        responses = sampleScript(samples),
                        defaultResponse = samples.getComponentsReply,
                    ),
                )
            } catch (e: NotImplementedError) {
                out(
                    "[demo] §2 未跑：进程内 mock 设备依赖尚未落地（${e.message}）。" +
                        "本命令已按冻结签名装配完毕；mock-device 与真实传输层落地后重跑即可。" +
                        "§1 的插件证据不依赖它们（上面已给出）。" +
                        "想现在就验证链路，请跑 :app:test 的 DemoPipelineTest（它用 fake transport）。",
                )
                return EXIT_DEPENDENCY_MISSING
            }

        handle.use { dev ->
            val device = DeviceRef(dev.host)
            val transport =
                try {
                    transportFactory(
                        NetconfConnectConfig(
                            host = dev.host,
                            port = dev.port,
                            username = dev.username,
                            password = dev.password,
                            // ⚠️ **仅演示路径**：mock 设备用的是临时主机密钥，known_hosts 里必然没有它，
                            //    故这里必须显式选择"不校验对端身份"。名字里的 Insecure 是刻意的——
                            //    它绝不能被设为 app 的默认（真机路径未配置信任锚时**拒绝连接**，
                            //    见 CredentialSessionFactory）。启用该策略时传输层会自己打 WARN。
                            hostKeyPolicy = HostKeyPolicy.InsecureAcceptAnyHostKey,
                        ),
                    )
                } catch (e: NotImplementedError) {
                    out("[demo] §2 未跑：真实传输层尚未落地（${e.message}）——mock 设备已起在 ${dev.host}:${dev.port}。")
                    return EXIT_DEPENDENCY_MISSING
                }

            transport.use {
                val report =
                    try {
                        DemoPipeline.run(device = device, transport = it, samples = samples)
                    } catch (e: NotImplementedError) {
                        out(
                            "[demo] §2 中断在传输层/RPC 阶段：依赖尚未落地（${e.message}）。" +
                                "mock 设备实际端口=${dev.port}——监听已建立，说明『只差传输层实现』本身是有价值的证据。",
                        )
                        return EXIT_DEPENDENCY_MISSING
                    }
                out(report.render())
                // ⚠️ 诚实标注（与 §2 的"本段不执行检查项"同一个风格）：
                //    演示路径**没有**校验对端身份，这是 mock 场景的必需让步，
                //    但它不能被读者误当成"链路已验证过身份"。
                out(
                    "⚠️ 本段演示未校验对端身份（HostKeyPolicy.InsecureAcceptAnyHostKey，仅 mock 用）：" +
                        "真机路径必须配信任锚（${ConfigKeys.HOSTKEY_KNOWN_HOSTS} / " +
                        "${ConfigKeys.HOSTKEY_FINGERPRINTS} / ${ConfigKeys.HOSTKEY_TOFU}），" +
                        "否则 §9.2 的最小权限账号与 §9.7 的白名单都拦不住中间人。",
                )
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
    internal fun sampleScript(samples: SampleSet): Map<String, String> =
        mapOf(
            "<components" to samples.getComponentsReply,
            "<links" to samples.getCrossLinksReply,
            "<topologies" to samples.getTopologiesReply,
            "<alarms" to samples.getAlarmsReply,
            "components" to samples.getComponentsReply,
            "links" to samples.getCrossLinksReply,
            "topologies" to samples.getTopologiesReply,
            "alarms" to samples.getAlarmsReply,
        )
}
