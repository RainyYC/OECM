/*
 * OECM — plugin-checkitem (test)
 * 检查项 2（单板工作状态）的判定断言
 *
 * ⚠️ 本组要钉住的核心是 §11.2-B2 的处理方式：**比较方式由配置裁决**
 *    （`equals` 单值 / `in_whitelist` 白名单），实现不得自行选一个。
 *    故最关键的断言是：同一份快照，只改配置里的比较方式 → 结论相反。
 *    那正是"判 = ACTIVE 还是 ∈ 白名单"这个待验问题在代码里的形态。
 */
package com.oecm.checkitem

import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.model.ComponentType
import com.oecm.southbound.model.OperStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class BoardStatusCheckTest {
    private fun bySubject(results: List<com.oecm.southbound.model.CheckResult>) = results.associateBy { it.subject }

    /** 一块处于 STANDBY 的板（B2 未闭环前的"合法但未见过的值"）。 */
    private fun withStandby(name: String = "OCS-1-1") =
        BoardFx.snapshot(
            BoardFx.componentsWith(
                replace = mapOf(name to BoardFx.component(name, "P1OM256", ComponentType.OCS, OperStatus.STANDBY)),
            ),
        )

    @Nested
    @DisplayName("判定：等值判据（kind=equals）")
    inner class Equals {
        @Test
        @DisplayName("★ 10 块板 oper-status=ACTIVE → 10 条 PASS")
        fun `all active pass`() {
            val results = runBoardStatus(BoardFx.snapshot(BoardFx.healthyComponents()), CfgStatus.check2())
            assertEquals(10, results.size)
            assertTrue(results.all { it.status == CheckStatus.PASS }, "$results")
            assertTrue(results.all { it.checkId == "2" })
            assertTrue(
                results.first().expected!!.contains("ACTIVE"),
                "expected 要回显配置里的写法：${results.first().expected}",
            )
        }

        @Test
        @DisplayName("一块板 STANDBY → 该板 FAIL（equals 只认 ACTIVE）")
        fun `standby fails under equals`() {
            val r = bySubject(runBoardStatus(withStandby(), CfgStatus.check2())).getValue("OCS-1-1")
            assertEquals(CheckStatus.FAIL, r.status)
            assertEquals("oc-platform-types:STANDBY", r.actual)
            assertTrue(r.expected!!.contains("ACTIVE"))
        }

        @Test
        @DisplayName("设备报的 UNKNOWN（枚举收录的字面值）→ FAIL，不是缺失")
        fun `explicit unknown is a fail`() {
            val snapshot =
                BoardFx.snapshot(
                    BoardFx.componentsWith(
                        replace =
                            mapOf(
                                "OCS-1-1" to
                                    BoardFx.component("OCS-1-1", "P1OM256", ComponentType.OCS, OperStatus.UNKNOWN),
                            ),
                    ),
                )
            val r = bySubject(runBoardStatus(snapshot, CfgStatus.check2())).getValue("OCS-1-1")
            assertEquals(CheckStatus.FAIL, r.status, "设备确实报了一个状态（UNKNOWN），只是它不是 ACTIVE")
            assertEquals("oc-platform-types:UNKNOWN", r.actual)
        }
    }

    @Nested
    @DisplayName("判定：白名单判据（kind=in_whitelist）—— 插件侧补充的形态")
    inner class Whitelist {
        @Test
        @DisplayName("白名单含 STANDBY → 同一快照由 FAIL 变 PASS")
        fun `whitelist accepts standby`() {
            val r =
                bySubject(
                    runBoardStatus(
                        withStandby(),
                        CfgStatus.check2(
                            kind = "in_whitelist",
                            value = null,
                            values = listOf("oc-platform-types:ACTIVE", "oc-platform-types:STANDBY"),
                        ),
                    ),
                ).getValue("OCS-1-1")
            assertEquals(CheckStatus.PASS, r.status)
            assertTrue(r.expected!!.contains("∈"), "expected 要体现白名单语义：${r.expected}")
            assertTrue(r.expected!!.contains("STANDBY"))
        }

        @Test
        @DisplayName("★ 同一快照、只改比较方式 → 结论相反（这就是 §11.2-B2 的两种答案）")
        fun `switching the comparison mode flips the verdict`() {
            val snapshot = withStandby()

            val asEquals = bySubject(runBoardStatus(snapshot, CfgStatus.check2())).getValue("OCS-1-1")
            val asWhitelist =
                bySubject(
                    runBoardStatus(
                        snapshot,
                        CfgStatus.check2(
                            kind = "in_whitelist",
                            value = null,
                            values = listOf("oc-platform-types:ACTIVE", "oc-platform-types:STANDBY"),
                        ),
                    ),
                ).getValue("OCS-1-1")

            assertEquals(CheckStatus.FAIL, asEquals.status, "判 == ACTIVE 时 STANDBY 必须 FAIL")
            assertEquals(CheckStatus.PASS, asWhitelist.status, "判 ∈ 白名单（含 STANDBY）时必须 PASS")
            assertTrue(
                asEquals.status != asWhitelist.status,
                "比较方式必须真的参与判定——若两者结论相同，说明实现把比较方式写死了",
            )
        }

        @Test
        @DisplayName("状态不在白名单里 → FAIL")
        fun `status outside the whitelist fails`() {
            val r =
                bySubject(
                    runBoardStatus(
                        withStandby(),
                        CfgStatus.check2(
                            kind = "in_whitelist",
                            value = null,
                            values = listOf("oc-platform-types:ACTIVE"),
                        ),
                    ),
                ).getValue("OCS-1-1")
            assertEquals(CheckStatus.FAIL, r.status)
        }
    }

    @Nested
    @DisplayName("缺失：不得算 PASS/FAIL（§13.1-2 / §11.2-B2）")
    inner class Missing {
        @Test
        @DisplayName("oper-status 叶本次未返回（记入 missingPaths）→ DATA_MISSING，detail 点出 §11.2-B2")
        fun `missing oper status is data missing`() {
            val snapshot =
                BoardFx.snapshot(
                    BoardFx.componentsWith(
                        replace =
                            mapOf(
                                "OCS-1-1" to
                                    BoardFx.component("OCS-1-1", "P1OM256", ComponentType.OCS, operStatus = null),
                            ),
                    ),
                    missing = setOf(BoardFx.MISSING_OPER_STATUS_OF_OCS1),
                )
            val r = bySubject(runBoardStatus(snapshot, CfgStatus.check2())).getValue("OCS-1-1")

            assertEquals(CheckStatus.DATA_MISSING, r.status)
            assertTrue(r.detail!!.contains(OPER_STATUS_LEAF_PATH), "detail 要点出叶路径：${r.detail}")
            assertTrue(r.detail!!.contains("§11.2-B2"), "detail 要带上待验标记（B2：全集未知）：${r.detail}")
        }

        @Test
        @DisplayName("missing_data_policy 可改变缺失处置（fail → FAIL、pass → PASS）")
        fun `missing policy changes the outcome`() {
            val snapshot =
                BoardFx.snapshot(
                    BoardFx.componentsWith(
                        replace =
                            mapOf(
                                "OCS-1-1" to
                                    BoardFx.component("OCS-1-1", "P1OM256", ComponentType.OCS, operStatus = null),
                            ),
                    ),
                    missing = setOf(BoardFx.MISSING_OPER_STATUS_OF_OCS1),
                )
            assertEquals(
                CheckStatus.FAIL,
                bySubject(
                    runBoardStatus(snapshot, CfgStatus.check2(missingDataPolicy = "fail")),
                ).getValue("OCS-1-1").status,
            )
            // ⚠️ 2026-11 产品裁决：缺失是异常，**不得视为 PASS** ⇒ `pass` 取值已被移除。
            //    这行原来断言 "pass ⇒ PASS"，那是被否决的语义，故改成断言**配置被拒**。
            assertThrows<CheckConfigException> {
                runBoardStatus(snapshot, CfgStatus.check2(missingDataPolicy = "pass"))
            }
        }

        @Test
        @DisplayName("结果 detail 始终带 [待验] §11.2-B2（判定与文档状态一致）")
        fun `verdicts carry the pending verification marker`() {
            val results = runBoardStatus(BoardFx.snapshot(BoardFx.healthyComponents()), CfgStatus.check2())
            assertTrue(
                results.all { it.detail?.contains("§11.2-B2") == true },
                "每条结果都要标注判据的待验状态（B2）：${results.first().detail}",
            )
        }
    }

    @Nested
    @DisplayName("配置校验")
    inner class ConfigValidation {
        @Test
        @DisplayName("缺 rule / 缺 kind → 拒绝，并说明 B2 必须显式裁决")
        fun `missing rule or kind is rejected`() {
            val noRule =
                assertThrows(CheckConfigException::class.java) {
                    runBoardStatus(BoardFx.snapshot(BoardFx.healthyComponents()), CfgStatus.check2(includeRule = false))
                }
            assertTrue(noRule.message!!.contains("§11.2-B2"), noRule.message!!)

            val noKind =
                assertThrows(CheckConfigException::class.java) {
                    runBoardStatus(
                        BoardFx.snapshot(BoardFx.healthyComponents()),
                        CfgStatus.check2(kind = null, value = null),
                    )
                }
            assertTrue(noKind.message!!.contains("§11.2-B2"), noKind.message!!)
        }

        @Test
        @DisplayName("★ 缺 value（equals）/ 缺 values（in_whitelist）→ 拒绝，不回落默认 ACTIVE")
        fun `missing value or values is rejected`() {
            val e1 =
                assertThrows(CheckConfigException::class.java) {
                    runBoardStatus(BoardFx.snapshot(BoardFx.healthyComponents()), CfgStatus.check2(value = null))
                }
            assertTrue(e1.message!!.contains(CheckConfigKeys.VALUE), e1.message!!)
            assertTrue(e1.message!!.contains("ACTIVE"), "要点明「没有代码内的 ACTIVE 常量」：${e1.message}")

            val e2 =
                assertThrows(CheckConfigException::class.java) {
                    runBoardStatus(
                        BoardFx.snapshot(BoardFx.healthyComponents()),
                        CfgStatus.check2(kind = "in_whitelist", value = null),
                    )
                }
            assertTrue(e2.message!!.contains(BoardStatusKeys.VALUES), e2.message!!)
        }

        @Test
        @DisplayName("白名单为空 → 拒绝（会让所有板 FAIL，而运维以为只是还没填）")
        fun `empty whitelist is rejected`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runBoardStatus(
                        BoardFx.snapshot(BoardFx.healthyComponents()),
                        CfgStatus.check2(kind = "in_whitelist", value = null, values = emptyList()),
                    )
                }
            assertTrue(ex.message!!.contains(BoardStatusKeys.VALUES), ex.message!!)
        }

        @Test
        @DisplayName("kind 与取值字段不匹配（equals+values / in_whitelist+value）→ 拒绝")
        fun `mismatched value field is rejected`() {
            val e1 =
                assertThrows(CheckConfigException::class.java) {
                    runBoardStatus(
                        BoardFx.snapshot(BoardFx.healthyComponents()),
                        CfgStatus.check2(kind = "equals", value = null, values = listOf("oc-platform-types:ACTIVE")),
                    )
                }
            assertTrue(e1.message!!.contains(BoardStatusKeys.VALUES), e1.message!!)

            val e2 =
                assertThrows(CheckConfigException::class.java) {
                    runBoardStatus(
                        BoardFx.snapshot(BoardFx.healthyComponents()),
                        CfgStatus.check2(
                            kind = "in_whitelist",
                            value = "oc-platform-types:ACTIVE",
                            values = listOf("oc-platform-types:ACTIVE"),
                        ),
                    )
                }
            assertTrue(e2.message!!.contains(CheckConfigKeys.VALUE), e2.message!!)
        }

        @Test
        @DisplayName("★ 白名单里出现模型未收录的状态 → 拒绝（解析层会给 null，那条白名单永远命不中）")
        fun `status unknown to the model is rejected`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runBoardStatus(
                        BoardFx.snapshot(BoardFx.healthyComponents()),
                        CfgStatus.check2(
                            kind = "in_whitelist",
                            value = null,
                            values = listOf("oc-platform-types:ACTIVE", "oc-platform-types:STANDBY2"),
                        ),
                    )
                }
            assertTrue(ex.message!!.contains("STANDBY2"), ex.message!!)
            assertTrue(ex.message!!.contains("§11.2-B2"), "要说明这与 B2 有关：${ex.message}")
            assertTrue(ex.message!!.contains("OperStatus"), "要指向模型枚举：${ex.message}")
        }

        @Test
        @DisplayName("kind 抄成别的检查项（equals_when_idle）→ 拒绝并提示抄错了行")
        fun `wrong kind is rejected`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runBoardStatus(
                        BoardFx.snapshot(BoardFx.healthyComponents()),
                        CfgStatus.check2(kind = "equals_when_idle", value = null),
                    )
                }
            assertTrue(ex.message!!.contains("equals_when_idle"), ex.message!!)
            assertTrue(ex.message!!.contains("抄错了行"), ex.message!!)
        }

        @Test
        @DisplayName("where 出现本项不认识的筛选键 → 拒绝")
        fun `unsupported where key is rejected`() {
            val config = CfgStatus.check2().toMutableMap()
            config[CheckConfigKeys.WHERE] =
                mapOf("component_type" to BoardFx.SCOPE_TYPES, "port_role" to listOf("BUSINESS"))
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runBoardStatus(BoardFx.snapshot(BoardFx.healthyComponents()), config)
                }
            assertTrue(ex.message!!.contains("port_role"), ex.message!!)
        }
    }

    @Nested
    @DisplayName("范围：显式名单可覆盖 type 缺失的板")
    inner class Scope {
        @Test
        @DisplayName("board_components 点名的板（type 叶缺失）→ 仍被检查，落 DATA_MISSING 而不是消失")
        fun `explicit list covers a component with missing type`() {
            val snapshot =
                BoardFx.snapshot(
                    BoardFx.componentsWith(
                        replace =
                            mapOf(
                                "OCS-1-1" to BoardFx.component("OCS-1-1", "P1OM256", type = null, operStatus = null),
                            ),
                    ),
                    missing =
                        setOf(
                            BoardFx.missingLeaf("OCS-1-1", "state/type"),
                            BoardFx.MISSING_OPER_STATUS_OF_OCS1,
                        ),
                )
            val results =
                bySubject(
                    runBoardStatus(snapshot, CfgStatus.check2(components = listOf("OCS-1-1"))),
                )
            assertEquals(
                CheckStatus.DATA_MISSING,
                results.getValue("OCS-1-1").status,
                "type 缺失的板只会被显式名单选中；否则它整条从结果里消失（§15 红线 3）",
            )
        }
    }
}
