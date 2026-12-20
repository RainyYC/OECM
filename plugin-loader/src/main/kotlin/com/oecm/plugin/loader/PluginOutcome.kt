/*
 * OECM — plugin-loader
 * 生命周期操作的结果类型
 *
 * ⚠️ 【为什么要有专门的类型，而不是返回 PluginStatus 或 Boolean】
 *
 *  这个项目的核心教训之一是"静默失效"：拿 Boolean 的调用点会漏检，
 *  拿单一错误码的调用点会把"该等"和"该修"混为一谈。装载/卸载的结果
 *  恰好有**四种语义完全不同**的结局，必须让调用方在类型层面被迫区分：
 *
 *    Ok        —— 成功。
 *    Blocked   —— 依赖不满足 / 被依赖方阻塞。**可以自愈**：等条件具备后重试即可能成功。
 *    Rejected  —— 不兼容或损坏（spiVersion / 坏 jar / 描述符非法）。
 *                 **必须人工干预**：重试一万次还是这个结果。
 *    NotFound  —— 根本没有这个插件。多半是运维拼错了 id。
 *
 *  Plugin.kt 的 PluginState 已经把 BLOCKED 与 DISABLED 分开并强制带原因，
 *  这里只是把这个区分**沿用到操作结果上**：若 unload() 只返回一个状态枚举，
 *  调用方就必然要写 `if (state == BLOCKED)` 去猜"这到底是依赖没满足还是卸载被拒"。
 *
 * ⚠️⚠️ 【卸载被拒 = Blocked，且【不存在】任何 force 形态】
 *   §6.2 定稿：「被依赖的插件不允许先于其后继卸载——依赖方仍被引用时，
 *   卸载请求返回 BLOCKED + 列出阻塞它的依赖方，**不提供 force 绕过路径**」。
 *
 *   故本文件里【刻意没有】`force: Boolean` 参数、没有 `UnloadOptions`、
 *   没有 `BlockedButForced` 变体。加任何一个都等于把定稿的"没有后门"
 *   改回"有后门，只是要显式传参"。见 PluginLoader 类注释里的展开论述。
 */
package com.oecm.plugin.loader

import com.oecm.plugin.PluginState
import com.oecm.plugin.PluginStatus

/**
 * 一个"因为依赖了目标插件而被视为阻塞方"的插件。
 *
 * @param pluginId 依赖方（阻塞者）的插件 id。
 * @param capability 它依赖的那个能力（名 + 版本要求），用人可读形式呈现，
 *                   便于运维直接看出"是哪个能力把它拴住了"。
 * @param state 该依赖方当前的状态。只有 LOADED / STARTED 才构成**真正的阻塞**
 *              （它们正持有目标插件的实现对象）；BLOCKED / DISABLED 的声明依赖方
 *              并不持有实现，故不阻塞，仅作提示。
 */
data class DependentRef(
    val pluginId: String,
    val capability: String,
    val state: PluginState,
) {
    /**
     * 该依赖方是否**真的**构成阻塞。
     *
     * ⚠️ 只有 LOADED / STARTED 才算：它们已经 `onLoad` 成功、可能持有目标插件的
     *    实现对象（STARTED 时还已通过它注册了能力），此时抽走提供方会让它们脚下的
     *    实现失效。BLOCKED / DISABLED 的插件从未成功加载或从未启动，
     *    并无引用，把它们算成阻塞会造成**死锁**：
     *    "卸载 A 要先卸 B，而 B 正因缺能力 BLOCKED 着"——两者就都卸不掉了，
     *    且没有任何合法操作能解开。
     *
     * ⚠️ 但这不等于"未启动的依赖方可以不告知"：它仍然会出现在 [Blocked.dependents]
     *    里（供运维理解拓扑），只是不拦住操作。区分"构成阻塞"与"需要告知"是关键。
     */
    val isLiveBlocker: Boolean
        get() = state == PluginState.LOADED || state == PluginState.STARTED
}

/**
 * 一次生命周期操作的结果。
 *
 * 见文件头注释：四个变体对应四种必须区分的结局。
 */
sealed interface PluginOutcome {
    /** 操作后该插件的状态（总是非空，NotFound 时给 UNLOADED + 原因）。 */
    val status: PluginStatus

    val id: String get() = status.id

    /** 仅 Ok 为真。刻意不做 `isSuccess` 之类的模糊命名，避免被当成"没抛异常"。 */
    val succeeded: Boolean get() = this is Ok
}

/** 成功。 */
data class Ok(
    override val status: PluginStatus,
) : PluginOutcome

/**
 * 被阻塞：依赖不满足（装载时），或被依赖方阻塞（卸载/重载/停止时）。
 *
 * [status] 的 state 一律为 [PluginState.BLOCKED]，且 [PluginStatus] 的 init 块
 * 会强制 [status] 带 reason —— 所以"BLOCKED 但不知道为什么"在类型上不可能出现。
 */
data class Blocked(
    override val status: PluginStatus,
    /** 阻塞它的依赖方，按逆拓扑序（最近的依赖方在前）。空表示"原因不是依赖方"（如缺能力）。 */
    val dependents: List<DependentRef> = emptyList(),
) : PluginOutcome

/**
 * 被拒绝：不兼容或损坏，**需人工干预**（§6.3 "坏 jar 单独标记 DISABLED + 原因，不拖垮核心"）。
 *
 * ⚠️ 与 [Blocked] 的分界是本类型存在的全部理由：
 *    Blocked = 等一等可能就好了；Rejected = 等一万年也不会好，得有人去修。
 */
data class Rejected(
    override val status: PluginStatus,
) : PluginOutcome

/** 没有这个插件（id 不存在）。 */
data class NotFound(
    val rawId: String,
    val reason: String,
) : PluginOutcome {
    override val status: PluginStatus get() = PluginStatus(rawId, PluginState.UNLOADED, reason)
}

/** 便捷构造：Rejected + DISABLED，原因必填（由 PluginStatus 强制）。 */
internal fun rejected(
    id: String,
    reason: String,
): Rejected = Rejected(PluginStatus(id, PluginState.DISABLED, reason))

/** 便捷构造：Blocked + BLOCKED，原因必填（由 PluginStatus 强制）。 */
internal fun blocked(
    id: String,
    reason: String,
    dependents: List<DependentRef> = emptyList(),
): Blocked = Blocked(PluginStatus(id, PluginState.BLOCKED, reason), dependents)

/** 便捷构造：Ok + 指定状态。 */
internal fun ok(
    id: String,
    state: PluginState,
    reason: String? = null,
): Ok = Ok(PluginStatus(id, state, reason))
