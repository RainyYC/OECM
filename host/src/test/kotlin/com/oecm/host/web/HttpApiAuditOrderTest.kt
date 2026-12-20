/*
 * OECM — host (test)
 * ★★ 响应与审计的**次序**：调用方**拿到响应**时，审计里必须**已经**有这次尝试（t67）
 *
 * ============================================================================
 * 【为什么要有这组用例（真实故障，不是假想）】
 *
 * `t66` 撞到过一条偶发：`HttpApiServerTest > handler 抛异常 → 500` 在
 * `auditLog.snapshot().single()` 处抛 `NoSuchElementException: List is empty`。
 * 根因从代码即可确定：**每一个出口都是"先 respond、后审计"**
 * ⇒ 客户端可能在审计落库**之前**就拿到了响应 ⇒ 那条断言是在跟服务端线程**赛跑**。
 *
 * 【为什么它不只是"测试不稳"】
 * §9.1 要求"每一次尝试都留痕"，而本仓的纪律是**失败也要留痕**（t53）。
 * respond-then-audit 的窗口是**真实且不可修补**的：响应一发出就**无法收回**，
 * 而审计记录可能**永远缺失**（崩在两者之间 / 进程被 kill）
 * ⇒ 调用方**已经拿到 500**，审计里却查不到这次尝试 —— 对最需要现场的分支尤其致命。
 * ⇒ 结论：**关窗口**（产品侧改成"审计先落库、后 respond"），而不是让测试去容忍它。
 *
 * 【这组用例怎么做到"不赛跑"（t47/t49 的手法：把窗口撑成确定的一段）】
 *   · 审计替身 [GatedAuditLog] 在 `append` 里**先门住**（有界等待，最多 [HOLD_MILLIS]），
 *     由测试在**取完证据之后**放行；
 *   · ⇒ 修复前：`respond` 先发生 ⇒ 调用方拿到响应时，审计那条 append **必然还被门着**
 *     ⇒ 断言**稳定红**（不是"多跑几轮偶尔红"）；
 *   · ⇒ 修复后：`respond` 只能在 append 返回之后发生 ⇒ 调用方拿到响应时审计**必已落库**
 *     ⇒ 断言**稳定绿**。
 *   ⚠️ 用例里**没有 sleep、没有轮询**：门闩只在"测试替身"内部，且**有界**；
 *      断言本身是"拿到响应就立刻读"，**不等**它出现（等出来的绿是假绿）。
 * ============================================================================
 */
package com.oecm.host.web

import com.oecm.host.audit.AuditLog
import com.oecm.host.audit.AuditRecord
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
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.NoSuchElementException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@Timeout(60)
class HttpApiAuditOrderTest {
    private val humanToken = "human-token-0123456789abcdef"

    private val clock = Clock.fixed(Instant.parse("2024-06-01T00:00:00Z"), ZoneOffset.UTC)
    private lateinit var capture: CapturingLogBackend

    private fun verifier() =
        ApiTokenVerifier(
            listOf(ApiTokenEntry(Secret.of(humanToken), "operator", CallerSource.HUMAN)),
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
    // 替身
    // ========================================================================

    /**
     * 门闩式审计：`append` 先门住（**有界**），由测试放行，再落到真日志。
     *
     * ⚠️ 它**不改判据**：落库的内容与真日志完全一致（只是**晚一点**）。
     *    判据是"调用方拿到响应时审计在不在"，而不是"审计快不快"。
     */
    private class GatedAuditLog(
        private val delegate: AuditLog = InMemoryAuditLog(),
        private val holdMillis: Long = 400,
    ) : AuditLog {
        val entered = CountDownLatch(1)
        private val release = CountDownLatch(1)

        /** 有界等待走满 ⇒ 说明这次 append 进来时**还没有**响应发出（修复后的正常形态）。 */
        @Volatile
        var heldUntilTimeout: Boolean = false
            private set

        override fun append(record: AuditRecord): AuditRecord {
            entered.countDown()
            if (!release.await(holdMillis, TimeUnit.MILLISECONDS)) heldUntilTimeout = true
            return delegate.append(record)
        }

        fun releaseNow() {
            release.countDown()
        }

        override fun snapshot(): List<AuditRecord> = delegate.snapshot()

        override val size: Int get() = delegate.size

        override fun verifyIntegrity() = delegate.verifyIntegrity()
    }

    /** 一条都不落的审计替身（**反向对照**用：证明断言不是空转）。 */
    private class DroppingAuditLog : AuditLog {
        override fun append(record: AuditRecord): AuditRecord = record

        override fun snapshot(): List<AuditRecord> = emptyList()

        override val size: Int get() = 0

        override fun verifyIntegrity() = com.oecm.host.audit.TamperReport.OK
    }

    /** 写不进去的审计替身（**反向对照**用：fail-closed 的证据）。 */
    private class ThrowingAuditLog : AuditLog {
        override fun append(record: AuditRecord): AuditRecord = throw IllegalStateException("审计落地失败（注入）")

        override fun snapshot(): List<AuditRecord> = emptyList()

        override val size: Int get() = 0

        override fun verifyIntegrity() = com.oecm.host.audit.TamperReport.OK
    }

    private fun serverWith(
        audit: AuditLog,
        configure: (HttpApiServer) -> Unit,
    ): HttpApiServer {
        val server =
            HttpApiServer(
                requestedPort = 0,
                verifier = verifier(),
                audit = ApiAccessAudit(audit, clock),
            )
        configure(server)
        server.start()
        return server
    }

    /**
     * ★ 判据本体：**调用方一拿到响应就立刻读审计**（不等、不轮询）。
     *
     * 返回值就是"这次尝试在审计里的那一条"；没有 ⇒ `NoSuchElementException`（正是 t66 撞到的那条）。
     * ⚠️ 反向对照用的也是这个函数（见末尾两条用例）—— 同一个判据，两种结果。
     */
    private fun auditAlreadyThereWhenCallerHasTheAnswer(audit: AuditLog): AuditRecord = audit.snapshot().single()

    private fun request(
        port: Int,
        path: String,
        method: String = "GET",
        authorization: String? = null,
    ): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
        authorization?.let { builder.header("Authorization", it) }
        val http =
            when (method) {
                "GET" -> builder.GET().build()
                "POST" -> builder.POST(HttpRequest.BodyPublishers.ofString("{}")).build()
                else -> error("夹具只支持 GET/POST")
            }
        return HttpClient
            .newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build()
            .send(http, HttpResponse.BodyHandlers.ofString())
    }

    /**
     * 走一个分支、拿到响应、**立刻**读审计，然后按 [check] 校验那一条。
     *
     * ⚠️ 门闩的放行放在 `finally`：即使断言失败也不把服务端线程吊住（不许静默，也不许挂死）。
     */
    private fun assertAuditExistsWhenCallerHasTheAnswer(
        gate: GatedAuditLog,
        configure: (HttpApiServer) -> Unit,
        request: (Int) -> HttpResponse<String>,
        check: (AuditRecord) -> Unit,
    ) {
        val server = serverWith(gate, configure)
        try {
            val res = request(server.port) // ← 调用方拿到响应（修复前：审计那条 append 还被门着）
            val record =
                try {
                    auditAlreadyThereWhenCallerHasTheAnswer(gate)
                } catch (e: NoSuchElementException) {
                    throw AssertionError(
                        "★ 调用方已经拿到响应（status=${res.statusCode()}），但审计里**还没有**这次尝试 —— " +
                            "这正是 §9.1「每一次尝试都留痕」被破坏的形态（t66 的偶发就是它）。" +
                            "门闩是否走满超时（说明 append 进来时还没有响应发出）=${gate.heldUntilTimeout}；" +
                            "已记条数=${gate.snapshot().size}",
                        e,
                    )
                }
            check(record)
        } finally {
            gate.releaseNow()
            server.close()
        }
    }

    // ========================================================================
    // 逐分支：调用方拿到响应时，审计必须已经在
    // ========================================================================

    @Test
    @DisplayName("★ 401 缺令牌：拿到 401 时审计里必须已有这次尝试（rejected / missing）")
    fun missingTokenIsAuditedBeforeTheResponse() {
        val gate = GatedAuditLog()
        assertAuditExistsWhenCallerHasTheAnswer(
            gate,
            configure = {
                it.register("GET", "/api/ping", AccessPolicy.custom("test-allow") { _, _ -> AccessDecision.Allow }) {
                    WebResponse.json("""{"pong":true}""")
                }
            },
            request = { port -> request(port, "/api/ping") },
            check = { rec ->
                assertEquals(AuditResult.REJECTED, rec.result, rec.toString())
                assertEquals("missing", rec.detail["reason"], rec.toString())
                assertEquals("401", rec.detail["status"], rec.toString())
            },
        )
    }

    @Test
    @DisplayName("★ 401 令牌无效：拿到 401 时审计里必须已有这次尝试（rejected / unauthorized）")
    fun invalidTokenIsAuditedBeforeTheResponse() {
        val gate = GatedAuditLog()
        assertAuditExistsWhenCallerHasTheAnswer(
            gate,
            configure = {
                it.register("GET", "/api/ping", AccessPolicy.custom("test-allow") { _, _ -> AccessDecision.Allow }) {
                    WebResponse.json("""{"pong":true}""")
                }
            },
            request = { port -> request(port, "/api/ping", authorization = "Bearer wrong-token") },
            check = { rec ->
                assertEquals(AuditResult.REJECTED, rec.result, rec.toString())
                assertEquals("unauthorized", rec.detail["reason"], rec.toString())
            },
        )
    }

    @Test
    @DisplayName("★ 404：拿到 404 时审计里必须已有这次尝试")
    fun notFoundIsAuditedBeforeTheResponse() {
        val gate = GatedAuditLog()
        assertAuditExistsWhenCallerHasTheAnswer(
            gate,
            configure = {
                it.register("GET", "/api/ping", AccessPolicy.custom("test-allow") { _, _ -> AccessDecision.Allow }) {
                    WebResponse.json("""{"pong":true}""")
                }
            },
            request = { port -> request(port, "/api/nope", authorization = "Bearer $humanToken") },
            check = { rec ->
                assertEquals("404", rec.detail["status"], rec.toString())
                assertEquals(AuditResult.REJECTED, rec.result, rec.toString())
            },
        )
    }

    @Test
    @DisplayName("★ 405：拿到 405 时审计里必须已有这次尝试")
    fun methodNotAllowedIsAuditedBeforeTheResponse() {
        val gate = GatedAuditLog()
        assertAuditExistsWhenCallerHasTheAnswer(
            gate,
            configure = {
                it.register("GET", "/api/ping", AccessPolicy.custom("test-allow") { _, _ -> AccessDecision.Allow }) {
                    WebResponse.json("""{"pong":true}""")
                }
            },
            request = { port -> request(port, "/api/ping", method = "POST", authorization = "Bearer $humanToken") },
            check = { rec ->
                assertEquals("405", rec.detail["status"], rec.toString())
            },
        )
    }

    @Test
    @DisplayName("★★ 500（handler 抛异常）：拿到 500 时审计里必须已有这次尝试（failed）——t66 撞的就是这条")
    fun handlerFailureIsAuditedBeforeTheResponse() {
        val gate = GatedAuditLog()
        assertAuditExistsWhenCallerHasTheAnswer(
            gate,
            configure = {
                it.register("GET", "/api/boom", AccessPolicy.custom("test-allow") { _, _ -> AccessDecision.Allow }) {
                    throw IllegalStateException("连接池已关闭")
                }
            },
            request = { port -> request(port, "/api/boom", authorization = "Bearer $humanToken") },
            check = { rec ->
                assertEquals(AuditResult.FAILED, rec.result, rec.toString())
                assertEquals("500", rec.detail["status"], rec.toString())
            },
        )
    }

    @Test
    @DisplayName("★ 200：拿到 200 时审计里必须已有这次尝试（ok）")
    fun okIsAuditedBeforeTheResponse() {
        val gate = GatedAuditLog()
        assertAuditExistsWhenCallerHasTheAnswer(
            gate,
            configure = {
                it.register("GET", "/api/ping", AccessPolicy.custom("test-allow") { _, _ -> AccessDecision.Allow }) {
                    WebResponse.json("""{"pong":true}""")
                }
            },
            request = { port -> request(port, "/api/ping", authorization = "Bearer $humanToken") },
            check = { rec ->
                assertEquals(AuditResult.OK, rec.result, rec.toString())
                assertEquals("200", rec.detail["status"], rec.toString())
            },
        )
    }

    @Test
    @DisplayName("★ 请求体超限 → 500，且审计里【有】这次尝试（应答了 500 就必须留痕）")
    fun oversizedBodyIsAudited() {
        // 这一条与次序无关，钉的是"**应答了 500 就一定要留痕**"这条性质本身：
        //   请求体超限是在 `requestOf` 里抛的，今天落在 **handler 那一支** try 里
        //   （⇒ 已经会审计，只是"先 respond 后审计"）；本用例把"必须留痕"这半条**钉死**。
        val gate = GatedAuditLog()
        val server =
            serverWith(gate) {
                it.register("POST", "/api/upload", AccessPolicy.custom("test-allow") { _, _ -> AccessDecision.Allow }) {
                    WebResponse.json("""{"ok":true}""")
                }
            }
        try {
            val body = "x".repeat(HttpApiServer.MAX_BODY_BYTES + 1)
            val http =
                HttpRequest
                    .newBuilder(URI("http://127.0.0.1:${server.port}/api/upload"))
                    .header("Authorization", "Bearer $humanToken")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build()
            val res =
                HttpClient
                    .newBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .build()
                    .send(http, HttpResponse.BodyHandlers.ofString())
            assertEquals(500, res.statusCode(), res.body())
            val rec = auditAlreadyThereWhenCallerHasTheAnswer(gate)
            assertEquals(AuditResult.FAILED, rec.result, rec.toString())
            assertEquals("500", rec.detail["status"], rec.toString())
            assertEquals("POST", rec.detail["method"], rec.toString())
        } finally {
            gate.releaseNow()
            server.close()
        }
    }

    // ========================================================================
    // ★★ 反向对照：证明判据抓得住"审计真的没落库"（不是空转）
    // ========================================================================

    @Test
    @DisplayName("★★ 反向对照①：审计真的**不落库** ⇒ 同一个判据必须红（原来的偶发就是这么来的）")
    fun reverseControlDroppingAuditMakesTheCriterionRed() {
        val audit = DroppingAuditLog()
        val server =
            serverWith(audit) {
                it.register("GET", "/api/ping", AccessPolicy.custom("test-allow") { _, _ -> AccessDecision.Allow }) {
                    WebResponse.json("""{"pong":true}""")
                }
            }
        server.use {
            val res = request(server.port, "/api/ping", authorization = "Bearer $humanToken")
            assertEquals(200, res.statusCode(), res.body())
            // 同一个判据函数 —— 审计没落库 ⇒ 必须红（证明"放宽的是环境容忍度，不是判据"）
            assertThrows(NoSuchElementException::class.java) { auditAlreadyThereWhenCallerHasTheAnswer(audit) }
        }
    }

    @Test
    @DisplayName("★★ 反向对照②：审计**写不进去** ⇒ 不回一个自己记不下来的成功状态（fail-closed，且不静默）")
    fun reverseControlThrowingAuditIsFailClosedAndLoud() {
        val audit = ThrowingAuditLog()
        val server =
            serverWith(audit) {
                it.register("GET", "/api/ping", AccessPolicy.custom("test-allow") { _, _ -> AccessDecision.Allow }) {
                    WebResponse.json("""{"pong":true}""")
                }
            }
        server.use {
            val res = request(server.port, "/api/ping", authorization = "Bearer $humanToken")
            assertEquals(
                500,
                res.statusCode(),
                "审计写不进去时**不得**回 200：那等于回了一个自己记不下来的成功状态（§9.1）",
            )
            assertTrue(
                capture.all().any { it.message?.contains("审计") == true },
                "审计失败必须**大声**（日志里要有 ERROR/WARN），不许静默：${capture.all().map { it.message }}",
            )
            assertTrue(audit.snapshot().isEmpty(), "审计确实没落下（这正是本用例要构造的形态）")
        }
    }
}
