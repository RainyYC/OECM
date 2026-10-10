/*
 * NMLite — plugin-checkitem
 * 端口光功率的**共用**判定器（检查项 3 用 input-power，检查项 4 用 output-power）
 *
 * ============================================================================
 * 【为什么把带 input 字样的判定器抽成"按叶参数化"的共用体】
 *
 * §2 的检查项 3（输入光功率）与检查项 4（输出光功率）判定逻辑逐字同构，只有**叶**不同：
 *   候选集、角色分流、交叉感知三分类、缺失语义、比较方式（== / != 阈值）全一样。
 * 若为 #4 再写一份，两份里最危险的恰恰是最不该重复的部分：
 *   - 交叉三分类的**翻译**（空闲 → 套判据 / 活跃 → 跳过 / DOWN → 单独立项 / 未知 → 缺失）。
 *     任何一处走样都会得到"ONE_WAY 业务全量误报"或"真实故障被静默吞掉"（§13.3）。
 * 故只留**一份**判定体（本文件），检查项 3 的公开 API 保留为薄门面（InputPowerJudge）。
 *
 * ⚠️ 分类本身**不在这里**：方向感知、多结果取最严重等规则在 southbound-model 的
 *    [CrossClassifier]（§13.3 的唯一实现）。本文件只把它的裁决翻译成 CheckResult。
 * ============================================================================
 */
package com.nmlite.checkitem

import com.nmlite.southbound.model.CheckResult
import com.nmlite.southbound.model.CheckStatus
import com.nmlite.southbound.model.CrossClassifier
import com.nmlite.southbound.model.CrossLink
import com.nmlite.southbound.model.CrossVerdict
import com.nmlite.southbound.model.DeviceSnapshot
import com.nmlite.southbound.model.OpticalPort
import com.nmlite.southbound.model.OpticalPower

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
                detail = "配置声明本检查项对该口不适用（${CheckConfigKeys.NOT_APPLICABLE_PORTS}）：" +
                    "该口按设备设计不存在 ${leaf.displayName} 叶（§2 检查项 $checkId），故不套用该判据",
            )
        }

        // ---- 2. 角色判定不了 ----
        val role = config.roleOf(port)
            ?: return CheckResult(
                checkId = checkId,
                subject = port,
                status = CheckStatus.SKIPPED_ROLE,
                detail = "没有任何 ${CheckConfigKeys.ROLE_RULES} 能判定该口的角色。" +
                    "按 §15 红线 5，代码不得按名字前缀猜角色，故本项对它不作判定；" +
                    "请补配置（这通常意味着该口从未被任何规则覆盖）",
            )

        // ---- 3. 角色不在本检查项的覆盖范围 ----
        if (role !in config.scopeRoles && config.scopeRoles.isNotEmpty()) {
            return CheckResult(
                checkId = checkId,
                subject = port,
                status = CheckStatus.SKIPPED_ROLE,
                detail = "角色 ${role.wireName} 不在本检查项的 where.port_role=[${config.scopeText}] 内" +
                    "（如 ST1-4 无 ${leaf.displayName} 判据、网管口不参与光功率判据，§1.3 / §14.3）。" +
                    "⚠️ 跳过是**结论**，必须如实进报告（§15 红线 3）——尤其检查项 4 的 272 业务口范围" +
                    "与检查项 6 的 ST1-4 范围是互补且互斥的",
            )
        }

        // ---- 4. 交叉感知（方向 + cross-mode 感知，§2 / §13.3）----
        val rule = config.ruleFor(role)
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
                    detail = "交叉活跃（应激活方向均 LINK_UP）→ 跳过无光判据（§2 交叉感知）。" +
                        "⚠️ 本项的跳过原因必须记录：跳过与通过是不同结论（§15 红线 3）",
                )

                is CrossVerdict.CrossDown -> return CheckResult(
                    checkId = checkId,
                    subject = port,
                    status = CheckStatus.FAIL,
                    expected = "应激活方向 LINK_UP",
                    actual = "LINK_DOWN: ${verdict.reasons.joinToString(", ")}",
                    detail = "交叉方向 DOWN → 单独立项上报（**不**套用无光判据，§2 / §13.3-4）。" +
                        "判据只读 cross 的 state 叶：该口自身 link-state 与光功率不参与判定" +
                        "（两者相互独立，§4.5 实测）",
                )

                is CrossVerdict.Unknown -> return CheckResult(
                    checkId = checkId,
                    subject = port,
                    status = CheckStatus.DATA_MISSING,
                    detail = "交叉 state 叶本次未返回：${verdict.reasons.joinToString(", ")}。" +
                        "absent ≠ LINK_DOWN（§4.5 / §13.3），故不得判 PASS，也不得判 FAIL",
                )
            }
        }

        // ---- 5. 取功率叶 ----
        val opticalPort = snapshot.opticalPort(port)
        val power = leaf.of(opticalPort)
        if (power == null) {
            val reason = when {
                opticalPort == null ->
                    "快照中不存在该口的 optical-port 容器"

                snapshot.isMissing(port, leaf.leafPath) ->
                    "叶 ${leaf.leafPath} 本次未返回（已记入 missingPaths）"

                else ->
                    "叶 ${leaf.leafPath} 的值为 null，但**未**记入 missingPaths" +
                        "（解析器与模型的缺失语义不一致，属需要上游修的观察）"
            }
            return missingResult(port, config, checkId, reason)
        }

        // ---- 6. 比较 ----
        // ⚠️ 用精确比较（`==` / `!=`）而不是带容差：§2 的判据原文就是 `== -60.0`（检查项 3/4）
        //    与 `!= -60.0`（检查项 6）（0.1dBm → dBm 的归一化已在解析层用 BigDecimal 完成，§1.4-6）。
        //    自作聪明加一个 epsilon 会把 -60.04 这类实测值判成"无光"，
        //    而它并不是设备报的无光哨兵值。
        val actual = power.instant
        val pass = rule.accepts(actual)
        return CheckResult(
            checkId = checkId,
            subject = port,
            status = if (pass) CheckStatus.PASS else CheckStatus.FAIL,
            expected = rule.expectedText(),
            actual = dbmText(actual),
            detail = buildString {
                append("角色 ${role.wireName}；叶=${leaf.displayName}；判据 kind=${rule.kind.wire}")
                if (config.crossAware && rule.kind == RuleKind.EQUALS_WHEN_IDLE) append("；交叉态=空闲")
                append("（阈值来自配置，§15 红线 4）")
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
        val detail = "数据缺失：$reason。" +
            "⚠️ 缺失【不得】用哨兵值代替（§13.1-2）：节点不存在与「值为 -60.0」是两回事——" +
            "前者是没读到，后者是真实的「无光」测量值。当前处置=" +
            "missing_data_policy=${config.missingDataPolicy.wire}"
        return ConfigCommon.applyMissingPolicy(config.missingDataPolicy, checkId, port, detail)
    }
}
