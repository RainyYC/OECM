package com.oecm.southbound.parse

import com.oecm.southbound.model.MissingPathKey
import com.oecm.southbound.model.OpticalPort
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * 端口角色变体断言（§5.5 第 3 类：「此前遗漏」的一组）。
 *
 * ⚠️ 为什么这一组单独存在：
 *    §1.3 的角色表早就写明了 SR1/MON/MONT/MONR 的阈值与"纯接收"特征，
 *    但这些值【此前只在文档表格里出现，未进任何 fixture】。
 *    后果是：只写业务口样本时，「SR/MON 口没有 output/properties/sentry」
 *    这条事实没有任何断言覆盖，实现者漏掉它【不会红】。
 *
 *    而这一组正好覆盖三类端口角色 × 三组不同阈值：
 *      业务口 134.0/0.0 -> 13.4/0.0      （port-1-1-1）
 *      SR1    80.0/-20.0 -> 8.0/-2.0     （本组）
 *      MON    50.0/-70.0 -> 5.0/-7.0     （本组）
 *    任何把阈值硬编码成单组值的实现，都会被这三组样本之一抓住。
 *
 * ⚠️ 本组断言需要 A 的实现，未落地时跳过。
 */
class PortRoleVariantTest {
    private fun parser(): NetconfXmlParser {
        val p = ParserFactory.parserOrNull()
        assumeTrue(
            p != null,
            "A 的 NetconfXmlParser 实现尚未落地，本组断言跳过。诊断：${ParserFactory.diagnosis()}",
        )
        return p!!
    }

    private fun port(
        fixture: String,
        name: String,
    ): OpticalPort {
        val result = parser().parseComponents(Fixtures.read(fixture))
        val p = result.opticalPorts[name]
        assertNotNull(p, "应解析出 $name 的光口，实际 key 集合=${result.opticalPorts.keys}")
        return p!!
    }

    // ========================================================================
    // SR1：哨兵接收口
    // ========================================================================

    @Test
    @DisplayName("SR1 阈值 80.0/-20.0(0.1dBm) -> 8.0/-2.0 dBm，且仅 input-power(5.3)")
    fun `sentryReceiverRole`() {
        val p = port(Fixtures.PORT_1_1_SR1, "PORT-1-1-SR1")

        val alm = p.threshold("POWER_ALM")
        assertNotNull(alm, "SR1 应有 POWER_ALM 阈值")
        assertEquals(8.0, alm!!.highDbm!!, Tolerance.DBM, "SR1 high 应为 8.0 dBm（80.0 归一化）")
        assertEquals(
            -2.0,
            alm.lowDbm!!,
            Tolerance.DBM,
            "SR1 low 应为 -2.0 dBm（-20.0 归一化）。负值必须保持符号 —— " +
                "若得到 2.0，说明归一化过程丢了负号（如用了 abs 或取模）",
        )

        assertEquals(
            5.3,
            p.inputPower!!.instant,
            Tolerance.DBM,
            "SR1 仅 input-power = 5.3 dBm。【关键】它是 dBm，不得被 /10 成 0.53",
        )

        // ---- 纯接收口：这些字段【必须】为 null（角色本就没有该叶） ----
        assertNull(p.outputPower, "SR1 是纯接收口，不得有 output-power")
        assertTrue(
            p.sentryConfig.isEmpty(),
            "SR1 无 sentry-config（§1.3 实测）。实际=${p.sentryConfig}",
        )
    }

    @Test
    @DisplayName("SR1 与业务口的阈值【必须不同】—— 钉死硬编码阈值的实现")
    fun `sr1ThresholdsDifferFromBusinessPort`() {
        val sr1 = port(Fixtures.PORT_1_1_SR1, "PORT-1-1-SR1")
        val biz = port(Fixtures.PORT_1_1_1, "PORT-1-1-1")

        val sr1High = sr1.threshold("POWER_ALM")!!.highDbm!!
        val bizHigh = biz.threshold("POWER_ALM")!!.highDbm!!
        assertTrue(
            sr1High != bizHigh,
            "SR1($sr1High) 与业务口($bizHigh) 的 POWER_ALM high 必须不同：80.0 vs 134.0。 " +
                "相等说明阈值被硬编码成同一组，或解析时串了口",
        )
        assertEquals(8.0, sr1High, Tolerance.DBM)
        assertEquals(13.4, bizHigh, Tolerance.DBM)
    }

    // ========================================================================
    // MON：监控口
    // ========================================================================

    @Test
    @DisplayName("MON 阈值 50.0/-70.0(0.1dBm) -> 5.0/-7.0 dBm，且仅 input-power(2.4)")
    fun `monitorRole`() {
        val p = port(Fixtures.PORT_1_1_MONT, "PORT-1-1-MONT")

        val alm = p.threshold("POWER_ALM")
        assertNotNull(alm, "MONT 应有 POWER_ALM 阈值")
        assertEquals(5.0, alm!!.highDbm!!, Tolerance.DBM, "MON high 应为 5.0 dBm（50.0 归一化）")
        assertEquals(-7.0, alm.lowDbm!!, Tolerance.DBM, "MON low 应为 -7.0 dBm（-70.0 归一化）")

        assertEquals(
            2.4,
            p.inputPower!!.instant,
            Tolerance.DBM,
            "MONT 仅 input-power = 2.4 dBm（dBm，不归一化）",
        )
    }

    @Test
    @DisplayName("★ MONT/MONR 无 output-power / sentry，且这些缺席【命中】missingPaths（角色语义归检查层）")
    fun `monitorAndMontHaveNoOutputPropertiesOrSentry`() {
        for ((fixture, name, expectedInput) in listOf(
            Triple(Fixtures.PORT_1_1_MONT, "PORT-1-1-MONT", 2.4),
            Triple(Fixtures.PORT_1_1_MONR, "PORT-1-1-MONR", 3.4),
        )) {
            val result = parser().parseComponents(Fixtures.read(fixture))
            val p = result.opticalPorts[name]!!

            assertNull(p.outputPower, "$name 不得有 output-power（纯接收口，§1.3）")
            assertTrue(
                p.sentryConfig.isEmpty(),
                "$name 不得有 sentry-config，实际=${p.sentryConfig}",
            )
            assertEquals(
                expectedInput,
                p.inputPower!!.instant,
                Tolerance.DBM,
                "$name 的 input-power 应为 $expectedInput dBm",
            )

            // ⚠️ 统一口径（Lead 已裁决）：这些叶缺席 → 解析层【如实记入】missingPaths。
            //    "$name 是纯接收口、本就没有 output-power" 属【角色语义】，
            //    解析层要产出该结论就只能按端口名推断角色 —— §15 红线 5 明令禁止。
            //    角色维度由检查层查 §14 配置判定（SKIPPED_ROLE / DATA_MISSING）。
            //    这里断言"命中"，钉的是解析层【不越权判角色】；
            //    若哪天有人把解析层改成"识别 MON 角色后不记缺失"，本断言会立刻红。
            assertTrue(
                MissingPathKey.of(name, LeafPath.OUTPUT_POWER) in result.missingPaths,
                "$name 无 output-power 叶 -> 必须命中 missingPaths（解析层只表达「本次未返回」）。" +
                    "实际=${result.missingPaths}",
            )
            assertTrue(
                MissingPathKey.of(name, LeafPath.SENTRY_CONFIG) in result.missingPaths,
                "$name 无 sentry-config -> 必须命中 missingPaths。实际=${result.missingPaths}",
            )
            assertFalse(
                MissingPathKey.of(name, LeafPath.INPUT_POWER) in result.missingPaths,
                "$name 的 input-power 本次有返回，不得命中",
            )
        }
    }

    @Test
    @DisplayName("MONT 与 MONR 阈值相同但功率不同 —— 钉死「两个口读到同一个值」的索引错误")
    fun `montAndMonrShareThresholdsButNotPower`() {
        val mont = port(Fixtures.PORT_1_1_MONT, "PORT-1-1-MONT")
        val monr = port(Fixtures.PORT_1_1_MONR, "PORT-1-1-MONR")

        assertEquals(
            mont.threshold("POWER_ALM")!!.highDbm,
            monr.threshold("POWER_ALM")!!.highDbm,
            "MONT/MONR 阈值相同（都是 50.0）",
        )
        assertTrue(
            mont.inputPower!!.instant != monr.inputPower!!.instant,
            "MONT(2.4) 与 MONR(3.4) 的 input-power 必须不同。 " +
                "相等说明解析时按角色而非按组件名索引，两个口取到了同一个值",
        )
    }

    // ========================================================================
    // 三组阈值共存
    // ========================================================================

    @Test
    @DisplayName("三组阈值必须各不相同：业务口 13.4 / SR1 8.0 / MON 5.0")
    fun `threeRoleThresholdsAreDistinct`() {
        val biz = port(Fixtures.PORT_1_1_1, "PORT-1-1-1").threshold("POWER_ALM")!!.highDbm!!
        val sr1 = port(Fixtures.PORT_1_1_SR1, "PORT-1-1-SR1").threshold("POWER_ALM")!!.highDbm!!
        val mon = port(Fixtures.PORT_1_1_MONT, "PORT-1-1-MONT").threshold("POWER_ALM")!!.highDbm!!

        assertEquals(13.4, biz, Tolerance.DBM)
        assertEquals(8.0, sr1, Tolerance.DBM)
        assertEquals(5.0, mon, Tolerance.DBM)
        assertEquals(
            3,
            setOf(biz, sr1, mon).size,
            "三组阈值必须互不相同（134.0/80.0/50.0 归一化后为 13.4/8.0/5.0）。 " +
                "若出现重复，说明阈值被硬编码或在解析中串了口",
        )
    }
}
