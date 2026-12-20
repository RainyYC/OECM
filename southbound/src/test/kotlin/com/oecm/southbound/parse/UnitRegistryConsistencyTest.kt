package com.oecm.southbound.parse

import com.oecm.southbound.model.UnitRegistry
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * 单位清单与解析器实现的一致性交叉检查。
 *
 * ⚠️ 为什么需要这组测试：
 *    [UnitRegistry]（模型侧）声明了「哪些叶需要 ÷10」，[LeafPaths]（解析侧）是
 *    解析器实际使用的路径常量。两者若脱节，单位清单就变成一份与实现无关的文档，
 *    而单位误归类恰恰是【静默】错误（判据常在同解，不报错只给错结论）。
 *
 *    所以这里不测「归一化算得对不对」（那由 fixtures 的数值断言覆盖），
 *    而是测「这两份清单是否指向同一批叶」——防止新增度量时只改一边。
 *
 * 本测试放在 southbound 模块：依赖方向是 southbound → southbound-model，
 * 模型侧无法反向引用 LeafPaths。
 */
class UnitRegistryConsistencyTest {
    /** 全部已建模的 0.1dBm 叶（须 ÷10）。取自 LeafPaths 的实际常量。 */
    private val modeledTenthDbm =
        mapOf(
            "config/thresholds/high-threshold-val" to LeafPaths.THRESHOLD_HIGH,
            "config/thresholds/low-threshold-val" to LeafPaths.THRESHOLD_LOW,
            "optical-port/state/infiber-absolute-atten" to LeafPaths.INFIBER_ABSOLUTE_ATTEN,
            "optical-port/state/infiber-relative-atten" to LeafPaths.INFIBER_RELATIVE_ATTEN,
            "optical-port/state/outfiber-absolute-atten" to LeafPaths.OUTFIBER_ABSOLUTE_ATTEN,
            "optical-port/state/outfiber-relative-atten" to LeafPaths.OUTFIBER_RELATIVE_ATTEN,
            "links/link/src-dst-absolute-atten" to LeafPaths.LINK_SRC_DST_ABS_ATTEN,
            "links/link/src-dst-relative-atten" to LeafPaths.LINK_SRC_DST_REL_ATTEN,
            "links/link/dst-src-absolute-atten" to LeafPaths.LINK_DST_SRC_ABS_ATTEN,
            "links/link/dst-src-relative-atten" to LeafPaths.LINK_DST_SRC_REL_ATTEN,
        )

    /** 全部已建模的 dBm 直读叶（不缩放）。 */
    private val modeledDbmDirect =
        mapOf(
            "optical-port/state/input-power" to LeafPaths.INPUT_POWER,
            "optical-port/state/output-power" to LeafPaths.OUTPUT_POWER,
        )

    /** 全部已建模的非 dBm 度量（不缩放）。 */
    private val modeledNonDbm =
        mapOf(
            "state/temperature/instant" to LeafPaths.STATE_TEMPERATURE,
            "transceiver/state/laser-bias-current" to LeafPaths.LASER_BIAS_CURRENT,
        )

    @Test
    @DisplayName("★ 单位清单的每个路径都必须与 LeafPaths 常量逐字一致")
    fun `registry paths match parser constants verbatim`() {
        for ((registryPath, parserPath) in modeledTenthDbm) {
            assertTrue(
                UnitRegistry.requiresTenthDivision(registryPath),
                "UnitRegistry.tenthDbm 缺少路径：$registryPath。" +
                    "该叶在解析器里编码为 \"$parserPath\"，两边必须同时登记，否则单位清单与实现脱节",
            )
            assertTrue(
                UnitRegistry.requiresTenthDivision(parserPath),
                "路径不一致：LeafPaths 常量是 \"$parserPath\"，" +
                    "而 UnitRegistry 登记的是 \"$registryPath\"。" +
                    "清单必须与实现逐字相同，否则它不是依据、只是文档",
            )
        }
    }

    @Test
    @DisplayName("★ dBm 直读的叶绝不能被登记为需 ÷10（否则功率被缩十倍）")
    fun `dBm direct leaves are not marked as tenth`() {
        for ((registryPath, parserPath) in modeledDbmDirect) {
            assertTrue(
                !UnitRegistry.requiresTenthDivision(registryPath) &&
                    !UnitRegistry.requiresTenthDivision(parserPath),
                "功率叶 $registryPath / $parserPath 属 dBm 直读，不得登记为 0.1dBm。" +
                    "误登记会让 input-power 被缩十倍，而判据若只比较大小关系则同解、无从发现",
            )
        }
    }

    @Test
    @DisplayName("★ 非 dBm 度量（℃ / mA）绝不能被登记为需 ÷10")
    fun `non dBm leaves are not marked as tenth`() {
        for ((registryPath, parserPath) in modeledNonDbm) {
            assertTrue(
                !UnitRegistry.requiresTenthDivision(registryPath) &&
                    !UnitRegistry.requiresTenthDivision(parserPath),
                "非 dBm 度量 $registryPath / $parserPath 不得登记为 0.1dBm。" +
                    "激光器电流判据是 >0，5.3mA 误缩为 0.53mA 仍 >0，任何判据都发现不了",
            )
        }
    }

    @Test
    @DisplayName("0.1dBm 与 dBm 两个集合必须不相交（同一叶不能既是又不是）")
    fun `tenth and direct sets are disjoint`() {
        val overlap = UnitRegistry.tenthDbm intersect UnitRegistry.dBmDirect
        assertTrue(overlap.isEmpty(), "同一叶同时出现在 0.1dBm 与 dBm 直读清单中：$overlap")
    }

    @Test
    @DisplayName("未登记的路径保守返回 false（不缩放）——漏登记会静默，故清单须完整")
    fun `unknown path defaults to no scaling`() {
        assertTrue(
            !UnitRegistry.requiresTenthDivision("optical-port/state/some-future-leaf"),
            "对未知路径应保守地不缩放；对未知量做除法比不做更危险",
        )
    }
}
