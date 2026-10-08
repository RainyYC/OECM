package com.nmlite.southbound.parse

import com.nmlite.southbound.model.MissingPathKey
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * 缺失语义断言（§5.5 第 7 类 / §3.2 双向静默失效）。
 *
 * ⚠️⚠️ 本阶段【最危险】的失效模式，因为它不抛异常：

 *   | 错误实现                        | 后果                                  |
 *   |--------------------------------|---------------------------------------|
 *   | 把「叶不存在」补成 -60.0         | 检查项 3 全部"通过" -> 漏报无光故障     |
 *   | 把「值 = -60.0」当成缺失         | 检查项 3 永远判不出异常 -> 漏报         |
 *
 *   两种错法都【不抛异常】，只静默给出相反结论。故必须【双向】断言 ——
 *   只测一个方向等于没测：一个把两件事【都】归为同类的实现，能轻松通过单向测试。
 *
 * 还有第三态（§3.2）：字段为 null 但【未】命中 missingPaths
 *   —— 表示该端口角色【本就没有】这个叶（如 MON 口无 output-power），
 *      与「本次未返回」不同，检查项的处置也不同。
 *
 * ⚠️ 键构造【只能】用 MissingPathKey.of(comp, leafPath)。禁止手写 "comp|path"——
 *    手写拼串会绕过 of() 的空值与分隔符校验，使 A/B 的解耦点失效。
 *
 * ⚠️ 本组断言需要 A 的实现，未落地时跳过。
 */
class MissingSemanticsTest {

    private fun parser(): NetconfXmlParser {
        val p = ParserFactory.parserOrNull()
        assumeTrue(
            p != null,
            "A 的 NetconfXmlParser 实现尚未落地，本组断言跳过。诊断：${ParserFactory.diagnosis()}",
        )
        return p!!
    }

    private val inputPowerLeaf = "optical-port/state/input-power"
    private val outputPowerLeaf = "optical-port/state/output-power"

    // ========================================================================
    // 正向：节点【不存在】-> null + 命中 missingPaths
    // ========================================================================

    @Test
    @DisplayName("★ 正向：input-power 节点不存在 -> 字段 null 且【命中】missingPaths")
    fun `absentLeafYieldsNullAndHitsMissingPaths`() {
        val result = parser().parseComponents(Fixtures.read(Fixtures.MISSING_INPUT_POWER))
        val port = result.opticalPorts["PORT-1-1-300"]
        assertNotNull(port, "应解析出 PORT-1-1-300，实际=${result.opticalPorts.keys}")

        assertNull(
            port!!.inputPower,
            "叶不存在时字段必须是 null ——【不得】用哨兵值 -60.0 代替（§13.1-2）",
        )
        assertTrue(
            MissingPathKey.of("PORT-1-1-300", inputPowerLeaf) in result.missingPaths,
            "input-power 未返回必须命中 missingPaths。键必须由 MissingPathKey.of 构造；" +
                "实际 missingPaths=${result.missingPaths}",
        )
    }

    @Test
    @DisplayName("正向补充：缺失是【逐叶】的 —— 同口其它叶仍必须是真实值且不命中缺失")
    fun `missingIsPerLeafNotPerComponent`() {
        val result = parser().parseComponents(Fixtures.read(Fixtures.MISSING_INPUT_POWER))
        val port = result.opticalPorts["PORT-1-1-300"]!!

        // 同一口的 output-power 在样本里是齐的
        assertNotNull(port.outputPower, "同口的 output-power 存在，不得被一并判为缺失")
        assertEquals(-60.0, port.outputPower!!.instant, Tolerance.DBM)
        assertFalse(
            MissingPathKey.of("PORT-1-1-300", outputPowerLeaf) in result.missingPaths,
            "output-power 本次【有】返回，不得命中 missingPaths —— " +
                "若命中，说明实现把「整个组件缺一个叶」升级成了「整个组件缺失」",
        )
        assertEquals(6.0, port.infiberAbsoluteAttenDbm!!, Tolerance.DBM, "同口衰减叶正常归一化")
    }

    // ========================================================================
    // 反向：节点【存在且值 = -60.0】-> 真实值 + 不命中 missingPaths
    // ========================================================================

    @Test
    @DisplayName("★ 反向：input-power 存在且值 = -60.0 -> 真实测量值且【不命中】missingPaths")
    fun `presentSentinelValueDoesNotHitMissingPaths`() {
        val result = parser().parseComponents(Fixtures.read(Fixtures.PRESENT_MINUS_60))
        val port = result.opticalPorts["PORT-1-1-301"]
        assertNotNull(port, "应解析出 PORT-1-1-301，实际=${result.opticalPorts.keys}")

        val input = port!!.inputPower
        assertNotNull(
            input,
            "-60.0 是【真实测量值】（无光），不得被当成 null/缺失。" +
                "若为 null，检查项 3 永远判不出无光异常",
        )
        assertEquals(
            -60.0, input!!.instant, Tolerance.DBM,
            "-60.0 必须原样保留（-60.0 可被二进制浮点精确表示，无需容差，此处仍给容差以防出口转换）",
        )
        assertEquals(-60.0, input.min!!, Tolerance.DBM)
        assertEquals(-60.0, input.max!!, Tolerance.DBM)
        assertEquals(900_000_000_000L, input.intervalNanos)

        assertFalse(
            MissingPathKey.of("PORT-1-1-301", inputPowerLeaf) in result.missingPaths,
            "★ 本测试的全部意义：值为 -60.0 的口【不得】命中 missingPaths。" +
                "若命中，检查项 3 会永远判不出异常（错法 2）。实际 missingPaths=${result.missingPaths}",
        )
    }

    // ========================================================================
    // ★ 双向对照：两个样本必须给出【相反】结论
    // ========================================================================

    @Test
    @DisplayName("★★ 双向对照：同名字段，一个命中缺失、一个不命中 —— 证明两条路径确实独立")
    fun `bothDirectionsDiffer`() {
        val absent = parser().parseComponents(Fixtures.read(Fixtures.MISSING_INPUT_POWER))
        val present = parser().parseComponents(Fixtures.read(Fixtures.PRESENT_MINUS_60))

        val absentPort = absent.opticalPorts["PORT-1-1-300"]!!
        val presentPort = present.opticalPorts["PORT-1-1-301"]!!

        val absentIsMissing =
            MissingPathKey.of("PORT-1-1-300", inputPowerLeaf) in absent.missingPaths
        val presentIsMissing =
            MissingPathKey.of("PORT-1-1-301", inputPowerLeaf) in present.missingPaths

        // 1) 缺失侧：null + 命中
        assertNull(absentPort.inputPower, "缺失侧字段应为 null")
        assertTrue(absentIsMissing, "缺失侧必须命中 missingPaths")

        // 2) 存在侧：真实值 + 不命中
        assertNotNull(presentPort.inputPower, "存在侧字段应为真实值（哪怕值是 -60.0）")
        assertFalse(presentIsMissing, "存在侧【不得】命中 missingPaths")

        // 3) 关键：两者结论必须相反。
        //    一个"把所有 -60.0 都记为缺失"的实现会让 2) 红；
        //    一个"把所有缺失都补成 -60.0"的实现会让 1) 红。
        //    两者都做（把缺失与 -60.0 视为同一类）则两条断言同时红。
        assertTrue(
            absentIsMissing != presentIsMissing,
            "两个样本对同名字段的缺失结论必须相反：缺失侧=$absentIsMissing 存在侧=$presentIsMissing",
        )
    }

    // ========================================================================
    // 第三态：字段 null 但未命中 missingPaths
    // ========================================================================

    @Test
    @DisplayName("★ 第三态：MON 口无 output-power，字段 null 但【不】命中 missingPaths")
    fun `thirdStateNullWithoutMissingPath`() {
        val result = parser().parseComponents(Fixtures.read(Fixtures.PORT_1_1_MONT))
        val port = result.opticalPorts["PORT-1-1-MONT"]!!

        // 第三态的本质：null 有两种来源，missingPaths 是区分它们的唯一手段
        assertNull(
            port.outputPower,
            "MONT 是纯接收口，本就没有 output-power 叶",
        )
        assertFalse(
            MissingPathKey.of("PORT-1-1-MONT", outputPowerLeaf) in result.missingPaths,
            "★ 第三态：角色本就没有此叶 -> 字段 null 但【不得】命中 missingPaths。" +
                "与第一态（本次未返回）的区别【只能】靠 missingPaths 表达；" +
                "若命中，检查项会把「正常角色」误报成 DATA_MISSING。实际 missingPaths=${result.missingPaths}",
        )

        // 对照：同口的 input-power 是有的，故也不是"整口缺失"
        assertNotNull(port.inputPower, "MONT 的 input-power 存在")
        assertEquals(2.4, port.inputPower!!.instant, Tolerance.DBM)
    }

    @Test
    @DisplayName("三态互斥且穷尽：null+命中 / 有值+不命中 / null+不命中")
    fun `threeStatesAreMutuallyExclusive`() {
        // 第一态：叶不存在 -> null + 命中
        val absent = parser().parseComponents(Fixtures.read(Fixtures.MISSING_INPUT_POWER))
        assertNull(absent.opticalPorts["PORT-1-1-300"]!!.inputPower)
        assertTrue(MissingPathKey.of("PORT-1-1-300", inputPowerLeaf) in absent.missingPaths)

        // 第二态：有值（-60.0 也是值）-> 不命中
        val present = parser().parseComponents(Fixtures.read(Fixtures.PRESENT_MINUS_60))
        assertNotNull(present.opticalPorts["PORT-1-1-301"]!!.inputPower)
        assertFalse(MissingPathKey.of("PORT-1-1-301", inputPowerLeaf) in present.missingPaths)

        // 第三态：null + 不命中
        val role = parser().parseComponents(Fixtures.read(Fixtures.PORT_1_1_MONT))
        assertNull(role.opticalPorts["PORT-1-1-MONT"]!!.outputPower)
        assertFalse(MissingPathKey.of("PORT-1-1-MONT", outputPowerLeaf) in role.missingPaths)

        // 关键不变量：null 的字段【不能】全都命中 missingPaths（那就退化成两态了）
        assertTrue(
            MissingPathKey.of("PORT-1-1-MONT", outputPowerLeaf) !in role.missingPaths,
            "若所有 null 字段都命中 missingPaths，第三态就消失了，" +
                "检查项将无法区分「角色本无此叶」与「本次未返回」",
        )
    }

    // ========================================================================
    // 键隔离：同名叶跨组件不得互相污染
    // ========================================================================

    @Test
    @DisplayName("★ 键隔离：某口缺 input-power，不得污染同响应内其它口的同名叶")
    fun `missingKeyIsolatedPerComponent`() {
        val result = parser().parseComponents(Fixtures.read(Fixtures.FULL_COMPONENTS))

        // 全量样本里 PORT-1-1-NOINPUT 缺 input-power，而 PORT-1-1-1 有
        assertTrue(
            MissingPathKey.of("PORT-1-1-NOINPUT", inputPowerLeaf) in result.missingPaths,
            "PORT-1-1-NOINPUT 缺 input-power，应命中。实际=${result.missingPaths}",
        )
        assertFalse(
            MissingPathKey.of("PORT-1-1-1", inputPowerLeaf) in result.missingPaths,
            "★ PORT-1-1-1 的 input-power 本次【有】返回，不得因同响应内另一口缺失而被牵连。" +
                "若命中，说明缺失记录丢了组件名分量（只记叶路径）——" +
                "这正是 MissingPathKey 必须含 componentName 的原因（§13.2）",
        )
        assertNotNull(result.opticalPorts["PORT-1-1-1"]!!.inputPower, "PORT-1-1-1 应有真实 input-power")
    }

    @Test
    @DisplayName("missingPaths 的键必须能被 MissingPathKey.parseOrNull 解析回等值键")
    fun `allKeysConformToFormat`() {
        val result = parser().parseComponents(Fixtures.read(Fixtures.FULL_COMPONENTS))
        for (key in result.missingPaths) {
            val roundtrip = MissingPathKey.parseOrNull(key.value)
            assertEquals(
                key, roundtrip,
                "键 ${key.value} 不符合 componentName|leafPath 格式（无法往返解析）。" +
                    "任何手写拼串都会在这里露出来",
            )
            assertTrue(
                key.value.contains(MissingPathKey.SEPARATOR),
                "键必须含分隔符：${key.value}",
            )
        }
    }
}
