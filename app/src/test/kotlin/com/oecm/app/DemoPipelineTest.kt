package com.oecm.app

import com.oecm.mockdevice.MockDeviceConfig
import com.oecm.mockdevice.startMockDevice
import com.oecm.plugin.Reply
import com.oecm.plugin.Rpc
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.transport.NetconfTransport
import com.oecm.southbound.transport.netconf.NetconfConnectConfig
import com.oecm.southbound.transport.netconf.NetconfSshTransport
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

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
    @DisplayName("★ 样本集有**四**对（含 topologies）：缺一对会让 mock 把那次 RPC 落到默认回复")
    fun `sample set covers four data sources`() {
        val samples = SampleSet.fromClasspath()

        // ① 四对请求/回复都非空（缺失即 error，不是降级——见 SampleSet.fromClasspath）
        listOf(
            "components" to (samples.getComponentsRpc to samples.getComponentsReply),
            "cross-links" to (samples.getCrossLinksRpc to samples.getCrossLinksReply),
            "topologies" to (samples.getTopologiesRpc to samples.getTopologiesReply),
            "alarms" to (samples.getAlarmsRpc to samples.getAlarmsReply),
        ).forEach { (name, pair) ->
            assertTrue(pair.first.isNotBlank(), "$name 的请求样本应非空")
            assertTrue(pair.second.isNotBlank(), "$name 的回复样本应非空")
        }
        // ② 请求确实打的是各自的数据根（不是复制粘贴的同一份）
        assertTrue(samples.getTopologiesRpc.contains("oxc-topology"), samples.getTopologiesRpc)
        assertTrue(samples.getTopologiesReply.contains("<topologies"), samples.getTopologiesReply)
        assertTrue(samples.getTopologiesReply.contains("<oxc-port>"), samples.getTopologiesReply)

        // ③ mock 脚本必须**同时**给出 topologies 的两种键（子树名与原文）：
        //    少给 = 那次 RPC 落到 defaultResponse（`<ok/>`）⇒ 引擎按"设备没有拓扑登记"处理，
        //    而 mock 上就会静默少一个数据源（这正是本次要补的缺口）。
        val script = DemoCommand.sampleScript(samples)
        assertTrue(script["<topologies"] == samples.getTopologiesReply, "应给出 `<topologies` 键")
        assertTrue(script["topologies"] == samples.getTopologiesReply, "应给出 `topologies` 键")
        // ④ 四个数据源各自都要有键（不然又会静默少一个）
        listOf("components", "links", "topologies", "alarms").forEach { root ->
            assertTrue(script.containsKey(root) && script.containsKey("<$root"), "脚本缺 $root 的键：${script.keys}")
        }
        // ⑤ 顺序无关但**语义不能串**：topologies 的键不得指向别的根
        assertTrue(script["topologies"]!!.contains("oxc-topology"), "topologies 键指向了别的数据源")
    }

    @Test
    @DisplayName("★ 链路走通：三次取数 → 解析 → 快照 → 报告，阶段顺序与数据都对得上")
    fun `链路段落与数据`() =
        runBlocking {
            val samples = SampleSet.fromClasspath()
            val transport =
                ScriptedTransport(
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

            // ★ 解析结果：样本按 §1.2/§4.1/§4.2/§4.4 铺开成"一台板卡齐全、口型各异"的设备
            //    （22 = 12 块无 optical-port 的组件 + 10 个带 optical-port 的口）。
            //    ⚠️ 断言具体数字是刻意的：样本是**测试资产**，它的形状变了就该有人看一眼
            //       （样本太小曾导致检查项 1/2 只能产出一片 DATA_MISSING，而报告看起来是"跑完了"）。
            assertEquals(22, report.components.size)
            assertEquals(12, report.boardCount, "12 块板卡/其它组件（无 optical-port，含未登记的 FAN-1-98）")
            assertEquals(10, report.portCount, "10 个带 optical-port 的口（业务口×5 + SR1 + ST1..ST4）")
            assertEquals(
                2,
                report.crossLinks.size,
                "样本里有两条 link：255↔256（正常在用）+ SR1→255（★ 刻意造的矛盾形态：无布纤登记却有交叉）",
            )
            assertEquals(0, report.alarms.size, "样本按 §4.3 的真机形态：当前告警为空")
            assertTrue(
                report.missingPaths.isNotEmpty(),
                "PORT-1-1-SR1 没有 output-power ⇒ 必须产生 missingPaths（§13.4：该叶本次未返回）",
            )
            // 报告是可读的，且**明确说明**为什么不跑检查项（引擎属 P3）
            val text = report.render()
            assertTrue(text.contains("oxc-demo"), text)
            assertTrue(text.contains("组件") && text.contains("交叉"), text)
            assertTrue(text.contains("不执行检查项") && text.contains("检查引擎"), text)
            assertTrue(text.contains("全程无真机"), text)
            println(text)
        }

    @Test
    @DisplayName("传输层失败向上抛（不吞）：链路失败必须看得见，不能报成『组件 0』")
    fun `传输层失败必须暴露`() =
        runBlocking {
            val samples = SampleSet.fromClasspath()
            val transport = ScriptedTransport(mapOf("get-components" to "<rpc-reply><data/></rpc-reply>"))
            val e = runCatching { DemoPipeline.run(device, transport, samples = samples) }.exceptionOrNull()
            assertTrue(e != null, "缺 components 根时解析器应当抛（§13.2：静默空表会被误读成『设备无端口』）")
            assertTrue(e!!.message!!.contains("components"), "错误消息要指出缺的是什么：${e.message}")
        }
}

/** mock 设备 + 真实传输层（依赖落地后自动开始执行）。 */
class DemoMockDeviceTest {
    @Test
    @DisplayName("demo 全链路：进程内 mock 设备 + 真实 NetconfSshTransport（依赖未落地则跳过）")
    fun `mock 设备端到端`() =
        runBlocking {
            val samples = SampleSet.fromClasspath()
            val handle =
                try {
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
                val transport =
                    try {
                        NetconfSshTransport(
                            NetconfConnectConfig(
                                host = dev.host,
                                port = dev.port,
                                username = dev.username,
                                password = dev.password,
                                // mock 设备用临时主机密钥 ⇒ 演示路径显式选择不校验（真机路径不这么做）。
                                hostKeyPolicy =
                                    com.oecm.southbound.transport.netconf.HostKeyPolicy.InsecureAcceptAnyHostKey,
                            ),
                        )
                    } catch (e: NotImplementedError) {
                        assumeTrue(false, "真实传输层尚未落地（TODO 体）：${e.message}")
                        return@runBlocking
                    }

                transport.use { t ->
                    val report = DemoPipeline.run(DeviceRef(dev.host), t, samples = samples)
                    assertEquals(22, report.components.size, "mock 设备应当返回样本里的 22 个组件\n${report.render()}")
                    assertEquals(2, report.crossLinks.size)
                    assertTrue(dev.receivedRpcs.isNotEmpty(), "客户端确实发出了 RPC（真实字节，可核对形态）")
                }
            }
        }

    @Test
    @DisplayName("依赖缺失的兜底分支（注入抛 NotImplementedError 的替身）⇒ 退出 3 且说明卡在哪一段")
    fun `依赖缺失时的兜底分支`() =
        runBlocking {
            val lines = ArrayList<String>()
            val tmp =
                java.nio.file.Files
                    .createTempDirectory("oecm-demo-exit")
            val config =
                AppConfigLoader.load(
                    propertiesText =
                        "oecm.plugins.dir=${tmp.asPropsValue()}\n" +
                            // ⚠️ t76：装配真的会打开凭据库/设备表/令牌文件 ⇒ 显式指向临时目录
                            "oecm.credentials.file=${tmp.resolve("oecm-credentials.tsv").asPropsValue()}\n" +
                            "oecm.devices.dir=${tmp.resolve("oecm-devices").asPropsValue()}\n" +
                            "oecm.web.authFile=${tmp.resolve("api-auth.tsv").asPropsValue()}",
                )
            val runtime = AppRuntime.assemble(config, AssemblyOverrides(startWatcher = false, discoverPlugins = false))
            try {
                // ★ mock 设备起不来：说清"§2 未跑"，并指出 §1 证据不受影响
                val codeDevice =
                    DemoCommand.run(
                        config,
                        runtime,
                        out = { lines += it },
                        deviceFactory = { throw NotImplementedError("模拟：mock-device 仍是 TODO 体") },
                    )
                assertEquals(DemoCommand.EXIT_DEPENDENCY_MISSING, codeDevice)
                assertTrue(lines.any { it.contains("§1 插件热插拔证据") }, "§1 证据不依赖设备，必须照常打印：$lines")
                assertTrue(lines.any { it.contains("§2 未跑") && it.contains("mock 设备依赖尚未落地") }, lines.toString())

                // ★ mock 起来了但传输层没落地：单独一段诊断（不是抛栈）
                lines.clear()
                val codeTransport =
                    DemoCommand.run(
                        config,
                        runtime,
                        out = { lines += it },
                        deviceFactory = { cfg ->
                            com.oecm.mockdevice.startMockDevice(cfg.copy(port = 0))
                        },
                        transportFactory = { throw NotImplementedError("模拟：传输层仍是 TODO 体") },
                    )
                assertEquals(DemoCommand.EXIT_DEPENDENCY_MISSING, codeTransport)
                assertTrue(lines.any { it.contains("真实传输层尚未落地") }, lines.toString())
            } finally {
                runtime.close()
            }
        }
}

// ==========================================================================
// 替身
// ==========================================================================

/** 脚本化传输层：按 RPC 的 label 返回预设 XML，并记录"发了什么"。 */
private class ScriptedTransport(
    private val replies: Map<String, String>,
) : NetconfTransport {
    val sent = ArrayList<Rpc>()

    override val protocol: String = "scripted"

    override suspend fun rpc(request: Rpc): Reply {
        sent += request
        val xml =
            replies[request.label]
                ?: error("本替身没有为 label=${request.label} 准备回复（测试脚本错误，不是被测代码的问题）")
        return Reply(xml)
    }

    override fun close() = Unit
}
