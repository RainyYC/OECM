package com.oecm.app

import com.oecm.plugin.Capability
import com.oecm.plugin.PluginState
import com.oecm.plugin.PluginStatus
import com.oecm.plugin.loader.CapabilityRegistration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Path

/**
 * `plugins list` 的输出格式。
 *
 * ⚠️ 为什么要为"打印格式"写断言：
 *    这条命令是运维判断"插件到底装上没有"的**唯一**手段（Web 在 P6）。
 *    格式自由发挥的后果是脚本没法 grep、人看不出差别：
 *    `BLOCKED`（等依赖，可自愈）与 `DISABLED`（要人工修）在输出上必须一眼可分，
 *    且**必须带原因**——只打一个状态名等于把排查成本推回给运维。
 */
class PluginListRendererTest {
    private val dir = Path.of("/opt/oecm/plugins")

    @Test
    @DisplayName("空目录：给出汇总与下一步（而不是一片空白）")
    fun `空目录输出`() {
        val text = PluginListRenderer.render(emptyList(), dir)
        assertTrue(text.startsWith("PLUGINS dir="), text)
        assertTrue(text.contains("total=0"), text)
        assertTrue(text.contains("没有发现插件"), text)
        assertTrue(text.contains(dir.toAbsolutePath().toString()), "要告诉运维往哪个目录放 jar：$text")
    }

    @Test
    @DisplayName("★ 三种状态的汇总计数与逐行明细；BLOCKED/DISABLED 必须带原因")
    fun `状态与原因`() {
        val statuses =
            listOf(
                PluginStatus("demo.checkitem", PluginState.STARTED),
                PluginStatus(
                    "cross.consumer",
                    PluginState.BLOCKED,
                    "requires capability 'cross-management@1.x'：当前没有提供方",
                ),
                PluginStatus("bad.jar", PluginState.DISABLED, "spiVersion 不兼容：声明 2.0.0，核心 1.0.0"),
            )
        val text = PluginListRenderer.render(statuses, dir)

        assertTrue(text.contains("total=3"), text)
        assertTrue(text.contains("started=1"), text)
        assertTrue(text.contains("blocked=1"), text)
        assertTrue(text.contains("disabled=1"), text)
        assertTrue(text.contains("STATE"), text)

        // ★ 原因必须在输出里（否则运维只能去翻日志）
        assertTrue(text.contains("requires capability 'cross-management@1.x'"), text)
        assertTrue(text.contains("spiVersion 不兼容"), text)
        // STARTED 没有原因 → 用 `-` 占位（列不错位）
        assertTrue(text.lines().any { it.startsWith("STARTED") && it.trimEnd().endsWith("-") }, text)

        // 逐行明细可被脚本解析：状态/ID/原因 三段
        val rows =
            text.lines().filter {
                it.startsWith("STARTED") ||
                    it.startsWith("BLOCKED") ||
                    it.startsWith("DISABLED")
            }
        assertEquals(3, rows.size, text)
        println(text)
    }

    @Test
    @DisplayName("列宽按内容对齐（同一状态的不同长度 ID 不漏行）；输出稳定可复现")
    fun `列对齐与稳定性`() {
        val statuses =
            listOf(
                PluginStatus("a", PluginState.STARTED),
                PluginStatus("a-very-long-plugin-id", PluginState.BLOCKED, "缺少 x@1.x"),
            )
        val once = PluginListRenderer.render(statuses, dir)
        val twice = PluginListRenderer.render(statuses.reversed(), dir)
        assertEquals(once, twice, "排序后输出必须逐字符稳定（否则脚本没法比对）")
        val detailRows = once.lines().filter { it.startsWith("STARTED") || it.startsWith("BLOCKED") }
        assertEquals(2, detailRows.size)
        // 列对齐：以**表头**给出的列起点为准（行内可能含空格，不能按最后一段反推）
        val header = once.lines().first { it.startsWith("STATE") }
        val reasonCol = header.indexOf("REASON")
        val jarCol = header.indexOf("JAR")
        assertTrue(reasonCol > 0 && jarCol > reasonCol, "表头列缺失或顺序不对：$header")
        detailRows.forEach { line ->
            val reason = if (line.startsWith("STARTED")) "-" else "缺少 x@1.x"
            assertEquals(reasonCol, line.indexOf(reason), "原因列未对齐：$line")
        }
        // 未提供 jarOf 时，来源列显示 "-"（不是空串：空列看不出对齐）
        assertTrue(detailRows.all { it.trimEnd().endsWith("-") }, "JAR 列应显示占位：$detailRows")
    }

    @Test
    @DisplayName("能力清单：谁提供了什么（插件没起来时，这是定位依赖问题的关键）")
    fun `能力清单`() {
        assertEquals(
            "CAPABILITIES （空：没有任何插件成功注册能力）",
            PluginListRenderer.renderCapabilities(emptyList()),
        )
        val text =
            PluginListRenderer.renderCapabilities(
                listOf(
                    CapabilityRegistration(Capability("cross-management", "1.0.0"), "plugin.cross", provider = Any()),
                    CapabilityRegistration(Capability("checkitem", "1.2.0"), "plugin.checkitem", provider = Any()),
                ),
            )
        assertTrue(text.startsWith("CAPABILITIES total=2"), text)
        assertTrue(text.contains("cross-management"), text)
        assertTrue(text.contains("plugin.cross"), text)
        assertTrue(text.contains("1.2.0"), text)
    }
}
