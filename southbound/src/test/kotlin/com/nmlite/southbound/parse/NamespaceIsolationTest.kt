package com.nmlite.southbound.parse

import com.nmlite.southbound.model.ComponentType
import com.nmlite.southbound.model.MissingPathKey
import com.nmlite.southbound.model.OperStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * 命名空间隔离断言（契约约束 4 的直接证据）。
 *
 * ⚠️ 为什么单独一组（A 指出、Lead 采纳）：
 *    此前全部 fixture 的命名空间都是【正确】的，故一个"只按 local name 匹配"
 *    的实现能在既有断言下全部通过。契约约束 4（必须 ns + local name 双匹配）
 *    一直没有直接证据守护 —— 本组补上。
 *
 * 为什么这条在本项目特别重要：
 *    §1.4-6 的单位陷阱正源于【同一 state 容器内、不同 ns 的叶单位不同】：
 *      input-power     在 transport-line-common 下，单位 dBm
 *      *-atten         在 dc-oxc-interface 下，单位 0.1dBm
 *      thresholds      在 dc-oxc-interface 下，单位 0.1dBm
 *      link-state      在 dc-oxc-interface 下
 *    若按 local name 匹配，单位归属就与命名空间脱钩，"哪个叶该 ÷10"再也无从判断。
 *    即：命名空间匹配不是编码风格问题，它是单位正确性的前提。
 *
 * ⚠️ 本组断言需要 A 的实现，未落地时跳过。
 */
class NamespaceIsolationTest {

    private fun parser(): NetconfXmlParser {
        val p = ParserFactory.parserOrNull()
        assumeTrue(
            p != null,
            "A 的 NetconfXmlParser 实现尚未落地，本组断言跳过。诊断：${ParserFactory.diagnosis()}",
        )
        return p!!
    }

    @Test
    @DisplayName("★ 错误命名空间下的 output-power 必须被无视 -> null 且命中 missingPaths")
    fun `wrongNamespaceLeafIsIgnored`() {
        val result = parser().parseComponents(Fixtures.read(Fixtures.WRONG_NAMESPACE))
        val port = result.opticalPorts["PORT-1-1-400"]
        assertNotNull(port, "应解析出 PORT-1-1-400，实际=${result.opticalPorts.keys}")

        // 对照：正确 ns 的 input-power 必须照常读到
        assertEquals(
            6.0, port!!.inputPower!!.instant, Tolerance.DBM,
            "正确 ns（transport-line-common）下的 input-power 必须被读到",
        )

        // 核心：错误 ns（platform）下的 output-power 必须被无视
        assertNull(
            port.outputPower,
            "★ 错误 ns 下的 output-power 必须被【无视】。" +
                "若被读到 -60.0，说明实现只比 local name、没比命名空间 —— " +
                "而单位归属正是按命名空间划分的（§1.4-6），这会让单位判断整体失据",
        )
        assertTrue(
            MissingPathKey.of("PORT-1-1-400", LeafPath.OUTPUT_POWER) in result.missingPaths,
            "★ 该叶在正确 ns 下不存在 -> 必须命中 missingPaths。" +
                "实际=${result.missingPaths}",
        )
    }

    @Test
    @DisplayName("★ 同名叶两 ns 并存：只取【正确 ns】那份，且不取先出现的错的那份")
    fun `sameLocalNameInTwoNamespacesPicksCorrectOne`() {
        val result = parser().parseComponents(Fixtures.read(Fixtures.SAME_LOCAL_NAME_TWO_NS))
        val port = result.opticalPorts["PORT-1-1-401"]
        assertNotNull(port, "应解析出 PORT-1-1-401，实际=${result.opticalPorts.keys}")

        // 样本里错误 ns 的 input-power（99.0）刻意放在【前面】
        assertEquals(
            6.0, port!!.inputPower!!.instant, Tolerance.DBM,
            "★ 必须取【正确 ns】的 6.0。若得到 99.0，说明实现或只比 local name、" +
                "或取了第一个匹配的节点（错误 ns 那份在前）—— 两种错法都不抛异常，" +
                "只是让检查项 3 认为该口有强光",
        )
        assertFalse(
            kotlin.math.abs(port.inputPower!!.instant - 99.0) < Tolerance.DBM,
            "★ 99.0 是错误 ns 那份的值，必须判红",
        )

        // 正确 ns 的 output-power 照常读到
        assertEquals(-60.0, port.outputPower!!.instant, Tolerance.DBM)

        // 两个叶都【有】正确来源，故都不得命中缺失
        assertFalse(
            MissingPathKey.of("PORT-1-1-401", LeafPath.INPUT_POWER) in result.missingPaths,
            "正确 ns 的 input-power 存在，不得命中缺失",
        )
        assertFalse(
            MissingPathKey.of("PORT-1-1-401", LeafPath.OUTPUT_POWER) in result.missingPaths,
            "正确 ns 的 output-power 存在，不得命中缺失",
        )
    }

    @Test
    @DisplayName("错误 ns 的叶不得让【其它】叶的解析受牵连（link-state 仍走正确 ns）")
    fun `wrongNamespaceDoesNotDisturbSiblingLeaves`() {
        val result = parser().parseComponents(Fixtures.read(Fixtures.WRONG_NAMESPACE))
        val port = result.opticalPorts["PORT-1-1-400"]!!

        // link-state 在 dc-oxc-interface（正确）下，应被读到
        assertNotNull(
            port.linkState,
            "同一 state 容器内，正确 ns 的 link-state 必须照常解析 —— " +
                "错误 ns 的兄弟叶不得让整块 state 失效",
        )
    }
}

/**
 * 单板阈值位置回归断言（"有 thresholds、无 optical-port"）。
 *
 * ⚠️ 该组合是 A 实现里一个真 bug（recordOpticalPortAbsent 误记 config/thresholds）
 *    的发生条件，而此前全部 fixture 里该组合【不存在】，故 bug 复发也无人看守。
 */
class BoardThresholdRegressionTest {

    private fun parser(): NetconfXmlParser {
        val p = ParserFactory.parserOrNull()
        assumeTrue(
            p != null,
            "A 的 NetconfXmlParser 实现尚未落地，本组断言跳过。诊断：${ParserFactory.diagnosis()}",
        )
        return p!!
    }

    @Test
    @DisplayName("★ 板卡有 config/thresholds 但无 optical-port -> 不得误报 thresholds 缺失")
    fun `boardWithThresholdsButNoOpticalPort`() {
        val result = parser().parseComponents(
            Fixtures.read(Fixtures.BOARD_WITH_THRESHOLDS_NO_OPTICAL_PORT),
        )
        val board = result.components.firstOrNull { it.name == "OCS-1-2" }
        assertNotNull(board, "应解析出 OCS-1-2，实际=${result.components.map { it.name }}")

        // 板卡没有 optical-port 容器，故不进 opticalPorts 映射
        assertFalse(
            "OCS-1-2" in result.opticalPorts,
            "★ 板卡无 optical-port 容器，不得进 opticalPorts。实际=${result.opticalPorts.keys}",
        )

        // ★ 核心断言：thresholds 挂在 component/config 下，与 optical-port 是两棵子树
        assertFalse(
            MissingPathKey.of("OCS-1-2", LeafPath.THRESHOLDS) in result.missingPaths,
            "★ 该板卡 config 下【确有】thresholds，不得命中缺失。" +
                "若命中，说明实现把 thresholds 与 optical-port 的存在性绑在了一起 —— " +
                "那正是曾出现过的 bug：记录「整块光口缺席」时误记了 config/thresholds。 " +
                "实际=${result.missingPaths}",
        )
    }

    @Test
    @DisplayName("thresholds 解析不得依赖 optical-port 存在（二者是两棵子树）")
    fun `thresholdsParsingIndependentOfOpticalPort`() {
        val result = parser().parseComponents(
            Fixtures.read(Fixtures.BOARD_WITH_THRESHOLDS_NO_OPTICAL_PORT),
        )

        // 该组件无 opticalPorts 条目，但阈值仍应被解析出来。
        // 模型里 thresholds 字段落在 OpticalPort 上，而本组件没有 OpticalPort 对象 ——
        // 故这里断言的是【不误报缺失】这一可判定事实（阈值取值在无光口的组件上无处安放，
        // 属契约既有形态，不在本断言范围内）。
        assertFalse(
            "OCS-1-2" in result.opticalPorts,
            "前提：该组件确无 optical-port",
        )
        assertFalse(
            MissingPathKey.of("OCS-1-2", LeafPath.THRESHOLDS) in result.missingPaths,
            "thresholds 的存在性与 optical-port 无关：前者在 component/config 下，" +
                "后者是 component 的另一个子容器（§3 augment 路径）",
        )
    }
}

/**
 * laser-bias-current 的【不存在侧】（P0-3）。
 *
 * ⚠️ 既有 laser 断言全部针对 ST1 的【取值与不归一化】（5.3 而非 0.53），
 *    属"叶存在"侧。而 A 早先那版实现对 272 个业务口逐个误记 laser 缺失，
 *    若复发，此前一条断言都不会红。本组补上"不存在"侧，形成双向。
 */
class LaserBiasAbsenceTest {

    private fun parser(): NetconfXmlParser {
        val p = ParserFactory.parserOrNull()
        assumeTrue(
            p != null,
            "A 的 NetconfXmlParser 实现尚未落地，本组断言跳过。诊断=${ParserFactory.diagnosis()}",
        )
        return p!!
    }

    @Test
    @DisplayName("★ 业务口无 transceiver 容器 -> laserBiasCurrentMa == null 且【命中】missingPaths")
    fun `businessPortHasNoLaserBiasCurrent`() {
        val result = parser().parseComponents(Fixtures.read(Fixtures.PORT_1_1_1))
        val comp = result.components.first { it.name == "PORT-1-1-1" }

        assertNull(
            comp.laserBiasCurrentMa,
            "业务口没有 transceiver 容器，laserBiasCurrentMa 必须为 null",
        )
        assertTrue(
            MissingPathKey.of("PORT-1-1-1", LeafPath.LASER_BIAS_CURRENT) in result.missingPaths,
            "★ 叶不存在 -> 必须命中 missingPaths（与 MONT 无 output-power 同口径）。" +
                "实际=${result.missingPaths}",
        )
    }

    @Test
    @DisplayName("★ 双向对照：ST1 有值且不命中，业务口无值且命中 —— 证明不是「一律记缺失」")
    fun `laserPresenceAndAbsenceDiverge`() {
        val st1 = parser().parseComponents(Fixtures.read(Fixtures.PORT_1_11_ST1))
        val biz = parser().parseComponents(Fixtures.read(Fixtures.PORT_1_1_1))

        val st1Comp = st1.components.first { it.name == "PORT-1-11-ST1" }
        val bizComp = biz.components.first { it.name == "PORT-1-1-1" }

        // 存在侧：有值 + 不命中
        assertEquals(5.3, st1Comp.laserBiasCurrentMa!!, Tolerance.CELSIUS, "ST1 的 5.3 mA")
        assertFalse(
            MissingPathKey.of("PORT-1-11-ST1", LeafPath.LASER_BIAS_CURRENT) in st1.missingPaths,
            "★ ST1 有该叶，不得命中缺失 —— 若命中，说明实现【无条件】记缺失，" +
                "即 A 早先那版会污染 272 个业务口的噪声错法",
        )

        // 不存在侧：null + 命中
        assertNull(bizComp.laserBiasCurrentMa)
        assertTrue(
            MissingPathKey.of("PORT-1-1-1", LeafPath.LASER_BIAS_CURRENT) in biz.missingPaths,
            "业务口无该叶，必须命中",
        )

        // 二者必须分岔：一个"一律记缺失"或"一律不记"的实现，会让其中一条红
        val st1Missing = MissingPathKey.of("PORT-1-11-ST1", LeafPath.LASER_BIAS_CURRENT) in st1.missingPaths
        val bizMissing = MissingPathKey.of("PORT-1-1-1", LeafPath.LASER_BIAS_CURRENT) in biz.missingPaths
        assertTrue(
            st1Missing != bizMissing,
            "★ 存在/不存在两侧的结论必须相反。若一致，说明实现对该叶一律记（或一律不记）缺失，" +
                "两种都不会抛异常。实际 ST1记=$st1Missing 业务口记=$bizMissing",
        )
    }
}
