/*
 * NMLite — host
 * 审计主体（§9.1「who」的泛化）
 *
 * ============================================================================
 * 【为什么需要主体化 —— 这不是风格问题，是 §9.1 的一处真实设计缺口】
 *
 * §9.1 原文写的是：
 *
 *     who = **发起方身份 + 会话 id + RPC message-id**
 *     （不可只记设备侧会话——长会话复用会掩盖发起方）
 *
 * 这句话的三个字段里，后两个（会话 id、message-id）都是**设备侧**的证据，
 * 只有"发起方身份"是人。而 §9.1 通篇默认写操作由**人**经 API 触发。
 *
 * 但在本系统的实际形态里，**大量写操作根本没有 API 请求**：
 *
 *   - 定时交叉作业（§6.4 的长任务，如 §7 的连纤发现）
 *   - 发现算法（§7，自动增删自环回）
 *   - 哨兵巡检（§14 检查项 8/9 的写流程）
 *
 * 这些路径下，"发起方身份"无处可取；如果 who 只能装人，实现者只有两条路：
 *   ① 填一个占位符（如 "system"）→ 此时"system"是一个**永远无法追责**的垃圾桶；
 *   ② 退化成只记设备会话 id → 恰恰在**最需要追责的场景**（自动改动现网交叉）
 *      反而没有主体。
 *
 * 两条路都让 §9.1 的目的落空。原因是 §9.1 把 who 的含义**绑死在了"人"上**，
 * 而它真正想表达的是"**这次写是谁主张的**"。故本实现把 who 泛化为 [Subject]：
 *
 *     User(id)              人类操作者，经 API/UI 触发
 *     Plugin(pluginId, jobId) 插件发起的作业（含定时任务、发现算法）
 *     System(jobId)         核心自身的后台作业（如哨兵巡检、计划任务）
 *
 * 关键性质：**三种主体都带一个可追责的标识**，没有"未知/匿名"这一档。
 * 且 Plugin 主体携带 jobId —— 同一个插件可能同时跑多个作业，
 * 只记 pluginId 会让"哪个作业改的"重新变成不可答的问题。
 *
 * ⚠️ 与 plugin-api 的关系：`AuditSink.append(event)` 只让插件描述
 *    "我做了什么"（action/result/detail），**"我是谁"由核心补全**。
 *    本文件的 Subject 就是核心补全时写入的那个"谁"。
 * ============================================================================
 */
package com.nmlite.host.audit

/**
 * 审计主体 —— 一次操作的**发起方**（§9.1 的 who 的前半部分）。
 *
 * ⚠️ 用 sealed interface 而非 String：三条主体路径的字段不同
 *    （User 没有 jobId，Plugin/System 没有 userId），
 *    用 String 会让"Plugin 主体却填了 userId"这类错误无法在类型上表达。
 *
 * ⚠️ 顺序敏感：`sessionId` 与 `rpcMessageId` **不在本类型内**，
 *    它们是 [Actor] 的字段。理由：主体回答"谁"，会话与 message-id 回答"经由哪条通道"，
 *    后者对同一次操作可能为空（无 API 请求的写），但主体**永远不能为空**。
 */
sealed interface Subject {

    /** 用于日志与审计落盘的稳定短标识，如 `user:alice` / `plugin:cross-mgmt#job-7`。 */
    val id: String

    /**
     * 人类操作者。
     *
     * @param userId 操作者标识（来自鉴权层，§9.8）。**不得**为空或 "unknown"——
     *               若鉴权信息不可得，调用方应改用 [System]，而不是伪造一个人。
     */
    data class User(val userId: String) : Subject {
        init {
            require(userId.isNotBlank()) { "User 主体的 userId 不得为空（§9.1 who 不可匿名）" }
        }

        override val id: String get() = "user:$userId"
    }

    /**
     * 插件发起的作业。
     *
     * @param pluginId 插件 id（与 [com.nmlite.plugin.PluginDescriptor.id] 一致）。
     * @param jobId    作业标识。**必填**：同一插件可并发多个作业，
     *                 只记 pluginId 无法回答"是哪个作业改的"。
     */
    data class Plugin(val pluginId: String, val jobId: String) : Subject {
        init {
            require(pluginId.isNotBlank()) { "Plugin 主体的 pluginId 不得为空" }
            require(jobId.isNotBlank()) { "Plugin 主体的 jobId 不得为空（同一插件可有多个作业）" }
        }

        override val id: String get() = "plugin:$pluginId#$jobId"
    }

    /**
     * 核心自身的后台作业。
     *
     * @param jobId 作业标识，如 `sentry-sweep-2024-06-01T00:00Z`。
     *              **必填**：System 是最容易被写成"垃圾桶"的主体
     *              （这正是本设计要避免的——见文件头注释），故强制带作业名。
     */
    data class System(val jobId: String) : Subject {
        init {
            require(jobId.isNotBlank()) { "System 主体的 jobId 不得为空（否则退化为不可追责的占位符）" }
        }

        override val id: String get() = "system:$jobId"
    }

    companion object {
        /**
         * 解析 [id] 的逆操作 —— 仅用于**落盘后回读**（审计导出、测试、前端展示）。
         *
         * ⚠️ 生成路径**不得**用本方法：生产代码一律走三个 data class 的构造器，
         *    避免"字符串拼装主体"这种无法被编译器检查的写法。
         */
        fun parseOrNull(id: String): Subject? = when {
            id.startsWith("user:") -> id.removePrefix("user:").takeIf { it.isNotBlank() }?.let(::User)
            id.startsWith("plugin:") -> id.removePrefix("plugin:").split('#', limit = 2)
                .takeIf { it.size == 2 && it.all(String::isNotBlank) }
                ?.let { Plugin(it[0], it[1]) }

            id.startsWith("system:") -> id.removePrefix("system:").takeIf { it.isNotBlank() }?.let(::System)
            else -> null
        }
    }
}
