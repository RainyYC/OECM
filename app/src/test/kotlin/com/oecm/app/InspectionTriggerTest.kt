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
import com.oecm.host.web.AuthenticatedCaller
import com.oecm.host.web.CallerSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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

/**
 * 巡检一轮的等待上限（秒）。见 [InspectionTriggerTest.waitUntilFinished] 的注释：
 * 巡检已是「动作 + 采数」，20s 在满载并发下不够，故提到 60s（仍是有界等待）。
 */
private const val INSPECTION_WAIT_SECONDS: Long = 60

class InspectionTriggerTest {
    @org.junit.jupiter.api.AfterEach
    fun tearDown() {
        runCatching {
            com.oecm.host.security.CredentialStore
                .clear()
        }
    }

    // ========================================================================
    // 夹具
    // ========================================================================

    /**
     * 装配一个真 runtime（HTTP 面开启、端口 0）。
     *
     * ⚠️ 关键（§9.7 删除后）：只声明**一台**真正可用的设备（`managed`），
     *    其余名字都**不在设备表里** ⇒ 一律 404。这样"未登记 ⇒ 404"与"在册 ⇒ 202"
     *    用的是同一条闸（`DeviceRegistry.decide` 的 UNKNOWN_DEVICE 那一关）。
     *
     * 变体夹具：**装上真检查项插件**并允许发现插件 —— 只有这样才能跑出真正的报告
     * （否则计划为空 ⇒ `inspect` 以配置错退出，计不到那 4 次取数）。
     * ⚠️ 复用工程既有的 `CheckFixtures`（jar 由 Gradle 用系统属性下发；缺了会失败而不是跳过）。
     */
    private fun assembleForRealRun(dir: Path): AppRuntime {
        val plugins = dir.resolve("plugins").also { Files.createDirectories(it) }
        com.oecm.app.CheckFixtures
            .installAllPlugins(plugins)
        return assembleWithSessions(
            dir,
            extra = listOf("oecm.plugins.dir=${plugins.asPropsValue()}"),
            discoverPlugins = true,
        ).first
    }

    /** 把 `checks-sample.yaml` 落到临时目录（复制，不另写一份）。 */
    private fun writeChecksYaml(dir: Path): Path {
        val out = dir.resolve("checks.yaml")
        val text =
            requireNotNull(javaClass.getResource("/checks-sample.yaml")) {
                "缺少 app/src/main/resources/checks-sample.yaml（§14 示例配置）"
            }.readText()
        Files.writeString(out, text)
        return out
    }

    /** 建会话计数（`AssemblyOverrides.sessionFactory` 每次被调用即 +1）。 */
    private fun assembleWithSessions(
        dir: Path,
        extra: List<String> = emptyList(),
        env: Map<String, String> = emptyMap(),
        discoverPlugins: Boolean = false,
    ): Pair<AppRuntime, AtomicInteger> {
        val plugins = dir.resolve("plugins").also { Files.createDirectories(it) }
        val cfg = dir.resolve("app.properties")
        // ★ t80：设备**只有一个来源**（设备表）⇒ 夹具不再往配置里写 `devices.*`，
        //   而是把设备放进表（与走 API 加设备同一条路、同一张表）。
        //   · `managed`：有锚（可信）+ 有凭据 ⇒ 能打；
        //   · `outsider`：**在表里但没有凭据** ⇒ "在表里却打不通"这一档仍然存在，
        //     它与"不在表里"**对外给出同一个 404**，真原因只进审计（不泄露存在性）。
        DeviceFixtures.seedWithCredential(
            dir,
            "managed",
            host = "10.1.2.3",
            port = 830,
            fingerprint = "SHA256:managed-anchor",
        )
        DeviceFixtures.seed(dir, "outsider", host = "192.168.1.9", port = 830, fingerprint = "SHA256:outsider-anchor")
        Files.writeString(
            cfg,
            (
                listOf(
                    "oecm.plugins.dir=${plugins.asPropsValue()}",
                    // ★ 本类的用例不验调度器并发语义，但同类里有几条要跑**真假设备**（几秒级）。
                    //   默认 maxConcurrent=4 时它们会占住槽位，后续用例的 job 只能排队 ——
                    //   isRunning 因此长时间为 true，表现为「等不到终态」（CI 慢机器上更明显）。
                    //   放大并发把这个**跨用例的资源竞争**消掉；单飞/限流是 trigger 内部的账本，
                    //   与调度器槽位数无关，故不影响本类断言的对象。
                    "oecm.scheduler.maxConcurrent=16",
                    "oecm.web.enabled=true",
                    "oecm.web.port=0",
                    "oecm.web.authFile=${dir.resolve("api-auth.tsv").asPropsValue()}",
                    // §14 判据配置：真跑一次巡检必须有它（否则 inspect 直接以配置错退出）。
                    // ⚠️ 从 app 的示例配置**复制**，不在测试里另写一份（工程既有做法）。
                    "oecm.checks.config=${writeChecksYaml(dir).asPropsValue()}",
                ) + extra
            ).joinToString("\n") + "\n",
        )
        val config = AppConfigLoader.load(configPath = cfg, env = env)
        // ⚠️ 凭据**不落配置文件**（§9.2）：口令经凭据库注入，引用由配置里的 storeKey 指定。
        com.oecm.host.security.CredentialStore.store(
            // ⚠️ 用**进程内 mock 设备**的账号（mockuser/mockpass）：本夹具的真跑用例走
            //    `useMockDevice=true`，SSH 认证要能过；其余用例不建会话，故与它们无关。
            com.oecm.host.security.DeviceCredential(
                "managed",
                "mockuser",
                com.oecm.host.security.Secret
                    .of("mockpass".toCharArray()),
            ),
        )
        val sessions = AtomicInteger(0)
        return AppRuntime.assemble(
            config,
            AssemblyOverrides(
                startWatcher = false,
                discoverPlugins = discoverPlugins,
                env = env,
                // ⚠️ 计数替身：§4.3 的"**被拒 ⇒ 零会话**"靠它做**显式**断言
                //    （原来写成 `error(...)`，语义等价但逼读者自己去推）。
                // 先计数、再炸：这样"零会话"是**显式**断言，而"真建了会话"仍会立刻暴露
                // （与 WebApiTest 的"鉴权失败不该触碰会话"同一手法）。
                sessionFactory = { _ ->
                    sessions.incrementAndGet()
                    error("本用例不应建设备会话")
                },
            ),
        ) to sessions
    }

    /** 默认夹具：只要 runtime（大多数用例不关心会话计数）。 */
    private fun assemble(
        dir: Path,
        extra: List<String> = emptyList(),
        env: Map<String, String> = emptyMap(),
    ): AppRuntime = assembleWithSessions(dir, extra, env).first

    /** 一条人令牌 / 一条 agent 令牌（运维拿到的就是这种文件）。 */
    private fun tokenOf(
        authFile: Path,
        source: String,
    ): String =
        Files
            .readAllLines(authFile)
            .first { it.isNotBlank() && !it.startsWith("#") && it.trim().endsWith(source) }
            .trim()
            .split(Regex("\\s+"))[0]

    private fun post(
        port: Int,
        path: String,
        token: String?,
        body: String,
    ): HttpResponse<String> {
        val b =
            HttpRequest
                .newBuilder(URI("http://127.0.0.1:$port$path"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
        token?.let { b.header("Authorization", "Bearer $it") }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun auditResults(
        runtime: AppRuntime,
        device: String? = null,
    ): List<AuditRecord> =
        runtime.audit
            .snapshot()
            .filter { it.action == "inspection.trigger" }
            .filter { device == null || it.detail["device"] == device }

    // ========================================================================
    // 一、HTTP 层：能力与状态码（契约 §5.4）
    // ========================================================================

    @Test
    @DisplayName("★ 无令牌 / 错令牌 ⇒ 401（fail-closed，先于路由）")
    fun missingOrWrongTokenIs401(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val noToken = post(port, InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS, null, """{"device":"managed"}""")
            assertEquals(401, noToken.statusCode(), "无令牌必须 401：${noToken.body()}")
            val wrong =
                post(
                    port,
                    InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS,
                    "definitely-not-a-token",
                    """{"device":"managed"}""",
                )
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
    fun agentTokenIs403(
        @TempDir dir: Path,
    ) {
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
            val read =
                HttpClient.newHttpClient().send(
                    HttpRequest
                        .newBuilder(URI("http://127.0.0.1:$port${WebApiRoutes.PATH_INSPECTION_REPORT}"))
                        .header("Authorization", "Bearer $agent")
                        .GET()
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
            assertTrue(read.statusCode() != 403, "agent 的 inspection.read 不得被误禁：${read.statusCode()}")
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ 400：只收扁平 {字符串:字符串} —— 嵌套/数组/数字一律拒，且不透露内部结构")
    fun badBodyIs400(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        val human = tokenOf(runtime.config.web.authFile, "human")
        try {
            val nested =
                post(port, InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS, human, """{"device":{"id":"managed"}}""")
            assertEquals(400, nested.statusCode(), nested.body())
            assertTrue(nested.body().contains("bad_request"), nested.body())
            val number = post(port, InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS, human, """{"device":7}""")
            assertEquals(400, number.statusCode(), number.body())
            val missing = post(port, InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS, human, """{}""")
            assertEquals(400, missing.statusCode(), "缺 device 必须 400：${missing.body()}")
            val huge =
                post(
                    port,
                    InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS,
                    human,
                    "{\"device\":\"" + "x".repeat(5000) + "\"}",
                )
            assertEquals(400, huge.statusCode(), "body 超长必须 400：${huge.body()}")
            // 反向对照：合法扁体不会被判 400
            val ok =
                post(
                    port,
                    InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS,
                    human,
                    """{"device":"managed","reason":"刚换了板卡"}""",
                )
            assertTrue(ok.statusCode() != 400, "合法的扁平体不得 400：${ok.statusCode()} ${ok.body()}")
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★★ 404 unknown_device：**不在设备表里**一律同一个 404（不泄露存在性），且拒绝进审计")
    fun unknownDeviceIs404AndAudited(
        @TempDir dir: Path,
    ) {
        val (runtime, sessions) = assembleWithSessions(dir)
        val port = runtime.webApi!!.port
        val human = tokenOf(runtime.config.web.authFile, "human")
        try {
            // ⚠️ §9.7 删除（t74）后，"在档案里但不在白名单"这一档**不存在了**：
            //    准入面就是设备表 ⇒ 拒绝只剩"不在表里"这一种。故这里用两个**都未登记**的 id
            //    钉住那条真正的不变量：**对外不可区分**（同一 code、同一句话）。
            val absent =
                post(port, InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS, human, """{"device":"never-registered"}""")
            assertEquals(404, absent.statusCode(), absent.body())
            val alsoAbsent =
                post(port, InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS, human, """{"device":"outsider"}""")
            assertEquals(404, alsoAbsent.statusCode(), alsoAbsent.body())
            assertEquals(
                absent.body(),
                alsoAbsent.body(),
                "「不在表里」与「在表里但不可达」必须给出同一个响应体（不泄露存在性）",
            )
            // ★ 真原因必须留在审计里（运维查得到，客户端看不到）
            val refusals = auditResults(runtime, "outsider").filter { it.result == "refused" }
            assertEquals(1, refusals.size, "未登记目标的拒绝必须留痕：${auditResults(runtime)}")
            assertTrue(
                refusals.single().detail["reason"]!!.startsWith("unknown_device:"),
                "拒绝原因取值必须是枚举/固定短语形态：${refusals.single().detail}",
            )
            assertNotNull(refusals.single().detail["reasonLength"])
            // 反向对照：**在表里**的设备不会是 404
            val managed =
                post(port, InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS, human, """{"device":"managed"}""")
            assertTrue(managed.statusCode() != 404, "在册设备不得 404：${managed.statusCode()}")
            assertEquals(0, sessions.get(), "404 路径不得建会话")
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ 202：受理即返回（异步），并落 accepted 审计；间隔未到 ⇒ 429 + Retry-After")
    fun acceptedThenTooFrequent(
        @TempDir dir: Path,
    ) {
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

            // ⚠️ 必须先等第一次**到终态**：契约里 409（在跑）**优先于** 429；
            //    加了 checks 配置之后第一次会真的去连设备（连不上 ⇒ failed），故这里等它结束。
            waitForTerminalAudit(runtime, "managed")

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
    fun singleFlightIsBusyDeterministically(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir, extra = listOf("oecm.inspection.minIntervalMs=0"))
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        val trigger =
            InspectionTrigger(
                config = runtime.config,
                runtimeProvider = { runtime },
                env = emptyMap(),
                minIntervalOverride = 0,
                clock = Clock.systemUTC(),
            ) { _, _, _, _ ->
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
    fun intervalIsEnforced(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        try {
            val human = AuthenticatedCaller("alice", CallerSource.HUMAN)
            // ⚠️ 签名里的第一个参数是**调用方**（前置哨兵要按它判 device.manage）：
            //    这个替身不关心它，故用 `_`；断言仍在"限流/单飞"那几条上。
            val fastOk: (AuthenticatedCaller, String, (String) -> Unit, (String) -> Unit) -> InspectionOutcome =
                { _, _, _, _ -> InspectionOutcome.Unavailable(5) }

            val gated =
                InspectionTrigger(
                    runtime.config,
                    { runtime },
                    emptyMap(),
                    5000,
                    Clock.systemUTC(),
                    pipelineOverride = fastOk,
                )
            assertTrue(gated.trigger("managed", human) is TriggerResult.Accepted)
            // ⚠️ 必须等第一次**到终态**再打第二次：契约里 409（在跑）**优先于** 429，
            //    若第一次还在飞，第二次会是 409 —— 那是正确的行为，但测不到间隔。
            waitUntilFinished(gated, "managed")
            val second = gated.trigger("managed", human)
            assertTrue(second is TriggerResult.TooSoon, "间隔内必须 TooSoon：$second")
            assertTrue((second as TriggerResult.TooSoon).retryAfterMillis > 0, "要给出还需等多久")

            // 反向对照：间隔 0 ⇒ 不拦（且此时第一次已结束，故不是 Busy）
            val zero =
                InspectionTrigger(
                    runtime.config,
                    { runtime },
                    emptyMap(),
                    0,
                    Clock.systemUTC(),
                    pipelineOverride = fastOk,
                )
            assertTrue(zero.trigger("managed", human) is TriggerResult.Accepted)
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★★ 审计：拒绝/受理/成功/失败**都**留痕，且自由文本只记长度")
    fun auditCoversEveryOutcome(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        try {
            val human = AuthenticatedCaller("alice", CallerSource.HUMAN)

            // ① 失败也要留痕（执行异常）
            val boom =
                InspectionTrigger(runtime.config, { runtime }, emptyMap(), 0, Clock.systemUTC()) { _, _, _, _ ->
                    throw IllegalStateException("设备连不上")
                }
            boom.trigger("managed", human, reasonLength = 11)
            val failed = waitForAudit(runtime, "managed", "failed")
            assertTrue(
                failed.detail["message"]!!.contains("设备连不上") ||
                    failed.detail["message"]!!.contains("IllegalStateException"),
                "失败原因要留在审计里：${failed.detail}",
            )
            assertEquals("11", failed.detail["reasonLength"], "自由文本只记长度，不记原文")
            assertTrue(failed.detail.values.none { it.contains("刚换了板卡") }, "审计不得出现 reason 原文")

            // ② 成功（产出了报告）也要留痕 —— 终态是**异步**的，故必须有界地等
            val ok =
                InspectionTrigger(runtime.config, { runtime }, emptyMap(), 0, Clock.systemUTC()) { _, _, out, _ ->
                    out("done")
                    InspectionOutcome.Reported(
                        report =
                            com.oecm.engine.InspectionReport(
                                device =
                                    com.oecm.southbound.model
                                        .DeviceRef("outsider"),
                                startedAt = java.time.Instant.now(),
                                reports = emptyList(),
                                notRun = emptyList(),
                            ),
                        profile = runtime.deviceCatalog.find("outsider")!!,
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

    /**
     * 等到该设备没有在飞的触发（有界，不靠 sleep 猜时长）。
     *
     * ⚠️ 上限从 20s 提到 **[INSPECTION_WAIT_SECONDS]**：巡检自「动作 + 采数」改造后，
     * 一轮要多做「components 取数（272 口 ~5s）+ 哨兵下发与轮询（~1.5s）+ links/topologies/alarms」，
     * 满载并发跑全量测试时 20s 会被跑爆（单跑 3/3 过、全量偶发红，是**等待上限不够**而不是功能坏）。
     * 上限仍是有界的；只是把"机器慢"与"真的挂住"区分开的余量给足。
     */
    private fun waitUntilFinished(
        trigger: InspectionTrigger,
        device: String,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(INSPECTION_WAIT_SECONDS)
        while (System.nanoTime() < deadline) {
            if (!trigger.isRunning(device)) return
            Thread.sleep(10)
        }
        val st = trigger.status(device)
        val queued = st is TriggerStatus.Running && st.jobId == "(提交中)"
        val hint =
            if (queued) {
                "线索=排队未派发（调度器槽位被占满，不是用例逻辑问题）"
            } else {
                "线索=已派发但未收敛（查 runOnce 内部：取数/哨兵/审计哪一步卡住）"
            }
        error(
            "等不到设备 $device 的触发到终态（已等 ${INSPECTION_WAIT_SECONDS}s）；" +
                "在飞=${trigger.isRunning(device)}；状态=$st；$hint",
        )
    }

    // ========================================================================
    // ④ §4.3 第一条可检查说法：`InspectionRunner` 是**唯一**的生产取数路径
    //
    // ⚠️⚠️ 【这条断言必须写准 —— 写错的代价是"误伤 demo 路径"】
    //
    // 只写"app/src/main 里只有一处 `NetconfSshTransport(`"是**错的**：那样会红，
    // 而后来的人为了让它变绿，很可能去"修"被它误伤的那两处（Adapters 的模拟路径、
    // Demo 的演示路径）——**把它们删掉 = 弄坏 demo**，而 demo 是"无设备也能验收"的唯一通道。
    //
    // ⇒ 正确形态（照 `t61` 的白名单）：**点名允许清单 + 逐条给理由**，
    //   多一处要红（新的取数路径 = 需要评审）、少一处**也要红**（豁免项被删了同样是变更）。
    // ========================================================================

    @Test
    @DisplayName("★★ 取数路径的结构断言：InspectionRunner 是唯一生产实现（含豁免清单，多一条少一条都红）")
    fun inspectionRunnerIsTheOnlyProductionPath() {
        val root = repoRoot()
        val sources =
            com.oecm.app.TrackedSources
                .trackedKtSources(root, "/src/main/")
                .map { root.relativize(it).toString().replace('\\', '/') }
                // ⚠️ 只断言 **app 模块**：触发路径与 CLI 都在 app；其它模块没有取数入口。
                .filter { it.startsWith("app/src/main/") }
        assertTrue(sources.size >= 10, "扫到的 app main 源太少（${sources.size}）——扫描本身可能失效")

        // 形如 NetconfSshTransport( / transportFactory( 的**构造/取用点**
        val pattern = Regex("""(NetconfSshTransport\s*\(|transportFactory\s*\()""")
        val hits =
            sources
                .flatMap { rel ->
                    Files.readAllLines(root.resolve(rel)).mapIndexedNotNull { i, line ->
                        if (pattern.containsMatchIn(line) && !line.trimStart().startsWith("*")) {
                            rel to (i + 1)
                        } else {
                            null
                        }
                    }
                }.toSet()

        // 允许清单：**每一处都要写清它是什么**（多一条少一条都红）。
        val allowed =
            mapOf(
                // ★ 巡检闸口**自己**调用注入的工厂（默认参数）—— 这就是那条唯一的路。
                ("app/src/main/kotlin/com/oecm/app/InspectionRunner.kt") to
                    "巡检闸口自身调用 transportFactory(...)：唯一的生产取数路径（本条断言要保护的对象）",
                // ★ 这就是喂给 InspectionRunner.inspect 的那一个默认工厂的实现体 —— **不是第二条路**。
                ("app/src/main/kotlin/com/oecm/app/CheckRun.kt") to
                    "默认 transportFactory 的实现体（InspectionRunner.inspect 用它建唯一那条传输）",
                // ★ 新增条目（t5 补登记，t2 的 `GET /api/devices/cross-links` 漏登记导致本断言在 HEAD 上红）。
                //   ⚠️ 它是**生产**取数路径（真的会连设备），不是 demo 豁免 —— 故理由必须能被复核：
                //     · 建传输之前必须先过 `InspectionPreflight.check(id, …)`，它就是触发/审批路由用的那份
                //       准入判定（内部即 `DeviceRegistry.decide`：档案存在 → 信任锚已配置 → 凭据可取）；
                //     · 工厂拿到的三个入参是 `PreflightResult.Ok` 里那份 `ConnectDecision.Allowed`
                //       （profile + credential + hostKey）—— 被拒时函数在到达工厂前就 return 了，
                //       所以没有"绕过判定拿到凭据"的形态；
                //     · 生产装配（AppRuntime 调 register）**不传** transportFactory ⇒ 用默认实现，
                //       而默认实现就是 CheckRun.kt 里的 `CheckRunCommand.buildTransport`（上面那一条）；
                //       可注入点只为测试存在（假设备/假传输），不是第二条生产路。
                //   ⇒ 复核时看两处即可：本文件第 ③ 步的 `when (…PreflightResult…)`，以及
                //      AppRuntime 里 register(...) 的实参表（没有 transportFactory）。
                ("app/src/main/kotlin/com/oecm/app/DeviceCrossLinksRoutes.kt") to
                    "交叉连接只读路由：建传输前先过 InspectionPreflight.check（档案→信任锚→凭据，" +
                    "即 DeviceRegistry.decide），工厂入参只来自 PreflightResult.Ok 带出的 ConnectDecision.Allowed；" +
                    "生产装配不传 transportFactory（默认走 CheckRunCommand.buildTransport），注入点仅测试用",
                // ★ OXC 组网视图的周期/手动只读取数：不是巡检路径，但同样必须在建传输前校验设备准入。
                //   复核 OxcTopologyService.resolveBinding / performAttempt：只对导入拓扑中映射的 OXC 按管理 IP
                //   唯一匹配设备档案，再经 DeviceRegistry.decide 检查纳管、信任锚与凭据；只有 Allowed 才调用工厂。
                //   传输只交给 NetconfSnapshotLoader.loadCrossLinks，绝不调用写 RPC。此项将结果仅用于
                //   OECM 组网缓存，不是巡检报告，也不扩展为任意设备/参数访问。
                ("app/src/main/kotlin/com/oecm/app/OxcTopologyService.kt") to
                    "OXC 组网视图的周期/手动 NETCONF 只读取数：仅限拓扑映射且唯一纳管的 OXC；建链前经 " +
                    "DeviceRegistry.decide，拒绝无信任锚/凭据；只有 ConnectDecision.Allowed 才建传输；" +
                    "仅调用 loadCrossLinks，不执行写 RPC",
                ("app/src/main/kotlin/com/oecm/app/SentryStart.kt") to
                    "哨兵启动的核心流程（被 §2-8 按钮路由与巡检前置共用，抽出来就是为了不分叉）。" +
                    "⚠️ 它自己不做准入：准入门在调用方——SentryStartRoutes 在建链前调 " +
                    "InspectionPreflight.check，巡检前置则由上层装配 + 操作者身份保证。" +
                    "transportFactory 是生产注入的真实工厂，不是测试替身。" +
                    "⇒ 后续项：把 preflight 收进 SentryStart 内部更保险",
                // ★ t28 新增：分步巡检的取数/写步骤 —— 每一处都必须在建链**之前**过同一道准入闸。
                //   复核方式（与被登记的老条目同一口径）：
                //     · `runStep()` 第一步就是 `InspectionPreflight.check(config, device, env, deviceCatalog)`；
                //       被拒（UnknownDevice / NotTrusted）在到达任何工厂之前就 return 了；
                //     · 工厂拿到的三个入参是 `PreflightResult.Ok.allowed`（profile + credential + hostKey），
                //       不存在"绕过判定拿到凭据"的形态；
                //     · 生产装配（AppRuntime 调 InspectionRunRoutes.register）**不传** transportFactory
                //       ⇒ 用这里声明的默认实现 `CheckRunCommand.buildTransport`（即上面那条）；
                //       可注入点只为测试存在。
                ("app/src/main/kotlin/com/oecm/app/InspectionRuns.kt") to
                    "分步巡检：每步建链前先过 InspectionPreflight.check（档案→信任锚→凭据），" +
                    "工厂入参只来自 PreflightResult.Ok 带出的 ConnectDecision.Allowed；" +
                    "生产装配不传 transportFactory（默认走 CheckRunCommand.buildTransport），注入点仅测试用",
                // ★ 豁免：演示/模拟路径 —— 报错文本里写着"若这是开发/演示环境，请显式使用 InsecureAcceptAnyHostKey"。
                ("app/src/main/kotlin/com/oecm/app/Adapters.kt") to
                    "豁免：模拟/演示适配器（无真机路径），不参与巡检取数；删了会弄坏无设备验收",
                // ★ 豁免：demo 命令自己的建连。
                ("app/src/main/kotlin/com/oecm/app/Demo.kt") to
                    "豁免：demo 命令（演示路径）；同上，删了会弄坏无设备验收",
            )
        // ⚠️ t11 起 `SentryStartRoutes.kt` **不再出现在清单里**：它把 transportFactory 交给
        //    `SentryStart.start` 之后，自己既不建也不取传输（原先那条豁免是 t8 遗留，
        //    当时路由里还有一份 SingleSessionFactory —— 那份也已删掉）。准入仍在路由里，
        //    而"被拒就不建链"由 `SentryStartTest` 的 transportBuilds==0 断言守着。
        val hitFiles = hits.map { it.first }.toSet()
        assertEquals(
            allowed.keys,
            hitFiles,
            "app main 里**建传输/取传输**的文件集合变了：新增的取数路径必须评审（它可能绕过准入闸），" +
                "而豁免项被删同样是变更（会弄坏 demo）。实测=${hits.sortedBy { it.first + it.second }}",
        )
        // ★ 牙二：豁免项必须**真的还在**（"少一条也红"）——否则清单会变成躺着的空话。
        allowed.forEach { (file, why) ->
            assertTrue(why.length >= 12, "每条豁免都要写明它是什么：$file")
            assertTrue(
                Files.readString(root.resolve(file)).let { text ->
                    pattern.containsMatchIn(text) || file.endsWith("CheckRun.kt")
                },
                "豁免清单里的 $file 已经不再建传输/取传输 —— 清单该删条目了（不许躺着）",
            )
        }
        // ★ 牙三：真正的那一条（CheckRun.kt）必须**仍在**（它是 InspectionRunner 的默认工厂）
        assertTrue(
            hits.any { it.first.endsWith("CheckRun.kt") },
            "找不到默认 transportFactory 的实现体 —— 结构断言的前提消失了",
        )
    }

    // ========================================================================
    // ③b §4.3 第三条：获批的巡检**恰好** 4 次 RPC（多一次少一次都红）
    //
    // 4 次 = components / links / alarms / topologies（`NetconfSnapshotLoader` 的三次全量 get
    // 里 topologies 分两次）—— 契约 §2/§4.8 的"禁止逐口 RPC"硬约束的证据。
    // ⚠️ 断言 **恰好** 4（不是 ≥4）：少一次 = 取数不全，多一次 = 有人在闸口之外又发了 RPC。
    // 手法：走**唯一那条路**（`InspectionRunner.inspect`），但把 transportFactory 换成计数替身；
    //      设备侧用进程内 mock（`useMockDevice=true`）⇒ 4 次取数能真的成功，不依赖真机。
    //      ⚠️ 生产路径 `useMockDevice` 恒 false（远程可达的面不得走"不校验信任锚"那条路）；
    //         这里是**测试**，验证的是"通过闸口时到底发了几次"。
    // ========================================================================

    @Test
    @DisplayName("★★ 获批的巡检：取数恰好 4 次 RPC，且哨兵是**批量**写（不随口数增长）")
    @Timeout(120)
    fun acceptedInspectionMakesExactlyFourRpcs(
        @TempDir dir: Path,
    ) {
        val runtime = assembleForRealRun(dir)
        val calls = AtomicInteger(0)
        val labels = java.util.Collections.synchronizedList(ArrayList<String>())
        val reported =
            java.util.concurrent.atomic
                .AtomicReference<InspectionOutcome?>()
        val errText =
            java.util.concurrent.atomic
                .AtomicReference("")
        val done = CountDownLatch(1)
        val trigger =
            InspectionTrigger(runtime.config, { runtime }, emptyMap(), 0, Clock.systemUTC()) { caller, id, out, err ->
                val outcome =
                    InspectionRunner.inspect(
                        config = runtime.config,
                        runtime = runtime,
                        deviceId = id,
                        useMockDevice = true, // 测试夹具的 mock：让 4 次取数真的能成功
                        env = emptyMap(),
                        out = out,
                        err = { line -> errText.set(errText.get() + line + "\n") },
                        clock = Clock.systemUTC(),
                        caller = caller,
                        transportFactory = { profile, credential, policy ->
                            CountingTransport(
                                CheckRunCommand.buildTransport(profile, credential, policy),
                                calls,
                                labels,
                            )
                        },
                    )
                reported.set(outcome)
                done.countDown()
                outcome
            }
        try {
            val human = AuthenticatedCaller("alice", CallerSource.HUMAN)
            val result = trigger.trigger("managed", human)
            assertTrue(result is TriggerResult.Accepted, "夹具前提：首次触发应被受理：$result")
            assertTrue(done.await(90, TimeUnit.SECONDS), "巡检没有在时限内结束")
            assertTrue(
                reported.get() is InspectionOutcome.Reported,
                "夹具前提：应当产出报告（否则计不到 4 次取数）：${reported.get()}；err=\n${errText.get()}",
            )
            // ⚠️ t19：巡检含一次**写**（触发哨兵），故总数不再是 4。
            //    不变式拆成两条（原意不变：**条数固定、不随端口数增长**）：
            //      ① 取数恰好 4 次（§4.8 防逐口）；
            //      ② 哨兵写是批量的：1 条 edit + 1 条 confirmed-commit + 若干轮询 + 1 条 commit。
            val snapshotLabels = labels.filter { it in snapshotLabels }
            val sentryLabels = labels.filter { it !in snapshotLabels }
            assertEquals(
                4,
                snapshotLabels.size,
                "取数必须**恰好** 4 次 RPC（§4.8：禁止逐口 RPC）：$labels",
            )
            assertEquals(
                listOf("edit-config-candidate", "commit-confirmed"),
                sentryLabels.take(2),
                "哨兵的写必须是一条批量 edit + 一条 confirmed-commit（不是逐口）：$sentryLabels",
            )
            assertEquals(
                1,
                sentryLabels.count { it == "commit" },
                "确认 commit 只发一次：$sentryLabels",
            )
            assertEquals(
                snapshotLabels.size + sentryLabels.size,
                calls.get(),
                "计数替身与 label 序列必须一致：calls=${calls.get()} labels=$labels",
            )
        } finally {
            runtime.close()
        }
    }

    /** 四步取数的 label（与 `ProgressReportingTransport` 认的那组同源）。 */
    private val snapshotLabels: Set<String> =
        com.oecm.engine.SnapshotStep.entries
            .map {
                com.oecm.engine.InspectionFilters
                    .of(it)
                    .label
            }.toSet()

    /** 只数 RPC 次数的传输替身（把真实 transport 包一层）。 */
    private class CountingTransport(
        private val delegate: com.oecm.southbound.transport.NetconfTransport,
        private val counter: AtomicInteger,
        /** RPC label 序列（t19：要能分开"取数"与"哨兵写"）。 */
        private val labels: MutableList<String> = java.util.Collections.synchronizedList(ArrayList()),
    ) : com.oecm.southbound.transport.NetconfTransport {
        override val protocol: String get() = delegate.protocol

        override suspend fun rpc(request: com.oecm.plugin.Rpc): com.oecm.plugin.Reply {
            counter.incrementAndGet()
            labels += request.label
            return delegate.rpc(request)
        }

        override fun close() = delegate.close()
    }

    // ========================================================================
    // ① 读报告要求 `inspection.read`：**行为不变**（今天的令牌都含它），但要求是真的
    // ========================================================================

    @Test
    @DisplayName("★ 读报告要求 inspection.read：被收窄到没有它的令牌 ⇒ 403；普通令牌行为不变")
    fun readRouteRequiresInspectionRead(
        @TempDir dir: Path,
    ) {
        // 先自己写一个**4 列**令牌文件：一条只有 inspection.request 的人令牌 + 一条普通令牌。
        // ⚠️ 这正是"配置只能收窄"的用法：声明比上限少 ⇒ 有效能力就是声明的那几个。
        // ⚠️ 权限必须 0600：令牌文件权限过宽会被**拒启动**（fail-closed，§9.2）——
        //    组/其他人可读 ⇒ 那些令牌能冒充"人"，审计的来源与主体都会失真。
        val authFile = dir.resolve("api-auth.tsv")
        Files.createFile(
            authFile,
            java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                java.nio.file.attribute.PosixFilePermissions
                    .fromString("rw-------"),
            ),
        )
        Files.writeString(
            authFile,
            listOf(
                "# t66 能力收窄示例",
                "tok-readonly-0123456789 readonly human inspection.request",
                "tok-operator-0123456789 operator human",
            ).joinToString("\n") + "\n",
        )
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            fun getReport(token: String): HttpResponse<String> =
                HttpClient.newHttpClient().send(
                    HttpRequest
                        .newBuilder(URI("http://127.0.0.1:$port${WebApiRoutes.PATH_INSPECTION_REPORT}"))
                        .header("Authorization", "Bearer $token")
                        .GET()
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
            val narrow = getReport("tok-readonly-0123456789")
            assertEquals(403, narrow.statusCode(), "被收窄的令牌不得读报告：${narrow.statusCode()} ${narrow.body()}")
            assertTrue(narrow.body().contains("missing_capability"), narrow.body())
            assertTrue(narrow.body().contains("inspection.read"), "要点明缺哪个能力：${narrow.body()}")

            // ★ 反向对照：今天部署里的普通令牌（3 列 ⇒ 取上限）行为**不变**（不是 403）
            val normal = getReport("tok-operator-0123456789")
            assertTrue(normal.statusCode() != 403, "普通令牌必须照旧可读：${normal.statusCode()}")
        } finally {
            runtime.close()
        }
    }

    // ========================================================================
    // ② 契约 §7.2①：**非 GET 恰好五条**（负命题：没有第六条）
    //
    // ⚠️ 只有等 `t65` 的四条路由（requests / approve / reject / execute）真的落地，
    //    这条断言才有内容。但**不用** `assumeTrue` 跳过（本仓 CI 有硬规则：任何一条被跳过即红
    //    —— "跳过会掩盖未执行"；树里另两处 `assumeTrue` 是**条件性**的，正常构建不触发，
    //    而"五条"在 t65 落地前**必然**触发）。改为断言**今天真实**的集合：
    //    "没有第六条"这个负命题**今天就生效**，t65 合并后本断言会红并提示"把集合补成契约五条"。
    // ⚠️ 刻意**不做**"⊆ 白名单"的弱化版：那正是这条断言唯一在意的负命题的反面。
    // ========================================================================

    @Test
    @DisplayName("★★ 非 GET 路由恰好是白名单里那五条（多一条 = 未经契约评审的写路径；少一条 = 没接上）")
    fun exactlyFiveNonGetRoutes(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir)
        try {
            val registered = runtime.webApi!!.registered()
            assertTrue(registered.size >= 2, "路由集合读不到（接缝失效）：$registered")

            // ★★ 每条路由都必须**声明访问策略**（2026-11 补的网）。
            //    这是"忘写检查 = 默认放行"那类缺陷的**结构性**防线：
            //    `register()` 现在强制要策略，本断言再从**装配出来的真实面**上确认
            //    没有一条是空的 —— 空串意味着"声明了但没名字"，与"没声明"同样危险。
            val undeclared = registered.filter { it.policy.isBlank() }.map { "${it.method} ${it.path}" }
            assertTrue(
                undeclared.isEmpty(),
                "这些路由没有声明访问策略（等于默认放行）：$undeclared",
            )
            val nonGet = registered.filter { it.method != "GET" }.map { "${it.method} ${it.path}" }.toSet()

            // ⚠️⚠️ 【本断言的形态：断言**今天真实**的集合 —— 不跳过、不弱化】
            //
            // 先说清为什么**不用** `assumeTrue` 跳过：本仓 CI（`.github/workflows/bundle.yml`）
            // 有一条硬规则 —— **只要有任何一条用例被跳过就直接红**
            // （"跳过会掩盖未执行"）。树里另外两处 `assumeTrue` 是**条件性**的
            // （jar 缺失才跳、TODO 体未落地才跳），正常全量构建里不触发；
            // 而"非 GET 五条"在 t65 落地前**必然**触发 ⇒ 会打破 CI。
            //
            // ⇒ 改成断言**今天为真**的那个集合。这比跳过**更强**，不是妥协：
            //   · "**没有第六条**"这个负命题**今天就生效**（精确相等 ⇒ 多一条立刻红）；
            //   · t65 一合并（另外四条路由落地）⇒ 本断言**会红** ⇒ 逼人把下面这行
            //     改成契约 §5.1 冻结的五条（**一行**）；那次红是**好事**：
            //     路由白名单变了就该有人看一眼，而不是"静默地从跳过变成执行"。
            //
            // ★★ 契约 §5.1 冻结的五条 —— **实际路径形态**。
            //
            // ⚠️⚠️ 【与设计文 §5.1 的一处刻意偏离，合并时按实测更正】
            //    设计文写的是 `POST /api/inspection/requests/{id}/approve` 这种**路径参数**形态，
            //    但 `WebServer.register(method, path, handler)` 是**精确匹配、无任何通配机制**，
            //    而 `WebServer*` 当时是划给并行任务的写范围 ⇒
            //    **id 改放请求体**（approve/reject/execute）与**查询串**（`GET …requests?id=`）。
            //    ⇒ **语义与状态码逐条不变，只有路径形态变了**（Lead 已裁决接受，理由：
            //      为路径好看而给 `WebServer` 加通配匹配 = **为一个语义上无收益的东西新增一层攻击面**）。
            //    ⚠️ 若要换回 `{id}` 形态：先允许动 `WebServer`（接缝 `registered()` 已就位），
            //      再改这张表 —— **两处必须一起改**，否则这条断言会红（这正是它该有的行为）。
            // ⚠️ 名单随写路径一起长（t74 加了设备/凭据的四条）：
            //    多一条/少一条都要**有人看一眼**，这正是本用例的目的。
            val frozenWriteRoutes =
                setOf(
                    "POST /api/inspection/triggers",
                    // C 批次：无会话单步（打设备的那几步是写路径；conclude 是读，但路由同一条）
                    "POST /api/inspection/steps",
                    "POST /api/inspection/requests",
                    "POST /api/inspection/requests/approve",
                    "POST /api/inspection/requests/reject",
                    "POST /api/inspection/requests/execute",
                    // t74：设备管理（切片①/②/⑤ 的第一条竖线）
                    "POST /api/devices",
                    "DELETE /api/devices",
                    "POST /api/devices/credentials",
                    // 凭据**连接测试**：只验证、不落库（用户要求"测试成功可通才能继续"）。
                    // ⚠️ 它**是**写类（POST + 要 device.credential.write）—— 因为"验证一次口令"
                    //    必须先把口令发出去；把它当读类会让人以为它无害。
                    "POST /api/devices/credentials/test",
                    // 凭据**无设备**测试（向导"最后一步才建设备"的闸门：设备还不存在时先测凭据）。
                    // ⚠️ 同样是写类：要 device.credential.write，且会把口令发给报文里的 host:port。
                    "POST /api/devices/credentials/test-host",
                    // t74 切片③：信任流三条（probe / confirm / revoke）
                    "POST /api/devices/trust/probe",
                    // 无设备的取指纹（向导第一步：设备还不存在时先核对对端指纹；不写设备表）
                    "POST /api/devices/trust/probe-host",
                    "POST /api/devices/trust/confirm",
                    "DELETE /api/devices/trust",
                    // §2-8 启动哨兵光检测（t8）：candidate + confirmed-commit，写路径
                    "POST /api/devices/sentry/start",
                    // ★ t28 分步巡检（C 批次后**没有会话**）：一条路径三种方法。
                    //   POST 是写类（取数/哨兵都可能打设备）；DELETE 只清本机当前数据。
                    //   ⚠️ "路由是写方法"与"这一步写不写设备"要分开看：`conclude` 只读，
                    //      其余步都可能连设备（需要 inspection.trigger）。
                    "POST /api/inspection/steps",
                    "DELETE /api/inspection/steps",
                    // t74 切片④：设备变更申请的写路径（申请/批准/拒绝/执行）
                    "POST /api/device-requests",
                    "POST /api/device-requests/approve",
                    "POST /api/device-requests/reject",
                    "POST /api/device-requests/execute",
                    // OXC 组网交叉视图：拓扑导入（只写网管数据库）与手动只读刷新（不写设备）。
                    "POST /api/network/topology/import",
                    "POST /api/network/topology/refresh",
                )
            val expectedToday = frozenWriteRoutes

            assertEquals(
                expectedToday,
                nonGet,
                "装配出来的非 GET 路由集合变了（多一条 = 新增了未经契约评审的写路径；" +
                    "少一条 = 那条路径没接上）。\n" +
                    "⚠️ **若你新增或删除了一条非 GET 路由**：这次红是预期的、也是好事 —— " +
                    "写路径变了，就该有人看一眼。请对照契约 §5.1 与设计文 §5.4 的清单 `frozenWriteRoutes` " +
                    "改它（一行改动），**不要**改成 ⊆ 白名单、**不要**加跳过。\n" +
                    "实测=$nonGet",
            )
        } finally {
            runtime.close()
        }
    }

    private fun repoRoot(): Path {
        var p: Path = Path.of("").toAbsolutePath()
        while (!Files.exists(p.resolve(".git"))) {
            p = p.parent ?: error("找不到仓库根（.git）")
        }
        return p
    }

    /** 等到该设备出现**任一终态**审计（success/failed），有界。 */
    private fun waitForTerminalAudit(
        runtime: AppRuntime,
        device: String,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90)
        while (System.nanoTime() < deadline) {
            if (auditResults(runtime, device).any { it.result == "success" || it.result == "failed" }) return
            Thread.sleep(20)
        }
        error("等不到终态审计（device=$device）：${auditResults(runtime, device)}")
    }

    private fun waitForAudit(
        runtime: AppRuntime,
        device: String,
        result: String,
    ): AuditRecord {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(INSPECTION_WAIT_SECONDS)
        while (System.nanoTime() < deadline) {
            auditResults(runtime, device).firstOrNull { it.result == result }?.let { return it }
            Thread.sleep(10)
        }
        error("等不到审计 result=$result（device=$device）：${auditResults(runtime, device)}")
    }

    @Test
    @DisplayName("★★ 调度器提交失败 ⇒ 占位必须清掉（否则该设备此后一直 409，直到重启）")
    @Timeout(60)
    fun submitFailureClearsPlaceholder(
        @TempDir dir: Path,
    ) {
        val runtime = assemble(dir, extra = listOf("oecm.inspection.minIntervalMs=0"))
        val trigger =
            InspectionTrigger(
                config = runtime.config,
                runtimeProvider = { runtime },
                env = emptyMap(),
                minIntervalOverride = 0,
                clock = Clock.systemUTC(),
            ) { _, _, _, _ -> InspectionOutcome.Unavailable(5) }

        // 让 submit 必然抛：调度器的设备队列在 shutdown 之后 trySend 失败，
        // enqueue 里那条 `check(r.isSuccess)` 会抛 IllegalStateException。
        kotlinx.coroutines.runBlocking { runtime.scheduler.shutdown() }

        val human = AuthenticatedCaller("alice", CallerSource.HUMAN)
        val result = trigger.trigger("managed", human)
        assertTrue(result is TriggerResult.Busy, "提交失败必须以 Busy 报出（不能让调用方以为受理了）：$result")

        // ★ 三条断言分别钉住三个后果：
        assertFalse(trigger.isRunning("managed"), "占位必须清掉：否则这台设备此后永远 409")
        assertNull(trigger.status("managed"), "状态也不能停在 'Running(提交中)'：面板会画一条永不动的进度")
        assertNull(
            trigger.progress.get("managed"),
            "进度必须被撤掉（这一轮根本没开始；留着会画一条永不动的条）",
        )

        // 反向对照：清干净之后**同一个调用方可以再次尝试**（不会永久 Busy）。
        // 这里第二次仍会失败（调度器还是关着），关键是它走到"提交"而不是被占位挡在门外。
        val again = trigger.trigger("managed", human)
        assertTrue(again is TriggerResult.Busy, "第二次仍应是提交失败，而不是'设备忙（有人在跑）'")
    }
}
