/*
 * OECM — app (test)
 * 信任流（t74 切片③）：probe → 展示 → 人工核对 → confirm（必须回传看到的指纹）+ P7
 *
 * 【为什么用**真**假设备（而不是注入一个假的 probe）】
 *  · 这条流的价值全在"**我们真的没见过这把钥匙**→ 人核对 → 我们才记下它"。
 *    注入一个假 presentation 会把这条性质测没（假的东西当然按你写的返回）。
 *  · ★ "**探针路径零认证**"的线缆级证据已经由 t73 的 `HostKeyProbeTest` 钉住
 *    （服务端计数断言：认证回调 0 次）——**本文件不另写一套观测**；
 *    这里只补一条**应用层**的等价观察：**这台设备在凭据库里什么都没有，probe 仍然成功**
 *    ⇒ 这一步不可能递出任何凭据（没东西可递）。
 */
package com.oecm.app

import com.oecm.host.security.CredentialStore
import com.oecm.mockdevice.MockScenarios
import com.oecm.mockdevice.startMockDevice
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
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

@Timeout(300)
class DeviceTrustTest {
    @AfterEach
    fun tearDown() {
        runCatching { CredentialStore.clear() }
    }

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
                // ⚠️ 触发类路径的会话工厂故意抛：本文件不跑真巡检（probe 不走会话工厂）。
                sessionFactory = { device -> error("本用例不应建会话：$device") },
            ),
        )
    }

    private fun tokenOf(
        authFile: Path,
        source: String,
    ): String =
        Files
            .readAllLines(authFile)
            .first { it.isNotBlank() && !it.startsWith("#") && it.trim().endsWith(source) }
            .trim()
            .split(Regex("\\s+"))[0]

    private fun call(
        port: Int,
        method: String,
        path: String,
        token: String?,
        body: String? = null,
    ): HttpResponse<String> {
        val b = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).header("Content-Type", "application/json")
        token?.let { b.header("Authorization", "Bearer $it") }
        when (method) {
            "GET" -> b.GET()
            "DELETE" -> b.DELETE()
            else -> b.POST(HttpRequest.BodyPublishers.ofString(body ?: "{}"))
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun field(
        body: String,
        name: String,
    ): String = Regex("\"$name\":\"([^\"]*)\"").find(body)?.groupValues?.get(1) ?: ""

    private fun addDevice(
        port: Int,
        human: String,
        id: String,
        host: String,
    ) {
        val res = call(port, "POST", DeviceAdminRoutes.PATH_DEVICES, human, """{"id":"$id","host":"$host"}""")
        assertEquals(200, res.statusCode(), res.body())
    }

    // ========================================================================
    // 一、★ 完整信任流（P2 的顺序：先 probe → 人工确认 → 才能用）
    // ========================================================================

    @Test
    @DisplayName("★★★ probe ⇒ trusted=false（没锚）；此时触发 ⇒ 409 trust_not_confirmed；confirm 后才 trusted=true 且能触发")
    fun `full trust flow`(
        @TempDir dir: Path,
    ) {
        val device =
            startMockDevice(
                MockScenarios.of("real-field").config(port = 0, hostKeyPath = dir.resolve("hk.ser")),
            )
        try {
            val runtime = assemble(dir)
            val port = runtime.webApi!!.port
            val human = tokenOf(runtime.config.web.authFile, "human")
            try {
                addDevice(port, human, "DYN1", "127.0.0.1")
                // ⚠️ 端口要指向假设备：设备表里改端口（FileDeviceTable 没有"改端口"的 API ⇒ 用配置里的
                //    设备更合适；这里直接用 127.0.0.1 + 假设备端口重新加一台）。
                call(port, "DELETE", DeviceAdminRoutes.PATH_DEVICES + "?id=DYN1", human)
                val added =
                    call(
                        port,
                        "POST",
                        DeviceAdminRoutes.PATH_DEVICES,
                        human,
                        """{"id":"MOCK1","host":"127.0.0.1","port":"${device.port}"}""",
                    )
                assertEquals(200, added.statusCode(), added.body())
                assertTrue(added.body().contains("PENDING_TRUST"), added.body())

                // ① 没锚时触发 ⇒ 409 trust_not_confirmed（P7）
                val blocked =
                    call(
                        port,
                        "POST",
                        InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS,
                        human,
                        """{"device":"MOCK1"}""",
                    )
                assertEquals(409, blocked.statusCode(), blocked.body())
                assertTrue(blocked.body().contains("trust_not_confirmed"), blocked.body())

                // ② probe ⇒ 200 且 **trusted=false**（这正是"给人判断"的那一步），指纹与设备一致
                val probed = call(port, "POST", DeviceAdminRoutes.PATH_TRUST_PROBE, human, """{"id":"MOCK1"}""")
                assertEquals(200, probed.statusCode(), probed.body())
                val fingerprint = field(probed.body(), "fingerprint")
                assertEquals(device.hostKeyFingerprint, fingerprint, "探到的必须是设备出示的那把钥匙：${probed.body()}")
                assertEquals("false", field(probed.body(), "trusted"), "还没确认 ⇒ trusted=false（不是失败）：${probed.body()}")
                assertTrue(field(probed.body(), "short").isNotEmpty(), "要给人一个便于口头核对的短形态")

                // ③ 人核对后确认（回传**看到的那个**指纹）
                val confirmed =
                    call(
                        port,
                        "POST",
                        DeviceAdminRoutes.PATH_TRUST_CONFIRM,
                        human,
                        """{"id":"MOCK1","fingerprint":"$fingerprint"}""",
                    )
                assertEquals(200, confirmed.statusCode(), confirmed.body())
                assertEquals("probe", field(confirmed.body(), "source"), "走 probe 这条路：${confirmed.body()}")

                // ④ 再探 ⇒ trusted=true（锚已生效）
                val probed2 = call(port, "POST", DeviceAdminRoutes.PATH_TRUST_PROBE, human, """{"id":"MOCK1"}""")
                assertEquals("true", field(probed2.body(), "trusted"), "确认之后策略应当接受这把钥匙：${probed2.body()}")

                // ⑤ 现在触发不再是 409（P7 的反向对照）
                val allowed =
                    call(
                        port,
                        "POST",
                        InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS,
                        human,
                        """{"device":"MOCK1"}""",
                    )
                assertNotEquals(409, allowed.statusCode(), "确认信任后不该再被 trust_not_confirmed 挡住：${allowed.body()}")

                // ⑥ 审计：probe/confirm 都留痕，且**指纹可以记**（公钥散列不是秘密）
                val probeAudit =
                    runtime.audit
                        .snapshot()
                        .filter { it.action == "device.trust.probe" }
                        .last()
                assertEquals(fingerprint, probeAudit.detail["fingerprint"])
                val confirmAudit =
                    runtime.audit
                        .snapshot()
                        .filter { it.action == "device.trust.confirm" }
                        .single()
                assertEquals(fingerprint, confirmAudit.detail["fingerprint"])
                assertEquals("probe", confirmAudit.detail["source"])
            } finally {
                runtime.close()
            }
        } finally {
            runCatching { device.close() }
        }
    }

    @Test
    @DisplayName("★ 应用层零凭据证据：这台设备**在凭据库里什么都没有**，probe 仍然成功（没东西可递）")
    fun `probe works without any credential`(
        @TempDir dir: Path,
    ) {
        val device =
            startMockDevice(MockScenarios.of("real-field").config(port = 0, hostKeyPath = dir.resolve("hk.ser")))
        try {
            val runtime = assemble(dir)
            val port = runtime.webApi!!.port
            val human = tokenOf(runtime.config.web.authFile, "human")
            try {
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_DEVICES,
                    human,
                    """{"id":"MOCK1","host":"127.0.0.1","port":"${device.port}"}""",
                )
                assertTrue(CredentialStore.get("MOCK1") == null, "这台设备**没有**凭据（前置条件）")
                val probed = call(port, "POST", DeviceAdminRoutes.PATH_TRUST_PROBE, human, """{"id":"MOCK1"}""")
                assertEquals(200, probed.statusCode(), probed.body())
                assertEquals(device.hostKeyFingerprint, field(probed.body(), "fingerprint"))
                assertTrue(CredentialStore.get("MOCK1") == null, "probe 不得顺手存下任何凭据")
            } finally {
                runtime.close()
            }
        } finally {
            runCatching { device.close() }
        }
    }

    // ========================================================================
    // 二、盲签防线与"不提供 override"
    // ========================================================================

    @Test
    @DisplayName("★★ confirm 回传的指纹 ≠ 刚探到的那个 ⇒ 409 fingerprint_mismatch，且**锚没被写**")
    fun `echoed fingerprint must match the probe`(
        @TempDir dir: Path,
    ) {
        val device =
            startMockDevice(MockScenarios.of("real-field").config(port = 0, hostKeyPath = dir.resolve("hk.ser")))
        try {
            val runtime = assemble(dir)
            val port = runtime.webApi!!.port
            val human = tokenOf(runtime.config.web.authFile, "human")
            try {
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_DEVICES,
                    human,
                    """{"id":"MOCK1","host":"127.0.0.1","port":"${device.port}"}""",
                )
                val probed = call(port, "POST", DeviceAdminRoutes.PATH_TRUST_PROBE, human, """{"id":"MOCK1"}""")
                val seen = field(probed.body(), "fingerprint")

                val wrong =
                    call(
                        port,
                        "POST",
                        DeviceAdminRoutes.PATH_TRUST_CONFIRM,
                        human,
                        """{"id":"MOCK1","fingerprint":"SHA256:not-what-i-saw"}""",
                    )
                assertEquals(409, wrong.statusCode(), wrong.body())
                assertTrue(wrong.body().contains("fingerprint_mismatch"), wrong.body())
                assertTrue(wrong.body().contains(seen), "要说清**看到的是哪个**：${wrong.body()}")

                // ★ 锚没被写：再探仍然 trusted=false
                val again = call(port, "POST", DeviceAdminRoutes.PATH_TRUST_PROBE, human, """{"id":"MOCK1"}""")
                assertEquals("false", field(again.body(), "trusted"), "被拒的确认不得改变信任锚：${again.body()}")
                assertEquals(
                    0,
                    com.oecm.host.device
                        .SqliteDeviceTable(
                            com.oecm.host.store.SqliteStore
                                .open(dir.resolve("oecm.db")),
                        ).get("MOCK1")!!
                        .fingerprint
                        ?.length
                        ?: 0,
                    "设备表文件里不得有锚",
                )
            } finally {
                runtime.close()
            }
        } finally {
            runCatching { device.close() }
        }
    }

    @Test
    @DisplayName("★★★ 指纹不符（设备换了钥匙）⇒ 409 host_key_mismatch 且**不提供 override**；撤销→重探→重确认三步才改得动")
    fun `no override on host key change`(
        @TempDir dir: Path,
    ) {
        val first =
            startMockDevice(MockScenarios.of("real-field").config(port = 0, hostKeyPath = dir.resolve("hk1.ser")))
        val second =
            startMockDevice(MockScenarios.of("real-field").config(port = 0, hostKeyPath = dir.resolve("hk2.ser")))
        try {
            val runtime = assemble(dir)
            val port = runtime.webApi!!.port
            val human = tokenOf(runtime.config.web.authFile, "human")
            try {
                // 第一台：确认它的锚
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_DEVICES,
                    human,
                    """{"id":"MOCK1","host":"127.0.0.1","port":"${first.port}"}""",
                )
                val p1 = call(port, "POST", DeviceAdminRoutes.PATH_TRUST_PROBE, human, """{"id":"MOCK1"}""")
                val fp1 = field(p1.body(), "fingerprint")
                assertEquals(
                    200,
                    call(
                        port,
                        "POST",
                        DeviceAdminRoutes.PATH_TRUST_CONFIRM,
                        human,
                        """{"id":"MOCK1","fingerprint":"$fp1"}""",
                    ).statusCode(),
                )
                assertNotEquals(fp1, second.hostKeyFingerprint, "两台假设备必须出示**不同**的钥匙（否则本用例测不到东西）")

                // 设备"换了钥匙"：删掉再以第二台的端口加回（同一个 id、不同的钥匙）
                call(port, "DELETE", DeviceAdminRoutes.PATH_DEVICES + "?id=MOCK1", human)
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_DEVICES,
                    human,
                    """{"id":"MOCK1","host":"127.0.0.1","port":"${second.port}","fingerprint":"$fp1"}""",
                )
                val p2 = call(port, "POST", DeviceAdminRoutes.PATH_TRUST_PROBE, human, """{"id":"MOCK1"}""")
                val fp2 = field(p2.body(), "fingerprint")
                assertEquals(second.hostKeyFingerprint, fp2)

                // ★★ 拿新指纹去确认 ⇒ 拒（**没有"一键接受新指纹"这个按钮**）
                val mismatch =
                    call(
                        port,
                        "POST",
                        DeviceAdminRoutes.PATH_TRUST_CONFIRM,
                        human,
                        """{"id":"MOCK1","fingerprint":"$fp2"}""",
                    )
                assertEquals(409, mismatch.statusCode(), mismatch.body())
                assertTrue(mismatch.body().contains("host_key_mismatch"), mismatch.body())
                assertTrue(mismatch.body().contains("不要把它写进信任库"), "文案要照抄既有口径：${mismatch.body()}")
                // 两个指纹都在（排查中间人的第一手材料）
                assertTrue(mismatch.body().contains(fp1) && mismatch.body().contains(fp2), mismatch.body())
                // 锚仍是旧的（没被改）
                assertEquals(
                    fp1,
                    com.oecm.host.device
                        .SqliteDeviceTable(
                            com.oecm.host.store.SqliteStore
                                .open(dir.resolve("oecm.db")),
                        ).get("MOCK1")!!
                        .fingerprint,
                )

                // ★ 三个显式动作之后才改得动：撤销 → 重探 → 重确认
                assertEquals(200, call(port, "DELETE", DeviceAdminRoutes.PATH_TRUST + "?id=MOCK1", human).statusCode())
                val p3 = call(port, "POST", DeviceAdminRoutes.PATH_TRUST_PROBE, human, """{"id":"MOCK1"}""")
                assertEquals(
                    200,
                    call(
                        port,
                        "POST",
                        DeviceAdminRoutes.PATH_TRUST_CONFIRM,
                        human,
                        """{"id":"MOCK1","fingerprint":"${field(p3.body(), "fingerprint")}"}""",
                    ).statusCode(),
                )
                assertEquals(
                    fp2,
                    com.oecm.host.device
                        .SqliteDeviceTable(
                            com.oecm.host.store.SqliteStore
                                .open(dir.resolve("oecm.db")),
                        ).get("MOCK1")!!
                        .fingerprint,
                )

                // 审计：不符那一次**两个指纹都记了**
                val bad =
                    runtime.audit.snapshot().first {
                        it.action == "device.trust.confirm" &&
                            it.result == "failed:host_key_mismatch"
                    }
                assertEquals(fp1, bad.detail["anchored"])
                assertEquals(fp2, bad.detail["seen"])
            } finally {
                runtime.close()
            }
        } finally {
            runCatching { first.close() }
            runCatching { second.close() }
        }
    }

    // ========================================================================
    // 三、手填指纹（P11）与能力/状态码
    // ========================================================================

    @Test
    @DisplayName("★ 手填指纹允许（P11）但标 source=manual；不声明 manual 且没 probe 过 ⇒ 409（反向对照）")
    fun `manual fingerprint is allowed but marked`(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        val human = tokenOf(runtime.config.web.authFile, "human")
        try {
            call(
                port,
                "POST",
                DeviceAdminRoutes.PATH_DEVICES,
                human,
                """{"id":"MOCK1","host":"127.0.0.1","port":"830"}""",
            )
            // ① 不说 manual、也没 probe 过 ⇒ 拒（防"凭空确认一个没看过的指纹"）
            val noProbe =
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_TRUST_CONFIRM,
                    human,
                    """{"id":"MOCK1","fingerprint":"SHA256:from-console"}""",
                )
            assertEquals(409, noProbe.statusCode(), noProbe.body())
            assertTrue(noProbe.body().contains("fingerprint_mismatch"), noProbe.body())

            // ② 显式 manual=true ⇒ 允许，但审计里写明来源（**它比 probe 弱**）
            val manual =
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_TRUST_CONFIRM,
                    human,
                    """{"id":"MOCK1","fingerprint":"SHA256:from-console","manual":"true"}""",
                )
            assertEquals(200, manual.statusCode(), manual.body())
            assertEquals("manual", field(manual.body(), "source"))
            val rec = runtime.audit.snapshot().last { it.action == "device.trust.confirm" && it.result == "ok" }
            assertEquals("manual", rec.detail["source"], "手填必须留痕（它比 probe 弱）")

            // ③ 撤销 ⇒ 回到 PENDING_TRUST，且**不删设备**
            val revoked = call(port, "DELETE", DeviceAdminRoutes.PATH_TRUST + "?id=MOCK1", human)
            assertEquals(200, revoked.statusCode(), revoked.body())
            assertTrue(revoked.body().contains("PENDING_TRUST"), revoked.body())
            assertTrue(
                com.oecm.host.device
                    .SqliteDeviceTable(
                        com.oecm.host.store.SqliteStore
                            .open(dir.resolve("oecm.db")),
                    ).get("MOCK1") !=
                    null,
                "撤销信任不删设备",
            )
            assertEquals(
                "SHA256:from-console",
                runtime.audit
                    .snapshot()
                    .last { it.action == "device.trust.revoke" }
                    .detail["previous_fingerprint"],
            )
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ Agent 打四条信任路由 ⇒ 403；未知 ⇒ 404")
    fun `capability and status codes`(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        val human = tokenOf(runtime.config.web.authFile, "human")
        val agent = tokenOf(runtime.config.web.authFile, "agent")
        try {
            call(
                port,
                "POST",
                DeviceAdminRoutes.PATH_DEVICES,
                human,
                """{"id":"MOCK1","host":"127.0.0.1","port":"830"}""",
            )
            for ((method, path, body) in listOf(
                Triple("POST", DeviceAdminRoutes.PATH_TRUST_PROBE, """{"id":"MOCK1"}"""),
                // 无设备的 probe-host：能力必须与 id 版**同一个**（device.manage），不因"还没建记录"降档
                Triple("POST", DeviceAdminRoutes.PATH_TRUST_PROBE_HOST, """{"host":"127.0.0.1","port":"830"}"""),
                Triple(
                    "POST",
                    DeviceAdminRoutes.PATH_TRUST_CONFIRM,
                    """{"id":"MOCK1","fingerprint":"SHA256:x","manual":"true"}""",
                ),
                Triple("DELETE", DeviceAdminRoutes.PATH_TRUST + "?id=MOCK1", null),
            )) {
                val res = call(port, method, path, agent, body)
                assertEquals(403, res.statusCode(), "$method $path 必须要求 device.manage：${res.body()}")
                assertTrue(res.body().contains("device.manage"), res.body())
            }
            // ★ 被拒的 probe-host 不得连设备、也不得落设备（同 id 版：403 发生在读报文之前）
            assertTrue(
                runtime.audit.snapshot().none { it.action == "device.trust.probe_host" },
                "403 不该留下 probe_host 审计（它连报文都没读）：" +
                    "${runtime.audit.snapshot().filter { it.action == "device.trust.probe_host" }}",
            )
            // ⚠️ 行为变了（t80）：原来还有一组"配置设备 ⇒ 409 device_from_config"的断言。
            //    配置设备这条路径整体删除 ⇒ 那组断言的前提消失（不是措辞变了）。
            // 未知设备 ⇒ 404（不泄露存在性）
            val nope = call(port, "POST", DeviceAdminRoutes.PATH_TRUST_PROBE, human, """{"id":"NOPE"}""")
            assertEquals(404, nope.statusCode(), nope.body())
            assertTrue(nope.body().contains("no_device"), nope.body())
            // ★ 失败也留痕
            assertTrue(
                runtime.audit.snapshot().any {
                    it.action == "device.trust.probe" &&
                        it.result == "failed:no_device"
                },
            )
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ 取不到指纹（端口无人应答）⇒ 502 probe_failed（设备侧的问题，不是我们的 500），且留痕")
    fun `unreachable device is 502`(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        val human = tokenOf(runtime.config.web.authFile, "human")
        try {
            // 127.0.0.1:1 基本不可能有人监听，且连接会立刻被拒
            call(
                port,
                "POST",
                DeviceAdminRoutes.PATH_DEVICES,
                human,
                """{"id":"DEAD1","host":"127.0.0.1","port":"1"}""",
            )
            val res = call(port, "POST", DeviceAdminRoutes.PATH_TRUST_PROBE, human, """{"id":"DEAD1"}""")
            assertEquals(502, res.statusCode(), res.body())
            assertTrue(res.body().contains("probe_failed"), res.body())
            assertFalse(res.body().contains("Exception"), "不得把异常类型名抛给客户端：${res.body()}")
            assertTrue(
                runtime.audit.snapshot().any {
                    it.action == "device.trust.probe" &&
                        it.result == "failed:unreachable"
                },
            )
        } finally {
            runtime.close()
        }
    }

    // ========================================================================
    // 四、★ 无设备的 probe-host（向导第一步：设备还不存在就要能看指纹）
    //
    // 它修的是产品缺陷：id 版 probe 必须先建设备 ⇒ 用户放弃向导会留下一台
    // PENDING_TRUST 幽灵设备。本路由只做 KEX，**不读、不写设备表**。
    // ========================================================================

    @Test
    @DisplayName("★★★ 无设备 probe-host：200、指纹与 KEX 源一致、**设备表没有任何变化**（不需要设备存在）")
    fun `host probe needs no device`(
        @TempDir dir: Path,
    ) {
        val device =
            startMockDevice(MockScenarios.of("real-field").config(port = 0, hostKeyPath = dir.resolve("hk.ser")))
        try {
            val runtime = assemble(dir)
            val port = runtime.webApi!!.port
            val human = tokenOf(runtime.config.web.authFile, "human")
            try {
                val before =
                    com.oecm.host.device
                        .SqliteDeviceTable(
                            com.oecm.host.store.SqliteStore
                                .open(dir.resolve("oecm.db")),
                        ).list()
                        .map {
                            it.id to
                                it.host
                        }
                assertEquals(emptyList<Pair<String, String>>(), before, "前置条件：设备表里一台设备都没有")

                val res =
                    call(
                        port,
                        "POST",
                        DeviceAdminRoutes.PATH_TRUST_PROBE_HOST,
                        human,
                        """{"host":"127.0.0.1","port":"${device.port}"}""",
                    )
                assertEquals(200, res.statusCode(), res.body())
                assertEquals(
                    device.hostKeyFingerprint,
                    field(res.body(), "fingerprint"),
                    "探到的必须是 KEX 源出示的那把钥匙：${res.body()}",
                )
                assertTrue(field(res.body(), "short").isNotEmpty(), "要给人一个便于口头核对的短形态：${res.body()}")
                assertEquals("127.0.0.1", field(res.body(), "host"), res.body())
                assertEquals(device.port.toString(), field(res.body(), "port"), res.body())

                // ★★ 设备表**原样**：不新增、不修改（否则"最后一步才建设备"这条产品决定就失效了）
                assertEquals(
                    before,
                    com.oecm.host.device
                        .SqliteDeviceTable(
                            com.oecm.host.store.SqliteStore
                                .open(dir.resolve("oecm.db")),
                        ).list()
                        .map {
                            it.id to
                                it.host
                        },
                    "★ 无设备的 probe 不得动设备表（放弃向导不该留下任何记录）",
                )
                // 设备表在库里：probe 前后都是 0 行（上面 assertEquals 已经断言；这里再断言没有残留文件）
                assertTrue(
                    !Files.exists(dir.resolve("oecm-devices").resolve("MOCK1.properties")),
                    "★ 不得再产生设备 properties 文件（文件形态已废弃）",
                )

                // ★ 审计：一次调用一条，target 是 host:port（不是设备 id）；指纹可以记
                val rec = runtime.audit.snapshot().last { it.action == "device.trust.probe_host" }
                assertEquals("ok:untrusted", rec.result, "没有锚 ⇒ trusted=false（不是失败）：${rec.result}")
                assertEquals("127.0.0.1:${device.port}", rec.detail["target"])
                assertFalse(rec.detail.containsKey("device"), "★ 不能记成设备 id（这台设备还不存在）：${rec.detail}")
                assertEquals(device.hostKeyFingerprint, rec.detail["fingerprint"], "指纹可以进审计（公钥散列不是秘密）")
            } finally {
                runtime.close()
            }
        } finally {
            runCatching { device.close() }
        }
    }

    @Test
    @DisplayName("★ 无设备 probe-host：缺/空 host 或 port、端口非数字/越界 ⇒ 400；失败也留痕，且不建设备")
    fun `host probe bad fields are 400`(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        val human = tokenOf(runtime.config.web.authFile, "human")
        try {
            val badBodies =
                listOf(
                    """{"port":"830"}""",
                    """{"host":"   ","port":"830"}""",
                    """{"host":"127.0.0.1"}""",
                    """{"host":"127.0.0.1","port":""}""",
                    """{"host":"127.0.0.1","port":"abc"}""",
                    """{"host":"127.0.0.1","port":"0"}""",
                    """{"host":"127.0.0.1","port":"65536"}""",
                )
            badBodies.forEach { body ->
                val res = call(port, "POST", DeviceAdminRoutes.PATH_TRUST_PROBE_HOST, human, body)
                assertEquals(400, res.statusCode(), "报文 $body 必须 400：${res.body()}")
                assertTrue(res.body().contains("bad_request"), res.body())
            }
            // ★ "一次调用一条审计"：字段错误也要留痕（否则向导里"探不了"没人查得到）
            val recs = runtime.audit.snapshot().filter { it.action == "device.trust.probe_host" }
            assertEquals(badBodies.size, recs.size, "每次调用一条审计：${recs.map { it.result }}")
            assertTrue(recs.all { it.result == "failed:bad_request" }, "${recs.map { it.result }}")
            // ★ 报文错误不得建连接、更不得建设备
            assertEquals(
                0,
                com.oecm.host.device
                    .SqliteDeviceTable(
                        com.oecm.host.store.SqliteStore
                            .open(dir.resolve("oecm.db")),
                    ).list()
                    .size,
                "400 不得建设备",
            )
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★★ 无设备 probe-host：对端无人应答 ⇒ 502 probe_failed，响应里**没有**库名/类名（细节只进审计）")
    fun `host probe unreachable is 502`(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        val human = tokenOf(runtime.config.web.authFile, "human")
        try {
            // 127.0.0.1:1 基本不可能有人监听，且连接会立刻被拒
            val res =
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_TRUST_PROBE_HOST,
                    human,
                    """{"host":"127.0.0.1","port":"1"}""",
                )
            assertEquals(502, res.statusCode(), "设备侧的问题 ⇒ 502（不是 500）：${res.body()}")
            assertTrue(res.body().contains("probe_failed"), res.body())
            assertTrue(res.body().contains("取指纹失败"), "客户端只给一句人话：${res.body()}")
            listOf("Exception", "java.", "com.oecm", "Netconf", "mina", "sshj").forEach { leak ->
                assertFalse(
                    res.body().contains(leak, ignoreCase = true),
                    "★ 响应不得泄露库名/类名（$leak）：${res.body()}",
                )
            }
            // ★ 完整原因进审计（运维查得到）——这是"细节不进响应"的配套，不是可选项
            val rec = runtime.audit.snapshot().last { it.action == "device.trust.probe_host" }
            assertEquals("failed:unreachable", rec.result)
            assertEquals("127.0.0.1:1", rec.detail["target"])
            assertTrue((rec.detail["reason"] ?: "").isNotEmpty(), "★ 失败细节必须进审计：${rec.detail}")
        } finally {
            runtime.close()
        }
    }
}
