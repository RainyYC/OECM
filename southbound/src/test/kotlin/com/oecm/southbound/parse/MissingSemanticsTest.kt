package com.oecm.southbound.parse

import com.oecm.southbound.model.MissingPathKey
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
 * ⚠️ 解析层的缺失只有【两态】（Lead 已裁决，见 master de1a292 与契约注释）：
 *     1) 叶节点不存在  → 字段 null + 命中 missingPaths
 *     2) 叶存在且有值  → 字段有值 + 不命中（-60.0 也是值，是「无光」的真实测量值）
 *
 *   曾设想过"第三态"：字段 null 但【不】命中 missingPaths，用以表达
 *   「该端口角色本就没有这个叶」（如 MON 口无 output-power）。**该态在解析层不成立**——
 *   要让"不命中"成立，解析层必须判断"这个口该有哪些叶"，即预知端口角色，
 *   而它唯一的依据只能是端口名，正是 §15 红线 5 明令禁止的
 *   （不得按名字前缀猜；命名规则泛化性未知 §11 B3）。
 *   越权判角色的后果是【双向误报】：正常角色被误报为 DATA_MISSING，
 *   或真实缺失被"解释"成角色特性而漏报。
 *   故角色维度只存在于【检查层】，其依据是 §14 配置，而不是"该叶在不在 missingPaths 里"。
 *   SKIPPED_ROLE 与 DATA_MISSING 的区分由 P3 检查层用例覆盖。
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

    private val inputPowerLeaf = LeafPath.INPUT_POWER
    private val outputPowerLeaf = LeafPath.OUTPUT_POWER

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
            -60.0,
            input!!.instant,
            Tolerance.DBM,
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
    // 角色维度的取代物：解析层只表达"本次未返回"
    // ========================================================================

    @Test
    @DisplayName("★ MON 无 output-power 叶 -> 字段 null 且【命中】missingPaths（角色语义归检查层）")
    fun `monAbsentOutputPowerHitsMissingPaths`() {
        val result = parser().parseComponents(Fixtures.read(Fixtures.PORT_1_1_MONT))
        val port = result.opticalPorts["PORT-1-1-MONT"]!!

        assertNull(
            port.outputPower,
            "MONT 的响应里没有 output-power 叶，字段为 null",
        )
        assertTrue(
            MissingPathKey.of("PORT-1-1-MONT", outputPowerLeaf) in result.missingPaths,
            "★ 解析层只表达「该叶本次未返回」，因此【必须命中】missingPaths。" +
                "「MONT 是纯接收口、本就没有 output-power」属【角色语义】，" +
                "解析层无法合法产出该结论：它要判断「这个口该有哪些叶」就只能看端口名，" +
                "而 §15 红线 5 明令禁止按名字前缀猜角色（§11 B3 泛化性未知）。" +
                "该语义由检查层查 §14 配置决定（SKIPPED_ROLE / DATA_MISSING）。" +
                "实际 missingPaths=${result.missingPaths}",
        )

        // 对照：同口的 input-power 是有的，故也不是"整口缺失"
        assertNotNull(port.inputPower, "MONT 的 input-power 存在")
        assertEquals(2.4, port.inputPower!!.instant, Tolerance.DBM)
        assertFalse(
            MissingPathKey.of("PORT-1-1-MONT", inputPowerLeaf) in result.missingPaths,
            "input-power 本次有返回，不得命中",
        )
    }

    @Test
    @DisplayName("两态互斥且穷尽：叶不存在 -> null+命中 / 叶存在有值 -> 有值+不命中")
    fun `twoStatesAreMutuallyExclusive`() {
        // 态 1：叶不存在 -> null + 命中
        val absent = parser().parseComponents(Fixtures.read(Fixtures.MISSING_INPUT_POWER))
        assertNull(absent.opticalPorts["PORT-1-1-300"]!!.inputPower)
        assertTrue(MissingPathKey.of("PORT-1-1-300", inputPowerLeaf) in absent.missingPaths)

        // 态 2：叶存在且有值（-60.0 也是值）-> 不命中
        val present = parser().parseComponents(Fixtures.read(Fixtures.PRESENT_MINUS_60))
        assertNotNull(present.opticalPorts["PORT-1-1-301"]!!.inputPower)
        assertFalse(MissingPathKey.of("PORT-1-1-301", inputPowerLeaf) in present.missingPaths)

        // ⚠️ 原「第三态」（null + 不命中）已废弃：它要求解析层预知端口角色，
        //    违反 §15 红线 5。故这里不再有第三个分支。
        //    角色维度（"这个口本该有什么叶"）的区分依据是 §14 配置，
        //    属检查层职责，将在 P3 检查层用例中覆盖 SKIPPED_ROLE / DATA_MISSING。

        // 关键不变量：区分两态的依据是「叶在不在响应里」，与【值】无关 ——
        // null 必然伴随缺失记录，有值必然没有。二者严格互补，不存在第三种组合。
        assertTrue(
            absent.missingPaths.isNotEmpty(),
            "态 1 的响应必然产生缺失记录（叶不存在）",
        )
        assertTrue(
            MissingPathKey.of("PORT-1-1-300", inputPowerLeaf) in absent.missingPaths,
            "null 字段（叶不存在）必然伴随缺失记录",
        )
        assertFalse(
            MissingPathKey.of("PORT-1-1-301", inputPowerLeaf) in present.missingPaths,
            "有值字段必然【不】伴随缺失记录 —— 哪怕值是 -60.0",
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
                key,
                roundtrip,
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
