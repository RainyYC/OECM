package com.oecm.host.config

import com.oecm.checkitem.CheckConfigReader
import com.oecm.checkitem.MissingDataPolicy
import com.oecm.checkitem.PortRole
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * **契约测试**：把本层（host）构造的 [CheckConfigView] 喂给**真插件**的
 * `CheckConfigReader.read(view)`，验证 `raw()` 的形状对得上真实消费者。
 *
 * ⚠️ 为什么值得让 host 的测试依赖一个具体插件（不是"顺手 import"）：
 *    §14 的判据配置链有三次交接，每一次都可能"看着对、其实没接上"：
 *      ① YAML → 内存模型（本层的解析器）
 *      ② 内存模型 → 原始节点（`raw()` 的形状）
 *      ③ 原始节点 → 插件的 `CheckConfig.read(raw)`（**插件侧的取键方式**）
 *    ①② 由 `ChecksConfigYamlTest` 覆盖；③ 只有真的把视图交给插件才验得了。
 *    ③ 的失效形态是 §14.4-4 点名的"报告全绿但实际什么都没查"——
 *    因为它**不报错**：插件要么拒绝运行（响），要么按缺省值跑（静默）。
 */
class PluginReadsHostViewTest {
    private val yaml =
        """
        version: 1
        defaults:
          power_no_light_dbm: -60.0
          missing_data_policy: report
        checks:
          - id: "3"
            enabled: true
            subject: port
            where: { port_role: [BUSINESS, SR1, MONT] }
            metric: optical_port.state.input_power.instant
            rule: { kind: equals_when_idle, value_dbm: -61.5 }
            role_overrides:
              - { port_role: [SR1], rule: { kind: not_equals, value_dbm: -61.5 } }
            cross_aware: true
            role_rules:
              - { role: BUSINESS, name_regex: "^PORT-1-1-(B?[0-9]{1,3})$" }
              - { role: SR1, ports: [PORT-1-1-SR1] }
              - { role: MONT, ports: [PORT-1-1-MONT] }
            not_applicable_ports: [PORT-1-11-MONT, PORT-1-11-MONR]
        """.trimIndent()

    @Test
    @DisplayName("★ 真插件的 CheckConfigReader 能读本层的视图：阈值/角色/规则/缺省策略全部落位")
    fun `真插件能读本层的视图`() {
        val parsed = ChecksConfigYaml.parse(yaml, source = "contract.yaml")
        assertTrue(parsed.ok, parsed.describe())
        val view = parsed.document!!.viewFor("3")!! // JUnit 的 assertNotNull 返回 void，不能当值用

        // ★ 唯一有意义的断言：把视图交给插件，让它自己解析
        val cfg = CheckConfigReader.read(view)

        // 阈值（§15 红线 4：只能来自配置）—— 逐字来自我们写进 YAML 的值
        println(cfg)
        assertEquals(true, cfg.crossAware)
        assertEquals(setOf(PortRole.BUSINESS, PortRole.SR1, PortRole.MONT), cfg.scopeRoles)
        assertEquals(3, cfg.roleRules.size)
        assertEquals(setOf("PORT-1-11-MONT", "PORT-1-11-MONR"), cfg.notApplicablePorts)
        assertEquals(MissingDataPolicy.REPORT, cfg.missingDataPolicy)
        assertInstanceOf(com.oecm.checkitem.PortRule::class.java, cfg.baseRule)
        assertEquals(1, cfg.overrides.size)
    }

    @Test
    @DisplayName("★ 反向：本层视图**没有** role_rules 时，真插件必须拒绝运行（证明它真的读了配置、不是走过场）")
    fun `缺键时真插件拒绝运行`() {
        val parsed =
            ChecksConfigYaml.parse(
                """
                checks:
                  - id: "3"
                    subject: port
                    where: { port_role: [BUSINESS] }
                    metric: m
                    rule: { kind: equals_when_idle, value_dbm: -60.0 }
                """.trimIndent(),
            )
        assertTrue(parsed.ok, parsed.describe())
        val view = parsed.document!!.viewFor("3")!!

        val e = runCatching { CheckConfigReader.read(view) }.exceptionOrNull()
        assertNotNull(e, "缺 role_rules 时插件应当拒绝（§15 红线 5）")
        assertTrue(e!!.message!!.contains("role_rules"), e.message)
    }
}
