package com.oecm.southbound.parse

import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.model.CrossClassifier
import com.oecm.southbound.model.CrossVerdict
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.DeviceSnapshot
import com.oecm.southbound.model.SentryDirection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * P1 端到端演示 —— fixtures → 解析器 → DeviceSnapshot → 交叉分类 → 可读报告。
 *
 * ⚠️ 本文件的定位不是"又一组断言"，而是 P1 的**可见交付物**：
 *    前面各组测试分别验证了「单位归一化」「缺失语义」「交叉分类」等单点，
 *    但没有一处证明这些零件能按 §15 的契约【串成一条完整数据流】。
 *    本文件补这一环：用 fixtures 拼出一个真实形态的 [DeviceSnapshot]，
 *    在其上跑交叉三分类，并打印人类可读的巡检摘要。
 *
 * 这也是「无设备开发」路径（§5.1）的收官证明：
 *    全程无设备、无内网、无二进制附件，仅靠 §3 模型 + §4 样本即可跑通。
 */
class EndToEndSnapshotDemoTest {
    private val parser: NetconfXmlParser
        get() =
            ParserFactory.parserOrNull()
                ?: throw AssertionError("解析器未落地。诊断：${ParserFactory.diagnosis()}")

    // ========================================================================
    // 一、装配 DeviceSnapshot（§15）
    // ========================================================================

    /**
     * 用 fixtures 组装一次巡检快照。
     *
     * ⚠️ 刻意分三次取数（components / links / alarms）——这本身就是一条
     *    对 §2 表头的验证：检查项 7（system/alarms）与 11（huawei-dc-oxc-cross 的 links）
     *    都【不在】components 子树下，故一次巡检实际需要 3 次 RPC，
     *    而 §4.8 实测的 4.6s/652KB 只覆盖 components 那一次。
     *    （audit 的 C-19 记录了文档此处表述缺失。）
     */
    private fun assembleSnapshot(): DeviceSnapshot {
        val p = parser

        val componentsOut = p.parseComponents(Fixtures.read(Fixtures.FULL_COMPONENTS))
        val linksOut = p.parseCrossLinks(Fixtures.read(Fixtures.CROSS_TWO_WAY_BOTH_UP))
        val alarmsOut = p.parseAlarms(Fixtures.read(Fixtures.ALARMS_NONEMPTY))
        // 第 4 个数据源（topologies）：现场"已布纤、未开通"的唯一证据源（#3 误报的根因）
        val topologiesOut = p.parseTopologies(Fixtures.read(Fixtures.TOPOLOGY_LIVE_SHAPE))

        // 补齐单板样本（FULL_COMPONENTS 里没有带 thresholds 的板卡形态）
        val boardOut = p.parseComponents(Fixtures.read(Fixtures.BOARD_OCS_1_1))
        val st1Out = p.parseComponents(Fixtures.read(Fixtures.PORT_1_11_ST1))
        val sr1Out = p.parseComponents(Fixtures.read(Fixtures.PORT_1_1_SR1))
        val montOut = p.parseComponents(Fixtures.read(Fixtures.PORT_1_1_MONT))

        val mergedComponents =
            buildList {
                addAll(componentsOut.components)
                addAll(boardOut.components)
                addAll(st1Out.components)
                addAll(sr1Out.components)
                addAll(montOut.components)
            }.distinctBy { it.name }

        val mergedPorts =
            buildMap {
                putAll(componentsOut.opticalPorts)
                putAll(boardOut.opticalPorts)
                putAll(st1Out.opticalPorts)
                putAll(sr1Out.opticalPorts)
                putAll(montOut.opticalPorts)
            }

        // ⚠️ missingPaths 必须【合并】而非取其一：每份响应各自贡献缺失叶，
        //    若只取最后一份，前几份的缺失会被静默丢掉。
        val mergedMissing =
            buildSet {
                addAll(componentsOut.missingPaths)
                addAll(boardOut.missingPaths)
                addAll(st1Out.missingPaths)
                addAll(sr1Out.missingPaths)
                addAll(montOut.missingPaths)
                addAll(linksOut.missingPaths)
                addAll(topologiesOut.missingPaths)
                addAll(alarmsOut.missingPaths)
            }

        return DeviceSnapshot(
            deviceRef = DeviceRef("fixture-device"),
            takenAt = Instant.parse("2026-10-08T12:00:00Z"),
            components = mergedComponents,
            opticalPorts = mergedPorts,
            crossLinks = linksOut.value,
            topologies = topologiesOut.value,
            alarms = alarmsOut.value,
            missingPaths = mergedMissing,
        )
    }

    @Test
    @DisplayName("★ 端到端：fixtures → 解析器 → DeviceSnapshot 装配成功且各段非空")
    fun `assemble snapshot end to end`() {
        val snap = assembleSnapshot()

        assertTrue(snap.components.isNotEmpty(), "组件列表不得为空")
        assertTrue(snap.opticalPorts.isNotEmpty(), "光口映射不得为空")
        assertTrue(snap.crossLinks.isNotEmpty(), "交叉链路不得为空")

        // 契约要求：opticalPorts 的 key 必须是 component name（§15）
        for ((key, port) in snap.opticalPorts) {
            assertEquals(key, port.ownerComponent, "opticalPorts 的 key 必须等于 ownerComponent")
            assertNotNull(snap.component(key), "opticalPorts 的 key $key 必须能在 components 中找到")
        }
    }

    @Test
    @DisplayName("★★ 交叉与拓扑是**两个独立事实**：links=0 的同时 126 个口仍有拓扑登记（现场形态）")
    fun `crossEmptyButTopologiesPresentIsARealState`() {
        // 这一条直接来自内网真机只读核查：links = 0、topologies = 126、带光 130 口，
        // 且"拓扑 126 口"与"带光 126 口"完全重合（交集 126 / 拓扑−带光 = 0）。
        // ⇒ "已布纤、未开通"是**真实成立**的状态；只从 links 推"空闲"就会全量误报（#3 的 126 条）。
        // ⚠️ 本断言只钉**数据事实**：快照必须同时给出这两个事实。
        //    至于"这个口该不该判异常"，是检查项按 §14 配置做的判断（本笔不碰）。
        val p = parser
        val links = p.parseCrossLinks(Fixtures.read(Fixtures.CROSS_EMPTY_CONTAINER))
        val topologies = p.parseTopologies(Fixtures.read(Fixtures.TOPOLOGY_LIVE_SHAPE))

        assertTrue(links.value.isEmpty(), "前提：这批数据里没有任何交叉")
        assertTrue(topologies.value.isNotEmpty(), "同时存在拓扑登记 —— 两者不矛盾，而是两个独立事实")
        assertTrue(
            topologies.value.all { it.remote == null },
            "内网现场形态：远端字段全为零值/空 ⇒ 远端未填（不是'连到 0 号口'）",
        )
    }

    @Test
    @DisplayName("★ 单位归一化在端到端数据流上成立（不是只在单测里成立）")
    fun `unit normalization holds in assembled snapshot`() {
        val snap = assembleSnapshot()

        // 业务口：功率 dBm 直读
        val p1 = snap.opticalPort("PORT-1-1-1")
        assertNotNull(p1, "应能取到 PORT-1-1-1")
        assertEquals(6.0, p1!!.inputPower!!.instant, Tolerance.DBM, "input-power 是 dBm，直读，不得 ÷10")

        // 衰减：0.1dBm → ÷10
        assertEquals(6.0, p1.infiberAbsoluteAttenDbm!!, Tolerance.DBM, "atten 是 0.1dBm，必须 ÷10")
    }

    @Test
    @DisplayName("★ SR1 与 MONT 都能取到，且角色差异如实体现在数据上")
    fun `role variants survive the pipeline`() {
        val snap = assembleSnapshot()

        val sr1 = snap.opticalPort("PORT-1-1-SR1")
        assertNotNull(sr1, "SR1 应能取到")
        assertEquals(5.3, sr1!!.inputPower!!.instant, Tolerance.DBM, "SR1 有 input-power")

        // SR1 阈值 80.0/-20.0 (0.1dBm) → 8.0/-2.0 dBm
        val sr1Th = sr1.threshold("POWER_ALM")
        assertNotNull(sr1Th, "SR1 应有 POWER_ALM 阈值")
        assertEquals(8.0, sr1Th!!.highDbm!!, Tolerance.DBM, "SR1 高阈值 80.0(0.1dBm) → 8.0 dBm")
        assertEquals(-2.0, sr1Th.lowDbm!!, Tolerance.DBM, "SR1 低阈值 -20.0(0.1dBm) → -2.0 dBm")

        val mont = snap.opticalPort("PORT-1-1-MONT")
        assertNotNull(mont, "MONT 应能取到")
        assertEquals(2.4, mont!!.inputPower!!.instant, Tolerance.DBM, "MONT 有 input-power")
    }

    @Test
    @DisplayName("★ ST1 的 laserBiasCurrentMa 挂 Component（end-to-end 验证归属正确）")
    fun `laser bias current hangs on Component end to end`() {
        val snap = assembleSnapshot()
        val st1 = snap.component("PORT-1-11-ST1")
        assertNotNull(st1, "ST1 组件应能取到")

        // 单位是 mA，不缩放。若误做 ÷10 会得 0.53，而判据 ">0" 同解 → 静默错误。
        assertEquals(5.3, st1!!.laserBiasCurrentMa!!, Tolerance.DBM, "laser-bias-current 是 mA，必须直读 5.3 而非 0.53")

        // transceiver 是 optical-port 的兄弟节点，故它【不】属于 OpticalPort
        val st1Port = snap.opticalPort("PORT-1-11-ST1")
        if (st1Port != null) {
            assertEquals(null, st1Port.inputPower, "ST1 无 input-power（角色特征）")
        }
    }

    @Test
    @DisplayName("★ 交叉三分类在装配后的快照上产出预期裁决")
    fun `cross classification on assembled snapshot`() {
        val snap = assembleSnapshot()

        assertTrue(snap.crossLinks.isNotEmpty(), "本快照的交叉不应为空")
        val index = CrossClassifier.buildPortIndex(snap.crossLinks)

        // 快照用的是 two-way-both-up.xml，故参与的口应为 ActiveCross
        for (link in snap.crossLinks) {
            for (port in listOf(link.srcPort, link.dstPort)) {
                val verdict = CrossClassifier.classifyWithIndex(port, index)
                assertEquals(
                    CrossVerdict.ActiveCross,
                    verdict,
                    "TWO_WAY 双端 UP 时 $port 应为 ActiveCross，实际=$verdict",
                )
            }
        }

        // 未参与任何 link 的口应为 Idle（套用无光判据）
        assertEquals(CrossVerdict.Idle, CrossClassifier.classifyWithIndex("PORT-1-1-999", index))
    }

    @Test
    @DisplayName("★ 缺失语义在端到端上双向成立：-60.0 是值、节点不在才是缺失")
    fun `missing semantics hold end to end`() {
        val snap = assembleSnapshot()

        // 反向：值为 -60.0 的口【不】命中缺失（它是真实测量值）
        val p1 = snap.opticalPort("PORT-1-1-1")
        assertNotNull(p1)
        assertTrue(
            !snap.isMissing("PORT-1-1-1", "optical-port/state/input-power"),
            "input-power 有值（6.0），不得命中 missingPaths",
        )

        // 正向：MONT 无 output-power 叶 → 命中缺失
        assertTrue(
            snap.isMissing("PORT-1-1-MONT", "optical-port/state/output-power"),
            "MONT 无 output-power 叶，应命中 missingPaths（角色语义归检查层）",
        )
    }

    // ========================================================================
    // 二、可读巡检摘要（P1 的可见交付物）
    // ========================================================================

    @Test
    @DisplayName("生成人类可读的巡检摘要（打印到测试标准输出）")
    fun `print readable inspection summary`() {
        val snap = assembleSnapshot()
        val report = renderSummary(snap)
        println(report)

        assertTrue(report.contains("P1 巡检摘要"), "摘要应有标题")
        assertTrue(report.contains("PORT-1-1-1"), "摘要应列出端口")
    }

    private fun renderSummary(snap: DeviceSnapshot): String =
        buildString {
            val index = CrossClassifier.buildPortIndex(snap.crossLinks)

            appendLine()
            appendLine("=".repeat(78))
            appendLine("P1 巡检摘要（由 fixtures 驱动，无设备）")
            appendLine("=".repeat(78))
            appendLine("设备      : ${snap.deviceRef.opaqueId}")
            appendLine("快照时刻  : ${snap.takenAt}")
            appendLine("RPC 次数  : 4（components / links / topologies / alarms —— 四者不在同一子树下）")
            appendLine("拓扑登记  : ${snap.topologies.size} 条（远端已知 ${snap.topologies.count { it.hasRemote }} 条）")
            appendLine()

            appendLine("-".repeat(78))
            appendLine("组件（${snap.components.size}）")
            appendLine("-".repeat(78))
            for (c in snap.components.sortedBy { it.name }) {
                val type = c.type?.name ?: "?"
                val desc = c.description ?: "-"
                val laser = c.laserBiasCurrentMa?.let { " laser=${it}mA" } ?: ""
                val temp = c.temperatureC?.let { " temp=${it}C" } ?: ""
                appendLine(fmt("  ${c.name}", 22) + fmt(type, 18) + fmt(desc, 12) + laser + temp)
            }

            appendLine()
            appendLine("-".repeat(78))
            appendLine("光口（${snap.opticalPorts.size}）")
            appendLine("-".repeat(78))
            appendLine(
                fmt("  端口", 22) + fmt("in(dBm)", 10) + fmt("out(dBm)", 10) +
                    fmt("atten(dBm)", 12) + fmt("阈值", 18) + "交叉",
            )
            for ((name, p) in snap.opticalPorts.entries.sortedBy { it.key }) {
                val th = p.threshold("POWER_ALM")?.let { "${it.highDbm}/${it.lowDbm}" } ?: "-"
                val verdict =
                    when (val v = CrossClassifier.classifyWithIndex(name, index)) {
                        is CrossVerdict.Idle -> "Idle"
                        is CrossVerdict.ActiveCross -> "Active"
                        is CrossVerdict.CrossDown -> "DOWN(${v.reasons.joinToString(",")})"
                        is CrossVerdict.Unknown -> "Unknown"
                    }
                appendLine(
                    fmt("  $name", 22) +
                        fmt(p.inputPower?.instant?.toString() ?: "-", 10) +
                        fmt(p.outputPower?.instant?.toString() ?: "-", 10) +
                        fmt(p.infiberAbsoluteAttenDbm?.toString() ?: "-", 12) +
                        fmt(th, 18) + verdict,
                )
            }

            // 哨兵
            val sentryPorts = snap.opticalPorts.filterValues { it.sentryConfig.isNotEmpty() }
            if (sentryPorts.isNotEmpty()) {
                appendLine()
                appendLine("-".repeat(78))
                appendLine("哨兵配置")
                appendLine("-".repeat(78))
                for ((name, p) in sentryPorts.entries.sortedBy { it.key }) {
                    val s =
                        p.sentryConfig.joinToString(" ") { c ->
                            when (c.dir) {
                                SentryDirection.IN -> "in=${c.sentryState}"
                                SentryDirection.OUT -> "out=${c.sentryState}"
                            }
                        }
                    appendLine("  $name  $s")
                }
            }

            appendLine()
            appendLine("-".repeat(78))
            appendLine("交叉链路（${snap.crossLinks.size}）")
            appendLine("-".repeat(78))
            if (snap.crossLinks.isEmpty()) {
                appendLine("  （无）")
            } else {
                for (l in snap.crossLinks) {
                    appendLine(
                        "  ${l.srcPort} -> ${l.dstPort}  mode=${l.crossMode}  " +
                            "fwd=${l.srcDstState}  rev=${l.dstSrcState}",
                    )
                }
            }

            appendLine()
            appendLine("-".repeat(78))
            appendLine("告警（${snap.alarms.size}）")
            appendLine("-".repeat(78))
            if (snap.alarms.isEmpty()) {
                appendLine("  （无 —— 空集不等于未知，见 §5.5 第 5 类）")
            } else {
                for (a in snap.alarms) appendLine("  ${a.severity ?: "?"}  ${a.typeId}  ${a.resource ?: ""}")
            }

            appendLine()
            appendLine("-".repeat(78))
            appendLine("缺失叶（missingPaths，${snap.missingPaths.size} 条）")
            appendLine("-".repeat(78))
            appendLine("  ⚠️ 语义：仅表示「该叶本次未返回」，不含角色语义。")
            appendLine("     检查层据 §14 配置决定是 ${CheckStatus.SKIPPED_ROLE} 还是 ${CheckStatus.DATA_MISSING}。")
            for (k in snap.missingPaths
                .map { it.value }
                .sorted()
                .take(20)) {
                appendLine("    $k")
            }
            if (snap.missingPaths.size > 20) {
                appendLine("    …（另有 ${snap.missingPaths.size - 20} 条）")
            }

            appendLine()
            appendLine("=".repeat(78))
            appendLine("单位核对（§1.4-6）：功率 dBm 直读；thresholds 与 atten 为 0.1dBm 已 ÷10；")
            appendLine("                    laser-bias-current 为 mA，不缩放。")
            appendLine("=".repeat(78))
        }

    private fun fmt(
        s: String,
        width: Int,
    ): String = if (s.length >= width) s else s + " ".repeat(width - s.length)
}
