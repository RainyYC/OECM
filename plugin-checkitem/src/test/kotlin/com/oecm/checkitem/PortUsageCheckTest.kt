/*
 * OECM — plugin-checkitem (test)
 * 检查项 11（TKP1OMC 光口使用）的判定断言
 *
 * ⚠️ 本组要钉五件容易被"看起来合理"的写法搞砸的事：
 *  ① **数据源是 topologies 而不是 links**：后者判"在不在交叉里"，会让极性选择的爆炸半径
 *     失真 126 倍（现场 links=0 而 topologies=126）。旧 kind 必须被**明确拒绝**；
 *  ② ★★★ **单源（用户裁决）**：本项**只读** `topologies` 这一个数据源 —— `links` 与
 *     `components` 连"观测维度"都不是。这条不靠注释钉、靠**行为**钉：两份**只差 crossLinks**
 *     的快照必须产出**逐字相等**的 `List<CheckResult>`（连 detail 一起比）；
 *  ③ ★★ **范围（用户裁决，本笔收窄）**：只检查**已在用**的口，而"已在用"现在**只有一个含义**
 *     —— 在 topologies（布纤登记）中。旧 R15 口径里的"**或** 有交叉"已按本笔裁决删除：
 *     "真·空口"逐条落 `SKIPPED_UNUSED`（**范围跳过**，可见、不消失），三个口径取值
 *     （skip 缺省 / observe / fail）都由 `rule.when_unused` 控制；`observe`/`fail` 是**旧缺省**，
 *     显式写了就与过去完全一致；
 *  ④ **空 topologies 表**在任何口径下都要给出**明确结论**，而不是崩或消失；
 *  ⑤ ★★★ **旧形态 `UNPATCHED_BUT_CROSSED` 被删除是本笔的【目的】，不是漏掉的**：
 *     "没登记却有交叉"曾是 R15 特意留在范围内、理由是"最像真故障"的那条信号；用户裁决
 *     「只按对应巡检项的数据来源采集数据后直接工作」⇒ links 不参与判定，它现在就是"未使用"、
 *     缺省落 `SKIPPED_UNUSED`。**这是刻意的口径变更，不许"修"回去**（见
 *     `crossed without registration is skipped now`）。
 */
package com.oecm.checkitem

import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.model.LinkState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class PortUsageCheckTest {
    private fun bySubject(results: List<com.oecm.southbound.model.CheckResult>) = results.associateBy { it.subject }

    /** 结论的"形状"：`(subject, status, actual, expected)` —— detail 之外的那部分。 */
    private fun shape(results: List<com.oecm.southbound.model.CheckResult>) =
        results.map { listOf(it.subject, it.status.name, it.actual, it.expected) }

    private fun smallSnapshot(links: List<com.oecm.southbound.model.CrossLink>) =
        UsageFx.snapshot(
            listOf(UsageFx.port("PORT-1-1-1"), UsageFx.port("PORT-1-1-2"), UsageFx.port("PORT-1-1-3")),
            links,
        )

    @Nested
    @DisplayName("判定：在布纤登记（topologies）中即为「已使用 / 已布纤」")
    inner class Judging {
        @Test
        @DisplayName("★ 在布纤登记中 → OBSERVED + IN_REGISTRY（现场 126 口的形态）")
        fun `in registry is observed`() {
            val snapshot = UsageFx.snapshot(listOf(UsageFx.port("PORT-1-1-1")), fiber = listOf("PORT-1-1-1"))
            val r = bySubject(runPortUsage(snapshot, CfgUsage.check11())).getValue("PORT-1-1-1")

            assertEquals(CheckStatus.OBSERVED, r.status, "在册也只是观测事实（本项不判 PASS/FAIL）：${r.detail}")
            assertEquals("IN_REGISTRY", r.actual, "有布纤登记 = 已在用 —— 这是本项**唯一**的事实：${r.detail}")
            assertEquals(
                "在布纤登记（topologies）中",
                r.expected,
                "expected 要写清判据来源就是 topologies：${r.expected}",
            )
            assertTrue(r.detail!!.contains("已在用"), "要写清它的运维含义：${r.detail}")
            assertTrue(r.detail!!.contains("布纤登记 1 条"), "detail 要交代登记条数（本项唯一的账）：${r.detail}")
        }

        @Test
        @DisplayName("★★★ 单源铁证：两份快照只差 `crossLinks` ⇒ 整份 List<CheckResult> 必须逐字相等")
        fun `crossLinks cannot change any verdict`() {
            // 夹具刻意同时压住"另外两个集合"：
            //   · links：只有 linked 那份有（其中一端正是 PORT-1-1-1）；
            //   · components：PORT-1-1-1 **一直**没有组件（它只在布纤登记里）。
            val components = listOf(UsageFx.port("PORT-1-1-2"), UsageFx.port("PORT-1-1-3"))
            val fiber = listOf("PORT-1-1-1", "PORT-1-1-2")
            val quiet = UsageFx.snapshot(components, fiber = fiber)
            val linked =
                UsageFx.snapshot(
                    components,
                    links =
                        listOf(
                            Fx.twoWay("PORT-1-1-1", "PORT-1-1-3", LinkState.LINK_UP, LinkState.LINK_DOWN),
                            Fx.oneWay("PORT-1-1-3", "PORT-1-1-2"),
                        ),
                    fiber = fiber,
                )

            // 夹具自证：两份快照**只差**在交叉上（否则这条用例什么也没证）
            assertTrue(quiet.crossLinks.isEmpty(), "对照组必须没有交叉")
            assertEquals(2, linked.crossLinks.size, "实验组必须有交叉：${linked.crossLinks}")
            assertEquals(quiet.components, linked.components, "两份快照的组件必须相同")
            assertEquals(quiet.topologies, linked.topologies, "两份快照的布纤登记必须相同")
            assertTrue(linked.topology("PORT-1-1-1") != null, "PORT-1-1-1 在登记里")
            assertNull(linked.component("PORT-1-1-1"), "PORT-1-1-1 一直不在 components 里（登记里有、组件树里没有）")

            // ★ 整份结果逐字相等（**连 detail 一起比**）：detail 里若还印 links/components 的条数，
            //   这一条立刻变红 —— 这是"本项只读一个数据源"的行为化断言，不是注释。
            listOf(null, "skip", "observe", "fail").forEach { policy ->
                val cfg = CfgUsage.check11(whenUnused = policy)
                assertEquals(
                    runPortUsage(quiet, cfg),
                    runPortUsage(linked, cfg),
                    "when_unused=${policy ?: "(不写该键)"}：交叉不许改变任何一条结论（含 detail）",
                )
            }
            // 四元组形态单独再比一遍（读起来直白：subject/status/actual/expected 全同）
            assertEquals(
                shape(runPortUsage(quiet, CfgUsage.check11())),
                shape(runPortUsage(linked, CfgUsage.check11())),
                "单源：结论的形状与 crossLinks 无关",
            )
            // 交叉里的那个在册口：仍然只是"在用"（旧口径这里是 PATCHED_AND_CROSSED —— 复合形态已删）
            val linkedResults = bySubject(runPortUsage(linked, CfgUsage.check11()))
            assertEquals(
                CheckStatus.OBSERVED,
                linkedResults.getValue("PORT-1-1-1").status,
                "有交叉不妨碍它只是在用：${linkedResults.getValue("PORT-1-1-1").detail}",
            )
            assertEquals(
                "IN_REGISTRY",
                linkedResults.getValue("PORT-1-1-1").actual,
                "形态名里不许再出现 CROSSED（本项看不见 links）：${linkedResults.getValue("PORT-1-1-1").actual}",
            )
        }

        @Test
        @DisplayName("★★ 不在布纤登记中 → 真·空口：**缺省不检查**（SKIPPED_UNUSED，逐条可见）")
        fun `unregistered is skipped by default`() {
            val snapshot = UsageFx.snapshot(listOf(UsageFx.port("PORT-1-1-1")))
            val r = bySubject(runPortUsage(snapshot, CfgUsage.check11())).getValue("PORT-1-1-1")

            assertEquals(
                CheckStatus.SKIPPED_UNUSED,
                r.status,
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
            assertTrue(
                r.detail!!.contains("不在布纤登记（topologies）中"),
                "要说清它在范围外的**唯一**理由：布纤登记里没有它：${r.detail}",
            )
            // ⚠️ 空口**不给** actual / expected：它没有被观测成一个形态（观测只在范围内的口上做）
            assertNull(r.actual, "跳过的口不该冒充一个观测形态：${r.actual}")
            assertNull(r.expected, "跳过的口连 expected 都不给（它没进入判据）：${r.expected}")
        }

        @Test
        @DisplayName("★ 旧口径 `when_unused=observe`：空口也报观测值（显式写了键 ⇒ 行为与过去一致）")
        fun `unregistered under observe`() {
            val snapshot = UsageFx.snapshot(listOf(UsageFx.port("PORT-1-1-1")))
            val r = bySubject(runPortUsage(snapshot, CfgUsage.check11(whenUnused = "observe"))).getValue("PORT-1-1-1")
            assertEquals(CheckStatus.OBSERVED, r.status)
            assertEquals(
                "NOT_IN_REGISTRY",
                r.actual,
                "旧口径下的观测值也只剩这一个（五值复合形态已整体删除）：${r.detail}",
            )
            assertEquals("在布纤登记（topologies）中", r.expected)
            assertTrue(r.detail!!.contains("when_unused=observe"), r.detail!!)
        }

        @Test
        @DisplayName("★★★ 三条一组：在册=OBSERVED、未使用=SKIPPED_UNUSED、角色外=SKIPPED_ROLE（分界只有一个）")
        fun `the three cases side by side`() {
            // 一份快照同时含三种对象：
            //   · PORT-1-1-1：在 topologies 里（在用 ⇒ 观测）
            //   · PORT-1-1-2：只在 links 里（**没有**登记 ⇒ 未使用 ⇒ 范围跳过；见专门用例）
            //   · PORT-1-1-3：两者都没有（真·空口 ⇒ 范围跳过）
            //   另有角色收窄把 PORT-1-11-ST1 挡在外面（**角色跳过** ⇒ 仍是 SKIPPED_ROLE）
            val snapshot =
                UsageFx.snapshot(
                    listOf(
                        UsageFx.port("PORT-1-1-1"),
                        UsageFx.port("PORT-1-1-2"),
                        UsageFx.port("PORT-1-1-3"),
                    ),
                    links = listOf(Fx.oneWay("PORT-1-1-2", "PORT-1-1-1")),
                    fiber = listOf("PORT-1-1-1"),
                )
            val byRole =
                UsageFx.snapshot(
                    listOf(UsageFx.port("PORT-1-1-1"), UsageFx.port("PORT-1-11-ST1")),
                    fiber = listOf("PORT-1-1-1"),
                )
            val results = bySubject(runPortUsage(snapshot, CfgUsage.check11()))
            val roleResults =
                bySubject(
                    runPortUsage(
                        byRole,
                        CfgUsage.check11(scopeRoles = listOf("BUSINESS"), roleRules = OutPowerFx.BUSINESS_ROLE_TABLE),
                    ),
                )

            // ① 在册口 ⇒ 观测（这才是"在范围内"那一档）
            assertEquals(
                CheckStatus.OBSERVED,
                results.getValue("PORT-1-1-1").status,
                "① 在册 = 在范围内：${results.getValue("PORT-1-1-1").detail}",
            )
            // ② 角色跳过 ⇒ **仍是** SKIPPED_ROLE（反向对照：证明这一笔没改坏角色那条路）
            assertEquals(
                CheckStatus.SKIPPED_ROLE,
                roleResults.getValue("PORT-1-11-ST1").status,
                "② 角色不在范围内 = SKIPPED_ROLE（本笔不该动它）：${roleResults.getValue("PORT-1-11-ST1").detail}",
            )
            assertTrue(
                roleResults.getValue("PORT-1-11-ST1").detail!!.contains("where.port_role"),
                "角色跳过的理由要仍指向角色/where：${roleResults.getValue("PORT-1-11-ST1").detail}",
            )
            // ③ 只在 links 里的口 ⇒ 走的是**未使用**那条路（不是观测：本项看不见 links）
            assertEquals(
                CheckStatus.SKIPPED_UNUSED,
                results.getValue("PORT-1-1-2").status,
                "③ 在 links 里 ≠ 在用：它按「未使用」处置（用户裁决，见专门用例）：${results.getValue("PORT-1-1-2").detail}",
            )
            assertEquals(
                results.getValue("PORT-1-1-3").status,
                results.getValue("PORT-1-1-2").status,
                "有交叉的口与「俩都没有」的口必须同一条路 —— 分界只有「在不在登记里」",
            )
            // 三者两两不同：这正是"范围的分界只有一个、跳过的原因仍分两种"的最小证据
            assertEquals(
                3,
                setOf(
                    results.getValue("PORT-1-1-1").status,
                    roleResults.getValue("PORT-1-11-ST1").status,
                    results.getValue("PORT-1-1-2").status,
                ).size,
                "在册 / 角色跳过 / 未使用必须是三种不同的状态",
            )
        }

        @Test
        @DisplayName("★★ `inUse` 真值表：只有「在布纤登记中」⇒ 在用；**已无 crossed 入参**（反射钉死）")
        fun `in use truth table`() {
            // ① 真值表：唯一入参 inRegistry
            assertTrue(PortUsageJudge.inUse(inRegistry = true), "在布纤登记中 = 已在用 ⇒ 检查")
            assertFalse(PortUsageJudge.inUse(inRegistry = false), "不在登记中 = 真·空口 ⇒ 跳过")

            // ② ★ 旧签名 inUse(patched, crossed) 已删除。上面的调用点能编译，只说明"当前只有一个入参"；
            //    若有人加回 `crossed: Boolean = false`，调用点**照样编译**（缺省值）——所以这一条
            //    必须在**运行期**用反射钉住：inUse 有且只有一个 Boolean 入参。
            //    （这就是"删掉 crossed 输入"的真断言：不靠注释，也不只靠调用点。）
            val inUseMethods = PortUsageJudge::class.java.methods.filter { it.name == "inUse" }
            assertEquals(1, inUseMethods.size, "inUse 不许有重载：${inUseMethods.map { it.toGenericString() }}")
            val only = inUseMethods.single()
            assertEquals(1, only.parameterCount, "inUse 只许有一个入参（inRegistry）：${only.toGenericString()}")
            assertEquals(
                Boolean::class.javaPrimitiveType,
                only.parameterTypes.single(),
                "inUse 的唯一入参必须是 Boolean —— 若它变成两个 Boolean，说明 crossed/patched 又回来了：" +
                    only.toGenericString(),
            )

            // ③ 复合形态"整体删除"同样用**枚举只有两个取值**钉住（而不是一句注释）：
            assertEquals(
                listOf("IN_REGISTRY", "NOT_IN_REGISTRY"),
                UsageFact.entries.map { it.wire },
                "PATCHED_*/UNPATCHED* 那些「两个源说法不同」的形态已按用户裁决整体删除",
            )
            assertEquals(UsageFact.IN_REGISTRY, UsageFact.of(inRegistry = true))
            assertEquals(UsageFact.NOT_IN_REGISTRY, UsageFact.of(inRegistry = false))
        }

        @Test
        @DisplayName("★★★ 有交叉、**没有**登记 ⇒ 现在落 SKIPPED_UNUSED（**用户刻意改的口径**，不是漏掉）")
        fun `crossed without registration is skipped now`() {
            // ⚠️⚠️ 这条钉的是**用户裁决造成的刻意口径变更**，不是本文件的疏漏：
            //   旧口径（R15）把"没有登记、却有交叉"当成矛盾形态 `UNPATCHED_BUT_CROSSED`
            //   **特意留在范围内**，理由是它"最像真故障"；用户裁决「只按对应巡检项的数据来源
            //   采集数据后直接工作」⇒ links 不参与判定，这个口就是"未使用"，
            //   缺省口径下**本项的范围不覆盖它**。
            //   ⇒ 谁想把这条"修"回"有交叉就在范围内"，先看文件头第⑤条与上面那句裁决原文。
            val snapshot =
                UsageFx.snapshot(
                    // ⚠️ 第三个口是对照：它连 links 都没有 —— 两者在本项里必须待遇完全相同
                    listOf(UsageFx.port("PORT-1-1-1"), UsageFx.port("PORT-1-1-2"), UsageFx.port("PORT-1-1-3")),
                    links = listOf(Fx.oneWay("PORT-1-1-1", "PORT-1-1-2")),
                )
            assertEquals(1, snapshot.crossLinks.size, "夹具自证：这一笔确实有交叉")
            val results = bySubject(runPortUsage(snapshot, CfgUsage.check11()))

            val crossed = results.getValue("PORT-1-1-1")
            assertEquals(
                CheckStatus.SKIPPED_UNUSED,
                crossed.status,
                "★ 旧口径这里是 OBSERVED / UNPATCHED_BUT_CROSSED；用户裁决后 links 不构成事实 ⇒ " +
                    "未使用、缺省不检查：${crossed.detail}",
            )
            assertNull(crossed.actual, "既然没检查，就不该给观测形态：${crossed.actual}")
            assertEquals(
                CheckStatus.SKIPPED_UNUSED,
                results.getValue("PORT-1-1-2").status,
                "交叉的**另一端**同样不因 links 进入范围（光从一端切到另一端，两个口在本项里都是「没用」）：" +
                    "${results.getValue("PORT-1-1-2").detail}",
            )
            // 交叉那一端的结论必须与"连 links 都没有"的对照口**逐字相同**（除 subject）
            assertEquals(
                results.getValue("PORT-1-1-3").copy(subject = "PORT-1-1-1"),
                crossed,
                "有交叉 ≠ 有身份：它与真·空口的结论必须一模一样（含 detail）",
            )
            // observe 口径下也一样：links 不产生任何**形态**（有交叉的那端也只是 NOT_IN_REGISTRY）
            val observed = bySubject(runPortUsage(snapshot, CfgUsage.check11(whenUnused = "observe")))
            assertEquals(CheckStatus.OBSERVED, observed.getValue("PORT-1-1-1").status)
            assertEquals(
                "NOT_IN_REGISTRY",
                observed.getValue("PORT-1-1-1").actual,
                "observe 下也只有一个「未使用」形态（旧口径的 UNPATCHED_BUT_CROSSED 已删）：" +
                    observed.getValue("PORT-1-1-1").detail,
            )
            assertEquals(
                observed.getValue("PORT-1-1-3").actual,
                observed.getValue("PORT-1-1-1").actual,
                "有交叉的那端与真·空口报的观测值必须相同",
            )
        }

        @Test
        @DisplayName("★★ 登记里有、links 没有、components 里也没有 → 仍是 OBSERVED + IN_REGISTRY（本项不需要 components）")
        fun `registered without links or component is observed`() {
            // ⚠️ 这条正是"components 那个事实也已整体删除"的证据：旧口径这里是
            //   `PATCHED_NOT_IN_COMPONENTS`（悬空登记）；现在它只是一条普通的"已在用"观测。
            val snapshot =
                UsageFx.snapshot(
                    listOf(UsageFx.port("PORT-1-1-1")),
                    fiber = listOf("PORT-1-1-1", "PORT-9-9-9"),
                )
            // 夹具自证：PORT-9-9-9 确实"links 里没有、components 里也没有"
            assertTrue(snapshot.crossLinks.isEmpty(), "这一笔不该有交叉")
            assertNull(snapshot.component("PORT-9-9-9"), "PORT-9-9-9 故意不在 components 里")
            assertEquals(
                listOf("PORT-9-9-9"),
                snapshot.topologyPortsAbsentFromComponents(),
                "它确实是「登记里有、组件树里没有」的那个口",
            )

            val results = bySubject(runPortUsage(snapshot, CfgUsage.check11()))
            val dangling = results.getValue("PORT-9-9-9")
            assertEquals(
                CheckStatus.OBSERVED,
                dangling.status,
                "登记里的口必须有一条观测结论（候选集并入登记口，§15 红线 3）：${dangling.detail}",
            )
            assertEquals(
                "IN_REGISTRY",
                dangling.actual,
                "登记里有 = 已在用 —— 与 components 里有没有**无关**：${dangling.detail}",
            )
            // ★ 与"components 里也有"的那个口**逐字同形**（除 subject）：components 参不参与判定，一眼可见
            assertEquals(
                results.getValue("PORT-1-1-1").copy(subject = "PORT-9-9-9"),
                dangling,
                "有 component 的口与没有的，结论（含 detail）必须一模一样",
            )
        }
    }

    @Nested
    @DisplayName("口径：缺省仅报告观测值；严格模式必须显式选择")
    inner class Policy {
        @Test
        @DisplayName("★★ 缺省（不写 when_unused）→ **只检查已在用的口**：在用=OBSERVED，空口=SKIPPED_UNUSED")
        fun `default checks in-use only`() {
            val snapshot =
                UsageFx.snapshot(
                    listOf(UsageFx.port("PORT-1-1-1"), UsageFx.port("PORT-1-1-2"), UsageFx.port("PORT-1-1-3")),
                    fiber = listOf("PORT-1-1-1"),
                )
            val results = bySubject(runPortUsage(snapshot, CfgUsage.check11()))

            // 已布纤的口：在范围内 ⇒ 仍是观测（本项**不判**"这个口没问题"）
            val used = results.getValue("PORT-1-1-1")
            assertEquals(CheckStatus.OBSERVED, used.status, "已布纤也只是观测事实：${used.detail}")
            assertEquals("IN_REGISTRY", used.actual)
            // 空口：不在范围内 ⇒ 跳过（**不是 FAIL**，也不是"没问题"）
            val unused = results.getValue("PORT-1-1-3")
            assertEquals(CheckStatus.SKIPPED_UNUSED, unused.status, "缺省是「不检查未使用的口」：${unused.detail}")

            // ★ 观测值不得复用相邻状态（模型侧只保证枚举不同，这里保证本项**真的**没用错）
            assertFalse(
                used.status == CheckStatus.PASS ||
                    used.status == CheckStatus.FAIL ||
                    used.status == CheckStatus.SKIPPED_ROLE ||
                    used.status == CheckStatus.SKIPPED_IDLE_CROSS,
                "观测值不得复用相邻状态：${used.status}",
            )
            assertFalse(used.status.isVerdict, "观测值不是判据结论")
            assertTrue(used.detail!!.contains("观测值"), "detail 要写明这是观测值：${used.detail}")
            assertTrue(used.detail!!.contains("不是结论"), used.detail!!)
        }

        @Test
        @DisplayName("★ 显式 `when_unused=observe`（旧缺省）⇒ 空口也 OBSERVED：既有配置文件行为不变")
        fun `observe restores the old default`() {
            val snapshot =
                UsageFx.snapshot(
                    listOf(UsageFx.port("PORT-1-1-1"), UsageFx.port("PORT-1-1-2"), UsageFx.port("PORT-1-1-3")),
                    fiber = listOf("PORT-1-1-1"),
                )
            val results = bySubject(runPortUsage(snapshot, CfgUsage.check11(whenUnused = "observe")))
            assertEquals(CheckStatus.OBSERVED, results.getValue("PORT-1-1-1").status)
            assertEquals("IN_REGISTRY", results.getValue("PORT-1-1-1").actual)
            assertEquals(CheckStatus.OBSERVED, results.getValue("PORT-1-1-3").status)
            assertEquals("NOT_IN_REGISTRY", results.getValue("PORT-1-1-3").actual)
            assertTrue(results.size == 3, "observe 口径下每个口都有结论（含空口）")
        }

        @Test
        @DisplayName("★ 口径已定：detail 里不得再出现「未定义 / 待验」或**已删除的复合形态名**")
        fun `no stale pending marker`() {
            val snapshot =
                UsageFx.snapshot(
                    listOf(UsageFx.port("PORT-1-1-1"), UsageFx.port("PORT-1-1-2")),
                    links = listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2")),
                    fiber = listOf("PORT-1-1-1"),
                )
            val results = runPortUsage(snapshot, CfgUsage.check11())
            assertEquals(2, results.size)
            results.forEach { r ->
                assertFalse(
                    r.detail!!.contains("未定义") || r.detail!!.contains("[待验]"),
                    "口径已裁决（R15 判范围 + 本笔判数据源），不该再标「未定义/待验」：${r.detail}",
                )
                assertTrue(r.detail!!.contains("R15"), "要指出范围口径是哪次裁决的结果：${r.detail}")
                assertTrue(r.detail!!.contains("topologies"), "要指出数据源就是 topologies：${r.detail}")
                listOf("PATCHED", "UNPATCHED", "CROSSED").forEach { gone ->
                    assertFalse(
                        r.detail!!.contains(gone),
                        "已删除的复合形态名 `$gone` 不许再出现在 detail 里（本项看不见 links/components）：${r.detail}",
                    )
                }
            }
        }

        @Test
        @DisplayName("★ 严格模式（when_unused=fail）是显式选择：在登记中 → PASS，不在 → FAIL")
        fun `strict mode is explicit`() {
            val snapshot =
                UsageFx.snapshot(
                    listOf(UsageFx.port("PORT-1-1-1"), UsageFx.port("PORT-1-1-2"), UsageFx.port("PORT-1-1-3")),
                    fiber = listOf("PORT-1-1-1"),
                )
            val results = bySubject(runPortUsage(snapshot, CfgUsage.check11(whenUnused = "fail")))

            assertEquals(
                CheckStatus.PASS,
                results.getValue("PORT-1-1-1").status,
                "严格模式下「都应已布纤」⇒ 在登记中即满足判据",
            )
            assertEquals("IN_REGISTRY", results.getValue("PORT-1-1-1").actual)
            val unused = results.getValue("PORT-1-1-3")
            assertEquals(CheckStatus.FAIL, unused.status)
            assertEquals("NOT_IN_REGISTRY", unused.actual, "判 FAIL 的唯一依据就是「不在登记里」：${unused.detail}")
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
            val snapshot =
                UsageFx.snapshot(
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
            assertTrue(strict.status.isVerdict, "严格模式下的 FAIL 才是判据结论")
        }

        @Test
        @DisplayName("★★ 空 topologies 表（= 设备没有布纤登记）→ 缺省下**全部空口被跳过**，不崩、不消失")
        fun `empty topologies under default`() {
            val results = runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11())
            assertEquals(3, results.size, "空表也要每个口一条结论（跳过也是结论），不能崩、不能少")
            assertTrue(results.all { it.status == CheckStatus.SKIPPED_UNUSED }, "$results")
            val detail = results.first().detail!!
            assertTrue(
                detail.contains("不在布纤登记（topologies）中") && detail.contains("布纤登记 0 条"),
                "detail 要交代布纤登记为空（含条数）—— 本项只有这一本账：$detail",
            )
        }

        @Test
        @DisplayName("★ 空 topologies 表 + 旧口径 observe → 全部 OBSERVED(NOT_IN_REGISTRY)（旧行为可复现）")
        fun `empty topologies under observe`() {
            val results = runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(whenUnused = "observe"))
            assertEquals(3, results.size)
            assertTrue(results.all { it.status == CheckStatus.OBSERVED }, "$results")
            assertTrue(results.all { it.actual == "NOT_IN_REGISTRY" }, "$results")
        }

        @Test
        @DisplayName("★ 空 topologies 表 + 严格模式 → 全部 FAIL（结论明确，且是配置选择的后果）")
        fun `empty topologies under strict mode`() {
            val results = runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(whenUnused = "fail"))
            assertEquals(3, results.size)
            assertTrue(results.all { it.status == CheckStatus.FAIL }, "$results")
            assertTrue(results.all { it.actual == "NOT_IN_REGISTRY" }, "$results")
        }

        @Test
        @DisplayName("★ 旧 kind（present_in_any_link）被明确拒绝：它判的是 links，不是布纤登记")
        fun `legacy kind is refused`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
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
            val ex =
                assertThrows(CheckConfigException::class.java) {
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
            // 这份快照没有任何布纤登记 ⇒ 全是真·空口 ⇒ 全部**跳过**（不是 OBSERVED）
            assertTrue(
                results.all { it.status == CheckStatus.SKIPPED_UNUSED },
                "没有布纤登记 ⇒ 不在范围内（links 有无与本项无关）：$results",
            )
            assertEquals(
                0,
                results.count { it.status == CheckStatus.OBSERVED },
                "空登记下不该有任何观测值（观测只在范围内的口上做）",
            )
        }

        @Test
        @DisplayName("★★ 范围收窄的算术：**只有**有登记的口在范围内（links 不再并进来），其余跳过")
        fun `scope narrowing arithmetic`() {
            val snapshot =
                UsageFx.snapshot(
                    UsageFx.allPorts(),
                    links = listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2")),
                    fiber = listOf("PORT-1-1-3"),
                )
            val results = bySubject(runPortUsage(snapshot, CfgUsage.check11()))
            // 范围 = 有登记的口（1 个）。旧口径还会并进"有交叉的 2 个" ⇒ 3 个；本笔收窄成一个源。
            assertEquals(CheckStatus.OBSERVED, results.getValue("PORT-1-1-3").status, "有登记 ⇒ 在用")
            assertEquals("IN_REGISTRY", results.getValue("PORT-1-1-3").actual)
            assertEquals(
                CheckStatus.SKIPPED_UNUSED,
                results.getValue("PORT-1-1-1").status,
                "★ links 不再让口进入范围（旧口径下这里是 OBSERVED）：${results.getValue("PORT-1-1-1").detail}",
            )
            assertEquals(CheckStatus.SKIPPED_UNUSED, results.getValue("PORT-1-1-2").status, "交叉的另一端同理")
            assertEquals(
                1,
                results.values.count { it.status == CheckStatus.OBSERVED },
                "范围内的口恰好 1 个（只算登记）：" +
                    "${results.values.filter { it.status == CheckStatus.OBSERVED }.map { it.subject }}",
            )
            assertEquals(
                283,
                results.values.count { it.status == CheckStatus.SKIPPED_UNUSED },
                "其余 283 个（**含 links 里那两个**）是真·空口 ⇒ 跳过（可见，不消失）",
            )
        }

        @Test
        @DisplayName("可选按角色收窄：范围外的口 → SKIPPED_ROLE，范围内的口照判")
        fun `optional role scoping`() {
            val snapshot =
                UsageFx.snapshot(
                    UsageFx.allPorts(),
                    links = listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2")),
                    fiber = listOf("PORT-1-1-1"),
                )
            val results =
                bySubject(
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
        @DisplayName("not_applicable_ports 点名的口 → SKIPPED_ROLE（**不是**范围跳过）")
        fun `not applicable ports are skipped`() {
            val r =
                bySubject(
                    runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(notApplicable = listOf("PORT-1-1-3"))),
                ).getValue("PORT-1-1-3")
            assertEquals(CheckStatus.SKIPPED_ROLE, r.status)
            assertFalse(r.status == CheckStatus.SKIPPED_UNUSED, "点名不适用 ≠ 未使用：两种跳过的筛选必须分得开")
            assertTrue(r.detail!!.contains(CheckConfigKeys.NOT_APPLICABLE_PORTS))
        }

        @Test
        @DisplayName("给了 role_rules 却没限定角色 → 拒绝（死配置，§14.4-5 同类）")
        fun `role rules without scope are refused`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(roleRules = UsageFx.ROLE_TABLE))
                }
            assertTrue(ex.message!!.contains("死配置"), ex.message!!)
            assertTrue(ex.message!!.contains("284"), "要说明缺省范围是全部 284 个光口：${ex.message}")
        }

        @Test
        @DisplayName("限定角色却缺 role_rules → 拒绝（§15 红线 5）")
        fun `scope without role rules is refused`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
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
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(kind = "all_false"))
                }
            assertTrue(ex.message!!.contains("all_false"), ex.message!!)
            assertTrue(ex.message!!.contains("抄错了行"), ex.message!!)
        }

        @Test
        @DisplayName("缺 rule → 拒绝")
        fun `missing rule is rejected`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
                    runPortUsage(smallSnapshot(emptyList()), CfgUsage.check11(includeRule = false))
                }
            assertTrue(ex.message!!.contains(CheckConfigKeys.RULE), ex.message!!)
        }

        @Test
        @DisplayName("where.board_model → 拒绝，并指出是 §13.2 模型缺口（本项也做不到按板型筛）")
        fun `board model is refused with the model gap`() {
            val ex =
                assertThrows(CheckConfigException::class.java) {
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

            val seen =
                runPortUsage(
                    smallSnapshot(emptyList()),
                    CfgUsage.check11(whenUnused = "fail"),
                ).map { it.status }.toSet()
            assertTrue(CheckStatus.entries.containsAll(seen), "出现了 §13.4 之外的状态：$seen")
        }
    }
}
