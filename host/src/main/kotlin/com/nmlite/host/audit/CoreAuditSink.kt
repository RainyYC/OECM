/*
 * NMLite — host
 * 核心侧 AuditSink 实现（§9.1）
 *
 * ============================================================================
 * 【这个类的职责是"补全 who"，不是"再实现一个日志"】
 *
 * plugin-api 的 [AuditSink] 接口只让插件描述 "我做了什么"（action / result / detail）。
 * 而 §9.1 的 who = **发起方身份 + 会话 id + RPC message-id** 是由**核心**在写通道上补全的。
 *
 * 所以这个类的输入是：
 *   - 来自插件的 [com.nmlite.plugin.AuditEvent]（action / result / detail）
 *   - 来自核心会话层的 [Actor]（who 的三个字段，核心知道、插件不知道）
 *
 * 输出是落进 [AuditLog] 的一条完整 [AuditRecord]。
 *
 * ⚠️ 插件**无法**影响 who 字段：它们只能调用 [AuditSink.append]，
 *    传入的 [AuditEvent] 里没有 who 字段。这是刻意的设计（§9.1）。
 * ============================================================================
 */
package com.nmlite.host.audit

import com.nmlite.plugin.AuditEvent
import com.nmlite.plugin.AuditSink
import java.time.Clock
import java.time.Instant

/**
 * 宿主侧 AuditSink 实现。
 *
 * ⚠️ 这里有一个关于**线程绑定**的重要设计约束：
 *
 * [actor] 在创建时固定，而不是每次 append 时从某个 ThreadLocal 取。
 * 理由：
 *   1. ThreadLocal 在协程下是不可靠的（协程可以挂起/恢复在不同线程上）。
 *   2. "一个 AuditSink 实例绑定一个 Actor"的模型更清晰——
 *      CoreContext 为每个插件创建一个独立的 AuditSink，
 *      Actor 正是"这个插件在这个上下文里"的身份。
 *
 * ⚠️ 但 [actor] 是**调用 append 时的默认值**，核心可以在必要时
 *    通过 [appendWithActor] 传入不同的 Actor
 *    （如：插件 A 的代码在 System 主体下运行的场景）。
 */
class CoreAuditSink(
    private val log: AuditLog,
    private val actor: Actor,
    private val clock: Clock = Clock.systemUTC(),
) : AuditSink {

    /**
     * 插件调用的入口 —— **只能描述"做了什么"**，"是谁"由核心补全。
     *
     * ⚠️ detail 里的凭据脱敏在 [FileAuditLog.append] 的 [Redactor.redactMap] 兜底；
     *    此处不再重复做（双重脱敏会让 `***` 这个字符串本身被登记进凭据注册表，
     *    是一个微妙的 bug）。
     */
    override fun append(event: AuditEvent) {
        appendWithActor(actor, event.action, event.result, event.detail)
    }

    /**
     * 核心侧入口 —— 可以指定具体的 Actor（如系统作业、API 处理器绑定的 Actor）。
     *
     * ⚠️ 这个方法**不在** [AuditSink] 接口上——插件拿不到它。
     *    它只供核心的其它部分（调度器、会话层）使用。
     */
    fun appendWithActor(
        actor: Actor,
        action: String,
        result: String,
        detail: Map<String, String> = emptyMap(),
    ): AuditRecord = log.append(
        AuditRecord(
            at = Instant.now(clock),
            actor = actor,
            action = action,
            result = result,
            detail = detail,
        ),
    )

    /**
     * 便捷方法：记录一个"成功"的操作。
     * 大多数审计记录是成功的，这里减少调用方的样板。
     */
    fun ok(action: String, detail: Map<String, String> = emptyMap()): AuditRecord =
        appendWithActor(actor, action, AuditResult.OK, detail)

    /** 记录一个"失败"的操作（含原因）。 */
    fun fail(action: String, reason: String, detail: Map<String, String> = emptyMap()): AuditRecord =
        appendWithActor(actor, action, AuditResult.FAILED, detail + mapOf("reason" to reason))
}

/**
 * 标准结果码。
 *
 * ⚠️ 用字符串常量而非枚举：审计记录要落盘并被外部工具消费，
 *    枚举的 ordinal 不稳定（加一个值就全变），name 比 ordinal 稳定得多。
 *    用常量还允许调用方传自定义结果码，这对"部分成功"类场景很有用。
 */
object AuditResult {
    const val OK = "ok"
    const val FAILED = "failed"
    const val SKIPPED = "skipped"
    const val BLOCKED = "blocked"
    const val REJECTED = "rejected"
}
