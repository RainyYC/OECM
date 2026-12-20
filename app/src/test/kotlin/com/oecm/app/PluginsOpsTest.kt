package com.oecm.app

import com.oecm.plugin.PluginState
import com.oecm.plugin.loader.PluginLoader
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * 插件运维三条命令（install / unload / reload）。
 *
 * ⚠️ 这组测试盯的不是"命令能跑"，而是**四类结局各说对了话、各给了对的退出码**：
 *      Ok / Blocked / Rejected / NotFound
 *    把它们压成"成功/失败"是本任务明确要防的形态——`Blocked` 的运维动作是
 *    "先去卸那个依赖方"（要打印是谁），`Rejected` 是"去修 jar"（等不会好），
 *    `NotFound` 是"改命令行"。三者混在一起，运维只能反复重试同一件事。
 *
 * ⚠️ 用的是**真 jar**（[TestPluginJars] 生成）与**真加载器**：§6.3 的热插拔机制
 *    （URLClassLoader / ServiceLoader / 依赖拓扑）正是最容易出问题的地方，
 *    mock 掉加载器就等于只测了自己写的分支。
 */
class PluginsOpsTest {
    @TempDir
    lateinit var tmp: Path

    private lateinit var pluginsDir: Path
    private lateinit var loader: PluginLoader

    private fun newLoader(): PluginLoader {
        pluginsDir = Files.createDirectories(tmp.resolve("plugins"))
        loader = PluginLoader(pluginsDir)
        return loader
    }

    /**
     * ★ 每个用例收尾必须关掉加载器（走 onStop → onUnload → 关 ClassLoader）。
     *
     * ⚠️⚠️ 【为什么这不是"清理洁癖"，而是 Windows 上必须的】
     *    Java 的 `JarFile` 默认**不带 `FILE_SHARE_DELETE`**：在 Windows 上，只要有
     *    URLClassLoader 打开着某个 jar，**删除/覆盖那个 jar 就会被 OS 拒绝**（AccessDenied）。
     *    Linux 的 `unlink` 对已打开的文件是允许的，所以本地/外网 CI 全绿——
     *    这正是"Windows 特有失败"的成因，也是它一直没被发现的原因。
     *
     *    本组的 jar 全在 `@TempDir` 下，JUnit 的 TempDir 扩展会在用例结束后**递归删除**它。
     *    插件还 STARTED ⇒ ClassLoader 还开着 ⇒ 副本 jar 还被持有 ⇒ 删除失败。
     *    ⚠️ 该异常的形态很不直观：它发生在 **extension 的清理阶段**（不是断言阶段），
     *       报错指向 `@TempDir` 而不是被测代码。
     *
     * ⚠️ 关加载器同时让"资源回收"这件事在每个用例里都被走一遍（§6.3），
     *    顺带把"装完不关"这种测试习惯本身也钉住。**先提交再变异**地验过：
     *    去掉本方法后，下面哪条用例会红取决于 OS——故这里只声称"逻辑上不再依赖释放时机"。
     */
    @AfterEach
    fun closeLoader() {
        // 只关本用例真的建过的那一个：`lateinit` 未初始化说明用例在装入前就失败了。
        if (::loader.isInitialized) {
            loader.shutdown()
            // ★ 断言"收尾真的发生了"：去掉上面那行 shutdown，这里立刻红。
            //   ⚠️ 为什么必须断言：那 7 个 Windows 失败的触发条件（jar 被打开 ⇒ 删不掉）
            //   在 Linux 上不存在，本机复现不了失败——若不断言，收尾逻辑可以悄悄失效而无人发现。
            //   shutdown 会把每个插件走完 onStop → onUnload → 关 ClassLoader 并移出在册表，
            //   故"在册表为空"就是"ClassLoader 已关"的可观测侧面。
            assertEquals(
                emptyList<Any>(),
                loader.statuses(),
                "加载器没有真正收尾：Windows 上 jar 会一直被锁，测试临时目录删不掉（那 7 个失败的真因）",
            )
        }
    }

    @Test
    @DisplayName("★ 收尾不变量：用例结束时不得留下仍在运行的加载器（Windows 上 jar 被锁的直接成因）")
    fun `收尾时不留运行中的加载器`() {
        // ⚠️⚠️ 【为什么需要这条"可移植的等价断言"】
        //    Windows 上那 7 个用例失败的真因是"jar 被打开着 ⇒ @TempDir 删不掉"；
        //    而 Linux 的 unlink 对已打开的文件是允许的，**本机根本复现不了**那个失败
        //    （把 @AfterEach 的 shutdown 删掉，Linux 上照样全绿——变异验证确认过）。
        //    于是"关加载器"这件事在 Linux 上没有任何断言保护。
        //
        //    这里断言的是同一个事实的**可观测侧面**：加载器关闭之后，不得还有在册插件
        //    （shutdown 会把每个插件走完 onStop → onUnload → 关 ClassLoader 并移出在册表）。
        //    把 @AfterEach 的 shutdown 去掉，这条立刻红 —— 修复因此在本机也可验证，
        //    而不是只能"讲一段道理"。
        val l = newLoader()
        val jar = TestPluginJars.build(tmp, "stub-alive.jar", id = "stub-alive")
        assertEquals(PluginsOps.EXIT_OK, PluginsOps.install(l, jar).exitCode)
        assertEquals(PluginState.STARTED, l.status("stub-alive")?.state, "前置条件：装完必须是 STARTED")

        l.shutdown()

        assertEquals(
            emptyList<Any>(),
            l.statuses(),
            "shutdown 之后仍有在册插件：ClassLoader 没被关掉 ⇒ Windows 上 jar 一直被锁，" +
                "测试的临时目录也就删不掉（这正是那 7 个 Windows 失败的真因）",
        )
    }

    // ======================================================================
    // install
    // ======================================================================

    @Test
    @DisplayName("install 成功：退出 0，输出含插件 id 与 STARTED 状态")
    fun `install 成功路径`() {
        val l = newLoader()
        val jar = TestPluginJars.build(tmp, "stub-ok.jar", id = "stub-ok")

        val report = PluginsOps.install(l, jar)

        assertEquals(PluginsOps.EXIT_OK, report.exitCode, report.text)
        assertTrue(report.text.contains("结果      : 成功"), report.text)
        assertTrue(report.text.contains("stub-ok"), report.text)
        assertTrue(report.text.contains("STARTED"), report.text)
        assertEquals(PluginState.STARTED, l.status("stub-ok")?.state)
        // 命令级证据：装完真的在册
        assertTrue(l.loadedIds().contains("stub-ok"))
        // ★ 作用域必须说清：一次性 CLI 调用只影响**本进程**（否则运维以为"装到服务上了"）
        assertTrue(report.text.contains("作用域"), report.text)
        assertTrue(report.text.contains("本进程的加载器"), report.text)
        assertTrue(report.text.contains(pluginsDir.toString()), "要指出该把 jar 放哪里：${report.text}")
        println(report.text)
    }

    @Test
    @DisplayName("★ install id 冲突：退出 4、说明冲突、**在册的继续服务**（状态不变）")
    fun `install id 冲突`() {
        val l = newLoader()
        val first = TestPluginJars.build(tmp, "first.jar", id = "stub-dup")
        assertEquals(PluginsOps.EXIT_OK, PluginsOps.install(l, first).exitCode)
        val incumbentState = l.status("stub-dup")!!.state

        // 另一个文件、同一个 id（运维误把旧版本又投了一次的典型形态）
        val second = TestPluginJars.build(tmp, "second.jar", id = "stub-dup")
        val report = PluginsOps.install(l, second)

        assertEquals(PluginsOps.EXIT_REJECTED, report.exitCode, report.text)
        assertTrue(report.text.contains("操作被拒"), report.text)
        assertTrue(report.text.contains("冲突"), "要说清是 id 冲突：${report.text}")
        assertTrue(report.text.contains("需人工干预"), "Rejected 的含义是等一等不会好：${report.text}")
        // ★ 在册的没被顶掉，也没变成 DISABLED
        assertEquals(incumbentState, l.status("stub-dup")!!.state, "在册插件的状态不得被改动")
        assertEquals(PluginState.STARTED, l.status("stub-dup")!!.state)
        println(report.text)
    }

    @Test
    @DisplayName("install 路径不是 jar / 不存在：退出 2（参数错），并说明原因")
    fun `install 非法路径`() {
        val l = newLoader()
        val notJar = Files.writeString(tmp.resolve("not-a-jar.txt"), "hello")

        for (bad in listOf(notJar, tmp.resolve("nope.jar"))) {
            val report = PluginsOps.install(l, bad)
            assertEquals(AppMain.EXIT_CONFIG_ERROR, report.exitCode, report.text)
            assertTrue(report.text.contains("没有这个目标") || report.text.contains("不是 .jar"), report.text)
        }
        assertEquals(emptyList<String>(), l.loadedIds())
    }

    // ======================================================================
    // unload
    // ======================================================================

    @Test
    @DisplayName("unload 成功：退出 0，插件离开在册")
    fun `unload 成功路径`() {
        val l = newLoader()
        val jar = TestPluginJars.build(tmp, "stub-byebye.jar", id = "stub-byebye")
        PluginsOps.install(l, jar)

        val report = PluginsOps.unload(l, "stub-byebye")

        assertEquals(PluginsOps.EXIT_OK, report.exitCode, report.text)
        assertTrue(report.text.contains("结果      : 成功"), report.text)
        assertTrue(!l.loadedIds().contains("stub-byebye"), "卸载后不得仍在册：${l.loadedIds()}")
        assertTrue(report.text.contains("作用域"), "卸载同样只影响本进程，必须说清：${report.text}")
        println(report.text)
    }

    @Test
    @DisplayName("★ unload 被依赖的插件：退出 4、列出阻塞方、且**在册状态未变**（操作被拒 ≠ 插件变了状态）")
    fun `unload 被依赖的插件必须列出阻塞方`() {
        val l = newLoader()
        // 提供方与消费方：消费方 requires 提供方的能力 ⇒ 提供方被依赖
        val provider =
            TestPluginJars.build(
                tmp,
                "stub-provider.jar",
                id = "stub-provider",
                provides = listOf("stub-cap@1.0.0"),
            )
        val consumer =
            TestPluginJars.build(
                tmp,
                "stub-consumer.jar",
                id = "stub-consumer",
                requires = listOf("stub-cap@1.x"),
            )
        assertEquals(PluginsOps.EXIT_OK, PluginsOps.install(l, provider).exitCode)
        assertEquals(PluginsOps.EXIT_OK, PluginsOps.install(l, consumer).exitCode)
        val providerStateBefore = l.status("stub-provider")!!.state
        val consumerStateBefore = l.status("stub-consumer")!!.state
        assertEquals(PluginState.STARTED, consumerStateBefore, "消费方应当已启动（依赖满足）")

        val report = PluginsOps.unload(l, "stub-provider")

        assertEquals(PluginsOps.EXIT_REJECTED, report.exitCode, report.text)
        // ★ 运维需要知道"先卸谁"——这正是 §6.2 依赖不变量的可操作形式
        assertTrue(report.text.contains("阻塞方"), report.text)
        assertTrue(report.text.contains("stub-consumer"), "必须列出阻塞它的依赖方：${report.text}")
        assertTrue(report.text.contains("stub-cap@1"), "要点明是哪个能力（需求形式 name@1.x）：${report.text}")
        assertTrue(report.text.contains("先卸"), "要给出下一步动作：${report.text}")

        // ★ 操作被拒 = 什么都没发生（不是"插件进入了 BLOCKED 状态"）
        assertEquals(providerStateBefore, l.status("stub-provider")!!.state, "被拒的操作不得改动目标状态")
        assertEquals(PluginState.STARTED, l.status("stub-provider")!!.state)
        assertEquals(consumerStateBefore, l.status("stub-consumer")!!.state)
        println(report.text)
    }

    @Test
    @DisplayName("unload 不存在的 id：退出 2，明确说『没有这个目标』并列出在册 id")
    fun `unload 不存在的 id`() {
        val l = newLoader()
        PluginsOps.install(l, TestPluginJars.build(tmp, "stub-known.jar", id = "stub-known"))

        val report = PluginsOps.unload(l, "plugin.nope")

        assertEquals(AppMain.EXIT_CONFIG_ERROR, report.exitCode, report.text)
        assertTrue(report.text.contains("没有这个目标"), report.text)
        assertTrue(report.text.contains("plugin.nope"), report.text)
        assertTrue(report.text.contains("当前在册") && report.text.contains("stub-known"), "要列出在册 id 便于对照：${report.text}")
        println(report.text)
    }

    // ======================================================================
    // reload
    // ======================================================================

    @Test
    @DisplayName("reload 成功（重读原路径）：退出 0，仍在册且状态 STARTED")
    fun `reload 重读原路径`() {
        val l = newLoader()
        val jar = TestPluginJars.build(tmp, "stub-reload.jar", id = "stub-reload")
        PluginsOps.install(l, jar)

        val report = PluginsOps.reload(l, "stub-reload")

        assertEquals(PluginsOps.EXIT_OK, report.exitCode, report.text)
        assertTrue(report.text.contains("重读原路径"), report.text)
        assertEquals(PluginState.STARTED, l.status("stub-reload")?.state, report.text)
        println(report.text)
    }

    @Test
    @DisplayName("★ reload 换用新 jar：退出 0，且**在册的来源路径真的换成了新 jar**（Windows 换版本的正解）")
    fun `reload 换用新 jar`() {
        val l = newLoader()
        val oldJar = TestPluginJars.build(tmp, "stub-v1.jar", id = "stub-upgrade")
        PluginsOps.install(l, oldJar)
        assertEquals(oldJar, l.jarOf("stub-upgrade"))

        // 新版本放在**另一个文件**里（进程不用去覆盖那个被占用的旧文件）
        val newJar = TestPluginJars.build(tmp, "stub-v2.jar", id = "stub-upgrade")
        val report = PluginsOps.reload(l, "stub-upgrade", newJar)

        assertEquals(PluginsOps.EXIT_OK, report.exitCode, report.text)
        assertTrue(report.text.contains("换用新 jar"), report.text)
        assertTrue(report.text.contains(newJar.toString()), report.text)
        assertEquals(newJar, l.jarOf("stub-upgrade"), "重载后应当在册的是新 jar")
        assertEquals(PluginState.STARTED, l.status("stub-upgrade")?.state)
        println(report.text)
    }

    @Test
    @DisplayName("reload 不存在的 id：退出 2（与 unload 同一档：id 打错属于改命令行）")
    fun `reload 不存在的 id`() {
        val l = newLoader()
        val report = PluginsOps.reload(l, "nope")
        assertEquals(AppMain.EXIT_CONFIG_ERROR, report.exitCode, report.text)
        assertTrue(report.text.contains("没有这个目标"), report.text)
    }

    // ======================================================================
    // plugins list：来源 jar
    // ======================================================================

    @Test
    @DisplayName("★ plugins list 显示来源 jar（运维第一个问题是『现在跑的是哪个文件』）")
    fun `plugins list 带来源 jar`() {
        val l = newLoader()
        val jar = TestPluginJars.build(tmp, "stub-listed.jar", id = "stub-listed")
        PluginsOps.install(l, jar)

        val text = PluginListRenderer.render(l.statuses(), pluginsDir, jarOf = l::jarOf)

        assertTrue(text.contains("JAR"), text)
        assertTrue(text.contains(jar.toString()), "来源 jar 必须出现在列表里：$text")
        assertNotNull(l.jarOf("stub-listed"))
        println(text)
    }
}
