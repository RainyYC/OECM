/*
 * OECM — app (test)
 * 哨兵检测的**进度估算**（settled / total / notTestable / ETA）
 *
 * ============================================================================
 * 【这张网要防的五件事】
 *
 *  ① **进度倒退**：口一旦离开 `TESTING` 就不会回去。若读数抖动让 settled 变小，
 *     运维会看到进度条倒着走——比没有进度条更糟。
 *  ② **分母掺进"本轮不可能被测"的口**：`OXC_EXIST`（织构占用）/ `UNKNOWN`（读不到）
 *     永远进不了 `TESTING`，算进分母 ⇒ 进度一开始就虚高、且永远走不满。
 *  ③ **没有边界时的初值**：一个口都还没落定时无从外推，必须退化成**真机实测的 1.2s/口**
 *     （否则 ETA 要么 0、要么除以 0）。
 *  ④ **ETA 被写成精确值**：设备不提供进度，只能外推 ⇒ 文案必须带"**约**"。
 *  ⑤ **全部落定后还算 ETA**：那时已经完成，任何"还需 x"都是假话。
 *
 * ⚠️ 这些用例只钉**纯函数**（估算规则本身）；轮询循环里的心跳/卡死由
 *    `SentryStartTest` 的 HTTP 级用例覆盖（真会话、真报文）。
 * ============================================================================
 */
package com.oecm.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class SentryRunProgressTest {
    // ========================================================================
    // ① 基本形态：settled / total / notTestable
    // ========================================================================

    @Test
    @DisplayName("★ 3 个口里 1 个已离开 TESTING ⇒ settled=1 total=3 notTestable=0（TESTING 属于待完成）")
    fun countsSettledAndTotal() {
        val p =
            SentryProgressEstimator.compute(
                statesByPort = mapOf("P1" to "NORMAL", "P2" to "TESTING", "P3" to "TESTING"),
                elapsedMs = 3_000,
            )
        assertEquals(1, p.settled, p.toString())
        assertEquals(3, p.total, "TESTING 的 2 个口仍是待完成，不能被算成已完成：$p")
        assertEquals(0, p.notTestable)
        assertEquals(2, p.remaining)
        assertFalse(p.complete)
    }

    @Test
    @DisplayName("★★ OXC_EXIST / UNKNOWN 计入 notTestable 且**不进分母**（否则进度永远走不满）")
    fun notTestablePortsAreExcludedFromDenominator() {
        val p =
            SentryProgressEstimator.compute(
                statesByPort =
                    mapOf(
                        "P1" to "NORMAL",
                        "P2" to "TESTING",
                        "P3" to "OXC_EXIST", // 织构占用：写 NORMAL 都不生效，本轮根本测不了
                        "P4" to "UNKNOWN", // 读不到
                    ),
                elapsedMs = 2_000,
            )
        assertEquals(2, p.notTestable, "两类都算不可测：$p")
        assertEquals(2, p.total, "分母只算可测口（4 个里 2 个不可测 ⇒ 分母 2）：$p")
        assertEquals(1, p.settled, "已落定的 1 个口：$p")
        assertFalse(p.complete, "还有 1 个可测口在 TESTING：$p")
    }

    // ========================================================================
    // ② 单调：settled 只增不减
    // ========================================================================

    @Test
    @DisplayName("★★ settled 单调：观测回退（口又读出 TESTING）时保留较大的值，进度条不许倒着走")
    fun settledIsMonotonic() {
        val first =
            SentryProgressEstimator.compute(
                mapOf("P1" to "NORMAL", "P2" to "NORMAL", "P3" to "TESTING"),
                elapsedMs = 2_400,
            )
        assertEquals(2, first.settled)

        // 下一轮：P2 读出 TESTING（抖动/迟到报文），P3 落定
        val second =
            SentryProgressEstimator.compute(
                mapOf("P1" to "NORMAL", "P2" to "TESTING", "P3" to "NORMAL"),
                elapsedMs = 3_600,
                previous = first,
            )
        assertEquals(
            2,
            second.settled,
            "观测虽然只数出 2 个（P1/P3），但上一轮已经报过 2 个 ⇒ 不得回退到 1：$second",
        )
        assertTrue(second.settled >= first.settled, "单调是硬约束：$first → $second")
    }

    // ========================================================================
    // ③ ETA 的两条分支
    // ========================================================================

    @Test
    @DisplayName("★ settled==0 ⇒ 用真机实测 1.2s/口给初值（remaining × 1200）")
    fun etaUsesMeasuredPerPortConstantWhenNothingSettled() {
        val p =
            SentryProgressEstimator.compute(
                statesByPort = (1..10).associate { "P$it" to "TESTING" },
                elapsedMs = 5_000, // 已经过了 5s 但一个都没落定：不能用 5000/0 外推
            )
        assertEquals(0, p.settled)
        assertEquals(10, p.total)
        assertEquals(
            10 * SentryProgressEstimator.PER_PORT_MS,
            p.etaMs,
            "退化分支必须用常量 1.2s/口（真机实测），而不是除零或给 0：$p",
        )
        assertEquals(1_200L, SentryProgressEstimator.PER_PORT_MS, "常量本身就是真机依据，改它要同步注释")
    }

    @Test
    @DisplayName("★ settled>0 ⇒ 用**本轮**实测速率外推：remaining × (elapsed / settled)")
    fun etaUsesMeasuredRateOnceSomethingSettled() {
        val p =
            SentryProgressEstimator.compute(
                statesByPort = mapOf("P1" to "NORMAL", "P2" to "NORMAL", "P3" to "TESTING", "P4" to "TESTING"),
                elapsedMs = 2_400, // 2 个口用了 2.4s ⇒ 1.2s/口（与常量巧合一致，但来源是实测）
            )
        assertEquals(2, p.settled)
        assertEquals(4, p.total)
        assertEquals(2 * 1_200L, p.etaMs, "剩余 2 个口 × 实测 1.2s = 2400ms：$p")
    }

    @Test
    @DisplayName("★★ ETA 随落定**递减**（同一设备越跑越近，而不是越跑越远）")
    fun etaDecreasesAsPortsSettle() {
        var states = (1..8).associate { "P$it" to "TESTING" }
        var elapsed = 0L
        var prev = SentryProgressEstimator.compute(states, elapsed)
        val etas = mutableListOf(prev.etaMs)
        // 每 1.2s 落定一个口
        repeat(6) { i ->
            elapsed += 1_200
            states = states.toMutableMap().also { it["P${i + 1}"] = "NORMAL" }
            prev = SentryProgressEstimator.compute(states, elapsed, prev)
            etas += prev.etaMs
        }
        assertEquals(6, prev.settled, prev.toString())
        for (i in 1 until etas.size) {
            assertTrue(
                etas[i] <= etas[i - 1],
                "ETA 必须单调不增（第 $i 步 ${etas[i - 1]}ms → ${etas[i]}ms；全部=$etas）",
            )
        }
    }

    // ========================================================================
    // ④ 完成态
    // ========================================================================

    @Test
    @DisplayName("★ 全部落定 ⇒ complete=true、remaining=0、etaMs=0；全是不可测口 ⇒ total=0 也算完成")
    fun completeStatesHaveNoEta() {
        val done =
            SentryProgressEstimator.compute(
                mapOf("P1" to "NORMAL", "P2" to "FAILED"),
                elapsedMs = 2_400,
            )
        assertTrue(done.complete, done.toString())
        assertEquals(0, done.remaining)
        assertEquals(0L, done.etaMs, "已经完成就不该再有 ETA：$done")

        val allNotTestable =
            SentryProgressEstimator.compute(
                mapOf("P1" to "OXC_EXIST", "P2" to "UNKNOWN"),
                elapsedMs = 1_000,
            )
        assertEquals(0, allNotTestable.total, "没有可测口 ⇒ 分母为 0（不是 2）：$allNotTestable")
        assertEquals(2, allNotTestable.notTestable)
        assertTrue(allNotTestable.complete, "没有待完成的口就是完成：$allNotTestable")
        assertEquals(0L, allNotTestable.etaMs)
    }

    // ========================================================================
    // ⑤ 文案：必须带"约"，且不泄露实现细节
    // ========================================================================

    @Test
    @DisplayName("★★ 文案带「约」且不含实现细节（类名/字段名/配置键），分钟粒度足够")
    fun sentenceSaysAboutAndNoImplementationDetail() {
        val p =
            SentryProgressEstimator.compute(
                statesByPort =
                    (1..272).associate { i ->
                        "P$i" to if (i <= 120) "NORMAL" else "TESTING"
                    },
                elapsedMs = 152 * 1_200L, // 120 个口用了 ~3 分钟
            )
        val text = p.sentence()
        assertTrue(text.contains("已完成 120/272"), text)
        assertTrue(text.contains("约"), "ETA 是估算，文案必须写「约」：$text")
        assertTrue(
            text.contains("分钟"),
            "272 口是分钟量级 ⇒ 不该用秒表达（免得读成精确值）：$text",
        )
        for (forbidden in listOf("SentryRunProgress", "settled", "etaMs", "PER_PORT_MS", "oecm.")) {
            assertFalse(text.contains(forbidden), "文案里不许出现实现细节 '$forbidden'：$text")
        }
    }

    @Test
    @DisplayName("★ 完成时文案不再给 ETA（\"已完成 N/M\"），人话时长按分钟/秒分档")
    fun sentenceWhenCompleteAndDurationFormatting() {
        val done = SentryRunProgress(settled = 5, total = 5, notTestable = 1, etaMs = 0)
        assertEquals("已完成 5/5", done.sentence())

        assertEquals("40 秒", SentryRunProgress.humanDuration(40_000))
        assertEquals("3 分钟", SentryRunProgress.humanDuration(180_000))
        // ≥1 分钟只给分钟（向上取整）：90s → "2 分钟"，不写"1 分 30 秒"（那看着像精确值）
        assertEquals("2 分钟", SentryRunProgress.humanDuration(90_000))
        // 向上取整：宁可说多等一会，也不要"马上好"然后没影
        assertEquals("2 秒", SentryRunProgress.humanDuration(1_001))
        assertEquals("不到 1 分钟", SentryRunProgress.humanDuration(0))
    }
}
