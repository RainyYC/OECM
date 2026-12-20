package com.oecm.southbound.parse

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * fixtures 自身的完整性测试 —— 【不依赖 A 的实现】，现在就该全绿。
 *
 * ⚠️ 这组测试不调用解析器，只检查样本文件本身。它的价值在于：
 *    把「样本对不对」与「实现对不对」分成两层。当 UnitNormalizationTest 红了，
 *    这组全绿就能立刻排除「是样本写错了」这一可能，省掉一轮排查。
 *
 *    同时它把 fixtures 当【交付物】来验收：XML 必须良构、七类必须齐备、
 *    分离器样本必须真的有区分力（这条最关键，见下）。
 */
class FixtureIntegrityTest {
    @Test
    @DisplayName("§5.5 七类 fixtures 全部存在且能从 classpath 读到")
    fun `all seven fixture classes present`() {
        val missing =
            Fixtures.ALL.filter { path ->
                runCatching { Fixtures.read(path) }.isFailure
            }
        assertTrue(missing.isEmpty(), "以下 fixture 读不到：$missing")
        assertTrue(
            Fixtures.ALL.size >= 20,
            "§5.5 七类 fixtures 的样本数不应少于 20，实际=${Fixtures.ALL.size}",
        )
    }

    @Test
    @DisplayName("全部样本均为良构 XML —— 畸形样本除外，且它必须真的畸形")
    fun `all fixtures well formed except intended malformed`() {
        for (path in Fixtures.ALL) {
            val xml = Fixtures.read(path)
            assertTrue(isWellFormed(xml), "fixture 不是良构 XML：$path")
        }
        // 反例必须真的畸形，否则 RpcErrorTest 的"抛异常"断言会因为样本碰巧合法而失去意义
        assertNotNull(Fixtures.read(Fixtures.RPC_MALFORMED))
        assertFalse(
            isWellFormed(Fixtures.read(Fixtures.RPC_MALFORMED)),
            "malformed-xml.xml 必须真的是畸形 XML（标签未闭合），否则该断言没有意义",
        )
    }

    @Test
    @DisplayName("样本必须【显式】写命名空间 —— §1.4-6 的单位陷阱正源于同一容器内不同 ns")
    fun `fixtures declare namespaces explicitly`() {
        // 关键样本：功率叶（transport-line-common）与衰减叶（dc-oxc-interface）
        // 同处一个 <state> 容器内，若靠"继承"写 ns，这个陷阱就被样本本身掩盖了
        val p1 = XmlProbe.stripComments(Fixtures.read(Fixtures.PORT_1_1_1))
        assertTrue(
            p1.contains("xmlns=\"http://openconfig.net/yang/transport-line-common\""),
            "optical-port 容器必须显式声明 transport-line-common 命名空间",
        )
        assertTrue(
            p1.contains("xmlns=\"urn:huawei:params:xml:ns:yang:dc-oxc-interface\""),
            "衰减叶与 thresholds 必须显式声明 dc-oxc-interface 命名空间（否则单位陷阱不可复现）",
        )
        assertTrue(
            XmlProbe
                .stripComments(Fixtures.read(Fixtures.PORT_1_11_ST1))
                .contains("xmlns=\"http://openconfig.net/yang/platform/transceiver\""),
            "ST1 的 laser-bias-current 必须显式声明 transceiver 命名空间",
        )
        assertTrue(
            XmlProbe
                .stripComments(Fixtures.read(Fixtures.CROSS_TWO_WAY_BOTH_UP))
                .contains("xmlns=\"urn:huawei:params:xml:ns:yang:oxc-cross\""),
            "links 必须显式声明 oxc-cross 命名空间",
        )
    }

    @Nested
    @DisplayName("★ 分离器样本的【区分力】必须被证明，而不是被假定")
    inner class SeparatorPower {
        @Test
        @DisplayName("134.0 样本【抓不到】Double 除法路径 —— 这是文档 §5.5 的理由错误之处")
        fun `named sample cannot distinguish double path`() {
            val raw =
                XmlProbe.leafText(
                    Fixtures.read(Fixtures.PORT_1_1_1),
                    "urn:huawei:params:xml:ns:yang:dc-oxc-interface",
                    "high-threshold-val",
                )!!
            assertEquals("134.0", raw, "§5.5 点名的样本原始值应为 134.0")

            val canonical = DbmNormalizer.toDbmDouble(raw)
            val naive = DbmNormalizer.naiveDoubleDivision(raw)

            // 断言的是【无法区分】这个事实本身。若某天它变了（JDK 改了舍入），
            // 本测试会红 —— 那正是我们想知道的事，因为注释里的说明会因此过期。
            assertTrue(
                canonical == naive,
                "134.0 是 10 的整数倍，两条路径应产出逐位相同的 double；" +
                    "若这里红了，说明前提变了，注释与文档需同步更新（canonical=$canonical naive=$naive）",
            )
            assertEquals(13.4, canonical, 0.0, "134.0 -> 13.4 的量级必须正确（不是 134 dBm）")
        }

        @Test
        @DisplayName("★ 分离器样本确实能区分两条路径 —— 否则「必须走 BigDecimal」这条断言等于没测")
        fun `separator sample really distinguishes the two paths`() {
            val xml = Fixtures.read(Fixtures.PORT_1_1_2_SEPARATOR)
            val raws =
                XmlProbe.leafTexts(
                    xml,
                    "urn:huawei:params:xml:ns:yang:dc-oxc-interface",
                    "high-threshold-val",
                )
            assertTrue(raws.isNotEmpty(), "分离器样本必须含 high-threshold-val")

            for (raw in raws) {
                val canonical = DbmNormalizer.toDbmDouble(raw)
                val naive = DbmNormalizer.naiveDoubleDivision(raw)
                assertTrue(
                    canonical != naive,
                    "分离器样本 $raw 的两条路径产出相同 double（$canonical），" +
                        "它【无法】钉死「先转 Double 再除」这个错实现。" +
                        "请换成已实测确认可区分的值（-60.6 / -69.8 / 134.6 / 60.6 / 300.6）。" +
                        "⚠️ 不要按「非 10 整数倍」之类的规律去挑——该规律实测违反 8316/12001，" +
                        "137.3 就是反例（非 10 整数倍却不可区分）。只能逐个实测。",
                )
            }
        }

        @Test
        @DisplayName("分离器覆盖 -60.6 / -69.8 等负值样本，且期望值走 BigDecimal 精确得出")
        fun `separator expected values are exact`() {
            val xml = Fixtures.read(Fixtures.PORT_1_1_2_SEPARATOR)
            // -60.6 -> -6.06；若实现走 Double 则是 -6.0600000000000005
            assertEquals(
                BigDecimal("-6.06"),
                DbmNormalizer.toDbm("-60.6"),
                "-60.6 的 0.1dBm 归一化结果必须是精确的 -6.06",
            )
            assertEquals(
                BigDecimal("-6.98"),
                DbmNormalizer.toDbm("-69.8"),
                "-69.8 的 0.1dBm 归一化结果必须是精确的 -6.98",
            )
            // 反例：Double 路径给不出精确值 —— 这就是"能区分"的证明
            assertFalse(
                BigDecimal(DbmNormalizer.naiveDoubleDivision("-60.6")).compareTo(BigDecimal("-6.06")) == 0,
                "Double 路径的 -6.0600000000000005 不得等于 -6.06，否则分离器失效",
            )
            assertTrue(xml.contains("-60.6") && xml.contains("-69.8"), "分离器样本应含 -60.6 与 -69.8")
        }
    }

    @Test
    @DisplayName("告警非空样本必须含【黑名单外】的 type-id —— 否则「见告警就报」的实现会全绿")
    fun `nonempty alarm fixture includes a non-blacklisted type`() {
        val xml = Fixtures.read(Fixtures.ALARMS_NONEMPTY)
        val typeIds = XmlProbe.leafTexts(xml, "http://openconfig.net/yang/system", "type-id")
        assertTrue(typeIds.size >= 3, "应有至少 3 条告警（含一个黑名单外对照），实际=$typeIds")
        assertTrue("R_LOS" in typeIds, "应含黑名单项 R_LOS（§14 黑名单第 31 项）")
        assertTrue(
            typeIds.any { it !in BLACKLIST },
            "必须含至少一个【不在黑名单】的 type-id 作对照，实际=$typeIds",
        )
    }

    @Test
    @DisplayName("links 的两种形态必须都存在：空容器 与 容器缺席（二者均归 Idle）")
    fun `both links shapes exist`() {
        // ⚠️ 先剥注释再做 contains 判断：fixtures 的注释里会以【纯文本】提到
        //    "<links"，直接对原文 contains 会命中注释而不是真实标记，
        //    断言就会为错误的理由变绿/变红（本测试曾因此误报）。
        val empty = XmlProbe.stripComments(Fixtures.read(Fixtures.CROSS_EMPTY_CONTAINER))
        val absent = XmlProbe.stripComments(Fixtures.read(Fixtures.CROSS_LINKS_ABSENT))

        assertTrue(empty.contains("<links"), "空容器形态必须真的含 links 元素（注释已剥离）")
        assertFalse(
            absent.contains("<links"),
            "容器缺席形态【不得】含 links 元素，否则两种形态退化成同一种，测试失去意义",
        )
    }

    /** 良构返回 true；畸形返回 false（不抛异常，便于断言"必须畸形"）。 */
    private fun isWellFormed(xml: String): Boolean =
        runCatching {
            javax.xml.parsers.DocumentBuilderFactory
                .newInstance()
                .apply { isNamespaceAware = true }
                .newDocumentBuilder()
                .parse(xml.byteInputStream(Charsets.UTF_8))
        }.isSuccess

    private companion object {
        /** §14 / §2 的 31 项告警黑名单（仅用于本测试的对照判断）。 */
        val BLACKLIST =
            setOf(
                "BD_LEDTEST",
                "BD_STATUS",
                "NO_BD_PARA",
                "NO_ELABEL",
                "TEMP_OVER",
                "NO_BD_POWER",
                "PATCH_INIT_FAIL",
                "HARD_BAD",
                "HARD_ERR",
                "SWDL_BD_MATCH_FAIL",
                "SWDL_BD_NOT_MATCH",
                "IN_PWR_HIGH",
                "IN_PWR_LOW",
                "MODULE_ADJUST_FAIL",
                "NEBD_OXC_DIF",
                "FIBER_INSERT_LOSS_HIGH",
                "OXC_PATH_ERR",
                "OXC_PORT_ERR",
                "BACKUP_PORTS_EXHAUST",
                "FIBER_MISCONNECT",
                "COMM_FAIL",
                "PORT_MODULE_OFFLINE",
                "OUT_PWR_HIGH",
                "OUT_PWR_LOW",
                "TF",
                "TD",
                "LSR_WILL_DIE",
                "LASER_MODULE_MISMATCH",
                "MOD_COM_FAIL",
                "STORAGE_FAIL",
                "R_LOS",
            )
    }
}
