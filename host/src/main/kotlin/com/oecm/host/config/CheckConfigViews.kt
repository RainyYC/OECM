/*
 * OECM — host
 * `CheckConfigView` 的 host 侧实现（§14 的读取侧）
 *
 * ============================================================================
 * 【为什么它不是"能读到就行"】
 *
 * 这个视图是插件读取判据阈值的**唯一来源**（§15 红线 4：阈值不得硬编码）。
 * 于是它的失效形态有两种，第二种比第一种坏得多：
 *
 *  1. 读到 null → 插件当场拒绝运行（好的失效：响）
 *  2. **读到了，但读到的是错的/缺省的东西** → 检查照跑、报告全绿、而实际什么都没查
 *
 * 第 2 种之所以能发生，是因为 `CheckConfigView` 的签名把两种完全不同的情况
 * 压成了同一个 `null`：
 *
 *      fun get(key: String): String?          // 键不存在？值为 null？值为空串？
 *
 * 故本实现**在接口之外**补了一个能区分它们的入口 [YamlCheckConfigView.slot]：
 *
 *      Absent        配置里根本没有这个键（多半是拼错或漏配）
 *      ExplicitNull  键在，值为 null（如 §14.3 检查项 1 的 `value: null`：**刻意**为空）
 *      Scalar        有值
 *      Sequence      值是列表
 *
 * "拼错了键名"与"刻意留空"要采取的动作完全不同（前者改配置，后者看语义），
 * 而它们在接口层长得一模一样。
 *
 * ============================================================================
 * 【访问记录：让"阈值只来自配置"这条红线可检查】
 *
 * [YamlCheckConfigView.accessedKeys] 记录本视图被问过哪些键。测试可以据此断言
 * "插件确实从配置里取了阈值"（§15 红线 4 的可执行形式），而不是靠读代码相信它。
 * ============================================================================
 */
package com.oecm.host.config

import com.oecm.plugin.CheckConfigView

/**
 * 一个配置槽位的**四种**状态（见文件头：为什么 `String?` 不够）。
 */
sealed interface ConfigValue {
    /** 键在，值是标量。 */
    data class Scalar(
        val text: String,
    ) : ConfigValue

    /** 键在，值是列表（元素已转为字符串）。 */
    data class Sequence(
        val items: List<String>,
    ) : ConfigValue

    /** 键在，值**显式**为 null（如 `value: null`）。 */
    data object ExplicitNull : ConfigValue

    /** 键不在这一节里。 */
    data object Absent : ConfigValue

    /** 是否有值（标量或列表）。 */
    val isPresent: Boolean get() = this is Scalar || this is Sequence
}

/**
 * §14 检查项配置视图（host 侧唯一实现）。
 *
 * @param checkId 本视图对应的检查项 id（仅用于错误消息与访问记录的可读性）
 * @param node 该检查项的**原始节点**（含并入的 `defaults`）
 */
class YamlCheckConfigView internal constructor(
    val checkId: String,
    internal val node: Map<String, Any?>,
) : CheckConfigView {
    /** 被问过的键（插入序，去重）——供"阈值只来自配置"的可检查性（§15 红线 4）。 */
    private val accessed = LinkedHashSet<String>()

    /** 只读快照。 */
    val accessedKeys: Set<String> get() = accessed.toSet()

    /** 本节点**声明**了哪些顶层键（与 [accessedKeys] 相对：一个是"有什么"，一个是"问了什么"）。 */
    fun declaredKeys(): Set<String> = node.keys

    /**
     * 查询一个键的**状态**（见 [ConfigValue]）。
     *
     * 键支持 `a.b` 形式的路径（YAML 的嵌套节），也支持直接的顶层键名。
     */
    fun slot(key: String): ConfigValue {
        accessed += key
        if (!node.containsKey(key)) {
            // 路径形式：`rule.kind` / `where.port_role` / `defaults.power_no_light_dbm`
            if ('.' in key) {
                val segments = key.split('.')
                var current: Any? = node
                for ((i, seg) in segments.withIndex()) {
                    val map = current as? Map<*, *> ?: return ConfigValue.Absent
                    if (!map.containsKey(seg)) return ConfigValue.Absent
                    current = map[seg]
                    if (i < segments.size - 1 && current == null) return ConfigValue.Absent
                }
                return classify(current)
            }
            return ConfigValue.Absent
        }
        return classify(node[key])
    }

    /** 键是否存在（**与值为 null 区分**：这正是 [slot] 存在的理由）。 */
    fun has(key: String): Boolean = slot(key) !is ConfigValue.Absent

    override fun get(key: String): String? =
        when (val v = slot(key)) {
            is ConfigValue.Scalar -> v.text
            is ConfigValue.Sequence -> v.items.firstOrNull()
            // ⚠️ 刻意保持接口语义：ExplicitNull 与 Absent 在这里都是 null（接口无法区分），
            //    要区分的调用方请用 [slot]。
            ConfigValue.ExplicitNull, ConfigValue.Absent -> null
        }

    override fun getList(key: String): List<String> =
        when (val v = slot(key)) {
            is ConfigValue.Sequence -> v.items
            is ConfigValue.Scalar -> listOf(v.text)
            ConfigValue.ExplicitNull, ConfigValue.Absent -> emptyList()
        }

    /**
     * 该检查项配置节的**原始形态**。
     *
     * ⚠️ 插件侧（`CheckConfig.read(raw)`）依赖它：
     *    - 嵌套节必须是 `Map<String, Any?>`（它按 `raw["rule"]` / `raw["where"]` 取）
     *    - 列表必须是 `List<*>`（`role_overrides` 的每一项是 Map）
     *    - `defaults` 必须在内（它按 `raw["defaults"]` 取缺省阈值）
     *    故这里返回的是**解析时保留的纯 Kotlin 结构**，不是字符串化后的东西。
     */
    override fun raw(): Map<String, Any?> = node

    private fun classify(value: Any?): ConfigValue =
        when (value) {
            null -> ConfigValue.ExplicitNull
            is Map<*, *> -> ConfigValue.Scalar(value.toString()) // 嵌套节不是标量：给个可读形态
            is List<*> -> ConfigValue.Sequence(value.map { it?.toString() ?: "" })
            else -> ConfigValue.Scalar(value.toString())
        }

    override fun toString(): String = "YamlCheckConfigView($checkId, keys=${declaredKeys().sorted()})"
}
