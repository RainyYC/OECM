/*
 * NMLite — plugin-checkitem
 * 检查项 3 的判定核心：交叉感知三分类 + 端口角色分流（§2 / §13.3 / §15）
 *
 * ============================================================================
 * 【本文件只做判定，不做取数、不发请求】
 *
 * 输入全部来自参数：核心注入的 [DeviceSnapshot] + 已校验的 [CheckConfig]。
 * 这使判定成为**纯函数**，因而可以用 §13.2 的模型对象直接构造用例
 * （不需要设备、不需要传输层、不需要会话）——这正是本任务能离线验收的原因。
 *
 * §15 红线 1（不得自行发起 NETCONF 请求）在这里是"无法违反"而不是"不要违反"：
 * 本文件没有任何对象能发 RPC，`CheckContext` 的类型里也没有这个能力。
 * ============================================================================
 * 【三分类为什么必须复用 CrossClassifier，而不是在本文件再写一遍】
 *
 * §13.3 的分类规则有五个"不可违反"（方向感知、收端同样负责、只看 cross state 叶、
 * 灭灯不得作为 DOWN 代理、Down 优先于 Unknown）。任何一条在第二处实现里走样，
 * 表现都是"ONE_WAY 业务全量误报"或"真实故障被静默吞掉"——两种都不会报错。
 * 故本插件只做一件事：**把分类结果翻译成检查结果**。
 * ============================================================================
 */
package com.nmlite.checkitem

import com.nmlite.southbound.model.CheckResult
import com.nmlite.southbound.model.CheckStatus
import com.nmlite.southbound.model.CrossClassifier
import com.nmlite.southbound.model.CrossVerdict
import com.nmlite.southbound.model.CrossLink
import com.nmlite.southbound.model.DeviceSnapshot

/**
 * 检查项 3 的判定器。
 *
 * 判定顺序（每一档都在结果里留下可读的 detail，跳过与通过是不同结论，§15 红线 3）：
 *  1. 配置声明"本项不适用"的口 → [CheckStatus.SKIPPED_ROLE]
 *  2. 角色判定不了（配置没有规则命中） → [CheckStatus.SKIPPED_ROLE]
 *  3. 角色不在 `where.port_role` 内 → [CheckStatus.SKIPPED_ROLE]（ST1-4 走这一档）
 *  4. 交叉感知（仅对"无光判据" = `equals_when_idle` 生效）：
 *     - 空闲 → 套用无光判据
 *     - 活跃交叉 → [CheckStatus.SKIPPED_IDLE_CROSS]
 *     - 交叉 DOWN → [CheckStatus.FAIL]（**单独立项上报**，不套用无光判据）
 *     - 交叉态读不到 → [CheckStatus.DATA_MISSING]（absent ≠ DOWN，§13.3）
 *  5. 取 input-power：叶缺失 → 按 `missing_data_policy` 处置（缺省 DATA_MISSING）
 *  6. 比较：`== value_dbm` / `!= value_dbm`
 */
object InputPowerJudge {

    /** 本检查项读取的 metric（§14.3 `metric` 字段的取值）。 */
    const val METRIC: String = "optical_port.state.input_power.instant"

    /** input-power 的叶路径（**必须**与解析器写入 `missingPaths` 的路径一致，§15）。 */
    const val LEAF_PATH: String = "optical-port/state/input-power"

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
     * 判定单个端口。
     *
     * @param index [crossIndex] 的结果（由调用方建一次，避免逐口重复扫）
     */
    fun judge(
        port: String,
        config: CheckConfig,
        snapshot: DeviceSnapshot,
        index: Map<String, List<CrossLink>>,
        checkId: String = CheckItemSpec.CHECK_ID,
    ): CheckResult {

        // ---- 1. 配置声明"本项不适用"的口 ----
        // §2 检查项 3 点名：1-11 板的 PORT-1-11-MONT/MONR 不存在 input 叶。
        // 这是**设备事实**，由配置给出（代码不猜）；落 SKIPPED_ROLE 而非 DATA_MISSING：
        // 前者是"本项按设计不适用"，后者是"应该有的数据没读到"，处置完全不同。
        if (port in config.notApplicablePorts) {
            return CheckResult(
                checkId = checkId,
                subject = port,
                status = CheckStatus.SKIPPED_ROLE,
                detail = "配置声明本检查项对该口不适用（${CheckConfigKeys.NOT_APPLICABLE_PORTS}）：" +
                    "该口按设备设计不存在 input-power 叶（§2 检查项 3），故不套用无光判据",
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
                    "（如 ST1-4 无 input 叶、网管口不参与光功率判据，§1.3 / §14.3）",
            )
        }

        // ---- 4. 交叉感知（方向 + cross-mode 感知，§2 / §13.3）----
        val rule = config.ruleFor(role)
        if (config.crossAware && rule.kind == RuleKind.EQUALS_WHEN_IDLE) {
            // ⚠️ 交叉感知只作用于"无光判据"（equals_when_idle）。
            //    `not_equals`（SR/MON 分流）要回答的是"这些纯接收口有没有光"，
            //    与它们在不在交叉里无关；把交叉态套上去会让一条活跃交叉
            //    把"SR 口没光"这个真故障也一并跳过。
            when (val verdict = CrossClassifier.classifyWithIndex(port, index)) {
                CrossVerdict.Idle -> Unit // 空闲口 → 继续走无光判据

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

        // ---- 5. 取 input-power ----
        val opticalPort = snapshot.opticalPort(port)
        val power = opticalPort?.inputPower
        if (power == null) {
            val reason = when {
                opticalPort == null ->
                    "快照中不存在该口的 optical-port 容器"

                snapshot.isMissing(port, LEAF_PATH) ->
                    "叶 $LEAF_PATH 本次未返回（已记入 missingPaths）"

                else ->
                    "叶 $LEAF_PATH 的值为 null，但**未**记入 missingPaths" +
                        "（解析器与模型的缺失语义不一致，属需要上游修的观察）"
            }
            return missingResult(port, config, checkId, reason)
        }

        // ---- 6. 比较 ----
        // ⚠️ 用精确相等（`==`）而不是带容差比较：§2 的判据原文就是 `== -60.0`
        //    （0.1dBm → dBm 的归一化已在解析层用 BigDecimal 完成，见 §1.4-6）。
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
                append("角色 ${role.wireName}；判据 kind=${rule.kind.wire}")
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
        val status = when (config.missingDataPolicy) {
            MissingDataPolicy.REPORT -> CheckStatus.DATA_MISSING
            MissingDataPolicy.PASS -> CheckStatus.PASS
            MissingDataPolicy.FAIL -> CheckStatus.FAIL
        }
        return CheckResult(checkId = checkId, subject = port, status = status, detail = detail)
    }
}
