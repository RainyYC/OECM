/*
 * OECM — app
 * 巡检触发路径的**唯一闸口**：一次巡检怎么被跑起来
 *
 * ============================================================================
 * 【为什么要有这个文件：CLI 与 HTTP 触发必须走同一份代码】
 *
 *   巡检要过四道闸：设备档案 → 纳管白名单（§9.7）→ 凭据（§9.2）→ 准入判定。
 *   这些闸口的实现**只有一份**，就在本文件的 [inspect] 里：
 *     · CLI `check run <设备>`（[CheckRunCommand.run]）调用它；
 *     · HTTP `POST` 触发（见 `InspectionTrigger`）也调用它。
 *
 *   ⚠️⚠️ 【为什么"不可能绕过"】（由结构决定，不是措辞）：
 *     · 传输层实例只在 [inspect] 内部由 `transportFactory(...)` 建出来；
 *       `AppRuntime` / `ReportHub` 都不持有 transport，HTTP handler 拿不到；
 *     · [com.oecm.southbound.transport.netconf.NetconfSshTransport] 的构造需要
 *       `(DeviceProfile, DeviceCredential, HostKeyPolicy)`，而 `DeviceCredential`
 *       只能从 [com.oecm.host.security.CredentialStore] 取；能取到的**前置**是
 *       [com.oecm.host.device.DeviceRegistry.decide] 返回 Allowed
 *       （= 白名单 §9.7 + 信任锚 + 凭据 三关都过）。
 *     ⇒ HTTP 侧若要"自己连一次"，就得自己复制一遍档案+白名单+凭据解析——
 *       那正是本笔要防的分叉。本笔把"跑一次巡检"做成只有这一条路。
 * ============================================================================
 *
 * OECM — app
 * 巡检流水线：components（读）→ 哨兵（**写**）→ links/topologies/alarms（读）→ 判定
 *
 * ============================================================================
 * 【★ 巡检不是只读采数，它是"动作 + 采数"的混合流程】（t19 起的口径）
 *
 *   ① components：本轮真的取一遍 —— **要写哪些口只能由它回答**；
 *   ② 哨兵（**写**）：触发设备做一次检测，轮询到终态；
 *   ③④⑤ 其余三段取数；⑥ 判定：#9 的输入 = ① 的快照 + ② 轮询到的终态。
 *
 *   由此带来的三件事，必须写在脸上（而不是藏在实现里）：
 *     · **需要写权限**：调用方须有 `device.manage`；没有就跳过（`no_capability`），
 *       而那一轮 #9 的结论只能是"基于设备遗留值"（结果里 `source=snapshot`）；
 *     · **设备侧有副作用**：每轮巡检都会真的触发一次哨兵检测（约 1.5s），
 *       第一轮也一样——它不是可选的预热，而是巡检的一部分；
 *     · **有审计**：写动作落 `device.sentry.start`（`triggeredBy=inspection`），
 *       与人在面板上点按钮走**同一条** action，靠 detail 区分来源。
 *
 *   ⚠️ 曾经的错误设计（t19 删除）：哨兵在第 0 步、口清单取自**上一轮**快照。
 *      后果是"重启后第一轮跳过哨兵（no_snapshot）"——那一轮巡检其实没做哨兵，
 *      而且用旧照片决定这一轮写哪些口，逻辑上荒谬。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.engine.CheckEngine
import com.oecm.engine.CheckEngineImpl
import com.oecm.engine.NetconfSnapshotLoader
import com.oecm.engine.SnapshotStep
import com.oecm.engine.SnapshotUnavailableException
import com.oecm.engine.StagedSnapshotLoader
import com.oecm.host.config.ChecksConfigYaml
import com.oecm.host.device.ConnectDecision
import com.oecm.host.device.DeviceProfile
import com.oecm.host.device.DeviceRegistry
import com.oecm.host.security.DeviceCredential
import com.oecm.mockdevice.MockDeviceConfig
import com.oecm.mockdevice.MockDeviceHandle
import com.oecm.mockdevice.startMockDevice
import com.oecm.plugin.CheckItem
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.transport.NetconfTransport
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import kotlinx.coroutines.runBlocking
import java.time.Clock

/** 巡检闸口：档案 → 白名单 → 凭据 → 准入 → 取快照 → 跑检查项 → 报告。 */
internal object InspectionRunner {
    fun inspect(
        config: AppConfig,
        runtime: AppRuntime,
        deviceId: String,
        useMockDevice: Boolean,
        env: Map<String, String>,
        out: (String) -> Unit,
        err: (String) -> Unit,
        clock: Clock = Clock.systemUTC(),
        /**
         * 传输工厂。默认就是真实 SSH 传输（[buildTransport]）。
         *
         * ⚠️ 存在的理由：§2/§4.8 的"**禁止逐口 RPC**"是硬约束（284 口逐口外推 P95 640 秒），
         *    而"这个命令到底发了几次 RPC"**只有把传输交出来才数得到**。
         *    只断言引擎内部的 loader 会发三次是不够的——命令完全可以在这之外再发。
         */
        transportFactory: (DeviceProfile, DeviceCredential, HostKeyPolicy) -> NetconfTransport =
            { profile, credential, policy -> CheckRunCommand.buildTransport(profile, credential, policy) },
        /** ★ 运行期目录（含动态设备）；null ⇒ 只按配置里的设备。 */
        catalog: DeviceCatalog? = null,
        /**
         * **真进度**的上报点：每一步取数的开始/完成/失败（分母见 [SnapshotStep]）。
         *
         * ⚠️ null = 不上报（CLI 与既有测试都走这条）⇒ 行为一字不变。
         * ⚠️ 进度只包一层在**同一个** `transportFactory(...)` 的结果上（下面那一行），
         *    不是第二条建连路径：闸口、校验、会话都还是那一条。
         */
        onStep: ((SnapshotStep, StepPhase) -> Unit)? = null,
        /**
         * **HTTP 调用方**（null = 运维本地命令行）。
         *
         * ⚠️ 只用于一件事：巡检前置的哨兵是**写操作**，必须看调用方有没有 `device.manage`
         *    （见 [InspectionSentry] 的权限那节）。null 表示"操作者本人"——
         *    那一侧本来就能改设备表与凭据库，不存在令牌能力这层。
         */
        caller: com.oecm.host.web.AuthenticatedCaller? = null,
        /**
         * 前置哨兵**开始**（进度条用）：它没有传输层回调可挂（自己开会话），故由本层显式报。
         *
         * ⚠️ null = 不上报（CLI 与既有测试走这条）⇒ 行为不变。
         */
        onSentryStart: (() -> Unit)? = null,
        /**
         * 前置哨兵**结束**：ran / skipped / failed 都回调一次（跳过也算走过这一步）。
         *
         * ⚠️ 回调的是 [InspectionSentry.Result]（结构化结局），调用方自己决定怎么落
         *    （`InspectionTrigger` 落进进度库；CLI 只打印一行）。
         */
        onSentry: ((InspectionSentry.Result) -> Unit)? = null,
        /**
         * 检测**进行中**的进度回调（估算）：每次轮询一次。
         *
         * ⚠️ 与 [onSentry] 的分工：`onSentry` 只在**结局**时调一次；本回调在过程中反复调，
         *    数据源就是第二根进度条（`GET /api/inspection/progress` 的 `sentry.progress`）。
         */
        onSentryProgress: ((SentryRunProgress) -> Unit)? = null,
    ): InspectionOutcome {
        // ---- ① 档案（★ 与第 ② 步**同一个来源**）----
        //
        // ⚠️⚠️ 这里曾经读的是 `config.devices`，而第 ② 步读的是 `catalog`。
        //    在"配置里还有设备"的年代看不出差别；`t80` 把配置设备删干净之后，
        //    `config.devices` 只剩下**启动那一刻的快照**（恒为空或过期）
        //    ⇒ 这道闸会把**所有**设备都拦下（用户实测：表里 3 台，逐台"档案里没有"）。
        //    ★ 判据：**"这台设备在不在册"只能看活的设备表**（catalog）。
        //    故两处共用**同一个局部量** —— 靠"两处写法一致"是靠不住的（这次就是例证）。
        val known: List<DeviceProfile> =
            (catalog ?: runtime?.deviceCatalog)?.profiles() ?: config.devices
        val registered = known.firstOrNull { it.id == deviceId }
        if (registered == null) {
            err(
                "设备表里没有 '$deviceId'。当前在册设备：${
                    known.map { it.id }.ifEmpty {
                        listOf(
                            "（无：加设备只有一条路 —— POST /api/devices（面板的「加设备」走同一条）。" +
                                "⚠️ 配置键 devices.<id>.… 已删除，写了会启动失败）",
                        )
                    }.joinToString("、")
                }",
            )
            return InspectionOutcome.Unavailable(AppMain.EXIT_CONFIG_ERROR)
        }

        // ---- ② 准入判定（§9.7 三维 + 信任锚 + 凭据）----
        // ★ 用同一个 `known`：**一处来源，两处使用**
        val registry = DeviceRegistry.of(known)
        var decision = registry.decide(deviceId) { env[it] }
        if (decision is ConnectDecision.Refused) {
            err("设备 '$deviceId' 被拒接入（${decision.reason}）：${decision.detail}")
            err("处置：${decision.fixHint}")
            return InspectionOutcome.Unavailable(CheckRunCommand.EXIT_DEVICE_REFUSED)
        }
        var allowed = decision as ConnectDecision.Allowed

        // ---- ③ 在册检查项（**必须先于配置解析**）----
        // ⚠️⚠️ 顺序是这个命令里最容易被搞错的一处，理由不是风格：
        //     §14 配置层要靠**插件自己的声明**（[CheckItem.configKeys]）才能把三类键分开——
        //       · 宿主解释的键（id/name/where/rule/…）：正常校验；
        //       · 插件声明的键（board_expectations / properties / rule.when_unused …）：透传，**不报警**；
        //       · 其余：原样透传 + 警告（这是**发现笔误**的唯一防线）。
        //     若先解析配置、后解析插件，声明就传不进去，配置层只能退回"过渡兜底集"
        //     （只有 role_rules / not_applicable_ports），于是**合法键会被报成笔误**、
        //     而拼错的键照样检测不到。实测：三条假警报 [check.board_expectations] /
        //     [check.properties] / [rule.when_unused] 正是这么来的（host 层早已修好，
        //     端到端却没接线 —— host 的测试全绿，命令的输出全错）。
        //
        // ⚠️ 插件**未启动/未提供**时的行为必须与接线前**完全一致**：那时声明集为空，
        //     配置层退回兜底集，报出的警告与退出码都不变（见 [ChecksConfigYaml.FALLBACK_CHECK_KEYS]）。
        val available: Map<String, CheckItem> =
            runtime.loader.registry
                .snapshot()
                .mapNotNull { it.provider as? CheckItem }
                .associateBy { it.id }
        // ⚠️ 声明有**两份**（配置键 / 判据 kind），但走**同一条通路**、同一批在册检查项：
        //    分开取会分叉，而分叉的症状是"某一份声明没生效，配置被误拒/误放"。
        val declaredKeys = ChecksConfigYaml.declaredKeysOf(available.values)
        // 判据 kind 的声明：宿主 §14.4-2 的放行集 = §14.1 已知集 ∪ 这里声明的集。
        // 没有它，插件带来的新 kind 会在**启动期被拒**（"装插件要先改核心源码"，与热插拔冲突）。
        val declaredKinds = ChecksConfigYaml.declaredKindsOf(available.values)

        // ---- ④ §14 判据配置 ----
        val checksPath = config.checksConfigPath
        if (checksPath == null) {
            err(
                "没有配置判据文件（§14）。请在配置里给出 ${ConfigKeys.CHECKS_CONFIG}=<checks.yaml> " +
                    "（或环境变量 OECM_CHECKS_CONFIG）。" +
                    "⚠️ 判据与阈值只能来自配置（§15 红线 4），不存在'用内置默认值先跑一遍'的路径。",
            )
            return InspectionOutcome.Unavailable(AppMain.EXIT_CONFIG_ERROR)
        }
        val parsed =
            ChecksConfigYaml.parseFile(
                checksPath,
                declaredPluginKeys = declaredKeys,
                declaredPluginKinds = declaredKinds,
            )
        if (!parsed.ok) {
            err("判据配置不合法：$checksPath")
            parsed.errors.forEach { err("  - $it") }
            return InspectionOutcome.Unavailable(AppMain.EXIT_CONFIG_ERROR)
        }
        parsed.warnings.forEach { out("[判据配置] 警告：$it") }
        // ⚠️ 把"靠过渡兜底集认出来的键"显式打出来（不拦路）：它是"某个在册插件**忘了声明**
        //    自己的键"的唯一可见信号。没有这一行，接线退化的形态是**静默**的——
        //    合法键被报成笔误（假警报，本次就是这样被 Lead 抓到的），或者更糟：
        //    一个插件不声明，它的键就被兜底集放行，而兜底集**永远不含新键**，
        //    于是"拼错的键检测不到"这条防线悄悄失效，报告全绿却没查。
        if (parsed.passedThroughByFallback.isNotEmpty()) {
            out(
                "[判据配置] 提示：${parsed.passedThroughByFallback.sorted()} 是靠过渡兜底集识别的" +
                    "（不是插件声明）——说明有在册插件没有声明自己的配置键（或该项没有插件提供）。" +
                    "宿主侧的「读到的 ⊆ 声明的」契约因此不完整：这些键不会参与笔误检测。",
            )
        }
        val document = parsed.document!!

        // ---- ⑤ 建计划（§2 计划内的项；#12 已被产品移出）----
        val plan =
            CheckPlan.build(
                available = available,
                configFor = { document.viewFor(it) },
            )
        if (!plan.ok) {
            err(
                "判据配置缺少将被执行的检查项的配置节：${plan.missingConfigFor.joinToString("、")}。",
            )
            err(
                "处置：在 $checksPath 的 checks: 下为这些 id 补配置节（§14.3）。" +
                    "⚠️ 这里刻意不用「空配置」继续跑：那会让插件读不到阈值却仍可能产出全绿结果——" +
                    "没有任何可信度的报告比没有报告更危险。未实现/已关闭的项不要求配置（它们不会被执行）。",
            )
            return InspectionOutcome.Unavailable(AppMain.EXIT_CONFIG_ERROR)
        }
        out("检查计划：${plan.runs.size} 项（§2 计划内的项；#12 已按产品裁决移出），插件提供 ${available.keys.sorted()}")
        // ⚠️ 把插件状态一并打出来：报告里"没有插件提供"时，运维的第一问是"插件装上了吗、
        //    为什么没起来"。没有这一行就只能去翻日志——而这正是最容易被忽略的一步。
        val started = runtime.loader.statuses().filter { it.state == com.oecm.plugin.PluginState.STARTED }
        val notStarted = runtime.loader.statuses().filter { it.state != com.oecm.plugin.PluginState.STARTED }
        out(
            "插件状态：已启动=${started.map { it.id }}；未启动=${notStarted.map {
                "${it.id}(${it.state}${it.reason?.let { r ->
                    ": " + r
                } ?: ""})"
            }}",
        )

        // ---- ⑥ 演示路径：起进程内 mock 设备 ----
        var mock: MockDeviceHandle? = null
        if (useMockDevice) {
            mock =
                startMockDevice(
                    MockDeviceConfig(
                        port = 0,
                        responses = DemoCommand.sampleScript(SampleSet.fromClasspath()),
                    ),
                )
            out(CheckRunCommand.renderMockBanner(mock))
            // 把档案指到 mock：地址换成回环 + 实端口；信任锚换成显式逃生口
            // （mock 每次启动都生成新主机密钥，没有可预期的指纹）。
            allowed =
                allowed.copy(
                    profile = allowed.profile.copy(host = mock.host, port = mock.port),
                    hostKey = HostKeyPolicy.InsecureAcceptAnyHostKey,
                )
        }

        // ---- ⑦ 取数 + 巡检里的**写动作**（t19 重排）----
        //
        // 顺序即语义（详见 `InspectionPhase`）：
        //   ① components（读，全量）——**本轮**真的取一遍：要写哪些口由它回答
        //   ② 哨兵（**写**）——触发 → 轮询到终态
        //   ③ links ④ topologies ⑤ alarms（读）
        //   ⑥ 判定：#9 的输入 = ① 的 components + ② 轮询到的终态（按口合并，逐条标来源）
        //
        // ⚠️ 为什么不能再"先用上一轮快照定口清单"：那是拿旧照片决定今天动哪根光纤。
        //    ⇒ 重启后的第一轮也会真的触发一次哨兵（多等 ~1.5s，这钱是应当付的：
        //      哨兵本来就是巡检的一部分，不是可选的预热）。
        val deviceRef = DeviceRef(allowed.profile.id)
        val transport =
            transportFactory(allowed.profile, allowed.credential, allowed.hostKey)
                .let { raw ->
                    if (onStep == null) {
                        raw
                    } else {
                        // ★ 取数四步各是一条 RPC、**没有中间进度** ⇒ 用单条 RPC 的墙钟当心跳，
                        //   阈值 90s（比单条 RPC 超时 60s 宽：先让超时给出具体原因，这条只兜底）。
                        ProgressReportingTransport(raw, onStep, config.stallTimeoutRpcMs)
                    }
                }
        var sentryResult: InspectionSentry.Result? = null
        // 落库用"最终那份快照"：与报告基于同一份数据
        val finalSnapshot =
            java.util.concurrent.atomic
                .AtomicReference<com.oecm.southbound.model.DeviceSnapshot?>(null)
        try {
            // ★ 整轮巡检也把取到的原文写进"设备当前数据"：结论只有一份来源（见 CurrentDataWriter）
            val capturedXml = java.util.concurrent.ConcurrentHashMap<String, String>()
            val loader =
                NetconfSnapshotLoader(
                    transportFor = { transport },
                    onStepReply = { step, xml -> capturedXml[step.wire] = xml },
                    clock = clock,
                )
            // ⚠️ 快照仍留一份在内存：**手动触发**那条路由（`POST /api/devices/sentry/start`
            //    不带 ports）要靠"这台设备最近一份快照"推导端口。巡检自己**不再**用它定口清单。
            // ⚠️ 必须**原样**转发 StagedSnapshotLoader（而不是包成 SAM lambda）：引擎要靠它
            //    在 ① components 之后插一次写动作；包成 lambda 就丢了这个能力（启动即报错）。
            val cachedLoader =
                object : StagedSnapshotLoader {
                    override suspend fun load(
                        device: com.oecm.southbound.model.DeviceRef,
                    ): com.oecm.southbound.model.DeviceSnapshot =
                        loader.load(device).also {
                            runtime.snapshotCache.put(it)
                            finalSnapshot.set(it)
                        }

                    override suspend fun load(
                        device: com.oecm.southbound.model.DeviceRef,
                        afterComponents: (suspend (com.oecm.southbound.model.DeviceSnapshot) -> Unit)?,
                    ): com.oecm.southbound.model.DeviceSnapshot =
                        loader.load(device, afterComponents).also {
                            runtime.snapshotCache.put(it)
                            finalSnapshot.set(it)
                        }
                }
            val engine: CheckEngine = CheckEngineImpl(cachedLoader, clock)
            val report =
                try {
                    runBlocking {
                        engine.inspect(deviceRef, plan.runs, afterComponents = { partial ->
                            // ★ ① 已经取到（偏快照里只有 components）：口清单只从它来。
                            val ports = SentryPorts.capablePorts(partial)
                            onSentryStart?.invoke()
                            val result =
                                InspectionSentry.run(
                                    config = config,
                                    runtime = runtime,
                                    deviceId = allowed.profile.id,
                                    caller = caller,
                                    allowed = allowed,
                                    capablePorts = ports,
                                    clock = clock,
                                    transportFactory = transportFactory,
                                    onLine = out,
                                    onProgress = onSentryProgress,
                                )
                            sentryResult = result
                            onSentry?.invoke(result)
                            // ★ 卡死 = **放弃等待**，不是"检测完成"：整轮巡检到此为止（状态 FAILED），
                            //   否则后续取数会把"还没落定的口"当成正常值一路写进报告。
                            if (result is InspectionSentry.Result.Started && result.stalled) {
                                throw InspectionStalledException(stallMessage(result))
                            }
                            // 把本轮哨兵的**结局**交给判定层：
                            //   · #9 据此区分"本轮触发后轮询"与"快照原值"（statesByPort 为空即没下发）；
                            //   · #8 据此报告"这一次下发成功/失败"（state/reason）。
                            //   ⚠️ **三种结局都要交**（不只是成功）：否则 #8 在"没下发"/"失败"时
                            //      只能看到 null，分不清"设备没能力口"与"本轮根本没跑"。
                            InspectionSentry.observationOf(result)
                        })
                    }
                } catch (e: InspectionStalledException) {
                    // ★ 卡死：**没有**产出报告（也就没有任何未落定的口被当成结论）。
                    onStep?.invoke(SnapshotStep.COMPONENTS, StepPhase.FAILED)
                    err("本次巡检判为卡死，已放弃等待：${e.message}")
                    return InspectionOutcome.Stalled(e.message ?: "哨兵检测卡死")
                } catch (e: SnapshotUnavailableException) {
                    // ★ 进度上报"失败在第几步"：异常的 `step` 是权威（RPC 失败与**解析失败**都算）。
                    //   ⚠️ 光靠传输包装层不够：那次 RPC 可能**成功返回**而解析失败 ——
                    //   若只按"RPC 返回"计数，进度会显示"这一步完成了"，与事实相反。
                    onStep?.invoke(e.step, StepPhase.FAILED)
                    err("本次无法产出结论：${e.message}")
                    err("处置：${CheckRunCommand.snapshotFixHint(e.step)}")
                    return InspectionOutcome.Unavailable(CheckRunCommand.EXIT_SNAPSHOT_UNAVAILABLE)
                }
            // 报告入内存，供只读 HTTP 面取用。
            // ⚠️ 这里**只存不触发**：谁在什么时候巡检仍由显式的 `check run` / `serve --check` 决定
            //    （见 ReportHub 的文件头：HTTP 面能触发巡检 = 任何持令牌者都能让设备被巡检）。
            // ★ 与分步巡检**同一份当前数据**：整轮跑完也写库（否则结论视图会说"没取过数据"）。
            finalSnapshot.get()?.let { snapshot ->
                listOf(
                    SnapshotStep.COMPONENTS to DeviceDataStore.Kind.COMPONENTS,
                    SnapshotStep.CROSS_LINKS to DeviceDataStore.Kind.LINKS,
                    SnapshotStep.TOPOLOGIES to DeviceDataStore.Kind.TOPOLOGIES,
                    SnapshotStep.ALARMS to DeviceDataStore.Kind.ALARMS,
                ).forEach { (step, kind): Pair<SnapshotStep, String> ->
                    CurrentDataWriter.write(
                        deviceData = runtime.deviceData,
                        device = allowed.profile.id,
                        kind = kind,
                        snapshot = snapshot,
                        rawXml = capturedXml[step.wire],
                        actor = "inspection",
                        step = step.wire,
                    )
                }
            }
            runtime.reportHub.put(report, sentryResult?.let { SentryProgress.of(it) })
            return InspectionOutcome.Reported(
                report = report,
                profile = allowed.profile,
                checksPath = checksPath,
                runs = plan.runs,
            )
        } finally {
            runCatching { transport.close() }
            mock?.let { runCatching { it.close() } }
        }
    }
}
