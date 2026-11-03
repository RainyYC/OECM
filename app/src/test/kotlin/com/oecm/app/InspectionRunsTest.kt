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
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class InspectionRunsTest {

    private val t0: Instant = Instant.parse("2026-10-28T08:00:00Z")

    /** 可推进的时钟（过期用例要"过 30 分钟"，不能真等）。 */
    private class MutableClock(var now: Instant) : Clock() {
        override fun getZone(): ZoneOffset = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId): Clock = this
        override fun instant(): Instant = now
    }

    private fun port(name: String, sentry: Boolean = true, power: Double = -10.0): OpticalPort = OpticalPort(
        ownerComponent = name,
        inputPower = com.oecm.southbound.model.OpticalPower(instant = power),
        sentryConfig = if (sentry) {
            listOf(SentryConfig(SentryDirection.IN, SentryState.NORMAL), SentryConfig(SentryDirection.OUT, SentryState.NORMAL))
        } else {
            emptyList()
        },
    )

    private fun snapshotOf(
        ports: Map<String, OpticalPort> = mapOf("PORT-1-1-1" to port("PORT-1-1-1")),
        alarms: List<Alarm> = emptyList(),
    ): DeviceSnapshot = DeviceSnapshot(
        deviceRef = DeviceRef("DEV-1"),
        takenAt = t0,
        components = ports.keys.map { Component(name = it, description = "P1OM256", type = null, operStatus = null) },
        opticalPorts = ports,
        crossLinks = emptyList(),
        alarms = alarms,
    )

    private fun runWith(snapshot: DeviceSnapshot): InspectionRun = InspectionRun(
        runId = "run-test",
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
    ): StepOutcome = RunLedger.commit(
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
            Canonical.sentryProjection(a), Canonical.sentryProjection(b),
            "功率变化与『哨兵要写哪些口』无关 ⇒ 投影必须相同（否则会白清 sentry）",
        )
        val c = snapshotOf(linkedMapOf("P1" to port("P1", sentry = false)))
        assertFalse(
            Canonical.sentryProjection(a) == Canonical.sentryProjection(c),
            "口不再带哨兵配置 ⇒ 要写的口变了 ⇒ 投影必须不同",
        )
    }

    // ========================================================================
    // ② 重跑：只在**输入变了**时清下游
    // ========================================================================

    @Test
    @DisplayName("★★ components 重跑、数据完全一致 ⇒ changed=false，sentry 与 conclude 都保留")
    fun rerunWithIdenticalDataKeepsEverything() {
        
        val snap = snapshotOf()
        var run = runWith(snap)
        // 先跑 components（记录下游投影），再跑 sentry 与 links/topologies/alarms + conclude
        run = ok(commit(run, RunStep.COMPONENTS, snap, listOf("ports" to "1"), durationMs = 0)).run
        run = ok(commit(run, RunStep.SENTRY, snap, listOf("state" to "ran"), durationMs = 0)).run
        run = ok(commit(run, RunStep.LINKS, snap, durationMs = 0)).run
        run = ok(commit(run, RunStep.TOPOLOGIES, snap, durationMs = 0)).run
        run = ok(commit(run, RunStep.ALARMS, snap, durationMs = 0)).run
        run = ok(commit(run, RunStep.CONCLUDE, snap, reportId = "r1", durationMs = 0)).run
        assertEquals(RunStep.entries.toSet(), run.doneSteps().toSet(), "前置齐了以后 6 步都能完成：${run.doneSteps()}")

        val again = commit(run, RunStep.COMPONENTS, snap, listOf("ports" to "1"), durationMs = 0)
        val effect = ok(again).rerun
        assertFalse(effect.changed, "数据一字未变 ⇒ 不该清任何下游：$effect")
        assertEquals(emptyList<String>(), effect.cleared)
        assertTrue(effect.kept.containsAll(listOf("sentry", "conclude")), "两者都必须保留：$effect")
        assertEquals(RunStep.entries.toSet(), ok(again).run.doneSteps().toSet(), "保留 ⇒ 完成态还在")
    }

    @Test
    @DisplayName("★★ components 重跑、只改功率 ⇒ 清 conclude、保留 sentry（sentry 的投影没变）")
    fun rerunPowerOnlyClearsConclude() {
        
        val snap = snapshotOf()
        var run = runWith(snap)
        run = ok(commit(run, RunStep.COMPONENTS, snap, durationMs = 0)).run
        run = ok(commit(run, RunStep.SENTRY, snap, durationMs = 0)).run
        run = ok(commit(run, RunStep.CONCLUDE, snap, reportId = "r1", durationMs = 0)).run

        val changedSnap = snapshotOf(linkedMapOf("PORT-1-1-1" to port("PORT-1-1-1", power = -9.0)))
        val outcome = ok(commit(run, RunStep.COMPONENTS, changedSnap, durationMs = 0))
        assertEquals(listOf("conclude"), outcome.rerun.cleared, "功率变了 ⇒ conclude 的输入变了：${outcome.rerun}")
        assertTrue(outcome.rerun.kept.contains("sentry"), "哨兵要写哪些口没变 ⇒ 保留：${outcome.rerun}")
        assertTrue(outcome.rerun.changed)
        assertEquals(StepState.PENDING, outcome.run.stateOf(RunStep.CONCLUDE), "被清的步骤必须回到未完成")
        assertEquals(StepState.DONE, outcome.run.stateOf(RunStep.SENTRY), "保留的步骤仍是完成")
    }

    @Test
    @DisplayName("★★ components 重跑、哨兵配置变了 ⇒ sentry 与 conclude 一起清")
    fun rerunSentryConfigChangeClearsBoth() {
        
        var run = runWith(snapshotOf())
        run = ok(commit(run, RunStep.COMPONENTS, snapshotOf(), durationMs = 0)).run
        run = ok(commit(run, RunStep.SENTRY, snapshotOf(), durationMs = 0)).run
        run = ok(commit(run, RunStep.CONCLUDE, snapshotOf(), reportId = "r1", durationMs = 0)).run

        val noSentry = snapshotOf(linkedMapOf("PORT-1-1-1" to port("PORT-1-1-1", sentry = false)))
        val effect = ok(commit(run, RunStep.COMPONENTS, noSentry, durationMs = 0)).rerun
        assertTrue(effect.cleared.containsAll(listOf("sentry", "conclude")), "哨兵配置变了 ⇒ 两者都要清：$effect")
    }

    @Test
    @DisplayName("★ links 重跑：数据一致 ⇒ conclude 保留；links 变了 ⇒ conclude 清掉")
    fun rerunLinksAffectsOnlyConclude() {
        
        var run = runWith(snapshotOf())
        run = ok(commit(run, RunStep.COMPONENTS, snapshotOf(), durationMs = 0)).run
        run = ok(commit(run, RunStep.LINKS, snapshotOf(), durationMs = 0)).run
        run = ok(commit(run, RunStep.CONCLUDE, snapshotOf(), reportId = "r1", durationMs = 0)).run

        val same = ok(commit(run, RunStep.LINKS, snapshotOf(), durationMs = 0)).rerun
        assertFalse(same.changed, "links 数据没变 ⇒ 不清：$same")

        val withLink = snapshotOf().copy(
            crossLinks = listOf(
                com.oecm.southbound.model.CrossLink(
                    srcPort = "PORT-1-1-1", dstPort = "PORT-1-1-2",
                    crossMode = com.oecm.southbound.model.CrossMode.TWO_WAY,
                ),
            ),
        )
        val changed = ok(commit(run, RunStep.LINKS, withLink, durationMs = 0)).rerun
        assertEquals(listOf("conclude"), changed.cleared, "links 变了 ⇒ conclude 的输入变了：$changed")
        assertFalse(changed.cleared.contains("sentry"), "links 与哨兵无关，绝不能清它：$changed")
    }

    @Test
    @DisplayName("★ conclude 重跑 ⇒ cleared 恒空、只覆盖报告")
    fun rerunConcludeClearsNothing() {
        
        var run = runWith(snapshotOf())
        run = ok(commit(run, RunStep.COMPONENTS, snapshotOf(), durationMs = 0)).run
        run = ok(commit(run, RunStep.CONCLUDE, snapshotOf(), reportId = "r1", durationMs = 0)).run
        val outcome = ok(commit(run, RunStep.CONCLUDE, snapshotOf(), reportId = "r2", durationMs = 0))
        assertEquals(emptyList<String>(), outcome.rerun.cleared, "conclude 没有下游：${outcome.rerun}")
        assertFalse(outcome.rerun.changed)
        assertEquals("r2", outcome.run.reportId, "重跑 conclude 必须覆盖报告")
    }

    // ========================================================================
    // ③ 会话生命周期
    // ========================================================================

    @Test
    @DisplayName("★★ 同设备只允许一个未结束会话；丢弃后可再建")
    fun oneRunPerDevice() {
        val store = InspectionRunStore(Clock.fixed(t0, ZoneOffset.UTC))
        val first = store.create("DEV-1")
        assertNotNull(first)
        assertNull(store.create("DEV-1"), "同设备第二个会话必须被拒（409 run_in_progress 的依据）")
        assertNotNull(store.create("DEV-2"), "别的设备不受影响")

        assertEquals(InspectionRunStore.DiscardOutcome.DISCARDED, store.discard(first!!.runId))
        assertEquals(
            InspectionRunStore.DiscardOutcome.NOT_FOUND, store.discard("run-nope"),
            "不存在的会话丢弃返回 NOT_FOUND（404 的依据）",
        )
        assertNotNull(store.create("DEV-1"), "丢弃之后可以重新建")
    }

    @Test
    @DisplayName("★★ 空闲 30 分钟自动过期（只在访问时清，不起线程）")
    fun idleRunsExpire() {
        val clock = MutableClock(t0)
        val store = InspectionRunStore(clock, Duration.ofMinutes(30))
        val run = store.create("DEV-1")!!
        // ⚠️ 这 31 分钟里**一次都不访问**（访问会把计时往后推，那样测的就不是过期了）
        clock.now = t0.plus(Duration.ofMinutes(31))
        assertNull(store.get(run.runId), "空闲超时后必须查不到（31 分钟内没有任何访问）")
        assertEquals(0, store.size(clock.now))
    }

    @Test
    @DisplayName("★ 访问会刷新空闲计时（读一次就重置 30 分钟）")
    fun accessRefreshesIdleTimer() {
        val clock = MutableClock(t0)
        val store = InspectionRunStore(clock, Duration.ofMinutes(30))
        val run = store.create("DEV-1")!!
        repeat(5) { i ->
            clock.now = t0.plus(Duration.ofMinutes(20L * (i + 1)))
            assertNotNull(store.get(run.runId), "每次访问都应当把计时往后推（第 ${i + 1} 次访问）")
        }
    }

    @Test
    @DisplayName("★★ 重启后一律查不到（新 store 实例 = 新进程）")
    fun restartLosesSessions() {
        val clock = Clock.fixed(t0, ZoneOffset.UTC)
        val old = InspectionRunStore(clock)
        val run = old.create("DEV-1")!!
        val restarted = InspectionRunStore(clock)
        assertNull(restarted.get(run.runId), "重启后会话丢失是**刻意**的（半份数据跨重启没有意义）")
        assertEquals(
            InspectionRunStore.DiscardOutcome.NOT_FOUND, restarted.discard(run.runId),
            "DELETE 也要 404",
        )
        assertNotNull(restarted.create("DEV-1"), "重启后同设备可以重新建会话（不受旧会话影响）")
    }

    // ========================================================================
    // ④ 步骤词汇与前置（不造第二套名字）
    // ========================================================================

    @Test
    @DisplayName("★★ 六步的 wire 名与前 5 步的 InspectionPhase 逐字一致，第 6 步是 conclude")
    fun stepVocabularyMatchesPhases() {
        assertEquals(
            InspectionPhase.entries.map { it.wire } + "conclude",
            RunStep.entries.map { it.wire },
            "分步巡检与进度条必须用同一套词（不造第二套）",
        )
        assertEquals(
            listOf("components"),
            RunStep.SENTRY.prerequisites.map { it.wire },
            "sentry 只依赖 components（口清单只能来自本轮 components）",
        )
        assertEquals(
            listOf("components", "links", "topologies", "alarms"),
            RunStep.CONCLUDE.prerequisites.map { it.wire },
            "conclude 要 4 个取数步；sentry **可选**（没跑就按 snapshot 语义）",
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
        val src = java.io.File("src/main/kotlin/com/oecm/app/InspectionRuns.kt").readText()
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

    @Test
    @org.junit.jupiter.api.DisplayName("★★ 遗留会话可见、可逐出（否则同设备在空闲超时前谁也别想再建）")
    fun listAndEvictByDevice() {
        val store = InspectionRunStore()
        val a = store.create("oxc-a") ?: error("首建应当成功")
        org.junit.jupiter.api.Assertions.assertEquals(
            0, store.list("oxc-b").size, "别的设备不应看见这台会话",
        )
        val listed = store.list("oxc-a")
        org.junit.jupiter.api.Assertions.assertEquals(1, listed.size, "按设备列会话必须能看见它")
        org.junit.jupiter.api.Assertions.assertEquals(a.runId, listed.single().runId)
        org.junit.jupiter.api.Assertions.assertEquals(1, store.list().size, "不带设备 = 全部")

        org.junit.jupiter.api.Assertions.assertEquals(1, store.discardDevice("oxc-a").evicted, "逐出应返回 1")
        org.junit.jupiter.api.Assertions.assertEquals(0, store.list("oxc-a").size, "逐出后应看不见")
        org.junit.jupiter.api.Assertions.assertNull(store.get(a.runId), "逐出后按 runId 也取不到")
        // 逐出后必须能重新建（这正是运维要的效果）
        org.junit.jupiter.api.Assertions.assertNotNull(store.create("oxc-a"), "逐出后应能重建会话")
        org.junit.jupiter.api.Assertions.assertEquals(0, store.discardDevice("oxc-zzz").evicted, "没有会话时逐出返回 0")
    }

    @Test
    @DisplayName("★★ 同一会话不能被两步同时占用（并发执行会用旧快照覆盖前者）")
    fun stepRunIsExclusive() {
        val store = InspectionRunStore()
        val run = store.create("dev-x") ?: error("首建应当成功")
        assertTrue(store.tryBegin(run.runId), "第一次占用应当成功")
        assertFalse(store.tryBegin(run.runId), "同一会话的第二次执行必须被拒（否则整体覆盖写回）")
        store.end(run.runId)
        assertTrue(store.tryBegin(run.runId), "归还之后必须能再占用（否则会话永久卡死）")
        store.end(run.runId)
        assertFalse(store.isBusy(run.runId))
        assertFalse(store.isBusy("run-不存在"), "不相干的会话不应被视为 busy")
    }

    @Test
    @DisplayName("★★ 并发抢同一会话：**恰好一个**赢（其余必须被拒，不能都放行）")
    fun stepRunExclusiveUnderContention() {
        val store = InspectionRunStore()
        val run = store.create("dev-y") ?: error("首建应当成功")
        val threads = 16
        val winners = java.util.concurrent.atomic.AtomicInteger(0)
        val start = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.CountDownLatch(threads)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(threads)
        repeat(threads) {
            pool.submit {
                start.await()
                if (store.tryBegin(run.runId)) winners.incrementAndGet()
                done.countDown()
            }
        }
        start.countDown()
        check(done.await(10, java.util.concurrent.TimeUnit.SECONDS)) { "并发占用超时" }
        pool.shutdownNow()
        // 注意：赢家不归还 —— 这里要的正是"占用期间别人进不来"，归还语义由上一条用例覆盖。
        assertEquals(1, winners.get(), "同一时刻只能有一个执行者（多赢就意味着并发覆盖）")
    }

    @Test
    @DisplayName("★★ 执行中的会话默认不许丢弃/逐出（否则同设备能立刻再建会话 ⇒ 并发访问设备）")
    fun busyRunCannotBeDiscardedOrEvicted() {
        val store = InspectionRunStore()
        val run = store.create("dev-busy") ?: error("首建应当成功")
        assertTrue(store.tryBegin(run.runId), "先占用（模拟某一步正在执行）")

        // ① 按 runId 丢弃：必须被拒
        assertEquals(
            InspectionRunStore.DiscardOutcome.BUSY, store.discard(run.runId),
            "执行中的会话不得被丢弃：丢了会释放设备槽位，紧接着就能建新会话",
        )
        // ② 按设备逐出：也必须被拒（busy 计数为 1）
        val eviction = store.discardDevice("dev-busy")
        assertEquals(0, eviction.evicted, "执行中的会话不得被逐出")
        assertEquals(1, eviction.busy, "应当明确报出'因为它在执行而没逐出'")
        // ③ 会话还在
        assertNotNull(store.get(run.runId), "被拒之后会话必须原样还在")

        // ④ force = 明确放弃：允许，且会清掉占用（否则这台设备永远建不了新会话）
        assertEquals(
            InspectionRunStore.DiscardOutcome.DISCARDED, store.discard(run.runId, force = true),
            "force 是运维逃生口，语义是'明确放弃在飞的那一步'",
        )
        assertNull(store.get(run.runId), "force 之后记录应当消失（GET 404）")

        // ★★ 关键语义（审计第二轮追问的那条）：force **只放弃记录**，
        //    不释放**设备占用** —— 那一步可能仍在设备上跑，
        //    此时若能新建会话，就会出现两个步骤并发访问同一台设备。
        assertTrue(store.isBusy(run.runId), "force 之后占用仍在（直到那一步真的返回）")
        assertNull(
            store.create("dev-busy"),
            "旧步骤仍在执行时，同设备**不得**能建新会话（否则并发访问设备）",
        )

        // 那一步返回 ⇒ end() 释放占用 ⇒ 这时才允许重建
        store.end(run.runId)
        assertFalse(store.isBusy(run.runId))
        assertNotNull(store.create("dev-busy"), "占用释放之后必须能重建会话")
    }

    @Test
    @DisplayName("★★ 重跑上游不得误清下游：下游的输入在它**自己执行时**才成型")
    fun rerunUpstreamDoesNotClearDownstreamThatSawLaterData() {
        // 场景（审计第 4 轮发现）：components 先跑（那时 links 还是空）→ 再采 links →
        // conclude。若拿"components 执行时替 conclude 算的投影"当基线，
        // 重跑 components 就会用"空 vs 有"去比 ⇒ **误清一个并未受影响的结论**。
        val store = InspectionRunStore()
        val run = store.create("dev-proj") ?: error("首建应当成功")
        assertTrue(store.tryBegin(run.runId))

        fun snapshot(links: List<com.oecm.southbound.model.CrossLink>) = DeviceSnapshot(
            deviceRef = DeviceRef("dev-proj"),
            takenAt = java.time.Instant.parse("2026-11-03T00:00:00Z"),
            components = emptyList(),
            opticalPorts = emptyMap(),
            crossLinks = links,
            alarms = emptyList(),
        )

        val empty = snapshot(emptyList())
        val withLinks = snapshot(
            listOf(
                com.oecm.southbound.model.CrossLink(
                    srcPort = "PORT-1-1-1",
                    dstPort = "PORT-1-1-2",
                    crossMode = com.oecm.southbound.model.CrossMode.TWO_WAY,
                ),
            ),
        )

        var t = java.time.Instant.parse("2026-11-03T00:00:01Z")
        fun step(prev: InspectionRun, st: RunStep, snap: DeviceSnapshot): InspectionRun {
            t = t.plusSeconds(1)
            val out = RunLedger.commit(
                run = prev, step = st, merged = snap,
                summary = emptyList(), durationMs = 1, now = t,
            )
            check(out is StepOutcome.Ok) { "本步应当成功：$out" }
            return out.run
        }

        var cur = step(run, RunStep.COMPONENTS, empty)   // ① 下游数据尚未采集
        cur = step(cur, RunStep.LINKS, withLinks)        // ② links 到位
        cur = step(cur, RunStep.CONCLUDE, withLinks)     // ③ 出结论
        assertEquals(StepState.DONE, cur.stateOf(RunStep.CONCLUDE))

        // ④ 重跑 components，数据未变。⚠️ 传的必须是**累积后的**快照：
        //    真实流程里 components 的数据是并进当前快照的（links/topologies 不会被丢掉），
        //    这里若图省事传 `empty`，等于假装"links 也没了" —— 那 concl 被清是**正确**行为。
        val after = step(cur, RunStep.COMPONENTS, withLinks)
        assertEquals(
            StepState.DONE, after.stateOf(RunStep.CONCLUDE),
            "重跑 components 且数据未变时，conclude 必须保留（基线应当是 conclude 自己执行时的输入）",
        )
    }
}
