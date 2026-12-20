/*
 * OECM — host (test)
 * HTTP 面的协议行为与安全不变量（§9.8 鉴权 / §9.1 审计 / R17 来源）
 *
 * ============================================================================
 * 【本文件的断言分五组，每组防一种"不报错的错误"】
 *
 *  1. **只绑回环**：断言**实际绑定地址**是 127.0.0.1（而不是只断言"能连上"——
 *     能连上在两种情况下都成立，而其中一种是"全网都能连"）。
 *  2. **fail-closed**：无令牌/格式错/令牌错三态各一条，且**断言路由未被执行**
 *     （计数替身：401 之后 handler 的调用次数必须仍是 0）。
 *  3. **来源由服务端判定**：同一个请求头、换令牌 ⇒ 来源随令牌变；
 *     客户端自带的"我是人"头必须被**忽略**。
 *  4. **令牌不回显**：响应体 / 审计 / 日志三处都不含令牌原文。
 *  5. **审计落到了**：主体（user:<id>）与来源（human/agent）与路径/状态都在。
 *
 * ⚠️ 本文件用**真实 HTTP 客户端打真实端口**（`port = 0` 让 OS 分配，不写死端口）：
 *    于是它不依赖 `com.sun.net.httpserver` 的任何实现细节 ——
 *    将来换成 ktor 时，这组断言（连同它的意图）应当原样复用。
 * ============================================================================
 */
package com.oecm.host.web

import com.oecm.host.audit.AuditResult
import com.oecm.host.audit.InMemoryAuditLog
import com.oecm.host.security.CapturingLogBackend
import com.oecm.host.security.Logs
import com.oecm.host.security.Redactor
import com.oecm.host.security.Secret
import com.oecm.host.web.AccessDecision
import com.oecm.host.web.AccessPolicy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger

@Timeout(30)
class HttpApiServerTest {
    private val humanToken = "human-token-0123456789abcdef"
    private val agentToken = "agent-token-0123456789abcdef"

    private val clock = Clock.fixed(Instant.parse("2024-06-01T00:00:00Z"), ZoneOffset.UTC)
    private val auditLog = InMemoryAuditLog()
    private lateinit var capture: CapturingLogBackend

    private fun verifier() =
        ApiTokenVerifier(
            listOf(
                ApiTokenEntry(Secret.of(humanToken), "operator", CallerSource.HUMAN),
                ApiTokenEntry(Secret.of(agentToken), "dsh-agent", CallerSource.AGENT),
            ),
        )

    @BeforeEach
    fun setUp() {
        capture = CapturingLogBackend()
        Logs.install(capture)
    }

    @AfterEach
    fun tearDown() {
        Logs.reset()
        Redactor.resetForTest()
    }

    // ========================================================================
    // 夹具
    // ========================================================================

    /** 起一个只带计数替身路由的服务（`port = 0`：不写死端口）。 */
    private fun serverWithCountingRoute(calls: AtomicInteger = AtomicInteger(0)): Pair<HttpApiServer, AtomicInteger> {
        val s =
            HttpApiServer(
                requestedPort = 0,
                verifier = verifier(),
                audit = ApiAccessAudit(auditLog, clock),
            )
        s.register("GET", "/api/ping", AccessPolicy.custom("test-allow") { _, _ -> AccessDecision.Allow }) {
            calls.incrementAndGet()
            WebResponse.json("""{"pong":true}""")
        }
        s.start()
        return s to calls
    }

    private fun get(
        port: Int,
        path: String,
        authorization: String? = null,
        extra: Map<String, String> = emptyMap(),
    ): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).GET()
        authorization?.let { builder.header("Authorization", it) }
        extra.forEach { (k, v) -> builder.header(k, v) }
        return HttpClient
            .newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build()
            .send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun auditText(): String = auditLog.snapshot().joinToString("\n") { it.toString() }

    // ========================================================================
    // 一、只绑回环
    // ========================================================================

    @Test
    @DisplayName("★ 只监听回环：实际绑定地址必须是 127.0.0.1（不是'能连上'就算过）")
    fun bindsLoopbackOnly() {
        serverWithCountingRoute().first.use { server ->
            val address = server.boundAddress
            assertNotNull(address, "启动后必须能拿到实际绑定地址")
            assertEquals("127.0.0.1", address!!.hostAddress, "必须精确绑定 IPv4 回环（而不是 0.0.0.0）")
            assertTrue(address.isLoopbackAddress, "绑定地址必须是回环地址")
            assertTrue(server.port > 0, "port=0 时 start() 必须返回 OS 分配的实际端口")
        }
    }

    @Test
    @DisplayName("★ 反向证据：本机的非回环地址上**没有**监听（有非回环地址时才跑）")
    fun notListeningOnNonLoopbackAddress() {
        serverWithCountingRoute().first.use { server ->
            val candidates =
                InetAddress
                    .getAllByName(InetAddress.getLocalHost().hostName)
                    .filter { !it.isLoopbackAddress && it.address.size == 4 }
            if (candidates.isEmpty()) {
                // 环境没有非回环地址：这条断言无法构造，如实跳过（而不是假装通过）。
                return@use
            }
            val other = candidates.first()
            // 连自己的非回环地址：应当"连接被拒"（若监听了 0.0.0.0，这里会连上）。
            val refused =
                runCatching {
                    java.net.Socket().use { socket ->
                        socket.connect(InetSocketAddress(other, server.port), 1000)
                    }
                }.isFailure
            assertTrue(refused, "非回环地址 ${other.hostAddress}:${server.port} 不该可连（只允许回环监听）")
        }
    }

    // ========================================================================
    // 二、fail-closed：三种 401，且**路由未被执行**
    // ========================================================================

    @Test
    @DisplayName("★ 无令牌 → 401，且**路由未被执行**（计数替身仍为 0）")
    fun missingTokenIsRejectedBeforeRouting() {
        val (server, calls) = serverWithCountingRoute()
        server.use {
            val res = get(server.port, "/api/ping")

            assertEquals(401, res.statusCode(), "无令牌必须 401：${res.body()}")
            assertEquals(0, calls.get(), "401 之后 handler 不得被执行（fail-closed）")
            assertEquals("Bearer", res.headers().firstValue("WWW-Authenticate").orElse(null))
            val record = auditLog.snapshot().single()
            assertEquals(AuditResult.REJECTED, record.result)
            assertEquals(RejectReason.MISSING.wire, record.detail["reason"])
        }
    }

    @Test
    @DisplayName("★ 令牌格式错 → 401，且**路由未被执行**")
    fun malformedHeaderIsRejectedBeforeRouting() {
        val (server, calls) = serverWithCountingRoute()
        server.use {
            // Basic 方案（会让"来源"退化成一个共享口令，故不支持）
            val basic = get(server.port, "/api/ping", authorization = "Basic aHVtYW4=")
            // 说是 Bearer 但令牌为空
            val empty = get(server.port, "/api/ping", authorization = "Bearer ")

            assertEquals(401, basic.statusCode(), "Basic 方案必须被拒（只支持 Bearer）")
            assertEquals(401, empty.statusCode(), "Bearer 后空令牌必须被拒")
            assertEquals(0, calls.get(), "格式错时 handler 不得被执行")
            assertTrue(
                auditLog.snapshot().all { it.detail["reason"] == RejectReason.MALFORMED.wire },
                "两条都应记 malformed：${auditLog.snapshot().map { it.detail["reason"] }}",
            )
        }
    }

    @Test
    @DisplayName("★ 令牌不匹配 → 401，且**路由未被执行**")
    fun wrongTokenIsRejectedBeforeRouting() {
        val (server, calls) = serverWithCountingRoute()
        server.use {
            val res = get(server.port, "/api/ping", authorization = "Bearer this-is-not-a-valid-token-xxx")

            assertEquals(401, res.statusCode())
            assertEquals(0, calls.get(), "令牌错时 handler 不得被执行")
            val record = auditLog.snapshot().single()
            assertEquals(RejectReason.UNAUTHORIZED.wire, record.detail["reason"])
            // ⚠️ 被拒请求也要有主体：核心的 HTTP 面自己（不伪造一个用户）
            assertEquals("system:${ApiAccessAudit.SUBJECT_JOB}", record.subjectId)
            assertEquals("unauthenticated", record.detail["caller"])
        }
    }

    @Test
    @DisplayName("★ 401 先于路由：**未知路径** + 无令牌仍是 401（不暴露路径是否存在）")
    fun authPrecedesRoutingSoUnknownPathsAreNotEnumerable() {
        val (server, calls) = serverWithCountingRoute()
        server.use {
            val res = get(server.port, "/api/does-not-exist")

            assertEquals(401, res.statusCode(), "未鉴权时不应回答 404（那会让人枚举出存在哪些路径）")
            assertEquals(0, calls.get())
        }
    }

    // ========================================================================
    // 三、执行来源由**服务端**判定
    // ========================================================================

    @Test
    @DisplayName("★★ 来源随**令牌**变：同一个请求头 + Agent 令牌 → 审计记 agent（客户端无法伪称）")
    fun sourceIsDeterminedByTokenNotByClientClaim() {
        val (server, calls) = serverWithCountingRoute()
        server.use {
            // 客户端**声称**自己是人（还顺手声称了别人的身份）——两者都必须被忽略
            val res =
                get(
                    server.port,
                    "/api/ping",
                    authorization = "Bearer $agentToken",
                    extra = mapOf("X-OECM-Source" to "human", "X-OECM-User" to "operator"),
                )

            assertEquals(200, res.statusCode())
            assertEquals(1, calls.get())
            val record = auditLog.snapshot().single()
            assertEquals("user:dsh-agent", record.subjectId, "主体必须来自令牌映射，而不是请求头")
            assertEquals("agent", record.detail["source"], "来源必须来自令牌映射（声称的头被忽略）")
            assertEquals("http", record.detail["via"])
        }
    }

    @Test
    @DisplayName("★ 人令牌 → source=human（两条令牌的来源各自独立）")
    fun humanTokenRecordsHumanSource() {
        val (server, _) = serverWithCountingRoute()
        server.use {
            assertEquals(200, get(server.port, "/api/ping", authorization = "Bearer $humanToken").statusCode())
            val record = auditLog.snapshot().single()
            assertEquals("user:operator", record.subjectId)
            assertEquals("human", record.detail["source"])
        }
    }

    // ========================================================================
    // 四、令牌不回显（响应 / 审计 / 日志三处）
    // ========================================================================

    @Test
    @DisplayName("★★ 令牌不回显：响应体、审计、日志里都不含令牌原文（对**错令牌**同样成立）")
    fun tokenNeverEchoed() {
        Redactor.registerSecret(Secret.of(humanToken))
        Redactor.registerSecret(Secret.of(agentToken))
        val wrong = "wrong-token-abcdef0123456789"
        val (server, _) = serverWithCountingRoute()
        server.use {
            val ok = get(server.port, "/api/ping", authorization = "Bearer $humanToken")
            val bad = get(server.port, "/api/ping", authorization = "Bearer $wrong")

            for (text in listOf(ok.body(), bad.body(), auditText(), capture.joinedText())) {
                assertFalse(text.contains(humanToken), "不得回显有效令牌：$text")
                assertFalse(text.contains(agentToken), "不得回显 Agent 令牌：$text")
                assertFalse(text.contains(wrong), "不得回显被拒令牌（它可能是别的部署的真令牌）：$text")
            }
            // 审计里也不许出现"令牌长度/前缀"这类可用于爆破的片段
            assertFalse(auditText().contains(wrong.substring(0, 8)), "不得回显被拒令牌的前缀")
        }
    }

    // ========================================================================
    // 五、404 / 405 / 500 与审计结果映射
    // ========================================================================

    @Test
    @DisplayName("已鉴权但路径未匹配 → 404（并记审计 rejected）")
    fun unknownPathIs404() {
        val (server, calls) = serverWithCountingRoute()
        server.use {
            val res = get(server.port, "/api/nope", authorization = "Bearer $humanToken")

            assertEquals(404, res.statusCode())
            assertEquals(0, calls.get())
            assertEquals(AuditResult.REJECTED, auditLog.snapshot().single().result)
        }
    }

    @Test
    @DisplayName("路径在但方法不符 → 405（不是 404：两者对调用方的提示完全不同）")
    fun wrongMethodIs405() {
        val (server, _) = serverWithCountingRoute()
        server.use {
            val res =
                HttpClient.newHttpClient().send(
                    HttpRequest
                        .newBuilder(URI("http://127.0.0.1:${server.port}/api/ping"))
                        .header("Authorization", "Bearer $humanToken")
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )

            assertEquals(405, res.statusCode())
            assertTrue(res.body().contains("method_not_allowed"), res.body())
        }
    }

    @Test
    @DisplayName("★ handler 抛异常 → 500，响应体**不含堆栈**（细节只进服务端日志与审计）")
    fun handlerExceptionYields500WithoutStackTrace() {
        val secretDetail = "internal-table-name-xyz"
        val server =
            HttpApiServer(
                requestedPort = 0,
                verifier = verifier(),
                audit = ApiAccessAudit(auditLog, clock),
            )
        server.register("GET", "/api/boom", AccessPolicy.custom("test-allow") { _, _ -> AccessDecision.Allow }) {
            throw IllegalStateException("$secretDetail: 连接池已关闭")
        }
        server.start()
        server.use {
            val res = get(server.port, "/api/boom", authorization = "Bearer $humanToken")

            assertEquals(500, res.statusCode())
            assertTrue(res.body().contains("internal_error"), res.body())
            assertFalse(res.body().contains(secretDetail), "响应体不得泄漏内部细节：${res.body()}")
            assertFalse(res.body().contains("IllegalStateException"), "响应体不得含异常类型名：${res.body()}")
            assertFalse(res.body().contains("at com.oecm"), "响应体不得含堆栈帧：${res.body()}")
            // 但服务端日志里要有（否则这条 500 无从排查）。
            // ⚠️ 细节在日志行的 **error 字段**里（异常对象），不在 message 里 ——
            //    故断言要去看那张字段，而不是 joinedText()（后者只拼 message）。
            val logged = capture.all().any { it.error?.message?.contains(secretDetail) == true }
            assertTrue(logged, "服务端日志必须保留失败细节（脱敏后）：${capture.all().map { it.message }}")
            assertEquals(AuditResult.FAILED, auditLog.snapshot().single().result, "5xx 必须记 failed（不是 rejected）")
        }
    }

    // ========================================================================
    // 六、启动期行为与注册期契约
    // ========================================================================

    @Test
    @DisplayName("★ 端口被占用 ⇒ 启动期失败（不静默换端口）")
    fun portInUseFailsLoudly() {
        // 显式绑回环：与实现绑同一地址，冲突才是确定的（绑 0.0.0.0 在部分内核上不挡回环绑定）
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { occupied ->
            val server =
                HttpApiServer(
                    requestedPort = occupied.localPort,
                    verifier = verifier(),
                    audit = ApiAccessAudit(auditLog, clock),
                )
            val thrown = assertThrows(WebServerStartupException::class.java) { server.start() }
            assertTrue(
                thrown.message!!.contains("无法绑定"),
                "错误信息要说清是绑定失败：${thrown.message}",
            )
            assertInstanceOf(java.io.IOException::class.java, thrown.cause)
        }
    }

    @Test
    @DisplayName("注册期契约：方法白名单 / 路径形状 / 重复路由 / start 之后不得注册")
    fun registrationContract() {
        val server = HttpApiServer(requestedPort = 0, verifier = verifier(), audit = ApiAccessAudit(auditLog, clock))
        assertThrows(IllegalArgumentException::class.java) {
            server.register("GETT", "/api/x", AccessPolicy.custom("test-allow") { _, _ -> AccessDecision.Allow }) {
                WebResponse.json("{}")
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            server.register("GET", "api/x", AccessPolicy.custom("test-allow") { _, _ -> AccessDecision.Allow }) {
                WebResponse.json("{}")
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            server.register("GET", "/api/x?y=1", AccessPolicy.custom("test-allow") { _, _ -> AccessDecision.Allow }) {
                WebResponse.json("{}")
            }
        }
        server.register("GET", "/api/x", AccessPolicy.custom("test-allow") { _, _ -> AccessDecision.Allow }) {
            WebResponse.json("{}")
        }
        assertThrows(IllegalStateException::class.java) {
            server.register("GET", "/api/x", AccessPolicy.custom("test-allow") { _, _ -> AccessDecision.Allow }) {
                WebResponse.json("{}")
            }
        }
        server.start()
        server.use {
            assertThrows(IllegalStateException::class.java) {
                server.register("GET", "/api/y", AccessPolicy.custom("test-allow") { _, _ -> AccessDecision.Allow }) {
                    WebResponse.json("{}")
                }
            }
            assertThrows(IllegalStateException::class.java) { server.start() }
        }
    }

    @Test
    @DisplayName("close 幂等：重复 close 不抛（装配收尾路径必须可重复调用）")
    fun closeIsIdempotent() {
        val (server, _) = serverWithCountingRoute()
        server.close()
        server.close()
        assertEquals(-1, server.port)
    }
}
