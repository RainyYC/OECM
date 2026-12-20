/*
 * OECM — engine (test)
 * 真实取数链路：四次 RPC（§2 + topologies） → 解析 → 组装快照；以及"取不到"的失败路径
 *
 * ============================================================================
 * 【本文件的两组断言，各自防一种"静默出错"】
 *
 *  组一：正常路径。防的是**逐口 RPC 悄悄回来**——§4.8 实测 284 口逐口过滤外推
 *       P95 640s（10.7 分钟）。故断言"恰好四次（固定条数）"，且**与组件数量无关**
 *       （50 个组件也还是四次）。只看"取回了数据"的断言抓不住这个退化。
 *       ⚠️ 数字从 3 变 4 是**补齐 topologies 数据源**（§1.4 line 258 的 running 顶层本就
 *       有它），这条断言的原意不是"必须是三"而是"**条数固定、不随端口数增长**" ——
 *       两处断言成对才防得住逐口退化，改数字时不要把另一半削弱。
 *
 *  组二：失败路径。防的是**静默降级**——尤其 links 取不到时若当成"无交叉"，
 *       所有交叉口都会被当成空闲口，ONE_WAY 业务全量误报（§2 警告的形态，且不报错）。
 *       故三个步骤各断言"抛出显式异常 + 没有快照 + 后续不再发 RPC"。
 *
 * 真机替身用 mock-device（MINA SSHD 服务端）：它能在进程内起一个真正的 NETCONF
 * 对端，于是"SSH → subsystem → 子树过滤 → 解析"这段无需真机即可端到端跑通（§5.1）。
 * ============================================================================
 */
package com.oecm.engine

import com.oecm.mockdevice.MockDeviceConfig
import com.oecm.mockdevice.startMockDevice
import com.oecm.plugin.Reply
import com.oecm.plugin.Rpc
import com.oecm.southbound.model.CrossMode
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.LinkState
import com.oecm.southbound.parse.ComponentsParseResult
import com.oecm.southbound.parse.NetconfXmlParser
import com.oecm.southbound.parse.ParseOutcome
import com.oecm.southbound.transport.NetconfTransport
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import com.oecm.southbound.transport.netconf.NS_NETCONF_BASE
import com.oecm.southbound.transport.netconf.NetconfConnectConfig
import com.oecm.southbound.transport.netconf.NetconfSshTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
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
    // 一、正常路径：四次 RPC → 快照字段
    // ========================================================================

    @Test
    @DisplayName("★ 四次 RPC 取回四类数据并组装成快照（组件/光口功率/交叉/拓扑/告警）")
    fun loadsSnapshotWithThreeRpcs(): Unit =
        runBlocking {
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
                    // ---- 拓扑（第 4 个数据源，§1.4 line 258 的 running 第 4 根）----
                    assertEquals(3, snapshot.topologies.size, "两条有效登记 + 一条引用不存在组件的登记")
                    val topo = snapshot.topology("PORT-1-1-1")
                    assertNotNull(topo, "拓扑里的 oxc-port 应能被查到")
                    assertNull(
                        topo!!.remote,
                        "远端字段全零/空 = **未填** ⇒ remote 必须为 null；" +
                            "补零对象会让'未填'伪装成'指向 0 号框 0 号槽 0 号口'",
                    )
                    assertFalse(topo.hasRemote, "hasRemote 与 remote != null 必须一致")
                    assertEquals(
                        listOf("PORT-9-9-9"),
                        snapshot.topologyPortsAbsentFromComponents(),
                        "拓扑引用了快照里不存在的组件：**只如实记录**（不抛、不判）——判据归检查项",
                    )
                    assertTrue(snapshot.alarms.isEmpty())
                    // ---- 元信息 ----
                    assertEquals(device, snapshot.deviceRef)
                    assertEquals(clock.instant(), snapshot.takenAt, "时间戳必须来自注入时钟")

                    // ---- ★ 恰好四次 RPC（固定条数），且都是整棵子树的 <get> ----
                    // ⚠️ 这条断言的**原意**是"条数固定、不随端口数增长"，不是"必须等于某个数字"：
                    //    它防的是 §4.8 禁止的逐口路径（284 口 → P95 640s）。
                    //    故数字随数据源补齐而更新（3 → 4，加入 topologies），
                    //    但"与端口数无关"那一半必须同时存在（见下一个用例）。
                    val rpcs = dev.receivedRpcs
                    assertEquals(
                        4,
                        rpcs.size,
                        "一次巡检只允许四个固定数据源的全量取数（§2 + topologies；§4.8 禁逐口）；" +
                            "实际=${rpcs.map { it.take(120) }}",
                    )
                    assertTrue(
                        rpcs.all { it.contains("<get>") && it.contains("type=\"subtree\"") },
                        "四次都必须是 subtree get",
                    )
                    assertTrue(rpcs.any { it.contains("<components") }, "取 components")
                    assertTrue(rpcs.any { it.contains("<links") }, "取 links（交叉感知的数据源）")
                    assertTrue(rpcs.any { it.contains("<topologies") }, "取 topologies（已布纤端口；#3 误报的根因数据源）")
                    assertTrue(rpcs.any { it.contains("<system") && it.contains("<alarms/>") }, "取 alarms")
                    // ⚠️ 禁止逐口：不得出现"按对象名过滤"的形态（§1.4-2 设备也不支持叶子值过滤）
                    assertFalse(
                        rpcs.any { it.contains("<name>") },
                        "取数不得按对象名过滤 —— 那就是逐口 RPC 的起点：$rpcs",
                    )
                } finally {
                    transport.close()
                }
            }
        }

    @Test
    @DisplayName("★ RPC 次数与组件数量**无关**（50 个组件也还是四次 —— 逐口退化会被这条抓住）")
    fun rpcCountDoesNotScaleWithComponents(): Unit =
        runBlocking {
            startMockDevice(MockDeviceConfig(port = 0, dataXml = dataXmlWith(portCount = 50))).use { dev ->
                val transport = transportFor(dev)
                try {
                    val snapshot = NetconfSnapshotLoader(transport, clock = clock).load(device)

                    assertEquals(51, snapshot.components.size, "50 个业务口 + 1 块板卡都应取回")
                    assertEquals(
                        4,
                        dev.receivedRpcs.size,
                        "组件再多也只有四次固定取数（与端口数无关）；" +
                            "逐口退化会在这里暴露（§4.8：284 口 P95 640s）",
                    )
                } finally {
                    transport.close()
                }
            }
        }

    @Test
    @DisplayName("missingPaths 取四次解析的并集（缺数据要能被检查项看到）")
    fun missingPathsIsTheUnionOfAllFourSteps(): Unit =
        runBlocking {
            // 用可注入的假解析器：四个数据根各自返回不同的缺失键，验证的是**组装逻辑**。
            val union =
                NetconfSnapshotLoader(
                    FakeTransport(fourReplies()),
                    parser =
                        FakeParser(
                            missingByStep =
                                mapOf(
                                    SnapshotStep.COMPONENTS to setOf("A|state/type"),
                                    SnapshotStep.CROSS_LINKS to setOf("B|links/link/src-dst-state"),
                                    SnapshotStep.TOPOLOGIES to setOf("C|topologies/topology/switch-port/ne-ip"),
                                    SnapshotStep.ALARMS to setOf("D|alarms/alarm/state/type-id"),
                                ),
                        ),
                    clock = clock,
                ).load(device)

            assertEquals(
                setOf(
                    "A|state/type",
                    "B|links/link/src-dst-state",
                    "C|topologies/topology/switch-port/ne-ip",
                    "D|alarms/alarm/state/type-id",
                ),
                union.missingPaths.map { it.value }.toSet(),
                "四个数据根的缺失必须合并 —— 漏一个会让检查项误判某叶'有值'",
            )
        }

    @Test
    @DisplayName("真实解析器下，缺叶的口同样如实记入 missingPaths（不是空集合）")
    fun missingPathsFromRealParserIsNotEmpty(): Unit =
        runBlocking {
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
    // 一·b、只看交叉（`loadCrossLinks`）：只读路由的数据源
    //
    // ⚠️ 这组断言防的是"为了给一条只读路由取 links，又长出**第二套**取数逻辑"：
    //    那第二套（filter 模板 / 解析 / "取不到"的语义）必然与巡检的分叉，
    //    而分叉的症状是某个入口把一次取数失败报成"没有交叉"。故这里钉两件事：
    //    ① 它发的**就是**巡检那一个 RPC（同一个 filter、**只一个**，不连带别的数据根）；
    //    ② 取不到时抛的是**同一个**异常（同一条"不得降级"的语义）。
    // ========================================================================

    @Test
    @DisplayName("★ 只看交叉：只发**一个** RPC（links），字段原样带出，不连带 components/topologies/alarms")
    fun loadCrossLinksSendsExactlyOneRpc(): Unit =
        runBlocking {
            startMockDevice(MockDeviceConfig(port = 0, dataXml = dataXmlWith(portCount = 2))).use { dev ->
                val transport = transportFor(dev)
                try {
                    val reading = NetconfSnapshotLoader(transport, clock = clock).loadCrossLinks(device)

                    assertEquals(1, reading.links.size, "交叉条目必须原样带出：${reading.links}")
                    val link = reading.links.single()
                    assertEquals("PORT-1-1-1", link.srcPort)
                    assertEquals("PORT-1-1-2", link.dstPort)
                    assertEquals(CrossMode.ONE_WAY, link.crossMode)
                    assertEquals(LinkState.LINK_UP, link.srcDstState)
                    assertEquals(LinkState.LINK_DOWN, link.dstSrcState, "ONE_WAY 的返向 DOWN 必须原样带出")
                    // 缺叶如实进 missingPaths（本例的 link 没有 4 个衰减叶）——不是默认值、不是 0
                    assertEquals(
                        setOf(
                            "PORT-1-1-1|links/link/src-dst-absolute-atten",
                            "PORT-1-1-1|links/link/src-dst-relative-atten",
                            "PORT-1-1-1|links/link/dst-src-absolute-atten",
                            "PORT-1-1-1|links/link/dst-src-relative-atten",
                        ),
                        reading.missingPaths.map { it.value }.toSet(),
                        "缺失叶必须能定位到具体 link（键 = list key | 叶路径）：${reading.missingPaths}",
                    )
                    assertEquals(clock.instant(), reading.takenAt, "读数时刻必须来自注入时钟（可断言）")

                    // ★ 只发一次，而且**就是** links 那一次
                    assertEquals(
                        1,
                        dev.receivedRpcs.size,
                        "只看交叉只允许一个 RPC：${dev.receivedRpcs.map { it.take(120) }}",
                    )
                    assertTrue(dev.receivedRpcs.single().contains("<links"), "那一个 RPC 必须取 links：${dev.receivedRpcs}")
                    assertFalse(
                        dev.receivedRpcs.single().contains("<components") ||
                            dev.receivedRpcs.single().contains("<topologies") ||
                            dev.receivedRpcs.single().contains("<alarms"),
                        "不得连带取别的数据根（那会退化成'为了 links 拉一次全量'）：${dev.receivedRpcs}",
                    )
                } finally {
                    transport.close()
                }
            }
        }

    @Test
    @DisplayName("★★ 只看交叉：取不到 ⇒ 同一个 CrossLinksUnavailableException（**不得**返回空表）")
    fun loadCrossLinksUnavailableThrowsInsteadOfEmptyList(): Unit =
        runBlocking {
            startMockDevice(
                MockDeviceConfig(
                    port = 0,
                    dataXml = dataXmlWith(portCount = 2),
                    responses = mapOf("filter:<links/>" to rpcErrorReply("模拟：交叉数据不可用")),
                ),
            ).use { dev ->
                val transport = transportFor(dev)
                try {
                    val ex =
                        assertThrows(CrossLinksUnavailableException::class.java) {
                            runBlocking { NetconfSnapshotLoader(transport, clock = clock).loadCrossLinks(device) }
                        }
                    assertEquals(SnapshotStep.CROSS_LINKS, ex.step)
                    assertTrue(
                        ex.message!!.contains("没有证据不能断言"),
                        "拒绝说明必须写清'取不到 ≠ 无交叉'：${ex.message}",
                    )
                    assertEquals(1, dev.receivedRpcs.size, "失败就早停：不发第二次")
                } finally {
                    transport.close()
                }
            }
        }

    @Test
    @DisplayName("★ 只看交叉：RPC 成功但没有 links 容器 = **无交叉**（空表是事实，不是'取不到'）")
    fun loadCrossLinksEmptyIsAFactNotAFailure(): Unit =
        runBlocking {
            val componentsOnly =
                """
<components xmlns="http://openconfig.net/yang/platform">
  <component><name>OCS-1-1</name></component>
</components>
                """.trimIndent()
            startMockDevice(MockDeviceConfig(port = 0, dataXml = componentsOnly)).use { dev ->
                val transport = transportFor(dev)
                try {
                    val reading = NetconfSnapshotLoader(transport, clock = clock).loadCrossLinks(device)
                    assertTrue(reading.links.isEmpty(), "设备回答'没有交叉' ⇒ 空表（这是事实，照实给出）")
                    assertTrue(reading.missingPaths.isEmpty(), "容器缺席不在容器内记录缺失（§4.5 已实测闭合）")
                } finally {
                    transport.close()
                }
            }
        }

    @Test
    @DisplayName("★ 只看交叉：协程取消原样抛出（与 load 同一份语义）")
    fun loadCrossLinksCancellationIsNotWrapped(): Unit =
        runBlocking {
            val cancel = CancellationException("模拟：上层取消")
            val loader = NetconfSnapshotLoader(FakeTransport(fourReplies(), failWith = cancel), clock = clock)
            val thrown =
                assertThrows(CancellationException::class.java) {
                    runBlocking { loader.loadCrossLinks(device) }
                }
            assertSame(cancel, thrown, "取消不是取数失败：包装它会让整体取消看起来被正常处理")
        }

    // ========================================================================
    // 二、失败路径：取不到就拒绝产出快照（不得静默降级）
    // ========================================================================

    @Test
    @DisplayName("★★ links 取不到 → CrossLinksUnavailableException（**不得**降级成'无交叉'）")
    fun crossLinksUnavailableRefusesToProduceSnapshot(): Unit =
        runBlocking {
            val mock =
                MockDeviceConfig(
                    port = 0,
                    dataXml = dataXmlWith(portCount = 2),
                    // 设备明确拒绝第 2 次取数（模拟：交叉子树读不到）
                    responses = mapOf("filter:<links/>" to rpcErrorReply("模拟：交叉数据不可用")),
                )
            startMockDevice(mock).use { dev ->
                val transport = transportFor(dev)
                try {
                    val ex =
                        assertThrows(CrossLinksUnavailableException::class.java) {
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
                    // 展示文本契约：这条长说明会**原样打在运维的终端上**（§15 的 detail 契约）
                    assertTrue(DisplayText.isClean(ex.message!!), "拒绝说明含 markdown 记号：${ex.message}")
                    // ★ 失败要早暴露：links 失败后**不再**发后续取数（topologies / alarms）
                    assertEquals(
                        2,
                        dev.receivedRpcs.size,
                        "links 失败后不应继续发后续取数（省掉一次全量 RPC 的等待）：${dev.receivedRpcs.size} 次",
                    )
                } finally {
                    transport.close()
                }
            }
        }

    @Test
    @DisplayName("components 取不到 → SnapshotUnavailableException(step=COMPONENTS)，且不再继续取数")
    fun componentsUnavailable(): Unit =
        runBlocking {
            val mock =
                MockDeviceConfig(
                    port = 0,
                    dataXml = dataXmlWith(portCount = 1),
                    responses = mapOf("filter:<components/>" to rpcErrorReply("模拟：组件子树读不到")),
                )
            startMockDevice(mock).use { dev ->
                val transport = transportFor(dev)
                try {
                    val ex =
                        assertThrows(SnapshotUnavailableException::class.java) {
                            runBlocking { NetconfSnapshotLoader(transport, clock = clock).load(device) }
                        }
                    assertEquals(SnapshotStep.COMPONENTS, ex.step)
                    assertFalse(ex is CrossLinksUnavailableException, "只有 links 步才用专用子类")
                    assertEquals(1, dev.receivedRpcs.size, "第一步就失败，不应继续")
                    assertTrue(ex.message!!.contains("拒绝产出"), ex.message!!)
                    assertTrue(DisplayText.isClean(ex.message!!), "拒绝说明含 markdown 记号：${ex.message}")
                } finally {
                    transport.close()
                }
            }
        }

    @Test
    @DisplayName("★ topologies 取不到 → SnapshotUnavailableException(step=TOPOLOGIES)（已布纤证据不得降级成空表）")
    fun topologiesUnavailableRefusesToProduceSnapshot(): Unit =
        runBlocking {
            // ⚠️ 与 links 同理：若把"取不到"降级成空表，检查层会得到"这个口没有任何拓扑登记"
            //    这个**看起来是事实**的输入 —— #3 的 126 条误报会原样重现（只是方向相反）。
            val mock =
                MockDeviceConfig(
                    port = 0,
                    dataXml = dataXmlWith(portCount = 2),
                    responses = mapOf("filter:<topologies/>" to rpcErrorReply("模拟：拓扑子树读不到")),
                )
            startMockDevice(mock).use { dev ->
                val transport = transportFor(dev)
                try {
                    val ex =
                        assertThrows(SnapshotUnavailableException::class.java) {
                            runBlocking { NetconfSnapshotLoader(transport, clock = clock).load(device) }
                        }
                    assertEquals(SnapshotStep.TOPOLOGIES, ex.step, "必须能定位到是 topologies 这一步失败")
                    assertFalse(ex is CrossLinksUnavailableException, "只有 links 步才用专用子类")
                    assertTrue(ex.message!!.contains("拒绝产出"), ex.message!!)
                    assertTrue(DisplayText.isClean(ex.message!!), "拒绝说明含 markdown 记号：${ex.message}")
                    assertEquals(
                        3,
                        dev.receivedRpcs.size,
                        "第三步失败后不再发第四次取数（fail-fast）：实际 ${dev.receivedRpcs.size} 次",
                    )
                } finally {
                    transport.close()
                }
            }
        }

    @Test
    @DisplayName("alarms 取不到 → SnapshotUnavailableException(step=ALARMS)（第四步失败同样不产出）")
    fun alarmsUnavailable(): Unit =
        runBlocking {
            val mock =
                MockDeviceConfig(
                    port = 0,
                    dataXml = dataXmlWith(portCount = 1),
                    responses = mapOf("filter:<alarms/>" to rpcErrorReply("模拟：告警子树读不到")),
                )
            startMockDevice(mock).use { dev ->
                val transport = transportFor(dev)
                try {
                    val ex =
                        assertThrows(SnapshotUnavailableException::class.java) {
                            runBlocking { NetconfSnapshotLoader(transport, clock = clock).load(device) }
                        }
                    assertEquals(SnapshotStep.ALARMS, ex.step)
                    assertEquals(4, dev.receivedRpcs.size, "第四步失败时前四次都已发出")
                    assertTrue(DisplayText.isClean(ex.message!!), "拒绝说明含 markdown 记号：${ex.message}")
                } finally {
                    transport.close()
                }
            }
        }

    @Test
    @DisplayName("★ 解析失败（畸形报文）同样算'取不到'，不得被当成空数据")
    fun malformedReplyIsUnavailableNotEmpty(): Unit =
        runBlocking {
            val transport =
                FakeTransport(
                    mapOf(
                        SnapshotStep.COMPONENTS to "<data xmlns=\"$NS_NETCONF_BASE\">" +
                            "<components xmlns=\"${InspectionFilters.NS_OC_PLATFORM}\"/></data>",
                        // 结构性错误：标签未闭合 → 解析器抛 ParseException（契约里的"只有结构性错误才抛"）
                        SnapshotStep.CROSS_LINKS to "<data xmlns=\"$NS_NETCONF_BASE\"><links><link>",
                    ),
                )
            val loader = NetconfSnapshotLoader(transport, clock = clock)
            val ex =
                assertThrows(CrossLinksUnavailableException::class.java) {
                    runBlocking { loader.load(device) }
                }
            assertEquals(SnapshotStep.CROSS_LINKS, ex.step)
            assertTrue(ex.cause != null, "必须保留解析器的原始异常：${ex.cause}")
            assertEquals(
                listOf(SnapshotStep.COMPONENTS, SnapshotStep.CROSS_LINKS),
                transport.sent,
                "解析失败同样要 fail-fast：links 步失败后不得再发后续取数（topologies / alarms）",
            )
        }

    @Test
    @DisplayName("★ 边界（不要过度收紧）：RPC 成功但没有 links 容器 = **无交叉**，不是'取不到'")
    fun linksContainerAbsentInSuccessfulReplyMeansNoCrosses(): Unit =
        runBlocking {
            // §4.5 已实测闭合：整条 link 缺席 = 该口无交叉；南向解析器也把"links 容器不存在"
            // 归为"无交叉、返回空表"。真机当前 links=0，其响应就是这种形态。
            // ⚠️ 若把这条路径也判成"取不到"，每次巡检都会拒绝产出结论 —— 那是把**正常态**当故障。
            //    这条边界与"RPC 层失败必须 loud"是同一枚硬币的两面，故单独钉一个用例。
            val componentsOnly =
                """
<components xmlns="http://openconfig.net/yang/platform">
  <component><name>OCS-1-1</name></component>
</components>
                """.trimIndent()

            startMockDevice(MockDeviceConfig(port = 0, dataXml = componentsOnly)).use { dev ->
                val transport = transportFor(dev)
                try {
                    val snapshot = NetconfSnapshotLoader(transport, clock = clock).load(device)

                    assertTrue(snapshot.crossLinks.isEmpty(), "取不到 links 容器 → 空表（= 无交叉）")
                    assertEquals(4, dev.receivedRpcs.size, "四次取数照常完成")
                } finally {
                    transport.close()
                }
            }
        }

    @Test
    @DisplayName("★ 协程取消必须原样抛出（不得被包装成'取数失败'）")
    fun cancellationIsNotWrappedAsASnapshotFailure(): Unit =
        runBlocking {
            val cancel = CancellationException("模拟：上层取消")
            val loader = NetconfSnapshotLoader(FakeTransport(fourReplies(), failWith = cancel), clock = clock)

            val thrown =
                assertThrows(CancellationException::class.java) {
                    runBlocking { loader.load(device) }
                }
            assertSame(cancel, thrown, "取消不是取数失败：包装它会让整体取消看起来被正常处理")
        }

    @Test
    @DisplayName("设备工厂：按设备取传输（同一 loader 服务多台设备）")
    fun loaderUsesTransportProvidedPerDevice(): Unit =
        runBlocking {
            val asked = mutableListOf<DeviceRef>()
            val transport = FakeTransport(fourReplies())
            val loader =
                NetconfSnapshotLoader(
                    transportFor = { d ->
                        asked += d
                        transport
                    },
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
        val ports =
            (1..portCount).joinToString("\n") { i ->
                """  <component>
    <name>PORT-1-1-$i</name>
    <optical-port xmlns="http://openconfig.net/yang/transport-line-common"><state>
      <input-power><instant>6.0</instant><min>5.9</min><max>6.0</max><interval>900000000000</interval></input-power>
      <output-power><instant>-60.0</instant><min>-60.0</min><max>-60.0</max><interval>900000000000</interval></output-power>
    </state></optical-port>
  </component>"""
            }
        // ⚠️ 现场形态：远端字段**存在但全为零值/空串**（不是缺席）——
        //    这正是"远端未填"与"真的连到 0 号口"必须分开的输入。
        //    另加一条引用**快照里不存在**的组件（PORT-9-9-9）：只应被如实记录，不得抛、不得判。
        val topoPorts = (1..minOf(portCount, 2)).map { "PORT-1-1-$it" } + "PORT-9-9-9"
        val topologies =
            topoPorts.joinToString("\n") { port ->
                """  <topology>
    <switch-port>
      <sn-id/>
      <ne-ip>0:0:0:0:0:0:0:0</ne-ip>
      <pod-id>0</pod-id>
      <frame-id>0</frame-id>
      <slot-id>0</slot-id>
      <subcard-id>0</subcard-id>
      <port-id>0</port-id>
    </switch-port>
    <oxc-port>$port</oxc-port>
  </topology>"""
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
<topologies xmlns="urn:huawei:params:xml:ns:yang:oxc-topology">
$topologies
</topologies>
<system xmlns="http://openconfig.net/yang/system"><alarms/></system>
            """.trimIndent()
    }

    /** 完整 `<rpc-reply>` 形态的设备拒绝（会被传输层判为 rpc-error 并抛异常）。 */
    private fun rpcErrorReply(message: String): String =
        """<rpc-reply xmlns="$NS_NETCONF_BASE" message-id="1"><rpc-error>""" +
            "<error-type>application</error-type><error-tag>operation-failed</error-tag>" +
            "<error-severity>error</error-severity><error-message>$message</error-message>" +
            "</rpc-error></rpc-reply>"

    private fun transportFor(dev: com.oecm.mockdevice.MockDeviceHandle) =
        NetconfSshTransport(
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

    /** 四个数据根的最小可用响应（配合假解析器使用）。 */
    private fun fourReplies(): Map<SnapshotStep, String> =
        mapOf(
            SnapshotStep.COMPONENTS to "<data xmlns=\"$NS_NETCONF_BASE\">" +
                "<components xmlns=\"${InspectionFilters.NS_OC_PLATFORM}\"/></data>",
            SnapshotStep.CROSS_LINKS to "<data xmlns=\"$NS_NETCONF_BASE\">" +
                "<links xmlns=\"${InspectionFilters.NS_HW_DC_OXC_CROSS}\"/></data>",
            SnapshotStep.TOPOLOGIES to "<data xmlns=\"$NS_NETCONF_BASE\">" +
                "<topologies xmlns=\"${InspectionFilters.NS_HW_DC_OXC_TOPOLOGY}\"/></data>",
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
            val step =
                when (request.label) {
                    InspectionFilters.LABEL_COMPONENTS -> SnapshotStep.COMPONENTS
                    InspectionFilters.LABEL_CROSS_LINKS -> SnapshotStep.CROSS_LINKS
                    InspectionFilters.LABEL_TOPOLOGIES -> SnapshotStep.TOPOLOGIES
                    InspectionFilters.LABEL_ALARMS -> SnapshotStep.ALARMS
                    else -> error("假传输不认识这个 RPC 标签：${request.label}")
                }
            sent += step
            val xml = replies[step] ?: error("假传输没有为 $step 准备响应")
            return Reply(xml = xml)
        }

        override fun close() = Unit
    }

    /** 假解析器：只用来验证"四次解析的缺失路径取并集"这一条组装逻辑。 */
    private class FakeParser(
        private val missingByStep: Map<SnapshotStep, Set<String>>,
    ) : NetconfXmlParser {
        private var callIndex = 0

        private fun missingFor(xml: String): Set<com.oecm.southbound.model.MissingPathKey> {
            val step =
                when {
                    xml.contains("<components") -> SnapshotStep.COMPONENTS
                    xml.contains("<links") -> SnapshotStep.CROSS_LINKS
                    xml.contains("<topologies") -> SnapshotStep.TOPOLOGIES
                    else -> SnapshotStep.ALARMS
                }
            return missingByStep[step]
                .orEmpty()
                .map {
                    com.oecm.southbound.model.MissingPathKey
                        .parseOrNull(it)!!
                }.toSet()
        }

        override fun parseComponents(xml: String): ComponentsParseResult {
            callIndex++
            return ComponentsParseResult(emptyList(), emptyMap(), missingFor(xml))
        }

        override fun parseCrossLinks(xml: String): ParseOutcome<List<com.oecm.southbound.model.CrossLink>> {
            callIndex++
            return ParseOutcome(emptyList(), missingFor(xml))
        }

        override fun parseAlarms(xml: String): ParseOutcome<List<com.oecm.southbound.model.Alarm>> {
            callIndex++
            return ParseOutcome(emptyList(), missingFor(xml))
        }

        override fun parseTopologies(xml: String): ParseOutcome<List<com.oecm.southbound.model.TopologyEntry>> {
            callIndex++
            return ParseOutcome(emptyList(), missingFor(xml))
        }
    }
}
