/*
 * OECM — app (test)
 * 组网拓扑 HTTP 端点：鉴权、请求校验、缓存响应、手动刷新、审计与 413/415 语义
 */
package com.oecm.app

import com.oecm.host.audit.InMemoryAuditLog
import com.oecm.host.device.FileDeviceTable
import com.oecm.host.security.CredentialStore
import com.oecm.host.security.DeviceCredential
import com.oecm.host.security.Secret
import com.oecm.host.store.SqliteStore
import com.oecm.host.web.ApiAccessAudit
import com.oecm.host.web.ApiTokenFile
import com.oecm.host.web.HttpApiServer
import com.oecm.plugin.Reply
import com.oecm.plugin.Rpc
import com.oecm.southbound.transport.NetconfTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import java.nio.file.attribute.PosixFilePermissions
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger

@Timeout(60)
class NetworkTopologyRoutesTest {
    @AfterEach
    fun cleanup() {
        runCatching { CredentialStore.clear() }
    }

    private class CountingTransport(
        private val reply: () -> Reply,
    ) : NetconfTransport {
        val rpcs = AtomicInteger()
        override val protocol: String get() = "fake"

        override suspend fun rpc(request: Rpc): Reply {
            rpcs.incrementAndGet()
            return reply()
        }

        override fun close() {}
    }

    private class Fixture(
        dir: Path,
    ) : AutoCloseable {
        val store = SqliteStore.open(dir.resolve("oecm.db"))
        val devices = FileDeviceTable.open(dir.resolve("devices"))
        val catalog = DeviceCatalog(devices)
        val audit = InMemoryAuditLog()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val clock: Clock = Clock.fixed(Instant.parse("2026-12-17T11:00:00Z"), ZoneOffset.UTC)
        val transport =
            CountingTransport {
                Reply(
                    """<data xmlns="urn:ietf:params:xml:ns:netconf:base:1.0">""" +
                        """<links xmlns="urn:huawei:params:xml:ns:yang:oxc-cross">""" +
                        """<link><src-port>PORT-1-1-1</src-port><dst-port>PORT-1-1-5</dst-port>""" +
                        """<cross-mode>TWO_WAY</cross-mode><src-dst-state>LINK_UP</src-dst-state>""" +
                        """<dst-src-state>LINK_UP</dst-src-state>""" +
                        """</link></links></data>""",
                )
            }
        val service =
            OxcTopologyService(
                store = store,
                catalog = { catalog },
                env = emptyMap(),
                clock = clock,
                transportFactory = { _, _, _ -> transport },
                parentScope = scope,
                autoSchedule = false,
            )
        val authFile: Path = dir.resolve("api-auth.tsv")
        val server: HttpApiServer
        val port: Int
        val client: HttpClient = HttpClient.newHttpClient()

        init {
            Files.createFile(
                authFile,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
            )
            Files.writeString(
                authFile,
                listOf(
                    "tok-human-0123456789 operator human",
                    "tok-agent-0123456789 dsh-agent agent",
                    "tok-viewonly-0123456789 operator human device.read",
                ).joinToString("\n") + "\n",
            )
            server =
                HttpApiServer(
                    requestedPort = 0,
                    verifier = ApiTokenFile.loadOrCreate(authFile, registerForRedaction = false).verifier(),
                    audit = ApiAccessAudit(audit, clock),
                )
            NetworkTopologyRoutes.register(server, service, audit, clock)
            port = server.start()
        }

        fun addDevice(
            id: String,
            host: String,
        ) {
            devices.create(id, host, 830, "SHA256:ok", "test")
            CredentialStore.store(
                DeviceCredential(host = id, username = "u", password = Secret.of("p".toCharArray())),
            )
        }

        fun post(
            path: String,
            token: String,
            body: String,
            contentType: String? = "application/json",
        ): HttpResponse<String> {
            val b =
                HttpRequest
                    .newBuilder(URI("http://127.0.0.1:$port$path"))
                    .header("Authorization", "Bearer $token")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
            if (contentType != null) b.header("Content-Type", contentType)
            return client.send(b.build(), HttpResponse.BodyHandlers.ofString())
        }

        fun get(
            path: String,
            token: String,
        ): HttpResponse<String> {
            val b =
                HttpRequest
                    .newBuilder(URI("http://127.0.0.1:$port$path"))
                    .header("Authorization", "Bearer $token")
                    .GET()
            return client.send(b.build(), HttpResponse.BodyHandlers.ofString())
        }

        override fun close() {
            runCatching { server.close() }
            runCatching { service.close() }
            scope.cancel()
        }
    }

    private fun body(requestId: String = "Send_Alg_Topo"): String =
        """
        {"version":"v4.0.261230","request_id":"$requestId","message_type":"IMPORT_FULL_TOPO",
         "topology":{"super_pod_id":"NULL",
           "oxc_nodes":[{"node_id":"192.0.2.10","port_num":272}],
           "leaf_nodes":[{"node_id":"192.0.2.21","group_id":"1"},{"node_id":"192.0.2.22","group_id":"2"}],
           "edges":[
             {"a_node_id":"192.0.2.10","a_node_port_id":"1","b_node_id":"192.0.2.21","b_node_port_id":"400GE1/0/17"},
             {"a_node_id":"192.0.2.22","a_node_port_id":"400GE1/0/18","b_node_id":"192.0.2.10","b_node_port_id":"5"}
           ],
           "full_oxc_crosses":[{"node_id":"192.0.2.10","a_port_id":"1","b_port_id":"99","marker":"BODY_SECRET_MARKER"}]}}
        """.trimIndent()

    @Test
    @DisplayName("鉴权：Agent 可看视图但不能导入/刷新；仅 device.read 令牌可看不可刷新；导入要求专用能力")
    fun capabilityMatrix(
        @TempDir dir: Path,
    ) {
        val f = Fixture(dir)
        try {
            f.addDevice("dev-oxc", "192.0.2.10")
            val human = "tok-human-0123456789"
            val agent = "tok-agent-0123456789"
            val viewOnly = "tok-viewonly-0123456789"

            // 未导入时：查看 200 NOT_IMPORTED；刷新 409。
            val notImported = f.get(NetworkTopologyRoutes.PATH_VIEW, human)
            assertEquals(200, notImported.statusCode(), notImported.body())
            assertEquals("""{"state":"NOT_IMPORTED","revision":0}""", notImported.body())
            assertEquals("no-store", notImported.headers().firstValue("Cache-Control").orElse(""))
            val refreshBefore = f.post(NetworkTopologyRoutes.PATH_REFRESH, human, "{}")
            assertEquals(409, refreshBefore.statusCode(), refreshBefore.body())
            assertTrue(refreshBefore.body().contains("topology_not_imported"), refreshBefore.body())

            // Agent 导入/刷新 403，且一次设备都不碰。
            assertEquals(403, f.post(NetworkTopologyRoutes.PATH_IMPORT, agent, body()).statusCode())
            assertEquals(403, f.post(NetworkTopologyRoutes.PATH_REFRESH, agent, "{}").statusCode())
            assertEquals(0, f.transport.rpcs.get())

            // 人导入成功；Agent 用 device.read 能看缓存。
            val imp = f.post(NetworkTopologyRoutes.PATH_IMPORT, human, body())
            assertEquals(200, imp.statusCode(), imp.body())
            assertTrue(imp.body().contains("\"revision\":1"), imp.body())
            assertTrue(imp.body().contains("\"changed\":true"), imp.body())
            assertTrue(imp.body().contains("\"mappedPortCount\":2"), imp.body())
            assertEquals(200, f.get(NetworkTopologyRoutes.PATH_VIEW, agent).statusCode())

            // 收窄到 device.read 的人令牌：可看，不能刷新（缺 network.topology.refresh）。
            assertEquals(200, f.get(NetworkTopologyRoutes.PATH_VIEW, viewOnly).statusCode())
            val deniedRefresh = f.post(NetworkTopologyRoutes.PATH_REFRESH, viewOnly, "{}")
            assertEquals(403, deniedRefresh.statusCode(), deniedRefresh.body())
            assertTrue(deniedRefresh.body().contains("network.topology.refresh"), deniedRefresh.body())
            // 缺少 device.read 的令牌连视图都不行（用 Agent 能力上限不含导入/刷新；另测 401）。
            assertEquals(401, f.get(NetworkTopologyRoutes.PATH_VIEW, "bad-token").statusCode())
        } finally {
            f.close()
        }
    }

    @Test
    @DisplayName("导入校验：415/400/422/409 与 If-Match；请求体不进审计；各类失败均不改旧版本")
    fun importErrorsAndAudit(
        @TempDir dir: Path,
    ) {
        val f = Fixture(dir)
        try {
            f.addDevice("dev-oxc", "192.0.2.10")
            val human = "tok-human-0123456789"
            assertEquals(
                415,
                f.post(NetworkTopologyRoutes.PATH_IMPORT, human, body(), contentType = "text/plain").statusCode(),
            )
            assertEquals(400, f.post(NetworkTopologyRoutes.PATH_IMPORT, human, "{bad json").statusCode())
            val badVersion =
                f.post(
                    NetworkTopologyRoutes.PATH_IMPORT,
                    human,
                    """{"version":"v9","request_id":"req-bad","message_type":"IMPORT_FULL_TOPO","topology":{"oxc_nodes":[],"edges":[]}}""",
                )
            assertEquals(422, badVersion.statusCode(), badVersion.body())
            assertTrue(badVersion.body().contains("\"code\":\"unsupported_version\""), badVersion.body())
            assertEquals("version", Regex("\"path\":\"([^\"]+)\"").find(badVersion.body())?.groupValues?.get(1))

            // 首个成功版本。
            val ok = f.post(NetworkTopologyRoutes.PATH_IMPORT, human, body())
            assertEquals(200, ok.statusCode(), ok.body())
            assertEquals(
                1,
                f.store.networkTopology
                    .meta()!!
                    .revision,
            )

            // If-Match 过时 ⇒ 409 并返回当前 revision，旧版本不变。
            val stale =
                HttpRequest
                    .newBuilder(URI("http://127.0.0.1:${f.port}${NetworkTopologyRoutes.PATH_IMPORT}"))
                    .header("Authorization", "Bearer $human")
                    .header("Content-Type", "application/json")
                    .header("If-Match", "\"99\"")
                    .POST(HttpRequest.BodyPublishers.ofString(body("req-stale")))
                    .build()
            val staleRes = f.client.send(stale, HttpResponse.BodyHandlers.ofString())
            assertEquals(409, staleRes.statusCode(), staleRes.body())
            assertTrue(staleRes.body().contains("\"revision\":1"), staleRes.body())
            assertEquals(
                1,
                f.store.networkTopology
                    .meta()!!
                    .revision,
            )

            // 冲突映射（422 port_mapping_conflict）不替换旧拓扑。
            val conflict =
                body("req-conflict").replace(
                    "\"b_node_port_id\":\"5\"",
                    "\"b_node_port_id\":\"1\"",
                )
            val conflictRes = f.post(NetworkTopologyRoutes.PATH_IMPORT, human, conflict)
            assertEquals(422, conflictRes.statusCode(), conflictRes.body())
            assertEquals(
                1,
                f.store.networkTopology
                    .meta()!!
                    .revision,
            )
            assertEquals(
                2,
                f.store.networkTopology
                    .attachments()
                    .size,
            )

            // 审计：动作级记录存在且字段受控；请求体/full_oxc_crosses 标记绝不出现。
            val imports = f.audit.snapshot().filter { it.action == NetworkTopologyRoutes.ACTION_IMPORT }
            assertTrue(imports.any { it.result == "ok" }, imports.toString())
            val okAudit = imports.last { it.result == "ok" }
            assertEquals("Send_Alg_Topo", okAudit.detail["requestId"])
            assertEquals("1", okAudit.detail["revision"])
            assertEquals("2", okAudit.detail["mappedPorts"])
            assertFalse(okAudit.detail.values.any { it.contains("BODY_SECRET_MARKER") })
            assertFalse(okAudit.detail.values.any { it.contains("full_oxc_crosses") })
            assertTrue(
                imports.any {
                    it.result == "failed:unsupported_version" &&
                        it.detail["errorCode"] == "unsupported_version"
                },
            )
            assertTrue(
                imports.any {
                    it.result == "failed:revision_mismatch" &&
                        it.detail["errorCode"] == "revision_mismatch"
                },
            )
            assertFalse(
                f.audit
                    .snapshot()
                    .toString()
                    .contains("BODY_SECRET_MARKER"),
            )
        } finally {
            f.close()
        }
    }

    @Test
    @DisplayName("查看不触发 NETCONF；手动刷新 202、缓存视图含 manualRefresh；不存在原始 XML/凭据")
    fun viewCacheAndManualRefresh(
        @TempDir dir: Path,
    ) {
        val f = Fixture(dir)
        try {
            f.addDevice("dev-oxc", "192.0.2.10")
            val human = "tok-human-0123456789"
            val imp = f.post(NetworkTopologyRoutes.PATH_IMPORT, human, body())
            assertEquals(200, imp.statusCode(), imp.body())
            // 等首轮完成（fake transport 立即返回）。
            var viewBody = ""
            val deadline = System.nanoTime() + 5_000_000_000L
            while (System.nanoTime() < deadline) {
                viewBody = f.get(NetworkTopologyRoutes.PATH_VIEW, human).body()
                if (viewBody.contains("\"status\":\"FRESH\"")) break
                Thread.sleep(10)
            }
            assertTrue(viewBody.contains("\"state\":\"READY\""), viewBody)
            assertTrue(viewBody.contains("\"groupA\":\"1\",\"groupB\":\"2\",\"count\":1"), viewBody)
            assertEquals(1, f.transport.rpcs.get())
            // GET 视图只读缓存，不触发设备读。
            repeat(3) { f.get(NetworkTopologyRoutes.PATH_VIEW, human) }
            assertEquals(1, f.transport.rpcs.get(), "GET 视图不得触发 NETCONF")
            assertFalse(viewBody.contains("PORT-1-1-99"), viewBody)
            assertFalse(viewBody.contains("xmlns"), viewBody)
            assertFalse(viewBody.contains("BODY_SECRET_MARKER"), viewBody)

            val refresh = f.post(NetworkTopologyRoutes.PATH_REFRESH, human, "{}")
            assertEquals(202, refresh.statusCode(), refresh.body())
            assertTrue(refresh.body().contains("\"refreshId\":\"r-1\""), refresh.body())
            assertTrue(refresh.body().contains("\"accepted\":true"), refresh.body())
            assertTrue(refresh.body().contains("\"coalesced\":false"), refresh.body())
            // 非法刷新体（不得传地址/命令）。
            assertEquals(
                400,
                f.post(NetworkTopologyRoutes.PATH_REFRESH, human, """{"host":"192.0.2.99"}""").statusCode(),
            )
            val refreshAudit =
                f.audit.snapshot().last {
                    it.action == NetworkTopologyRoutes.ACTION_REFRESH &&
                        it.result == "ok"
                }
            assertEquals("r-1", refreshAudit.detail["refreshId"])
            assertEquals("1", refreshAudit.detail["revision"])
        } finally {
            f.close()
        }
    }

    @Test
    @DisplayName("导入请求体超过 16 MiB ⇒ 413（不进入解析，不落库）")
    fun oversizedImportIs413(
        @TempDir dir: Path,
    ) {
        val f = Fixture(dir)
        try {
            val human = "tok-human-0123456789"
            // 16 MiB + 1 字节（不构造可解析 JSON，验证在路由上限处即拒绝）。
            val big = ByteArray(NetworkTopologyRoutes.MAX_IMPORT_BODY_BYTES + 1) { ' '.code.toByte() }
            val req =
                HttpRequest
                    .newBuilder(URI("http://127.0.0.1:${f.port}${NetworkTopologyRoutes.PATH_IMPORT}"))
                    .header("Authorization", "Bearer $human")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(big))
                    .build()
            val res = f.client.send(req, HttpResponse.BodyHandlers.ofString())
            assertEquals(413, res.statusCode(), res.body())
            assertEquals(null, f.store.networkTopology.meta())
            assertEquals(0, f.transport.rpcs.get())
        } finally {
            f.close()
        }
    }
}
