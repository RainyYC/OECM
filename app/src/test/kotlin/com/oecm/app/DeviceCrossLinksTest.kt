/*
 * OECM — app (test)
 * `GET /api/devices/cross-links` 的网 —— "交叉管理"页的数据源
 *
 * ============================================================================
 * 【这张网要防的四件事】
 *
 *  ① **"取不到"被写成"没有交叉"**（最贵的一条）：略掉它，界面就会把一次取数失败
 *     显示成一张空交叉表，而运维会据此认为"这台上没有交叉" —— 本仓已经为这个
 *     失败形态付过一次代价（ONE_WAY 全量误报，且不报错）。
 *     ⇒ 用例逐条钉死：RPC 失败 ⇒ 502 + 明确文案，且响应体里**不得**出现 `"links":[]`。
 *  ② **缺失叶被填成 0 / LINK_DOWN**：`null` 是"本次没返回"，`0`/`LINK_DOWN` 是断言。
 *     ⇒ 一条缺衰减叶的 link 必须出来四个 `null`，且 `missingPaths` 里能看到它们。
 *  ③ **结论混进数据**：响应里只许有后端字段（逐字比较整段 JSON），
 *     不许出现健康度/是否正常之类的推导。
 *  ④ **接线漏了**：直接调 handler 全绿、真部署里 404（本仓有过这个教训）。
 *     ⇒ 最后一组用例走**真 runtime + 真令牌 + 真设备（进程内 mock）**。
 *
 * ⚠️ "零会话"类断言用**计数替身**（`transportBuilds`）：403/400/404/409 这几条路
 *    一台设备都不该被碰，而"看起来没连"只有计数能证明。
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
import com.oecm.mockdevice.MockScenarios
import com.oecm.mockdevice.startMockDevice
import com.oecm.plugin.Reply
import com.oecm.plugin.Rpc
import com.oecm.southbound.transport.NetconfTransport
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

@Timeout(180)
class DeviceCrossLinksTest {
    @AfterEach
    fun cleanup() {
        // 凭据库是**进程级单例**（§9.2 的唯一收口点）⇒ 用例之间必须清掉，否则串味。
        runCatching { CredentialStore.clear() }
    }

    // ========================================================================
    // 夹具：一条**受控**的路由（依赖全由用例摆），并在 transport 上装计数器
    // ========================================================================

    /** 与样例设备同形的 links 响应（字段齐全，2 条）。 */
    private val twoLinksXml: String =
        """
<data xmlns="urn:ietf:params:xml:ns:netconf:base:1.0">
  <links xmlns="urn:huawei:params:xml:ns:yang:oxc-cross">
    <link>
      <src-port>PORT-1-1-255</src-port>
      <dst-port>PORT-1-1-256</dst-port>
      <cross-mode>TWO_WAY</cross-mode>
      <src-dst-state>LINK_UP</src-dst-state>
      <dst-src-state>LINK_UP</dst-src-state>
      <src-dst-absolute-atten>60.0</src-dst-absolute-atten>
      <src-dst-relative-atten>61.0</src-dst-relative-atten>
      <dst-src-absolute-atten>62.0</dst-src-absolute-atten>
      <dst-src-relative-atten>63.0</dst-src-relative-atten>
    </link>
    <link>
      <src-port>PORT-1-1-SR1</src-port>
      <dst-port>PORT-1-1-255</dst-port>
      <cross-mode>ONE_WAY</cross-mode>
      <src-dst-state>LINK_UP</src-dst-state>
      <dst-src-state>LINK_DOWN</dst-src-state>
    </link>
  </links>
</data>
        """.trimIndent()

    /** 设备明确回答"没有交叉"：RPC 成功、但没有 links 容器（§4.5 已实测闭合）。 */
    private val noLinksXml: String =
        "<data xmlns=\"urn:ietf:params:xml:ns:netconf:base:1.0\">" +
            "<components xmlns=\"http://openconfig.net/yang/platform\"/></data>"

    private class CountingTransport(
        private val reply: () -> Reply,
        /** 人为拖延（毫秒）：用来验证本路由的读数上限（不拖真设备也能造"卡住"）。 */
        private val stallMillis: Long = 0,
    ) : NetconfTransport {
        var rpcs: Int = 0
        var closed: Int = 0

        override val protocol: String get() = "fake"

        override suspend fun rpc(request: Rpc): Reply {
            rpcs++
            if (stallMillis > 0) kotlinx.coroutines.delay(stallMillis)
            return reply()
        }

        override fun close() {
            closed++
        }
    }

    private inner class Fixture(
        dir: Path,
    ) {
        val devices: FileDeviceTable = FileDeviceTable.open(dir.resolve("devices"))
        val catalog = DeviceCatalog(devices)
        val audit = InMemoryAuditLog()

        /** 注入时钟：`takenAt` 必须可断言（实现里不得硬编码 `Instant.now()`）。 */
        val clock: Clock = Clock.fixed(Instant.parse("2026-10-21T09:00:00Z"), ZoneOffset.UTC)

        val config: AppConfig =
            AppConfigLoader.load(
                configPath =
                    dir.resolve("app.properties").also {
                        Files.writeString(it, "oecm.plugins.dir=${dir.resolve("plugins").asPropsValue()}\n")
                    },
                env = emptyMap(),
            )

        /** 建过几次传输（= 碰过几次设备；0 是 403/400/404/409 那几条路的**硬要求**）。 */
        var transportBuilds: Int = 0

        /** 最后一次建出来的传输（断言关闭、RPC 次数）。 */
        var lastTransport: CountingTransport? = null

        /** 本次"设备"的回复（按测试需要替换）；null 表示建连就失败。 */
        var reply: (() -> Reply)? = { Reply(twoLinksXml) }

        /** 本次"设备"的拖延（毫秒）；用来验证读数上限。 */
        var stallMillis: Long = 0

        /** 本路由的读数上限（生产默认 30s；用例传小值以验证超时那条路）。 */
        var readTimeoutMillis: Long = DeviceCrossLinksRoutes.DEFAULT_READ_TIMEOUT_MS

        fun addDevice(
            id: String,
            fingerprint: String? = "SHA256:aaaa",
        ) {
            devices.create(id, "127.0.0.1", 830, fingerprint, "operator")
        }

        fun addCredential(id: String) {
            CredentialStore.store(
                DeviceCredential(host = id, username = "u", password = Secret.of("p".toCharArray())),
            )
        }

        fun request(
            queryId: String?,
            capabilities: Set<ApiCapability> = ApiCapability.ceilingOf(CallerSource.HUMAN),
            source: CallerSource = CallerSource.HUMAN,
        ): WebResponse =
            DeviceCrossLinksRoutes.handle(
                request =
                    WebRequest(
                        method = "GET",
                        path = DeviceCrossLinksRoutes.PATH_DEVICE_CROSS_LINKS,
                        query = queryId?.let { mapOf(DeviceCrossLinksRoutes.QUERY_ID to it) }.orEmpty(),
                        caller = AuthenticatedCaller(userId = "operator", source = source, capabilities = capabilities),
                    ),
                config = config,
                catalog = catalog,
                env = emptyMap(),
                clock = clock,
                audit = audit,
                transportFactory = { _, _, _ ->
                    transportBuilds++
                    val transport =
                        CountingTransport(
                            reply = { reply?.invoke() ?: error("模拟：设备连不上") },
                            stallMillis = stallMillis,
                        )
                    lastTransport = transport
                    transport
                },
                readTimeoutMillis = readTimeoutMillis,
            )

        fun actionRecords() = audit.snapshot().filter { it.action == DeviceCrossLinksRoutes.ACTION_READ }
    }

    private fun fixture(dir: Path): Fixture =
        Fixture(dir).also {
            it.addDevice("DEV-1")
            it.addCredential("DEV-1")
        }

    // ========================================================================
    // ① 正常路径：只给后端字段（整段逐字比较 = 多一个推导字段就红）
    // ========================================================================

    @Test
    @DisplayName("★★ 200：整段 JSON 就是后端字段（设备/读数时刻/条数/两条 link 的全部字段/缺失叶）")
    fun happyPathCarriesOnlyBackendFields(
        @TempDir dir: Path,
    ) {
        fixture(dir).let { f ->
            val res = f.request("DEV-1")

            assertEquals(200, res.status, res.body)
            // ★ 逐字比较整段：多一个字段（例如"是否正常"/"健康度"）会立刻红，
            //   少一个字段（例如某个衰减）也会红。顺序是渲染器的顺序（稳定）。
            assertEquals(
                """{"device":"DEV-1","takenAt":"2026-10-21T09:00:00Z","count":2,""" +
                    """"links":[{""" +
                    """"srcPort":"PORT-1-1-255","dstPort":"PORT-1-1-256",""" +
                    """"crossMode":"TWO_WAY","srcDstState":"LINK_UP","dstSrcState":"LINK_UP",""" +
                    """"srcDstAbsoluteAttenDbm":6.0,"srcDstRelativeAttenDbm":6.1,""" +
                    """"dstSrcAbsoluteAttenDbm":6.2,"dstSrcRelativeAttenDbm":6.3},{""" +
                    """"srcPort":"PORT-1-1-SR1","dstPort":"PORT-1-1-255",""" +
                    """"crossMode":"ONE_WAY","srcDstState":"LINK_UP","dstSrcState":"LINK_DOWN",""" +
                    """"srcDstAbsoluteAttenDbm":null,"srcDstRelativeAttenDbm":null,""" +
                    """"dstSrcAbsoluteAttenDbm":null,"dstSrcRelativeAttenDbm":null}],""" +
                    """"missingPaths":[""" +
                    """"PORT-1-1-SR1|links/link/dst-src-absolute-atten",""" +
                    """"PORT-1-1-SR1|links/link/dst-src-relative-atten",""" +
                    """"PORT-1-1-SR1|links/link/src-dst-absolute-atten",""" +
                    """"PORT-1-1-SR1|links/link/src-dst-relative-atten"]}""",
                res.body,
                "响应形状/字段/单位（dBm 已 ÷10）与缺失叶都在这里：${res.body}",
            )
            // 单位与语义的两条旁证（读响应的人第一眼会看错的地方）
            assertTrue(res.body.contains("\"dstSrcState\":\"LINK_DOWN\""), "ONE_WAY 的返向 DOWN 必须原样带出：${res.body}")
            assertEquals(1, f.transportBuilds, "一次请求 = 一次会话（只读一条数据源）")
            assertEquals(1, f.lastTransport!!.rpcs, "一次请求 = 一个 RPC（不是巡检的四次）")
            assertEquals(1, f.lastTransport!!.closed, "会话必须关闭（否则每次请求泄漏一条 SSH 会话）")
        }
    }

    @Test
    @DisplayName("★ 设备回答'没有交叉' ⇒ 200 + count:0（这是**事实**，不是 404、不是错误）")
    fun noCrossLinksIsNeutralEmpty(
        @TempDir dir: Path,
    ) {
        fixture(dir).let { f ->
            f.reply = { Reply(noLinksXml) }
            val res = f.request("DEV-1")

            assertEquals(200, res.status, res.body)
            assertEquals(
                """{"device":"DEV-1","takenAt":"2026-10-21T09:00:00Z","count":0,"links":[],"missingPaths":[]}""",
                res.body,
                "空表要落成 count:0 + []，不要 null（null 与'没有交叉'是两件事）：${res.body}",
            )
        }
    }

    // ========================================================================
    // ② ★★ 取不到 ≠ 没有交叉（本仓最贵的一条失败形态）
    // ========================================================================

    @Test
    @DisplayName("★★ 取数失败 ⇒ 502 + cross_links_unavailable；**不得** 200 + 空表")
    fun unavailableIsErrorNotEmptyList(
        @TempDir dir: Path,
    ) {
        fixture(dir).let { f ->
            // 建连/取数失败：engine 会把它包成 CrossLinksUnavailableException（同一条语义）
            f.reply = { error("模拟：设备连不上") }
            val res = f.request("DEV-1")

            assertEquals(502, res.status, "设备侧问题 ⇒ 502（不是我们的 500，也不是 200）：${res.body}")
            assertTrue(res.body.contains("\"error\":\"cross_links_unavailable\""), res.body)
            assertTrue(
                res.body.contains("\"step\":\"links\""),
                "要说清停在哪一步（运维据此判断查网络还是查模型）：${res.body}",
            )
            assertTrue(res.body.contains("取不到不代表没有交叉"), "文案必须写清这条语义：${res.body}")
            assertFalse(
                res.body.contains("\"links\":["),
                "★ 取不到时**不许**给出 links 数组（空数组会被读成'没有交叉'）：${res.body}",
            )
            // 失败也要关会话（否则一次失败就漏一条）
            assertEquals(1, f.lastTransport!!.closed, "失败路径同样必须关闭会话")
            // 审计：失败也留痕，且 result 能区分
            val rec = f.actionRecords().single()
            assertEquals("failed:unavailable", rec.result, "审计结果必须区分失败类别：$rec")
        }
    }

    @Test
    @DisplayName("★★ 读数超时 ⇒ 立刻 502（不占住 HTTP 工作线程到传输层的 300s 空闲超时）")
    fun readTimeoutIsPromptAndNotAnEmptyList(
        @TempDir dir: Path,
    ) {
        fixture(dir).let { f ->
            // 设备"卡住"：一次 RPC 拖 5 秒，而本路由的上限是 100ms。
            f.stallMillis = 5_000
            f.readTimeoutMillis = 100

            val started = System.nanoTime()
            val res = f.request("DEV-1")
            val elapsedMs = (System.nanoTime() - started) / 1_000_000

            assertEquals(502, res.status, "超时也是'取不到'：${res.body}")
            assertTrue(res.body.contains("\"error\":\"cross_links_unavailable\""), res.body)
            assertEquals(
                true,
                res.body.contains("\"reason\":\"timeout\""),
                "超时理由要看得见（与'设备拒绝'区分开）：${res.body}",
            )
            assertFalse(res.body.contains("\"links\":["), "超时同样不许给空数组：${res.body}")
            assertTrue(elapsedMs < 3_000, "必须在上限附近返回，实际 ${elapsedMs}ms（超时没生效？）")
            assertEquals("failed:timeout", f.actionRecords().single().result)
            assertEquals(1, f.lastTransport!!.closed, "超时后同样要关会话（尽力而为）")
        }
    }

    // ========================================================================
    // ③ 前置条件与错误码（每条都要求"零会话"）
    // ========================================================================

    @Test
    @DisplayName("★ 能力：没有 device.read ⇒ 403（且**一次设备都不碰**）")
    fun missingCapabilityIs403WithoutTouchingDevice(
        @TempDir dir: Path,
    ) {
        fixture(dir).let { f ->
            val res = f.request("DEV-1", capabilities = setOf(ApiCapability.INSPECTION_READ))

            assertEquals(403, res.status, res.body)
            assertTrue(res.body.contains("\"error\":\"missing_capability\""), res.body)
            assertTrue(res.body.contains("device.read"), "要点名缺哪个能力：${res.body}")
            assertEquals(0, f.transportBuilds, "★ 能力不足绝不能碰设备（那会让'看报告'变成'能打设备'）")
            assertTrue(f.actionRecords().isEmpty(), "403 不进动作审计（host 的 http.get 已记一条）")
        }
    }

    @Test
    @DisplayName("★ 未知设备 ⇒ 404 no_device（不泄露存在性，且零会话）")
    fun unknownDeviceIs404(
        @TempDir dir: Path,
    ) {
        fixture(dir).let { f ->
            val res = f.request("nope")

            assertEquals(404, res.status, res.body)
            assertTrue(res.body.contains("\"error\":\"no_device\""), res.body)
            assertEquals(0, f.transportBuilds)
            assertEquals("failed:no_device", f.actionRecords().single().result)
        }
    }

    @Test
    @DisplayName("★ 信任锚未确认 ⇒ 409 trust_not_confirmed（不是 404，且零会话）")
    fun pendingTrustIs409(
        @TempDir dir: Path,
    ) {
        fixture(dir).let { f ->
            f.addDevice("PENDING", fingerprint = null) // 没有锚 ⇒ 拒连（P9：动态设备没有 TOFU）
            f.addCredential("PENDING")
            val res = f.request("PENDING")

            assertEquals(409, res.status, res.body)
            assertTrue(res.body.contains("\"error\":\"trust_not_confirmed\""), res.body)
            assertEquals(0, f.transportBuilds, "锚没确认就不许建链")
            assertEquals("failed:trust_not_confirmed", f.actionRecords().single().result)
        }
    }

    @Test
    @DisplayName("★ 缺 id / id 含控制字符 ⇒ 400（不碰设备，也不进动作审计）")
    fun badQueryIs400(
        @TempDir dir: Path,
    ) {
        fixture(dir).let { f ->
            val missing = f.request(null)
            assertEquals(400, missing.status, missing.body)
            assertTrue(missing.body.contains("缺少查询参数"), missing.body)

            // ⚠️ 用**内嵌**控制字符：首尾空白会被 trim 掉（"DEV-1\n" 会变成合法 id）
            val control = f.request("DEV\u0001-1")
            assertEquals(400, control.status, control.body)
            assertTrue(control.body.contains("控制字符"), control.body)

            assertEquals(0, f.transportBuilds)
            assertTrue(f.actionRecords().isEmpty(), "报文本身不合法时没有可审计的设备动作")
        }
    }

    // ========================================================================
    // ④ 审计：动作级**一条**，带设备与条数，**不带**交叉内容
    // ========================================================================

    @Test
    @DisplayName("★★ 审计：成功时恰好一条 device.cross_links.read（带设备/条数，不抄交叉内容）")
    fun auditCarriesDeviceAndCountOnly(
        @TempDir dir: Path,
    ) {
        fixture(dir).let { f ->
            assertEquals(200, f.request("DEV-1").status)

            val record = f.actionRecords().single()
            assertEquals("ok", record.result)
            assertEquals("device.cross_links.read", record.action)
            assertEquals("DEV-1", record.detail["device"], "审计必须能回答'读的是哪台设备'：${record.detail}")
            assertEquals("2", record.detail["links"], "条数足够（审计不该被 284 条交叉撑爆）")
            assertEquals("human", record.detail["source"])
            assertEquals("http", record.detail["via"])
            // ⚠️ 端口名（交叉内容）**不得**进审计：审计是长期追加式的，逐条抄会把可检索性毁掉。
            assertFalse(
                record.detail.values.any { it.contains("PORT-1-1") },
                "审计里不得出现交叉明细：${record.detail}",
            )
        }
    }

    // ========================================================================
    // ⑤ 接线：真 runtime + 真令牌 + 真设备（进程内 mock）
    // ========================================================================

    @Test
    @DisplayName("★★★ 真实装配：人/Agent 令牌都能读（面板走 Agent 令牌）；未知设备 404")
    fun assembledRouteServesARealDevice(
        @TempDir dir: Path,
    ) {
        startMockDevice(
            MockScenarios.of("sample").config(
                port = 0,
                username = "mockuser",
                password = "mockpass",
                hostKeyPath = dir.resolve("hostkey.ser"),
            ),
        ).use { mock ->
            // ★ 设备进**设备表**（唯一来源）+ 凭据进凭据库 —— 数据从它该来的地方进来。
            DeviceFixtures.seedWithCredential(
                dir,
                "MOCK1",
                host = "127.0.0.1",
                port = mock.port,
                username = "mockuser",
                password = "mockpass",
                fingerprint = mock.hostKeyFingerprint,
            )
            val cfg =
                CheckFixtures.writeConfig(
                    dir,
                    CheckFixtures.writeChecksYaml(dir),
                    listOf(
                        "oecm.web.enabled=true",
                        "oecm.web.port=0",
                        "oecm.web.authFile=" + dir.resolve("api-auth.tsv").asPropsValue(),
                    ),
                )
            val config = AppConfigLoader.load(configPath = cfg, env = emptyMap())

            AppRuntime
                .assemble(
                    config,
                    AssemblyOverrides(startWatcher = false, discoverPlugins = false, env = emptyMap()),
                ).use { runtime ->
                    val port = requireNotNull(runtime.webApi) { "HTTP 面应已启用" }.port
                    val human = tokenOf(runtime.config.web.authFile, "human")
                    val agent = tokenOf(runtime.config.web.authFile, "agent")

                    // ① 人令牌：拿到真实的交叉表（sample 场景：2 条 TWO_WAY，衰减 60.0/10 = 6.0 dBm）
                    val res = get(port, "${DeviceCrossLinksRoutes.PATH_DEVICE_CROSS_LINKS}?id=MOCK1", human)
                    assertEquals(200, res.statusCode(), res.body())
                    assertTrue(res.body().contains("\"device\":\"MOCK1\""), res.body())
                    assertTrue(res.body().contains("\"count\":2"), "sample 场景有 2 条交叉：${res.body()}")
                    assertTrue(res.body().contains("\"srcPort\":\"PORT-1-1-255\""), res.body())
                    assertTrue(res.body().contains("\"dstPort\":\"PORT-1-1-256\""), res.body())
                    assertTrue(res.body().contains("\"crossMode\":\"TWO_WAY\""), res.body())
                    assertTrue(
                        res.body().contains("\"srcDstAbsoluteAttenDbm\":6.0"),
                        "0.1dBm → dBm 必须已归一（60.0 是 0.1dBm 单位）：${res.body()}",
                    )
                    assertTrue(res.body().contains("\"takenAt\":"), "必须带读数时刻：${res.body()}")

                    // ② Agent 令牌：面板的 DSH 插件用的就是它 ⇒ 必须能读（device.read 在 agent 上限里）
                    val byAgent = get(port, "${DeviceCrossLinksRoutes.PATH_DEVICE_CROSS_LINKS}?id=MOCK1", agent)
                    assertEquals(200, byAgent.statusCode(), "Agent 必须能读交叉数据（面板用它）：${byAgent.body()}")

                    // ③ 未知设备：404（真装配下也不是 500）
                    val unknown = get(port, "${DeviceCrossLinksRoutes.PATH_DEVICE_CROSS_LINKS}?id=NOPE", human)
                    assertEquals(404, unknown.statusCode(), unknown.body())
                    assertTrue(unknown.body().contains("\"error\":\"no_device\""), unknown.body())

                    // ④ 审计真的接到了 runtime 的审计出口（不是只接到单元测试的 sink）：
                    //    ★ 三条请求对应**三条**动作审计（读一次就记一条；未知设备那条是 failed）。
                    val reads = runtime.audit.snapshot().filter { it.action == DeviceCrossLinksRoutes.ACTION_READ }
                    assertEquals(
                        listOf("ok", "ok", "failed:no_device"),
                        reads.map { it.result },
                        "每次请求恰好一条动作审计（成功两条 + 未知设备一条）：$reads",
                    )
                    assertEquals(listOf("MOCK1", "MOCK1", "NOPE"), reads.map { it.detail["device"] })
                    assertEquals("2", reads.first().detail["links"], "成功那条必须带条数：${reads.first().detail}")
                }
        }
    }

    // ------------------------------------------------------------------ 夹具

    private fun get(
        port: Int,
        path: String,
        token: String,
    ): HttpResponse<String> =
        HttpClient.newHttpClient().send(
            HttpRequest
                .newBuilder(URI("http://127.0.0.1:$port$path"))
                .header("Authorization", "Bearer $token")
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    /** 从令牌文件里取某来源的令牌（运维/面板就是这么取用的）。 */
    private fun tokenOf(
        authFile: Path,
        source: String,
    ): String =
        Files
            .readAllLines(authFile)
            .first { it.isNotBlank() && !it.startsWith("#") && it.trim().endsWith(source) }
            .trim()
            .split(Regex("\\s+"))[0]
}
