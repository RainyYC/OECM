/*
 * OECM — host
 * 审计记录与日志出口（§9.1）
 */
package com.oecm.host.audit

import java.time.Instant

/**
 * 发起方 + 通道证据（§9.1 的 who 的**全部**三个字段）。
 *
 * ⚠️⚠️ 【为什么要三个字段，且不可省任何一个】
 *
 * §9.1 只给了理由的一半："不可只记设备侧会话——**长会话复用会掩盖发起方**"。
 * 反过来同样成立，只是文档没写：
 *
 *   只记发起方 → **掩盖通道**。同一操作者可能同时经多个会话/多个并发请求下发，
 *   出问题时无法定位"是哪一条 message-id 对应的那次下发"，
 *   也就无法与设备侧日志、抓包、RPC 错误回执对齐。
 *
 * 三个字段各回答一个不同的问题：
 *   - [subject]      **谁**主张了这次写（泛化后的主体，见 Subject.kt）
 *   - [sessionId]    **经由哪条**设备会话（复用同一会话的多次操作靠它区分不了人，
 *                    但反过来，区分人的字段（subject）也区分不了同一人的多次操作）
 *   - [rpcMessageId] **具体哪一次** RPC（NETCONF message-id，§8 的 hello/message-id）
 *
 * ⚠️ [sessionId] 与 [rpcMessageId] **可空**，[subject] **不可空**。
 *    理由：定时交叉作业/发现算法/哨兵巡检没有 API 请求，故没有会话与 message-id；
 *    但它们【一定】有主体（这正是主体化的意义）。反过来，任何写入都不可能没有主体。
 *    于是"必填的恰好是最重要的那个"——这是刻意的字段设计，不是疏漏。
 *
 * ⚠️ 但要注意一个**读侧陷阱**：既然 (sessionId, rpcMessageId) 可空，
 *    下游若按"有会话 id"筛审计，会**恰好漏掉没有 API 请求的那些写**——
 *    也就是主体化要保住的那些。故 [isChannelBacked] 显式给出这个性质，
 *    避免每个调用点各自写 `sessionId != null` 而理解不一。
 */
data class Actor(
    val subject: Subject,
    /** 设备会话 id。无 API 请求的写（定时作业等）为 null。 */
    val sessionId: String? = null,
    /** NETCONF message-id。无 API 请求的写为 null。 */
    val rpcMessageId: String? = null,
) {
    /**
     * 本次操作是否经由一条可对齐的通道（会话 + message-id 都在）。
     *
     * ⚠️ `false` **不代表审计不完整** —— 它代表这是一次"无 API 请求的写"
     *    （§6.4 的定时作业 / §7 发现算法 / 哨兵巡检）。
     *    这类写的主体由 [subject] 承担，且**正是最需要追责的场景**。
     */
    val isChannelBacked: Boolean get() = sessionId != null && rpcMessageId != null

    init {
        // 会话与 message-id 必须同进同出：只记其中一个，对"对齐设备侧日志"没有意义，
        // 却会让人误以为通道可追。要么都给，要么都不给。
        require((sessionId == null) == (rpcMessageId == null)) {
            "sessionId 与 rpcMessageId 必须同时存在或同时缺失：" +
                "只记其一无法对齐设备侧日志，却会制造'通道可追'的错觉。" +
                "实际 sessionId=$sessionId rpcMessageId=$rpcMessageId"
        }
    }
}

/**
 * 一条审计记录（§9.1 的 who / what / when / result 四项）。
 *
 * ⚠️ **不可变**，且**没有任何修改入口** —— append-only 的一半靠这里保证
 *    （另一半靠 [AuditLog] 不暴露 update/delete）。
 *    若本类型有 `var` 字段，append-only 就退化成口头约定。
 *
 * ⚠️ 【为什么是普通 class 而不是 data class】
 *    Kotlin 的 `data class` 要求主构造的**每个参数都必须是属性**（`val`/`var`）。
 *    而本类需要对 `detail` 做**防御性拷贝**（见 [detail] 的说明），
 *    这要求把入参在类体内重新定义成一个不同的属性 —— data class 不允许。
 *
 *    于是这里选择普通 class，并**手写** `equals` / `hashCode` / `toString`
 *    （直接用 detail 的实现，`java.util.Map` 的 equals 语义正是我们要的）。
 *    `copy` 由 [withSeq] / [withDetail] 两个**显式**方法替代：
 *    这样"能改哪两个字段"是被明确列举的，而不是 data class 的万能 `copy`。
 *    对一个审计记录来说，**减少可变更的维度本身就是目标**。
 *
 * @param action 动作，如 `cross.add` / `plugin.unload` / `config.reload`。
 * @param result 结果，用 [AuditResult] 的线级字符串（见该对象）。
 * @param detail 补充细节（设备名、端口、参数摘要等）。
 *               **不得放凭据**（§9.2）—— 由落盘路径的
 *               `com.oecm.host.security.Redactor` 兜底。
 */
class AuditRecord(
    /** 单调递增序号，由 [AuditLog] 在 append 时分配。默认 0 表示"尚未入库"。 */
    val seq: Long = UNASSIGNED,
    val at: Instant,
    val actor: Actor,
    val action: String,
    val result: String,
    detail: Map<String, String> = emptyMap(),
) {
    init {
        require(action.isNotBlank()) { "审计记录的 action 不得为空" }
        require(result.isNotBlank()) { "审计记录的 result 不得为空" }
    }

    /**
     * 补充细节（**防御性拷贝后的**）。
     *
     * ⚠️⚠️ 【这不是洁癖 —— 没有它，审计证据可以被"事后改写"】
     *
     * 若照直存下入参引用，则：
     *
     * ```
     * val d = mutableMapOf("device" to "OCS-1-1")
     * log.append(AuditRecord(..., detail = d))   // 记录里存的是 d 这个引用
     * d["device"] = "这条审计说的操作不存在"        // ★ 已落库的审计被改了
     * ```
     *
     * 本类字段全是 `val`（无法重新赋值），但一个 `val` 指向的 **mutable Map
     * 仍然可变** —— 这正是"不可变对象"最常见的假象。
     *
     * [java.util.Map.copyOf] 同时做到两件事：拷贝内容 + 返回不可修改视图
     * （写入尝试抛 `UnsupportedOperationException`，而不是静默成功）。
     * 用 `detail.toMap()` 不够：它虽然断开与原 map 的联系，
     * 但返回的仍是**可变**的 LinkedHashMap，拿到它的调用方依然能改。
     */
    val detail: Map<String, String> = java.util.Map.copyOf(detail)

    /** 主体的短标识 —— 落盘/展示用，避免每处各写一遍 `actor.subject.id`。 */
    val subjectId: String get() = actor.subject.id

    /**
     * 生成一份改了 `detail` 的新记录（落盘前脱敏用）。
     *
     * ⚠️ 刻意**只**提供这一种字段级改写，而不是 data class 的万能 `copy`：
     *    审计记录应当"生来就定"，改 detail 的唯一正当用途是**脱敏**，
     *    而脱敏只会让信息变少、不会变多。
     */
    fun withDetail(newDetail: Map<String, String>): AuditRecord = AuditRecord(seq, at, actor, action, result, newDetail)

    /** 生成一份只改序号的记录（[AuditLog] 分配序号时用）。 */
    fun withSeq(newSeq: Long): AuditRecord = AuditRecord(newSeq, at, actor, action, result, detail)

    override fun equals(other: Any?): Boolean =
        this === other ||
            (
                other is AuditRecord &&
                    seq == other.seq &&
                    at == other.at &&
                    actor == other.actor &&
                    action == other.action &&
                    result == other.result &&
                    detail == other.detail
            )

    override fun hashCode(): Int {
        var h = seq.hashCode()
        h = 31 * h + at.hashCode()
        h = 31 * h + actor.hashCode()
        h = 31 * h + action.hashCode()
        h = 31 * h + result.hashCode()
        h = 31 * h + detail.hashCode()
        return h
    }

    override fun toString(): String =
        "AuditRecord(seq=$seq, at=$at, who=$subjectId, action=$action, result=$result, detail=$detail)"

    companion object {
        /** 尚未分配序号的占位值。 */
        const val UNASSIGNED: Long = 0L
    }
}
