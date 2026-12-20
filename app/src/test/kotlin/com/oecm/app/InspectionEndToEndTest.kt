/*
 * OECM — app (test)
 * 端到端：**把设备加进【设备表】⇒ 触发它 ⇒ 真的巡检起来**（t86 的那条缺失的网）
 *
 * ============================================================================
 * 【★★ 为什么必须写成"端到端"，而不是"直接调 InspectionRunner 传个假 catalog"】
 *
 *   本笔的 bug（P0）是：`InspectionRunner` 的"在册"闸读了 `config.devices`，
 *   而 `t80` 之后**配置里的设备恒为空** ⇒ **任何设备都巡检不了**。
 *   而 `verify.sh --all` 当时是**全绿**的 —— 因为既有测试把设备**种在 config 里**，
 *   第 86 行恰好过得去；**没有一条测试走过"设备表 → 触发 → 真跑"这条路**。
 *
 *   ⚠️ 同理不能写成"直接调 `InspectionRunner` 并传一个假 catalog"：
 *      那正是 t81 踩过的坑（**"直接调内部对象的测试看不见装配"**）——
 *      假 catalog 会把这行 bug **掩盖**过去。
 *   ⇒ 本用例**走真实装配**：真设备表、真 HTTP 路由、真 SSH（打到进程内 mock 设备）、
 *      真进度库。它问的是"**用户那条路走不走得通**"，不是"某个函数返回什么"。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.schedule.JobState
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

class InspectionEndToEndTest {
    private fun writeChecksYaml(dir: Path): Path {
        val out = dir.resolve("checks.yaml")
        val text =
            requireNotNull(javaClass.getResource("/checks-sample.yaml")) {
                "缺少 app/src/main/resources/checks-sample.yaml（§14 示例配置）"
            }.readText()
        Files.writeString(out, text)
        return out
    }

    /**
     * 真实装配：设备**只在设备表里**（`config.devices` 恒为空 —— 这是 t80 之后的世界），
     * 检查项插件齐全，HTTP 面开启。设备指向进程内 mock 设备，信任锚 = 它的指纹。
     */
    private fun assembleWithDeviceTable(
        dir: Path,
        mock: com.oecm.mockdevice.MockDeviceHandle,
    ): AppRuntime {
        val plugins = dir.resolve("plugins").also { Files.createDirectories(it) }
        CheckFixtures.installAllPlugins(plugins)
        val cfg = dir.resolve("app.properties")
        Files.writeString(
            cfg,
            listOf(
                "oecm.plugins.dir=${plugins.asPropsValue()}",
                "oecm.checks.config=${writeChecksYaml(dir).asPropsValue()}",
                // ★ 设备表：唯一来源
                "oecm.devices.dir=${DeviceFixtures.devicesDir(dir).asPropsValue()}",
                "oecm.web.enabled=true",
                "oecm.web.port=0",
                "oecm.web.authFile=${dir.resolve("api-auth.tsv").asPropsValue()}",
            ).joinToString("\n") + "\n",
        )
        // ★★ **故意不在装配前种设备**：真实世界里服务器先起来，面板随后才加设备。
        //    `AppConfig.devices` 是**启动那一刻的快照**；而"这台设备在不在册"的判据
        //    必须看**活的**设备表（catalog）。本用例正是靠这个时序把 P0 暴露出来。
        java.nio.file.Files
            .createDirectories(DeviceFixtures.devicesDir(dir))
        return AppRuntime.assemble(
            AppConfigLoader.load(configPath = cfg, env = emptyMap()),
            AssemblyOverrides(startWatcher = false, discoverPlugins = true, env = emptyMap()),
        )
    }

    private fun call(
        port: Int,
        method: String,
        path: String,
        token: String?,
        body: String? = null,
    ): HttpResponse<String> {
        val b = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
        token?.let { b.header("Authorization", "Bearer $it") }
        when (method) {
            "GET" -> b.GET()
            else -> b.POST(HttpRequest.BodyPublishers.ofString(body ?: "{}"))
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString())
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

    @Test
    @Timeout(180)
    @DisplayName("★★ 设备只在【设备表】里：触发 ⇒ 真的巡检起来（不是退出码 2，进度前进到 SUCCESS）")
    fun `device from the device table can actually be inspected`(
        @TempDir dir: Path,
    ) {
        val samples = SampleSet.fromClasspath()
        com.oecm.mockdevice
            .startMockDevice(
                com.oecm.mockdevice.MockDeviceConfig(
                    port = 0,
                    responses = DemoCommand.sampleScript(samples),
                    defaultResponse = samples.getComponentsReply,
                ),
            ).use { mock ->
                val runtime = assembleWithDeviceTable(dir, mock)
                val port = runtime.webApi!!.port
                val human = tokenOf(runtime.config.web.authFile, "human")
                try {
                    // ---- ① 前提：启动时设备表是空的（配置里也没有设备）----
                    assertTrue(
                        runtime.config.devices.isEmpty(),
                        "夹具前提：启动快照里不该有设备：${runtime.config.devices}",
                    )

                    // ---- ② 用**唯一那条路**加设备（面板的「加设备」走的就是它）----
                    val added =
                        call(
                            port,
                            "POST",
                            DeviceAdminRoutes.PATH_DEVICES,
                            human,
                            // ⚠️ 只接受**扁平 {字符串:字符串}**（端口也得是字符串）
                            """{"id":"MOCK1","host":"${mock.host}","port":"${mock.port}",""" +
                                """"fingerprint":"${mock.hostKeyFingerprint}"}""",
                        )
                    assertTrue(
                        added.statusCode() in 200..202,
                        "加设备应成功（2xx）：${added.statusCode()} ${added.body()}",
                    )
                    val cred =
                        call(
                            port,
                            "POST",
                            DeviceAdminRoutes.PATH_CREDENTIALS,
                            human,
                            """{"id":"MOCK1","username":"${mock.username}","password":"${mock.password}"}""",
                        )
                    assertTrue(
                        cred.statusCode() in 200..202,
                        "写凭据应成功（2xx）：${cred.statusCode()} ${cred.body()}",
                    )
                    val listed = call(port, "GET", DeviceAdminRoutes.PATH_DEVICES, human)
                    assertEquals(200, listed.statusCode(), "设备表应当列得到它：${listed.body()}")
                    assertTrue(listed.body().contains("MOCK1"), listed.body())
                    // ⚠️ 而启动快照里**仍然没有**它 —— 这正是"加设备后扫不了"的那个 gap
                    assertTrue(
                        runtime.config.devices.none { it.id == "MOCK1" },
                        "夹具前提：启动快照不该追加上新设备（否则本用例测不到那个 gap）",
                    )

                    // ---- ③ 触发（面板/CLI 走的就是这条）----
                    val triggered =
                        call(
                            port,
                            "POST",
                            InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS,
                            human,
                            """{"device":"MOCK1"}""",
                        )
                    assertEquals(202, triggered.statusCode(), "触发应被受理：${triggered.statusCode()} ${triggered.body()}")

                    // ---- ④ 轮询到终态：**必须真的跑起来** ----
                    val deadline =
                        System.nanoTime() +
                            java.util.concurrent.TimeUnit.SECONDS
                                .toNanos(120)
                    var body = ""
                    var state = ""
                    while (System.nanoTime() < deadline) {
                        val res =
                            call(
                                port,
                                "GET",
                                "${InspectionProgressRoutes.PATH_INSPECTION_PROGRESS}?device=MOCK1",
                                human,
                            )
                        body = res.body()
                        state =
                            Regex("\"state\":\"([A-Z]+)\"")
                                .find(body)
                                ?.groupValues
                                ?.get(1)
                                .orEmpty()
                        if (state == "SUCCESS" || state == "FAILED") break
                        Thread.sleep(20)
                    }
                    // ★ 这一条是这个 bug 的**直击点**：设备在表里却"不在册" ⇒ FAILED + 退出码约定 2
                    assertTrue(
                        !body.contains("退出码约定 2"),
                        "设备在【设备表】里却被当成「不在册」⇒ 这正是 P0 的形态：$body",
                    )
                    assertTrue(
                        !body.contains("设备档案里没有"),
                        "不得再报「档案里没有」（配置设备已删除；在册与否要看设备表）：$body",
                    )
                    assertEquals("SUCCESS", state, "设备表里的设备必须能真的巡检成功：$body")
                    // ★ 分母现在是 5（哨兵前置 + 4 步取数）；成功必须收敛到满格。
                    //   ⚠️ 这条抓的东西没变：**每一步都真的走完了**（不是停在中间却报 SUCCESS）。
                    assertTrue(
                        Regex("\"doneSteps\":5").containsMatchIn(body) &&
                            Regex("\"totalSteps\":5").containsMatchIn(body),
                        "哨兵 + 4 步取数都该完成（5/5）：$body",
                    )
                    // ★ 且哨兵那一步的结局要能被读到。
                    //   ⚠️ t19：口清单改成本轮 components ⇒ 第一轮就真的跑哨兵（不再有 no_snapshot）
                    assertTrue(
                        body.contains("\"sentry\":{\"state\":\"ran\""),
                        "进度里必须有哨兵那一步的结构化结果（本夹具第一轮就该 ran）：$body",
                    )
                    assertFalse(body.contains("no_snapshot"), "no_snapshot 这个原因已删除：$body")
                    assertEquals(JobState.SUCCESS.name, state)
                } finally {
                    runtime.close()
                }
            }
    }
}
