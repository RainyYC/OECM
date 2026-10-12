/*
 * OECM — app (test)
 * 巡检触发：能力 / 状态码 / 单飞 / 间隔 / 审计（t64，契约 §5 + §6）
 *
 * ============================================================================
 * 【为什么分两层测】
 *
 *  · **服务层**（`InspectionTrigger`）：单飞与间隔是**判定**，必须**确定性**地构造
 *    ——"第一次还在跑"与"第一次立刻结束"都不能靠 sleep 去碰运气。
 *    故这里注入 pipeline（生产路径走默认值 = `InspectionRunner.inspect`，闸口不可替换）。
 *  · **HTTP 层**（真起 `HttpApiServer` + 真令牌文件）：能力 403、body 400、
 *    设备 404、202、Retry-After 这些是**对外契约**，必须在真路由上验。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.audit.AuditRecord
import com.oecm.host.web.ApiTokenFile
import com.oecm.host.web.AuthenticatedCaller
import com.oecm.host.web.CallerSource
import com.oecm.host.web.HttpApiServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class InspectionTriggerTest {

    @org.junit.jupiter.api.AfterEach
    fun tearDown() {
        runCatching { com.oecm.host.security.CredentialStore.clear() }
    }

    // ========================================================================
    // 夹具
    // ========================================================================

    private fun pathValue(p: Path): String = p.toAbsolutePath().toString().replace("\\", "/")

    /**
     * 装配一个真 runtime（HTTP 面开启、端口 0）。
     *
     * ⚠️ 关键：**档案里的设备都不在纳管白名单里**，除非测试显式要一台"白名单内"的设备。
     *    这样"白名单外 ⇒ 404"与"白名单内 ⇒ 202"用的是同一条闸（`DeviceRegistry.decide`）。
     */
    private fun assemble(
        dir: Path,
        extra: List<String> = emptyList(),
        env: Map<String, String> = emptyMap(),
    ): AppRuntime {
        val plugins = dir.resolve("plugins").also { Files.createDirectories(it) }
        val cfg = dir.resolve("app.properties")
        Files.writeString(
            cfg,
            (listOf(
                "oecm.plugins.dir=${pathValue(plugins)}",
                "admission.segments=10.0.0.0/8",
                // ⚠️ 信任锚（§9.7 三关之一）：这里用 TOFU，因为夹具不生成 known_hosts。
                "oecm.device.hostKey.tofu=true",
                "admission.vendors.acme.models=OXC-1",
                "devices.managed.host=10.1.2.3",
                "devices.managed.port=830",
                "devices.managed.vendor=acme",
                "devices.managed.model=OXC-1",
                "devices.managed.credential.storeKey=managed",
                // 白名单外的设备：档案里有（否则"不在档案"与"不在白名单"就分不开了）
                "devices.outsider.host=192.168.1.9",
                "devices.outsider.port=830",
                "devices.outsider.vendor=acme",
                "devices.outsider.model=OXC-1",
                "devices.outsider.credential.storeKey=outsider",
                "oecm.web.enabled=true",
                "oecm.web.port=0",
                "oecm.web.authFile=${pathValue(dir.resolve("api-auth.tsv"))}",
            ) + extra).joinToString("\n") + "\n",
        )
        val config = AppConfigLoader.load(configPath = cfg, env = env)
        // ⚠️ 凭据**不落配置文件**（§9.2）：口令经凭据库注入，引用由配置里的 storeKey 指定。
        com.oecm.host.security.CredentialStore.store(
            com.oecm.host.security.DeviceCredential("managed", "u", com.oecm.host.security.Secret.of("p".toCharArray())),
        )
        com.oecm.host.security.CredentialStore.store(
            com.oecm.host.security.DeviceCredential("outsider", "u", com.oecm.host.security.Secret.of("p".toCharArray())),
        )
        return AppRuntime.assemble(
            config,
            AssemblyOverrides(
                startWatcher = false,
                discoverPlugins = false,
                env = env,
                // ⚠️ 计数替身：本笔的测试**不**碰真设备（除了失败路径），
                //    而"被拒 ⇒ 零会话"这条正是靠它断言。
                sessionFactory = { device -> error("本用例不应建会话：$device") },
            ),
        )
    }

    /** 一条人令牌 / 一条 agent 令牌（运维拿到的就是这种文件）。 */
    private fun tokenOf(authFile: Path, source: String): String =
        Files.readAllLines(authFile)
            .first { it.isNotBlank() && !it.startsWith("#") && it.trim().endsWith(source) }
            .trim().split(Regex("\\s+"))[0]

    private fun post(port: Int, path: String, token: String?, body: String): HttpResponse<String> {
        val b = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
        token?.let { b.header("Authorization", "Bearer $it") }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun auditResults(runtime: AppRuntime, device: String? = null): List<AuditRecord> =
        runtime.audit.snapshot().filter { it.action == "inspection.trigger" }
            .filter { device == null || it.detail["device"] == device }

    // ========================================================================
    // 一、HTTP 层：能力与状态码（契约 §5.4）
    // ========================================================================

    @Test
    @DisplayName("★ 无令牌 / 错令牌 ⇒ 401（fail-closed，先于路由）")
    fun missingOrWrongTokenIs401(@TempDir dir: Path) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val noToken = post(port, InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS, null, """{"device":"managed"}""")
            assertEquals(401, noToken.statusCode(), "无令牌必须 401：${noToken.body()}")
            val wrong = post(port, InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS, "definitely-not-a-token", """{"device":"managed"}""")
            assertEquals(401, wrong.statusCode(), "错令牌必须 401：${wrong.body()}")
            // 反向对照：带**对**的令牌就不会是 401（证明上面的 401 不是因为别的原因）
            val human = tokenOf(runtime.config.web.authFile, "human")
            val ok = post(port, InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS, human, """{"device":"managed"}""")
            assertTrue(ok.statusCode() != 401, "带合法令牌不得 401：${ok.statusCode()}")
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ agent 令牌打 /triggers ⇒ 403 missing_capability（它只能申请）")
    fun agentTokenIs403(@TempDir dir: Path) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val agent = tokenOf(runtime.config.web.authFile, "agent")
            val res = post(port, InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS, agent, """{"device":"managed"}""")
            assertEquals(403, res.statusCode(), "agent 令牌必须 403：${res.body()}")
            assertTrue(res.body().contains("missing_capability"), res.body())
            assertTrue(res.body().contains("inspection.trigger"), "要点明缺哪个能力：${res.body()}")
            assertTrue(res.body().contains("agent"), "要点明来源：${res.body()}")
            assertTrue(!res.body().contains(agent), "⚠️ 响应体不得回显令牌")
            // 反向对照：同一个 agent 令牌**读**报告仍然允许（能力是收窄，不是禁用）
            val read = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI("http://127.0.0.1:$port${WebApiRoutes.PATH_INSPECTION_REPORT}"))
                    .header("Authorization", "Bearer $agent").GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertTrue(read.statusCode() != 403, "agent 的 inspection.read 不得被误禁：${read.statusCode()}")
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ 400：只收扁平 {字符串:字符串} —— 嵌套/数组/数字一律拒，且不透露内部结构")
    fun badBodyIs400(@TempDir dir: Path) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        val human = tokenOf(runtime.config.web.authFile, "human")
        try {
            val nested = post(port, InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS, human, """{"device":{"id":"managed"}}""")
            assertEquals(400, nested.statusCode(), nested.body())
            assertTrue(nested.body().contains("bad_request"), nested.body())
            val number = post(port, InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS, human, """{"device":7}""")
            assertEquals(400, number.statusCode(), number.body())
            val missing = post(port, InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS, human, """{}""")
            assertEquals(400, missing.statusCode(), "缺 device 必须 400：${missing.body()}")
            val huge = post(port, InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS, human, "{\"device\":\"" + "x".repeat(5000) + "\"}")
            assertEquals(400, huge.statusCode(), "body 超长必须 400：${huge.body()}")
            // 反向对照：合法扁体不会被判 400
            val ok = post(port, InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS, human, """{"device":"managed","reason":"刚换了板卡"}""")
            assertTrue(ok.statusCode() != 400, "合法的扁平体不得 400：${ok.statusCode()} ${ok.body()}")
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★★ 404 unknown_device：档案里没有**与**白名单外都不区分（不泄露设备存在性），且拒绝进审计")
    fun unknownOrUnwhitelistedIs404(@TempDir dir: Path) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        val human = tokenOf(runtime.config.web.authFile, "human")
        try {
            val absent = post(port, InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS, human, """{"device":"never-registered"}""")
            assertEquals(404, absent.statusCode(), absent.body())
            val outsider = post(port, InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS, human, """{"device":"outsider"}""")
            assertEquals(404, outsider.statusCode(), outsider.body())
            // ★ 两者**对外不可区分**（同一 code、同一句话）：否则可枚举出"这台设备存在"
            assertEquals(absent.body(), outsider.body(), "未纳管与白名单外必须给出同一个响应体")
            // ★ 但真原因必须留在审计里（运维查得到，客户端看不到）
            val outsiderRefusals = auditResults(runtime, "outsider").filter { it.result == "refused" }
            assertEquals(1, outsiderRefusals.size, "白名单外的拒绝必须留痕：${auditResults(runtime)}")
            assertTrue(
                outsiderRefusals.single().detail["reason"]!!.startsWith("unknown_device:"),
                "拒绝原因取值必须是枚举形态：${outsiderRefusals.single().detail}",
            )
            assertNotNull(outsiderRefusals.single().detail["reasonLength"])
            // 反向对照：白名单内的设备不会是 404
            val managed = post(port, InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS, human, """{"device":"managed"}""")
            assertTrue(managed.statusCode() != 404, "白名单内的设备不得 404：${managed.statusCode()} ${managed.body()}")
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ 202：受理即返回（异步），并落 accepted 审计；间隔未到 ⇒ 429 + Retry-After")
    fun acceptedThenTooFrequent(@TempDir dir: Path) {
        // 间隔设得足够大：第二次必然落在间隔内（**不依赖任何一次巡检是否跑完**）
        val runtime = assemble(dir, extra = listOf("oecm.inspection.minIntervalMs=60000"))
        val port = runtime.webApi!!.port
        val human = tokenOf(runtime.config.web.authFile, "human")
        try {
            val first = post(port, InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS, human, """{"device":"managed"}""")
            assertEquals(202, first.statusCode(), "触发类必须 202：${first.statusCode()} ${first.body()}")
            assertTrue(first.body().contains("\"state\":\"RUNNING\""), first.body())
            assertTrue(first.body().contains("\"requestId\""), first.body())
            assertTrue(auditResults(runtime, "managed").any { it.result == "accepted" }, "受理必须留痕")

            val second = post(port, InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS, human, """{"device":"managed"}""")
            assertEquals(429, second.statusCode(), "间隔内必须 429：${second.statusCode()} ${second.body()}")
            assertTrue(second.body().contains("too_frequent"), second.body())
            val retryAfter = second.headers().firstValue("Retry-After").orElse(null)
            assertNotNull(retryAfter, "429 必须带 Retry-After")
            assertTrue(retryAfter.toInt() >= 1, "Retry-After 至少 1 秒：$retryAfter")
            assertTrue(auditResults(runtime, "managed").any { it.result == "too_soon" }, "429 也必须留痕")
        } finally {
            runtime.close()
        }
    }

    // ========================================================================
    // 二、服务层：单飞是**确定性**的（契约 §4.3⑤：必须是在飞表 CAS，不能靠调度器）
    // ========================================================================

    @Test
    @DisplayName("★★ 单飞：第一次仍在跑时，第二次必然是 409（在飞表 CAS，不靠 sleep）")
    @Timeout(60)
    fun singleFlightIsBusyDeterministically(@TempDir dir: Path) {
        val runtime = assemble(dir, extra = listOf("oecm.inspection.minIntervalMs=0"))
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        val trigger = InspectionTrigger(
            config = runtime.config,
            runtimeProvider = { runtime },
            env = emptyMap(),
            minIntervalOverride = 0,
            clock = Clock.systemUTC(),
        ) { _, _, _ ->
            started.countDown()
            gate.await(30, TimeUnit.SECONDS) // 第一次**故意卡住**（确定性构造"在跑"）
            InspectionOutcome.Unavailable(5)
        }
        try {
            val human = AuthenticatedCaller("alice", CallerSource.HUMAN)
            val first = trigger.trigger("managed", human)
            assertTrue(first is TriggerResult.Accepted, "第一次必须受理：$first")
            assertTrue(started.await(30, TimeUnit.SECONDS), "任务体必须已经开始跑")

            val second = trigger.trigger("managed", human)
            assertTrue(second is TriggerResult.Busy, "在跑时第二次必须 Busy（⇒ 409）：$second")
            val busy = second as TriggerResult.Busy
            assertEquals("managed", busy.deviceId, "409 必须能看出是哪台设备")
            assertEquals("user:alice(human)", busy.by, "409 必须能看出是谁在跑")

            // ★ 反向对照：**另一台设备**不受影响（单飞是每设备的，不是全局的）
            val other = trigger.trigger("outsider", human)
            assertTrue(other !is TriggerResult.Busy, "另一台设备不该被这台的在飞挡住：$other")
            assertTrue(trigger.status("managed") is TriggerStatus.Running)
        } finally {
            gate.countDown()
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ 间隔未到 ⇒ TooSoon（429），间隔为 0 ⇒ 不拦（反向对照）")
    fun intervalIsEnforced(@TempDir dir: Path) {
        val runtime = assemble(dir)
        try {
            val human = AuthenticatedCaller("alice", CallerSource.HUMAN)
            val fastOk: (String, (String) -> Unit, (String) -> Unit) -> InspectionOutcome =
                { _, _, _ -> InspectionOutcome.Unavailable(5) }

            val gated = InspectionTrigger(runtime.config, { runtime }, emptyMap(), 5000, Clock.systemUTC(), fastOk)
            assertTrue(gated.trigger("managed", human) is TriggerResult.Accepted)
            // ⚠️ 必须等第一次**到终态**再打第二次：契约里 409（在跑）**优先于** 429，
            //    若第一次还在飞，第二次会是 409 —— 那是正确的行为，但测不到间隔。
            waitUntilFinished(gated, "managed")
            val second = gated.trigger("managed", human)
            assertTrue(second is TriggerResult.TooSoon, "间隔内必须 TooSoon：$second")
            assertTrue((second as TriggerResult.TooSoon).retryAfterMillis > 0, "要给出还需等多久")

            // 反向对照：间隔 0 ⇒ 不拦（且此时第一次已结束，故不是 Busy）
            val zero = InspectionTrigger(runtime.config, { runtime }, emptyMap(), 0, Clock.systemUTC(), fastOk)
            assertTrue(zero.trigger("managed", human) is TriggerResult.Accepted)
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★★ 审计：拒绝/受理/成功/失败**都**留痕，且自由文本只记长度")
    fun auditCoversEveryOutcome(@TempDir dir: Path) {
        val runtime = assemble(dir)
        try {
            val human = AuthenticatedCaller("alice", CallerSource.HUMAN)

            // ① 失败也要留痕（执行异常）
            val boom = InspectionTrigger(runtime.config, { runtime }, emptyMap(), 0, Clock.systemUTC()) { _, _, _ ->
                throw IllegalStateException("设备连不上")
            }
            boom.trigger("managed", human, reasonLength = 11)
            val failed = waitForAudit(runtime, "managed", "failed")
            assertTrue(
                failed.detail["message"]!!.contains("设备连不上") || failed.detail["message"]!!.contains("IllegalStateException"),
                "失败原因要留在审计里：${failed.detail}",
            )
            assertEquals("11", failed.detail["reasonLength"], "自由文本只记长度，不记原文")
            assertTrue(failed.detail.values.none { it.contains("刚换了板卡") }, "审计不得出现 reason 原文")

            // ② 成功（产出了报告）也要留痕 —— 终态是**异步**的，故必须有界地等
            val ok = InspectionTrigger(runtime.config, { runtime }, emptyMap(), 0, Clock.systemUTC()) { _, out, _ ->
                out("done")
                InspectionOutcome.Reported(
                    report = com.oecm.engine.InspectionReport(
                        device = com.oecm.southbound.model.DeviceRef("outsider"),
                        startedAt = java.time.Instant.now(),
                        reports = emptyList(),
                        notRun = emptyList(),
                    ),
                    profile = runtime.config.devices.first { it.id == "outsider" },
                    checksPath = Path.of("/dev/null"),
                    runs = emptyList(),
                )
            }
            ok.trigger("outsider", human)
            assertNotNull(waitForAudit(runtime, "outsider", "success"), "成功必须留痕")
            assertTrue(
                auditResults(runtime, "outsider").any { it.result == "success" },
                "终态必须留痕：${auditResults(runtime, "outsider")}",
            )

            // ③ 每个结局都带 who（主体 + human|agent 来源）
            auditResults(runtime).forEach { rec ->
                assertEquals("user:alice", rec.subjectId)
                assertEquals("human", rec.detail["source"], "来源必须落审计：${rec.detail}")
            }
        } finally {
            runtime.close()
        }
    }

    /** 等到该设备没有在飞的触发（有界，不靠 sleep 猜时长）。 */
    private fun waitUntilFinished(trigger: InspectionTrigger, device: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (System.nanoTime() < deadline) {
            if (!trigger.isRunning(device)) return
            Thread.sleep(10)
        }
        error("等不到设备 $device 的触发到终态")
    }

    private fun waitForAudit(runtime: AppRuntime, device: String, result: String): AuditRecord {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (System.nanoTime() < deadline) {
            auditResults(runtime, device).firstOrNull { it.result == result }?.let { return it }
            Thread.sleep(10)
        }
        error("等不到审计 result=$result（device=$device）：${auditResults(runtime, device)}")
    }
}
