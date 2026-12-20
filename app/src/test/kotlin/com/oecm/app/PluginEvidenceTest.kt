package com.oecm.app

import com.oecm.host.audit.PluginSubjects
import com.oecm.host.audit.Subject
import com.oecm.plugin.Capability
import com.oecm.plugin.PluginState
import com.oecm.plugin.PluginStatus
import com.oecm.plugin.loader.CapabilityRegistration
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
        val evidence =
            PluginEvidence(
                pluginsDir = Path.of("/opt/oecm/plugins"),
                installedJar = "/tmp/oecm-plugin-checkitem.jar",
                statuses =
                    listOf(
                        PluginStatus("plugin-checkitem", PluginState.STARTED),
                        PluginStatus("plugin.cross", PluginState.BLOCKED, "requires capability 'cross-management@1.x'"),
                    ),
                capabilities =
                    listOf(
                        CapabilityRegistration(
                            Capability("check-item.input-power", "1.0.0"),
                            "plugin-checkitem",
                            Any(),
                        ),
                    ),
                auditActions = listOf("app.start", "check-item.start"),
                managedResources = 0,
            )
        val text = evidence.render()
        assertTrue(text.startsWith("=== §1 插件热插拔证据"), text)
        assertTrue(text.contains("本次装载的jar: /tmp/oecm-plugin-checkitem.jar"), text)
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
        val evidence =
            PluginEvidence(
                pluginsDir = tmp,
                installedJar = null,
                statuses = emptyList(),
                capabilities = emptyList(),
                auditActions = emptyList(),
                managedResources = 0,
            )
        val text = evidence.render()
        assertTrue(text.contains("（无已发现插件）"), text)
        assertTrue(text.contains("oecm.demo.pluginJar"), "要告诉使用者怎么喂一个插件进来：$text")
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
        val config =
            AppConfigLoader.load(
                propertiesText =
                    "oecm.plugins.dir=${pluginsDir.asPropsValue()}\n" +
                        "oecm.audit.path=${tmp.resolve("audit.jsonl").asPropsValue()}\n" +
                        // ⚠️ t76：装配真的会打开凭据库/设备表/令牌文件 ⇒ 显式指向临时目录
                        "oecm.credentials.file=${tmp.resolve("oecm-credentials.tsv").asPropsValue()}\n" +
                        "oecm.devices.dir=${tmp.resolve("oecm-devices").asPropsValue()}\n" +
                        "oecm.web.authFile=${tmp.resolve("api-auth.tsv").asPropsValue()}",
            )
        val runtime =
            AppRuntime.assemble(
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

            // ★ 证据 4（t10 的验收点）：审计的**主体字段**就是那个插件。
            //   还原实现在 host 的 `CoreAuditSink.append`（唯一实现点），
            //   这里验的是"app 装配出来的出口确实接上了它"。
            val records = runtime.audit.snapshot()
            val startRecord = records.first { it.action == "check-item.start" }
            assertEquals(
                Subject.Plugin("plugin-checkitem"),
                startRecord.actor.subject,
                "who 必须是插件主体本身，而不是 system:core（那正是 t10 修的缺陷形态）",
            )
            assertEquals(
                "plugin-checkitem",
                startRecord.detail["subject.plugin"],
                "detail 里的身份仍然保留（它是核心写死、插件不可伪造的那把锁）",
            )
            // ★ 按主体查得到（§9.1 的 who 要能用于查询，而不是只能翻 detail）。
            //   ⚠️ 此时只要求"启动"那条：停止审计要等 close()（见本用例末尾）。
            val byPlugin = PluginSubjects.recordsOf(records, "plugin-checkitem")
            assertTrue(
                byPlugin.map { it.action }.contains("check-item.start"),
                "按插件主体应查到启动记录：${byPlugin.map { it.action }}",
            )
            assertTrue(byPlugin.all { it.actor.subject is Subject.Plugin }, "按主体查到的记录主体必须都是插件")
            // ★ 反向对照：核心自己的事件**不得**被误标成插件主体
            assertEquals(
                Subject.System("app-start"),
                records.first { it.action == "app.start" }.actor.subject,
                "非插件事件必须保持核心自己的主体（反解不出来时不得退化成占位主体）",
            )

            // ★ 证据 5（P2 演示目标的可读形态）：证据对象与渲染
            val evidence = PluginEvidence.collect(runtime.loader, runtime.audit, jar.toString())
            assertTrue(evidence.startedIds.contains("plugin-checkitem"), evidence.render())
            assertTrue(evidence.render().contains("check-item.input-power@1.0.0"), evidence.render())
            println(evidence.render())
        } finally {
            runtime.close()
        }

        // ★ 证据 6：卸载时序（§6.3）—— 停插件 + 回收全部受管资源
        val finalRecords = runtime.audit.snapshot()
        assertTrue(finalRecords.map { it.action }.contains("check-item.stop"), "卸载时应落停止审计")
        // ★ 停止审计的**主体**同样必须是插件（否则"这条停止是谁做的"又只能靠 detail）
        assertEquals(
            Subject.Plugin("plugin-checkitem"),
            finalRecords.first { it.action == "check-item.stop" }.actor.subject,
        )
        assertTrue(
            PluginSubjects
                .recordsOf(finalRecords, "plugin-checkitem")
                .map { it.action }
                .containsAll(listOf("check-item.start", "check-item.stop")),
            "按插件主体应查得到它的启停两条记录",
        )
        assertEquals(0, runtime.loader.totalManagedResources(), "卸载后受管资源必须归零")
    }

    /**
     * 找 plugin-checkitem 的 jar：优先环境变量，其次兄弟 worktree 的默认构建产物位置。
     *
     * ⚠️ 找不到时**跳过**而不是失败：jar 是另一个模块的交付物，
     *    "本机还没构建过它"是正常状态，不该让本模块的测试变红。
     */
    private fun findCheckItemJar(): Path? {
        System.getenv("OECM_CHECKITEM_JAR")?.let { raw ->
            val p = Path.of(raw)
            if (Files.isRegularFile(p)) return p
        }
        // ⚠️ 测试 JVM 的工作目录是**模块目录**（app/），而 checkitem 可能位于：
        //    - 兄弟 worktree：<repo>/.worktrees/<其它>/plugin-checkitem/build/libs
        //    - 主工作区：    <repo>/plugin-checkitem/build/libs（该分支合并后就在这）
        //    故从 cwd 逐级上溯去找，而不是写死一个相对路径（写死会在换 worktree 布局时静默跳过）。
        val cwd = Path.of("").toAbsolutePath().normalize()
        var dir: Path? = cwd
        repeat(6) {
            val base = dir ?: return@repeat
            val candidates =
                listOf(
                    base.resolve("plugin-checkitem/build/libs"),
                    base.resolve("checkitem/plugin-checkitem/build/libs"),
                )
            for (libs in candidates) {
                if (!Files.isDirectory(libs)) continue
                Files.list(libs).use { stream ->
                    val found =
                        stream
                            .filter {
                                it.fileName.toString().endsWith(
                                    ".jar",
                                )
                            }.sorted()
                            .findFirst()
                            .orElse(null)
                    if (found != null) return found
                }
            }
            dir = base.parent
        }
        return null
    }
}
