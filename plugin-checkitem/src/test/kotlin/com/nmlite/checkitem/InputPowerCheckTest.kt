/*
 * NMLite — plugin-checkitem (test)
 * 检查项 3 的判据语义：交叉感知三分类 + 端口角色分流 + 缺失语义（§2 / §13.3 / §15）
 *
 * ============================================================================
 * 【这些断言防的是哪几种"不会报错的错"】
 *
 *  1. 把"活跃交叉"当成"无光"→ 正常业务口全量 FAIL（现场最容易被当成真故障的一类）。
 *  2. 把"ONE_WAY 的返向 LINK_DOWN"当成故障 → ONE_WAY 业务全量误报（§13.3-1）。
 *  3. 把"缺失"当成"无光"或"通过" → 检查项要么永远绿、要么把设备没返回当成故障（§13.1-2）。
 *  4. 把 SKIPPED_* 静默丢掉 → 报告里看不出"这组端口根本没被检查"（§15 红线 3）。
 *  5. 阈值写死在代码里 → 改配置不生效，且没有任何错误信息（§15 红线 4）。
 *
 * 每一条都有对应的用例；`MUTATION-NOTES.md` 记录了它们的变异验证过程
 * （把实现改坏 → 确认这些断言真的会红 → 还原）。
 * ============================================================================
 */
package com.nmlite.checkitem

import com.nmlite.southbound.model.CheckResult
import com.nmlite.southbound.model.CheckStatus
import com.nmlite.southbound.model.Component
import com.nmlite.southbound.model.ComponentType
import com.nmlite.southbound.model.DeviceSnapshot
import com.nmlite.southbound.model.LinkState
import com.nmlite.southbound.model.PortLinkState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class InputPowerCheckTest {

    // ========================================================================
    // 三分类之一：空闲口 → 套用无光判据
    // ========================================================================

    @Test
    @DisplayName("§2 空闲业务口 == -60.0 dBm → PASS（-60.0 是真实测量值，不是'缺失'）")
    fun idleBusinessPortWithNoLightPasses() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.dark("PORT-1-1-1")))
        val r = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))["PORT-1-1-1"]!!

        assertEquals(CheckStatus.PASS, r.status, "空闲业务口的无光判据应通过：$r")
        assertEquals("== -60.0 dBm", r.expected)
        assertEquals("-60.0 dBm", r.actual, "实际值必须原样呈现，不得被哨兵值抹掉")
        assertEquals(CheckItemSpec.CHECK_ID, r.checkId)
    }

    @Test
    @DisplayName("§2 空闲业务口有光（!= -60.0）→ FAIL：空闲口不该有光，这是真问题")
    fun idleBusinessPortWithUnexpectedLightFails() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.lit("PORT-1-1-1", -12.3)))
        val r = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))["PORT-1-1-1"]!!

        assertEquals(CheckStatus.FAIL, r.status, "空闲口有光必须 FAIL（判据是 == -60.0）：$r")
        assertEquals("== -60.0 dBm", r.expected)
        assertEquals("-12.3 dBm", r.actual)
    }

    // ========================================================================
    // 三分类之二：活跃交叉 → 跳过无光判据（且"跳过"必须被记录）
    // ========================================================================

    @Test
    @DisplayName("§13.3 交叉活跃（应激活方向均 LINK_UP）→ SKIPPED_IDLE_CROSS，不得判 FAIL")
    fun activeCrossSkipsTheNoLightRule() {
        // 该口有光（-12.3），若不感知交叉就会 FAIL —— 正是"全量误报"的形态。
        val snapshot = Fx.snapshot(
            ports = listOf(Fx.lit("PORT-1-1-1", -12.3), Fx.lit("PORT-1-1-2", -11.9)),
            links = listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2")),
        )
        val by = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))

        // TWO_WAY 两端都判定：两端都应跳过，且**两端都出现在结果里**（不是消失）
        for (p in listOf("PORT-1-1-1", "PORT-1-1-2")) {
            val r = by[p]!!
            assertEquals(CheckStatus.SKIPPED_IDLE_CROSS, r.status, "活跃交叉应跳过无光判据：$p → $r")
            assertTrue(
                r.detail?.contains("跳过无光判据") == true,
                "跳过原因必须进结果（§15 红线 3：跳过与通过是不同结论）：${r.detail}",
            )
            assertNull(r.expected, "跳过不是判定，不应伪造 expected/actual")
        }
    }

    // ========================================================================
    // 三分类之三：交叉 DOWN → 单独立项上报（不是跳过！）
    // ========================================================================

    @Test
    @DisplayName("§13.3 交叉 DOWN → 单独立项上报 FAIL（**不**套用无光判据，也不是跳过）")
    fun crossDownIsReportedAsItsOwnItem() {
        val snapshot = Fx.snapshot(
            ports = listOf(Fx.lit("PORT-1-1-1", -60.0), Fx.lit("PORT-1-1-2", -60.0)),
            links = listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2", srcDst = LinkState.LINK_DOWN)),
        )
        val r = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))["PORT-1-1-1"]!!

        assertEquals(CheckStatus.FAIL, r.status, "交叉 DOWN 必须上报，且不能被静默跳过：$r")
        assertFalse(
            r.status == CheckStatus.SKIPPED_IDLE_CROSS,
            "交叉 DOWN 不是'跳过'——把它当跳过会漏报真实故障（§13.3-4）",
        )
        assertTrue(
            r.detail?.contains("单独立项上报") == true,
            "必须说明这是交叉判据的结果而不是无光判据：${r.detail}",
        )
        assertTrue(
            r.actual?.contains("PORT-1-1-1->PORT-1-1-2") == true,
            "必须给出**方向**（哪个方向 DOWN），否则排查无从下手：${r.actual}",
        )
    }

    @Test
    @DisplayName("§13.3 TWO_WAY 一端 DOWN 即上报；另一端（dst-src 正常）不因此被跳过")
    fun twoWayOneDirectionDownIsReported() {
        val snapshot = Fx.snapshot(
            ports = listOf(Fx.lit("PORT-1-1-1", -20.0), Fx.lit("PORT-1-1-2", -20.0)),
            links = listOf(
                Fx.twoWay(
                    "PORT-1-1-1", "PORT-1-1-2",
                    srcDst = LinkState.LINK_DOWN,
                    dstSrc = LinkState.LINK_UP,
                ),
            ),
        )
        val by = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))

        // Down 优先于 Unknown/Active：两端都拿到 CrossDown（收端同样负责，§13.3-2）
        assertEquals(CheckStatus.FAIL, by["PORT-1-1-1"]!!.status)
        assertEquals(CheckStatus.FAIL, by["PORT-1-1-2"]!!.status)
        assertTrue(by["PORT-1-1-2"]!!.actual!!.contains("PORT-1-1-1->PORT-1-1-2"))
    }

    // ========================================================================
    // ONE_WAY 的方向感知（防"全量误报"的关键一条）
    // ========================================================================

    @Test
    @DisplayName("§13.3-1 ★ ONE_WAY 的返向 dst-src=LINK_DOWN 是设计正常态 → **不得**误报")
    fun oneWayReverseDownIsNotAFault() {
        // 真实形态（§4.5 实测）：ONE_WAY PORT-1-1-254 → PORT-1-1-255。
        // 返向恒为 LINK_DOWN。若不区分方向，收端会被判成"交叉 DOWN"→ 全量误报。
        val snapshot = Fx.snapshot(
            ports = listOf(Fx.lit("PORT-1-1-254", -12.0), Fx.lit("PORT-1-1-255", -13.0)),
            links = listOf(Fx.oneWay("PORT-1-1-254", "PORT-1-1-255")),
        )
        val by = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))

        // 前向（唯一应激活方向）UP → 两端都判 ActiveCross → 跳过无光判据。
        for (p in listOf("PORT-1-1-254", "PORT-1-1-255")) {
            val r = by[p]!!
            assertFalse(
                r.status == CheckStatus.FAIL,
                "ONE_WAY 的返向 LINK_DOWN 被当成故障了 → ONE_WAY 业务会全量误报：$p → $r",
            )
            assertEquals(
                CheckStatus.SKIPPED_IDLE_CROSS, r.status,
                "应激活方向 UP → 跳过无光判据（不是 FAIL）：$p → $r",
            )
        }
    }

    @Test
    @DisplayName("§13.3-2 ONE_WAY 前向 DOWN → 上报，且收端同样对 src→dst 负责")
    fun oneWayForwardDownIsReportedForBothEnds() {
        val snapshot = Fx.snapshot(
            ports = listOf(Fx.lit("PORT-1-1-254", -60.0), Fx.lit("PORT-1-1-255", -60.0)),
            links = listOf(
                Fx.oneWay(
                    "PORT-1-1-254", "PORT-1-1-255",
                    srcDst = LinkState.LINK_DOWN,
                ),
            ),
        )
        val by = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))

        // 收端（dst）是这条链路唯一的受损方，不得因"自己是 dst"而免责（§13.3-2）
        assertEquals(CheckStatus.FAIL, by["PORT-1-1-255"]!!.status, "收端必须上报：${by["PORT-1-1-255"]}")
        assertEquals("LINK_DOWN: PORT-1-1-254->PORT-1-1-255", by["PORT-1-1-255"]!!.actual)
    }

    @Test
    @DisplayName("§13.3-5 交叉 state 读不到 → DATA_MISSING（absent ≠ LINK_DOWN，不得判通过）")
    fun unknownCrossStateIsDataMissing() {
        val snapshot = Fx.snapshot(
            ports = listOf(Fx.lit("PORT-1-1-1", -60.0)),
            links = listOf(
                Fx.twoWay("PORT-1-1-1", "PORT-1-1-2", srcDst = null),
            ),
        )
        val r = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))["PORT-1-1-1"]!!

        assertEquals(CheckStatus.DATA_MISSING, r.status, "读不到不得判 PASS：$r")
        assertTrue(r.detail?.contains("absent ≠ LINK_DOWN") == true, "应说明语义：${r.detail}")
    }

    @Test
    @DisplayName("§2 关闭 cross_aware 时不感知交叉：活跃交叉口仍按无光判据判定")
    fun crossAwareFalseJudgesTheRuleUnconditionally() {
        val snapshot = Fx.snapshot(
            ports = listOf(Fx.lit("PORT-1-1-1", -12.3)),
            links = listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2")),
        )
        val r = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3(crossAware = false)))["PORT-1-1-1"]!!

        assertEquals(CheckStatus.FAIL, r.status, "cross_aware=false 时不做交叉感知：$r")
    }

    // ========================================================================
    // 端口角色分流（§1.3 / §14.3 role_overrides）
    // ========================================================================

    @Test
    @DisplayName("§1.3 SR/MON 口用 not_equals 分流：有光 PASS、无光 FAIL（与业务口判据相反）")
    fun srAndMonPortsUseTheNotEqualsOverride() {
        val snapshot = Fx.snapshot(
            ports = listOf(
                Fx.lit("PORT-1-1-SR1", 5.3),
                Fx.lit("PORT-1-1-SR2", 5.2),
                Fx.lit("PORT-1-1-MONT", 2.4),
                Fx.lit("PORT-1-1-MONR", 3.4),
                Fx.dark("PORT-1-1-SR1-MIRROR"), // 未命中任何角色规则（正则只匹配数字/B 口）
            ),
        )
        val by = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))

        for (p in listOf("PORT-1-1-SR1", "PORT-1-1-SR2", "PORT-1-1-MONT", "PORT-1-1-MONR")) {
            val r = by[p]!!
            assertEquals(CheckStatus.PASS, r.status, "§1.3 这些口应有光（判据 != -60.0）：$p → $r")
            assertEquals("!= -60.0 dBm", r.expected)
        }
        assertEquals(
            CheckStatus.SKIPPED_ROLE, by["PORT-1-1-SR1-MIRROR"]!!.status,
            "没有角色规则命中的口必须显式落 SKIPPED_ROLE，而不是被静默丢掉",
        )
    }

    @Test
    @DisplayName("§1.3 SR 口无光 → FAIL（not_equals 判据真的生效，不是走过场）")
    fun srPortWithoutLightFails() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.dark("PORT-1-1-SR1")))
        val r = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))["PORT-1-1-SR1"]!!

        assertEquals(CheckStatus.FAIL, r.status, "SR 口是纯接收哨兵，无光即故障：$r")
        assertEquals("!= -60.0 dBm", r.expected)
    }

    @Test
    @DisplayName("§2 ★ ST1-4 无 input 叶 → SKIPPED_ROLE（不是 FAIL、不是 PASS、也不是 DATA_MISSING）")
    fun sentrySourcePortsAreSkippedByRole() {
        val snapshot = Fx.snapshot(
            ports = listOf(
                Fx.noContainer("PORT-1-11-ST1"),
                Fx.noContainer("PORT-1-11-ST2"),
                Fx.noContainer("PORT-1-11-ST3"),
                Fx.noContainer("PORT-1-11-ST4"),
            ),
        )
        val by = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))

        for (p in listOf("PORT-1-11-ST1", "PORT-1-11-ST2", "PORT-1-11-ST3", "PORT-1-11-ST4")) {
            val r = by[p]!!
            assertEquals(CheckStatus.SKIPPED_ROLE, r.status, "ST 口无 input 叶，按 §2 应跳过：$p → $r")
            assertTrue(r.detail?.contains("where.port_role") == true, "应说明是角色范围之外：${r.detail}")
        }
    }

    @Test
    @DisplayName("§2 1-11 板 MONT/MONR「无光数据」→ SKIPPED_ROLE（由 not_applicable_ports 声明）")
    fun elevenBoardMonitorPortsAreDeclaredNotApplicable() {
        val snapshot = Fx.snapshot(
            ports = listOf(Fx.noContainer("PORT-1-11-MONT"), Fx.noContainer("PORT-1-11-MONR")),
        )
        val by = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))

        for (p in listOf("PORT-1-11-MONT", "PORT-1-11-MONR")) {
            val r = by[p]!!
            assertEquals(
                CheckStatus.SKIPPED_ROLE, r.status,
                "§2 明确这些口本项不适用（设计上无光数据），不能报 FAIL/DATA_MISSING：$p → $r",
            )
            assertTrue(
                r.detail?.contains(CheckConfigKeys.NOT_APPLICABLE_PORTS) == true,
                "应指出是配置声明的不适用：${r.detail}",
            )
        }
    }

    // ========================================================================
    // 缺失语义（§13.1-2：不得用哨兵值代替缺失）
    // ========================================================================

    @Test
    @DisplayName("§13.1-2 ★ 叶缺失 != 无光：null → DATA_MISSING，-60.0 → PASS（两种形态必须分开）")
    fun missingLeafIsNotTheNoLightValue() {
        val snapshot = Fx.snapshot(
            ports = listOf(Fx.noLeaf("PORT-1-1-1"), Fx.dark("PORT-1-1-2")),
            missing = setOf(Fx.missingLeafOf("PORT-1-1-1")),
        )
        val by = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))

        val missing = by["PORT-1-1-1"]!!
        assertEquals(CheckStatus.DATA_MISSING, missing.status, "叶为 null 必须落 DATA_MISSING：$missing")
        assertTrue(
            missing.detail?.contains("missingPaths") == true,
            "应指出已记入 missingPaths（解析器与模型语义一致）：${missing.detail}",
        )
        assertTrue(
            missing.detail?.contains("不得") == true,
            "必须写明'缺失不得用哨兵值代替'这条语义：${missing.detail}",
        )

        assertEquals(
            CheckStatus.PASS, by["PORT-1-1-2"]!!.status,
            "-60.0 是真实测量值，绝不能当成缺失",
        )
    }

    @Test
    @DisplayName("§14.3 missing_data_policy 来自配置：report / pass / fail 三种处置可切换")
    fun missingDataPolicyComesFromConfig() {
        val snapshot = Fx.snapshot(
            ports = listOf(Fx.noLeaf("PORT-1-1-1")),
            missing = setOf(Fx.missingLeafOf("PORT-1-1-1")),
        )

        val report = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3(missingDataPolicy = "report")))["PORT-1-1-1"]!!
        assertEquals(CheckStatus.DATA_MISSING, report.status)

        val pass = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3(missingDataPolicy = "pass")))["PORT-1-1-1"]!!
        assertEquals(CheckStatus.PASS, pass.status, "配置显式选择 pass 时按通过处理：$pass")
        assertTrue(pass.detail?.contains("missing_data_policy=pass") == true, "策略必须可见：${pass.detail}")

        val fail = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3(missingDataPolicy = "fail")))["PORT-1-1-1"]!!
        assertEquals(CheckStatus.FAIL, fail.status, "配置显式选择 fail 时按失败处理：$fail")

        // 未配置 → 缺省 report（安全方向：缺失绝不自动变成 PASS）
        val defaulted = Cfg.check3().toMutableMap().also { it.remove("missing_data_policy") }
        assertEquals(
            CheckStatus.DATA_MISSING,
            Fx.bySubject(Fx.runCheck(snapshot, defaulted))["PORT-1-1-1"]!!.status,
        )
    }

    // ========================================================================
    // 阈值只能来自配置（§15 红线 4）
    // ========================================================================

    @Test
    @DisplayName("§15 红线 4 ★ 改配置能改变结论（同一份快照，阈值不同 → PASS/FAIL 翻转）")
    fun thresholdComesFromConfigAndChangesTheVerdict() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.lit("PORT-1-1-1", -55.0)))

        val strict = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3(valueDbm = -60.0)))["PORT-1-1-1"]!!
        assertEquals(CheckStatus.FAIL, strict.status, "阈值 -60.0 时 -55.0 是有光 → FAIL")

        val relaxed = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3(valueDbm = -55.0)))["PORT-1-1-1"]!!
        assertEquals(CheckStatus.PASS, relaxed.status, "阈值改成 -55.0 后同一实测值应通过（证明阈值真的来自配置）")
        assertEquals("== -55.0 dBm", relaxed.expected)
    }

    @Test
    @DisplayName("§15 红线 4 ★ 配置里没有阈值 → 当场拒绝，**不得**回落到代码里的 -60.0")
    fun missingThresholdIsRejectedInsteadOfFallingBack() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.dark("PORT-1-1-1")))
        val noThreshold = Cfg.check3(
            valueDbm = null,
            withOverrides = false,
            includeDefaults = false,
            defaultsPowerNoLight = null,
        )

        val ex = assertThrows(CheckConfigException::class.java) {
            Fx.runCheck(snapshot, noThreshold)
        }
        assertTrue(
            ex.message!!.contains(CheckConfigKeys.VALUE_DBM),
            "错误信息必须点名缺失的配置键：${ex.message}",
        )
        assertTrue(
            ex.message!!.contains("没有") || ex.message!!.contains("不得"),
            "错误信息必须说明'本实现没有代码内默认值'：${ex.message}",
        )
    }

    @Test
    @DisplayName("§14.3 defaults.power_no_light_dbm 可作为阈值来源（缺省项与逐项配置都可）")
    fun thresholdCanComeFromDefaultsBlock() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.dark("PORT-1-1-1")))
        val cfg = Cfg.check3(
            valueDbm = null,
            withOverrides = false,
            includeDefaults = true,
            defaultsPowerNoLight = -60.0,
        )
        val r = Fx.bySubject(Fx.runCheck(snapshot, cfg))["PORT-1-1-1"]!!
        assertEquals(CheckStatus.PASS, r.status, "阈值来自 defaults 时判据同样生效")
        assertEquals("== -60.0 dBm", r.expected)
    }

    @Test
    @DisplayName("§14.3 role_overrides 的阈值同样来自配置（SR 口阈值可单独改）")
    fun overrideThresholdAlsoComesFromConfig() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.dark("PORT-1-1-SR1")))
        // 把 SR 口的阈值改成 -70.0：-60.0 就变成"有光"（!=-70.0），结论随之翻转
        val r = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3(overrideValueDbm = -70.0)))["PORT-1-1-SR1"]!!
        assertEquals(CheckStatus.PASS, r.status, "override 阈值来自配置：$r")
        assertEquals("!= -70.0 dBm", r.expected)
    }

    // ========================================================================
    // 结果完整性（§15 红线 3：跳过必须被记录）
    // ========================================================================

    @Test
    @DisplayName("§15 红线 3 ★ 候选端口一个都不能从结果里消失（含被跳过的）")
    fun everyCandidatePortAppearsInTheResults() {
        val ports = listOf(
            Fx.dark("PORT-1-1-1"),                      // 业务口 → PASS
            Fx.lit("PORT-1-1-SR1", 5.3),                // SR 口 → PASS（not_equals）
            Fx.noContainer("PORT-1-11-ST1"),            // ST 口 → SKIPPED_ROLE
            Fx.noContainer("PORT-1-11-MONT"),           // 配置声明不适用 → SKIPPED_ROLE
            Fx.noLeaf("PORT-1-1-B1"),                   // 叶缺失 → DATA_MISSING
        )
        val snapshot = Fx.snapshot(ports = ports)
        val results = Fx.runCheck(snapshot, Cfg.check3())

        assertEquals(
            ports.map { it.name }.sorted(), results.map { it.subject },
            "结果集必须与候选端口集一一对应且有序：一条都不能少（更不能把 SKIPPED 过滤掉）",
        )
        for (r in results) {
            assertNotNull(r.status, "每条结果都必须有状态：$r")
            if (r.status == CheckStatus.SKIPPED_ROLE || r.status == CheckStatus.SKIPPED_IDLE_CROSS) {
                assertTrue(!r.detail.isNullOrBlank(), "跳过必须写明原因（§15 红线 3）：$r")
            }
            if (r.status == CheckStatus.DATA_MISSING) {
                assertTrue(!r.detail.isNullOrBlank(), "数据缺失必须写明是哪个叶缺：$r")
            }
        }
    }

    @Test
    @DisplayName("§15 Report 的 checkId 与结果主体：checkId=3，subject=端口名（不是板卡）")
    fun reportCarriesCheckIdAndPortSubjects() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.dark("PORT-1-1-1")))
        val item = InputPowerCheckItem()
        item.onLoad(FakeCoreContext())
        item.onStart()
        val report = kotlinx.coroutines.runBlocking { item.run(FakeCheckContext(snapshot, Cfg.check3())) }

        assertEquals(CheckItemSpec.CHECK_ID, report.checkId)
        assertEquals(1, report.results.size)
        assertEquals("PORT-1-1-1", report.results[0].subject, "§14.2：本项 subject 粒度是 port")
    }

    @Test
    @DisplayName("§15 只有 port 前缀的组件进入候选集（§2 filter 策略 1）")
    fun onlyPortComponentsAreCandidates() {
        val snapshot = Fx.snapshot(
            ports = listOf(Fx.dark("PORT-1-1-1")),
            extraComponents = listOf(
                Component(
                    name = "OCS-1-1",
                    description = "P1OM256",
                    type = ComponentType.OCS,
                    operStatus = null,
                ),
            ),
        )
        val results = Fx.runCheck(snapshot, Cfg.check3())
        assertEquals(listOf("PORT-1-1-1"), results.map { it.subject }, "板卡不得进入端口检查的结果集")
    }

    @Test
    @DisplayName("§13.3-3 端口自身 link-state 与光功率不参与 UP/DOWN 判定（只看 cross state）")
    fun portOwnLinkStateDoesNotDriveTheCrossVerdict() {
        // 交叉 state=LINK_UP，但该口自身 link-state 仍是 LINK_DOWN、光功率 -60.0
        // （§4.5 实测：两者相互独立）。结论必须是"跳过无光判据"，不是 FAIL，
        // 也不能因为本口 link-state=LINK_DOWN 就被判成"交叉 DOWN"。
        val snapshot = Fx.snapshot(
            ports = listOf(
                PortFx.WithPower("PORT-1-1-1", -60.0, PortLinkState.LINK_DOWN),
                PortFx.WithPower("PORT-1-1-2", -60.0, PortLinkState.LINK_DOWN),
            ),
            links = listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2")),
        )
        val by = Fx.bySubject(Fx.runCheck(snapshot, Cfg.check3()))

        for (p in listOf("PORT-1-1-1", "PORT-1-1-2")) {
            val r = by[p]!!
            assertEquals(
                CheckStatus.SKIPPED_IDLE_CROSS, r.status,
                "交叉活性优先于本口 link-state/光功率（两者独立，§4.5）：$p → $r",
            )
            assertNull(r.actual, "跳过不是判定，不得把本口 link-state 当成 actual")
        }
    }
}
