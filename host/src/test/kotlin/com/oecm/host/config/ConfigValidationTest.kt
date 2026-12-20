package com.oecm.host.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * §14.4 配置校验 + §9.3 配置命名空间的测试。
 *
 * ## 为什么这些校验值得单独测
 *
 * §14.4 的七条规则里，"闭集外角色名必须报错"这一条有**具体的翻车历史**：
 * §14.3 的示例曾写 `where: [BUSINESS, SR, MON]` —— `SR`/`MON` 都不在 §15 闭集内，
 * 而 `MON` 在 §1.3 里根本不存在（只有 `MONT`/`MONR`）。
 * 后果不是报错，而是**按字面匹配零命中 → 这些口根本不被检查 → 报告全绿**。
 * 这类"静默失效"是本项目最需要防的形态：它表现正常，直到出事。
 *
 * 故本测试的重点是**防静默失效**：每一类错误都必须让校验**报出来**。
 */
class ConfigValidationTest {
    private val v = ChecksConfigValidator()

    private fun check(
        id: String = "1",
        enabled: Boolean? = true,
        subject: String? = "port",
        metric: String? = "optical_port.state.input_power.instant",
        where: WhereConfig? = null,
        rule: RuleConfig? = null,
        overrides: List<RoleOverrideConfig>? = null,
    ) = CheckConfig(
        id = id,
        name = "n-$id",
        enabled = enabled,
        subject = subject,
        where = where,
        metric = metric,
        rule = rule,
        roleOverrides = overrides,
    )

    private fun errors(c: CheckConfig) = v.validate(ChecksConfig(checks = listOf(c)))

    // ========================================================================
    // 一、§14.4-2 rule.kind 闭集
    // ========================================================================

    @Test
    @DisplayName("★ §14.4-2 对照①：**未知且未声明**的 rule.kind 必须报错（本意是挡住打错的 kind）")
    fun `unknown undeclared rule kind is rejected`() {
        val errs = errors(check(rule = RuleConfig(kind = "less_than", valueDbm = -60.0)))
        assertEquals(1, errs.size, "闭集外的 kind 未被拒绝：$errs")
        assertTrue(errs[0].message.contains("less_than"), "错误消息应指出非法值：${errs[0].message}")
        assertTrue(errs[0].field.contains("kind"))
        // ⚠️ 消息要**指路**：这是"打错了"还是"新判据没声明"？
        assertTrue(
            errs[0].message.contains("ruleKinds"),
            "要告诉插件作者'这是声明新判据的地方'：${errs[0].message}",
        )

        // 变异验证说明：若把放行条件放宽成"什么都收"，这条会红——
        // 而"什么都收"会让 `equal_when_idle` 这类笔误静默通过、检查项根本不判它。
    }

    @Test
    @DisplayName("★ §14.4-2 对照②：**插件声明了**的 kind 必须放行（否则装插件要先改核心源码）")
    fun `declared rule kind is accepted`() {
        val rule = RuleConfig(kind = "power_by_fiber_presence", valueDbm = -60.0)
        // 未声明时：拒（对照①的机制）
        val undeclared = v.validate(ChecksConfig(checks = listOf(check(rule = rule))))
        assertTrue(undeclared.any { it.field.contains("kind") }, "未声明时应报错：$undeclared")
        // 声明后：放行
        val declared =
            v.validate(
                ChecksConfig(checks = listOf(check(rule = rule))),
                mapOf("1" to setOf("power_by_fiber_presence")),
            )
        assertTrue(declared.isEmpty(), "插件声明过的 kind 仍被拒：$declared")
        // ⚠️ 声明是**按检查项**生效的：别的检查项声明了它，不该放行本项（否则等于全局开洞）
        val otherDeclared =
            v.validate(
                ChecksConfig(checks = listOf(check(rule = rule))),
                mapOf("11" to setOf("power_by_fiber_presence")),
            )
        assertTrue(otherDeclared.any { it.field.contains("kind") }, "别的检查项的声明不该放行本项：$otherDeclared")
    }

    @Test
    @DisplayName("★ §14.4-1 量纲规则只作用于 §14.1 的已知 kind；插件声明的 kind 由插件自己校验")
    fun `dimensional rules apply to known kinds only`() {
        // §14.1 的 not_equals：缺 value_dbm ⇒ 报错（既有行为不得被这次改动放宽）
        val known = errors(check(rule = RuleConfig(kind = "not_equals")))
        assertTrue(known.any { it.field.contains("value_dbm") }, "§14.1 kind 的量纲规则不该被放宽：$known")
        // §14.1 的 all_false：写了 value_dbm ⇒ 报错（反向规则同样不得放宽）
        val knownExtra = errors(check(rule = RuleConfig(kind = "all_false", valueDbm = -60.0)))
        assertTrue(knownExtra.any { it.field.contains("value_dbm") }, "非 dBm 类不得写 value_dbm：$knownExtra")
        // 插件声明的 kind：宿主**不认识**它的量纲约定，不猜（该不该有 value_dbm 由插件裁决）
        val declaredSet = mapOf("1" to setOf("power_by_fiber_presence"))
        assertTrue(
            v
                .validate(
                    ChecksConfig(
                        checks = listOf(check(rule = RuleConfig(kind = "power_by_fiber_presence", valueDbm = -60.0))),
                    ),
                    declaredSet,
                ).isEmpty(),
            "声明的 kind 带 value_dbm 被宿主误拒（宿主不知道它是不是 dBm 类，不该猜）",
        )
        assertTrue(
            v
                .validate(
                    ChecksConfig(checks = listOf(check(rule = RuleConfig(kind = "power_by_fiber_presence")))),
                    declaredSet,
                ).isEmpty(),
            "声明的 kind 不带 value_dbm 也不该被宿主猜成错——那是插件的裁决（§14.4-1 的责任人换了）",
        )
    }

    @Test
    @DisplayName("★ 回归：`in_whitelist`（检查项 2 早已实现的插件 kind）声明后必须可用")
    fun `previously unreachable plugin kind becomes usable`() {
        // ⚠️ 这是一处**既有缺陷**：plugin-checkitem 的 #2 早就实现了 `in_whitelist`
        //    （它不在 §14.1 里），但它**永远走不到**——配置一写就在启动期被 §14.4-2 拒掉。
        //    插件的单测绕过了宿主，所以一直没暴露。本声明的第二个理由就是它。
        val rule = RuleConfig(kind = "in_whitelist")
        assertTrue(
            v.validate(ChecksConfig(checks = listOf(check(id = "2", rule = rule)))).any { it.field.contains("kind") },
            "未声明时该被拒（这正是缺陷的形态）",
        )
        assertTrue(
            v
                .validate(
                    ChecksConfig(checks = listOf(check(id = "2", rule = rule))),
                    mapOf("2" to setOf("equals", "in_whitelist")),
                ).isEmpty(),
            "声明后必须可用：否则'插件实现了却装不上'",
        )
    }

    @Test
    @DisplayName("★ §14.4-2：§14.1 词汇表里的全部 7 个 kind 都合法")
    fun `all documented kinds are accepted`() {
        for (k in v.validKinds) {
            val rule =
                when (k) {
                    "not_equals", "equals_when_idle" -> RuleConfig(kind = k, valueDbm = -60.0)
                    "greater_than_zero", "all_false", "present_in_any_link" -> RuleConfig(kind = k)
                    "blacklist_absent" -> RuleConfig(kind = k, blacklist = listOf("X"))
                    else -> RuleConfig(kind = k, value = "v")
                }
            val errs = errors(check(rule = rule))
            assertTrue(errs.isEmpty(), "合法 kind=$k 被判为错误：$errs")
        }
    }

    @Test
    @DisplayName("rule 存在但 kind 为空 → 报错（不得静默当成'无判据'）")
    fun `missing kind is rejected`() {
        val errs = errors(check(rule = RuleConfig(kind = null)))
        assertTrue(errs.any { it.field.contains("kind") }, "kind 为空未被报出：$errs")
    }

    // ========================================================================
    // 二、§14.4-4 port_role 闭集（本项目的头号防静默失效）
    // ========================================================================

    @Test
    @DisplayName("★ §14.4-4：闭集外角色名必须报错 —— 特别是 SR / MON / MGMT 三个历史错值")
    fun `roles outside the closed set are rejected`() {
        // 这三个都是**真实写进过文档**的错值：
        //  - SR：闭集里是 SR1/SR2
        //  - MON：§1.3 根本不存在（只有 MONT/MONR）→ 零命中 → 整组口不被检查
        //  - MGMT：网管口不进光口角色闭集；加一个现实中零命中的合法值，
        //          恰好会制造它要堵的那类静默失效
        for (bad in listOf("SR", "MON", "MGMT")) {
            assertFalse(bad in v.validPortRoles, "$bad 不该在闭集里")
            val errs = errors(check(where = WhereConfig(portRole = listOf("BUSINESS", bad))))
            assertEquals(1, errs.size, "闭集外角色 $bad 未被拒绝：$errs")
            assertTrue(errs[0].field.contains("port_role"))
            // 错误消息必须给出正确写法 —— 否则运维只会知道"错了"，不知道改成什么
            assertTrue(
                errs[0].message.contains("SR1") && errs[0].message.contains("MONT"),
                "错误消息未给出正确写法：${errs[0].message}",
            )
        }
    }

    @Test
    @DisplayName("★ §14.4-4：闭集里的 9 个角色全部合法（BUSINESS/SR1/SR2/MONT/MONR/ST1-4）")
    fun `all closed set roles are accepted`() {
        val errs =
            errors(
                check(
                    where =
                        WhereConfig(
                            portRole = listOf("BUSINESS", "SR1", "SR2", "MONT", "MONR", "ST1", "ST2", "ST3", "ST4"),
                        ),
                ),
            )
        assertTrue(errs.isEmpty(), "闭集内角色被误拒：$errs")
        assertEquals(9, v.validPortRoles.size)
    }

    @Test
    @DisplayName("★ ST1-4 必须写成 ST1..ST4，集合记法 ST1-4 是非法角色名")
    fun `st range notation is rejected as a role name`() {
        val errs = errors(check(where = WhereConfig(portRole = listOf("ST1-4"))))
        assertEquals(1, errs.size, "'ST1-4' 是集合记法而非端口名，必须报错")
    }

    // ========================================================================
    // 三、§14.4-5 scope 一致性（override ⊆ 外层 where）
    // ========================================================================

    @Test
    @DisplayName("★ §14.4-5：override 角色集未被外层 where 覆盖 → 报错（死配置）")
    fun `uncovered overrides are rejected`() {
        // 这是历史真实错误：subject 限定 [BUSINESS] 而 override 写 [SR, MON]，
        // 两层 scope 互斥 → override 永不触发。
        val errs =
            errors(
                check(
                    where = WhereConfig(portRole = listOf("BUSINESS")),
                    overrides = listOf(RoleOverrideConfig(portRole = listOf("MONT", "MONR"))),
                    rule = RuleConfig(kind = "equals_when_idle", valueDbm = -60.0),
                ),
            )
        assertTrue(
            errs.any { it.field.contains("role_overrides") },
            "override 未被外层覆盖却未报错（死配置）：$errs",
        )
    }

    @Test
    @DisplayName("★ §14.4-5：有 override 但外层 where 未限定 port_role → 报错")
    fun `overrides without outer role scope are rejected`() {
        val errs =
            errors(
                check(
                    where = WhereConfig(componentType = listOf("OCS")),
                    overrides = listOf(RoleOverrideConfig(portRole = listOf("SR1"))),
                    rule = RuleConfig(kind = "not_equals", valueDbm = -60.0),
                ),
            )
        assertTrue(errs.any { it.field.contains("role_overrides") }, "缺少外层 scope 未报错：$errs")
    }

    @Test
    @DisplayName("§14.3 示例的合法形态必须通过（override ⊆ 外层）")
    fun `the documented valid shape passes`() {
        // 完全照 §14.3 检查项 3 的形态：外层 [BUSINESS,SR1,SR2,MONT,MONR]，
        // override [SR1,SR2,MONT,MONR] ⊆ 外层 ✓
        val errs =
            errors(
                check(
                    id = "3",
                    where = WhereConfig(portRole = listOf("BUSINESS", "SR1", "SR2", "MONT", "MONR")),
                    overrides =
                        listOf(
                            RoleOverrideConfig(
                                portRole = listOf("SR1", "SR2", "MONT", "MONR"),
                                rule = RuleConfig(kind = "not_equals", valueDbm = -60.0),
                            ),
                        ),
                    rule = RuleConfig(kind = "equals_when_idle", valueDbm = -60.0),
                ),
            )
        assertTrue(errs.isEmpty(), "§14.3 的合法配置被误判：$errs")
    }

    // ========================================================================
    // 四、§14.4-1 量纲
    // ========================================================================

    @Test
    @DisplayName("★ §14.4-1：非 dBm 类 kind 不得写 value_dbm")
    fun `value_dbm on non-dbm kinds is rejected`() {
        // §14.4-1 的成因：此前 schema 无法表达检查项 1/2，
        // 因为把板型码/oper-status 这类字符串塞进了唯一的数值字段。
        for (kind in listOf("equals", "greater_than_zero", "all_false", "present_in_any_link", "blacklist_absent")) {
            val errs = errors(check(rule = RuleConfig(kind = kind, valueDbm = -60.0)))
            assertTrue(
                errs.any { it.field.contains("value_dbm") },
                "kind=$kind 非 dBm 类却写了 value_dbm，未被拒绝（§14.4-1 明令禁止）：$errs",
            )
        }
    }

    @Test
    @DisplayName("★ §14.4-1：dBm 类 kind 缺 value_dbm → 报错")
    fun `dbm kinds require value_dbm`() {
        val errs = errors(check(rule = RuleConfig(kind = "not_equals", valueDbm = null)))
        assertTrue(errs.any { it.field.contains("value_dbm") }, "not_equals 缺 value_dbm 未报错：$errs")
    }

    @Test
    @DisplayName("★ §14.4-1：value_dbm 量级守卫 —— 0.1dBm 原值（-600.0）必须被拦下")
    fun `out of range value_dbm is rejected`() {
        // 这个守卫针对 §1.4-6 的经典误读：把 0.1dBm 原值当成 dBm 写进配置。
        // -600.0 是 -60.0 dBm 的 0.1dBm 原值形态。
        for (bad in listOf(-600.0, 134.0, 600.0, -900.0)) {
            val errs = errors(check(rule = RuleConfig(kind = "not_equals", valueDbm = bad)))
            assertTrue(
                errs.any { it.field.contains("value_dbm") },
                "value_dbm=$bad 超出合理光功率量级却未被拦下（§1.4-6 的误读形态）：$errs",
            )
        }

        // 反向：合法量级的阈值必须放行（否则守卫会误伤真实配置）
        for (ok in listOf(-60.0, 13.4, 5.3, -7.0, 8.0, -2.0, 0.0)) {
            val errs = errors(check(rule = RuleConfig(kind = "not_equals", valueDbm = ok)))
            assertTrue(errs.isEmpty(), "合法阈值 $ok dBm 被误拒：$errs")
        }
    }

    @Test
    @DisplayName("★ §14.4-1：defaults.power_no_light_dbm 必须是 -60.0 量级，不是 -600.0")
    fun `defaults power no light is sanity checked`() {
        val bad = v.validate(ChecksConfig(defaults = ChecksDefaultsConfig(powerNoLightDbm = -600.0)))
        assertTrue(bad.any { it.field.contains("power_no_light_dbm") }, "0.1dBm 原值形态未被拦下：$bad")

        val good = v.validate(ChecksConfig(defaults = ChecksDefaultsConfig(powerNoLightDbm = -60.0)))
        assertTrue(good.isEmpty(), "-60.0 dBm 被误拒：$good")
    }

    // ========================================================================
    // 五、§14.4-6 subject 闭集
    // ========================================================================

    @Test
    @DisplayName("★ §14.4-6：subject 必须在 {board, port, alarm, link, device} 内")
    fun `subject must be in closed set`() {
        // ⚠️ t21：闭集新增 device（检查项 8「哨兵下发结果」是设备级判据）。
        //    这条用例的**意图不变**：闭集之外的值必须被拒、闭集之内的必须放行；
        //    只是"闭集"多了一格，故 `device` 从非法样例移到了合法样例里。
        for (bad in listOf("component", "optical_port", "port_role", "devices")) {
            val errs = errors(check(subject = bad))
            assertTrue(errs.any { it.field == "subject" }, "非法 subject=$bad 未报错：$errs")
        }
        for (ok in listOf("board", "port", "alarm", "link", "device")) {
            assertTrue(errors(check(subject = ok)).isEmpty(), "合法 subject=$ok 被误拒")
        }
    }

    @Test
    @DisplayName("已启用但缺 subject / metric → 报错；disabled 项允许缺（§14.3 的 8/12 就是这种）")
    fun `enabled checks require subject and metric`() {
        val e1 = errors(check(enabled = true, subject = null))
        assertTrue(e1.any { it.field == "subject" }, "已启用缺 subject 未报错：$e1")

        val e2 = errors(check(enabled = true, metric = null))
        assertTrue(e2.any { it.field == "metric" }, "已启用缺 metric 未报错（§14.4-3）：$e2")

        // disabled 项（哨兵 8/9、不映射的 12）没有 subject 是合理的，不是文档缺陷
        val e3 = errors(check(enabled = false, subject = null, metric = null, rule = null))
        assertTrue(e3.isEmpty(), "disabled 项被误判：$e3")
    }

    // ========================================================================
    // 六、结构：id 唯一
    // ========================================================================

    @Test
    @DisplayName("check id 重复 → 报错（否则后一条静默覆盖前一条）")
    fun `duplicate check ids are rejected`() {
        val errs = v.validate(ChecksConfig(checks = listOf(check(id = "3"), check(id = "3"))))
        assertTrue(errs.any { it.message.contains("重复") }, "重复 id 未报错：$errs")
    }

    @Test
    @DisplayName("缺 id → 报错")
    fun `missing id is rejected`() {
        val noId = CheckConfig(id = null, name = "n", enabled = true)
        val errs = v.validate(ChecksConfig(checks = listOf(noId)))
        assertTrue(errs.any { it.message.contains("缺少 id") }, "缺 id 未报错：$errs")
    }

    // ========================================================================
    // 七、命名空间隔离（§6.3 / §9.3）
    // ========================================================================

    @Test
    @DisplayName("★ 插件配置命名空间隔离：A 读不到 B 的配置")
    fun `plugin config namespaces are isolated`() {
        val reg = PluginConfigRegistry()
        reg.set("plugin-a", "threshold_dbm", "-60.0")
        reg.set("plugin-a", "blacklist", "R_LOS,TF")
        reg.set("plugin-b", "threshold_dbm", "-42.0")

        val a = reg.viewFor("plugin-a")
        val b = reg.viewFor("plugin-b")

        assertEquals("-60.0", a.get("threshold_dbm"))
        assertEquals("-42.0", b.get("threshold_dbm"))

        // ★ 核心断言：A 的 keys() 里不得出现 B 独有的配置项
        assertTrue(a.keys().contains("blacklist"))
        assertFalse(
            b.keys().contains("blacklist"),
            "插件 B 看到了插件 A 独有的配置项 —— 命名空间未隔离（§6.3）",
        )
        assertEquals(setOf("threshold_dbm"), b.keys())

        // 未配置的插件拿到空视图，而不是别人的配置或异常
        assertNull(reg.viewFor("plugin-c").get("threshold_dbm"))
        assertTrue(reg.viewFor("plugin-c").keys().isEmpty())
    }

    @Test
    @DisplayName("★ 配置视图是快照：核心后续修改不影响已发出的视图（避免读到不一致的值）")
    fun `config view is a snapshot`() {
        val reg = PluginConfigRegistry()
        reg.set("p", "k", "v1")
        val view = reg.viewFor("p")
        assertEquals("v1", view.get("k"))

        // 若视图是底层 Map 的"活动视图"，插件在两次 get 之间会看到不同的值 ——
        // 那意味着一次判据评估里可能读到半新半旧的配置。
        reg.set("p", "k", "v2")
        assertEquals(
            "v1",
            view.get("k"),
            "配置视图不是快照 —— 插件可能在同一次运行内看到不一致的配置",
        )
        assertEquals("v2", reg.viewFor("p").get("k"), "新视图应当拿到新值")
    }

    @Test
    @DisplayName("getOrDefault 在未配置时返回默认值（不抛异常）")
    fun `getOrDefault falls back`() {
        val reg = PluginConfigRegistry()
        val v2 = reg.viewFor("p")
        assertEquals("fallback", v2.getOrDefault("missing", "fallback"))
        reg.set("p", "present", "actual")
        assertEquals("actual", reg.viewFor("p").getOrDefault("present", "fallback"))
    }

    @Test
    @DisplayName("配置视图 toString 不打值（值可能是敏感配置项）")
    fun `config toString does not print values`() {
        val reg = PluginConfigRegistry()
        reg.set("p", "api_token", "super-secret-value")
        val s = reg.viewFor("p").toString()
        assertFalse(s.contains("super-secret-value"), "配置视图 toString 泄漏了值")
        assertTrue(s.contains("api_token"), "键名应当可见")
    }
}
