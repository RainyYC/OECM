/*
 * OECM — app (test)
 * 原始报文日志的接线：级别生效、两条日志行的形状、截断、MINA 的 slf4j 仍是 NOP
 *
 * ============================================================================
 * 【这张网要防的五件事】
 *
 *  ① **级别写了不生效**：`oecm.log.level=INFO` 时必须**零条** rpc 日志。
 *     这条最要紧——本次改动之前 `StderrLogBackend` 的 INFO 是写死的、`install` 从未被调用，
 *     即"配置里写了 DEBUG 也没用"。只测 DEBUG 有输出，是这个 bug 的完美漏网形态。
 *  ② **非法级别被静默吞掉**：必须启动失败并列合法取值。
 *  ③ **日志行不像约定的形状**（`→ device=… session=… msg-id=… bytes=…`）：现场靠 grep 找。
 *  ④ **截断把原始大小弄丢**：超长时必须写 `原始 N 字节，已截断到 M`。
 *  ⑤ **MINA SSHD 的 slf4j 被偷偷换成真的**：那会让 DEBUG 淹没整个日志。
 *     本次**不许**动 `StaticLoggerBinder`，这里用源码级断言钉住它仍是 NOP。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.security.Level
import com.oecm.host.security.Logs
import com.oecm.southbound.transport.RpcTrace
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.time.Instant

class RpcLoggingTest {
    /**
     * 配置解析的锚点。
     *
     * ⚠️ 必须是临时目录：仓规（t76）——测试的 cwd 是**模块目录**，
     *    把 `.` 当锚点会让凭据库/设备表的默认值落到 `app/` 里（`ConfigPathAnchorTest` 会红，
     *    而且那个产物一旦被跟踪就会造成"本地红 / CI 绿"）。
     */
    @org.junit.jupiter.api.io.TempDir
    lateinit var tmp: java.nio.file.Path

    @AfterEach
    fun cleanup() {
        RpcTrace.sink = null
        Logs.installStderrLevel(Level.INFO)
    }

    private fun config(
        level: LogLevel,
        maxBytes: Int = 0,
    ): AppConfig =
        AppConfig(
            pluginsDir =
                java.nio.file.Path
                    .of("plugins"),
            auditPath = null,
            maxConcurrent = 1,
            deviceCapacity = 1,
            logLevel = level,
            logRawMaxBytes = maxBytes,
            sessionRaw = emptyMap(),
            pluginRaw = emptyMap(),
            demo = DemoConfig(),
            hostKey = HostKeyConfig(),
            storeDb =
                java.nio.file.Path
                    .of("oecm.db"),
            devicesDir =
                java.nio.file.Path
                    .of("devices"),
            credentialsFile =
                java.nio.file.Path
                    .of("creds.tsv"),
            source = "test",
        )

    private fun event(
        direction: RpcTrace.Direction,
        xml: String,
        messageId: String? = "7",
        elapsedMs: Long? = null,
        error: String? = null,
    ) = RpcTrace.Event(
        direction = direction,
        peer = "127.10.0.14:8300",
        messageId = messageId,
        xml = xml,
        bytes = xml.toByteArray(Charsets.UTF_8).size,
        elapsedMs = elapsedMs,
        at = Instant.parse("2026-10-28T08:00:00Z"),
        error = error,
    )

    /** 抓 stderr（默认后端就是写它）：这是"真的打出来了吗"的唯一证据面。 */
    private fun captureStderr(block: () -> Unit): String {
        val original = System.err
        val buffer = ByteArrayOutputStream()
        System.setErr(PrintStream(buffer, true, "UTF-8"))
        try {
            block()
        } finally {
            System.setErr(original)
        }
        return buffer.toString("UTF-8")
    }

    // ========================================================================
    // ① 级别真的生效
    // ========================================================================

    @Test
    @DisplayName("★★ DEBUG ⇒ 一次往返打出两行（→/←），msg-id/bytes/elapsed 齐全，XML 原样")
    fun debugLevelEmitsBothLines() {
        val cfg = config(LogLevel.DEBUG)
        val text =
            captureStderr {
                assertTrue(RpcLogging.install(cfg), "DEBUG 时应当挂上钩子")
                val sink = RpcTrace.sink
                assertTrue(sink != null, "DEBUG 时必须挂 sink")
                sink!!.invoke(event(RpcTrace.Direction.OUT, "<rpc message-id=\"7\"><get/></rpc>"))
                sink.invoke(
                    event(RpcTrace.Direction.IN, "<rpc-reply message-id=\"7\"><ok/></rpc-reply>", elapsedMs = 42),
                )
            }
        assertTrue(text.contains("→ peer=127.10.0.14:8300 msg-id=7 bytes="), "OUT 行形状：$text")
        assertTrue(text.contains("← peer=127.10.0.14:8300 msg-id=7 bytes="), "IN 行形状：$text")
        assertTrue(text.contains("elapsed=42ms"), "IN 行必须带 elapsed：$text")
        assertTrue(text.contains("<rpc message-id=\"7\"><get/></rpc>"), "下发报文原样进日志：$text")
        assertTrue(text.contains("<rpc-reply message-id=\"7\"><ok/></rpc-reply>"), "回复报文原样进日志：$text")
    }

    @Test
    @DisplayName("★★ INFO ⇒ 零条 rpc 日志（钉住『级别真的生效』，不是写死输出）")
    fun infoLevelEmitsNothing() {
        val text =
            captureStderr {
                assertFalse(RpcLogging.install(config(LogLevel.INFO)), "非 DEBUG 不该挂钩子")
                assertNull(RpcTrace.sink, "非 DEBUG 时 sink 必须保持 null（运行期零开销）")
                // 即便有人硬塞（模拟"别处漏挂"），后端也应当按级别拦掉
                Logs.logger("rpc").debug("不该出现的一行")
            }
        assertFalse(text.contains("→ peer="), "INFO 级别不该有任何报文行：$text")
        assertFalse(text.contains("不该出现的一行"), "INFO 级别的 debug 必须被后端过滤掉：$text")
    }

    @Test
    @DisplayName("★ WARN/ERROR 级别同样不挂 sink；DEBUG 是唯一会挂的级别")
    fun onlyDebugHooksTheSink() {
        listOf(LogLevel.ERROR, LogLevel.WARN, LogLevel.INFO).forEach { level ->
            Logs.installStderrLevel(Level.DEBUG) // 先把级别放开，避免"是级别拦的"这种假绿
            assertFalse(RpcLogging.install(config(level)), "$level 不该挂钩子")
            assertNull(RpcTrace.sink, "$level 时 sink 必须是 null")
        }
        assertTrue(RpcLogging.install(config(LogLevel.DEBUG)))
        assertTrue(RpcTrace.sink != null)
    }

    // ========================================================================
    // ② 非法级别 ⇒ 启动失败并列出合法取值
    // ========================================================================

    @Test
    @DisplayName("★★ 非法 oecm.log.level ⇒ 配置失败，错误信息含合法取值（不静默退回 INFO）")
    fun invalidLevelFailsFast() {
        val e =
            assertThrows(ConfigException::class.java) {
                AppConfigLoader.load(
                    propertiesText = "oecm.plugins.dir=plugins\noecm.log.level=VERBOSE\n",
                    baseDir = tmp,
                )
            }
        val msg = e.message.orEmpty()
        assertTrue(msg.contains("oecm.log.level"), "要说清是哪个键：$msg")
        assertTrue(msg.contains("ERROR|WARN|INFO|DEBUG"), "要列出合法取值：$msg")
        assertTrue(msg.contains("VERBOSE"), "要回显原样收到的值（否则现场不知道自己写了什么）：$msg")
    }

    @Test
    @DisplayName("★ 合法级别四种都能解析；maxBytes 负数 ⇒ 配置失败")
    fun levelAndMaxBytesParsing() {
        listOf("ERROR", "WARN", "INFO", "DEBUG", "debug").forEach { raw ->
            val cfg =
                AppConfigLoader.load(
                    propertiesText = "oecm.plugins.dir=plugins\noecm.log.level=$raw\n",
                    baseDir = tmp,
                )
            assertEquals(raw.uppercase(), cfg.logLevel.name, "大小写不敏感：$raw")
        }
        val defaulted =
            AppConfigLoader.load(
                propertiesText = "oecm.plugins.dir=plugins\n",
                baseDir = tmp,
            )
        assertEquals(LogLevel.INFO, defaulted.logLevel, "缺省必须是 INFO")
        assertEquals(0, defaulted.logRawMaxBytes, "缺省必须 0 = 不截断（产品裁决，不许擅自改成 64KB）")

        val bad =
            assertThrows(ConfigException::class.java) {
                AppConfigLoader.load(
                    propertiesText = "oecm.plugins.dir=plugins\noecm.log.raw.maxBytes=-1\n",
                    baseDir = tmp,
                )
            }
        assertTrue(bad.message.orEmpty().contains("oecm.log.raw.maxBytes"), bad.message.orEmpty())
    }

    // ========================================================================
    // ③ 截断：原始大小永远不丢
    // ========================================================================

    @Test
    @DisplayName("★★ maxBytes>0 时截断，并在日志里写明原始字节数（原始大小永远不丢）")
    fun truncationKeepsOriginalSize() {
        val big = "<rpc-reply>" + "x".repeat(500) + "</rpc-reply>"
        val cfg = config(LogLevel.DEBUG, maxBytes = 100)
        val text =
            captureStderr {
                RpcLogging.install(cfg)
                RpcTrace.sink!!.invoke(event(RpcTrace.Direction.IN, big))
            }
        val originalBytes = big.toByteArray(Charsets.UTF_8).size
        assertTrue(text.contains("原始 $originalBytes 字节"), "必须写原始字节数：${text.takeLast(200)}")
        assertTrue(text.contains("已截断到 100"), "必须写截断后的上限：${text.takeLast(200)}")
        assertFalse(text.contains("x".repeat(200)), "被截断的部分不许进日志（体积要真的降下来）")
    }

    @Test
    @DisplayName("★ maxBytes=0（缺省）⇒ 一个字节都不截；短报文在 >0 时也不加截断标注")
    fun noTruncationByDefault() {
        val big = "<rpc-reply>" + "x".repeat(500) + "</rpc-reply>"
        assertEquals(big, RpcLogging.truncate(big, 0), "0 = 不截断（缺省行为）")
        assertEquals("<ok/>", RpcLogging.truncate("<ok/>", 1024), "没超上限就不许加标注")
    }

    // ========================================================================
    // ④ 失败事件形状 + ⑤ MINA 的 slf4j 仍是 NOP
    // ========================================================================

    @Test
    @DisplayName("★ 失败事件在日志里带 error=（运维要能一眼看出设备没回）")
    fun failureEventCarriesError() {
        val text =
            captureStderr {
                RpcLogging.install(config(LogLevel.DEBUG))
                RpcTrace.sink!!.invoke(
                    event(
                        RpcTrace.Direction.OUT,
                        "<rpc message-id=\"7\"><get/></rpc>",
                        error = "IllegalStateException: 连接断了",
                    ),
                )
            }
        assertTrue(text.contains("error=IllegalStateException: 连接断了"), "失败要写在那一行里：$text")
        assertFalse(text.contains("← "), "失败时不该有 IN 行（没有回复就是没有回复）：$text")
    }

    @Test
    @DisplayName("★★ 钩子不在会话层：把**假传输**包进 TransportNetconfSession ⇒ 零条报文（t32 的反向守卫）")
    fun hookIsNotInTheSessionLayer() {
        // ⚠️ `captureStderr` 收的是**非 suspend** 的 lambda，而 `session.rpc` 是 suspend ⇒
        //    必须把 runBlocking 放在 lambda **里面**（写成 `fun x() = runBlocking { captureStderr { … } }`
        //    会让 suspend 调用出现在非 suspend 的 lambda 体里，编译期就报
        //    "Suspension functions can only be called within coroutine body"）。
        val text =
            captureStderr {
                kotlinx.coroutines.runBlocking {
                    RpcLogging.install(config(LogLevel.DEBUG))
                    val fakeTransport =
                        object : com.oecm.southbound.transport.NetconfTransport {
                            override val protocol: String = "fake"

                            override suspend fun rpc(request: com.oecm.southbound.transport.Rpc) =
                                com.oecm.southbound.transport
                                    .Reply(xml = "<rpc-reply message-id=\"1\"><ok/></rpc-reply>")

                            override fun close() = Unit
                        }
                    val session =
                        com.oecm.session.TransportNetconfSession(
                            com.oecm.southbound.model
                                .DeviceRef("OXC-9"),
                            fakeTransport,
                            java.time.Clock.fixed(Instant.parse("2026-10-28T08:00:00Z"), java.time.ZoneOffset.UTC),
                        )
                    session.rpc(
                        com.oecm.southbound.transport
                            .Rpc(xml = "<rpc message-id=\"1\"><get/></rpc>", label = "components"),
                    )
                    session.close()
                }
            }
        // ⚠️ 这条用例钉的是**钩子的位置**：
        //    · 若有人把钩子挪回会话层（t32 之前的样子），这里就会冒出两条 —— 立刻红；
        //    · 而"真实传输层有报文"由 southbound 的 `RpcTraceTest.读路径` 守住。
        //    两者合起来才是完整的一对：位置对 + 读写两条路都覆盖。
        assertFalse(text.contains("→ peer="), "钩子不该在会话层（假传输不经传输层 ⇒ 不该有任何报文行）：$text")
        assertFalse(text.contains("← peer="), "同上：$text")
    }

    @Test
    @DisplayName("★★ MINA SSHD 的 slf4j 仍是 NOP（本次不许动它；否则 DEBUG 会淹没日志）")
    fun minaSlf4jStaysNop() {
        // ⚠️ 测试的 cwd 是模块目录（app/），源文件在 app/src/... 下 —— 用模块相对路径。
        val src =
            java.nio.file.Path
                .of("src/main/kotlin/org/slf4j/impl/StaticLoggerBinder.kt")
        assertTrue(
            java.nio.file.Files
                .isRegularFile(src),
            "找不到 $src —— 本断言的前提消失了",
        )
        val text =
            java.nio.file.Files
                .readString(src, Charsets.UTF_8)
        assertTrue(
            text.contains("NOPLoggerFactory"),
            "StaticLoggerBinder 必须仍然返回 NOPLoggerFactory（MINA 的日志刻意全关）：${text.take(400)}",
        )
        assertFalse(
            text.contains("Logs.logger") || text.contains("System.err"),
            "它不许改接到我们的门面或 stderr（那会让 MINA 每帧刷日志）",
        )
    }
}
