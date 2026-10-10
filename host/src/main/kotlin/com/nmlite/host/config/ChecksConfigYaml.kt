/*
 * NMLite — host
 * §14 判据配置：YAML → [ChecksConfig] 解析 + 校验（启动即拒绝）
 *
 * ============================================================================
 * 【为什么需要这个解析器】
 *
 * 在此之前，`ChecksConfigValidator` 只能校验一个**已经构造好的** [ChecksConfig] 对象，
 * 而没有任何东西把 §14.3 的 YAML 变成那个对象 —— 于是"读配置文件"这条端到端链是断的：
 * 校验器永远只被测试调用，真实的配置从没进过它。
 *
 * ============================================================================
 * 【为什么用 kaml 的树 API，而不是 kotlinx.serialization 的 @Serializable】
 *
 * 树 API（`parseToYamlNode`）不需要 **kotlin serialization 编译器插件**。
 * 引入那个插件会改动全项目的编译配置（每个模块的 build 文件都要动），
 * 而它换来的只是"少写几十行映射代码"——不划算，且与 southbound 的
 * `ConfigComplianceTest` 已有的做法一致（同一个问题，同一种解法）。
 *
 * ============================================================================
 * 【两条设计要点（都被测试钉住）】
 *
 *  1. **错误可机读**：返回 [ParsedChecksConfig.errors]（`ValidationError` 列表），
 *     而不是"打条日志然后返回 null"。启动层据此拒绝启动，**并**把错误逐条打出来。
 *     语法错、类型错、§14.4 的语义错走同一个列表（各有 `field` 便于脚本分类）。
 *
 *  2. **未知键**：既不能静默丢弃（插件读不到它的配置 ⇒ 报告全绿但什么都没查），
 *     也不能一律拒绝（§14.3 的 schema 本身还在演进，例如 `role_rules` /
 *     `not_applicable_ports` 两个键**当前只有插件侧认**、文档侧尚未裁决）。
 *     故：**全部透传**到 [ChecksDocument] 的原始节点（[ChecksDocument.viewFor] 读它），
 *     同时把"本层不认识"的键收进 [ParsedChecksConfig.warnings] —— 有声音，但不拦路。
 * ============================================================================
 */
package com.nmlite.host.config

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNull
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlScalar
import com.nmlite.plugin.CheckConfigView
import java.nio.file.Files
import java.nio.file.Path

/**
 * 一次解析的结果。
 *
 * @param config 解析出的内存模型（有**任何**错误时为 null：半成品配置比没有配置更危险）
 * @param document 原始节点视图（供插件侧 `CheckConfigView.raw()` 读取）
 * @param errors **机读**错误：语法 / 类型 / §14.4 语义，全部经这一个列表返回
 * @param warnings 有声音但不拦路的问题（本层不认识的键）
 */
data class ParsedChecksConfig(
    val config: ChecksConfig?,
    val document: ChecksDocument?,
    val errors: List<ValidationError>,
    val warnings: List<String>,
) {
    /** 可否放行（启动层只看这个 + 打印 [errors]）。 */
    val ok: Boolean get() = errors.isEmpty() && config != null

    fun describe(): String = buildString {
        append(if (ok) "§14 判据配置：通过" else "§14 判据配置：**拒绝**")
        if (errors.isNotEmpty()) {
            appendLine()
            append("错误 ${errors.size} 条：")
            errors.forEach { appendLine().append("  · [${it.checkId}/${it.field}] ${it.message}") }
        }
        if (warnings.isNotEmpty()) {
            appendLine()
            append("警告 ${warnings.size} 条（不拦路）：")
            warnings.forEach { appendLine().append("  · $it") }
        }
    }.trimEnd()
}

/**
 * §14.3 的原始节点视图：**解析器与 [CheckConfigView] 之间的桥**。
 *
 * ⚠️ 为什么必须留着原始树：内存模型 [ChecksConfig] 只装"核心认识的字段"，
 *    而插件读的是 `config.raw()`（它认识 `role_rules` / `not_applicable_ports`
 *    这些文档侧还没裁决的键）。若只留内存模型，这些键在解析时就被丢掉了——
 *    失效形态是**插件拒绝运行**（它要求这两个键），或者更坏：静默用不到配置而报告全绿。
 */
class ChecksDocument internal constructor(
    /** 顶层 `defaults` 节点（会并入每个 check 的 raw，见 [ChecksDocument.viewFor]）。 */
    internal val defaults: Map<String, Any?>,
    /** checkId → 该 check 的原始节点。 */
    internal val checkNodes: Map<String, Map<String, Any?>>,
) {
    /** 在册的 checkId（排序后，便于对照/输出）。 */
    val checkIds: List<String> get() = checkNodes.keys.sorted()

    /** 顶层 `defaults` 的原始形态（只读副本语义）。 */
    fun defaultsRaw(): Map<String, Any?> = defaults

    /**
     * 取某个 check 的配置视图；不存在该 id 返回 null。
     *
     * ⚠️ 返回**具体类型** [YamlCheckConfigView]（它实现了 [CheckConfigView]）：
     *    接口只够插件读，而运维/测试还需要"键是否存在"这类接口表达不了的能力。
     *    调用方若只按接口用，把它当 [CheckConfigView] 即可。
     *
     * ⚠️ **defaults 会并入每个 check 的 raw**，键名就是 `defaults`：
     *    插件侧读 `raw[CheckConfigKeys.DEFAULTS]`（`power_no_light_dbm` /
     *    `missing_data_policy` 的缺省来源），而 `defaults` 在 YAML 里是**顶层**节。
     *    两处并存是 §14.3 的既有事实，本层负责把它接成插件期望的形状。
     *    ⚠️ check 自己的同名键**优先**（更靠前的位置），避免"局部配置被全局覆盖"。
     */
    fun viewFor(checkId: String): YamlCheckConfigView? {
        val node = checkNodes[checkId] ?: return null
        val merged = LinkedHashMap<String, Any?>(node.size + 1)
        if (defaults.isNotEmpty()) merged[DEFAULTS_KEY] = defaults
        merged.putAll(node)
        return YamlCheckConfigView(checkId, merged)
    }

    internal companion object {
        const val DEFAULTS_KEY: String = "defaults"

        /** 空文档（没有 defaults、没有 check）——用于"配置为空"这一合法输入。 */
        val EMPTY: ChecksDocument = ChecksDocument(emptyMap(), emptyMap())
    }
}

/**
 * §14 判据配置的 YAML 解析器。
 *
 * ⚠️ 只做**映射**（YAML → 内存模型）与**调用既有校验器**。
 *    校验规则本身一条都不在这里重复实现：`ChecksConfigValidator` 是唯一来源，
 *    否则"配置合法的定义"会有两个版本。
 */
object ChecksConfigYaml {

    /** 本层认识的键（不认识的一律透传 + 进 warnings）。 */
    private val TOP_LEVEL_KEYS = setOf("version", "defaults", "checks")
    private val DEFAULT_KEYS = setOf("power_no_light_dbm", "missing_data_policy", "convergence_delay_sec")
    private val CHECK_KEYS = setOf(
        "id", "name", "enabled", "subject", "where", "metric", "rule",
        "role_overrides", "cross_aware", "tolerate_sentry_states",
    )
    private val WHERE_KEYS = setOf("port_role", "component_type", "board_model")
    private val RULE_KEYS = setOf("kind", "value", "value_dbm", "blacklist", "mode")

    /**
     * 解析 YAML 文本。
     *
     * @param source 来源描述（文件路径），只用于错误消息与审计。
     */
    fun parse(text: String, source: String = "<memory>"): ParsedChecksConfig {
        val root = try {
            Yaml.default.parseToYamlNode(text)
        } catch (e: Exception) {
            return ParsedChecksConfig(
                config = null,
                document = null,
                errors = listOf(
                    ValidationError(
                        checkId = "(yaml)",
                        field = "syntax",
                        message = "$source 不是合法 YAML：${e.javaClass.simpleName}: ${e.message}",
                    ),
                ),
                warnings = emptyList(),
            )
        }

        if (root !is YamlMap) {
            return ParsedChecksConfig(
                config = null,
                document = null,
                errors = listOf(
                    ValidationError(
                        checkId = "(yaml)",
                        field = "root",
                        message = "$source 的顶层必须是映射（含 version/defaults/checks），实际是 ${root::class.simpleName}",
                    ),
                ),
                warnings = emptyList(),
            )
        }

        val errors = mutableListOf<ValidationError>()
        val warnings = mutableListOf<String>()

        val version = scalarInt(root.nodeAt("version"), "(yaml)", "version", errors) ?: 1

        val defaultsNode = root.mapAt("defaults")
        if (defaultsNode == null && root.nodeAt("defaults") != null) {
            errors += ValidationError("(yaml)", "defaults", "defaults 必须是映射")
        }
        unknowns(defaultsNode, DEFAULT_KEYS, "(yaml)", "defaults", warnings)

        val defaults = defaultsNode?.let {
            ChecksDefaultsConfig(
                powerNoLightDbm = scalarDouble(it.nodeAt("power_no_light_dbm"), "(yaml)", "defaults.power_no_light_dbm", errors),
                missingDataPolicy = scalarText(it.nodeAt("missing_data_policy"), "(yaml)", "defaults.missing_data_policy", errors),
                convergenceDelaySec = scalarInt(it.nodeAt("convergence_delay_sec"), "(yaml)", "defaults.convergence_delay_sec", errors),
            )
        }

        val checksNode = root.nodeAt("checks")
        val checks = mutableListOf<CheckConfig>()
        val checkNodes = LinkedHashMap<String, Map<String, Any?>>()
        if (checksNode == null) {
            errors += ValidationError("(yaml)", "checks", "缺少 checks 节（§14.3：它是配置的主体）")
        } else if (checksNode !is YamlList) {
            errors += ValidationError("(yaml)", "checks", "checks 必须是列表，实际是 ${checksNode::class.simpleName}")
        } else {
            checksNode.items.forEachIndexed { i, item ->
                val map = item as? YamlMap
                if (map == null) {
                    errors += ValidationError("(yaml)", "checks[$i]", "每个检查项必须是映射，实际是 ${item::class.simpleName}")
                    return@forEachIndexed
                }
                // ⚠️ id 允许引号也可不引（`id: "3"` / `id: 3` 都见过）：一律取其**文本**，
                //    因为对外（审计/报告/插件）的 checkId 是字符串。
                val id = scalarText(map.nodeAt("id"), "(unknown)", "checks[$i].id", errors)
                val key = id ?: "(checks[$i] 无 id)"
                unknowns(map, CHECK_KEYS, key, "check", warnings)
                checks += mapCheck(map, id, key, errors, warnings)
                if (id != null) {
                    checkNodes[id] = map.toPlainMap() as Map<String, Any?>
                }
            }
        }

        if (errors.isNotEmpty()) {
            // ⚠️ 有映射错误时**不**再交给校验器：那时 config 是半成品，
            //    校验器会对着缺字段的对象报一堆级联错误，把真正的原因淹掉。
            return ParsedChecksConfig(config = null, document = null, errors = errors, warnings = warnings)
        }

        val config = ChecksConfig(version = version, defaults = defaults, checks = checks)
        val semantic = ChecksConfigValidator().validate(config)
        return ParsedChecksConfig(
            config = if (semantic.isEmpty()) config else null,
            document = ChecksDocument(defaultsNode?.toPlainMap() ?: emptyMap(), checkNodes),
            errors = semantic,
            warnings = warnings,
        )
    }

    /** 从文件读并解析（启动层入口）。 */
    fun parseFile(path: Path): ParsedChecksConfig {
        val text = try {
            Files.readString(path)
        } catch (e: Exception) {
            return ParsedChecksConfig(
                config = null,
                document = null,
                errors = listOf(
                    ValidationError("(file)", "read", "读不到 $path：${e.javaClass.simpleName}: ${e.message}"),
                ),
                warnings = emptyList(),
            )
        }
        return parse(text, source = path.toString())
    }

    // ------------------------------------------------------------------ 映射

    private fun mapCheck(
        map: YamlMap,
        id: String?,
        key: String,
        errors: MutableList<ValidationError>,
        warnings: MutableList<String>,
    ): CheckConfig {
        val where = map.mapAt("where")
        if (where == null && map.nodeAt("where") != null) {
            errors += ValidationError(key, "where", "where 必须是映射")
        }
        unknowns(where, WHERE_KEYS, key, "where", warnings)

        val rule = map.mapAt("rule")
        if (rule == null && map.nodeAt("rule") != null) {
            errors += ValidationError(key, "rule", "rule 必须是映射")
        }
        unknowns(rule, RULE_KEYS, key, "rule", warnings)

        val overridesNode = map.nodeAt("role_overrides")
        val overrides = mutableListOf<RoleOverrideConfig>()
        if (overridesNode != null) {
            if (overridesNode !is YamlList) {
                errors += ValidationError(key, "role_overrides", "role_overrides 必须是列表")
            } else {
                overridesNode.items.forEachIndexed { i, item ->
                    val om = item as? YamlMap
                    if (om == null) {
                        errors += ValidationError(key, "role_overrides[$i]", "每一项必须是映射 {port_role: [...], rule: {...}}")
                        return@forEachIndexed
                    }
                    overrides += RoleOverrideConfig(
                        portRole = stringList(om.nodeAt("port_role"), key, "role_overrides[$i].port_role", errors),
                        rule = om.mapAt("rule")?.let { mapRule(it, key, "role_overrides[$i].rule", errors) },
                    )
                }
            }
        }

        return CheckConfig(
            id = id,
            name = scalarText(map.nodeAt("name"), key, "name", errors),
            enabled = scalarBool(map.nodeAt("enabled"), key, "enabled", errors),
            subject = scalarText(map.nodeAt("subject"), key, "subject", errors),
            where = WhereConfig(
                portRole = stringList(where?.nodeAt("port_role"), key, "where.port_role", errors),
                componentType = stringList(where?.nodeAt("component_type"), key, "where.component_type", errors),
                boardModel = scalarText(where?.nodeAt("board_model"), key, "where.board_model", errors),
            ).takeIf { it.portRole != null || it.componentType != null || it.boardModel != null },
            metric = scalarText(map.nodeAt("metric"), key, "metric", errors),
            rule = rule?.let { mapRule(it, key, "rule", errors) },
            roleOverrides = overrides.takeIf { it.isNotEmpty() },
            crossAware = scalarBool(map.nodeAt("cross_aware"), key, "cross_aware", errors),
            tolerateSentryStates = stringList(map.nodeAt("tolerate_sentry_states"), key, "tolerate_sentry_states", errors),
        )
    }

    private fun mapRule(rule: YamlMap, key: String, path: String, errors: MutableList<ValidationError>): RuleConfig =
        RuleConfig(
            kind = scalarText(rule.nodeAt("kind"), key, "$path.kind", errors),
            // ⚠️ `value` 允许**显式 null**（§14.3 的检查项 1 就是 `value: null`，
            //    因为它的期望值由板型码表按槽位提供）。显式 null 在这里与"键缺失"
            //    在映射层的结果相同（都是 null），但**原始节点里可区分**（见 ConfigValue）。
            value = scalarText(rule.nodeAt("value"), key, "$path.value", errors),
            valueDbm = scalarDouble(rule.nodeAt("value_dbm"), key, "$path.value_dbm", errors),
            blacklist = stringList(rule.nodeAt("blacklist"), key, "$path.blacklist", errors),
            mode = scalarText(rule.nodeAt("mode"), key, "$path.mode", errors),
        )

    // ------------------------------------------------------------------ 标量

    private fun scalarText(
        node: YamlNode?,
        id: String,
        field: String,
        errors: MutableList<ValidationError>,
    ): String? = when (node) {
        null -> null
        // ⚠️⚠️ kaml 把 YAML 的 `key: null` / `key:` 表示成**独立的 YamlNull 节点**，
        //    而不是内容为 "null" 的 YamlScalar。把前者当"类型错"会误伤**合法配置**：
        //    §14.3 的检查项 1 就是 `rule: { kind: equals, value: null }`
        //    （期望值由板型码表按槽位提供）—— 这条曾经被本解析器判成"必须是标量"而拒掉，
        //    是"文档里的真实样例"这条端到端测试抓出来的。
        //    显式 null 在**原始节点**里仍与"键不存在"可区分（见 ConfigValue）。
        is YamlNull -> null
        is YamlScalar -> node.content
        else -> {
            errors += ValidationError(id, field, "$field 必须是标量，实际是 ${node::class.simpleName}")
            null
        }
    }

    private fun scalarInt(
        node: YamlNode?,
        id: String,
        field: String,
        errors: MutableList<ValidationError>,
    ): Int? {
        val text = scalarText(node, id, field, errors) ?: return null
        val v = text.trim().toIntOrNull()
        if (v == null) errors += ValidationError(id, field, "$field 必须是整数，实际是「$text」")
        return v
    }

    private fun scalarDouble(
        node: YamlNode?,
        id: String,
        field: String,
        errors: MutableList<ValidationError>,
    ): Double? {
        val text = scalarText(node, id, field, errors) ?: return null
        val v = text.trim().toDoubleOrNull()
        if (v == null) errors += ValidationError(id, field, "$field 必须是数值（dBm 量纲，§14.4-1），实际是「$text」")
        return v
    }

    private fun scalarBool(
        node: YamlNode?,
        id: String,
        field: String,
        errors: MutableList<ValidationError>,
    ): Boolean? {
        val text = scalarText(node, id, field, errors) ?: return null
        return when (text.trim().lowercase()) {
            "true" -> true
            "false" -> false
            else -> {
                errors += ValidationError(id, field, "$field 必须是 true/false，实际是「$text」")
                null
            }
        }
    }

    private fun stringList(
        node: YamlNode?,
        id: String,
        field: String,
        errors: MutableList<ValidationError>,
    ): List<String>? = when (node) {
        null -> null
        is YamlList -> node.items.mapIndexed { i, item ->
            when (item) {
                is YamlScalar -> item.content
                else -> {
                    errors += ValidationError(id, "$field[$i]", "$field 的元素必须是标量")
                    ""
                }
            }
        }
        is YamlScalar -> listOf(node.content) // `port_role: BUSINESS` 这样的单值写法也接受
        else -> {
            errors += ValidationError(id, field, "$field 必须是列表")
            null
        }
    }

    // ------------------------------------------------------------------ 工具

    /** 收拢"本层不认识的键"（透传但不静默）。 */
    private fun unknowns(
        map: YamlMap?,
        known: Set<String>,
        id: String,
        scope: String,
        warnings: MutableList<String>,
    ) {
        map ?: return
        val extra = map.keysSet() - known
        if (extra.isNotEmpty()) {
            warnings += "$id 的 $scope 含本层不认识的键（已原样透传给插件侧）：${extra.sorted()}"
        }
    }

    private fun YamlMap.keysSet(): Set<String> = entries.entries.map { it.key.content }.toSet()

    /** 把 kaml 的节点转成**纯 Kotlin 结构**（插件侧的 `raw()` 需要它能被自由遍历）。 */
    internal fun YamlNode.toPlain(): Any? = when (this) {
        is YamlScalar -> content
        is YamlList -> items.map { it.toPlain() }
        is YamlMap -> toPlainMap()
        else -> null // kaml 的第四种节点类型（YamlNull 等）统一落成 null
    }

    internal fun YamlMap.toPlainMap(): Map<String, Any?> =
        entries.entries.associate { it.key.content to it.value.toPlain() }
}

/** YAML 树的小工具（kaml 的键是 `YamlScalar`，需按 `content` 匹配）。 */
private fun YamlNode.nodeAt(key: String): YamlNode? =
    (this as? YamlMap)?.entries?.entries?.firstOrNull { it.key.content == key }?.value

private fun YamlNode.mapAt(key: String): YamlMap? = nodeAt(key) as? YamlMap
