/*
 * OECM — plugin-checkitem (test)
 * §14 配置的读取与校验（本插件拒绝执行它无法忠实执行的配置）
 *
 * ============================================================================
 * 【为什么一个插件也要认真校验配置】
 *
 * §14.4 把"启动即校验，失败即拒绝启动"定为配置层的责任。本插件不是配置层，
 * 但它必须拒绝**自己无法忠实执行**的配置，否则失效形态无一例外是"报告全绿"：
 *
 *   - `where` 里出现本项不认识的筛选键（board_model）→ 静默忽略 = 检查了范围外的对象
 *   - 角色名写成 `SR` / `MON`（历史 bug）→ 按字面匹配零命中 = 整组端口没被检查
 *   - `role_overrides` 的角色集不被外层 where 覆盖 → 死配置，override 永远不生效
 *   - 缺 `role_rules` → 若代码按前缀猜角色，命名一变整组端口被静默判成别的角色
 *
 * 四条的现场表现都是"没有任何 FAIL"，而全绿是最贵的错——它让人相信不需要再查。
 * ============================================================================
 */
package com.oecm.checkitem

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class CheckConfigValidationTest {
    private fun read(node: Map<String, Any?>): CheckConfig = CheckConfigReader.read(node)

    private fun rejection(node: Map<String, Any?>): CheckConfigException =
        assertThrows(CheckConfigException::class.java) { read(node) }

    // ========================================================================
    // 正常路径
    // ========================================================================

    @Test
    @DisplayName("§14.3 检查项 3 的配置（含 role_rules）能完整解析，且每个字段都落到类型上")
    fun validConfigParses() {
        val cfg = read(Cfg.check3())

        assertEquals(RuleKind.POWER_BY_FIBER_PRESENCE, cfg.baseRule.kind)
        assertEquals(-60.0, cfg.baseRule.thresholdDbm)
        assertEquals(
            setOf(PortRole.BUSINESS, PortRole.SR1, PortRole.SR2, PortRole.MONT, PortRole.MONR),
            cfg.scopeRoles,
        )
        assertEquals(1, cfg.overrides.size)
        assertEquals(
            setOf(PortRole.SR1, PortRole.SR2, PortRole.MONT, PortRole.MONR),
            cfg.overrides[0].roles,
        )
        assertEquals(RuleKind.NOT_EQUALS, cfg.overrides[0].rule.kind)
        // ⚠️ #3 现在**拒绝** cross_aware（"空闲"从交叉成员推出来这件事已被真机证据证伪），
        //    故 Cfg.check3 缺省不写它，解析结果必须是 false。这一条同时是"防线还在"的证据。
        assertFalse(cfg.crossAware, "检查项 3 的配置不该带 cross_aware（profile 会拒绝它）")
        assertEquals(Cfg.DEVICE_ROLE_TABLE.size, cfg.roleRules.size)
        assertEquals(Cfg.NOT_APPLICABLE.toSet(), cfg.notApplicablePorts)
        assertEquals(MissingDataPolicy.REPORT, cfg.missingDataPolicy)
        assertEquals("BUSINESS,MONR,MONT,SR1,SR2", cfg.scopeText)
    }

    @Test
    @DisplayName("§15 红线 5 角色判定来自配置：精确名单优先于正则，且未知口返回 null（不猜）")
    fun roleResolutionComesFromConfig() {
        val cfg =
            read(
                Cfg.check3(
                    // 外层 where 与角色规则必须自洽（否则 §14.4-4 会先拒——那由另一条用例覆盖）
                    whereRoles = listOf("BUSINESS", "SR1"),
                    withOverrides = false,
                    roleRules =
                        listOf(
                            mapOf("role" to "BUSINESS", "name_regex" to "^PORT-1-1-.*$"),
                            mapOf("role" to "SR1", "ports" to listOf("PORT-1-1-SR1")),
                        ),
                ),
            )
        assertEquals(PortRole.SR1, cfg.roleOf("PORT-1-1-SR1"), "精确名单优先于正则（两者都命中时）")
        assertEquals(PortRole.BUSINESS, cfg.roleOf("PORT-1-1-7"), "正则命中的端口")
        assertEquals(null, cfg.roleOf("PORT-1-11-ST1"), "没有任何规则命中 → null，不得猜")
    }

    @Test
    @DisplayName("role_overrides 只对声明的角色生效，其余角色用基础判据")
    fun overrideAppliesOnlyToDeclaredRoles() {
        val cfg = read(Cfg.check3())
        assertEquals(RuleKind.NOT_EQUALS, cfg.ruleFor(PortRole.SR1).kind)
        assertEquals(RuleKind.NOT_EQUALS, cfg.ruleFor(PortRole.MONR).kind)
        assertEquals(RuleKind.POWER_BY_FIBER_PRESENCE, cfg.ruleFor(PortRole.BUSINESS).kind, "未声明 override 的角色用 rule")
    }

    @Test
    @DisplayName("cross_aware 可为字符串形式（YAML 手写常见），缺省为 false")
    fun crossAwareToleratesStringBoolean() {
        assertTrue(read(Cfg.check3(crossAware = true)).crossAware)
        val asString = Cfg.check3().toMutableMap().also { it["cross_aware"] = "true" }
        assertTrue(read(asString).crossAware, "字符串 'true' 应被接受")
        val absent = Cfg.check3().toMutableMap().also { it.remove("cross_aware") }
        assertFalse(read(absent).crossAware, "缺省为 false（保守：不假装知道交叉态）")
    }

    @Test
    @DisplayName("§14.2 where 可以不限定角色：此时全部角色都参与判定")
    fun absentWhereMeansNoRoleFilter() {
        val cfg = read(Cfg.check3(whereRoles = null, withOverrides = false))
        assertTrue(cfg.scopeRoles.isEmpty())
        assertEquals("", cfg.scopeText)
    }

    // ========================================================================
    // 判据与阈值
    // ========================================================================

    @Test
    @DisplayName("§14.4 缺 rule → 拒绝（判据必须由配置给出）")
    fun missingRuleIsRejected() {
        val node = Cfg.check3().toMutableMap().also { it.remove("rule") }
        val ex = rejection(node)
        assertTrue(ex.message!!.contains(CheckConfigKeys.RULE), ex.message!!)
    }

    @Test
    @DisplayName("§14.4-2 kind 闭集：把别的检查项的 kind 抄进本项 → 拒绝并列出两个集合")
    fun unknownKindIsRejectedWithBothVocabularies() {
        val ex = rejection(Cfg.check3(kind = "all_false"))
        assertTrue(ex.message!!.contains("all_false"), ex.message!!)
        assertTrue(ex.message!!.contains("equals_when_idle"), "应列出本项实现的 kind：${ex.message}")
        assertTrue(ex.message!!.contains("blacklist_absent"), "应列出 §14.1 词汇表全集：${ex.message}")
        assertTrue(ex.message!!.contains("抄错了行"), "应指出最常见的成因：${ex.message}")
    }

    @Test
    @DisplayName("§14.4-2 kind 为空 → 拒绝")
    fun blankKindIsRejected() {
        val ex = rejection(Cfg.check3(kind = " "))
        assertTrue(ex.message!!.contains(CheckConfigKeys.KIND), ex.message!!)
    }

    @Test
    @DisplayName("§14.4-5 role_overrides 的规则缺判据/阈值 → 拒绝（不能只校验基础 rule）")
    fun overrideRuleWithoutThresholdIsRejected() {
        val ex =
            rejection(
                Cfg.check3(overrideValueDbm = null, includeDefaults = false, defaultsPowerNoLight = null),
            )
        assertTrue(ex.message!!.contains("role_overrides"), "必须指出是 override 里的问题：${ex.message}")
    }

    // ========================================================================
    // 角色闭集与 scope 一致性
    // ========================================================================

    @Test
    @DisplayName("§14.4-4 ★ 历史 bug 的角色名 `SR` / `MON` / `MGMT` 一律拒绝，并给出正确写法")
    fun outOfClosedSetRoleNamesAreRejected() {
        for (bad in listOf("SR", "MON", "MGMT")) {
            val ex = rejection(Cfg.check3(whereRoles = listOf("BUSINESS", bad)))
            assertTrue(ex.message!!.contains(bad), "错误信息应点名非法角色：${ex.message}")
            assertTrue(ex.message!!.contains("SR1"), "应给出正确写法 SR1/SR2：${ex.message}")
            assertTrue(ex.message!!.contains("MONT"), "应给出正确写法 MONT/MONR：${ex.message}")
            assertTrue(
                ex.message!!.contains("报告里看不到任何 FAIL"),
                "应说明后果（静默失效）：${ex.message}",
            )
        }
    }

    @Test
    @DisplayName("§14.4-4 role_overrides 里的闭集外角色同样拒绝")
    fun outOfClosedSetRoleInOverrideIsRejected() {
        val ex = rejection(Cfg.check3(overrideRoles = listOf("SR")))
        assertTrue(ex.message!!.contains("role_overrides"), ex.message!!)
    }

    @Test
    @DisplayName("§14.4-5 ★ override 的角色集必须被外层 where 覆盖，否则是死配置")
    fun overrideNotCoveredByWhereIsRejected() {
        val ex = rejection(Cfg.check3(whereRoles = listOf("BUSINESS"), overrideRoles = listOf("SR1")))
        assertTrue(ex.message!!.contains("死配置"), ex.message!!)
        assertTrue(ex.message!!.contains("SR1"), ex.message!!)
    }

    @Test
    @DisplayName("§14.4-5 有 role_overrides 但 where 未限定 port_role → 拒绝")
    fun overrideWithoutWhereIsRejected() {
        val ex = rejection(Cfg.check3(whereRoles = null))
        assertTrue(ex.message!!.contains("override 永不触发"), ex.message!!)
    }

    @Test
    @DisplayName("§14.4-5 override 的 port_role 为空集 → 拒绝（空集永远不命中）")
    fun emptyOverrideRolesRejected() {
        val ex = rejection(Cfg.check3(overrideRoles = emptyList()))
        assertTrue(ex.message!!.contains("不得为空"), ex.message!!)
    }

    @Test
    @DisplayName("§14.4-4 ★ where 声明的角色必须能被 role_rules 产生，否则整组端口静默不被检查")
    fun whereRoleWithNoProducingRuleIsRejected() {
        // where 要查 MONT，但角色表里没有 MONT 规则 → 该组端口永远不会被判定
        val ex =
            rejection(
                Cfg.check3(
                    whereRoles = listOf("BUSINESS", "MONT"),
                    overrideRoles = listOf("MONT"),
                    roleRules =
                        listOf(
                            mapOf("role" to "BUSINESS", "name_regex" to "^PORT-1-1-[0-9]+$"),
                        ),
                ),
            )
        assertTrue(ex.message!!.contains("MONT"), ex.message!!)
        assertTrue(ex.message!!.contains("静默失效"), "应说明这是 §14.4-4 点名的失效：${ex.message}")
    }

    // ========================================================================
    // role_rules 本身（本插件依赖的判定规则来源）
    // ========================================================================

    @Test
    @DisplayName("§15 红线 5 ★ 缺 role_rules → 拒绝，且明确指出不得按前缀猜")
    fun missingRoleRulesIsRejected() {
        val ex = rejection(Cfg.check3(roleRules = null))
        assertTrue(ex.message!!.contains(CheckConfigKeys.ROLE_RULES), ex.message!!)
        assertTrue(ex.message!!.contains("红线 5"), ex.message!!)
        assertTrue(ex.message!!.contains("前缀"), "必须说明为什么不能猜前缀：${ex.message}")
    }

    @Test
    @DisplayName("role_rules 的空列表与缺省等价（都不能产生任何角色）")
    fun emptyRoleRulesIsRejected() {
        val ex = rejection(Cfg.check3(roleRules = emptyList()))
        assertTrue(ex.message!!.contains(CheckConfigKeys.ROLE_RULES), ex.message!!)
    }

    @Test
    @DisplayName("一条什么都不匹配的角色规则（既无 ports 也无 name_regex）→ 拒绝")
    fun roleRuleWithoutMatcherIsRejected() {
        val ex =
            rejection(
                Cfg.check3(roleRules = listOf(mapOf("role" to "BUSINESS"))),
            )
        assertTrue(ex.message!!.contains(CheckConfigKeys.NAME_REGEX), ex.message!!)
        assertTrue(ex.message!!.contains("静默失效"), ex.message!!)
    }

    @Test
    @DisplayName("同一角色多条规则 → 拒绝（否则'哪条生效'取决于声明顺序）")
    fun duplicateRoleRulesAreRejected() {
        val ex =
            rejection(
                Cfg.check3(
                    roleRules =
                        listOf(
                            mapOf("role" to "BUSINESS", "name_regex" to "^PORT-1-1-[0-9]+$"),
                            mapOf("role" to "BUSINESS", "name_regex" to "^PORT-1-1-B[0-9]+$"),
                            mapOf("role" to "SR1", "ports" to listOf("PORT-1-1-SR1")),
                            mapOf("role" to "SR2", "ports" to listOf("PORT-1-1-SR2")),
                            mapOf("role" to "MONT", "ports" to listOf("PORT-1-1-MONT")),
                            mapOf("role" to "MONR", "ports" to listOf("PORT-1-1-MONR")),
                        ),
                ),
            )
        assertTrue(ex.message!!.contains("BUSINESS"), ex.message!!)
        assertTrue(ex.message!!.contains("合并为一条"), ex.message!!)
    }

    @Test
    @DisplayName("非法正则 / 空端口名 → 拒绝")
    fun malformedRoleRuleIsRejected() {
        val badRegex =
            rejection(
                Cfg.check3(roleRules = listOf(mapOf("role" to "BUSINESS", "name_regex" to "[unclosed"))),
            )
        assertTrue(badRegex.message!!.contains("正则"), badRegex.message!!)

        val blankPort =
            rejection(
                Cfg.check3(
                    roleRules =
                        listOf(
                            mapOf("role" to "BUSINESS", "ports" to listOf("  ")),
                        ),
                ),
            )
        assertTrue(blankPort.message!!.contains("空字符串"), blankPort.message!!)
    }

    // ========================================================================
    // where / not_applicable_ports / policy
    // ========================================================================

    @Test
    @DisplayName("§14.2 where 里出现本项不认识的筛选键 → 拒绝（不得静默忽略筛选）")
    fun unsupportedWhereKeyIsRejected() {
        val ex = rejection(Cfg.check3(whereKey = "board_model"))
        assertTrue(ex.message!!.contains("board_model"), ex.message!!)
        assertTrue(ex.message!!.contains("无法执行的筛选键"), ex.message!!)
    }

    @Test
    @DisplayName("not_applicable_ports 含空字符串 → 拒绝")
    fun blankNotApplicablePortIsRejected() {
        val ex = rejection(Cfg.check3(notApplicable = listOf("PORT-1-11-MONT", "")))
        assertTrue(ex.message!!.contains(CheckConfigKeys.NOT_APPLICABLE_PORTS), ex.message!!)
    }

    @Test
    @DisplayName("§14.3 missing_data_policy 取值必须是 report/fail（`pass` 已按产品裁决移除）")
    fun invalidMissingDataPolicyIsRejected() {
        val ex = rejection(Cfg.check3(missingDataPolicy = "ignore"))
        assertTrue(ex.message!!.contains("ignore"), ex.message!!)
        assertTrue(ex.message!!.contains("report"), ex.message!!)
    }

    @Test
    @DisplayName("★★ 缺失不得视为通过：`missing_data_policy: pass` 必须在**配置期**被拒（不是运行期悄悄放过）")
    fun passPolicyIsRejectedAtConfigTime() {
        // 产品裁决（2026-11）：「数据缺失是异常，不应视作 PASS」。
        // 这条网钉的是**失败时机**：必须是配置期抛错、并说明已移除；
        // 若哪天有人把 PASS 加回枚举，这里立刻变红。
        val ex = rejection(Cfg.check3(missingDataPolicy = "pass"))
        assertTrue(ex.message!!.contains("pass"), "报错必须提到那个非法取值：" + ex.message!!)
        assertTrue(
            ex.message!!.contains("report") && ex.message!!.contains("fail"),
            "报错必须列出**合法取值**（report/fail），让现场知道改什么：" + ex.message!!,
        )
        assertTrue(
            !ex.message!!.contains("report/pass/fail") && !ex.message!!.contains("report|pass|fail"),
            "报错里不得再把 pass 列为合法取值：" + ex.message!!,
        )
    }

    @Test
    @DisplayName("§14.1 阈值只认 dBm 类 kind 的 value_dbm（非 dBm kind 走别的检查项）")
    fun nonDbmKindsBelongToOtherChecks() {
        // 检查项 5/6 用 not_equals（dBm）与 greater_than_zero（mA）；后者在本项一律拒绝。
        val ex = rejection(Cfg.check3(kind = "greater_than_zero"))
        assertTrue(ex.message!!.contains("greater_than_zero"), ex.message!!)
        assertTrue(
            ex.message!!.contains("greater_than_zero"),
            "错误信息应把配置里的 kind 原样回显，便于定位抄错的行：${ex.message}",
        )
    }

    @Test
    @DisplayName("空配置（连 rule 都没有）→ 拒绝而不是返回一个'什么都不查'的配置")
    fun emptyConfigIsRejected() {
        val ex = rejection(emptyMap())
        assertTrue(ex.message!!.contains(CheckConfigKeys.RULE), ex.message!!)
    }
}
