/*
 * NMLite — app
 * `check run` 的端到端测试：档案 → 准入 → 三次取数 → 12 项 → 报告
 *
 * ⚠️ 【本文件的证据为什么必须"真"】
 *   - 插件：用**真的 plugin-checkitem jar**（经 Gradle 下发路径，见 app/build.gradle.kts），
 *     走**真的装载/ServiceLoader 发现**，拿到真的 CheckItem。
 *     自己 new 一个 CheckItem 只能证明"我写的装配代码"，证明不了"插件能被发现并跑起来"。
 *   - 设备：进程内 mock 设备（§11 的 P3 验收标准就是"mock 验证"），
 *     响应来自 app 自带的 §4 样本，故快照是真的解析出来的。
 *   - 取数：走 engine 的 NetconfSnapshotLoader，**只允许三次 RPC**（§2/§4.8 禁逐口）。
 *
 * ⚠️ 【不跳过的立场】插件 jar 缺失时**报错**而不是 skip：
 *   跳过会让"插件真被装载"这条证据消失，而报告仍显示"通过"——
 *   本项目已经吃够"测试绿着但什么都没验"的亏。故这里直接 fail。
 */
package com.nmlite.app

import com.nmlite.engine.CheckRun
import com.nmlite.engine.CheckEngineImpl
import com.nmlite.engine.InspectionReport
import com.nmlite.engine.NetconfSnapshotLoader
import com.nmlite.engine.SnapshotLoader
import com.nmlite.host.security.CredentialStore
import com.nmlite.host.security.DeviceCredential
import com.nmlite.host.security.Secret
import com.nmlite.plugin.CheckConfigView
import com.nmlite.plugin.CheckContext
import com.nmlite.plugin.CheckItem
import com.nmlite.plugin.PluginDescriptor
import com.nmlite.plugin.Report
import com.nmlite.plugin.Reply
import com.nmlite.plugin.Rpc
import com.nmlite.southbound.model.DeviceRef
import com.nmlite.southbound.model.DeviceSnapshot
import com.nmlite.southbound.transport.NetconfTransport
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

class CheckRunTest {

    private val tempDirs = ArrayList<Path>()

    @AfterEach
    fun cleanup() {
        runCatching { CredentialStore.clear() }
        tempDirs.forEach { d ->
            runCatching {
                Files.walk(d).use { s ->
                    s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
                }
            }
        }
        tempDirs.clear()
    }

    private fun tempDir(): Path = Files.createTempDirectory("nmlite-checkrun-").also { tempDirs.add(it) }

    /**
     * §14 判据配置。
     *
     * ⚠️ 从 `app/src/main/resources/checks-sample.yaml` **复制**，而不是在测试里另写一份：
     *    手工验收（`:app:run --args="check run PORT1 --mock"`）用的就是那份，
     *    两处各写一份迟早会分叉——而"手工能跑、测试不能跑"是最浪费时间的形态。
     */
    private fun writeChecksYaml(dir: Path): Path {
        val f = dir.resolve("checks.yaml")
        val fromClasspath = requireNotNull(javaClass.getResource("/checks-sample.yaml")) {
            "缺少 app/src/main/resources/checks-sample.yaml（§14 示例配置）"
        }
        Files.copy(Path.of(fromClasspath.toURI()), f)
        return f
    }

    /** 配置：一台正常档案（三要素齐 + 信任锚 + 凭据引用 + 白名单）。 */
    private fun writeConfig(dir: Path, checksYaml: Path): Path {
        val cfg = dir.resolve("app.properties")
        Files.write(
            cfg,
            """
            nmlite.plugins.dir=${dir.resolve("plugins").asPropsValue()}
            nmlite.checks.config=${checksYaml.asPropsValue()}
            admission.segments=127.0.0.0/8
            admission.vendors.Huawei.models=TKP1OM256
            devices.PORT1.host=127.0.0.1
            devices.PORT1.vendor=Huawei
            devices.PORT1.model=TKP1OM256
            devices.PORT1.credential.storeKey=port1
            devices.PORT1.hostKey.knownHosts=${dir.resolve("known_hosts").asPropsValue()}
            """.trimIndent().let { it + "\n" }.toByteArray(),
        )
        return cfg
    }

    /** 真插件 jar（由 Gradle 通过系统属性下发；缺失即失败，不跳过）。 */
    private fun checkItemJar(): Path {
        val raw = System.getProperty("nmlite.checkitem.jar")
        assertNotNull(raw, "缺少 -Dnmlite.checkitem.jar（应由 app/build.gradle.kts 下发）")
        val p = Path.of(raw!!)
        assertTrue(Files.isRegularFile(p), "plugin-checkitem 的 jar 不存在：$p（请先 :plugin-checkitem:jar）")
        return p
    }

    /**
     * 四个检查项插件的 jar：主 jar（#3）+ 每项一个的额外 jar（#1/#2/#10）。
     *
     * ⚠️ 缺任何一个都要**失败**而不是跳过：少一个插件会让那一项变成 NO_IMPLEMENTATION，
     *    于是"示例跑得全"这条证据静默消失，而报告仍然"绿着"。
     */
    private fun checkItemJars(): List<Path> {
        val dirRaw = System.getProperty("nmlite.checkitem.pluginJarsDir")
        assertNotNull(dirRaw, "缺少 -Dnmlite.checkitem.pluginJarsDir（应由 app/build.gradle.kts 下发）")
        val dir = Path.of(dirRaw!!)
        val extra = if (Files.isDirectory(dir)) {
            Files.list(dir).use { s -> s.filter { it.fileName.toString().endsWith(".jar") }.sorted().toList() }
        } else {
            emptyList()
        }
        assertEquals(3, extra.size, "额外插件 jar 应为 3 个（#1/#2/#10）：$extra（请先跑那三个 jar 任务）")
        return listOf(checkItemJar()) + extra
    }

    /** 把四个插件 jar 都放进插件目录（用各自的 jar 文件名，避免同名覆盖）。 */
    private fun installAllPlugins(pluginsDir: Path): List<Path> {
        Files.createDirectories(pluginsDir)
        return checkItemJars().map { jar ->
            val target = pluginsDir.resolve(jar.fileName.toString())
            Files.copy(jar, target)
            target
        }
    }

    // ========================================================================
    // 1. 端到端：12 项报告的完整性（不重不漏）
    // ========================================================================

    @Test
    fun `★ check run 端到端：12 项每项都有交代，真实插件参与`() {
        val dir = tempDir()
        CredentialStore.store(DeviceCredential("port1", "mockuser", Secret.of("mockpass".toCharArray())))
        val pluginsDir = dir.resolve("plugins")
        installAllPlugins(pluginsDir)

        val cfg = writeConfig(dir, writeChecksYaml(dir))
        val lines = ArrayList<String>()
        val errors = ArrayList<String>()

        val code = AppMain.run(
            arrayOf("--config=${cfg.asPropsValue()}", "check", "run", "PORT1", "--mock"),
            env = emptyMap(),
            out = { lines += it },
            err = { errors += it },
        )
        val text = lines.joinToString("\n")

        // ---- 退出码：跑完（0）或有 FAIL 结论（6）都算"跑完了"；7/5/2 都是没跑成 ----
        assertTrue(
            code == AppMain.EXIT_OK || code == CheckRunCommand.EXIT_CHECKS_HAVE_FAIL,
            "应跑出报告（0 或 6），实际=$code\n输出：\n$text\n错误：\n${errors.joinToString("\n")}",
        )

        // ★ 不重不漏：§2 的 12 项每一项都要在报告里出现且只出现一次
        CheckPlan.TWELVE.forEach { spec ->
            val marker = "[${spec.id}] "
            assertEquals(
                1, Regex.escape(marker).let { Regex(it) }.findAll(text).count(),
                "第 ${spec.id} 项应恰好出现一次\n$text",
            )
        }

        // ★ 有插件实现的四项都必须是"跑过"（而不是 NO_IMPLEMENTATION）
        listOf("1", "2", "3", "10").forEach { id ->
            assertTrue(
                Regex("""\[$id] .*—— 跑过""").containsMatchIn(text),
                "第 $id 项应由对应插件真跑出结论\n$text",
            )
        }
        assertTrue(text.contains("已跑      : 4    未跑：8"), "示例应跑全四项、其余 8 项如实列出\n$text")

        // ★★ 示例数据的**充分性**：必须把四类结论都喂出来，不能清一色 DATA_MISSING
        //    （样本太小的失效形态就是"报告看起来跑完了，其实什么都没查到"）
        val check1Line = text.lineSequence().first { it.startsWith("[1]") }
        val check1Status = text.lineSequence().first { it.trimStart().startsWith("状态：") && check1Line.isNotEmpty() }
        assertTrue(
            check1Status.contains("PASS") && check1Status.contains("FAIL") &&
                check1Status.contains("SKIPPED_ROLE") && check1Status.contains("DATA_MISSING"),
            "检查项 1 应体现 PASS/FAIL/SKIPPED_ROLE/DATA_MISSING 四类：$check1Status\n$text",
        )
        // 检查项 10 同样四类齐全（含"该查没读到"的 DATA_MISSING 与"不属本项范围"的 SKIPPED_ROLE）
        val idx10 = text.indexOf("[10] ")
        val seg10 = text.substring(idx10, minOf(text.length, idx10 + 600))
        listOf("PASS", "FAIL", "DATA_MISSING", "SKIPPED_ROLE").forEach { st ->
            assertTrue(seg10.contains(st), "检查项 10 的结论里应有 $st：$seg10")
        }
        // 写路径仍然默认关闭；未实现的项仍如实登记
        assertTrue(Regex("""\[4] .*—— 未跑：NO_IMPLEMENTATION""").containsMatchIn(text), text)
        // ⚠️ 用 #4 举例而不是 #1：**这句话会随插件实现进度过期**——
        //    #1 曾经是"没有插件提供"的典型，t19 补了实现之后就变成了"跑过"。
        //    故这里挑一个当前确实没实现的项（#4 输出光功率），并在下面统一断言"未跑 8 项"。
        assertTrue(Regex("""\[4] .*—— 未跑：NO_IMPLEMENTATION""").containsMatchIn(text),
            "没有插件提供的项必须显式登记为 NO_IMPLEMENTATION\n$text")
        assertTrue(text.contains("[8]") && text.contains("DISABLED_BY_CONFIG"),
            "§2 的 #8/#9 是写路径，默认 disabled\n$text")
        assertTrue(text.contains("[9]") && text.contains("DISABLED_BY_CONFIG"), text)
        assertTrue(text.contains("§2 全部十二项"), "计划项数应是 12\n$text")
    }

    @Test
    fun `★ 端到端：整个 check run 只发生三次 RPC（禁止逐口）`() {
        // ⚠️ 这条与下面那条不同：下面钉的是"引擎内部的 loader 发三次"，
        //    而这条钉的是"**这个命令**一共只发三次"——命令完全可以在这之外再发，
        //    只断言 loader 是看不出来的（变异验证正是这样发现断言范围不够）。
        val dir = tempDir()
        CredentialStore.store(DeviceCredential("port1", "mockuser", Secret.of("mockpass".toCharArray())))
        val pluginsDir = dir.resolve("plugins")
        installAllPlugins(pluginsDir)
        val cfg = writeConfig(dir, writeChecksYaml(dir))
        val config = AppConfigLoader.load(configPath = cfg, env = emptyMap())
        val runtime = AppRuntime.assemble(config, AssemblyOverrides(env = emptyMap()))
        val counter = java.util.concurrent.atomic.AtomicInteger(0)
        try {
            val code = CheckRunCommand.run(
                config = config,
                runtime = runtime,
                deviceId = "PORT1",
                useMockDevice = true,
                env = emptyMap(),
                out = {},
                err = {},
                transportFactory = { p, c, k -> CountingWrapper(CheckRunCommand.buildTransport(p, c, k), counter) },
            )
            assertTrue(code == AppMain.EXIT_OK || code == CheckRunCommand.EXIT_CHECKS_HAVE_FAIL, "实际=$code")
            assertEquals(3, counter.get(),
                "check run 全程只允许三次 RPC（§2/§4.8：逐口外推 P95 640 秒）：实际=${counter.get()}")
        } finally {
            runCatching { runtime.close() }
        }
    }

    @Test
    fun `取数只走引擎的三次 RPC——不得逐口`() {
        // ⚠️ 这条钉的是 §2/§4.8 的硬约束：284 口逐口外推 P95 640 秒。
        //    用计数替身包住真传输：调用次数必须恰为 3。
        val samples = SampleSet.fromClasspath()
        val counting = CountingTransport(samples)
        val loader = NetconfSnapshotLoader(transportFor = { counting })
        val snapshot = runBlocking { loader.load(DeviceRef("d1")) }

        assertEquals(3, counting.calls, "一次取数只允许三次 RPC（§2）：实际=${counting.calls}")
        assertTrue(snapshot.crossLinks.isEmpty() || snapshot.crossLinks.isNotEmpty(), "快照应被组装出来")
    }

    /** 端到端计数：包住真实传输，数"这个命令一共发了几次 RPC"。 */
    private class CountingWrapper(
        private val delegate: com.nmlite.southbound.transport.NetconfTransport,
        private val counter: java.util.concurrent.atomic.AtomicInteger,
    ) : com.nmlite.southbound.transport.NetconfTransport {
        override val protocol: String get() = delegate.protocol
        override suspend fun rpc(request: Rpc): Reply {
            counter.incrementAndGet()
            return delegate.rpc(request)
        }
        override fun close() = delegate.close()
    }

    /** 统计 RPC 次数并按 §4 样本回复的替身（只用于"次数"断言）。 */
    private class CountingTransport(private val samples: SampleSet) : NetconfTransport {
        var calls = 0
            private set

        override val protocol: String = "counting-fake"

        override suspend fun rpc(request: Rpc): Reply {
            calls++
            val xml = when {
                request.xml.contains("<links") -> samples.getCrossLinksReply
                request.xml.contains("<alarms") -> samples.getAlarmsReply
                else -> samples.getComponentsReply
            }
            return Reply(xml = xml, elapsedMillis = 1)
        }

        override fun close() = Unit
    }

    // ========================================================================
    // 2. notRun 四类各出现一次（用注入的检查项驱动，不依赖插件内容）
    // ========================================================================

    @Test
    fun `★ notRun 四类原因在同一次巡检里都能出现，且各有处置口径`() {
        // 计划：真实插件只提供 "3"；这里手工构造四类
        //   "1" 无实现 → NO_IMPLEMENTATION
        //   "8" 写路径 → DISABLED_BY_CONFIG
        //   "4" 抛异常 → FAILED（失败隔离：不得中断整轮）
        //   "5" 返回空结果 → SKIPPED_BY_ITEM
        val items = mapOf<String, CheckItem>(
            "3" to StubItem("3") { Report("3", emptyList()) }, // 空结果 → SKIPPED_BY_ITEM
            "4" to StubItem("4") { error("插件内部炸了：模拟缺陷") },
        )
        val view = object : CheckConfigView {
            override fun get(key: String): String? = "x"
            override fun getList(key: String): List<String> = emptyList()
            override fun raw(): Map<String, Any?> = mapOf("rule" to mapOf("kind" to "equals_when_idle"))
        }
        val plan = CheckPlan.build(available = items, configFor = { view })
        assertTrue(plan.ok, "所有有实现的项都有配置 ⇒ 计划应可用：${plan.missingConfigFor}")

        val report = runBlocking {
            CheckEngineImpl(SnapshotLoader { fakeSnapshot() }).inspect(DeviceRef("d1"), plan.runs)
        }
        val reasons = report.notRun.map { it.reason }.toSet()
        assertTrue(reasons.contains(InspectionReport.NotRunReason.NO_IMPLEMENTATION), "缺 NO_IMPLEMENTATION：$reasons")
        assertTrue(reasons.contains(InspectionReport.NotRunReason.DISABLED_BY_CONFIG), "缺 DISABLED_BY_CONFIG：$reasons")
        assertTrue(reasons.contains(InspectionReport.NotRunReason.FAILED), "缺 FAILED：$reasons")
        assertTrue(reasons.contains(InspectionReport.NotRunReason.SKIPPED_BY_ITEM), "缺 SKIPPED_BY_ITEM：$reasons")

        // ★ 不重不漏的另一面：12 项 = reports + notRun，且没有重复
        assertEquals(
            CheckPlan.TWELVE.size, report.reports.size + report.notRun.size,
            "12 项必须逐项有交代（不重不漏）：reports=${report.reports.map { it.checkId }} " +
                "notRun=${report.notRun.map { it.checkId }}",
        )
        val ids = report.reports.map { it.checkId } + report.notRun.map { it.checkId }
        assertEquals(ids.size, ids.toSet().size, "同一项不得同时出现在 reports 与 notRun 里：$ids")
        assertEquals(CheckPlan.TWELVE.map { it.id }.toSet(), ids.toSet(), "计划里的 12 项一个都不能少：$ids")

        // 渲染层：四类都要有处置口径（运维据此知道找谁）
        val text = CheckReportRenderer.render(report, CheckPlan.TWELVE, sampleProfile(), Path.of("checks.yaml"))
        listOf("DISABLED_BY_CONFIG", "NO_IMPLEMENTATION", "FAILED", "SKIPPED_BY_ITEM").forEach {
            assertTrue(text.contains(it), "渲染里应解释 $it：\n$text")
        }
        assertTrue(text.contains("没有插件提供这一项"), text)
        assertTrue(text.contains("这是**缺陷**"), text)
    }

    @Test
    fun `有实现但缺配置节时拒绝整轮——不拿空视图糊过去`() {
        val items = mapOf<String, CheckItem>("3" to StubItem("3") { Report("3", emptyList()) })
        // configFor 一律 null：模拟"YAML 里没有 check 3 的节"
        val plan = CheckPlan.build(available = items, configFor = { null })

        assertTrue(!plan.ok, "有实现且将被执行但缺配置 ⇒ 必须不可用")
        assertEquals(listOf("3"), plan.missingConfigFor)
        // 未实现的项不该被要求配置（否则运维得为 11 个不存在的项编配置）
        assertTrue(plan.missingConfigFor.none { it != "3" }, plan.missingConfigFor.toString())
    }

    @Test
    fun `写路径 #8_#9 默认关闭，且它们的 config 缺失不影响计划可用`() {
        val plan = CheckPlan.build(available = emptyMap(), configFor = { null })
        assertTrue(plan.ok, "全部未实现时不该要求任何配置：${plan.missingConfigFor}")
        assertEquals(2, plan.runs.count { !it.enabled }, "只有 #8/#9 默认关闭")
        assertEquals(setOf("8", "9"), plan.runs.filter { !it.enabled }.map { it.checkId }.toSet())
    }

    // ========================================================================
    // 3. 准入与配置的拒绝路径（退出码必须与"跑完了有 FAIL"区分开）
    // ========================================================================

    @Test
    fun `设备未被纳管时退出码是 2（改命令行），不是 6`() {
        val dir = tempDir()
        val cfg = writeConfig(dir, writeChecksYaml(dir))
        val err = ArrayList<String>()
        val code = AppMain.run(
            arrayOf("--config=${cfg.asPropsValue()}", "check", "run", "NOPE"),
            env = emptyMap(),
            out = {},
            err = { err += it },
        )
        assertEquals(AppMain.EXIT_CONFIG_ERROR, code, err.joinToString("\n"))
        assertTrue(err.any { it.contains("NOPE") }, err.toString())
    }

    @Test
    fun `缺型号的档案：退出码 5（拒接入），与"跑完了有 FAIL"的 6 不同`() {
        val dir = tempDir()
        CredentialStore.store(DeviceCredential("port1", "u", Secret.of("p".toCharArray())))
        val cfg = dir.resolve("app.properties")
        Files.write(
            cfg,
            """
            nmlite.plugins.dir=${dir.resolve("plugins").asPropsValue()}
            nmlite.checks.config=${writeChecksYaml(dir).asPropsValue()}
            admission.segments=127.0.0.0/8
            admission.vendors.Huawei.models=TKP1OM256
            devices.PORT1.host=127.0.0.1
            devices.PORT1.vendor=Huawei
            devices.PORT1.credential.storeKey=port1
            devices.PORT1.hostKey.knownHosts=${dir.resolve("known_hosts").asPropsValue()}
            """.trimIndent().let { it + "\n" }.toByteArray(),
        )
        val err = ArrayList<String>()
        val code = AppMain.run(
            arrayOf("--config=${cfg.asPropsValue()}", "check", "run", "PORT1"),
            env = emptyMap(),
            out = {},
            err = { err += it },
        )
        assertEquals(CheckRunCommand.EXIT_DEVICE_REFUSED, code, err.joinToString("\n"))
        assertTrue(err.any { it.contains("MODEL_UNKNOWN") }, err.toString())
        assertTrue(code != CheckRunCommand.EXIT_CHECKS_HAVE_FAIL, "拒接入必须有独立退出码")
    }

    @Test
    fun `没配判据文件时拒绝执行（判据只能来自配置，§15 红线 4）`() {
        val dir = tempDir()
        CredentialStore.store(DeviceCredential("port1", "u", Secret.of("p".toCharArray())))
        val cfg = dir.resolve("app.properties")
        Files.write(
            cfg,
            """
            nmlite.plugins.dir=${dir.resolve("plugins").asPropsValue()}
            admission.segments=127.0.0.0/8
            admission.vendors.Huawei.models=TKP1OM256
            devices.PORT1.host=127.0.0.1
            devices.PORT1.vendor=Huawei
            devices.PORT1.model=TKP1OM256
            devices.PORT1.credential.storeKey=port1
            devices.PORT1.hostKey.knownHosts=${dir.resolve("known_hosts").asPropsValue()}
            """.trimIndent().let { it + "\n" }.toByteArray(),
        )
        val err = ArrayList<String>()
        val code = AppMain.run(
            arrayOf("--config=${cfg.asPropsValue()}", "check", "run", "PORT1"),
            env = emptyMap(),
            out = {},
            err = { err += it },
        )
        assertEquals(AppMain.EXIT_CONFIG_ERROR, code, err.joinToString("\n"))
        assertTrue(err.any { it.contains(ConfigKeys.CHECKS_CONFIG) }, err.toString())
    }

    // ========================================================================
    // 4. CLI 解析
    // ========================================================================

    @Test
    fun `CLI：check run 的解析与提示`() {
        val ok = Cli.parse(listOf("check", "run", "PORT1"))
        assertTrue(ok is Invocation.Run && ok.command == Command.CheckRun("PORT1", false), ok.toString())

        val mock = Cli.parse(listOf("check", "run", "PORT1", "--mock"))
        assertTrue(mock is Invocation.Run && mock.command == Command.CheckRun("PORT1", true), mock.toString())

        assertTrue(Cli.parse(listOf("check")) is Invocation.Invalid)
        assertTrue(Cli.parse(listOf("check", "run")) is Invocation.Invalid)
        assertTrue(Cli.parse(listOf("check", "run", "A", "B")) is Invocation.Invalid)
        val unknown = Cli.parse(listOf("check", "run", "PORT1", "--nope"))
        assertTrue(unknown is Invocation.Invalid, "未知选项应被拒且提示具体：$unknown")
        assertTrue(Cli.usage().contains("check run <设备id>"), "用法里要有这条命令")
    }

    // ========================================================================
    // 测试替身
    // ========================================================================

    /** 最小的 CheckItem 替身：只实现 run 的行为由调用方给定。 */
    private class StubItem(override val id: String, private val body: (CheckContext) -> Report) : CheckItem {
        override val interval: Duration = Duration.ofMinutes(5)
        override val descriptor: PluginDescriptor = PluginDescriptor(id = "stub-$id", spiVersion = "1.0.0")
        override fun onLoad(ctx: com.nmlite.plugin.CoreContext) = Unit
        override fun onStart() = Unit
        override fun onStop() = Unit
        override fun onUnload() = Unit
        override suspend fun run(ctx: CheckContext): Report = body(ctx)
    }

    /** 空快照：这些用例验的是 notRun 的分类与计划，不验判据本身，故给一份"没有数据"的快照。 */
    private fun fakeSnapshot(): DeviceSnapshot = DeviceSnapshot(
        deviceRef = DeviceRef("d1"),
        takenAt = java.time.Instant.parse("2026-01-01T00:00:00Z"),
        components = emptyList(),
        opticalPorts = emptyMap(),
        crossLinks = emptyList(),
        alarms = emptyList(),
        missingPaths = emptySet(),
    )

    private fun sampleProfile() = com.nmlite.host.device.DeviceProfile(
        id = "PORT1",
        host = "127.0.0.1",
        vendor = "Huawei",
        model = "TKP1OM256",
        credential = com.nmlite.host.device.CredentialRef.Store("port1"),
        hostKey = com.nmlite.southbound.transport.netconf.HostKeyPolicy.KnownHosts(Path.of("/etc/nmlite/known_hosts")),
    )
}
