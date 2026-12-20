/*
 * OECM — session
 * 写操作记账（§9.1 / §9.5）
 *
 * ============================================================================
 * §9.1 原文：who = 发起方身份 + 会话 id + RPC message-id
 * ============================================================================
 * 「不可只记设备侧会话——长会话复用会掩盖发起方」。
 * 这句话是三类记录各管一件事的准确表述，本文件的类型按此三分：
 *
 *   subject    —— 【谁】发起（人 / 插件 / 系统作业）
 *   sessionId  —— 【哪个连接】承载（设备侧定位用）
 *   messageId  —— 【哪一次 RPC】（同一会话内区分多次写）
 *   device     —— 【哪台设备】
 *
 * 少任何一个都会产生一类查不清的现场：
 *  - 只有 subject + device：无法在设备日志里对账（找不到那条 RPC）
 *  - 只有 sessionId：定时作业与巡检写进同一条会话时，无法区分是哪次
 *  - 只有 subject：无法判断是哪个连接、哪条报文
 *
 * ============================================================================
 * ⚠️ subject 是 P1 期间发现的设计缺口，本模块落实之
 * ============================================================================
 * §9.1 只写了"人"触发的写。但**定时交叉作业 / 发现算法 / 哨兵巡检**这些
 * 【没有 API 请求的写】只剩设备会话 id —— 恰是最需要追责的无人值守场景
 * 反而没有主体。故 who 泛化为 [WriteSubject]：User / Plugin / System。
 *
 * host 模块（task-5）也有一份主体化设计。本模块【不依赖 host】
 * （依赖方向见 DOC-EXCHANGE R10：session 与 host 平级，互不依赖），
 * 故此处自带一份最小定义，两者语义一致、由 app 层做适配。
 * 若 Lead 决定把它提到 plugin-api，本文件改为 typealias 即可，无逻辑改动。
 */
package com.oecm.session

import com.oecm.southbound.model.DeviceRef
import java.time.Instant

/**
 * 发起方主体（§9.1 的主体化）。
 *
 * ⚠️ 三个分支的存在理由就是"无人值守的写必须有主体"：
 * 把 Plugin/System 合并成 Anonymous 会让审计在最需要它的场景里失去意义
 * —— 定时交叉作业误删一条交叉时，你能查到"是插件干的"，
 * 但查不到"是哪个插件的哪个作业"。
 */
sealed interface WriteSubject {
    /** 人触发的写（经 API）。 */
    data class User(
        val id: String,
    ) : WriteSubject

    /** 插件触发的写（无 API 请求上下文）。 */
    data class Plugin(
        val pluginId: String,
        val jobId: String? = null,
    ) : WriteSubject

    /** 核心自身作业（发现算法 / 哨兵巡检 / 定时交叉作业）。 */
    data class System(
        val jobId: String,
    ) : WriteSubject

    /** 审计字段形式。**不得**含凭据（§9.2）。 */
    fun describe(): String =
        when (this) {
            is User -> "user:$id"
            is Plugin -> if (jobId == null) "plugin:$pluginId" else "plugin:$pluginId#$jobId"
            is System -> "system:$jobId"
        }
}

/**
 * 一条写操作审计记录（§9.1 的 who / what / when / result）。
 *
 * ⚠️ append-only：本类型不可变，且没有对应的读取/修改 API 在本模块暴露
 *    （落盘由 host 的 AuditSink 负责；本模块只负责【产生】记录并交给 sink）。
 */
data class WriteAuditRecord(
    /** what：动作，如 "cross.add" / "config.edit"。 */
    val action: String,
    /** result："ok" / "failed" / "rolled-back"。 */
    val result: String,
    /** who 之一：发起方主体。 */
    val subject: WriteSubject,
    /** who 之二：会话 id（长会话复用下，它与 subject 一起才能定位）。 */
    val sessionId: String,
    /**
     * who 之三：本次写序列中【每一次 RPC】的 message-id。
     *
     * ⚠️ 是列表而非单值：一次写路径包含 get（备份）→ edit-config（candidate）
     *    → commit(confirmed) → commit（确认）等多次 RPC。只记最后一个
     *    message-id 会让"哪一步出的问题"无从查证，而回滚现场恰恰最需要它。
     */
    val messageIds: List<Long>,
    /** when：审计时间戳（核心时钟，§11 C4 提到设备时钟偏差未测，故记核心侧）。 */
    val at: Instant,
    val device: DeviceRef,
    /** 补充细节（端口、目标 datastore、错误摘要等）。**不得放凭据**。 */
    val detail: Map<String, String> = emptyMap(),
) {
    init {
        require(messageIds.isNotEmpty()) {
            "写审计必须包含至少一个 RPC message-id（§9.1）：action=$action"
        }
        require(sessionId.isNotBlank()) { "写审计必须包含会话 id（§9.1）：action=$action" }
    }
}

/**
 * 审计出口。核心的写通道在每次写之后调用 [record]。
 *
 * ⚠️ 与 plugin-api 的 `AuditSink` 的关系：那个是**插件视角**的出口
 *    （只有 action/result/detail，who 由核心补全）。本接口是**核心写通道视角**
 *    的出口，who 已经在 [WriteAuditRecord] 里齐备。
 *    适配到 `AuditSink` 时由核心把 subject/sessionId/messageIds 填进 detail。
 */
fun interface WriteAuditSink {
    fun record(record: WriteAuditRecord)
}

/**
 * 内存审计实现。
 *
 * ⚠️ 仅供测试与无持久化环境使用。生产由 host 提供 append-only 落盘实现。
 *    但**即使这个内存实现也必须 append-only**：它没有 remove/clear 之外的
 *    修改入口，而 clear 标注为 test-only —— 一个能被改写的内存审计会让
 *    "审计只写不改"这条性质在单测里就悄悄失效。
 */
class InMemoryWriteAuditSink : WriteAuditSink {
    private val records = java.util.concurrent.CopyOnWriteArrayList<WriteAuditRecord>()

    override fun record(record: WriteAuditRecord) {
        records.add(record)
    }

    /** 只读快照。 */
    fun snapshot(): List<WriteAuditRecord> = records.toList()

    fun size(): Int = records.size

    fun last(): WriteAuditRecord? = records.lastOrNull()

    /** **仅测试用**：重置。生产路径不得调用（审计不可删）。 */
    internal fun clearForTest() {
        records.clear()
    }
}
