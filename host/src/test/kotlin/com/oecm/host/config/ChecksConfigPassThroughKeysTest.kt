package com.oecm.host.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * 「已知键 / 透传键 / 未知键」三分法的行为契约（t23）。
 *
 * ============================================================================
 * 【为什么这三分的区别值得一组专门的测试】
 *
 * `role_rules` / `not_applicable_ports` 是 **plugin-checkitem 的必填语义**
 * （缺 `role_rules` 插件直接拒绝运行，§15 红线 5），却在 t23 之前落在
 * "本层不认识的键"里，被报了一句**误导的**警告（本层其实认识、只是不解释）。
 *
 * 当时的失效是温和的（只是警告）。但它埋着一颗雷：
 *
 * > 一旦有人把"未知键"从**警告**收紧成**错误**（一个很自然的加固方向），
 * > **合法且必需的配置会在启动期被拒**——而症状与该改动看起来毫无关系。
 *
 * 故本组测试钉住的是**分类**，不是措辞：
 *   1. 透传键 ⇒ 不报警，但**仍然**原样进 `raw()`（这是它们存在的意义）
 *   2. 真未知键 ⇒ 仍然是警告（透传集不得变成"什么都收"的兜底）
 *   3. 未知键 ⇒ **默认是警告，不是错误**（将来若要收紧，必须显式加开关并改测试）
 * ============================================================================
 */
class ChecksConfigPassThroughKeysTest {
    private val withPassThrough =
        """
        version: 1
        defaults: { power_no_light_dbm: -60.0 }
        checks:
          - id: "3"
            subject: port
            where: { port_role: [BUSINESS, SR1] }
            metric: optical_port.state.input_power.instant
            rule: { kind: equals_when_idle, value_dbm: -60.0 }
            role_rules:
              - { role: BUSINESS, name_regex: "^PORT-1-1-(B?[0-9]{1,3})${'$'}" }
              - { role: SR1, ports: [PORT-1-1-SR1] }
            not_applicable_ports: [PORT-1-11-MONT, PORT-1-11-MONR]
        """.trimIndent()

    // ======================================================================
    // 1. 透传键：不报警，但仍然读得到
    // ======================================================================

    @Test
    @DisplayName("★ 含 role_rules / not_applicable_ports 的配置**不再产生**『本层不认识』的警告")
    fun `透传键不产生未知键警告`() {
        val parsed = ChecksConfigYaml.parse(withPassThrough)

        assertTrue(parsed.ok, parsed.describe())
        assertEquals(emptyList<String>(), parsed.warnings, "透传键不该产生任何未知键警告：${parsed.warnings}")
        assertFalse(parsed.describe().contains("不认识的键"), parsed.describe())
    }

    @Test
    @DisplayName("★ 但它们是**有登记**的：passedThrough 结构化列出（checkId → 键），而不是悄悄放过")
    fun `透传键结构化登记`() {
        val parsed = ChecksConfigYaml.parse(withPassThrough)

        assertEquals(
            mapOf("3" to listOf("check.not_applicable_ports", "check.role_rules")),
            parsed.passedThrough,
        )
        // 措辞与"警告"分开（本层认识、只是不解释）
        assertTrue(parsed.describe().contains("透传键"), parsed.describe())
        assertTrue(parsed.describe().contains("本层不解释"), parsed.describe())
    }

    @Test
    @DisplayName("★ 透传键仍然原样进 raw()：插件读得到（这是它们存在的意义）")
    fun `透传键仍然进 raw`() {
        val parsed = ChecksConfigYaml.parse(withPassThrough)
        val raw = parsed.document!!.viewFor("3")!!.raw()

        val rules = raw["role_rules"] as List<*>
        assertEquals(2, rules.size)
        val first = rules[0] as Map<*, *>
        assertEquals("BUSINESS", first["role"])
        assertEquals("^PORT-1-1-(B?[0-9]{1,3})$", first["name_regex"])
        assertEquals(listOf("PORT-1-11-MONT", "PORT-1-11-MONR"), raw["not_applicable_ports"])
    }

    // ======================================================================
    // 2. 真未知键：仍然是警告（透传集不是"什么都收"）
    // ======================================================================

    @Test
    @DisplayName("★ 真正的未知键**仍然是警告**（透传集不得做成『什么都收』的兜底）")
    fun `真未知键仍然警告`() {
        val parsed =
            ChecksConfigYaml.parse(
                """
                checks:
                  - id: "3"
                    subject: port
                    metric: m
                    rule: { kind: equals_when_idle, value_dbm: -60.0 }
                    拼错的键: 1
                """.trimIndent(),
            )

        assertEquals(1, parsed.warnings.size, parsed.warnings.toString())
        assertTrue(parsed.warnings.single().contains("不认识的键"), parsed.warnings.toString())
        assertTrue(parsed.warnings.single().contains("拼错的键"), parsed.warnings.toString())
        assertEquals(emptyMap<String, List<String>>(), parsed.passedThrough)
    }

    @Test
    @DisplayName("★ 混合场景：警告里**只**出现未知键，透传键只出现在 passedThrough")
    fun `混合场景分类正确`() {
        val parsed =
            ChecksConfigYaml.parse(
                """
                checks:
                  - id: "3"
                    subject: port
                    metric: m
                    rule: { kind: equals_when_idle, value_dbm: -60.0 }
                    role_rules:
                      - { role: BUSINESS, ports: [PORT-1-1-1] }
                    not_applicable_ports: [PORT-1-11-MONT]
                    拼错的键: 1
                """.trimIndent(),
            )

        val warning = parsed.warnings.single()
        assertTrue(warning.contains("拼错的键"), warning)
        assertFalse(warning.contains("role_rules"), "透传键不得出现在未知键警告里：$warning")
        assertFalse(warning.contains("not_applicable_ports"), warning)
        assertEquals(listOf("check.not_applicable_ports", "check.role_rules"), parsed.passedThrough.getValue("3"))
    }

    @Test
    @DisplayName("★ 钉住默认：未知键**是警告而不是错误**（若将来收紧成错误，必须显式改这条测试）")
    fun `未知键默认不拦路`() {
        val parsed =
            ChecksConfigYaml.parse(
                """
                checks:
                  - id: "3"
                    subject: port
                    metric: m
                    rule: { kind: equals_when_idle, value_dbm: -60.0 }
                    未来的扩展键: { a: 1 }
                """.trimIndent(),
            )

        assertTrue(parsed.ok, "未知键不得让启动失败（§14.3 的 schema 仍在演进）：${parsed.describe()}")
        assertTrue(parsed.errors.isEmpty())
        assertTrue(parsed.warnings.isNotEmpty(), "但必须有声音：${parsed.describe()}")
        // 且原样透传（未知 ≠ 丢弃）：插件若认识这个未来的键，它读得到
        assertEquals("1", (parsed.document!!.viewFor("3")!!.raw()["未来的扩展键"] as Map<*, *>)["a"])
    }

    // ======================================================================
    // 3. 分类本身（纯函数级）
    // ======================================================================

    @Test
    @DisplayName("KeySurvey.classify：三类互斥且不重叠（透传键不算未知，登记键不算未知）")
    fun `分类互斥`() {
        val survey =
            KeySurvey.classify(
                keys = setOf("rule", "role_rules", "not_applicable_ports", "拼错的键"),
                known = setOf("rule", "metric"),
                passThrough = ChecksConfigYaml.FALLBACK_CHECK_KEYS,
            )

        assertEquals(setOf("rule"), survey.known)
        assertEquals(setOf("role_rules", "not_applicable_ports"), survey.passedThrough)
        assertEquals(setOf("拼错的键"), survey.unknown)
        // 三类两两不相交，并集覆盖全部键
        assertTrue((survey.known intersect survey.passedThrough).isEmpty())
        assertTrue((survey.known intersect survey.unknown).isEmpty())
        assertTrue((survey.passedThrough intersect survey.unknown).isEmpty())
        assertEquals(
            setOf("rule", "role_rules", "not_applicable_ports", "拼错的键"),
            survey.known + survey.passedThrough + survey.unknown,
        )
    }

    @Test
    @DisplayName("where / rule 节里**没有**透传键：插件自己会拒绝它不认识的筛选键（不越权代它放行）")
    fun `透传集只作用于 check 节`() {
        val parsed =
            ChecksConfigYaml.parse(
                """
                checks:
                  - id: "3"
                    subject: port
                    where: { role_rules: [x] }
                    metric: m
                    rule: { kind: equals_when_idle, value_dbm: -60.0, role_rules: 1 }
                """.trimIndent(),
            )
        // ⚠️ where 里的 role_rules 是**放错位置**的键：本层只警告（插件会按自己的域语义拒绝）
        assertTrue(
            parsed.warnings.any { it.contains("where") && it.contains("role_rules") },
            parsed.warnings.toString(),
        )
        assertTrue(parsed.passedThrough.isEmpty(), "透传只登记在 check 节：${parsed.passedThrough}")
    }
}
