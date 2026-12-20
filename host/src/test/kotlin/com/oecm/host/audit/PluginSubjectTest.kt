/*
 * OECM — host (test)
 * 插件审计事件的主体：**按主体查得到**（§9.1 缺陷的验收断言）
 *
 * ============================================================================
 * 【本文件是那条缺陷的"红→绿"证据】
 *
 * 缺陷：插件发起的审计事件主体退化成 core ⇒ §9.1 的 who 对插件事件按主体查不到。
 * 修复后必须能：**一条断言就证明"主体字段表达的是插件"**（而不是靠读代码确认），
 * 并且把实现改回"退化成 core"时该断言必须红。
 *
 * 变异验证（改坏实现 → 确认变红 → 还原）覆盖：
 *   M-a  `CoreAuditSink.append` 忽略 detail 里的主体、沿用构造期 actor（退化成 core）
 *   M-b  `Subject.Plugin.id` 忽略 jobId（两种情形混成一个 id，作业维度消失）
 *   M-c  `PluginSubjects.fromDetail` 对没有作业的事件伪造一个 jobId
 *   M-d  `recordsOf` 改用 subjectId 前缀匹配（把 plugin:cross 与 cross-mgmt 混起来）
 * ============================================================================
 */
package com.oecm.host.audit

import com.oecm.plugin.AuditEvent
import com.oecm.plugin.AuditSink
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class PluginSubjectTest {
    private val log = InMemoryAuditLog()

    /** 核心自己的主体（插件事件**不应**落到它上面 —— 那正是本缺陷的形态）。 */
    private val coreActor = Actor(Subject.System("core"))

    private fun sink() =
        CoreAuditSink(
            log = log,
            actor = coreActor,
            clock = Clock.fixed(Instant.parse("2024-06-01T00:00:00Z"), ZoneOffset.UTC),
        )

    /** 加载器在插件事件里写下的主体字段（见 plugin-loader 的 subjectivizeAudit）。 */
    private fun pluginEvent(
        pluginId: String,
        action: String = "cross.add",
        jobId: String? = null,
        extra: Map<String, String> = emptyMap(),
    ) = AuditEvent(
        action = action,
        result = "ok",
        detail =
            buildMap {
                put(PluginAuditKeys.PLUGIN, pluginId)
                if (jobId != null) put(PluginAuditKeys.JOB, jobId)
                putAll(extra)
            },
    )

    // ========================================================================
    // 一、主体模型：两种情形都能表达，且不得用占位符
    // ========================================================================

    @Test
    @DisplayName("★ Subject.Plugin：无作业与有作业是两种可表达的形态（不再被迫二选一）")
    fun pluginSubjectExpressesBothCases() {
        val noJob = Subject.Plugin("checkitem")
        val withJob = Subject.Plugin("discovery", "round-42")

        assertEquals("plugin:checkitem", noJob.id)
        assertEquals("plugin:discovery#round-42", withJob.id)
        assertNull(noJob.jobId)
        assertFalse(noJob.hasJob)
        assertTrue(withJob.hasJob)

        // 回读必须能还原两种形态（审计落盘后可被外部工具读回）
        assertEquals(noJob, Subject.parseOrNull("plugin:checkitem"))
        assertEquals(withJob, Subject.parseOrNull("plugin:discovery#round-42"))
        assertNull(Subject.parseOrNull("plugin:"), "空 id 不得解析成匿名插件主体")
        assertNull(Subject.parseOrNull("plugin:a#"), "只给分界符不得解析成'没有作业的插件'")
    }

    @Test
    @DisplayName("★ 占位符被明确拒绝：不得用空串/空白假装'没有作业'")
    fun placeholderJobNamesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { Subject.Plugin("") }
        assertThrows(IllegalArgumentException::class.java) { Subject.Plugin("p", "") }
        assertThrows(IllegalArgumentException::class.java) { Subject.Plugin("p", "   ") }
        assertThrows(IllegalArgumentException::class.java) { Subject.Plugin("p", "\t") }

        // null 是合法的"没有作业"，与上面那些占位符是**不同**的东西 —— 这正是可空的原因
        assertEquals(null, Subject.Plugin("p").jobId)
    }

    @Test
    @DisplayName("主体 id 的解析对 jobId 里的 '#' 保持'谁'不被改写（只按第一个 '#' 分界）")
    fun parseSplitsOnFirstSeparator() {
        val s = Subject.parseOrNull("plugin:a#b#c")
        assertEquals(Subject.Plugin("a", "b#c"), s, "pluginId 必须只到第一个分界符")
    }

    // ========================================================================
    // 二、detail → 主体（加载器契约的读取侧）
    // ========================================================================

    @Test
    @DisplayName("★ fromDetail：有作业用作业名；没有作业则为 null（不伪造）")
    fun fromDetailNeverFabricatesAJob() {
        assertEquals(
            Subject.Plugin("checkitem"),
            PluginSubjects.fromDetail(mapOf(PluginAuditKeys.PLUGIN to "checkitem")),
            "没有作业键 → jobId 必须是 null，而不是 'unknown'/pluginId+'#start' 之类",
        )
        assertEquals(
            Subject.Plugin("discovery", "round-42"),
            PluginSubjects.fromDetail(
                mapOf(PluginAuditKeys.PLUGIN to "discovery", PluginAuditKeys.JOB to "round-42"),
            ),
        )
        // 空白作业名（异常生产者）→ 归一化成"没有作业"，而不是造一个空名字
        assertEquals(
            Subject.Plugin("p"),
            PluginSubjects.fromDetail(mapOf(PluginAuditKeys.PLUGIN to "p", PluginAuditKeys.JOB to "  ")),
        )
    }

    @Test
    @DisplayName("fromDetail：没有核心写的插件身份 → null（要求调用方用自己的主体，不得退化成 core）")
    fun fromDetailReturnsNullWithoutCoreWrittenIdentity() {
        assertNull(PluginSubjects.fromDetail(emptyMap()))
        assertNull(PluginSubjects.fromDetail(mapOf(PluginAuditKeys.JOB to "job-7")), "只有作业名不算插件主体")
        assertNull(PluginSubjects.fromDetail(mapOf(PluginAuditKeys.PLUGIN to "   ")))
    }

    @Test
    @DisplayName("★ 只认精确的两个键名：近似键一律不构成主体（防宽松匹配带来的伪造面）")
    fun nearMissKeysDoNotFormASubject() {
        val nearMiss =
            mapOf(
                "subject.pluginId" to "冒充",
                "subject.plugin.id" to "冒充",
                "plugin" to "冒充",
                "who" to "冒充",
                "subject" to "冒充",
            )
        assertNull(
            PluginSubjects.fromDetail(nearMiss),
            "近似键不得构成插件主体 —— 否则一个插件只要换个键名就能伪造主体",
        )
    }

    // ========================================================================
    // 三、落盘：主体字段表达的是插件，而不是 core（验收核心）
    // ========================================================================

    @Test
    @DisplayName("★★ 验收核心：插件事件落盘后的主体是【插件】，不是退化的 core")
    fun pluginEventIsStoredUnderThePluginSubject() {
        sink().append(pluginEvent("checkitem", action = "check-item.start"))

        val record = log.snapshot().single()
        assertEquals(
            Subject.Plugin("checkitem"),
            record.actor.subject,
            "插件事件的落盘主体必须是该插件；退化成 ${coreActor.subject} 就是本缺陷",
        )
        assertEquals("plugin:checkitem", record.subjectId)
        assertFalse(
            record.actor.subject is Subject.System,
            "不得退化成 System（不论叫 core 还是别的）",
        )
    }

    @Test
    @DisplayName("★ 两种情形各一条：生命周期事件（无作业）与作业事件（有作业）落盘主体都正确")
    fun lifecycleAndJobEventsBothRecordCorrectly() {
        val s = sink()

        // 情形 1：插件生命周期事件 —— 没有作业，主体就是这个插件
        s.append(pluginEvent("plugin-checkitem", action = "check-item.start"))
        // 情形 2：插件发起的作业 —— 有真实作业名
        s.append(pluginEvent("demo-plugin", action = "cross.add", jobId = "job-7"))

        val records = log.snapshot()
        val lifecycle = records.single { it.action == "check-item.start" }
        val job = records.single { it.action == "cross.add" }

        assertEquals(Subject.Plugin("plugin-checkitem"), lifecycle.actor.subject)
        assertNull((lifecycle.actor.subject as Subject.Plugin).jobId, "生命周期事件没有作业")
        assertEquals("plugin:plugin-checkitem", lifecycle.subjectId)

        assertEquals(Subject.Plugin("demo-plugin", "job-7"), job.actor.subject)
        assertEquals("plugin:demo-plugin#job-7", job.subjectId)
    }

    @Test
    @DisplayName("核心自己的事件仍用核心主体（插件解析不得误伤核心路径）")
    fun coreEventsKeepTheCoreActor() {
        val s = sink()
        s.append(AuditEvent(action = "core.startup", result = "ok", detail = mapOf("version" to "1")))

        val record = log.snapshot().single()
        assertEquals(coreActor.subject, record.actor.subject, "没有 subject.plugin 的事件沿用核心主体")
    }

    @Test
    @DisplayName("★ 派生主体不认领通道：不得凭构造期 actor 伪造 sessionId/message-id")
    fun derivedActorClaimsNoChannel() {
        val withChannel =
            CoreAuditSink(
                log = log,
                actor = Actor(Subject.System("core"), sessionId = "sess-9", rpcMessageId = "42"),
            )
        withChannel.append(pluginEvent("checkitem"))

        val record = log.snapshot().single()
        assertEquals(Subject.Plugin("checkitem"), record.actor.subject)
        assertNull(record.actor.sessionId, "插件事件没有经这条通道，不能凭空认领")
        assertNull(record.actor.rpcMessageId)
        assertFalse(record.actor.isChannelBacked, "不得制造'通道可追'的错觉")
    }

    @Test
    @DisplayName("主体字段在 detail 里保留（诊断用），且核心写入的插件身份不可被近似键顶掉")
    fun detailKeepsSubjectKeysButNoForgery() {
        // 一条**恶意/有 bug** 的插件事件：既想伪造身份、又想伪造作业
        val hostile =
            AuditEvent(
                action = "cross.add",
                result = "ok",
                detail =
                    mapOf(
                        PluginAuditKeys.PLUGIN to "fake-plugin", // 注释：若这条事件**未经加载器**就进来，它就是伪造
                        PluginAuditKeys.JOB to "fake-job",
                        "subject.pluginId" to "另一个伪造",
                    ),
            )
        sink().append(hostile)

        val record = log.snapshot().single()
        // ⚠️ 本测试**故意**不经过加载器：它记录一个事实——host 侧的防线是"只认精确键",
        //    而"谁写的这两个键"由加载器保证（见 plugin-loader 的 AuditSubjectTest）。
        //    此处要钉住的是：近似键不会变出第二个主体字段。
        assertEquals("fake-plugin", record.detail[PluginAuditKeys.PLUGIN], "detail 原样保留（诊断可见）")
        assertEquals("另一个伪造", record.detail["subject.pluginId"], "detail 不做清洗（加载器负责剔除）")
        assertEquals(
            Subject.Plugin("fake-plugin", "fake-job"),
            record.actor.subject,
            "主体只由精确键决定；近似键不得影响它",
        )
    }

    // ========================================================================
    // 四、按主体查（验收口的另一半）
    // ========================================================================

    @Test
    @DisplayName("★★ 按主体查得到：插件名下的生命周期事件与作业事件都能被查出来")
    fun recordsAreQueryableByPlugin() {
        val s = sink()
        s.append(pluginEvent("plugin-checkitem", action = "check-item.start"))
        s.append(pluginEvent("demo-plugin", action = "cross.add", jobId = "job-7"))
        s.append(pluginEvent("demo-plugin", action = "cross.delete", jobId = "job-8"))
        s.append(AuditEvent("core.startup", "ok"))

        val ofDemo = PluginSubjects.recordsOf(log.snapshot(), "demo-plugin")
        assertEquals(listOf("cross.add", "cross.delete"), ofDemo.map { it.action })

        val ofCheck = PluginSubjects.recordsOf(log.snapshot(), "plugin-checkitem")
        assertEquals(listOf("check-item.start"), ofCheck.map { it.action }, "无作业的记录同样按插件查得到")

        assertTrue(PluginSubjects.recordsOf(log.snapshot(), "nonexistent").isEmpty())
    }

    @Test
    @DisplayName("★ 按插件查不是「主体 id 前缀匹配」：plugin:cross 不得命中 plugin:cross-mgmt")
    fun pluginQueryIsNotAStringPrefixMatch() {
        val s = sink()
        s.append(pluginEvent("cross", action = "a"))
        s.append(pluginEvent("cross-mgmt", action = "b"))

        assertEquals(
            listOf("a"),
            PluginSubjects.recordsOf(log.snapshot(), "cross").map { it.action },
            "字符串前缀匹配会把 cross-mgmt 的记录混进 cross 的查询结果",
        )
    }

    // ========================================================================
    // 五、跨模块契约（host 与 plugin-loader 是兄弟模块，不得互相 import）
    // ========================================================================

    @Test
    @DisplayName("★ 主体键名与 plugin-loader 写入的键逐字一致（漂移会让按主体查不到且无报错）")
    fun auditKeysMatchLoaderContract() {
        // 见 plugin-loader 的 AUDIT_KEY_PLUGIN / AUDIT_KEY_JOB / AUDIT_KEY_JOB_REJECTED，
        // 以及其 AuditSubjectTest.auditKeysMatchHostContract（两侧各钉一遍，漂移必红）。
        assertEquals("subject.plugin", PluginAuditKeys.PLUGIN)
        assertEquals("subject.jobId", PluginAuditKeys.JOB)
        assertEquals("subject.jobId.rejected", PluginAuditKeys.JOB_REJECTED)
    }

    @Test
    @DisplayName("CoreAuditSink 仍是 AuditSink（插件只能 append：契约未变）")
    fun coreAuditSinkStillOnlyAppendsForPlugins() {
        val asSink: AuditSink = sink()
        asSink.append(pluginEvent("p"))
        assertEquals(1, log.size)
        assertNotNull(
            log
                .snapshot()
                .single()
                .actor.subject,
        )
    }
}
