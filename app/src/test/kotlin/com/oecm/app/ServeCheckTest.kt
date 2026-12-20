/*
 * OECM — app (test)
 * `serve --check=<设备id>`：常驻进程启动时跑一次巡检，把报告留在内存里
 *
 * ============================================================================
 * 【本文件钉的三条性质（每条都防一种"不报错的错误"）】
 *
 *  1. **给了 `--check` ⇒ 报告真的留在内存里**。没有它，`t32` 的只读 HTTP 面
 *     在生产上永远只能答 NO_REPORT —— 运维面板看不到任何真数据。
 *  2. **不给 `--check` ⇒ 一次设备访问都没有**。默认行为不得被"顺手加个启动巡检"改变：
 *     "我只是起个服务"变成"我顺手动了设备"，而这件事**不会报错**。
 *  3. ★★ **报告里有 FAIL ⇒ `serve` 不退出**。FAIL 是业务结论，与"服务该不该跑"是两件事；
 *     若把业务结论当启动失败，设备一有问题服务就挂 —— 而那正是最需要看面板的时候。
 *     另一半：**没能产出报告**（档案/准入/配置/快照）必须**沿用 `check run` 的退出码**退出，
 *     不许"降级成没有报告的常驻"（那会让运维以为服务正常，面板却永远空着）。
 *
 * ⚠️ 本文件用**真插件 jar + 真传输链路（mock 设备）**跑，不用假夹具：
 *    假报告能验证"存进去了"，但验证不了"这条路径真的产出了计划内逐项交代"。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.engine.CrossLinksUnavailableException
import com.oecm.host.device.DeviceProfile
import com.oecm.host.security.CredentialStore
import com.oecm.host.security.DeviceCredential
import com.oecm.plugin.Reply
import com.oecm.plugin.Rpc
import com.oecm.southbound.transport.NetconfTransport
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.nio.file.Files
import java.nio.file.Path

@Timeout(120)
class ServeCheckTest {
    private val tempDirs = ArrayList<Path>()

    @AfterEach
    fun cleanup() {
        runCatching { CredentialStore.clear() }
        tempDirs.forEach { CheckFixtures.deleteTree(it) }
        tempDirs.clear()
    }

    private fun tempDir(): Path = CheckFixtures.tempDir("oecm-serve-").also { tempDirs.add(it) }

    /**
     * 装好"世界"：插件 + 判据配置 + 设备档案（可选 web 行）。
     *
     * ⚠️ 启用 HTTP 面时**必须显式给 authFile**：默认值 `api-auth.tsv` 是**相对工作目录**的，
     *    测试一跑就会在源码树里落一份令牌文件（已实测踩到）。令牌文件是凭据，
     *    它的位置必须由用例指定到临时目录。
     */
    private fun assembleWorld(
        dir: Path,
        extraConfig: List<String> = emptyList(),
    ): AppRuntime {
        CheckFixtures.storeMockCredential()
        CheckFixtures.installAllPlugins(dir.resolve("plugins"))
        val webEnabled = extraConfig.any { it.startsWith("oecm.web.enabled=") }
        val extra =
            if (webEnabled && extraConfig.none { it.startsWith("oecm.web.authFile=") }) {
                extraConfig + ("oecm.web.authFile=" + dir.resolve("api-auth.tsv").asPropsValue())
            } else {
                extraConfig
            }
        val cfg = CheckFixtures.writeConfig(dir, CheckFixtures.writeChecksYaml(dir), extra)
        val config = AppConfigLoader.load(configPath = cfg, env = emptyMap())
        return AppRuntime.assemble(config, AssemblyOverrides(startWatcher = false, env = emptyMap()))
    }

    private fun serve(
        checkDeviceId: String? = null,
        mock: Boolean = false,
    ) = Command.Serve(waitMillis = null, checkDeviceId = checkDeviceId, mockDevice = mock)

    // ========================================================================
    // 一、给了 --check：报告留在内存里（缺口本身）
    // ========================================================================

    @Test
    @DisplayName("★★ serve --check：启动时跑一次，报告进 ReportHub（HTTP 面因此有真数据可取）")
    fun serveWithCheckLeavesReportInMemory() {
        val dir = tempDir()
        val runtime = assembleWorld(dir, listOf("oecm.web.enabled=true", "oecm.web.port=0"))
        val lines = ArrayList<String>()
        val errors = ArrayList<String>()
        runtime.use {
            assertNull(runtime.reportHub.latest(), "前提：装配完还没有任何报告")

            val stop =
                ServeCommand.startupCheckIfRequested(
                    runtime.config,
                    runtime,
                    serve(checkDeviceId = "PORT1", mock = true),
                    env = emptyMap(),
                    out = { lines += it },
                    err = { errors += it },
                )

            assertNull(stop, "巡检产出了报告 ⇒ serve 应继续常驻（返回 null），实际=$stop\n${errors.joinToString("\n")}")
            val stored = runtime.reportHub.latest()
            assertNotNull(stored, "报告必须留在内存里（这正是本笔要修的缺口）")
            // 上面的断言通过后即可安全断言非空（JUnit 的 assertNotNull 不带合约，Kotlin 看不到）
            val report = stored!!.report
            assertEquals("PORT1", report.device.opaqueId)
            // 计划内每一项都要有交代（有结论或写明为什么没跑）——只断言"非空"会漏掉整轮空报告
            val accounted = report.reports.map { it.checkId } + report.notRun.map { it.checkId }
            assertEquals(
                CheckPlan.PLANNED.map { it.id }.sorted(),
                accounted.sorted(),
                "报告必须对**计划内**的项逐项交代（#12 已按产品裁决移出计划，不该再出现在这里）：" +
                    "结论=${stored.report.reports.map { it.checkId }} " +
                    "未跑=${stored.report.notRun.map { it.checkId to it.reason }}",
            )
            assertTrue(
                lines.joinToString("\n").contains("本次报告已就绪"),
                "要打印取报告的地址，运维才知道去哪看：${lines.joinToString("\n")}",
            )
        }
    }

    @Test
    @DisplayName("★★ 报告里有 FAIL ⇒ serve **不退出**（FAIL 是业务结论，不是启动失败）")
    fun serveDoesNotExitOnBusinessFailures() {
        val dir = tempDir()
        val runtime = assembleWorld(dir)
        val lines = ArrayList<String>()
        runtime.use {
            val stop =
                ServeCommand.startupCheckIfRequested(
                    runtime.config,
                    runtime,
                    serve(checkDeviceId = "PORT1", mock = true),
                    env = emptyMap(),
                    out = { lines += it },
                    err = { _ -> },
                )

            val report = runtime.reportHub.latest()!!.report
            assertTrue(
                report.hasFailure(),
                "前提：这份 mock 样本应当跑出 FAIL（否则本用例没测到东西）：" +
                    report.reports.flatMap { it.results }.map { it.subject to it.status },
            )
            assertNull(stop, "有 FAIL 也必须继续常驻（`check run` 那里 6 是终态，这里不是）")
            assertTrue(
                lines.joinToString("\n").contains("不因此退出"),
                "要把这条语义打出来（否则运维会以为 FAIL 把服务弄挂了）：${lines.joinToString("\n")}",
            )
        }
    }

    // ========================================================================
    // 二、不给 --check：一次设备访问都没有（默认行为不变）
    // ========================================================================

    @Test
    @DisplayName("★★ 不给 --check ⇒ 零设备访问（默认行为不得被改变）")
    fun serveWithoutCheckTouchesNoDevice() {
        val dir = tempDir()
        // 会话工厂做计数替身：任何一次建会话都会被记下来（并直接失败，免得静默继续）
        var sessions = 0
        CheckFixtures.storeMockCredential()
        CheckFixtures.installAllPlugins(dir.resolve("plugins"))
        val cfg = CheckFixtures.writeConfig(dir, CheckFixtures.writeChecksYaml(dir))
        val config = AppConfigLoader.load(configPath = cfg, env = emptyMap())
        AppRuntime
            .assemble(
                config,
                AssemblyOverrides(
                    startWatcher = false,
                    env = emptyMap(),
                    sessionFactory = { _ ->
                        sessions++
                        error("不给 --check 时不得建立任何设备会话")
                    },
                ),
            ).use { runtime ->
                val stop =
                    ServeCommand.startupCheckIfRequested(
                        runtime.config,
                        runtime,
                        serve(checkDeviceId = null),
                        env = emptyMap(),
                        out = { _ -> },
                        err = { _ -> },
                    )

                assertNull(stop, "没给 --check ⇒ 什么都不做（返回 null，继续常驻）")
                assertNull(runtime.reportHub.latest(), "没跑巡检 ⇒ 不得凭空有报告")
                assertEquals(0, sessions, "不给 --check 时不得建立任何设备会话：实际 $sessions 次")
            }
    }

    // ========================================================================
    // 三、没能产出报告：沿用 check run 的退出码，不许降级成"空面板常驻"
    // ========================================================================

    @Test
    @DisplayName("★ 设备不在档案里 ⇒ 退出码沿用 check run（配置错 2），不进入常驻")
    fun unknownDeviceExitsWithConfigError() {
        val dir = tempDir()
        val runtime = assembleWorld(dir)
        val errors = ArrayList<String>()
        runtime.use {
            val stop =
                ServeCommand.startupCheckIfRequested(
                    runtime.config,
                    runtime,
                    serve(checkDeviceId = "NOPE", mock = true),
                    env = emptyMap(),
                    out = { _ -> },
                    err = { errors += it },
                )

            assertEquals(AppMain.EXIT_CONFIG_ERROR, stop, "没跑成 ⇒ 必须退出，且用既有退出码")
            assertTrue(errors.joinToString("\n").contains("没有 'NOPE'"), errors.joinToString("\n"))
            assertTrue(
                errors.joinToString("\n").contains("不会带着空面板常驻"),
                "要说清为什么退出（否则会像「启动了但没报告」）：${errors.joinToString("\n")}",
            )
            assertNull(runtime.reportHub.latest())
        }
    }

    @Test
    @DisplayName("★ 取不到快照 ⇒ 退出码 7（与 check run 同一约定），且报告不入内存")
    fun snapshotUnavailableExitsWithSeven() {
        val dir = tempDir()
        val runtime = assembleWorld(dir)
        val errors = ArrayList<String>()
        runtime.use {
            val stop =
                ServeCommand.startupCheckIfRequested(
                    runtime.config,
                    runtime,
                    serve(checkDeviceId = "PORT1", mock = true),
                    env = emptyMap(),
                    out = { _ -> },
                    err = { errors += it },
                    // 传输替身：任何一次 RPC 都失败 ⇒ 引擎按"这一步取不到"拒绝产出快照
                    transportFactory = { _: DeviceProfile, _: DeviceCredential, _: HostKeyPolicy ->
                        object : NetconfTransport {
                            override val protocol: String = "always-fails"

                            override suspend fun rpc(request: Rpc): Reply =
                                throw CrossLinksUnavailableException("测试构造：取不到交叉数据")

                            override fun close() = Unit
                        }
                    },
                )

            assertEquals(CheckRunCommand.EXIT_SNAPSHOT_UNAVAILABLE, stop, "取不到快照 ⇒ 退出码 7")
            assertNull(runtime.reportHub.latest(), "没产出报告就不能往 hub 里放东西")
            assertTrue(errors.joinToString("\n").contains("无法产出结论"), errors.joinToString("\n"))
        }
    }

    @Test
    @DisplayName("★ 设备被拒接入（凭据取不到）⇒ 退出码 5（沿用 check run），且**不建会话**")
    fun refusedDeviceExitsWithFive() {
        val dir = tempDir()
        // ★ §9.7 删除（t74）后，白名单不再是拒绝来源 ⇒ 这里改用"凭据取不到"这条 fail-closed
        //   （它仍在，而且是"能打哪些机器"在删除后的主要约束之一）。
        CheckFixtures.storeMockCredential()
        CheckFixtures.installAllPlugins(dir.resolve("plugins"))
        val checks = CheckFixtures.writeChecksYaml(dir)
        // ★ t80：设备进表（唯一来源）；锚给了、凭据**不给** ⇒ 拒接入走"凭据取不到"这一档。
        DeviceFixtures.seed(dir, "PORT2", host = "10.9.9.9", port = 830, fingerprint = "SHA256:port2-anchor")
        val cfg = CheckFixtures.writeConfig(dir, checks, emptyList())
        val config = AppConfigLoader.load(configPath = cfg, env = emptyMap())
        AppRuntime.assemble(config, AssemblyOverrides(startWatcher = false, env = emptyMap())).use { runtime ->
            val errors = ArrayList<String>()
            var sessions = 0
            val stop =
                ServeCommand.startupCheckIfRequested(
                    runtime.config,
                    runtime,
                    serve(checkDeviceId = "PORT2", mock = false),
                    env = emptyMap(),
                    out = { _ -> },
                    err = { errors += it },
                    transportFactory = { _, _, _ ->
                        sessions++
                        error("被拒的设备不得建立会话")
                    },
                )

            assertEquals(CheckRunCommand.EXIT_DEVICE_REFUSED, stop, "被拒接入 ⇒ 退出码 5")
            assertEquals(0, sessions, "被拒接入时不得建立任何传输/会话")
            assertTrue(errors.joinToString("\n").contains("被拒接入"), errors.joinToString("\n"))
        }
    }

    // ========================================================================
    // 四、CLI 解析（`serve --check` 的入口形状）
    // ========================================================================

    @Test
    @DisplayName("CLI：serve --check=<id> [--mock] 解析正确；--mock 单独出现被拒（它只在 --check 时才有意义）")
    fun cliParsesCheckOption() {
        val ok = Cli.parse(listOf("serve", "--check=PORT1", "--mock", "--wait-millis=10"), emptyMap())
        val cmd = (ok as Invocation.Run).command as Command.Serve
        assertEquals("PORT1", cmd.checkDeviceId)
        assertTrue(cmd.mockDevice)
        assertEquals(10L, cmd.waitMillis)

        // 不给 --check：与从前一致（两个新字段都是默认值）
        val plain = (Cli.parse(listOf("serve"), emptyMap()) as Invocation.Run).command as Command.Serve
        assertNull(plain.checkDeviceId)
        assertFalse(plain.mockDevice)

        // --mock 单独出现：拒绝，并说清怎么改
        val mockAlone = Cli.parse(listOf("serve", "--mock"), emptyMap())
        assertTrue(mockAlone is Invocation.Invalid, "应被拒：$mockAlone")
        assertTrue((mockAlone as Invocation.Invalid).message.contains("--check"), mockAlone.message)

        // --check= 空值：拒绝（不要"静默当成没给"）
        val empty = Cli.parse(listOf("serve", "--check="), emptyMap())
        assertTrue(empty is Invocation.Invalid, "应被拒：$empty")

        // 未知参数：仍然拒绝（原有行为不变）
        assertTrue(Cli.parse(listOf("serve", "--nope"), emptyMap()) is Invocation.Invalid)
    }

    @Test
    @DisplayName("用例需要的世界齐全：九份插件 jar + 判据样本（缺一即失败，不跳过）")
    fun worldIsComplete() {
        val dir = tempDir()
        val jars = CheckFixtures.installAllPlugins(dir.resolve("plugins"))
        assertEquals(11, jars.size, "十一个检查项插件 jar（主 jar + #1/#2/#4/#5/#6/#7/#8/#9/#10/#11）")
        assertTrue(Files.isRegularFile(CheckFixtures.writeChecksYaml(dir)))
    }
}
