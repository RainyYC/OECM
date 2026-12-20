package com.oecm.southbound.parse

import com.oecm.southbound.model.MissingPathKey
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
 * 告警解析与 RPC 错误处理断言（§5.5 第 5、6 类）。
 *
 * ⚠️ 本组的共同主题是【不要静默降级】：
 *    - 告警为空 是【确定的"无告警"结论】，不是"没读到"
 *    - rpc-error / 畸形 XML 是【结构性错误】，必须抛 ParseException，
 *      【不得】降级成空列表 —— 那会与"设备无异常"不可区分
 *
 * ⚠️ 需要 A 的实现，未落地时跳过。
 */
class AlarmsAndRpcErrorTest {
    private fun parser(): NetconfXmlParser {
        val p = ParserFactory.parserOrNull()
        assumeTrue(
            p != null,
            "A 的 NetconfXmlParser 实现尚未落地，本组断言跳过。诊断：${ParserFactory.diagnosis()}",
        )
        return p!!
    }

    // ========================================================================
    // 告警
    // ========================================================================

    @Nested
    @DisplayName("当前告警（§5.5 第 5 类）")
    inner class Alarms {
        @Test
        @DisplayName("空告警样本 -> 空列表，且【不得】记入 missingPaths（空集 ≠ 未知）")
        fun `emptyAlarmsMeansNoAlarmNotMissing`() {
            val outcome = parser().parseAlarms(Fixtures.read(Fixtures.ALARMS_EMPTY))

            assertTrue(
                outcome.value.isEmpty(),
                "设备无告警 -> 空列表，实际=${outcome.value}",
            )
            assertTrue(
                outcome.missingPaths.isEmpty(),
                "★ 「无告警」是【确定的结论】，不是「没读到」。" +
                    "若把空告警记进 missingPaths，检查项 7 会报 DATA_MISSING 而非 PASS。" +
                    "实际 missingPaths=${outcome.missingPaths}",
            )
        }

        @Test
        @DisplayName("非空告警样本 -> 逐条解析出 type-id/severity/resource/time")
        fun `nonemptyAlarmsParsed`() {
            val outcome = parser().parseAlarms(Fixtures.read(Fixtures.ALARMS_NONEMPTY))
            val alarms = outcome.value

            assertEquals(3, alarms.size, "样本含 3 条告警，实际=${alarms.map { it.typeId }}")

            val rLos = alarms.first { it.typeId == "R_LOS" }
            assertEquals("minor", rLos.severity, "severity 应如实解析")
            assertEquals("PORT-1-1-77", rLos.resource)
            assertNotNull(rLos.time, "time 应被解析")

            assertTrue(
                alarms.any { it.typeId == "IN_PWR_LOW" },
                "应含 IN_PWR_LOW（黑名单项），实际=${alarms.map { it.typeId }}",
            )
        }

        @Test
        @DisplayName("★ 黑名单匹配【只看 type-id】，不看 severity —— minor 的 R_LOS 依然是黑名单项")
        fun `blacklistMatchesTypeIdNotSeverity`() {
            val alarms = parser().parseAlarms(Fixtures.read(Fixtures.ALARMS_NONEMPTY)).value

            val rLos = alarms.first { it.typeId == "R_LOS" }
            assertEquals(
                "minor",
                rLos.severity,
                "本样本刻意让黑名单项的 severity=minor、非黑名单项的 severity=warning，" +
                    "以证明匹配不依赖 severity",
            )
            assertTrue(
                alarms.any { it.typeId == "OPTICAL_FAULT_X" },
                "★ 必须解析出【不在黑名单】的告警。只写黑名单内样本时，" +
                    "一个「见告警就报」的实现会全绿，但它会把所有非黑名单告警误报（§14 fail_if_present）",
            )
        }

        @Test
        @DisplayName("告警解析不得因未识别 severity/type-id 而抛异常（全集未知，§11 B1）")
        fun `unknownAlarmValuesDoNotThrow`() {
            // 黑名单 31 项的精确字符串从未在设备上见过（§11 B1），
            // 故解析层必须把 type-id 当不透明字符串，不得做白名单校验
            val xml =
                Fixtures
                    .read(Fixtures.ALARMS_NONEMPTY)
                    .replace("OPTICAL_FAULT_X", "SOME_FUTURE_ALARM_TYPE")
            val alarms = parser().parseAlarms(xml).value

            assertTrue(
                alarms.any { it.typeId == "SOME_FUTURE_ALARM_TYPE" },
                "未识别的 type-id 必须原样保留，不得被丢弃或导致异常",
            )
        }
    }

    // ========================================================================
    // RPC 回复形态与错误
    // ========================================================================

    @Nested
    @DisplayName("RPC 错误样本（§5.5 第 6 类）")
    inner class RpcErrors {
        @Test
        @DisplayName("★ 成功的 get 回复【无 <ok/>】—— 不得因缺 ok 而判失败（§1.4-4）")
        fun `getReplyWithoutOkIsSuccess`() {
            // ⚠️ 先取 parser：assumeTrue 会抛 TestAbortedException，
            //    若把它放在 assertThrows 的 lambda 内，会被误判成"抛出的异常类型不对"而报失败，
            //    掩盖真正的"跳过"语义。故所有 assume 都必须在断言之外求值。
            val p = parser()
            val xml = XmlProbe.stripComments(Fixtures.read(Fixtures.RPC_GET_NO_OK))
            assertTrue(
                xml.contains("<data"),
                "样本前提：成功 get 回复带 data，不带 ok",
            )
            assertTrue(
                !xml.contains("<ok/>"),
                "★ 样本前提：成功 get 回复【不含】<ok/>。若含，本测试失去意义",
            )

            val result = p.parseComponents(xml)
            assertTrue(
                result.components.isNotEmpty(),
                "★ 无 <ok/> 即成功 —— 不得因缺 ok 判失败。RFC 直觉在这里是错的： " +
                    "<ok/> 是 edit-config 的回复，get 的回复是 <data>（§1.4-4 实测）",
            )
            assertEquals(1, result.components.size, "实际=${result.components.map { it.name }}")
        }

        @Test
        @DisplayName("★ 含 rpc-error -> 必须抛 ParseException，【不得】返回空/脏数据")
        fun `rpcErrorThrows`() {
            val p = parser()
            val xml = Fixtures.read(Fixtures.RPC_ERROR)

            val ex =
                assertThrows(ParseException::class.java) {
                    p.parseComponents(xml)
                }
            assertTrue(
                ex.message.orEmpty().isNotEmpty(),
                "ParseException 应带可诊断的信息（便于纳管侧记录失败原因）",
            )
        }

        @Test
        @DisplayName("★ rpc-error 对三个解析入口【都】必须抛 —— 不得有一个入口静默返回空列表")
        fun `rpcErrorThrowsForAllEntryPoints`() {
            val p = parser()
            val xml = Fixtures.read(Fixtures.RPC_ERROR)

            // ⚠️ 逐个入口单独断言，而不是只测一个入口：
            //    三个入口若只测 parseComponents，另两个入口静默返回空列表也不会被发觉。
            val componentsFailure = assertThrows(ParseException::class.java) { p.parseComponents(xml) }
            assertTrue(
                componentsFailure.message.orEmpty().isNotEmpty(),
                "parseComponents 必须抛：若返回空列表，检查项 1/2 会把「请求失败」误判为「设备无板卡」",
            )

            val crossFailure = assertThrows(ParseException::class.java) { p.parseCrossLinks(xml) }
            assertTrue(
                crossFailure.message.orEmpty().isNotEmpty(),
                "★ parseCrossLinks 必须抛：若返回空列表，全部端口会被判 Idle -> 套用无光判据 -> 满屏误报",
            )

            val alarmFailure = assertThrows(ParseException::class.java) { p.parseAlarms(xml) }
            assertTrue(
                alarmFailure.message.orEmpty().isNotEmpty(),
                "★ parseAlarms 必须抛：若返回空列表，检查项 7 会把「请求失败」判为 PASS（无告警）",
            )
        }

        @Test
        @DisplayName("★ 畸形 XML -> 抛 ParseException（结构性错误，非「未识别值」）")
        fun `malformedXmlThrows`() {
            val p = parser()
            val xml = Fixtures.read(Fixtures.RPC_MALFORMED)

            assertThrows(ParseException::class.java) {
                p.parseComponents(xml)
            }
        }

        @Test
        @DisplayName("edit-config 的 <ok/> 回复 -> 无 data，不得被当成组件数据")
        fun `editConfigOkReplyHasNoData`() {
            val p = parser()
            val xml = XmlProbe.stripComments(Fixtures.read(Fixtures.RPC_EDIT_CONFIG_OK))
            assertTrue(xml.contains("<ok/>"), "样本前提：edit-config 成功回复只含 <ok/>")

            // 契约约束 3：只有结构性错误才抛异常。
            // <ok/> 回复是良构的、无 rpc-error 的，故 parseComponents 应返回空结果
            // 而不是抛异常——但【绝不能】凭空造出组件。
            val result = runCatching { p.parseComponents(xml) }
            result.fold(
                onSuccess = { r ->
                    assertTrue(
                        r.components.isEmpty(),
                        "★ <ok/> 回复里没有 <data>，不得凭空造出组件，实际=${r.components.map { it.name }}",
                    )
                },
                onFailure = { e ->
                    assertTrue(
                        e is ParseException,
                        "<ok/> 回复是良构 XML，若抛出异常必须是 ParseException（契约约定），实际=${e::class}",
                    )
                },
            )
        }
    }
}

/**
 * 单板组件与光源口断言（§4.4 / §4.2，§5.5 额外要求）。
 *
 * ⚠️ 需要 A 的实现，未落地时跳过。
 */
class BoardAndLightSourceTest {
    private fun parser(): NetconfXmlParser {
        val p = ParserFactory.parserOrNull()
        assumeTrue(
            p != null,
            "A 的 NetconfXmlParser 实现尚未落地，本组断言跳过。诊断：${ParserFactory.diagnosis()}",
        )
        return p!!
    }

    @Test
    @DisplayName("OCS-1-1 单板：type/oper-status 容忍命名空间前缀，description=板型码")
    fun `boardComponentParsed`() {
        val result = parser().parseComponents(Fixtures.read(Fixtures.BOARD_OCS_1_1))
        val board = result.components.firstOrNull { it.name == "OCS-1-1" }
        assertNotNull(board, "应解析出 OCS-1-1，实际=${result.components.map { it.name }}")

        assertEquals(
            "P1OM256",
            board!!.description,
            "description = 板型码（§1.2 表），检查项 1 判它",
        )
        assertNotNull(board.type, "type 必须有值（未识别也应是 OTHER 而非 null 丢失）")
        assertNotNull(board.operStatus, "oper-status 必须解析为 ACTIVE")
        assertEquals(
            "ACTIVE",
            board.operStatus!!.name,
            "★ 样本里写的是 oc-platform-types:ACTIVE，必须容忍前缀（§11 B2）。" +
                "若得到 null 或 UNKNOWN，说明前缀没被剥掉",
        )
        assertEquals(65.5, board.temperatureC!!, Tolerance.CELSIUS, "温度单位是摄氏度，不归一化")
    }

    @Test
    @DisplayName("OCS-1-1 的 properties：sentry-period 值为 String，不做语义转换")
    fun `boardPropertiesKeepStringValues`() {
        val result = parser().parseComponents(Fixtures.read(Fixtures.BOARD_OCS_1_1))
        val board = result.components.first { it.name == "OCS-1-1" }

        assertEquals(
            "1-0-0-0",
            board.properties["sentry-period"],
            "property value 必须保持 String（§13.2）。解析层不做语义转换， " +
                "否则未知取值会被静默变成 false",
        )
    }

    @Test
    @DisplayName("板卡不得出现在 opticalPorts 中（仅确有 optical-port 容器的组件才进）")
    fun `boardHasNoOpticalPortEntry`() {
        val result = parser().parseComponents(Fixtures.read(Fixtures.FULL_COMPONENTS))

        assertTrue(
            result.components.any { it.name == "OCS-1-1" },
            "全量样本的 components 应含板卡 OCS-1-1",
        )
        assertTrue(
            "OCS-1-1" !in result.opticalPorts,
            "★ 板卡没有 optical-port 容器，不得出现在 opticalPorts 中。" +
                "实际 key 集合=${result.opticalPorts.keys}",
        )
        assertTrue(
            result.opticalPorts.keys.all { it.startsWith("PORT-") },
            "opticalPorts 的 key 应全部是端口组件，实际=${result.opticalPorts.keys}",
        )
    }

    @Test
    @DisplayName("★ ST1 光源口：laser-bias-current 在 transceiver 命名空间下，且无 input-power")
    fun `sentryLightSourceTransceiverNamespace`() {
        val result = parser().parseComponents(Fixtures.read(Fixtures.PORT_1_11_ST1))
        val port = result.opticalPorts["PORT-1-11-ST1"]
        assertNotNull(port, "应解析出 PORT-1-11-ST1，实际=${result.opticalPorts.keys}")

        // 光源口是纯发射：有 output-power，没有 input-power
        assertEquals(
            5.8,
            port!!.outputPower!!.instant,
            Tolerance.DBM,
            "ST1 有 output-power = 5.8 dBm（dBm，不归一化）",
        )
        // ⚠️ ST1 无 input-power 叶 → 与 MONT 无 output-power 同属「叶不存在」，
        //    按统一口径（Lead 已裁决）【必须命中】missingPaths。
        //    解析层只表达「该叶本次未返回」；「光源口本就没有 input-power」属【角色语义】，
        //    解析层无法合法产出（要判"该有哪些叶"就只能按端口名猜角色，§15 红线 5 禁止），
        //    由检查层查 §14 配置决定 SKIPPED_ROLE / DATA_MISSING。
        assertNull(port.inputPower, "ST1 是光源口，无 input-power")
        assertTrue(
            MissingPathKey.of("PORT-1-11-ST1", LeafPath.INPUT_POWER) in result.missingPaths,
            "★ ST1 无 input-power 叶 -> 必须命中 missingPaths，与 MONT 口径一致。" +
                "实际=${result.missingPaths}",
        )
    }

    @Test
    @DisplayName("ST1 的 components 侧：temperature 是摄氏度，且组件本身被解析出来")
    fun `lightSourceComponentParsed`() {
        val result = parser().parseComponents(Fixtures.read(Fixtures.PORT_1_11_ST1))
        val comp = result.components.firstOrNull { it.name == "PORT-1-11-ST1" }
        assertNotNull(comp, "ST1 应作为组件被解析，实际=${result.components.map { it.name }}")
        assertEquals(
            25.3,
            comp!!.temperatureC!!,
            Tolerance.CELSIUS,
            "ST1 的 temperature 是摄氏度 25.3，不得被归一化",
        )
    }

    @Test
    @DisplayName("★ ST1 的 laser-bias-current 落在 Component.laserBiasCurrentMa，且【不】被归一化")
    fun `laserBiasCurrentIsMilliampsNotNormalized`() {
        val result = parser().parseComponents(Fixtures.read(Fixtures.PORT_1_11_ST1))
        val comp = result.components.first { it.name == "PORT-1-11-ST1" }

        // ⚠️ 字段挂在 Component 而非 OpticalPort：
        //    §4.2 样本的层级显示 transceiver 与 optical-port 是【兄弟节点】
        //    （同在 component 下）。挂错位置会让检查项 5 永远读不到值。
        assertEquals(
            5.3,
            comp.laserBiasCurrentMa!!,
            Tolerance.CELSIUS,
            "ST1 的 laser-bias-current = 5.3 mA（§1.3 实测 ST1-4 为 5.3/2.7/7.3/8.1）",
        )

        // ★ 本条是本测试存在的核心理由：
        //   该叶单位是 mA，【不参与】0.1dBm 归一化。若被误套用 ÷10 会得 0.53，
        //   而 §2 检查项 5 的判据是「>0 = LASER open；=0 = close」——
        //   0.53 与 5.3 同样满足 >0，**判据结论完全一致，错误不会被发现**。
        //   这是一个典型的"量级差了 10 倍却全绿"的静默失效，只能靠精确值断言钉死。
        assertTrue(
            comp.laserBiasCurrentMa!! > 1.0,
            "★ laser-bias-current 必须 ≈5.3 而非 0.53。若被误做 ÷10，判据（>0）仍会通过，" +
                "错误会静默溜过 —— 故这里必须钉精确值，不能只断言 >0",
        )
        assertFalse(
            kotlin.math.abs(comp.laserBiasCurrentMa!! - 0.53) < 1e-9,
            "★ 0.53 是误做 ÷10 的标志值，必须判红",
        )
    }

    @Test
    @DisplayName("全量响应聚合：组件/光口/缺失三者的计数与键隔离")
    fun `fullResponseAggregation`() {
        val result = parser().parseComponents(Fixtures.read(Fixtures.FULL_COMPONENTS))

        assertEquals(
            setOf("OCS-1-1", "MCU-1-71", "PORT-1-1-1", "PORT-1-1-MONT", "PORT-1-1-MONR", "PORT-1-1-NOINPUT"),
            result.components.map { it.name }.toSet(),
            "全量样本含 6 个组件",
        )
        assertEquals(
            setOf("PORT-1-1-1", "PORT-1-1-MONT", "PORT-1-1-MONR", "PORT-1-1-NOINPUT"),
            result.opticalPorts.keys,
            "★ 只有确有 optical-port 容器的组件才进 opticalPorts；板卡不得进入",
        )

        // ⚠️ 刻意【不】断言 missingPaths 的总条数：
        //    按统一口径（解析层只表达"本次未返回"、不判角色），未返回的被建模叶
        //    一律记入，故这个集合的大小取决于"模型里被显式建模的叶有多少"，
        //    会随契约增删字段而变动。把它写死会让每加一个字段就红一次，
        //    且红的原因与本次改动无关 —— 那是脆弱的断言，不是严格的断言。
        //    这里只钉【键的语义】，不钉【集合的基数】：判据在下方逐条给出。
        assertTrue(
            MissingPathKey.of("PORT-1-1-NOINPUT", LeafPath.INPUT_POWER) in result.missingPaths,
            "PORT-1-1-NOINPUT 的 input-power 叶不存在 -> 必须命中",
        )
        assertFalse(
            MissingPathKey.of("PORT-1-1-1", LeafPath.INPUT_POWER) in result.missingPaths,
            "★ 键隔离：PORT-1-1-1 的 input-power 本次有返回，不得因同响应内另一口缺失而被牵连。" +
                "若命中，说明缺失记录丢了组件名分量（只记叶路径）",
        )
        assertTrue(
            MissingPathKey.of("PORT-1-1-MONT", LeafPath.OUTPUT_POWER) in result.missingPaths,
            "★ 统一口径：MONT 无 output-power 叶 -> 命中 missingPaths。" +
                "角色语义（纯接收口本就没有）不在解析层表达，由检查层查 §14 配置判定",
        )
    }
}
