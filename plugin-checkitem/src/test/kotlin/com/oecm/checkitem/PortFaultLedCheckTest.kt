/*
 * OECM — plugin-checkitem (test)
 * 检查项 10（哨兵/MON 灭灯）的判定断言
 *
 * ⚠️ 本组有两块"不能错"的地方，各自都专门钉了一组断言：
 *
 *  ① **范围**：§2 只覆盖 272 个业务口；网管口 PORT-1-71/72-NM 没有 rx/tx-port-fault
 *     property（§1.3），**不属本项范围**——它们必须落 SKIPPED_ROLE，绝不能因为
 *     "读不到 property"而报 FAIL（那会是 2 个固定误报）。
 *  ② **与交叉互相独立**：§2 / §13.3 明确"灭灯 ≠ 交叉 DOWN，两套独立检测，
 *     不得互为代理"。故本项**不读** crossLinks——用"交叉 DOWN 但灭灯正常"与
 *     "交叉活跃但属性缺失"两个方向各钉一条。
 */
package com.oecm.checkitem

import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.model.Component
import com.oecm.southbound.model.LinkState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class PortFaultLedCheckTest {
    private fun bySubject(results: List<com.oecm.southbound.model.CheckResult>) = results.associateBy { it.subject }

    /** §2 的口数：256 个数字业务口 + 16 个 B 口 = 272。 */
    private fun businessPorts(): List<Component> =
        (1..256).map { PortLedFx.dark("PORT-1-1-$it") } +
            (1..16).map { PortLedFx.dark("PORT-1-1-B$it") }

    @Nested
    @DisplayName("判定：全部 == false")
    inner class Judging {
        @Test
        @DisplayName("★ 272 个业务口全 false → 272 条 PASS（范围与 §2 一致）")
        fun `all 272 business ports pass`() {
            val snapshot = PortLedFx.snapshot(businessPorts())
            // 角色表只留业务口：这样候选全集恰好就是 §2 说的 272 个口。
            val results = runFaultLed(snapshot, CfgLed.check10(roleRules = CfgLed.BUSINESS_ROLE_ONLY))

            assertEquals(272, results.size, "§2 检查项 10 的范围是 272 个业务口")
            assertTrue(
                results.all {
                    it.status == CheckStatus.PASS
                },
                "不应有非 PASS：${results.filter { it.status != CheckStatus.PASS }}",
            )
            assertTrue(results.all { it.checkId == "10" })
            assertTrue(
                results.first().expected!!.contains("rx-port-fault") &&
                    results.first().expected!!.contains("tx-port-fault"),
                "expected 要体现配置里的 property 名：${results.first().expected}",
            )
        }

        @Test
        @DisplayName("一个口 rx-port-fault=true → 该口 FAIL，其余 PASS")
        fun `one lit led fails that port`() {
            val snapshot =
                PortLedFx.snapshot(
                    businessPorts().filterNot { it.name == "PORT-1-1-7" } +
                        PortLedFx.port("PORT-1-1-7", rxFault = "true", txFault = "false"),
                )
            val results = bySubject(runFaultLed(snapshot, CfgLed.check10(roleRules = CfgLed.BUSINESS_ROLE_ONLY)))
            assertEquals(CheckStatus.FAIL, results.getValue("PORT-1-1-7").status)
            assertTrue(results.getValue("PORT-1-1-7").actual!!.contains("rx-port-fault=true"))
            assertEquals(1, results.values.count { it.status == CheckStatus.FAIL })
        }

        @Test
        @DisplayName("tx-port-fault=true 同样 FAIL（两个 property 都在判据里）")
        fun `tx fault fails too`() {
            val snapshot =
                PortLedFx.snapshot(
                    listOf(PortLedFx.port("PORT-1-1-1", rxFault = "false", txFault = "true")),
                )
            val r = bySubject(runFaultLed(snapshot, CfgLed.check10())).getValue("PORT-1-1-1")
            assertEquals(CheckStatus.FAIL, r.status)
            assertTrue(r.actual!!.contains("tx-port-fault=true"))
        }

        @Test
        @DisplayName("★ 取值既不是 true 也不是 false → FAIL（不得猜成 false）")
        fun `unparseable value is not treated as false`() {
            val snapshot =
                PortLedFx.snapshot(
                    listOf(PortLedFx.port("PORT-1-1-1", rxFault = "0", txFault = "false")),
                )
            val r = bySubject(runFaultLed(snapshot, CfgLed.check10())).getValue("PORT-1-1-1")
            assertEquals(CheckStatus.FAIL, r.status, "未知取值一旦按 false 处理，灭灯故障会被静默吞掉")
            assertTrue(r.detail!!.contains("既不是 true 也不是 false"), r.detail!!)
            assertTrue(r.detail!!.contains("'0'"), "detail 要摆出原值：${r.detail}")
        }

        @Test
        @DisplayName("大小写不敏感：TRUE/FALSE 仍按布尔解释")
        fun `uppercase booleans are accepted`() {
            val snapshot =
                PortLedFx.snapshot(
                    listOf(PortLedFx.port("PORT-1-1-1", rxFault = "FALSE", txFault = " false ")),
                )
            assertEquals(
                CheckStatus.PASS,
                bySubject(runFaultLed(snapshot, CfgLed.check10())).getValue("PORT-1-1-1").status,
            )
        }
    }

    @Nested
    @DisplayName("缺失：property 不在响应里")
    inner class Missing {
        @Test
        @DisplayName("property 缺失（已记入 missingPaths）→ DATA_MISSING，detail 点出叶路径")
        fun `absent property is data missing`() {
            val snapshot =
                PortLedFx.snapshot(
                    listOf(PortLedFx.port("PORT-1-1-1", rxFault = null, txFault = "false")),
                    missing = setOf(PortLedFx.missingProperty("PORT-1-1-1", "rx-port-fault")),
                )
            val r = bySubject(runFaultLed(snapshot, CfgLed.check10())).getValue("PORT-1-1-1")
            assertEquals(CheckStatus.DATA_MISSING, r.status)
            assertTrue(r.detail!!.contains("properties/property[rx-port-fault]/state/value"), r.detail!!)
            assertTrue(r.detail!!.contains("missingPaths"), r.detail!!)
        }

        @Test
        @DisplayName("缺失但未记入 missingPaths → 仍 DATA_MISSING，且 detail 点出上游不一致")
        fun `absent but not recorded is still data missing`() {
            val snapshot = PortLedFx.snapshot(listOf(PortLedFx.port("PORT-1-1-1", rxFault = null, txFault = null)))
            val r = bySubject(runFaultLed(snapshot, CfgLed.check10())).getValue("PORT-1-1-1")
            assertEquals(CheckStatus.DATA_MISSING, r.status)
            assertTrue(r.detail!!.contains("未记入 missingPaths"), r.detail!!)
        }

        @Test
        @DisplayName("缺失处置可配置：missing_data_policy=fail → FAIL")
        fun `missing policy changes the outcome`() {
            val snapshot =
                PortLedFx.snapshot(
                    listOf(PortLedFx.port("PORT-1-1-1", rxFault = null, txFault = "false")),
                    missing = setOf(PortLedFx.missingProperty("PORT-1-1-1", "rx-port-fault")),
                )
            assertEquals(
                CheckStatus.FAIL,
                bySubject(
                    runFaultLed(snapshot, CfgLed.check10(missingDataPolicy = "fail")),
                ).getValue("PORT-1-1-1").status,
            )
        }

        @Test
        @DisplayName("一个口 tx=true、另一个 property 缺失 → 仍 FAIL（真故障优先于缺失）")
        fun `fault wins over missing`() {
            val snapshot =
                PortLedFx.snapshot(
                    listOf(PortLedFx.port("PORT-1-1-1", rxFault = "true", txFault = null)),
                )
            assertEquals(
                CheckStatus.FAIL,
                bySubject(runFaultLed(snapshot, CfgLed.check10())).getValue("PORT-1-1-1").status,
            )
        }
    }

    @Nested
    @DisplayName("范围：网管口不属于本项（§1.3 / §2）")
    inner class Scope {
        @Test
        @DisplayName("★ 网管口 PORT-1-71-NM / PORT-1-72-NM（无 property、无角色规则）→ SKIPPED_ROLE，绝不 FAIL")
        fun `management ports are skipped not failed`() {
            val snapshot =
                PortLedFx.snapshot(
                    listOf(PortLedFx.mgmt("PORT-1-71-NM"), PortLedFx.mgmt("PORT-1-72-NM")) + businessPorts(),
                )
            val results = bySubject(runFaultLed(snapshot, CfgLed.check10()))

            val nm1 = results.getValue("PORT-1-71-NM")
            val nm2 = results.getValue("PORT-1-72-NM")
            assertEquals(CheckStatus.SKIPPED_ROLE, nm1.status, "网管口不属本项范围：${nm1.detail}")
            assertEquals(CheckStatus.SKIPPED_ROLE, nm2.status)
            assertTrue(nm1.detail!!.contains("§2"), "detail 要说明依据来自 §2：${nm1.detail}")
            assertFalse(
                results.values.any { it.status == CheckStatus.FAIL },
                "没有任何口应当 FAIL：${results.values.filter { it.status == CheckStatus.FAIL }}",
            )
        }

        @Test
        @DisplayName("★ role_rules 点名但快照里没有的口：在范围内 → DATA_MISSING；不在范围内 → SKIPPED_ROLE")
        fun `absent ports are reported by scope not by presence`() {
            val snapshot = PortLedFx.snapshot(listOf(PortLedFx.dark("PORT-1-1-1")))

            // 不在 where.port_role=[BUSINESS] 内的角色（SR1）：即使快照里没有这个口，
            // 也应当是"本项不查它"，而不是"该查但没读到"。
            val outOfScope =
                bySubject(
                    runFaultLed(snapshot, CfgLed.check10(roleRules = CfgLed.DEVICE_ROLE_TABLE_FOR_TEN)),
                )
            assertEquals(
                CheckStatus.SKIPPED_ROLE,
                outOfScope.getValue("PORT-1-1-SR1").status,
                "范围判定必须先于「组件在不在快照里」：${outOfScope.getValue("PORT-1-1-SR1").detail}",
            )

            // 范围内点名的口却不在快照里 → 缺失（不是 PASS）。
            val inScope =
                bySubject(
                    runFaultLed(
                        snapshot,
                        CfgLed.check10(
                            roleRules =
                                listOf(
                                    mapOf(
                                        "role" to "BUSINESS",
                                        "ports" to listOf("PORT-1-1-1", "PORT-1-1-99"),
                                    ),
                                ),
                            scopeRoles = listOf("BUSINESS"),
                        ),
                    ),
                )
            assertEquals(CheckStatus.DATA_MISSING, inScope.getValue("PORT-1-1-99").status)
        }

        @Test
        @DisplayName("not_applicable_ports 点名的口 → SKIPPED_ROLE")
        fun `explicitly not applicable ports are skipped`() {
            val snapshot = PortLedFx.snapshot(businessPorts())
            val results =
                bySubject(
                    runFaultLed(snapshot, CfgLed.check10(notApplicable = listOf("PORT-1-1-1"))),
                )
            val r = results.getValue("PORT-1-1-1")
            assertEquals(CheckStatus.SKIPPED_ROLE, r.status)
            assertTrue(r.detail!!.contains(CheckConfigKeys.NOT_APPLICABLE_PORTS))
        }

        @Test
        @DisplayName("角色不在 where.port_role 内（哨兵/监控口）→ SKIPPED_ROLE")
        fun `port outside the configured roles is skipped`() {
            val snapshot =
                PortLedFx.snapshot(
                    businessPorts() +
                        listOf(
                            PortLedFx.port("PORT-1-1-SR1", rxFault = "false", txFault = "false"),
                            PortLedFx.port("PORT-1-1-MONT", rxFault = "false", txFault = "false"),
                        ),
                )
            val results = bySubject(runFaultLed(snapshot, CfgLed.check10()))
            assertEquals(CheckStatus.SKIPPED_ROLE, results.getValue("PORT-1-1-SR1").status)
            assertTrue(results.getValue("PORT-1-1-SR1").detail!!.contains("where.port_role"))
            assertEquals(CheckStatus.SKIPPED_ROLE, results.getValue("PORT-1-1-MONT").status)
        }

        @Test
        @DisplayName("没有角色规则覆盖的口 → SKIPPED_ROLE（代码不得按前缀猜角色）")
        fun `port without a role rule is skipped`() {
            val snapshot = PortLedFx.snapshot(listOf(PortLedFx.dark("PORT-9-9-9")))
            val r = bySubject(runFaultLed(snapshot, CfgLed.check10())).getValue("PORT-9-9-9")
            assertEquals(CheckStatus.SKIPPED_ROLE, r.status)
            assertTrue(r.detail!!.contains("红线 5"), r.detail!!)
        }

        @Test
        @DisplayName("★ 改配置改变范围：把 role_rules 只留 BUSINESS 之外的规则 → 业务口不再被判")
        fun `role rules decide the scope`() {
            val snapshot = PortLedFx.snapshot(listOf(PortLedFx.port("PORT-1-1-1", rxFault = "true", txFault = "true")))
            val failWhenInScope = bySubject(runFaultLed(snapshot, CfgLed.check10())).getValue("PORT-1-1-1")
            assertEquals(CheckStatus.FAIL, failWhenInScope.status)

            val otherRules = listOf(mapOf("role" to "SR1", "ports" to listOf("PORT-1-1-SR1")))
            val outOfScope =
                bySubject(
                    runFaultLed(snapshot, CfgLed.check10(roleRules = otherRules, scopeRoles = listOf("SR1"))),
                ).getValue("PORT-1-1-1")
            assertEquals(
                CheckStatus.SKIPPED_ROLE,
                outOfScope.status,
                "同一份快照，角色表换了 → 范围随之改变（角色只能来自配置，§15 红线 5）",
            )
        }

        @Test
        @DisplayName("★ 改配置改变判据：properties 只配一个时，另一个 property 的 true 不再计入")
        fun `configured property list decides the criterion`() {
            val snapshot = PortLedFx.snapshot(listOf(PortLedFx.port("PORT-1-1-1", rxFault = "false", txFault = "true")))

            assertEquals(
                CheckStatus.FAIL,
                bySubject(runFaultLed(snapshot, CfgLed.check10())).getValue("PORT-1-1-1").status,
                "两个 property 都配时，tx=true 必须 FAIL",
            )
            assertEquals(
                CheckStatus.PASS,
                bySubject(runFaultLed(snapshot, CfgLed.check10(properties = listOf("rx-port-fault"))))
                    .getValue("PORT-1-1-1")
                    .status,
                "只配 rx 时判据只覆盖 rx——判据的数据源来自配置",
            )
        }
    }

    @Nested
    @DisplayName("与交叉互相独立（§2：灭灯 ≠ 交叉 DOWN，不得互为代理）")
    inner class CrossIndependence {
        @Test
        @DisplayName("★ 交叉 LINK_DOWN 但灭灯属性全 false → PASS（灭灯不代理交叉故障）")
        fun `cross down does not make the led check fail`() {
            val snapshot =
                PortLedFx.snapshot(
                    listOf(PortLedFx.dark("PORT-1-1-1"), PortLedFx.dark("PORT-1-1-2")),
                    links = listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2", LinkState.LINK_UP, LinkState.LINK_DOWN)),
                )
            val r = bySubject(runFaultLed(snapshot, CfgLed.check10())).getValue("PORT-1-1-1")
            assertEquals(
                CheckStatus.PASS,
                r.status,
                "本项只判灭灯；交叉 DOWN 不该让灭灯判定变红（否则两套检测退化成一套）",
            )
            assertTrue(r.detail!!.contains("不读"), "detail 要写明本项不读交叉：${r.detail}")
        }

        @Test
        @DisplayName("★ 交叉活跃 + 属性缺失 → DATA_MISSING（不是 SKIPPED_IDLE_CROSS：本项与交叉无关）")
        fun `active cross does not turn missing into a cross skip`() {
            val snapshot =
                PortLedFx.snapshot(
                    listOf(
                        PortLedFx.port("PORT-1-1-1", rxFault = null, txFault = "false"),
                        PortLedFx.dark("PORT-1-1-2"),
                    ),
                    links = listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2")),
                    missing = setOf(PortLedFx.missingProperty("PORT-1-1-1", "rx-port-fault")),
                )
            val r = bySubject(runFaultLed(snapshot, CfgLed.check10())).getValue("PORT-1-1-1")
            assertEquals(CheckStatus.DATA_MISSING, r.status)
            assertFalse(
                r.status == CheckStatus.SKIPPED_IDLE_CROSS,
                "SKIPPED_IDLE_CROSS 属于无光判据（检查项 3/4）；灭灯项用它就说明交叉逻辑被误接进来了",
            )
        }
    }

    @Nested
    @DisplayName("配置校验")
    inner class ConfigValidation {
        @Test
        @DisplayName("缺 properties → 拒绝（数据源只能来自配置）")
        fun `missing properties key is rejected`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runFaultLed(PortLedFx.snapshot(businessPorts()), CfgLed.check10(properties = null))
                }
            assertTrue(ex.message!!.contains(PortFaultLedKeys.PROPERTIES), ex.message!!)
        }

        @Test
        @DisplayName("properties 为空 / 重复 → 拒绝")
        fun `empty or duplicated properties are rejected`() {
            val e1 =
                assertThrows(CheckConfigException::class.java) {
                    runFaultLed(PortLedFx.snapshot(businessPorts()), CfgLed.check10(properties = emptyList()))
                }
            assertTrue(e1.message!!.contains("不得为空"), e1.message!!)

            val e2 =
                assertThrows(CheckConfigException::class.java) {
                    runFaultLed(
                        PortLedFx.snapshot(businessPorts()),
                        CfgLed.check10(properties = listOf("rx-port-fault", "rx-port-fault")),
                    )
                }
            assertTrue(e2.message!!.contains("重复"), e2.message!!)
        }

        @Test
        @DisplayName("kind 抄成别的检查项（equals_when_idle）→ 拒绝")
        fun `wrong kind is rejected`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runFaultLed(PortLedFx.snapshot(businessPorts()), CfgLed.check10(kind = "equals_when_idle"))
                }
            assertTrue(ex.message!!.contains("all_false"), ex.message!!)
            assertTrue(ex.message!!.contains("抄错了行"), ex.message!!)
        }

        @Test
        @DisplayName("缺 rule → 拒绝")
        fun `missing rule is rejected`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runFaultLed(PortLedFx.snapshot(businessPorts()), CfgLed.check10(includeRule = false))
                }
            assertTrue(ex.message!!.contains(CheckConfigKeys.RULE), ex.message!!)
        }

        @Test
        @DisplayName("缺 role_rules → 拒绝（§15 红线 5：角色不得按前缀猜）")
        fun `missing role rules is rejected`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runFaultLed(PortLedFx.snapshot(businessPorts()), CfgLed.check10(roleRules = null))
                }
            assertTrue(ex.message!!.contains(CheckConfigKeys.ROLE_RULES), ex.message!!)
            assertTrue(ex.message!!.contains("红线 5"), ex.message!!)
        }

        @Test
        @DisplayName("where 出现本项不认识的筛选键 → 拒绝")
        fun `unsupported where key is rejected`() {
            val config = CfgLed.check10().toMutableMap()
            config[CheckConfigKeys.WHERE] = mapOf("port_role" to listOf("BUSINESS"), "component_type" to listOf("PORT"))
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runFaultLed(PortLedFx.snapshot(businessPorts()), config)
                }
            assertTrue(ex.message!!.contains("component_type"), ex.message!!)
        }
    }
}
