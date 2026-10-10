/*
 * NMLite — plugin-checkitem (test)
 * 检查项 11（TKP1OMC 光口使用）的判定断言
 *
 * ⚠️ 本组要钉三件容易被"看起来合理"的写法搞砸的事：
 *  ① **双向**：§13.2 的 list key 是 src-port，只按 key 索引会漏掉"仅作 dst 出现"的口；
 *  ② **口径**：§2 没定义"未使用"该判什么，裁决结果是**缺省仅报告观测值**
 *     （`CheckStatus.OBSERVED`），**不据此判故障**。故这里既钉"观测不是结论"，
 *     也钉"严格模式（`rule.when_unused: fail`）必须由配置显式选择、缺省路径不经过它"；
 *  ③ **空 links 表**（= 无交叉的确定事实）在两种口径下都要给出**明确结论**，而不是崩或消失。
 */
package com.nmlite.checkitem

import com.nmlite.southbound.model.CheckStatus
import com.nmlite.southbound.model.LinkState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
        @DisplayName("★ 作为 src 出现 → 观测 USED（OBSERVED，不是 PASS）")
        fun `src is used`() {
            val snapshot = smallSnapshot(listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2")))
            val results = bySubject(runPortUsage(snapshot, CfgUsage.check11()))
            assertEquals(CheckStatus.OBSERVED, results.getValue("PORT-1-1-1").status)
            assertEquals("USED", results.getValue("PORT-1-1-1").actual)
        }

        @Test
        @DisplayName("★ 仅作为 dst 出现也算已使用（key 是 src-port，双向索引不能漏）")
        fun `dst only is used too`() {
            // PORT-1-1-3 只在 dst 侧出现，任何 link 的 src 都不是它。
            val links = listOf(Fx.oneWay("PORT-1-1-1", "PORT-1-1-3"))
            val results = bySubject(runPortUsage(smallSnapshot(links), CfgUsage.check11()))
            assertEquals(
                CheckStatus.OBSERVED,
                results.getValue("PORT-1-1-3").status,
                "§13.2：list key 是 src-port，作为 dst 的口不唯一——只按 key 索引会漏掉它",
            )
            assertEquals("USED", results.getValue("PORT-1-1-3").actual)
        }

        @Test
        @DisplayName("★ 只看存在性：方向 state 全 DOWN 也不影响「已使用」的结论")
        fun `down states do not change usage`() {
            val links = listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2", LinkState.LINK_DOWN, LinkState.LINK_DOWN))
            val results = bySubject(runPortUsage(smallSnapshot(links), CfgUsage.check11()))
            assertEquals(
                CheckStatus.OBSERVED,
                results.getValue("PORT-1-1-1").status,
                "本项观测「在不在 link 里」，UP/DOWN 是检查项 3/4 的事（§13.3），不得混用",
            )
            assertTrue(results.getValue("PORT-1-1-1").detail!!.contains("存在性"), results.getValue("PORT-1-1-1").detail!!)
        }
    }

    @Nested
    @DisplayName("口径：缺省仅报告观测值；严格模式必须显式选择")
    inner class Policy {

        @Test
        @DisplayName("★★ 缺省（不写 when_unused）→ USED/UNUSED 都是 OBSERVED，且不是 PASS/FAIL/SKIPPED")
        fun `default is observation only`() {
            val snapshot = smallSnapshot(listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2")))
            val results = bySubject(runPortUsage(snapshot, CfgUsage.check11()))

            // 已使用的口：仍是观测（本项在观测口径下**不判**"这个口没问题"）
            val used = results.getValue("PORT-1-1-1")
            assertEquals(CheckStatus.OBSERVED, used.status, "已使用也只是观测事实：${used.detail}")
            assertEquals("USED", used.actual)
            // 未使用的口：同样是观测，**不是 FAIL**
            val unused = results.getValue("PORT-1-1-3")
            assertEquals(CheckStatus.OBSERVED, unused.status, "未使用不天然意味着 FAIL：${unused.detail}")
            assertEquals("UNUSED", unused.actual)

            // ★ 与相邻三类的边界（模型侧只保证枚举不同，这里保证本项**真的**没用错）
            listOf(used, unused).forEach { r ->
                assertFalse(
                    r.status == CheckStatus.PASS || r.status == CheckStatus.FAIL ||
                        r.status == CheckStatus.SKIPPED_ROLE || r.status == CheckStatus.SKIPPED_IDLE_CROSS,
                    "观测值不得复用相邻状态：${r.status}",
                )
                assertFalse(r.status.isVerdict, "观测值不是判据结论")
            }
            assertTrue(unused.detail!!.contains("观测值"), "detail 要写明这是观测值：${unused.detail}")
            assertTrue(unused.detail!!.contains("不是结论"), unused.detail!!)
        }

        @Test
        @DisplayName("★ 口径已定：detail 里不得再出现「未定义 / 待验」这类会误导的标注")
        fun `no stale pending marker`() {
            val snapshot = smallSnapshot(listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2")))
            val results = runPortUsage(snapshot, CfgUsage.check11())
            results.forEach { r ->
                assertFalse(
                    r.detail!!.contains("未定义") || r.detail!!.contains("[待验]"),
                    "口径已裁决（R15），不该再标「未定义/待验」：${r.detail}",
                )
                assertTrue(r.detail!!.contains("R15"), "要指出这个口径是哪次裁决的结果：${r.detail}")
            }
        }

        @Test
        @DisplayName("★ 严格模式（when_unused=fail）是显式选择：已使用 → PASS，未使用 → FAIL")
        fun `strict mode is explicit`() {
            val snapshot = smallSnapshot(listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2")))
            val results = bySubject(runPortUsage(snapshot, CfgUsage.check11(whenUnused = "fail")))

            assertEquals(CheckStatus.PASS, results.getValue("PORT-1-1-1").status, "严格模式下「都应被使用」⇒ 已使用满足判据")
            val unused = results.getValue("PORT-1-1-3")
            assertEquals(CheckStatus.FAIL, unused.status)
            assertTrue(unused.detail!!.contains("when_unused=fail"), unused.detail!!)
            assertTrue(
                unused.detail!!.contains("配置选择"),
                "要说清这个 FAIL 来自配置选择，而不是 §2 的默认口径：${unused.detail}",
            )
            assertTrue(
                unused.detail!!.contains("期望占用端口集"),
                "要指出真正的验收判据（期望集）尚未实现：${unused.detail}",
            )
        }

        @Test
        @DisplayName("★★ 同一份快照：不写键 → OBSERVED，写 fail → FAIL（缺省路径不经过严格模式）")
        fun `default path does not go through strict mode`() {
            val snapshot = smallSnapshot(listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2")))
            val byDefault = bySubject(runPortUsage(snapshot, CfgUsage.check11())).getValue("PORT-1-1-3")
            val strict = bySubject(runPortUsage(snapshot, CfgUsage.check11(whenUnused = "fail"))).getValue("PORT-1-1-3")

            assertEquals(CheckStatus.OBSERVED, byDefault.status)
            assertEquals(CheckStatus.FAIL, strict.status)
            assertFalse(
                byDefault.status == strict.status,
                "若两者相同，说明缺省路径偷偷走到了严格模式（正是裁决要避免的误报）",
            )
        }

        @Test
        @DisplayName("★ 空 links 表（= 无交叉的确定事实）→ 缺省下全部 OBSERVED(UNUSED)，不崩、不消失")
        fun `empty links under observation`() {
            val results = runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11())
            assertEquals(3, results.size, "空 links 也要每个口一条观测结论，不能崩、不能少")
            assertTrue(results.all { it.status == CheckStatus.OBSERVED }, "$results")
            assertTrue(results.all { it.actual == "UNUSED" }, "$results")
            assertTrue(results.all { it.detail!!.contains("空表") }, "detail 要说明 links 为空：${results.first().detail}")
        }

        @Test
        @DisplayName("★ 空 links 表 + 严格模式 → 全部 FAIL（结论明确，且是配置选择的后果）")
        fun `empty links under strict mode`() {
            val results = runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(whenUnused = "fail"))
            assertEquals(3, results.size)
            assertTrue(results.all { it.status == CheckStatus.FAIL }, "$results")
        }

        @Test
        @DisplayName("已删除的旧取值 skip → 拒绝，并说明口径已定 + 给出替代")
        fun `legacy skip is refused`() {
            val ex = assertThrows(CheckConfigException::class.java) {
                // ⚠️ 这里**必须**显式写回旧取值：上一轮的全局替换把新用例里的 "skip" 也一起改掉了，
                //    于是这条用例变成"跑缺省口径"——不抛异常，断言自然红（这正是它该有的反应）。
                runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(whenUnused = "skip"))
            }
            assertTrue(ex.message!!.contains("已删除"), ex.message!!)
            assertTrue(ex.message!!.contains("R15"), "要指出口径已裁决：${ex.message}")
            assertTrue(ex.message!!.contains("没评估"), "要说清为什么 skip 现在更误导：${ex.message}")
        }

        @Test
        @DisplayName("when_unused 取值非法 → 拒绝（合法集只有 fail，或干脆不写）")
        fun `illegal policy is refused`() {
            val ex = assertThrows(CheckConfigException::class.java) {
                runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(whenUnused = "report"))
            }
            assertTrue(ex.message!!.contains("report"), ex.message!!)
            assertTrue(ex.message!!.contains("fail"), ex.message!!)
        }
    }

    @Nested
    @DisplayName("范围：缺省全部光口（§14.2 条数 284），可选按角色收窄")
    inner class Scope {

        @Test
        @DisplayName("★ 缺省范围 = 全部 PORT-* 口（含网管口），每个口都有结论")
        fun `default scope is all optical ports`() {
            val results = runPortUsage(UsageFx.snapshot(UsageFx.allPorts()), CfgUsage.check11())
            assertEquals(284, results.size, "§1.3 的 284 个 PORT-* 口（§14.2 表：检查项 11 条数 284）")
            assertTrue(results.any { it.subject == "PORT-1-71-NM" }, "网管口也在候选集里（本项不排除它）")
            assertTrue(results.all { it.status == CheckStatus.OBSERVED }, "links 为空 → 全部观测为 UNUSED")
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
            assertEquals(CheckStatus.OBSERVED, results.getValue("PORT-1-1-1").status)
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
