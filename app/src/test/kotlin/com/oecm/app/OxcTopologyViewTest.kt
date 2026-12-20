/*
 * OECM — app (test)
 * OXC 组网交叉视图：状态机、端口匹配、冲突/去重、方向与左右两侧不变量
 */
package com.oecm.app

import com.oecm.southbound.model.CrossLink
import com.oecm.southbound.model.CrossMode
import com.oecm.southbound.model.LinkState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Instant

class OxcTopologyViewTest {
    private val base: Instant = Instant.parse("2026-12-17T11:00:00Z")
    private val oxcA = "192.0.2.10"
    private val oxcB = "192.0.2.11"

    private fun att(
        oxc: String,
        port: Int,
        group: String,
        kind: SwitchKind = SwitchKind.LEAF,
        sw: String = "192.0.2.2$port",
    ): OxcAttachment = OxcAttachment(oxc, port, sw, "400GE1/0/$port", kind, group)

    private fun topology(
        attachments: List<OxcAttachment>,
        oxcs: List<OxcNode> = listOf(OxcNode(oxcA, 272), OxcNode(oxcB, 272)),
    ): NormalizedTopology {
        val digest = semanticDigest("v4.0.261230", oxcs, attachments)
        return NormalizedTopology(7, "v4.0.261230", digest, base, oxcs, attachments)
    }

    private fun link(
        src: Int,
        dst: Int,
        mode: CrossMode? = CrossMode.TWO_WAY,
        up: LinkState? = LinkState.LINK_UP,
        down: LinkState? = LinkState.LINK_UP,
    ): CrossLink =
        CrossLink(
            srcPort = "PORT-1-1-$src",
            dstPort = "PORT-1-1-$dst",
            crossMode = mode,
            srcDstState = up,
            dstSrcState = down,
        )

    /** 第 5.2 节双机算例的端口映射：1、2∈G1；5、6∈G2；9∈G3。 */
    private fun exampleAtts(): List<OxcAttachment> {
        val list = ArrayList<OxcAttachment>()
        for (oxc in listOf(oxcA, oxcB)) {
            list += att(oxc, 1, "1")
            list += att(oxc, 2, "1")
            list += att(oxc, 5, "2")
            list += att(oxc, 6, "2")
            list += att(oxc, 9, "3", SwitchKind.SPINE)
        }
        return list
    }

    private fun input(
        lastSuccess: LinksSuccess?,
        error: String? = null,
        bindingInvalid: Boolean = false,
        refreshing: Boolean = false,
    ) = DeviceViewInput(
        DeviceSnapshotState(
            attachments = emptyList(),
            lastSuccess = lastSuccess,
            lastErrorCode = error,
            lastErrorBindingInvalid = bindingInvalid,
        ),
        refreshing,
    )

    // 视图构建器默认会从 topology 取 attachments；这里显式给每台设备的映射，避免依赖默认。
    private fun inputsFor(
        topology: NormalizedTopology,
        perDevice: Map<String, DeviceViewInput>,
    ): Map<String, DeviceViewInput> {
        val index = TopologyIndex(topology)
        return topology.oxcs.associate { oxc ->
            val provided = perDevice[oxc.oxcIp]
            val state =
                (provided?.state ?: DeviceSnapshotState(emptyList())).copy(
                    attachments = index.attachmentsSortedByOxc[oxc.oxcIp] ?: emptyList(),
                )
            oxc.oxcIp to DeviceViewInput(state, provided?.refreshing ?: false)
        }
    }

    @Test
    @DisplayName("T07/T08：跨机算例左图 G1-G2=3、G1-G3=1；方向/状态保留；同组只进右图")
    fun crossDeviceExample() {
        val atts = exampleAtts() + att(oxcA, 10, "1") + att(oxcB, 10, "1")
        val topo = topology(atts)
        val linksA =
            listOf(
                link(1, 5),
                link(6, 2, CrossMode.ONE_WAY, LinkState.LINK_UP, LinkState.LINK_DOWN),
                link(9, 99), // 99 未映射：整条排除
            )
        val linksB =
            listOf(
                link(1, 5, CrossMode.TWO_WAY, LinkState.LINK_UP, LinkState.LINK_DOWN),
                link(2, 9),
                link(10, 10), // 同组
            )
        val view =
            OxcTopologyViewBuilder.build(
                topology = topo,
                inputs =
                    inputsFor(
                        topo,
                        mapOf(
                            oxcA to input(LinksSuccess(base, linksA, emptyList())),
                            oxcB to input(LinksSuccess(base, linksB, emptyList())),
                        ),
                    ),
                now = base.plusSeconds(1),
                instanceId = "boot-test",
                snapshotSeq = 3,
                refreshIntervalMs = 10_000,
                freshnessMs = 20_000,
                staleRetentionMs = 60_000,
                manualRefresh = null,
            )
        assertEquals(TopologyViewState.PARTIAL, view.state, "A 有未映射端口提示 → PARTIAL")
        assertEquals(2, view.coverage.eligible)
        assertEquals(2, view.coverage.fresh)
        val edges = view.edges.associateBy { it.groupA to it.groupB }
        assertEquals(3, edges.getValue("1" to "2").count)
        assertEquals(0, edges.getValue("1" to "2").staleCount)
        assertEquals(1, edges.getValue("1" to "3").count)
        assertEquals(listOf(TopologyGroupView("1"), TopologyGroupView("2"), TopologyGroupView("3")), view.groups)

        val devA = view.devices.single { it.oxcIp == oxcA }
        val devB = view.devices.single { it.oxcIp == oxcB }
        assertEquals(listOf(1, 2, 5, 6, 9, 10), devA.ports.map { it.no })
        assertEquals(2, devA.arcs.size, "9->99 因缺映射排除")
        // A 的 6->2 ONE_WAY 保留方向与返向 DOWN 状态（不因返向 DOWN 判故障）。
        assertEquals(6, devA.arcs[1].src)
        assertEquals(2, devA.arcs[1].dst)
        assertEquals(CrossMode.ONE_WAY, devA.arcs[1].crossMode)
        assertEquals(LinkState.LINK_UP, devA.arcs[1].srcDstState)
        assertEquals(LinkState.LINK_DOWN, devA.arcs[1].dstSrcState)
        assertEquals(listOf("unmapped_cross_endpoint"), devA.qualityWarnings)
        assertEquals(1, devB.intraGroupCount)
        assertEquals(1, devB.arcs.first().src)
        assertEquals(5, devB.arcs.first().dst)
        assertEquals(2, devB.arcs[1].src)
        assertEquals(9, devB.arcs[1].dst)
        assertEquals(10, devB.arcs[2].src)
        assertEquals(10, devB.arcs[2].dst)

        // 渲染：字段名与 null 语义。
        val json = OxcTopologyViewBuilder.render(view)
        assertTrue(json.contains("\"state\":\"PARTIAL\""), json)
        assertTrue(json.contains("\"groupA\":\"1\",\"groupB\":\"2\",\"count\":3,\"staleCount\":0"), json)
        assertTrue(json.contains("\"intraGroupCount\":1"), json)
        assertTrue(json.contains("\"switchKind\":\"SPINE\""), json)
        assertFalse(json.contains("PORT-1-1-99"), "排除端口不进入响应：$json")
    }

    @Test
    @DisplayName("T08：反向两条单向交叉都保留（不合并）；重复只计一次；同源冲突全部隔离")
    fun duplicatesAndConflicts() {
        val atts =
            listOf(
                att(oxcA, 1, "1"),
                att(oxcA, 2, "1"),
                att(oxcA, 5, "2"),
                att(oxcA, 6, "2"),
            )
        // 反向两条单向：源端口不同 ⇒ 保留两条。
        val reverse =
            OxcTopologyViewBuilder.computeDeviceArcs(
                atts,
                listOf(
                    link(5, 2, CrossMode.ONE_WAY, LinkState.LINK_UP, LinkState.LINK_DOWN),
                    link(2, 5, CrossMode.ONE_WAY, LinkState.LINK_UP, LinkState.LINK_DOWN),
                ),
            )
        assertEquals(2, reverse.arcs.size)
        assertEquals(5, reverse.arcs[0].src)
        assertEquals(2, reverse.arcs[0].dst)
        assertEquals(2, reverse.arcs[1].src)
        assertEquals(5, reverse.arcs[1].dst)

        val dup = OxcTopologyViewBuilder.computeDeviceArcs(atts, listOf(link(1, 5), link(1, 5)))
        assertEquals(1, dup.arcs.size)
        assertEquals(listOf("duplicate_cross_record"), dup.warnings)

        val conflict = OxcTopologyViewBuilder.computeDeviceArcs(atts, listOf(link(1, 5), link(1, 6)))
        assertTrue(conflict.arcs.isEmpty(), "同源冲突全部隔离")
        assertEquals(listOf("conflicting_source"), conflict.warnings)

        val missing =
            OxcTopologyViewBuilder.computeDeviceArcs(
                atts,
                listOf(CrossLink("", "PORT-1-1-5"), CrossLink("PORT-1-1-1", "PORT-1-1-5", null, null, null)),
            )
        assertEquals(1, missing.arcs.size)
        assertEquals(listOf("missing_cross_endpoint"), missing.warnings)
        assertEquals(null, missing.arcs[0].crossMode)

        val outside =
            OxcTopologyViewBuilder.computeDeviceArcs(
                atts,
                listOf(link(1, 5), link(2, 257), link(6, 256)),
            )
        assertEquals(1, outside.arcs.size, "超范围端口整条排除")
        assertEquals(listOf("unmapped_cross_endpoint"), outside.warnings)
    }

    @Test
    @DisplayName("T09：FRESH→STALE（失败保 60 秒）→UNAVAILABLE（过期不显示 0）")
    fun staleRetentionAndClockTransitions() {
        val topo = topology(exampleAtts())
        val linksA = listOf(link(1, 5), link(6, 2, CrossMode.ONE_WAY, LinkState.LINK_UP, LinkState.LINK_DOWN))
        val linksB = listOf(link(1, 5), link(2, 9))
        val successAt = base

        // 同版本成功读数：A 在本轮正常时间读数（now），B 保留 base 的旧读数。
        fun viewAt(
            now: Instant,
            bError: String? = null,
            bSuccessAt: Instant = base,
        ): TopologyView =
            OxcTopologyViewBuilder.build(
                topology = topo,
                inputs =
                    inputsFor(
                        topo,
                        mapOf(
                            oxcA to input(LinksSuccess(now, linksA, emptyList())),
                            oxcB to input(LinksSuccess(bSuccessAt, linksB, emptyList()), error = bError),
                        ),
                    ),
                now = now,
                instanceId = "boot-test",
                snapshotSeq = 1,
                refreshIntervalMs = 10_000,
                freshnessMs = 20_000,
                staleRetentionMs = 60_000,
                manualRefresh = null,
            )

        val fresh = viewAt(base.plusSeconds(10), bError = "timeout")
        assertEquals(DeviceStatus.STALE, fresh.devices.single { it.oxcIp == oxcB }.status)
        assertEquals("timeout", fresh.devices.single { it.oxcIp == oxcB }.errorCode)
        assertEquals(
            base.toString(),
            fresh.devices
                .single { it.oxcIp == oxcB }
                .takenAt
                .toString(),
        )
        val edgeFresh = fresh.edges.associateBy { it.groupA to it.groupB }
        assertEquals(3, edgeFresh.getValue("1" to "2").count, "旧值仍计入并单独标 staleCount")
        assertEquals(1, edgeFresh.getValue("1" to "2").staleCount)
        assertEquals(TopologyViewState.PARTIAL, fresh.state)

        // 超过 60 秒：B 不再贡献，不能把“未知”显示成 0 或“现场只剩 2 条”。
        val expired = viewAt(base.plusSeconds(61), bError = "timeout")
        assertEquals(DeviceStatus.UNAVAILABLE, expired.devices.single { it.oxcIp == oxcB }.status)
        assertTrue(
            expired.devices
                .single { it.oxcIp == oxcB }
                .arcs
                .isEmpty(),
        )
        assertEquals("timeout", expired.devices.single { it.oxcIp == oxcB }.errorCode)
        val edgeExpired = expired.edges.associateBy { it.groupA to it.groupB }
        assertEquals(2, edgeExpired.getValue("1" to "2").count)
        assertEquals(0, edgeExpired.getValue("1" to "2").staleCount)
        assertFalse(edgeExpired.containsKey("1" to "3"), "B 不可用后其独有边不显示")
        assertEquals(1, expired.coverage.fresh)
        assertEquals(1, expired.coverage.unavailable)
        assertEquals(2, expired.coverage.eligible)
        val allCoverage = expired.coverage.let { it.fresh + it.stale + it.unavailable + it.pending }
        assertEquals(expired.coverage.eligible, allCoverage)
    }

    @Test
    @DisplayName("状态机：PENDING/FRESH/STALE/UNAVAILABLE/NOT_APPLICABLE 边界与绑定失效")
    fun statusBoundaries() {
        val att = listOf(att(oxcA, 1, "1"))
        val success = LinksSuccess(base, emptyList(), emptyList())

        fun st(
            lastSuccess: LinksSuccess?,
            err: String? = null,
            binding: Boolean = false,
        ) = DeviceSnapshotState(att, lastSuccess, err, binding)
        assertEquals(
            DeviceStatus.PENDING,
            OxcTopologyStatus.compute(st(null), base, 20_000, 60_000),
        )
        assertEquals(
            DeviceStatus.UNAVAILABLE,
            OxcTopologyStatus.compute(st(null, "timeout"), base, 20_000, 60_000),
        )
        assertEquals(
            DeviceStatus.FRESH,
            OxcTopologyStatus.compute(st(success), base.plusMillis(20_000), 20_000, 60_000),
        )
        assertEquals(
            DeviceStatus.STALE,
            OxcTopologyStatus.compute(st(success), base.plusMillis(20_001), 20_000, 60_000),
        )
        assertEquals(
            DeviceStatus.UNAVAILABLE,
            OxcTopologyStatus.compute(st(success), base.plusMillis(60_001), 20_000, 60_000),
        )
        assertEquals(
            DeviceStatus.STALE,
            OxcTopologyStatus.compute(st(success, "timeout"), base.plusMillis(60_000), 20_000, 60_000),
        )
        assertEquals(
            DeviceStatus.UNAVAILABLE,
            OxcTopologyStatus.compute(st(success, "timeout"), base.plusMillis(60_001), 20_000, 60_000),
        )
        assertEquals(
            DeviceStatus.UNAVAILABLE,
            OxcTopologyStatus.compute(st(success, "trust_not_confirmed", true), base, 20_000, 60_000),
        )
        assertEquals(
            DeviceStatus.NOT_APPLICABLE,
            OxcTopologyStatus.compute(st(null).copy(attachments = emptyList()), base, 20_000, 60_000),
        )
    }

    @Test
    @DisplayName("视图级状态：全等待 LOADING、全失败 UNAVAILABLE、质量冲突 PARTIAL、全新鲜 READY")
    fun viewStates() {
        val topo = topology(listOf(att(oxcA, 1, "1"), att(oxcA, 5, "2"), att(oxcB, 1, "1"), att(oxcB, 5, "2")))

        fun build(perDevice: Map<String, DeviceViewInput>): TopologyView =
            OxcTopologyViewBuilder.build(
                topo,
                inputsFor(topo, perDevice),
                base,
                "boot",
                0,
                10_000,
                20_000,
                60_000,
                null,
            )
        val loading = build(mapOf(oxcA to input(null), oxcB to input(null)))
        assertEquals(TopologyViewState.LOADING, loading.state)
        assertEquals(2, loading.coverage.pending)

        val unavailable = build(mapOf(oxcA to input(null, "timeout"), oxcB to input(null, "not_managed", true)))
        assertEquals(TopologyViewState.UNAVAILABLE, unavailable.state)
        assertEquals(2, unavailable.coverage.unavailable)

        val warnLinks = listOf(link(1, 5), link(1, 9)) // 9 未映射 + 同源冲突
        val partial =
            build(
                mapOf(
                    oxcA to input(LinksSuccess(base, warnLinks, emptyList())),
                    oxcB to input(LinksSuccess(base, listOf(link(1, 5)), emptyList())),
                ),
            )
        assertEquals(TopologyViewState.PARTIAL, partial.state, "有质量冲突 → PARTIAL")
        assertTrue(
            partial.devices
                .single { it.oxcIp == oxcA }
                .qualityWarnings
                .isNotEmpty(),
        )

        val ready =
            build(
                mapOf(
                    oxcA to input(LinksSuccess(base, listOf(link(1, 5)), emptyList())),
                    oxcB to input(LinksSuccess(base, listOf(link(5, 1)), emptyList())),
                ),
            )
        assertEquals(TopologyViewState.READY, ready.state)
        assertEquals(2, ready.edges.single().count)
    }
}
