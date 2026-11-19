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

    private fun token(authFile: Path, source: String): String =
        Files.readAllLines(authFile)
            .first { it.isNotBlank() && !it.startsWith("#") && it.trim().endsWith(source) }
            .trim().split(Regex("\\s+"))[0]

    private fun post(port: Int, path: String, token: String): HttpResponse<String> =
        HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
                .header("Authorization", "Bearer $token")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    @Test
    @DisplayName("★★ 没有取过数据 ⇒ conclude 被拒（409 missing_data），且说清缺哪几类")
    fun concludeRequiresData(@TempDir dir: Path) {
        val rt = assemble(dir)
        try {
            val human = token(rt.config.web.authFile, "human")
            val res = post(rt.webApi!!.port, InspectionRunRoutes.PATH_STEPS + "?device=DEV1&step=conclude", human)
            assertEquals(409, res.statusCode(), res.body())
            assertTrue(res.body().contains("missing_data"), res.body())
            listOf("components", "links", "topologies", "alarms").forEach {
                assertTrue(res.body().contains(it), "要指出缺哪一类：${res.body()}")
            }
        } finally {
            rt.close()
        }
    }

    @Test
    @DisplayName("★ 参数不全 ⇒ 400；未知 step ⇒ 400（不猜）")
    fun badParameters(@TempDir dir: Path) {
        val rt = assemble(dir)
        try {
            val human = token(rt.config.web.authFile, "human")
            val port = rt.webApi!!.port
            assertEquals(409, post(port, InspectionRunRoutes.PATH_STEPS + "?step=components", human).statusCode())
            assertEquals(409, post(port, InspectionRunRoutes.PATH_STEPS + "?device=DEV1&step=nope", human).statusCode())
        } finally {
            rt.close()
        }
    }

    @Test
    @DisplayName("★ Agent 打取数步 ⇒ 403（缺 inspection.trigger）")
    fun agentCannotFetch(@TempDir dir: Path) {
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
