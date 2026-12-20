/*
 * OECM — app (test)
 * 设备与凭据的管理端点（t74 切片①②⑤ 的第一条竖线）：能力 / 状态码 / 口令不回显 / 审计
 *
 * 【这三条是本文件的重点】
 *  · ★ **口令绝不回显**：响应体里不出现口令，**连 username 也不出现**（它是自由文本）；
 *  · ★ **审计里没有口令、也没有口令的散列**：只断言"没出现"不够 —— 还要断言**字段集恰好是已知那些**
 *    （否则新增一个 `password_hash` 字段就能溜过"没出现原文"这条）；
 *  · ★ **删设备 ⇒ 凭据也删，但审计历史仍在**（append-only 的意义）。
 */
package com.oecm.app

import com.oecm.host.audit.AuditRecord
import com.oecm.host.security.CredentialStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64

class DeviceAdminTest {
    @AfterEach
    fun tearDown() {
        runCatching { CredentialStore.clear() }
    }

    private fun assemble(
        dir: Path,
        validator: CredentialValidator = DeviceFixtures.alwaysValidCredentials(),
    ): AppRuntime {
        val plugins = dir.resolve("plugins").also { Files.createDirectories(it) }
        val cfg = dir.resolve("app.properties")
        Files.writeString(
            cfg,
            listOf(
                "oecm.plugins.dir=${plugins.asPropsValue()}",
                // ★ 管理端点用的两处落点（t74）：动态设备表目录 + 文件凭据库
                "oecm.devices.dir=${dir.resolve("oecm-devices").asPropsValue()}",
                "oecm.credentials.file=${dir.resolve("oecm-credentials.tsv").asPropsValue()}",
                "oecm.web.enabled=true",
                "oecm.web.port=0",
                "oecm.web.authFile=${dir.resolve("api-auth.tsv").asPropsValue()}",
                // 一台**配置设备**（用来钉"API 不可删 / 不可改凭据"）
                // ★ t80：设备只有一个来源（设备表）⇒ 夹具写表（原来写在配置里）。
                //   锚 + 凭据都给 ⇒ 这台是"档案完整"的对照组。
            ).joinToString("\n") + "\n",
        )
        DeviceFixtures.seedWithCredential(dir, "CFG1", host = "10.1.2.3", port = 830, fingerprint = "SHA256:cfg-anchor")
        val config = AppConfigLoader.load(configPath = cfg, env = emptyMap())
        return AppRuntime.assemble(
            config,
            AssemblyOverrides(
                startWatcher = false,
                discoverPlugins = false,
                env = emptyMap(),
                // 本用例的对象不是"验证" ⇒ 别让它去连 10.1.2.3 等 10s（见 DeviceFixtures 的说明）。
                credentialValidator = validator,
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

    private fun audits(
        runtime: AppRuntime,
        action: String,
    ): List<AuditRecord> = runtime.audit.snapshot().filter { it.action == action }

    /** 一份**形状合法**的 SHA-256 指纹（32 字节 → base64；它是测试构造值，不是任何真实密钥）。 */
    private fun validFingerprint(seed: Int = 0): String =
        "SHA256:" +
            Base64
                .getEncoder()
                .withoutPadding()
                .encodeToString(ByteArray(32) { i -> (i + seed).toByte() })

    /** test-host 的一档失败：期望状态码与既有 code（见 `ValidationResult.Kind`）。 */
    private data class FailureCase(
        val kind: ValidationResult.Kind,
        val hostKey: String?,
        val status: Int,
        val code: String,
    )

    // ========================================================================
    // 一、列设备
    // ========================================================================

    @Test
    @DisplayName("★ 列设备：设备在表里、信任锚已确认；agent 也读得到（device.read 在它的上限里）")
    fun `list devices`(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val res = call(port, "GET", DeviceAdminRoutes.PATH_DEVICES, human)
            assertEquals(200, res.statusCode(), res.body())
            assertTrue(res.body().contains("\"id\":\"CFG1\""), res.body())
            // ★ 数组必须是**数组**（不是被转义成字符串的 "[…]"）—— 这条断言是 t74 抓到的真 bug 的守卫
            assertTrue(res.body().contains("\"devices\":[{\"id\":\"CFG1\""), "devices 必须是 JSON 数组：${res.body()}")
            // ⚠️ 行为变了（t80）：`source` 字段**整个删除** —— 设备只有一个来源，
            //    "这台从哪来"不再是个问题（原来是 config|dynamic 二选一）。
            assertFalse(res.body().contains("\"source\""), "没有第二个来源 ⇒ 也不该再有 source 字段：${res.body()}")
            assertTrue(res.body().contains("\"trust\":\"CONFIRMED\""), res.body())

            // 反向对照：agent 有 device.read（能力是收窄，不是禁用）
            val agent = tokenOf(runtime.config.web.authFile, "agent")
            assertEquals(200, call(port, "GET", DeviceAdminRoutes.PATH_DEVICES, agent).statusCode())
        } finally {
            runtime.close()
        }
    }

    // ========================================================================
    // 二、加设备（能力 + 独占 + 配置冲突 + 口令不许走错门）
    // ========================================================================

    @Test
    @DisplayName("★★ Agent 打 device.manage / device.credential.write ⇒ 403（「每次要审批」是能力上不可达）")
    fun `agent cannot manage`(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val agent = tokenOf(runtime.config.web.authFile, "agent")
            val add = call(port, "POST", DeviceAdminRoutes.PATH_DEVICES, agent, """{"id":"DYN1","host":"10.1.2.9"}""")
            assertEquals(403, add.statusCode(), add.body())
            assertTrue(add.body().contains("device.manage"), add.body())
            val cred =
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_CREDENTIALS,
                    agent,
                    """{"id":"DYN1","username":"u","password":"pw"}""",
                )
            assertEquals(403, cred.statusCode(), cred.body())
            assertTrue(cred.body().contains("device.credential.write"), cred.body())
            // ★ 带 hostKey 的"组合动作"同样不可达（能力闸在解析 hostKey **之前**：
            //   否则 agent 就能借一次 add 顺手立锚 —— 那等于绕开 device.manage 的授权）。
            val addWithAnchor =
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_DEVICES,
                    agent,
                    """{"id":"DYN2","host":"10.1.2.10","hostKey":"${validFingerprint()}"}""",
                )
            assertEquals(403, addWithAnchor.statusCode(), addWithAnchor.body())
            assertTrue(addWithAnchor.body().contains("device.manage"), addWithAnchor.body())
            // ★ 被拒的请求不得留下任何设备/凭据
            assertEquals(1, runtime.deviceCatalog.profiles().size, "只有夹具种下的那一台：${runtime.config.devices.map { it.id }}")
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ 人加设备 ⇒ 200 PENDING_TRUST（无锚）；同 id 再建 ⇒ 409 device_exists（带创建者）")
    fun `add device and duplicate`(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val first =
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_DEVICES,
                    human,
                    """{"id":"DYN1","host":"10.1.2.9","port":"830"}""",
                )
            assertEquals(200, first.statusCode(), first.body())
            assertTrue(first.body().contains("\"state\":\"PENDING_TRUST\""), "没给锚 ⇒ 待确认：${first.body()}")

            val again = call(port, "POST", DeviceAdminRoutes.PATH_DEVICES, human, """{"id":"DYN1","host":"10.9.9.9"}""")
            assertEquals(409, again.statusCode(), again.body())
            assertTrue(again.body().contains("device_exists"), again.body())
            assertTrue(again.body().contains("createdBy"), "要回现有那条的信息（信息不丢）：${again.body()}")

            // 落盘：文件存在（持久性由 host 的 FileDeviceTableTest 钉；这里只确认它真的写了）
            assertTrue(runtime.deviceCatalog.profiles().any { it.id == "DYN1" }, "必须落盘")
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★★ 口令不许走错门：`POST /api/devices` 里出现口令形状的字段 ⇒ 400（且留痕）")
    fun `password must not ride along`(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val res =
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_DEVICES,
                    human,
                    """{"id":"DYN2","host":"10.1.2.9","password":"SuperSecret123"}""",
                )
            assertEquals(400, res.statusCode(), res.body())
            assertTrue(res.body().contains("bad_request"), res.body())
            assertFalse(res.body().contains("SuperSecret123"), "★ 响应不得回显口令")
            assertFalse(runtime.deviceCatalog.profiles().any { it.id == "DYN2" }, "被拒的写入不得落盘")
            assertTrue(
                audits(runtime, "device.add").any { it.result == "failed:bad_request" },
                "★ 失败也留痕（t53 的纪律）：${audits(runtime, "device.add").map { it.result }}",
            )
        } finally {
            runtime.close()
        }
    }

    // ========================================================================
    // 二·a、加设备带 hostKey：**一次写入** = 建设备 + 立信任锚（面板向导"最后一步才建设备"）
    // ========================================================================

    @Test
    @DisplayName("★★ `POST /api/devices` 带 hostKey ⇒ 落库即 CONFIRMED（组合动作）；不带 ⇒ 仍是 PENDING_TRUST")
    fun `add device with hostKey confirms trust atomically`(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val fp = validFingerprint()

            val added =
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_DEVICES,
                    human,
                    """{"id":"DYN1","host":"10.1.2.9","port":"830","hostKey":"$fp"}""",
                )
            assertEquals(200, added.statusCode(), added.body())
            assertTrue(added.body().contains("\"state\":\"CONFIRMED\""), "带 hostKey ⇒ 一次写入就确认：${added.body()}")

            // 设备表里落的就是那个锚（设备表 = 唯一来源）
            val stored =
                com.oecm.host.device
                    .SqliteDeviceTable(
                        com.oecm.host.store.SqliteStore
                            .open(dir.resolve("oecm.db")),
                    ).get("DYN1")!!
            assertEquals(fp, stored.fingerprint, "入库的锚必须就是调用方核对过的那一个")
            assertTrue(stored.trustConfirmed)

            // 列表里也是 CONFIRMED + 指纹（面板据此显示"已确认"）
            val listed = call(port, "GET", DeviceAdminRoutes.PATH_DEVICES, human)
            assertTrue(listed.body().contains("\"id\":\"DYN1\""), listed.body())
            assertTrue(listed.body().contains("\"trust\":\"CONFIRMED\""), listed.body())
            assertTrue(listed.body().contains(fp), listed.body())

            // ★ 审计：仍是**一条** device.add，detail 里带信任结果；组合动作**没有**另发 confirm 审计
            val addAudit = audits(runtime, "device.add").last { it.detail["device"] == "DYN1" }
            assertEquals("ok", addAudit.result)
            assertEquals("CONFIRMED", addAudit.detail["trust"])
            assertTrue(
                audits(runtime, "device.trust.confirm").isEmpty(),
                "组合动作跳过 device.trust.confirm（替代证据在 device.add 的 trust 字段）",
            )

            // 反向对照：不带 hostKey ⇒ 行为与以前完全一致（PENDING_TRUST）
            val plain =
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_DEVICES,
                    human,
                    """{"id":"DYN2","host":"10.1.2.10"}""",
                )
            assertEquals(200, plain.statusCode(), plain.body())
            assertTrue(plain.body().contains("\"state\":\"PENDING_TRUST\""), "不给锚不得变 CONFIRMED：${plain.body()}")
            assertEquals(
                "PENDING_TRUST",
                audits(runtime, "device.add").last { it.detail["device"] == "DYN2" }.detail["trust"],
            )

            // 旧字段名 fingerprint 仍然可用（已发布的调用方不该被迫改）
            val legacy =
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_DEVICES,
                    human,
                    """{"id":"DYN3","host":"10.1.2.11","fingerprint":"$fp"}""",
                )
            assertEquals(200, legacy.statusCode(), legacy.body())
            assertTrue(legacy.body().contains("\"state\":\"CONFIRMED\""), legacy.body())
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★★ hostKey 形状不合法 ⇒ 400 且**不落库**（绝不静默降级成 PENDING_TRUST）")
    fun `invalid hostKey is rejected`(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val bads = listOf("not-a-fingerprint", "SHA256:", "SHA256:AAAA")
            bads.forEachIndexed { i, bad ->
                val res =
                    call(
                        port,
                        "POST",
                        DeviceAdminRoutes.PATH_DEVICES,
                        human,
                        """{"id":"BAD$i","host":"10.1.2.9","port":"830","hostKey":"$bad"}""",
                    )
                assertEquals(400, res.statusCode(), "hostKey=$bad 必须 400：${res.body()}")
                assertTrue(res.body().contains("bad_request"), res.body())
                assertTrue(res.body().contains("hostKey"), "要**点名**哪个字段不合法：${res.body()}")
                assertFalse(
                    runtime.deviceCatalog.profiles().any { it.id == "BAD$i" },
                    "被拒的写入不得落盘（否则用户会以为锚已立）",
                )
            }
            assertTrue(
                audits(runtime, "device.add").count { it.result == "failed:bad_request" } >= bads.size,
                "★ 失败也留痕：${audits(runtime, "device.add").map { it.result }}",
            )
        } finally {
            runtime.close()
        }
    }

    // ========================================================================
    // 二·b、无状态凭据测试（test-host：设备还不存在时也能"先测后写"）
    // ========================================================================

    @Test
    @DisplayName("★★★ test-host 成功：复用同一 validator；响应只有长度；**不读不写设备表**")
    fun `test host credential success`(
        @TempDir dir: Path,
    ) {
        val fp = validFingerprint()
        var calls = 0
        var seenHost: String? = null
        var seenPort: Int? = null
        var seenFp: String? = null
        val validator =
            CredentialValidator { device, user, pass ->
                calls++
                seenHost = device.host
                seenPort = device.port
                seenFp = device.fingerprint
                assertEquals("ops-ro", user)
                assertEquals("SuperSecret123", pass)
                ValidationResult.Success
            }
        val runtime = assemble(dir, validator)
        val port = runtime.webApi!!.port
        val username = "ops-ro"
        val password = "SuperSecret123"
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val before =
                com.oecm.host.device
                    .SqliteDeviceTable(
                        com.oecm.host.store.SqliteStore
                            .open(dir.resolve("oecm.db")),
                    ).list()
                    .map {
                        it.id
                    }

            val res =
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_CREDENTIAL_TEST_HOST,
                    human,
                    """{"host":"10.1.2.9","port":"830","username":"$username","password":"$password","hostKey":"$fp"}""",
                )
            assertEquals(200, res.statusCode(), res.body())
            assertTrue(res.body().contains("\"host\":\"10.1.2.9\""), res.body())
            assertTrue(res.body().contains("\"port\":\"830\""), res.body())
            assertTrue(res.body().contains("\"tested\":\"true\""), res.body())
            assertTrue(res.body().contains("\"stored\":\"false\""), "★ 只验证、不落库：${res.body()}")
            assertEquals(
                username.length.toString(),
                Regex("\"username_len\":\"(\\d+)\"").find(res.body())!!.groupValues[1],
            )
            assertEquals(
                password.length.toString(),
                Regex("\"password_len\":\"(\\d+)\"").find(res.body())!!.groupValues[1],
            )
            assertFalse(res.body().contains(username), "★ 连 username 也不回显：${res.body()}")
            assertFalse(res.body().contains(password), "★ 口令绝不回显：${res.body()}")

            assertEquals(1, calls, "同一份校验实现必须被调用一次")
            assertEquals("10.1.2.9", seenHost)
            assertEquals(830, seenPort)
            assertEquals(fp, seenFp, "hostKey 必须交给 validator 当锚（不是丢掉）")

            // ★ 设备表**一点没动**：没多、没少、没改
            assertEquals(
                before,
                com.oecm.host.device
                    .SqliteDeviceTable(
                        com.oecm.host.store.SqliteStore
                            .open(dir.resolve("oecm.db")),
                    ).list()
                    .map {
                        it.id
                    },
            )
            assertFalse(runtime.deviceCatalog.profiles().any { it.id == "test-host" }, "临时记录不得落盘")

            // ★ 审计：一条 test_host，target = host:port，只有长度、没有 username/口令原文
            val rec = audits(runtime, "device.credential.test_host").last()
            assertEquals("ok", rec.result)
            assertEquals("10.1.2.9:830", rec.detail["target"])
            assertEquals(username.length.toString(), rec.detail["username_len"])
            assertEquals(password.length.toString(), rec.detail["password_len"])
            assertEquals(
                setOf("source", "subject", "via", "tool", "api", "target", "username_len", "password_len"),
                rec.detail.keys,
                "★ 字段集必须恰好是这些（不许出现 username/password 原文或散列）",
            )
            assertTrue(rec.detail.values.none { it.contains(username) || it.contains(password) })
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★★ test-host 字段非法 / hostKey 形状非法 ⇒ 400；**validator 一次都不调**、设备表不变")
    fun `test host rejects malformed requests`(
        @TempDir dir: Path,
    ) {
        var calls = 0
        val validator =
            CredentialValidator { _, _, _ ->
                calls++
                ValidationResult.Success
            }
        val runtime = assemble(dir, validator)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val before =
                com.oecm.host.device
                    .SqliteDeviceTable(
                        com.oecm.host.store.SqliteStore
                            .open(dir.resolve("oecm.db")),
                    ).list()
                    .map {
                        it.id
                    }
            val cases =
                listOf(
                    """{"port":"830","username":"u","password":"p"}""" to "缺少 host",
                    """{"host":"10.1.2.9","username":"u","password":"p"}""" to "缺少 port",
                    """{"host":"10.1.2.9","port":"0","username":"u","password":"p"}""" to "port 必须是数字且在 1..65535",
                    """{"host":"10.1.2.9","port":"830","password":"p"}""" to "缺少 username",
                    """{"host":"10.1.2.9","port":"830","username":"u"}""" to "缺少 password",
                    """{"host":"10.1.2.9","port":"830","username":"u","password":"p","hostKey":"nope"}""" to "hostKey",
                )
            cases.forEach { (body, expected) ->
                val res = call(port, "POST", DeviceAdminRoutes.PATH_CREDENTIAL_TEST_HOST, human, body)
                assertEquals(400, res.statusCode(), "$expected ⇒ ${res.body()}")
                assertTrue(res.body().contains("bad_request"), res.body())
                assertTrue(res.body().contains(expected), "错误信息必须点出问题（$expected）：${res.body()}")
            }
            assertEquals(0, calls, "报文非法时不得去连设备")
            assertEquals(
                before,
                com.oecm.host.device
                    .SqliteDeviceTable(
                        com.oecm.host.store.SqliteStore
                            .open(dir.resolve("oecm.db")),
                    ).list()
                    .map {
                        it.id
                    },
            )
            assertEquals(
                cases.size,
                audits(runtime, "device.credential.test_host").count { it.result == "failed:bad_request" },
                "★ 每一次失败都要留痕",
            )
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ test-host 要 device.credential.write：Agent ⇒ 403；validator 一次都不调")
    fun `test host requires capability`(
        @TempDir dir: Path,
    ) {
        var calls = 0
        val validator =
            CredentialValidator { _, _, _ ->
                calls++
                ValidationResult.Success
            }
        val runtime = assemble(dir, validator)
        val port = runtime.webApi!!.port
        try {
            val agent = tokenOf(runtime.config.web.authFile, "agent")
            val res =
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_CREDENTIAL_TEST_HOST,
                    agent,
                    """{"host":"10.1.2.9","port":"830","username":"u","password":"p","hostKey":"${validFingerprint()}"}""",
                )
            assertEquals(403, res.statusCode(), res.body())
            assertTrue(res.body().contains("missing_capability"), res.body())
            assertTrue(res.body().contains("device.credential.write"), "要点明缺哪个能力：${res.body()}")
            assertEquals(0, calls, "能力不够时连设备都不该碰")
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★★ test-host 失败分类：不可达/握手失败 ⇒ 502；口令错/锚不符/无锚 ⇒ 既有 422 code")
    fun `test host failure mapping`(
        @TempDir dir: Path,
    ) {
        val fp = validFingerprint()
        val cases =
            listOf(
                FailureCase(ValidationResult.Kind.CONNECTIVITY, fp, 502, "credential_unreachable"),
                FailureCase(ValidationResult.Kind.AUTHENTICATION, fp, 422, "credential_auth_failed"),
                FailureCase(ValidationResult.Kind.HOST_KEY, fp, 422, "credential_host_key_failed"),
                FailureCase(ValidationResult.Kind.NO_ANCHOR, null, 422, "credential_no_trust_anchor"),
            )
        // ⚠️ 固定在**装配之后**取：夹具在 assemble 里才种下 CFG1（装配前设备表目录可能还不存在）。
        val before =
            run {
                val runtime = assemble(dir)
                try {
                    com.oecm.host.device
                        .SqliteDeviceTable(
                            com.oecm.host.store.SqliteStore
                                .open(dir.resolve("oecm.db")),
                        ).list()
                        .map {
                            it.id
                        }
                } finally {
                    runtime.close()
                }
            }
        cases.forEach { case ->
            var seenFp: String? = "sentinel"
            val validator =
                CredentialValidator { device, _, _ ->
                    seenFp = device.fingerprint
                    // 与 RealCredentialValidator 的第一步同形：**没有锚 ⇒ 一个字节都不发**。
                    if (device.fingerprint == null) {
                        ValidationResult.Failed(ValidationResult.Kind.NO_ANCHOR)
                    } else {
                        ValidationResult.Failed(case.kind)
                    }
                }
            val runtime = assemble(dir, validator)
            try {
                val human = tokenOf(runtime.config.web.authFile, "human")
                val hk = case.hostKey?.let { ",\"hostKey\":\"$it\"" } ?: ""
                val res =
                    call(
                        runtime.webApi!!.port,
                        "POST",
                        DeviceAdminRoutes.PATH_CREDENTIAL_TEST_HOST,
                        human,
                        """{"host":"10.1.2.9","port":"830","username":"u","password":"p"$hk}""",
                    )
                assertEquals(case.status, res.statusCode(), "${case.kind} ⇒ ${res.body()}")
                assertTrue(res.body().contains("\"error\":\"${case.code}\""), res.body())
                // ★ 响应只给人话：不把异常类名/堆栈抛给客户端。
                assertFalse(res.body().contains("Exception"), "响应不得泄露异常类名：${res.body()}")
                assertFalse(res.body().contains("Netconf"), "响应不得泄露库名：${res.body()}")

                // 无锚那一档：validator 收到的确实是 null（证明"没锚 ⇒ 不发口令"不是靠运气）
                if (case.kind == ValidationResult.Kind.NO_ANCHOR) assertEquals(null, seenFp)

                // ★ 审计：失败也留痕；target 是 host:port，只有长度、没有用户名/口令
                val rec = audits(runtime, "device.credential.test_host").last()
                assertEquals("failed:${case.code}", rec.result)
                assertEquals("10.1.2.9:830", rec.detail["target"])
                assertEquals(case.kind.name, rec.detail["kind"])
                assertFalse(rec.detail.containsKey("username"), "审计不得记 username 原文")
                assertFalse(rec.detail.containsKey("password"), "审计不得记口令原文")
                assertTrue(rec.detail.values.none { it == "u" || it == "p" })
            } finally {
                runtime.close()
            }
        }
        // 四种失败都不许改设备表
        assertEquals(
            before,
            com.oecm.host.device
                .SqliteDeviceTable(
                    com.oecm.host.store.SqliteStore
                        .open(dir.resolve("oecm.db")),
                ).list()
                .map {
                    it.id
                },
        )
    }

    // ========================================================================
    // 三、写凭据：不回显 + 只记长度
    //   ⚠️ t80：原来这里还有一条"配置设备的凭据走 env/Vault ⇒ 文件库对它不生效 ⇒ 409"。
    //      配置设备这条路径整体删除后，"这台设备的凭据在哪"只剩**一个**答案（0600 凭据库）
    //      ⇒ 那条用例的前提消失（行为变了，不是措辞变了）。
    // ========================================================================

    @Test
    @DisplayName("★★★ 写凭据 ⇒ 200 且**响应里没有口令、也没有 username**；审计只有长度（字段集恰好已知）")
    fun `credential is never echoed and audit only has lengths`(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        val password = "SuperSecret123"
        val username = "ops-ro"
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            call(port, "POST", DeviceAdminRoutes.PATH_DEVICES, human, """{"id":"DYN1","host":"10.1.2.9"}""")
            val res =
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_CREDENTIALS,
                    human,
                    """{"id":"DYN1","username":"$username","password":"$password"}""",
                )
            assertEquals(200, res.statusCode(), res.body())
            // ★ 响应不回显：口令、username 都不许出现
            assertFalse(res.body().contains(password), "★ 口令绝不回显：${res.body()}")
            assertFalse(res.body().contains(username), "★ 连 username 也不回显（它也是自由文本）：${res.body()}")
            assertEquals(
                password.length.toString(),
                Regex("\"password_len\":\"(\\d+)\"").find(res.body())!!.groupValues[1],
            )

            // 真写进去了：能取到（本进程内）
            assertEquals(
                password,
                CredentialStore
                    .get("DYN1")!!
                    .password
                    .revealForSessionUse()
                    .concatToString(),
            )
            // 文件 0600
            assertEquals(
                java.nio.file.attribute.PosixFilePermissions
                    .fromString("rw-------"),
                Files.getPosixFilePermissions(dir.resolve("oecm-credentials.tsv")),
            )

            // ★★ 审计：只有长度，且**字段集恰好是已知那些**（否则新加一个 password_hash 会溜过去）
            val rec = audits(runtime, "device.credential.write").last()
            assertEquals("ok", rec.result)
            assertEquals("DYN1", rec.detail["device"])
            assertEquals("DYN1", rec.detail["key"])
            assertEquals(username.length.toString(), rec.detail["username_len"])
            assertEquals(password.length.toString(), rec.detail["password_len"])
            assertEquals("false", rec.detail["overwrite"], "第一次写 ⇒ overwrite=false")
            assertEquals(
                setOf(
                    "source",
                    "subject",
                    "via",
                    "tool",
                    "api",
                    "device",
                    "key",
                    "username_len",
                    "password_len",
                    "overwrite",
                ),
                rec.detail.keys,
                "★ 字段集必须**恰好**是这些：多一个 password_hash 之类的字段就等于把口令（或它的指纹）留档了",
            )
            assertTrue(rec.detail.values.none { it.contains(password) }, "审计里不得出现口令原文")
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ 覆盖已有凭据 ⇒ overwrite=true；不存在的设备 ⇒ 404（不泄露存在性）")
    fun `overwrite and config device`(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            call(port, "POST", DeviceAdminRoutes.PATH_DEVICES, human, """{"id":"DYN1","host":"10.1.2.9"}""")
            call(
                port,
                "POST",
                DeviceAdminRoutes.PATH_CREDENTIALS,
                human,
                """{"id":"DYN1","username":"u1","password":"pw1"}""",
            )
            val second =
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_CREDENTIALS,
                    human,
                    """{"id":"DYN1","username":"u2","password":"pw2"}""",
                )
            assertEquals(200, second.statusCode(), second.body())
            assertEquals("true", audits(runtime, "device.credential.write").last().detail["overwrite"])
            assertEquals(
                "pw2",
                CredentialStore
                    .get("DYN1")!!
                    .password
                    .revealForSessionUse()
                    .concatToString(),
            )

            // ★ 行为变了：切到一台**档案完整**的设备（夹具种下的 CFG1）也能写凭据了 ——
            //   它不再是"配置设备"，凭据就落在同一个 0600 凭据库里。
            val seeded =
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_CREDENTIALS,
                    human,
                    """{"id":"CFG1","username":"u","password":"pw"}""",
                )
            assertEquals(200, seeded.statusCode(), seeded.body())

            val unknown =
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_CREDENTIALS,
                    human,
                    """{"id":"NOPE","username":"u","password":"pw"}""",
                )
            assertEquals(404, unknown.statusCode(), unknown.body())
            assertTrue(unknown.body().contains("no_device"), unknown.body())
        } finally {
            runtime.close()
        }
    }

    // ========================================================================
    // 四、删设备：连带删凭据 + 审计历史仍在（t80：配置设备的 409 已随那条路径一起删除）
    // ========================================================================

    @Test
    @DisplayName("★★★ 删设备 ⇒ 凭据也删（内存+文件），但**审计历史仍在**；不存在的设备 ⇒ 404")
    fun `delete removes credential but not history`(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            call(port, "POST", DeviceAdminRoutes.PATH_DEVICES, human, """{"id":"DYN1","host":"10.1.2.9"}""")
            call(
                port,
                "POST",
                DeviceAdminRoutes.PATH_CREDENTIALS,
                human,
                """{"id":"DYN1","username":"u","password":"pw"}""",
            )
            assertTrue(CredentialStore.get("DYN1") != null)

            val del = call(port, "DELETE", DeviceAdminRoutes.PATH_DEVICES + "?id=DYN1", human)
            assertEquals(200, del.statusCode(), del.body())
            assertTrue(del.body().contains("\"credentialRemaining\":\"false\""), del.body())

            // ★ 凭据没了（内存 + 库）
            assertTrue(CredentialStore.get("DYN1") == null, "★ 删设备必须把内存里的凭据也删掉")
            val db =
                com.oecm.host.store.SqliteStore
                    .open(dir.resolve("oecm.db"))
            assertNull(db.credentials.find("DYN1"), "库里也不得残留")
            assertNull(db.devices.find("DYN1"), "设备表里也没了")

            // ★★ 但**审计历史仍在**（append-only；`device` 是字符串不是外键）
            assertTrue(audits(runtime, "device.add").any { it.result == "ok" }, "加设备的审计必须还在")
            assertTrue(audits(runtime, "device.credential.write").any { it.result == "ok" }, "写凭据的审计必须还在")
            assertTrue(audits(runtime, "device.delete").any { it.result == "ok" })
            assertTrue(audits(runtime, "device.credential.delete").any { it.result == "ok" })

            // ★ 行为变了：t80 起**所有**设备都只能来自设备表 ⇒ 原先"配置设备不可删"的 409 不存在了，
            //   删一台档案完整的设备与删任何一台一样成功（"删了重启又回来"这件事结构上不可能）。
            val seeded = call(port, "DELETE", DeviceAdminRoutes.PATH_DEVICES + "?id=CFG1", human)
            assertEquals(200, seeded.statusCode(), seeded.body())
            assertTrue(runtime.deviceCatalog.find("CFG1") == null, "删掉后目录里不该还有它")
            // 反向对照：不存在的设备 ⇒ 404（不泄露存在性）
            val nope = call(port, "DELETE", DeviceAdminRoutes.PATH_DEVICES + "?id=NOPE", human)
            assertEquals(404, nope.statusCode(), nope.body())
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ 400：只收扁平 JSON（嵌套拒）；加设备缺 id/host 也 400（不透露内部结构）")
    fun `bad bodies are 400`(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val nested = call(port, "POST", DeviceAdminRoutes.PATH_DEVICES, human, """{"id":{"a":"b"}}""")
            assertEquals(400, nested.statusCode(), nested.body())
            val missing = call(port, "POST", DeviceAdminRoutes.PATH_DEVICES, human, """{"id":"X"}""")
            assertEquals(400, missing.statusCode(), missing.body())
            val badId =
                call(port, "POST", DeviceAdminRoutes.PATH_DEVICES, human, """{"id":"../escape","host":"10.0.0.1"}""")
            assertEquals(400, badId.statusCode(), badId.body())
        } finally {
            runtime.close()
        }
    }
}
