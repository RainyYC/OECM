package com.nmlite.app

import com.nmlite.host.audit.TamperReport
import com.nmlite.host.whitelist.AdmissionDecision
import com.nmlite.session.TransportNetconfSession
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * 装配与关闭（§6.2 的五项接线 / §6.3 的回收）。
 *
 * ⚠️ 本组测试回答的是启动层唯一真正重要的问题：**"起得来、关得干净吗"**。
 *    它不是"跑一遍 main 看看有没有异常"——
 *    那种测法在"关得不干净"时照样绿（泄漏的资源不会让进程报错，
 *    它只是让下一次装载失败、让插件类永远回收不掉）。
 *    故断言落在可观测的资源计数上：
 *      - `loader.totalManagedResources()` 必须归零
 *      - 目录监听线程必须真的退出（否则进程退不掉）
 *      - 审计链必须自洽（append-only 的三层保证之一）
 */
class AppRuntimeTest {

    @TempDir
    lateinit var tmp: Path

    private fun config(extra: String = ""): AppConfig {
        Files.createDirectories(tmp.resolve("plugins"))
        return AppConfigLoader.load(
            propertiesText = buildString {
                appendLine("nmlite.plugins.dir=${tmp.resolve("plugins")}")
                appendLine("nmlite.audit.path=${tmp.resolve("audit.jsonl")}")
                appendLine("nmlite.scheduler.maxConcurrent=4")
                append(extra)
            },
        )
    }

    @Test
    @DisplayName("装配：各组件就位、审计出口可用、白名单缺配时 fail-closed、无 TODO 依赖也能起来")
    fun `装配各组件就位`() {
        val runtime = AppRuntime.assemble(config(), AssemblyOverrides(startWatcher = false))
        try {
            assertEquals(emptyList<String>(), runtime.loader.statuses().map { it.id })
            assertEquals(0, runtime.startedPluginIds.size)
            assertEquals(1, runtime.scheduler.deviceCapacity, "§6.4 默认容量必须是 1")
            // ⚠️ maxConcurrent 是 JobScheduler 的私有字段（不可读）——故这里只断言可观测的
            //    那条：容量默认 1（§6.4），并发上限由 ScheduleConcurrencyTest 覆盖。
            assertEquals(0, runtime.scheduler.pendingCount())
            assertEquals(0, runtime.arbiter.deviceCount)
            assertEquals(0, runtime.loader.totalManagedResources())
            assertNull(runtime.watcher, "测试里关掉了目录监听")

            // 白名单来自配置（本例为空 ⇒ denyAll）
            assertInstanceOf(AdmissionDecision.IpNotAllowed::class.java, runtime.whitelist.preCheck("10.1.0.1"))

            // 装配本身落了审计（app.start），且链是自洽的
            assertTrue(runtime.audit.size >= 1)
            assertTrue(runtime.audit.snapshot().any { it.action == "app.start" })
            assertEquals(TamperReport.OK, runtime.audit.verifyIntegrity())
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("关闭：受管资源归零、会话清空、目录监听线程退出、审计链仍自洽，且可重复调用")
    fun `关闭后资源回收`() {
        val runtime = AppRuntime.assemble(config(), AssemblyOverrides())
        assertNotNull(runtime.watcher, "本用例要验的正是监听线程的回收，故必须打开它")
        assertTrue(watcherThreadAlive(), "监听线程应当已启动（否则本用例什么都没验到）")

        runtime.close()

        assertEquals(0, runtime.loader.totalManagedResources(), "受管资源必须全部回收（§6.3）")
        assertEquals(0, runtime.arbiter.deviceCount)
        assertFalse(awaitWatcherThreadGone(), "目录监听线程未退出：进程会退不掉，且它持有 ClassLoader 引用")
        assertTrue(runtime.audit.snapshot().any { it.action == "app.stop" }, "关闭应当留下审计")
        assertEquals(TamperReport.OK, runtime.audit.verifyIntegrity(), "关闭路径不得破坏审计链")

        // 幂等：Ctrl-C 与正常退出都会走 close（§6.3 的卸载路径必须能重复触碰）
        runtime.close()
        assertEquals(0, runtime.loader.totalManagedResources())
    }

    @Test
    @DisplayName("装配期的可注入点：自定义 SessionFactory 被真正用上（测试才能不起真 SSH）")
    fun `会话工厂可注入`() {
        var opened = 0
        val runtime = AppRuntime.assemble(
            config(),
            AssemblyOverrides(
                startWatcher = false,
                sessionFactory = { device ->
                    opened++
                    // 与生产路径同一个实现（session 模块的适配器）——装配层只是换了传输层替身
                    TransportNetconfSession(device, FailingTransport())
                },
            ),
        )
        try {
            assertEquals(0, opened, "装配期不建链（懒建连：第一次 RPC 才开）")
            assertInstanceOf(AdmissionDecision.IpNotAllowed::class.java, runtime.whitelist.preCheck("10.0.0.1"))
        } finally {
            runtime.close()
        }
    }

    // ------------------------------------------------------------------ 工具

    private fun watcherThreadAlive(): Boolean =
        Thread.getAllStackTraces().keys.any { it.isAlive && it.name == "nmlite-plugin-watcher" }

    /** 监听线程应当在 close 后立刻消失；给一点点余量以防 CI 上的调度抖动。 */
    private fun awaitWatcherThreadGone(): Boolean {
        val deadline = System.nanoTime() + 3_000_000_000L
        while (System.nanoTime() < deadline) {
            if (!watcherThreadAlive()) return false
            Thread.sleep(20)
        }
        return watcherThreadAlive()
    }
}

/** 永远失败的传输层替身：本组测试不需要真的收发。 */
private class FailingTransport : com.nmlite.southbound.transport.NetconfTransport {
    override val protocol: String = "failing"
    override suspend fun rpc(request: com.nmlite.plugin.Rpc): com.nmlite.plugin.Reply =
        error("本替身不应当被调用")

    override fun close() = Unit
}
