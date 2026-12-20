package com.oecm.host.config

import com.oecm.checkitem.BoardConfigCheckItem
import com.oecm.checkitem.BoardStatusCheckItem
import com.oecm.checkitem.InputPowerCheckItem
import com.oecm.checkitem.LaserBiasCheckItem
import com.oecm.checkitem.OutputPowerCheckItem
import com.oecm.checkitem.PortFaultLedCheckItem
import com.oecm.checkitem.PortUsageCheckItem
import com.oecm.checkitem.SourceOutputPowerCheckItem
import com.oecm.plugin.CheckContext
import com.oecm.plugin.CheckItem
import com.oecm.plugin.CoreContext
import com.oecm.plugin.PluginDescriptor
import com.oecm.plugin.Report
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Duration

/**
 * §14 校验的透传集**由插件声明推导**（取代宿主手工维护的键表）。
 *
 * ============================================================================
 * 【这次修的是"结构性缺陷"，不是噪音】
 *
 * 手工键表注定不全，而且它的失效是**双面**的：
 *   - 漏登记 ⇒ 合法键被报「不认识」（实测：`board_expectations` / `properties`）
 *     ⇒ 假警报会训练人忽略警告；将来若把未知键收紧成错误，**合法配置会被拒**；
 *   - 真笔误（`propertes`）⇒ 今天**检测不到** ⇒ 报告全绿但那一项什么都没查。
 *
 * 本组测试的前两组用**测试内的假插件**（不依赖任何具体插件，见最后一组为何例外）：
 *   · 声明过的键 ⇒ 不再产生「不认识」的警告
 *   · ★ 真笔误 ⇒ **仍然告警**（这是本次修复的主要收益）
 *   · 未声明键的插件 ⇒ 行为与扩展前**完全一致**（不得更严，也不得更松）
 *   · 声明了宿主已知键 ⇒ 归入 `known`，三类的互斥性不被破坏
 * ============================================================================
 */
class PluginDeclaredKeysTest {
    private val config =
        """
        version: 1
        defaults: { power_no_light_dbm: -60.0 }
        checks:
          - id: "1"
            subject: board
            metric: components.state.description
            rule: { kind: equals, value: X }
            board_expectations:
              - { component: OCS-1-1, model: TKP1OM256 }
          - id: "10"
            subject: port
            where: { port_role: [BUSINESS] }
            metric: properties.rx_port_fault
            rule: { kind: all_false }
            properties: [rx_port_fault, tx_port_fault]
        """.trimIndent()

    /** 假插件：只声明给定的键（`CheckItem` 的最小实现）。 */
    private class FakeCheckItem(
        override val id: String,
        override val configKeys: Set<String>,
    ) : CheckItem {
        override val interval: Duration = Duration.ofMinutes(5)
        override val descriptor: PluginDescriptor = PluginDescriptor("fake-$id", "1.0.0")

        override fun onLoad(ctx: CoreContext) = Unit

        override fun onStart() = Unit

        override fun onStop() = Unit

        override fun onUnload() = Unit

        override suspend fun run(ctx: CheckContext): Report = Report(id, emptyList())
    }

    private fun declared(vararg items: CheckItem) = ChecksConfigYaml.declaredKeysOf(items.toList())

    // ======================================================================
    // 1. 声明过的键不再告警 / 真笔误仍然告警
    // ======================================================================

    @Test
    @DisplayName("★ 声明过的插件键 ⇒ 不再产生『本层不认识』的警告（本次修复的直接收益）")
    fun `声明过的键不再告警`() {
        val withoutDecl = ChecksConfigYaml.parse(config)
        // 未声明时：`board_expectations` / `properties` 会被当未知键（这正是 lead 实跑看到的那两条）
        assertTrue(
            withoutDecl.warnings.any { it.contains("board_expectations") || it.contains("properties") },
            "前提：未声明时它们确实会被报未知（否则本测试测不到东西）：${withoutDecl.warnings}",
        )

        val declared =
            ChecksConfigYaml.parse(
                config,
                declaredPluginKeys =
                    declared(
                        FakeCheckItem("1", setOf("board_expectations")),
                        FakeCheckItem("10", setOf("properties")),
                    ),
            )

        assertEquals(emptyList<String>(), declared.warnings, "声明过的键不该再告警：${declared.warnings}")
        assertEquals(
            mapOf("1" to listOf("check.board_expectations"), "10" to listOf("check.properties")),
            declared.passedThrough,
        )
        // ★ 且兜底集没被用到 ⇒ 真实插件全部声明后，兜底集可以删（这就是删除依据）
        assertEquals(emptySet<String>(), declared.passedThroughByFallback)
    }

    @Test
    @DisplayName("★ 真笔误仍然告警：`propertes`（少一个 i）—— 这是本次修复的**主要收益**")
    fun `笔误仍然告警`() {
        val typo =
            config.replace(
                "properties: [rx_port_fault, tx_port_fault]",
                "propertes: [rx_port_fault, tx_port_fault]",
            )

        val parsed =
            ChecksConfigYaml.parse(
                typo,
                declaredPluginKeys =
                    declared(
                        FakeCheckItem("1", setOf("board_expectations")),
                        FakeCheckItem("10", setOf("properties")),
                    ),
            )

        assertEquals(1, parsed.warnings.size, parsed.warnings.toString())
        assertTrue(parsed.warnings.single().contains("propertes"), parsed.warnings.toString())
        assertTrue(parsed.warnings.single().contains("10"), parsed.warnings.toString())
        // 只是警告，不拦路（§14.4 没要求"未知键即错误"；这条默认有测试钉着）
        assertTrue(parsed.ok, parsed.describe())
    }

    // ======================================================================
    // 2. 未声明的插件：行为与扩展前一致
    // ======================================================================

    @Test
    @DisplayName("★ 未声明键的插件（configKeys 为空）⇒ 行为与扩展前**一致**：兜底集照旧生效，其它键照旧告警")
    fun `未声明的插件行为不变`() {
        val undeclared = declared(FakeCheckItem("1", emptySet()), FakeCheckItem("10", emptySet()))
        val withRoleRules =
            ChecksConfigYaml.parse(
                """
                checks:
                  - id: "1"
                    subject: board
                    metric: m
                    rule: { kind: equals, value: X }
                    role_rules: [ { role: BUSINESS, ports: [P1] } ]
                """.trimIndent(),
                declaredPluginKeys = undeclared,
            )

        // 兜底集里的键：不告警（与 t23 一致）
        assertEquals(emptyList<String>(), withRoleRules.warnings, withRoleRules.warnings.toString())
        // 但"只有兜底在撑"要如实标出来（删除依据）——
        // ⚠️ 只标**这条配置里真的出现**的键（`not_applicable_ports` 没写，就不该被算成"兜底在用"）
        assertEquals(setOf("role_rules"), withRoleRules.passedThroughByFallback)
        // 兜底集之外的键：与扩展前一样告警（既没更严也没更松）
        val other =
            ChecksConfigYaml.parse(
                """
                checks:
                  - id: "1"
                    subject: board
                    metric: m
                    rule: { kind: equals, value: X }
                    board_expectations: [ { component: A, model: B } ]
                """.trimIndent(),
                declaredPluginKeys = undeclared,
            )
        assertEquals(1, other.warnings.size, other.warnings.toString())
        assertTrue(other.warnings.single().contains("board_expectations"), other.warnings.toString())
    }

    @Test
    @DisplayName("声明了宿主已解释的键 ⇒ 归入 known，三类仍互斥（不得同时出现在 passedThrough）")
    fun `声明宿主已知键不破坏互斥`() {
        val parsed =
            ChecksConfigYaml.parse(
                """
                checks:
                  - id: "1"
                    subject: board
                    metric: m
                    rule: { kind: equals, value: X }
                    board_expectations: [ { component: A, model: B } ]
                """.trimIndent(),
                declaredPluginKeys = declared(FakeCheckItem("1", setOf("rule", "metric", "board_expectations"))),
            )

        assertEquals(emptyList<String>(), parsed.warnings, parsed.warnings.toString())
        // `board_expectations` 是插件域键（进 passedThrough）；`rule`/`metric` 由宿主解释
        assertEquals(mapOf("1" to listOf("check.board_expectations")), parsed.passedThrough)

        val survey =
            KeySurvey.classify(
                keys = setOf("rule", "metric", "board_expectations"),
                known = setOf("rule", "metric"),
                passThrough = setOf("rule", "board_expectations"),
            )
        assertEquals(setOf("rule", "metric"), survey.known)
        assertEquals(setOf("board_expectations"), survey.passedThrough, "声明了宿主已知键时不得两边都算")
        assertEquals(emptySet<String>(), survey.unknown)
    }

    @Test
    @DisplayName("declaredKeysOf：从检查项实例收集 checkId → 键集（引擎/启动层接线用）")
    fun `收集声明`() {
        val map =
            ChecksConfigYaml.declaredKeysOf(
                listOf(FakeCheckItem("1", setOf("a")), FakeCheckItem("10", setOf("b", "c"))),
            )
        assertEquals(mapOf("1" to setOf("a"), "10" to setOf("b", "c")), map)
    }

    // ======================================================================
    // 2b. 内层插件键：`rule.when_unused`（检查项 11，t24 实跑报的第三条假警报）
    // ======================================================================

    @Test
    @DisplayName("★ 内层插件键按**路径**声明：`rule.when_unused` 不再告警（而 `rule.kind` 仍是宿主 known）")
    fun `内层插件键按路径声明`() {
        val cfg =
            """
            checks:
              - id: "11"
                subject: port
                metric: cross_links
                rule: { kind: present_in_any_link, when_unused: skip }
            """.trimIndent()

        // 未声明 ⇒ 与 lead 实跑一致：报在 `rule` 节里，且**给出路径**
        val undeclared = ChecksConfigYaml.parse(cfg)
        assertEquals(1, undeclared.warnings.size, undeclared.warnings.toString())
        assertTrue(undeclared.warnings.single().contains("rule.when_unused"), undeclared.warnings.toString())

        // 按路径声明 ⇒ 不再告警，且 passedThrough 记的是**完整路径**
        val declared = ChecksConfigYaml.parse(cfg, declaredPluginKeys = mapOf("11" to setOf("rule.when_unused")))
        assertEquals(emptyList<String>(), declared.warnings, declared.warnings.toString())
        assertEquals(mapOf("11" to listOf("rule.when_unused")), declared.passedThrough)
    }

    @Test
    @DisplayName("★★ 声明内层键**不会**把整个 `rule` 变成透传：§14.4-2 的 kind 闭集校验照旧生效")
    fun `声明内层键不影响闭集校验`() {
        val badKind =
            """
            checks:
              - id: "11"
                subject: port
                metric: cross_links
                rule: { kind: 我编的kind, when_unused: skip }
            """.trimIndent()

        val parsed = ChecksConfigYaml.parse(badKind, declaredPluginKeys = mapOf("11" to setOf("rule.when_unused")))

        assertFalse(parsed.ok, "kind 不在 §14.1 闭集里必须仍然报错（这正是『别把整个 rule 标成透传』的理由）")
        assertTrue(
            parsed.errors.any { it.field == "rule.kind" },
            "错误要落在 rule.kind 上：${parsed.errors}",
        )
        // 而 `rule.when_unused` 这条合法内层键不该出现在警告里
        assertFalse(parsed.warnings.any { it.contains("when_unused") }, parsed.warnings.toString())
    }

    @Test
    @DisplayName("★ 反例：把整个 `rule` 声明成透传**也**不能消掉内层未知键（声明粒度是路径）")
    fun `整对象声明无效`() {
        val parsed =
            ChecksConfigYaml.parse(
                """
                checks:
                  - id: "11"
                    subject: port
                    metric: cross_links
                    rule: { kind: present_in_any_link, 拼错的键: 1 }
                """.trimIndent(),
                // 有人可能想"图省事"声明整个 rule —— 本层刻意不认这种写法
                declaredPluginKeys = mapOf("11" to setOf("rule")),
            )
        assertEquals(1, parsed.warnings.size, parsed.warnings.toString())
        assertTrue(parsed.warnings.single().contains("rule.拼错的键"), parsed.warnings.toString())
    }

    // ======================================================================
    // 3. 用**真实插件**的声明跑一遍 lead 报的那两条 [需要 testImplementation(:plugin-checkitem)]
    //
    // ⚠️ 这一组刻意保留对具体插件的测试依赖，理由：它是唯一能证明
    //    "插件真的按契约声明了、宿主真的不再误报"的端到端证据；
    //    前面的用例都只用假插件，故这层绑定只多付一次、换的是这条证据。
    // ======================================================================

    @Test
    @DisplayName("★★ 真实插件声明 ⇒ lead 实跑报的那两条（board_expectations / properties）不再出现，且兜底集未被用到")
    fun `真实插件声明后不再误报`() {
        val items =
            listOf(
                BoardConfigCheckItem(),
                BoardStatusCheckItem(),
                InputPowerCheckItem(),
                OutputPowerCheckItem(),
                LaserBiasCheckItem(),
                SourceOutputPowerCheckItem(),
                PortFaultLedCheckItem(),
                PortUsageCheckItem(),
            )
        val declaredKeys = ChecksConfigYaml.declaredKeysOf(items)
        assertTrue(declaredKeys.size >= 8, "8 个检查项都应当声明：$declaredKeys")

        // lead 实跑的那份配置形态：检查项 1 用 board_expectations，检查项 10 用 properties
        val parsed = ChecksConfigYaml.parse(reportedConfig, declaredPluginKeys = declaredKeys)

        assertEquals(emptyList<String>(), parsed.warnings, "lead 报的假警报必须消失：${parsed.warnings}")
        assertFalse(parsed.describe().contains("不认识的键"), parsed.describe())
        // ★ 全部靠声明撑着 ⇒ 兜底集对这份配置已经无用（可以删的依据）
        assertEquals(
            emptySet<String>(),
            parsed.passedThroughByFallback,
            "真实插件都已声明，兜底集不该再被用到（这是删除 HANDOFF 兜底键的依据）",
        )

        // 三条假警报（board_expectations / properties / rule.when_unused）都该消失
        assertEquals(emptyList<String>(), parsed.warnings)

        // ★ 反向：同一条链上，真笔误依然会被抓出来
        val typo = reportedConfig.replace("properties:", "propertes:")
        val withTypo = ChecksConfigYaml.parse(typo, declaredPluginKeys = declaredKeys)
        assertEquals(1, withTypo.warnings.size, withTypo.warnings.toString())
        assertTrue(withTypo.warnings.single().contains("propertes"), withTypo.warnings.toString())
    }

    /** lead 实跑时报出假警报的那份配置形态（检查项 1 / 10 / 3 的关键键都在）。 */
    private val reportedConfig =
        """
        version: 1
        defaults:
          power_no_light_dbm: -60.0
          missing_data_policy: report
        checks:
          - id: "1"
            enabled: true
            subject: board
            where: { component_type: [OCS] }
            metric: components.state.description
            rule: { kind: equals, value: TKP1OM256 }
            board_expectations:
              - { component: OCS-1-1, model: TKP1OM256 }
            expected_component_count: 1
          - id: "3"
            enabled: true
            subject: port
            where: { port_role: [BUSINESS, SR1] }
            metric: optical_port.state.input_power.instant
            rule: { kind: equals_when_idle, value_dbm: -60.0 }
            role_rules:
              - { role: BUSINESS, name_regex: "^PORT-1-1-(B?[0-9]{1,3})${'$'}" }
              - { role: SR1, ports: [PORT-1-1-SR1] }
            not_applicable_ports: [PORT-1-11-MONT, PORT-1-11-MONR]
          - id: "10"
            enabled: true
            subject: port
            where: { port_role: [BUSINESS] }
            metric: properties.rx_port_fault
            rule: { kind: all_false }
            properties: [rx_port_fault, tx_port_fault]
          - id: "11"
            enabled: true
            subject: port
            metric: cross_links
            rule: { kind: present_in_any_link, when_unused: skip }
        """.trimIndent()
}
