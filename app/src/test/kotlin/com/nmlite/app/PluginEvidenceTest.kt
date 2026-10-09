package com.nmlite.app

import com.nmlite.plugin.PluginState
import com.nmlite.plugin.PluginStatus
import com.nmlite.plugin.loader.CapabilityRegistration
import com.nmlite.plugin.Capability
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * 插件热插拔证据 —— **P2 的演示目标**：装载 → 能力注册 → 启动 → 落审计。
 *
 * ⚠️ 这里刻意**不**调用 `CheckItem.run()`："跑出检查结果"需要检查引擎（P3），
 *    引擎负责按 §15 构造 CheckContext 并注入快照与判据配置。
 *    P2 要证明的是热插拔链路成立，那是一条**不需要设备、不需要引擎**的链路。详见 Demo.kt 文件头。
 *
 * [从真 jar 装载（跨模块集成）] 用的是 plugin-checkitem 的真实构建产物：
 * 找不到 jar 就跳过（`assumeTrue`）——它不是本模块的交付物，
 * 但它落地后，"装配 → 装载 → 能力 → 审计 → 卸载回收"这条链必须在这里被真的走一遍。
 */
class PluginEvidenceTest {

    @TempDir
    lateinit var tmp: Path

    @Test
    @DisplayName("证据渲染：状态/原因/能力/审计动作/受管资源数都在，且 BLOCKED 的原因必须显式提示")
    fun `证据渲染`() {
        val evidence = PluginEvidence(
            pluginsDir = Path.of("/opt/nmlite/plugins"),
            installedJar = "/tmp/nmlite-plugin-checkitem.jar",
            statuses = listOf(
                PluginStatus("plugin-checkitem", PluginState.STARTED),
                PluginStatus("plugin.cross", PluginState.BLOCKED, "requires capability 'cross-management@1.x'"),
            ),
            capabilities = listOf(
                CapabilityRegistration(Capability("check-item.input-power", "1.0.0"), "plugin-checkitem", Any()),
            ),
            auditActions = listOf("app.start", "check-item.start"),
            managedResources = 0,
        )
        val text = evidence.render()
        assertTrue(text.startsWith("=== §1 插件热插拔证据"), text)
        assertTrue(text.contains("本次装载的jar: /tmp/nmlite-plugin-checkitem.jar"), text)
        assertTrue(text.contains("STARTED  plugin-checkitem"), text)
        assertTrue(text.contains("BLOCKED  plugin.cross"), text)
        assertTrue(text.contains("requires capability 'cross-management@1.x'"), "BLOCKED 必须带原因：$text")
        assertTrue(text.contains("check-item.input-power@1.0.0  ← plugin-checkitem"), text)
        assertTrue(text.contains("check-item.start"), text)
        assertTrue(text.contains("受管资源    : 0 项"), text)
        assertTrue(text.contains("BLOCKED = 等依赖") && text.contains("DISABLED = 需人工修"), text)

        assertEquals(listOf("plugin-checkitem"), evidence.startedIds)
        println(text)
    }

    @Test
    @DisplayName("空目录：证据也必须有结论（「没有插件」与「插件都没起来」必须能区分）")
    fun `空目录的证据`() {
        val evidence = PluginEvidence(
            pluginsDir = tmp,
            installedJar = null,
            statuses = emptyList(),
            capabilities = emptyList(),
            auditActions = emptyList(),
            managedResources = 0,
        )
        val text = evidence.render()
        assertTrue(text.contains("（无已发现插件）"), text)
        assertTrue(text.contains("nmlite.demo.pluginJar"), "要告诉使用者怎么喂一个插件进来：$text")
        assertTrue(text.contains("能力注册表  : （空"), text)
        assertEquals(emptyList<String>(), evidence.startedIds)
    }

    @Test
    @DisplayName("★ 从真 jar 装载（跨模块集成）：STARTED + 能力注册 + check-item.start 审计；卸载后 stop 审计与资源归零")
    fun `从真 jar 装载`() {
        val jar = findCheckItemJar()
        assumeTrue(jar != null, "未找到 plugin-checkitem 的构建产物（jar）；本用例跳过（它不是本模块的交付物）")

        val pluginsDir = tmp.resolve("plugins")
        Files.createDirectories(pluginsDir)
        val config = AppConfigLoader.load(
            propertiesText = "nmlite.plugins.dir=$pluginsDir\nnmlite.audit.path=${tmp.resolve("audit.jsonl")}",
        )
        val runtime = AppRuntime.assemble(
            config,
            AssemblyOverrides(startWatcher = false, discoverPlugins = false),
        )

        try {
            val outcome = runtime.loader.install(jar!!)
            assertTrue(outcome.succeeded, "装载应当成功，实际 $outcome")

            // ⚠️ install() 只把 jar 登记为 DISCOVERED（不加载类、不调 onLoad/onStart）：
            //    真正的"加载 → 依赖校验 → 启动"由 reconcile() 推动。
            //    这个两步语义值得钉住——它是"装载"与"启动"可分别观测的前提。
            assertEquals(PluginState.DISCOVERED, runtime.loader.status("plugin-checkitem")?.state)
            val newlyStarted = runtime.loader.reconcile()
            assertTrue(newlyStarted.contains("plugin-checkitem"), "reconcile 应当启动它，实际 $newlyStarted")

            // ★ 证据 1：状态走到 STARTED（BLOCKED/DISABLED 会带原因，那也是"架构正确工作"，
            //    但本用例走的是 happy path，要求 STARTED）
            val status = runtime.loader.status("plugin-checkitem")
            assertEquals(PluginState.STARTED, status?.state, "插件未启动：${status?.reason}")

            // ★ 证据 2：能力注册表出现 check-item.input-power@1.0.0
            val cap = runtime.loader.registry.lookup("check-item.input-power")
            assertEquals("plugin-checkitem", cap?.pluginId, "能力未注册或提供方不对：${runtime.loader.registry.snapshot()}")

            // ★ 证据 3：审计落了 check-item.start（§9.1：插件只描述做了什么，who 由核心补全）
            val actions = runtime.audit.snapshot().map { it.action }
            assertTrue(actions.contains("check-item.start"), "缺少启动审计：$actions")

            // ★ 证据 4：插件身份可追溯（loader 写死 `subject.plugin`，插件不可伪造）
            val startRecord = runtime.audit.snapshot().first { it.action == "check-item.start" }
            assertEquals(
                "plugin-checkitem",
                startRecord.detail["subject.plugin"],
                "插件身份不得在审计里丢失（§9.1 的 who）",
            )
            // ⚠️ 已知跨模块缺口（已上报，不在此擅自"翻译"）：记录的主体字段仍是 system:core，
            //    因为 host 的 Subject.Plugin 要求 jobId **必填**，而 loader 的保留键策略
            //    （subject. 前缀一律剔除）让插件无法提供 subject.jobId。
            //    故身份目前只能从 detail 追溯。修法需要 loader/host 两侧的决定，不是 app 能定的。

            // ★ 证据 5（P2 演示目标的可读形态）：证据对象与渲染
            val evidence = PluginEvidence.collect(runtime.loader, runtime.audit, jar.toString())
            assertTrue(evidence.startedIds.contains("plugin-checkitem"), evidence.render())
            assertTrue(evidence.render().contains("check-item.input-power@1.0.0"), evidence.render())
            println(evidence.render())
        } finally {
            runtime.close()
        }

        // ★ 证据 6：卸载时序（§6.3）—— 停插件 + 回收全部受管资源
        val actions = runtime.audit.snapshot().map { it.action }
        assertTrue(actions.contains("check-item.stop"), "卸载时应落停止审计：$actions")
        assertEquals(0, runtime.loader.totalManagedResources(), "卸载后受管资源必须归零")
    }

    /**
     * 找 plugin-checkitem 的 jar：优先环境变量，其次兄弟 worktree 的默认构建产物位置。
     *
     * ⚠️ 找不到时**跳过**而不是失败：jar 是另一个模块的交付物，
     *    "本机还没构建过它"是正常状态，不该让本模块的测试变红。
     */
    private fun findCheckItemJar(): Path? {
        System.getenv("NMLITE_CHECKITEM_JAR")?.let { raw ->
            val p = Path.of(raw)
            if (Files.isRegularFile(p)) return p
        }
        // ⚠️ 测试 JVM 的工作目录是**模块目录**（app/），而 checkitem 是 app 工作树的兄弟目录，
        //    故相对路径有两级差；两个候选都试，避免绑死在 Gradle 的某一个工作目录约定上。
        val cwd = Path.of("").toAbsolutePath().normalize()
        val candidates = listOf(
            cwd.resolve("../checkitem/plugin-checkitem/build/libs"),
            cwd.resolve("../../checkitem/plugin-checkitem/build/libs"),
            cwd.resolve("../../../checkitem/plugin-checkitem/build/libs"),
        )
        for (libs in candidates) {
            if (!Files.isDirectory(libs)) continue
            Files.list(libs).use { stream ->
                val found = stream.filter { it.fileName.toString().endsWith(".jar") }.sorted().findFirst().orElse(null)
                if (found != null) return found
            }
        }
        return null
    }
}
