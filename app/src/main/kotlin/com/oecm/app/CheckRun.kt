/*
 * OECM — app
 * `check run <设备id>`：档案 → 准入 → 取快照 → 跑检查项 → 巡检报告
 *
 * ============================================================================
 * 【这是 P3 的收口：第一次把四块接起来】
 *   档案（host）→ 信任锚/凭据（§9.2 / §9.7）→ 传输层（southbound）→
 *   快照（engine 的 NetconfSnapshotLoader，**三次 RPC**）→ 检查项（插件）→ 报告。
 *
 * ⚠️⚠️ 【不得逐口 RPC】（§2 / §4.8 硬约束）
 *    284 口逐口过滤外推 P95 **640 秒**，且会压满设备 RPC 队列。
 *    故取数**只**走引擎的 [NetconfSnapshotLoader]（固定三次全量 get），
 *    本文件里没有任何循环发 RPC 的地方。这条约束由用例断言"只发生 3 次 rpc"钉住。
 *
 * ============================================================================
 * 【退出码：三种"不成功"必须互相分得开】
 *   §9 的处置链路要求运维能一眼区分"该改配置 / 该查设备 / 该看业务结论"：
 *
 *     EXIT_DEVICE_REFUSED(5)          —— 档案/白名单/信任锚/凭据 不满足 ⇒ **拒连**
 *     EXIT_CHECKS_HAVE_FAIL(6)        —— 跑完了，报告里有 FAIL 结论（业务问题）
 *     EXIT_SNAPSHOT_UNAVAILABLE(7)    —— 取不到快照，**无法产出结论**（不是"全绿"）
 *
 *   ⚠️ 6 与 7 的区别是本文件最重要的一处判断：
 *      `6` = "查了，有问题"；`7` = "没查成"。
 *      把 7 混成 0（或 6）会让"交叉数据取不到"这种**必须立刻处置**的情况
 *      表现为"巡检通过"或"有业务问题"——两者的动作都与事实不符。
 * ============================================================================
 * 【接线结论（跨模块）】
 *   engine 的 `NetconfSnapshotLoader` 要的是 `(DeviceRef) -> NetconfTransport`，
 *   而 app 在**建连点**就已经拿到了一个 [NetconfTransport]（`NetconfSshTransport`），
 *   它同时也被 session 模块的 `TransportNetconfSession` 包着用。
 *   故这里**不需要** engine 新增"只依赖 suspend (Rpc) -> Reply"的构造入口：
 *   直接在装配层建 transport 交给 loader 即可（本文件 [buildTransport]）。
 *   一次性命令用一条会话跑完三次取数后关闭，符合 §9.6"每设备单会话复用"。
 */
package com.oecm.app

import com.oecm.engine.InspectionReport
import com.oecm.host.device.DeviceProfile
import com.oecm.host.security.DeviceCredential
import com.oecm.mockdevice.MockDeviceHandle
import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.transport.NetconfTransport
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import com.oecm.southbound.transport.netconf.NetconfConnectConfig
import com.oecm.southbound.transport.netconf.NetconfSshTransport
import java.nio.file.Path
import java.time.Clock

/**
 * 判为**卡死**（心跳超时）时抛出的中止信号。
 *
 * ⚠️ 用它而不是让巡检继续跑：卡死之后若照常取数，会把"还没落定的口"当成正常值
 *    一路写进报告——那是把"不知道"包装成"没问题"。
 */
internal class InspectionStalledException(
    message: String,
) : RuntimeException(message)

/** 卡死消息（**具体**到能定位：卡在哪、落定了多少、最后一条 RPC、距上次心跳多久）。 */
internal fun stallMessage(r: InspectionSentry.Result.Started): String =
    buildString {
        append("卡在哨兵检测落定：已落定 ${r.progress.settled}/${r.progress.total}")
        if (r.progress.notTestable > 0) append("（另有 ${r.progress.notTestable} 个口本轮不可测，已排除在分母外）")
        append("，最后一条 RPC 是 ${r.lastRpcLabel.ifEmpty { "（无）" }}")
        append("，距上次心跳 ${r.sinceHeartbeatMs / 1000}s")
        // ⚠️ 字面量里不许出现 `**`（面板不渲染 markdown）：强调只放在注释里。
        append("。本轮已放弃等待；设备侧的哨兵检测可能仍在进行，上述进度不是终态")
    }

/**
 * 一次巡检的结果。
 *
 * ⚠️ 刻意把"**产出了报告**（哪怕里面有 FAIL）"与"**没能产出报告**"分成两个分支：
 *    前者是业务结论，后者是运维要处理的事故。两条调用路径对它们的处置**相反**：
 *      · `check run`：报告有 FAIL ⇒ 退出码 6（终态）；没产出 ⇒ 5/7（终态）。
 *      · `serve --check`：报告有 FAIL ⇒ **继续常驻**（有 FAIL 不影响服务该不该跑）；
 *        没产出 ⇒ 与 `check run` **同样的退出码**退出（服务起不来就别假装起来了）。
 *    若把两者混成一个"成功/失败"，`serve` 必然会把业务结论当成启动失败。
 */
internal sealed interface InspectionOutcome {
    /** 产出了报告（`report` 里**可能有 FAIL** —— 那是业务结论，不是失败）。 */
    data class Reported(
        val report: InspectionReport,
        val profile: DeviceProfile,
        val checksPath: Path,
        val runs: List<com.oecm.engine.CheckRun>,
    ) : InspectionOutcome

    /** 没能产出报告（档案/准入/配置/快照）。[exitCode] **沿用** `check run` 的既有约定。 */
    data class Unavailable(
        val exitCode: Int,
    ) : InspectionOutcome

    /**
     * 判为**卡死**（心跳超时）而放弃等待。
     *
     * ⚠️ 与 [Unavailable] 分开：卡死时**设备侧可能还在检测**，报告里也没有任何结论——
     *    合成"取不到快照"会让人去查网络，而真正发生的是"我们不等了"。
     */
    data class Stalled(
        val message: String,
    ) : InspectionOutcome
}

/** `check run` 的实现。 */
internal object CheckRunCommand {
    /** 设备被拒接入（档案/白名单/信任锚/凭据）。 */
    const val EXIT_DEVICE_REFUSED: Int = 5

    /** 巡检完成，但报告里有 FAIL 结论。 */
    const val EXIT_CHECKS_HAVE_FAIL: Int = 6

    /** 取不到快照 ⇒ **无法产出结论**（与"全绿"和"有业务问题"都不同）。 */
    const val EXIT_SNAPSHOT_UNAVAILABLE: Int = 7

    /** 判为**卡死**而放弃等待（设备侧可能仍在检测；报告里没有任何结论）。 */
    const val EXIT_STALLED: Int = 8

    /**
     * @param useMockDevice 演示/开发路径：进程内起一个 mock 设备并把档案的地址指过去。
     *        ⚠️ 生产禁止：它同时意味着"对端身份不校验"（mock 每次启动都生成新主机密钥）。
     *        故输出里必须**大声标注**这是 mock（见 [renderMockBanner]）。
     */
    fun run(
        config: AppConfig,
        runtime: AppRuntime,
        deviceId: String,
        useMockDevice: Boolean,
        env: Map<String, String>,
        out: (String) -> Unit,
        err: (String) -> Unit,
        clock: Clock = Clock.systemUTC(),
        transportFactory: (DeviceProfile, DeviceCredential, HostKeyPolicy) -> NetconfTransport =
            { profile, credential, policy -> buildTransport(profile, credential, policy) },
    ): Int =
        when (
            val outcome = inspect(config, runtime, deviceId, useMockDevice, env, out, err, clock, transportFactory)
        ) {
            is InspectionOutcome.Unavailable -> outcome.exitCode
            is InspectionOutcome.Stalled -> CheckRunCommand.EXIT_STALLED
            is InspectionOutcome.Reported -> {
                // ⚠️ 顺序与拆分前**逐字一致**：先提示 HTTP 面可读，再打报告，最后打判据来源。
                //    `check run` 的输出是被测试与运维脚本依赖的（改顺序会让"报告在哪一行"变），
                //    故抽取时不敢顺手调整。
                val web = runtime.webApi
                if (web != null) {
                    out("")
                    out(
                        "最近一次报告可经只读 HTTP 面取用：" +
                            "http://127.0.0.1:${web.port}${WebApiRoutes.PATH_INSPECTION_REPORT}" +
                            "（Bearer 令牌见 ${config.web.authFile}）",
                    )
                }
                out("")
                out(CheckReportRenderer.render(outcome.report, CheckPlan.PLANNED, outcome.profile, outcome.checksPath))
                // ⚠️ 判据来源必须紧跟报告：报告只在 FAIL 行里带 expected，**全部通过**的项
                //    （例如 #4/#6 在这份样本上）看不出自己用的是哪条判据——而 #4 与 #6
                //    读同一个叶、判据方向相反，方向抄反会让两份报告同时全反且不报错。
                out("")
                CriteriaView.render(outcome.report, outcome.runs).forEach { out(it) }
                if (outcome.report.hasFailure()) EXIT_CHECKS_HAVE_FAIL else AppMain.EXIT_OK
            }
        }

    /**
     * 跑一次巡检并**返回结果**（不打印报告、不决定退出码）—— 供 `check run` 与 `serve --check` 共用。
     *
     * ⚠️ 抽出来的理由不是"复用代码"，而是**复用同一条安全路径**：
     *    档案解析 → 准入判定（§9.7 三维 + 信任锚 + 凭据）→ 在册检查项 → §14 校验 → 计划 →
     *    传输 → 引擎。若 `serve --check` 自己再拼一遍，两条路径会在某次改动后分叉，
     *    而分叉的症状是"某个入口绕过了准入判定"—— 那是最不该各写一份的东西。
     *
     * ⚠️ 它仍会打印**过程**信息（计划/插件状态/警告/取数失败原因）：那是命令的行为，
     *    与"报告怎么渲染"不同（后者由调用方决定，因为两条路径对 FAIL 的处置不同）。
     *
     * ⚠️ 本函数**只是转发**：真正的闸口在 [InspectionRunner.inspect]（唯一一份实现）。
     *    保留该签名是因为既有调用点与既有用例都走它——重构的验收标准是"对外行为一字不变"。
     */
    fun inspect(
        config: AppConfig,
        runtime: AppRuntime,
        deviceId: String,
        useMockDevice: Boolean,
        env: Map<String, String>,
        out: (String) -> Unit,
        err: (String) -> Unit,
        clock: Clock = Clock.systemUTC(),
        transportFactory: (DeviceProfile, DeviceCredential, HostKeyPolicy) -> NetconfTransport =
            { profile, credential, policy -> buildTransport(profile, credential, policy) },
    ): InspectionOutcome =
        InspectionRunner.inspect(
            config = config,
            runtime = runtime,
            deviceId = deviceId,
            useMockDevice = useMockDevice,
            env = env,
            out = out,
            err = err,
            clock = clock,
            transportFactory = transportFactory,
            // ★ CLI 与 HTTP 走**同一份在册判据**（设备表）。
            //
            // ⚠️ 事实校正（本笔实测后写下）：CLI **并没有**被那个 P0 打坏 ——
            //    `AppMain.run` 每次**重新加载配置**，而 `AppConfig.devices` 就是"读设备表"得来，
            //    故 CLI 那一刻的快照与表内容一致，旧写法照样能跑。
            //    真正坏的是**长驻进程**：HTTP 面在装配时读到的是启动快照，
            //    之后用 `POST /api/devices` 加进来的设备**不在快照里** ⇒ 触发被拦。
            //    这里仍显式传 catalog，是为了**只有一份判据**（正是本 bug 的教训：
            //    两处各读各的来源，一处改了另一处没改，就在某个时序下崩坏）。
            catalog = runtime.deviceCatalog,
        )

    /** 建真实传输。凭据的 CharArray 用完即擦（§9.2；String 本身的不可擦除性见 Adapters 的说明）。 */
    internal fun buildTransport(
        profile: DeviceProfile,
        credential: DeviceCredential,
        policy: HostKeyPolicy,
    ): NetconfTransport {
        val chars = credential.password.revealForSessionUse()
        val plain =
            try {
                String(chars)
            } finally {
                chars.fill('\u0000')
            }
        return NetconfSshTransport(
            NetconfConnectConfig(
                host = profile.host,
                port = profile.port,
                username = credential.username,
                password = plain,
                hostKeyPolicy = policy,
            ),
        )
    }

    internal fun snapshotFixHint(step: com.oecm.engine.SnapshotStep): String =
        when (step) {
            com.oecm.engine.SnapshotStep.CROSS_LINKS ->
                "交叉数据是全部判据的前置：它取不到时不得降级成'无交叉'（会让所有交叉口按空闲口判、ONE_WAY 业务全量误报）。" +
                    "先查该设备的 <links/> 取值是否可用，再重跑。"

            com.oecm.engine.SnapshotStep.COMPONENTS -> "先查设备的 <components/> 取值（网络/权限/模型）。"
            com.oecm.engine.SnapshotStep.ALARMS -> "先查设备的 <alarms/> 取值。"

            com.oecm.engine.SnapshotStep.TOPOLOGIES ->
                "先查设备的 <topologies/> 取值（该 huawei 私有模块是否可用、filter 是否被支持），再重跑。" +
                    "⚠️ 拓扑是'已布纤、未开通'的唯一证据源：它取不到时不得按'无拓扑登记'继续判，" +
                    "否则检查项 3 会把 126 个已布纤的口全量误报为异常。"
        }

    /** 演示横幅：必须让人一眼看出"这不是真机"。 */
    internal fun renderMockBanner(mock: MockDeviceHandle): String =
        "⚠️ 演示模式：进程内 mock 设备 ${mock.host}:${mock.port}（不是真机）。" +
            "对端身份未校验（mock 每次启动都生成新主机密钥）——仅限开发/验收。"
}

/** 报告是否含 FAIL 结论（决定退出码 6）。 */
internal fun InspectionReport.hasFailure(): Boolean =
    reports.any { r -> r.results.any { it.status == CheckStatus.FAIL } }

/**
 * 巡检报告的渲染。
 *
 * ⚠️ 输出的重点不是"漂亮"，而是**把没跑的那些讲清楚**：
 *    运维拿到一份只有 4 项的报告，必须能立刻知道另外 8 项是
 *    "没实现"（待补插件）、"配置关了"（自己的选择）、"跑了但炸了"（缺陷）
 *    还是"检查项认为本设备不适用"（有信息量的结论）——四者的处置完全不同。
 */
internal object CheckReportRenderer {
    /**
     * 观测值逐条打印的上限。
     *
     * ⚠️ 与 FAIL 的 50 条不同：观测口径下**每一条都是交付物**（#11 在册 284 口就是 284 条），
     *    但报告终究要能被人读完 —— 故给一个更小的上限并明确写出"还有多少条未打印"。
     */
    private const val OBSERVATION_ROWS: Int = 20

    fun render(
        report: InspectionReport,
        specs: List<CheckPlan.Spec>,
        profile: DeviceProfile,
        checksPath: Path,
    ): String =
        buildString {
            val nameOf = specs.associate { it.id to it.name }
            appendLine("=== 巡检报告 ===")
            appendLine("设备      : ${profile.id}（${profile.host}:${profile.port}）")
            // t80：厂商/型号已从设备档案里删掉（我们并不关心品牌型号）⇒ 这行也不再有内容可印。
            appendLine("快照时刻  : ${report.startedAt}")
            appendLine("判据配置  : $checksPath")
            appendLine("计划项数  : ${specs.size}（§2 计划内的项；#12 已按产品裁决移出）")
            appendLine("已跑      : ${report.reports.size}    未跑：${report.notRun.size}")
            appendLine()

            // ---- 逐项：§2 的顺序，每一项都有交代（不重不漏）----
            val byId = report.reports.associateBy { it.checkId }
            val notRunById = report.notRun.associateBy { it.checkId }
            specs.forEach { spec ->
                val r = byId[spec.id]
                if (r != null) {
                    val counts = r.results.groupingBy { it.status }.eachCount()
                    appendLine("[${spec.id}] ${nameOf[spec.id]} —— 跑过，${r.results.size} 条结论")
                    if (r.results.isEmpty()) {
                        appendLine("      （空结果集 —— 不该出现：空结果会被引擎归入 notRun）")
                    }
                    val summary = counts.entries.joinToString(" ") { "${it.key}=${it.value}" }
                    appendLine("      状态：$summary")
                    // ★ 判据来源（有的话）：巡检含写操作，"本轮触发后轮询"与"快照原值"必须能分开。
                    //    ⚠️ 只印出现的来源与条数（不逐口刷屏：几百口时那会让报告读不下去）；
                    //      逐口的来源在报告数据里（`source` 字段）。
                    val bySource =
                        r.results
                            .mapNotNull { it.source }
                            .groupingBy { it }
                            .eachCount()
                    if (bySource.isNotEmpty()) {
                        appendLine(
                            "      来源：" +
                                bySource.entries
                                    .sortedBy { it.key }
                                    .joinToString(" ") { "${it.key}=${it.value}" },
                        )
                    }
                    // ⚠️ 观测值必须**单独说明**：它在计数行里只是一个词，极易被读成"通过"或"跳过"。
                    //    报告是给人看的，"这一项到底判没判"必须写在脸上。
                    counts[CheckStatus.OBSERVED]?.let { n ->
                        appendLine(
                            "      ⚠️ 其中 $n 条是观测值（OBSERVED）：本项如实记下观测事实，" +
                                "但未据此判故障——不得读成「通过」，也不得读成「跳过」（§13.4）。",
                        )
                    }
                    // FAIL 的逐条打印（这是运维真正要看的），其余只给计数，避免几百行噪音。
                    r.results.filter { it.status == CheckStatus.FAIL }.take(50).forEach { c ->
                        appendLine(
                            "      ✗ FAIL ${c.subject}：期望=${c.expected ?: "-"} 实际=${c.actual ?: "-"}" +
                                (c.detail?.let { "（$it）" } ?: ""),
                        )
                    }
                    val otherSample =
                        r.results.count { it.status == CheckStatus.FAIL }.let { fails ->
                            if (fails > 50) "（另有 ${fails - 50} 条 FAIL 未打印，见报告数据）" else ""
                        }
                    if (otherSample.isNotEmpty()) appendLine("      $otherSample")
                    // 观测值也逐条打印：观测口径下"事实"本身就是交付物（不看细节就等于没报）。
                    // ⚠️ 用中性标记 `· OBSERVED`：**不用** ✓（会被读成通过）也不用 ✗（会被读成故障）。
                    val observations = r.results.filter { it.status == CheckStatus.OBSERVED }
                    observations.take(OBSERVATION_ROWS).forEach { c ->
                        appendLine(
                            "      · OBSERVED ${c.subject}：${c.actual ?: "-"}" +
                                (c.detail?.let { "（$it）" } ?: ""),
                        )
                    }
                    if (observations.size > OBSERVATION_ROWS) {
                        appendLine("      （另有 ${observations.size - OBSERVATION_ROWS} 条观测值未打印，见报告数据）")
                    }
                } else {
                    val nr = notRunById[spec.id]
                    val reason = nr?.reason?.name ?: "（引擎未列出——这是引擎的实现缺陷）"
                    appendLine("[${spec.id}] ${nameOf[spec.id]} —— 未跑：$reason")
                    appendLine("      ${nr?.detail ?: "（无细节）"}")
                    appendLine("      处置：${explain(nr?.reason)}")
                }
            }

            appendLine()
            appendLine("=== 状态口径（跑过的项里出现的状态；这一节与下面的 notRun 是两回事）===")
            CheckStatus.entries.forEach { st ->
                appendLine("  ${st.name}：${explainStatus(st)}")
            }
            appendLine()
            appendLine("=== 未跑项的处置口径 ===")
            InspectionReport.NotRunReason.entries.forEach { r ->
                appendLine("  ${r.name}：${explain(r)}")
            }
            appendLine()
            val fails = report.reports.sumOf { r -> r.results.count { it.status == CheckStatus.FAIL } }
            val failedItems = report.notRun.count { it.reason == InspectionReport.NotRunReason.FAILED }
            appendLine(
                buildString {
                    if (fails > 0) {
                        append("结论：$fails 条 FAIL（退出码 ${CheckRunCommand.EXIT_CHECKS_HAVE_FAIL}）。")
                    } else {
                        append("结论：已跑的项里没有 FAIL。")
                    }
                    // ⚠️ 观测值也不是结论：只写"没有 FAIL"会让人把 284 条 UNUSED 读成"全绿"。
                    val observations =
                        report.reports.sumOf { r ->
                            r.results.count { it.status == CheckStatus.OBSERVED }
                        }
                    if (observations > 0) {
                        append("⚠️ 另有 $observations 条观测值（OBSERVED）：它们只是事实记录，不是结论")
                        append("（既不代表通过，也不代表故障）；本项的判据口径见配置。")
                    }
                    // ⚠️ 绝不能只写"没有 FAIL"就结束：未跑的项（尤其**执行失败**的那些）
                    //    同样没有结论，把它们隐去会让人读成"设备健康"。
                    if (report.notRun.isNotEmpty()) {
                        append("⚠️ 未跑 ${report.notRun.size} 项没有结论")
                        if (failedItems > 0) {
                            append("，其中 $failedItems 项是执行中抛异常（属缺陷，需立刻查）")
                        }
                        append("；这不等于设备健康，请按上面的处置口径逐类处理。")
                    }
                },
            )
        }

    /**
     * 逐条说明"跑过的项里出现的**状态**"是什么意思、该怎么读。
     *
     * ⚠️ 穷尽 `CheckStatus`（不用 `else`）：将来新增状态时，**必须**在这里给出读法——
     *    否则新状态会以"名字"的形态出现在运维眼前而没有解释，而"读错意思"正是状态设计要防的事。
     */
    private fun explainStatus(status: CheckStatus): String =
        when (status) {
            CheckStatus.PASS -> "判据通过。"
            CheckStatus.FAIL -> "判据未通过（退出码 ${CheckRunCommand.EXIT_CHECKS_HAVE_FAIL}）。"

            CheckStatus.OBSERVED ->
                "观测值，不是结论：本项对对象做了观测并如实记下（取值由各检查项自定，" +
                    "如 #11 的 IN_REGISTRY / NOT_IN_REGISTRY），" +
                    "但未据此判故障。不得读成「通过」（不是 PASS），不得读成「故障」（不是 FAIL），" +
                    "也不得读成「跳过」（不是 SKIPPED_*：本项评估了，只是不判）。" +
                    "⚠️ 它在「已跑」的项里——与 notRun 无关。" +
                    // ⚠️ 这段字面量会被渲染进 CLI 报告，而报告有运行期纯文本契约
                    //    （`DisplayTextContractTest` / engine 的 `DisplayText`）——**不许**出现
                    //    markdown 记号。强调一律用「」。（本行上次写成 `**…**`，当场被抓。）
                    "⚠️ 取值「只来自本项自己声明的那个数据源」（用户裁决）：本项不比对别的集合，" +
                    "故不会出现「两个数据源说法不同」这类取值。"

            CheckStatus.SKIPPED_IDLE_CROSS ->
                "没评估（交叉活跃 → 跳过空光判据）。跳过是结论，不是通过（§15 红线 3）。"

            CheckStatus.SKIPPED_ROLE ->
                "没评估（角色不在本项范围，如 ST1-4 不在检查项 3/4 的范围）。跳过是结论，不是通过。"

            CheckStatus.SKIPPED_UNUSED ->
                "没评估（本项的范围不覆盖它：对象未被使用，口径由配置给出，" +
                    "如检查项 11 的「只检查已在用的口」）。跳过是结论，不是通过；" +
                    "⚠️ 也不是「不适用」——该不该被使用是规划问题，本项判不了（R15）。"

            CheckStatus.PENDING_CONVERGENCE ->
                "交叉作业后的收敛过渡期（OXC_EXIST），非异常（§4.7）。"

            CheckStatus.DATA_MISSING ->
                "该读到的叶没读到：不得算通过，也不得算故障（§13.1-2）。"

            CheckStatus.DISABLED -> "该检查项被配置关闭（本状态出现在结果里的情况应当没有）。"
        }

    /** 四类原因分别是什么意思、该谁去处理。 */
    private fun explain(reason: InspectionReport.NotRunReason?): String =
        when (reason) {
            InspectionReport.NotRunReason.DISABLED_BY_CONFIG ->
                "运维自己的选择（配置里 enabled=false，§2 的 #8/#9 写路径默认如此）。要跑就改配置。"

            InspectionReport.NotRunReason.NO_IMPLEMENTATION ->
                "没有插件提供这一项：待补齐实现。在补上之前本项没有任何结论，报告里不能当成通过。"

            InspectionReport.NotRunReason.FAILED ->
                "执行中抛异常（隔离：只影响这一项）。这是缺陷——按 detail 里的异常类型与消息定位。"

            InspectionReport.NotRunReason.DATA_NOT_COLLECTED ->
                "判断这一项所需的数据还没采集（去「分步巡检」把缺的那几步跑一遍）。缺数据不是通过。"

            InspectionReport.NotRunReason.SKIPPED_BY_ITEM ->
                "检查项自己判定'本设备不适用'（如 §2 的 ST1-4 无 input 叶）。这是有信息量的结论，" +
                    "不是失败；若与预期不符，查该检查项的取数范围。"

            null -> "引擎未给出原因：这是引擎的实现缺陷，请上报。"
        }
}
