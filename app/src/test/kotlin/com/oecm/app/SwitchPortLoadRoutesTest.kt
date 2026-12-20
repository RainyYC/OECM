/*
 * OECM — app (test)
 * 交换机端口负载只读 API：device.read 能力边界、缓存响应、与组网视图/安全代理路径兼容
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
import com.oecm.southbound.transport.cli.CliCommandOutput
import com.oecm.southbound.transport.cli.SwitchCliCommands
import com.oecm.southbound.transport.cli.SwitchCliSession
import com.oecm.southbound.transport.cli.SwitchCliSessionFactory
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
class SwitchPortLoadRoutesTest {
    @AfterEach
    fun cleanup() {
        runCatching { CredentialStore.clear() }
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
        val opens = AtomicInteger()
        val factory =
            SwitchCliSessionFactory { config ->
                opens.incrementAndGet()
                object : SwitchCliSession {
                    override fun runCommands(commands: List<String>): List<CliCommandOutput> {
                        assertTrue(commands.all { SwitchCliCommands.isAllowed(it) })
                        assertTrue(commands.contains(SwitchCliCommands.DISPLAY_INTERFACE_BRIEF))
                        assertTrue(commands.contains(SwitchCliCommands.DISPLAY_FLOW_STAT_CONFIG))
                        return listOf(
                            CliCommandOutput(
                                SwitchCliCommands.DISPLAY_INTERFACE_BRIEF,
                                """
                                Interface                   PHY   Protocol  InUti OutUti   inErrors  outErrors
                                400GE1/0/1:1(200GE)         up    up        0.84% 0.84%          0          0
                                400GE1/0/2:1                up    up        -     0.00%          0          0
                                """.trimIndent(),
                            ),
                            CliCommandOutput(
                                SwitchCliCommands.DISPLAY_FLOW_STAT_CONFIG,
                                """
                                <SW> display current-configuration | include flow-stat
                                set flow-stat interval 300
                                <SW>
                                """.trimIndent(),
                            ),
                        )
                    }

                    override fun close() {}
                }
            }
        val topology =
            OxcTopologyService(
                store = store,
                catalog = { catalog },
                env = emptyMap(),
                clock = clock,
                transportFactory = { _, _, _ ->
                    object : NetconfTransport {
                        override val protocol: String get() = "fake"

                        override suspend fun rpc(request: Rpc): Reply = Reply("<data/>")

                        override fun close() {}
                    }
                },
                parentScope = scope,
                autoSchedule = false,
            )
        val load =
            SwitchPortLoadService(
                topologyProvider = { topology.currentTopologyOrNull() },
                catalog = { catalog },
                env = emptyMap(),
                clock = clock,
                sessionFactory = factory,
                parentScope = scope,
                autoSchedule = false,
            )
        val authFile: Path = dir.resolve("api-auth.tsv")
        val server: HttpApiServer
        val port: Int
        val client: HttpClient = HttpClient.newHttpClient()

        init {
            topology.switchLoadJsonProvider = { load.viewJson() }
            topology.onTopologyInstalled = { load.onTopologyChanged(it) }
            Files.createFile(
                authFile,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
            )
            Files.writeString(
                authFile,
                listOf(
                    "tok-human-0123456789 operator human",
                    "tok-viewonly-0123456789 operator human device.read",
                    "tok-nocap-0123456789 operator human inspection.read",
                ).joinToString("\n") + "\n",
            )
            server =
                HttpApiServer(
                    requestedPort = 0,
                    verifier = ApiTokenFile.loadOrCreate(authFile, registerForRedaction = false).verifier(),
                    audit = ApiAccessAudit(audit, clock),
                )
            NetworkTopologyRoutes.register(server, topology, audit, clock, load)
            port = server.start()
            devices.create("sw-21", "192.0.2.21", 830, "SHA256:ok", "test")
            CredentialStore.store(
                DeviceCredential(host = "sw-21", username = "u", password = Secret.of(SECRET_PASSWORD.toCharArray())),
            )
            val body =
                """
                {"version":"v4.0.261230","request_id":0,"message_type":"IMPORT_FULL_TOPO",
                 "topology":{"ocs_nodes":[{"node_id":"192.0.2.10","port_num":272}],
                   "server_nodes":[{"node_id":"192.0.2.50"}],
                   "leaf_nodes":[{"node_id":"192.0.2.21","group_id":"1"}],
                   "edges":[
                     {"a_node_id":"192.0.2.21","a_node_port_id":"400GE1/0/1:1","b_node_id":"192.0.2.50","b_node_port_id":"eth0"},
                     {"a_node_id":"192.0.2.21","a_node_port_id":"400GE1/0/2:1","b_node_id":"192.0.2.10","b_node_port_id":"Shelf0-1-P1OM256-1(R01/T01)"}
                   ],
                   "full_ocs_crosses":[]}}
                """.trimIndent()
            assertEquals(200, post(NetworkTopologyRoutes.PATH_IMPORT, "tok-human-0123456789", body).statusCode())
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

        fun post(
            path: String,
            token: String,
            body: String,
        ): HttpResponse<String> {
            val b =
                HttpRequest
                    .newBuilder(URI("http://127.0.0.1:$port$path"))
                    .header("Authorization", "Bearer $token")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
            return client.send(b.build(), HttpResponse.BodyHandlers.ofString())
        }

        fun waitFor(
            timeoutMs: Long = 5_000,
            condition: () -> Boolean,
        ) {
            val deadline = System.nanoTime() + timeoutMs * 1_000_000
            while (!condition()) {
                if (System.nanoTime() > deadline) error("等待条件超时（${timeoutMs}ms）")
                Thread.sleep(10)
            }
        }

        override fun close() {
            runCatching { server.close() }
            runCatching { load.close() }
            runCatching { topology.close() }
            scope.cancel()
        }
    }

    @Test
    @DisplayName("只读负载 API：device.read 鉴权、缓存响应、无凭据/令牌泄漏；视图内嵌同一负载快照")
    fun portLoadApiAuthAndCache(
        @TempDir dir: Path,
    ) {
        val f = Fixture(dir)
        try {
            f.waitFor {
                val r = f.get(NetworkTopologyRoutes.PATH_PORT_LOAD, "tok-viewonly-0123456789")
                r.statusCode() == 200 && r.body().contains("\"status\":\"FRESH\"")
            }
            val res = f.get(NetworkTopologyRoutes.PATH_PORT_LOAD, "tok-viewonly-0123456789")
            assertEquals(200, res.statusCode(), res.body())
            assertEquals("no-store", res.headers().firstValue("Cache-Control").orElse(""))
            val body = res.body()
            assertTrue(body.contains("\"switchId\":\"192.0.2.21\""), body)
            assertTrue(body.contains("\"port\":\"400GE1/0/1:1\""), body)
            assertTrue(body.contains("\"inUti\":0.84,\"outUti\":0.84"), body)
            val switchPart = body.substringBefore("],\"links\":[")
            assertFalse(switchPart.contains("eth0"), "Server 端口不得进入交换机负载表：$body")
            assertFalse(switchPart.contains("Shelf0-1"), "OCS 端口不得进入交换机负载表：$body")
            assertTrue(body.contains("\"role\":\"SERVER\",\"port\":\"eth0\""), "连线数据应包含到 Server 的连接：$body")
            assertFalse(body.contains(SECRET_PASSWORD))
            assertFalse(body.contains("tok-viewonly"))
            // 缓存读取不触发新会话。
            val opensBefore = f.opens.get()
            repeat(
                3,
            ) { assertEquals(200, f.get(NetworkTopologyRoutes.PATH_PORT_LOAD, "tok-viewonly-0123456789").statusCode()) }
            assertEquals(opensBefore, f.opens.get(), "GET 缓存不得触发设备采集")

            // 组网视图（DSH 既有固定代理路径）同时返回负载快照。
            val view = f.get(NetworkTopologyRoutes.PATH_VIEW, "tok-viewonly-0123456789")
            assertEquals(200, view.statusCode(), view.body())
            assertTrue(view.body().contains("\"switchLoad\":{"), view.body())
            assertTrue(view.body().contains("\"inUti\":0.84"), view.body())
            assertFalse(view.body().contains(SECRET_PASSWORD))

            // 缺 device.read 的能力令牌被拒；坏令牌 401。
            val denied = f.get(NetworkTopologyRoutes.PATH_PORT_LOAD, "tok-nocap-0123456789")
            assertEquals(403, denied.statusCode(), denied.body())
            assertTrue(denied.body().contains("device.read"), denied.body())
            assertEquals(401, f.get(NetworkTopologyRoutes.PATH_PORT_LOAD, "bad-token").statusCode())
            // 审计与响应均不含口令/令牌。
            val auditText = f.audit.snapshot().toString()
            assertFalse(auditText.contains(SECRET_PASSWORD))
            assertFalse(auditText.contains("tok-viewonly"))
        } finally {
            f.close()
        }
    }

    @Test
    @DisplayName("未导入拓扑：负载 API 返回 NOT_IMPORTED，不伪装成 0")
    fun notImported(
        @TempDir dir: Path,
    ) {
        val f = Fixture(dir)
        try {
            // 用一个没有导入过拓扑的新服务验证极端响应。
            val emptyStore = SqliteStore.open(dir.resolve("empty.db"))
            val emptyTopology =
                OxcTopologyService(
                    store = emptyStore,
                    catalog = { f.catalog },
                    env = emptyMap(),
                    clock = f.clock,
                    transportFactory = { _, _, _ ->
                        object : NetconfTransport {
                            override val protocol: String get() = "fake"

                            override suspend fun rpc(request: Rpc): Reply = Reply("<data/>")

                            override fun close() {}
                        }
                    },
                    parentScope = f.scope,
                    autoSchedule = false,
                )
            val emptyLoad =
                SwitchPortLoadService(
                    topologyProvider = { emptyTopology.currentTopologyOrNull() },
                    catalog = { f.catalog },
                    env = emptyMap(),
                    clock = f.clock,
                    sessionFactory = f.factory,
                    parentScope = f.scope,
                    autoSchedule = false,
                )
            assertEquals("""{"state":"NOT_IMPORTED","revision":0}""", emptyLoad.viewJson())
            emptyLoad.close()
            emptyTopology.close()
        } finally {
            f.close()
        }
    }

    companion object {
        private const val SECRET_PASSWORD = "S3cr3t-Route-Test!"
    }
}
