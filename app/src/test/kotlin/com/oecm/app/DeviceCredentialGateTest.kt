/*
 * OECM — app (test)
 * ★★ 凭据验证的**闸门**（路由层）：没验证通过 ⇒ **一个字节都不许落库**
 *
 * ============================================================================
 * 【这条闸门防的是什么】
 *   用户的原话是"测试成功可通才能继续"。它的反面不是"多一次检查"，而是**一句谎话**：
 *   界面回 200 说"凭据已写入"，而这份凭据是错的 —— 错误要等到下一次巡检才发作，
 *   那时现场的人会去查设备、查网络、查插件，唯独不会怀疑那次已经回 200 的写入。
 *
 * 【两条路径都要闸住（缺一条就漏）】
 *   ① **人手工录入**：`POST /api/devices/credentials`（向导第④步走它）；
 *   ② **Agent 申请 → 人批准 → 执行**：`device.credential.write` 的执行分支。
 *      批准人**看不到口令**（后端只回长度）⇒ 他批的时候判不了口令对不对，
 *      所以"这份凭据能不能用"只能由执行路径自己验。
 *
 * 【本文件用替身验证器，故意的】
 *   本文件测的是"**判定结果如何影响落库**"这条接线，不是"判定本身对不对"
 *   （后者由 `CredentialValidationTest` 对着真设备测）。
 *   用替身才能把四种失败类别**逐一**演出来，且不依赖网络。
 *
 * 【口令纪律（本文件同样钉住）】
 *   响应与审计里**只有长度**：没有口令、没有口令的散列、也没有 username ——
 *   并且断言**字段集恰好是已知那些**（只断言"没出现"不够：加一个 `password_hash` 也能溜过去）。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.audit.AuditRecord
import com.oecm.host.security.CredentialStore
import com.oecm.mockdevice.MockScenarios
import com.oecm.mockdevice.startMockDevice
import org.junit.jupiter.api.AfterEach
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
import java.time.Clock

@Timeout(300)
class DeviceCredentialGateTest {
    @AfterEach
    fun tearDown() {
        runCatching { CredentialStore.clear() }
    }

    /** 装一个 HTTP 面，验证器由用例指定。 */
    private fun assemble(
        dir: Path,
        validator: CredentialValidator,
    ): AppRuntime {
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

    private fun field(
        body: String,
        name: String,
    ): String = Regex("\"$name\":\"([^\"]*)\"").find(body)?.groupValues?.get(1) ?: ""

    private fun addDevice(
        port: Int,
        human: String,
        id: String,
        host: String = "127.0.0.1",
    ) {
        val res = call(port, "POST", DeviceAdminRoutes.PATH_DEVICES, human, """{"id":"$id","host":"$host"}""")
        assertEquals(200, res.statusCode(), res.body())
    }

    private fun audits(
        runtime: AppRuntime,
        action: String,
    ): List<AuditRecord> = runtime.audit.snapshot().filter { it.action == action }

    /**
     * 凭据库里到底有没有这台设备的条目（文件 + 内存两处都看）。
     *
     * 凭据是否已落库（库里只有密文，所以判"有没有这一行"，不判内容）。
     */
    private fun stored(
        dir: Path,
        id: String,
    ): Boolean =
        com.oecm.host.store.SqliteStore
            .open(dir.resolve("oecm.db"))
            .credentials
            .find(id) != null

    // ========================================================================
    // 一、写凭据：验证不过 ⇒ 422 + 不落库
    // ========================================================================

    @Test
    @DisplayName("★★★ 验证不过 ⇒ 422（带该类的 code）+ **凭据库没变** + 审计有 failed 留痕")
    fun `failed validation never stores`(
        @TempDir dir: Path,
    ) {
        val wrong = "pw-must-not-be-stored"
        val runtime = assemble(dir, DeviceFixtures.rejectingCredentials(ValidationResult.Kind.AUTHENTICATION))
        try {
            val port = runtime.webApi!!.port
            val human = tokenOf(runtime.config.web.authFile, "human")
            addDevice(port, human, "DYN1")

            val res =
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_CREDENTIALS,
                    human,
                    """{"id":"DYN1","username":"u1","password":"$wrong"}""",
                )

            assertEquals(422, res.statusCode(), res.body())
            assertEquals(
                ValidationResult.Kind.AUTHENTICATION.code,
                field(res.body(), "error"),
                "分类必须落在稳定 code 上，否则界面只能显示一句无差别的「失败」：${res.body()}",
            )
            assertFalse(stored(dir, "DYN1"), "验证没过却写进了凭据库 —— 这正是要堵的那句谎话")
            assertFalse(res.body().contains(wrong), "响应里出现了口令")
            assertFalse(res.body().contains("u1"), "响应里出现了 username（它是自由文本，同样不回显）")

            val audit = audits(runtime, "device.credential.write").last()
            assertTrue(
                audit.result.startsWith("failed:"),
                "验证失败必须留痕（否则事后查不出是谁在什么时候试过）：${audit.result}",
            )
            assertEquals(ValidationResult.Kind.AUTHENTICATION.name, audit.detail["kind"])
            // ★ 审计里**没有**口令，也没有它的散列：字段集必须**恰好**是这些
            //  （只断言"没出现口令"不够：新加一个 password_hash 之类的字段就能溜过去）
            assertEquals(
                setOf("source", "subject", "via", "tool", "api", "device", "kind"),
                audit.detail.keys,
                "审计字段集变了：${audit.detail.keys}",
            )
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★★ 四种失败类别各自回各自的 code（不是一句笼统的「验证失败」）")
    fun `each kind has its own code`(
        @TempDir dir: Path,
    ) {
        for (kind in ValidationResult.Kind.entries) {
            val caseDir = dir.resolve(kind.name)
            Files.createDirectories(caseDir)
            val runtime = assemble(caseDir, DeviceFixtures.rejectingCredentials(kind))
            try {
                val port = runtime.webApi!!.port
                val human = tokenOf(runtime.config.web.authFile, "human")
                addDevice(port, human, "DYN1")
                val res =
                    call(
                        port,
                        "POST",
                        DeviceAdminRoutes.PATH_CREDENTIALS,
                        human,
                        """{"id":"DYN1","username":"u","password":"p"}""",
                    )
                assertEquals(422, res.statusCode(), "${kind.name}: ${res.body()}")
                assertEquals(kind.code, field(res.body(), "error"), "${kind.name} 的 code 串了：${res.body()}")
                assertFalse(stored(caseDir, "DYN1"), "${kind.name}：验证没过却落库了")
            } finally {
                runtime.close()
            }
        }
    }

    // ========================================================================
    // 二、测试接口：只验不写
    // ========================================================================

    @Test
    @DisplayName("★★★ `POST /api/devices/credentials/test`：通过 ⇒ 200 且**明确说没存**；库里确实没有")
    fun `test route never stores`(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir, DeviceFixtures.alwaysValidCredentials())
        try {
            val port = runtime.webApi!!.port
            val human = tokenOf(runtime.config.web.authFile, "human")
            addDevice(port, human, "DYN1")

            val res =
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_CREDENTIAL_TEST,
                    human,
                    """{"id":"DYN1","username":"u1","password":"pw1"}""",
                )

            assertEquals(200, res.statusCode(), res.body())
            assertEquals("true", field(res.body(), "tested"))
            assertEquals("false", field(res.body(), "stored"), "测试接口不许落库，且要如实说：${res.body()}")
            assertEquals("2", field(res.body(), "username_len"), "只回长度：${res.body()}")
            assertEquals("3", field(res.body(), "password_len"), "只回长度：${res.body()}")
            assertFalse(res.body().contains("pw1"), "响应里出现了口令：${res.body()}")
            assertFalse(res.body().contains("u1"), "响应里出现了 username：${res.body()}")
            assertFalse(stored(dir, "DYN1"), "测试接口把凭据写进去了 —— 它必须只读")

            val audit = audits(runtime, "device.credential.test").last()
            assertEquals("ok", audit.result)
            assertEquals(
                setOf("source", "subject", "via", "tool", "api", "device", "username_len", "password_len"),
                audit.detail.keys,
                "审计字段集变了：${audit.detail.keys}",
            )
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★★ 测试接口：不通过 ⇒ 422 带 code；缺字段 ⇒ 400；设备不在 ⇒ 404；Agent ⇒ 403")
    fun `test route failures`(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir, DeviceFixtures.rejectingCredentials(ValidationResult.Kind.CONNECTIVITY))
        try {
            val port = runtime.webApi!!.port
            val human = tokenOf(runtime.config.web.authFile, "human")
            val agent = tokenOf(runtime.config.web.authFile, "agent")
            addDevice(port, human, "DYN1")

            val failed =
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_CREDENTIAL_TEST,
                    human,
                    """{"id":"DYN1","username":"u","password":"p"}""",
                )
            assertEquals(422, failed.statusCode(), failed.body())
            assertEquals(ValidationResult.Kind.CONNECTIVITY.code, field(failed.body(), "error"))

            val missing =
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_CREDENTIAL_TEST,
                    human,
                    """{"id":"DYN1","username":"u"}""",
                )
            assertEquals(400, missing.statusCode(), missing.body())

            val unknown =
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_CREDENTIAL_TEST,
                    human,
                    """{"id":"NOPE","username":"u","password":"p"}""",
                )
            assertEquals(404, unknown.statusCode(), unknown.body())

            // ★ Agent 连"试一次"都不许（device.credential.write 不在它的能力上限里）：
            //   否则它可以拿这个接口当**口令猜测器**（每次失败都回一个明确的类别）。
            val byAgent =
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_CREDENTIAL_TEST,
                    agent,
                    """{"id":"DYN1","username":"u","password":"p"}""",
                )
            assertEquals(403, byAgent.statusCode(), "Agent 不许调用凭据测试：${byAgent.body()}")
        } finally {
            runtime.close()
        }
    }

    // ========================================================================
    // 三、Agent 申请 → 人批准 → 执行：同一条闸门（批准人看不到口令，判不了对错）
    // ========================================================================

    @Test
    @DisplayName("★★★ 审批执行路径同样要验：验证不过 ⇒ 执行被挡，**旧凭据一点没动**")
    fun `approved change also validates`(
        @TempDir dir: Path,
    ) {
        // ★ 可切换的验证器：先让"写入旧凭据"通过，再翻成拒绝。
        //   这样"旧凭据"是真的**写进文件**的那一条（而不是内存里的夹具），
        //   于是"没被换掉"这个断言查的是同一份事实。
        val allow =
            java.util.concurrent.atomic
                .AtomicBoolean(true)
        val validator =
            CredentialValidator { _, _, _ ->
                if (allow.get()) {
                    ValidationResult.Success
                } else {
                    ValidationResult.Failed(
                        ValidationResult.Kind.AUTHENTICATION,
                    )
                }
            }
        val runtime = assemble(dir, validator)
        try {
            val port = runtime.webApi!!.port
            val human = tokenOf(runtime.config.web.authFile, "human")
            val agent = tokenOf(runtime.config.web.authFile, "agent")
            addDevice(port, human, "DYN1")

            // ① 先有一条**在用**的凭据（走同一路由写进去 ⇒ 文件里真的有它）
            val seeded =
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_CREDENTIALS,
                    human,
                    """{"id":"DYN1","username":"old-user","password":"old-pw"}""",
                )
            assertEquals(200, seeded.statusCode(), seeded.body())
            assertTrue(stored(dir, "DYN1"), "夹具前提：旧凭据应当已经在库里")

            // ② 之后设备上的口令变了/被拒（这里用切换表示"新凭据在设备上不成立"）
            allow.set(false)

            // ③ Agent 申请换凭据（口令不在申请里，只在执行时提交）
            val created =
                call(
                    port,
                    "POST",
                    DeviceChangeRequestRoutes.PATH_REQUESTS,
                    agent,
                    """{"kind":"device.credential.write","device":"DYN1","reason":"换操作账号"}""",
                )
            assertEquals(202, created.statusCode(), created.body())
            val requestId = field(created.body(), "id")
            val digest = field(created.body(), "paramsDigest")

            // ④ 人批准（覆盖凭据必须过挑战 confirm=<设备 id>）
            val approved =
                call(
                    port,
                    "POST",
                    DeviceChangeRequestRoutes.PATH_APPROVE,
                    human,
                    """{"id":"$requestId","digest":"$digest","confirm":"DYN1"}""",
                )
            assertEquals(200, approved.statusCode(), approved.body())

            // ⑤ 执行 ⇒ ★ 被闸门挡住。批准人看不到口令、判不了对错 ⇒ 只有执行路径能验。
            val executed =
                call(
                    port,
                    "POST",
                    DeviceChangeRequestRoutes.PATH_EXECUTE,
                    agent,
                    """{"id":"$requestId","confirm":"DYN1","username":"new-user","password":"new-pw"}""",
                )
            assertEquals(
                409,
                executed.statusCode(),
                "执行必须被验证挡住（否则 Agent 能借一次人的批准写入一份错的凭据）：${executed.body()}",
            )
            assertEquals(ValidationResult.Kind.AUTHENTICATION.code, field(executed.body(), "error"), executed.body())
            // ★ 文案必须与"手动录入"那条路**同源**（取自 ValidationResult.Kind），
            //   而不是掉进"该操作未被允许（…）"那个默认分支 —— 那句会把"口令不对"
            //   说成权限问题，把人指去看令牌。
            assertEquals(
                ValidationResult.Kind.AUTHENTICATION.message,
                field(executed.body(), "message"),
                executed.body(),
            )
            assertFalse(
                executed.body().contains("该操作未被允许"),
                "执行失败掉进了通用文案 —— 那等于把四类判定白做了：${executed.body()}",
            )

            // ⑥ ★★ "换凭据失败"绝不能变成"凭据没了" —— 旧的那条必须原封不动
            // 凭据现在在库里（密文）⇒ 断言"这一行还在"，以及内存里仍是旧账号
            assertTrue(stored(dir, "DYN1"), "旧凭据被抹掉了（库里没有这一行）")
            assertEquals(
                "old-user",
                com.oecm.host.security.CredentialStore
                    .get("DYN1")
                    ?.username,
                "旧凭据被换掉了",
            )
            assertEquals(
                "old-user",
                com.oecm.host.security.CredentialStore
                    .get("DYN1")
                    ?.username,
                "验证没过却把新凭据写进去了",
            )
        } finally {
            runtime.close()
        }
    }

    // ========================================================================
    // 四、★ 整条竖线（真设备）：错的进不去、对的进得去
    // ========================================================================

    @Test
    @DisplayName("★★★ 竖线（真设备）：口令错 ⇒ 422 且库里没有；口令对 ⇒ 200 且库里有了")
    fun `real device end to end`(
        @TempDir dir: Path,
    ) {
        val device =
            startMockDevice(
                MockScenarios.of("real-field").config(port = 0, hostKeyPath = dir.resolve("hk.ser")),
            )
        try {
            // ★ 用**真的**验证器：本用例是"这条竖线到底能不能用"的最终回答。
            val runtime = assemble(dir, RealCredentialValidator)
            try {
                val port = runtime.webApi!!.port
                val human = tokenOf(runtime.config.web.authFile, "human")
                val added =
                    call(
                        port,
                        "POST",
                        DeviceAdminRoutes.PATH_DEVICES,
                        human,
                        """{"id":"MOCK1","host":"${device.host}","port":"${device.port}",""" +
                            """"fingerprint":"${device.hostKeyFingerprint}"}""",
                    )
                assertEquals(200, added.statusCode(), added.body())

                // ① 口令错 ⇒ 422 credential_auth_failed，**且没落库**
                val wrong =
                    call(
                        port,
                        "POST",
                        DeviceAdminRoutes.PATH_CREDENTIALS,
                        human,
                        """{"id":"MOCK1","username":"${device.username}","password":"definitely-wrong"}""",
                    )
                assertEquals(422, wrong.statusCode(), wrong.body())
                assertEquals(ValidationResult.Kind.AUTHENTICATION.code, field(wrong.body(), "error"), wrong.body())
                assertFalse(stored(dir, "MOCK1"), "口令错的凭据被写进去了")

                // ② 口令对 ⇒ 200，**且确实落库了**
                val right =
                    call(
                        port,
                        "POST",
                        DeviceAdminRoutes.PATH_CREDENTIALS,
                        human,
                        """{"id":"MOCK1","username":"${device.username}","password":"${device.password}"}""",
                    )
                assertEquals(200, right.statusCode(), right.body())
                assertTrue(stored(dir, "MOCK1"), "口令对的凭据没落库 —— 那是反向的谎话（说存了却没存）")
                // ★ 落库那一次也仍然只走口令
                assertEquals(0, device.publickeyAuthAttempts, "认证过程里出现了公钥请求")
            } finally {
                runtime.close()
            }
        } finally {
            runCatching { device.close() }
        }
    }
}
