/*
 * OECM — host
 * 核心侧 AuditSink 实现（§9.1）
 *
 * ============================================================================
 * 【这个类的职责是"补全 who"，不是"再实现一个日志"】
 *
 * plugin-api 的 [AuditSink] 接口只让插件描述 "我做了什么"（action / result / detail）。
 * 而 §9.1 的 who = **发起方身份 + 会话 id + RPC message-id** 是由**核心**在写通道上补全的。
 *
 * 所以这个类的输入是：
 *   - 来自插件的 [com.oecm.plugin.AuditEvent]（action / result / detail）
 *   - 来自核心会话层的 [Actor]（who 的三个字段，核心知道、插件不知道）
 *
 * 输出是落进 [AuditLog] 的一条完整 [AuditRecord]。
 *
 * ⚠️ 插件**无法**影响 who 字段：它们只能调用 [AuditSink.append]，
 *    传入的 [AuditEvent] 里没有 who 字段。这是刻意的设计（§9.1）。
 * ============================================================================
 */
package com.oecm.host.audit

import com.oecm.plugin.AuditEvent
import com.oecm.plugin.AuditSink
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
     * ⚠️⚠️ 【主体解析：这是"插件事件主体退化成 core"那处缺陷的修复点】
     *
     * 插件事件里带着**加载器写死**的 `subject.plugin`（核心已知身份，插件不可伪造，
     * 见 [PluginAuditKeys]）。这里用它构造 [Subject.Plugin]，
     * 而不是沿用构造期那个"核心上下文"的 actor：
     * 沿用会让每条插件事件的主体都是核心自己，§9.1 的 who 对插件事件**按主体查不到**。
     *
     * ⚠️ 三个细节：
     *  1. detail 里**没有** `subject.plugin` 时沿用 [actor] —— 那是核心自己的事件
     *     （核心经 [appendWithActor] 记录），不能硬套成插件主体。
     *  2. 解析失败**不伪造**任何主体名（不填 "core" / "unknown"）：
     *     审计里出现一个查不到来源的主体，比少一条插件归属更坏。
     *  3. 派生出的 actor **不带**通道字段（sessionId / rpcMessageId）：
     *     构造期 actor 的通道是"核心上下文"的通道，不是这条事件的通道；
     *     凭空认领一条可对齐的通道，比没有通道更坏（见 [Actor] 的说明）。
     *
     * ⚠️ detail 里的凭据脱敏在 [FileAuditLog.append] 的 [Redactor.redactMap] 兜底；
     *    此处不再重复做（双重脱敏会让 `***` 这个字符串本身被登记进凭据注册表，
     *    是一个微妙的 bug）。
     */
    override fun append(event: AuditEvent) {
        val subject = PluginSubjects.fromDetail(event.detail)
        val effectiveActor = if (subject != null) Actor(subject) else actor
        appendWithActor(effectiveActor, event.action, event.result, event.detail)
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
    ): AuditRecord =
        log.append(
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
    fun ok(
        action: String,
        detail: Map<String, String> = emptyMap(),
    ): AuditRecord = appendWithActor(actor, action, AuditResult.OK, detail)

    /** 记录一个"失败"的操作（含原因）。 */
    fun fail(
        action: String,
        reason: String,
        detail: Map<String, String> = emptyMap(),
    ): AuditRecord = appendWithActor(actor, action, AuditResult.FAILED, detail + mapOf("reason" to reason))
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
