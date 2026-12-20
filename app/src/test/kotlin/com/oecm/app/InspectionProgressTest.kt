/*
 * OECM — app (test)
 * 巡检**真进度**（t81）
 *
 * ============================================================================
 * 【★★ 本文件最要紧的那条：证明"它真的在动"】
 *
 *   手法（照 t47/t49/t77 的老路）：**把节奏撑成确定的一段**，不用 sleep 堆假象。
 *     · 取数替身 [GatedTransport] 在第 2 步的 RPC 上**等一个门闩**；
 *     · 门闩**放行前**问一次进度 ⇒ 必须看到"哨兵这一步已走完（跳过也算）+ 第 1 步取数已完成、
 *       第 2 步正在进行"；
 *     · 放行**之后**再问 ⇒ 分子真的前进了，并且最终收敛到满格（哨兵 + 4 步取数 = 5）。
 *   ⚠️ 里面没有 sleep：等的是**确定性事件**（门闩被放行、任务到终态），
 *      有界等待只是防止测试挂死，不承担"制造节奏"的职责。
 *
 *   反向对照：**没在跑**时问进度 ⇒ 明确"没有在跑"（404 `no_progress`），
 *   而不是一个停在 0% 的假进度条。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.engine.SnapshotStep
import com.oecm.host.device.DeviceProfile
import com.oecm.host.schedule.JobState
import com.oecm.host.security.DeviceCredential
import com.oecm.host.web.AuthenticatedCaller
import com.oecm.host.web.CallerSource
import com.oecm.southbound.transport.NetconfTransport
import com.oecm.southbound.transport.Reply
import com.oecm.southbound.transport.Rpc
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class InspectionProgressTest {
    private val human = AuthenticatedCaller("alice", CallerSource.HUMAN)

    // ========================================================================
    // 夹具：在"第 N 步"上被门闩卡住的取数替身
    // ========================================================================

    /**
     * 取数替身：第 [gateAtCall] 次取数**等门闩**，其余立刻返回。
     *
     * ⚠️ 它按**调用次数**卡，不按时间 —— 这样"卡在第 2 步"就是确定性的事实，
     *    而不是"大概在这段时间里"。
     */
    private class GatedTransport(
        private val delegate: NetconfTransport? = null,
        private val gateAtCall: Int,
        private val gate: CountDownLatch,
        private val entered: CountDownLatch,
        private val rpcCount: AtomicInteger = AtomicInteger(0),
    ) : NetconfTransport {
        override val protocol: String = "gated-fake"

        override suspend fun rpc(request: Rpc): Reply {
            // ⚠️ t19：门闩只数**取数**那几步。哨兵（写）排在第一与第二段取数之间，
            //    它也走这条工厂 ⇒ 若把它的报文也计数，"卡在第 2 步取数"就会变成
            //    "卡在哨兵的某条报文"，量到的就不是取数进度了。
            val isSnapshotStep = request.label in SNAPSHOT_LABELS
            val n = if (isSnapshotStep) rpcCount.incrementAndGet() else rpcCount.get()
            if (isSnapshotStep && n == gateAtCall) {
                entered.countDown()
                gate.await(30, TimeUnit.SECONDS)
            }
            return delegate?.rpc(request)
                ?: Reply(xml = "<rpc-reply message-id=\"1\"><ok/></rpc-reply>", elapsedMillis = 1)
        }

        override fun close() = Unit

        private companion object {
            /** 四步取数的 label（与 `ProgressReportingTransport` 认的那组同源）。 */
            val SNAPSHOT_LABELS: Set<String> =
                com.oecm.engine.SnapshotStep.entries
                    .map {
                        com.oecm.engine.InspectionFilters
                            .of(it)
                            .label
                    }.toSet()
        }
    }

    private fun gatedFactory(
        transport: GatedTransport,
    ): (DeviceProfile, DeviceCredential, HostKeyPolicy) -> NetconfTransport = { _, _, _ -> transport }

    /** 把 `checks-sample.yaml` 落到临时目录（复制，不另写一份）。 */
    private fun writeChecksYaml(dir: Path): Path {
        val out = dir.resolve("checks.yaml")
        val text =
            requireNotNull(javaClass.getResource("/checks-sample.yaml")) {
                "缺少 app/src/main/resources/checks-sample.yaml（§14 示例配置）"
            }.readText()
        java.nio.file.Files
            .writeString(out, text)
        return out
    }

    /**
     * 真跑夹具：装上**真检查项插件**、给出判据配置、允许发现插件。
     *
     * ⚠️ 少了任何一样，`inspect` 会在**取数之前**就以配置错退出（退出码 2）
     *    ⇒ 4 步取数一次都不发生，进度用例就变成"测了个空"。
     *    这正是本条用例要防的"看起来在测、其实什么都没测"。
     */
    private fun assembleForRealRun(
        dir: Path,
        deviceFingerprint: String,
    ): AppRuntime {
        val plugins =
            dir.resolve("plugins").also {
                java.nio.file.Files
                    .createDirectories(it)
            }
        CheckFixtures.installAllPlugins(plugins)
        return assemble(
            dir,
            extra =
                listOf(
                    "oecm.plugins.dir=${plugins.asPropsValue()}",
                    "oecm.checks.config=${writeChecksYaml(dir).asPropsValue()}",
                ),
            deviceFingerprint = deviceFingerprint,
        )
    }

    /** 装配一个 runtime（HTTP 面开启；夹具照 InspectionTriggerTest 的既有做法）。 */
    private fun assemble(
        dir: Path,
        extra: List<String> = emptyList(),
        /**
         * 设备表里那台设备的**信任锚**（对端指纹）。
         *
         * ⚠️ t80 之后每台设备**自带**信任锚；缺了会在**准入**就被拒
         * （`HOST_KEY_UNCONFIGURED`），于是一次 RPC 都不会发生 ——
         * 真跑用例必须把 mock 设备的指纹种子进去。
         */
        deviceFingerprint: String? = null,
    ): AppRuntime {
        val plugins =
            dir.resolve("plugins").also {
                java.nio.file.Files
                    .createDirectories(it)
            }
        val cfg = dir.resolve("app.properties")
        java.nio.file.Files.writeString(
            cfg,
            (
                listOf(
                    "oecm.plugins.dir=${plugins.asPropsValue()}",
                    // ⚠️ t84：原来这里有 `oecm.device.hostKey.tofu=true`（旧名，且**设备根本不看它**）。
                    //    设备锚只认设备表 ⇒ 这行已无作用（旧名现在还会**响亮失败**），故删。
                    // ★ 设备只有一个来源：**设备表**（`oecm.devices.dir` 指向的目录，一台一个文件）。
                    //   ⚠️ 这里原来写的是 `devices.managed.*`（配置里的设备档案）——
                    //      那条路径已被 t80 整个删除，且"遗留键 ⇒ 响亮失败"会当场把它抓住
                    //      （这正是合并后才暴露的那 4 条红）。夹具统一走 t80 抽的 [DeviceFixtures]。
                    "oecm.devices.dir=${DeviceFixtures.devicesDir(dir).asPropsValue()}",
                    "oecm.web.enabled=true",
                    "oecm.web.port=0",
                    "oecm.web.authFile=${dir.resolve("api-auth.tsv").asPropsValue()}",
                ) + extra
            ).joinToString("\n") + "\n",
        )
        // ⚠️ 必须在**装配之前**把设备种进表：`AppConfig` 的 `devices` 是**读目录**得来的。
        //    账号用进程内 mock 设备自己的（mockuser/mockpass）：真跑用例的取数打到 mock 上。
        DeviceFixtures.seedWithCredential(
            dir,
            "managed",
            host = "10.1.2.3",
            port = 830,
            username = "mockuser",
            password = "mockpass",
            fingerprint = deviceFingerprint,
        )
        return AppRuntime.assemble(
            AppConfigLoader.load(configPath = cfg, env = emptyMap()),
            AssemblyOverrides(
                startWatcher = false,
                discoverPlugins = true,
                env = emptyMap(),
                sessionFactory = { _ -> error("进度用例不应建设备会话") },
            ),
        )
    }

    /** 进程内 mock 设备：按 4 个取数过滤返回**合法样本**（否则解析第一步就失败，测不到 4 步）。 */
    private fun startSampleMock(): com.oecm.mockdevice.MockDeviceHandle {
        val samples = SampleSet.fromClasspath()
        return com.oecm.mockdevice.startMockDevice(
            com.oecm.mockdevice.MockDeviceConfig(
                port = 0,
                responses = DemoCommand.sampleScript(samples),
                defaultResponse = samples.getComponentsReply,
            ),
        )
    }

    private fun triggerOf(
        runtime: AppRuntime,
        transport: NetconfTransport,
    ): InspectionTrigger =
        InspectionTrigger(
            config = runtime.config,
            runtimeProvider = { runtime },
            env = emptyMap(),
            minIntervalOverride = 0,
            clock = Clock.systemUTC(),
            transportFactoryOverride = { _, _, _ -> transport },
        )

    /** 有界等待：等到进度满足条件（**事件驱动**，不是"睡够就行"）。 */
    private fun awaitProgress(
        store: InspectionProgressStore,
        device: String,
        what: String,
        predicate: (InspectionProgress) -> Boolean,
    ): InspectionProgress {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (System.nanoTime() < deadline) {
            store.get(device)?.let { if (predicate(it)) return it }
            Thread.sleep(5)
        }
        error("等不到进度满足「$what」：${store.get(device)}")
    }

    private fun awaitProgress(
        trigger: InspectionTrigger,
        device: String,
        what: String,
        predicate: (InspectionProgress) -> Boolean,
    ): InspectionProgress = awaitProgress(trigger.progress, device, what, predicate)

    // ========================================================================
    // 一、★★ "它真的在动"
    // ========================================================================

    @Test
    @Timeout(120)
    @DisplayName("★★ 进度真的跟着那 4 步走：门闩放行前 1/4，放行后前进，最终收敛 4/4")
    fun `progress really advances with the four steps`() {
        val dir =
            java.nio.file.Files
                .createTempDirectory("oecm-progress-")
        val mock = startSampleMock()
        val runtime = assembleForRealRun(dir, mock.hostKeyFingerprint)
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        // ★ 真回复来自进程内 mock 设备（4 步都能取到合法 XML），门闩挂在**真传输外层**：
        //   于是"卡在第 2 步"是真的卡在那次 RPC 上，不是时间上的巧合。
        //   ⚠️ 只替换**传输**（不替换整条管线）：这样 `onStep` 上报走的仍是生产那条路
        //      （管线里的 hook），进度进的是 trigger 自己的进度库 —— 与线上同一个形态。
        val trigger =
            InspectionTrigger(
                config = runtime.config,
                runtimeProvider = { runtime },
                env = emptyMap(),
                minIntervalOverride = 0,
                clock = Clock.systemUTC(),
                transportFactoryOverride = { profile, credential, _ ->
                    GatedTransport(
                        delegate =
                            CheckRunCommand.buildTransport(
                                profile.copy(host = mock.host, port = mock.port),
                                credential,
                                // ★ 用**设备表里记的那个指纹**（不放开校验）：夹具与真机同形
                                HostKeyPolicy.Fingerprints(setOf(mock.hostKeyFingerprint)),
                            ),
                        gateAtCall = 2,
                        gate = gate,
                        entered = entered,
                    )
                },
            )
        try {
            val result = trigger.trigger("managed", human)
            assertTrue(result is TriggerResult.Accepted, "夹具前提：首次触发应被受理：$result")

            // ---- 门闩放行**前**：第 1 步已完成、第 2 步正在进行 ----
            assertTrue(entered.await(30, TimeUnit.SECONDS), "第 2 次取数没有开始（夹具失效）")
            val before = awaitProgress(trigger, "managed", "第 2 步正在进行") { it.currentStep != null }
            assertEquals(JobState.RUNNING, before.state, "进行中：$before")
            // ★ 分母 = 阶段数 = 哨兵 + 4 步取数（今天 5）
            assertEquals(InspectionPhase.entries.size, before.totalSteps, "分母 = 阶段数（哨兵 + 4 步取数）")
            // ★ 分子 = 哨兵（本夹具没有历史快照 ⇒ 跳过，但**跳过也算走过**）+ 第 1 步取数 = 2
            // ★ 顺序（t19）：components 先完成、哨兵再走过、然后第 2 步取数（links）被卡住
            assertEquals(2, before.doneSteps, "components + 哨兵都走过、links 被卡住 ⇒ 分子必须是 2：$before")
            assertEquals(InspectionPhase.CROSS_LINKS, before.currentStep, "正在做的必须是 links 那一步取数：$before")
            // 哨兵那一步的结果必须已经落库（面板据此解释 #9 的结论是不是本轮的）
            // ⚠️ t19：mock 设备有哨兵能力口 + human 有写权限 ⇒ 本轮第一轮就真的跑（不是 skipped）
            assertEquals(
                SentryProgress.State.RAN,
                before.sentry?.state,
                "第一轮也必须真的触发哨兵（口清单来自本轮 components）：$before",
            )
            assertNull(before.finishedAt, "还没结束：$before")

            // ---- 放行 ----
            gate.countDown()

            // ---- 门闩放行**后**：分子真的前进了，并收敛到终态 ----
            val after = awaitProgress(trigger, "managed", "终态") { it.terminal }
            assertTrue(
                after.doneSteps > before.doneSteps,
                "放行后分子必须前进（before=${before.doneSteps} after=${after.doneSteps}）",
            )
            assertEquals(JobState.SUCCESS, after.state, "所有阶段都走完 ⇒ SUCCESS：$after")
            assertEquals(after.totalSteps, after.doneSteps, "成功必须收敛到满格（5/5）：$after")
            assertNotNull(after.finishedAt, "终态必须有结束时刻：$after")
            assertNull(after.currentStep, "终态不该还有「正在做」的那一步：$after")
        } finally {
            gate.countDown()
            mock.close()
            runtime.close()
        }
    }

    @Test
    @Timeout(120)
    @DisplayName("★ 反向对照：没在跑时读进度 ⇒ 明确「没有在跑」，不是停在 0% 的假进度条")
    fun `no_running_inspection_is_explicit`(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val transport = GatedTransport(gateAtCall = 1, gate = CountDownLatch(0), entered = CountDownLatch(0))
        val trigger = triggerOf(runtime, transport)
        try {
            // 从没触发过
            assertNull(
                trigger.progress.get("managed"),
                "没触发过就必须是 null（路由据此 404 no_progress），而不是一个 0/4 的进度",
            )
            // 触发并跑到终态之后：仍然读得到"最近一次"的终态（不是 null）——
            // 这是刻意的：面板刷新时不该因为"刚好跑完"而显示"没有在跑"。
            trigger.trigger("managed", human)
            val done = awaitProgress(trigger, "managed", "终态") { it.terminal }
            assertNotNull(trigger.progress.get("managed"))
            assertTrue(done.finishedAt != null)
        } finally {
            runtime.close()
        }
    }

    // ========================================================================
    // 二、失败停在哪一步
    // ========================================================================

    @Test
    @Timeout(120)
    @DisplayName("★ 第 3 步（topologies）失败 ⇒ 进度停在它上面、说清是哪一步，不给「99% 卡住」")
    fun `failure stops at the failing step`(
        @TempDir dir: Path,
    ) {
        val mock = startSampleMock()
        val runtime = assembleForRealRun(dir, mock.hostKeyFingerprint)
        // 第 3 次取数抛异常 ⇒ 引擎的 SnapshotUnavailableException(step=TOPOLOGIES)
        val trigger =
            InspectionTrigger(
                config = runtime.config,
                runtimeProvider = { runtime },
                env = emptyMap(),
                minIntervalOverride = 0,
                clock = Clock.systemUTC(),
                transportFactoryOverride = { profile, credential, _ ->
                    object : NetconfTransport {
                        private val n = AtomicInteger(0)
                        private val real =
                            CheckRunCommand.buildTransport(
                                profile.copy(host = mock.host, port = mock.port),
                                credential,
                                HostKeyPolicy.Fingerprints(setOf(mock.hostKeyFingerprint)),
                            )
                        override val protocol: String get() = real.protocol

                        // 第 3 次取数抛 ⇒ 引擎转成 SnapshotUnavailableException(step=TOPOLOGIES)
                        override suspend fun rpc(request: Rpc): Reply {
                            if (n.incrementAndGet() == 3) throw IllegalStateException("topologies 取不到")
                            return real.rpc(request)
                        }

                        override fun close() = real.close()
                    }
                },
            )
        try {
            trigger.trigger("managed", human)
            val progress = awaitProgress(trigger, "managed", "终态") { it.terminal }
            assertEquals(JobState.FAILED, progress.state, "应当失败：$progress")
            // ⚠️ failedStep 现在是**阶段**（含哨兵那一步的可能），取数阶段与引擎步按 wire 同名
            assertEquals(InspectionPhase.TOPOLOGIES, progress.failedStep, "必须说清停在哪一步：$progress")
            assertEquals(SnapshotStep.TOPOLOGIES.wire, progress.failedStep?.wire, "wire 必须与引擎步一致")
            // ⚠️ 分母含哨兵那一步（本夹具无历史快照 ⇒ 哨兵跳过但**算走过**）：
            //    分子 = 哨兵 1 + 前两步取数 2 = 3，失败的第 3 步取数**不计入**。
            assertEquals(
                3,
                progress.doneSteps,
                "分子应停在**失败那一步之前**（哨兵 + 前两步取数成功、第三步失败）：$progress",
            )
            assertNotNull(progress.message, "要有人话原因：$progress")
            assertTrue(
                !progress.message!!.contains("99"),
                "不得给一个「看起来快好了」的假进度：${progress.message}",
            )
        } finally {
            mock.close()
            runtime.close()
        }
    }

    // ========================================================================
    // 二之二、路由（纯读、立刻返回）
    // ========================================================================

    @Test
    @Timeout(120)
    @DisplayName("★ 路由：没在跑 ⇒ 404 no_progress（**不是**停在 0% 的假进度条）；有进度 ⇒ 200 + 逐字形状")
    fun `progress route is pure read and explicit about nothing running`(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        val human = tokenOf(runtime.config.web.authFile, "human")
        try {
            // ① 没触发过 ⇒ 404 no_progress
            val none = get(port, "${InspectionProgressRoutes.PATH_INSPECTION_PROGRESS}?device=managed", human)
            assertEquals(404, none.statusCode(), "没在跑必须明确说「没有在跑」：${none.body()}")
            assertTrue(none.body().contains("no_progress"), none.body())
            assertTrue(none.body().contains("0%"), "错误信息要写明「这不是 0% 进度」：${none.body()}")

            // ② 缺少 device ⇒ 400
            val noDevice = get(port, InspectionProgressRoutes.PATH_INSPECTION_PROGRESS, human)
            assertEquals(400, noDevice.statusCode(), noDevice.body())
            assertTrue(noDevice.body().contains("bad_request"), noDevice.body())

            // ③ 有进度 ⇒ 200 + 逐字形状（这里直接写库，避免再跑一遍真设备）
            val trigger = InspectionTrigger(runtime.config, { runtime }, emptyMap())
            trigger.progress.begin("managed", java.time.Instant.parse("2026-10-12T10:00:00Z"))
            trigger.progress.step("managed", SnapshotStep.COMPONENTS, StepPhase.STARTED, java.time.Instant.now())
            trigger.progress.step("managed", SnapshotStep.COMPONENTS, StepPhase.FINISHED, java.time.Instant.now())
            // ⚠️ 路由只能在 `start()` **之前**注册 ⇒ 这里另起一个服务端来验形状
            //    （runtime 那个面已经启动，不能再往上挂路由 —— 那正是 register 的 fail-closed 纪律）
            val server =
                com.oecm.host.web.HttpApiServer(
                    requestedPort = 0,
                    verifier =
                        com.oecm.host.web.ApiTokenFile
                            .loadOrCreate(runtime.config.web.authFile)
                            .verifier(),
                    audit =
                        com.oecm.host.web
                            .ApiAccessAudit(runtime.audit, Clock.systemUTC()),
                )
            InspectionProgressRoutes.register(server, trigger)
            val port2 = server.start()
            try {
                val res = get(port2, "${InspectionProgressRoutes.PATH_INSPECTION_PROGRESS}?device=managed", human)
                assertEquals(200, res.statusCode(), res.body())
                assertTrue(res.body().contains("\"state\":\"RUNNING\""), res.body())
                assertTrue(res.body().contains("\"doneSteps\":1"), res.body())
                assertTrue(res.body().contains("\"totalSteps\":5"), res.body())
                // ★ 哨兵那一步的结局在进度里：本用例没走到哨兵 ⇒ null（不是伪造的 ran/skipped）
                assertTrue(res.body().contains("\"sentry\":null"), res.body())
                assertTrue(res.body().contains("\"startedAt\":\""), res.body())
                assertTrue(res.body().contains("\"finishedAt\":null"), res.body())
                assertTrue(res.body().contains("\"failedStep\":null"), res.body())
            } finally {
                server.close()
            }
        } finally {
            runtime.close()
        }
    }

    private fun tokenOf(
        authFile: Path,
        source: String,
    ): String =
        java.nio.file.Files
            .readAllLines(authFile)
            .first { it.isNotBlank() && !it.startsWith("#") && it.trim().endsWith(source) }
            .trim()
            .split(Regex("\\s+"))[0]

    private fun get(
        port: Int,
        path: String,
        token: String,
    ): java.net.http.HttpResponse<String> =
        java.net.http.HttpClient.newHttpClient().send(
            java.net.http.HttpRequest
                .newBuilder(java.net.URI("http://127.0.0.1:$port$path"))
                .header("Authorization", "Bearer $token")
                .GET()
                .build(),
            java.net.http.HttpResponse.BodyHandlers
                .ofString(),
        )

    // ========================================================================
    // 三、单调性（存储保证，不是调用方自觉）
    // ========================================================================

    @Test
    @DisplayName("★★ 单调：乱序/重复的事件不得让分子后退；终态不被迟到事件改写")
    fun `progress is monotonic and terminal is sticky`() {
        val store = InspectionProgressStore()
        val t0 = java.time.Instant.parse("2026-10-12T10:00:00Z")
        store.begin("dev", t0)
        assertEquals(0, store.get("dev")!!.doneSteps)
        assertEquals(InspectionPhase.entries.size, store.get("dev")!!.totalSteps, "分母来自阶段枚举（哨兵 + 4 步取数）")
        assertEquals(5, store.get("dev")!!.totalSteps, "★ 钉住 5：以后加阶段必须同步改这里与面板文案")

        store.step("dev", SnapshotStep.COMPONENTS, StepPhase.STARTED, t0)
        store.step("dev", SnapshotStep.COMPONENTS, StepPhase.FINISHED, t0)
        assertEquals(1, store.get("dev")!!.doneSteps)
        // 迟到的重复事件（真实会发生：重连后回调可能重复）不得让它后退
        store.step("dev", SnapshotStep.COMPONENTS, StepPhase.FINISHED, t0)
        assertEquals(1, store.get("dev")!!.doneSteps, "重复事件不得改变已完成的步数")

        store.finish("dev", JobState.SUCCESS, t0, message = "ok")
        val terminal = store.get("dev")!!
        assertEquals(JobState.SUCCESS, terminal.state)
        assertEquals(terminal.totalSteps, terminal.doneSteps, "成功收敛到满格")
        // 终态之后再来的事件一律忽略
        store.step("dev", SnapshotStep.ALARMS, StepPhase.STARTED, t0)
        assertEquals(terminal, store.get("dev"), "终态必须「粘住」，不被迟到事件改写")
        store.finish("dev", JobState.FAILED, t0)
        assertEquals(JobState.SUCCESS, store.get("dev")!!.state, "已收敛的终态不得被改写")
    }

    @Test
    @DisplayName("★ 认不出来路的 RPC 不计数（宁可进度不动，也不要假的分子）")
    fun `unknown rpc labels do not count`() {
        val store = InspectionProgressStore()
        val t0 = java.time.Instant.parse("2026-10-12T10:00:00Z")
        store.begin("dev", t0)
        val counting = AtomicInteger(0)
        val reporting =
            ProgressReportingTransport(
                object : NetconfTransport {
                    override val protocol: String = "x"

                    override suspend fun rpc(request: Rpc): Reply = Reply(xml = "<rpc-reply/>", elapsedMillis = 1)

                    override fun close() = Unit
                },
                onStep = { _, _ -> counting.incrementAndGet() },
            )

        kotlinx.coroutines.runBlocking {
            reporting.rpc(Rpc("<rpc/>", "not-a-snapshot-step"))
            assertEquals(0, counting.get(), "非取数步的 RPC 不得产生进度事件")
            reporting.rpc(
                Rpc(
                    "<rpc/>",
                    com.oecm.engine.InspectionFilters
                        .of(SnapshotStep.ALARMS)
                        .label,
                ),
            )
            assertEquals(2, counting.get(), "取数步的一次 RPC 产生 STARTED + FINISHED 两个事件")
        }
    }

    @Test
    @DisplayName("★★ 单条 RPC 超过阈值 ⇒ 判卡死并抛出（取数步没有中间进度，只能按墙钟兜底）")
    fun `slow rpc is judged stalled`() {
        var nanos = 0L
        val reporting =
            ProgressReportingTransport(
                delegate =
                    object : NetconfTransport {
                        override val protocol: String = "x"

                        override suspend fun rpc(request: Rpc): Reply {
                            // 模拟"这条 RPC 花了 91 秒才回来"
                            nanos += 91_000L * 1_000_000
                            return Reply(xml = "<rpc-reply/>", elapsedMillis = 91_000)
                        }

                        override fun close() = Unit
                    },
                onStep = { _, _ -> },
                stallTimeoutRpcMs = 90_000,
                nowNanos = { nanos },
            )
        val ex =
            org.junit.jupiter.api.assertThrows<InspectionStalledException> {
                kotlinx.coroutines.runBlocking {
                    reporting.rpc(
                        Rpc(
                            "<rpc/>",
                            com.oecm.engine.InspectionFilters
                                .of(SnapshotStep.COMPONENTS)
                                .label,
                        ),
                    )
                }
            }
        // 消息必须具体到能定位：哪一步、哪条 RPC、耗时、阈值，以及"设备侧可能仍在处理"
        assertTrue(ex.message!!.contains("components"), ex.message)
        assertTrue(ex.message!!.contains("91000ms"), ex.message)
        assertTrue(ex.message!!.contains("阈值 90000ms"), ex.message)
        assertTrue(ex.message!!.contains("可能仍在处理"), ex.message)
        assertTrue(ex.message!!.contains("不是终态"), ex.message)
    }

    @Test
    @DisplayName("★ 取数 4 步的步名与顺序照抄引擎的 SnapshotStep；阶段表 = 哨兵 + 这 4 步（分母钉住 5）")
    fun `step names come from the engine enum`() {
        val expected = listOf("components", "links", "topologies", "alarms")
        assertEquals(expected, SnapshotStep.entries.map { it.wire }, "步名/顺序必须与引擎一致")
        val labels =
            SnapshotStep.entries.map {
                com.oecm.engine.InspectionFilters
                    .of(it)
                    .label
            }
        assertEquals(labels.size, labels.toSet().size, "4 步的 RPC 标签必须互不相同（否则进度会串步）")
        assertEquals(SnapshotStep.entries.size, 4, "取数步今天是 4；若数据源变化，取数步数自动跟着变")

        // ★★ 分母 = 阶段表的大小，且**哨兵排在最前**（它跑完才取快照）。
        //    这条是"加步骤却没改分母"的守卫：以后谁再加一个阶段，这里必须一起改。
        assertEquals(
            listOf("components", "sentry", "links", "topologies", "alarms"),
            InspectionPhase.entries.map { it.wire },
            "阶段表 = components → 哨兵（写）→ 其余三步取数（顺序即执行顺序）",
        )
        assertEquals(5, InspectionPhase.entries.size, "★ 分母钉住 5（面板按 doneSteps/totalSteps 画条）")
        // 取数阶段必须与引擎步一一对应（按 wire 对齐，不另造词）
        assertEquals(
            SnapshotStep.entries.map { it.wire },
            InspectionPhase.DATA_PHASES.map { it.wire },
            "取数阶段与引擎步必须同名同序",
        )
        assertFalse(expected.isEmpty())
    }
}
