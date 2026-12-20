/*
 * OECM — plugin-checkitem (test)
 * 检查项 3 的判据语义：**按布纤登记（topologies）分集合** + 角色分流 + 缺失语义（§2 / §15）
 *
 * ============================================================================
 * 【这些断言防的是哪几种"不会报错的错"】
 *
 *  1. **把"不在交叉里"当成"应当无光"** → 现场（links=0 而 topologies=126）会得到
 *     **126 条误报**：光纤已插、远端有光，只是业务还没开通。
 *     这是本文件存在的主要理由（真机只读核查的硬证据）。
 *  2. **把"在布纤登记中却没有光"当成通过** → 断纤/LOS 被静默吞掉。
 *  3. **把例外集（SR1/SR2/MONT/MONR 常亮）硬编码进代码** → 设备角色一变就全量误报（§15 红线 4/5）。
 *  4. **把"缺失"当成"无光"或"通过"** → 要么永远绿、要么把"设备没返回"当成故障（§13.1-2）。
 *  5. **把 SKIPPED_* 静默丢掉** → 报告里看不出"这组端口根本没被检查"（§15 红线 3）。
 *  6. **布纤登记为空表时不做区分** → 与 1 同形：每个带光口都被判"意外/误插"。
 *     空表有两种读法（设备真的没登记 / 取回来的数据里没有容器），本项**无法区分**，
 *     故必须把这件事写进结论（有专门用例钉住那句话在不在）。
 *
 * ⚠️ 旧口径（"空闲 ⇒ 无光" + `cross_aware` 三分类）的用例已从本文件移出：
 *    该推导被真机证据证伪，本项现在**拒绝**它（有两条用例专门钉住这个拒绝）。
 *    交叉三分类的翻译仍在共用判定体里（检查项 4 还在用），覆盖在 OutputPowerCheckTest。
 *
 * 每条都有对应的用例；`MUTATION-NOTES.md` 记录了变异验证过程
 * （把实现改坏 → 确认这些断言真的会红 → 还原）。
 * ============================================================================
 */
package com.oecm.checkitem

import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.model.Component
import com.oecm.southbound.model.ComponentType
import com.oecm.southbound.model.DeviceSnapshot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class InputPowerCheckTest {
    /** 现场形态的本机子集：业务口 + SR + ST + 网管口，布纤登记与带光**完全重合**。 */
    private fun siteLikeSnapshot(): DeviceSnapshot =
        Fx.snapshot(
            ports =
                listOf(
                    Fx.lit("PORT-1-1-1", 3.5),
                    Fx.lit("PORT-1-1-2", 4.2),
                    Fx.lit("PORT-1-1-3", 5.0),
                    Fx.lit("PORT-1-1-SR1", 5.3), // 常亮：在配置的例外集里，**不**在布纤登记中
                    Fx.dark("PORT-1-11-ST1"), // 无 input 叶（not_applicable）
                    Fx.dark("PORT-1-71-NM"),
                ),
            fiber = listOf("PORT-1-1-1", "PORT-1-1-2", "PORT-1-1-3"),
        )

    // ========================================================================
    // 集合 ①：**在布纤登记中** ⇒ 期望有光
    // ========================================================================

    @Test
    @DisplayName("★ 在布纤登记中 + 有光 → PASS（正常在用）")
    fun registeredAndLitPasses() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.lit("PORT-1-1-1", 3.5)), fiber = listOf("PORT-1-1-1"))
        val r = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))["PORT-1-1-1"]!!

        assertEquals(CheckStatus.PASS, r.status, "已布纤的口有光 = 正常：$r")
        assertEquals("3.5 dBm", r.actual)
        assertTrue(r.detail!!.contains("布纤登记=在登记中"), "detail 要交代集合成员事实：${r.detail}")
        assertTrue(r.detail!!.contains("topologies"), "要指出集合来自哪个数据源：${r.detail}")
    }

    @Test
    @DisplayName("★ 在布纤登记中 + 无光 → FAIL，且原因写「LOS/断纤」（不是笼统的『不符』）")
    fun registeredButDarkFails() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.dark("PORT-1-1-1")), fiber = listOf("PORT-1-1-1"))
        val r = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))["PORT-1-1-1"]!!

        assertEquals(CheckStatus.FAIL, r.status, "已布纤却没光 = 断纤/LOS：$r")
        assertTrue(r.detail!!.contains("LOS/断纤"), "要说清是哪一侧的期望被违反：${r.detail}")
        assertTrue(r.detail!!.contains("期望有光"), r.detail!!)
        assertEquals("-60.0 dBm", r.actual)
    }

    // ========================================================================
    // 集合 ②：**不在布纤登记中** ⇒ 期望无光
    // ========================================================================

    @Test
    @DisplayName("★ 不在布纤登记中 + 无光 → PASS（真空闲口）")
    fun unregisteredAndDarkPasses() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.dark("PORT-1-1-1")), fiber = emptyList())
        val r = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))["PORT-1-1-1"]!!

        assertEquals(CheckStatus.PASS, r.status, "未布纤且无光 = 正常：$r")
        assertTrue(r.detail!!.contains("布纤登记=不在登记中"), r.detail!!)
    }

    @Test
    @DisplayName("★ 不在布纤登记中 + 有光 → FAIL，且原因写「意外/误插」")
    fun unregisteredButLitFails() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.lit("PORT-1-1-1", -3.0)), fiber = emptyList())
        val r = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))["PORT-1-1-1"]!!

        assertEquals(CheckStatus.FAIL, r.status, "没登记却有光 = 意外/误插：$r")
        assertTrue(r.detail!!.contains("意外/误插"), r.detail!!)
        assertTrue(r.detail!!.contains("期望无光"), r.detail!!)
    }

    // ========================================================================
    // ★★ 本文件的核心：治 126 条误报
    // ========================================================================

    @Test
    @DisplayName("★★ 现场形态（带光且全部在布纤登记中、links 为空）→ 全 PASS，一条 FAIL 都没有")
    fun siteLikeTopologyProducesNoFalseAlarms() {
        val results = Fx.runCheck(siteLikeSnapshot(), Cfg.check3())
        val bySubject = Fx.bySubject(results)

        // 三个"已布纤、有光"的业务口：这是旧口径下被误报的那一类
        listOf("PORT-1-1-1", "PORT-1-1-2", "PORT-1-1-3").forEach { port ->
            assertEquals(
                CheckStatus.PASS,
                bySubject[port]!!.status,
                "已布纤的口有光必须 PASS（旧口径会判 FAIL ⇒ 126 条误报）：${bySubject[port]}",
            )
        }
        assertTrue(
            results.none { it.status == CheckStatus.FAIL },
            "现场形态下不该有任何 FAIL：${results.filter { it.status == CheckStatus.FAIL }}",
        )
    }

    @Test
    @DisplayName("★★ 旧口径（equals_when_idle）被**明确拒绝**：那条推导已被真机证据证伪")
    fun legacyIdleKindIsRejected() {
        val ex =
            assertThrows(CheckConfigException::class.java) {
                Fx.runCheck(siteLikeSnapshot(), Cfg.check3(kind = "equals_when_idle"))
            }
        assertTrue(ex.message!!.contains("equals_when_idle"), ex.message!!)
        assertTrue(ex.message!!.contains("power_by_fiber_presence"), "要给出替代 kind：${ex.message}")
        assertTrue(ex.message!!.contains("topologies"), "要指出证据（links=0 而 topologies=126）：${ex.message}")
    }

    @Test
    @DisplayName("★★ cross_aware 在本项被拒绝：它是同一条被证伪推导的配套开关")
    fun crossAwareIsRejected() {
        val ex =
            assertThrows(CheckConfigException::class.java) {
                Fx.runCheck(siteLikeSnapshot(), Cfg.check3(crossAware = true))
            }
        assertTrue(ex.message!!.contains("cross_aware"), ex.message!!)
        assertTrue(
            ex.message!!.contains("equals_when_idle") || ex.message!!.contains("空光判据"),
            ex.message!!,
        )
    }

    @Test
    @DisplayName("★★ 基础判据不能写成 not_equals：那等于「所有口都该有光」，与现场相反")
    fun baseRuleMustBeSetBased() {
        // ⚠️ 缺口是**变异验证发现的**：`not_equals` 在 allowedKinds 里（要给 role_overrides 用），
        //    于是只靠 allowedKinds 挡不住"把基础判据写成 not_equals"——
        //    而那会让"不在布纤登记中"的口也期望有光（现场 126 个已布纤口之外的都反了）。
        //    requiredBaseKind 就是为这条存在的，这个用例是它的证据。
        val ex =
            assertThrows(CheckConfigException::class.java) {
                Fx.runCheck(siteLikeSnapshot(), Cfg.check3(kind = "not_equals", withOverrides = false))
            }
        assertTrue(ex.message!!.contains("基础判据"), ex.message!!)
        assertTrue(ex.message!!.contains("power_by_fiber_presence"), "要给出正确的 kind：${ex.message}")
        assertTrue(
            ex.message!!.contains("role_overrides"),
            "要指路：例外集（常亮口）请用 role_overrides 表达：${ex.message}",
        )
    }

    // ========================================================================
    // 例外集：必须来自配置（不得硬编码）
    // ========================================================================

    @Test
    @DisplayName("★ 例外集来自配置：SR/MON 用 role_overrides 换 not_equals ⇒ 有光 PASS")
    fun overrideMakesSentinelPortsAlwaysLit() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.lit("PORT-1-1-SR1", 5.3)), fiber = emptyList())
        val r = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))["PORT-1-1-SR1"]!!

        assertEquals(CheckStatus.PASS, r.status, "SR 被 override 成 not_equals ⇒ 有光即通过：$r")
        assertTrue(r.detail!!.contains("not_equals"), r.detail!!)
    }

    @Test
    @DisplayName("★ 例外集来自配置：同一口在 override 下无光 → FAIL（常亮口没光是真问题）")
    fun overrideSentinelPortWithoutLightFails() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.dark("PORT-1-1-SR1")), fiber = emptyList())
        val r = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))["PORT-1-1-SR1"]!!

        assertEquals(CheckStatus.FAIL, r.status, "override 说它常亮，实测无光 ⇒ FAIL：$r")
    }

    @Test
    @DisplayName("★★ 例外**不得硬编码**：不配 override 时，SR 口按基础判据判（有光 ⇒ FAIL）")
    fun withoutOverrideSentinelIsJudgedByBaseRule() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.lit("PORT-1-1-SR1", 5.3)), fiber = emptyList())
        val r =
            Fx.bySubject(
                Fx.runCheck(snapshot, Cfg.check3(withOverrides = false)),
            )["PORT-1-1-SR1"]!!

        assertEquals(
            CheckStatus.FAIL,
            r.status,
            "代码里**没有**任何「SR/MON 自动豁免」——例外只能来自配置；漏配就该照实报 FAIL：$r",
        )
    }

    // ========================================================================
    // 空布纤登记：两种读法必须写进结论（否则 126 条误报换个形态重现）
    // ========================================================================

    @Test
    @DisplayName("★ 空布纤登记 + 有光 → FAIL，但 detail 必须点出「空表」并要求先核实取数")
    fun emptyFiberRegistryWithLightIsFlaggedAsAmbiguous() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.lit("PORT-1-1-1", 3.5)), fiber = emptyList())
        val r = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))["PORT-1-1-1"]!!

        assertEquals(CheckStatus.FAIL, r.status, "按判据：不在登记中却有光 ⇒ 意外/误插")
        assertTrue(
            r.detail!!.contains("布纤登记为空表"),
            "必须点出「空表」这个前提（否则运维会以为设备真的没登记）：${r.detail}",
        )
        assertTrue(
            r.detail!!.contains("先核实") && r.detail!!.contains("无法区分"),
            "要给出处置提示与「本项无法区分两种读法」的声明：${r.detail}",
        )
    }

    @Test
    @DisplayName("★ 空布纤登记 + 全暗 → 全 PASS（设备真的没有布纤登记也是合法形态）")
    fun emptyFiberRegistryWithDarkPortsPasses() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.dark("PORT-1-1-1"), Fx.dark("PORT-1-1-2")))
        val results = Fx.runCheck(snapshot, Cfg.check3())
        assertTrue(results.all { it.status == CheckStatus.PASS }, "$results")
    }

    // ========================================================================
    // 范围与跳过（§15 红线 3）
    // ========================================================================

    @Test
    @DisplayName("§2 ★ ST1-4 无 input 叶 → SKIPPED_ROLE（不是 FAIL、不是 PASS、也不是 DATA_MISSING）")
    fun stPortsAreSkippedByConfig() {
        val snapshot =
            Fx.snapshot(
                ports = listOf(Fx.dark("PORT-1-11-ST1"), Fx.dark("PORT-1-11-ST2")),
                fiber = listOf("PORT-1-11-ST1"), // 即便登记了它，本项对它也不适用（配置说了）
            )
        val results = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))
        listOf("PORT-1-11-ST1", "PORT-1-11-ST2").forEach { port ->
            assertEquals(CheckStatus.SKIPPED_ROLE, results[port]!!.status, "$port 应跳过：${results[port]}")
        }
    }

    @Test
    @DisplayName("§2 1-11 板 MONT/MONR「无光数据」→ SKIPPED_ROLE（由 not_applicable_ports 声明）")
    fun eleventhBoardMonitorPortsAreSkipped() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.dark("PORT-1-11-MONT"), Fx.dark("PORT-1-11-MONR")))
        val results = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))
        assertEquals(CheckStatus.SKIPPED_ROLE, results["PORT-1-11-MONT"]!!.status)
        assertEquals(CheckStatus.SKIPPED_ROLE, results["PORT-1-11-MONR"]!!.status)
    }

    @Test
    @DisplayName("§15 红线 5 没有角色规则能判定的口 → SKIPPED_ROLE（不猜角色）")
    fun unknownRoleIsSkipped() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.dark("PORT-9-9-9")))
        val r = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))["PORT-9-9-9"]!!
        assertEquals(CheckStatus.SKIPPED_ROLE, r.status)
        assertTrue(r.detail!!.contains("红线 5"), r.detail!!)
    }

    @Test
    @DisplayName("§15 红线 3 ★ 候选端口一个都不能从结果里消失（含被跳过的）")
    fun noCandidateDisappears() {
        val results = Fx.runCheck(siteLikeSnapshot(), Cfg.check3())
        listOf("PORT-1-1-1", "PORT-1-1-2", "PORT-1-1-3", "PORT-1-1-SR1", "PORT-1-11-ST1", "PORT-1-71-NM")
            .forEach { port ->
                assertTrue(results.any { it.subject == port }, "$port 必须有结论：${results.map { it.subject }}")
            }
    }

    // ========================================================================
    // 缺失语义（§13.1-2）
    // ========================================================================

    @Test
    @DisplayName("§13.1-2 ★ 叶缺失 != 无光：null → DATA_MISSING，-60.0 → PASS（两种形态必须分开）")
    fun missingLeafIsNotDark() {
        val snapshot =
            Fx.snapshot(
                ports = listOf(Fx.noLeaf("PORT-1-1-1"), Fx.dark("PORT-1-1-2")),
                missing = setOf(Fx.missingLeafOf("PORT-1-1-1")),
            )
        val results = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))
        assertEquals(CheckStatus.DATA_MISSING, results["PORT-1-1-1"]!!.status, "缺失不得算无光")
        assertEquals(CheckStatus.PASS, results["PORT-1-1-2"]!!.status, "-60.0 是真实测量值")
    }

    @Test
    @DisplayName("§14.3 missing_data_policy 来自配置：report / pass / fail 三种处置可切换")
    fun missingDataPolicyComesFromConfig() {
        val snapshot =
            Fx.snapshot(
                ports = listOf(Fx.noLeaf("PORT-1-1-1")),
                missing = setOf(Fx.missingLeafOf("PORT-1-1-1")),
            )
        assertEquals(
            CheckStatus.DATA_MISSING,
            Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))["PORT-1-1-1"]!!.status,
        )
        // ⚠️ 2026-11 产品裁决：缺失是异常，**不得视为 PASS** ⇒ `pass` 取值已移除（配置期即拒）。
        assertThrows<CheckConfigException> {
            Fx.runCheck(snapshot, Cfg.check3(missingDataPolicy = "pass"))
        }
        assertEquals(
            CheckStatus.FAIL,
            Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3(missingDataPolicy = "fail")))["PORT-1-1-1"]!!.status,
        )
    }

    @Test
    @DisplayName("§2 无 optical-port 容器 → 也是缺失（容器不存在 ≠ 无光）")
    fun missingContainerIsMissingData() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.noContainer("PORT-1-1-1")))
        val r = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))["PORT-1-1-1"]!!
        assertEquals(CheckStatus.DATA_MISSING, r.status)
        assertTrue(r.detail!!.contains("optical-port 容器"), r.detail!!)
    }

    // ========================================================================
    // 阈值与配置校验（§15 红线 4）
    // ========================================================================

    @Test
    @DisplayName("§15 红线 4 ★ 改配置能改变结论（同一份快照，阈值不同 → PASS/FAIL 翻转）")
    fun thresholdComesFromConfig() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.lit("PORT-1-1-1", -12.3)), fiber = listOf("PORT-1-1-1"))
        assertEquals(
            CheckStatus.PASS,
            Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))["PORT-1-1-1"]!!.status,
            "-12.3 != -60.0 ⇒ 已布纤口有光 ⇒ PASS",
        )
        assertEquals(
            CheckStatus.FAIL,
            Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3(valueDbm = -12.3)))["PORT-1-1-1"]!!.status,
            "把哨兵值改成 -12.3 ⇒ 同一实测值变成「无光」 ⇒ FAIL",
        )
    }

    @Test
    @DisplayName("§15 红线 4 ★ 配置里没有阈值 → 当场拒绝，**不得**回落到代码里的 -60.0")
    fun missingThresholdIsRejected() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.dark("PORT-1-1-1")))
        val ex =
            assertThrows(CheckConfigException::class.java) {
                Fx.runCheck(snapshot, Cfg.check3(valueDbm = null))
            }
        assertTrue(ex.message!!.contains("value_dbm"), ex.message!!)
    }

    @Test
    @DisplayName("§14.3 defaults.power_no_light_dbm 可作为阈值来源（缺省项与逐项配置都可）")
    fun defaultsCanProvideThreshold() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.lit("PORT-1-1-1", -12.3)), fiber = listOf("PORT-1-1-1"))
        val cfg = Cfg.check3(valueDbm = null, includeDefaults = true, defaultsPowerNoLight = -12.3)
        assertEquals(CheckStatus.FAIL, Fx.bySubject(Fx.runCheck(snapshot, cfg))["PORT-1-1-1"]!!.status)
    }

    @Test
    @DisplayName("§14.4-4 缺 role_rules → 拒绝（§15 红线 5）")
    fun missingRoleRulesIsRejected() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.dark("PORT-1-1-1")))
        val ex =
            assertThrows(CheckConfigException::class.java) {
                Fx.runCheck(snapshot, Cfg.check3(roleRules = null))
            }
        assertTrue(ex.message!!.contains("role_rules"), ex.message!!)
        assertTrue(ex.message!!.contains("红线 5"), ex.message!!)
    }

    @Test
    @DisplayName("§14.3 where.board_model → 拒绝，并指出是 §13.2 模型缺口（本项也判不了板型）")
    fun boardModelIsRejectedWithGap() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.dark("PORT-1-1-1")))
        val ex =
            assertThrows(CheckConfigException::class.java) {
                Fx.runCheck(snapshot, Cfg.check3(whereRoles = listOf("BUSINESS"), whereKey = "board_model"))
            }
        assertTrue(ex.message!!.contains("board_model"), ex.message!!)
    }

    // ========================================================================
    // 结果契约
    // ========================================================================

    @Test
    @DisplayName("§15 Report 的 checkId 与结果主体：checkId=3，subject=端口名（不是板卡）")
    fun resultContract() {
        val snapshot =
            Fx.snapshot(
                ports = listOf(Fx.lit("PORT-1-1-1", 3.5)),
                fiber = listOf("PORT-1-1-1"),
                extraComponents =
                    listOf(
                        Component("OCS-1-1", description = "P1OM256", type = ComponentType.OCS, operStatus = null),
                    ),
            )
        val results = Fx.runCheck(snapshot, Cfg.check3())
        assertEquals("3", results.first().checkId)
        assertTrue(results.all { it.subject.startsWith("PORT-") }, "subject 必须是端口名")
        assertFalse(results.any { it.subject == "OCS-1-1" }, "板卡不进本项候选集（§2 filter 策略 1）")
    }
}
