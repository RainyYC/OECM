/*
 * OECM — app (test)
 * `POST /api/devices/sentry/start`：启动哨兵光检测（§2-8）
 *
 * ============================================================================
 * 【这张网要防的四件事】
 *
 *  ① **edit 与 commit 落在不同会话**（真机铁律：跨会话两条都回 `<ok/>` 但静默不生效）：
 *     断言"只有一条传输"（= 一条会话）且报文顺序是 edit → confirmed-commit → get… → 空 commit。
 *     ⚠️ 断言"一条会话"必须看**建了几条传输**，不能只断言"两次 RPC 都成功"——
 *        跨会话时两次都会成功。
 *  ② **准入没过却建了链**：403/404/409 三条路都必须 `transportBuilds == 0`。
 *  ③ **重入当 500**：设备回 `in-use` + app-tag `6890829` ⇒ 409 `sentry_in_use`（附原话）。
 *  ④ **`TESTING` 被吞掉**：轮询必须如实报"看到过 TESTING"，且落定后给终态；
 *     判卡死（一直 TESTING、没有任何口落定）要 `stalled:true` + `terminalState:UNKNOWN`，不许假装 NORMAL。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.audit.InMemoryAuditLog
import com.oecm.host.device.FileDeviceTable
import com.oecm.host.security.CredentialStore
import com.oecm.host.security.DeviceCredential
import com.oecm.host.security.Secret
import com.oecm.host.web.ApiCapability
import com.oecm.host.web.AuthenticatedCaller
import com.oecm.host.web.CallerSource
import com.oecm.host.web.WebRequest
import com.oecm.host.web.WebResponse
import com.oecm.plugin.Reply
import com.oecm.plugin.Rpc
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.DeviceSnapshot
import com.oecm.southbound.model.OpticalPort
import com.oecm.southbound.model.SentryConfig
import com.oecm.southbound.model.SentryDirection
import com.oecm.southbound.model.SentryState
import com.oecm.southbound.transport.NetconfTransport
import com.oecm.southbound.transport.netconf.NetconfRpcError
import com.oecm.southbound.transport.netconf.NetconfRpcErrorException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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

class SentryStartTest {
    @AfterEach
    fun cleanup() {
        // 凭据库是**进程级单例**（§9.2 的收口点）⇒ 用例之间必须清掉，否则串味。
        runCatching { CredentialStore.clear() }
    }

    // ========================================================================
    // 夹具
    // ========================================================================

    /** 一条"设备"：记录收到的报文；按脚本决定每种报文的回复（或抛设备侧 rpc-error）。 */
    private class ScriptedTransport(
        private val onRpc: (Rpc) -> Reply,
    ) : NetconfTransport {
        val rpcs: MutableList<Rpc> = CopyOnWriteArrayList()
        var closed: Int = 0

        override val protocol: String get() = "fake"

        override suspend fun rpc(request: Rpc): Reply {
            rpcs += request
            return onRpc(request)
        }

        override fun close() {
            closed++
        }
    }

    private fun okReply(): Reply =
        Reply("""<rpc-reply xmlns="urn:ietf:params:xml:ns:netconf:base:1.0"><ok/></rpc-reply>""")

    /** 一个业务口（端口名 + 单方向 sentry-state）的 components 回复（形状照 §10 样本节选）。 */
    private fun componentsReply(
        port: String,
        dir: String,
        state: String,
    ): Reply =
        Reply(
            """<data xmlns="urn:ietf:params:xml:ns:netconf:base:1.0">""" +
                """<components xmlns="http://openconfig.net/yang/platform">""" +
                """<component><name>$port</name>""" +
                """<state><name>$port</name><oper-status>UP</oper-status></state>""" +
                """<optical-port xmlns="http://openconfig.net/yang/transport-line-common">""" +
                """<config>""" +
                """<sentry-config xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface">""" +
                """<dir>$dir</dir><sentry-state>$state</sentry-state></sentry-config>""" +
                """</config></optical-port></component></components></data>""",
        )

    /** 真机原文的 `in-use` 拒绝（R2 逐字：error-tag=in-use + app-tag 6890829）。 */
    private fun inUseError(): NetconfRpcErrorException {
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
                        errorType = "protocol",
                        errorTag = "in-use",
                        severity = "error",
                        message = "The request requires a resource that already is in use",
                        errorPath = null,
                    ),
                ),
            replyXml = xml,
        )
    }

    private inner class Fixture(
        dir: Path,
    ) {
        val devices: FileDeviceTable = FileDeviceTable.open(dir.resolve("devices"))
        val catalog = DeviceCatalog(devices)
        val audit = InMemoryAuditLog()

        /** 每设备最近一份快照（`ports` 缺省时由它推导；默认空 = 没有快照）。 */
        val snapshotCache = SnapshotCache()
        val clock: Clock = Clock.fixed(Instant.parse("2026-10-22T09:00:00Z"), ZoneOffset.UTC)
        val config: AppConfig =
            AppConfigLoader.load(
                configPath =
                    dir.resolve("app.properties").also {
                        Files.writeString(it, "oecm.plugins.dir=${dir.resolve("plugins").asPropsValue()}\n")
                    },
                env = emptyMap(),
            )

        var transportBuilds: Int = 0
        var lastTransport: ScriptedTransport? = null

        /** 每次 `<get>` 依次取一个（最后一个复用）；默认：先 TESTING、再 NORMAL。 */
        var getReplies: MutableList<() -> Reply> =
            mutableListOf(
                { componentsReply("PORT-1-1-2", "out", "TESTING") },
                { componentsReply("PORT-1-1-2", "out", "NORMAL") },
            )

        /** `<edit-config>` 的回复（默认 ok；可替换成抛 in-use 等）。 */
        var editReply: () -> Reply = { okReply() }

        fun addDevice(
            id: String,
            fingerprint: String? = "SHA256:aaaa",
        ) {
            devices.create(id, "127.0.0.1", 830, fingerprint, "operator")
        }

        /**
         * 种一份"上一轮巡检留下的快照"：只放哨兵能力口（`sentryConfig` 非空）。
         *
         * ⚠️ 直接构造模型而不是走解析器：本用例量的是**路由怎么用快照**，
         *    不是解析器能不能解析（那有 southbound 自己的用例）。
         */
        fun seedSnapshot(
            id: String,
            ports: List<String>,
        ) {
            snapshotCache.put(
                DeviceSnapshot(
                    deviceRef = DeviceRef(id),
                    takenAt = Instant.parse("2026-10-22T08:00:00Z"),
                    components = emptyList(),
                    opticalPorts =
                        ports.associateWith { name ->
                            OpticalPort(
                                ownerComponent = name,
                                sentryConfig =
                                    listOf(
                                        SentryConfig(SentryDirection.OUT, SentryState.NORMAL),
                                    ),
                            )
                        },
                    crossLinks = emptyList(),
                    alarms = emptyList(),
                ),
            )
        }

        fun addCredential(id: String) {
            CredentialStore.store(
                DeviceCredential(host = id, username = "u", password = Secret.of("p".toCharArray())),
            )
        }

        fun request(
            body: String,
            capabilities: Set<ApiCapability> = ApiCapability.ceilingOf(CallerSource.HUMAN),
            source: CallerSource = CallerSource.HUMAN,
            stallTimeoutMs: Long = 2_000,
            pollIntervalMs: Long = 1,
        ): WebResponse =
            SentryStartRoutes.handle(
                request =
                    WebRequest(
                        method = "POST",
                        path = SentryStartRoutes.PATH_SENTRY_START,
                        body = body,
                        caller = AuthenticatedCaller(userId = "operator", source = source, capabilities = capabilities),
                    ),
                config = config,
                catalog = catalog,
                env = emptyMap(),
                clock = clock,
                audit = audit,
                transportFactory = { _, _, _ ->
                    transportBuilds++
                    var getIndex = 0
                    val transport =
                        ScriptedTransport { rpc ->
                            when {
                                rpc.xml.contains("<edit-config") -> editReply()
                                rpc.xml.contains("<get>") -> {
                                    val list = getReplies
                                    val pick = list[minOf(getIndex, list.size - 1)]
                                    getIndex++
                                    pick()
                                }
                                else -> okReply() // confirmed-commit / 空 commit
                            }
                        }
                    lastTransport = transport
                    transport
                },
                stallTimeoutMs = stallTimeoutMs,
                pollIntervalMs = pollIntervalMs,
                snapshotCache = snapshotCache,
            )

        fun actionRecords() = audit.snapshot().filter { it.action == SentryStartRoutes.ACTION_START }
    }

    private fun fixture(dir: Path): Fixture =
        Fixture(dir).also {
            it.addDevice("DEV-1")
            it.addCredential("DEV-1")
        }

    private fun body(
        id: String = "DEV-1",
        ports: String = """["PORT-1-1-2"]""",
        dirs: String? = null,
    ): String =
        buildString {
            append("""{"id":"$id","ports":$ports""")
            if (dirs != null) append(""","dirs":$dirs""")
            append('}')
        }

    // ========================================================================
    // ① ★★ 正常路径：一条会话里 edit → confirmed-commit → get… → 空 commit
    // ========================================================================

    @Test
    @DisplayName("★★ 200：**一条会话**（只建一条传输）里 edit → confirmed-commit → 轮询 → 空 commit；TESTING 如实上报")
    fun happyPathUsesOneSessionForEditAndCommit(
        @TempDir dir: Path,
    ) {
        fixture(dir).let { f ->
            val res = f.request(body())

            assertEquals(200, res.status, res.body)
            // ---- 响应字段（多一个推导字段就会红）----
            assertEquals(
                """{"id":"DEV-1","ports":["PORT-1-1-2"],"dirs":["out"],"portsFrom":"explicit",""" +
                    """"seenTesting":"true",""" +
                    // ⚠️ t24：timedOut → stalled（"预算到点"改成"判卡死、放弃等待"）
                    """"terminalState":"NORMAL","stalled":"false","polls":"2",""" +
                    """"elapsedMs":"${elapsedOf(res)}","commitConfirmed":"true",""" +
                    """"statesByPort":{"PORT-1-1-2":"NORMAL"}}""",
                res.body,
                "响应形状（只有后端事实）：${res.body}",
            )

            // ---- 会话与报文顺序：一条传输 = 一条会话 ----
            assertEquals(1, f.transportBuilds, "★ edit 与 commit 必须同一条会话：只允许建一条传输")
            val t = f.lastTransport!!
            assertEquals(1, t.closed, "会话必须关闭（每请求一条短会话，不泄漏 SSH）")
            val labels = t.rpcs.map { classify(it.xml) }
            assertEquals(
                listOf("edit-config", "commit-confirmed", "get", "get", "commit-plain"),
                labels,
                "顺序必须是 先 edit、再 confirmed-commit、再轮询、最后显式确认：$labels",
            )

            // ---- 触发报文（真机原文形状：命名空间逐层如此、dir、START、只写 candidate）----
            val edit = t.rpcs[0].xml
            assertTrue(edit.contains("<target><candidate/></target>"), "只许写 candidate（禁止直写 running）：$edit")
            assertFalse(edit.contains("<running"), "报文里不许出现 running：$edit")
            assertTrue(edit.contains("""<components xmlns="http://openconfig.net/yang/platform">"""), edit)
            assertTrue(
                edit.contains("""<optical-port xmlns="http://openconfig.net/yang/transport-line-common">"""),
                "optical-port/config 的命名空间必须是 transport-line-common（R2 实测）：$edit",
            )
            assertTrue(
                edit.contains("""<sentry-config xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface">"""),
                edit,
            )
            assertTrue(edit.contains("<dir>out</dir>"), edit)
            assertTrue(edit.contains("<sentry-state>START</sentry-state>"), edit)
            assertTrue(edit.contains("<name>PORT-1-1-2</name>"), edit)
            assertTrue(edit.contains("message-id=\""), "message-id 必须真的进报文（§9.1 的 who）：$edit")

            // ---- confirmed-commit：空 <confirmed/> + 60s（§4.6-3 的报文形态）----
            val commit = t.rpcs[1].xml
            assertTrue(commit.contains("<confirmed/>"), "confirmed 必须是空元素（写成 true 设备会报错）：$commit")
            assertTrue(commit.contains("<confirm-timeout>60</confirm-timeout>"), commit)

            // ---- 轮询：<get> + components 整棵子树（**不带口名**，见下注）----
            // ⚠️ 2026-10-26 真机实测改了形态：带 272 个 <component><name> 的过滤要 ~56s，
            //    只选 components 整棵只需 ~4s。客户端本来就按名字从回复里取值，故不再下发名单。
            val get = t.rpcs[2].xml
            assertTrue(get.contains("<get>"), get)
            assertTrue(
                get.contains("""<components xmlns="http://openconfig.net/yang/platform"/>"""),
                "轮询过滤器应只选 components 整棵子树：$get",
            )
            assertFalse(get.contains("<name>"), "轮询过滤器不得再带口名（真机会慢 14 倍）：$get")

            // ---- 最后的空 <commit/>：显式确认（不依赖设备自动回滚）----
            val plain = t.rpcs[4].xml
            assertTrue(plain.contains("<commit/>"), "最后必须发一次空 <commit/> 明确认：$plain")
            assertFalse(plain.contains("<confirmed"), "确认用的 commit 不能再带 confirmed：$plain")

            // ---- 审计：一条动作级记录，字段齐全 ----
            val rec = f.actionRecords().single()
            assertEquals("ok", rec.result, rec.toString())
            assertEquals("DEV-1", rec.detail["device"])
            // ⚠️ t11 起审计只记**个数**（272 个口名会把一条记录撑到几 KB）：这里仍要钉住"记了人数"
            assertEquals("1", rec.detail["ports"], "审计只记口数：${rec.detail}")
            assertEquals("explicit", rec.detail["ports_from"])
            assertEquals("out", rec.detail["dirs"])
            assertEquals("NORMAL", rec.detail["terminal_state"])
            assertEquals("true", rec.detail["seen_testing"])
            assertEquals("true", rec.detail["confirmed"])
            assertTrue(rec.detail["elapsed_ms"]!!.toLong() >= 0)
        }
    }

    private fun elapsedOf(res: WebResponse): String = Regex(""""elapsedMs":"(\d+)"""").find(res.body)!!.groupValues[1]

    private fun classify(xml: String): String =
        when {
            xml.contains("<edit-config") -> "edit-config"
            xml.contains("<get>") -> "get"
            xml.contains("<confirmed/>") -> "commit-confirmed"
            xml.contains("<commit/>") -> "commit-plain"
            else -> "unknown"
        }

    // ========================================================================
    // ①.5 ★★ ports 可选：缺省从快照推导（与巡检前置同一份逻辑）；没快照 ⇒ 409、零建链
    // ========================================================================

    @Test
    @DisplayName("★★ 不给 ports + 有历史快照 ⇒ 用推导清单，portsFrom=snapshot（推导与巡检前置同一个函数）")
    fun portsOmittedDerivesFromSnapshot(
        @TempDir dir: Path,
    ) {
        fixture(dir).let { f ->
            f.seedSnapshot("DEV-1", listOf("PORT-1-1-1", "PORT-1-1-2"))

            val res = f.request("""{"id":"DEV-1"}""")

            assertEquals(200, res.status, res.body)
            assertTrue(res.body.contains(""""portsFrom":"snapshot""""), "口清单是谁选的要能一眼看出：${res.body}")
            // 推导结果 = 与巡检前置**同一个**函数的返回值（不是路由里另写一份规则）
            val derived =
                requireNotNull(SentryPorts.fromSnapshot(f.snapshotCache, "DEV-1")) {
                    "快照已种入，推导不应为 null"
                }
            assertEquals(listOf("PORT-1-1-1", "PORT-1-1-2"), derived)
            assertTrue(
                res.body.contains(""""ports":["PORT-1-1-1","PORT-1-1-2"]"""),
                "响应里的 ports 必须是推导出来的那份：${res.body}",
            )
            // 触发报文里必须**恰好**是推导出来的口（多一个即盲发，少一个即漏打）
            val edit =
                f.lastTransport!!
                    .rpcs
                    .first { it.xml.contains("<edit-config") }
                    .xml
            assertEquals(2, Regex("<component>").findAll(edit).count(), "一个口一个 <component>：$edit")
            assertTrue(edit.contains("<name>PORT-1-1-1</name>"), edit)
            assertTrue(edit.contains("<name>PORT-1-1-2</name>"), edit)
            // 审计：ports_from 与"只记个数"两条都要在
            val rec = f.actionRecords().single()
            assertEquals("snapshot", rec.detail["ports_from"])
            assertEquals("2", rec.detail["ports"], "审计只记个数，不记 272 个名字：${rec.detail}")
        }
    }

    @Test
    @DisplayName("★★ 不给 ports + 没有快照 ⇒ 409 sentry_no_port_snapshot，且**零建链**（不盲发、不猜）")
    fun portsOmittedWithoutSnapshotConflicts(
        @TempDir dir: Path,
    ) {
        fixture(dir).let { f ->
            val res = f.request("""{"id":"DEV-1"}""")

            assertEquals(409, res.status, "没有快照不是 400、也不是 500：${res.body}")
            assertTrue(res.body.contains("sentry_no_port_snapshot"), res.body)
            assertTrue(
                res.body.contains("先跑一次巡检"),
                "message 要说清下一步（跑巡检或显式给 ports）：${res.body}",
            )
            assertEquals(0, f.transportBuilds, "★ 没有口清单就**一次设备都不碰**：${f.transportBuilds}")
            // 被拒也要留痕（§9.1）：恰一条，且 result 说清是哪一档
            assertEquals("failed:no_port_snapshot", f.actionRecords().single().result)
        }
    }

    @Test
    @DisplayName("★ 空数组等价于没给：同样走推导（不是 400，也不是空触发）")
    fun emptyPortsArrayMeansDerive(
        @TempDir dir: Path,
    ) {
        fixture(dir).let { f ->
            f.seedSnapshot("DEV-1", listOf("PORT-1-1-2"))

            val res = f.request("""{"id":"DEV-1","ports":[]}""")

            assertEquals(200, res.status, res.body)
            assertTrue(res.body.contains(""""portsFrom":"snapshot""""), res.body)
        }
    }

    @Test
    @DisplayName("★ 有快照但没有任何带 sentry-config 的口 ⇒ 409 sentry_no_sentry_ports（与'没快照'分开说）")
    fun snapshotWithoutSentryPortsConflicts(
        @TempDir dir: Path,
    ) {
        fixture(dir).let { f ->
            f.seedSnapshot("DEV-1", emptyList())

            val res = f.request("""{"id":"DEV-1"}""")

            assertEquals(409, res.status, res.body)
            assertTrue(res.body.contains("sentry_no_sentry_ports"), res.body)
            assertEquals(0, f.transportBuilds)
        }
    }

    @Test
    @DisplayName("★ 显式 ports 仍是高级路径：portsFrom=explicit，且快照里有别的口也不会被带上")
    fun explicitPortsAreNotMergedWithSnapshot(
        @TempDir dir: Path,
    ) {
        fixture(dir).let { f ->
            f.seedSnapshot("DEV-1", listOf("PORT-1-1-1", "PORT-1-1-2"))

            val res = f.request(body(ports = """["PORT-1-1-9"]"""))

            assertEquals(200, res.status, res.body)
            assertTrue(res.body.contains(""""portsFrom":"explicit""""), res.body)
            assertTrue(res.body.contains(""""ports":["PORT-1-1-9"]"""), "显式清单优先：${res.body}")
            val edit =
                f.lastTransport!!
                    .rpcs
                    .first { it.xml.contains("<edit-config") }
                    .xml
            assertEquals(1, Regex("<component>").findAll(edit).count(), "只打显式给的那一个口：$edit")
            assertEquals("explicit", f.actionRecords().single().detail["ports_from"])
        }
    }

    // ========================================================================
    // ② ★★ 重入：in-use ⇒ 409（附设备原话），不是 500、不重试
    // ========================================================================

    @Test
    @DisplayName("★★ 设备回 in-use（app-tag 6890829）⇒ 409 sentry_in_use + 设备原话；不重试")
    fun inUseMapsToConflict(
        @TempDir dir: Path,
    ) {
        fixture(dir).let { f ->
            f.editReply = { throw inUseError() }

            val res = f.request(body())

            assertEquals(409, res.status, "重入是冲突（409），不是服务端故障（500）：${res.body}")
            assertTrue(res.body.contains(""""error":"sentry_in_use""""), res.body)
            assertTrue(res.body.contains(""""error_tag":"in-use""""), res.body)
            assertTrue(res.body.contains(""""error_app_tag":"6890829""""), "app-tag 必须带出（运维按它分流）：${res.body}")
            assertTrue(
                res.body.contains(""""device_message":"The request requires a resource that already is in use""""),
                "设备原话要如实带出：${res.body}",
            )
            assertEquals(1, f.lastTransport!!.rpcs.size, "重入不得重试（真机不排队不重启）")
            assertEquals("failed:in_use", f.actionRecords().single().result)
        }
    }

    // ========================================================================
    // ③ ★★ 准入没过 / 缺能力 / 请求体错 ⇒ 不建链
    // ========================================================================

    @Test
    @DisplayName("★★ 信任锚未确认 ⇒ 409 trust_not_confirmed，且**一次设备都没碰**")
    fun unconfirmedTrustNeverConnects(
        @TempDir dir: Path,
    ) {
        fixture(dir).let { f ->
            f.devices.delete("DEV-1")
            f.addDevice("DEV-1", fingerprint = null) // PENDING_TRUST
            val res = f.request(body())
            assertEquals(409, res.status, res.body)
            assertTrue(res.body.contains("trust_not_confirmed"), res.body)
            assertEquals(0, f.transportBuilds, "★ 准入没过就不许建链（写路径更不能先连上再拒）")
            assertEquals("failed:trust_not_confirmed", f.actionRecords().single().result)
        }
    }

    @Test
    @DisplayName("★ 设备不在表里 ⇒ 404 no_device，且不建链；没有 device.manage 能力 ⇒ 403，且不建链")
    fun unknownDeviceAndMissingCapabilityNeverConnect(
        @TempDir dir: Path,
    ) {
        fixture(dir).let { f ->
            val notMine = f.request(body(id = "NO-SUCH"))
            assertEquals(404, notMine.status, notMine.body)
            assertEquals(0, f.transportBuilds)

            val agent =
                f.request(
                    body(),
                    capabilities = ApiCapability.ceilingOf(CallerSource.AGENT),
                    source = CallerSource.AGENT,
                )
            assertEquals(403, agent.status, "写路径不在 Agent 的能力上限内：${agent.body}")
            assertTrue(agent.body.contains("missing_capability"), agent.body)
            assertEquals(0, f.transportBuilds)
            assertEquals(0, f.lastTransport?.rpcs?.size ?: 0)
        }
    }

    @Test
    @DisplayName("★ 请求体校验：ports 已可选（缺省走推导）；方向只一个、端口名不许带 XML 字符、非 JSON ⇒ 400，且不建链")
    fun badRequestNeverConnects(
        @TempDir dir: Path,
    ) {
        fixture(dir).let { f ->
            // ⚠️ t11 起 `ports` **不再必填**：缺省会走"从快照推导"，没有快照时是 409（不是 400）。
            //   这条断言仍要钉住"缺省不会被当成空触发/全量盲发"，故两者都断言。
            val omitted = f.request("""{"id":"DEV-1"}""")
            assertEquals(409, omitted.status, "缺 ports ⇒ 推导；没有快照 ⇒ 409（不是 400、也不是盲发）：${omitted.body}")
            assertEquals(0, f.transportBuilds)

            val emptyPorts = f.request("""{"id":"DEV-1","ports":[]}""")
            assertEquals(409, emptyPorts.status, "空数组等价于没给 ⇒ 同样走推导：${emptyPorts.body}")

            val twoDirs = f.request(body(dirs = """["in","out"]"""))
            assertEquals(400, twoDirs.status, twoDirs.body)

            val badDir = f.request(body(dirs = """["sideways"]"""))
            assertEquals(400, badDir.status, badDir.body)

            // 注入尝试：端口名里带 XML 会被字符集拦下（端口名会原样进报文）
            val inject = f.request(body(ports = """["PORT-1-1-2</name><x>"]"""))
            assertEquals(400, inject.status, inject.body)

            // 显式口过多（上限 284 = 真机 PORT 组件总数）
            val tooMany = f.request(body(ports = (1..300).joinToString(",", "[", "]") { "\"P$it\"" }))
            assertEquals(400, tooMany.status, tooMany.body)

            val notJson = f.request("""{"id":"DEV-1","ports":["PORT-1-1-2"]} trailing""")
            assertEquals(400, notJson.status, notJson.body)

            assertEquals(0, f.transportBuilds, "★ 400/409 一律不建链：${f.transportBuilds}")
        }
    }

    // ========================================================================
    // ④ ★★ 轮询：一直 TESTING（无进展）⇒ 判卡死 + UNKNOWN（不许假装 NORMAL）
    // ========================================================================

    @Test
    @DisplayName("★★ 一直 TESTING（心跳超时 ⇒ 判卡死）⇒ 200 + stalled:true + terminalState:UNKNOWN + statesByPort 仍是 TESTING")
    fun testingForeverIsStalledNotNormal(
        @TempDir dir: Path,
    ) {
        fixture(dir).let { f ->
            f.getReplies = mutableListOf({ componentsReply("PORT-1-1-2", "out", "TESTING") })

            val res = f.request(body(), stallTimeoutMs = 120, pollIntervalMs = 5)

            assertEquals(200, res.status, res.body)
            assertTrue(res.body.contains(""""seenTesting":"true""""), res.body)
            // ⚠️ t24：字段 timedOut → stalled（语义：心跳超时、放弃等待，不是"预算到点"）
            assertTrue(res.body.contains(""""stalled":"true""""), res.body)
            assertTrue(res.body.contains(""""terminalState":"UNKNOWN""""), "没落定就不许给终态：${res.body}")
            assertTrue(res.body.contains(""""PORT-1-1-2":"TESTING""""), "逐口真值必须如实带出：${res.body}")
            assertTrue(res.body.contains(""""commitConfirmed":"true""""), "即便如此也要确认（不把 pending 留在设备上）：${res.body}")
            assertTrue(
                f.lastTransport!!
                    .rpcs
                    .last()
                    .xml
                    .contains("<commit/>"),
                "最后一条应是显式确认",
            )
        }
    }

    @Test
    @DisplayName("★★ 轮询中途连接断了 ⇒ 502 sentry_session_changed（且**没有**发空 commit 假装成功）")
    fun brokenSessionDuringPollingIsReportedNotSwallowed(
        @TempDir dir: Path,
    ) {
        fixture(dir).let { f ->
            var getCount = 0
            f.getReplies =
                mutableListOf({
                    getCount++
                    if (getCount == 1) {
                        componentsReply("PORT-1-1-2", "out", "TESTING")
                    } else {
                        throw com.oecm.southbound.transport.netconf
                            .NetconfTransportException("模拟：连接断了")
                    }
                })

            val res = f.request(body(), stallTimeoutMs = 2_000, pollIntervalMs = 1)

            assertEquals(502, res.status, res.body)
            assertTrue(res.body.contains("sentry_session_changed"), "会话已不在：必须报出来而不是给成功：${res.body}")
            assertTrue(
                f.lastTransport!!.rpcs.none { it.xml.contains("<commit/>") },
                "★ 会话断了就不许再发空 commit（那会是一条'看起来成功'的确认）：${f.lastTransport!!.rpcs.map { it.xml.take(40) }}",
            )
            assertEquals("failed:session_changed", f.actionRecords().single().result)
        }
    }

    @Test
    @DisplayName("★ 纯函数（现居 SentryStart，HTTP 与巡检前置共用）：报文/过滤器/终态汇总")
    fun renderersArePure() {
        val payload =
            SentryStart.renderPayload(
                listOf("PORT-1-1-2", "PORT-1-1-3"),
                com.oecm.southbound.model.SentryDirection.OUT,
            )
        assertEquals(2, Regex("<component>").findAll(payload).count(), payload)
        assertEquals(2, Regex("<dir>out</dir>").findAll(payload).count(), payload)
        assertEquals(2, Regex("<sentry-state>START</sentry-state>").findAll(payload).count(), payload)

        // ★★ 报文体不得自带 <config> 外壳（2026-10-26 真机 .156 实测：双层 ⇒ unknown-element/6890776 ⇒ device_rejected）
        assertTrue(
            payload.startsWith("<components xmlns=\""),
            "renderPayload 必须返回 <config> 的**内部内容**（以 <components 开头），外壳由 editConfigCandidate 负责：$payload",
        )
        assertFalse(payload.contains("<config><components"), "payload 内不得出现 <config><components 嵌套：$payload")
        val wire =
            com.oecm.session.NetconfXml
                .editConfigCandidate(payload)
                .xml
        assertTrue(wire.contains("<config><components xmlns=\""), "最终报文的 <config> 应恰有一层、直接包 <components>：$wire")
        assertFalse(wire.contains("<config><config>"), "最终报文不得出现 <config><config>（真机 = device_rejected）：$wire")

        // ★★ 轮询过滤器不带逐口名：真机按名单过滤 272 口要 ~56s，整棵只要 ~4s
        val filter = SentryStart.renderPollFilter()
        assertTrue(filter.startsWith("<components xmlns=\""), filter)
        assertFalse(filter.contains("<component>"), "轮询过滤器不应带逐口名（设备侧求值慢）：$filter")

        assertEquals(
            "OXC_EXIST",
            SentryStart.terminalStateOf(
                listOf("A", "B"),
                mapOf("A" to "OXC_EXIST", "B" to "OXC_EXIST"),
                stalled = false,
            ),
        )
        assertEquals(
            "UNKNOWN",
            SentryStart.terminalStateOf(listOf("A", "B"), mapOf("A" to "NORMAL", "B" to "FAILED"), stalled = false),
            "多口终态不一致时没有单一终态 ⇒ UNKNOWN（逐口真值在 statesByPort）",
        )
        assertEquals(
            "UNKNOWN",
            SentryStart.terminalStateOf(listOf("A"), mapOf("A" to "TESTING"), stalled = true),
            "判卡死、未落定 ⇒ UNKNOWN（不许给 NORMAL）",
        )
    }
}
