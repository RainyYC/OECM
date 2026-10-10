/*
 * NMLite — plugin-checkitem (test)
 * 检查项 11（TKP1OMC 光口使用）的判定断言
 *
 * ⚠️ 本组要钉两件容易被"看起来合理"的写法搞砸的事：
 *  ① **双向**：§13.2 的 list key 是 src-port，只按 key 索引会漏掉"仅作 dst 出现"的口；
 *  ② **极性**：§2 没定义"未使用"该判什么 → 本实现要求配置显式给出
 *     （`rule.when_unused: fail | skip`），缺了就拒绝运行。故"空 links 表"的那两条
 *     断言分别在两种极性下给出**明确结论**，而不是崩或猜。
 */
package com.nmlite.checkitem

import com.nmlite.southbound.model.CheckStatus
import com.nmlite.southbound.model.LinkState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class PortUsageCheckTest {

    private fun bySubject(results: List<com.nmlite.southbound.model.CheckResult>) =
        results.associateBy { it.subject }

    private fun smallSnapshot(links: List<com.nmlite.southbound.model.CrossLink>) =
        UsageFx.snapshot(listOf(UsageFx.port("PORT-1-1-1"), UsageFx.port("PORT-1-1-2"), UsageFx.port("PORT-1-1-3")), links)

    @Nested
    @DisplayName("判定：在任一 link 的 src 或 dst 中即视为已使用")
    inner class Judging {

        @Test
        @DisplayName("★ 作为 src 出现 → PASS")
        fun `src is used`() {
            val snapshot = smallSnapshot(listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2")))
            val results = bySubject(runPortUsage(snapshot, CfgUsage.check11()))
            assertEquals(CheckStatus.PASS, results.getValue("PORT-1-1-1").status)
            assertEquals("已使用", results.getValue("PORT-1-1-1").actual)
        }

        @Test
        @DisplayName("★ 仅作为 dst 出现也算已使用（key 是 src-port，双向索引不能漏）")
        fun `dst only is used too`() {
            // PORT-1-1-3 只在 dst 侧出现，任何 link 的 src 都不是它。
            val links = listOf(Fx.oneWay("PORT-1-1-1", "PORT-1-1-3"))
            val results = bySubject(runPortUsage(smallSnapshot(links), CfgUsage.check11()))
            assertEquals(
                CheckStatus.PASS,
                results.getValue("PORT-1-1-3").status,
                "§13.2：list key 是 src-port，作为 dst 的口不唯一——只按 key 索引会漏掉它",
            )
            assertEquals("已使用", results.getValue("PORT-1-1-3").actual)
        }

        @Test
        @DisplayName("★ 只看存在性：方向 state 全 DOWN 也不影响「已使用」的结论")
        fun `down states do not change usage`() {
            val links = listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2", LinkState.LINK_DOWN, LinkState.LINK_DOWN))
            val results = bySubject(runPortUsage(smallSnapshot(links), CfgUsage.check11()))
            assertEquals(
                CheckStatus.PASS,
                results.getValue("PORT-1-1-1").status,
                "本项判「在不在 link 里」，UP/DOWN 是检查项 3/4 的事（§13.3），不得混用",
            )
            assertTrue(results.getValue("PORT-1-1-1").detail!!.contains("存在性"), results.getValue("PORT-1-1-1").detail!!)
        }
    }

    @Nested
    @DisplayName("极性：§2 未定义「未使用」的处置（本实现要求配置显式给出）")
    inner class Polarity {

        @Test
        @DisplayName("when_unused=skip → 未使用的口落 SKIPPED_ROLE（记录事实，不判故障）")
        fun `unused with skip is recorded`() {
            val snapshot = smallSnapshot(listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2")))
            val results = bySubject(runPortUsage(snapshot, CfgUsage.check11(whenUnused = "skip")))
            val r = results.getValue("PORT-1-1-3")
            assertEquals(CheckStatus.SKIPPED_ROLE, r.status)
            assertEquals("未使用", r.actual)
            assertTrue(r.detail!!.contains("[待验]"), "要标注极性未定：${r.detail}")
            assertTrue(r.detail!!.contains("红线 3"), "跳过是结论，要说明为什么必须记录：${r.detail}")
        }

        @Test
        @DisplayName("when_unused=fail → 未使用的口落 FAIL")
        fun `unused with fail is a failure`() {
            val snapshot = smallSnapshot(listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2")))
            val r = bySubject(runPortUsage(snapshot, CfgUsage.check11(whenUnused = "fail"))).getValue("PORT-1-1-3")
            assertEquals(CheckStatus.FAIL, r.status)
            assertTrue(r.detail!!.contains("when_unused=fail"), r.detail!!)
            assertTrue(r.detail!!.contains("[待验]"), r.detail!!)
        }

        @Test
        @DisplayName("★ 空 links 表（= 无交叉的确定事实）：skip 下全部 SKIPPED_ROLE")
        fun `empty links with skip`() {
            val results = runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(whenUnused = "skip"))
            assertEquals(3, results.size, "空 links 也要每个口一条结论，不能崩、不能少")
            assertTrue(results.all { it.status == CheckStatus.SKIPPED_ROLE }, "$results")
            assertTrue(results.all { it.detail!!.contains("空表") }, "detail 要说明 links 为空：${results.first().detail}")
        }

        @Test
        @DisplayName("★ 空 links 表：fail 下全部 FAIL（结论明确，而不是崩）")
        fun `empty links with fail`() {
            val results = runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(whenUnused = "fail"))
            assertEquals(3, results.size)
            assertTrue(results.all { it.status == CheckStatus.FAIL }, "$results")
        }

        @Test
        @DisplayName("★★ 缺 when_unused → 拒绝运行（§2 歧义不得由实现自行裁决）")
        fun `missing polarity is refused`() {
            val ex = assertThrows(CheckConfigException::class.java) {
                runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(whenUnused = null))
            }
            assertTrue(ex.message!!.contains(PortUsageKeys.WHEN_UNUSED), ex.message!!)
            assertTrue(ex.message!!.contains("[待验]"), "要标注这是文档侧待裁决项：${ex.message}")
            assertTrue(ex.message!!.contains("links=0"), "要说明两种极性的实际后果：${ex.message}")
        }

        @Test
        @DisplayName("when_unused 取值非法 → 拒绝")
        fun `illegal polarity is refused`() {
            val ex = assertThrows(CheckConfigException::class.java) {
                runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(whenUnused = "report"))
            }
            assertTrue(ex.message!!.contains("report"), ex.message!!)
            assertTrue(ex.message!!.contains(UnusedPolarity.WIRE_NAMES.toString()), ex.message!!)
        }
    }

    @Nested
    @DisplayName("范围：缺省全部光口（§14.2 条数 284），可选按角色收窄")
    inner class Scope {

        @Test
        @DisplayName("★ 缺省范围 = 全部 PORT-* 口（含网管口），每个口都有结论")
        fun `default scope is all optical ports`() {
            val results = runPortUsage(UsageFx.snapshot(UsageFx.allPorts()), CfgUsage.check11(whenUnused = "skip"))
            assertEquals(284, results.size, "§1.3 的 284 个 PORT-* 口（§14.2 表：检查项 11 条数 284）")
            assertTrue(results.any { it.subject == "PORT-1-71-NM" }, "网管口也在候选集里（本项不排除它）")
            assertTrue(results.all { it.status == CheckStatus.SKIPPED_ROLE }, "links 为空 → 全部未使用")
        }

        @Test
        @DisplayName("可选按角色收窄：范围外的口 → SKIPPED_ROLE，范围内的口照判")
        fun `optional role scoping`() {
            val snapshot = UsageFx.snapshot(UsageFx.allPorts(), listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2")))
            val results = bySubject(
                runPortUsage(
                    snapshot,
                    CfgUsage.check11(scopeRoles = listOf("BUSINESS"), roleRules = UsageFx.ROLE_TABLE),
                ),
            )
            assertEquals(CheckStatus.PASS, results.getValue("PORT-1-1-1").status)
            assertEquals(CheckStatus.SKIPPED_ROLE, results.getValue("PORT-1-11-ST1").status)
            assertTrue(results.getValue("PORT-1-11-ST1").detail!!.contains("where.port_role"))
        }

        @Test
        @DisplayName("not_applicable_ports 点名的口 → SKIPPED_ROLE")
        fun `not applicable ports are skipped`() {
            val r = bySubject(
                runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(notApplicable = listOf("PORT-1-1-3"))),
            ).getValue("PORT-1-1-3")
            assertEquals(CheckStatus.SKIPPED_ROLE, r.status)
            assertTrue(r.detail!!.contains(CheckConfigKeys.NOT_APPLICABLE_PORTS))
        }

        @Test
        @DisplayName("给了 role_rules 却没限定角色 → 拒绝（死配置，§14.4-5 同类）")
        fun `role rules without scope are refused`() {
            val ex = assertThrows(CheckConfigException::class.java) {
                runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(roleRules = UsageFx.ROLE_TABLE))
            }
            assertTrue(ex.message!!.contains("死配置"), ex.message!!)
            assertTrue(ex.message!!.contains("284"), "要说明缺省范围是全部 284 个光口：${ex.message}")
        }

        @Test
        @DisplayName("限定角色却缺 role_rules → 拒绝（§15 红线 5）")
        fun `scope without role rules is refused`() {
            val ex = assertThrows(CheckConfigException::class.java) {
                runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(scopeRoles = listOf("BUSINESS")))
            }
            assertTrue(ex.message!!.contains(CheckConfigKeys.ROLE_RULES), ex.message!!)
            assertTrue(ex.message!!.contains("红线 5"), ex.message!!)
        }
    }

    @Nested
    @DisplayName("配置校验")
    inner class ConfigValidation {

        @Test
        @DisplayName("kind 抄成别的检查项（all_false）→ 拒绝")
        fun `wrong kind is rejected`() {
            val ex = assertThrows(CheckConfigException::class.java) {
                runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(kind = "all_false"))
            }
            assertTrue(ex.message!!.contains("all_false"), ex.message!!)
            assertTrue(ex.message!!.contains("抄错了行"), ex.message!!)
        }

        @Test
        @DisplayName("缺 rule → 拒绝")
        fun `missing rule is rejected`() {
            val ex = assertThrows(CheckConfigException::class.java) {
                runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(includeRule = false))
            }
            assertTrue(ex.message!!.contains(CheckConfigKeys.RULE), ex.message!!)
        }

        @Test
        @DisplayName("where.board_model → 拒绝，并指出是 §13.2 模型缺口（本项也做不到按板型筛）")
        fun `board model is refused with the model gap`() {
            val ex = assertThrows(CheckConfigException::class.java) {
                runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(boardModel = "P1OMC"))
            }
            assertTrue(ex.message!!.contains("board_model"), ex.message!!)
            assertTrue(ex.message!!.contains("§13.2"), ex.message!!)
        }
    }

    @Nested
    @DisplayName("插件身份")
    inner class Spec {

        @Test
        @DisplayName("检查项 id / 能力名与 §2 编号一致；结果只用 §13.4 的枚举")
        fun `identity and statuses`() {
            val item = PortUsageCheckItem()
            assertEquals("11", item.id)
            assertEquals("check-item.port-usage", PortUsageSpec.CAPABILITY_NAME)

            val seen = runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(whenUnused = "fail")).map { it.status }.toSet()
            assertTrue(CheckStatus.entries.containsAll(seen), "出现了 §13.4 之外的状态：$seen")
        }
    }
}
