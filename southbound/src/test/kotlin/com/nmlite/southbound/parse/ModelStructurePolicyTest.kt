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
 * 未知枚举的处置分岔（解析器层面的策略，非枚举转换函数本身）。
 *
 * ⚠️ 与 southbound-model 的 EnumParsingTest 分工：
 *    那边测 fromYang() 这层转换函数返回什么；
 *    本组测【解析器如何处置未识别值】——谁兜底、谁记缺失。
 *    二者混用不会有异常，只会让结论悄悄变错。
 */
class UnknownEnumPolicyTest {

    private fun parser(): NetconfXmlParser {
        val p = ParserFactory.parserOrNull()
        assumeTrue(
            p != null,
            "A 的 NetconfXmlParser 实现尚未落地，本组断言跳过。诊断：${ParserFactory.diagnosis()}",
        )
        return p!!
    }

    @Test
    @DisplayName("★ type 未识别 -> OTHER 且【不】记缺失；oper-status 未识别 -> null 且【记】缺失")
    fun `unknownEnumsTakeDivergentPaths`() {
        val result = parser().parseComponents(Fixtures.read(Fixtures.UNKNOWN_ENUMS))
        val comp = result.components.firstOrNull { it.name == "PORT-1-1-500" }
        assertNotNull(comp, "应解析出 PORT-1-1-500，实际=${result.components.map { it.name }}")

        // --- type：走 OTHER 兜底（模型能如实承载"未识别类型"这一事实）---
        assertEquals(
            ComponentType.OTHER, comp!!.type,
            "未识别的 state/type 应归 ComponentType.OTHER 兜底（§13.2 有 OTHER 项）",
        )
        assertFalse(
            MissingPathKey.of("PORT-1-1-500", "state/type") in result.missingPaths,
            "★ type 未识别【不】记缺失：OTHER 本来就是为「未识别类型」设的兜底值，" +
                "模型能如实表达这个事实，故它不是数据缺失。实际=${result.missingPaths}",
        )

        // --- oper-status：置 null 且记缺失 ---
        assertNull(
            comp.operStatus,
            "★ 未识别的 state/oper-status 必须置 null，不得塞进 OperStatus.UNKNOWN。" +
                "UNKNOWN 的语义是「设备报的就是 UNKNOWN」，与「我们不认识这个取值」是两回事；" +
                "塞进去会让检查项 2（== ACTIVE）把它当正常状态比较，" +
                "得出「不等于 ACTIVE -> FAIL」这种看似合理、实则基于误读的结论",
        )
        assertTrue(
            MissingPathKey.of("PORT-1-1-500", "state/oper-status") in result.missingPaths,
            "★ oper-status 未识别必须记缺失，使检查项走 DATA_MISSING 而非拿误读值去比。" +
                "实际=${result.missingPaths}",
        )

        // --- 关键：两条路径必须【分岔】---
        val typeMissing = MissingPathKey.of("PORT-1-1-500", "state/type") in result.missingPaths
        val operMissing = MissingPathKey.of("PORT-1-1-500", "state/oper-status") in result.missingPaths
        assertTrue(
            typeMissing != operMissing,
            "★ 两者的处置必须分岔（type 不记、oper-status 记）。" +
                "若同记或同不记，说明某一条策略被改成了另一条 —— 这不会有异常，" +
                "只会让结论静默变错。实际 type记=$typeMissing oper记=$operMissing",
        )
    }
}

/**
 * components 结构异常（P1-4 / P1-5）。
 *
 * ⚠️ 与 AlarmsAndRpcErrorTest 的 RPC 组分工：那边覆盖 rpc-error / 畸形 XML /
 *    edit-config 的 ok 回复；本组覆盖【XML 良构、无 rpc-error，但结构不符 §3 模型】。
 *    这一形态最容易被写成"静默返回空表"，且后果具误导性 —— 见各用例注释。
 */
class ComponentsStructureTest {

    private fun parser(): NetconfXmlParser {
        val p = ParserFactory.parserOrNull()
        assumeTrue(
            p != null,
            "A 的 NetconfXmlParser 实现尚未落地，本组断言跳过。诊断：${ParserFactory.diagnosis()}",
        )
        return p!!
    }

    @Test
    @DisplayName("★ data 正常但缺 components 根 -> 抛 ParseException（不得静默返回空表）")
    fun `missingComponentsRootThrows`() {
        val p = parser()
        val xml = Fixtures.read(Fixtures.RPC_NO_COMPONENTS_ROOT)

        assertThrows(ParseException::class.java) {
            p.parseComponents(xml)
        }.also { ex ->
            assertTrue(
                ex.message.orEmpty().isNotEmpty(),
                "ParseException 应带可诊断信息（说明缺哪个根、实际有哪些子元素）",
            )
        }

        // ⚠️ 为什么必须抛而不是返回空表：
        //    返回空表 -> 上层得"设备无端口/无板卡"这一【看似正常】的结论，
        //    而真相是"本次拉全量没拿到数据"。284 口全部消失会被报成设备配置问题，
        //    排查方向被彻底带偏。
    }

    @Test
    @DisplayName("★ 全部 component 都无 name -> 抛 ParseException")
    fun `allNamelessComponentsThrows`() {
        assertThrows(ParseException::class.java) {
            parser().parseComponents(Fixtures.read(Fixtures.RPC_ALL_NAMELESS))
        }
        // 全都没有 name 说明响应结构与 §3 模型不符（name 是必填主键），属结构性错误。
        // 静默返回空表会让"设备无板卡"这一错误结论被当成正常结果。
    }

    @Test
    @DisplayName("★ 部分 component 无 name -> 跳过该条、不抛，其余照常解析")
    fun `partialNamelessComponentsTolerated`() {
        val result = parser().parseComponents(Fixtures.read(Fixtures.RPC_PARTIAL_NAMELESS))

        // 与 all-nameless 成对：这一支不抛，且跳过是【局部】的
        assertEquals(
            setOf("OCS-1-1", "PORT-1-1-1"),
            result.components.map { it.name }.toSet(),
            "★ 无名条目应被跳过，其余两个照常解析。实际=${result.components.map { it.name }}",
        )
        assertFalse(
            result.components.any { it.name.isEmpty() },
            "★ 无名条目不得以空串 name 进入结果 —— 空串会成为无法定位的幽灵组件，" +
                "且 MissingPathKey.of 会拒绝空组件名",
        )

        // 证明跳过是局部的：其余条目字段照常
        val port = result.opticalPorts["PORT-1-1-1"]
        assertNotNull(port, "正常条目应照常进 opticalPorts，实际=${result.opticalPorts.keys}")
        assertEquals(6.0, port!!.inputPower!!.instant, Tolerance.DBM)
    }

    @Test
    @DisplayName("两种 nameless 策略必须分岔：全失才抛、部分容忍")
    fun `namelessPolicyDiverges`() {
        val allThrows = runCatching {
            parser().parseComponents(Fixtures.read(Fixtures.RPC_ALL_NAMELESS))
        }.isFailure
        val partialThrows = runCatching {
            parser().parseComponents(Fixtures.read(Fixtures.RPC_PARTIAL_NAMELESS))
        }.isFailure

        assertTrue(allThrows, "全部无名 -> 必须抛")
        assertFalse(partialThrows, "部分无名 -> 必须容忍")
        assertTrue(
            allThrows != partialThrows,
            "★ 两种策略必须分岔。若同抛，则一条畸形条目会让 652KB 响应整体作废；" +
                "若同容忍，则响应结构整体错位也会被当成正常结果",
        )
    }
}
