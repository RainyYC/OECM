/*
 * OECM — host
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
 *     User(id)                人类操作者，经 API/UI 触发
 *     Plugin(pluginId, jobId?) 插件本身或其某个作业（jobId 为 null = **没有作业**）
 *     System(jobId)           核心自身的后台作业（如哨兵巡检、计划任务）
 *
 * 关键性质：**三种主体都带一个可追责的标识**，没有"未知/匿名"这一档。
 *
 * ⚠️⚠️ 【Plugin 的 jobId 为什么是**可空**的 —— 这是一处真实缺陷的修复】
 *
 * 原设计里 `Plugin(pluginId, jobId)` 的 jobId **必填**，理由是"同一插件可并发多个作业，
 * 只记 pluginId 无法回答'是哪个作业改的'"。这个理由本身没错，但它漏了一种真实情形：
 *
 *   **插件生命周期事件（onLoad / onStart / onStop / onUnload）根本没有作业。**
 *   行为主体就是插件本身，此时不存在任何真实的作业名可填。
 *
 * 于是实现者只有两条路，而两条都是错的：
 *   ① 编一个占位作业名（`"unknown"` / `pluginId+"-start"`）→ 制造"审计里有作业、
 *      实际没有"的新误导，而且它会污染按作业维度的统计；
 *   ② 放弃 `Plugin` 主体，退化成 `System(...)`（app 侧曾退化为
 *      `system:plugin-write:<pluginId>`）→ **按主体查不到插件**，§9.1 的 who 对
 *      插件事件失效：插件身份只剩 detail 里的一个字符串，只能靠文本检索。
 *
 * 两条路都让"追责"落空。故这里把"有没有作业"这件事**显式建模**：
 *   - `Plugin("cross-mgmt", "discovery-7")` → 有作业，仍能回答"是哪个作业改的"
 *   - `Plugin("checkitem")`                → 无作业，主体仍然是这个插件
 *
 * ⚠️ 与"不得伪造"的边界：null **不是**"未知"，它是"本次行为不隶属于任何作业"这个
 *    确定的事实；而空串/占位符是被 init 明确拒绝的（见下）。区分这两者，正是
 *    本类型存在的意义 —— 用占位符表达"没有"，审计读者无法区分"真有这个作业"
 *    与"某人填了个假的"。
 * ============================================================================
 */
package com.oecm.host.audit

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
    data class User(
        val userId: String,
    ) : Subject {
        init {
            require(userId.isNotBlank()) { "User 主体的 userId 不得为空（§9.1 who 不可匿名）" }
        }

        override val id: String get() = "user:$userId"
    }

    /**
     * 插件发起的行为。
     *
     * @param pluginId 插件 id（与 [com.oecm.plugin.PluginDescriptor.id] 一致）。
     *                 **必填且不可伪造** —— 它由核心在加载器侧写死（见 [PluginAuditKeys]），
     *                 插件无法自称是别的插件。
     * @param jobId    作业标识。
     *                 - 插件发起的**作业**（定时检查、发现算法）→ 传真实作业名
     *                   （如调度器分配的 `job-7`），于是"是哪个作业改的"仍可回答。
     *                 - 插件**生命周期事件**（onLoad/onStart/onStop/onUnload）或
     *                   不隶属任何作业的行为 → 传 `null`。
     *
     *                 ⚠️ **不得用占位符表达"没有"**：`""`、`"unknown"`、
     *                 `pluginId+"-start"` 之类都会被 init 拒绝或制造误导。
     *                 区分"没有作业"与"作业叫 unknown"，正是本字段可空的原因（见文件头）。
     */
    data class Plugin(
        val pluginId: String,
        val jobId: String? = null,
    ) : Subject {
        init {
            require(pluginId.isNotBlank()) { "Plugin 主体的 pluginId 不得为空" }
            // ⚠️ 只拒绝"看起来像作业名但不是"的值：null 是合法的"没有作业"，
            //    而空串/纯空白是"填了一个占位符"，它会让审计读者以为存在一个作业。
            require(jobId == null || jobId.isNotBlank()) {
                "Plugin 主体的 jobId 要么是真实作业名、要么为 null（表示没有作业）；" +
                    "不得用空串或空白占位：实际='$jobId'"
            }
        }

        /** 是否隶属于一个具体作业。 */
        val hasJob: Boolean get() = jobId != null

        override val id: String
            get() = if (jobId == null) "plugin:$pluginId" else "plugin:$pluginId#$jobId"
    }

    /**
     * 核心自身的后台作业。
     *
     * @param jobId 作业标识，如 `sentry-sweep-2024-06-01T00:00Z`。
     *              **必填**：System 是最容易被写成"垃圾桶"的主体
     *              （这正是本设计要避免的——见文件头注释），故强制带作业名。
     */
    data class System(
        val jobId: String,
    ) : Subject {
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
        fun parseOrNull(id: String): Subject? =
            when {
                id.startsWith("user:") -> id.removePrefix("user:").takeIf { it.isNotBlank() }?.let(::User)
                id.startsWith("plugin:") -> parsePluginOrNull(id.removePrefix("plugin:"))
                id.startsWith("system:") -> id.removePrefix("system:").takeIf { it.isNotBlank() }?.let(::System)
                else -> null
            }

        /**
         * 解析 `plugin:` 之后的剩余部分：`<pluginId>`（无作业）或 `<pluginId>#<jobId>`（有作业）。
         *
         * ⚠️ 以**第一个** `#` 分界（而不是最后一个）：jobId 里含 `#` 时，
         *    pluginId 仍然只到第一个分界符 —— 这样"谁"永远不会被 jobId 的内容改写。
         *    与 [Plugin.id] 的生成方向严格对称（生成只插一个 `#`）。
         */
        private fun parsePluginOrNull(rest: String): Subject.Plugin? {
            val sep = rest.indexOf('#')
            return when {
                sep < 0 -> rest.takeIf { it.isNotBlank() }?.let { Subject.Plugin(it) }
                else -> {
                    val pluginId = rest.substring(0, sep)
                    val jobId = rest.substring(sep + 1)
                    if (pluginId.isBlank() || jobId.isBlank()) {
                        null
                    } else {
                        Subject.Plugin(pluginId, jobId)
                    }
                }
            }
        }
    }
}
