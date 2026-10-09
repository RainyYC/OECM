/*
 * NMLite — plugin-loader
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
 */
package com.nmlite.plugin.loader

import com.nmlite.plugin.Capability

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
)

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
class AmbiguousCapabilityQueryException(message: String) : IllegalStateException(message)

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
    fun register(capability: Capability, pluginId: String, provider: Any) {
        synchronized(lock) {
            val incumbent = byName[capability.name]
            if (incumbent != null) {
                throw DuplicateCapabilityException(
                    capability = capability,
                    incumbentPluginId = incumbent.pluginId,
                    contenderPluginId = pluginId,
                    message = "能力 ${capability.name} 已被插件 ${incumbent.pluginId} 提供" +
                        "（${incumbent.capability}），插件 $pluginId 不得重复提供" +
                        "（本插件声明为 $capability）。同名能力必须只有一个提供方：" +
                        "capabilities(Class) 查询不带版本参数，多个提供方会使查询结果不确定。",
                )
            }
            byName[capability.name] = CapabilityRegistration(capability, pluginId, provider)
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
        val matches = synchronized(lock) {
            byName.values.filter { type.isInstance(it.provider) }
        }
        if (matches.isEmpty()) return null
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
    fun release(pluginId: String): List<CapabilityRegistration> = synchronized(lock) {
        val removed = byName.values.filter { it.pluginId == pluginId }
        removed.forEach { byName.remove(it.capability.name) }
        removed
    }

    /** 供诊断/测试使用：当前登记条数。 */
    fun size(): Int = synchronized(lock) { byName.size }
}
