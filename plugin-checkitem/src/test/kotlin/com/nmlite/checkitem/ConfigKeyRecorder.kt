/*
 * NMLite — plugin-checkitem（测试载体）
 * 记录检查项**实际读了哪些配置键**，并据此守住 [CheckItem.configKeys] 这条契约
 *
 * ============================================================================
 * 【为什么要有这个东西】
 *
 * `CheckItem.configKeys` 是插件与宿主之间的契约（宿主的 §14 校验据此把
 * "插件键"与"笔误"分开）。契约最容易在两处说谎：
 *
 *   - **漏报**（读了却没声明）⇒ 宿主把**合法键**报成"不认识"（假警报），
 *     而且一旦将来把未知键收紧成错误，**合法配置会在启动期被拒**；
 *   - **多报**（声明了却不读）⇒ 该键的笔误被当合法键放过，而检查项根本没读它（静默失效）。
 *
 * 两者都不是"注释能保证"的事，故这里用**记录视图**把"实际读了什么"变成可断言的事实：
 * [RecordingCheckConfigView] 包住配置，插件读过的**顶层键**全部记下来；
 * 测试框架（`runItem`）在每次跑检查项后断言"读到的 ⊆ 声明的"。
 * 于是**已有的 200+ 用例**同时成为这条契约的守卫——不需要为每个检查项另写一份配置。
 * ============================================================================
 */
package com.nmlite.checkitem

import com.nmlite.plugin.CheckConfigView
import com.nmlite.plugin.CheckItem

/**
 * 记录被读取的**顶层键**的配置视图。
 *
 * ⚠️ 记账粒度只到顶层键：`raw()["rule"]["kind"]` 记 `rule`——
 *    与 [CheckItem.configKeys] 的粒度一致（宿主也不深入嵌套结构）。
 */
internal class RecordingCheckConfigView(private val node: Map<String, Any?>) : CheckConfigView {

    /** 被读过的顶层键（插入序，去重）。 */
    val accessed: LinkedHashSet<String> = LinkedHashSet()

    override fun get(key: String): String? {
        accessed += key.substringBefore('[').substringBefore('.')
        return node[key]?.toString()
    }

    override fun getList(key: String): List<String> {
        accessed += key.substringBefore('[').substringBefore('.')
        return (node[key] as? List<*>)?.map { it.toString() } ?: emptyList()
    }

    override fun raw(): Map<String, Any?> = RecordingMap(node, accessed)

    /**
     * `raw()` 返回的映射：**记录每一次按键取值**。
     *
     * ⚠️ 必须真的拦到 `get`：插件读配置的主路径就是 `raw()["role_rules"]`
     *    （而不是接口上的 `get`），只记 `get`/`getList` 会漏掉绝大多数读取。
     */
    private class RecordingMap(
        private val delegate: Map<String, Any?>,
        private val accessed: MutableSet<String>,
    ) : Map<String, Any?> by delegate {
        override fun get(key: String): Any? {
            accessed += key.substringBefore('[').substringBefore('.')
            return delegate[key]
        }
    }
}

/**
 * 断言"检查项实际读到的键 ⊆ 它声明的键（∪ 宿主自己解释的键）"。
 *
 * ⚠️ [HOST_KNOWN_CHECK_KEYS] 是宿主 §14 校验已解释的键的**镜像**
 *    （`host` 的 `ChecksConfigYaml.CHECK_KEYS`，外加宿主注入的 `defaults`）。
 *    本模块不能依赖 host（那是反向依赖），故这里复制一份常量：
 *    它偏保守——若宿主的已知键集缩小，这条断言会先变红，正好提醒同步。
 *    插件声明宿主已知的键是冗余的（宿主先按"已知键"归类），故这里把它们排除在要求之外。
 */
internal val HOST_KNOWN_CHECK_KEYS: Set<String> = setOf(
    "id", "name", "enabled", "subject", "where", "metric", "rule",
    "role_overrides", "cross_aware", "tolerate_sentry_states",
    "defaults", // 顶层键，宿主会并入每个 check 的 raw()
)

internal fun assertDeclaresEveryAccessedKey(item: CheckItem, view: RecordingCheckConfigView) {
    val undeclared = view.accessed - item.configKeys - HOST_KNOWN_CHECK_KEYS
    check(undeclared.isEmpty()) {
        "检查项 ${item.id} 读了未声明的配置键：${undeclared.sorted()}。\n" +
            "  它当前声明：${item.configKeys.sorted()}\n" +
            "  实际读到：  ${view.accessed.sorted()}\n" +
            "⚠️ 漏报比多报糟：漏报会让宿主把**合法键**报成『不认识』（假警报），" +
            "且一旦未知键被收紧成错误，合法配置会在启动期被拒。" +
            "请把上面这些键补进该检查项的 configKeys（读了就必须声明）。"
    }
}
