/*
 * OECM — app (test)
 * 巡检**前置**的哨兵启动（`oecm.sentry.startOnInspection`，默认开）
 *
 * ============================================================================
 * 【这张网要防的五件事】
 *
 *  ① **哨兵在快照之前**、且 edit 与 commit 在**同一条会话**（跨会话会静默不生效）：
 *     断言"第一条 RPC 是 edit-config"、"哨兵那一条传输上恰好是 edit→confirmed→轮询→空 commit"、
 *     "取快照的传输上一条哨兵报文都没有"。只断言"edit 成功"是不够的：跨会话时它也成功。
 *  ② **关掉开关 ⇒ 零额外 RPC**（行为与没有该功能时一字不差）。
 *  ③ 口清单**只来自本轮 components**（t19）：没有"没有历史快照就跳过"这条路了
 *     （`no_snapshot` 已随旧设计一起删除，反向断言在 `firstRoundTriggersInsteadOfSkipping`）。
 *  ④ **调用方没有 device.manage ⇒ 跳过**（`no_capability`）：巡检被触发 ≠ 有权替审批去写。
 *  ⑤ **哨兵失败不得让整轮巡检失败**：in-use / 设备拒绝都只记一条，报告照出；
 *     #9 读到设备当前状态（TESTING）就落 PENDING_CONVERGENCE —— 如实反映，不掩盖。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.security.CredentialStore
import com.oecm.host.web.ApiCapability
import com.oecm.host.web.AuthenticatedCaller
import com.oecm.host.web.CallerSource
import com.oecm.plugin.Reply
import com.oecm.plugin.Rpc
import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.DeviceSnapshot
import com.oecm.southbound.parse.NetconfXmlParserImpl
import com.oecm.southbound.transport.NetconfTransport
import com.oecm.southbound.transport.netconf.NetconfRpcError
import com.oecm.southbound.transport.netconf.NetconfRpcErrorException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList

class InspectionSentryPreludeTest {
    @AfterEach
    fun cleanup() {
        runCatching { CredentialStore.clear() }
    }

    // ========================================================================
    // 假设备：按 `Rpc.label` 分派（哨兵用 get-subtree / edit-config-candidate / commit*，
    // 快照用 get-components-full 等 —— 两拨报文的 label 天然不重叠）
    // ========================================================================

    private class Script(
        private val samples: SampleSet,
    ) {
        /** `<edit-config>` 的结局：正常回 ok，或抛设备侧 rpc-error。 */
        var editFails: (() -> NetconfRpcErrorException)? = null

        /** 哨兵轮询的第 n 次（0 基）返回什么状态；越界后一律 NORMAL。 */
        var sentryStates: List<String> = listOf("TESTING", "NORMAL")

        /** 快照里的 components 报文（可替换成"某个口还在 TESTING"的版本）。 */
        var componentsXml: String = samples.getComponentsReply

        private var sentryPolls = 0

        fun answer(rpc: Rpc): Reply =
            when (rpc.label) {
                "edit-config-candidate" -> {
                    editFails?.let { throw it() }
                    ok()
                }

                "commit-confirmed", "commit" -> ok()

                "get-subtree" -> {
                    val state = sentryStates.getOrElse(sentryPolls) { "NORMAL" }
                    sentryPolls++
                    Reply(sentryPollXml(state))
                }

                "get-components-full" -> Reply(componentsXml)
                "get-cross-links" -> Reply(samples.getCrossLinksReply)
                "get-topologies" -> Reply(samples.getTopologiesReply)
                "get-alarms" -> Reply(samples.getAlarmsReply)

                else -> error("测试替身没料到的 RPC（label=${rpc.label}）：${rpc.xml.take(120)}")
            }

        private fun ok() = Reply("""<rpc-reply xmlns="urn:ietf:params:xml:ns:netconf:base:1.0"><ok/></rpc-reply>""")

        /**
         * 哨兵轮询回复：**全部**口 + 指定方向的状态。
         *
         * ⚠️ 必须给全量（真机对叶子值过滤的支持未确认，回复可能就是整棵子树）：
         *    只回一个口时，其余 271 个口会被判成"读不到"（UNKNOWN），
         *    于是终态汇总变成 UNKNOWN —— 那是**测试替身的错**，不是实现的错。
         */
        private fun sentryPollXml(state: String): String =
            samples.getComponentsReply
                .replace(
                    "<dir>out</dir><sentry-state>NORMAL</sentry-state>",
                    "<dir>out</dir><sentry-state>$state</sentry-state>",
                )
    }

    private class FakeTransport(
        private val script: Script,
        /** 这条传输是第几条（0 起）：全局事件序列里用来分辨"哪条会话先动"的。 */
        private val index: Int = -1,
        /** 全局事件序列（跨传输）：证明"先 components、再哨兵、再 links"的**真实**顺序。 */
        private val events: MutableList<Pair<Int, String>>? = null,
    ) : NetconfTransport {
        val rpcs: MutableList<Rpc> = CopyOnWriteArrayList()
        var closed: Int = 0

        override val protocol: String get() = "fake"

        override suspend fun rpc(request: Rpc): Reply {
            rpcs += request
            events?.add(index to request.label)
            return script.answer(request)
        }

        override fun close() {
            closed++
        }
    }

    private fun inUse(): NetconfRpcErrorException {
        val xml =
            """
<rpc-reply xmlns="urn:ietf:params:xml:ns:netconf:base:1.0">
  <rpc-error>
    <error-type>protocol</error-type>
    <error-tag>in-use</error-tag>
    <error-severity>error</error-severity>
    <error-app-tag>6890829</error-app-tag>
    <error-message xml:lang="en">The request requires a resource that already is in use</error-message>
  </rpc-error>
</rpc-reply>
            """.trimIndent()
        return NetconfRpcErrorException(
            messageId = 1,
            errors =
                listOf(
                    NetconfRpcError(
                        "protocol",
                        "in-use",
                        "error",
                        "The request requires a resource that already is in use",
                        null,
                    ),
                ),
            replyXml = xml,
        )
    }

    private fun rejected(): NetconfRpcErrorException =
        NetconfRpcErrorException(
            messageId = 1,
            errors = listOf(NetconfRpcError("application", "operation-failed", "error", "operation failed", null)),
            replyXml =
                """<rpc-reply xmlns="urn:ietf:params:xml:ns:netconf:base:1.0"><rpc-error>""" +
                    """<error-tag>operation-failed</error-tag></rpc-error></rpc-reply>""",
        )

    // ========================================================================
    // 夹具
    // ========================================================================

    private inner class Fixture(
        dir: Path,
        /** 是否把 #9 打开（只有"#9 如实显示"那条用例需要）。 */
        private val enableCheck9: Boolean = false,
        /** 额外的配置键（如 `oecm.sentry.startOnInspection=false`）。 */
        private val extraKeys: List<String> = emptyList(),
    ) {
        val samples: SampleSet = SampleSet.fromClasspath()
        val script = Script(samples)
        val transports: MutableList<FakeTransport> = CopyOnWriteArrayList()

        /** 全局事件序列（跨会话）：`(传输序号, RPC label)`。 */
        val events: MutableList<Pair<Int, String>> = CopyOnWriteArrayList()
        val outLines: MutableList<String> = CopyOnWriteArrayList()
        val errLines: MutableList<String> = CopyOnWriteArrayList()
        val clock: Clock = Clock.fixed(Instant.parse("2026-10-23T09:00:00Z"), ZoneOffset.UTC)

        val runtime: AppRuntime

        init {
            val plugins = dir.resolve("plugins").also { Files.createDirectories(it) }
            CheckFixtures.installAllPlugins(plugins)
            // 设备：有信任锚 + 有凭据（准入闸要过）。传输是假的，故 host/port 不参与连接。
            DeviceFixtures.seedWithCredential(
                dir,
                "DEV-1",
                host = "10.1.2.3",
                port = 830,
                fingerprint = "SHA256:anchor",
            )
            val checksYaml =
                CheckFixtures.writeChecksYaml(dir) { text ->
                    // 只有 #9 的用例才把它打开（默认 enabled: false 是产品口径）
                    if (enableCheck9) {
                        text.replace(
                            "  - id: \"9\"\n    name: 哨兵检测状态\n    enabled: false\n",
                            "  - id: \"9\"\n    name: 哨兵检测状态\n    enabled: true\n",
                        )
                    } else {
                        text
                    }
                }
            val cfg = dir.resolve("app.properties")
            Files.writeString(
                cfg,
                (
                    listOf(
                        "oecm.plugins.dir=${plugins.asPropsValue()}",
                        "oecm.checks.config=${checksYaml.asPropsValue()}",
                    ) + extraKeys
                ).joinToString("\n") + "\n",
            )
            runtime =
                AppRuntime.assemble(
                    AppConfigLoader.load(configPath = cfg, env = emptyMap()),
                    AssemblyOverrides(startWatcher = false, discoverPlugins = true, env = emptyMap(), clock = clock),
                )
        }

        /**
         * 把一份快照放进缓存。
         *
         * ⚠️ t19 起它**不再**是巡检的口清单来源（口清单来自本轮 components）：
         *    只用于验证"手动触发那条路由仍靠最近一份快照推导端口"。
         */
        fun seedSnapshot(componentsXml: String = samples.getComponentsReply) {
            val parsed = NetconfXmlParserImpl().parseComponents(componentsXml)
            runtime.snapshotCache.put(
                DeviceSnapshot(
                    deviceRef = DeviceRef("DEV-1"),
                    takenAt = Instant.now(clock),
                    components = parsed.components,
                    opticalPorts = parsed.opticalPorts,
                    crossLinks = emptyList(),
                    alarms = emptyList(),
                ),
            )
        }

        /** 真实进度库（接法与 `InspectionTrigger` 一致：哨兵开始/结束都落进去）。 */
        val progress = InspectionProgressStore()

        fun inspect(caller: AuthenticatedCaller? = null): InspectionOutcome {
            progress.begin("DEV-1", Instant.now(clock), InspectionPhase.entries.size)
            val outcome = inspectRaw(caller)
            progress.finish("DEV-1", com.oecm.host.schedule.JobState.SUCCESS, Instant.now(clock))
            return outcome
        }

        private fun inspectRaw(caller: AuthenticatedCaller?): InspectionOutcome =
            InspectionRunner.inspect(
                config = runtime.config,
                runtime = runtime,
                deviceId = "DEV-1",
                useMockDevice = false,
                env = emptyMap(),
                out = { outLines += it },
                err = { errLines += it },
                clock = clock,
                transportFactory = { _, _, _ ->
                    FakeTransport(script, transports.size, events).also { transports += it }
                },
                catalog = runtime.deviceCatalog,
                caller = caller,
                // ★ 与 InspectionTrigger 的接法**同一份**：哨兵开始/结束都落进进度库
                onSentryStart = { progress.sentryStarted("DEV-1", Instant.now(clock)) },
                onSentry = { r -> progress.sentryFinished("DEV-1", Instant.now(clock), SentryProgress.of(r)) },
                // ★ 检测进行中的进度（第二根进度条）：与 InspectionTrigger 同一份接线
                onSentryProgress = { pr -> progress.sentryProgress("DEV-1", Instant.now(clock), pr) },
            )

        fun sentryProgress(): SentryProgress? = progress.get("DEV-1")?.sentry

        /** 上一次巡检产出的报告（#9 的来源标记要靠它断言）。 */
        fun reportOf(): com.oecm.engine.InspectionReport =
            requireNotNull(runtime.reportHub.byDevice("DEV-1")) { "还没有报告" }.report

        fun sentryAudit() = runtime.audit.snapshot().filter { it.action == InspectionSentry.ACTION }

        fun labelCounts(): Map<String, Int> =
            transports
                .flatMap { it.rpcs }
                .groupingBy { it.label }
                .eachCount()
    }

    private fun human() = AuthenticatedCaller("alice", CallerSource.HUMAN, ApiCapability.ceilingOf(CallerSource.HUMAN))

    private fun agent() = AuthenticatedCaller("bot", CallerSource.AGENT, ApiCapability.ceilingOf(CallerSource.AGENT))

    /** 建夹具（参数必须在装配前给到，故走构造函数）。 */
    private fun fixtureOf(
        dir: Path,
        enableCheck9: Boolean = false,
        extraKeys: List<String> = emptyList(),
    ): Fixture = Fixture(dir, enableCheck9 = enableCheck9, extraKeys = extraKeys)

    // ========================================================================
    // ① 开关打开 + 有历史快照 ⇒ 巡检前发生 sentry edit+commit（同会话、顺序在快照之前）
    // ========================================================================

    @Test
    @DisplayName("★★ t19 顺序：components（读）→ 哨兵（写）→ links/topologies/alarms；口清单来自本轮 components")
    fun componentsThenSentryThenRest(
        @TempDir dir: Path,
    ) {
        fixtureOf(dir).let { f ->
            // ⚠️ 刻意**不** seedSnapshot：口清单必须来自本轮 components（旧快照在这里是空的）
            val outcome = f.inspect(human())
            assertTrue(outcome is InspectionOutcome.Reported, "巡检应产出报告：$outcome\n${f.errLines.joinToString("\n")}")

            // ---- 两条传输：取快照那条（已取完 components）+ 哨兵那条（短会话）----
            assertEquals(
                2,
                f.transports.size,
                "快照一条会话 + 哨兵一条会话；实际 ${f.transports.map { t ->
                    t.rpcs.map { it.label }
                }}",
            )
            val snapshot = f.transports[0]
            val sentry = f.transports[1]

            // ---- ★ 真实顺序（跨会话的全局事件序列）----
            val labels = f.events.map { it.second }
            val iComponents = labels.indexOf("get-components-full")
            val iEdit = labels.indexOf("edit-config-candidate")
            val iLinks = labels.indexOf("get-cross-links")
            val iTopo = labels.indexOf("get-topologies")
            val iAlarms = labels.indexOf("get-alarms")
            assertTrue(iComponents == 0, "第一条 RPC 必须是 components（本轮自己取）：$labels")
            assertTrue(iEdit > iComponents, "哨兵必须在 components **之后**（口清单来自本轮）：$labels")
            assertTrue(iLinks > iEdit, "links 必须在哨兵之后（那一刻哨兵已经写完）：$labels")
            assertTrue(iTopo > iLinks && iAlarms > iTopo, "三段取数的顺序必须是 links→topologies→alarms：$labels")

            // ---- 哨兵那条会话：edit → confirmed → 轮询 → 空 commit ----
            val sentryLabels = sentry.rpcs.map { it.label }
            assertTrue(sentryLabels.size >= 4, "哨兵那条会话至少 4 条报文（edit/confirmed/poll/commit）：$sentryLabels")
            assertEquals("edit-config-candidate", sentryLabels.first(), "第一条必须是 edit：$sentryLabels")
            assertEquals("commit-confirmed", sentryLabels[1], "edit 之后立刻是 confirmed-commit：$sentryLabels")
            assertEquals("commit", sentryLabels.last(), "最后一条必须是空 commit（显式确认）：$sentryLabels")
            assertTrue(
                sentryLabels.subList(2, sentryLabels.size - 1).all { it == "get-subtree" },
                "中间只能是轮询 get（不是逐口 get、也不是别的写）：$sentryLabels",
            )
            assertEquals(1, sentry.closed, "哨兵那条会话必须关闭（短会话，不泄漏 SSH）")

            // ---- 口清单来自**本轮** components：触发报文里的口 = 本轮解析出的能力口 ----
            val parsed = NetconfXmlParserImpl().parseComponents(f.samples.getComponentsReply)
            val expectedPorts =
                SentryPorts.capablePorts(
                    DeviceSnapshot(
                        deviceRef = DeviceRef("DEV-1"),
                        takenAt = Instant.now(f.clock),
                        components = parsed.components,
                        opticalPorts = parsed.opticalPorts,
                        crossLinks = emptyList(),
                        alarms = emptyList(),
                    ),
                )
            assertTrue(expectedPorts.isNotEmpty(), "夹具前提：本轮 components 里应有能力口")
            val edit = sentry.rpcs[0].xml
            expectedPorts.forEach { port ->
                assertTrue(edit.contains("<name>$port</name>"), "能力口 $port 必须出现在触发报文里：$edit")
            }

            // ---- 轮询用**一个**过滤 get 读全部口（§4.8 禁止逐口 RPC）----
            // ⚠️ 过滤器形态在 2026-10-26 按真机实测改过：**不再带口名单**。
            //    真机 272 口实测：带 272 个 <component><name> 的子树过滤要 ~56s，
            //    只选 components 整棵只要 ~4s（客户端本来就从回复里按名字取值）。
            //    ⇒ 本断言保留原意（一次 get、绝不逐口），但不再要求"带全部口名"。
            val poll = sentry.rpcs.first { it.label == "get-subtree" }.xml
            assertEquals(1, Regex("<get>").findAll(poll).count(), "一次轮询只许发一个 <get>：$poll")
            assertTrue(
                poll.contains("""<components xmlns="http://openconfig.net/yang/platform"/>"""),
                "轮询过滤器应只选 components 整棵子树（真机带上 272 个口名会慢 14 倍）：$poll",
            )
            assertEquals(0, Regex("<component>").findAll(poll).count(), "轮询过滤器不得逐口列举：$poll")

            // ---- 触发报文形态：candidate + 逐层命名空间 + START ----
            assertTrue(edit.contains("<target><candidate/></target>"), "只许写 candidate：$edit")
            assertTrue(
                edit.contains("""<optical-port xmlns="http://openconfig.net/yang/transport-line-common">"""),
                edit,
            )
            assertTrue(
                edit.contains("""<sentry-config xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface">"""),
                edit,
            )
            assertTrue(edit.contains("<sentry-state>START</sentry-state>"), edit)

            // ---- 审计：一条 device.sentry.start，标了 triggeredBy=inspection ----
            val rec = f.sentryAudit().single()
            assertEquals("ok", rec.result, rec.toString())
            assertEquals("inspection", rec.detail["triggeredBy"])
            assertEquals("out", rec.detail["dirs"])
            assertEquals("NORMAL", rec.detail["terminal_state"])
            assertEquals("true", rec.detail["seen_testing"], "轮询第一次读到 TESTING ⇒ seen_testing=true")
            assertTrue(rec.detail["ports"]!!.toInt() > 0, "审计只记口数：${rec.detail}")

            // ---- 输出里有一行如实交代 ----
            assertTrue(
                f.outLines.any { it.contains("本轮哨兵已执行") },
                "巡检输出要有一行说明（与进度/触发消息同一句话）：${f.outLines}",
            )
        }
    }

    @Test
    @DisplayName("★★ [t19] 口清单只来自本轮 components（旧快照里的口**不**参与）")
    fun portListComesFromThisRoundComponentsOnly(
        @TempDir dir: Path,
    ) {
        fixtureOf(dir).let { f ->
            // 往缓存里塞一份"**另一个**口"的快照：若实现还在用旧快照定口清单，这里会露馅
            f.seedSnapshot(
                f.samples.getComponentsReply.replace("<name>PORT-1-1-1</name>", "<name>PORT-OLD-9-9-9</name>"),
            )
            assertTrue(f.inspect(human()) is InspectionOutcome.Reported)

            val edit =
                f.transports[1]
                    .rpcs
                    .first { it.label == "edit-config-candidate" }
                    .xml
            assertFalse(
                edit.contains("PORT-OLD-9-9-9"),
                "★ 旧快照里的口**不得**被写：本轮的 components 才是口清单的唯一来源：$edit",
            )
            assertFalse(
                f.transports[0]
                    .rpcs
                    .first()
                    .xml
                    .contains("PORT-OLD"),
                "快照会话的 components 报文来自设备本轮回复（不是缓存）",
            )
        }
    }

    // ========================================================================
    // ② 开关关闭 ⇒ 零哨兵 RPC
    // ========================================================================

    @Test
    @DisplayName("★★ 关（oecm.sentry.startOnInspection=false）⇒ 零哨兵 RPC，行为与没有该功能时一字不差")
    fun switchOffMeansZeroSentryRpcs(
        @TempDir dir: Path,
    ) {
        fixtureOf(dir, extraKeys = listOf("oecm.sentry.startOnInspection=false")).let { f ->
            f.seedSnapshot()

            val outcome = f.inspect(human())
            assertTrue(outcome is InspectionOutcome.Reported, "巡检照常出报告")

            assertEquals(1, f.transports.size, "只有取快照那一条会话")
            val counts = f.labelCounts()
            listOf("edit-config-candidate", "commit-confirmed", "get-subtree", "commit").forEach { label ->
                assertFalse(counts.containsKey(label), "关掉开关后不许出现 $label：$counts")
            }
            val rec = f.sentryAudit().single()
            assertEquals("skipped:disabled", rec.result)
            assertTrue(
                f.outLines.any { it.contains("本轮哨兵未执行") && it.contains("关掉了") },
                "输出要用事实说清为什么没跑（不是把机读码丢给人看）：${f.outLines}",
            )
        }
    }

    // ========================================================================
    // ③ t19：**没有**"没有历史快照就跳过"这条路了（反向断言）
    // ========================================================================

    @Test
    @DisplayName("★★ [t19] 进程启动后的第一轮也会真的触发哨兵：no_snapshot 这个跳过原因已不存在")
    fun firstRoundTriggersInsteadOfSkipping(
        @TempDir dir: Path,
    ) {
        fixtureOf(dir).let { f ->
            // 故意不 seedSnapshot()：旧设计在这里会跳过哨兵（no_snapshot）
            val outcome = f.inspect(human())
            assertTrue(outcome is InspectionOutcome.Reported, "巡检照常出报告")

            // ★ 反向断言：`no_snapshot` 这个原因**不存在**了（不是"恰好没走到"）
            assertEquals(
                InspectionSentry.Skip.entries
                    .map { it.wire }
                    .sorted(),
                listOf("disabled", "in_use", "no_capability", "no_sentry_ports"),
                "跳过原因闭集里不许再有 no_snapshot（口清单已改为来自本轮 components）",
            )
            val rec = f.sentryAudit().single()
            assertNotEquals("skipped:no_snapshot", rec.result, "不许再出现 no_snapshot：$rec")
            assertEquals("ok", rec.result, "第一轮就该真的写下去：$rec")
            assertTrue(
                f.outLines.none { it.contains("还没有历史快照") },
                "文案里也不许再出现'没有历史快照'：${f.outLines}",
            )
            assertEquals(2, f.transports.size, "哨兵那条会话必须真的建立（快照 + 哨兵）")
        }
    }

    @Test
    @DisplayName("★ [t19] 本轮 components 里**没有任何带 sentry-config 的口** ⇒ 记 no_sentry_ports（该设备可能没有哨兵能力）")
    fun noSentryPortsInThisRoundSkips(
        @TempDir dir: Path,
    ) {
        fixtureOf(dir).let { f ->
            // 本轮设备回的 components 是空的（合法回复，只是没有任何口）
            f.script.componentsXml =
                """<rpc-reply xmlns="urn:ietf:params:xml:ns:netconf:base:1.0">""" +
                """<data><components xmlns="http://openconfig.net/yang/platform"/></data></rpc-reply>"""

            val outcome = f.inspect(human())
            assertTrue(outcome is InspectionOutcome.Reported)
            assertEquals(1, f.transports.size, "没有能力口 ⇒ 不建哨兵会话")
            assertEquals("skipped:no_sentry_ports", f.sentryAudit().single().result)
            assertTrue(
                f.outLines.any { it.contains("本轮哨兵未执行") && it.contains("没有任何带哨兵配置的口") },
                "输出要说清'该设备没有能力口'这个事实：${f.outLines}",
            )
        }
    }

    // ========================================================================
    // ④ 调用方没有 device.manage ⇒ no_capability
    // ========================================================================

    @Test
    @DisplayName("★★ 调用方只有 inspection.* 能力（Agent 上限）⇒ 跳过并记 no_capability；绝不替审批去写")
    fun noWriteCapabilitySkips(
        @TempDir dir: Path,
    ) {
        fixtureOf(dir).let { f ->
            val bot = agent()
            assertFalse(
                ApiCapability.DEVICE_MANAGE in bot.capabilities,
                "前提：Agent 令牌的能力上限里没有 device.manage（这是本用例要证的那条界线）",
            )

            val outcome = f.inspect(bot)

            assertTrue(outcome is InspectionOutcome.Reported)
            assertEquals(1, f.transports.size, "没有写权限 ⇒ 一次设备都不碰（连哨兵那一步都不建链）")
            assertEquals("skipped:no_capability", f.sentryAudit().single().result)
            assertTrue(
                f.outLines.any { it.contains("本轮哨兵未执行") && it.contains("没有设备管理权限") },
                "输出要说清'没有写权限'这个事实：${f.outLines}",
            )
        }
    }

    // ========================================================================
    // ⑤ 哨兵失败（in-use / 设备拒绝）⇒ 巡检仍然产出报告；#9 如实显示
    // ========================================================================

    @Test
    @DisplayName("★★ in-use（上一轮还在跑）⇒ 记 skipped:in_use 且不等它；巡检照出报告，#9 读到 TESTING 就落 PENDING_CONVERGENCE")
    fun inUseDoesNotFailTheInspectionAndCheck9TellsTheTruth(
        @TempDir dir: Path,
    ) {
        fixtureOf(dir, enableCheck9 = true).let { f ->
            f.seedSnapshot()
            f.script.editFails = { inUse() }
            // 快照里所有口都还在 TESTING（上一轮哨兵没落定）⇒ #9 必须如实落 PENDING_CONVERGENCE
            f.script.componentsXml =
                f.samples.getComponentsReply
                    .replace(
                        "<dir>out</dir><sentry-state>NORMAL</sentry-state>",
                        "<dir>out</dir><sentry-state>TESTING</sentry-state>",
                    )

            val outcome = f.inspect(human())
            assertTrue(outcome is InspectionOutcome.Reported, "★ 哨兵 in-use 不得让整轮巡检失败：$outcome")
            val report = (outcome as InspectionOutcome.Reported).report

            // 审计：in-use 是独立一档（不是失败）
            assertEquals("skipped:in_use", f.sentryAudit().single().result)
            // 哨兵那条会话只发了 edit（没有 confirmed commit、没有轮询、没有空 commit）
            // ⚠️ t19：快照会话（transports[0]）现在**先**取 components，故哨兵是第二条传输。
            val sentrySession = f.transports.first { t -> t.rpcs.any { it.label == "edit-config-candidate" } }
            assertEquals(
                listOf("edit-config-candidate"),
                sentrySession.rpcs.map { it.label },
                "in-use 之后不许继续下发",
            )

            // #9 的结论：**在范围内的口**每一条都必须是 PENDING_CONVERGENCE（不是 FAIL、不是 PASS）。
            // ⚠️ 范围外的口是 SKIPPED_ROLE（§2-9 的 where.port_role 只含 BUSINESS）——
            //    那不是"判了"，与本用例要证的"不掩盖 TESTING"无关，故从断言里排除。
            val nine = report.reports.first { it.checkId == "9" }
            val judged = nine.results.filter { it.status != CheckStatus.SKIPPED_ROLE }
            assertTrue(judged.isNotEmpty(), "#9 应当对范围内的口给出结论：${nine.results.size}")
            judged.forEach { r ->
                assertEquals(
                    CheckStatus.PENDING_CONVERGENCE,
                    r.status,
                    "${r.subject} 在快照里仍是 TESTING ⇒ #9 只能说「测试进行中」：${r.detail}",
                )
            }
            // 具体的业务口也要在场（避免"一条结论都没有"也能过）
            assertTrue(
                judged.any { it.subject == "PORT-1-1-1" },
                "PORT-1-1-1 是业务口，应当被判：${judged.map { it.subject }}",
            )
        }
    }

    @Test
    @DisplayName("★★ 设备拒绝（operation-failed）⇒ 记 failed:device_rejected；巡检仍产出报告（不因前置失败而整轮失败）")
    fun deviceRejectionDoesNotFailTheInspection(
        @TempDir dir: Path,
    ) {
        fixtureOf(dir).let { f ->
            f.script.editFails = { rejected() }

            val outcome = f.inspect(human())

            assertTrue(outcome is InspectionOutcome.Reported, "前置哨兵被拒 ⇒ 巡检照常出报告：$outcome")
            assertEquals("failed:device_rejected", f.sentryAudit().single().result)
            assertTrue(f.transports[0].rpcs.isNotEmpty(), "快照那条会话仍要跑（4 个取数 RPC）")
        }
    }

    // ========================================================================
    // ⑥ 命令行（caller = null）也要跑前置哨兵 —— "触发巡检就触发哨兵"对 CLI 同样成立
    // ========================================================================

    @Test
    @DisplayName("★ 命令行触发（caller=null）也要跑前置哨兵：运维本地 shell 不存在令牌能力那层")
    fun cliTriggerAlsoStartsSentry(
        @TempDir dir: Path,
    ) {
        fixtureOf(dir).let { f ->

            val outcome = f.inspect(caller = null)

            assertTrue(outcome is InspectionOutcome.Reported)
            assertEquals(2, f.transports.size, "CLI 也要有哨兵那一条会话")
            assertEquals("ok", f.sentryAudit().single().result)
        }
    }

    // ========================================================================
    // ⑥.5 结构：口清单的**规则只有一处**（两处各写一份必然分叉）
    // ========================================================================

    @Test
    @DisplayName("★★ [t19] #9 的结果带结构化来源：本轮触发后轮询 ⇒ source=post_trigger；没触犯 ⇒ source=snapshot")
    fun checkNineCarriesStructuredSource(
        @TempDir dir: Path,
    ) {
        // ① human（有写权限）⇒ 本轮真的触发 ⇒ #9 的每条判定都标 post_trigger
        fixtureOf(dir, enableCheck9 = true).let { f ->
            assertTrue(f.inspect(human()) is InspectionOutcome.Reported)
            val nine = f.reportOf().reports.first { it.checkId == "9" }
            val judged = nine.results.filter { it.status != CheckStatus.SKIPPED_ROLE }
            assertTrue(judged.isNotEmpty(), "#9 应有判定结果")
            assertTrue(
                judged.all { it.source == "post_trigger" },
                "本轮触发过 ⇒ 每条判定都必须标 post_trigger（不是看文案，是看字段）：" +
                    judged.map { it.subject to it.source },
            )
            assertTrue(
                judged.first().detail!!.contains("本口的终态取自触发后轮询"),
                "detail 也要说清来源：${judged.first().detail}",
            )
            assertTrue(
                judged.first().detail!!.contains("下发成功"),
                "来源摘要要能读出'本轮触发后轮询了几次、多久'：${judged.first().detail}",
            )
        }
        // ② agent（无 device.manage）⇒ 本轮**没**触发 ⇒ 每条判定标 snapshot（可能是设备遗留值）
        val dir2 = dir.resolve("agent").also { Files.createDirectories(it) }
        fixtureOf(dir2, enableCheck9 = true).let { f ->
            assertTrue(f.inspect(agent()) is InspectionOutcome.Reported)
            val nine = f.reportOf().reports.first { it.checkId == "9" }
            val judged = nine.results.filter { it.status != CheckStatus.SKIPPED_ROLE }
            assertTrue(judged.isNotEmpty(), "#9 应有判定结果")
            assertTrue(
                judged.all { it.source == "snapshot" },
                "本轮没触发 ⇒ 必须标 snapshot（'可能是设备遗留值'必须结构化地看得出来）：" +
                    judged.map { it.subject to it.source },
            )
            assertTrue(
                judged.first().detail!!.contains("本轮未触发哨兵"),
                "detail 也要写明'不是本轮检测结果'：${judged.first().detail}",
            )
        }
    }

    @Test
    @DisplayName("★★ 结构：只有 SnapshotCache.kt 定义「哪些口算哨兵能力口」；巡检用本轮 components、按钮用最近快照")
    fun derivationRuleLivesInExactlyOnePlace() {
        val root = repoRoot()
        // ① 规则的**唯一实现处**：全 app main 只有这一份在过滤 sentryConfig。
        //    （换句话：谁想再写一份"能力口"的过滤，这条会立刻红。）
        val ruleSites =
            TrackedSources
                .trackedKtSources(root, "/src/main/kotlin/")
                .filter { root.relativize(it).toString().startsWith("app") }
                .filter { Files.readString(it).contains("sentryConfig.isNotEmpty()") }
                .map { root.relativize(it).toString().replace('\\', '/') }
        assertEquals(
            listOf("app/src/main/kotlin/com/oecm/app/SnapshotCache.kt"),
            ruleSites,
            "「sentryConfig 非空即哨兵能力口」这条规则只允许写在 SnapshotCache.kt（SentryPorts.capablePorts）；" +
                "出现在别处就是第二份实现（分叉的开始）。实测=$ruleSites",
        )

        // ② 两个调用方都走**同一个**推导入口（不是各自读 cache 再自己过滤）。
        val prelude = Files.readString(root.resolve("app/src/main/kotlin/com/oecm/app/InspectionSentry.kt"))
        val route = Files.readString(root.resolve("app/src/main/kotlin/com/oecm/app/SentryStartRoutes.kt"))
        // ⚠️ t19：巡检**不再读缓存**——它把本轮刚取到的 components 交给同一条规则
        //    （`SentryPorts.capablePorts`，调用点在 InspectionRunner 的取数钩子里）；
        //    手动按钮那条路由没有"本轮 components"，只能看最近一份快照（fromSnapshot）。
        val runner = Files.readString(root.resolve("app/src/main/kotlin/com/oecm/app/InspectionRunner.kt"))
        assertTrue(
            runner.contains("SentryPorts.capablePorts("),
            "巡检必须调共用推导（SentryPorts.capablePorts，参数是本轮取到的偏快照）",
        )
        assertTrue(
            prelude.contains("capablePorts"),
            "巡检哨兵那一步必须**接收**调用方算好的口清单（自己不再推导）",
        )
        assertFalse(
            runner.contains("SentryPorts.fromSnapshot(") || prelude.contains("SentryPorts.fromSnapshot("),
            "★ t19：巡检不许再从**缓存**（上一轮快照）推导口清单——它必须用本轮 components",
        )
        assertTrue(
            route.contains("SentryPorts.fromSnapshot("),
            "按钮路由的 ports 缺省路径必须调共用推导（SentryPorts.fromSnapshot）",
        )
        // ③ 反向自证：两处都不许自己写那条过滤（提到字段名无妨，**实现**那条规则才有害）
        listOf(
            "InspectionSentry.kt" to prelude,
            "InspectionRunner.kt" to runner,
            "SentryStartRoutes.kt" to route,
        ).forEach { (name, text) ->
            assertFalse(
                text.contains("sentryConfig.isNotEmpty()"),
                "$name 不许自己实现「哨兵能力口」的过滤（那会与 SnapshotCache.kt 的规则分叉）",
            )
        }
    }

    /** 仓库根（与 `MarkerWhitelistScanTest` 同一条上溯规则：认 `settings.gradle.kts`）。 */
    private fun repoRoot(): Path {
        var p: Path? = Path.of("").toAbsolutePath()
        while (p != null) {
            if (Files.isRegularFile(p.resolve("settings.gradle.kts"))) return p
            p = p.parent
        }
        error("从 ${Path.of("").toAbsolutePath()} 上溯找不到仓库根（settings.gradle.kts）")
    }

    // ========================================================================
    // ⑧ ★★ 进度/触发消息里的哨兵阶段（t15）：结构化结果 + 分母 5 + 人话口径
    // ========================================================================

    @Test
    @DisplayName("★★ 进度：有快照 ⇒ sentry.state=ran，带 ports 个数/终态/轮询次数/耗时；分母 = 5 且成功收敛满格")
    fun progressCarriesRanResult(
        @TempDir dir: Path,
    ) {
        fixtureOf(dir).let { f ->
            // ⚠️ t19：口数来自**本轮** components（故意不 seedSnapshot）
            val parsed = NetconfXmlParserImpl().parseComponents(f.samples.getComponentsReply)
            val expectedPorts =
                SentryPorts
                    .capablePorts(
                        DeviceSnapshot(
                            deviceRef = DeviceRef("DEV-1"),
                            takenAt = Instant.now(f.clock),
                            components = parsed.components,
                            opticalPorts = parsed.opticalPorts,
                            crossLinks = emptyList(),
                            alarms = emptyList(),
                        ),
                    ).size

            assertTrue(f.inspect(human()) is InspectionOutcome.Reported)

            val p = f.progress.get("DEV-1")!!
            val sentry = p.sentry
            assertNotNull(sentry, "进度里必须有哨兵这一步的结果：$p")
            assertEquals(SentryProgress.State.RAN, sentry!!.state)
            assertEquals(expectedPorts, sentry.ports, "ports 是**个数**（不是口名清单）")
            assertEquals("NORMAL", sentry.terminalState, "终态取轮询汇总值")
            assertTrue(sentry.polls!! >= 1, "轮询次数要如实给：$sentry")
            assertTrue(sentry.elapsedMs!! >= 0, "耗时要有：$sentry")
            assertNull(sentry.reason, "ran 不该有 reason：$sentry")

            // ★ 分母 5（哨兵 + 4 步取数），成功收敛到满格
            assertEquals(5, p.totalSteps, "分母 = 哨兵 + 4 步取数")
            assertEquals(p.totalSteps, p.doneSteps, "成功必须满格：$p")
            assertTrue(InspectionPhase.SENTRY in p.finishedSteps, "哨兵这一步必须算走过：$p")

            // 进度 JSON：面板照着渲染的那一份
            val json = InspectionProgressRoutes.json(p)
            assertTrue(json.contains("\"sentry\":{\"state\":\"ran\""), json)
            assertTrue(json.contains("\"ports\":$expectedPorts"), json)
            assertTrue(json.contains("\"terminalState\":\"NORMAL\""), json)
            assertTrue(json.contains("\"totalSteps\":5"), json)
            // ★ 报告 JSON 里必须是**同一轮**的哨兵结局（与进度同一份，不是按设备 id 现查）
            val stored = f.runtime.reportHub.byDevice("DEV-1")
            assertNotNull(stored, "巡检成功应把报告放进 ReportHub")
            assertEquals(sentry, stored!!.sentry, "报告里那份哨兵结局必须与进度里的一致（同一轮）")
            val reportJson = WebApiRoutes.renderReportJson(stored)
            assertTrue(reportJson.contains("\"sentry\":{\"state\":\"ran\""), reportJson)

            // 人话里不许出现实现细节（缓存/类名/配置键名）
            val sentence = sentry.sentence()
            listOf("SnapshotCache", "InspectionSentry", "oecm.sentry").forEach {
                assertFalse(sentence.contains(it), "给人看的那句话不许出现实现细节「$it」：$sentence")
            }
        }
    }

    @Test
    @DisplayName("★★ 进度：第一轮（无历史快照）也是 sentry.state=ran；不再有 no_snapshot 这个原因")
    fun progressFirstRoundIsRan(
        @TempDir dir: Path,
    ) {
        fixtureOf(dir).let { f ->
            assertTrue(f.inspect(human()) is InspectionOutcome.Reported)

            val sentry = f.sentryProgress()
            assertEquals(SentryProgress.State.RAN, sentry?.state, "第一轮也必须真的触发：$sentry")
            assertNull(sentry?.reason, "ran 不该有 reason：$sentry")
            val json = InspectionProgressRoutes.json(f.progress.get("DEV-1")!!)
            assertFalse(json.contains("no_snapshot"), "进度 JSON 里不许再出现 no_snapshot：$json")
            assertTrue(
                sentry!!.sentence().contains("不是本轮检测结果").not(),
                "跑过就不该说'不是本轮结果'：${sentry.sentence()}",
            )
        }
    }

    @Test
    @DisplayName("★ 进度：无 device.manage ⇒ skipped/no_capability；开关关 ⇒ skipped/disabled 且零哨兵 RPC")
    fun progressCarriesNoCapabilityAndDisabled(
        @TempDir dir: Path,
    ) {
        fixtureOf(dir).let { f ->
            assertTrue(f.inspect(agent()) is InspectionOutcome.Reported)
            assertEquals(SentryProgress.State.SKIPPED, f.sentryProgress()?.state)
            assertEquals("no_capability", f.sentryProgress()?.reason)
            assertEquals(1, f.transports.size, "没有写权限 ⇒ 不建哨兵会话")
        }
        val dir2 = dir.resolve("off").also { Files.createDirectories(it) }
        fixtureOf(dir2, extraKeys = listOf("oecm.sentry.startOnInspection=false")).let { f ->
            assertTrue(f.inspect(human()) is InspectionOutcome.Reported)
            assertEquals(SentryProgress.State.SKIPPED, f.sentryProgress()?.state)
            assertEquals("disabled", f.sentryProgress()?.reason)
            assertEquals(1, f.transports.size, "开关关掉 ⇒ 零哨兵 RPC（只建快照那条会话）")
        }
    }

    @Test
    @DisplayName("★★ 触发消息里带同一句话（面板/审计只看得到 message）：含“本轮哨兵”与后果")
    fun triggerMessageCarriesSentrySentence(
        @TempDir dir: Path,
    ) {
        val f = fixtureOf(dir)
        try {
            // ⚠️ 用 `pipelineOverride` 跑**同一份** `InspectionRunner.inspect`（只是把传输换成替身）：
            //    生产默认的那条 pipeline 做的就是这件事（同样的 onSentryStart/onSentry 接线）。
            //    直接让默认 pipeline 去连 10.1.2.3 会卡在 SSH 超时上，测不到消息。
            lateinit var trigger: InspectionTrigger
            trigger =
                InspectionTrigger(
                    config = f.runtime.config,
                    runtimeProvider = { f.runtime },
                    env = emptyMap(),
                    minIntervalOverride = 0,
                    clock = f.clock,
                ) { caller, id, out, err ->
                    InspectionRunner.inspect(
                        config = f.runtime.config,
                        runtime = f.runtime,
                        deviceId = id,
                        useMockDevice = false,
                        env = emptyMap(),
                        out = out,
                        err = err,
                        clock = f.clock,
                        transportFactory = { _, _, _ -> FakeTransport(f.script).also { f.transports += it } },
                        catalog = f.runtime.deviceCatalog,
                        caller = caller,
                        onSentryStart = { trigger.progress.sentryStarted(id, Instant.now(f.clock)) },
                        onSentry = { r ->
                            trigger.progress.sentryFinished(id, Instant.now(f.clock), SentryProgress.of(r))
                        },
                    )
                }
            val human2 = AuthenticatedCaller("alice", CallerSource.HUMAN, ApiCapability.ceilingOf(CallerSource.HUMAN))
            assertTrue(trigger.trigger("DEV-1", human2) is TriggerResult.Accepted)

            val deadline =
                System.nanoTime() +
                    java.time.Duration
                        .ofSeconds(30)
                        .toNanos()
            var status: TriggerStatus? = null
            while (System.nanoTime() < deadline) {
                status = trigger.status("DEV-1")
                if (status is TriggerStatus.Finished) break
                Thread.sleep(20)
            }
            val finished = status as? TriggerStatus.Finished
            assertNotNull(finished, "触发必须走到终态：$status")
            assertTrue(
                finished!!.message.contains("本轮哨兵"),
                "触发消息里必须带哨兵那一步的结论（否则面板看不出 #9 是不是本轮的）：${finished.message}",
            )
            assertTrue(
                finished.message.contains("不是本轮检测结果") || finished.message.contains("已执行"),
                "消息要说清后果（跑过 ⇒ 已执行；没跑 ⇒ 不是本轮结果）：${finished.message}",
            )
        } finally {
            f.runtime.close()
        }
    }

    // ========================================================================
    // ⑦ 纯函数：口清单只从快照里带 sentry-config 的口来（排序稳定）
    // ========================================================================

    @Test
    @DisplayName("★ 口清单 = 快照里 sentryConfig 非空的口（排序稳定）；没有 sentry-config 的口不得被写")
    fun sentryPortsComeFromSnapshotOnly() {
        val samples = SampleSet.fromClasspath()
        val parsed = NetconfXmlParserImpl().parseComponents(samples.getComponentsReply)
        val snapshot =
            DeviceSnapshot(
                deviceRef = DeviceRef("DEV-1"),
                takenAt = Instant.now(),
                components = parsed.components,
                opticalPorts = parsed.opticalPorts,
                crossLinks = emptyList(),
                alarms = emptyList(),
            )
        val ports = SentryPorts.capablePorts(snapshot)

        assertTrue(ports.isNotEmpty(), "样本里应当有带 sentry-config 的口")
        assertEquals(ports.sorted(), ports, "排序必须稳定（审计/日志里顺序不随设备返回顺序漂移）")
        ports.forEach { name ->
            assertTrue(
                snapshot.opticalPorts
                    .getValue(name)
                    .sentryConfig
                    .isNotEmpty(),
                "$name 的 sentryConfig 为空 ⇒ 不许进清单（盲发会撞 unknown-element）",
            )
        }
        // 反面对照：ST1..4 / MONT / MONR 在样本里没有 sentry-config
        listOf("PORT-1-11-ST1", "PORT-1-11-MONT", "PORT-1-11-MONR")
            .filter { snapshot.opticalPorts.containsKey(it) }
            .forEach { name ->
                assertFalse(
                    name in ports,
                    "$name 没有 sentry-config，不在能力口清单里（这正是不全量盲发的理由）",
                )
            }
        assertNotNull(snapshot.opticalPorts)
    }
}
