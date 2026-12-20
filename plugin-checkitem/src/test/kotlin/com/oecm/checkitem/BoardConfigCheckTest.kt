/*
 * OECM — plugin-checkitem (test)
 * 检查项 1（单板配置/逻辑板）的判定断言：通过 / 失败 / 缺失 / 不适用 + 配置即判据
 *
 * ⚠️ 本组最重要的一条不是"能判对"，而是 **"判据只能来自配置"**：
 *    换掉配置里的板型码表，结论必须随之改变。这条一旦失效（比如有人把 §1.2 的
 *    P1OM256… 写进代码当默认值），症状是"改配置不生效"——而报告结论会整体反过来，
 *    却没有任何错误信息。故本文件专门有一组"阈值来自配置 + 硬编码会红"的断言。
 */
package com.oecm.checkitem

import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.model.ComponentType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class BoardConfigCheckTest {
    private fun bySubject(results: List<com.oecm.southbound.model.CheckResult>) = results.associateBy { it.subject }

    @Nested
    @DisplayName("判定：§1.2 的 10 个实例")
    inner class Judging {
        @Test
        @DisplayName("★ 10 个实例的板型码都对得上 → 10 条 PASS（条数由选出的实例集决定，不是硬编码 10）")
        fun `all ten instances pass`() {
            val snapshot = BoardFx.snapshot(BoardFx.healthyComponents())
            val results = runBoardConfig(snapshot, CfgBoards.check1())

            assertEquals(10, results.size, "候选实例数应等于 §1.2 的 10 个组件实例：$results")
            assertEquals(
                BoardFx.TABLE.map { it.component }.sorted(),
                results.map { it.subject }.sorted(),
            )
            assertTrue(results.all { it.status == CheckStatus.PASS }, "healthy 快照应当全 PASS：$results")
            assertTrue(results.all { it.checkId == "1" }, "checkId 必须是 §2 的编号 1")
        }

        @Test
        @DisplayName("一块板的 description 与期望不符 → 只该板 FAIL，且 expected/actual 可读")
        fun `mismatched description fails only that board`() {
            val snapshot =
                BoardFx.snapshot(
                    BoardFx.componentsWith(
                        replace = mapOf("OCS-1-1" to BoardFx.component("OCS-1-1", "P1OM256X", ComponentType.OCS)),
                    ),
                )
            val results = bySubject(runBoardConfig(snapshot, CfgBoards.check1()))

            val bad = results.getValue("OCS-1-1")
            assertEquals(CheckStatus.FAIL, bad.status)
            assertTrue(bad.expected!!.contains("P1OM256"), "expected 必须是配置里的期望值：${bad.expected}")
            assertEquals("P1OM256X", bad.actual, "actual 是设备报的板型码")
            assertEquals(
                9,
                results.values.count { it.status == CheckStatus.PASS },
                "只有那一块板 FAIL，其余 9 块仍 PASS：${results.values.map { it.subject to it.status }}",
            )
        }

        @Test
        @DisplayName("★ 换掉配置里的期望板型码 → 结论随之改变（判据来自配置，不是代码里的常量）")
        fun `expectation table decides the verdict`() {
            // 同一份快照，两次跑；只改配置。
            val snapshot = BoardFx.snapshot(BoardFx.healthyComponents())

            val asDevice = bySubject(runBoardConfig(snapshot, CfgBoards.check1()))
            assertEquals(CheckStatus.PASS, asDevice.getValue("OCS-1-1").status)

            // 把期望值改成设备没报的那个（模拟"配置文件被改"）：必须立刻变 FAIL。
            val wrongTable =
                BoardFx.expectations().map { row ->
                    if (row[BoardConfigKeys.COMPONENT] == "OCS-1-1") {
                        row + (BoardConfigKeys.DESCRIPTION to "P1OM999")
                    } else {
                        row
                    }
                }
            val misconfigured = bySubject(runBoardConfig(snapshot, CfgBoards.check1(expectations = wrongTable)))
            assertEquals(
                CheckStatus.FAIL,
                misconfigured.getValue("OCS-1-1").status,
                "期望值只来自配置：改配置必须改结论。若这里仍 PASS，说明实现里有一份代码内的板型码表",
            )
            assertTrue(misconfigured.getValue("OCS-1-1").expected!!.contains("P1OM999"))
        }

        @Test
        @DisplayName("description 叶本次未返回（记入 missingPaths）→ DATA_MISSING，且不得算 PASS/FAIL")
        fun `missing description is data missing`() {
            val snapshot =
                BoardFx.snapshot(
                    BoardFx.componentsWith(
                        replace =
                            mapOf(
                                "OCS-1-1" to BoardFx.component("OCS-1-1", description = null, type = ComponentType.OCS),
                            ),
                    ),
                    missing = setOf(BoardFx.MISSING_DESCRIPTION_OF_OCS1),
                )
            val results = bySubject(runBoardConfig(snapshot, CfgBoards.check1()))
            val r = results.getValue("OCS-1-1")

            assertEquals(CheckStatus.DATA_MISSING, r.status, "§13.1-2：缺失既不是 PASS 也不是 FAIL")
            assertTrue(r.detail!!.contains(BoardConfigReader.LEAF_DESCRIPTION), "detail 要点出是哪个叶：${r.detail}")
            assertTrue(r.detail!!.contains("missingPaths"), "detail 要说明缺失已被解析器记录：${r.detail}")
        }

        @Test
        @DisplayName("缺失处置可由配置改变：missing_data_policy=fail/pass 分别落 FAIL/PASS")
        fun `missing policy changes the outcome`() {
            val snapshot =
                BoardFx.snapshot(
                    BoardFx.componentsWith(
                        replace =
                            mapOf(
                                "OCS-1-1" to BoardFx.component("OCS-1-1", description = null, type = ComponentType.OCS),
                            ),
                    ),
                    missing = setOf(BoardFx.MISSING_DESCRIPTION_OF_OCS1),
                )

            assertEquals(
                CheckStatus.FAIL,
                bySubject(
                    runBoardConfig(snapshot, CfgBoards.check1(missingDataPolicy = "fail")),
                ).getValue("OCS-1-1").status,
            )
            // ⚠️ 2026-11 产品裁决：缺失是异常，**不得视为 PASS** ⇒ `pass` 取值已移除。
            assertThrows<CheckConfigException> {
                runBoardConfig(snapshot, CfgBoards.check1(missingDataPolicy = "pass"))
            }
        }

        @Test
        @DisplayName("配置未覆盖的组件 → SKIPPED_ROLE（显式记录，不得静默消失）")
        fun `uncovered component is skipped explicitly`() {
            val snapshot =
                BoardFx.snapshot(
                    BoardFx.componentsWith(
                        extra =
                            listOf(
                                BoardFx.component(
                                    "FAN-1-98",
                                    "P1FAN",
                                    ComponentType.FAN,
                                    com.oecm.southbound.model.OperStatus.ACTIVE,
                                ),
                            ),
                    ),
                )
            val results = bySubject(runBoardConfig(snapshot, CfgBoards.check1()))
            val r = results.getValue("FAN-1-98")

            assertEquals(CheckStatus.SKIPPED_ROLE, r.status, "配置没有它的期望值 → 本项无法判定")
            assertTrue(r.detail!!.contains(BoardConfigKeys.EXPECTATIONS), "detail 要指向缺哪个配置键：${r.detail}")
            assertTrue(r.detail!!.contains("红线 3"), "要说明这是「跳过必须记录」而不是静默：${r.detail}")
        }

        @Test
        @DisplayName("配置点名但快照里没有的实例 → DATA_MISSING（不是消失，也不是 FAIL）")
        fun `expected but absent instance is data missing`() {
            val snapshot = BoardFx.snapshot(BoardFx.healthyComponents().filterNot { it.name == "PSU-1-113" })
            val results = bySubject(runBoardConfig(snapshot, CfgBoards.check1()))
            val r = results.getValue("PSU-1-113")

            assertEquals(CheckStatus.DATA_MISSING, r.status)
            assertTrue(r.detail!!.contains("快照"), "detail 要说明是「本次快照里没有」：${r.detail}")
            assertEquals(10, results.size, "少一个实例也要有它的一条结果")
        }

        @Test
        @DisplayName("组件 type 叶缺失（解析层给 null）但名字在期望表里 → 仍在范围内被检查（取并集）")
        fun `component with missing type is still covered by the expectation table`() {
            val snapshot =
                BoardFx.snapshot(
                    BoardFx.componentsWith(
                        replace = mapOf("OCS-1-1" to BoardFx.component("OCS-1-1", "P1OM256", type = null)),
                    ),
                )
            val results = bySubject(runBoardConfig(snapshot, CfgBoards.check1()))
            assertEquals(
                CheckStatus.PASS,
                results.getValue("OCS-1-1").status,
                "只在 where.component_type 里选组件会让 type 缺失的板整条消失（§15 红线 3）",
            )
        }

        @Test
        @DisplayName("§13.4 只用冻结枚举里的状态（本项不得自造状态）")
        fun `statuses come from the frozen enum`() {
            val snapshot =
                BoardFx.snapshot(
                    BoardFx.componentsWith(
                        replace =
                            mapOf(
                                "OCS-1-1" to BoardFx.component("OCS-1-1", "BAD", ComponentType.OCS),
                                "MCU-1-71" to BoardFx.component("MCU-1-71", null, ComponentType.CONTROLLER_CARD),
                            ),
                    ),
                    missing = setOf(BoardFx.missingLeaf("MCU-1-71", BoardConfigReader.LEAF_DESCRIPTION)),
                )
            val seen = runBoardConfig(snapshot, CfgBoards.check1()).map { it.status }.toSet()
            assertTrue(CheckStatus.entries.containsAll(seen), "出现了 §13.4 之外的状态：$seen")
        }
    }

    @Nested
    @DisplayName("配置校验：拒绝执行不了的配置（§14.4 / §15 红线 4）")
    inner class ConfigValidation {
        @Test
        @DisplayName("缺 board_expectations → 拒绝（判据值只能来自配置）")
        fun `missing expectation table is rejected`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runBoardConfig(BoardFx.snapshot(BoardFx.healthyComponents()), CfgBoards.check1(expectations = null))
                }
            assertTrue(ex.message!!.contains(BoardConfigKeys.EXPECTATIONS), ex.message!!)
        }

        @Test
        @DisplayName("空 board_expectations → 同样拒绝（不是「什么都不查」）")
        fun `empty expectation table is rejected`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runBoardConfig(
                        BoardFx.snapshot(BoardFx.healthyComponents()),
                        CfgBoards.check1(expectations = emptyList()),
                    )
                }
            assertTrue(ex.message!!.contains(BoardConfigKeys.EXPECTATIONS), ex.message!!)
        }

        @Test
        @DisplayName("★ rule.value 被拒：检查项 1 的期望值是「按实例」的，单一值会静默用错 9 次")
        fun `single value in rule is rejected`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runBoardConfig(
                        BoardFx.snapshot(BoardFx.healthyComponents()),
                        CfgBoards.check1(
                            rule =
                                linkedMapOf(
                                    CheckConfigKeys.KIND to "equals",
                                    CheckConfigKeys.VALUE to "P1OM256",
                                ),
                        ),
                    )
                }
            assertTrue(ex.message!!.contains(CheckConfigKeys.VALUE), ex.message!!)
            assertTrue(ex.message!!.contains(BoardConfigKeys.EXPECTATIONS), "要指出正确写法：${ex.message}")
        }

        @Test
        @DisplayName("rule.kind 抄成别的检查项（all_false）→ 拒绝并提示「抄错了行」")
        fun `wrong kind is rejected`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runBoardConfig(
                        BoardFx.snapshot(BoardFx.healthyComponents()),
                        CfgBoards.check1(rule = linkedMapOf(CheckConfigKeys.KIND to "all_false")),
                    )
                }
            assertTrue(ex.message!!.contains("all_false"), ex.message!!)
            assertTrue(ex.message!!.contains("抄错了行"), "要指出最常见的成因：${ex.message}")
        }

        @Test
        @DisplayName("缺 rule / 缺 kind → 拒绝")
        fun `missing rule or kind is rejected`() {
            val noRule =
                assertThrows(CheckConfigException::class.java) {
                    runBoardConfig(BoardFx.snapshot(BoardFx.healthyComponents()), CfgBoards.check1(includeRule = false))
                }
            assertTrue(noRule.message!!.contains(CheckConfigKeys.RULE), noRule.message!!)

            val noKind =
                assertThrows(CheckConfigException::class.java) {
                    runBoardConfig(
                        BoardFx.snapshot(BoardFx.healthyComponents()),
                        CfgBoards.check1(rule = linkedMapOf<String, Any?>()),
                    )
                }
            assertTrue(noKind.message!!.contains(CheckConfigKeys.KIND), noKind.message!!)
        }

        @Test
        @DisplayName("★ require_config_name=true → 拒绝，并说明 §2 的 config/name 子判据是契约缺口")
        fun `require config name is refused with the gap explained`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runBoardConfig(
                        BoardFx.snapshot(BoardFx.healthyComponents()),
                        CfgBoards.check1(requireConfigName = true),
                    )
                }
            assertTrue(ex.message!!.contains("config/name"), ex.message!!)
            assertTrue(ex.message!!.contains("§13.2"), "要指出缺口在模型侧：${ex.message}")
        }

        @Test
        @DisplayName("where 出现本项不认识的筛选键（board_model）→ 拒绝，不得静默忽略")
        fun `unsupported where key is rejected`() {
            val config = CfgBoards.check1().toMutableMap()
            config[CheckConfigKeys.WHERE] =
                mapOf("component_type" to BoardFx.SCOPE_TYPES, "board_model" to listOf("P1OM256"))
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runBoardConfig(BoardFx.snapshot(BoardFx.healthyComponents()), config)
                }
            assertTrue(ex.message!!.contains("board_model"), ex.message!!)
            assertTrue(ex.message!!.contains("无法执行的筛选键"), ex.message!!)
        }

        @Test
        @DisplayName("where.component_type 含非法类型 → 拒绝（并列出合法取值）")
        fun `illegal component type is rejected`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runBoardConfig(
                        BoardFx.snapshot(BoardFx.healthyComponents()),
                        CfgBoards.check1(scopeTypes = listOf("BOARD")),
                    )
                }
            assertTrue(ex.message!!.contains("BOARD"), ex.message!!)
            assertTrue(ex.message!!.contains("ComponentType"), "要指向模型枚举：${ex.message}")
        }

        @Test
        @DisplayName("expected_component_count 与实际条数不符 → 拒绝（少一个实例 = 该板不被检查）")
        fun `expected count mismatch is rejected`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runBoardConfig(
                        BoardFx.snapshot(BoardFx.healthyComponents()),
                        CfgBoards.check1(expectedCount = 10).let {
                            // 删掉一行再要求 10 条 → 必须报错，而不是安静地只查 9 个
                            @Suppress("UNCHECKED_CAST")
                            val table = (it[BoardConfigKeys.EXPECTATIONS] as List<Map<String, Any?>>).dropLast(1)
                            it + (BoardConfigKeys.EXPECTATIONS to table)
                        },
                    )
                }
            assertTrue(ex.message!!.contains(BoardConfigKeys.EXPECTED_COUNT), ex.message!!)
            assertTrue(ex.message!!.contains("静默失效"), "要说明为什么这条键存在：${ex.message}")
        }

        @Test
        @DisplayName("期望表里重复组件名 / 空板型码 → 拒绝")
        fun `duplicate component or empty description is rejected`() {
            val dup =
                BoardFx.expectations() +
                    linkedMapOf(
                        BoardConfigKeys.COMPONENT to "OCS-1-1",
                        BoardConfigKeys.DESCRIPTION to "P1OM256",
                    )
            val e1 =
                assertThrows(CheckConfigException::class.java) {
                    runBoardConfig(BoardFx.snapshot(BoardFx.healthyComponents()), CfgBoards.check1(expectations = dup))
                }
            assertTrue(e1.message!!.contains("重复"), e1.message!!)

            val blank = listOf(linkedMapOf(BoardConfigKeys.COMPONENT to "OCS-1-1", BoardConfigKeys.DESCRIPTION to " "))
            val e2 =
                assertThrows(CheckConfigException::class.java) {
                    runBoardConfig(
                        BoardFx.snapshot(BoardFx.healthyComponents()),
                        CfgBoards.check1(expectations = blank),
                    )
                }
            assertTrue(e2.message!!.contains(BoardConfigKeys.DESCRIPTION), e2.message!!)
        }
    }

    @Nested
    @DisplayName("插件身份")
    inner class Spec {
        @Test
        @DisplayName("检查项 id / 能力名与 §2 编号一致")
        fun `check id and capability`() {
            val item = BoardConfigCheckItem()
            assertEquals("1", item.id)
            assertEquals("1", BoardConfigSpec.CHECK_ID)
            assertEquals("check-item.board-config", BoardConfigSpec.CAPABILITY_NAME)
            assertNotNull(item.descriptor.provides.singleOrNull(), "必须恰好声明一项能力")
        }
    }
}
