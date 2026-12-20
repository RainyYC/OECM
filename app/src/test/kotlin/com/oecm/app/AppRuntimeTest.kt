package com.oecm.app

import com.oecm.host.audit.TamperReport
import com.oecm.session.TransportNetconfSession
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

    /**
     * 配置文本里的路径**必须**过 [asPropsValue]：`Properties.load` 把 `\` 当转义引导符，
     * Windows 路径 `C:\Users\...` 会被改写成别的值（`\U` 未知转义 ⇒ 反斜杠被静默丢掉）
     * ⇒ 审计文件落到**错误的相对位置**，而进程照常跑、测试照常绿。
     *
     * ⚠️⚠️ 本文件曾**正是**那个假绿的现场：这里直接用 `${tmp.resolve(...)}` 插值，
     *    Linux 上路径以 `/` 开头所以看不出问题；Windows 上路径被吃掉后写到了模块目录里
     *    （`Users<...>audit.jsonl`），而当时的断言只看"审计链自洽"（读的是内存视图）
     *    ——**路径错了但断言仍绿**，这就是断言半径不足。
     *    故现在除了过 [asPropsValue]，下面还显式断言**落点**（见 [assertLandsWhereConfigured]）。
     */
    private fun config(extra: String = ""): AppConfig {
        Files.createDirectories(tmp.resolve("plugins"))
        return AppConfigLoader.load(
            propertiesText =
                buildString {
                    appendLine("oecm.plugins.dir=${tmp.resolve("plugins").asPropsValue()}")
                    appendLine("oecm.audit.path=${tmp.resolve("audit.jsonl").asPropsValue()}")
                    // ⚠️ t76：装配会**真的**打开凭据库/设备表 ⇒ 必须显式指向临时目录，
                    //    否则（默认值时代）它会落在 cwd = 模块目录里，套件因此不幂等、CI 绿而本地红。
                    appendLine("oecm.credentials.file=${tmp.resolve("oecm-credentials.tsv").asPropsValue()}")
                    appendLine("oecm.web.authFile=${tmp.resolve("api-auth.tsv").asPropsValue()}")
                    appendLine("oecm.devices.dir=${tmp.resolve("oecm-devices").asPropsValue()}")
                    appendLine("oecm.store.db=${tmp.resolve("oecm.db").asPropsValue()}")
                    appendLine("oecm.scheduler.maxConcurrent=4")
                    append(extra)
                },
        )
    }

    /**
     * 断言"配置说文件在哪，文件就真的在哪"。
     *
     * ⚠️ 这是本项目第二次栽在 properties 的反斜杠转义上（第一次修了 3 处测试 + 加了产品侧防线）。
     *    只断言"内容对不对"是不够的：内容可以完全正确，而文件落在**另一个位置**——
     *    Linux 上 `/tmp/...` 没有反斜杠，这条永远不会触发；Windows 上它才会暴露。
     *    故这里断言的是**路径本身**（平台无关：解析出来的路径必须与意图逐字相等），
     *    而不是"某个文件存在"。
     */
    private fun assertLandsWhereConfigured(cfg: AppConfig) {
        assertEquals(tmp.resolve("plugins"), cfg.pluginsDir, "插件目录被配置解析改写了（properties 转义？）")
        assertEquals(tmp.resolve("oecm.db"), cfg.storeDb, "数据库落点被配置解析改写了（properties 转义？）")
    }

    @Test
    @DisplayName("装配：各组件就位、审计出口可用、白名单缺配时 fail-closed、无 TODO 依赖也能起来")
    fun `装配各组件就位`() {
        val cfg = config()
        assertLandsWhereConfigured(cfg)
        val runtime = AppRuntime.assemble(cfg, AssemblyOverrides(startWatcher = false))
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
            // ★ §9.7 白名单已删除：本例设备表为空 ⇒ 任何目标都被拒（fail-closed 的载体换成了设备表）
            assertInstanceOf(
                com.oecm.host.device.ConnectDecision.Refused::class.java,
                com.oecm.host.device.DeviceRegistry
                    .of(runtime.config.devices)
                    .decide("10.1.0.1", { null }),
            )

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
        val cfg = config()
        assertLandsWhereConfigured(cfg)
        val runtime = AppRuntime.assemble(cfg, AssemblyOverrides())
        assertNotNull(runtime.watcher, "本用例要验的正是监听线程的回收，故必须打开它")
        assertTrue(watcherThreadAlive(), "监听线程应当已启动（否则本用例什么都没验到）")

        runtime.close()

        assertEquals(0, runtime.loader.totalManagedResources(), "受管资源必须全部回收（§6.3）")
        assertEquals(0, runtime.arbiter.deviceCount)
        assertFalse(awaitWatcherThreadGone(), "目录监听线程未退出：进程会退不掉，且它持有 ClassLoader 引用")
        assertTrue(runtime.audit.snapshot().any { it.action == "app.stop" }, "关闭应当留下审计")
        assertEquals(TamperReport.OK, runtime.audit.verifyIntegrity(), "关闭路径不得破坏审计链")

        // ★ 断言半径：审计**文件**必须落在配置指定的位置（关掉之后才可能落盘完成）
        assertTrue(
            Files.isRegularFile(tmp.resolve("oecm.db")),
            "审计没有落在数据库（oecm.db）——" +
                "这正是 properties 反斜杠转义会造成的失效形态（落到相对位置，且不会报错）",
        )
        // ★ 反向断言：模块目录（测试进程的工作目录）里**不得**出现被转义吃坏的审计文件。
        //    这条在 Linux 上恒真（没有反斜杠），但它是给 Windows 留的防线：
        //    一旦有人再写裸路径，Windows 上就会在这里红，而不是"静默换个地方写"。
        val stray =
            Files.list(Path.of(".")).use { s ->
                s.map { it.fileName.toString() }.filter { it.contains("oecm.db") }.toList()
            }
        assertTrue(stray.isEmpty(), "模块目录里出现了审计文件：$stray（路径被转义吃掉的典型症状）")

        // 幂等：Ctrl-C 与正常退出都会走 close（§6.3 的卸载路径必须能重复触碰）
        runtime.close()
        assertEquals(0, runtime.loader.totalManagedResources())
    }

    @Test
    @DisplayName("装配期的可注入点：自定义 SessionFactory 被真正用上（测试才能不起真 SSH）")
    fun `会话工厂可注入`() {
        var opened = 0
        val runtime =
            AppRuntime.assemble(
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
            assertInstanceOf(
                com.oecm.host.device.ConnectDecision.Refused::class.java,
                com.oecm.host.device.DeviceRegistry
                    .of(runtime.config.devices)
                    .decide("10.0.0.1", { null }),
            )
        } finally {
            runtime.close()
        }
    }

    // ------------------------------------------------------------------ 工具

    private fun watcherThreadAlive(): Boolean =
        Thread.getAllStackTraces().keys.any { it.isAlive && it.name == "oecm-plugin-watcher" }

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
private class FailingTransport : com.oecm.southbound.transport.NetconfTransport {
    override val protocol: String = "failing"

    override suspend fun rpc(request: com.oecm.plugin.Rpc): com.oecm.plugin.Reply = error("本替身不应当被调用")

    override fun close() = Unit
}
