package com.oecm.southbound.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * missingPaths 键格式契约测试（§13.2 / §15）。
 *
 * ⚠️ 本测试是 A（解析器）与 B（fixtures + 断言）【解耦点的验收依据】。
 *    键格式若被任一方绕过（各自手写拼串），这组测试会失败。
 */
class MissingPathKeyTest {
    @Test
    @DisplayName("唯一构造入口产出 §15 规定的格式")
    fun `key format matches spec`() {
        val key = MissingPathKey.of("PORT-1-1-SR1", "optical-port/state/input-power")
        assertEquals("PORT-1-1-SR1|optical-port/state/input-power", key.value)
        assertEquals("PORT-1-1-SR1|optical-port/state/input-power", key.toString())
    }

    @Test
    @DisplayName("空组件名/空叶路径被拒绝——防止静默产出 `|path` 这类无效键")
    fun `blank parts rejected`() {
        listOf("", "  ").forEach { blank ->
            assertThrowsIllegalArgument { MissingPathKey.of(blank, "optical-port/state/input-power") }
            assertThrowsIllegalArgument { MissingPathKey.of("PORT-1-1-1", blank) }
        }
    }

    @Test
    @DisplayName("含分隔符的输入被拒绝——否则键无法无歧义解析")
    fun `separator in parts rejected`() {
        assertThrowsIllegalArgument { MissingPathKey.of("PORT|1-1-1", "optical-port/state/input-power") }
        assertThrowsIllegalArgument { MissingPathKey.of("PORT-1-1-1", "optical-port|state/input-power") }
    }

    @Test
    @DisplayName("parseOrNull 对非法输入返回 null 而非抛异常（解析外部数据不得崩溃）")
    fun `parseOrNull tolerates malformed input`() {
        assertNull(MissingPathKey.parseOrNull("no-separator"))
        assertNull(MissingPathKey.parseOrNull("|leaf"))
        assertNull(MissingPathKey.parseOrNull("comp|"))
        assertNull(MissingPathKey.parseOrNull(""))
        assertEquals(
            "PORT-1-1-SR1|optical-port/state/input-power",
            MissingPathKey.parseOrNull("PORT-1-1-SR1|optical-port/state/input-power")?.value,
        )
    }

    @Test
    @DisplayName("往返一致：of() 产出的键必能被 parseOrNull 解析回等值键")
    fun `roundtrip is stable`() {
        val cases =
            listOf(
                "PORT-1-1-1" to "optical-port/state/input-power",
                "PORT-1-1-SR1" to "optical-port/state/input-power/instant",
                "PORT-1-11-ST1" to "optical-port/state/output-power",
                "MON-1-1-MONT" to "properties/property[rx-port-fault]/state/value",
            )
        for ((comp, leaf) in cases) {
            val key = MissingPathKey.of(comp, leaf)
            assertEquals(key, MissingPathKey.parseOrNull(key.value))
        }
    }

    @Test
    @DisplayName("值类等值语义：同内容不同实例相等，可直接用于 Set 判定")
    fun `value semantics hold in sets`() {
        val a = MissingPathKey.of("PORT-1-1-1", "optical-port/state/input-power")
        val b = MissingPathKey.of("PORT-1-1-1", "optical-port/state/input-power")
        val c = MissingPathKey.of("PORT-1-1-2", "optical-port/state/input-power")
        assertEquals(a, b)
        assertEquals(1, setOf(a, b).size)
        assertFalse(c in setOf(a))
    }

    private fun assertThrowsIllegalArgument(block: () -> Unit) {
        try {
            block()
            throw AssertionError("期望抛 IllegalArgumentException，但未抛出")
        } catch (_: IllegalArgumentException) {
            // 预期
        }
    }
}

/**
 * DeviceSnapshot 的缺失语义查询（§13.1-2）。
 *
 * ⚠️⚠️ 本阶段最危险的失效模式是【双向静默通过】：
 *    把"节点不存在"补成 -60.0 → 检查项 3 全部通过；
 *    把"值为 -60.0"当成缺失 → 检查项 3 永远判不出异常。
 *    两种错法都不抛异常，只会给出相反结论。故此处钉死两条路径互不影响。
 */
class MissingSemanticsTest {
    private val device = DeviceRef("test-device")

    @Test
    @DisplayName("isMissing 仅对真正未返回的叶命中")
    fun `isMissing hits only recorded paths`() {
        val snapshot =
            DeviceSnapshot(
                deviceRef = device,
                takenAt = java.time.Instant.EPOCH,
                components = emptyList(),
                opticalPorts = emptyMap(),
                crossLinks = emptyList(),
                alarms = emptyList(),
                missingPaths = setOf(MissingPathKey.of("PORT-1-1-MONT", "optical-port/state/output-power")),
            )

        assertTrue(snapshot.isMissing("PORT-1-1-MONT", "optical-port/state/output-power"))
        assertFalse(snapshot.isMissing("PORT-1-1-MONT", "optical-port/state/input-power"))
        assertFalse(snapshot.isMissing("PORT-1-1-1", "optical-port/state/output-power"))
    }

    @Test
    @DisplayName("值为 -60.0 是【真实测量值】，与缺失是两回事——不得互相推导")
    fun `sentinel value is not absence`() {
        // 叶存在且值 = -60.0（无光）：真实测量值
        val port =
            OpticalPort(
                ownerComponent = "PORT-1-1-1",
                inputPower = OpticalPower(instant = -60.0),
            )
        // 叶不存在：整体为 null
        val absentPort = OpticalPort(ownerComponent = "PORT-1-1-MONT", inputPower = null)

        // 关键：有光功率对象（哪怕是 -60.0）≠ 缺失
        assertEquals(-60.0, port.inputPower!!.instant, 0.0)
        assertNull(absentPort.inputPower)

        // 缺失记录只应来自"节点不存在"，不得由 -60.0 触发
        val snapshot =
            DeviceSnapshot(
                deviceRef = device,
                takenAt = java.time.Instant.EPOCH,
                components = emptyList(),
                opticalPorts = mapOf("PORT-1-1-1" to port, "PORT-1-1-MONT" to absentPort),
                crossLinks = emptyList(),
                alarms = emptyList(),
                missingPaths = setOf(MissingPathKey.of("PORT-1-1-MONT", "optical-port/state/input-power")),
            )
        assertFalse(
            snapshot.isMissing("PORT-1-1-1", "optical-port/state/input-power"),
            "值为 -60.0 的口不得被判为缺失",
        )
        assertTrue(snapshot.isMissing("PORT-1-1-MONT", "optical-port/state/input-power"))
    }
}

/**
 * 枚举解析的容忍性（§11 B2 / B3：全集未知，不得崩溃）。
 */
class EnumParsingTest {
    @Nested
    @DisplayName("带 YANG 命名空间前缀")
    inner class NamespacedValues {
        @Test
        fun `oper-status with prefix`() {
            assertEquals(OperStatus.ACTIVE, OperStatus.fromYang("oc-platform-types:ACTIVE"))
            assertEquals(OperStatus.ACTIVE, OperStatus.fromYang("ACTIVE"))
        }

        @Test
        fun `component type with prefix`() {
            assertEquals(ComponentType.OCS, ComponentType.fromYang("oc-platform-types:OCS"))
            assertEquals(ComponentType.PORT, ComponentType.fromYang("PORT"))
            assertEquals(ComponentType.CONTROLLER_CARD, ComponentType.fromYang("oc-platform-types:CONTROLLER_CARD"))
            assertEquals(ComponentType.POWER_SUPPLY, ComponentType.fromYang("POWER_SUPPLY"))
        }
    }

    @Nested
    @DisplayName("未识别值不得崩溃（全集见 §11 B2 / B3）")
    inner class UnknownValues {
        @Test
        fun `unknown oper-status returns null`() {
            assertNull(OperStatus.fromYang("SOME_FUTURE_STATE"))
            assertNull(OperStatus.fromYang(null))
            assertNull(OperStatus.fromYang(""))
        }

        @Test
        fun `unknown component type returns null so caller can fall back to OTHER`() {
            assertNull(ComponentType.fromYang("oc-platform-types:WEIRD"))
        }
    }

    @Nested
    @DisplayName("SentryState：⑦ 已知取值照名映射，未知取值返回 null（不静默映射成任何已知状态）")
    inner class SentryStateMapping {
        @Test
        fun `frozen four values parse`() {
            assertEquals(SentryState.NORMAL, SentryState.fromYang("NORMAL"))
            assertEquals(SentryState.START, SentryState.fromYang("START"))
            assertEquals(SentryState.OXC_EXIST, SentryState.fromYang("OXC_EXIST"))
            assertEquals(SentryState.UNKNOWN, SentryState.fromYang("UNKNOWN"))
        }

        @Test
        @DisplayName("TESTING/FAILED/FAULT 已被模型收录（真机 R2 实测 + 产品方确认）——必须各自映射，不许归 UNKNOWN")
        fun `testing and failure states are modelled`() {
            // ⚠️ 这条断言在 t8 之前恰好是反的（那时它们归 UNKNOWN）。改成直映不是放宽：
            //    它现在抓的是"**把已知状态并进 UNKNOWN**"这类回归——那会让 #9 把
            //    '测试进行中' 判成'读不到'，也会让启动哨兵的路由无法说出 FAILED/FAULT。
            assertEquals(SentryState.TESTING, SentryState.fromYang("TESTING"))
            assertEquals(SentryState.FAILED, SentryState.fromYang("FAILED"))
            assertEquals(SentryState.FAULT, SentryState.fromYang("FAULT"))
            // 大小写/空白仍然宽容（设备侧写法可能不同）
            assertEquals(SentryState.TESTING, SentryState.fromYang(" testing "))
            assertNotEquals(SentryState.NORMAL, SentryState.fromYang("TESTING"))
        }

        @Test
        @DisplayName("真正未收录的字符串 ⇒ **null**（由解析层记缺失），绝不是某个已知状态")
        fun `unrecognised value is null`() {
            listOf("NOT_A_STATE", "0", "NORMALISH", "оказывается").forEach { raw ->
                assertNull(
                    SentryState.fromYang(raw),
                    "$raw 不在模型词汇表里 ⇒ null（调用方记 missingPaths），" +
                        "不得被静默映射成 NORMAL/UNKNOWN 之类的已知状态",
                )
            }
        }
    }

    @Nested
    @DisplayName("交叉相关枚举")
    inner class CrossEnums {
        @Test
        fun `cross mode and link state`() {
            assertEquals(CrossMode.ONE_WAY, CrossMode.fromYang("ONE_WAY"))
            assertEquals(CrossMode.TWO_WAY, CrossMode.fromYang("TWO_WAY"))
            assertEquals(LinkState.LINK_UP, LinkState.fromYang("LINK_UP"))
            assertEquals(LinkState.LINK_DOWN, LinkState.fromYang("LINK_DOWN"))
        }

        @Test
        @DisplayName("absent ≠ LINK_DOWN：读不到必须返回 null")
        fun `absent is null not LINK_DOWN`() {
            assertNull(LinkState.fromYang(null))
            assertNull(LinkState.fromYang(""))
        }
    }

    @Nested
    @DisplayName("SentryDirection 只含 in/out，不含 both")
    inner class Direction {
        @Test
        fun `parses case-insensitively`() {
            assertEquals(SentryDirection.IN, SentryDirection.fromYang("in"))
            assertEquals(SentryDirection.OUT, SentryDirection.fromYang("out"))
            assertEquals(SentryDirection.IN, SentryDirection.fromYang("IN"))
        }

        @Test
        @DisplayName("both 不属于 SentryDirection（它服务 sentry-config，用 direction-no-both）")
        fun `both is not a SentryDirection`() {
            assertNull(SentryDirection.fromYang("both"))
        }
    }
}
