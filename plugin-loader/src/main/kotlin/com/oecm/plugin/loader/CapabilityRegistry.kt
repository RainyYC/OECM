/*
 * OECM — plugin-loader
 * 能力注册表（§6.2 核心五项的第 1 项）
 *
 * 「能力名 + 版本 → 提供方插件」的唯一权威。加载器据此做依赖拓扑排序，
 * 插件据此经 CoreContext.capabilities(Class) 找到能力实现。
 *
 * ⚠️ 本类承载 §6.2 的一条硬要求与 Plugin.kt 的一条硬要求，二者容易在实现时被忽略：
 *
 * 【要求一：同名能力被两个插件提供 → 报错，不可静默覆盖】
 *   §6.2 讲的是"能力不可用时调用方拿到不可用，而不是一个抛异常的空实现"，
 *   它没有明说重复提供该怎么办——但"静默覆盖"是它的反面：
 *   一旦允许覆盖，调用方拿到的是**另一个插件的实现**，而它无从知晓，
 *   于是"我依赖的是哪个交叉管理"变成一个随时间漂移的事实。
 *   故第二个提供方一律拒绝，且**拒绝的是新来的那个**（见 [register] 的注释）。
 *
 * 【要求二：查询返回 null 是正常情况，不是错误】
 *   §6.2 原文：「不支持交叉的设备不注册该能力即可——调用方拿到"能力不可用"，
 *   而非一个抛异常的空实现」。所以本类的所有**查询**方法不抛异常，
 *   用 null 表达"当前无提供方"，由调用方决定降级方式。
 *
 * ⚠️⚠️ 【一处刻意的设计：按实例判定类型，不做"类型名 → 注册项"的索引】
 *   一个自然的写法是维护 `Map<String /*类型名*/, 注册项>`，查询时按
 *   `cls.name` 直查。**本实现刻意不这么做**，理由是可证伪的：
 *
 *     §6.2 的能力插件形态是"插件实例实现能力接口"（如交叉插件实现 CrossService）。
 *     若按类型名建索引，则**任何两个插件共有的父类型都会撞键**——
 *     DeviceDriver / CheckItem / Plugin 这些基接口是每个插件都有的。
 *     撞键的后果是静默覆盖：先注册的条目被后来的悄悄顶掉，
 *     `capabilities(DeviceDriver::class.java)` 于是返回一个**碰运气挑中的**插件。
 *
 *     而按实例判定（`cls.isInstance(provider)`）没有这个失效模式：
 *     它比较的是**对象真实是不是这个类型**，不存在"键被顶掉"的可能。
 *     代价是查询为 O(已注册能力数)——量级是个位数，与正确性相比不值一提。
 *
 *   同理，本类不保存 Class 对象，只保存实例引用；实例在卸载时被 [release] 清除，
 *   故注册表不会成为钉住插件 ClassLoader 的引用（§6.3：卸载后类必须能被回收）。
 *
 * ⚠️⚠️ 【另一处刻意的设计：区分两种"查不到"，但**不改变**返回 null 的契约】
 *   [lookupByType] 返回 null 时，其实是**两件完全不同的事**被压成了同一个值：
 *     a) 没有任何插件登记过能力 —— 正常（§6.2：不支持交叉的设备不注册该能力）；
 *     b) 有插件登记了，但它的实例**不是**被查询的类型 —— **配置/实现错误**。
 *   而"依赖是否满足"（[DependencyPlanner] / CoreContext.requireCapability）走的是
 *   **按名字**的视图 ⇒ 谎报 provides 的插件会让消费方"依赖判为满足、查询却拿到 null"，
 *   于是消费方**静默降级**（以为"这台设备不支持交叉"，真因是"提供方没实现那个接口"）。
 *
 *   ⇒ 本类的做法：**返回值契约一字不改**（无提供方 ⇒ null，§6.2 有测试钉着），
 *     但把 (b) 这类**记成可查询的诊断**（[queryMisses] / [declarationsThatCannotBeHonored]
 *     / [describeDiagnostics]）。"不静默"要的是能被看见，不是改掉正常路径的语义。
 *
 *   ⚠️ 诊断**不引入"类型名 → 注册项"的索引**（理由见上文）：那会重新引入
 *     "共有父类型撞键、静默覆盖"的失效模式。诊断同样只做**按实例**的 `isInstance` 判定，
 *     只是把"判定为否"这件事记录下来。
 */
package com.oecm.plugin.loader

import com.oecm.plugin.Capability
import com.oecm.plugin.Plugin

/**
 * 注册表里一条"能力已被提供"的记录。
 *
 * @param capability 提供方声明的能力（名 + 版本）。版本保留原始值而非只留主版本，
 *                   因为运维要看"装的是 1.0.0 还是 1.2.0"，而主版本只用于兼容判定。
 * @param pluginId 提供方插件 id，用于诊断与生成"缺少哪个能力"的原因文本。
 * @param provider 提供方**实例**（通常是插件对象本身）。`capabilities(Class)` 就是
 *                 在它上面做 `isInstance` 判定并把同一个对象交给调用方。
 *                 ⚠️ 这里持有强引用是**必需**的：不持有就无法把实现交出去。
 *                    生命周期由 [CapabilityRegistry.release] 兜住——卸载时清除，
 *                    所以它不会成为 ClassLoader 泄漏的最后一根引用。
 */
data class CapabilityRegistration(
    val capability: Capability,
    val pluginId: String,
    val provider: Any,
    /**
     * 提供方实例（含其父类）实现的**全部接口名**。
     *
     * ⚠️ 只留名字，**不留 Class 对象** —— 理由同类注释：注册表一旦持有 Class/接口对象，
     *    就成了钉住插件 ClassLoader 的引用，§6.3 的"卸载后类必须能被回收"会被破坏。
     *    名字足够用于诊断（诊断只要求"看得出它实现了什么"）。
     */
    val providerInterfaces: List<String> = emptyList(),
) {
    /**
     * 这条声明**是否根本不可能被兑现**：
     * 实例除了插件基接口（[Plugin]）与 JDK 接口之外，**没有实现任何接口**
     * ⇒ 任何 `capabilities(SomeType::class)` 查询都不可能命中它。
     *
     * ⚠️ 这是"能提前发现"的那一类：不必等消费方查询，注册时就看得出来。
     *    ⚠️ 反向的（实现了某个接口但**不是**被声明能力对应的那个）本方法**不**报——
     *       仅凭名字无法把能力名映射到接口（API 里没有这个映射），故那种情形由
     *       查询期诊断 [queryMisses] 兜住。
     */
    val canNeverBeHonored: Boolean
        get() =
            providerInterfaces.none {
                it != Plugin::class.java.name && !it.startsWith("java.")
            }
}

/**
 * 一次"按类型查询未命中"的记录。
 *
 * ⚠️ 只在**已经有人登记过能力**时记录：一个插件都没有的情况下查询返回 null
 *    是 §6.2 的正常路径，记它只会淹没真正的信号。
 *
 * @param requestedType 被查询的类型名（如 `com.oecm.plugin.CrossService`）。
 * @param candidates 当时已登记、但**都不是**该类型的提供方（按名字视图看"能力已经有了"）。
 */
data class CapabilityQueryMiss(
    val requestedType: String,
    val candidates: List<CapabilityRegistration>,
)

/** 诊断里最多保留的查询未命中条数（防止长期运行把内存撑大）。 */
private const val MAX_QUERY_MISSES = 32

/**
 * 重复提供能力时抛出。
 *
 * ⚠️ 这是**加载器内部**的异常，不会冒泡给插件作者：加载器调用
 *    [CapabilityRegistry.register] 时会捕获它，把插件标记为 DISABLED + 该消息。
 *    之所以仍然抛异常而不是返回 Boolean，是因为"注册失败"在这里是**配置/运维错误**，
 *    不是正常控制流——返回 Boolean 会让调用点有"忘了检查返回值"的空间。
 */
class DuplicateCapabilityException(
    val capability: Capability,
    val incumbentPluginId: String,
    val contenderPluginId: String,
    message: String,
) : IllegalStateException(message)

/** 查询 `capabilities(Class)` 时出现多个同样匹配的提供方——这是配置错误，不猜。 */
class AmbiguousCapabilityQueryException(
    message: String,
) : IllegalStateException(message)

/**
 * 能力注册表。
 *
 * ⚠️ 【身份是"能力名 + 版本"，但查询主键只有"能力名"】——这个不对称是被 API 逼出来的：
 *    `CoreContext.capabilities(capability: Class<T>): T?` 只带一个 Class，没有版本参数。
 *    也就是说 **API 层面无法表达"我要 cross-management@1.2.0 而不是 1.0.0"**。
 *
 *    这带来一条必须落实的推论：**同名能力在注册表里只能有一个提供方**，
 *    否则 `capabilities()` 就无法给出确定答案。故 [register] 拒绝同名（含不同版本）。
 *    若将来真需要并存多版本，正确做法是给 API 加版本参数，而不是让注册表"挑一个"——
 *    后者正是要堵的那类静默失效。
 */
class CapabilityRegistry {
    /** 能力名 → 注册记录。主键取名字，理由见类注释。 */
    private val byName = LinkedHashMap<String, CapabilityRegistration>()

    /** 查询未命中的诊断记录（有界，只保留最近若干条）。 */
    private val queryMisses = ArrayDeque<CapabilityQueryMiss>()

    private val lock = Any()

    /**
     * 登记一个插件提供的能力。
     *
     * @throws DuplicateCapabilityException 同名能力已有提供方（含版本不同的情况）。
     *
     * ⚠️ 【拒绝的是新来的那个，不是先来的】。理由：先来的那个可能正在服务
     *    （有插件已通过它完成加载），把它换掉会让**运行中的消费方**脚下的实现被抽走，
     *    而新来的那个此刻还没有任何使用者。这也符合运维直觉——
     *    往 plugins/ 目录丢一个 jar 不应该弄坏已经在跑的东西。
     */
    fun register(
        capability: Capability,
        pluginId: String,
        provider: Any,
    ) {
        synchronized(lock) {
            val incumbent = byName[capability.name]
            if (incumbent != null) {
                throw DuplicateCapabilityException(
                    capability = capability,
                    incumbentPluginId = incumbent.pluginId,
                    contenderPluginId = pluginId,
                    message =
                        "能力 ${capability.name} 已被插件 ${incumbent.pluginId} 提供" +
                            "（${incumbent.capability}），插件 $pluginId 不得重复提供" +
                            "（本插件声明为 $capability）。同名能力必须只有一个提供方：" +
                            "capabilities(Class) 查询不带版本参数，多个提供方会使查询结果不确定。",
                )
            }
            byName[capability.name] =
                CapabilityRegistration(
                    capability = capability,
                    pluginId = pluginId,
                    provider = provider,
                    providerInterfaces = interfaceNamesOf(provider),
                )
        }
    }

    /**
     * 按能力名查询提供方。
     *
     * @return null 表示**当前无提供方**——这是正常情况（§6.2），不是错误。
     */
    fun lookup(name: String): CapabilityRegistration? = synchronized(lock) { byName[name] }

    /**
     * 按类型查询提供方实例。
     *
     * @return null 表示当前无提供方，或提供方实例不是该类型——两种情况都应当
     *         由调用方降级处理（§6.2），故不抛异常。
     *
     * ⚠️ 唯一会抛的情况是**多个不同能力名都匹配同一个类型**（见类注释的按实例判定）。
     *    那不是"没有提供方"，而是"提供方有歧义"，静默挑一个会让调用方
     *    拿到它没预期的实现。此时抛出并列出候选，让配置错误在第一次查询就暴露。
     */
    fun <T : Any> lookupByType(type: Class<T>): T? {
        val matches =
            synchronized(lock) {
                byName.values.filter { type.isInstance(it.provider) }
            }
        if (matches.isEmpty()) {
            // ★ 不静默：返回值仍是 null（§6.2 的契约不动），但"有登记却都类型不符"
            //   这件事**记下来**。它正是"谎报 provides"的现场：
            //   依赖按名字判为满足，查询拿到 null，消费方于是静默降级。
            recordQueryMiss(type)
            return null
        }
        if (matches.size > 1) {
            throw AmbiguousCapabilityQueryException(
                "查询 ${type.name} 得到 ${matches.size} 个提供方：" +
                    matches.joinToString("、") { "${it.capability}(${it.pluginId})" } +
                    "。能力查询不带版本参数，无法在多个提供方之间裁决——" +
                    "这是配置错误（两个插件为不同能力名注册了同一接口的实现），请修正插件声明。",
            )
        }
        return type.cast(matches.single().provider)
    }

    /** 某插件当前登记的全部能力。 */
    fun providedBy(pluginId: String): List<CapabilityRegistration> =
        synchronized(lock) { byName.values.filter { it.pluginId == pluginId } }

    /** 当前全部提供方（不可变快照）。 */
    fun snapshot(): List<CapabilityRegistration> = synchronized(lock) { byName.values.toList() }

    /**
     * 释放某插件的全部能力登记。在插件 onStop 后、关闭 ClassLoader 前调用。
     *
     * ⚠️ 【必须真的清除实例引用】。若只清"名字"而留下 provider，
     *    该实例会钉住插件类，URLClassLoader 就永远关不掉（§6.3）。
     *    entries 是**唯一**持有 provider 的地方，故本方法就是 ClassLoader 回收的前置条件。
     */
    fun release(pluginId: String): List<CapabilityRegistration> =
        synchronized(lock) {
            val removed = byName.values.filter { it.pluginId == pluginId }
            removed.forEach { byName.remove(it.capability.name) }
            removed
        }

    /** 供诊断/测试使用：当前登记条数。 */
    fun size(): Int = synchronized(lock) { byName.size }

    // ========================================================================
    // 诊断：让"有登记但类型不符"这件事能被看见
    // ========================================================================

    /**
     * 记录一次查询未命中。
     *
     * ⚠️ 刻意**不抛异常**：`capabilities(Class)` 不抛是 §6.2 的定稿语义
     *    （调用方靠 null 决定降级方式），`AmbiguousCapabilityQueryException` 那种
     *    "有歧义"是另一回事（那是"查得到但不知道给谁"）。本方法只**记录**。
     */
    private fun recordQueryMiss(type: Class<*>) {
        synchronized(lock) {
            if (byName.isEmpty()) return // §6.2 正常路径：一个提供方都没有，不是缺陷
            if (queryMisses.size >= MAX_QUERY_MISSES) queryMisses.removeFirst()
            queryMisses.addLast(CapabilityQueryMiss(type.name, byName.values.toList()))
        }
    }

    /**
     * 查询未命中的记录（最近 [MAX_QUERY_MISSES] 条，不可变快照）。
     *
     * 用途：启动自检 / 运维排查"消费方说自己降级了"时，能回答
     * "是真没人提供，还是有人声明了却没实现"。
     */
    fun queryMisses(): List<CapabilityQueryMiss> = synchronized(lock) { queryMisses.toList() }

    /**
     * **不可能被兑现**的能力声明：实例除了插件基接口与 JDK 接口外没实现任何接口
     * ⇒ 任何按类型的查询都查不到它，而按名字的依赖判定却会认它。
     *
     * ⚠️ 这条**不需要**等到有人查询就能发现，故适合放进启动自检。
     */
    fun declarationsThatCannotBeHonored(): List<CapabilityRegistration> =
        synchronized(lock) { byName.values.filter { it.canNeverBeHonored } }

    /**
     * 人可读的诊断文本（**纯文本**，不含 markdown 记号——面向运维的文本有契约）。
     *
     * @return null 表示没有任何可疑之处。
     */
    fun describeDiagnostics(): String? {
        val gaps = declarationsThatCannotBeHonored()
        val misses = queryMisses()
        if (gaps.isEmpty() && misses.isEmpty()) return null
        return buildString {
            append("能力声明与实例类型的诊断（依赖按名字判定，能力按实例查询，两者可能不一致）：")
            gaps.forEach { reg ->
                append("\n  · 插件 ").append(reg.pluginId)
                append(" 声明提供 ").append(reg.capability)
                append("，但它的实例（").append(reg.provider.javaClass.name).append("）")
                append("没有实现任何能力接口 ⇒ ")
                append("requires 会把它判为已提供，而 capabilities(Class) 永远查不到它；")
                append("消费方会以为「设备不支持该能力」而降级，真因是提供方没实现对应接口。")
                append("\n    处置：修正插件的 provides 声明，或让实例实现对应接口")
                append("（能力改为委托实现时，注册的仍是插件实例本身，故声明也要一起改）。")
            }
            misses.forEach { miss ->
                append("\n  · 查询 ").append(miss.requestedType)
                append(" 未命中；当时已登记的提供方都不匹配该类型：")
                append(
                    miss.candidates.joinToString("、") { reg ->
                        "${reg.capability}(${reg.pluginId}，实例 ${reg.provider.javaClass.name}" +
                            (if (reg.canNeverBeHonored) "，未实现任何能力接口" else "") + ")"
                    },
                )
            }
        }
    }
}

/**
 * 取一个实例（含其父类、以及接口的父接口）实现的**全部接口名**。
 *
 * ⚠️ 只返回名字，不返回 Class —— 见 [CapabilityRegistration.providerInterfaces]。
 */
internal fun interfaceNamesOf(instance: Any): List<String> {
    val names = LinkedHashSet<String>()

    fun collect(c: Class<*>?) {
        var cur = c
        while (cur != null) {
            cur.interfaces.forEach { collectInterface(it, names) }
            cur = cur.superclass
        }
    }
    collect(instance.javaClass)
    return names.toList()
}

private fun collectInterface(
    type: Class<*>,
    into: MutableSet<String>,
) {
    if (!into.add(type.name)) return
    type.interfaces.forEach { collectInterface(it, into) }
}
