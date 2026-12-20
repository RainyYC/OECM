/*
 * OECM — southbound-model (test)
 * §13.4 检查状态：`OBSERVED`（观测值）的语义与"是不是结论"的口径
 *
 * ⚠️ 这组用例存在的理由：`OBSERVED` 是 §13.4 的**新增取值**（已作为规格偏离上报），
 *    而它最危险的失效形态不是"崩溃"，是**被读成别的意思**：
 *      · 被读成 PASS ⇒ "这个口没问题"，而本项根本没判；
 *      · 被读成 SKIPPED_* ⇒ "没评估"，而本项确实评估了；
 *      · 被读成 FAIL ⇒ 正是裁决要避免的（未使用不天然意味着故障）。
 *    故这里把它与三类相邻语义的关系逐条钉住。
 */
package com.oecm.southbound.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class CheckStatusTest {
    @Test
    @DisplayName("★ OBSERVED 不是判据结论：isVerdict 只对 PASS/FAIL 为真")
    fun `observed is not a verdict`() {
        assertTrue(CheckStatus.PASS.isVerdict)
        assertTrue(CheckStatus.FAIL.isVerdict)
        assertFalse(CheckStatus.OBSERVED.isVerdict, "观测值不是结论——它没判故障，但也不是通过")

        CheckStatus.entries.filterNot { it == CheckStatus.PASS || it == CheckStatus.FAIL }.forEach {
            assertFalse(it.isVerdict, "$it 不该被当成判据结论")
        }
    }

    @Test
    @DisplayName("★ OBSERVED 与相邻三类的边界：不是 PASS、不是 FAIL、不是 SKIPPED_*")
    fun `observed is distinct from its neighbours`() {
        val s = CheckStatus.OBSERVED
        assertFalse(s == CheckStatus.PASS, "被读成 PASS ⇒ 会当成『这个口没问题』，而本项没判")
        assertFalse(s == CheckStatus.FAIL, "被读成 FAIL ⇒ 正是裁决要避免的误报")
        assertFalse(
            s == CheckStatus.SKIPPED_ROLE || s == CheckStatus.SKIPPED_IDLE_CROSS,
            "被读成 SKIPPED_* ⇒ 会当成『没评估』，而本项确实评估了",
        )
        assertFalse(s == CheckStatus.DATA_MISSING, "观测值不是『该读到的没读到』")
        assertFalse(s == CheckStatus.DISABLED, "观测值不是『配置关了』")
    }

    @Test
    @DisplayName("§13.4 的取值集合与顺序：新增 OBSERVED 后既有取值一个不改、不重排")
    fun `enum set keeps existing values`() {
        // ★ 这条用例是"**新增取值必须惊动所有消费方**"的第一道绊线（t55）：
        //    加一个值 ⇒ 这里必红 ⇒ 请照着 `CheckStatus` 的 KDoc 清单逐个走查，
        //    并跑 `:app:test --tests '*StatusConsumerNetTest'`（那条网盯着 CLI 计数行、
        //    API JSON、面板的 STATUS_STYLE 覆盖与"跳过族"合计、引擎不消费、消费者清单）。
        // ⚠️ 断言**名字与顺序**：`CheckStatus` 是契约层（引擎/前端/报告共用），
        //    重排或改名会让已经落盘/已经渲染的报告对不上（报告里直接印 `status.name`）。
        //    新增取值只能**追加**或在语义相邻处插入，且必须同步所有 `when (status)` 的穷尽分支。
        assertEquals(
            listOf(
                "PASS",
                "FAIL",
                "OBSERVED",
                "SKIPPED_IDLE_CROSS",
                "SKIPPED_ROLE",
                "PENDING_CONVERGENCE",
                "DATA_MISSING",
                "DISABLED",
                // ★ 只**追加**在末尾（t52）：既有取值一个不改、不重排
                "SKIPPED_UNUSED",
            ),
            CheckStatus.entries.map { it.name },
        )
    }

    @Test
    @DisplayName("★★ 范围跳过（SKIPPED_UNUSED）：不是结论、不是「不适用」、也不是角色跳过")
    fun `scope skip is not a verdict and not inapplicability`() {
        val s = CheckStatus.SKIPPED_UNUSED
        assertFalse(s.isVerdict, "跳过不是判据结论（§15 红线 3：跳过是结论，不是通过）")
        assertFalse(s == CheckStatus.PASS, "不得读成『没问题』——本项**没有评估**它")
        assertFalse(s == CheckStatus.FAIL, "不得读成故障（R15：未使用不天然意味着 FAIL）")
        assertFalse(s == CheckStatus.OBSERVED, "不得读成观测值——本项没有对它做观测")
        assertFalse(
            s == CheckStatus.SKIPPED_ROLE,
            "★ 两者必须分开：SKIPPED_ROLE = 按**角色**跳过；SKIPPED_UNUSED = 按**范围**跳过。" +
                "混在一个取值里，运维按 SKIPPED_ROLE 筛选时会把两者一起捞出来（筛选失效）",
        )
        assertFalse(s == CheckStatus.SKIPPED_IDLE_CROSS, "与『交叉活跃时跳过空光判据』不是一回事")
        // ★ 顺序：新值必须是**最后一个**（只追加、不重排——报告里直接印 status.name）
        assertEquals(CheckStatus.SKIPPED_UNUSED, CheckStatus.entries.last(), "新取值只能追加在末尾")
        assertEquals(8, CheckStatus.entries.indexOf(CheckStatus.SKIPPED_UNUSED), "它的序号必须是 8（既有 0..7 不动）")
    }

    @Test
    @DisplayName("观测值仍是一条 CheckResult：subject/actual 都照常带事实（不是空壳）")
    fun `observation carries the fact`() {
        val r =
            CheckResult(
                checkId = "11",
                subject = "PORT-1-1-1",
                status = CheckStatus.OBSERVED,
                actual = "UNUSED",
                detail = "观测事实",
            )
        assertEquals("UNUSED", r.actual)
        assertFalse(r.status.isVerdict)
    }
}
