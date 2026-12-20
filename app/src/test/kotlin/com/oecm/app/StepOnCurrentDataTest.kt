package com.oecm.app

import org.junit.jupiter.api.Assertions.assertEquals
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

/** 无会话单步：唯一拒绝的情形是"这类数据还没取过"。 */
class StepOnCurrentDataTest {
    private fun assemble(dir: Path): AppRuntime {
        val cfg = dir.resolve("app.properties")
        Files.writeString(
            cfg,
            listOf(
                "oecm.plugins.dir=${dir.resolve("plugins").asPropsValue()}",
                "oecm.web.enabled=true",
                "oecm.web.port=0",
                "oecm.web.authFile=${dir.resolve("api-auth.tsv").asPropsValue()}",
                "oecm.store.db=${dir.resolve("oecm.db").asPropsValue()}",
            ).joinToString("\n") + "\n",
        )
        return AppRuntime.assemble(
            AppConfigLoader.load(configPath = cfg, env = emptyMap()),
            AssemblyOverrides(startWatcher = false, discoverPlugins = false, env = emptyMap()),
        )
    }

    private fun token(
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
        token: String,
    ): HttpResponse<String> =
        HttpClient.newHttpClient().send(
            HttpRequest
                .newBuilder(URI("http://127.0.0.1:$port$path"))
                .header("Authorization", "Bearer $token")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun get(
        port: Int,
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

    @Test
    @DisplayName("★★ 没有取过数据 ⇒ 结论给不出（missing_data），且说清缺哪几类")
    fun conclusionRequiresData(
        @TempDir dir: Path,
    ) {
        val rt = assemble(dir)
        try {
            // ⚠️ 直接问结论视图：这一层不经过 HTTP（HTTP 上"不在册"先被 404 挡住，见下一条）
            val out = InspectionConclusion.compute(rt.config, rt, "DEV1", emptyMap())
            assertTrue(out is InspectionConclusion.Outcome.MissingData, "没数据就该拒绝给结论：$out")
            val kinds = (out as InspectionConclusion.Outcome.MissingData).kinds
            assertEquals(
                listOf("components", "links", "topologies", "alarms"),
                kinds,
                "要逐一说出缺哪几类（否则用户不知道该先跑哪一步）",
            )
        } finally {
            rt.close()
        }
    }

    @Test
    @DisplayName("★★ 不在册的设备 ⇒ 结论与状态都 404（不给一份看起来正常的空结论）")
    fun conclusionRejectsUnknownDevice(
        @TempDir dir: Path,
    ) {
        val rt = assemble(dir)
        try {
            val human = token(rt.config.web.authFile, "human")
            val port = rt.webApi!!.port
            listOf(InspectionRunRoutes.PATH_CONCLUSION, InspectionRunRoutes.PATH_STEPS).forEach { path ->
                val res = get(port, "$path?device=NOPE", human)
                assertEquals(404, res.statusCode(), "$path：${res.body()}")
                assertTrue(res.body().contains("unknown_device"), res.body())
            }
        } finally {
            rt.close()
        }
    }

    @Test
    @DisplayName("★ 参数不全 ⇒ 400；未知 step ⇒ 400（不猜）")
    fun badParameters(
        @TempDir dir: Path,
    ) {
        val rt = assemble(dir)
        try {
            val human = token(rt.config.web.authFile, "human")
            val port = rt.webApi!!.port
            assertEquals(400, post(port, InspectionRunRoutes.PATH_STEPS + "?step=components", human).statusCode())
            assertEquals(400, post(port, InspectionRunRoutes.PATH_STEPS + "?device=DEV1&step=nope", human).statusCode())
        } finally {
            rt.close()
        }
    }

    @Test
    @DisplayName("★ Agent 打取数步 ⇒ 403（缺 inspection.trigger）")
    fun agentCannotFetch(
        @TempDir dir: Path,
    ) {
        val rt = assemble(dir)
        try {
            val agent = token(rt.config.web.authFile, "agent")
            val res = post(rt.webApi!!.port, InspectionRunRoutes.PATH_STEPS + "?device=DEV1&step=components", agent)
            assertEquals(403, res.statusCode(), res.body())
            assertTrue(res.body().contains("inspection.trigger"), res.body())
        } finally {
            rt.close()
        }
    }
}
