/*
 * OECM — engine (test)
 * 展示文本契约：**报告 detail（及其它给运维看的文本）是纯文本**，不含 markdown 记号
 *
 * ============================================================================
 * 【为什么需要这条守卫】
 *
 * 用户在面板与 CLI 里看到过字面的 `**`：那些记号本该是"强调"，结果成了噪音
 * （三个消费端 —— CLI / JSON / GUI —— 不会都自带 markdown 渲染器，也不该要求它们自带）。
 * 契约写在 [DisplayText] 的文件头（含"要强调怎么办"），本文件把它**钉成会红的断言**：
 *
 *  ① **检查器自身有效**：造带记号的结果 ⇒ 必须被点名（"检查工具也要被验证"）；
 *  ② **不误报领域记号**：`SKIPPED_*` / `PORT-*` / `#8` / 列表项 / `_` 都不是记号
 *     （误报会让人去改**不是记号**的东西）；
 *  ③ **引擎自己写的每一段展示文本都要扫**：四类 notRun 的 `meaning`/`owner`、
 *     以及一次真实巡检产出的**每条结果的展示字段**（覆盖全部 8 种状态）。
 *
 * ⚠️ 取数失败那几条"拒绝产出"的长说明在 `NetconfSnapshotLoaderTest` 的四个用例里顺带守
 *    （那儿才有真实失败路径的夹具）——见那四个用例末尾的 `DisplayText.assertClean`。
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
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.DeviceSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class DisplayTextTest {
    private val device = DeviceRef("OXC-1")
    private val clock = Clock.fixed(Instant.parse("2024-06-01T00:00:00Z"), ZoneOffset.UTC)

    // ========================================================================
    // 一、检查器自身有效
    // ========================================================================

    @Test
    @DisplayName("★ 检查器有牙：`**` / 反引号 / 链接 / 行首标题都要被抓")
    fun `checker catches markers`() {
        val dirty =
            listOf(
                "本次**没有执行**（§2 的 #8/#9 默认如此）",
                "先执行 `check run`",
                "见 [文档](https://example.invalid/doc)",
                "# 标题行",
                "看 *这一段* 强调",
            )
        dirty.forEach { text ->
            assertFalse(DisplayText.isClean(text), "应被抓：$text")
        }
        assertEquals(2, DisplayText.violations(dirty[0]).size, "一开一闭各算一处：${DisplayText.violations(dirty[0])}")
    }

    @Test
    @DisplayName("★ 检查器**不误报**领域记号：SKIPPED_* / PORT-* / #8 / 列表项 / 列对齐空格")
    fun `checker allows domain notation`() {
        // ⚠️ 这张表与 plugin-checkitem 的 `DisplayTextContractTest` **逐条一致**：
        //    两份定义（engine / 插件侧副本）若悄悄分叉，两边都会红。
        val allowed =
            listOf(
                "不得读成跳过（不是 SKIPPED_*——本项评估了）",
                "候选集是全部的 PORT-* 口",
                "§2 的 #8/#9 默认如此",
                "  - 列表项（CLI 就是这么缩进的）",
                "判据 kind=equals_when_idle（下划线不是强调）",
                "设备      : PORT1（列对齐用的连续空格）",
                "hostKey.fingerprints=SHA256:abc",
                "文本里一个 * 星号单独出现",
            )
        allowed.forEach { text ->
            assertTrue(DisplayText.isClean(text), "不该被判成记号：$text ⇒ ${DisplayText.violations(text)}")
        }
    }

    @Test
    @DisplayName("★ 逐条结果检查会点名**字段**与主体（便于定位是哪一项哪条）")
    fun `violationsOf names field and subject`() {
        val results =
            listOf(
                CheckResult("3", "PORT-1-1-1", CheckStatus.PASS, detail = "本次**没有执行**"),
                CheckResult("11", "PORT-1-9-9", CheckStatus.OBSERVED, actual = "值", detail = "先执行 `check run`"),
                CheckResult("5", "PORT-1-11-ST1", CheckStatus.PASS, expected = "> 0 mA", actual = "5.3 mA"),
            )
        val bad = DisplayText.violationsOf(results)
        val flagged = bad.map { it.substringBefore(":") }.distinct()
        assertEquals(2, flagged.size, "两条脏的、一条干净的：$bad")
        assertTrue(flagged.any { it.endsWith("PORT-1-1-1") }, "$bad")
        assertTrue(flagged.any { it.endsWith("PORT-1-9-9") }, "$bad")
    }

    // ========================================================================
    // 二、引擎自己写的展示文本
    // ========================================================================

    @Test
    @DisplayName("★ 四类 notRun 的 meaning 与 owner 都是纯文本（它们直接进 API/CLI）")
    fun `not run reasons are plain text`() {
        InspectionReport.NotRunReason.entries.forEach { reason ->
            assertTrue(DisplayText.isClean(reason.meaning), "${reason.name}.meaning 含记号：${reason.meaning}")
            assertTrue(DisplayText.isClean(reason.owner), "${reason.name}.owner 含记号：${reason.owner}")
        }
    }

    @Test
    @DisplayName("★★ 一次真实巡检：**每条结果的展示字段** + notRun 文本都不含记号（覆盖全部 8 种状态）")
    fun `a real inspection produces plain text only`() {
        val statuses =
            listOf(
                CheckResult("3", "PORT-1-1-1", CheckStatus.PASS, expected = "!= -60.0 dBm", actual = "5.4 dBm"),
                CheckResult(
                    "3",
                    "PORT-1-1-2",
                    CheckStatus.FAIL,
                    expected = "!= -60.0 dBm",
                    actual = "-60.0 dBm",
                    detail = "布纤登记=在登记中",
                ),
                // ⚠️ #11 的观测取值在用户裁决后只剩两个（IN_REGISTRY / NOT_IN_REGISTRY）：
                //    旧的五个复合形态（PATCHED_* / UNPATCHED*）已随「只按本项自己的数据源判」删除。
                //    两条都要有——OBSERVED 是"在布纤登记里"（在范围内，仅观测），
                //    SKIPPED_UNUSED 是"不在登记里"（范围跳过；取值同样是 NOT_IN_REGISTRY）。
                CheckResult(
                    "11",
                    "PORT-1-1-1",
                    CheckStatus.OBSERVED,
                    actual = "IN_REGISTRY",
                    detail = "有布纤登记（在 topologies 中）：已在用",
                ),
                CheckResult(
                    "11",
                    "PORT-1-1-3",
                    CheckStatus.SKIPPED_UNUSED,
                    actual = "NOT_IN_REGISTRY",
                    detail = "不在布纤登记中 ⇒ 真·空口，本项范围不覆盖它",
                ),
                CheckResult("3", "PORT-1-11-ST1", CheckStatus.SKIPPED_ROLE, detail = "配置声明本项对该口不适用"),
                CheckResult("4", "PORT-1-1-255", CheckStatus.SKIPPED_IDLE_CROSS, detail = "交叉活跃 → 跳过无光判据"),
                CheckResult("9", "PORT-1-1-4", CheckStatus.PENDING_CONVERGENCE, detail = "交叉作业后的收敛过渡期"),
                CheckResult("11", "PORT-1-1-5", CheckStatus.DATA_MISSING, detail = "叶本次未返回"),
            )
        val items =
            listOf(
                CheckRun("3", FakeItem("3", results = statuses), FakeConfig()),
                CheckRun("4", FakeItem("4", error = IllegalStateException("模拟：插件内部错误")), FakeConfig()),
                CheckRun("8", FakeItem("8", results = emptyList()), FakeConfig(), enabled = false),
                CheckRun("7", FakeItem("7", error = CheckNotImplementedException("7")), FakeConfig()),
                CheckRun("9", FakeItem("9", results = emptyList()), FakeConfig()),
            )

        val report =
            runBlocking {
                CheckEngineImpl(FakeLoader(snapshot()), clock).inspect(device, items)
            }

        // ① 每条结果的展示字段
        val allResults = report.reports.flatMap { it.results }
        // ⚠️ 8 种 = `CheckStatus` 里除 DISABLED 之外的全部取值（DISABLED 只由"配置关闭"产生，
        //    不该出现在结果里）。原先夹具只摆了 7 种（那时 #11 的"没登记"档还是 OBSERVED），
        //    本笔按用户裁决补上 SKIPPED_UNUSED —— 少任何一种状态的文案，这条守卫就漏一块，
        //    故这里从"多数"改成**全覆盖**断言。
        val covered = allResults.map { it.status }.toSet()
        assertEquals(
            CheckStatus.entries.toSet() - CheckStatus.DISABLED,
            covered,
            "夹具应覆盖全部 8 种可出现的状态（少一种就漏一块文案）：$covered",
        )
        val bad = DisplayText.violationsOf(allResults)
        assertTrue(bad.isEmpty(), "结果里的展示字段含记号：$bad")

        // ② notRun 的四类文本（含引擎替检查项写下的 detail）
        assertTrue(report.notRun.size >= 4, "四类 notRun 都该出现：${report.notRun.map { it.reason }}")
        report.notRun.forEach { n ->
            assertTrue(
                DisplayText.isClean(n.detail ?: ""),
                "notRun(${n.checkId}, ${n.reason}) 的 detail 含记号：${n.detail}",
            )
            assertTrue(DisplayText.isClean(n.reason.meaning), "${n.reason}.meaning 含记号")
            assertTrue(DisplayText.isClean(n.reason.owner), "${n.reason}.owner 含记号")
        }
    }

    // ========================================================================
    // 夹具（本文件自带：引擎的展示文本与"谁来跑"无关，不需要复用别的文件的假件）
    // ========================================================================

    private fun snapshot(): DeviceSnapshot =
        DeviceSnapshot(
            deviceRef = device,
            takenAt = clock.instant(),
            components = emptyList(),
            opticalPorts = emptyMap(),
            crossLinks = emptyList(),
            alarms = emptyList(),
        )

    /** 引擎只把它原样交给检查项，故它只要是个对象即可。 */
    private class FakeConfig : CheckConfigView {
        override fun get(key: String): String? = null

        override fun getList(key: String): List<String> = emptyList()

        override fun raw(): Map<String, Any?> = emptyMap()
    }

    private class FakeLoader(
        private val snapshot: DeviceSnapshot,
    ) : SnapshotLoader {
        override suspend fun load(device: DeviceRef): DeviceSnapshot = snapshot
    }

    private class FakeItem(
        override val id: String,
        private val results: List<CheckResult> = emptyList(),
        private val error: Throwable? = null,
    ) : CheckItem {
        override val interval: Duration = Duration.ofMinutes(5)
        override val descriptor: PluginDescriptor = PluginDescriptor("test.fake-$id", "1.0.0")

        override fun onLoad(ctx: CoreContext) = Unit

        override fun onStart() = Unit

        override fun onStop() = Unit

        override fun onUnload() = Unit

        override suspend fun run(ctx: CheckContext): Report {
            error?.let { throw it }
            return Report(id, results)
        }
    }
}
