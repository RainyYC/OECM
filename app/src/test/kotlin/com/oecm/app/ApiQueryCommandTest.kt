/*
 * OECM — app (test)
 * `oecm api` / `oecm devices list`：只读查询面
 *
 * ============================================================================
 * 【这张网要防的五件事】
 *
 *  ① **它变成写工具**：`--method=POST` / `--data` 必须被拒（退出码 2）。
 *     模型会照着 curl 的习惯去试——留着口子，某天它会在 `sentry/start` 上"试一下"。
 *  ② **`--json` 被我们重排/裁剪**：模型与脚本按服务端真实形状解析，
 *     我们这边一动，模型看到的就和接口真实返回分叉了。
 *  ③ **连不上时给"成功"**：后端没跑必须退出码 7 且说清原因，
 *     否则模型会以为"设备状态是空的"。
 *  ④ **`no_report` 被当失败**：那是一个**有效答案**（本次启动以来没跑过巡检）。
 *     当失败会训练模型去编一个结论。
 *  ⑤ **悄悄用人令牌**：agent 令牌优先；退到 human 时必须在 stderr 警告。
 * ============================================================================
 */
package com.oecm.app

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path

class ApiQueryCommandTest {
    // ========================================================================
    // 夹具：一个只会回固定响应的本机 HTTP 桩
    // ========================================================================

    private class Stub(
        val status: Int,
        val body: String,
        val contentType: String = "application/json",
    ) : AutoCloseable {
        val requests = mutableListOf<String>() // 记录实际收到的请求行（方法 + 路径）
        val authHeaders = mutableListOf<String?>()
        private val server: HttpServer =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { s ->
                s.createContext("/") { exchange ->
                    requests += "${exchange.requestMethod} ${exchange.requestURI}"
                    authHeaders += exchange.requestHeaders.getFirst("Authorization")
                    val bytes = body.toByteArray(Charsets.UTF_8)
                    exchange.responseHeaders.add("Content-Type", contentType)
                    exchange.sendResponseHeaders(status, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
                s.start()
            }
        val port: Int get() = server.address.port

        override fun close() = server.stop(0)
    }

    /** 配置：只用到 `web.port` 与 `web.authFile`（其余给最小可用值）。 */
    private fun config(
        dir: Path,
        port: Int,
        authFile: Path,
    ): AppConfig =
        AppConfig(
            pluginsDir = dir.resolve("plugins"),
            auditPath = null,
            maxConcurrent = 1,
            deviceCapacity = 1,
            web = WebApiConfig(enabled = true, port = port, authFile = authFile),
            // 只读命令不碰这几项；给最小可用值即可（见 ApiQueryCommand 文件头：不必装配运行时）
            sessionRaw = emptyMap(),
            pluginRaw = emptyMap(),
            demo = DemoConfig(),
            hostKey = HostKeyConfig(),
            storeDb = dir.resolve("oecm.db"),
            devicesDir = dir.resolve("devices"),
            credentialsFile = dir.resolve("credentials.tsv"),
            source = "test",
        )

    private fun tokens(
        dir: Path,
        vararg lines: String,
    ): Path {
        val f = dir.resolve("api-auth.tsv")
        Files.writeString(f, lines.joinToString("\n") + "\n")
        return f
    }

    private data class Run(
        val code: Int,
        val out: String,
        val err: String,
    )

    private fun run(
        path: String,
        cfg: AppConfig?,
        json: Boolean = false,
        cwd: Path = Path.of("").toAbsolutePath(),
        home: Path = Path.of(System.getProperty("user.home", ".")),
        defaultPort: Int = ApiQueryCommand.DEFAULT_PORT,
    ): Run {
        val out = StringBuilder()
        val err = StringBuilder()
        val code =
            ApiQueryCommand.run(
                path = path,
                config = cfg,
                json = json,
                out = { out.appendLine(it) },
                err = { err.appendLine(it) },
                cwd = cwd,
                home = home,
                defaultPort = defaultPort,
            )
        return Run(code, out.toString(), err.toString())
    }

    /** 端点已用完的端口（先绑再放），用来测"连不上"。 */
    private fun deadPort(): Int = java.net.ServerSocket(0).let { it.localPort.also { _ -> it.close() } }

    private val agentToken = "a".repeat(32)
    private val humanToken = "h".repeat(32)

    // ========================================================================
    // ① 只读：写参数一律拒（退出码 2）
    // ========================================================================

    @Test
    @DisplayName("★★ 只读是硬约束：`--method=POST` / `--data` / `-X POST` 一律参数错误（退出码 2）")
    fun writeFlagsAreRejected() {
        val argv =
            listOf(
                listOf("api", "/api/devices", "--method=POST"),
                listOf("api", "/api/devices", "--method", "POST"),
                listOf("api", "/api/devices", "--data", "{}"),
                listOf("api", "/api/devices", "-X", "POST"),
            )
        argv.forEach { args ->
            val inv = Cli.parse(args)
            assertTrue(inv is Invocation.Invalid, "必须被拒：$args → $inv")
            val msg = (inv as Invocation.Invalid).message
            assertTrue(msg.contains("只读"), "提示必须直接说清「只读」：$msg")
            assertTrue(msg.contains("GET"), "提示里要说本命令只会发 GET：$msg")
        }
    }

    @Test
    @DisplayName("★ 路径必须是本机路径：完整 URL / `//host` / 带空白一律拒（退出码 2，不发请求）")
    fun pathValidation() {
        listOf("http://evil/api/devices", "//evil/api", "/api/dev ices", "").forEach { bad ->
            assertTrue(ApiQueryCommand.validatePath(bad) != null, "必须被拒：'$bad'")
        }
        assertEquals(null, ApiQueryCommand.validatePath("/api/devices"))
        assertEquals(null, ApiQueryCommand.validatePath("/api/inspection-report?id=oxc-d"))
        // 命令行层面：完整 URL 也走参数错误
        assertTrue(Cli.parse(listOf("api", "http://evil/api/devices")) is Invocation.Invalid)
    }

    // ========================================================================
    // ② --json 原样透传（一个字节都不改）
    // ========================================================================

    @Test
    @DisplayName("★★ --json 原样透传：花括号顺序/空格/未知字段全部保持（不重排、不裁剪）")
    fun jsonIsPassedThroughVerbatim(
        @TempDir dir: Path,
    ) {
        // 刻意用一个"服务端风格"的串：键顺序非字典序、带空格、带未知字段
        val body =
            """{"devices":""" +
                """[{"id":"oxc-d", "host":"127.10.0.14", "port":"8300"}], "count":1, "future_field":{"x":[1,2]}}"""
        Stub(200, body).use { stub ->
            val auth = tokens(dir, "$agentToken operator agent")
            val r = run("/api/devices", config(dir, stub.port, auth), json = true)
            assertEquals(0, r.code, r.err)
            assertEquals(body, r.out.trim(), "原样透传：一个字节都不许改")
            assertEquals(listOf("GET /api/devices"), stub.requests)
            assertEquals("Bearer $agentToken", stub.authHeaders.single(), "必须带 agent 令牌")
            // ⚠️ t27 起 stderr 恒有一行"查询目标"（排查用）；这里断言的是**没有 human 警告**，
            //    仍然抓"用 agent 却抱怨令牌"这种噪音。
            assertFalse(r.err.contains("human"), "用 agent 令牌时不该有 human 警告：${r.err}")
        }
    }

    @Test
    @DisplayName("★ 非 --json：设备清单给人读摘要（id / host:port / 信任 / 凭据），原始 JSON 不丢字段")
    fun humanReadableDevicesSummary(
        @TempDir dir: Path,
    ) {
        val body =
            """{"devices":[{"id":"oxc-d", "host":"127.10.0.14", "port":"8300",""" +
                """"trust":"CONFIRMED", "fingerprint":"SHA256:x","credential":"PRESENT"}],"count":1}"""
        Stub(200, body).use { stub ->
            val auth = tokens(dir, "$agentToken operator agent")
            val r = run("/api/devices", config(dir, stub.port, auth))
            assertEquals(0, r.code, r.err)
            assertTrue(r.out.contains("oxc-d"), r.out)
            assertTrue(r.out.contains("127.10.0.14:8300"), r.out)
            assertTrue(r.out.contains("信任=CONFIRMED"), r.out)
            assertTrue(r.out.contains("凭据=PRESENT"), r.out)
            assertTrue(r.out.contains("--json"), "摘要里要告诉人怎么看完整数据：${r.out}")
        }
    }

    @Test
    @DisplayName("★ 报告摘要：counts / sentry / 未跑项都在（不做结论，结论在 JSON 里）")
    fun humanReadableReportSummary(
        @TempDir dir: Path,
    ) {
        val body =
            """{"device":"oxc-d","startedAt":"…","receivedAt":"…",""" +
                """"sentry":{"state":"ran","ports":272,"terminalState":"NORMAL","polls":4,"elapsedMs":2159},""" +
                """"counts":{"checksWithResults":11,"results":1970,"fail":0,"notRun":0},"reports":[],"notRun":[]}"""
        Stub(200, body).use { stub ->
            val auth = tokens(dir, "$agentToken operator agent")
            val r = run("/api/inspection-report?id=oxc-d", config(dir, stub.port, auth))
            assertEquals(0, r.code, r.err)
            assertTrue(r.out.contains("oxc-d"), r.out)
            assertTrue(r.out.contains("checksWithResults:11"), r.out)
            assertTrue(r.out.contains("fail:0"), r.out)
            assertTrue(r.out.contains("terminalState:NORMAL"), r.out)
            assertTrue(r.out.contains("未跑项：无"), r.out)
        }
    }

    // ========================================================================
    // ③ 连不上 ⇒ 退出码 7
    // ========================================================================

    @Test
    @DisplayName("★★ 连不上后端 ⇒ 退出码 7 + 说清「后端没在跑」，而不是给一个空结果")
    fun connectionRefusedIsExit7(
        @TempDir dir: Path,
    ) {
        // 先占一个端口再放掉：拿到的端口必然是"刚才还活着、现在没人监听"
        val probe = java.net.ServerSocket(0)
        val deadPort = probe.localPort
        probe.close()
        val auth = tokens(dir, "$agentToken operator agent")
        val r = run("/api/devices", config(dir, deadPort, auth), json = true)
        assertEquals(7, r.code, "连不上必须是 7：${r.out}${r.err}")
        assertTrue(r.err.contains("连不上"), r.err)
        assertTrue(r.err.contains("后端没在跑"), r.err)
        assertTrue(r.out.isBlank(), "连不上时不许输出任何'数据'：${r.out}")
    }

    @Test
    @DisplayName("★ 令牌文件不存在 ⇒ 参数错误退出 2（并指路：先起一次后端生成它）")
    fun missingTokenFileIsUsageError(
        @TempDir dir: Path,
    ) {
        val r = run("/api/devices", config(dir, 1, dir.resolve("nope.tsv")), json = true)
        assertEquals(2, r.code, r.err)
        assertTrue(r.err.contains("令牌文件不存在"), r.err)
        assertTrue(r.err.contains("serve"), "要指路：${r.err}")
    }

    // ========================================================================
    // ④ no_report 不是失败
    // ========================================================================

    @Test
    @DisplayName("★★ no_report（还没跑过巡检）⇒ 退出码 0，且原始 JSON 原样保留")
    fun noReportIsAValidAnswer(
        @TempDir dir: Path,
    ) {
        val body = """{"error":"no_report","message":"设备 oxc-d 还没有报告：已知设备：oxc-d。"}"""
        Stub(404, body).use { stub ->
            val auth = tokens(dir, "$agentToken operator agent")
            val r = run("/api/inspection-report?id=oxc-d", config(dir, stub.port, auth), json = true)
            assertEquals(0, r.code, "『没有报告』是有效答案，不是失败：${r.err}")
            assertTrue(r.out.contains(body), "原始 JSON 必须原样保留：${r.out}")
            assertTrue(r.out.contains("还没跑过巡检"), "要给出可执行的解释：${r.out}")
        }
    }

    @Test
    @DisplayName("★ 404 但不是 no_report（设备 id 打错）⇒ 退出码 1，且指路 devices list")
    fun other404IsFailure(
        @TempDir dir: Path,
    ) {
        val body = """{"error":"no_device","message":"设备不在纳管名单里"}"""
        Stub(404, body).use { stub ->
            val auth = tokens(dir, "$agentToken operator agent")
            val r = run("/api/devices/cross-links?id=x", config(dir, stub.port, auth), json = true)
            assertEquals(1, r.code, r.err)
            assertTrue(r.out.contains(body), r.out)
            assertTrue(r.err.contains("devices list"), "要指路怎么看设备清单：${r.err}")
        }
    }

    @Test
    @DisplayName("★★ 401 / 403 要分清：令牌无效 vs 没这项能力（各给一行具体说明）")
    fun authFailuresAreExplained(
        @TempDir dir: Path,
    ) {
        var stub = Stub(401, """{"error":"unauthorized","message":"令牌无效"}""")
        stub.use {
            val auth = tokens(dir, "$agentToken operator agent")
            val r = run("/api/devices", config(dir, stub.port, auth), json = true)
            assertEquals(1, r.code)
            assertTrue(r.err.contains("令牌无效"), r.err)
        }
        stub = Stub(403, """{"error":"missing_capability","required":"approval.decide"}""")
        stub.use {
            val auth = tokens(dir, "$agentToken operator agent")
            val r = run("/api/inspection/requests", config(dir, stub.port, auth), json = true)
            assertEquals(1, r.code)
            assertTrue(r.err.contains("没有这项能力"), r.err)
        }
    }

    // ========================================================================
    // ⑤ 令牌选择：agent 优先，退 human 要警告
    // ========================================================================

    @Test
    @DisplayName("★★ 有 agent 行 ⇒ 用 agent（不警告）；只有 human ⇒ 用 human 并在 stderr 警告")
    fun agentTokenPreferredHumanFallsBackWithWarning(
        @TempDir dir: Path,
    ) {
        val body = """{"devices":[],"count":0}"""
        Stub(200, body).use { stub ->
            // ① 两行都有：必须挑 agent
            val both =
                tokens(
                    dir,
                    "# 注释行不算",
                    "$humanToken operator human",
                    "$agentToken dsh-agent agent",
                )
            run("/api/devices", config(dir, stub.port, both), json = true).let { r ->
                assertEquals(0, r.code, r.err)
                assertEquals("Bearer $agentToken", stub.authHeaders.last(), "必须优先 agent 令牌")
                // 同上：只许有"查询目标"那一行，不许有 human 警告
                assertFalse(r.err.contains("human"), "用 agent 时不该有 human 警告：${r.err}")
            }
            // ② 只有 human：用它，但**必须**警告（"我们借了能写的令牌"不能是悄悄话）
            val humanOnly = tokens(dir, "$humanToken operator human")
            run("/api/devices", config(dir, stub.port, humanOnly), json = true).let { r ->
                assertEquals(0, r.code, r.err)
                assertEquals("Bearer $humanToken", stub.authHeaders.last(), "没有 agent 才退 human")
                assertTrue(r.err.contains("human"), "警告里要说清用的是人令牌：${r.err}")
                assertTrue(r.err.contains("能写设备"), "要说清这条令牌的后果：${r.err}")
            }
        }
    }

    // ========================================================================
    // ⑥ 查询命令**不需要** --config（t27）
    // ========================================================================

    @Test
    @DisplayName("★★ 没有 --config 也能查：用查询默认值（port=3921 的口径），stderr 写明连的是谁/读哪份令牌")
    fun queryWorksWithoutConfig(
        @TempDir dir: Path,
    ) {
        // 桩服务绑在临时端口 ⇒ 用 defaultPort 注入口径（生产缺省仍是 3921，下面单独钉住）
        Stub(200, """{"devices":[],"count":0}""").use { stub ->
            val cwd = Files.createDirectories(dir.resolve("work"))
            val auth = Files.createDirectories(cwd.resolve(".dsh-home")).resolve("oecm-api-auth.tsv")
            Files.writeString(auth, "$agentToken operator agent\n")
            val r =
                run(
                    "/api/devices",
                    cfg = null,
                    json = true,
                    cwd = cwd,
                    home = dir.resolve("home"),
                    defaultPort = stub.port,
                )
            assertEquals(0, r.code, r.err)
            assertEquals("""{"devices":[],"count":0}""", r.out.trim())
            // ★ stderr 必须写明实际连的地址与令牌文件（排查第一眼）
            assertTrue(r.err.contains("查询目标：http://127.0.0.1:${stub.port}"), r.err)
            assertTrue(r.err.contains(auth.toString()), r.err)
            assertTrue(r.err.contains("查询默认值"), "要说清端口是默认值还是配置来的：${r.err}")
            assertFalse(r.out.contains("查询目标"), "这行不许进 stdout（stdout 只放数据）：${r.out}")
        }
    }

    @Test
    @DisplayName("★★ 查询默认值就是 3921，令牌文件按 <cwd>/.dsh-home 再 ~/.dsh-home 的顺序找")
    fun queryDefaultTargetResolution(
        @TempDir dir: Path,
    ) {
        assertEquals(3921, ApiQueryCommand.DEFAULT_PORT, "缺省端口被钉住（文档/skill 都按 3921 写）")

        val cwd = Files.createDirectories(dir.resolve("cwd"))
        val home = Files.createDirectories(dir.resolve("home"))
        val relative = Path.of(".dsh-home", "oecm-api-auth.tsv")

        // ① 两处都没有：返回 cwd 那条（让"令牌文件不存在"报错指到一个具体路径）
        val neither = ApiQueryCommand.resolveTarget(null, cwd, home)
        assertEquals(3921, neither.port)
        assertEquals(cwd.resolve(relative), neither.authFile)
        assertEquals("查询默认值", neither.origin)

        // ② 只有 home 有 ⇒ 用 home 的
        Files.createDirectories(home.resolve(".dsh-home"))
        Files.writeString(home.resolve(relative), "$agentToken operator agent\n")
        assertEquals(home.resolve(relative), ApiQueryCommand.resolveTarget(null, cwd, home).authFile)

        // ③ cwd 也有 ⇒ cwd 优先（"我就站在这台机器的部署目录里"是更强的意图）
        Files.createDirectories(cwd.resolve(".dsh-home"))
        Files.writeString(cwd.resolve(relative), "$humanToken operator human\n")
        assertEquals(cwd.resolve(relative), ApiQueryCommand.resolveTarget(null, cwd, home).authFile)
    }

    @Test
    @DisplayName("★ 给了 --config 就以配置为准（port 与 authFile 都来自配置，不再用查询默认值）")
    fun configOverridesQueryDefaults(
        @TempDir dir: Path,
    ) {
        val auth = dir.resolve("from-config.tsv")
        Files.writeString(auth, "$agentToken operator agent\n")
        val cfg = config(dir, 45678, auth)
        val t = ApiQueryCommand.resolveTarget(cfg, dir, dir)
        assertEquals(45678, t.port)
        assertEquals(auth, t.authFile)
        assertEquals("配置文件", t.origin)
    }

    // ========================================================================
    // ⑦ OECM_CONFIG 与参数顺序（t27）
    // ========================================================================

    @Test
    @DisplayName("★★ OECM_CONFIG 与 --config 等价，且 --config 优先")
    fun oecmConfigEnvAndPrecedence(
        @TempDir dir: Path,
    ) {
        val fromEnv = dir.resolve("env.properties")
        val fromFlag = dir.resolve("flag.properties")
        val envOnly = Cli.parse(listOf("api", "/api/devices"), mapOf("OECM_CONFIG" to fromEnv.toString()))
        assertEquals(fromEnv, (envOnly as Invocation.Run).configPath, "OECM_CONFIG 应当等价于 --config")
        val both =
            Cli.parse(
                listOf("--config=$fromFlag", "api", "/api/devices"),
                mapOf("OECM_CONFIG" to fromEnv.toString()),
            )
        assertEquals(fromFlag, (both as Invocation.Run).configPath, "--config 优先于 OECM_CONFIG")
    }

    @Test
    @DisplayName("★★ 参数顺序两种都能用：--config 在前 / 在后；--json 跟在子命令后面")
    fun flagOrderIsForgiving() {
        val a = Cli.parse(listOf("--config=/tmp/a.properties", "api", "/api/devices", "--json"))
        assertEquals(Command.Api("/api/devices", true), (a as Invocation.Run).command)
        assertEquals(Path.of("/tmp/a.properties"), a.configPath)

        val b = Cli.parse(listOf("api", "--json", "/api/devices", "--config=/tmp/b.properties"))
        assertEquals(Command.Api("/api/devices", true), (b as Invocation.Run).command, "路径与 --json 的先后也无所谓")
        assertEquals(Path.of("/tmp/b.properties"), b.configPath)

        // 把子命令选项写到子命令**前面** ⇒ 给可读提示（而不是"未知命令"）
        val wrong = Cli.parse(listOf("--json", "api", "/api/devices"))
        assertTrue(wrong is Invocation.Invalid, "$wrong")
        val msg = (wrong as Invocation.Invalid).message
        assertTrue(msg.contains("全局选项只有"), "要说清前面能放什么：$msg")
        assertTrue(msg.contains("子命令之后"), "要指路：选项写在子命令之后：$msg")
    }

    @Test
    @DisplayName("★ 命令行解析：`devices list` / `api` 的合法形态与用法错误文案")
    fun cliShapes() {
        assertEquals(
            Command.DevicesList(false),
            Cli.parse(listOf("devices", "list")).let { (it as Invocation.Run).command },
        )
        assertEquals(
            Command.Api("/api/devices", true),
            Cli.parse(listOf("api", "/api/devices", "--json")).let { (it as Invocation.Run).command },
        )
        val noArg = Cli.parse(listOf("api"))
        assertTrue(noArg is Invocation.Invalid && noArg.message.contains("需要一个路径"), "$noArg")
        val badSub = Cli.parse(listOf("devices", "rm"))
        assertTrue(badSub is Invocation.Invalid && badSub.message.contains("只支持子命令 list"), "$badSub")
        // 用法文本里必须写清「只读」与"只发 GET"——这两句是模型判断"能不能用它改设备"的依据
        assertTrue(Cli.usage().contains("只读"), "帮助文本要写清本命令只读")
        assertTrue(
            Cli.usage().contains("只发 GET"),
            "帮助文本要写清它只会发 GET：${Cli.usage().lines().first { it.contains("api <path>") }}",
        )
        // 且不许把写方法当参数列出来（列出来 = 暗示支持）
        assertFalse(
            Regex("""--method\s*=""").containsMatchIn(Cli.usage()),
            "帮助里不许把 --method 当成参数列出（那会让人以为支持写）",
        )
    }
}
