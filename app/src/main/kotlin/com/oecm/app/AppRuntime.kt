/*
 * OECM — app
 * 装配：把核心五项接成一个可运行进程（§6.1 / §6.2 / §6.3）
 *
 * ============================================================================
 * 【装配顺序不是随意的，它由依赖方向决定】
 *
 *   host（配置 / 凭据 / 审计 / 调度 / 白名单）
 *     └─▶ session（会话仲裁）          依赖：host 的审计出口 + southbound 传输
 *           └─▶ plugin-loader           依赖：审计 / 配置 / 会话（经 CoreServices 注入）
 *                 └─▶ 加载 plugins/ 下的插件
 *
 * 反过来装配会在运行期炸：loader 需要 SessionProvider 才能支撑插件的 acquireSession，
 * 而 SessionProvider 的实现必须已经有一个可用的仲裁器。
 *
 * ============================================================================
 * 【关闭顺序与 §6.3 的卸载时序】
 *
 *   watcher.close()        —— 先停止"新变化进来"（否则一边卸载一边装载）
 *   loader.shutdown()      —— onStop → 核心强制回收受管资源 → onUnload → 关 ClassLoader
 *   scheduler.shutdown()   —— 取消所有排队/执行中的任务（§6.4 的长任务）
 *   arbiter.closeAll()     —— 关全部设备会话
 *   scope.cancel()         —— 撤掉本进程的协程作用域
 *   audit 收尾             —— 落一条 app.stop，并**校验哈希链**（§9.1 append-only）
 *
 * 这条顺序与"资源被谁持有"对齐：越靠近外部的先停，越底层的后停。
 * 反过来的后果是：插件还在跑，而它依赖的会话已经被关掉了。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.audit.Actor
import com.oecm.host.audit.AuditLog
import com.oecm.host.audit.CoreAuditSink
import com.oecm.host.audit.Subject
import com.oecm.host.schedule.JobScheduler
import com.oecm.host.security.Log
import com.oecm.host.security.Logs
import com.oecm.plugin.PluginState
import com.oecm.plugin.PluginStatus
import com.oecm.plugin.loader.CoreServices
import com.oecm.plugin.loader.PluginConfigSource
import com.oecm.plugin.loader.PluginLoader
import com.oecm.plugin.loader.PluginsDirectoryWatcher
import com.oecm.session.ManagedResourceRegistry
import com.oecm.session.ManagedSessionFactory
import com.oecm.session.SessionArbiter
import com.oecm.session.SessionConfig
import com.oecm.session.SessionFactory
import com.oecm.session.WriteChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.time.Clock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 装配期的可注入点。
 *
 * ⚠️ 这些参数**只服务于测试与演练**，生产路径一个都不要传：
 *    每个可注入点都是一个"可以装错"的地方（例如换掉 SessionFactory 就能绕过 §6.4 的会话仲裁）。
 *    故它们被收在一个显式的 data class 里，而不是散成若干可选参数——
 *    这样"生产装配没有传任何覆盖"这件事是**一眼可见**的。
 */
internal data class AssemblyOverrides(
    val clock: Clock = Clock.systemUTC(),
    /** 自定义会话工厂（测试用 fake transport；生产传 null = 真实 SSH）。 */
    val sessionFactory: SessionFactory? = null,
    /** 是否启动插件目录监听（测试可关掉，避免后台线程干扰断言）。 */
    val startWatcher: Boolean = true,
    /** 是否在装配时扫描并启动 plugins/ 下的插件。 */
    val discoverPlugins: Boolean = true,
    /** 调度器/加载器共用的协程作用域（null = 本装配自建并负责取消）。 */
    val scope: CoroutineScope? = null,
    /** 环境变量视图（凭据注入用；生产传 `System.getenv()`）。 */
    val env: Map<String, String> = emptyMap(),
    /**
     * 凭据验证器（把口令写进凭据库**之前**先认证一次）。
     *
     * ⚠️ null 时用 [RealCredentialValidator]（**真去连设备**）—— 这个默认值是**安全**方向的：
     *    忘了注入的后果是"多连一次设备"，不是"少验一次"。
     *    测试若要避免真的建连（那会让用例依赖网络与 10s 超时），**必须**显式传一个替身。
     */
    val credentialValidator: CredentialValidator? = null,
)

/**
 * 已装配的进程。
 *
 * ⚠️ 本类**不做业务**：它只持有各组件并负责"起"与"停"。
 *    任何判据/设备域逻辑出现在这里都是放错了层（§6.2）。
 */
class AppRuntime internal constructor(
    val config: AppConfig,
    /** ★ 当前在册设备（配置 + 动态表）——触发/执行/审批都从它取（见 DeviceCatalog 的文件头）。 */
    internal val deviceCatalog: DeviceCatalog,
    /** 分步巡检的会话存储（**内存态**：重启即空，见 `InspectionRuns` 文件头）。 */
    val audit: AuditLog,
    /** 每设备一份当前巡检数据（C 批次：没有会话，步骤 = 刷新某类数据）。 */
    val deviceData: DeviceDataStore,
    /** 结论快照（`inspection_outcomes`）：回答"某天这台判过 PASS 吗"，不存完整报告。 */
    val outcomes: com.oecm.host.store.OutcomeDao,
    val coreAudit: CoreAuditSink,
    val scheduler: JobScheduler,
    val sessionConfig: SessionConfig,
    val arbiter: SessionArbiter,
    val sessionResources: ManagedResourceRegistry,
    val writeChannel: WriteChannel,
    val managedSessions: ManagedSessionFactory,
    val loader: PluginLoader,
    val watcher: PluginsDirectoryWatcher?,
    /** 最近一次巡检报告的存放点（只读 HTTP 面的数据来源；见 [ReportHub]）。 */
    val reportHub: ReportHub,
    /**
     * **每设备最近一份快照**（巡检前置的哨兵从这里取"哪些口能收哨兵写"，见 [SnapshotCache]）。
     *
     * ⚠️ 内存态：重启即清 —— 快照是"设备当前状态"的事实，落盘会被当成"现在还是这样"。
     *    ⚠️ t19 起巡检**不再**依赖它：口清单来自本轮 components，第一轮也会真的触发哨兵。
     */
    val snapshotCache: SnapshotCache,
    /** OXC 组网交叉视图后端（拓扑快照 / 10 秒只读调度 / 缓存视图）。 */
    internal val topology: OxcTopologyService,
    /** 交换机端口负载后端（只读 SSH CLI 采集 / 缓存视图）。 */
    internal val switchLoad: SwitchPortLoadService,
    /**
     * 只读 HTTP 面（`oecm.web.enabled=false` 时为 null）。
     *
     * ⚠️ 默认**关闭**：默认打开会让每次装配（含全部测试）都去占一个端口，
     *    于是"端口被别的进程占用"会变成与本次改动无关的偶发失败。
     */
    val webApi: com.oecm.host.web.WebServer?,
    private val scope: CoroutineScope,
    private val clock: Clock,
) : AutoCloseable {
    private val log: Log = Logs.logger("app.runtime")
    private val closed = AtomicBoolean(false)

    /** 本次装配成功启动的插件 id（诊断/报告用）。 */
    val startedPluginIds: List<String> =
        loader
            .statuses()
            .filter { it.state == PluginState.STARTED }
            .map { it.id }
            .sorted()

    /**
     * `plugins list` 的文本渲染（格式见 [PluginListRenderer]）。
     *
     * ⚠️ 展示的是**加载器在册的那个 jar 路径**（`loader.jarOf`）。
     *    今天它等于运维投进来的原件路径；等"加载副本"改造落地后，
     *    加载路径与原件路径会分开 —— 那时必须改造**原件路径**这一个字段
     *    （"这个插件是从哪来的"才是运维要的答案，副本路径是实现细节）。
     *    见 [PluginListRenderer.render] 的注释与已上报的接缝缺口。
     */
    fun renderPlugins(): String = PluginListRenderer.render(loader.statuses(), config.pluginsDir, jarOf = loader::jarOf)

    /** 能力注册表快照的文本（`plugins list` 的第二段）。 */
    fun renderCapabilities(): String =
        PluginListRenderer.renderCapabilities(
            loader.registry.snapshot().sortedBy { it.capability.name },
        )

    override fun close() {
        // 幂等：Ctrl-C 与正常退出路径都会调用它（§6.3 的卸载路径必须能重复触碰）。
        if (!closed.compareAndSet(false, true)) return

        // ⚠️ HTTP 面**最先**停：它可能在返回报告，而报告引用的引擎/会话随后就要关了。
        //    顺序反了不会报错，只会留下"正在返回一份内部已失效的报告"的窗口。
        runCatching { webApi?.close() }.onFailure { log.warn("关闭 HTTP 面失败", it) }

        // 停止组网拓扑调度并取消在途只读取数（传输在各自 finally 中关闭）。
        runCatching { switchLoad.close() }.onFailure { log.warn("关闭交换机端口负载服务失败", it) }
        runCatching { topology.close() }.onFailure { log.warn("关闭组网拓扑服务失败", it) }

        log.info("开始关闭：停止插件目录监听")
        runCatching { watcher?.close() }.onFailure { log.warn("关闭插件目录监听失败", it) }

        log.info("按 §6.3 时序停止插件并回收受管资源")
        runCatching { loader.shutdown() }.onFailure { log.error("关闭插件加载器失败", it) }

        runCatching { kotlinx.coroutines.runBlocking { scheduler.shutdown() } }
            .onFailure { log.error("关闭调度器失败", it) }

        runCatching { kotlinx.coroutines.runBlocking { arbiter.closeAll() } }
            .onFailure { log.error("关闭会话仲裁失败", it) }

        scope.cancel()

        // 审计收尾：落一条 stop，并**校验哈希链**（§9.1）。
        // ⚠️ 校验失败必须报出来而不是吞掉——它是"审计证据可能被动过"的唯一信号。
        runCatching {
            coreAudit.appendWithActor(
                actor = Actor(Subject.System("app-stop")),
                action = "app.stop",
                result = "ok",
                detail =
                    mapOf(
                        "startedPlugins" to startedPluginIds.joinToString(","),
                        "managedResources" to loader.totalManagedResources().toString(),
                    ),
            )
            val report = audit.verifyIntegrity()
            log.info("审计链校验：$report（已落盘记录数=${audit.size}）")
        }.onFailure { log.error("审计收尾失败", it) }

        log.info("关闭完成：受管资源剩余=${loader.totalManagedResources()} 设备会话=${arbiter.deviceCount}")
    }

    companion object {
        /** 装配一个完整进程。任何一步失败都直接抛——"半个核心"跑起来只会更难查。 */
        internal fun assemble(
            config: AppConfig,
            overrides: AssemblyOverrides = AssemblyOverrides(),
        ): AppRuntime {
            val log = Logs.logger("app.assemble")
            val clock = overrides.clock
            val scope = overrides.scope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)

            // ── 0. 数据库 ────────────────────────────────────────────────
            val store =
                com.oecm.host.store.SqliteStore
                    .open(config.storeDb)
            val keyring =
                config.storeDb?.let { db ->
                    com.oecm.host.security.CredentialKeyring.loadOrProvision(
                        db.toAbsolutePath().parent.resolve("oecm-cred.key"),
                    )
                } ?: com.oecm.host.security.CredentialKeyring(
                    mapOf("v1" to java.security.SecureRandom().let { b -> ByteArray(32).also(b::nextBytes) }),
                    "v1",
                )

            // ── 1. host：审计（进库；产品裁定不要文件日志）────────────────
            val audit: AuditLog =
                com.oecm.host.audit
                    .SqliteAuditLog(store)
            val coreAudit = CoreAuditSink(audit, Actor(Subject.System("core")), clock)
            log.info("审计出口：数据库（audit_events）")

            // ── 2. host：白名单（§9.7）───────────────────────────────────────
            // ★ §9.7 纳管白名单已删除（t74）：原本这里有"空白名单 ⇒ 拒绝一切"与
            //   "非法条目告警"两段。它们的**替代**是设备表本身：
            //   · 表为空 ⇒ 没有任何在册设备 ⇒ 一切 id 都撞 `UNKNOWN_DEVICE`（同样是 fail-closed）；
            //   · 表项**解析失败会拒绝启动**（`FileDeviceTable.open` 抛错），而不是"忽略这一条"。
            // ⚠️ 判据必须是**运行期目录**（库里那张表），不是 `config.devices`（旧快照，恒空）
            val registered = store.devices.all().map { it.id }
            if (registered.isEmpty()) {
                log.warn(
                    "设备表为空 → 没有在册设备：任何 id 都会被拒（UNKNOWN_DEVICE）。" +
                        "入口是「加设备」（POST /api/devices），不是改配置段。",
                )
            } else {
                log.info("在册设备：${registered.size} 台（${registered.joinToString("、")}）")
            }

            // ── 3. host：调度（§6.4 / §9.6）─────────────────────────────────
            val scheduler =
                JobScheduler(
                    scope = scope,
                    maxConcurrent = config.maxConcurrent,
                    audit = audit,
                    clock = clock,
                    deviceCapacity = config.deviceCapacity,
                )
            if (config.deviceCapacity > 1) {
                log.warn(
                    "每设备执行容量 = ${config.deviceCapacity}（>1）：已放宽 §6.4 的严格串行。" +
                        "只有在设备侧确认『读侧容忍并发』之后才允许这样配（§11.3-C2 仍是未验证项）。" +
                        "若这不是一次有意的、有依据的决定，请改回 1。",
                )
            }

            // ── 4. session：会话仲裁（§6.2 核心第 4 项）─────────────────────
            val sessionConfig = config.sessionConfig()
            config.sessionPendingVerification().forEach { log.warn("会话配置含待设备侧确认项：$it") }
            val sessionFactory =
                overrides.sessionFactory
                    ?: CredentialSessionFactory(
                        env = overrides.env,
                        clock = clock,
                        // ⚠️ 这是**插件会话**（写通道）的锚，**不是设备的锚**（t84 改名，见 AppConfig）。
                        //    未配置时传 null：工厂会**拒绝建连**并说明原因（不退回"不校验"）。
                        //    真机巡检那条路用的是**设备表里的指纹**（InspectionRunner → DeviceRegistry），与此无关。
                        hostKeyPolicy = config.hostKeyPolicyOrNull(),
                    )
            val arbiter = SessionArbiter(factory = sessionFactory, config = sessionConfig, clock = clock)
            val sessionResources = ManagedResourceRegistry()
            val writeChannel =
                WriteChannel(
                    arbiter = arbiter,
                    audit = AuditWriteSink(coreAudit),
                    clock = clock,
                    config = sessionConfig,
                )
            val managedSessions = ManagedSessionFactory(arbiter, sessionResources, writeChannel)

            // ── 5. plugin-loader：能力注册表 + 目录监听 + 装载 ───────────────
            val services =
                CoreServices(
                    // ⚠️ 主体还原（插件事件 → Subject.Plugin）由 **host 的 CoreAuditSink.append**
                    //    完成，那里是**唯一**实现点（t10）。装配层不再重复做一遍：
                    //    两处实现必然漂移，而"谁负责写主体"这件事一旦有两个答案，
                    //    审计里就会出现两种主体编码。
                    audit = coreAudit,
                    configSource = PluginConfigSource { config.pluginRaw },
                    sessionProvider = CoreSessionProvider(managedSessions),
                    clock = clock,
                )
            val loader = PluginLoader(pluginsDir = config.pluginsDir, services = services)
            val started: List<String> =
                if (overrides.discoverPlugins) {
                    val ids = loader.discoverAndStart()
                    log.info("插件目录 ${config.pluginsDir.toAbsolutePath()}：已启动 ${ids.size} 个插件 $ids")
                    ids
                } else {
                    emptyList()
                }
            val watcher =
                if (overrides.startWatcher) {
                    PluginsDirectoryWatcher(loader).also { it.start() }
                } else {
                    null
                }

            // ⚠️ 触发路由必须在 `server.start()` **之前**注册，而"跑一次巡检"需要完整的
            //    AppRuntime（它要用 loader/registry/审计…）。两者构成循环，故用一个
            //    **延迟取用**的持有者：装配期注册路由，运行期才真正取 runtime。
            val runtimeRef =
                java.util.concurrent.atomic
                    .AtomicReference<AppRuntime?>(null)
            // ★ 设备目录：装配期在下面建好（与路由共用同一个 FileDeviceTable），运行期由 AppRuntime 持有。
            // ★ 设备表/凭据库不依赖 HTTP 面（web 关闭时 CLI 也要能读设备）
            val deviceData = DeviceDataStore(store, clock)
            val deviceStore =
                com.oecm.host.device
                    .SqliteDeviceTable(store, clock)
            val credentialFile =
                com.oecm.host.security.SqliteCredentialVault
                    .open(store, keyring)
            var deviceCatalog: DeviceCatalog? = DeviceCatalog(store = deviceStore)

            // ---- 只读 HTTP 面（默认关闭）----
            // ⚠️ 放在 app.start 审计**之前**：端口实际是多少要能进那条审计（§9.1），
            //    否则"HTTP 面到底起在哪个端口"只能靠 stdout 猜。
            val reportHub = ReportHub(clock)
            val snapshotCache = SnapshotCache()
            // ★ OXC 组网交叉视图后端：构造时从 SQLite 载入已有拓扑；start() 在 runtime 就绪后调用。
            val topologyService =
                OxcTopologyService(
                    store = store,
                    catalog = { deviceCatalog ?: error("组网拓扑服务在设备目录初始化前被调用") },
                    env = overrides.env,
                    clock = clock,
                    parentScope = scope,
                )
            val switchLoadConfig = SwitchPortLoadService.configFromEnv(overrides.env)
            val switchLoadService =
                SwitchPortLoadService(
                    topologyProvider = { topologyService.currentTopologyOrNull() },
                    catalog = { deviceCatalog ?: error("交换机端口负载服务在设备目录初始化前被调用") },
                    env = overrides.env,
                    clock = clock,
                    parentScope = scope,
                    pollIntervalMs = switchLoadConfig.pollIntervalMs,
                    freshnessMs = switchLoadConfig.freshnessMs,
                    staleRetentionMs = switchLoadConfig.staleRetentionMs,
                    readTimeoutMs = switchLoadConfig.readTimeoutMs,
                    maxConcurrentReads = switchLoadConfig.maxConcurrentReads,
                )
            topologyService.switchLoadJsonProvider = { switchLoadService.viewJson() }
            topologyService.onTopologyInstalled = { switchLoadService.onTopologyChanged(it) }
            val webApi: com.oecm.host.web.WebServer? =
                try {
                    // ★ 设备表/凭据库/信任流**各一个实例**：目录与路由必须共用同一份，
                    //   否则会出现「加了设备但目录看不见」（本笔的信任流用例正是这么撞上的）。
                    // ★ 设备表/凭据库已在上面建好
                    // ★ 装配点：设备表 / 凭据库 / 取指纹用的空信任库 —— 换 DB 时改的就是这几行
                    val deviceTrust =
                        DeviceTrust(
                            clock = clock,
                            probeAnchor =
                                com.oecm.host.device.ProbeTrustAnchor
                                    .open(config.devicesDir),
                        )
                    // ★ 设备只有一个来源：目录 = 设备表（t80）
                    deviceCatalog = DeviceCatalog(store = deviceStore)
                    startWebApi(
                        config,
                        audit,
                        reportHub,
                        snapshotCache,
                        clock,
                        overrides.env,
                        deviceStore = deviceStore,
                        credentialFile = credentialFile,
                        deviceTrust = deviceTrust,
                        credentialValidator = overrides.credentialValidator ?: RealCredentialValidator,
                        topology = topologyService,
                        switchLoad = switchLoadService,
                    ) { runtimeRef.get() ?: error("Web 触发路由被调用时 AppRuntime 仍未装配完成") }
                } catch (e: Throwable) {
                    // ⚠️ 装配后半段失败 ⇒ 把已经起来的**重资源**收回去，然后把失败抛出去。
                    //    不降级（例如"换个端口"）：那会让运维按配置去连一个没人监听的端口。
                    log.error("只读 HTTP 面启动失败，装配中止", e)
                    runCatching { switchLoadService.close() }
                    runCatching { topologyService.close() }
                    runCatching { loader.shutdown() }
                    runCatching { kotlinx.coroutines.runBlocking { scheduler.shutdown() } }
                    runCatching { kotlinx.coroutines.runBlocking { arbiter.closeAll() } }
                    runCatching { watcher?.close() }
                    scope.cancel()
                    throw e
                }

            coreAudit.appendWithActor(
                actor = Actor(Subject.System("app-start")),
                action = "app.start",
                result = "ok",
                detail =
                    mapOf(
                        "pluginsDir" to config.pluginsDir.toString(),
                        "configSource" to config.source,
                        "maxConcurrent" to config.maxConcurrent.toString(),
                        "deviceCapacity" to config.deviceCapacity.toString(),
                        "startedPlugins" to started.joinToString(","),
                        // 只记"起了/没起 + 实际端口"：令牌与鉴权细节不进这条审计
                        "webApi" to
                            (
                                webApi?.let { "http://127.0.0.1:${it.port}${WebApiRoutes.PATH_INSPECTION_REPORT}" }
                                    ?: "off"
                            ),
                    ),
            )

            // ⚠️ 触发路由必须在 `server.start()` **之前**注册，而"跑一次巡检"需要完整的
            //    AppRuntime（它要用 loader/registry/审计…）。两者构成循环，故用一个
            //    **延迟取用**的持有者：装配期注册路由，运行期才真正取 runtime。
            //    取不到 = 装配失败（不可能发生：注册与赋值之间没有可被外部调用的窗口）。

            val runtime =
                AppRuntime(
                    config = config,
                    deviceCatalog = deviceCatalog ?: error("设备目录未初始化"),
                    deviceData = deviceData,
                    outcomes = store.outcomes,
                    audit = audit,
                    coreAudit = coreAudit,
                    scheduler = scheduler,
                    sessionConfig = sessionConfig,
                    arbiter = arbiter,
                    sessionResources = sessionResources,
                    writeChannel = writeChannel,
                    managedSessions = managedSessions,
                    loader = loader,
                    watcher = watcher,
                    reportHub = reportHub,
                    snapshotCache = snapshotCache,
                    topology = topologyService,
                    switchLoad = switchLoadService,
                    webApi = webApi,
                    scope = scope,
                    clock = clock,
                )
            runtimeRef.set(runtime)
            // 首读与 10 秒调度在装配完成后启动（设备目录此时已就绪）。
            // HTTP 面关闭时没有组网视图消费方，不启动后台设备读。
            if (webApi != null) topologyService.start()
            if (webApi != null) switchLoadService.start()
            return runtime
        }

        /**
         * 起只读 HTTP 面（§6.1 的 host 职责之一）。
         *
         * 装配层的三件事：令牌文件（首次生成 0600）→ 服务（回环 + 鉴权 + 审计）→ 注册路由。
         * ⚠️ 这里注册的路由**没有一条能写设备**：读面（报告/进度/总览/设备与凭据的读取/
         *    交叉连接）与**申请→人批准→执行**的写路径是分开的。设备写只能经审批链落地
         *    （`InspectionApprovalRoutes` / `DeviceChangeRequestRoutes`），本函数的清单里
         *    没有任何一条能凭一个 GET 改动设备状态。
         * ⚠️ 唯一会在 GET 里**打开设备会话**的是交叉连接那条（`DeviceCrossLinksRoutes`）：
         *    它只读、但确实建链 —— 故它走与巡检同一个准入闸，能力是 `device.read`。
         */
        private fun startWebApi(
            config: AppConfig,
            audit: AuditLog,
            reportHub: ReportHub,
            /** 每设备最近一份快照：`POST /api/devices/sentry/start` 的 ports 缺省时由它推导。 */
            snapshotCache: SnapshotCache,
            clock: Clock,
            env: Map<String, String>,
            /** 设备表 / 凭据库 / 信任流：与目录**同一实例**（由调用方建好传进来）。 */
            deviceStore: com.oecm.host.device.DeviceTable,
            credentialFile: com.oecm.host.security.CredentialVault,
            deviceTrust: DeviceTrust,
            /** 凭据验证器：由装配处决定"真连设备"还是替身（见 [AssemblyOverrides]）。 */
            credentialValidator: CredentialValidator,
            topology: OxcTopologyService,
            switchLoad: SwitchPortLoadService,
            runtimeProvider: () -> AppRuntime,
        ): com.oecm.host.web.WebServer? {
            // ⚠️ companion 里没有实例的 log，故这里取同一名字的 logger（装配期的日志归 app.assemble）。
            val log = Logs.logger("app.assemble")
            if (!config.web.enabled) {
                log.info("只读 HTTP 面未启用（${ConfigKeys.WEB_ENABLED}=false）")
                return null
            }
            val file =
                com.oecm.host.web.ApiTokenFile
                    .loadOrCreate(config.web.authFile)
            val server =
                com.oecm.host.web.HttpApiServer(
                    requestedPort = config.web.port,
                    verifier = file.verifier(),
                    audit =
                        com.oecm.host.web
                            .ApiAccessAudit(audit, clock),
                )
            WebApiRoutes.register(server, reportHub)
            // ⚠️ 触发面单独一个文件：`WebApiRoutes` 的"全 GET、不碰传输层"这条性质要保住。
            //    真正跑巡检仍走 InspectionRunner（与 CLI 同一份闸口）。
            // ⚠️ 触发器**只建一个**：审批链的 `/execute` 与人的直接触发必须共用同一本在飞账本
            //    与同一份最短间隔 —— 否则"同设备同时只允许一次"会被两条入口各自放行一次。
            val trigger = InspectionTrigger(config, runtimeProvider, env, config.inspectionMinIntervalMs, clock)
            InspectionTriggerRoutes.register(
                server = server,
                trigger = trigger,
                config = config,
                env = env,
            )
            // 进度面（t81）：**纯读**、立刻返回 —— 轮询间隔由前端定，后端不 sleep、不 hold 连接。
            // 读进度用 `inspection.read`（"能看"与"能发起"是两件事）。
            InspectionProgressRoutes.register(server, trigger)
            // 设备与凭据的管理端点（t74 切片①/②的第一条竖线）：
            // 列设备 / 加设备 / 删设备（连带删凭据）/ 写凭据。
            // ⚠️ 用**同一个** FileDeviceTable/FileCredentialVault 实例：内存视图与文件必须是一份
            //    （两个实例会各自缓存自己的表 ⇒ "刚加的设备看不见"）。
            DeviceAdminRoutes.register(
                server = server,
                config = config,
                store = deviceStore,
                credentials = credentialFile,
                runtimeProvider = runtimeProvider,
                clock = clock,
                catalog = { runtimeProvider().deviceCatalog },
                trust = deviceTrust,
                // ★ 生产：真去设备上认证一次；测试可注入替身（见 AssemblyOverrides 的说明）。
                credentialValidator = credentialValidator,
            )
            // 设备变更申请（t74 切片④）：Agent 只能申请，人批准后才动设备表/凭据/信任锚。
            // ⚠️ 与巡检**同一个** ApproverIdentity 类型、同一个 ApprovalStore 类（只是窗口不同，P6）。
            val deviceRequests =
                DeviceChangeRequests(
                    runtimeProvider = runtimeProvider,
                    store = deviceStore,
                    credentials = credentialFile,
                    trust = deviceTrust,
                    credentialValidator = credentialValidator,
                    clock = clock,
                    pendingTtlMs = config.deviceApprovalPendingTtlMs,
                    ticketTtlMs = config.deviceApprovalTicketTtlMs,
                )
            DeviceChangeRequestRoutes.register(server, deviceRequests, config)
            // ★ 设备总览（只读汇总）：面板首屏要的几个计数走**一次请求**，而不是逐台取报告。
            //   数据源全是内存里已有的（设备表 / 凭据库 / ReportHub / 待批申请），不新增状态。
            //   ⚠️ 必须注册在 deviceRequests **之后**：待批计数要从它取。
            DeviceOverviewRoutes.register(
                server = server,
                store = deviceStore,
                credentials = credentialFile,
                reportHub = reportHub,
                pendingRequests = { deviceRequests.listPending().size },
            )
            // ★ 设备的**交叉连接**（只读）：面板「交叉管理」页的数据源（本笔新增）。
            //   数据来自设备本身（一次会话 + 一个 RPC），复用巡检引擎的取数实现；
            //   ⚠️ 这是本文件里**唯一**会在一次 GET 里真的去连设备的只读路由 ——
            //   能力仍只要求 `device.read`（判定与传输都在既有闸门之后，见该文件的头注释）。
            DeviceCrossLinksRoutes.register(
                server = server,
                config = config,
                catalog = { runtimeProvider().deviceCatalog },
                env = env,
                clock = clock,
                audit = audit,
            )
            // ★ OXC 组网拓扑：导入 / 视图缓存 / 手动只读刷新。
            //   导入需要 network.topology.import；查看用 device.read；
            //   手动刷新需要 network.topology.refresh + device.read。
            NetworkTopologyRoutes.register(
                server = server,
                service = topology,
                audit = audit,
                clock = clock,
                switchLoad = switchLoad,
            )
            // ★ 启动哨兵光检测（§2-8）：**写路径**。candidate + confirmed-commit + 显式确认，
            //   全程同一会话（edit 与 commit 跨会话时设备回 ok 但静默不生效——真机 R2 实测）。
            //   ⚠️ 这是本文件里**唯一**往设备写配置的路由；能力要求 device.manage。
            //   ⚠️ `ports` 可选：缺省时从最近一份快照推导（与巡检前置同一份逻辑）；
            //      没有快照就 409 —— 既不全量盲发，也不逼用户手填。
            SentryStartRoutes.register(
                server = server,
                config = config,
                catalog = { runtimeProvider().deviceCatalog },
                env = env,
                clock = clock,
                audit = audit,
                // ★ `ports` 缺省时由它推导（与巡检前置**同一个**缓存实例、同一个推导函数）
                snapshotCache = snapshotCache,
            )
            // 审批链的路由（契约 §5.1 剩下的几条）：申请 / 列待批 / 单条 / 批准 / 拒绝 / 执行。
            InspectionApprovalRoutes.register(
                server = server,
                approval = InspectionApproval(config, runtimeProvider, trigger, clock),
                config = config,
                env = env,
            )
            // ★ 分步巡检（t28）：把一轮巡检拆成 6 个可单独触发的步骤，数据在服务端累积。
            //   ⚠️ 与整轮巡检（`POST /api/inspection/triggers`）**两条独立路径**：
            //      那条一行未改（它自己的进度、单飞、间隔限制都在），本条只是另一种跑法。
            InspectionRunRoutes.register(
                server = server,
                steps = { InspectionRunSteps(config, runtimeProvider(), env, clock) },
                deviceData = { runtimeProvider().deviceData },
                catalog = { runtimeProvider().deviceCatalog },
                conclusion = { device ->
                    InspectionConclusion.compute(config, runtimeProvider(), device, env, clock)
                },
                clock = clock,
            )
            val port = server.start()
            log.info(
                "只读 HTTP 面已就绪：http://127.0.0.1:$port${WebApiRoutes.PATH_INSPECTION_REPORT}" +
                    "（令牌文件 ${config.web.authFile.toAbsolutePath()}；" +
                    "已注册路由=${server.registered().size} 条，见各 *Routes 的 ROUTES）",
            )
            return server
        }
    }
}

/** `plugins list` 的文本渲染。 */
object PluginListRenderer {
    /**
     * 渲染插件列表。
     *
     * ⚠️ 格式是**可断言的**（不是给人随便看的）：首行是汇总（便于脚本 grep），
     *    之后每行一个插件，列宽固定。运维/CI 靠它判断"插件到底装上没有"，
     *    所以它必须稳定，而不是"大概长这样"。
     *
     * ⚠️ BLOCKED / DISABLED **必须**带原因：这两种状态运维一定要知道"为什么"
     *    （等依赖 vs 要人工修）。只打一个状态名等于让人去翻日志。
     *
     * ⚠️ [jarOf] 给出"这个插件是从哪个 jar 来的"。Windows 上运维换版本时，
     *    第一个问题就是"现在跑的是哪个文件"——而这在"加载副本"改造后会与直觉不符
     *    （目录里看到的可能是原件，进程里跑的是副本）。
     *    故这里显式声明：展示的应当是**原件路径**（"从哪来"），不是加载副本。
     *    ⚠️ 接缝缺口（已上报 lead，未改 plugin-loader）：当前加载器只暴露 `jarOf(id)`，
     *    且"加载副本"改造尚未落地，故它此刻就是原件路径；改造落地后需要加载器
     *    额外暴露原件路径，否则本列会退化成实现细节。
     */
    fun render(
        statuses: List<PluginStatus>,
        pluginsDir: java.nio.file.Path,
        jarOf: (String) -> java.nio.file.Path? = { null },
    ): String {
        val sorted = statuses.sortedBy { it.id }
        val counts = sorted.groupingBy { it.state }.eachCount()
        val header =
            buildString {
                append("PLUGINS dir=").append(pluginsDir.toAbsolutePath())
                append(" total=").append(sorted.size)
                append(" started=").append(counts[PluginState.STARTED] ?: 0)
                append(" loaded=").append(counts[PluginState.LOADED] ?: 0)
                append(" blocked=").append(counts[PluginState.BLOCKED] ?: 0)
                append(" disabled=").append(counts[PluginState.DISABLED] ?: 0)
            }
        if (sorted.isEmpty()) {
            return header + "\n（没有发现插件：把插件 jar 放进 " + pluginsDir.toAbsolutePath() +
                " 后重新运行，或等目录监听自动装载）"
        }
        val rows =
            sorted.map { s ->
                // 来源 jar：取不到就显示 "-"（不是空串：空列会让列对齐看不出来）
                listOf(s.state.name, s.id, s.reason ?: "-", jarOf(s.id)?.toString() ?: "-")
            }
        val w0 = maxOf(5, rows.maxOf { it[0].length })
        val w1 = maxOf(2, rows.maxOf { it[1].length })
        val w2 = maxOf(6, rows.maxOf { it[2].length })
        val lines = ArrayList<String>()
        lines += header
        lines += pad("STATE", w0) + "  " + pad("ID", w1) + "  " + pad("REASON", w2) + "  JAR"
        for (r in rows) {
            lines += pad(r[0], w0) + "  " + pad(r[1], w1) + "  " + pad(r[2], w2) + "  " + r[3]
        }
        return lines.joinToString("\n")
    }

    /** 渲染能力注册表（谁提供了什么）。插件没起来时这一段是定位依赖问题的关键。 */
    fun renderCapabilities(registrations: List<com.oecm.plugin.loader.CapabilityRegistration>): String {
        if (registrations.isEmpty()) return "CAPABILITIES （空：没有任何插件成功注册能力）"
        val rows =
            registrations.map { r ->
                listOf(r.capability.name, r.capability.version, r.pluginId)
            }
        val w0 = maxOf(10, rows.maxOf { it[0].length })
        val w1 = maxOf(7, rows.maxOf { it[1].length })
        return buildString {
            append("CAPABILITIES total=").append(rows.size).append('\n')
            append(pad("NAME", w0)).append("  ").append(pad("VERSION", w1)).append("  PROVIDER\n")
            rows.forEach { r ->
                append(pad(r[0], w0))
                    .append("  ")
                    .append(pad(r[1], w1))
                    .append("  ")
                    .append(r[2])
                    .append('\n')
            }
        }.trimEnd()
    }

    private fun pad(
        text: String,
        width: Int,
    ): String = if (text.length >= width) text else text + " ".repeat(width - text.length)
}
