/*
 * OECM — plugin-checkitem
 * 四个检查项**共用**的配置读取原语（§14 / §15 红线 5）
 *
 * ============================================================================
 * 【为什么要把它们抽出来（而不是每个检查项各写一份）】
 *
 * 端口角色判定（`role_rules` + §15 闭集 + §14.4-4 的"零命中即报错"）与
 * `missing_data_policy` 这两块不是"某个检查项的实现细节"，而是**跨检查项的红线**：
 *  - §15 红线 5：角色只能来自配置，不得按名字前缀猜；
 *  - §13.1-2 / §14.3：叶缺失不得算 PASS/FAIL，处置由配置给出。
 *
 * 若检查项 10（灭灯）自己再写一份角色解析，两份早晚会分叉，而分叉的失效形态是
 * "同一个口在检查项 3 是 BUSINESS、在检查项 10 却是别的角色"——报告里看不出来。
 * 故这里只留一份，四个检查项共用。
 *
 * ⚠️ 本文件里的**错误信息是契约**：既有测试按内容断言（如"静默失效"、"红线 5"、
 *    "合并为一条"）。抽取时逐字保留，不得顺手润色。
 * ============================================================================
 */
package com.oecm.checkitem

import com.oecm.southbound.model.CheckResult
import com.oecm.southbound.model.CheckStatus

// ============================================================================
// 弱类型取值（配置来自 YAML/Map，两种来源都要吃得下）
// ============================================================================

internal fun Any?.asMapOrNull(): Map<String, Any?>? =
    (this as? Map<*, *>)?.entries?.associate { (k, v) -> k.toString() to v }

internal fun Any?.asListOrNull(): List<Any?>? = this as? List<*>

internal fun Any?.asStringOrNull(): String? =
    when (this) {
        null -> null
        is String -> this
        else -> this.toString()
    }

internal fun Any?.asDoubleOrNull(): Double? =
    when (this) {
        null -> null
        is Number -> this.toDouble()
        is String -> this.trim().toDoubleOrNull()
        else -> null
    }

internal fun Any?.asBoolOrNull(): Boolean? =
    when (this) {
        null -> null
        is Boolean -> this
        // YAML 里写成字符串的布尔也算数（运维手写文件时很常见）
        is String ->
            when (this.trim().lowercase()) {
                "true" -> true
                "false" -> false
                else -> null
            }
        else -> null
    }

/** 字符串列表的解析（元素为空串即报错：空串作为名字/角色没有任何意义）。 */
internal fun Any?.asStringListOrNull(key: String): List<String>? =
    asListOrNull()?.mapIndexed { i, v ->
        val s = v.asStringOrNull()?.trim().orEmpty()
        if (s.isEmpty()) throw CheckConfigException("$key[$i] 是空字符串")
        s
    }

// ============================================================================
// 共用解析
// ============================================================================

internal object ConfigCommon {
    /** §15 端口角色闭集（本文档中唯一的角色名来源）。 */
    val ROLE_CLOSURE_TEXT: String = PortRole.WIRE_NAMES.joinToString(", ")

    // ------------------------------------------------------------------ 角色

    /**
     * 解析一个角色名。闭集外一律拒绝（**不是**"这个角色没有端口"）。
     *
     * 放行一个零命中的合法值，正是 §14.4-4 点名要堵的静默失效：
     * 按字面写 `port_role: [MGMT]` 能过校验，却永远匹配不到任何端口。
     */
    fun parseRole(
        value: Any?,
        path: String,
    ): PortRole {
        val raw = value.asStringOrNull()?.trim().orEmpty()
        return PortRole.of(raw) ?: throw CheckConfigException(
            "$path 含闭集外角色：'$raw'。§15 闭集=$ROLE_CLOSURE_TEXT。" +
                "注意：是 SR1/SR2 而不是 SR，是 MONT/MONR 而不是 MON，" +
                "ST1-4 要写成 ST1..ST4；网管口不属于本闭集（§15 红线 5）。" +
                "§14.4-4：角色名写错会让整组端口不被检查，而报告里看不到任何 FAIL。",
        )
    }

    /** 解析 `where.port_role` / `role_overrides[i].port_role` 这类角色列表。 */
    fun parseRoleList(
        node: Any?,
        pathPrefix: String,
    ): Set<PortRole> {
        val list =
            node.asListOrNull()
                ?: throw CheckConfigException("$pathPrefix 必须是角色列表（如 [BUSINESS, SR1]）")
        return list.mapIndexed { i, v -> parseRole(v, "$pathPrefix[$i]") }.toSet()
    }

    /**
     * 端口 → 角色的判定规则（**来自配置**，§15 红线 5）。
     *
     * 代码里没有任何"前缀 → 角色"的映射：角色表是设备事实（§1.3），随设备不同而不同，
     * 写进代码的后果是"命名一变，整组端口被静默判成别的角色"（§11 B3）。
     */
    fun parseRoleRules(
        node: Any?,
        key: String,
    ): List<RoleRule> {
        val rulesNode = node.asListOrNull()
        if (rulesNode.isNullOrEmpty()) {
            throw CheckConfigException(
                "缺少 $key：端口角色判定规则必须由配置给出（§15 红线 5）。" +
                    "代码按端口名前缀猜角色在泛化性上不成立（§11 B3），且设备命名一变就会把整组" +
                    "端口静默判成别的角色——那正是 §14.4-4 点名的「报告全绿但其实没查」的失效。" +
                    "请在配置里给出形如 [{role: BUSINESS, name_regex: \"^PORT-1-1-\\\\d+$\"}, " +
                    "{role: SR1, ports: [PORT-1-1-SR1]}] 的规则。",
            )
        }
        val roleRules = rulesNode.mapIndexed { i, item -> parseRoleRule(item, "$key[$i]") }

        // 同一角色多条规则 → "哪条生效"取决于声明顺序，属于隐患，当场拒绝。
        val duplicated =
            roleRules
                .groupingBy { it.role }
                .eachCount()
                .filterValues { it > 1 }
                .keys
        if (duplicated.isNotEmpty()) {
            throw CheckConfigException(
                "$key 对同一角色给了多条规则：" +
                    "${duplicated.map { it.wireName }.sorted()}。请合并为一条" +
                    "（同一条规则可同时给出 ports 与 name_regex）。",
            )
        }
        return roleRules
    }

    /**
     * 判定端口角色。返回 null 表示"配置没有任何规则能判定它"。
     *
     * ⚠️ 判定顺序是**确定的**，且不依赖声明顺序的"运气"：
     *    先精确名单，再正则。两者都没有的端口返回 null，
     *    由判定器落 SKIPPED_ROLE（显式），绝不回落到"猜"或"默认业务口"。
     */
    fun roleOf(
        port: String,
        roleRules: List<RoleRule>,
    ): PortRole? {
        roleRules.firstOrNull { port in it.exactPorts }?.let { return it.role }
        roleRules.firstOrNull { it.nameRegex?.matches(port) == true }?.let { return it.role }
        return null
    }

    /**
     * §14.4-4：`where.port_role` 声明的角色必须"能产生"，否则该组端口永不被检查
     * （既不出现在结果里，也不报任何 FAIL —— 全绿是最贵的一种错）。
     */
    fun assertRolesProducible(
        scopeRoles: Set<PortRole>,
        roleRules: List<RoleRule>,
    ) {
        if (scopeRoles.isEmpty()) return
        val producible = roleRules.map { it.role }.toSet()
        val impossible = scopeRoles - producible
        if (impossible.isNotEmpty()) {
            throw CheckConfigException(
                "where.port_role 声明了 ${impossible.map { it.wireName }.sorted()}，" +
                    "但没有任何 role_rules 能产生这些角色 → " +
                    "该组端口既不会被判定、也不会出现在结果里（§14.4-4 的静默失效）。",
            )
        }
    }

    /**
     * 端口公共的"本项不适用"口名单（§2 各检查项点名的设计事实，如
     * 检查项 3 的 1-11 板 MONT/MONR、检查项 10 的网管口）。
     */
    fun parseNotApplicablePorts(
        node: Any?,
        key: String,
    ): Set<String> {
        val list = node.asListOrNull() ?: return emptySet()
        return list
            .mapIndexed { i, v ->
                val name = v.asStringOrNull()?.trim().orEmpty()
                if (name.isEmpty()) throw CheckConfigException("$key[$i] 是空字符串")
                name
            }.toSet()
    }

    // ------------------------------------------------------------- 缺失处置

    /**
     * `missing_data_policy`（`defaults` 或检查项级）。
     *
     * 缺省 `report`：这是 §14.3 的推荐值，也是**安全方向**——
     * 缺失绝不自动变成 PASS/FAIL，而是留下一条可查的 DATA_MISSING。
     */
    fun parseMissingDataPolicy(
        raw: Map<String, Any?>,
        defaults: Map<String, Any?>?,
    ): MissingDataPolicy {
        val policyRaw =
            raw[CheckConfigKeys.MISSING_DATA_POLICY].asStringOrNull()?.trim()
                ?: defaults?.get(CheckConfigKeys.MISSING_DATA_POLICY).asStringOrNull()?.trim()
        return if (policyRaw == null) {
            MissingDataPolicy.REPORT
        } else {
            MissingDataPolicy.of(policyRaw) ?: throw CheckConfigException(
                "${CheckConfigKeys.MISSING_DATA_POLICY}=$policyRaw 不是合法取值 " +
                    "${MissingDataPolicy.WIRE_NAMES}（§14.3）",
            )
        }
    }

    /** 叶缺失时按策略落状态（四个检查项共用；detail 由调用方给全）。 */
    fun applyMissingPolicy(
        policy: MissingDataPolicy,
        checkId: String,
        subject: String,
        detail: String,
    ): CheckResult =
        CheckResult(
            checkId = checkId,
            subject = subject,
            status =
                when (policy) {
                    MissingDataPolicy.REPORT -> CheckStatus.DATA_MISSING
                    // ⚠️ `MissingDataPolicy.PASS` 已按产品裁决移除（缺失不得视为通过）：
                    //    见 CheckConfig.kt 里 MissingDataPolicy 的注释。
                    MissingDataPolicy.FAIL -> CheckStatus.FAIL
                },
            detail = detail,
        )

    // ------------------------------------------------------------ where 白名单

    /**
     * `where` 里出现本检查项不认识的筛选键 → 拒绝。
     *
     * 静默忽略筛选键会让检查范围**超出**运维的意图（例如把 board_model 的限定丢掉），
     * 而报告里看不出来——故当场拒绝（§14.4「启动即校验」）。
     */
    fun rejectUnsupportedWhereKeys(
        where: Map<String, Any?>?,
        supported: Set<String>,
        itemScopeText: String,
        knownGaps: Map<String, String> = emptyMap(),
    ) {
        where ?: return
        val unsupported = where.keys - supported
        if (unsupported.isEmpty()) return
        // 有些键不是"不认识"而是"模型里根本判不了"（如 §14.3 的 where.board_model：
        // §13.2 没有"端口 → 所属板卡"的关联，且禁止从端口名 parse 槽位语义）。
        // 对这类键给出**指名到键**的解释，否则运维只看到"不支持的筛选键"，会以为是实现漏了。
        val gapText = knownGaps.filterKeys { it in unsupported }.values.joinToString("")
        throw CheckConfigException(
            "where 含本检查项无法执行的筛选键：${unsupported.sorted()}。" +
                itemScopeText +
                gapText +
                "静默忽略筛选键会让检查范围超出运维的意图（例如把 board_model 的限定丢掉），" +
                "而报告里看不出来——故这里当场拒绝（§14.4「启动即校验」）。",
        )
    }

    /**
     * §2 / §14.3 的 `where.board_model` 为什么在本模块判不了（四处检查项共用同一段说明）。
     *
     * ⚠️ 这是一处 **§2 判据 vs §13.2 模型** 的不一致（已上报 DOC-EXCHANGE），
     *    不是本实现的偷懒：模型里没有任何"端口 → 所属板卡"的关联字段，
     *    而 §13.2 明确端口名是不透明字符串、**不得**从中 parse 槽位/板卡语义（§11 B3）。
     */
    const val BOARD_MODEL_GAP: String =
        "⚠️ 其中 board_model 是模型侧缺口，不是本项漏实现：§13.2 的 Component / OpticalPort " +
            "都没有『端口 → 所属板卡』的关联，而 §13.2 又明确端口名是不透明字符串、" +
            "不得从中 parse 槽位/板卡语义（§11 B3）。故本项无法按板型筛选——" +
            "请改用 where.port_role（本机 ST1-4 就只在 OCS-1-11 上，角色闭集已表达该事实）。"

    // ------------------------------------------------------------------ 规则

    private fun parseRoleRule(
        item: Any?,
        path: String,
    ): RoleRule {
        val node =
            item.asMapOrNull()
                ?: throw CheckConfigException("$path 必须是对象（形如 {role: SR1, ports: [PORT-1-1-SR1]}）")
        val role = parseRole(node[CheckConfigKeys.ROLE], "$path.${CheckConfigKeys.ROLE}")

        val ports =
            node[CheckConfigKeys.PORTS]
                .asListOrNull()
                .orEmpty()
                .mapIndexed { i, v ->
                    val name = v.asStringOrNull()?.trim().orEmpty()
                    if (name.isEmpty()) throw CheckConfigException("$path.${CheckConfigKeys.PORTS}[$i] 是空字符串")
                    name
                }.toSet()

        val regexRaw = node[CheckConfigKeys.NAME_REGEX].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val regex =
            regexRaw?.let {
                runCatching { Regex(it) }.getOrElse { e ->
                    throw CheckConfigException("$path.${CheckConfigKeys.NAME_REGEX} 不是合法正则：'$it'（${e.message}）")
                }
            }

        if (ports.isEmpty() && regex == null) {
            throw CheckConfigException(
                "$path 必须给出 ${CheckConfigKeys.PORTS} 或 ${CheckConfigKeys.NAME_REGEX} 之一：" +
                    "一条什么都不匹配的角色规则等于没写，而且它会通过闭集校验" +
                    "（§14.4-4 的静默失效）。",
            )
        }
        return RoleRule(role, ports, regex)
    }
}
