/*
 * OECM — plugin-loader
 * 核心侧服务注入点（审计 / 配置 / 会话）
 *
 * ⚠️ 【为什么这些是"注入点"而不是直接实现】
 *
 *  §6.2 把「宿主服务（配置、凭据、审计、调度、HTTP）」与「会话仲裁」列为
 *  核心的另外两项，但它们由 host / session 两个模块实现（P2 的 task-5 / task-6）。
 *  plugin-loader 处在它们**上游**：它负责把 CoreContext 交给插件，
 *  而 CoreContext 的三个出口（audit / config / acquireSession）必须由下游模块提供。
 *
 *  依赖方向（DOC-EXCHANGE R10 第六节的定稿）：
 *      southbound-model ← plugin-api ← southbound
 *             ↑                ↑
 *             └── plugin-loader / host / session
 *  三者是**兄弟**，互相不得依赖。所以 plugin-loader 只能定义接口（本文件），
 *  由 host / session 在装配期实现并注入 —— 若反向依赖，编译期就成环了。
 *
 * ⚠️ 【默认实现必须"安全地不可用"，不能是"静默地假装可用"】
 *  本文件给每个注入点都提供了默认实现，因为单元测试与插件自检需要能单独起一个
 *  PluginLoader。但默认值的选择有讲究：
 *
 *   - 审计：默认为**内存 append-only 实现**。审计缺失的代价是"事后查不清"，
 *     而直接抛异常会让测试无法进行；内存实现在测试里可读回，在生产装配时
 *     必然被 host 的真实实现替换（见 PluginLoader 的装配注释）。
 *   - 配置：默认为**空配置**。插件读不到 key 会走自己的默认值——这是可接受的降级。
 *   - 会话：默认为**抛异常**。这一条与上面两条不同，是刻意的：
 *     插件申请设备会话却拿到"一个什么也不能做的空会话"，会导致**静默的假成功**
 *     （检查项跑完但一个数据都没取到，报告为"正常"）。抛异常让这种装配错误
 *     在第一次调用时就暴露，而不是在运维看报告时才发现。
 */
package com.oecm.plugin.loader

import com.oecm.plugin.AuditEvent
import com.oecm.plugin.AuditSink
import com.oecm.plugin.ManagedSession
import com.oecm.southbound.model.DeviceRef
import java.time.Clock

/**
 * 设备会话提供方 —— 由 session 模块（§6.2 核心第 4 项）在装配期注入。
 *
 * ⚠️ 【为什么这里是一个接口，而不是让插件直接拿到 session 模块】
 *   §6.2 的约束推理：若插件能自建 SSH 连接，则单设备单会话复用、串行化、
 *   写审计三件事同时失效。所以插件只能经 [com.oecm.plugin.CoreContext.acquireSession]
 *   拿到一个不含底层连接的 [ManagedSession]，而"会话从哪来"由核心决定。
 *
 * ⚠️ 【实现者的两条义务（写给 session 模块的实现者）】
 *   1. 同一 [DeviceRef] 必须**复用同一底层会话**（§9.6）。若每次调用都新建连接，
 *      单设备单会话就没了，且设备侧会因并发触发 21001899（§6.4）。
 *   2. 返回的对象被 PluginLoader 按 [ManagedSession.sessionId] 做**租约计数**：
 *      加载器不会在某个插件卸载时直接关掉一个仍被其它插件持有的会话。
 *      实现方若自己也做引用计数，两者可叠加（加载器只会更晚关，不会更早关）。
 */
interface SessionProvider {
    /**
     * 取得（或复用）某设备的受管会话。
     *
     * @param purpose 用途描述，进审计与日志（§9.1 的 who 需要能看出"谁在打这台设备"）。
     */
    suspend fun acquire(
        dev: DeviceRef,
        purpose: String,
    ): ManagedSession
}

/**
 * 默认会话提供方：未装配 session 模块时**立即失败**。
 *
 * 理由见文件头：会返回"能编译但什么也做不了"的空会话才是最坏的结果。
 */
object UnavailableSessionProvider : SessionProvider {
    override suspend fun acquire(
        dev: DeviceRef,
        purpose: String,
    ): ManagedSession =
        throw IllegalStateException(
            "本进程未装配会话模块（§6.2 核心第 4 项），插件无法申请设备会话。" +
                "这是装配错误而非运行时故障：请在构造 PluginLoader 时注入 SessionProvider " +
                "的真实实现（session 模块）。purpose=$purpose, device=${dev.opaqueId}",
        )
}

/**
 * 插件配置来源 —— 由 host 模块（§6.2 核心第 3 项）在装配期注入。
 *
 * ⚠️ 【key 的命名空间约定：`plugin.<插件 id>.<键>`】
 *   §6.3 要求"插件配置用独立命名空间"，即插件 A 读不到插件 B 的配置。
 *   本接口暴露的是**扁平全局 map**，命名空间由 [NamespacedPluginConfig]
 *   在读取侧用前缀隔离。把隔离放在读取侧（而不是让每个模块各传一份子 map）
 *   是为了让"隔离"这件事**只有一个实现点**——只有一个点，才只有一个地方会写错。
 */
fun interface PluginConfigSource {
    /** 返回全部配置项（扁平、带完整前缀）。实现方无需理解命名空间。 */
    fun raw(): Map<String, String>

    companion object {
        /** 空配置：未装配 host 模块时的默认值。 */
        val EMPTY: PluginConfigSource = PluginConfigSource { emptyMap() }
    }
}

/**
 * 内存版 append-only 审计出口。
 *
 * ⚠️ 【它是 append-only 的，但**提供读取**——这两件事不矛盾】
 *   §9.1 要求落盘形态不可篡改，[AuditSink] 接口因此只暴露 [AuditSink.append]。
 *   而本类是**核心内部**的实现，核心自己要能读回（诊断、测试、以及 host 模块
 *   做落盘转发），故额外提供 [snapshot]。
 *   ⚠️ 插件拿到的不是本类，而是 [ScopedAuditSink]（只转发 append，且钉死插件身份），
 *      所以"插件不可读审计"这条依然成立。
 */
class InMemoryAuditSink : AuditSink {
    private val events = ArrayList<AuditEvent>()
    private val lock = Any()

    override fun append(event: AuditEvent) {
        synchronized(lock) { events.add(event) }
    }

    /** 核心侧读回（不可变快照）。 */
    fun snapshot(): List<AuditEvent> = synchronized(lock) { events.toList() }

    fun size(): Int = synchronized(lock) { events.size }
}

/**
 * 核心服务集合 —— PluginLoader 的全部外部依赖都在这里，便于测试装配。
 *
 * @param audit 审计出口（默认内存实现；生产由 host 注入落盘实现）。
 * @param configSource 插件配置来源（默认空；生产由 host 注入）。
 * @param sessionProvider 会话提供方（默认不可用；生产由 session 模块注入）。
 * @param clock 时钟，注入以便测试对时间相关行为做断言（§15 红线 4 的同款要求：
 *              时间不得由实现硬编码）。
 */
data class CoreServices(
    val audit: AuditSink = InMemoryAuditSink(),
    val configSource: PluginConfigSource = PluginConfigSource.EMPTY,
    val sessionProvider: SessionProvider = UnavailableSessionProvider,
    val clock: Clock = Clock.systemUTC(),
)
