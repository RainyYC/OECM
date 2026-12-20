/*
 * OECM — host
 * 插件配置命名空间（§9.3 + §6.3）
 *
 * ============================================================================
 * 【命名空间隔离的实现策略】
 *
 * §6.3 要求"插件配置用独立命名空间"，§9.3 要求"判据/阈值/告警黑名单可配置"。
 *
 * 实现选择：两级 Map
 *   pluginId → Map<String, String>（该插件可见的全部 K-V）
 *
 * 关键约束：
 *   1. [NamespacedPluginConfig] 在构造时持有一个**只读快照**，
 *      而不是共享 Map 的视图。若持有视图，核心在配置变更时修改底层 Map
 *      会让插件在 [get] 调用之间看到不一致的值。快照换来**一致性**，
 *      代价是"配置热更新"需要重建实例——这是可接受的（§6.3 热插拔会重走 onLoad）。
 *   2. [get] 不抛异常，返回 null 表示"未配置"——调用方用 [getOrDefault] 取默认。
 *   3. **不暴露其它插件的命名空间**：[NamespacedPluginConfig] 只能看到自己的 pluginId 对应的条目，
 *      不能遍历所有插件的配置。
 *
 * ⚠️ 与 §14 判据配置的关系：
 *    §14 的 YAML 是**全局配置**（非插件独有），由核心持有并在 [CheckContext] 里
 *    通过 [CheckConfigView] 暴露给 CheckItem 插件。
 *    [NamespacedPluginConfig] 是插件的**私有**配置空间，两者并列，不互相包含。
 * ============================================================================
 */
package com.oecm.host.config

import com.oecm.plugin.PluginConfig

/**
 * 插件配置的命名空间隔离容器。
 *
 * 持有所有插件的配置，但每个插件通过 [viewFor] 拿到的视图只能看到自己那一份。
 */
class PluginConfigRegistry {
    private val lock = Any()

    /** pluginId → (key → value) */
    private val store: MutableMap<String, MutableMap<String, String>> = LinkedHashMap()

    /**
     * 为指定插件设置配置项。
     *
     * ⚠️ 核心在插件 onLoad 之前调用（此时插件还拿不到 [PluginConfig]），
     *    不得在插件运行期间调用（线程安全由此保证：onLoad 是单线程的）。
     */
    fun set(
        pluginId: String,
        key: String,
        value: String,
    ) = synchronized(lock) {
        store.getOrPut(pluginId) { LinkedHashMap() }[key] = value
    }

    /** 批量设置（用于从 YAML 文件加载）。 */
    fun setAll(
        pluginId: String,
        entries: Map<String, String>,
    ) = synchronized(lock) {
        store.getOrPut(pluginId) { LinkedHashMap() }.putAll(entries)
    }

    /**
     * 返回该插件的只读配置视图。
     *
     * ⚠️ 快照语义：返回的 [PluginConfig] 持有的是调用时刻的快照，
     *    后续 [set] 对已返回的实例不可见。
     *    若需要热更新，核心应当重建 [CoreContext] 并重新 onLoad。
     */
    fun viewFor(pluginId: String): PluginConfig =
        synchronized(lock) {
            val snapshot = store[pluginId]?.toMap() ?: emptyMap()
            NamespacedPluginConfig(pluginId, snapshot)
        }

    /** 插件是否有任何配置条目（供日志用）。 */
    fun hasConfig(pluginId: String): Boolean = synchronized(lock) { store.containsKey(pluginId) }

    /** 已登记的插件 id 列表（供审计用）。 */
    fun registeredPlugins(): List<String> = synchronized(lock) { store.keys.toList() }
}

/**
 * 单插件的只读配置视图。
 *
 * ⚠️ 这个类的实例会被插件代码持有（CoreContext.config）。
 *    其 [data] 是构造时拍下的快照，插件可以随时 [get]，不受后续核心变更影响。
 */
class NamespacedPluginConfig(
    private val pluginId: String,
    private val data: Map<String, String>,
) : PluginConfig {
    override fun get(key: String): String? = data[key]

    override fun getOrDefault(
        key: String,
        default: String,
    ): String = data[key] ?: default

    override fun keys(): Set<String> = data.keys

    /** 给调试用的 toString。⚠️ 不打印值，只打印键：值可能是敏感配置项的内容。 */
    override fun toString(): String = "PluginConfig[$pluginId, keys=${data.keys}]"
}
