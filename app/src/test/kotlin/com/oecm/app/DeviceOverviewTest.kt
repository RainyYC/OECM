/*
 * OECM — app
 * `GET /api/devices/overview` 的网（设备总览：面板首屏那几格数字的**唯一来源**）
 *
 * ============================================================================
 * 【这张网要防的三件事，各自对应一组用例】
 *
 *   ① **数字算错**：面板拿到的每个计数都必须与后端事实逐一对上。
 *      最要命的是 `devicesWithFail` —— 它是面板上"这台设备有问题"的**唯一依据**，
 *      算漏一台 = 界面上少报一台故障设备。故用例里刻意摆了**三种**报告形态：
 *      有 FAIL 的 / 只有 PASS 的 / 有 FAIL 但设备**已经从设备表删掉**的。
 *
 *   ② **假装知道**：拿不到子能力时**不许返回 0**。
 *      0 是一个断言（"确实没有未通过项"），而我们没资格知道 —— 必须 `available=false`。
 *      这条是"宁可说不知道"的纪律在**数字**上的落点：面板据此渲染「—」而不是一个
 *      会被读成"没问题"的 0。用例逐字断言 `available=false` **且**
 *      **响应里不出现任何计数键**（防的是"顺手填 0"）。
 *
 *   ③ **接线漏了**：路由注册要**真的挂到运行的服务器上**。
 *      既有教训：单测直接调 handler 全绿、真部署里 404。
 *      ⇒ 最后一组用例走**真 runtime**（`assemble`）+ 真 HTTP + 真令牌文件。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.engine.InspectionReport
import com.oecm.host.audit.InMemoryAuditLog
import com.oecm.host.device.FileDeviceTable
import com.oecm.host.security.FileCredentialVault
import com.oecm.host.web.ApiAccessAudit
import com.oecm.host.web.ApiTokenFile
import com.oecm.host.web.HttpApiServer
import com.oecm.plugin.Report
import com.oecm.southbound.model.CheckResult
import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.model.DeviceRef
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

@Timeout(120)
class DeviceOverviewTest {
    // ── 一个**受控的**服务器：只挂总览这一条路由，依赖全由用例自己摆 ──────────────
    private class Fixture(
        dir: Path,
    ) : AutoCloseable {
        val store: FileDeviceTable = FileDeviceTable.open(dir.resolve("devices"))
        val vault: FileCredentialVault = FileCredentialVault.open(dir.resolve("credentials.tsv"))
        val hub = ReportHub(Clock.systemUTC())
        var pending: Int = 0
        val server: HttpApiServer
        val port: Int
        val authFile: Path = dir.resolve("api-auth.tsv")

        init {
            Files.createFile(
                authFile,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
            )
            Files.writeString(
                authFile,
                listOf(
                    "# 总览路由用例的令牌",
                    // 人：三列 ⇒ 取上限（含 device.read / inspection.read / approval.decide）
                    "tok-human-0123456789 operator human",
                    // Agent：上限**不含** approval.decide（见 ApiCapability 的 ceiling）
                    "tok-agent-0123456789 operator agent",
                    // 收窄到只有 device.read 的人令牌
                    "tok-devonly-0123456789 readonly human device.read",
                ).joinToString("\n") + "\n",
            )
            server =
                HttpApiServer(
                    requestedPort = 0,
                    verifier = ApiTokenFile.loadOrCreate(authFile).verifier(),
                    audit = ApiAccessAudit(InMemoryAuditLog(), Clock.systemUTC()),
                )
            DeviceOverviewRoutes.register(
                server = server,
                store = store,
                credentials = vault,
                reportHub = hub,
                pendingRequests = { pending },
            )
            port = server.start()
        }

        fun addDevice(
            id: String,
            fingerprint: String?,
        ) {
            store.create(id, "10.0.0.1", 830, fingerprint, "operator")
        }

        fun addCredential(id: String) {
            vault.put(
                id,
                "u",
                com.oecm.host.security.Secret
                    .of("p".toCharArray()),
            )
        }

        /** 摆一份报告：把 `statuses` 逐条变成结果。 */
        fun addReport(
            deviceId: String,
            statuses: List<CheckStatus>,
        ) {
            hub.put(
                InspectionReport(
                    device = DeviceRef(opaqueId = deviceId),
                    startedAt = Instant.parse("2026-10-16T09:26:41Z"),
                    reports =
                        statuses.mapIndexed { i, s ->
                            Report(
                                checkId = "check-$i",
                                results =
                                    listOf(
                                        CheckResult(
                                            checkId = "check-$i",
                                            subject = "PORT-1-1-$i",
                                            status = s,
                                            expected = "e",
                                            actual = "a",
                                            detail = "d",
                                        ),
                                    ),
                            )
                        },
                    notRun = emptyList(),
                ),
            )
        }

        fun get(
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

        override fun close() = server.close()
    }

    // ══ ① 数字必须与后端事实逐一对上 ═══════════════════════════════════════
    @Test
    @DisplayName("★ 设备计数：在册 / 已确认信任 / 待确认 / 有凭据 / 无凭据 —— 五项都要对得上")
    fun deviceCounts(
        @TempDir dir: Path,
    ) {
        Fixture(dir).use { f ->
            f.addDevice("OXC-155", "SHA256:aaa")
            f.addDevice("OXC-157", "SHA256:bbb")
            f.addDevice("OXC-161", null) // 还没确认信任锚
            f.addCredential("OXC-155")
            f.addCredential("OXC-157")

            val body = f.get(DeviceOverviewRoutes.PATH_DEVICE_OVERVIEW, "tok-human-0123456789").body()
            assertTrue(body.contains("\"total\":\"3\""), body)
            assertTrue(body.contains("\"trustConfirmed\":\"2\""), body)
            assertTrue(body.contains("\"trustPending\":\"1\""), body)
            assertTrue(body.contains("\"credentialPresent\":\"2\""), body)
            assertTrue(body.contains("\"credentialMissing\":\"1\""), body)
        }
    }

    @Test
    @DisplayName("★ 一份报告都没有：byDevice 是空数组、latestReceivedAt 是 null（不是 0 时刻）")
    fun noReportsAtAll(
        @TempDir dir: Path,
    ) {
        Fixture(dir).use { f ->
            f.addDevice("OXC-155", "SHA256:aaa")
            val body = f.get(DeviceOverviewRoutes.PATH_DEVICE_OVERVIEW, "tok-human-0123456789").body()
            assertTrue(body.contains("\"devicesWithReport\":\"0\""), body)
            assertTrue(body.contains("\"devicesWithFail\":\"0\""), body)
            assertTrue(body.contains("\"byDevice\":[]"), body)
            assertTrue(body.contains("\"latestReceivedAt\":null"), body)
        }
    }

    @Test
    @DisplayName("★★ devicesWithFail 只数**最近一份报告里有 FAIL** 的设备（三种形态各一台）")
    fun devicesWithFailCountsOnlyFailures(
        @TempDir dir: Path,
    ) {
        Fixture(dir).use { f ->
            f.addDevice("has-fail", "SHA256:a")
            f.addDevice("all-pass", "SHA256:b")
            f.addDevice("no-report", "SHA256:c")
            f.addReport("has-fail", listOf(CheckStatus.PASS, CheckStatus.FAIL, CheckStatus.OBSERVED))
            f.addReport("all-pass", listOf(CheckStatus.PASS, CheckStatus.PASS, CheckStatus.SKIPPED_UNUSED))

            val body = f.get(DeviceOverviewRoutes.PATH_DEVICE_OVERVIEW, "tok-human-0123456789").body()
            assertTrue(body.contains("\"devicesWithReport\":\"2\""), body)
            assertTrue(body.contains("\"devicesWithFail\":\"1\""), "有 FAIL 的只有一台：$body")

            // 逐台的状态计数（后端自己报出来的值的一次计数）
            assertTrue(body.contains("\"id\":\"has-fail\""), body)
            // ⚠️ 逐字断言要带上编码器真实的分隔（`jsonObject` 用 `", "`）——
            //    这里断的是**同一个响应的同一段**，不是"碰巧包含"。
            assertTrue(body.contains("\"pass\":\"1\", \"fail\":\"1\", \"observed\":\"1\""), body)
            // 跳过**不是**通过，也不参与 devicesWithFail
            assertTrue(body.contains("\"skippedUnused\":\"1\""), body)
        }
    }

    @Test
    @DisplayName("★ 观测值/跳过照样计数，但它们**不**让设备进 devicesWithFail（不是结论）")
    fun observedAndSkippedAreNotFailures(
        @TempDir dir: Path,
    ) {
        Fixture(dir).use { f ->
            f.addDevice("quiet", "SHA256:a")
            f.addReport(
                "quiet",
                listOf(
                    CheckStatus.OBSERVED,
                    CheckStatus.SKIPPED_ROLE,
                    CheckStatus.SKIPPED_IDLE_CROSS,
                    CheckStatus.SKIPPED_UNUSED,
                    CheckStatus.DISABLED,
                    CheckStatus.PENDING_CONVERGENCE,
                    CheckStatus.DATA_MISSING,
                ),
            )
            val body = f.get(DeviceOverviewRoutes.PATH_DEVICE_OVERVIEW, "tok-human-0123456789").body()
            assertTrue(body.contains("\"devicesWithFail\":\"0\""), "没有 FAIL 就不该进：$body")
            assertTrue(body.contains("\"observed\":\"1\""), body)
            assertTrue(body.contains("\"skippedIdleCross\":\"1\""), body)
            assertTrue(body.contains("\"dataMissing\":\"1\""), body)
        }
    }

    @Test
    @DisplayName("★ 设备删了但报告还在内存里：reportsHeld 与 byDevice 允许对不上（如实给出，不掩盖）")
    fun staleReportsAreVisibleNotHidden(
        @TempDir dir: Path,
    ) {
        Fixture(dir).use { f ->
            f.addDevice("kept", "SHA256:a")
            f.addDevice("gone", "SHA256:b")
            f.addReport("kept", listOf(CheckStatus.PASS))
            f.addReport("gone", listOf(CheckStatus.FAIL))
            assertTrue(f.store.delete("gone"))

            val body = f.get(DeviceOverviewRoutes.PATH_DEVICE_OVERVIEW, "tok-human-0123456789").body()
            assertTrue(body.contains("\"reportsHeld\":\"2\""), "hub 里确实还存着两份：$body")
            assertTrue(body.contains("\"devicesWithReport\":\"1\""), "在册设备里只有一台有报告：$body")
            assertFalse(body.contains("\"id\":\"gone\""), "已删除的设备不该出现在 byDevice 里：$body")
        }
    }

    @Test
    @DisplayName("★★★ 每个 CheckStatus 取值都在响应里有自己的键、且一条不丢（entries 驱动）")
    fun everyStatusIsCountedAndNamed(
        @TempDir dir: Path,
    ) {
        // ⚠️ 这条是**枚举驱动**的（不写死清单）：将来加一个状态值，
        //    若它没有自己的键、或计数把它漏掉，这里就红 —— 那正是"面板少报一类"的根因。
        //    本文件因此被登记为 ⌾ 枚举/聚合消费者（StatusConsumerNetTest 的清单）。
        Fixture(dir).use { f ->
            f.addDevice("d", "SHA256:a")
            // 每个状态各 2 条：一条太少，"计数=1"容易被巧合掩盖。
            f.addReport("d", CheckStatus.entries.flatMap { listOf(it, it) })

            val body = f.get(DeviceOverviewRoutes.PATH_DEVICE_OVERVIEW, "tok-human-0123456789").body()
            val row = body.substringAfter("\"byDevice\":[")
            val counts = row.substringAfter("\"counts\":{").substringBefore("}")

            // ① 键的数量必须等于枚举的取值数（多一个/少一个都红）
            val keys = counts.split(",").map { it.substringBefore(":").trim().trim('"') }.filter { it.isNotEmpty() }
            assertEquals(
                CheckStatus.entries.size,
                keys.size,
                "counts 的键数必须等于 CheckStatus 的取值数（新增状态忘了给键？）：$counts",
            )
            // ② 每个键的值都是 2（每个状态各摆了 2 条）
            assertTrue(
                counts.split(",").all { it.substringAfter(":").trim().trim('"') == "2" },
                "每个状态各 2 条，计数必须都是 2：$counts",
            )
            // ③ 总条数 = 取值数 × 2（没有条目被静默丢弃）
            assertTrue(
                body.contains("\"results\":\"" + (CheckStatus.entries.size * 2) + "\""),
                "结果总数必须等于各状态条数之和：$body",
            )
        }
    }

    // ══ ② 拿不到子能力 ⇒ available=false，且**不出现任何计数**（不假装知道）════
    @Test
    @DisplayName("★★ 没有 inspection.read ⇒ inspection.available=false，且响应里**没有**任何一个巡检计数")
    fun inspectionBlockIsAbsentNotZero(
        @TempDir dir: Path,
    ) {
        Fixture(dir).use { f ->
            f.addDevice("OXC-155", "SHA256:a")
            f.addReport("OXC-155", listOf(CheckStatus.PASS, CheckStatus.FAIL))

            val res = f.get(DeviceOverviewRoutes.PATH_DEVICE_OVERVIEW, "tok-devonly-0123456789")
            assertEquals(200, res.statusCode(), res.body())
            val body = res.body()
            assertTrue(body.contains("\"available\":\"false\""), body)
            assertTrue(body.contains("\"required\":\"inspection.read\""), "要点明缺哪个能力：$body")
            // ★ 这几条才是这张网的重点：**不许**出现 0
            for (key in listOf("devicesWithFail", "devicesWithReport", "reportsHeld", "byDevice")) {
                assertFalse(body.contains("\"$key\""), "拿不到能力却给了 $key —— 那是在假装知道：$body")
            }
            // 设备那一块仍然照给（它只要 device.read）
            assertTrue(body.contains("\"total\":\"1\""), body)
        }
    }

    @Test
    @DisplayName("★ Agent 的上限不含 approval.decide ⇒ approvals.available=false（人不缺）")
    fun approvalsRequireDecideCapability(
        @TempDir dir: Path,
    ) {
        Fixture(dir).use { f ->
            f.pending = 3
            val agent = f.get(DeviceOverviewRoutes.PATH_DEVICE_OVERVIEW, "tok-agent-0123456789").body()
            assertTrue(agent.contains("\"required\":\"approval.decide\""), agent)
            assertFalse(agent.contains("\"pending\""), "Agent 看不到待批数：$agent")

            val human = f.get(DeviceOverviewRoutes.PATH_DEVICE_OVERVIEW, "tok-human-0123456789").body()
            assertTrue(human.contains("\"pending\":\"3\""), human)
            assertTrue(human.contains("\"available\":\"true\""), human)
        }
    }

    @Test
    @DisplayName("★ 总览要 device.read：连它都没有 ⇒ 403 missing_capability")
    fun requiresDeviceRead(
        @TempDir dir: Path,
    ) {
        Fixture(dir).use { f ->
            // 一个**只有** inspection.read 的令牌：连设备表都不该看见
            val authFile = f.authFile
            Files.writeString(
                authFile,
                Files.readString(authFile) + "tok-noread-0123456789 readonly human inspection.read\n",
            )
            val other =
                HttpApiServer(
                    requestedPort = 0,
                    verifier = ApiTokenFile.loadOrCreate(authFile).verifier(),
                    audit = ApiAccessAudit(InMemoryAuditLog(), Clock.systemUTC()),
                )
            DeviceOverviewRoutes.register(other, f.store, f.vault, f.hub) { 0 }
            val port = other.start()
            try {
                val res =
                    HttpClient.newHttpClient().send(
                        HttpRequest
                            .newBuilder(
                                URI("http://127.0.0.1:$port${DeviceOverviewRoutes.PATH_DEVICE_OVERVIEW}"),
                            ).header("Authorization", "Bearer tok-noread-0123456789")
                            .GET()
                            .build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                assertEquals(403, res.statusCode(), res.body())
                assertTrue(res.body().contains("missing_capability"), res.body())
                assertTrue(res.body().contains("device.read"), res.body())
            } finally {
                other.close()
            }
        }
    }

    // ══ ③ 真 runtime + 真 HTTP：防"注册漏了 ⇒ 单测全绿、部署 404" ═════════════
    @Test
    @DisplayName("★★ 走真 runtime：路由确实挂在运行的服务器上（不是只有 handler 能用）")
    fun routeIsWiredIntoTheRealRuntime(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val token = tokenOf(runtime.config.web.authFile, "human")
            val res =
                HttpClient.newHttpClient().send(
                    HttpRequest
                        .newBuilder(
                            URI("http://127.0.0.1:$port${DeviceOverviewRoutes.PATH_DEVICE_OVERVIEW}"),
                        ).header("Authorization", "Bearer $token")
                        .GET()
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
            assertEquals(200, res.statusCode(), "路由没挂上？${res.statusCode()} ${res.body()}")
            assertTrue(res.body().contains("\"devices\""), res.body())
            assertTrue(res.body().contains("\"inspection\""), res.body())
            assertTrue(res.body().contains("\"approvals\""), res.body())
            // 空 runtime：0 台设备、0 份报告 —— 这一组数字**是**真的断言（我们确实知道）
            assertTrue(res.body().contains("\"total\":\"0\""), res.body())
            assertTrue(res.body().contains("\"byDevice\":[]"), res.body())
        } finally {
            runtime.close()
        }
    }

    /** 从令牌文件里取某个来源的第一条令牌（与 InspectionProgressTest 同法）。 */
    private fun tokenOf(
        authFile: Path,
        source: String,
    ): String =
        Files
            .readAllLines(authFile)
            .first { it.isNotBlank() && !it.startsWith("#") && it.trim().endsWith(source) }
            .trim()
            .split(Regex("\\s+"))[0]

    private fun assemble(dir: Path): AppRuntime {
        val plugins = dir.resolve("plugins").also { Files.createDirectories(it) }
        val cfg = dir.resolve("app.properties")
        Files.writeString(
            cfg,
            listOf(
                "oecm.plugins.dir=${plugins.asPropsValue()}",
                "oecm.devices.dir=${dir.resolve("oecm-devices").asPropsValue()}",
                "oecm.credentials.file=${dir.resolve("oecm-credentials.tsv").asPropsValue()}",
                "oecm.web.enabled=true",
                "oecm.web.port=0",
                "oecm.web.authFile=${dir.resolve("api-auth.tsv").asPropsValue()}",
            ).joinToString("\n") + "\n",
        )
        val config = AppConfigLoader.load(configPath = cfg, env = emptyMap())
        return AppRuntime.assemble(
            config,
            AssemblyOverrides(
                startWatcher = false,
                discoverPlugins = false,
                env = emptyMap(),
                clock = Clock.systemUTC(),
            ),
        )
    }
}
