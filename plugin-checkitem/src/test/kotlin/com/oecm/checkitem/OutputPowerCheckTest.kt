/*
 * OECM — plugin-checkitem (test)
 * 检查项 4（TKP1OM256 输出光功率）的判定断言
 *
 * ⚠️ 本组的第一条断言就是"方向"：#4 的业务口要 `== -60.0`（空闲=无光正常）。
 *    与检查项 6（ST1-4 要 `!= -60.0`）**方向相反**，而两者读同一个叶——
 *    故这里既钉 #4 自己的方向，也在 SourceOutputPowerCheckTest 里钉"同一份快照、
 *    两项结论相反"这一对，防止"两份报告同时全反"。
 */
package com.oecm.checkitem

import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.model.LinkState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class OutputPowerCheckTest {
    private fun bySubject(results: List<com.oecm.southbound.model.CheckResult>) = results.associateBy { it.subject }

    /** 全集 = 272 业务口 + 若干特殊口（与 §1.3 的角色表一致）。 */
    private fun fullSnapshot(
        extra: List<OutPortFx> = emptyList(),
        links: List<com.oecm.southbound.model.CrossLink> = emptyList(),
    ) = OutPowerFx.snapshot(
        OutPowerFx.businessPorts() + OutPowerFx.sourcePorts() +
            listOf(
                OutPowerFx.lit("PORT-1-1-SR1", -60.0),
                OutPowerFx.lit("PORT-1-1-MONT", -60.0),
                OutPowerFx.lit("PORT-1-1-MONR", -60.0),
            ) + extra,
        links = links,
    )

    @Nested
    @DisplayName("判定：空闲业务口 == -60.0")
    inner class Judging {
        @Test
        @DisplayName("★ 272 个业务口全 -60.0 → 272 条 PASS（范围与 §2 一致）")
        fun `272 business ports pass`() {
            val snapshot = OutPowerFx.snapshot(OutPowerFx.businessPorts())
            val results = runOutputPower(snapshot, CfgOutPower.check4(roleRules = OutPowerFx.BUSINESS_ROLE_TABLE))

            assertEquals(272, results.size, "§2 检查项 4 的范围是 272 个业务口")
            assertTrue(
                results.all {
                    it.status == CheckStatus.PASS
                },
                "不应有非 PASS：${results.filter { it.status != CheckStatus.PASS }}",
            )
            assertTrue(results.all { it.checkId == "4" })
            assertTrue(results.first().expected!!.contains("-60.0 dBm"), "expected 要带单位：${results.first().expected}")
        }

        @Test
        @DisplayName("★ 方向：业务口 -10.0（有光）→ FAIL（#4 要的是 == -60.0）")
        fun `direction equals dark`() {
            val snapshot = OutPowerFx.snapshot(listOf(OutPowerFx.lit("PORT-1-1-1", -10.0)))
            val r =
                bySubject(
                    runOutputPower(snapshot, CfgOutPower.check4(roleRules = OutPowerFx.BUSINESS_ROLE_TABLE)),
                ).getValue("PORT-1-1-1")
            assertEquals(CheckStatus.FAIL, r.status, "空闲业务口读出光功率 = 异常（可能是串光/误配）")
            assertEquals("-10.0 dBm", r.actual)
            assertTrue(r.expected!!.contains("-60.0"), r.expected!!)
        }

        @Test
        @DisplayName("阈值来自配置：把 value_dbm 改成 -50.0 → 同一快照由 FAIL 变 PASS")
        fun `threshold comes from config`() {
            val snapshot = OutPowerFx.snapshot(listOf(OutPowerFx.lit("PORT-1-1-1", -50.0)))
            val rules = OutPowerFx.BUSINESS_ROLE_TABLE

            assertEquals(
                CheckStatus.FAIL,
                bySubject(
                    runOutputPower(snapshot, CfgOutPower.check4(roleRules = rules)),
                ).getValue("PORT-1-1-1").status,
                "-50.0 != -60.0 → FAIL",
            )
            assertEquals(
                CheckStatus.PASS,
                bySubject(runOutputPower(snapshot, CfgOutPower.check4(valueDbm = -50.0, roleRules = rules)))
                    .getValue("PORT-1-1-1")
                    .status,
                "改配置必须改结论（阈值只能来自配置，§15 红线 4）",
            )
        }

        @Test
        @DisplayName("role_overrides 可换掉某角色的**阈值**（同一 kind、不同 value → 结论随之改变）")
        fun `role override threshold wins`() {
            val snapshot = OutPowerFx.snapshot(listOf(OutPowerFx.lit("PORT-1-1-SR1", -55.0)))
            val override =
                mapOf(
                    CheckConfigKeys.ROLE_OVERRIDES to
                        listOf(
                            mapOf(
                                CheckConfigKeys.PORT_ROLE to listOf("SR1"),
                                CheckConfigKeys.RULE to
                                    mapOf(
                                        CheckConfigKeys.KIND to RuleKind.EQUALS_WHEN_IDLE.wire,
                                        CheckConfigKeys.VALUE_DBM to -55.0,
                                    ),
                            ),
                        ),
                )
            val base =
                CfgOutPower.check4(
                    scopeRoles = listOf("BUSINESS", "SR1"),
                    crossAware = false,
                    roleRules = OutPowerFx.ROLE_TABLE,
                )

            // 基础阈值 -60.0 → -55.0 的口 FAIL
            assertEquals(
                CheckStatus.FAIL,
                bySubject(runOutputPower(snapshot, base)).getValue("PORT-1-1-SR1").status,
            )
            // override 把 SR1 的阈值换成 -55.0 → PASS（阈值来自配置，§15 红线 4）
            val r = bySubject(runOutputPower(snapshot, base + override)).getValue("PORT-1-1-SR1")
            assertEquals(CheckStatus.PASS, r.status)
            assertTrue(r.expected!!.contains("-55.0"), "expected 要体现 override 的阈值：${r.expected}")
        }

        @Test
        @DisplayName("★ role_overrides 里也不能写另一方向的 kind（方向防线覆盖 override，而不只是基础 rule）")
        fun `override cannot flip the direction`() {
            val config =
                CfgOutPower.check4(
                    scopeRoles = listOf("BUSINESS", "SR1"),
                    roleRules = OutPowerFx.ROLE_TABLE,
                ) +
                    mapOf(
                        CheckConfigKeys.ROLE_OVERRIDES to
                            listOf(
                                mapOf(
                                    CheckConfigKeys.PORT_ROLE to listOf("SR1"),
                                    CheckConfigKeys.RULE to
                                        mapOf(
                                            CheckConfigKeys.KIND to RuleKind.NOT_EQUALS.wire,
                                            CheckConfigKeys.VALUE_DBM to -60.0,
                                        ),
                                ),
                            ),
                    )
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runOutputPower(OutPowerFx.snapshot(listOf(OutPowerFx.lit("PORT-1-1-SR1", -55.0))), config)
                }
            assertTrue(ex.message!!.contains("检查项 4"), ex.message!!)
            assertTrue(ex.message!!.contains("role_overrides"), ex.message!!)
        }
    }

    @Nested
    @DisplayName("范围：ST1-4 / MONT / MONR 不属本项（§2）")
    inner class Scope {
        @Test
        @DisplayName("★ ST1-4 不在 #4 范围内 → SKIPPED_ROLE（归检查项 6），且不得 FAIL")
        fun `source ports are skipped and recorded`() {
            val results = bySubject(runOutputPower(fullSnapshot(), CfgOutPower.check4()))
            listOf("PORT-1-11-ST1", "PORT-1-11-ST2", "PORT-1-11-ST3", "PORT-1-11-ST4").forEach { st ->
                val r = results.getValue(st)
                assertEquals(CheckStatus.SKIPPED_ROLE, r.status, "$st 归检查项 6，不在 #4 范围")
                assertTrue(r.detail!!.contains("检查项 6") || r.detail!!.contains("红线 3"), "跳过是结论，要写清原因：${r.detail}")
            }
            assertTrue(
                results.values.none { it.status == CheckStatus.FAIL },
                "ST1-4 有光（!= -60.0）不得被 #4 判 FAIL：${results.values.filter { it.status == CheckStatus.FAIL }}",
            )
        }

        @Test
        @DisplayName("MONT/MONR（纯接收）→ SKIPPED_ROLE")
        fun `monitor ports are skipped`() {
            val results = bySubject(runOutputPower(fullSnapshot(), CfgOutPower.check4()))
            assertEquals(CheckStatus.SKIPPED_ROLE, results.getValue("PORT-1-1-MONT").status)
            assertEquals(CheckStatus.SKIPPED_ROLE, results.getValue("PORT-1-1-MONR").status)
            assertTrue(results.getValue("PORT-1-1-MONT").detail!!.contains("where.port_role"))
        }

        @Test
        @DisplayName("没有角色规则覆盖的口 → SKIPPED_ROLE（代码不得按前缀猜角色）")
        fun `port without role rule is skipped`() {
            val snapshot = OutPowerFx.snapshot(listOf(OutPowerFx.dark("PORT-9-9-9")))
            val r = bySubject(runOutputPower(snapshot, CfgOutPower.check4())).getValue("PORT-9-9-9")
            assertEquals(CheckStatus.SKIPPED_ROLE, r.status)
            assertTrue(r.detail!!.contains("红线 5"), r.detail!!)
        }

        @Test
        @DisplayName("not_applicable_ports 点名的口 → SKIPPED_ROLE")
        fun `not applicable ports are skipped`() {
            val snapshot = OutPowerFx.snapshot(listOf(OutPowerFx.dark("PORT-1-1-1")))
            val r =
                bySubject(
                    runOutputPower(snapshot, CfgOutPower.check4(notApplicable = listOf("PORT-1-1-1"))),
                ).getValue("PORT-1-1-1")
            assertEquals(CheckStatus.SKIPPED_ROLE, r.status)
            assertTrue(r.detail!!.contains(CheckConfigKeys.NOT_APPLICABLE_PORTS))
        }
    }

    @Nested
    @DisplayName("缺失：不得算 PASS/FAIL（§13.1-2）")
    inner class Missing {
        @Test
        @DisplayName("output-power 叶未返回（记入 missingPaths）→ DATA_MISSING")
        fun `missing leaf is data missing`() {
            val snapshot =
                OutPowerFx.snapshot(
                    listOf(OutPowerFx.noLeaf("PORT-1-1-1")),
                    missing = setOf(OutPowerFx.missingOutput("PORT-1-1-1")),
                )
            val r = bySubject(runOutputPower(snapshot, CfgOutPower.check4())).getValue("PORT-1-1-1")
            assertEquals(CheckStatus.DATA_MISSING, r.status)
            assertTrue(r.detail!!.contains(PortPowerLeaf.OUTPUT.leafPath), "detail 要点出叶路径：${r.detail}")
            assertTrue(r.detail!!.contains("missingPaths"), r.detail!!)
        }

        @Test
        @DisplayName("无 optical-port 容器 → DATA_MISSING（容器不存在，不是「无光」）")
        fun `missing container is data missing`() {
            val snapshot = OutPowerFx.snapshot(listOf(OutPowerFx.noContainer("PORT-1-1-1")))
            val r = bySubject(runOutputPower(snapshot, CfgOutPower.check4())).getValue("PORT-1-1-1")
            assertEquals(CheckStatus.DATA_MISSING, r.status)
            assertTrue(r.detail!!.contains("optical-port 容器"), r.detail!!)
        }

        @Test
        @DisplayName("缺失处置可配置：missing_data_policy=fail → FAIL")
        fun `missing policy changes the outcome`() {
            val snapshot =
                OutPowerFx.snapshot(
                    listOf(OutPowerFx.noLeaf("PORT-1-1-1")),
                    missing = setOf(OutPowerFx.missingOutput("PORT-1-1-1")),
                )
            assertEquals(
                CheckStatus.FAIL,
                bySubject(
                    runOutputPower(snapshot, CfgOutPower.check4(missingDataPolicy = "fail")),
                ).getValue("PORT-1-1-1").status,
            )
        }

        @Test
        @DisplayName("★ -60.0 是真实测量值，不是缺失（missing_data_policy=fail 也不该 FAIL）")
        fun `minus sixty is a measurement not a missing value`() {
            val snapshot = OutPowerFx.snapshot(listOf(OutPowerFx.dark("PORT-1-1-1")))
            val r =
                bySubject(
                    runOutputPower(snapshot, CfgOutPower.check4(missingDataPolicy = "fail")),
                ).getValue("PORT-1-1-1")
            assertEquals(CheckStatus.PASS, r.status, "§13.1-2：值为 -60.0 与「没读到」是两回事")
        }
    }

    @Nested
    @DisplayName("交叉感知（只对空光判据生效，§2 / §13.3）")
    inner class CrossAwareness {
        @Test
        @DisplayName("交叉活跃（TWO_WAY 两端 UP）→ SKIPPED_IDLE_CROSS，不套空光判据")
        fun `active cross is skipped`() {
            val snapshot =
                OutPowerFx.snapshot(
                    listOf(OutPowerFx.lit("PORT-1-1-1", -10.0), OutPowerFx.lit("PORT-1-1-2", -10.0)),
                    links = listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2")),
                )
            val r = bySubject(runOutputPower(snapshot, CfgOutPower.check4())).getValue("PORT-1-1-1")
            assertEquals(CheckStatus.SKIPPED_IDLE_CROSS, r.status, "有光但正在跑交叉 → 不按「空闲无光」判")
            assertTrue(r.detail!!.contains("红线 3"), r.detail!!)
        }

        @Test
        @DisplayName("★ ONE_WAY 返向 LINK_DOWN 是设计正常态：不得让 src 口误报")
        fun `one way reverse down is not a fault`() {
            val snapshot =
                OutPowerFx.snapshot(
                    listOf(OutPowerFx.lit("PORT-1-1-254", -10.0), OutPowerFx.lit("PORT-1-1-255", -10.0)),
                    links = listOf(Fx.oneWay("PORT-1-1-254", "PORT-1-1-255", LinkState.LINK_UP, LinkState.LINK_DOWN)),
                )
            val results = bySubject(runOutputPower(snapshot, CfgOutPower.check4()))
            assertEquals(
                CheckStatus.SKIPPED_IDLE_CROSS,
                results.getValue("PORT-1-1-254").status,
                "§13.3-1：ONE_WAY 只判 src→dst（UP）→ 活跃交叉 → 跳过；返向 DOWN 不参与",
            )
            assertEquals(
                CheckStatus.SKIPPED_IDLE_CROSS,
                results.getValue("PORT-1-1-255").status,
                "收端同样只按应激活方向判定（前向 UP），不得因返向 DOWN 误报",
            )
        }

        @Test
        @DisplayName("交叉方向 DOWN → FAIL（单独立项，不套空光判据）")
        fun `cross down is reported on its own`() {
            val snapshot =
                OutPowerFx.snapshot(
                    listOf(OutPowerFx.dark("PORT-1-1-1"), OutPowerFx.dark("PORT-1-1-2")),
                    links = listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2", LinkState.LINK_UP, LinkState.LINK_DOWN)),
                )
            val r = bySubject(runOutputPower(snapshot, CfgOutPower.check4())).getValue("PORT-1-1-1")
            assertEquals(CheckStatus.FAIL, r.status, "交叉 DOWN 是独立结论，即使该口「空闲无光」也不能当 PASS")
            assertTrue(r.actual!!.contains("LINK_DOWN"), r.actual!!)
        }

        @Test
        @DisplayName("交叉 state 读不到 → DATA_MISSING（absent ≠ DOWN）")
        fun `unreadable cross state is data missing`() {
            val snapshot =
                OutPowerFx.snapshot(
                    listOf(OutPowerFx.dark("PORT-1-1-1"), OutPowerFx.dark("PORT-1-1-2")),
                    links = listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2", null, null)),
                )
            val r = bySubject(runOutputPower(snapshot, CfgOutPower.check4())).getValue("PORT-1-1-1")
            assertEquals(CheckStatus.DATA_MISSING, r.status)
            assertTrue(r.detail!!.contains("absent ≠ LINK_DOWN"), r.detail!!)
        }

        @Test
        @DisplayName("cross_aware 未配置（缺省 false）→ 交叉口按普通口判定，不跳过")
        fun `cross awareness must be configured`() {
            val snapshot =
                OutPowerFx.snapshot(
                    listOf(OutPowerFx.dark("PORT-1-1-1"), OutPowerFx.dark("PORT-1-1-2")),
                    links = listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2")),
                )
            val r =
                bySubject(
                    runOutputPower(snapshot, CfgOutPower.check4(crossAware = null)),
                ).getValue("PORT-1-1-1")
            assertEquals(CheckStatus.PASS, r.status, "开关来自配置；缺省不启用交叉感知（§14.3 的 cross_aware: true 是显式选择）")
        }
    }

    @Nested
    @DisplayName("配置校验：按项收紧 kind 与 where")
    inner class ConfigValidation {
        @Test
        @DisplayName("★ kind 只能 equals_when_idle：写 not_equals（检查项 6 的方向）→ 拒绝")
        fun `opposite direction kind is rejected`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runOutputPower(
                        OutPowerFx.snapshot(OutPowerFx.businessPorts()),
                        CfgOutPower.check4(kind = "not_equals"),
                    )
                }
            assertTrue(ex.message!!.contains("not_equals"), ex.message!!)
            assertTrue(ex.message!!.contains("检查项 4"), "要指明是哪一项的配置：${ex.message}")
        }

        @Test
        @DisplayName("★ where.board_model → 拒绝，并指出是 §13.2 模型缺口（不是本项漏实现）")
        fun `board model is refused with the model gap`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runOutputPower(
                        OutPowerFx.snapshot(OutPowerFx.businessPorts()),
                        CfgOutPower.check4(boardModel = "P1OM256"),
                    )
                }
            assertTrue(ex.message!!.contains("board_model"), ex.message!!)
            assertTrue(ex.message!!.contains("§13.2"), "要说明缺口在模型侧：${ex.message}")
            assertTrue(ex.message!!.contains("不透明字符串"), "要引用「不得 parse 端口名」的依据：${ex.message}")
        }

        @Test
        @DisplayName("缺 rule / 缺阈值 → 拒绝（判据只能来自配置）")
        fun `missing rule or threshold is rejected`() {
            val noRule =
                assertThrows(CheckConfigException::class.java) {
                    runOutputPower(
                        OutPowerFx.snapshot(OutPowerFx.businessPorts()),
                        CfgOutPower.check4(includeRule = false),
                    )
                }
            assertTrue(noRule.message!!.contains(CheckConfigKeys.RULE), noRule.message!!)

            val noValue =
                assertThrows(CheckConfigException::class.java) {
                    runOutputPower(OutPowerFx.snapshot(OutPowerFx.businessPorts()), CfgOutPower.check4(valueDbm = null))
                }
            assertTrue(noValue.message!!.contains(CheckConfigKeys.VALUE_DBM), noValue.message!!)
        }

        @Test
        @DisplayName("缺 role_rules → 拒绝（§15 红线 5）")
        fun `missing role rules is rejected`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runOutputPower(
                        OutPowerFx.snapshot(OutPowerFx.businessPorts()),
                        CfgOutPower.check4(roleRules = null),
                    )
                }
            assertTrue(ex.message!!.contains(CheckConfigKeys.ROLE_RULES), ex.message!!)
            assertTrue(ex.message!!.contains("红线 5"), ex.message!!)
        }
    }

    @Nested
    @DisplayName("插件身份与共用判定体的常量一致性")
    inner class Spec {
        @Test
        @DisplayName("检查项 id / 能力名与 §2 编号一致；结果只用 §13.4 的枚举")
        fun `identity and statuses`() {
            val item = OutputPowerCheckItem()
            assertEquals("4", item.id)
            assertEquals("check-item.output-power", OutputPowerSpec.CAPABILITY_NAME)

            val snapshot =
                OutPowerFx.snapshot(
                    OutPowerFx.businessPorts() + OutPowerFx.sourcePorts(),
                    links = listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2", LinkState.LINK_DOWN, LinkState.LINK_DOWN)),
                )
            val seen = runOutputPower(snapshot, CfgOutPower.check4()).map { it.status }.toSet()
            assertTrue(CheckStatus.entries.containsAll(seen), "出现了 §13.4 之外的状态：$seen")
        }

        @Test
        @DisplayName("PortPowerLeaf 的字面量与解析器/检查项 3 的常量一致（叶路径与 metric 不得漂移）")
        fun `leaf literals agree with the parser constants`() {
            assertEquals(InputPowerJudge.LEAF_PATH, PortPowerLeaf.INPUT.leafPath)
            assertEquals(InputPowerJudge.METRIC, PortPowerLeaf.INPUT.metric)
            assertEquals("optical-port/state/output-power", PortPowerLeaf.OUTPUT.leafPath)
            assertEquals("optical_port.state.output_power.instant", PortPowerLeaf.OUTPUT.metric)
        }
    }
}
