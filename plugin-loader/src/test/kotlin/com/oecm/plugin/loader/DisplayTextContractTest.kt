/*
 * OECM — plugin-loader (test)
 * ★ 展示文本契约的**运行期断言**：装载/卸载被拒时给运维看的那几句
 *
 * ============================================================================
 * 【为什么挑这几条】它们出现在 `plugins unload/install` 的终端输出里，承载
 * "先卸谁""这是等一等就好还是得去修 jar"的判断。其中最长的是**卸载被依赖插件**那条：
 * "…本实现不提供 force 之类的绕过路径——没有绕过路径，就没有绕过依赖校验的后门。"
 * （t40 扫出来的漏点之一，正是这句）。
 *
 * 这里用**真 jar**（`JavaPluginPackager` 打出来的假插件）+ **真加载器**跑出真实的
 * `Blocked` / `Rejected` / `NotFound` 结论，再断言它们的 `reason` 是纯文本——
 * 与"扫源码"不同，这是"发出去之前先自查"。
 * ============================================================================
 */
package com.oecm.plugin.loader

import com.oecm.plugin.PluginState
import com.oecm.plugin.loader.test.JavaPluginPackager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class DisplayTextContractTest {
    @Test
    @DisplayName("★★ 卸载被依赖的插件：Blocked 的原因（含「没有绕过路径」那句）是纯文本")
    fun `blocked unload reason is plain text`(
        @TempDir dir: Path,
    ) {
        val catalog = JavaPluginPackager.buildAll(outDir = dir.resolve("built"))
        val plugins = dir.resolve("plugins")
        // fake-consumer requires fake-provider 的能力 ⇒ 先卸提供方会被依赖方阻塞
        catalog.copyTo(plugins, listOf("fake-provider", "fake-consumer"))

        val loader = PluginLoader(plugins)
        try {
            loader.discoverAndStart()
            assertEquals(
                listOf("fake-consumer", "fake-provider"),
                loader.loadedIds(),
                "两个假插件都应装载：${loader.statuses()}",
            )

            val blocked = loader.unload("fake-provider")
            assertTrue(blocked is Blocked, "被依赖的插件应先被阻塞，实际=$blocked")
            val reason = (blocked as Blocked).status.reason ?: ""
            assertTrue(reason.contains("依赖"), reason)
            assertTrue(reason.contains("不提供 force"), "那句「没有绕过路径」必须还在：$reason")
            PlainText.assertPlain("卸载被阻塞的原因", reason)

            // 未装载的 id：NotFound 的原因也要干净
            val notFound = loader.unload("no-such-plugin")
            assertTrue(notFound is NotFound, "未知 id 应是 NotFound，实际=$notFound")
            PlainText.assertPlain("NotFound 的原因", (notFound as NotFound).reason)
        } finally {
            loader.shutdown()
        }
    }

    @Test
    @DisplayName("★ 依赖不满足（BLOCKED）与坏 jar（Rejected）的原因都是纯文本")
    fun `unmet dependency and rejected reasons are plain text`(
        @TempDir dir: Path,
    ) {
        val catalog = JavaPluginPackager.buildAll(outDir = dir.resolve("built"))
        val plugins = dir.resolve("plugins")
        // 只放消费方：它的 requires 没人满足 ⇒ 装载后应 BLOCKED 并写明缺什么
        catalog.copyTo(plugins, listOf("fake-consumer"))

        val loader = PluginLoader(plugins)
        try {
            loader.discoverAndStart()
            // 用**装载后的全部状态**做扫描面（比只看 discoverAndStart 的返回值更全：
            // 缺依赖的那台会停在 BLOCKED，而"为什么"只在 status.reason 里）
            val statuses = loader.statuses()
            assertTrue(statuses.isNotEmpty(), "应至少装载了一个插件")
            val blocked = statuses.filter { it.state == PluginState.BLOCKED }
            assertTrue(blocked.isNotEmpty(), "缺依赖应当停在 BLOCKED：$statuses")
            assertTrue(
                blocked.all { !it.reason.isNullOrBlank() },
                "BLOCKED 必须带原因（否则运维只知道『不行』）：$blocked",
            )
            statuses.forEach { st ->
                PlainText.assertPlain("插件状态原因（${st.id} / ${st.state}）", st.reason ?: "")
            }
        } finally {
            loader.shutdown()
        }

        // 坏 jar：刻意坏的插件应被拒，且原因要说清"去修"
        val brokenSpec = JavaPluginPackager.buildAll(outDir = dir.resolve("built2")).broken
        if (brokenSpec.isNotEmpty()) {
            val badPlugins = dir.resolve("plugins-bad")
            Files.createDirectories(badPlugins)
            Files.copy(brokenSpec.first().jar, badPlugins.resolve(brokenSpec.first().jar.fileName))
            val badLoader = PluginLoader(badPlugins)
            try {
                badLoader.discoverAndStart().filterIsInstance<Rejected>().forEach { r ->
                    PlainText.assertPlain("坏 jar（${r.status.id}）", r.status.reason ?: "")
                }
            } finally {
                badLoader.shutdown()
            }
        }
    }
}
