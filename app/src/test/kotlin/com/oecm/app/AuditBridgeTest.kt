package com.oecm.app

import com.oecm.host.audit.Actor
import com.oecm.host.audit.AuditLog
import com.oecm.host.audit.CoreAuditSink
import com.oecm.host.audit.InMemoryAuditLog
import com.oecm.host.audit.Subject
import com.oecm.plugin.AuditEvent
import com.oecm.session.WriteAuditRecord
import com.oecm.session.WriteSubject
import com.oecm.southbound.model.DeviceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant

/**
 * 审计桥接：**主体（who）必须是"谁做的"，而不是某个占位主体**。
 *
 * 这是 t10（审计 who 修复）在 app 侧的验收点。桥接有两处，都容易写成"能编译、能落盘、
 * 但 who 是错的"——而 who 错了不会报错，只会让审计在**最需要它的时候**（事后追责）失效：
 *
 *   1. [AuditWriteSink]：session 的写审计 → host 的 AuditRecord。
 *      曾经的写法：插件写了但没带作业名时，降级成 `system:plugin-write:<id>`
 *      —— 把插件伪装成系统主体。t10 把 `Subject.Plugin.jobId` 改为可空后，
 *      必须**如实**写 `Subject.Plugin(pluginId)`，且**不得伪造作业名**。
 *   2. [SubjectAwareAuditSink]：插件的 AuditEvent → host 的 AuditRecord。
 *      加载器把插件身份写进 `detail[subject.plugin]`（插件不可伪造），
 *      但记录的主体字段若不还原，落盘就是 `system:core` ⇒ 按主体查不到是哪个插件。
 *
 * ⚠️ 两条**反向**断言同样重要：核心自己的事件不得被误标成插件主体
 *    （"反解不出来就退化成占位主体"是同一类缺陷的另一半）。
 */
class AuditBridgeTest {
    private val clock: Clock = Clock.systemUTC()
    private val device = DeviceRef("10.1.0.1")

    private fun sink(): Pair<CoreAuditSink, AuditLog> {
        val log = InMemoryAuditLog()
        return CoreAuditSink(log, Actor(Subject.System("core")), clock) to log
    }

    // ======================================================================
    // 1. 写审计桥：session.WriteSubject → host.Subject
    // ======================================================================

    @Test
    @DisplayName("★ 插件写、无作业名 ⇒ Subject.Plugin(pluginId)，jobId 为 null（不伪造作业名，也不伪装成 System）")
    fun `写审计的插件主体`() {
        val (core, log) = sink()
        val bridge = AuditWriteSink(core)

        bridge.record(write(subject = WriteSubject.Plugin("plugin.cross", jobId = null)))

        val record = log.snapshot().single()
        val subject = record.actor.subject
        assertEquals(Subject.Plugin("plugin.cross"), subject, "主体必须是插件本身：$subject")
        assertEquals(
            false,
            (subject as Subject.Plugin).hasJob,
            "没有作业名时 jobId 必须是 null（『不隶属任何作业』是确定的事实，不是『不知道』）",
        )
        assertEquals("plugin:plugin.cross", subject.id)
        // 附带信息仍然保留（设备 / sessionId / messageIds），便于对账
        assertEquals(device.opaqueId, record.detail["device"])
        assertEquals("plugin:plugin.cross", record.detail["subject"])
    }

    @Test
    @DisplayName("插件写、带作业名 ⇒ Subject.Plugin(pluginId, jobId)；User/System 原样映射")
    fun `写审计的其他主体`() {
        val (core, log) = sink()
        val bridge = AuditWriteSink(core)

        bridge.record(write(subject = WriteSubject.Plugin("plugin.cross", jobId = "sweep-42")))
        bridge.record(write(subject = WriteSubject.User("alice")))
        bridge.record(write(subject = WriteSubject.System("sentinel-1")))

        val subjects = log.snapshot().map { it.actor.subject }
        assertEquals(
            listOf(
                Subject.Plugin("plugin.cross", "sweep-42"),
                Subject.User("alice"),
                Subject.System("sentinel-1"),
            ),
            subjects,
        )
    }

    @Test
    @DisplayName("Actor 的会话与 message-id 同进同出：只有唯一 message-id 时才带上通道")
    fun `写审计的通道字段`() {
        val (core, log) = sink()
        val bridge = AuditWriteSink(core)

        // 唯一 message-id ⇒ 通道可对齐，两项都写。
        // ⚠️ [WriteAuditRecord] 强制"至少一个 message-id"（§9.1：写审计必须能对账），
        //    故"零个"这一档在类型上不可构造，这里只钉"唯一"与"多个"两种。
        bridge.record(write(subject = WriteSubject.System("s1"), messageIds = listOf(7L)))
        bridge.record(write(subject = WriteSubject.System("s2"), messageIds = listOf(1L, 2L)))

        val actors = log.snapshot().map { it.actor }
        assertEquals("sess-1", actors[0].sessionId)
        assertEquals("7", actors[0].rpcMessageId)
        assertEquals(true, actors[0].isChannelBacked)
        // 多个 message-id 无法指向"一条"通道 ⇒ 两者都不写（Actor 的 init 也会拒绝只写一半）
        assertEquals(null, actors[1].sessionId)
        assertEquals(null, actors[1].rpcMessageId)
        assertEquals(false, actors[1].isChannelBacked)
    }

    // ======================================================================
    // 2. 插件事件桥：detail[subject.plugin] → Subject.Plugin
    // ======================================================================

    @Test
    @DisplayName("★ 插件事件 ⇒ 主体是 Subject.Plugin（host 的 CoreAuditSink 还原）；带申报作业名时一并带上")
    fun `插件事件的主体还原`() {
        val (core, log) = sink()

        // ⚠️ 刻意用 `core.append(event)`（而不是 app 里的某个包装类）：装配层**没有**自己的还原实现，
        //    这里验的就是"host 那个唯一实现点"在 app 的装配里确实生效。
        core.append(
            AuditEvent(
                action = "check-item.start",
                result = "ok",
                detail =
                    mapOf(
                        "subject.plugin" to "plugin-checkitem",
                        "checkId" to "3",
                    ),
            ),
        )
        core.append(
            AuditEvent(
                action = "check-item.run",
                result = "ok",
                detail =
                    mapOf(
                        "subject.plugin" to "plugin-checkitem",
                        "subject.jobId" to "sweep-7",
                    ),
            ),
        )

        val records = log.snapshot()
        assertEquals(Subject.Plugin("plugin-checkitem"), records[0].actor.subject)
        assertEquals(false, (records[0].actor.subject as Subject.Plugin).hasJob)
        assertEquals(Subject.Plugin("plugin-checkitem", "sweep-7"), records[1].actor.subject)
        // detail 原样保留（含核心写死的身份键与插件自己的业务键）
        assertEquals("3", records[0].detail["checkId"])
        assertEquals("plugin-checkitem", records[0].detail["subject.plugin"])
        // 插件事件不来自 API 通道 ⇒ 两个通道字段都为 null（Actor 强制同进同出）
        assertEquals(false, records[0].actor.isChannelBacked)
    }

    @Test
    @DisplayName("★ 反向对照：非插件事件保持核心自己的主体，不得被误标/退化成占位主体")
    fun `非插件事件的主体不被改写`() {
        val (core, log) = sink()

        core.append(AuditEvent(action = "app.start", result = "ok"))
        core.append(AuditEvent(action = "weird", result = "ok", detail = mapOf("subject.plugin" to "   ")))

        val subjects = log.snapshot().map { it.actor.subject }
        assertEquals(
            listOf(Subject.System("core"), Subject.System("core")),
            subjects,
            "没有可反解的插件身份时，必须用核心自己的主体，而不是猜一个",
        )
    }

    // ------------------------------------------------------------------ 工具

    private fun write(
        subject: WriteSubject,
        messageIds: List<Long> = listOf(1L),
    ) = WriteAuditRecord(
        action = "cross.add",
        result = "ok",
        subject = subject,
        sessionId = "sess-1",
        messageIds = messageIds,
        at = Instant.now(clock),
        device = device,
        detail = mapOf("port" to "PORT-1-1-1"),
    )
}
