/*
 * NMLite — engine (test)
 * 真实取数链路：三次 RPC（§2） → 解析 → 组装快照；以及"取不到"的三条失败路径
 *
 * ============================================================================
 * 【本文件的两组断言，各自防一种"静默出错"】
 *
 *  组一：正常路径。防的是**逐口 RPC 悄悄回来**——§4.8 实测 284 口逐口过滤外推
 *       P95 640s（10.7 分钟）。故断言"恰好三次"，且**与组件数量无关**
 *       （50 个组件也还是三次）。只看"取回了数据"的断言抓不住这个退化。
 *
 *  组二：失败路径。防的是**静默降级**——尤其 links 取不到时若当成"无交叉"，
 *       所有交叉口都会被当成空闲口，ONE_WAY 业务全量误报（§2 警告的形态，且不报错）。
 *       故三个步骤各断言"抛出显式异常 + 没有快照 + 后续不再发 RPC"。
 *
 * 真机替身用 mock-device（MINA SSHD 服务端）：它能在进程内起一个真正的 NETCONF
 * 对端，于是"SSH → subsystem → 子树过滤 → 解析"这段无需真机即可端到端跑通（§5.1）。
 * ============================================================================
 */
package com.nmlite.engine

import com.nmlite.mockdevice.MockDeviceConfig
import com.nmlite.mockdevice.startMockDevice
import com.nmlite.plugin.Reply
import com.nmlite.plugin.Rpc
import com.nmlite.southbound.model.DeviceRef
import com.nmlite.southbound.model.LinkState
import com.nmlite.southbound.parse.ComponentsParseResult
import com.nmlite.southbound.parse.NetconfXmlParser
import com.nmlite.southbound.parse.ParseOutcome
import com.nmlite.southbound.transport.NetconfTransport
import com.nmlite.southbound.transport.netconf.HostKeyPolicy
import com.nmlite.southbound.transport.netconf.NS_NETCONF_BASE
import com.nmlite.southbound.transport.netconf.NetconfConnectConfig
import com.nmlite.southbound.transport.netconf.NetconfSshTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class NetconfSnapshotLoaderTest {

    private val device = DeviceRef("mock-device")

    private val clock = Clock.fixed(Instant.parse("2024-06-01T00:00:00Z"), ZoneOffset.UTC)

    // ========================================================================
    // 一、正常路径：三次 RPC → 快照字段
    // ========================================================================

    @Test
    @DisplayName("★ 三次 RPC 取回三类数据并组装成快照（组件/光口功率/交叉/告警）")
    fun loadsSnapshotWithThreeRpcs(): Unit = runBlocking {
        startMockDevice(MockDeviceConfig(port = 0, dataXml = dataXmlWith(portCount = 2))).use { dev ->
            val transport = transportFor(dev)
            try {
                val snapshot = NetconfSnapshotLoader(transport, clock = clock).load(device)

                // ---- 组件 ----
                assertEquals(
                    listOf("OCS-1-1", "PORT-1-1-1", "PORT-1-1-2"),
                    snapshot.components.map { it.name }.sorted(),
                    "组件清单必须来自 components 子树",
                )
                // ---- 光口功率：6.0 dBm 原样保留（不缩放；0.1dBm 才 ÷10）----
                val port = snapshot.opticalPort("PORT-1-1-1")
                assertNotNull(port, "optical-port 容器必须被解析进快照")
                assertEquals(6.0, port!!.inputPower?.instant, "input-power 单位 dBm，解析层不缩放")
                // ---- 交叉：ONE_WAY，前向 UP / 返向 DOWN（返向 DOWN 是设计正常态）----
                val link = snapshot.crossLinks.single()
                assertEquals("PORT-1-1-1", link.srcPort)
                assertEquals("PORT-1-1-2", link.dstPort)
                assertEquals(LinkState.LINK_UP, link.srcDstState)
                assertEquals(LinkState.LINK_DOWN, link.dstSrcState, "ONE_WAY 的返向 DOWN 必须原样带出")
                // ---- 告警：设备当前为空，是正常态（§4.3）----
                assertTrue(snapshot.alarms.isEmpty())
                // ---- 元信息 ----
                assertEquals(device, snapshot.deviceRef)
                assertEquals(clock.instant(), snapshot.takenAt, "时间戳必须来自注入时钟")

                // ---- ★ 恰好三次 RPC，且都是整棵子树的 <get> ----
                val rpcs = dev.receivedRpcs
                assertEquals(
                    3, rpcs.size,
                    "一次巡检只允许三次全量取数（§2/§4.8）；实际=${rpcs.map { it.take(120) }}",
                )
                assertTrue(rpcs.all { it.contains("<get>") && it.contains("type=\"subtree\"") }, "三次都必须是 subtree get")
                assertTrue(rpcs.any { it.contains("<components") }, "第 1 次取 components")
                assertTrue(rpcs.any { it.contains("<links") }, "第 2 次取 links（交叉感知的数据源）")
                assertTrue(rpcs.any { it.contains("<system") && it.contains("<alarms/>") }, "第 3 次取 alarms")
                // ⚠️ 禁止逐口：不得出现"按对象名过滤"的形态（§1.4-2 设备也不支持叶子值过滤）
                assertFalse(
                    rpcs.any { it.contains("<name>") },
                    "取数不得按对象名过滤 —— 那就是逐口 RPC 的起点：${rpcs}",
                )
            } finally {
                transport.close()
            }
        }
    }

    @Test
    @DisplayName("★ RPC 次数与组件数量**无关**（50 个组件也还是三次 —— 逐口退化会被这条抓住）")
    fun rpcCountDoesNotScaleWithComponents(): Unit = runBlocking {
        startMockDevice(MockDeviceConfig(port = 0, dataXml = dataXmlWith(portCount = 50))).use { dev ->
            val transport = transportFor(dev)
            try {
                val snapshot = NetconfSnapshotLoader(transport, clock = clock).load(device)

                assertEquals(51, snapshot.components.size, "50 个业务口 + 1 块板卡都应取回")
                assertEquals(
                    3, dev.receivedRpcs.size,
                    "组件再多也只允许三次 RPC；逐口退化会在这里暴露（§4.8：284 口 P95 640s）",
                )
            } finally {
                transport.close()
            }
        }
    }

    @Test
    @DisplayName("missingPaths 取三次解析的并集（缺数据要能被检查项看到）")
    fun missingPathsIsTheUnionOfAllThreeSteps(): Unit = runBlocking {
        // 用可注入的假解析器：三个数据根各自返回不同的缺失键，验证的是**组装逻辑**。
        val union = NetconfSnapshotLoader(
            FakeTransport(threeReplies()),
            parser = FakeParser(
                missingByStep = mapOf(
                    SnapshotStep.COMPONENTS to setOf("A|state/type"),
                    SnapshotStep.CROSS_LINKS to setOf("B|links/link/src-dst-state"),
                    SnapshotStep.ALARMS to setOf("C|alarms/alarm/state/type-id"),
                ),
            ),
            clock = clock,
        ).load(device)

        assertEquals(
            setOf("A|state/type", "B|links/link/src-dst-state", "C|alarms/alarm/state/type-id"),
            union.missingPaths.map { it.value }.toSet(),
            "三个数据根的缺失必须合并 —— 漏一个会让检查项误判某叶'有值'",
        )
    }

    @Test
    @DisplayName("真实解析器下，缺叶的口同样如实记入 missingPaths（不是空集合）")
    fun missingPathsFromRealParserIsNotEmpty(): Unit = runBlocking {
        startMockDevice(MockDeviceConfig(port = 0, dataXml = dataXmlWith(portCount = 1))).use { dev ->
            val transport = transportFor(dev)
            try {
                val snapshot = NetconfSnapshotLoader(transport, clock = clock).load(device)
                assertTrue(
                    snapshot.missingPaths.isNotEmpty(),
                    "板卡没有 optical-port 时其下全部建模叶都该记缺失（解析层只判存在性，角色判断在检查层）",
                )
                assertTrue(
                    snapshot.missingPaths.any { it.value.startsWith("OCS-1-1|") },
                    "缺失键必须能定位到具体组件：${snapshot.missingPaths.map { it.value }}",
                )
            } finally {
                transport.close()
            }
        }
    }

    // ========================================================================
    // 二、失败路径：取不到就拒绝产出快照（不得静默降级）
    // ========================================================================

    @Test
    @DisplayName("★★ links 取不到 → CrossLinksUnavailableException（**不得**降级成'无交叉'）")
    fun crossLinksUnavailableRefusesToProduceSnapshot(): Unit = runBlocking {
        val mock = MockDeviceConfig(
            port = 0,
            dataXml = dataXmlWith(portCount = 2),
            // 设备明确拒绝第 2 次取数（模拟：交叉子树读不到）
            responses = mapOf("filter:<links/>" to rpcErrorReply("模拟：交叉数据不可用")),
        )
        startMockDevice(mock).use { dev ->
            val transport = transportFor(dev)
            try {
                val ex = assertThrows(CrossLinksUnavailableException::class.java) {
                    runBlocking { NetconfSnapshotLoader(transport, clock = clock).load(device) }
                }

                assertEquals(SnapshotStep.CROSS_LINKS, ex.step, "必须能定位到是 links 这一步失败")
                assertTrue(
                    ex.message!!.contains("ONE_WAY") && ex.message!!.contains("全量误报"),
                    "错误信息必须写明后果（否则运维会把它当普通取数失败而重试了事）：${ex.message}",
                )
                assertTrue(
                    ex.message!!.contains("拒绝产出"),
                    "必须说明本次不产出快照，而不是产出一份不完整的：${ex.message}",
                )
                assertTrue(ex.cause != null, "必须保留底层原因（rpc-error 的细节）")
                // ★ 失败要早暴露：links 失败后**不再**发第三次全量 RPC
                assertEquals(
                    2, dev.receivedRpcs.size,
                    "links 失败后不应继续发后续取数（省掉一次全量 RPC 的等待）：${dev.receivedRpcs.size} 次",
                )
            } finally {
                transport.close()
            }
        }
    }

    @Test
    @DisplayName("components 取不到 → SnapshotUnavailableException(step=COMPONENTS)，且不再继续取数")
    fun componentsUnavailable(): Unit = runBlocking {
        val mock = MockDeviceConfig(
            port = 0,
            dataXml = dataXmlWith(portCount = 1),
            responses = mapOf("filter:<components/>" to rpcErrorReply("模拟：组件子树读不到")),
        )
        startMockDevice(mock).use { dev ->
            val transport = transportFor(dev)
            try {
                val ex = assertThrows(SnapshotUnavailableException::class.java) {
                    runBlocking { NetconfSnapshotLoader(transport, clock = clock).load(device) }
                }
                assertEquals(SnapshotStep.COMPONENTS, ex.step)
                assertFalse(ex is CrossLinksUnavailableException, "只有 links 步才用专用子类")
                assertEquals(1, dev.receivedRpcs.size, "第一步就失败，不应继续")
                assertTrue(ex.message!!.contains("拒绝产出"), ex.message!!)
            } finally {
                transport.close()
            }
        }
    }

    @Test
    @DisplayName("alarms 取不到 → SnapshotUnavailableException(step=ALARMS)（第三步失败同样不产出）")
    fun alarmsUnavailable(): Unit = runBlocking {
        val mock = MockDeviceConfig(
            port = 0,
            dataXml = dataXmlWith(portCount = 1),
            responses = mapOf("filter:<alarms/>" to rpcErrorReply("模拟：告警子树读不到")),
        )
        startMockDevice(mock).use { dev ->
            val transport = transportFor(dev)
            try {
                val ex = assertThrows(SnapshotUnavailableException::class.java) {
                    runBlocking { NetconfSnapshotLoader(transport, clock = clock).load(device) }
                }
                assertEquals(SnapshotStep.ALARMS, ex.step)
                assertEquals(3, dev.receivedRpcs.size, "第三步失败时前三次都已发出")
            } finally {
                transport.close()
            }
        }
    }

    @Test
    @DisplayName("★ 解析失败（畸形报文）同样算'取不到'，不得被当成空数据")
    fun malformedReplyIsUnavailableNotEmpty(): Unit = runBlocking {
        val transport = FakeTransport(
                mapOf(
                    SnapshotStep.COMPONENTS to "<data xmlns=\"$NS_NETCONF_BASE\">" +
            "<components xmlns=\"${InspectionFilters.NS_OC_PLATFORM}\"/></data>",
                    // 结构性错误：标签未闭合 → 解析器抛 ParseException（契约里的"只有结构性错误才抛"）
                    SnapshotStep.CROSS_LINKS to "<data xmlns=\"$NS_NETCONF_BASE\"><links><link>",
                ),
        )
        val loader = NetconfSnapshotLoader(transport, clock = clock)
        val ex = assertThrows(CrossLinksUnavailableException::class.java) {
            runBlocking { loader.load(device) }
        }
        assertEquals(SnapshotStep.CROSS_LINKS, ex.step)
        assertTrue(ex.cause != null, "必须保留解析器的原始异常：${ex.cause}")
        assertEquals(
            listOf(SnapshotStep.COMPONENTS, SnapshotStep.CROSS_LINKS), transport.sent,
            "解析失败同样要 fail-fast：links 步失败后不得再发第三次全量 RPC",
        )
    }

    @Test
    @DisplayName("★ 边界（不要过度收紧）：RPC 成功但没有 links 容器 = **无交叉**，不是'取不到'")
    fun linksContainerAbsentInSuccessfulReplyMeansNoCrosses(): Unit = runBlocking {
        // §4.5 已实测闭合：整条 link 缺席 = 该口无交叉；南向解析器也把"links 容器不存在"
        // 归为"无交叉、返回空表"。真机当前 links=0，其响应就是这种形态。
        // ⚠️ 若把这条路径也判成"取不到"，每次巡检都会拒绝产出结论 —— 那是把**正常态**当故障。
        //    这条边界与"RPC 层失败必须 loud"是同一枚硬币的两面，故单独钉一个用例。
        val componentsOnly = """
<components xmlns="http://openconfig.net/yang/platform">
  <component><name>OCS-1-1</name></component>
</components>
        """.trimIndent()

        startMockDevice(MockDeviceConfig(port = 0, dataXml = componentsOnly)).use { dev ->
            val transport = transportFor(dev)
            try {
                val snapshot = NetconfSnapshotLoader(transport, clock = clock).load(device)

                assertTrue(snapshot.crossLinks.isEmpty(), "取不到 links 容器 → 空表（= 无交叉）")
                assertEquals(3, dev.receivedRpcs.size, "三次取数照常完成")
            } finally {
                transport.close()
            }
        }
    }

    @Test
    @DisplayName("★ 协程取消必须原样抛出（不得被包装成'取数失败'）")
    fun cancellationIsNotWrappedAsASnapshotFailure(): Unit = runBlocking {
        val cancel = CancellationException("模拟：上层取消")
        val loader = NetconfSnapshotLoader(FakeTransport(threeReplies(), failWith = cancel), clock = clock)

        val thrown = assertThrows(CancellationException::class.java) {
            runBlocking { loader.load(device) }
        }
        assertSame(cancel, thrown, "取消不是取数失败：包装它会让整体取消看起来被正常处理")
    }

    @Test
    @DisplayName("设备工厂：按设备取传输（同一 loader 服务多台设备）")
    fun loaderUsesTransportProvidedPerDevice(): Unit = runBlocking {
        val asked = mutableListOf<DeviceRef>()
        val transport = FakeTransport(threeReplies())
        val loader = NetconfSnapshotLoader(
            transportFor = { d -> asked += d; transport },
            clock = clock,
        )

        loader.load(DeviceRef("OXC-A"))
        loader.load(DeviceRef("OXC-B"))

        assertEquals(listOf(DeviceRef("OXC-A"), DeviceRef("OXC-B")), asked)
    }

    // ========================================================================
    // 夹具
    // ========================================================================

    /** 与 §4.1 样本同构的 mock 数据（**只含本测试需要的两棵子树 + 告警根**）。 */
    private fun dataXmlWith(portCount: Int): String {
        val ports = (1..portCount).joinToString("\n") { i ->
            """  <component>
    <name>PORT-1-1-$i</name>
    <optical-port xmlns="http://openconfig.net/yang/transport-line-common"><state>
      <input-power><instant>6.0</instant><min>5.9</min><max>6.0</max><interval>900000000000</interval></input-power>
      <output-power><instant>-60.0</instant><min>-60.0</min><max>-60.0</max><interval>900000000000</interval></output-power>
    </state></optical-port>
  </component>"""
        }
        return """
<components xmlns="http://openconfig.net/yang/platform">
$ports
  <component><name>OCS-1-1</name><state><type>oc-platform-types:OCS</type></state></component>
</components>
<links xmlns="urn:huawei:params:xml:ns:yang:oxc-cross">
  <link>
    <src-port>PORT-1-1-1</src-port>
    <dst-port>PORT-1-1-2</dst-port>
    <cross-mode>ONE_WAY</cross-mode>
    <src-dst-state>LINK_UP</src-dst-state>
    <dst-src-state>LINK_DOWN</dst-src-state>
  </link>
</links>
<system xmlns="http://openconfig.net/yang/system"><alarms/></system>
""".trimIndent()
    }

    /** 完整 `<rpc-reply>` 形态的设备拒绝（会被传输层判为 rpc-error 并抛异常）。 */
    private fun rpcErrorReply(message: String): String =
        """<rpc-reply xmlns="$NS_NETCONF_BASE" message-id="1"><rpc-error>""" +
            "<error-type>application</error-type><error-tag>operation-failed</error-tag>" +
            "<error-severity>error</error-severity><error-message>$message</error-message>" +
            "</rpc-error></rpc-reply>"

    private fun transportFor(dev: com.nmlite.mockdevice.MockDeviceHandle) = NetconfSshTransport(
        NetconfConnectConfig(
            host = dev.host,
            port = dev.port,
            username = dev.username,
            password = dev.password,
            connectTimeoutMillis = 5_000,
            idleTimeoutMillis = 5_000,
            // ⚠️ 仅测试：mock 每次启动生成新主机密钥且只跑在回环地址上；
            //    生产路径必须给真实信任锚（t12 的 fail-closed，见 HostKeyPolicyWiringTest）。
            hostKeyPolicy = HostKeyPolicy.InsecureAcceptAnyHostKey,
        ),
    )

    /** 三个数据根的最小可用响应（配合假解析器使用）。 */
    private fun threeReplies(): Map<SnapshotStep, String> = mapOf(
        SnapshotStep.COMPONENTS to "<data xmlns=\"$NS_NETCONF_BASE\">" +
            "<components xmlns=\"${InspectionFilters.NS_OC_PLATFORM}\"/></data>",
        SnapshotStep.CROSS_LINKS to "<data xmlns=\"$NS_NETCONF_BASE\">" +
            "<links xmlns=\"${InspectionFilters.NS_HW_DC_OXC_CROSS}\"/></data>",
        SnapshotStep.ALARMS to "<data xmlns=\"$NS_NETCONF_BASE\">" +
            "<system xmlns=\"${InspectionFilters.NS_OC_SYSTEM}\"><alarms/></system></data>",
    )

    /** 假传输：按 RPC 内容分辨是哪一步，返回对应响应（或抛异常）。 */
    private class FakeTransport(
        private val replies: Map<SnapshotStep, String>,
        private val failWith: Throwable? = null,
    ) : NetconfTransport {

        override val protocol: String = "fake"

        /** 发出过哪几步（断言 fail-fast：后续步骤不应再发）。 */
        val sent: MutableList<SnapshotStep> = mutableListOf()

        override suspend fun rpc(request: Rpc): Reply {
            failWith?.let { throw it }
            val step = when {
                request.label == InspectionFilters.LABEL_COMPONENTS -> SnapshotStep.COMPONENTS
                request.label == InspectionFilters.LABEL_CROSS_LINKS -> SnapshotStep.CROSS_LINKS
                else -> SnapshotStep.ALARMS
            }
            sent += step
            val xml = replies[step] ?: error("假传输没有为 $step 准备响应")
            return Reply(xml = xml)
        }

        override fun close() = Unit
    }

    /** 假解析器：只用来验证"三次解析的缺失路径取并集"这一条组装逻辑。 */
    private class FakeParser(
        private val missingByStep: Map<SnapshotStep, Set<String>>,
    ) : NetconfXmlParser {

        private var callIndex = 0

        private fun missingFor(xml: String): Set<com.nmlite.southbound.model.MissingPathKey> {
            val step = when {
                xml.contains("<components") -> SnapshotStep.COMPONENTS
                xml.contains("<links") -> SnapshotStep.CROSS_LINKS
                else -> SnapshotStep.ALARMS
            }
            return missingByStep[step].orEmpty()
                .map { com.nmlite.southbound.model.MissingPathKey.parseOrNull(it)!! }
                .toSet()
        }

        override fun parseComponents(xml: String): ComponentsParseResult {
            callIndex++
            return ComponentsParseResult(emptyList(), emptyMap(), missingFor(xml))
        }

        override fun parseCrossLinks(xml: String): ParseOutcome<List<com.nmlite.southbound.model.CrossLink>> {
            callIndex++
            return ParseOutcome(emptyList(), missingFor(xml))
        }

        override fun parseAlarms(xml: String): ParseOutcome<List<com.nmlite.southbound.model.Alarm>> {
            callIndex++
            return ParseOutcome(emptyList(), missingFor(xml))
        }
    }
}
