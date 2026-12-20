/*
 * OECM — plugin-checkitem
 * 检查项 10：哨兵/MON 灭灯（§2 表第 10 行）
 *
 * ============================================================================
 * 【§2 原文（逐字，不得改写判据）】
 *
 *   | 10 | 哨兵/MON灭灯 | `components` /
 *        properties/property[name=rx-port-fault|tx-port-fault]/state/value |
 *        全部 == false（**272 业务口**；网管口 PORT-1-71/72-NM **无此 property**，
 *        不属本项范围，见 §1.3）。⚠️ 灭灯 ≠ 交叉 DOWN，两套独立检测，不得互为代理 |
 *
 * ============================================================================
 * 【范围为什么是"角色"而不是"名字里有 PORT 的就是"】
 *
 *   候选端口全集用 §2 的 **filter 策略 1**（"客户端按 name 前缀 `PORT-` 过滤"）取得，
 *   但**是否参与判定**由配置的角色规则给出（§15 红线 5）：
 *     where.port_role: [BUSINESS]  + role_rules（哪个口是什么角色）
 *
 *   网管口 `PORT-1-71-NM` / `PORT-1-72-NM` 因此落 **SKIPPED_ROLE** 而不是 FAIL：
 *   它们没有 `rx/tx-port-fault` property（§1.3），而 §2 明确说它们"不属本项范围"。
 *   ⚠️ 注意 §15 红线 5 的闭集里**没有** `MGMT` 之类角色——给闭集加一个现实中零命中的
 *      合法值，恰好会制造它要堵的静默失效。网管口只要**不被任何 role_rule 覆盖**，
 *      本项就会如实报"没有规则能判定它的角色 → SKIPPED_ROLE"。这是有意的设计，不是遗漏。
 *
 * ============================================================================
 * 【"灭灯 ≠ 交叉 DOWN" 在代码里的落地：本项**不读** crossLinks】
 *
 *   §2 与 §13.3 都点名：`rx-port-fault=true`（灭灯）不影响交叉 state，
 *   两者相互独立——**不得用灭灯作为 DOWN 的代理判据**，反之亦然。
 *   故本判定器只接收 [DeviceSnapshot] 里的 `components[].properties`：
 *   交叉链表（crossLinks）在这里**从不被读取**，且有一条测试用"交叉 DOWN 的口"钉住
 *   "本项结论不受交叉影响"——否则两套检测会在实现里悄悄退化成一套。
 * ============================================================================
 */
package com.oecm.checkitem

import com.oecm.plugin.CheckConfigView
import com.oecm.plugin.CheckContext
import com.oecm.southbound.model.CheckResult
import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.model.Component
import com.oecm.southbound.model.DeviceSnapshot

/** 检查项 10 的插件身份（与本插件 jar 的清单文件逐字一致）。 */
object PortFaultLedSpec {
    const val PLUGIN_ID: String = "plugin-checkitem-port-fault-led"
    const val CHECK_ID: String = "10"
    const val CAPABILITY_NAME: String = "check-item.port-fault-led"

    val PLUGIN: CheckItemPluginSpec = CheckItemPluginSpec(PLUGIN_ID, CHECK_ID, CAPABILITY_NAME)
}

/** 检查项 10 的配置键。 */
object PortFaultLedKeys {
    const val WHERE = CheckConfigKeys.WHERE
    const val PORT_ROLE = CheckConfigKeys.PORT_ROLE

    /** 灭灯 property 的**精确 YANG 名**（§2：`rx-port-fault` / `tx-port-fault`）。 */
    const val PROPERTIES = "properties"

    /** §14.1 的 kind：`all_false`。 */
    const val KIND_ALL_FALSE: String = "all_false"
}

/** 一个口在快照里的灭灯读数。 */
internal sealed interface LedReading {
    /** property 名（`rx-port-fault` 等）。 */
    val name: String

    /** property 存在且值可读。 */
    data class Value(
        override val name: String,
        val raw: String,
    ) : LedReading

    /**
     * property 缺失（整条 property 不在响应里，或值读不到）。
     *
     * @param leafPath 该 property 在 missingPaths 里的叶路径（与解析器约定一致）
     * @param recorded 解析器是否把它记进了 missingPaths（未记 = 上游不一致，值得在 detail 里点出）
     */
    data class Absent(
        override val name: String,
        val leafPath: String,
        val recorded: Boolean,
    ) : LedReading

    companion object {
        /**
         * property 在 missingPaths 里的叶路径。
         *
         * ⚠️ 必须与解析器写入的路径**逐字一致**
         *    （southbound-parse 的 `LeafPaths.PROPERTY_RX_PORT_FAULT = "properties/property[rx-port-fault]/state/value"`）。
         *    `LeafPaths` 是解析模块的 internal 常量，插件依赖不到（也不应依赖实现模块），
         *    故此处按同一约定拼出，并由测试用同一字面量构造缺失来钉住。
         */
        fun leafPathOf(propertyName: String): String = "properties/property[$propertyName]/state/value"
    }
}

/** 检查项 10 的配置（已校验）。 */
data class FaultLedConfig(
    /** 本项覆盖的角色（`where.port_role`）。空集 = 不限定。 */
    val scopeRoles: Set<PortRole>,
    /** 端口 → 角色的判定规则（**配置给出**，§15 红线 5）。 */
    val roleRules: List<RoleRule>,
    /** 明确声明"本项对该口不适用"的口。 */
    val notApplicablePorts: Set<String>,
    /** 灭灯 property 的精确名字（保持配置顺序，报告按此顺序列出）。 */
    val faultProperties: List<String>,
    val missingDataPolicy: MissingDataPolicy,
) {
    /** 覆盖角色的展示文本（进 detail，便于运维对照配置）。 */
    val scopeText: String get() = scopeRoles.map { it.wireName }.sorted().joinToString(",")

    /** 判定端口角色；null = 配置没有任何规则能判定它（判定器落 SKIPPED_ROLE，不猜）。 */
    fun roleOf(port: String): PortRole? = ConfigCommon.roleOf(port, roleRules)
}

/** 检查项 10 的配置读取与校验（§14.4「启动即校验，失败即拒绝启动」）。 */
object PortFaultLedReader {
    fun read(view: CheckConfigView): FaultLedConfig = read(view.raw())

    fun read(raw: Map<String, Any?>): FaultLedConfig {
        val defaults = raw[CheckConfigKeys.DEFAULTS].asMapOrNull()

        val where = raw[PortFaultLedKeys.WHERE].asMapOrNull()
        ConfigCommon.rejectUnsupportedWhereKeys(
            where,
            supported = setOf(PortFaultLedKeys.PORT_ROLE),
            itemScopeText = "检查项 10 是端口粒度（§14.2 subject=port），只支持 where.port_role。",
        )
        val scopeRoles =
            where
                ?.get(PortFaultLedKeys.PORT_ROLE)
                ?.let { ConfigCommon.parseRoleList(it, "${PortFaultLedKeys.WHERE}.${PortFaultLedKeys.PORT_ROLE}") }
                ?.toSet()
                ?: emptySet()

        // ---- rule：本项只实现 all_false（§14.1）----
        val ruleNode =
            raw[CheckConfigKeys.RULE].asMapOrNull()
                ?: throw CheckConfigException(
                    "缺少 ${CheckConfigKeys.RULE}：判据必须由配置给出（§15 红线 4）。" +
                        "检查项 10 的形态是 {kind: ${PortFaultLedKeys.KIND_ALL_FALSE}}。",
                )
        val kindRaw = ruleNode[CheckConfigKeys.KIND].asStringOrNull()?.trim().orEmpty()
        if (kindRaw != PortFaultLedKeys.KIND_ALL_FALSE) {
            throw CheckConfigException(
                "${CheckConfigKeys.RULE}.${CheckConfigKeys.KIND}='$kindRaw' 不是检查项 10 的判据形态" +
                    "（本项只实现 ${PortFaultLedKeys.KIND_ALL_FALSE}：全部 == false）。" +
                    "§14.1 词汇表全集=${Section14_1Kinds.ALL}——出现 equals_when_idle / blacklist_absent 等，" +
                    "通常是把别的检查项的配置抄错了行。",
            )
        }

        // ---- properties：灭灯 property 的精确名（§2 原文点名两个）----
        val propertiesNode = raw[PortFaultLedKeys.PROPERTIES]
        val faultProperties =
            when (propertiesNode) {
                null -> throw CheckConfigException(
                    "缺少 ${PortFaultLedKeys.PROPERTIES}：灭灯判据的数据源（§2：rx-port-fault / tx-port-fault）" +
                        "只能来自配置。本实现【没有】代码内的属性名清单——写死它会让「设备将来多加一个 " +
                        "fault 类 property」时无法纳入检查，而报告里看不出少了什么。",
                )
                else -> propertiesNode.asStringListOrNull(PortFaultLedKeys.PROPERTIES).orEmpty()
            }
        if (faultProperties.isEmpty()) {
            throw CheckConfigException(
                "${PortFaultLedKeys.PROPERTIES} 不得为空：没有任何 property 的判据等于「什么都不查」，" +
                    "却会通过闭集校验并报出全绿（§14.4-4 的静默失效同类）。",
            )
        }
        if (faultProperties.size != faultProperties.distinct().size) {
            throw CheckConfigException("${PortFaultLedKeys.PROPERTIES} 出现重复项：$faultProperties")
        }

        // ---- role_rules（角色判定的唯一来源）----
        val roleRules = ConfigCommon.parseRoleRules(raw[CheckConfigKeys.ROLE_RULES], CheckConfigKeys.ROLE_RULES)
        ConfigCommon.assertRolesProducible(scopeRoles, roleRules)

        return FaultLedConfig(
            scopeRoles = scopeRoles,
            roleRules = roleRules,
            notApplicablePorts =
                ConfigCommon.parseNotApplicablePorts(
                    raw[CheckConfigKeys.NOT_APPLICABLE_PORTS],
                    CheckConfigKeys.NOT_APPLICABLE_PORTS,
                ),
            faultProperties = faultProperties,
            missingDataPolicy = ConfigCommon.parseMissingDataPolicy(raw, defaults),
        )
    }

    private const val KIND: String = PortFaultLedKeys.KIND_ALL_FALSE
}

/** 检查项 10 的判定（纯函数：只读快照与已校验配置）。 */
object PortFaultLedJudge {
    const val CHECK_ID: String = PortFaultLedSpec.CHECK_ID

    /**
     * 候选端口全集。
     *
     * ⚠️ 名字前缀 `PORT-` 是 §2 的 **filter 策略 1**（"哪些组件是光口"），
     *    不是 §15 红线 5 所禁的"按名字前缀猜**角色**"——角色仍由配置的 role_rules 判定。
     *    再并上 role_rules 精确点名的口：否则一个不合 `PORT-` 命名却已被配置判了角色的口
     *    会从结果里整条消失（§15 红线 3 要求跳过/缺失必须被记录）。
     */
    const val PORT_NAME_PREFIX: String = "PORT-"

    fun universe(
        snapshot: DeviceSnapshot,
        config: FaultLedConfig,
    ): List<String> =
        (
            snapshot.components.map { it.name }.filter { it.startsWith(PORT_NAME_PREFIX) } +
                config.roleRules.flatMap { it.exactPorts }
        ).distinct()
            .sorted()

    fun run(
        snapshot: DeviceSnapshot,
        config: FaultLedConfig,
    ): List<CheckResult> = universe(snapshot, config).map { judge(it, snapshot, config) }

    fun judge(
        port: String,
        snapshot: DeviceSnapshot,
        config: FaultLedConfig,
    ): CheckResult {
        // ---- 1. 配置声明"本项对该口不适用" ----
        if (port in config.notApplicablePorts) {
            return CheckResult(
                checkId = CHECK_ID,
                subject = port,
                status = CheckStatus.SKIPPED_ROLE,
                detail =
                    "配置声明本检查项对该口不适用（${CheckConfigKeys.NOT_APPLICABLE_PORTS}）。" +
                        "§2 点名的典型是网管口 PORT-1-71/72-NM（§1.3：无 rx/tx-port-fault property）——" +
                        "它们不属于本项范围，故【不得】因为没有 property 而报 FAIL。",
            )
        }

        // ---- 2. 角色判定不了 / 不在范围 ----
        val role =
            config.roleOf(port)
                ?: return CheckResult(
                    checkId = CHECK_ID,
                    subject = port,
                    status = CheckStatus.SKIPPED_ROLE,
                    detail =
                        "没有任何 ${CheckConfigKeys.ROLE_RULES} 能判定该口的角色。" +
                            "按 §15 红线 5，代码不得按名字前缀猜角色，故本项对它不作判定。" +
                            "⚠️ 网管口（PORT-1-71/72-NM）走的就是这一档：它们没有灭灯 property，" +
                            "§2 明确它们不属本项范围——不要为了「让它们有角色」而给 §15 闭集加 MGMT" +
                            "（那会制造「零命中的合法值」这类静默失效）。请补配置或确认它确实不在范围内",
                )

        if (config.scopeRoles.isNotEmpty() && role !in config.scopeRoles) {
            return CheckResult(
                checkId = CHECK_ID,
                subject = port,
                status = CheckStatus.SKIPPED_ROLE,
                detail =
                    "角色 ${role.wireName} 不在本检查项的 where.port_role=[${config.scopeText}] 内" +
                        "（§2 检查项 10 的范围是 272 个业务口；监控/哨兵/光源口不在其中）",
            )
        }

        // ⚠️ 顺序有意：范围判定（角色是否被本项覆盖）**先于**"组件在不在快照里"。
        //    否则 role_rules 里那些本机并不存在、且不在本项范围内的口（如监控/哨兵/光源口）
        //    会落 DATA_MISSING —— 那是"本项该查但没读到"，而事实是"本项按配置不查它"。
        //    两者混淆会让报告里凭空多出一批缺失项（§15 红线 3 要的是**准确的**跳过原因）。
        val component =
            snapshot.component(port)
                ?: return ConfigCommon.applyMissingPolicy(
                    config.missingDataPolicy,
                    CHECK_ID,
                    port,
                    "配置通过 ${CheckConfigKeys.ROLE_RULES} 点名了该口（角色=${role.wireName}，" +
                        "且该角色在本项 where.port_role=[${config.scopeText}] 内），" +
                        "但本次快照里没有这个组件。按 §13.1「节点不存在 = 未知」落缺失处置，而不是判 FAIL",
                )

        // ---- 3. 逐 property 取值（**只读 components.properties，不读交叉**）----
        val readings = config.faultProperties.map { read(it, component, snapshot, port) }
        val summary = readings.joinToString(", ") { "${it.name}=${rawOf(it)}" }

        val on = readings.filter { it is LedReading.Value && isTrue(it.raw) }
        if (on.isNotEmpty()) {
            return CheckResult(
                checkId = CHECK_ID,
                subject = port,
                status = CheckStatus.FAIL,
                expected = expectedText(config),
                actual = summary,
                detail =
                    "灭灯 property 报 true → 该口灭灯（角色=${role.wireName}）。" +
                        "⚠️ 灭灯 ≠ 交叉 DOWN：本项不读交叉链表，两套独立检测不得互为代理（§2 / §13.3）",
            )
        }

        val unknownToken = readings.filter { it is LedReading.Value && !isTrue(it.raw) && !isFalse(it.raw) }
        if (unknownToken.isNotEmpty()) {
            return CheckResult(
                checkId = CHECK_ID,
                subject = port,
                status = CheckStatus.FAIL,
                expected = expectedText(config),
                actual = summary,
                detail =
                    "取值既不是 true 也不是 false（${unknownToken.map { "${it.name}='${(it as LedReading.Value).raw}'" }}）" +
                        "→ 无法按 §2 判据（全部 == false）判定。" +
                        "⚠️ 【不得】把未知取值猜成 false（§13.1-2 的同类立场：读不到/看不懂 ≠ 无故障）。" +
                        "若设备确实用别的布尔字面量，应先把它写进模型/解析层，再改本项判据",
            )
        }

        val absent = readings.filterIsInstance<LedReading.Absent>()
        if (absent.isNotEmpty()) {
            val absentText =
                absent.joinToString("；") {
                    val recorded = if (it.recorded) "已记入 missingPaths" else "但未记入 missingPaths"
                    "${it.name}（叶 ${it.leafPath}，$recorded）"
                }
            return ConfigCommon.applyMissingPolicy(
                config.missingDataPolicy,
                CHECK_ID,
                port,
                "数据缺失：$absentText。" +
                    "⚠️ 缺失【不得】当作 false（§13.1-2：节点不存在与「值是 false」是两回事——" +
                    "前者是没读到，后者是真实的「灭灯测量值」）。当前处置=missing_data_policy=" +
                    "${config.missingDataPolicy.wire}",
            )
        }

        return CheckResult(
            checkId = CHECK_ID,
            subject = port,
            status = CheckStatus.PASS,
            expected = expectedText(config),
            actual = summary,
            detail =
                "全部灭灯 property == false（角色=${role.wireName}；判据 kind=${PortFaultLedKeys.KIND_ALL_FALSE}，" +
                    "property 名与角色规则来自配置）。" +
                    "⚠️ 灭灯 ≠ 交叉 DOWN：本项不读交叉链表，两处结论不得互相推导（§2 / §13.3）",
        )
    }

    /** 报告里的 `expected` 文本（property 名来自配置，故按配置渲染）。 */
    private fun expectedText(config: FaultLedConfig): String =
        "all(${config.faultProperties.joinToString(", ")}) == false"

    private fun rawOf(reading: LedReading): String =
        when (reading) {
            is LedReading.Value -> reading.raw
            is LedReading.Absent -> "(未返回)"
        }

    private fun read(
        name: String,
        component: Component,
        snapshot: DeviceSnapshot,
        port: String,
    ): LedReading {
        val raw = component.properties[name]
        if (raw != null) return LedReading.Value(name, raw)
        val leaf = LedReading.leafPathOf(name)
        return LedReading.Absent(name, leaf, snapshot.isMissing(port, leaf))
    }

    /**
     * 灭灯判据的布尔解析：**只认 true/false**（大小写与首尾空白不敏感）。
     *
     * ⚠️ 刻意不做"非 true 即 false"的宽松解析：那正是 §13.2 的 properties 注释
     *    点名要避免的事（"避免把未知取值静默变成 false"）。未知取值走上面的
     *    unknownToken 分支 → FAIL，并在 detail 里把原值摆出来。
     */
    private fun isTrue(raw: String): Boolean = raw.trim().equals("true", ignoreCase = true)

    private fun isFalse(raw: String): Boolean = raw.trim().equals("false", ignoreCase = true)
}

/**
 * 检查项 10 插件：哨兵/MON 灭灯。
 *
 * 只实现 [evaluate]；生命周期由 [BaseCheckItemPlugin] 统一保证（§6.3）。
 */
class PortFaultLedCheckItem : BaseCheckItemPlugin() {
    /**
     * 本项实现的 `rule.kind`（宿主据此放行 §14.4-2 的词汇表校验，见 [com.oecm.plugin.CheckItem.ruleKinds]）。
     *
     * 检查项 "10"：§14.1 的 `all_false`（故障灯全灭才正常）。
     *
     * ⚠️ 与 [configKeys] 同形的契约：**声明了就必须真的用**（否则宿主的校验会说谎）、
     *    **用了就必须声明**（否则合法配置在启动期被拒，插件装了却用不了自己的判据）。
     */
    override val ruleKinds: Set<String> = setOf("all_false")

    /**
     * §14 check 节里本检查项会读取的键（`CheckItem.configKeys` 契约）。
     *
     * ⚠️ 由**实际读取**推导，不是凭印象：测试用记录视图跑一遍本检查项，
     *    断言"读到的 ⊆ 声明的"（见 `ConfigKeyDeclarationTest`）。
     *    漏报比多报糟——漏报会让宿主的 §14 校验把**合法键**报成「不认识」，
     *    而一旦未知键被收紧成错误，合法配置会在启动期被拒。
     */
    override val configKeys: Set<String> =
        setOf(
            "properties", // 要检查的 YANG property 名（如 rx_port_fault / tx_port_fault）
            "role_rules", // 端口 → 角色的判定规则（§15 红线 5）
            "not_applicable_ports", // 网管口等不适用此判据的口（落 SKIPPED_ROLE）
            "missing_data_policy", // 叶缺失时的处置策略
        )

    override val spec: CheckItemPluginSpec get() = PortFaultLedSpec.PLUGIN

    override fun evaluate(ctx: CheckContext): List<CheckResult> =
        PortFaultLedJudge.run(ctx.snapshot, PortFaultLedReader.read(ctx.config))
}
