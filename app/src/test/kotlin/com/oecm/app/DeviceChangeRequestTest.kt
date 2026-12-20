/*
 * OECM — app (test)
 * 设备变更申请链（t74 切片④/⑤）：Agent 只能申请 → 人批准 → 票期内执行一次
 *
 * 【本文件的四条重点】
 *  · ★★ **覆盖凭据必须带挑战** `confirm=<deviceId>`（批准时与执行时各一次）—— 挑战错 ⇒ 拒；
 *  · ★★ **审批人看不到口令**：待批列表里只有 `approverNote` + 长度，**没有**口令/用户名；
 *  · ★ **Agent 只能申请**：它打不动直接写类路由；申请链是它唯一的表达；
 *  · ★ **票单次消费**：执行失败也不归还（契约 §3.4）。
 */
package com.oecm.app

import com.oecm.host.security.CredentialStore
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

class DeviceChangeRequestTest {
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
                // ★ t80：设备只有一个来源（设备表）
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
                sessionFactory = { device -> error("本用例不应建会话：$device") },
                // 本用例的对象不是"验证" ⇒ 别让它去连 10.1.2.3 等 10s（见 DeviceFixtures 的说明）。
                credentialValidator = DeviceFixtures.alwaysValidCredentials(),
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

    /** 人直接加一台动态设备（管理路由）——用于给申请链准备目标。 */
    private fun addDevice(
        port: Int,
        human: String,
        id: String,
    ) {
        val res = call(port, "POST", DeviceAdminRoutes.PATH_DEVICES, human, """{"id":"$id","host":"10.9.9.9"}""")
        assertEquals(200, res.statusCode(), res.body())
    }

    // ========================================================================
    // 一、★★ 覆盖凭据：挑战（P8）
    // ========================================================================

    @Test
    @DisplayName("★★★ 覆盖凭据全链：agent 申请（202）⇒ 人批准（要 confirm）⇒ 执行（要 confirm）⇒ 凭据换了")
    fun `credential overwrite requires challenge`(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        val human = tokenOf(runtime.config.web.authFile, "human")
        val agent = tokenOf(runtime.config.web.authFile, "agent")
        val password = "SuperSecret123"
        try {
            addDevice(port, human, "DYN1")

            // ① agent 申请（口令**不在申请里**：它只在执行时提交）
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
            assertTrue(requestId.startsWith("req-"), created.body())

            // ② 人看待批列表：★★ 只有 approverNote + 长度，**没有口令、也没有用户名**
            val pending = call(port, "GET", DeviceChangeRequestRoutes.PATH_REQUESTS, human)
            assertEquals(200, pending.statusCode(), pending.body())
            assertTrue(pending.body().contains("approverNote"), pending.body())
            assertTrue(
                pending.body().contains("审批人看不到口令"),
                "★ 这句必须交到批准人手上，否则他会以为自己对口令把过关：${pending.body()}",
            )
            assertFalse(pending.body().contains(password), "待批列表不得含口令")
            assertFalse(pending.body().contains("\"username\""), "待批列表不得含用户名")

            // ③ 批准：★ 覆盖凭据必须先过挑战 ⇒ 缺 confirm / confirm 写错都 409
            val noChallenge =
                call(
                    port,
                    "POST",
                    DeviceChangeRequestRoutes.PATH_APPROVE,
                    human,
                    """{"id":"$requestId","digest":"$digest"}""",
                )
            assertEquals(409, noChallenge.statusCode(), noChallenge.body())
            assertTrue(noChallenge.body().contains("challenge_mismatch"), noChallenge.body())
            val wrongChallenge =
                call(
                    port,
                    "POST",
                    DeviceChangeRequestRoutes.PATH_APPROVE,
                    human,
                    """{"id":"$requestId","digest":"$digest","confirm":"OTHER"}""",
                )
            assertEquals(409, wrongChallenge.statusCode(), wrongChallenge.body())
            val approved =
                call(
                    port,
                    "POST",
                    DeviceChangeRequestRoutes.PATH_APPROVE,
                    human,
                    """{"id":"$requestId","digest":"$digest","confirm":"DYN1"}""",
                )
            assertEquals(200, approved.statusCode(), approved.body())
            assertEquals("APPROVED", field(approved.body(), "state"), approved.body())

            // ④ 执行：★ 也必须回传 confirm=<设备 id>
            val executeNoChallenge =
                call(
                    port,
                    "POST",
                    DeviceChangeRequestRoutes.PATH_EXECUTE,
                    agent,
                    """{"id":"$requestId","username":"ops-ro","password":"$password"}""",
                )
            assertEquals(409, executeNoChallenge.statusCode(), executeNoChallenge.body())
            assertTrue(executeNoChallenge.body().contains("challenge_mismatch"), executeNoChallenge.body())
            assertFalse(
                Files.readString(dir.resolve("oecm-credentials.tsv")).contains(password),
                "★ 挑战没过 ⇒ 口令不得落盘",
            )
            assertEquals(null, CredentialStore.get("DYN1"), "★ 挑战没过 ⇒ 内存里也不许有")

            val executed =
                call(
                    port,
                    "POST",
                    DeviceChangeRequestRoutes.PATH_EXECUTE,
                    agent,
                    """{"id":"$requestId","confirm":"DYN1","username":"ops-ro","password":"$password"}""",
                )
            assertEquals(202, executed.statusCode(), executed.body())
            // ★ 回执不含口令、也不含 username（连 length 之外的任何东西都不给）
            assertFalse(executed.body().contains(password), "★ 口令绝不回显：${executed.body()}")
            assertFalse(executed.body().contains("ops-ro"), "★ username 也不回显：${executed.body()}")
            assertEquals(password.length.toString(), field(executed.body(), "password_len"))
            assertEquals(
                password,
                CredentialStore
                    .get("DYN1")!!
                    .password
                    .revealForSessionUse()
                    .concatToString(),
            )

            // ⑤ ★★ 票单次消费：同一条再执行 ⇒ 409 already_consumed
            val again =
                call(
                    port,
                    "POST",
                    DeviceChangeRequestRoutes.PATH_EXECUTE,
                    agent,
                    """{"id":"$requestId","confirm":"DYN1","username":"x","password":"y"}""",
                )
            assertEquals(409, again.statusCode(), again.body())
            assertTrue(again.body().contains("already_consumed"), again.body())

            // ⑥ 审计：写凭据只记长度，且**含那句审批人说明**
            val rec = runtime.audit.snapshot().last { it.action == "device.credential.write" && it.result == "ok" }
            assertEquals(password.length.toString(), rec.detail["password_len"])
            assertEquals("agent", rec.detail["source"], "agent 的申请链：执行者仍是 agent（它没有写能力，但有票）")
            assertEquals("device-request", rec.detail["via"])
            assertTrue(
                rec.detail.values.any { it.contains("审批人看不到口令") },
                "★ 审计里也要写清批的是动作不是口令：${rec.detail}",
            )
            assertTrue(rec.detail.values.none { it.contains(password) }, "审计里不得出现口令原文")
        } finally {
            runtime.close()
        }
    }

    // ========================================================================
    // 二、★ Agent 的申请是它唯一的表达；批准必须是人
    // ========================================================================

    @Test
    @DisplayName("★ Agent 打不动写类路由、也批准不了（403/403）；申请链是它唯一的表达")
    fun `agent can only request`(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        val human = tokenOf(runtime.config.web.authFile, "human")
        val agent = tokenOf(runtime.config.web.authFile, "agent")
        try {
            // 直接写类：403（能力上不可达）
            assertEquals(
                403,
                call(
                    port,
                    "POST",
                    DeviceAdminRoutes.PATH_DEVICES,
                    agent,
                    """{"id":"DYN9","host":"10.0.0.9"}""",
                ).statusCode(),
            )
            // 申请：allowed（device.request 在它的上限里）
            val created =
                call(
                    port,
                    "POST",
                    DeviceChangeRequestRoutes.PATH_REQUESTS,
                    agent,
                    """{"kind":"device.add","device":"DYN9","host":"10.0.0.9","port":"830"}""",
                )
            assertEquals(202, created.statusCode(), created.body())
            val id = field(created.body(), "id")
            val digest = field(created.body(), "paramsDigest")

            // ① Agent 自己是申请人 ⇒ 看得到自己的那条；但**批准不了**
            assertEquals(
                200,
                call(port, "GET", DeviceChangeRequestRoutes.PATH_REQUESTS + "?id=$id", agent).statusCode(),
            )
            val agentApprove =
                call(
                    port,
                    "POST",
                    DeviceChangeRequestRoutes.PATH_APPROVE,
                    agent,
                    """{"id":"$id","digest":"$digest"}""",
                )
            assertEquals(403, agentApprove.statusCode(), agentApprove.body())
            // ② 列待批也要 approval.decide ⇒ agent 403
            assertEquals(403, call(port, "GET", DeviceChangeRequestRoutes.PATH_REQUESTS, agent).statusCode())
            // ③ 执行：还没批 ⇒ 409 not_approved
            val early = call(port, "POST", DeviceChangeRequestRoutes.PATH_EXECUTE, agent, """{"id":"$id"}""")
            assertEquals(409, early.statusCode(), early.body())
            assertTrue(early.body().contains("not_approved"), early.body())

            // ④ 人批准（摘要防盲签：错摘要 ⇒ 409）
            val badDigest =
                call(
                    port,
                    "POST",
                    DeviceChangeRequestRoutes.PATH_APPROVE,
                    human,
                    """{"id":"$id","digest":"sha256:0000000000000000"}""",
                )
            assertEquals(409, badDigest.statusCode(), badDigest.body())
            assertTrue(badDigest.body().contains("digest_mismatch"), badDigest.body())
            assertEquals(
                200,
                call(
                    port,
                    "POST",
                    DeviceChangeRequestRoutes.PATH_APPROVE,
                    human,
                    """{"id":"$id","digest":"$digest"}""",
                ).statusCode(),
            )
            // ⑤ 执行 ⇒ 设备真的加进来了（PENDING_TRUST：申请里没给锚）
            val executed = call(port, "POST", DeviceChangeRequestRoutes.PATH_EXECUTE, agent, """{"id":"$id"}""")
            assertEquals(202, executed.statusCode(), executed.body())
            assertTrue(executed.body().contains("PENDING_TRUST"), executed.body())
            assertTrue(runtime.deviceCatalog.find("DYN9") != null, "执行后设备必须在目录里")
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ 别人不能执行我的申请（404 不承认存在）；申请里出现口令形状的字段 ⇒ 400")
    fun `ownership and no password in request`(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        val human = tokenOf(runtime.config.web.authFile, "human")
        val agent = tokenOf(runtime.config.web.authFile, "agent")
        try {
            addDevice(port, human, "DYN1")
            // 申请里塞口令 ⇒ 400（口令只在执行时提交）
            val sneaky =
                call(
                    port,
                    "POST",
                    DeviceChangeRequestRoutes.PATH_REQUESTS,
                    agent,
                    """{"kind":"device.credential.write","device":"DYN1","password":"SuperSecret123"}""",
                )
            assertEquals(400, sneaky.statusCode(), sneaky.body())
            assertFalse(sneaky.body().contains("SuperSecret123"), "★ 响应不得回显口令")

            // Agent 申请（真实流程：Agent 只能申请）、人批准、人越权执行 ⇒ 404（不承认存在）
            // ⚠️ 2026-11 起**不能自批**（`self_approval`）：所以申请必须由 agent 发起，
            //    批准由人做 —— 这条用例同时验证了"自批被禁"之后的正常链路仍然通。
            val mine =
                call(
                    port,
                    "POST",
                    DeviceChangeRequestRoutes.PATH_REQUESTS,
                    agent,
                    """{"kind":"device.delete","device":"DYN1"}""",
                )
            assertEquals(202, mine.statusCode(), mine.body())
            val id = field(mine.body(), "id")
            val digest = field(mine.body(), "paramsDigest")
            call(port, "POST", DeviceChangeRequestRoutes.PATH_APPROVE, human, """{"id":"$id","digest":"$digest"}""")
            val stolen = call(port, "POST", DeviceChangeRequestRoutes.PATH_EXECUTE, human, """{"id":"$id"}""")
            assertEquals(404, stolen.statusCode(), stolen.body())
            assertTrue(stolen.body().contains("no_request"), stolen.body())
            assertTrue(runtime.deviceCatalog.find("DYN1") != null, "★ 越权执行不得真的删掉设备")

            // 反向对照：申请人自己执行 ⇒ 成功
            val ok = call(port, "POST", DeviceChangeRequestRoutes.PATH_EXECUTE, agent, """{"id":"$id"}""")
            assertEquals(202, ok.statusCode(), ok.body())
            assertTrue(runtime.deviceCatalog.find("DYN1") == null, "执行后设备应已删除")
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ 已在册的 id 再申请加设备 ⇒ 409 device_exists；目标不在册 ⇒ 404；kind 不认识 ⇒ 400")
    fun `refusals`(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        val human = tokenOf(runtime.config.web.authFile, "human")
        try {
            // ★ 行为变了（t80）：原来这里是"配置设备的申请 ⇒ 409 device_from_config"，
            //   配置设备那条路径删除后 ⇒ 换成同一条**在册判定**的另一种拒法：
            //   对一台**已经存在**的设备申请"加设备"（重复创建）必须被拒。
            val dup =
                call(
                    port,
                    "POST",
                    DeviceChangeRequestRoutes.PATH_REQUESTS,
                    human,
                    """{"kind":"device.add","device":"CFG1","host":"10.1.2.3"}""",
                )
            assertEquals(409, dup.statusCode(), dup.body())
            assertTrue(dup.body().contains("device_exists"), dup.body())
            val nope =
                call(
                    port,
                    "POST",
                    DeviceChangeRequestRoutes.PATH_REQUESTS,
                    human,
                    """{"kind":"device.delete","device":"NOPE"}""",
                )
            assertEquals(404, nope.statusCode(), nope.body())
            assertTrue(nope.body().contains("no_device"), nope.body())
            val badKind =
                call(
                    port,
                    "POST",
                    DeviceChangeRequestRoutes.PATH_REQUESTS,
                    human,
                    """{"kind":"device.promote","device":"CFG1"}""",
                )
            assertEquals(400, badKind.statusCode(), badKind.body())
            // 待批列表里**不该**留下被拒的申请
            assertTrue(
                // ⚠️ 数字在 `jsonRaw` 里是**原样**嵌入的 ⇒ `"count":0`（不是 `"0"`）
                call(port, "GET", DeviceChangeRequestRoutes.PATH_REQUESTS, human).body().contains("\"count\":0"),
                "被拒的申请不该排队",
            )
            // ★ 失败也留痕
            assertTrue(
                runtime.audit.snapshot().any {
                    it.action == "device.request" &&
                        it.result == "refused:device_exists"
                },
            )
        } finally {
            runtime.close()
        }
    }
}
