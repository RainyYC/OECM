/*
 * NMLite — plugin-checkitem (test)
 * 检查项 11（TKP1OMC 光口使用）的判定断言
 *
 * ⚠️ 本组要钉四件容易被"看起来合理"的写法搞砸的事：
 *  ① **数据源是 topologies 而不是 links**：后者判"在不在交叉里"，会让极性选择的爆炸半径
 *     失真 126 倍（现场 links=0 而 topologies=126）。旧 kind 必须被**明确拒绝**；
 *  ② **两个独立事实都进观测**：布纤登记（topologies）× 交叉（links）——
 *     "**已布纤但无交叉**"（现场形态）与"未布纤"在处置上完全不同，必须分得开；
 *  ③ **口径**：缺省仅报告观测值（`CheckStatus.OBSERVED`），严格模式
 *     （`rule.when_unused: fail`）必须由配置显式选择、缺省路径不经过它；
 *  ④ **空 topologies 表**在两种口径下都要给出**明确结论**，而不是崩或消失。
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
    @DisplayName("判定：在布纤登记（topologies）中即为「已使用 / 已布纤」")
    inner class Judging {

        @Test
        @DisplayName("★ 在布纤登记中 → OBSERVED + PATCHED_NOT_CROSSED（现场 126 口的形态）")
        fun `patched but not crossed`() {
            val snapshot = UsageFx.snapshot(listOf(UsageFx.port("PORT-1-1-1")), fiber = listOf("PORT-1-1-1"))
            val r = bySubject(runPortUsage(snapshot, CfgUsage.check11())).getValue("PORT-1-1-1")

            assertEquals(CheckStatus.OBSERVED, r.status)
            assertEquals("PATCHED_NOT_CROSSED", r.actual, "已布纤、无交叉 —— 这正是现场形态：${r.detail}")
            assertTrue(r.detail!!.contains("未开通业务"), "要写清它的运维含义：${r.detail}")
        }

        @Test
        @DisplayName("★ 已布纤且已有交叉 → PATCHED_AND_CROSSED（两个事实都报）")
        fun `patched and crossed`() {
            val snapshot = UsageFx.snapshot(
                listOf(UsageFx.port("PORT-1-1-1"), UsageFx.port("PORT-1-1-2")),
                links = listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2")),
                fiber = listOf("PORT-1-1-1", "PORT-1-1-2"),
            )
            val r = bySubject(runPortUsage(snapshot, CfgUsage.check11())).getValue("PORT-1-1-1")
            assertEquals("PATCHED_AND_CROSSED", r.actual, r.detail!!)
            assertTrue(r.detail!!.contains("正常在用"), r.detail!!)
        }

        @Test
        @DisplayName("★ 未布纤、无交叉 → UNPATCHED")
        fun `unpatched`() {
            val snapshot = UsageFx.snapshot(listOf(UsageFx.port("PORT-1-1-1")))
            val r = bySubject(runPortUsage(snapshot, CfgUsage.check11())).getValue("PORT-1-1-1")
            assertEquals("UNPATCHED", r.actual, r.detail!!)
        }

        @Test
        @DisplayName("★ 未布纤却有交叉 → UNPATCHED_BUT_CROSSED：只记录，**不判**（无文档依据）")
        fun `unpatched but crossed`() {
            val snapshot = UsageFx.snapshot(
                listOf(UsageFx.port("PORT-1-1-1"), UsageFx.port("PORT-1-1-2")),
                links = listOf(Fx.oneWay("PORT-1-1-1", "PORT-1-1-2")),
            )
            val r = bySubject(runPortUsage(snapshot, CfgUsage.check11())).getValue("PORT-1-1-1")
            assertEquals(CheckStatus.OBSERVED, r.status, "只如实记录，不判故障：${r.detail}")
            assertEquals("UNPATCHED_BUT_CROSSED", r.actual)
            assertTrue(r.detail!!.contains("没有文档结论"), "要说清为什么只记录：${r.detail}")
        }

        @Test
        @DisplayName("★ 双向/存在性不再是判据依据：links 里的口若未布纤，仍只是观测（不影响布纤判定）")
        fun `links no longer decide usage`() {
            val snapshot = UsageFx.snapshot(
                listOf(UsageFx.port("PORT-1-1-1")),
                links = listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-1")),
            )
            val r = bySubject(runPortUsage(snapshot, CfgUsage.check11())).getValue("PORT-1-1-1")
            assertEquals(
                "UNPATCHED_BUT_CROSSED", r.actual,
                "以 links 判「使用」会让极性爆炸半径失真 126 倍；这里必须仍按**未布纤**记：${r.detail}",
            )
        }

        @Test
        @DisplayName("★ 悬空登记（topologies 有、components 没有）→ PATCHED_NOT_IN_COMPONENTS")
        fun `patched but component missing`() {
            val snapshot = UsageFx.snapshot(
                listOf(UsageFx.port("PORT-1-1-1")),
                fiber = listOf("PORT-1-1-1", "PORT-9-9-9"),
            )
            val results = bySubject(runPortUsage(snapshot, CfgUsage.check11()))
            val r = results.getValue("PORT-9-9-9")
            assertEquals("PATCHED_NOT_IN_COMPONENTS", r.actual, r.detail!!)
            assertEquals(CheckStatus.OBSERVED, r.status, "只如实记录（t29 模型层明确：悬空登记不判异常）")
            assertTrue(r.detail!!.contains("悬空登记") || r.detail!!.contains("设备保留了已下电板"), r.detail!!)
        }
    }

    @Nested
    @DisplayName("口径：缺省仅报告观测值；严格模式必须显式选择")
    inner class Policy {

        @Test
        @DisplayName("★★ 缺省（不写 when_unused）→ 已布纤/未布纤都是 OBSERVED，且不是 PASS/FAIL/SKIPPED")
        fun `default is observation only`() {
            val snapshot = UsageFx.snapshot(
                listOf(UsageFx.port("PORT-1-1-1"), UsageFx.port("PORT-1-1-2"), UsageFx.port("PORT-1-1-3")),
                fiber = listOf("PORT-1-1-1"),
            )
            val results = bySubject(runPortUsage(snapshot, CfgUsage.check11()))

            // 已布纤的口：仍是观测（本项在观测口径下**不判**"这个口没问题"）
            val used = results.getValue("PORT-1-1-1")
            assertEquals(CheckStatus.OBSERVED, used.status, "已布纤也只是观测事实：${used.detail}")
            assertEquals("PATCHED_NOT_CROSSED", used.actual)
            // 未布纤的口：同样是观测，**不是 FAIL**
            val unused = results.getValue("PORT-1-1-3")
            assertEquals(CheckStatus.OBSERVED, unused.status, "未布纤不天然意味着 FAIL：${unused.detail}")
            assertEquals("UNPATCHED", unused.actual)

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
            val snapshot = UsageFx.snapshot(
                listOf(UsageFx.port("PORT-1-1-1"), UsageFx.port("PORT-1-1-2")),
                fiber = listOf("PORT-1-1-1"),
            )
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
        @DisplayName("★ 严格模式（when_unused=fail）是显式选择：已布纤 → PASS，未布纤 → FAIL")
        fun `strict mode is explicit`() {
            val snapshot = UsageFx.snapshot(
                listOf(UsageFx.port("PORT-1-1-1"), UsageFx.port("PORT-1-1-2"), UsageFx.port("PORT-1-1-3")),
                fiber = listOf("PORT-1-1-1"),
            )
            val results = bySubject(runPortUsage(snapshot, CfgUsage.check11(whenUnused = "fail")))

            assertEquals(CheckStatus.PASS, results.getValue("PORT-1-1-1").status, "严格模式下「都应已布纤」⇒ 在登记中即满足判据")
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
            val snapshot = UsageFx.snapshot(
                listOf(UsageFx.port("PORT-1-1-1"), UsageFx.port("PORT-1-1-2"), UsageFx.port("PORT-1-1-3")),
                fiber = listOf("PORT-1-1-1"),
            )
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
        @DisplayName("★ 空 topologies 表（= 设备没有布纤登记）→ 缺省下全部 OBSERVED(UNPATCHED)，不崩、不消失")
        fun `empty topologies under observation`() {
            val results = runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11())
            assertEquals(3, results.size, "空表也要每个口一条观测结论，不能崩、不能少")
            assertTrue(results.all { it.status == CheckStatus.OBSERVED }, "$results")
            assertTrue(results.all { it.actual == "UNPATCHED" }, "$results")
            val detail = results.first().detail!!
            assertTrue(
            detail.contains("布纤登记=不在") && detail.contains("topologies 0 条"),
            "detail 要交代布纤登记为空（含条数）：$detail",
        )
        }

        @Test
        @DisplayName("★ 空 topologies 表 + 严格模式 → 全部 FAIL（结论明确，且是配置选择的后果）")
        fun `empty topologies under strict mode`() {
            val results = runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(whenUnused = "fail"))
            assertEquals(3, results.size)
            assertTrue(results.all { it.status == CheckStatus.FAIL }, "$results")
        }

        @Test
        @DisplayName("★ 旧 kind（present_in_any_link）被明确拒绝：它判的是 links，不是布纤登记")
        fun `legacy kind is refused`() {
            val ex = assertThrows(CheckConfigException::class.java) {
                runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(kind = "present_in_any_link"))
            }
            assertTrue(ex.message!!.contains("present_in_topologies"), "要给出替代 kind：${ex.message}")
            assertTrue(ex.message!!.contains("失真"), "要说清以 links 判的后果（爆炸半径失真）：${ex.message}")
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
