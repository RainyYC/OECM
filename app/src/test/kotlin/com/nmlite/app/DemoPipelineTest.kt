package com.nmlite.app

import com.nmlite.mockdevice.MockDeviceConfig
import com.nmlite.mockdevice.startMockDevice
import com.nmlite.plugin.CheckConfigView
import com.nmlite.plugin.CheckContext
import com.nmlite.plugin.CheckItem
import com.nmlite.plugin.CoreContext
import com.nmlite.plugin.PluginDescriptor
import com.nmlite.plugin.Reply
import com.nmlite.plugin.Report
import com.nmlite.plugin.Rpc
import com.nmlite.southbound.model.CheckResult
import com.nmlite.southbound.model.CheckStatus
import com.nmlite.southbound.model.DeviceRef
import com.nmlite.southbound.parse.NetconfXmlParserImpl
import com.nmlite.southbound.transport.NetconfTransport
import com.nmlite.southbound.transport.netconf.NetconfConnectConfig
import com.nmlite.southbound.transport.netconf.NetconfSshTransport
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Duration

/**
 * `demo` 的端到端链路：传输层 → 解析器 → DeviceSnapshot → 插件执行 → 报告（§5.1）。
 *
 * ============================================================================
 * ⚠️ 本文件分两层，**不要合并**——它们的证据强度不同：
 *
 *  1) [DemoPipelineTest]：用**脚本化 fake transport** 跑同一条链路。
 *     它与真实传输层的差别只在"字节从哪来"，链路本身（三次取数、解析、组装快照、
 *     调插件、汇总报告）完全相同。故它在今天就能给出**可复现**的证据，
 *     不依赖 mock-device / SSH 传输是否落地。
 *
 *  2) [DemoMockDeviceTest]：mock 设备 + 真实 [NetconfSshTransport]。
 *     这两个接缝当前是 `TODO()` 体，它用 `assumeTrue` 跳过（不是红），
 *     落地后自动开始真正执行——**避免"长期红"让真问题被淹没**。
 *
 * ⚠️ 样本 XML 本身也要被断言：一份"看起来像"的样本如果解析器不认，
 *    demo 会以"组件 0"安静地跑完，那种失败比崩溃更难发现（见 [SamplesTest]）。
 * ============================================================================
 */
class DemoPipelineTest {

    private val device = DeviceRef("oxc-demo")

    @Test
    @DisplayName("★ 链路走通：三次取数 → 解析 → 快照 → 报告，阶段顺序与数据都对得上")
    fun `链路段落与数据`() = runBlocking {
        val samples = SampleSet.fromClasspath()
        val transport = ScriptedTransport(
            mapOf(
                "get-components" to samples.getComponentsReply,
                "get-cross-links" to samples.getCrossLinksReply,
                "get-alarms" to samples.getAlarmsReply,
            ),
        )

        val report = DemoPipeline.run(device, transport, samples = samples)

        // ★ 阶段顺序：证明链路真的按"传输→解析→快照"走过，而不是只打印了一个数字
        assertEquals(
            listOf(
                DemoPipeline.Stage.TRANSPORT,
                DemoPipeline.Stage.PARSE_COMPONENTS,
                DemoPipeline.Stage.PARSE_CROSS,
                DemoPipeline.Stage.PARSE_ALARMS,
                DemoPipeline.Stage.SNAPSHOT,
            ),
            report.stages,
        )
        // ★ 三次取数：§2 表头只写了 components 那一次，实际巡检需要 3 次（审计 C-19）
        assertEquals(
            listOf("get-components", "get-cross-links", "get-alarms"),
            transport.sent.map { it.label },
        )

        // ★ 解析结果：样本里刻意放了 3 个组件（板卡 + 业务口 + 纯接收口）
        assertEquals(3, report.components.size)
        assertEquals(1, report.boardCount, "OCS-1-1 是板卡（无 optical-port）")
        assertEquals(2, report.portCount, "两个带 optical-port 的端口")
        assertEquals(1, report.crossLinks.size, "样本里有一条 TWO_WAY 交叉")
        assertEquals(0, report.alarms.size, "样本按 §4.3 的真机形态：当前告警为空")
        assertTrue(
            report.missingPaths.isNotEmpty(),
            "PORT-1-1-SR1 没有 output-power ⇒ 必须产生 missingPaths（§13.4：该叶本次未返回）",
        )
        assertEquals(0, report.checkResults.size, "没有插件时不应凭空产生检查结果")

        // 报告是可读的、且把"没跑插件"的原因说清楚
        val text = report.render()
        assertTrue(text.contains("oxc-demo"), text)
        assertTrue(text.contains("组件") && text.contains("交叉"), text)
        assertTrue(text.contains("没有已装载的检查项插件"), text)
        assertTrue(text.contains("全程无真机"), text)
        println(text)
    }

    @Test
    @DisplayName("★ 插件执行段：检查项拿到的是**完整快照**，结果进报告（app 不掺判据）")
    fun `插件执行`() = runBlocking {
        val samples = SampleSet.fromClasspath()
        val transport = ScriptedTransport(
            mapOf(
                "get-components" to samples.getComponentsReply,
                "get-cross-links" to samples.getCrossLinksReply,
                "get-alarms" to samples.getAlarmsReply,
            ),
        )
        var seenComponents = -1
        var seenPorts = -1
        val plugin = FakeCheckItem(
            id = "demo.checkitem",
            onRun = { ctx ->
                seenComponents = ctx.snapshot.components.size
                seenPorts = ctx.snapshot.opticalPorts.size
            },
        )

        val report = DemoPipeline.run(device, transport, plugins = listOf(plugin), samples = samples)

        assertEquals(3, seenComponents, "插件必须拿到解析后的组件（而不是空快照）")
        assertEquals(2, seenPorts)
        assertEquals(emptyList<String>(), plugin.lifecycleCalls, "app 只调 run：插件生命周期归 loader 管（旁路它就是绕过能力注册与依赖检查）")
        assertEquals(1, report.pluginReports.size)
        assertEquals("demo.checkitem", report.pluginReports.single().first)
        assertEquals(1, report.checkResults.size)
        assertEquals(CheckStatus.PASS, report.checkResults.single().status)
        assertTrue(report.stages.contains(DemoPipeline.Stage.plugin("demo.checkitem")))
        assertTrue(report.render().contains("插件 demo.checkitem"), report.render())
    }

    @Test
    @DisplayName("传输层失败向上抛（不吞）：链路失败必须看得见，不能报成『组件 0』")
    fun `传输层失败必须暴露`() = runBlocking {
        val samples = SampleSet.fromClasspath()
        val transport = ScriptedTransport(mapOf("get-components" to "<rpc-reply><data/></rpc-reply>"))
        val e = runCatching { DemoPipeline.run(device, transport, samples = samples) }.exceptionOrNull()
        assertTrue(e != null, "缺 components 根时解析器应当抛（§13.2：静默空表会被误读成『设备无端口』）")
        assertTrue(e!!.message!!.contains("components"), "错误消息要指出缺的是什么：${e.message}")
    }

    @Test
    @DisplayName("配置视图是显式的空替身（demo 不提供判据配置，插件走自己的默认值）")
    fun `空配置视图`() {
        val view: CheckConfigView = EmptyCheckConfig
        assertEquals(null, view.get("any.key"))
        assertEquals(emptyList<String>(), view.getList("any.key"))
        assertEquals(emptyMap<String, Any?>(), view.raw())
    }
}

/** mock 设备 + 真实传输层（依赖落地后自动开始执行）。 */
class DemoMockDeviceTest {

    @Test
    @DisplayName("demo 全链路：进程内 mock 设备 + 真实 NetconfSshTransport（依赖未落地则跳过）")
    fun `mock 设备端到端`() = runBlocking {
        val samples = SampleSet.fromClasspath()
        val handle = try {
            startMockDevice(
                MockDeviceConfig(
                    port = 0,
                    responses = DemoCommand.sampleScript(samples),
                    defaultResponse = samples.getComponentsReply,
                ),
            )
        } catch (e: NotImplementedError) {
            assumeTrue(false, "mock-device 尚未落地（TODO 体）：${e.message}")
            return@runBlocking
        }

        handle.use { dev ->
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
                assumeTrue(false, "真实传输层尚未落地（TODO 体）：${e.message}")
                return@runBlocking
            }

            transport.use { t ->
                val report = DemoPipeline.run(DeviceRef(dev.host), t, samples = samples)
                assertEquals(3, report.components.size, "mock 设备应当返回样本里的 3 个组件\n${report.render()}")
                assertEquals(1, report.crossLinks.size)
                assertTrue(dev.receivedRpcs.isNotEmpty(), "客户端确实发出了 RPC（真实字节，可核对形态）")
            }
        }
    }

    @Test
    @DisplayName("demo 命令在依赖未落地时给出可读原因与专用退出码（不是抛栈）")
    fun `依赖缺失时的退出码`() = runBlocking {
        val implemented = runCatching { startMockDevice(MockDeviceConfig()).also { it.close() } }.isSuccess
        val lines = ArrayList<String>()
        val code = DemoCommand.run(
            AppConfigLoader.load(propertiesText = ""),
            out = { lines += it },
        )
        if (implemented) {
            assertEquals(0, code, "依赖已落地时 demo 应当成功：$lines")
        } else {
            assertEquals(DemoCommand.EXIT_DEPENDENCY_MISSING, code)
            assertTrue(lines.any { it.contains("尚未落地") || it.contains("依赖") }, lines.toString())
        }
    }
}

// ==========================================================================
// 替身
// ==========================================================================

/** 脚本化传输层：按 RPC 的 label 返回预设 XML，并记录"发了什么"。 */
private class ScriptedTransport(private val replies: Map<String, String>) : NetconfTransport {

    val sent = ArrayList<Rpc>()

    override val protocol: String = "scripted"

    override suspend fun rpc(request: Rpc): Reply {
        sent += request
        val xml = replies[request.label]
            ?: error("本替身没有为 label=${request.label} 准备回复（测试脚本错误，不是被测代码的问题）")
        return Reply(xml)
    }

    override fun close() = Unit
}

/**
 * 假检查项插件。
 *
 * ⚠️ 它**不**做任何判据：只是记录"拿到的快照长什么样"并把一条结果返回。
 *    demo 的价值正是"app 只负责把快照交给插件"，这个替身把这一点变成可断言的事实。
 */
private class FakeCheckItem(
    id: String,
    private val onRun: (CheckContext) -> Unit = {},
) : CheckItem {

    override val descriptor: PluginDescriptor =
        PluginDescriptor(id = id, spiVersion = "1.0.0")

    override val id: String get() = descriptor.id

    override val interval: Duration = Duration.ofMinutes(5)

    /**
     * 记录生命周期回调被调用的次数。
     *
     * ⚠️ 断言它**为空**：插件生命周期（onLoad/onStart/onStop/onUnload）归 plugin-loader 管，
     *    demo 只调 `run`。若 app 自己调了 onStart，就等于绕过了能力注册与依赖检查——
     *    那正是"插件框架的核心能力"被旁路的形态。
     */
    val lifecycleCalls = ArrayList<String>()

    override fun onLoad(ctx: CoreContext) {
        lifecycleCalls += "onLoad"
    }

    override fun onStart() {
        lifecycleCalls += "onStart"
    }

    override fun onStop() {
        lifecycleCalls += "onStop"
    }

    override fun onUnload() {
        lifecycleCalls += "onUnload"
    }

    override suspend fun run(ctx: CheckContext): Report {
        onRun(ctx)
        return Report(
            checkId = descriptor.id,
            results = listOf(
                CheckResult(
                    checkId = descriptor.id,
                    subject = ctx.snapshot.deviceRef.opaqueId,
                    status = CheckStatus.PASS,
                    expected = "演示用（无判据）",
                    actual = "components=${ctx.snapshot.components.size}",
                ),
            ),
        )
    }
}
