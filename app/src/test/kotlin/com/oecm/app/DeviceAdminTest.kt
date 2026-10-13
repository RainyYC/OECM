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
import com.oecm.host.security.DeviceCredential
import com.oecm.host.security.Secret
import com.oecm.host.device.DeviceStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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

class DeviceAdminTest {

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
                // ★ 管理端点用的两处落点（t74）：动态设备表目录 + 文件凭据库
                "oecm.devices.dir=${dir.resolve("oecm-devices").asPropsValue()}",
                "oecm.credentials.file=${dir.resolve("oecm-credentials.tsv").asPropsValue()}",
                "oecm.web.enabled=true",
                "oecm.web.port=0",
                "oecm.web.authFile=${dir.resolve("api-auth.tsv").asPropsValue()}",
                // 一台**配置设备**（用来钉"API 不可删 / 不可改凭据"）
                "devices.CFG1.host=10.1.2.3",
                "devices.CFG1.port=830",
                "devices.CFG1.vendor=acme",
                "devices.CFG1.model=OXC-1",
                "devices.CFG1.credential.storeKey=cfg1",
                "devices.CFG1.hostKey.fingerprints=SHA256:cfg-anchor",
            ).joinToString("\n") + "\n",
        )
        val config = AppConfigLoader.load(configPath = cfg, env = emptyMap())
        CredentialStore.store(DeviceCredential("cfg1", "u", Secret.of("p".toCharArray())))
        return AppRuntime.assemble(
            config,
            AssemblyOverrides(startWatcher = false, discoverPlugins = false, env = emptyMap()),
        )
    }

    private fun tokenOf(authFile: Path, source: String): String =
        Files.readAllLines(authFile)
            .first { it.isNotBlank() && !it.startsWith("#") && it.trim().endsWith(source) }
            .trim().split(Regex("\\s+"))[0]

    private fun call(port: Int, method: String, path: String, token: String?, body: String? = null): HttpResponse<String> {
        val b = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).header("Content-Type", "application/json")
        token?.let { b.header("Authorization", "Bearer $it") }
        when (method) {
            "GET" -> b.GET()
            "DELETE" -> b.DELETE()
            else -> b.POST(HttpRequest.BodyPublishers.ofString(body ?: "{}"))
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun audits(runtime: AppRuntime, action: String): List<AuditRecord> =
        runtime.audit.snapshot().filter { it.action == action }

    // ========================================================================
    // 一、列设备
    // ========================================================================

    @Test
    @DisplayName("★ 列设备：配置设备 source=config、信任锚已确认；agent 也读得到（device.read 在它的上限里）")
    fun `list devices`(@TempDir dir: Path) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val res = call(port, "GET", DeviceAdminRoutes.PATH_DEVICES, human)
            assertEquals(200, res.statusCode(), res.body())
            assertTrue(res.body().contains("\"id\":\"CFG1\""), res.body())
            // ★ 数组必须是**数组**（不是被转义成字符串的 "[…]"）—— 这条断言是 t74 抓到的真 bug 的守卫
            assertTrue(res.body().contains("\"devices\":[{\"id\":\"CFG1\""), "devices 必须是 JSON 数组：${res.body()}")
            assertTrue(res.body().contains("\"source\":\"config\""), res.body())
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
    fun `agent cannot manage`(@TempDir dir: Path) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val agent = tokenOf(runtime.config.web.authFile, "agent")
            val add = call(port, "POST", DeviceAdminRoutes.PATH_DEVICES, agent, """{"id":"DYN1","host":"10.1.2.9"}""")
            assertEquals(403, add.statusCode(), add.body())
            assertTrue(add.body().contains("device.manage"), add.body())
            val cred = call(
                port, "POST", DeviceAdminRoutes.PATH_CREDENTIALS, agent,
                """{"id":"DYN1","username":"u","password":"pw"}""",
            )
            assertEquals(403, cred.statusCode(), cred.body())
            assertTrue(cred.body().contains("device.credential.write"), cred.body())
            // ★ 被拒的请求不得留下任何设备/凭据
            assertEquals(1, runtime.config.devices.size, "只有配置里那一台：${runtime.config.devices.map { it.id }}")
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ 人加设备 ⇒ 200 PENDING_TRUST（无锚）；同 id 再建 ⇒ 409 device_exists（带创建者）")
    fun `add device and duplicate`(@TempDir dir: Path) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val first = call(port, "POST", DeviceAdminRoutes.PATH_DEVICES, human, """{"id":"DYN1","host":"10.1.2.9","port":"830"}""")
            assertEquals(200, first.statusCode(), first.body())
            assertTrue(first.body().contains("\"state\":\"PENDING_TRUST\""), "没给锚 ⇒ 待确认：${first.body()}")

            val again = call(port, "POST", DeviceAdminRoutes.PATH_DEVICES, human, """{"id":"DYN1","host":"10.9.9.9"}""")
            assertEquals(409, again.statusCode(), again.body())
            assertTrue(again.body().contains("device_exists"), again.body())
            assertTrue(again.body().contains("createdBy"), "要回现有那条的信息（信息不丢）：${again.body()}")

            // 落盘：文件存在（持久性由 host 的 DeviceStoreTest 钉；这里只确认它真的写了）
            assertTrue(Files.exists(dir.resolve("oecm-devices").resolve("DYN1.properties")), "必须落盘")
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ 配置里的 id ⇒ 409 device_from_config（两侧同 id 会让启动失败，故这里先拒）")
    fun `cannot add config device`(@TempDir dir: Path) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val res = call(port, "POST", DeviceAdminRoutes.PATH_DEVICES, human, """{"id":"CFG1","host":"10.1.2.3"}""")
            assertEquals(409, res.statusCode(), res.body())
            assertTrue(res.body().contains("device_from_config"), res.body())
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★★ 口令不许走错门：`POST /api/devices` 里出现口令形状的字段 ⇒ 400（且留痕）")
    fun `password must not ride along`(@TempDir dir: Path) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val res = call(
                port, "POST", DeviceAdminRoutes.PATH_DEVICES, human,
                """{"id":"DYN2","host":"10.1.2.9","password":"SuperSecret123"}""",
            )
            assertEquals(400, res.statusCode(), res.body())
            assertTrue(res.body().contains("bad_request"), res.body())
            assertFalse(res.body().contains("SuperSecret123"), "★ 响应不得回显口令")
            assertFalse(Files.exists(dir.resolve("oecm-devices").resolve("DYN2.properties")), "被拒的写入不得落盘")
            assertTrue(
                audits(runtime, "device.add").any { it.result == "failed:bad_request" },
                "★ 失败也留痕（t53 的纪律）：${audits(runtime, "device.add").map { it.result }}",
            )
        } finally {
            runtime.close()
        }
    }

    // ========================================================================
    // 三、写凭据：不回显 + 只记长度 + 配置设备拒
    // ========================================================================

    @Test
    @DisplayName("★★★ 写凭据 ⇒ 200 且**响应里没有口令、也没有 username**；审计只有长度（字段集恰好已知）")
    fun `credential is never echoed and audit only has lengths`(@TempDir dir: Path) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        val password = "SuperSecret123"
        val username = "ops-ro"
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            call(port, "POST", DeviceAdminRoutes.PATH_DEVICES, human, """{"id":"DYN1","host":"10.1.2.9"}""")
            val res = call(
                port, "POST", DeviceAdminRoutes.PATH_CREDENTIALS, human,
                """{"id":"DYN1","username":"$username","password":"$password"}""",
            )
            assertEquals(200, res.statusCode(), res.body())
            // ★ 响应不回显：口令、username 都不许出现
            assertFalse(res.body().contains(password), "★ 口令绝不回显：${res.body()}")
            assertFalse(res.body().contains(username), "★ 连 username 也不回显（它也是自由文本）：${res.body()}")
            assertEquals(password.length.toString(), Regex("\"password_len\":\"(\\d+)\"").find(res.body())!!.groupValues[1])

            // 真写进去了：能取到（本进程内）
            assertEquals(password, CredentialStore.get("DYN1")!!.password.revealForSessionUse().concatToString())
            // 文件 0600
            assertEquals(
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"),
                Files.getPosixFilePermissions(dir.resolve("oecm-credentials.tsv")),
            )

            // ★★ 审计：只有长度，且**字段集恰好是已知那些**（否则新加一个 password_hash 会溜过去）
            val rec = audits(runtime, "device.credential.write").single()
            assertEquals("ok", rec.result)
            assertEquals("DYN1", rec.detail["device"])
            assertEquals("DYN1", rec.detail["key"])
            assertEquals(username.length.toString(), rec.detail["username_len"])
            assertEquals(password.length.toString(), rec.detail["password_len"])
            assertEquals("false", rec.detail["overwrite"], "第一次写 ⇒ overwrite=false")
            assertEquals(
                setOf("source", "subject", "via", "tool", "api", "device", "key", "username_len", "password_len", "overwrite"),
                rec.detail.keys,
                "★ 字段集必须**恰好**是这些：多一个 password_hash 之类的字段就等于把口令（或它的指纹）留档了",
            )
            assertTrue(rec.detail.values.none { it.contains(password) }, "审计里不得出现口令原文")
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ 覆盖已有凭据 ⇒ overwrite=true；配置设备的凭据 ⇒ 409（文件库对它不生效，写成功却没用最坏）")
    fun `overwrite and config device`(@TempDir dir: Path) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            call(port, "POST", DeviceAdminRoutes.PATH_DEVICES, human, """{"id":"DYN1","host":"10.1.2.9"}""")
            call(port, "POST", DeviceAdminRoutes.PATH_CREDENTIALS, human, """{"id":"DYN1","username":"u1","password":"pw1"}""")
            val second = call(port, "POST", DeviceAdminRoutes.PATH_CREDENTIALS, human, """{"id":"DYN1","username":"u2","password":"pw2"}""")
            assertEquals(200, second.statusCode(), second.body())
            assertEquals("true", audits(runtime, "device.credential.write").last().detail["overwrite"])
            assertEquals("pw2", CredentialStore.get("DYN1")!!.password.revealForSessionUse().concatToString())

            val cfg = call(port, "POST", DeviceAdminRoutes.PATH_CREDENTIALS, human, """{"id":"CFG1","username":"u","password":"pw"}""")
            assertEquals(409, cfg.statusCode(), cfg.body())
            assertTrue(cfg.body().contains("device_from_config"), cfg.body())
            assertTrue(
                audits(runtime, "device.credential.write").any { it.result == "failed:device_from_config" },
                "失败也留痕",
            )

            val unknown = call(port, "POST", DeviceAdminRoutes.PATH_CREDENTIALS, human, """{"id":"NOPE","username":"u","password":"pw"}""")
            assertEquals(404, unknown.statusCode(), unknown.body())
            assertTrue(unknown.body().contains("no_device"), unknown.body())
        } finally {
            runtime.close()
        }
    }

    // ========================================================================
    // 四、删设备：连带删凭据 + 审计历史仍在 + 配置设备拒
    // ========================================================================

    @Test
    @DisplayName("★★★ 删设备 ⇒ 凭据也删（内存+文件），但**审计历史仍在**；配置设备 ⇒ 409")
    fun `delete removes credential but not history`(@TempDir dir: Path) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            call(port, "POST", DeviceAdminRoutes.PATH_DEVICES, human, """{"id":"DYN1","host":"10.1.2.9"}""")
            call(port, "POST", DeviceAdminRoutes.PATH_CREDENTIALS, human, """{"id":"DYN1","username":"u","password":"pw"}""")
            assertTrue(CredentialStore.get("DYN1") != null)

            val del = call(port, "DELETE", DeviceAdminRoutes.PATH_DEVICES + "?id=DYN1", human)
            assertEquals(200, del.statusCode(), del.body())
            assertTrue(del.body().contains("\"credentialRemaining\":\"false\""), del.body())

            // ★ 凭据没了（内存 + 文件）
            assertTrue(CredentialStore.get("DYN1") == null, "★ 删设备必须把内存里的凭据也删掉")
            assertFalse(Files.readString(dir.resolve("oecm-credentials.tsv")).contains("pw"), "文件里也不得残留")
            assertFalse(Files.exists(dir.resolve("oecm-devices").resolve("DYN1.properties")), "设备表文件也没了")

            // ★★ 但**审计历史仍在**（append-only；`device` 是字符串不是外键）
            assertTrue(audits(runtime, "device.add").any { it.result == "ok" }, "加设备的审计必须还在")
            assertTrue(audits(runtime, "device.credential.write").any { it.result == "ok" }, "写凭据的审计必须还在")
            assertTrue(audits(runtime, "device.delete").any { it.result == "ok" })
            assertTrue(audits(runtime, "device.credential.delete").any { it.result == "ok" })

            // 反向对照：配置设备不可删（删了重启会回来 ⇒ 拒绝比静默更诚实）
            val cfg = call(port, "DELETE", DeviceAdminRoutes.PATH_DEVICES + "?id=CFG1", human)
            assertEquals(409, cfg.statusCode(), cfg.body())
            assertTrue(cfg.body().contains("device_from_config"), cfg.body())
            // 反向对照：不存在的设备 ⇒ 404（不泄露存在性）
            val nope = call(port, "DELETE", DeviceAdminRoutes.PATH_DEVICES + "?id=NOPE", human)
            assertEquals(404, nope.statusCode(), nope.body())
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ 400：只收扁平 JSON（嵌套拒）；加设备缺 id/host 也 400（不透露内部结构）")
    fun `bad bodies are 400`(@TempDir dir: Path) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val nested = call(port, "POST", DeviceAdminRoutes.PATH_DEVICES, human, """{"id":{"a":"b"}}""")
            assertEquals(400, nested.statusCode(), nested.body())
            val missing = call(port, "POST", DeviceAdminRoutes.PATH_DEVICES, human, """{"id":"X"}""")
            assertEquals(400, missing.statusCode(), missing.body())
            val badId = call(port, "POST", DeviceAdminRoutes.PATH_DEVICES, human, """{"id":"../escape","host":"10.0.0.1"}""")
            assertEquals(400, badId.statusCode(), badId.body())
        } finally {
            runtime.close()
        }
    }
}
