/*
 * OECM — engine (test)
 * 检查引擎的编排契约：一次快照 / 失败隔离 / notRun 四分类 / 不判定业务语义
 *
 * ============================================================================
 * 【本文件要钉死的两条边界（都是"错了也不会报错"的类型）】
 *
 *  1. **"跑了但结论是 SKIPPED" ≠ "没跑"**。
 *     检查项返回 `Report`，其中每条 `CheckResult` 有自己的状态（含 SKIPPED_ROLE /
 *     SKIPPED_IDLE_CROSS）。只要产出了结果，本项就**算跑了**，必须进 reports。
 *     若把它算成 notRun，报告会"少一项"——而 §2 的 ST1-4 正是这种形态：
 *     它们会从报告里整条消失，运维只看到"少了四项"，原因无处可查。
 *
 *  2. **失败隔离 ≠ 静默**。
 *     一项抛异常只影响它自己（§6.3「一个坏 jar 不拖垮核心」的同类立场），
 *     但它必须以 FAILED + detail 出现在 notRun 里。隔离是为了让整轮巡检不被
 *     一个缺陷作废，不是为了把缺陷藏起来。
 *
 * ⚠️ 本文件全部用**假快照**驱动：不需要设备、不需要 SSH、不需要会话
 *    （这正是 [SnapshotLoader] 抽出来的理由）。真实取数链路由
 *    `NetconfSnapshotLoaderTest` 用 mock-device 覆盖。
 * ============================================================================
 */
package com.oecm.engine

import com.oecm.plugin.CheckConfigView
import com.oecm.plugin.CheckContext
import com.oecm.plugin.CheckItem
import com.oecm.plugin.CoreContext
import com.oecm.plugin.PluginDescriptor
import com.oecm.plugin.Report
import com.oecm.southbound.model.CheckResult
import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.model.Component
import com.oecm.southbound.model.ComponentType
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.DeviceSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicReference

class CheckEngineTest {
    private val device = DeviceRef("OXC-1")

    private val clock = Clock.fixed(Instant.parse("2024-06-01T00:00:00Z"), ZoneOffset.UTC)

    // ========================================================================
    // 一、一次快照、评估全部检查项（§2 / §4.8：禁止逐口 RPC）
    // ========================================================================

    @Test
    @DisplayName("★ 一次巡检只取**一次**快照，全部检查项共用它（禁止逐口 RPC 的编排层保证）")
    fun oneSnapshotServesAllChecks(): Unit =
        runBlocking {
            val fixture = fakeSnapshot()
            val loader = FakeLoader(fixture)
            val engine = CheckEngineImpl(loader, clock)

            val checks =
                listOf(
                    run("1", FakeItem("1", results = listOf(pass("1", "A")))),
                    run("2", FakeItem("2", results = listOf(pass("2", "B")))),
                    run("3", FakeItem("3", results = listOf(pass("3", "C")))),
                )

            val report = engine.inspect(device, checks)

            assertEquals(1, loader.calls, "三次 RPC 之外任何额外的取数都会退化成 §4.8 的逐口路径")
            assertEquals(device, loader.requestedDevices.single())
            assertEquals(listOf("1", "2", "3"), report.reports.map { it.checkId })
            assertEquals(emptyList<InspectionReport.NotRun>(), report.notRun)
            assertEquals(clock.instant(), report.startedAt, "报告起始时刻必须来自注入时钟")
        }

    @Test
    @DisplayName("检查项拿到的是**同一份**快照对象与它自己的配置节（引擎不改写、不合并）")
    fun eachCheckSeesTheSameSnapshotAndItsOwnConfig(): Unit =
        runBlocking {
            val fixture = fakeSnapshot()
            val seen = mutableListOf<Pair<DeviceSnapshot, CheckConfigView>>()
            val engine = CheckEngineImpl(FakeLoader(fixture), clock)

            val cfgA = FakeConfig(mapOf("threshold" to "1"))
            val cfgB = FakeConfig(mapOf("threshold" to "2"))
            val checks =
                listOf(
                    run("A", FakeItem("A", observer = { ctx -> seen += ctx.snapshot to ctx.config }), config = cfgA),
                    run("B", FakeItem("B", observer = { ctx -> seen += ctx.snapshot to ctx.config }), config = cfgB),
                )

            engine.inspect(device, checks)

            assertEquals(2, seen.size)
            assertSame(fixture, seen[0].first, "两个检查项必须看到同一个快照对象（一次取数）")
            assertSame(fixture, seen[1].first)
            assertSame(cfgA, seen[0].second, "配置必须是**本项**的那一节")
            assertSame(cfgB, seen[1].second)
        }

    // ========================================================================
    // 二、失败隔离（§6.3 的同类立场）
    // ========================================================================

    @Test
    @DisplayName("★ 失败隔离：一项抛异常只让它自己进 notRun(FAILED)，其余照常跑出结果")
    fun failingCheckIsIsolatedAndReported(): Unit =
        runBlocking {
            val engine = CheckEngineImpl(FakeLoader(fakeSnapshot()), clock)
            val checks =
                listOf(
                    run("1", FakeItem("1", results = listOf(pass("1", "A")))),
                    run("2", FakeItem("2", error = IllegalStateException("模拟：检查项 2 崩了"))),
                    run("3", FakeItem("3", results = listOf(pass("3", "C")))),
                )

            val report = engine.inspect(device, checks)

            assertEquals(listOf("1", "3"), report.reports.map { it.checkId }, "其余检查项必须照常产出结论")
            val notRun = report.notRun.single()
            assertEquals("2", notRun.checkId)
            assertEquals(InspectionReport.NotRunReason.FAILED, notRun.reason)
            assertNotNull(notRun.detail, "失败必须带 detail —— 只写'失败了'等于让运维从零开始查")
            assertTrue(
                notRun.detail!!.contains("java.lang.IllegalStateException"),
                "detail 必须带异常类型：${notRun.detail}",
            )
            assertTrue(notRun.detail!!.contains("检查项 2 崩了"), "detail 必须带异常消息：${notRun.detail}")
        }

    @Test
    @DisplayName("多个检查项同时失败：每一处都单独记录，且不影响成功的那些")
    fun multipleFailuresAreAllReported(): Unit =
        runBlocking {
            val engine = CheckEngineImpl(FakeLoader(fakeSnapshot()), clock)
            val checks =
                listOf(
                    run("1", FakeItem("1", error = RuntimeException("一"))),
                    run("2", FakeItem("2", results = listOf(pass("2", "B")))),
                    run("3", FakeItem("3", error = RuntimeException("三"))),
                )

            val report = engine.inspect(device, checks)

            assertEquals(listOf("2"), report.reports.map { it.checkId })
            assertEquals(listOf("1", "3"), report.notRun.map { it.checkId })
            assertTrue(report.notRun.all { it.reason == InspectionReport.NotRunReason.FAILED })
        }

    @Test
    @DisplayName("★ 协程取消**不得**被当成'这一项失败'：必须向上传播（否则 shutdown 会挂住）")
    fun cancellationPropagatesInsteadOfBeingSwallowed(): Unit =
        runBlocking {
            // 与 session 模块的同款断言口径：用**真取消**（子协程 + cancelAndJoin）验证，
            // 而不是"手动抛一个 CancellationException"——后者证明不了协程语义真的没被破坏。
            val entered = CompletableDeferred<Unit>()
            val item =
                FakeItem(
                    "1",
                    suspendBody = {
                        entered.complete(Unit)
                        CompletableDeferred<Unit>().await() // 一直挂着，直到被取消
                        Report("1", emptyList()) // 不会到达：取消在 await 处抛出
                    },
                )
            val engine = CheckEngineImpl(FakeLoader(fakeSnapshot()), clock)
            val observed = AtomicReference<Throwable?>()

            val job =
                launch(Dispatchers.Default) {
                    try {
                        engine.inspect(device, listOf(run("1", item)))
                    } catch (e: Throwable) {
                        observed.set(e)
                    }
                }
            entered.await() // 确定已经进入检查项，再取消（不靠 sleep 猜时序）
            job.cancelAndJoin()

            assertTrue(
                observed.get() is CancellationException,
                "取消必须继续以 CancellationException 抛出；若被吞成 notRun/FAILED，此处会看到 null 或包装后的异常：" +
                    "实际=${observed.get()}",
            )
        }

    // ========================================================================
    // 三、notRun 四分类（各一条）
    // ========================================================================

    @Test
    @DisplayName("① DISABLED_BY_CONFIG：配置关掉的项不执行，且报告里写明是运维的选择")
    fun disabledByConfig(): Unit =
        runBlocking {
            val item = FakeItem("8", results = listOf(pass("8", "不该跑")))
            val engine = CheckEngineImpl(FakeLoader(fakeSnapshot()), clock)

            val report = engine.inspect(device, listOf(run("8", item, enabled = false)))

            assertEquals(0, item.runCount, "被配置关掉的项**不得执行**")
            assertEquals(emptyList<Report>(), report.reports)
            val notRun = report.notRun.single()
            assertEquals(InspectionReport.NotRunReason.DISABLED_BY_CONFIG, notRun.reason)
            assertTrue(notRun.detail!!.contains("配置"), "应说明这是配置选择而不是缺失：${notRun.detail}")
        }

    @Test
    @DisplayName("② NO_IMPLEMENTATION：没有插件提供这一项（占位项，且**不执行**）")
    fun noImplementation(): Unit =
        runBlocking {
            val engine = CheckEngineImpl(FakeLoader(fakeSnapshot()), clock)

            val report = engine.inspect(device, listOf(unimplementedCheck("6", FakeConfig())))

            assertEquals(emptyList<Report>(), report.reports)
            val notRun = report.notRun.single()
            assertEquals("6", notRun.checkId)
            assertEquals(InspectionReport.NotRunReason.NO_IMPLEMENTATION, notRun.reason)
            assertTrue(
                notRun.detail!!.contains("没有任何插件提供"),
                "应说清处置是'补插件'而不是'查缺陷'：${notRun.detail}",
            )
        }

    @Test
    @DisplayName("② 之二：检查项自报未实现（抛 CheckNotImplementedException）→ NO_IMPLEMENTATION，不是 FAILED")
    fun checkReportingItselfUnimplementedIsNotAFailure(): Unit =
        runBlocking {
            val engine = CheckEngineImpl(FakeLoader(fakeSnapshot()), clock)
            val item = FakeItem("6", error = CheckNotImplementedException("本项尚无实现"))

            val report = engine.inspect(device, listOf(run("6", item)))

            assertEquals(
                InspectionReport.NotRunReason.NO_IMPLEMENTATION,
                report.notRun.single().reason,
                "把'没有实现'误报成'执行失败'会让运维去查一个不存在的缺陷",
            )
        }

    @Test
    @DisplayName("③ FAILED：执行中抛异常（见失败隔离用例；此处补一条'失败也带 checkId'的对照）")
    fun failed(): Unit =
        runBlocking {
            val engine = CheckEngineImpl(FakeLoader(fakeSnapshot()), clock)
            val report = engine.inspect(device, listOf(run("3", FakeItem("3", error = RuntimeException("boom")))))

            val notRun = report.notRun.single()
            assertEquals("3", notRun.checkId, "失败项必须能定位到是**哪一项**")
            assertEquals(InspectionReport.NotRunReason.FAILED, notRun.reason)
        }

    @Test
    @DisplayName("④ SKIPPED_BY_ITEM：检查项跑了但产出 0 条结果（= 它判定'本设备不适用'）")
    fun skippedByItem(): Unit =
        runBlocking {
            val engine = CheckEngineImpl(FakeLoader(fakeSnapshot()), clock)
            val item = FakeItem("5", results = emptyList())

            val report = engine.inspect(device, listOf(run("5", item)))

            assertEquals(1, item.runCount, "它是**跑过**的（只是没产出结论）")
            assertEquals(emptyList<Report>(), report.reports)
            val notRun = report.notRun.single()
            assertEquals(InspectionReport.NotRunReason.SKIPPED_BY_ITEM, notRun.reason)
            assertTrue(notRun.detail!!.contains("0 条结果"), "应说明判定依据是'空结果集'：${notRun.detail}")
        }

    // ========================================================================
    // 四、★ 最关键的一条边界：跑了但结论是 SKIPPED ≠ 没跑
    // ========================================================================

    @Test
    @DisplayName("★★ 检查项跑了且结论全是 SKIPPED_* → 仍在 reports 里，**不得**被算成 notRun")
    fun checkThatRanWithSkipConclusionsIsNotNotRun(): Unit =
        runBlocking {
            // §2 的 ST1-4 正是这种形态：检查项 3 对它们给出 SKIPPED_ROLE（而不是"没跑"）。
            val skippedResults =
                listOf(
                    CheckResult("3", "PORT-1-11-ST1", CheckStatus.SKIPPED_ROLE, detail = "角色 ST1 不在本项范围内"),
                    CheckResult("3", "PORT-1-11-ST2", CheckStatus.SKIPPED_ROLE, detail = "角色 ST2 不在本项范围内"),
                    CheckResult("3", "PORT-1-1-1", CheckStatus.PASS, expected = "== -60.0 dBm", actual = "-60.0 dBm"),
                )
            val item = FakeItem("3", results = skippedResults)
            val engine = CheckEngineImpl(FakeLoader(fakeSnapshot()), clock)

            val report = engine.inspect(device, listOf(run("3", item)))

            assertEquals(
                listOf("3"),
                report.reports.map { it.checkId },
                "产出了结果的检查项必须在 reports 里 —— 把 SKIPPED_* 当'没跑'会让 ST1-4 从报告里消失",
            )
            assertTrue(
                report.notRun.none { it.checkId == "3" },
                "notRun 里不得出现它：${report.notRun}",
            )
            assertEquals(
                skippedResults,
                report.reports.single().results,
                "引擎必须**原样**带回检查项的结果（含 SKIPPED_* 明细），不得过滤或改写状态",
            )
        }

    @Test
    @DisplayName("★ 每个计划条目要么在 reports、要么在 notRun（不得静默缺项）")
    fun everyPlannedCheckAppearsExactlyOnce(): Unit =
        runBlocking {
            val engine = CheckEngineImpl(FakeLoader(fakeSnapshot()), clock)
            val checks =
                listOf(
                    run("1", FakeItem("1", results = listOf(pass("1", "A")))),
                    run("2", FakeItem("2", error = RuntimeException("崩"))),
                    run("3", FakeItem("3", results = listOf(skip("3", "S")))),
                    run("4", FakeItem("4", results = emptyList())),
                    run("5", FakeItem("5", results = listOf(pass("5", "E"))), enabled = false),
                    unimplementedCheck("6", FakeConfig()),
                )

            val report = engine.inspect(device, checks)

            val appeared = report.reports.map { it.checkId } + report.notRun.map { it.checkId }
            assertEquals(
                checks.map { it.checkId }.sorted(),
                appeared.sorted(),
                "六项计划必须一一对应（既不缺项也不重复）：reports=${report.reports.map { it.checkId }}，" +
                    "notRun=${report.notRun.map { it.checkId to it.reason }}",
            )
            assertEquals(listOf("1", "3"), report.reports.map { it.checkId })
            assertEquals(
                listOf(
                    "2" to InspectionReport.NotRunReason.FAILED,
                    "4" to InspectionReport.NotRunReason.SKIPPED_BY_ITEM,
                    "5" to InspectionReport.NotRunReason.DISABLED_BY_CONFIG,
                    "6" to InspectionReport.NotRunReason.NO_IMPLEMENTATION,
                ),
                report.notRun.map { it.checkId to it.reason },
                "notRun 必须保持计划顺序，且四分类各就各位",
            )
        }

    // ========================================================================
    // 五、不判定业务语义（引擎只编排）
    // ========================================================================

    @Test
    @DisplayName("★ 引擎不改写结论：PASS/FAIL/SKIPPED/DATA_MISSING 原样进报告（判据只在插件里）")
    fun engineDoesNotInterpretResults(): Unit =
        runBlocking {
            val mixed =
                listOf(
                    CheckResult("3", "P1", CheckStatus.PASS),
                    CheckResult("3", "P2", CheckStatus.FAIL, expected = "== -60.0 dBm", actual = "-12.0 dBm"),
                    CheckResult("3", "P3", CheckStatus.DATA_MISSING),
                    CheckResult("3", "P4", CheckStatus.SKIPPED_IDLE_CROSS),
                )
            val engine = CheckEngineImpl(FakeLoader(fakeSnapshot()), clock)

            val report = engine.inspect(device, listOf(run("3", FakeItem("3", results = mixed))))

            assertEquals(mixed, report.reports.single().results, "引擎不得过滤/排序/改写任何一条结论")
            assertEquals("3", report.reports.single().checkId)
        }

    // ========================================================================
    // 六、快照取不到时的立场（不产出报告）
    // ========================================================================

    @Test
    @DisplayName("★ 快照取不到 → 异常原样上抛，**不产出报告**（尤其不得把'交叉数据不可用'降级成普通条目）")
    fun snapshotFailurePropagatesInsteadOfProducingAReport(): Unit =
        runBlocking {
            val boom = CrossLinksUnavailableException("模拟：交叉数据取不到")
            val engine = CheckEngineImpl(FakeLoader(fakeSnapshot(), error = boom), clock)
            val item = FakeItem("3", results = listOf(pass("3", "A")))

            val thrown =
                assertThrows(CrossLinksUnavailableException::class.java) {
                    runBlocking { engine.inspect(device, listOf(run("3", item))) }
                }
            assertSame(boom, thrown, "异常必须原样上抛：调用方要靠它区分'无法产出结论'与'跑了但某项失败'")
            assertEquals(0, item.runCount, "没有快照就不得执行任何检查项")
        }

    // ========================================================================
    // 七、占位检查项本身（防御性）
    // ========================================================================

    @Test
    @DisplayName("占位检查项被直接 run 时抛 CheckNotImplementedException（不产出空报告）")
    fun unimplementedItemRefusesToRun(): Unit =
        runBlocking {
            val item = UnimplementedCheckItem("6")
            assertEquals("6", item.id)
            val ctx =
                object : CheckContext {
                    override val snapshot = fakeSnapshot()
                    override val config: CheckConfigView = FakeConfig()
                    override val clock: Clock = this@CheckEngineTest.clock
                }
            val thrown =
                assertThrows(CheckNotImplementedException::class.java) {
                    runBlocking { item.run(ctx) }
                }
            assertTrue(thrown.message!!.contains("没有任何插件提供实现"), thrown.message!!)
        }

    @Test
    @DisplayName("unimplementedCheck 构造的计划条目 id / 配置 / 开关如实带出")
    fun unimplementedCheckCarriesPlanFields() {
        val cfg = FakeConfig(mapOf("k" to "v"))
        val plan = unimplementedCheck("6", cfg, enabled = false)

        assertEquals("6", plan.checkId)
        assertEquals("6", plan.item.id)
        assertSame(cfg, plan.config)
        assertEquals(false, plan.enabled)
    }

    // ========================================================================
    // 测试替身与夹具
    // ========================================================================

    private fun fakeSnapshot(): DeviceSnapshot =
        DeviceSnapshot(
            deviceRef = device,
            takenAt = clock.instant(),
            components =
                listOf(
                    Component(name = "OCS-1-1", description = "P1OM256", type = ComponentType.OCS, operStatus = null),
                    Component(name = "PORT-1-1-1", description = null, type = ComponentType.PORT, operStatus = null),
                ),
            opticalPorts = emptyMap(),
            crossLinks = emptyList(),
            alarms = emptyList(),
        )

    private fun pass(
        checkId: String,
        subject: String,
    ) = CheckResult(checkId, subject, CheckStatus.PASS)

    private fun skip(
        checkId: String,
        subject: String,
    ) = CheckResult(checkId, subject, CheckStatus.SKIPPED_ROLE, detail = "按角色跳过")

    private fun run(
        checkId: String,
        item: CheckItem,
        enabled: Boolean = true,
        config: CheckConfigView = FakeConfig(),
    ): CheckRun = CheckRun(checkId, item, config, enabled)

    /** 假快照来源：记录调用次数与设备（用来钉"一次巡检只取一次快照"）。 */
    private class FakeLoader(
        private val snapshot: DeviceSnapshot,
        private val error: Throwable? = null,
    ) : SnapshotLoader {
        var calls: Int = 0
            private set
        val requestedDevices: MutableList<DeviceRef> = mutableListOf()

        override suspend fun load(device: DeviceRef): DeviceSnapshot {
            calls++
            requestedDevices += device
            error?.let { throw it }
            return snapshot
        }
    }

    /** 假检查项：可返回结果、可抛异常、可记录被调次数、可观察拿到的上下文。 */
    private class FakeItem(
        override val id: String,
        private val results: List<CheckResult> = emptyList(),
        private val error: Throwable? = null,
        private val observer: (CheckContext) -> Unit = {},
        /** 挂起型行为（取消用例需要"跑到一半被取消"这个真实场景）。 */
        private val suspendBody: (suspend () -> Report)? = null,
    ) : CheckItem {
        override val interval: Duration = Duration.ofMinutes(5)

        override val descriptor: PluginDescriptor = PluginDescriptor("test.fake-$id", "1.0.0")

        var runCount: Int = 0
            private set

        override fun onLoad(ctx: CoreContext) = Unit

        override fun onStart() = Unit

        override fun onStop() = Unit

        override fun onUnload() = Unit

        override suspend fun run(ctx: CheckContext): Report {
            runCount++
            observer(ctx)
            suspendBody?.let { return it() }
            error?.let { throw it }
            return Report(id, results)
        }
    }

    /** 假配置视图：引擎只负责把它原样交给检查项，故它只要是个对象即可。 */
    private class FakeConfig(
        private val node: Map<String, Any?> = emptyMap(),
    ) : CheckConfigView {
        override fun get(key: String): String? = node[key]?.toString()

        override fun getList(key: String): List<String> = (node[key] as? List<*>)?.map { it.toString() } ?: emptyList()

        override fun raw(): Map<String, Any?> = node
    }
}
