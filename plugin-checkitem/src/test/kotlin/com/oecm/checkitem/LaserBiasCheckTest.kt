/*
 * OECM — plugin-checkitem (test)
 * 检查项 5（TKP1OMC 激光器开关）的判定断言
 *
 * ⚠️ 本组有一条别人替代不了的断言：**量纲**。
 *    判据是 `> 0`，所以"误把 mA 当 0.1dBm 除以 10"**不会**改变判定结果
 *    （0.53 > 0 仍然 PASS）——它只会在报告里把量纲写错十倍。
 *    故这里用 `actual == "5.3 mA"` 把量纲钉死：缩放一旦发生，这条立刻红。
 */
package com.oecm.checkitem

import com.oecm.southbound.model.CheckStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class LaserBiasCheckTest {
    private fun bySubject(results: List<com.oecm.southbound.model.CheckResult>) = results.associateBy { it.subject }

    @Nested
    @DisplayName("判定：ST1-4 全部 > 0")
    inner class Judging {
        @Test
        @DisplayName("★ §4.2 实测值（5.3/2.7/7.3/8.1 mA）→ 4 条 PASS")
        fun `measured currents pass`() {
            // 角色表只留 ST1-4：候选集恰好就是 §2 的 4 个口（另见 Scope 组对"配置点名但不在快照"的断言）
            val results =
                bySubject(
                    runLaserBias(
                        LaserFx.snapshot(LaserFx.sourcePorts()),
                        CfgLaser.check5(roleRules = LaserFx.ST_ROLE_TABLE),
                    ),
                )

            assertEquals(4, results.size, "§2 检查项 5 的范围是 ST1-4")
            LaserFx.MEASURED_MA.forEach { (port, ma) ->
                val r = results.getValue(port)
                assertEquals(CheckStatus.PASS, r.status, "$port = $ma mA 应判激光器 open：${r.detail}")
                assertEquals("$ma mA", r.actual, "量纲必须原样是 mA（**不归一化**，§1.4-6）")
            }
            assertTrue(
                results.getValue("PORT-1-11-ST1").expected!!.contains("> 0"),
                results.getValue("PORT-1-11-ST1").expected!!,
            )
        }

        @Test
        @DisplayName("★ =0 表示激光器 close（§2）→ FAIL")
        fun `zero current means laser closed`() {
            val components =
                LaserFx.sourcePorts().map {
                    if (it.name == "PORT-1-11-ST1") LaserFx.laser(it.name, 0.0) else it
                }
            val r = bySubject(runLaserBias(LaserFx.snapshot(components), CfgLaser.check5())).getValue("PORT-1-11-ST1")
            assertEquals(CheckStatus.FAIL, r.status, "§2：=0 = close")
            assertEquals("0.0 mA", r.actual)
        }

        @Test
        @DisplayName("负电流 → FAIL（>0 判据的边界）")
        fun `negative current fails`() {
            val r =
                bySubject(
                    runLaserBias(LaserFx.snapshot(listOf(LaserFx.laser("PORT-1-11-ST1", -0.1))), CfgLaser.check5()),
                ).getValue("PORT-1-11-ST1")
            assertEquals(CheckStatus.FAIL, r.status)
            assertEquals("-0.1 mA", r.actual)
        }

        @Test
        @DisplayName("★ 量纲：值按 mA 原样报出，且 detail 说明不归一化 + 带 [待验] 单位标注")
        fun `unit is not normalized`() {
            val r =
                bySubject(
                    runLaserBias(LaserFx.snapshot(listOf(LaserFx.laser("PORT-1-11-ST1", 5.3))), CfgLaser.check5()),
                ).getValue("PORT-1-11-ST1")

            assertEquals("5.3 mA", r.actual, "若实现误按 0.1dBm ÷10，这里会是 0.53 —— 判据不变、量纲却错了十倍")
            assertTrue(r.detail!!.contains("不归一化"), "detail 要写明量纲口径：${r.detail}")
            assertTrue(r.detail!!.contains("兄弟节点"), "detail 要写明 transceiver 的位置（§1.4）：${r.detail}")
            assertTrue(r.detail!!.contains("[待验]"), "单位本身是待验项，要带上标注：${r.detail}")
        }
    }

    @Nested
    @DisplayName("范围：只有 ST1-4 带 transceiver 容器")
    inner class Scope {
        @Test
        @DisplayName("★ 业务口不在范围 → SKIPPED_ROLE（它们没有 transceiver 容器），且不得 FAIL")
        fun `business ports are skipped`() {
            val snapshot = LaserFx.snapshot(LaserFx.sourcePorts() + LaserFx.businessPort("PORT-1-1-1"))
            val results = bySubject(runLaserBias(snapshot, CfgLaser.check5()))
            val r = results.getValue("PORT-1-1-1")
            assertEquals(CheckStatus.SKIPPED_ROLE, r.status, "业务口没有激光器偏置电流，不属本项范围")
            assertTrue(r.detail!!.contains("where.port_role"), r.detail!!)
            assertTrue(
                results.values.none {
                    it.status == CheckStatus.FAIL
                },
                "不该有 FAIL：${results.values.filter { it.status == CheckStatus.FAIL }}",
            )
        }

        @Test
        @DisplayName("MONT/MONR → SKIPPED_ROLE")
        fun `monitor ports are skipped`() {
            val snapshot =
                LaserFx.snapshot(
                    LaserFx.sourcePorts() +
                        listOf(LaserFx.businessPort("PORT-1-1-MONT"), LaserFx.businessPort("PORT-1-1-MONR")),
                )
            val results = bySubject(runLaserBias(snapshot, CfgLaser.check5()))
            assertEquals(CheckStatus.SKIPPED_ROLE, results.getValue("PORT-1-1-MONT").status)
            assertEquals(CheckStatus.SKIPPED_ROLE, results.getValue("PORT-1-1-MONR").status)
        }

        @Test
        @DisplayName("★ role_rules 点名但快照里没有的口：也必须有结论（不得整条消失，§15 红线 3）")
        fun `role named ports absent from the snapshot still get a verdict`() {
            val snapshot = LaserFx.snapshot(LaserFx.sourcePorts())
            val results = bySubject(runLaserBias(snapshot, CfgLaser.check5()))

            // 完整角色表里还点名了 SR1/SR2/MONT/MONR：它们不在 ST1-4 范围内，
            // 但必须各自有一条结果（SKIPPED_ROLE），而不是从报告里消失。
            assertEquals(4 + 6, results.size, "4 个 ST 口 + 6 个被点名的非 ST 口 = 10 条结论：${results.keys}")
            listOf("PORT-1-1-SR1", "PORT-1-1-MONT", "PORT-1-11-MONT").forEach { port ->
                assertEquals(CheckStatus.SKIPPED_ROLE, results.getValue(port).status, "$port 应有结论")
            }
        }

        @Test
        @DisplayName("没有角色规则覆盖的口 → SKIPPED_ROLE（代码不得按前缀猜角色）")
        fun `port without role rule is skipped`() {
            val r =
                bySubject(
                    runLaserBias(LaserFx.snapshot(listOf(LaserFx.laser("PORT-9-9-9", 5.0))), CfgLaser.check5()),
                ).getValue("PORT-9-9-9")
            assertEquals(CheckStatus.SKIPPED_ROLE, r.status)
            assertTrue(r.detail!!.contains("红线 5"), r.detail!!)
        }

        @Test
        @DisplayName("not_applicable_ports 点名的口 → SKIPPED_ROLE")
        fun `not applicable ports are skipped`() {
            val r =
                bySubject(
                    runLaserBias(
                        LaserFx.snapshot(LaserFx.sourcePorts()),
                        CfgLaser.check5(notApplicable = listOf("PORT-1-11-ST1")),
                    ),
                ).getValue("PORT-1-11-ST1")
            assertEquals(CheckStatus.SKIPPED_ROLE, r.status)
            assertTrue(r.detail!!.contains(CheckConfigKeys.NOT_APPLICABLE_PORTS))
        }
    }

    @Nested
    @DisplayName("缺失：读不到 ≠ 激光器关闭（§13.1-2）")
    inner class Missing {
        @Test
        @DisplayName("叶未返回（记入 missingPaths）→ DATA_MISSING，detail 指出 transceiver 是兄弟节点")
        fun `missing leaf is data missing`() {
            val snapshot =
                LaserFx.snapshot(
                    listOf(LaserFx.laser("PORT-1-11-ST1", null)),
                    missing = setOf(LaserFx.missingLaser("PORT-1-11-ST1")),
                )
            val r = bySubject(runLaserBias(snapshot, CfgLaser.check5())).getValue("PORT-1-11-ST1")
            assertEquals(CheckStatus.DATA_MISSING, r.status)
            assertTrue(r.detail!!.contains(LaserBiasReader.LEAF_PATH), r.detail!!)
            assertTrue(r.detail!!.contains("兄弟"), r.detail!!)
            assertTrue(r.detail!!.contains("不得"), r.detail!!)
        }

        @Test
        @DisplayName("缺失处置可配置：missing_data_policy=fail → FAIL（而不是被当成 0）")
        fun `missing policy changes the outcome`() {
            val snapshot =
                LaserFx.snapshot(
                    listOf(LaserFx.laser("PORT-1-11-ST1", null)),
                    missing = setOf(LaserFx.missingLaser("PORT-1-11-ST1")),
                )
            assertEquals(
                CheckStatus.FAIL,
                bySubject(
                    runLaserBias(snapshot, CfgLaser.check5(missingDataPolicy = "fail")),
                ).getValue("PORT-1-11-ST1").status,
            )
        }

        @Test
        @DisplayName("组件不在快照里（配置点名了它）→ DATA_MISSING")
        fun `absent component is data missing`() {
            val snapshot = LaserFx.snapshot(LaserFx.sourcePorts().drop(1))
            val r = bySubject(runLaserBias(snapshot, CfgLaser.check5())).getValue("PORT-1-11-ST1")
            assertEquals(CheckStatus.DATA_MISSING, r.status)
            assertTrue(r.detail!!.contains("快照"), r.detail!!)
        }
    }

    @Nested
    @DisplayName("配置校验")
    inner class ConfigValidation {
        @Test
        @DisplayName("★ kind 抄成 dBm 类（equals_when_idle）→ 拒绝，并指出 mA 不是 dBm 族")
        fun `dbm kind is rejected`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runLaserBias(LaserFx.snapshot(LaserFx.sourcePorts()), CfgLaser.check5(kind = "equals_when_idle"))
                }
            assertTrue(ex.message!!.contains("equals_when_idle"), ex.message!!)
            assertTrue(ex.message!!.contains("mA"), "要指出量纲不同：${ex.message}")
            assertTrue(ex.message!!.contains("§1.4-6"), "要引用不归一化的依据：${ex.message}")
        }

        @Test
        @DisplayName("★ rule 里给阈值（value_dbm / value）→ 拒绝：greater_than_zero 在 §14.1 无取值字段")
        fun `stray threshold is rejected`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runLaserBias(
                        LaserFx.snapshot(LaserFx.sourcePorts()),
                        CfgLaser.check5(strays = mapOf(CheckConfigKeys.VALUE_DBM to 0.0)),
                    )
                }
            assertTrue(ex.message!!.contains(CheckConfigKeys.VALUE_DBM), ex.message!!)
            assertTrue(ex.message!!.contains("改不动"), "要说清「写了也没用」：${ex.message}")
        }

        @Test
        @DisplayName("where.board_model → 拒绝，并指出是 §13.2 模型缺口")
        fun `board model is refused with the model gap`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runLaserBias(LaserFx.snapshot(LaserFx.sourcePorts()), CfgLaser.check5(boardModel = "P1OMC"))
                }
            assertTrue(ex.message!!.contains("board_model"), ex.message!!)
            assertTrue(ex.message!!.contains("§13.2"), ex.message!!)
        }

        @Test
        @DisplayName("缺 rule / 缺 role_rules → 拒绝")
        fun `missing rule or role rules is rejected`() {
            val noRule =
                assertThrows(CheckConfigException::class.java) {
                    runLaserBias(LaserFx.snapshot(LaserFx.sourcePorts()), CfgLaser.check5(includeRule = false))
                }
            assertTrue(noRule.message!!.contains(CheckConfigKeys.RULE), noRule.message!!)

            val noRoles =
                assertThrows(CheckConfigException::class.java) {
                    runLaserBias(LaserFx.snapshot(LaserFx.sourcePorts()), CfgLaser.check5(roleRules = null))
                }
            assertTrue(noRoles.message!!.contains(CheckConfigKeys.ROLE_RULES), noRoles.message!!)
        }
    }

    @Nested
    @DisplayName("插件身份")
    inner class Spec {
        @Test
        @DisplayName("检查项 id / 能力名与 §2 编号一致；结果只用 §13.4 的枚举")
        fun `identity and statuses`() {
            val item = LaserBiasCheckItem()
            assertEquals("5", item.id)
            assertEquals("check-item.laser-bias-current", LaserBiasSpec.CAPABILITY_NAME)

            val seen =
                runLaserBias(
                    LaserFx.snapshot(LaserFx.sourcePorts()),
                    CfgLaser.check5(),
                ).map { it.status }.toSet()
            assertTrue(CheckStatus.entries.containsAll(seen), "出现了 §13.4 之外的状态：$seen")
        }
    }
}
