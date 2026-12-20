package com.oecm.southbound.parse

import com.oecm.southbound.model.OpticalPort
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * 单位归一化断言（§1.4-6 强制条款 / §5.5 第 1、2 类）。
 *
 * ⚠️ 单位错误是本项目【最隐蔽】的一类错误：
 *    0.1dBm 的叶子若漏了 /10，得到的值在语法上完全合法（就是个 double），
 *    只有在物理量级上才是荒谬的。134 dBm 的真机样本要过十个数量级才看得出来；
 *    而 60.0 这种值（衰减）即使不归一化也不像"明显错"，因为 60.0 在光功率量级里
 *    恰好是个合法值（无光的 -60.0）——这就是 §1.4-6 反例样本的杀伤力所在。
 *
 * ⚠️ 本组断言【需要 A 的实现】。A 未落地时整组跳过（skipped），不报失败。
 */
class UnitNormalizationTest {
    private fun parser(): NetconfXmlParser {
        val p = ParserFactory.parserOrNull()
        assumeTrue(
            p != null,
            "A 的 NetconfXmlParser 实现尚未落地，本组断言跳过。诊断：${ParserFactory.diagnosis()}",
        )
        return p!!
    }

    private fun parsePort(
        fixture: String,
        component: String,
    ): OpticalPort {
        val result = parser().parseComponents(Fixtures.read(fixture))
        val port = result.opticalPorts[component]
        assertNotNull(port, "应解析出 $component 的光口，实际 key 集合=${result.opticalPorts.keys}")
        return port!!
    }

    // ========================================================================
    // 第 2 类：阈值归一化（§5.5 点名样本 134.0 -> 13.4）
    // ========================================================================

    @Nested
    @DisplayName("阈值归一化：0.1dBm -> dBm（§5.5 第 2 类）")
    inner class ThresholdNormalization {
        @Test
        @DisplayName("PORT-1-1-1 的 134.0/0.0(0.1dBm) 必须归一化为 13.4/0.0 dBm —— 不是 134 dBm")
        fun `named sample normalizes to 13 point 4`() {
            val port = parsePort(Fixtures.PORT_1_1_1, "PORT-1-1-1")
            val alm = port.threshold("POWER_ALM")
            assertNotNull(alm, "应解析出 POWER_ALM 阈值，实际=${port.thresholds}")

            // ⚠️ 用容差而非精确值：13.4 无法用二进制浮点精确表示，
            //    这里刻意【不】写 assertEquals(13.4, x, 0.0)——那会把测试绑死在
            //    "某个特定 double" 上。容差 1e-9 既放过浮点表示误差，
            //    又能抓住"忘了归一化"（偏差 120.6）与"归一化了两次"（偏差 12.06）。
            assertEquals(
                13.4,
                alm!!.highDbm!!,
                Tolerance.DBM,
                "POWER_ALM high 必须是 13.4 dBm。若得到 134.0，是把 0.1dBm 当 dBm 直读了",
            )
            assertEquals(
                0.0,
                alm.lowDbm!!,
                Tolerance.DBM,
                "POWER_ALM low 必须是 0.0 dBm",
            )

            // 量级守卫：134 dBm 比整个光通信功率量级高约十个数量级，物理上不可能
            assertTrue(
                alm.highDbm!! < 40.0,
                "13.4 dBm 才是光模块 POWER_ALM 的合理量级；" +
                    "若实现按 dBm 直读会得到 134 dBm，物理上不可能存在（§1.4-6）",
            )
        }

        @Test
        @DisplayName("阈值归一化必须等价于 BigDecimal.movePointLeft(1) —— 逐位比对，非容差")
        fun `threshold uses exact movePointLeft`() {
            val port = parsePort(Fixtures.PORT_1_1_1, "PORT-1-1-1")
            val alm = port.threshold("POWER_ALM")!!

            // 从 fixture 原文独立算出期望值（不经被测代码），再逐位比对。
            // BigDecimal(raw).doubleValue() 与 movePointLeft(1).doubleValue() 相等，
            // 故这条断言实际上钉的是"值来源必须是文本"，而非"必须用某个 API"——
            // 真正的 API 级约束由 separatorSampleCatchesDoubleDivisionPath 承担。
            val expected = DbmNormalizer.toDbmDouble("134.0")
            assertEquals(
                BigDecimal(expected),
                BigDecimal(alm.highDbm!!),
                "归一化结果必须与 BigDecimal(原文).movePointLeft(1) 逐位一致",
            )
        }

        @Test
        @DisplayName("★ 分离器样本：已实测确认可区分的原始值能抓住「先转 Double 再除」的实现")
        fun `separatorSampleCatchesDoubleDivisionPath`() {
            val port = parsePort(Fixtures.PORT_1_1_2_SEPARATOR, "PORT-1-1-2")
            val alm = port.threshold("POWER_ALM")!!

            // 134.6 -> BigDecimal 精确得 13.46；先转 Double 再除得 13.459999999999999
            val canonical = DbmNormalizer.toDbmDouble("134.6")
            val naive = DbmNormalizer.naiveDoubleDivision("134.6")
            assertNotEquals(
                canonical,
                naive,
                "本样本的前提：两条路径必须产出不同的 double，否则它抓不到错实现",
            )

            assertEquals(
                BigDecimal(canonical),
                BigDecimal(alm.highDbm!!),
                "134.6 -> 13.46 必须是【精确】的 BigDecimal 结果。若得到 13.459999999999999，" +
                    "说明实现先转了 Double 再除 —— 这正是文档 §5.5 那条断言想抓、但用 134.0 抓不到的错误。" +
                    "（134.0 是 10 的整数倍，两条路径产出逐位相同的 double）",
            )

            // 负值分离器：-60.6 -> 精确的 -6.06；Double 路径给 -6.0600000000000005
            val low = alm.lowDbm!!
            assertEquals(
                BigDecimal(DbmNormalizer.toDbmDouble("-60.6")),
                BigDecimal(low),
                "-60.6 -> -6.06 必须是精确结果，不得带 Double 除法误差",
            )
            assertTrue(
                BigDecimal(naive).compareTo(BigDecimal("-6.06")) != 0,
                "若 Double 路径恰好也给出 -6.06，则本样本失去区分力，需换值",
            )
        }

        @Test
        @DisplayName("同一口的多个 thresholds 条目必须各自独立归一化（list key = threshold-type）")
        fun `each threshold entry normalized independently`() {
            val port = parsePort(Fixtures.PORT_1_1_2_SEPARATOR, "PORT-1-1-2")
            val alm = port.threshold("POWER_ALM")
            val fiberLoss = port.threshold("PORT_INFIBER_LOSS")

            assertNotNull(alm, "POWER_ALM 条目应存在")
            assertNotNull(fiberLoss, "PORT_INFIBER_LOSS 条目应存在")

            assertEquals(13.46, alm!!.highDbm!!, Tolerance.DBM)
            // -61.9 -> -6.19；-69.8 -> -6.98
            assertEquals(-6.19, fiberLoss!!.highDbm!!, Tolerance.DBM, "PORT_INFIBER_LOSS high 归一化错误")
            assertEquals(-6.98, fiberLoss.lowDbm!!, Tolerance.DBM, "PORT_INFIBER_LOSS low 归一化错误")
        }
    }

    // ========================================================================
    // 第 1 类：单位反例 —— 功率与衰减是两条互不通用的路径
    // ========================================================================

    @Nested
    @DisplayName("单位反例：功率 vs 衰减（§5.5 第 1 类 / §1.4-6）")
    inner class InverseSample {
        @Test
        @DisplayName("★ PORT-1-1-256：input-power=-60.0(dBm) 与 atten=60.0(0.1dBm) 数值相等但【不可通用】")
        fun `inverseSamplePinpointsTwoDistinctEntryPoints`() {
            val port = parsePort(Fixtures.PORT_1_1_256, "PORT-1-1-256")

            // ---- 路径 A：功率，单位【dBm】，【不】归一化 ----
            val input = port.inputPower
            assertNotNull(input, "input-power 叶存在，应解析出 OpticalPower（值为 -60.0 也是真实值）")
            assertEquals(
                -60.0,
                input!!.instant,
                Tolerance.DBM,
                "input-power 是 dBm，必须原样保留 -60.0。若得到 -6.0，说明对它误做了 /10 —— " +
                    "「无光」被抬到有光量级，检查项 3 会漏报全部无光口",
            )

            // ---- 路径 B：衰减，单位【0.1dBm】，【必须】归一化 ----
            assertEquals(
                6.0,
                port.infiberAbsoluteAttenDbm!!,
                Tolerance.DBM,
                "infiber-absolute-atten 是 0.1dBm，60.0 必须归一化为 6.0 dBm",
            )
            assertEquals(6.0, port.infiberRelativeAttenDbm!!, Tolerance.DBM)
            assertEquals(6.0, port.outfiberAbsoluteAttenDbm!!, Tolerance.DBM)
            assertEquals(6.0, port.outfiberRelativeAttenDbm!!, Tolerance.DBM)

            // ---- 核心断言：两条路径互不通用 ----
            //
            // 原始文本里两个数字都是 60.0（这是快照巧合），但解析后必须分道扬镳：
            //   功率 -60.0（未归一化） vs 衰减 6.0（归一化了）
            assertNotEquals(
                input.instant,
                port.infiberAbsoluteAttenDbm!!,
                Tolerance.DBM,
                "同一响应内 input-power(-60.0 dBm) 与 infiber-absolute-atten(6.0 dBm) " +
                    "是【不同物理量】，解析后【必须】不同。两者相等说明实现用了一个共用的解析入口 —— " +
                    "这正是 §1.4-6 禁止的「统一 parseDecimal 后比较」",
            )
            // 归一化之后的比值应恰为 -10：功率 -60.0 未归一化，衰减 60.0 归一化成 6.0。
            // 这条断言的价值在于：任何"两条路径被合并"的错法都会让比值塌成 -1 或 +1，
            // 而只有"各走各的路径"才会得到 -10。它同时锁定【符号】与【量级】。
            assertEquals(
                -10.0,
                input.instant / port.infiberAbsoluteAttenDbm!!,
                Tolerance.DBM,
                "比值必须是 -10（功率未归一化 -60.0 ÷ 衰减已归一化 6.0）。" +
                    "若对 input 也做了 /10、或对 atten 漏了 /10、或两者取了同一个解析入口，" +
                    "比值都会塌成 -1 或 +1 —— 这正是「两条路径互不通用」的可判定形式",
            )
        }

        @Test
        @DisplayName("反例样本自证：若对 input-power 也做 /10，就会与「无光」判据冲突")
        fun `applying attenuation path to power produces physically wrong value`() {
            val port = parsePort(Fixtures.PORT_1_1_256, "PORT-1-1-256")
            val input = port.inputPower!!.instant

            // 正确语义：-60.0 dBm 就是"无光"（§1.4-6 的物理下界形态）
            assertEquals(
                -60.0,
                input,
                Tolerance.DBM,
                "「无光」的表示就是 -60.0 dBm 这个【真实测量值】，不是 null、不是缺失",
            )
            // 错误实现会得到 -6.0，它会让检查项 3 认为"有光"从而漏报
            assertNotEquals(
                -6.0,
                input,
                Tolerance.DBM,
                "-6.0 是 /10 误用后的错误值。它会让无光口被判为有光，检查项 3 静默漏报",
            )
        }

        @Test
        @DisplayName("PORT-1-1-1 同构对照：input=6.0(有光) 而 output=-60.0(无光)，衰减同为 6.0 dBm")
        fun `businessPortShowsSameContainerDifferentUnits`() {
            val port = parsePort(Fixtures.PORT_1_1_1, "PORT-1-1-1")

            assertEquals(6.0, port.inputPower!!.instant, Tolerance.DBM, "input-power 是 dBm，6.0 原样保留")
            assertEquals(-60.0, port.outputPower!!.instant, Tolerance.DBM, "output-power 同理不归一化")
            assertEquals(
                6.0,
                port.infiberAbsoluteAttenDbm!!,
                Tolerance.DBM,
                "衰减叶同为 6.0 dBm —— 与 input-power 的 6.0 数值相同、单位路径不同，" +
                    "再次印证「数值相等属快照巧合」",
            )
        }
    }

    // ========================================================================
    // 温度：唯一的非 dBm 度量
    // ========================================================================

    @Test
    @DisplayName("温度是摄氏度、【不】参与归一化 —— 65.5 不得变成 6.55")
    fun `temperature is celsius and not normalized`() {
        val result = parser().parseComponents(Fixtures.read(Fixtures.BOARD_OCS_1_1))
        val board = result.components.firstOrNull { it.name == "OCS-1-1" }
        assertNotNull(board, "应解析出 OCS-1-1 组件")

        assertEquals(
            65.5,
            board!!.temperatureC!!,
            Tolerance.CELSIUS,
            "温度单位是摄氏度，必须原样保留 65.5。它是模型中唯一非 dBm 的度量（§13.2），" +
                "若误入归一化路径会变成 6.55",
        )
        assertNotEquals(6.55, board.temperatureC!!, Tolerance.CELSIUS, "6.55 是误做 /10 的标志")
    }

    @Test
    @DisplayName("interval 是纳秒且不做任何换算 —— 900000000000 必须原样保留")
    fun `interval nanos preserved`() {
        val port = parsePort(Fixtures.PORT_1_1_1, "PORT-1-1-1")
        assertEquals(
            900_000_000_000L,
            port.inputPower!!.intervalNanos,
            "interval 单位纳秒（900s = 15min），不得被当作 dBm 归一化或被换算成秒",
        )
    }
}
