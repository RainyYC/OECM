/*
 * OECM — app (test)
 * ★ 展示文本契约的**端到端守卫**：CLI 与 API 两头都不许出现 markdown 记号
 *
 * ============================================================================
 * 【为什么这条守卫必须放在 app（而不是各模块各自测自己的字符串）】
 *
 * 契约（`detail` 等展示文本是纯文本）在 engine 的 `DisplayText` 里定义，各模块的守卫
 * 只能扫**自己产出的字符串**。而用户看到的文本是**三者拼起来**的：
 * 插件写的 detail、引擎写的 notRun 说明、app 写的渲染行与处置口径。
 * 任何一处漏了记号，用户就会在终端或面板里看到字面的 `**`。
 *
 * 故这里按**用户实际拿到的产物**来断言：
 *   ① CLI：`check run`（进程内 mock，十项跑全 ⇒ 明细最多）的**全部输出**；
 *   ② CLI：`check run MOCK1` 打**独立假设备的 real-field 场景**（284 个光口那种规模）；
 *   ③ API：`GET /api/inspection-report` 的**整个响应体**（JSON 里的 detail 与 notRun 文本都在里面）。
 *
 * ⚠️ 断言"整段文本不含记号"比"挑几个字段检查"更严：它连渲染行、处置口径、
 *    我没想到的角落一起守住了。反过来也要一条"内容真的在"的对照
 *    （否则一个空的响应体也能让守卫变绿——那正是假绿）。
 *
 * ⚠️ 本文件只守**本笔写范围内**的产出方（engine / plugin-checkitem / app）。
 *    实测发现**别的模块**也把记号写进了运维可见的文本（报告见 t40 的输出），
 *    但那些文件不在本笔写范围内（host / southbound / plugin-loader / session / mock-device），
 *    故这里不把它们拉进断言——否则守卫会长期红着，而"长期红的守卫"等于没有守卫。
 *    已按流程上报，等写范围放开后再扩到全仓。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.engine.DisplayText
import com.oecm.host.security.CredentialStore
import com.oecm.mockdevice.MockScenarios
import com.oecm.mockdevice.startMockDevice
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path

@Timeout(300)
class DisplayTextContractTest {
    private val tempDirs = ArrayList<Path>()

    @AfterEach
    fun cleanup() {
        runCatching { CredentialStore.clear() }
        tempDirs.forEach { CheckFixtures.deleteTree(it) }
        tempDirs.clear()
    }

    private fun tempDir(): Path = CheckFixtures.tempDir("oecm-plaintext-").also { tempDirs.add(it) }

    private data class Cli(
        val code: Int,
        val out: String,
        val err: String,
    ) {
        val all: String get() = out + "\n" + err
    }

    private fun runCli(
        config: Path,
        vararg args: String,
    ): Cli {
        val lines = ArrayList<String>()
        val errors = ArrayList<String>()
        val code =
            AppMain.run(
                arrayOf("--config=${config.asPropsValue()}", *args),
                env = emptyMap(),
                out = { lines += it },
                err = { errors += it },
            )
        return Cli(code, lines.joinToString("\n"), errors.joinToString("\n"))
    }

    // ========================================================================
    // ① CLI：进程内 mock（十项跑全，样本场景）
    // ========================================================================

    @Test
    @DisplayName("★★ CLI（--mock）：整段输出（含逐条 detail 与处置口径）不含任何 markdown 记号")
    fun `cli output with mock device is plain text`() {
        val dir = tempDir()
        CheckFixtures.storeMockCredential()
        CheckFixtures.installAllPlugins(dir.resolve("plugins"))
        val cfg = CheckFixtures.writeConfig(dir, CheckFixtures.writeChecksYaml(dir))

        val run = runCli(cfg, "check", "run", "PORT1", "--mock")

        assertTrue(
            run.code == AppMain.EXIT_OK || run.code == CheckRunCommand.EXIT_CHECKS_HAVE_FAIL,
            "实际退出码=${run.code}\n${run.err}",
        )
        // 对照：内容真的在（空输出也能"不含记号"）
        assertTrue(run.all.contains("[3] "), "报告应当跑出十项：\n${run.all.takeLast(600)}")
        assertTrue(run.all.contains("FAIL"), "样本场景应当有 FAIL 结论（明细最多的一档）：\n${run.all.takeLast(600)}")
        assertTrue(run.all.contains("OBSERVED"), "样本场景应当有观测值（#11）：\n${run.all.takeLast(600)}")

        assertPlain("CLI（--mock）", run.all)
    }

    // ========================================================================
    // ② CLI：独立假设备的 real-field 场景（284 口规模）
    // ========================================================================

    @Test
    @DisplayName("★★ CLI（独立假设备 real-field，**无 --mock**）：输出同样不含记号")
    fun `cli output against standalone real-field device is plain text`() {
        val dir = tempDir()
        startMockDevice(
            MockScenarios.of("real-field").config(
                port = 0,
                username = "mockuser",
                password = "mockpass",
                hostKeyPath = dir.resolve("hostkey.ser"),
            ),
        ).use { device ->
            // 凭据走**进程内凭据库**（`storeKey`）：本用例只关心"产出的文本干不干净"，
            // 不想把"凭据怎么注入"这条正交的路径也拖进来（它有专门的用例）
            CheckFixtures.storeMockCredential()
            CheckFixtures.installAllPlugins(dir.resolve("plugins"))
            val checksYaml = CheckFixtures.writeChecksYaml(dir)
            // ★ t80：设备进表（唯一来源）+ 凭据进凭据库。
            //   ⚠️ 这条用例要的是"**真的跑起来**"（看大报告的文案），所以凭据必须给；
            //      "凭据取不到"那条拒绝路径由下面 ④ 的用例专门覆盖。
            DeviceFixtures.seedWithCredential(
                dir,
                "MOCK1",
                host = "127.0.0.1",
                port = device.port,
                username = "mockuser",
                password = "mockpass",
                fingerprint = device.hostKeyFingerprint,
            )
            val cfg = dir.resolve("app.properties")
            Files.write(
                cfg,
                listOf(
                    "oecm.plugins.dir=" + dir.resolve("plugins").asPropsValue(),
                    "oecm.checks.config=" + checksYaml.asPropsValue(),
                ).joinToString("\n").plus("\n").toByteArray(),
            )

            val run = runCli(cfg, "check", "run", "MOCK1")

            assertTrue(
                run.code == AppMain.EXIT_OK || run.code == CheckRunCommand.EXIT_CHECKS_HAVE_FAIL,
                "实际退出码=${run.code}\n${run.err}",
            )
            // 对照：real-field 的 284 个光口确实跑到了（规模大的报告最容易藏记号）
            assertTrue(run.all.contains("284 条结论"), "real-field 应跑出 284 个光口：\n${run.all.takeLast(600)}")
            // ⚠️ #11 的观测取值在用户裁决后只剩两个（IN_REGISTRY / NOT_IN_REGISTRY）——
            //    旧的五个复合取值（PATCHED_* / UNPATCHED*）已整体删除，故这里钉新词汇。
            assertTrue(run.all.contains("· OBSERVED PORT-1-1-1：IN_REGISTRY"), "观测形态要看得见：\n${run.all.takeLast(600)}")

            assertPlain("CLI（real-field）", run.all)
        }
    }

    // ========================================================================
    // ③ API：/api/inspection-report 的整个响应体
    // ========================================================================

    @Test
    @DisplayName("★★ API：GET /api/inspection-report 的整个响应体不含记号（detail 与 notRun 文本都在里面）")
    fun `api report payload is plain text`() {
        val dir = tempDir()
        CheckFixtures.storeMockCredential()
        CheckFixtures.installAllPlugins(dir.resolve("plugins"))
        val cfg =
            CheckFixtures.writeConfig(
                dir,
                CheckFixtures.writeChecksYaml(dir),
                listOf(
                    "oecm.web.enabled=true",
                    "oecm.web.port=0",
                    // ⚠️ 令牌文件必须显式指到临时目录：默认值相对工作目录，会在源码树里落一份凭据
                    "oecm.web.authFile=" + dir.resolve("api-auth.tsv").asPropsValue(),
                ),
            )
        val config = AppConfigLoader.load(configPath = cfg, env = emptyMap())

        AppRuntime.assemble(config, AssemblyOverrides(startWatcher = false, env = emptyMap())).use { runtime ->
            val lines = ArrayList<String>()
            val errors = ArrayList<String>()
            // 走真实路径产出报告（真插件 + 真传输 + mock 设备），再经 ReportHub 给只读 HTTP 面
            val stop =
                ServeCommand.startupCheckIfRequested(
                    runtime.config,
                    runtime,
                    Command.Serve(waitMillis = null, checkDeviceId = "PORT1", mockDevice = true),
                    env = emptyMap(),
                    out = { lines += it },
                    err = { errors += it },
                )
            assertEquals(null, stop, "应有报告：${errors.joinToString("\n")}")
            val port = requireNotNull(runtime.webApi) { "HTTP 面应已启用" }.port
            val token =
                Files
                    .readAllLines(dir.resolve("api-auth.tsv"))
                    .first { it.isNotBlank() && !it.startsWith("#") && it.trim().endsWith("human") }
                    .trim()
                    .split(Regex("\\s+"))[0]

            val response =
                HttpClient.newHttpClient().send(
                    HttpRequest
                        .newBuilder(URI("http://127.0.0.1:$port/api/inspection-report"))
                        .header("Authorization", "Bearer $token")
                        .GET()
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
            assertEquals(200, response.statusCode(), "应取到报告：${response.body().take(300)}")

            val body = response.body()
            // 对照：报告真的在里面（否则空的 200 也能让守卫变绿）
            assertTrue(body.contains("\"checkId\""), "响应体应含检查项结构：${body.take(300)}")
            assertTrue(body.contains("detail"), "响应体应含 detail 字段：${body.take(300)}")
            assertTrue(body.contains("OBSERVED") || body.contains("FAIL"), "响应体应含真实结论：${body.take(300)}")

            assertPlain("API /api/inspection-report", body)
        }
    }

    // ========================================================================
    // ④ ★ 三条**拒绝路径**（这几行以前没人看过：运维配错时看到的第一段文字）
    // ========================================================================

    @Test
    @DisplayName("★★ 拒绝路径①：凭据取不到 —— host 的拒绝说明（含「不要写进配置文件」那句）不含记号")
    fun `credential refusal path is plain text`() {
        val dir = tempDir()
        CheckFixtures.installAllPlugins(dir.resolve("plugins"))
        val cfg = CheckFixtures.writeConfig(dir, CheckFixtures.writeChecksYaml(dir))

        // 档案里写的是"从环境变量取"，但进程环境里没有 ⇒ CREDENTIAL_UNAVAILABLE（退出码 5）
        val run = runCli(cfg, "check", "run", "PORT1", "--mock")

        assertEquals(5, run.code, "凭据取不到 ⇒ 设备被拒接入（DEVICE_REFUSED）：\n${run.all.takeLast(800)}")
        assertTrue(run.all.contains("CREDENTIAL_UNAVAILABLE"), run.all.takeLast(800))
        // ★ 这就是 t40 报回来的那句（清理后仍是"不要写进配置文件"）
        assertTrue(run.all.contains("不要写进配置文件"), run.all.takeLast(800))
        assertPlain("拒绝路径①（凭据缺失）", run.all)
    }

    @Test
    @DisplayName("★★ 拒绝路径②：指纹不匹配 —— southbound 的主机密钥失败说明（含粘贴就绪的 known_hosts 行）不含记号")
    fun `host key mismatch path is plain text`() {
        val dir = tempDir()
        startMockDevice(
            MockScenarios.of("real-field").config(
                port = 0,
                username = "mockuser",
                password = "mockpass",
                hostKeyPath = dir.resolve("hostkey.ser"),
            ),
        ).use { device ->
            CheckFixtures.storeMockCredential()
            CheckFixtures.installAllPlugins(dir.resolve("plugins"))
            val checksYaml = CheckFixtures.writeChecksYaml(dir)
            // ★ t80：设备进表；锚里写一个**别的**指纹 ⇒ 走"指纹不符"那条拒绝路径。
            //   ⚠️ 必须**同时给凭据**：凭据检查在预检期（连接之前）⇒ 没有凭据就轮不到指纹那一步。
            DeviceFixtures.seedWithCredential(
                dir,
                "MOCK1",
                host = "127.0.0.1",
                port = device.port,
                username = "mockuser",
                password = "mockpass",
                fingerprint = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            )
            val cfg = dir.resolve("wrong-fingerprint.properties")
            Files.write(
                cfg,
                listOf(
                    "oecm.plugins.dir=" + dir.resolve("plugins").asPropsValue(),
                    "oecm.checks.config=" + checksYaml.asPropsValue(),
                ).joinToString("\n").plus("\n").toByteArray(),
            )

            val run = runCli(cfg, "check", "run", "MOCK1")

            assertEquals(7, run.code, "取不到快照 ⇒ SNAPSHOT_UNAVAILABLE（退出码 7）：\n${run.all.takeLast(900)}")
            assertTrue(run.all.contains("主机密钥校验失败"), run.all.takeLast(900))
            assertTrue(run.all.contains("known_hosts"), "要给出可粘贴的处置：\n${run.all.takeLast(900)}")
            assertPlain("拒绝路径②（指纹不匹配）", run.all)
        }
    }

    @Test
    @DisplayName("★★ 拒绝路径③：判据配置非法 —— host 的配置校验消息（含打错 kind 的说明）不含记号")
    fun `invalid checks config path is plain text`() {
        val dir = tempDir()
        CheckFixtures.storeMockCredential()
        CheckFixtures.installAllPlugins(dir.resolve("plugins"))
        val badYaml = dir.resolve("checks-bad.yaml")
        Files.write(
            badYaml,
            listOf(
                "version: 1",
                "checks:",
                "  - id: \"3\"",
                "    name: 输入光功率",
                "    rule:",
                "      kind: equal_when_idle   # 打错的 kind（正确是 equals_when_idle）",
            ).joinToString("\n").plus("\n").toByteArray(),
        )
        val cfg = CheckFixtures.writeConfig(dir, badYaml)

        val run = runCli(cfg, "check", "run", "PORT1", "--mock")

        assertEquals(2, run.code, "配置非法 ⇒ 退出码 2（配置错误）：\n${run.all.takeLast(900)}")
        assertTrue(run.all.contains("equal_when_idle"), "要指出打错的那个 kind：\n${run.all.takeLast(900)}")
        assertPlain("拒绝路径③（配置非法）", run.all)
    }

    // ------------------------------------------------------------------ 断言

    /** 断言整段文本干净，失败时**把记号所在的上下文打出来**（否则只报"有记号"很难查）。 */
    private fun assertPlain(
        where: String,
        text: String,
    ) {
        val bad = DisplayText.violations(text)
        val context =
            bad.take(3).joinToString(" / ") { marker ->
                val at = text.indexOf(marker)
                text.substring((at - 40).coerceAtLeast(0), (at + 40).coerceAtMost(text.length))
            }
        assertTrue(
            bad.isEmpty(),
            "$where：检出 ${bad.size} 处 markdown 记号（契约=纯文本）⇒ $bad\n上下文：$context",
        )
    }
}
