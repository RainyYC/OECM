/*
 * OECM — plugin-loader (loaderTest)
 * 审计主体化：插件身份不可伪造 + 作业名可表达（§9.1 / §6.3）
 *
 * ============================================================================
 * 【本文件防的是一处真实缺陷的两个半边】
 *
 * 缺陷形态：插件发起的审计事件，主体字段不是插件（退化成 core），
 * 于是 §9.1 的 who 对插件事件**按主体查不到**。它由三处合起来造成：
 *   ① host 的 `Subject.Plugin` 的 jobId 必填（没有"没有作业"的表达方式）；
 *   ② 本模块的 `AUDIT_KEY_JOB` **只定义、从不写入**；
 *   ③ 本模块把插件自填的 `subject.*` 一律剔除（这条**必须保留**，防近似键伪造），
 *      于是插件也无法自己提供作业名。
 *
 * 本文件钉住 ②③ 的修复与不变式：
 *   - 插件身份（`subject.plugin`）**始终**由核心写死，插件自填一律剔除/覆盖；
 *   - 作业名由插件**申报**（`detail["jobId"]`）→ 核心规范化后写入 `subject.jobId`；
 *   - **没有申报就完全不写该键** —— 核心不造 `"unknown"` 这类占位符
 *     （造假作业号会让审计读者以为存在一个并不存在的作业）；
 *   - 申报不合法（含 `#` / 超长 / 带空白）→ 不提升，并写入原因键（不静默丢弃）。
 *
 * ⚠️ 每条关键断言都做过变异验证（改坏实现 → 确认变红 → 还原），
 *    变异记录见提交信息。
 * ============================================================================
 */
package com.oecm.plugin.loader

import com.oecm.plugin.AuditEvent
import com.oecm.plugin.PluginState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

class AuditSubjectTest : LoaderTestBase() {
    // ========================================================================
    // 一、插件身份不可伪造（既有不变式，必须继续成立）
    // ========================================================================

    @Test
    @DisplayName("★ 不可伪造：插件自填的 subject.* 与近似键一律剔除，身份由核心写死")
    fun pluginCannotForgeItsIdentity() {
        val forged =
            AuditEvent(
                action = "cross.add",
                result = "ok",
                detail =
                    mapOf(
                        "subject.plugin" to "冒充的插件",
                        "subject.pluginId" to "另一个冒充",
                        "subject.jobId" to "冒充的作业",
                        "who" to "人",
                        "device" to "OXC-1",
                    ),
            )

        val result = subjectivizeAudit(forged, "real-plugin")

        assertEquals("real-plugin", result.detail[AUDIT_KEY_PLUGIN], "核心写的主体必须赢")
        assertNull(result.detail["subject.pluginId"], "近似键必须被剔除")
        assertNull(result.detail["who"], "近似键必须被剔除")
        assertEquals("OXC-1", result.detail["device"], "非主体字段原样保留")
        assertNull(
            result.detail[AUDIT_KEY_JOB],
            "插件直接填 subject.jobId 不算数（保留前缀是防伪造的一部分）；" +
                "必须经 $AUDIT_CLAIM_JOB 申报",
        )
    }

    // ========================================================================
    // 二、作业名：申报 → 提升；没申报 → 完全不写（不造占位符）
    // ========================================================================

    @Test
    @DisplayName("★ 作业事件：插件申报的作业名被提升为核心拥有的 subject.jobId")
    fun declaredJobLabelIsPromoted() {
        val event =
            AuditEvent(
                action = "fake.start",
                result = "ok",
                detail = mapOf(AUDIT_CLAIM_JOB to "round-42", "device" to "OXC-1"),
            )

        val result = subjectivizeAudit(event, "discovery")

        assertEquals("discovery", result.detail[AUDIT_KEY_PLUGIN])
        assertEquals("round-42", result.detail[AUDIT_KEY_JOB])
        assertNull(
            result.detail[AUDIT_CLAIM_JOB],
            "申报键在提升后必须从 detail 移除：同一信息留两处会让人无法判断哪个是权威",
        )
        assertEquals("OXC-1", result.detail["device"])
    }

    @Test
    @DisplayName("★ 生命周期事件：没有作业就完全不写 subject.jobId（不得填 unknown/占位符）")
    fun lifecycleEventCarriesNoJobKey() {
        val event =
            AuditEvent(
                action = "fake.start",
                result = "ok",
                detail = mapOf("origin" to "onStart"),
            )

        val result = subjectivizeAudit(event, "checkitem", origin = "onStart")

        assertEquals("checkitem", result.detail[AUDIT_KEY_PLUGIN], "主体仍是插件本身")
        assertNull(
            result.detail[AUDIT_KEY_JOB],
            "没有作业时不得写入任何作业名（含 'unknown' / pluginId 之类的占位符）——" +
                "那会制造'审计里有作业、实际没有'的新误导",
        )
        assertNull(result.detail[AUDIT_KEY_JOB_REJECTED], "没有申报 ≠ 申报错了，不应记原因")
        assertEquals("onStart", result.detail[AUDIT_KEY_ORIGIN])
    }

    @Test
    @DisplayName("空白申报视为'没有作业'（用空串表达'没有'是占位符习惯）")
    fun blankClaimIsTreatedAsAbsent() {
        for (blank in listOf("", "   ", "\t")) {
            val result =
                subjectivizeAudit(
                    AuditEvent("fake.start", "ok", mapOf(AUDIT_CLAIM_JOB to blank)),
                    "p",
                )
            assertNull(result.detail[AUDIT_KEY_JOB], "空白申报不得变成作业名：'$blank'")
            assertNull(result.detail[AUDIT_KEY_JOB_REJECTED], "空白 = 没申报，不该报错：'$blank'")
            assertNull(result.detail[AUDIT_CLAIM_JOB])
        }
    }

    @Test
    @DisplayName("★ 非法申报不提升，但必须留下原因（不静默丢弃插件侧的 bug）")
    fun invalidClaimIsRejectedWithReason() {
        val cases =
            mapOf(
                "a#b" to "'#'",
                "x".repeat(129) to "过长",
                "job id" to "空白",
            )
        for ((claim, expectedHint) in cases) {
            val result =
                subjectivizeAudit(
                    AuditEvent("fake.start", "ok", mapOf(AUDIT_CLAIM_JOB to claim)),
                    "p",
                )
            assertNull(
                result.detail[AUDIT_KEY_JOB],
                "非法的作业名不得进 subject.jobId（实际=${result.detail[AUDIT_KEY_JOB]}）",
            )
            val reason = result.detail[AUDIT_KEY_JOB_REJECTED]
            assertNotNull(reason, "拒绝必须留下原因，否则'为什么这条不带作业'查不出：claim=$claim")
            assertTrue(
                reason!!.contains(expectedHint),
                "原因应指出具体问题（期望含 $expectedHint）：$reason",
            )
            assertNull(result.detail[AUDIT_CLAIM_JOB], "非法申报也不得原样落盘")
        }
    }

    @Test
    @DisplayName("作业名的规范化是纯函数：真实形态接受、越界形态拒绝")
    fun jobLabelNormalization() {
        // 调度器与插件侧的常见真实形态
        for (ok in listOf("job-7", "round-42", "discovery-7", "sentry-sweep-2024-06-01T00:00Z", "a.b_c")) {
            assertEquals(ok, normalizeJobLabel(ok), "应接受：$ok")
            assertNull(jobLabelRejection(ok), "不应报错：$ok")
        }
        assertEquals("trimmed", normalizeJobLabel("  trimmed\t"), "两端空白应被去掉后可接受")
        assertNull(normalizeJobLabel(null))
        assertNull(normalizeJobLabel("has space"))
        assertNull(normalizeJobLabel("has#hash"))
        assertNull(normalizeJobLabel("x".repeat(129)))
    }

    // ========================================================================
    // 三、经真实加载器（编译 → 投放 → ServiceLoader → onStart → 审计落 sink）
    // ========================================================================

    @Test
    @DisplayName("★ 端到端：插件作业事件的审计主体 = 该插件 + 真实作业名")
    fun pluginJobEventCarriesSubjectThroughRealLoader() {
        val h = newHarness()
        try {
            h.fakePlugin(simpleSpec(id = "jobber").copy(auditJobId = "round-42"))
            h.loader.discoverAndStart()
            assertEquals(PluginState.STARTED, h.loader.status("jobber")?.state)

            val event = sinkEvent(h, "fake.start")
            assertEquals("jobber", event.detail[AUDIT_KEY_PLUGIN], "身份由核心写死")
            assertEquals("round-42", event.detail[AUDIT_KEY_JOB], "作业名来自插件申报")
            assertNull(event.detail[AUDIT_CLAIM_JOB], "申报键不得原样落盘")
        } finally {
            h.cleanup()
        }
    }

    @Test
    @DisplayName("★ 端到端：插件生命周期事件的主体 = 该插件，且**没有**作业键")
    fun pluginLifecycleEventCarriesPluginSubjectWithoutJob() {
        val h = newHarness()
        try {
            h.fakePlugin(simpleSpec(id = "lifecycler"))
            h.loader.discoverAndStart()

            val event = sinkEvent(h, "fake.start")
            assertEquals("lifecycler", event.detail[AUDIT_KEY_PLUGIN])
            assertNull(
                event.detail[AUDIT_KEY_JOB],
                "生命周期事件没有作业，不得出现任何作业名（这正是'退化成 core'缺陷的另一半）",
            )
        } finally {
            h.cleanup()
        }
    }

    // ========================================================================
    // 四、跨模块集成：装载**真 jar**（plugin-checkitem）并触发其 onStart
    // ========================================================================

    @Test
    @DisplayName("★ 跨模块：从真 jar（oecm-plugin-checkitem）装载并触发 onStart，审计主体=该插件")
    fun realPluginJarCarriesPluginIdentity() {
        val candidate = checkitemJarOrNull()
        assumeTrue(
            candidate != null,
            "未找到 plugin-checkitem 的 jar（需先 :plugin-checkitem:jar；" +
                "或用 -Doecm.checkitem.jar=<路径> 指定）。" +
                "本用例在 jar 缺失时跳过而非失败——它是集成证据，不是本模块的编译前置。",
        )
        val jar = candidate!!

        val h = newHarness()
        try {
            Files.copy(jar, h.pluginsDir.resolve(jar.fileName), StandardCopyOption.REPLACE_EXISTING)
            h.loader.discoverAndStart()

            assertEquals(
                PluginState.STARTED,
                h.loader.status("plugin-checkitem")?.state,
                "真 jar 应能被装载并启动：${h.loader.statuses()}",
            )

            // 插件的 onStart 会落一条 action = "check-item.start" 的审计
            val event = sinkEvent(h, "check-item.start")
            assertEquals("plugin-checkitem", event.detail[AUDIT_KEY_PLUGIN], "真插件事件的身份")
            assertNull(event.detail[AUDIT_KEY_JOB], "该插件的 onStart 不隶属任何作业")
            assertEquals("3", event.detail["checkId"], "插件自填的业务字段应保留")
        } finally {
            h.cleanup()
        }
    }

    // ========================================================================
    // 工具
    // ========================================================================

    private fun sinkEvent(
        h: Harness,
        action: String,
    ): AuditEvent {
        val sink = h.services.audit as InMemoryAuditSink
        val event = sink.snapshot().singleOrNull { it.action == action }
        assertNotNull(
            event,
            "审计 sink 里应有 action=$action 的事件；实际=${sink.snapshot().map { it.action }}",
        )
        return event!!
    }

    /**
     * 找 plugin-checkitem 的 jar。
     *
     * ⚠️⚠️ 【只接受"确实含 SPI 声明"的 jar，不按路径存在与否判定】
     *
     * 理由是一个真实踩到的坑：本仓的 `plugin-checkitem` 模块在**未合入插件实现**的分支上
     * 也能构建成功，产出一个只有清单、没有类也没有 `META-INF/services` 的**空 jar**。
     * 若只看"路径存在"，本用例会拿到那个空 jar，然后失败在"插件未启动"上 ——
     * 而真实原因是"这个 jar 根本不是插件产物"，错误信息指向完全错的地方。
     * 故按**内容**判定；都不合格就 skip（本用例是集成证据，不是本模块的编译前置）。
     *
     * 搜索顺序：显式系统属性（CI / 其它布局）> 本 worktree 的常规产物路径
     * > 本次开发的多 worktree 布局（plugin-checkitem 在兄弟 worktree 里）。
     */
    private fun checkitemJarOrNull(): Path? =
        listOf(
            System.getProperty("oecm.checkitem.jar"),
            "plugin-checkitem/build/libs/oecm-plugin-checkitem-0.1.0-P1.jar",
            "../plugin-checkitem/build/libs/oecm-plugin-checkitem-0.1.0-P1.jar",
            "../../checkitem/plugin-checkitem/build/libs/oecm-plugin-checkitem-0.1.0-P1.jar",
        ).filterNotNull()
            .map { Path.of(it) }
            .firstOrNull { Files.isRegularFile(it) && declaresPluginService(it) }

    /** 该 jar 是否声明了插件实现（空 jar 会在这一步被挡掉，见 [checkitemJarOrNull]）。 */
    private fun declaresPluginService(jar: Path): Boolean =
        java.util.jar.JarFile(jar.toFile()).use { jf ->
            val entry = jf.getEntry("META-INF/services/com.oecm.plugin.Plugin") ?: return false
            jf.getInputStream(entry).use { it.readBytes().decodeToString().isNotBlank() }
        }

    @Test
    @DisplayName("作业名契约：本模块写入的键名必须与 host 侧 PluginAuditKeys 逐字一致")
    fun auditKeysMatchHostContract() {
        // ⚠️ host 与 plugin-loader 是**兄弟模块，不得互相依赖**（DOC-EXCHANGE R10），
        //    故契约只能由两侧各自钉住字符串。这条断言把"两侧漂移"变成红：
        //    漂移的症状是"审计里主体字段写进了 A，host 却去读 B"，
        //    表现为按主体一条都查不到，且没有任何报错。
        assertEquals("subject.plugin", AUDIT_KEY_PLUGIN)
        assertEquals("subject.jobId", AUDIT_KEY_JOB)
        assertEquals("jobId", AUDIT_CLAIM_JOB)
        assertEquals("subject.jobId.rejected", AUDIT_KEY_JOB_REJECTED)
        assertFalse(
            AUDIT_CLAIM_JOB.startsWith("subject."),
            "申报键不得落在核心保留前缀下，否则它会被剔除、插件永远无法申报作业",
        )
    }
}
