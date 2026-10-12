/*
 * OECM — plugin-checkitem (test)
 * 检查项 11（TKP1OMC 光口使用）的判定断言
 *
 * ⚠️ 本组要钉四件容易被"看起来合理"的写法搞砸的事：
 *  ① **数据源是 topologies 而不是 links**：后者判"在不在交叉里"，会让极性选择的爆炸半径
 *     失真 126 倍（现场 links=0 而 topologies=126）。旧 kind 必须被**明确拒绝**；
 *  ② **两个独立事实都进观测**：布纤登记（topologies）× 交叉（links）——
 *     "**已布纤但无交叉**"（现场形态）与"未布纤"在处置上完全不同，必须分得开；
 *  ③ ★★ **范围（用户裁决）**：只检查**已在用的口**（在 topologies **或** links 中）；
 *     "真·空口"逐条落 `SKIPPED_UNUSED`（**范围跳过**，可见、不消失），三个口径取值（skip 缺省 / observe / fail）
 *     都由 `rule.when_unused` 控制；`observe`/`fail` 是**旧缺省**，显式写了就与过去完全一致；
 *  ④ **空 topologies 表**在任何口径下都要给出**明确结论**，而不是崩或消失；
 *  ⑤ ★ **UNPATCHED_BUT_CROSSED 必须在范围内**：它是"没登记却有交叉"的**矛盾形态**，
 *     一刀切成"没登记就跳过"会把最像真故障的信号一起跳掉。
 */
package com.oecm.checkitem

import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.model.LinkState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class PortUsageCheckTest {

    private fun bySubject(results: List<com.oecm.southbound.model.CheckResult>) =
        results.associateBy { it.subject }

    private fun smallSnapshot(links: List<com.oecm.southbound.model.CrossLink>) =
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
        @DisplayName("★★ 未布纤、无交叉 → 真·空口：**缺省不检查**（SKIPPED_UNUSED，逐条可见）")
        fun `unpatched is skipped by default`() {
            val snapshot = UsageFx.snapshot(listOf(UsageFx.port("PORT-1-1-1")))
            val r = bySubject(runPortUsage(snapshot, CfgUsage.check11())).getValue("PORT-1-1-1")

            assertEquals(
                CheckStatus.SKIPPED_UNUSED, r.status,
                "★ 空口必须落**范围跳过**（SKIPPED_UNUSED），不是 SKIPPED_ROLE（那会把两种跳过的筛选混在一起）：${r.detail}",
            )
            assertFalse(
                r.status == CheckStatus.SKIPPED_ROLE,
                "★ 反向确认：空口**不得**再落 SKIPPED_ROLE——状态名已经说清了原因（这正是本笔的意义）",
            )
            assertTrue(r.detail!!.contains("真·空口") || r.detail!!.contains("未使用"), r.detail!!)
            assertTrue(r.detail!!.contains("范围跳过") || r.detail!!.contains("范围不覆盖"), "要说清这是**范围**跳过：${r.detail}")
            assertTrue(r.detail!!.contains("规划问题"), "不要读成「不适用」（R15：未使用也不天然意味着不适用）：${r.detail}")
            assertTrue(r.detail!!.contains("不是通过"), "跳过是结论，不是通过（§15 红线 3）：${r.detail}")
            // ⚠️ 空口**不给** actual：它没有被观测成一个形态（观测只在范围内的口上做）
            assertEquals(null, r.actual, "跳过的口不该冒充一个观测形态：${r.actual}")
        }

        @Test
        @DisplayName("★ 旧口径 `when_unused=observe`：空口也报观测值（显式写了键 ⇒ 行为与过去一致）")
        fun `unpatched under observe`() {
            val snapshot = UsageFx.snapshot(listOf(UsageFx.port("PORT-1-1-1")))
            val r = bySubject(runPortUsage(snapshot, CfgUsage.check11(whenUnused = "observe"))).getValue("PORT-1-1-1")
            assertEquals(CheckStatus.OBSERVED, r.status)
            assertEquals("UNPATCHED", r.actual, r.detail!!)
            assertTrue(r.detail!!.contains("when_unused=observe"), r.detail!!)
        }

        @Test
        @DisplayName("★★★ 三条一组：空口=SKIPPED_UNUSED、角色跳过=SKIPPED_ROLE、矛盾态=在范围内")
        fun `the three cases side by side`() {
            // 一份快照同时含三种对象：
            //   · PORT-1-1-1：只在 topologies 里（在用 ⇒ 观测）
            //   · PORT-1-1-2：只在 links 里（**矛盾态**：无登记、却有交叉 ⇒ 在用 ⇒ 观测）
            //   · PORT-1-1-3：两者都没有（**真·空口** ⇒ 范围跳过）
            //   另有角色收窄把 PORT-1-11-ST1 挡在外面（**角色跳过** ⇒ 仍是 SKIPPED_ROLE）
            val snapshot = UsageFx.snapshot(
                listOf(
                    UsageFx.port("PORT-1-1-1"), UsageFx.port("PORT-1-1-2"), UsageFx.port("PORT-1-1-3"),
                ),
                links = listOf(Fx.oneWay("PORT-1-1-2", "PORT-1-1-1")),
                fiber = listOf("PORT-1-1-1"),
            )
            val byRole = UsageFx.snapshot(
                listOf(UsageFx.port("PORT-1-1-1"), UsageFx.port("PORT-1-11-ST1")),
                fiber = listOf("PORT-1-1-1"),
            )
            val results = bySubject(runPortUsage(snapshot, CfgUsage.check11()))
            val roleResults = bySubject(
                runPortUsage(
                    byRole,
                    CfgUsage.check11(scopeRoles = listOf("BUSINESS"), roleRules = OutPowerFx.BUSINESS_ROLE_TABLE),
                ),
            )

            // ① 空口 ⇒ 新状态（**不是** SKIPPED_ROLE）
            assertEquals(
                CheckStatus.SKIPPED_UNUSED, results.getValue("PORT-1-1-3").status,
                "① 空口 = 范围跳过：${results.getValue("PORT-1-1-3").detail}",
            )
            // ② 角色跳过 ⇒ **仍是** SKIPPED_ROLE（反向对照：证明这一笔没改坏角色那条路）
            assertEquals(
                CheckStatus.SKIPPED_ROLE, roleResults.getValue("PORT-1-11-ST1").status,
                "② 角色不在范围内 = SKIPPED_ROLE（本笔不该动它）：${roleResults.getValue("PORT-1-11-ST1").detail}",
            )
            assertTrue(
                roleResults.getValue("PORT-1-11-ST1").detail!!.contains("where.port_role"),
                "角色跳过的理由要仍指向角色/where：${roleResults.getValue("PORT-1-11-ST1").detail}",
            )
            // ③ 矛盾态 ⇒ 仍在范围内（观测），不是任何跳过
            assertEquals(
                CheckStatus.OBSERVED, results.getValue("PORT-1-1-2").status,
                "③ 矛盾态（无登记、却有交叉）在范围内：${results.getValue("PORT-1-1-2").detail}",
            )
            assertEquals("UNPATCHED_BUT_CROSSED", results.getValue("PORT-1-1-2").actual)
            // 三者两两不同：这正是"改的是那一件事"的最小证据
            assertEquals(
                3,
                setOf(
                    results.getValue("PORT-1-1-3").status,
                    roleResults.getValue("PORT-1-11-ST1").status,
                    results.getValue("PORT-1-1-2").status,
                ).size,
                "空口 / 角色跳过 / 矛盾态必须是三种不同的状态",
            )
        }

        @Test
        @DisplayName("★★ `inUse` 真值表：有登记 **或** 有交叉 ⇒ 在范围内；两者都没有 ⇒ 不在")
        fun `in use truth table`() {
            assertTrue(PortUsageJudge.inUse(patched = true, crossed = false), "只有布纤登记也是在用")
            assertTrue(PortUsageJudge.inUse(patched = false, crossed = true), "★ 只有交叉也是在用（交叉就是使用）")
            assertTrue(PortUsageJudge.inUse(patched = true, crossed = true))
            assertFalse(PortUsageJudge.inUse(patched = false, crossed = false), "两者都没有 = 真·空口")
        }

        @Test
        @DisplayName("★★★ 未布纤却有交叉 → UNPATCHED_BUT_CROSSED：**在范围内**（只记录，不判）——绝不许被跳过")
        fun `unpatched but crossed stays in scope`() {
            val snapshot = UsageFx.snapshot(
                // ⚠️ 第三个口是**对照**：它既无登记也无交叉 ⇒ 才是该被跳过的那个
                listOf(UsageFx.port("PORT-1-1-1"), UsageFx.port("PORT-1-1-2"), UsageFx.port("PORT-1-1-3")),
                links = listOf(Fx.oneWay("PORT-1-1-1", "PORT-1-1-2")),
            )
            val results = bySubject(runPortUsage(snapshot, CfgUsage.check11()))
            val r = results.getValue("PORT-1-1-1")

            // ★ 这是本笔的关键：它**有交叉 ⇒ 在用**，故不能被"没登记就跳过"误伤
            assertFalse(
                r.status == CheckStatus.SKIPPED_ROLE || r.status == CheckStatus.SKIPPED_IDLE_CROSS ||
                    r.status == CheckStatus.SKIPPED_UNUSED,
                "有交叉就是在用：它必须留在范围内（这是最像真故障的那条信号）：${r.detail}",
            )
            assertEquals(CheckStatus.OBSERVED, r.status, "只如实记录，不判故障：${r.detail}")
            assertEquals("UNPATCHED_BUT_CROSSED", r.actual)
            assertTrue(r.detail!!.contains("没有文档结论"), "要说清为什么只记录：${r.detail}")
            assertTrue(r.detail!!.contains("矛盾形态"), "要把它**当成异常形态**呈现给运维：${r.detail}")
            assertTrue(
                r.detail!!.contains("不会被范围收窄跳过"),
                "要写明它为什么没被跳过（交叉 ⇒ 在用）：${r.detail}",
            )

            // ★ 交叉的**两端**都算在用（光从一端切到另一端，两头都参与了）：
            //    尽管端口名不在 detail 的 src 位置上，它同样在 links 里
            assertEquals(
                CheckStatus.OBSERVED, results.getValue("PORT-1-1-2").status,
                "交叉的另一端也是在用的口（dst 端）：${results.getValue("PORT-1-1-2").detail}",
            )
            // 对照：同一个快照里那个**真正**没在用的口（无登记、无交叉）应当被跳过
            val empty = results.getValue("PORT-1-1-3")
            assertEquals(
                CheckStatus.SKIPPED_UNUSED, empty.status,
                "对照口（无登记、无交叉）才是被跳过的那个（范围跳过）：${empty.detail}",
            )
        }

        @Test
        @DisplayName("★ 交叉让口**进入范围**，但「已布纤」这个事实仍按 topologies 记（两件事分开）")
        fun `links widen scope but do not decide patched`() {
            val snapshot = UsageFx.snapshot(
                listOf(UsageFx.port("PORT-1-1-1")),
                links = listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-1")),
            )
            val r = bySubject(runPortUsage(snapshot, CfgUsage.check11())).getValue("PORT-1-1-1")
            assertEquals(
                "UNPATCHED_BUT_CROSSED", r.actual,
                "以 links 判「已布纤」会让爆炸半径失真 126 倍；这里必须仍按**未布纤**记：${r.detail}",
            )
            assertFalse(r.status == CheckStatus.SKIPPED_ROLE, "但它仍**在范围内**（有交叉 ⇒ 在用）")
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
        @DisplayName("★★ 缺省（不写 when_unused）→ **只检查已在用的口**：在用=OBSERVED，空口=SKIPPED_UNUSED")
        fun `default checks in-use only`() {
            val snapshot = UsageFx.snapshot(
                listOf(UsageFx.port("PORT-1-1-1"), UsageFx.port("PORT-1-1-2"), UsageFx.port("PORT-1-1-3")),
                fiber = listOf("PORT-1-1-1"),
            )
            val results = bySubject(runPortUsage(snapshot, CfgUsage.check11()))

            // 已布纤的口：在范围内 ⇒ 仍是观测（本项**不判**"这个口没问题"）
            val used = results.getValue("PORT-1-1-1")
            assertEquals(CheckStatus.OBSERVED, used.status, "已布纤也只是观测事实：${used.detail}")
            assertEquals("PATCHED_NOT_CROSSED", used.actual)
            // 空口：不在范围内 ⇒ 跳过（**不是 FAIL**，也不是"没问题"）
            val unused = results.getValue("PORT-1-1-3")
            assertEquals(CheckStatus.SKIPPED_UNUSED, unused.status, "缺省是「不检查未使用的口」：${unused.detail}")

            // ★ 观测值不得复用相邻状态（模型侧只保证枚举不同，这里保证本项**真的**没用错）
            assertFalse(
                used.status == CheckStatus.PASS || used.status == CheckStatus.FAIL ||
                    used.status == CheckStatus.SKIPPED_ROLE || used.status == CheckStatus.SKIPPED_IDLE_CROSS,
                "观测值不得复用相邻状态：${used.status}",
            )
            assertFalse(used.status.isVerdict, "观测值不是判据结论")
            assertTrue(used.detail!!.contains("观测值"), "detail 要写明这是观测值：${used.detail}")
            assertTrue(used.detail!!.contains("不是结论"), used.detail!!)
        }

        @Test
        @DisplayName("★ 显式 `when_unused=observe`（旧缺省）⇒ 空口也 OBSERVED：既有配置文件行为不变")
        fun `observe restores the old default`() {
            val snapshot = UsageFx.snapshot(
                listOf(UsageFx.port("PORT-1-1-1"), UsageFx.port("PORT-1-1-2"), UsageFx.port("PORT-1-1-3")),
                fiber = listOf("PORT-1-1-1"),
            )
            val results = bySubject(runPortUsage(snapshot, CfgUsage.check11(whenUnused = "observe")))
            assertEquals(CheckStatus.OBSERVED, results.getValue("PORT-1-1-1").status)
            assertEquals(CheckStatus.OBSERVED, results.getValue("PORT-1-1-3").status)
            assertEquals("UNPATCHED", results.getValue("PORT-1-1-3").actual)
            assertTrue(results.size == 3, "observe 口径下每个口都有结论（含空口）")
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
        @DisplayName("★★ 同一份快照：不写键 → 跳过空口，写 fail → FAIL（缺省路径不经过严格模式）")
        fun `default path does not go through strict mode`() {
            val snapshot = UsageFx.snapshot(
                listOf(UsageFx.port("PORT-1-1-1"), UsageFx.port("PORT-1-1-2"), UsageFx.port("PORT-1-1-3")),
                fiber = listOf("PORT-1-1-1"),
            )
            val byDefault = bySubject(runPortUsage(snapshot, CfgUsage.check11())).getValue("PORT-1-1-3")
            val strict = bySubject(runPortUsage(snapshot, CfgUsage.check11(whenUnused = "fail"))).getValue("PORT-1-1-3")

            assertEquals(CheckStatus.SKIPPED_UNUSED, byDefault.status, "缺省 = 未使用不检查")
            assertEquals(CheckStatus.FAIL, strict.status, "严格模式 = 未使用 ⇒ FAIL（显式选择才有）")
            assertFalse(
                byDefault.status == strict.status,
                "若两者相同，说明缺省路径偷偷走到了严格模式（正是裁决要避免的误报）",
            )
            assertFalse(byDefault.status.isVerdict, "缺省口径下空口不是判据结论")
        }

        @Test
        @DisplayName("★★ 空 topologies 表（= 设备没有布纤登记）→ 缺省下**全部空口被跳过**，不崩、不消失")
        fun `empty topologies under default`() {
            val results = runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11())
            assertEquals(3, results.size, "空表也要每个口一条结论（跳过也是结论），不能崩、不能少")
            assertTrue(results.all { it.status == CheckStatus.SKIPPED_UNUSED }, "$results")
            val detail = results.first().detail!!
            assertTrue(
                detail.contains("布纤登记=不在") && detail.contains("topologies 0 条"),
                "detail 要交代布纤登记为空（含条数）：$detail",
            )
        }

        @Test
        @DisplayName("★ 空 topologies 表 + 旧口径 observe → 全部 OBSERVED(UNPATCHED)（旧行为可复现）")
        fun `empty topologies under observe`() {
            val results = runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(whenUnused = "observe"))
            assertEquals(3, results.size)
            assertTrue(results.all { it.status == CheckStatus.OBSERVED }, "$results")
            assertTrue(results.all { it.actual == "UNPATCHED" }, "$results")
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
        @DisplayName("★ `skip` 现在是**缺省**：显式写与不写等价（用户裁决「只检查已在用的口」）")
        fun `skip is the default`() {
            val snapshot = smallSnapshot(emptyList())
            val explicit = runPortUsage(snapshot, CfgUsage.check11(whenUnused = "skip"))
            val implicit = runPortUsage(snapshot, CfgUsage.check11())
            assertEquals(implicit.map { it.status }, explicit.map { it.status }, "显式 skip 与缺省必须同口径")
            assertTrue(explicit.all { it.status == CheckStatus.SKIPPED_UNUSED }, "$explicit")
            assertTrue(explicit.first().detail!!.contains("R15"), "要指出口径是哪次裁决的结果：${explicit.first().detail}")
        }

        @Test
        @DisplayName("when_unused 取值非法 → 拒绝，并列出全部合法取值（三个）")
        fun `illegal policy is refused`() {
            val ex = assertThrows(CheckConfigException::class.java) {
                runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(whenUnused = "report"))
            }
            assertTrue(ex.message!!.contains("report"), ex.message!!)
            listOf("skip", "observe", "fail").forEach {
                assertTrue(ex.message!!.contains(it), "合法取值要列全（缺 $it）：${ex.message}")
            }
        }
    }

    @Nested
    @DisplayName("范围：缺省全部光口（§14.2 条数 284），可选按角色收窄")
    inner class Scope {

        @Test
        @DisplayName("★★ 候选集不变（284 个 PORT-* 口，含网管口），但**只有已在用的口被检查**")
        fun `candidate set unchanged but only in-use ports are checked`() {
            val results = runPortUsage(UsageFx.snapshot(UsageFx.allPorts()), CfgUsage.check11())
            assertEquals(284, results.size, "§1.3 的 284 个 PORT-* 口（§14.2 表：检查项 11 条数 284）")
            assertTrue(results.any { it.subject == "PORT-1-71-NM" }, "网管口也在候选集里（本项不排除它）")
            // 这份快照既无布纤登记、也无交叉 ⇒ 全是真·空口 ⇒ 全部**跳过**（不是 OBSERVED）
            assertTrue(
                results.all { it.status == CheckStatus.SKIPPED_UNUSED },
                "既无登记又无交叉 ⇒ 不在范围内：$results",
            )
            assertEquals(
                0, results.count { it.status == CheckStatus.OBSERVED },
                "空快照下不该有任何观测值（观测只在范围内的口上做）",
            )
        }

        @Test
        @DisplayName("★★ 范围收窄的算术：有登记的口 与 有交叉的口 各自都在范围内，其余跳过")
        fun `scope narrowing arithmetic`() {
            val snapshot = UsageFx.snapshot(
                UsageFx.allPorts(),
                links = listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2")),
                fiber = listOf("PORT-1-1-3"),
            )
            val results = bySubject(runPortUsage(snapshot, CfgUsage.check11()))
            // 有登记（1 个）∪ 有交叉（2 个）= 3 个在范围内
            assertEquals(CheckStatus.OBSERVED, results.getValue("PORT-1-1-1").status, "有交叉 ⇒ 在用")
            assertEquals(CheckStatus.OBSERVED, results.getValue("PORT-1-1-2").status, "有交叉 ⇒ 在用")
            assertEquals(CheckStatus.OBSERVED, results.getValue("PORT-1-1-3").status, "有登记 ⇒ 在用")
            assertEquals(
                3, results.values.count { it.status == CheckStatus.OBSERVED },
                "范围内的口恰好 3 个（登记 ∪ 交叉）：${results.values.filter { it.status == CheckStatus.OBSERVED }.map { it.subject }}",
            )
            assertEquals(
                281, results.values.count { it.status == CheckStatus.SKIPPED_UNUSED },
                "其余 281 个是真·空口 ⇒ 跳过（可见，不消失）",
            )
            // ★ 交叉出来的那两个口在形态上是"有交叉但无登记"⇒ 矛盾形态，必须仍然是 OBSERVED
            assertEquals("UNPATCHED_BUT_CROSSED", results.getValue("PORT-1-1-1").actual)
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
