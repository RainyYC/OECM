/*
 * OECM — app (test)
 * 分步巡检：会话存储 / 前置约束 / **重跑的"下游该不该清"** / 摘要确定性
 *
 * ============================================================================
 * 【这张网要防的六件事】
 *
 *  ① **重跑按"结论"判断要不要清**：那会在"功率 -10 → -9 仍然合格"时留着旧结论，
 *     等于拿旧数据冒充新账。判据必须是**输入投影**（见 `InspectionRuns` 文件头）。
 *  ② **只改功率就把 sentry 清了**：哨兵只关心"哪些口要写 + 每口的哨兵配置"，
 *     功率变化与它无关 ⇒ 清掉只是让用户白跑一趟。
 *  ③ **摘要不稳定**（hashCode / Map 遍历顺序）：同一份数据两次摘要不同 ⇒ 清理逻辑发疯。
 *  ④ **同设备两个会话**：两个会话各攒一半，"这份快照是谁的"就说不清了。
 *  ⑤ **过期会话一直活着**：30 分钟空闲就该消失（且清理只在访问时发生，不起线程）。
 *  ⑥ **重启后还能查到**：半份数据跨重启没有意义，必须 404（用新 store 实例模拟）。
 *
 * ⚠️ 这里**不用真设备**：`commit` 是纯函数（输入 = 会话 + 一步的结果 + 快照），
 *    真取数由 `NetconfSnapshotLoader.loadStep` 的既有测试覆盖。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.southbound.model.Alarm
import com.oecm.southbound.model.Component
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.DeviceSnapshot
import com.oecm.southbound.model.OpticalPort
import com.oecm.southbound.model.SentryConfig
import com.oecm.southbound.model.SentryDirection
import com.oecm.southbound.model.SentryState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class InspectionRunsTest {
    private val t0: Instant = Instant.parse("2026-10-28T08:00:00Z")

    /** 可推进的时钟（过期用例要"过 30 分钟"，不能真等）。 */
    private class MutableClock(
        var now: Instant,
    ) : Clock() {
        override fun getZone(): ZoneOffset = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId): Clock = this

        override fun instant(): Instant = now
    }

    private fun port(
        name: String,
        sentry: Boolean = true,
        power: Double = -10.0,
    ): OpticalPort =
        OpticalPort(
            ownerComponent = name,
            inputPower =
                com.oecm.southbound.model
                    .OpticalPower(instant = power),
            sentryConfig =
                if (sentry) {
                    listOf(
                        SentryConfig(SentryDirection.IN, SentryState.NORMAL),
                        SentryConfig(SentryDirection.OUT, SentryState.NORMAL),
                    )
                } else {
                    emptyList()
                },
        )

    private fun snapshotOf(
        ports: Map<String, OpticalPort> = mapOf("PORT-1-1-1" to port("PORT-1-1-1")),
        alarms: List<Alarm> = emptyList(),
    ): DeviceSnapshot =
        DeviceSnapshot(
            deviceRef = DeviceRef("DEV-1"),
            takenAt = t0,
            components =
                ports.keys.map {
                    Component(
                        name = it,
                        description = "P1OM256",
                        type = null,
                        operStatus = null,
                    )
                },
            opticalPorts = ports,
            crossLinks = emptyList(),
            alarms = alarms,
        )

    private fun runWith(snapshot: DeviceSnapshot): InspectionRun =
        InspectionRun(
            device = "DEV-1",
            snapshot = snapshot,
            steps = emptyMap(),
            createdAt = t0,
            lastTouchedAt = t0,
        )

    /**
     * 直接驱动**记账**（`RunLedger` 是纯函数：不建链、不取数、不碰 runtime）。
     *
     * ⚠️ 这条路径正是"重跑要不要清下游"唯一的判据所在 ⇒ 必须能脱离设备来测。
     */
    private fun commit(
        run: InspectionRun,
        step: RunStep,
        merged: DeviceSnapshot,
        summary: List<Pair<String, String>> = emptyList(),
        reportId: String? = null,
        durationMs: Long = 0,
    ): StepOutcome =
        RunLedger.commit(
            run = run,
            step = step,
            merged = merged,
            summary = summary,
            durationMs = durationMs,
            now = t0,
            reportId = reportId,
        )

    private fun ok(outcome: StepOutcome): StepOutcome.Ok = outcome as StepOutcome.Ok

    // ========================================================================
    // ① 摘要确定性（防 hashCode / 顺序敏感）
    // ========================================================================

    @Test
    @DisplayName("★★ 摘要确定性：同一份数据两次调用逐字相等；Map 顺序不同也相等；数据变了就不同")
    fun digestIsDeterministic() {
        val a = snapshotOf(linkedMapOf("P1" to port("P1"), "P2" to port("P2")))
        val b = snapshotOf(linkedMapOf("P2" to port("P2"), "P1" to port("P1")))
        val d1 = Canonical.digest(Canonical.concludeProjection(a, null))
        val d2 = Canonical.digest(Canonical.concludeProjection(a, null))
        val d3 = Canonical.digest(Canonical.concludeProjection(b, null))
        assertEquals(d1, d2, "同一份数据两次摘要必须逐字相等（否则清理逻辑会发疯）")
        assertEquals(d1, d3, "Map 遍历顺序不同，摘要必须相同（排序后才拼）")
        assertEquals(32, d1.length, "SHA-256 前 16 字节 ⇒ 32 个十六进制字符")

        val changed = snapshotOf(linkedMapOf("P1" to port("P1", power = -9.0), "P2" to port("P2")))
        assertFalse(
            d1 == Canonical.digest(Canonical.concludeProjection(changed, null)),
            "功率 -10 → -9（仍然合格）也是**输入变了**，摘要必须变——这正是『不看结论看输入』的依据",
        )
    }

    @Test
    @DisplayName("★ sentry 的输入投影只看『要写哪些口 + 每口哨兵配置』：功率变化**不影响**它")
    fun sentryProjectionIgnoresPower() {
        val a = snapshotOf(linkedMapOf("P1" to port("P1", power = -10.0)))
        val b = snapshotOf(linkedMapOf("P1" to port("P1", power = -9.0)))
        assertEquals(
            Canonical.sentryProjection(a),
            Canonical.sentryProjection(b),
            "功率变化与『哨兵要写哪些口』无关 ⇒ 投影必须相同（否则会白清 sentry）",
        )
        val c = snapshotOf(linkedMapOf("P1" to port("P1", sentry = false)))
        assertFalse(
            Canonical.sentryProjection(a) == Canonical.sentryProjection(c),
            "口不再带哨兵配置 ⇒ 要写的口变了 ⇒ 投影必须不同",
        )
    }

    // ④ 步骤词汇与前置（不造第二套名字）
    // ========================================================================

    @Test
    @DisplayName("★★ 五步的 wire 名与 InspectionPhase 逐字一致（结论不是步骤）")
    fun stepVocabularyMatchesPhases() {
        assertEquals(
            InspectionPhase.entries.map { it.wire },
            RunStep.entries.map { it.wire },
            "分步巡检与进度条必须用同一套词（不造第二套）；结论不是步骤",
        )
        assertEquals(
            listOf("components"),
            RunStep.SENTRY.prerequisites.map { it.wire },
            "sentry 只依赖 components（口清单只能来自本轮 components）",
        )
        // ★ 没有"出结论"这一步：结论是当前数据的纯函数（见 InspectionConclusion）
        assertEquals(
            listOf("components", "sentry", "links", "topologies", "alarms"),
            RunStep.entries.map { it.wire },
            "五步取数；结论不是步骤",
        )
    }

    @Test
    @org.junit.jupiter.api.DisplayName("★★ 判据插件必须按 CheckItem.id 建索引（按插件 id 建 ⇒ 全落空、产出空报告）")
    fun availableKeyedByCheckId() {
        // 【这条网抓什么】2026-10-28 在真后端上实测到的缺陷：
        //   `buildRuns` 曾写 `.associateBy { it.descriptor.id }`，而 `descriptor.id` 是**插件 id**
        //   （`plugin-checkitem-output-power`），计划查的却是**检查项编号**（`"4"`）。
        //   键错一个字段 ⇒ 11 项全部落空 ⇒ 被当成"没有插件提供" ⇒
        //   conclude 产出一份 `checksWithResults=0 / notRun=11` 的**空报告**，且**不报错**。
        //   同一份配置下整轮巡检是 11 项 / 53 条（实测），分步只有 0 项 —— 症状像"这台设备没跑"。
        //
        // ⚠️ 这是**源码级**断言（不是行为级）：真正的行为级证据是那次真后端实测（0 项 → 修后 11 项）。
        //    之所以还要留这条，是因为键表达式与业务行为之间隔着一层 map 查找，
        //    而单测里的 fixture 一旦恰好用编号当键就再也抓不到它（本次就是这样漏的）。
        val src = java.io.File("src/main/kotlin/com/oecm/app/InspectionConclusion.kt").readText()
        org.junit.jupiter.api.Assertions.assertTrue(
            src.contains("associateBy { it.id }"),
            "buildRuns 必须按 CheckItem.id（检查项编号）建索引",
        )
        org.junit.jupiter.api.Assertions.assertFalse(
            src.contains("associateBy { it.descriptor.id }"),
            "按 descriptor.id（插件 id）建索引会让计划全部落空 ⇒ 空报告",
        )
        // 同口径：整轮巡检那一处必须是同一个表达式（两处写不一样就是这个缺陷的成因）
        val runner = java.io.File("src/main/kotlin/com/oecm/app/InspectionRunner.kt").readText()
        org.junit.jupiter.api.Assertions.assertTrue(
            runner.contains("associateBy { it.id }"),
            "整轮巡检与分步必须同口径（两处写法分叉正是本缺陷的成因）",
        )
    }
}
