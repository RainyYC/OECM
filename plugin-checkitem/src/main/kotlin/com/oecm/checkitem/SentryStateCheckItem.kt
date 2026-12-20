/*
 * OECM — plugin-checkitem
 * 检查项 9：哨兵检测状态（§2 表第 9 行）
 *
 * ============================================================================
 * 【§2 原文（逐字，不得改写判据）】
 *
 *   | 9 | 哨兵检测状态 | `components` /
 *        `optical-port/config/sentry-config[dir=in|out]/sentry-state` | 全部 == `NORMAL`，
 *        但**必须容忍 `OXC_EXIST` 过渡态**（见 §4.7）；依赖 #8，同样默认 disabled |
 *
 *   ⚠️ `sentry-config` 是 **list，key = `dir`**，`sentry-state` 与 key 叶**同级**；
 *      **每个业务口恒有 in/out 两条**（§3 的 YANG 原文 + §1.3 的角色表）。
 *
 * ============================================================================
 * 【§4.7 原文：为什么 OXC_EXIST 不能判 FAIL】
 *
 *   「建/删交叉后，该口 `sentry-state` 由 `NORMAL` 变为 **`OXC_EXIST`**（持续数分钟，随巡检回落）……
 *     建议：交叉作业完成后**延迟 6~10 分钟**再跑该检查，**或把 `OXC_EXIST` 归入"待巡检收敛"
 *     而非异常**。」
 *
 *   ⇒ 故本项把它落 [CheckStatus.PENDING_CONVERGENCE]（模型里已有、面板已有 info 色调）：
 *     **不是 FAIL（它会自己回落）、也不是 PASS（此刻确实不在 NORMAL）**。
 *   ⚠️ 容忍集合**来自配置**（[SentryStateKeys.TOLERATE]，规格 §14 的 `tolerate_sentry_states`），
 *      代码里只有一个"配置缺省时的兜底默认"= [OXC_EXIST]（就是 §4.7 点名的那个过渡态）。
 *      ⚠️ 它不是判据阈值（§15 红线 4 管阈值），但**仍然在结果里逐条写明本轮的生效集合**，
 *      免得"配置没写"被读成"实现随手放过了什么"。
 *
 * ============================================================================
 * 【TESTING：测试进行中 —— 与 OXC_EXIST 同族的过渡态】
 *
 *   真机 R2 实测 + 产品方确认：`sentry-state` 是**瞬时状态**——写 `START` 触发后设备先给
 *   `TESTING`（~0.4s 可读到），跑完才切 `NORMAL` / `FAILED` / `FAULT`。
 *   ⇒ `TESTING` 落 [CheckStatus.PENDING_CONVERGENCE]，**绝不能判 FAIL**
 *     （"测试进行中"不是"未通过"）；也**不**依赖 `tolerate_sentry_states`：
 *     它不是"某个部署可能要容忍的例外"，而是这条判据自身"还不能下结论"的时刻。
 *
 * ============================================================================
 * 【未登记的 sentry-state 取值：本项**不判好坏**】
 *
 *   模型（§13.2 + 本笔扩表）收录：`NORMAL` / `START` / `TESTING` / `OXC_EXIST` /
 *   `FAILED` / `FAULT` / `UNKNOWN`。解析层对"模型完全不认识的字符串"会**丢掉并记 missingPaths**
 *   （见 `parseSentryConfigs`），对字面 `UNKNOWN` 则构造 UNKNOWN。
 *   两种形态在本项都落 [CheckStatus.DATA_MISSING]：
 *     · 不判 PASS（没读到可判的值 ≠ 正常）；
 *     · 不判 FAIL（§13.1-2：读不到/看不懂不得算故障）；
 *     · **不套用 `missing_data_policy`**：把它判成 pass 会让"未识别的状态"显示为绿，
 *       判成 fail 会让它变成一条假故障 —— 两者都是在"没证据"上下了结论。
 *   ⚠️ 已知限制（不粉饰）：模型只保留枚举，**原文取值没有保留**（`SentryConfig` 只有
 *      `SentryState`），故 detail 里只能写 `UNKNOWN` 与"原值未保留"。要做到"原样显示原名"，
 *      需要在模型/解析层加一个原始字符串字段 —— 那是解析层的改动，不在本项范围。
 *
 * ============================================================================
 * 【默认 disabled：本条**没有**任何一处"会自动跑起来"的入口】
 *
 *   §2 表格把 #8/#9 定为**写路径**、默认 disabled；装配层的 `CheckPlan.PLANNED` 因此把
 *   本项标成 `writePath = true` ⇒ `enabled=false` ⇒ 引擎走
 *   [com.oecm.engine.InspectionReport.NotRunReason.DISABLED_BY_CONFIG]。
 *   本插件**不**自行判断"要不要跑"：启用与否只由计划/配置决定（插件只实现判据）。
 *   ⚠️ 也就是说：即使这个 jar 被装进 plugins/，只要配置里没打开，它一次都不会出现在判定里。
 *
 * ============================================================================
 * 【本项不读什么（避免与邻项互为代理）】
 *
 *   · 不读 `crossLinks`：交叉是**另一个事实**；§4.7 说的是"交叉作业**之后**的过渡态"，
 *     不是"现在有交叉"。用交叉表推断哨兵状态会造出 §13.3 明令禁止的跨集合推导。
 *   · 不读 `properties`（rx/tx-port-fault）：灭灯是检查项 10，两套独立检测。
 *   · 不读 `topologies`：布纤登记与哨兵状态无关。
 *   ⇒ 判据的输入只有 `opticalPorts[port].sentryConfig`（+ 缺失记账）。
 * ============================================================================
 */
package com.oecm.checkitem

import com.oecm.plugin.CheckConfigView
import com.oecm.plugin.CheckContext
import com.oecm.southbound.model.CheckResult
import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.model.DeviceSnapshot
import com.oecm.southbound.model.OpticalPort
import com.oecm.southbound.model.SentryDirection
import com.oecm.southbound.model.SentryState

/** 检查项 9 的插件身份（与本插件 jar 的清单文件逐字一致）。 */
object SentryStateSpec {
    const val PLUGIN_ID: String = "plugin-checkitem-sentry-state"
    const val CHECK_ID: String = "9"
    const val CAPABILITY_NAME: String = "check-item.sentry-state"

    val PLUGIN: CheckItemPluginSpec = CheckItemPluginSpec(PLUGIN_ID, CHECK_ID, CAPABILITY_NAME)
}

/** 检查项 9 的配置键。 */
object SentryStateKeys {
    const val WHERE = CheckConfigKeys.WHERE
    const val PORT_ROLE = CheckConfigKeys.PORT_ROLE

    /** §14.1 的 kind：`equals`（判 == 单值；本项的单值是枚举 `NORMAL`）。 */
    const val KIND_EQUALS: String = "equals"

    /**
     * 容忍的过渡态（§14 的 `tolerate_sentry_states`，**宿主已知键**，故不写进 `configKeys`）。
     *
     * ⚠️ 缺省 = [DEFAULT_TOLERATED]。缺省值不是"实现随手放的"：它就是 §4.7 点名的
     *    `OXC_EXIST`（交叉作业后数分钟随巡检回落）。显式写 `[]` = 不容忍任何过渡态
     *    （交叉作业后立刻报未通过）——那是运维的**显式**选择，与"没写这个键"不同。
     */
    const val TOLERATE = "tolerate_sentry_states"

    /** §2-9 的期望状态（原文：全部 == NORMAL）。 */
    val EXPECTED: SentryState = SentryState.NORMAL

    /** `tolerate_sentry_states` 缺省值：§4.7 的过渡态。 */
    val DEFAULT_TOLERATED: Set<SentryState> = setOf(SentryState.OXC_EXIST)

    /**
     * **无条件**视为过渡态的状态（不吃 `tolerate_sentry_states` 配置）。
     *
     * 目前只有 [SentryState.TESTING]：产品方确认它是"测试进行中"的瞬时状态，
     * 必然自行落到 NORMAL/FAILED/FAULT。把它写成"可配置的容忍项"会给人一个错觉：
     * 好像关掉容忍就能把"正在测试"判成故障 —— 那个结论无论怎么配都是错的。
     */
    val ALWAYS_TRANSIENT: Set<SentryState> = setOf(SentryState.TESTING)

    /** 明确**不允许**放进容忍集合的状态（它们是结论，不是过渡态）。 */
    val NEVER_TOLERABLE: Set<SentryState> = setOf(SentryState.UNKNOWN, SentryState.FAILED, SentryState.FAULT)

    /**
     * `sentry-config` 整块的叶路径（与解析层的 `LeafPaths.SENTRY_CONFIG` **逐字一致**）。
     *
     * ⚠️ 插件只依赖 plugin-api + southbound-model，**依赖不到** southbound 的 parse 实现
     *    （也不应依赖：那是实现模块）。故这里按同一约定写常量，并由用例用同一字面量
     *    构造缺失来钉住（同检查项 10 的 `leafPathOf` 做法）。
     */
    const val LEAF_SENTRY_CONFIG: String = "optical-port/config/sentry-config"

    /** `sentry-state` 叶的路径（与解析层的 `LeafPaths.SENTRY_STATE` 逐字一致）。 */
    const val LEAF_SENTRY_STATE: String = "optical-port/config/sentry-config/sentry-state"
}

/** 检查项 9 的配置（已校验）。 */
data class SentryStateConfig(
    /** 本项覆盖的角色（`where.port_role`）。空集 = 不限定。 */
    val scopeRoles: Set<PortRole>,
    /** 端口 → 角色的判定规则（**配置给出**，§15 红线 5）。 */
    val roleRules: List<RoleRule>,
    /** 明确声明"本项对该口不适用"的口。 */
    val notApplicablePorts: Set<String>,
    /** 容忍的过渡态（缺省 [SentryStateKeys.DEFAULT_TOLERATED]；显式空集 = 不容忍）。 */
    val tolerate: Set<SentryState>,
) {
    /** 覆盖角色的展示文本（进 detail，便于运维对照配置）。 */
    val scopeText: String get() = scopeRoles.map { it.wireName }.sorted().joinToString(",")

    /** 容忍集合的展示文本（空集要能看得出来是"显式不容忍"，不是"没读到配置"）。 */
    val tolerateText: String get() =
        if (tolerate.isEmpty()) "（空：不容忍任何过渡态）" else tolerate.map { it.name }.sorted().joinToString(", ")

    /** 判定端口角色；null = 配置没有任何规则能判定它（判定器落 SKIPPED_ROLE，不猜）。 */
    fun roleOf(port: String): PortRole? = ConfigCommon.roleOf(port, roleRules)
}

/** 检查项 9 的配置读取与校验（§14.4「启动即校验，失败即拒绝启动」）。 */
object SentryStateReader {
    fun read(view: CheckConfigView): SentryStateConfig = read(view.raw())

    fun read(raw: Map<String, Any?>): SentryStateConfig {
        val where = raw[SentryStateKeys.WHERE].asMapOrNull()
        ConfigCommon.rejectUnsupportedWhereKeys(
            where,
            supported = setOf(SentryStateKeys.PORT_ROLE),
            itemScopeText = "检查项 9 是端口粒度（§14.2 subject=port），只支持 where.port_role。",
        )
        val scopeRoles =
            where
                ?.get(SentryStateKeys.PORT_ROLE)
                ?.let { ConfigCommon.parseRoleList(it, "${SentryStateKeys.WHERE}.${SentryStateKeys.PORT_ROLE}") }
                ?.toSet()
                ?: emptySet()

        // ---- rule：本项只实现 equals，且单值只能是 NORMAL（§2-9 的判据原文）----
        val ruleNode =
            raw[CheckConfigKeys.RULE].asMapOrNull()
                ?: throw CheckConfigException(
                    "缺少 ${CheckConfigKeys.RULE}：判据必须由配置给出（§15 红线 4）。" +
                        "检查项 9 的形态是 {kind: ${SentryStateKeys.KIND_EQUALS}, " +
                        "value: ${SentryStateKeys.EXPECTED.name}}。",
                )
        val kindRaw = ruleNode[CheckConfigKeys.KIND].asStringOrNull()?.trim().orEmpty()
        if (kindRaw != SentryStateKeys.KIND_EQUALS) {
            throw CheckConfigException(
                "${CheckConfigKeys.RULE}.${CheckConfigKeys.KIND}='$kindRaw' 不是检查项 9 的判据形态" +
                    "（本项只实现 ${SentryStateKeys.KIND_EQUALS}：sentry-state 全部 == " +
                    "${SentryStateKeys.EXPECTED.name}）。" +
                    "§14.1 词汇表全集=${Section14_1Kinds.ALL}——出现 all_false / blacklist_absent 等，" +
                    "通常是把别的检查项的配置抄错了行。",
            )
        }
        val valueRaw = ruleNode[CheckConfigKeys.VALUE].asStringOrNull()?.trim().orEmpty()
        if (valueRaw.isEmpty()) {
            throw CheckConfigException(
                "${CheckConfigKeys.RULE}.${CheckConfigKeys.VALUE} 缺省（kind=$kindRaw 需要它）。" +
                    "§2-9 的判据是「全部 == ${SentryStateKeys.EXPECTED.name}」——" +
                    "判据值只能来自配置（§15 红线 4），本实现【没有】把它写成代码里的隐含默认。",
            )
        }
        val expected =
            SentryState.fromYang(valueRaw) ?: throw CheckConfigException(
                "${CheckConfigKeys.RULE}.${CheckConfigKeys.VALUE}=$valueRaw 不是模型 SentryState 收录的取值 " +
                    "${SentryState.entries.map { it.name }}（§13.2）。若设备上确实存在这个状态，" +
                    "需先把它补进模型（模型是唯一权威），再写进配置。",
            )
        if (expected != SentryStateKeys.EXPECTED) {
            throw CheckConfigException(
                "${CheckConfigKeys.RULE}.${CheckConfigKeys.VALUE}=$expected 不是检查项 9 的判据。" +
                    "§2-9 的判据是「全部 == ${SentryStateKeys.EXPECTED.name}」；" +
                    "要容忍过渡态（如 §4.7 的 ${SentryState.OXC_EXIST.name}）请用 " +
                    "${SentryStateKeys.TOLERATE} —— 它表达的是「此刻不结论」，" +
                    "而不是「换一个期望值」。把期望值改成别的取值会得到一份「全反」的报告。",
            )
        }

        // ---- tolerate_sentry_states（宿主已知键；缺省 = §4.7 的过渡态）----
        val tolerate = parseTolerate(raw[SentryStateKeys.TOLERATE])

        // ---- role_rules（角色判定的唯一来源）----
        val roleRules = ConfigCommon.parseRoleRules(raw[CheckConfigKeys.ROLE_RULES], CheckConfigKeys.ROLE_RULES)
        ConfigCommon.assertRolesProducible(scopeRoles, roleRules)

        return SentryStateConfig(
            scopeRoles = scopeRoles,
            roleRules = roleRules,
            notApplicablePorts =
                ConfigCommon.parseNotApplicablePorts(
                    raw[CheckConfigKeys.NOT_APPLICABLE_PORTS],
                    CheckConfigKeys.NOT_APPLICABLE_PORTS,
                ),
            tolerate = tolerate,
        )
    }

    /**
     * 解析 `tolerate_sentry_states`。
     *
     * ⚠️ 三处拒绝，各自对应一种**静默失效**：
     *   ① 拼错的取值（如 `OXC_EXISIT`）⇒ 容忍集看起来有内容、实际永不命中 ⇒ 交叉作业后
     *      全量误报 FAIL，而配置里"明明写了容忍"；
     *   ② `UNKNOWN` ⇒ 容忍一个"模型不认识的值"等于替设备猜一个状态（本项对此一律 DATA_MISSING）；
     *   ③ 重复项 ⇒ 配置里两处写法不同却意图同一个状态，迟早分叉。
     */
    private fun parseTolerate(node: Any?): Set<SentryState> {
        if (node == null) return SentryStateKeys.DEFAULT_TOLERATED
        val list =
            node.asListOrNull()
                ?: throw CheckConfigException(
                    "${SentryStateKeys.TOLERATE} 必须是状态列表（如 [${SentryState.OXC_EXIST.name}]）",
                )
        val parsed =
            list.mapIndexed { i, v ->
                val raw = v.asStringOrNull()?.trim().orEmpty()
                if (raw.isEmpty()) {
                    throw CheckConfigException(
                        "${SentryStateKeys.TOLERATE}[$i] 是空字符串（模型词汇表 ${SentryState.entries.map { it.name }}）",
                    )
                }
                val state =
                    SentryState.fromYang(raw) ?: throw CheckConfigException(
                        "${SentryStateKeys.TOLERATE}[$i]=$raw 不是模型 SentryState 收录的取值 " +
                            "${SentryState.entries.map { it.name }}（§13.2）。" +
                            "⚠️ 拼错会让容忍「静默失效」：交叉作业后该口全是 ${SentryState.OXC_EXIST.name}，" +
                            "本项会逐条报 FAIL，而配置里看起来「写了容忍」。",
                    )
                if (state == SentryState.UNKNOWN) {
                    throw CheckConfigException(
                        "${SentryStateKeys.TOLERATE}[$i]=$raw：${SentryState.UNKNOWN.name} 不能进容忍集。" +
                            "它表示「设备返回的取值不在模型词汇表内」——容忍它等于替设备猜一个状态。" +
                            "本项对这种取值一律落 DATA_MISSING（不判通过、也不判未通过）。",
                    )
                }
                if (state == SentryState.FAILED || state == SentryState.FAULT) {
                    throw CheckConfigException(
                        "${SentryStateKeys.TOLERATE}[$i]=$raw：$state 是「结论性的失败态」，不是过渡态。" +
                            "把它放进容忍集合等于把「哨兵检测未通过」判成收敛——那正是本仓最贵的一类错" +
                            "（报告看着绿，而设备明明测失败了）。要放宽请从设备侧查清失败原因。",
                    )
                }
                state
            }
        if (parsed.size != parsed.distinct().size) {
            throw CheckConfigException("${SentryStateKeys.TOLERATE} 出现重复项：${parsed.map { it.name }}")
        }
        return parsed.toSet()
    }
}

/**
 * 一个口在某个方向上的哨兵读数。
 *
 * ⚠️ 三个形态必须分得开：读到了值（[Value]）、这条条目本次没返回（[Absent]）、
 *    值在模型词汇表之外（[Value] 里 state = [SentryState.UNKNOWN]）。
 *    把后两者当成 NORMAL 或当成 FAIL 都是在"没证据"上下结论。
 */
internal sealed interface SentryReading {
    val dir: SentryDirection

    data class Value(
        override val dir: SentryDirection,
        val state: SentryState,
    ) : SentryReading

    /**
     * @param wholeConfigMissing 整块 `sentry-config` 缺席（不是某一条缺席）——
     *        两者的处置提示不同：前者多半是"这个口没有哨兵配置"，
     *        后者多半是"该条目的 sentry-state 没返回/取值不被模型收录"。
     * @param recorded 解析器是否把它记进了 missingPaths（未记 = 上游语义不一致，值得在 detail 里点出）
     */
    data class Absent(
        override val dir: SentryDirection,
        val wholeConfigMissing: Boolean,
        val recorded: Boolean,
    ) : SentryReading
}

/** 检查项 9 的判定（纯函数：只读快照与已校验配置）。 */
object SentryStateJudge {
    const val CHECK_ID: String = SentryStateSpec.CHECK_ID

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
        config: SentryStateConfig,
    ): List<String> =
        (
            snapshot.components.map { it.name }.filter { it.startsWith(PORT_NAME_PREFIX) } +
                config.roleRules.flatMap { it.exactPorts }
        ).distinct()
            .sorted()

    /**
     * 本轮"触发后轮询"的值的来源标记（与 `CheckResult.source` 的闭集一致）。
     *
     * ⚠️ 这两个词是**给机器看的**：面板/聚合据此判断"这条结论是不是本轮测的"，
     *    不必解析 detail 里的中文。巡检含写操作 ⇒ 同一口的两份值必须能区分。
     */
    const val SOURCE_POST_TRIGGER: String = "post_trigger"
    const val SOURCE_SNAPSHOT: String = "snapshot"

    fun run(
        snapshot: DeviceSnapshot,
        config: SentryStateConfig,
        /** 本轮触发后轮询到的逐口终态（口 → wire 名）；空 = 本轮没触发成功。 */
        observedStates: Map<String, String> = emptyMap(),
        /** 观察摘要（"本轮触发后轮询 N 个口（4 次，1644ms）"）；null = 没有观察值。 */
        observationSummary: String? = null,
        /** 本轮进度（"已落定 N/M（不可测 K）"）；null = 没有可说的进度。 */
        settleNote: String? = null,
    ): List<CheckResult> =
        universe(snapshot, config).map {
            judge(it, snapshot, config, observedStates[it], observationSummary, settleNote)
        }

    fun judge(
        port: String,
        snapshot: DeviceSnapshot,
        config: SentryStateConfig,
        /** 该口本轮触发后轮询到的终态（wire 名）；null = 只能读快照。 */
        observedWire: String? = null,
        observationSummary: String? = null,
        settleNote: String? = null,
    ): CheckResult {
        // ---- 1. 配置声明"本项对该口不适用" ----
        if (port in config.notApplicablePorts) {
            return CheckResult(
                checkId = CHECK_ID,
                subject = port,
                status = CheckStatus.SKIPPED_ROLE,
                detail = "配置声明本检查项对该口不适用（${CheckConfigKeys.NOT_APPLICABLE_PORTS}），故不作判定。",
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
                            "若它确实不属本项范围（如网管口），请补配置说明或确认角色表。",
                )
        if (config.scopeRoles.isNotEmpty() && role !in config.scopeRoles) {
            return CheckResult(
                checkId = CHECK_ID,
                subject = port,
                status = CheckStatus.SKIPPED_ROLE,
                detail =
                    "角色 ${role.wireName} 不在本检查项的 where.port_role=[${config.scopeText}] 内" +
                        "（§2-9 的范围是有哨兵配置的口）。",
            )
        }

        // ⚠️ 顺序有意：范围判定先于"组件/数据在不在"——否则范围外的口会落 DATA_MISSING，
        //    把"本项按配置不查它"说成"本项该查却没读到"（§15 红线 3 要的是准确的跳过原因）。
        val component =
            snapshot.component(port)
                ?: return dataMissing(
                    port,
                    expected = expectedText(config),
                    actual = null,
                    detail =
                        "配置通过 ${CheckConfigKeys.ROLE_RULES} 判定该口角色=${role.wireName}" +
                            "（且在 where.port_role=[${config.scopeText}] 内），但本次快照里没有这个组件" +
                            "（§13.1：节点不存在 = 未知，不是故障）。",
                )

        val opticalPort =
            snapshot.opticalPort(port) ?: return dataMissing(
                port,
                expected = expectedText(config),
                actual = null,
                detail = "该组件在本次快照里没有 optical-port 容器（${SentryStateKeys.LEAF_SENTRY_CONFIG} 也就无从读取）。",
            )

        val readings = SentryDirection.entries.map { read(it, port, opticalPort, snapshot) }
        val snapshotSummary = readings.joinToString(", ") { "${it.dir.name}=${textOf(it)}" }

        // ★ 本轮触发后轮询到的终态：**优先**于快照值，并标出来源（`source`）。
        //   ⚠️ 两者不是同一件事：快照值是"取数那一刻设备上的值"（可能上一轮留下的），
        //      观察值是"我们刚刚写下去、等它跑完读到的终态"。同一个口两份值必须能区分。
        val observedState: SentryState? =
            observedWire?.let { wire ->
                SentryState.entries.firstOrNull { it.name == wire } ?: SentryState.UNKNOWN
            }
        val source = if (observedState != null) SOURCE_POST_TRIGGER else SOURCE_SNAPSHOT
        val summary =
            if (observedState != null) {
                "本轮触发后轮询=${observedState.name}（快照原值 $snapshotSummary）"
            } else {
                snapshotSummary
            }
        val sourceNote =
            if (observationSummary != null) {
                // ★ 追加"已落定 N/M（不可测 K）"：只凭"本轮触发后轮询"读不出**测完没测完**，
                //   而这个数字直接决定"这条结论是终态还是仍在检测"。
                "来源：$observationSummary（本口的终态取自触发后轮询）" + (settleNote?.let { "；$it" } ?: "")
            } else {
                "来源：本次快照原值（本轮未触发哨兵 ⇒ 这可能是设备遗留值，不是本轮检测结果）"
            }

        // ---- 3. 没读到 / 读不懂：一律 DATA_MISSING（不判通过、不判未通过、不套 missing_data_policy）----
        readings
            .filterIsInstance<SentryReading.Absent>()
            .takeIf { it.isNotEmpty() && observedState == null }
            ?.let { absent ->
                val detail =
                    absent.joinToString("；") {
                        val what =
                            if (it.wholeConfigMissing) {
                                "整块 ${SentryStateKeys.LEAF_SENTRY_CONFIG} 缺席"
                            } else {
                                "该方向的条目没有可用的 sentry-state（本次未返回，或取值不被模型收录）"
                            }
                        val recorded = if (it.recorded) "已记入 missingPaths" else "但未记入 missingPaths（解析层与本项的缺失语义不一致）"
                        "${it.dir.name}：$what（$recorded）"
                    }
                return dataMissing(
                    port,
                    expected = expectedText(config),
                    actual = summary,
                    detail =
                        "数据缺失：$detail。" +
                            "⚠️ 缺失不得当作 ${SentryStateKeys.EXPECTED.name}（§13.1-2：读不到 ≠ 正常；" +
                            "也不得当作故障）。；$sourceNote",
                    source = source,
                )
            }
        // ---- 3.5 TESTING：测试进行中（无条件过渡态；先于 UNKNOWN 判，见下的说明）----
        //  ⚠️ 顺序：TESTING 在 UNKNOWN 之前。若一条口 in=TESTING、out=取值不可识别，
        //     最贴近事实的说法是"正在测试"（设备明确处于该过程），而不是"读不到"。
        //     两者都不是结论，都不会着绿/着红；这里选择的依据是"哪个事实更确定"。
        // 有效取值：有观察值就用它（口粒度；两个方向视为同一终态），否则用快照读数
        val values: List<SentryState> =
            if (observedState != null) {
                listOf(observedState)
            } else {
                readings.map { (it as SentryReading.Value).state }
            }
        val testing = values.firstOrNull { it in SentryStateKeys.ALWAYS_TRANSIENT }
        if (testing != null) {
            return CheckResult(
                checkId = CHECK_ID,
                subject = port,
                status = CheckStatus.PENDING_CONVERGENCE,
                expected = expectedText(config),
                actual = summary,
                detail =
                    "哨兵测试进行中：sentry-state = ${testing.name}。" +
                        "该状态是触发后的瞬时态（真机实测 ~0.4s 可读到，跑完落 ${SentryState.NORMAL.name} / " +
                        "${SentryState.FAILED.name} / ${SentryState.FAULT.name}）——" +
                        "此刻既不是正常，也不是未通过；等它落定后再看一次即可下结论。；$sourceNote",
                source = source,
            )
        }

        // ---- 4. 取值不在模型词汇表内（UNKNOWN）：不猜好坏 ----
        values.firstOrNull { it == SentryState.UNKNOWN }?.let { unknown ->
            return dataMissing(
                port,
                expected = expectedText(config),
                actual = summary,
                detail =
                    "取值不在模型词汇表内：sentry-state = ${SentryState.UNKNOWN.name}。" +
                        "这表示设备返回的值不在模型的 ${SentryState.entries.map { it.name }} 里" +
                        "（模型不收录的字符串由解析层丢弃并记缺失；原值未保留）。" +
                        "本项不猜好坏：既不判通过，也不判未通过。；$sourceNote",
                source = source,
            )
        }

        val tolerated = values.filter { it in config.tolerate }

        // ---- 4. 容忍态：待收敛（不是 FAIL，也不是 PASS）----
        if (tolerated.isNotEmpty()) {
            return CheckResult(
                checkId = CHECK_ID,
                subject = port,
                status = CheckStatus.PENDING_CONVERGENCE,
                expected = expectedText(config),
                actual = summary,
                detail =
                    "处于容忍的过渡态：${tolerated.map { it.name }.distinct().sorted()}（容忍集合=[" +
                        "${config.tolerateText}]）。交叉作业后哨兵状态会短暂变为 " +
                        "${SentryState.OXC_EXIST.name}，数分钟内随巡检回落（§4.7）——" +
                        "此刻既不是正常，也不是故障；收敛后再看一次即可下结论。；$sourceNote",
                source = source,
            )
        }

        // ---- 5. 全部 == NORMAL ⇒ PASS；否则 FAIL ----
        val allNormal = values.all { it == SentryStateKeys.EXPECTED }
        return CheckResult(
            checkId = CHECK_ID,
            subject = port,
            status = if (allNormal) CheckStatus.PASS else CheckStatus.FAIL,
            expected = expectedText(config),
            actual = summary,
            detail =
                if (allNormal) {
                    "sentry-state 都是 ${SentryStateKeys.EXPECTED.name}（判据 kind=${SentryStateKeys.KIND_EQUALS}，" +
                        "值来自配置；容忍集合=[${config.tolerateText}]；角色=${role.wireName}）。$sourceNote"
                } else {
                    "sentry-state 必须都是 ${SentryStateKeys.EXPECTED.name}，实际=$summary。" +
                        "这些取值不在容忍集合 [${config.tolerateText}] 内，故判未通过（不是过渡态）。" +
                        "⚠️ 判据不读交叉链表：哨兵状态与交叉活性是两个事实（§13.3）。$sourceNote"
                },
            source = source,
        )
    }

    /** 报告里的 `expected` 文本（判据值来自配置，故按配置渲染）。 */
    private fun expectedText(config: SentryStateConfig): String =
        "in/out 的 sentry-state 全部 == ${SentryStateKeys.EXPECTED.name}； tolerate_sentry_states=[" +
            "${config.tolerateText}]"

    /** 读一个方向的哨兵状态，并把"没读到"的两种形态分开记录。 */
    private fun read(
        dir: SentryDirection,
        port: String,
        opticalPort: OpticalPort,
        snapshot: DeviceSnapshot,
    ): SentryReading {
        opticalPort.sentry(dir)?.let { return SentryReading.Value(dir, it.sentryState) }
        val wholeConfigMissing = snapshot.isMissing(port, SentryStateKeys.LEAF_SENTRY_CONFIG)
        val leafMissing = snapshot.isMissing(port, SentryStateKeys.LEAF_SENTRY_STATE)
        return SentryReading.Absent(
            dir = dir,
            wholeConfigMissing = wholeConfigMissing,
            recorded = wholeConfigMissing || leafMissing,
        )
    }

    private fun textOf(reading: SentryReading): String =
        when (reading) {
            is SentryReading.Value -> reading.state.name
            is SentryReading.Absent -> "(未返回)"
        }

    /**
     * 缺失/无法识别的**唯一**出口。
     *
     * ⚠️ 刻意**不**走 `ConfigCommon.applyMissingPolicy`：本项对"没读到/读不懂"一律
     *    DATA_MISSING，不提供 pass/fail 的降级开关——把状态类判据的缺失判成 PASS
     *    就是"没评估却着绿"，判成 FAIL 则是一条假故障。这与 #10（灭灯）不同：
     *    灭灯是布尔事实，把缺失判成 false 只是"没查"，而状态是判据的**全部输入**。
     */
    private fun dataMissing(
        port: String,
        expected: String,
        actual: String?,
        detail: String,
        source: String? = null,
    ): CheckResult =
        CheckResult(
            checkId = CHECK_ID,
            subject = port,
            status = CheckStatus.DATA_MISSING,
            expected = expected,
            // ⚠️ 读到什么就写什么（可能只有一条方向、也可能一条都没有）：缺失项同样要让运维看到
            //    "本项到底拿到了哪些值"，否则 detail 里那句"实际=…"会没地方放。
            actual = actual,
            detail = detail,
            source = source,
        )
}

/**
 * 检查项 9 插件：哨兵检测状态。
 *
 * 只实现 [evaluate]；生命周期由 [BaseCheckItemPlugin] 统一保证（§6.3）。
 */
class SentryStateCheckItem : BaseCheckItemPlugin() {
    /**
     * 本项实现的 `rule.kind`（宿主据此放行 §14.4-2 的词汇表校验）。
     *
     * 检查项 "9"：§14.1 的 `equals`（判 == 单值；本项的单值是枚举 `NORMAL`）。
     * ⚠️ 与 [configKeys] 同形的契约：**声明了就必须真的用**、**用了就必须声明**。
     */
    override val ruleKinds: Set<String> = setOf(SentryStateKeys.KIND_EQUALS)

    /**
     * §14 check 节里本检查项会读取的键（`CheckItem.configKeys` 契约）。
     *
     * ⚠️ 只声明**宿主不解释**的键（`rule` / `where` / `tolerate_sentry_states` 是宿主已知键，
     *    由宿主自己校验）。由**实际读取**推导：测试用记录视图跑一遍本检查项并断言
     *    "读到的 ⊆ 声明的"（见 `ConfigKeyDeclarationTest`）。
     */
    override val configKeys: Set<String> =
        setOf(
            "role_rules", // 端口 → 角色的判定规则（§15 红线 5）
            "not_applicable_ports", // 配置声明"本项对该口不适用"的口（落 SKIPPED_ROLE）
        )

    override val spec: CheckItemPluginSpec get() = SentryStateSpec.PLUGIN

    override fun evaluate(ctx: CheckContext): List<CheckResult> {
        val observed = ctx.sentry
        // ⚠️ 只有**真的下发过**才谈"触发后轮询"：#8 之后 observation 在"没下发/失败"时也非空，
        //    若照传 summary，本项会在没下发的那一轮说"来源：触发后轮询"——那是假话。
        return SentryStateJudge.run(
            snapshot = ctx.snapshot,
            config = SentryStateReader.read(ctx.config),
            observedStates = observed?.statesByPort ?: emptyMap(),
            observationSummary = observed?.takeIf { it.ran }?.summary(),
            settleNote = observed?.takeIf { it.ran }?.settleNote(),
        )
    }
}
