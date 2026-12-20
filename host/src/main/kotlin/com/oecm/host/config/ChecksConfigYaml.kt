/*
 * OECM — host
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
 *  2. **键分三类**（命名即契约，见 [KeySurvey]）：
 *
 *     | 类别 | 本层做什么 | 有声音吗 |
 *     |---|---|---|
 *     | **已知键**（`KEYS_*`） | **解释**它：映射进内存模型、参与闭集/量纲/scope 校验 | 出错才报 |
 *     | **透传键**（**由插件声明**，见 [ExplicitCheckItemKeys]） | **不解释**，但**明确知道它应当存在**，原样交给插件侧 | **不报**（见下） |
 *     | **未知键** | 不认识、也没登记过：原样透传 + 警告 | 警告，但不拦路 |
 *
 *     ⚠️ **透传键来自插件自己的声明**（`CheckItem.configKeys`），且声明的是**路径**
 *        （如 `rule.when_unused`、`role_rules`）——因为插件域键不只在顶层：
 *        检查项 11 就在宿主已解释的 `rule` 对象**内部**加了 `when_unused`
 *        （`rule` 是 §14.1 的 `kind` 闭集词汇表所在地，运维看到"rule 里有不认识的键"
 *        最容易误以为自己写错了 kind）。
 *        ⚠️ 按路径分类**不会**让整个 `rule` 变成透传：`rule.kind` 仍是宿主已知键，
 *        §14.4-2 的闭集校验照旧生效（有测试钉住）。
 *
 *     ⚠️ **透传键来自插件自己的声明**（`CheckItem.configKeys`）：
 *        宿主不可能知道"检查项 1 会读 `board_expectations`、检查项 10 会读 `properties`"，
 *        靠宿主手工维护一张表**注定永远不全**——而它的失效恰好是双面的：
 *        漏登记 ⇒ 合法键被报"不认识"（假警报；实测已在 `board_expectations` /
 *        `properties` 上发生），没登记 ⇒ 拼错的键**检测不到**（报告全绿但没查）。
 *        故本层改为**从插件声明推导**透传集，宿主只保留一份**过渡兜底**
 *        （见 [FALLBACK_CHECK_KEYS]，等所有插件都声明后删除）。
 *
 *     ⚠️ 为什么必须把"透传键"单独列成一类，而不是塞进"已知键"了事：
 *        `role_rules` / `not_applicable_ports` 是**插件侧的必填语义**
 *        （plugin-checkitem 缺 `role_rules` 会**拒绝运行**，§15 红线 5：
 *        端口角色必须由配置给出，不得按端口名猜）。把它们混进"已知键"会让本层
 *        装作会解释它们（实际不解释，也不该解释——那是插件域语义）；
 *        而不登记它们，就会对**合法且必需**的配置报"本层不认识"——
 *        这条警告还藏着一个更坏的将来：**一旦有人把"未知键"从警告收紧成错误
 *        （一个很自然的加固方向），合法配置会在启动期被拒**，
 *        而症状与该改动看起来毫无关系。
 *
 *     ⚠️ 本层**刻意没有**"未知键即错误"的开关：那是另一个独立决定，
 *        且会影响所有尚未定名的扩展键。若将来要加，应当是**显式开关且默认仍是警告**。
 *        当前行为（未知键 ⇒ 警告，不拦路）由测试钉住。
 * ============================================================================
 */
package com.oecm.host.config

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlNull
import com.charleskorn.kaml.YamlScalar
import com.oecm.plugin.CheckConfigView
import com.oecm.plugin.CheckItem
import java.nio.file.Files
import java.nio.file.Path

/**
 * 一次解析的结果。
 *
 * @param config 解析出的内存模型（有**任何**错误时为 null：半成品配置比没有配置更危险）
 * @param document 原始节点视图（供插件侧 `CheckConfigView.raw()` 读取）
 * @param errors **机读**错误：语法 / 类型 / §14.4 语义，全部经这一个列表返回
 * @param warnings 有声音但不拦路的问题（**只含真正未知的键**；透传键不出现在这里）
 * @param passedThrough 本次认定的**透传键**：checkId → 键名（含来源说明见下）。
 *        ⚠️ 结构化而不是塞进 [warnings] 的一行字：启动层/测试可以据此断言
 *        "插件要的键确实到位了"，而不用去解析人读消息。
 * @param passedThroughByFallback 其中**只有兜底集在撑**的键（插件没声明它们）。
 *        ⚠️ 这一项是**删除兜底集的依据**：当真实插件全部声明后，这里的键应当为空；
 *        不为空就说明还有插件的声明漏了（或还依赖着我们这份过渡清单）。
 */
data class ParsedChecksConfig(
    val config: ChecksConfig?,
    val document: ChecksDocument?,
    val errors: List<ValidationError>,
    val warnings: List<String>,
    val passedThrough: Map<String, List<String>> = emptyMap(),
    val passedThroughByFallback: Set<String> = emptySet(),
) {
    /** 可否放行（启动层只看这个 + 打印 [errors]）。 */
    val ok: Boolean get() = errors.isEmpty() && config != null

    fun describe(): String =
        buildString {
            append(if (ok) "§14 判据配置：通过" else "§14 判据配置：拒绝")
            if (errors.isNotEmpty()) {
                appendLine()
                append("错误 ${errors.size} 条：")
                errors.forEach { appendLine().append("  · [${it.checkId}/${it.field}] ${it.message}") }
            }
            if (passedThrough.isNotEmpty()) {
                // ⚠️ 措辞与"警告"分开：这些键本层**认识**（只是不解释，交给插件侧），
                //    说成"不认识"是误导——app 侧实跑时正是被那句话告了一状。
                appendLine()
                append("透传键 ${passedThrough.size} 处（本层不解释，原样交给插件侧）：")
                passedThrough.forEach { (checkId, keys) ->
                    val fallback = keys.filter { it.substringAfterLast('.') in passedThroughByFallback }
                    val mark = if (fallback.isEmpty()) "" else "（其中 ${fallback.sorted()} 靠兜底集）"
                    appendLine().append("  · $checkId → ${keys.sorted()}$mark")
                }
            }
            if (warnings.isNotEmpty()) {
                appendLine()
                append("警告 ${warnings.size} 条（不拦路，均为真正未知的键）：")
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
    // ------------------------------------------------------------------ 键的登记
    //
    // 三类的区别见文件头。**新增键时先想清楚它属于哪一类**：
    //   能映射进内存模型并参与校验 → 已知键
    //   本层不解释、但已知某个插件依赖它 → 透传键
    //   其余 → 不登记（进"未知键"，仍然只是警告）

    /** **已知键**：本层解释它。 */
    private val TOP_LEVEL_KEYS = setOf("version", "defaults", "checks")
    private val DEFAULT_KEYS = setOf("power_no_light_dbm", "missing_data_policy", "convergence_delay_sec")
    private val CHECK_KEYS =
        setOf(
            "id",
            "name",
            "enabled",
            "subject",
            "where",
            "metric",
            "rule",
            "role_overrides",
            "cross_aware",
            "tolerate_sentry_states",
        )
    private val WHERE_KEYS = setOf("port_role", "component_type", "board_model")
    private val RULE_KEYS = setOf("kind", "value", "value_dbm", "blacklist", "mode")

    /**
     * **兜底透传键**（check 节）——⚠️⚠️ **过渡手段，不是机制**。
     *
     * 机制是**插件自己声明**（`CheckItem.configKeys`，见 [ExplicitCheckItemKeys]）：
     * 宿主不可能维护出一张完整的插件键表，这张表就是证据——
     * 它只登记了 `role_rules` / `not_applicable_ports`，于是同属插件域的
     * `board_expectations`（检查项 1）与 `properties`（检查项 10）被误报成"不认识"。
     *
     * ⚠️ 保留它的唯一理由：**未声明键的插件**（`configKeys` 为空，例如还没升级的第三方插件）
     *    行为必须与扩展前**完全一致**——不得因为这次改造让它更严（多报警告）
     *    或更松（本来能发现的笔误反而放过）。
     *
     * ⚠️ **何时可以删**：`ParsedChecksConfig.passedThroughByFallback` 为空，
     *    即**所有在用的插件都已声明自己的键**。届时删除本常量即可
     *    （保留它会永远掩盖"某个插件忘了声明"这件事：它的键会被当合法键放行）。
     *
     * ⚠️⚠️ 【待文档侧裁决（DOC-EXCHANGE R11）】
     *    §14.3 只给了 `where.port_role`（筛哪些角色），**没有**给
     *    "哪个口是什么角色"——而 §15 红线 5 要求角色判定来自配置。
     *    故插件侧新增了这两个键，其**正式节名与位置尚未裁决**。
     *    裁决后若改名/改位置，只需改插件声明，**不要**在插件里再发明第三套命名。
     *
     * ⚠️ 本层**不校验透传键的必填性**：`role_rules` 是**检查项 3** 的必填语义
     *    （缺了插件会拒绝运行），但检查项 5/10/11 等按自己的 profile 决定要不要它——
     *    在这里按 check 全局要求必填会制造假警报。必填性由**插件**裁决。
     */
    val FALLBACK_CHECK_KEYS: Set<String> =
        setOf(
            "role_rules", // 哪个口是什么角色（R11）
            "not_applicable_ports", // 设计上就没有 input 叶的口（R11）
        )

    /**
     * 收集插件声明的配置键：`checkId → 键集`（可直接喂给 [parse] 的 `declaredPluginKeys`）。
     *
     * ⚠️ 只依赖 `plugin-api` 的 [CheckItem]（**不依赖 plugin-loader**，也不依赖任何具体插件）：
     *    接线方（engine/app 的检查项注册表）把在册的检查项传进来即可。
     */
    fun declaredKeysOf(items: Iterable<CheckItem>): Map<String, Set<String>> =
        items.associate { it.id to it.configKeys }

    /**
     * 收集插件声明的 `rule.kind`：`checkId → kind 集`（喂给 [parse] 的 `declaredPluginKinds`）。
     *
     * ⚠️ 与 [declaredKeysOf] **同一条通路、同一个理由**：核心不维护只属于插件域的名字表。
     *    接线方把在册的检查项传进来即可（本函数只依赖 `plugin-api` 的 [CheckItem]）。
     */
    fun declaredKindsOf(items: Iterable<CheckItem>): Map<String, Set<String>> =
        items.associate { it.id to it.ruleKinds }

    /**
     * 解析 YAML 文本。
     *
     * @param source 来源描述（文件路径），只用于错误消息与审计。
     * @param declaredPluginKeys **插件声明的配置键（路径）**：`checkId → 键集`，
     *        路径相对 check 节（`role_rules` 顶层、`rule.when_unused` 内层），
     *        由 [declaredKeysOf] 从在册的 [CheckItem] 得到。
     *        ⚠️ 缺省空表 = "没有插件声明"，此时退回 [FALLBACK_CHECK_KEYS]（过渡语义，行为与扩展前一致）。
     * @param declaredPluginKinds **插件声明的 `rule.kind`**：`checkId → kind 集`，
     *       由 [declaredKindsOf] 从在册的 [CheckItem] 得到。它们与 §14.1 的已知集**并集**放行
     *       （§14.4-2）；缺省空表 = 只认 §14.1 已知集（行为与扩展前一致）。
     */
    fun parse(
        text: String,
        source: String = "<memory>",
        declaredPluginKeys: Map<String, Set<String>> = emptyMap(),
        declaredPluginKinds: Map<String, Set<String>> = emptyMap(),
    ): ParsedChecksConfig {
        val root =
            try {
                Yaml.default.parseToYamlNode(text)
            } catch (e: Exception) {
                return ParsedChecksConfig(
                    config = null,
                    document = null,
                    errors =
                        listOf(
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
                errors =
                    listOf(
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
        val passedThrough = mutableMapOf<String, MutableList<String>>()
        val fallbackUsed = mutableSetOf<String>()

        val version = scalarInt(root.nodeAt("version"), "(yaml)", "version", errors) ?: 1

        val defaultsNode = root.mapAt("defaults")
        if (defaultsNode == null && root.nodeAt("defaults") != null) {
            errors += ValidationError("(yaml)", "defaults", "defaults 必须是映射")
        }
        survey(
            defaultsNode,
            DEFAULT_KEYS,
            "(yaml)",
            "defaults",
            warnings,
            passedThrough,
            declaredKeys = declaredPluginKeys["(defaults)"].orEmpty(),
            scopePath = "defaults",
        )

        val defaults =
            defaultsNode?.let {
                ChecksDefaultsConfig(
                    powerNoLightDbm =
                        scalarDouble(
                            it.nodeAt("power_no_light_dbm"),
                            "(yaml)",
                            "defaults.power_no_light_dbm",
                            errors,
                        ),
                    missingDataPolicy =
                        scalarText(
                            it.nodeAt("missing_data_policy"),
                            "(yaml)",
                            "defaults.missing_data_policy",
                            errors,
                        ),
                    convergenceDelaySec =
                        scalarInt(
                            it.nodeAt("convergence_delay_sec"),
                            "(yaml)",
                            "defaults.convergence_delay_sec",
                            errors,
                        ),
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
                // ⚠️ 透传集 = **该检查项声明的键** ∪ 兜底集：
                //    取并集是刻意的——兜底集存在的意义就是"未声明时行为不变"，
                //    而它同时也要覆盖"声明了但还沿用旧键"的过渡期插件。
                //    代价：兜底集里的两个键对**所有** check 都放行（等它被删除后就消失）。
                val declared = id?.let { declaredPluginKeys[it] }.orEmpty()
                survey(
                    map = map,
                    known = CHECK_KEYS,
                    id = key,
                    scope = "check",
                    warnings = warnings,
                    passedThrough = passedThrough,
                    passThroughKeys = declared + FALLBACK_CHECK_KEYS,
                    declaredKeys = declared,
                    fallbackKeys = FALLBACK_CHECK_KEYS,
                    fallbackUsed = fallbackUsed,
                    scopePath = "",
                )
                checks +=
                    mapCheck(
                        map = map,
                        id = id,
                        key = key,
                        errors = errors,
                        warnings = warnings,
                        passedThrough = passedThrough,
                        declaredKeys = id?.let { declaredPluginKeys[it] }.orEmpty(),
                    )
                if (id != null) {
                    checkNodes[id] = map.toPlainMap() as Map<String, Any?>
                }
            }
        }

        if (errors.isNotEmpty()) {
            // ⚠️ 有映射错误时**不**再交给校验器：那时 config 是半成品，
            //    校验器会对着缺字段的对象报一堆级联错误，把真正的原因淹掉。
            return ParsedChecksConfig(
                config = null,
                document = null,
                errors = errors,
                warnings = warnings,
                passedThrough = passedThrough.mapValues { it.value.sorted() },
                passedThroughByFallback = fallbackUsed,
            )
        }

        val config = ChecksConfig(version = version, defaults = defaults, checks = checks)
        val semantic = ChecksConfigValidator().validate(config, declaredPluginKinds)
        return ParsedChecksConfig(
            config = if (semantic.isEmpty()) config else null,
            document = ChecksDocument(defaultsNode?.toPlainMap() ?: emptyMap(), checkNodes),
            errors = semantic,
            warnings = warnings,
            passedThrough = passedThrough.mapValues { it.value.sorted() },
            passedThroughByFallback = fallbackUsed,
        )
    }

    /** 从文件读并解析（启动层入口）。 */
    fun parseFile(
        path: Path,
        declaredPluginKeys: Map<String, Set<String>> = emptyMap(),
        declaredPluginKinds: Map<String, Set<String>> = emptyMap(),
    ): ParsedChecksConfig {
        val text =
            try {
                Files.readString(path)
            } catch (e: Exception) {
                return ParsedChecksConfig(
                    config = null,
                    document = null,
                    errors =
                        listOf(
                            ValidationError("(file)", "read", "读不到 $path：${e.javaClass.simpleName}: ${e.message}"),
                        ),
                    warnings = emptyList(),
                )
            }
        return parse(
            text,
            source = path.toString(),
            declaredPluginKeys = declaredPluginKeys,
            declaredPluginKinds = declaredPluginKinds,
        )
    }

    // ------------------------------------------------------------------ 映射

    private fun mapCheck(
        map: YamlMap,
        id: String?,
        key: String,
        errors: MutableList<ValidationError>,
        warnings: MutableList<String>,
        passedThrough: MutableMap<String, MutableList<String>>,
        declaredKeys: Set<String> = emptySet(),
    ): CheckConfig {
        val where = map.mapAt("where")
        if (where == null && map.nodeAt("where") != null) {
            errors += ValidationError(key, "where", "where 必须是映射")
        }
        survey(
            where,
            WHERE_KEYS,
            key,
            "where",
            warnings,
            passedThrough,
            declaredKeys = declaredKeys,
            scopePath = "where",
        )

        val rule = map.mapAt("rule")
        if (rule == null && map.nodeAt("rule") != null) {
            errors += ValidationError(key, "rule", "rule 必须是映射")
        }
        survey(rule, RULE_KEYS, key, "rule", warnings, passedThrough, declaredKeys = declaredKeys, scopePath = "rule")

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
                    overrides +=
                        RoleOverrideConfig(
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
            where =
                WhereConfig(
                    portRole = stringList(where?.nodeAt("port_role"), key, "where.port_role", errors),
                    componentType = stringList(where?.nodeAt("component_type"), key, "where.component_type", errors),
                    boardModel = scalarText(where?.nodeAt("board_model"), key, "where.board_model", errors),
                ).takeIf { it.portRole != null || it.componentType != null || it.boardModel != null },
            metric = scalarText(map.nodeAt("metric"), key, "metric", errors),
            rule = rule?.let { mapRule(it, key, "rule", errors) },
            roleOverrides = overrides.takeIf { it.isNotEmpty() },
            crossAware = scalarBool(map.nodeAt("cross_aware"), key, "cross_aware", errors),
            tolerateSentryStates =
                stringList(
                    map.nodeAt("tolerate_sentry_states"),
                    key,
                    "tolerate_sentry_states",
                    errors,
                ),
        )
    }

    private fun mapRule(
        rule: YamlMap,
        key: String,
        path: String,
        errors: MutableList<ValidationError>,
    ): RuleConfig =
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
    ): String? =
        when (node) {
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
    ): List<String>? =
        when (node) {
            null -> null
            is YamlList ->
                node.items.mapIndexed { i, item ->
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

    /**
     * 把一节里的键分成三类（见 [KeySurvey]）。
     *
     * ⚠️ 分完之后只有 [KeySurvey.unknown] 会产生警告：**透传键不报警**。
     *    这条区别就是本文件存在的理由——它决定了
     *    "将来把未知键收紧成错误"时，合法配置会不会被误拒。
     */
    private fun survey(
        map: YamlMap?,
        known: Set<String>,
        id: String,
        scope: String,
        warnings: MutableList<String>,
        passedThrough: MutableMap<String, MutableList<String>>,
        passThroughKeys: Set<String> = emptySet(),
        declaredKeys: Set<String> = emptySet(),
        fallbackKeys: Set<String> = emptySet(),
        fallbackUsed: MutableSet<String> = mutableSetOf(),
        /** 本节相对 check 根的**路径前缀**："" = check 节本身，`rule` / `where` / `defaults` = 其内层。 */
        scopePath: String = "",
    ) {
        map ?: return
        val keys = map.keysSet()
        // ⚠️ 声明的是**路径**：本节只看属于本节的声明（`rule.when_unused` 只在 rule 节生效），
        //    故声明一个内层键**不会**把外层对象整体变成透传（`rule.kind` 的闭集校验不受影响）。
        val declaredHere =
            if (scopePath.isEmpty()) {
                declaredKeys.filter { '.' !in it }.toSet()
            } else {
                declaredKeys.filter { it.startsWith("$scopePath.") }.map { it.removePrefix("$scopePath.") }.toSet()
            }
        val fallbackHere = if (scopePath.isEmpty()) fallbackKeys else emptySet()
        val survey = KeySurvey.classify(keys, known, declaredHere + fallbackHere)
        if (survey.passedThrough.isNotEmpty()) {
            val full = { k: String -> if (scopePath.isEmpty()) "$scope.$k" else "$scopePath.$k" }
            passedThrough.getOrPut(id) { mutableListOf() } += survey.passedThrough.sorted().map(full)
            // ⚠️ 只有"**这条配置里真的出现了**、且只有兜底集在撑"的键才算用到兜底。
            //    早先的写法是"该 check 没声明到的兜底键一律算用到了"——于是配置里
            //    根本没有这些键时也会被标成"兜底在用"，删除依据就失真了（测试抓出来的）。
            fallbackUsed += survey.passedThrough.filter { it in fallbackHere && it !in declaredHere }
        }
        if (survey.unknown.isNotEmpty()) {
            // ⚠️ 报警时给出**路径**（`rule.when_unused` 而不是 `when_unused`）：
            //    同一个键名可能在多个节里合法与否不同，只给末段会让运维猜位置。
            val shown = survey.unknown.sorted().map { k -> if (scopePath.isEmpty()) "$scope.$k" else "$scopePath.$k" }
            warnings += "$id 的 $scope 含本层不认识的键（已原样透传给插件侧）：$shown"
        }
    }

    private fun YamlMap.keysSet(): Set<String> = entries.entries.map { it.key.content }.toSet()

    /** 把 kaml 的节点转成**纯 Kotlin 结构**（插件侧的 `raw()` 需要它能被自由遍历）。 */
    internal fun YamlNode.toPlain(): Any? =
        when (this) {
            is YamlScalar -> content
            is YamlList -> items.map { it.toPlain() }
            is YamlMap -> toPlainMap()
            else -> null // kaml 的第四种节点类型（YamlNull 等）统一落成 null
        }

    internal fun YamlMap.toPlainMap(): Map<String, Any?> =
        entries.entries.associate { it.key.content to it.value.toPlain() }
}

/**
 * 一节里的键，按本层的态度分类（文件头有表格）。
 *
 * ⚠️ 独立成类型（而不是三个 `Set` 变量）的理由：这三类的**区别本身就是契约**，
 *    散成裸集合后，下一个人在 `unknowns` 里加逻辑时看不出"透传 ≠ 未知"。
 */
data class KeySurvey(
    /** 本层解释的键。 */
    val known: Set<String> = emptySet(),
    /** 本层不解释、但登记过的键（**不报警**）。 */
    val passedThrough: Set<String> = emptySet(),
    /** 本层不认识、也没登记过的键（**报警，但不拦路**）。 */
    val unknown: Set<String> = emptySet(),
) {
    companion object {
        fun classify(
            keys: Set<String>,
            known: Set<String>,
            passThrough: Set<String>,
        ): KeySurvey {
            // ⚠️ 三类必须**互斥**（有测试钉住）：插件完全可以声明一个宿主已解释的键
            //    （如 `rule`）——那是冗余但无害的声明，此时它属于 `known`，
            //    不得同时出现在 `passedThrough` 里，否则"并集覆盖 + 两两不相交"就不成立。
            val knownHere = keys intersect known
            val passedHere = (keys intersect passThrough) - known
            val unknown = keys - known - passThrough
            return KeySurvey(known = knownHere, passedThrough = passedHere, unknown = unknown)
        }
    }
}

/** YAML 树的小工具（kaml 的键是 `YamlScalar`，需按 `content` 匹配）。 */
private fun YamlNode.nodeAt(key: String): YamlNode? =
    (this as? YamlMap)
        ?.entries
        ?.entries
        ?.firstOrNull { it.key.content == key }
        ?.value

private fun YamlNode.mapAt(key: String): YamlMap? = nodeAt(key) as? YamlMap
