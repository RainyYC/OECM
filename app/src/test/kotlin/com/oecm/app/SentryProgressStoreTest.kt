/*
 * OECM — app (test)
 * 进度**存储**与**对外 JSON**：第二根进度条（哨兵检测）的数据源
 *
 * ============================================================================
 * 【这张网要防的四件事】
 *
 *  ① **进度条不动**：检测过程中 `GET /api/inspection/progress` 的 `sentry.progress`
 *     必须随轮询刷新——否则"随实际进度推进"只是一句话。
 *  ② **进度条倒退 / 结束后又动**：`settled` 只能增；终态（成功/失败/取消）之后
 *     迟到的进度必须被丢弃（否则一次已完成的巡检会"活过来"）。
 *  ③ **结束后还挂进度**：落定之后 `progress` 必须为 null（最终事实看
 *     `ports`/`terminalState`/`polls`/`elapsedMs`），否则面板会同时显示两套数。
 *  ④ **卡死的说法**：判卡死时的话必须点明"我们不等了 + 设备侧可能仍在检测"，
 *     而不是含糊的"超时"——后者会让人以为设备那边也停了。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.schedule.JobState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Instant

class SentryProgressStoreTest {
    private val t0: Instant = Instant.parse("2026-10-26T12:00:00Z")

    private fun store(deviceId: String = "DEV-1"): InspectionProgressStore =
        InspectionProgressStore().also { it.begin(deviceId, t0) }

    // ========================================================================
    // ① 检测中：进度随轮询推进（JSON 可见）
    // ========================================================================

    @Test
    @DisplayName("★★ 检测中：每报一次进度，进度 JSON 的 sentry.progress 就前进一次（settled 单调、etaMs 不增）")
    fun progressIsVisibleAndMonotonic() {
        val s = store()
        // scripted 推进：第 1 次读回 2 个口还在 TESTING，第 2 次 1 个，第 3 次全落定
        val script =
            listOf(
                mapOf("P1" to "NORMAL", "P2" to "TESTING", "P3" to "TESTING", "P4" to "OXC_EXIST"),
                mapOf("P1" to "NORMAL", "P2" to "NORMAL", "P3" to "TESTING", "P4" to "OXC_EXIST"),
                mapOf("P1" to "NORMAL", "P2" to "NORMAL", "P3" to "NORMAL", "P4" to "OXC_EXIST"),
            )
        var prev: SentryRunProgress? = null
        val seen = mutableListOf<SentryRunProgress>()
        var elapsed = 0L
        script.forEachIndexed { i, states ->
            elapsed += 1_200
            val p = SentryProgressEstimator.compute(states, elapsed, prev)
            s.sentryProgress("DEV-1", t0.plusMillis(elapsed), p)
            prev = p
            seen += p

            val json = InspectionProgressRoutes.json(s.get("DEV-1")!!)
            assertTrue(json.contains("\"progress\":{"), "检测中 JSON 必须带 progress：$json")
            assertTrue(json.contains("\"settled\":${p.settled}"), json)
            assertTrue(json.contains("\"total\":${p.total}"), json)
            assertTrue(json.contains("\"notTestable\":${p.notTestable}"), json)
            assertTrue(json.contains("\"etaMs\":${p.etaMs}"), json)
            // ★ 检测中不许编造终态：terminalState/polls 要等落定才有
            assertFalse(json.contains("\"terminalState\""), "检测中不该有终端态：$json")
            assertFalse(json.contains("\"polls\""), "检测中不该有轮询次数：$json")
            assertEquals(InspectionPhase.SENTRY, s.get("DEV-1")!!.currentStep, "当前步骤必须是哨兵")
        }
        // 第 $i 轮 settled 单调
        for (i in 1 until seen.size) {
            assertTrue(seen[i].settled >= seen[i - 1].settled, "settled 必须单调：$seen")
            assertTrue(seen[i].etaMs <= seen[i - 1].etaMs, "ETA 不该越跑越远：$seen")
        }
        // 不可测口自始至终不进分母
        seen.forEach { assertEquals(3, it.total, "OXC_EXIST 那个口不许进分母：$it") }
        assertEquals(1, seen.last().notTestable)
    }

    // ========================================================================
    // ② 落定后：progress 消失，最终事实在既有字段里
    // ========================================================================

    @Test
    @DisplayName("★ 落定后：progress 为 null（进度条消失），最终事实看 ports/terminalState/polls/elapsedMs")
    fun finishedProgressIsDropped() {
        val s = store()
        s.sentryProgress(
            "DEV-1",
            t0.plusMillis(1_200),
            SentryRunProgress(settled = 1, total = 2, notTestable = 0, etaMs = 1_200),
        )
        s.sentryFinished(
            "DEV-1",
            t0.plusMillis(2_400),
            SentryProgress(
                state = SentryProgress.State.RAN,
                ports = 2,
                terminalState = "NORMAL",
                polls = 4,
                elapsedMs = 2_400,
            ),
        )
        val json = InspectionProgressRoutes.json(s.get("DEV-1")!!)
        assertFalse(json.contains("\"progress\""), "落定之后不该再挂进度（两套数会互相打脸）：$json")
        assertTrue(json.contains("\"terminalState\":\"NORMAL\""), json)
        assertTrue(json.contains("\"polls\":4"), json)
        assertNull(s.get("DEV-1")!!.sentry?.progress, "落定后 progress 必须是 null")
    }

    @Test
    @DisplayName("★★ 终态之后迟到的进度被丢弃（已完成/已失败的巡检不许'活过来'）")
    fun lateProgressAfterTerminalIsIgnored() {
        val s = store()
        s.begin("DEV-1", t0)
        s.sentryProgress(
            "DEV-1",
            t0,
            SentryRunProgress(settled = 1, total = 4, notTestable = 0, etaMs = 3_600),
        )
        val before = s.get("DEV-1")!!
        s.finish("DEV-1", JobState.FAILED, t0.plusSeconds(5))

        s.sentryProgress(
            "DEV-1",
            t0.plusSeconds(6),
            SentryRunProgress(settled = 3, total = 4, notTestable = 0, etaMs = 1_200),
        )
        val after = s.get("DEV-1")!!
        assertEquals(JobState.FAILED, after.state, "终态不许被改写：$after")
        assertTrue(before.sentry != null, "前置条件：终态之前已经有进度")
        assertEquals(
            after.sentry,
            s.get("DEV-1")!!.sentry,
            "终态之后迟到的进度必须被丢弃：$after",
        )
    }

    // ========================================================================
    // ③ 一句话：检测中说"检测中 + 约"，卡死说"放弃等待 + 设备侧可能仍在进行"
    // ========================================================================

    @Test
    @DisplayName("★ 检测中的那句话：含「检测中」「已完成 N/M」「约」，且不含实现细节")
    fun runningSentence() {
        val p = SentryRunProgress(settled = 120, total = 272, notTestable = 4, etaMs = 180_000)
        val sentry =
            SentryProgress(
                state = SentryProgress.State.RAN,
                ports = 276,
                elapsedMs = 150_000,
                progress = p,
            )
        val text = sentry.sentence()
        assertTrue(text.contains("检测中"), text)
        assertTrue(text.contains("已完成 120/272"), text)
        assertTrue(text.contains("约"), "ETA 是估算 ⇒ 必须写「约」：$text")
        listOf("SentryRunProgress", "SentryProgress", "settled", "etaMs", "oecm.").forEach {
            assertFalse(text.contains(it), "不许出现实现细节「$it」：$text")
        }
    }

    @Test
    @DisplayName("★★ 卡死那句话：说清「放弃等待」，并点明**设备侧可能仍在进行**（不是含糊的'超时'）")
    fun stalledSentence() {
        val sentry =
            SentryProgress(
                state = SentryProgress.State.RAN,
                ports = 272,
                stalled = true,
                progress = SentryRunProgress(settled = 120, total = 272, notTestable = 0, etaMs = 0),
            )
        val text = sentry.sentence()
        assertTrue(text.contains("放弃等待"), text)
        assertTrue(text.contains("设备侧可能仍在进行"), "必须点明设备侧可能还在检测：$text")
        assertFalse(text.contains("超时"), "不许说成含糊的'超时'（那会让人以为设备也停了）：$text")
        assertFalse(text.contains("NORMAL"), "未落定的口绝不能被说成 NORMAL：$text")
    }

    @Test
    @DisplayName("★ 卡死诊断消息：卡在哪一步 / 已落定 N/M / 最后一条 RPC / 距上次心跳多久 / 不是终态")
    fun stallDiagnosticMessage() {
        val r =
            InspectionSentry.Result.Started(
                ports = 272,
                statesByPort = mapOf("P1" to "TESTING"),
                terminalState = "UNKNOWN",
                seenTesting = true,
                stalled = true,
                lastRpcLabel = "哨兵轮询 get（第 7 次，返回 4096 字节）",
                sinceHeartbeatMs = 61_500,
                polls = 7,
                elapsedMs = 600_000,
                confirmed = true,
                progress = SentryRunProgress(settled = 120, total = 272, notTestable = 4, etaMs = 0),
            )
        val message = stallMessage(r)
        listOf("卡在哨兵检测落定", "120/272", "最后一条 RPC", "距上次心跳 61s", "可能仍在进行", "不是终态")
            .forEach { assertTrue(message.contains(it), "卡死消息必须含「$it」：$message") }
        assertTrue(message.contains("4 个口本轮不可测"), "不可测口要单列（它解释了分母为什么不是 272）：$message")
    }

    @Test
    @DisplayName("★ 卡死是可观测的结论：InspectionOutcome.Stalled 有自己的退出码（不混进'取不到快照'）")
    fun stalledOutcomeHasOwnExitCode() {
        assertEquals(8, CheckRunCommand.EXIT_STALLED)
        assertTrue(
            CheckRunCommand.EXIT_STALLED != CheckRunCommand.EXIT_SNAPSHOT_UNAVAILABLE,
            "卡死与取不到快照必须能分开（处置完全不同：一个是设备还在跑，一个是连不上）",
        )
        val outcome = InspectionOutcome.Stalled("卡在哨兵检测落定：…")
        assertTrue(outcome.message.contains("卡在哨兵检测落定"))
    }
}
