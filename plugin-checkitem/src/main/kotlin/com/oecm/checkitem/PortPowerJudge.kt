/*
 * OECM — plugin-checkitem
 * 端口光功率的**共用**判定器（检查项 3 用 input-power，检查项 4 用 output-power）
 *
 * ============================================================================
 * 【为什么把带 input 字样的判定器抽成"按叶参数化"的共用体】
 *
 * §2 的检查项 3（输入光功率）与检查项 4（输出光功率）判定逻辑逐字同构，只有**叶**不同：
 *   候选集、角色分流、缺失语义、比较方式（== / != 阈值）全一样。
 * 若为 #4 再写一份，两份里最危险的恰恰是最不该重复的部分（判据翻译、缺失语义）。
 * 故只留**一份**判定体（本文件），检查项 3 的公开 API 保留为薄门面（InputPowerJudge）。
 *
 * ============================================================================
 * ⚠️⚠️ 【两套"期望形态"并存，且**不得混用**（本文件是它们唯一的分界处）】
 *
 * ① **按布纤登记分集合**（[RuleKind.POWER_BY_FIBER_PRESENCE]，检查项 3 的**唯一**基础判据）：
 *      该口在 `snapshot.topologies` 的 `oxc-port` 里 ⇒ 期望**有光**；不在 ⇒ 期望**无光**。
 *      依据是内网真机只读核查：现场 `links`=0 而 `topologies`=126，且**拓扑 126 口与带光
 *      126 口完全重合**（带光−拓扑 只有那 4 个哨兵/监控口）。
 *      ⇒ "带光"（光纤已插且远端有光）与"交叉"（矩阵内导通）是**两个独立事实**；
 *        "已布纤、未开通"是**常态**。
 *
 * ② **交叉感知三分类**（[RuleKind.EQUALS_WHEN_IDLE] + `cross_aware`，检查项 4 仍在用）：
 *      从"不在任何 link 里 ⇒ 空闲 ⇒ 应当无光"推出期望。⚠️ 该推导**已被 ① 的证据证伪**，
 *      故检查项 3 的 profile **拒绝** `cross_aware`，也拒绝 `equals_when_idle` 作为基础判据。
 *      本文件保留它只为检查项 4（其口径是否也要改成集合式，见该检查项的待办）。
 *
 * ⚠️ 分类本身**不在这里**：方向感知、多结果取最严重等规则在 southbound-model 的
 *    [CrossClassifier]（§13.3 的唯一实现）。本文件只把它的裁决翻译成 CheckResult。
 * ============================================================================
 */
package com.oecm.checkitem

import com.oecm.southbound.model.CheckResult
import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.model.CrossClassifier
import com.oecm.southbound.model.CrossLink
import com.oecm.southbound.model.CrossVerdict
import com.oecm.southbound.model.DeviceSnapshot
import com.oecm.southbound.model.OpticalPort
import com.oecm.southbound.model.OpticalPower

/**
 * 光功率叶（检查项 3 / 4 的区别只有这一个维度）。
 *
 * @param metric §14.3 的 `metric` 字段取值（文档与审计用）
 * @param leafPath `missingPaths` 里的叶路径（**必须**与解析器写入的一致，§15）
 * @param displayName 报告用的人可读叶名（`input-power` / `output-power`）
 */
enum class PortPowerLeaf(
    val metric: String,
    val leafPath: String,
    val displayName: String,
    private val field: (OpticalPort) -> OpticalPower?,
) {
    /** 检查项 3：`optical-port/state/input-power`。 */
    INPUT(
        metric = "optical_port.state.input_power.instant",
        leafPath = "optical-port/state/input-power",
        displayName = "input-power",
        field = { it.inputPower },
    ),

    /** 检查项 4 / 6：`optical-port/state/output-power`。 */
    OUTPUT(
        metric = "optical_port.state.output_power.instant",
        leafPath = "optical-port/state/output-power",
        displayName = "output-power",
        field = { it.outputPower },
    ),
    ;

    /** 从光口容器取本叶的功率（容器不存在时为 null）。 */
    fun of(port: OpticalPort?): OpticalPower? = port?.let(field)
}

/** 端口光功率的共用判定（检查项 3 / 4 / 6）。 */
object PortPowerJudge {
    /**
     * 端口组件名的前缀。
     *
     * ⚠️ 这是 §2 的 **filter 策略 1**（"客户端按 name 前缀 `PORT-` 过滤"），
     *    不是 §15 红线 5 所禁的"按名字前缀猜**角色**"。两者必须分清：
     *    这里回答的是"哪些组件是光口"，角色仍由配置判定。
     */
    const val PORT_NAME_PREFIX: String = "PORT-"

    /**
     * 候选端口全集：组件名以 `PORT-` 开头的组件 ∪ 快照里有 optical-port 容器的组件。
     *
     * ⚠️ 取**并集**而不是只取 `opticalPorts.keys`：ST1-4 这类"存在但无光数据"的口
     *    在快照里可能压根没有 optical-port 容器，只看后者会让它们从结果里
     *    **整条消失**——而 §2 明确要求它们落 SKIPPED_ROLE（"跳过"必须被记录）。
     */
    fun portUniverse(snapshot: DeviceSnapshot): List<String> =
        (snapshot.components.map { it.name } + snapshot.opticalPorts.keys)
            .filter { it.startsWith(PORT_NAME_PREFIX) }
            .distinct()
            .sorted()

    /** 建双向交叉索引（一次跑批建一次；逐口全量扫描是 O(口 × link)）。 */
    fun crossIndex(snapshot: DeviceSnapshot): Map<String, List<CrossLink>> =
        CrossClassifier.buildPortIndex(snapshot.crossLinks)

    /**
     * 判定单个端口（六步，每一档都在 detail 里留下可读的原因）。
     *
     * @param leaf 本检查项读取的功率叶（input / output）
     * @param index [crossIndex] 的结果（由调用方建一次，避免逐口重复扫）
     */
    fun judge(
        port: String,
        config: CheckConfig,
        snapshot: DeviceSnapshot,
        index: Map<String, List<CrossLink>>,
        leaf: PortPowerLeaf,
        checkId: String,
    ): CheckResult {
        // ---- 1. 配置声明"本项不适用"的口 ----
        // 这是**设备事实**，由配置给出（代码不猜）；落 SKIPPED_ROLE 而非 DATA_MISSING：
        // 前者是"本项按设计不适用"，后者是"应该有的数据没读到"，处置完全不同。
        if (port in config.notApplicablePorts) {
            return CheckResult(
                checkId = checkId,
                subject = port,
                status = CheckStatus.SKIPPED_ROLE,
                detail =
                    "配置声明本检查项对该口不适用（${CheckConfigKeys.NOT_APPLICABLE_PORTS}）：" +
                        "该口按设备设计不存在 ${leaf.displayName} 叶（§2 检查项 $checkId），故不套用该判据",
            )
        }

        // ---- 2. 角色判定不了 ----
        val role =
            config.roleOf(port)
                ?: return CheckResult(
                    checkId = checkId,
                    subject = port,
                    status = CheckStatus.SKIPPED_ROLE,
                    detail =
                        "没有任何 ${CheckConfigKeys.ROLE_RULES} 能判定该口的角色。" +
                            "按 §15 红线 5，代码不得按名字前缀猜角色，故本项对它不作判定；" +
                            "请补配置（这通常意味着该口从未被任何规则覆盖）",
                )

        // ---- 3. 角色不在本检查项的覆盖范围 ----
        if (role !in config.scopeRoles && config.scopeRoles.isNotEmpty()) {
            return CheckResult(
                checkId = checkId,
                subject = port,
                status = CheckStatus.SKIPPED_ROLE,
                detail =
                    "角色 ${role.wireName} 不在本检查项的 where.port_role=[${config.scopeText}] 内" +
                        "（如 ST1-4 无 ${leaf.displayName} 判据、网管口不参与光功率判据，§1.3 / §14.3）。" +
                        "⚠️ 跳过是结论，必须如实进报告（§15 红线 3）——尤其检查项 4 的 272 业务口范围" +
                        "与检查项 6 的 ST1-4 范围是互补且互斥的",
            )
        }

        // ---- 4. 事实：该口是否已在布纤登记中（topologies）----
        // ⚠️ 读的是"事实"，不是"判断"：模型层只如实记录拓扑里有没有这个口
        //    （见 TopologyEntry 的 KDoc），"该不该有"由本判据回答。
        val rule = config.ruleFor(role)
        val registered = snapshot.topology(port) != null

        // ---- 5. 交叉感知（**只属于** equals_when_idle 那一套，见文件头 ②）----
        if (config.crossAware && rule.kind == RuleKind.EQUALS_WHEN_IDLE) {
            // ⚠️ 交叉感知只作用于"空光判据"（equals_when_idle）。
            //    `not_equals`（检查项 6 的 ST1-4、检查项 3 的 SR/MON 分流）要回答的是
            //    "这些口有没有光"，与它们在不在交叉里无关；把交叉态套上去会让一条活跃交叉
            //    把"该有光却没光"这个真故障也一并跳过。
            when (val verdict = CrossClassifier.classifyWithIndex(port, index)) {
                CrossVerdict.Idle -> Unit // 空闲口 → 继续走判据

                CrossVerdict.ActiveCross -> return CheckResult(
                    checkId = checkId,
                    subject = port,
                    status = CheckStatus.SKIPPED_IDLE_CROSS,
                    detail =
                        "交叉活跃（应激活方向均 LINK_UP）→ 跳过无光判据（§2 交叉感知）。" +
                            "⚠️ 本项的跳过原因必须记录：跳过与通过是不同结论（§15 红线 3）",
                )

                is CrossVerdict.CrossDown -> return CheckResult(
                    checkId = checkId,
                    subject = port,
                    status = CheckStatus.FAIL,
                    expected = "应激活方向 LINK_UP",
                    actual = "LINK_DOWN: ${verdict.reasons.joinToString(", ")}",
                    detail =
                        "交叉方向 DOWN → 单独立项上报（不套用无光判据，§2 / §13.3-4）。" +
                            "判据只读 cross 的 state 叶：该口自身 link-state 与光功率不参与判定" +
                            "（两者相互独立，§4.5 实测）",
                )

                is CrossVerdict.Unknown -> return CheckResult(
                    checkId = checkId,
                    subject = port,
                    status = CheckStatus.DATA_MISSING,
                    detail =
                        "交叉 state 叶本次未返回：${verdict.reasons.joinToString(", ")}。" +
                            "absent ≠ LINK_DOWN（§4.5 / §13.3），故不得判 PASS，也不得判 FAIL",
                )
            }
        }

        // ---- 6. 取功率叶 ----
        val opticalPort = snapshot.opticalPort(port)
        val power = leaf.of(opticalPort)
        if (power == null) {
            val reason =
                when {
                    opticalPort == null ->
                        "快照中不存在该口的 optical-port 容器"

                    snapshot.isMissing(port, leaf.leafPath) ->
                        "叶 ${leaf.leafPath} 本次未返回（已记入 missingPaths）"

                    else ->
                        "叶 ${leaf.leafPath} 的值为 null，但未记入 missingPaths" +
                            "（解析器与模型的缺失语义不一致，属需要上游修的观察）"
                }
            return missingResult(port, config, checkId, reason)
        }

        // ---- 7. 比较 ----
        // ⚠️ 用精确比较（`==` / `!=`）而不是带容差：§2 的判据原文就是 `== -60.0`（检查项 3/4）
        //    与 `!= -60.0`（检查项 6）（0.1dBm → dBm 的归一化已在解析层用 BigDecimal 完成，§1.4-6）。
        //    自作聪明加一个 epsilon 会把 -60.04 这类实测值判成"无光"，
        //    而它并不是设备报的无光哨兵值。
        val actual = power.instant
        val expectsLit = rule.expectsLit(registered)
        val pass = rule.accepts(actual, registered)
        return CheckResult(
            checkId = checkId,
            subject = port,
            status = if (pass) CheckStatus.PASS else CheckStatus.FAIL,
            expected = rule.expectedText(),
            actual = dbmText(actual),
            detail =
                buildString {
                    append("角色 ${role.wireName}；叶=${leaf.displayName}；判据 kind=${rule.kind.wire}")
                    if (config.crossAware && rule.kind == RuleKind.EQUALS_WHEN_IDLE) append("；交叉态=空闲")
                    if (rule.kind == RuleKind.POWER_BY_FIBER_PRESENCE) {
                        append("；布纤登记=${if (registered) "在登记中" else "不在登记中"}")
                        append("（集合来源：第 4 个数据源 topologies 的 oxc-port，共 ${snapshot.topologies.size} 条）")
                    }
                    append("（阈值来自配置，§15 红线 4）")
                    // ⚠️ 判 FAIL 时把"是哪一侧的期望被违反"讲清楚：同一份报告里
                    //    "该有光却没有"（LOS/断纤）与"不该有光却有光"（意外/误插）**处置完全不同**。
                    if (!pass && rule.kind == RuleKind.POWER_BY_FIBER_PRESENCE) {
                        append("。⚠️ 违反的是「")
                        append(if (expectsLit) "期望有光" else "期望无光")
                        append("」这侧：")
                        append(if (expectsLit) "LOS/断纤" else "意外/误插")
                        append("——前者查光路，后者查配置")
                    }
                    // ⚠️⚠️ 【最容易把 126 条误报原样重现的形态】布纤登记为空表时，
                    //    "不在登记中 ⇒ 期望无光" 会对**每一个带光口**判"意外/误插"。
                    //    而"取不到"（不确定态）与"设备真的没有登记"（正常态）在数据上长得一样：
                    //    引擎侧对**取数失败**已拒绝产出快照（不会静默空表），但"RPC 成功、
                    //    响应里没有容器"按设计算"设备没有该数据"（见 engine 的边界说明）。
                    //    本判据无法区分这两者，故**必须在结论里把话说明白**，
                    //    而不是让运维自己从"126 条意外/误插"里猜。
                    if (rule.kind == RuleKind.POWER_BY_FIBER_PRESENCE && snapshot.topologies.isEmpty()) {
                        append(
                            "。⚠️⚠️ 本次布纤登记为空表：若设备本应有登记（现场常态是 126 条），" +
                                "先核实第 4 次取数（topologies）是否取全、响应里是否存在 topologies 容器 —— " +
                                "本判据无法区分「设备真的没有布纤登记」与「取回来的数据里没有容器」，" +
                                "这两种情况下同一份数据会得出完全相反的结论。",
                        )
                    }
                },
        )
    }

    /** 叶缺失的处置：按 `missing_data_policy` 落 PASS / FAIL / DATA_MISSING，且**始终**写明原因。 */
    private fun missingResult(
        port: String,
        config: CheckConfig,
        checkId: String,
        reason: String,
    ): CheckResult {
        val detail =
            "数据缺失：$reason。" +
                "⚠️ 缺失【不得】用哨兵值代替（§13.1-2）：节点不存在与「值为 -60.0」是两回事——" +
                "前者是没读到，后者是真实的「无光」测量值。当前处置=" +
                "missing_data_policy=${config.missingDataPolicy.wire}"
        return ConfigCommon.applyMissingPolicy(config.missingDataPolicy, checkId, port, detail)
    }
}
