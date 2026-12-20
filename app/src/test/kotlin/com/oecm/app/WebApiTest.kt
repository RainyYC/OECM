/*
 * OECM — app (test)
 * 只读 HTTP 面的**装配**：路由接上去没有、报告从哪来、鉴权在不在、失败是否响亮
 *
 * ============================================================================
 * 【本文件测的是"接缝"，不是 host 的协议行为】
 *
 * host 侧的协议行为（401 三态、回环、不回显令牌、审计）由 `HttpApiServerTest` 覆盖。
 * 这里只回答 app 独有的三个问题：
 *   1. **报告从哪来**：路由只读内存里的最近一次 —— 所以"没跑过巡检"必须是 404，
 *      而**绝不能**是"路由顺手跑一次"（那会让任何持令牌者都能让设备被巡检）。
 *      本文件用**计数替身**盯住这一点：给路由打请求，会话工厂的调用数必须仍是 0。
 *   2. **鉴权真的在**：app 装出来的面必须带 host 的鉴权（无令牌 → 401）。
 *   3. **失败响亮**：端口被占用时 `assemble` 必须**抛**，而不是降级到别的端口
 *      或返回一个"看起来装好了"的 runtime。
 *
 * ⚠️ 端口一律 `0`（由 OS 分配），断言用实际端口 —— 不把固定端口写进断言。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.engine.InspectionReport
import com.oecm.host.web.HttpApiServer
import com.oecm.host.web.WebServerStartupException
import com.oecm.plugin.Report
import com.oecm.southbound.model.CheckResult
import com.oecm.southbound.model.CheckStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import com.oecm.southbound.model.DeviceRef as SouthboundDeviceRef

@Timeout(60)
class WebApiTest {
    // ========================================================================
    // 夹具
    // ========================================================================

    private fun properties(
        @TempDir dir: Path,
        webLines: List<String> = emptyList(),
    ): Path {
        val plugins = dir.resolve("plugins").also { Files.createDirectories(it) }
        val cfg = dir.resolve("app.properties")
        Files.writeString(
            cfg,
            (
                listOf(
                    // ⚠️ 路径一律走 asPropsValue()：`Properties.load` 会把 `\` 当转义吃掉，
                    //    Windows 上文件会落到错误位置且**不报错**（有专门的扫描测试盯这条，
                    //    见 PropertiesPathLintTest）。
                    "oecm.plugins.dir=${plugins.asPropsValue()}",
                ) + webLines
            ).joinToString("\n") + "\n",
        )
        return cfg
    }

    /** 装一个开了 HTTP 面的 runtime（`port = 0`）。同时给出"会话工厂被调了几次"的计数。 */
    private fun assembleWithWeb(
        dir: Path,
        extra: List<String> = emptyList(),
    ): Pair<AppRuntime, AtomicInteger> {
        val cfg =
            properties(
                dir,
                listOf(
                    "oecm.web.enabled=true",
                    "oecm.web.port=0",
                    "oecm.web.authFile=${dir.resolve("api-auth.tsv").asPropsValue()}",
                ) + extra,
            )
        val config = AppConfigLoader.load(configPath = cfg, env = emptyMap())
        val sessions = AtomicInteger(0)
        val runtime =
            AppRuntime.assemble(
                config,
                AssemblyOverrides(
                    startWatcher = false,
                    env = emptyMap(),
                    // ⚠️ 计数替身：只读路由**不得**触碰会话（它没有触发巡检的能力）。
                    sessionFactory = { device ->
                        sessions.incrementAndGet()
                        error("只读路由不得建会话（device=$device）")
                    },
                ),
            )
        return runtime to sessions
    }

    private fun get(
        port: Int,
        path: String,
        token: String? = null,
    ): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).GET()
        token?.let { builder.header("Authorization", "Bearer $it") }
        return HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    /** 从生成的令牌文件里取第一条"人"令牌（运维就是这么做的）。 */
    private fun tokenOf(
        authFile: Path,
        source: String,
    ): String =
        Files
            .readAllLines(authFile)
            .first { it.isNotBlank() && !it.startsWith("#") && it.trim().endsWith(source) }
            .trim()
            .split(Regex("\\s+"))[0]

    /**
     * 预写一份 **4 列**令牌文件：一条被收窄到只剩 `inspection.request` 的人令牌 + 一条普通令牌。
     *
     * ⚠️ 权限必须是 0600：过宽会被**拒启动**（§9.2，令牌文件是"读到就能冒充人"的凭据）。
     * ⚠️ 必须在 `assembleWithWeb` **之前**落盘，`ApiTokenFile.loadOrCreate` 才会读它而不是新生成。
     */
    private fun writeNarrowedAuthFile(dir: Path) {
        val authFile = dir.resolve("api-auth.tsv")
        Files.createFile(
            authFile,
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
        )
        Files.writeString(
            authFile,
            listOf(
                "# 测试：读报告要求 inspection.read（能力只能收窄来源上限）",
                "tok-readonly-0123456789 readonly human inspection.request",
                "tok-operator-0123456789 operator human",
            ).joinToString("\n") + "\n",
        )
    }

    /** 把文本转成"出现在 JSON 字符串里的形态"（用于断言包含关系，与 host 的 quote 规则一致）。 */
    private fun esc(text: String): String = text.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun report(device: String = "OXC-1"): InspectionReport =
        InspectionReport(
            device = SouthboundDeviceRef(device),
            startedAt = Instant.parse("2024-06-01T00:00:00Z"),
            reports =
                listOf(
                    Report(
                        checkId = "3",
                        results =
                            listOf(
                                CheckResult(
                                    "3",
                                    "PORT-1-1-1",
                                    CheckStatus.PASS,
                                    expected = "> -60.0 dBm",
                                    actual = "6.0 dBm",
                                ),
                                CheckResult(
                                    "3",
                                    "PORT-1-1-9",
                                    CheckStatus.FAIL,
                                    expected = "← 有拓扑登记",
                                    actual = "无拓扑登记",
                                ),
                            ),
                    ),
                ),
            notRun = listOf(InspectionReport.NotRun("8", InspectionReport.NotRunReason.DISABLED_BY_CONFIG, "写路径未启用")),
        )

    // ========================================================================
    // 一、装配：默认关闭 / 打开后可用 / 只读
    // ========================================================================

    @Test
    @DisplayName("★ 默认**关闭**：不打开就不占端口（否则每次装配都可能撞端口）")
    fun disabledByDefault(
        @TempDir dir: Path,
    ) {
        val config = AppConfigLoader.load(configPath = properties(dir), env = emptyMap())

        assertFalse(config.web.enabled, "默认必须是关闭")
        assertEquals(HttpApiServer.DEFAULT_PORT, config.web.port, "默认端口与 host 同源")
        // ⚠️ 这一条是**变异验证发现缺口后补的**：上面两条走的是**配置加载器**的默认，
        //    而加载器总是显式赋值 ⇒ 把数据类的默认改成 true 时，上面两条仍会绿。
        //    "默认关闭"这条性质有两个入口（加载器 + 数据类），两个都要钉住。
        assertFalse(WebApiConfig().enabled, "数据类的默认也必须是关闭（直接构造的用法同样不能占端口）")
        AppRuntime.assemble(config, AssemblyOverrides(startWatcher = false, env = emptyMap())).use { runtime ->
            assertNull(runtime.webApi, "未启用时不得起 HTTP 面")
        }
    }

    @Test
    @DisplayName("★ 打开后：只绑回环、路由就位；无令牌 → 401（鉴权真的接上了）")
    fun enabledServerIsLoopbackAndAuthenticated(
        @TempDir dir: Path,
    ) {
        val (runtime, sessions) = assembleWithWeb(dir)
        runtime.use {
            val web = runtime.webApi
            assertNotNull(web, "启用后必须起 HTTP 面")
            assertEquals("127.0.0.1", web!!.boundAddress!!.hostAddress, "只允许回环监听")
            assertTrue(web.port > 0, "port=0 时必须拿到 OS 分配的实际端口")

            val unauthorized = get(web.port, WebApiRoutes.PATH_INSPECTION_REPORT)
            assertEquals(401, unauthorized.statusCode(), "app 装出来的面必须带 host 的鉴权")
            assertEquals(0, sessions.get(), "鉴权失败不该触碰会话")
        }
    }

    // ========================================================================
    // 二、报告从哪来：内存里的最近一次（**不触发巡检**）
    // ========================================================================

    @Test
    @DisplayName("★★ 没跑过巡检 → 404（且**零会话**）：只读路由不得替调用方触发设备取数")
    fun noReportYields404AndNeverTouchesDevices(
        @TempDir dir: Path,
    ) {
        val (runtime, sessions) = assembleWithWeb(dir)
        runtime.use {
            val token = tokenOf(runtime.config.web.authFile, "human")
            val res = get(runtime.webApi!!.port, WebApiRoutes.PATH_INSPECTION_REPORT, token)

            assertEquals(404, res.statusCode(), "没有报告时必须是 404：${res.body()}")
            assertTrue(res.body().contains("no_report"), res.body())
            assertTrue(
                res.body().contains("不会") && res.body().contains("触发巡检"),
                "响应要说清'HTTP 面不会替你触发巡检'：${res.body()}",
            )
            assertEquals(0, sessions.get(), "★ 只读路由绝不能建会话（建会话就有触发巡检的可能）")
        }
    }

    @Test
    @DisplayName("★★ 报告入内存后：200 + JSON 含设备/结论/未跑项，且仍然零会话")
    fun publishedReportIsServedAsJson(
        @TempDir dir: Path,
    ) {
        val (runtime, sessions) = assembleWithWeb(dir)
        runtime.use {
            // 模拟一次 `check run` 的产出（本测试只关心"存进去之后能不能读出来"）
            runtime.reportHub.put(report("OXC-1"))
            val token = tokenOf(runtime.config.web.authFile, "human")
            val res = get(runtime.webApi!!.port, WebApiRoutes.PATH_INSPECTION_REPORT, token)

            assertEquals(200, res.statusCode(), res.body())
            val body = res.body()
            assertTrue(body.contains("\"device\":\"OXC-1\""), body)
            assertTrue(body.contains("\"checkId\":\"3\""), body)
            assertTrue(body.contains("PORT-1-1-9"), body)
            assertTrue(body.contains("\"status\":\"FAIL\""), body)
            assertTrue(body.contains("\"reason\":\"DISABLED_BY_CONFIG\""), "未跑项也要给出来：$body")
            assertTrue(body.contains("\"fail\":1"), "汇总计数必须正确：$body")
            assertEquals(0, sessions.get(), "★ 读报告不得触碰会话")
        }
    }

    @Test
    @DisplayName("★★ 报告 JSON 带检查项**名称**（唯一来源 = CheckPlan 的 §2 表），与 notRun 的 reason")
    fun reportJsonCarriesCheckNames() {
        val dir = Files.createTempDirectory("oecm-webapi-name-")
        try {
            val (runtime, _) = assembleWithWeb(dir)
            runtime.use {
                runtime.reportHub.put(report("OXC-1"))
                val token = tokenOf(runtime.config.web.authFile, "human")
                val body = get(runtime.webApi!!.port, WebApiRoutes.PATH_INSPECTION_REPORT, token).body()

                // ★ 名称来自 CheckPlan.PLANNED（app 侧 §2 表），不是插件、不是前端另存一份
                val expectedName = CheckPlan.PLANNED.single { it.id == "3" }.name
                assertTrue(
                    body.contains("\"name\":\"" + expectedName.replace("\"", "\\\"") + "\""),
                    "报告项必须带 §2 的名称（面板不该只显示'检查项 3'）：$body",
                )
                // 未跑项也带名称与原因
                assertTrue(body.contains("\"checkId\":\"8\""), body)
                assertTrue(
                    body.contains("\"reason\":\"DISABLED_BY_CONFIG\""),
                    "notRun 要给出机器可判的 reason：$body",
                )
            }
        } finally {
            CheckFixtures.deleteTree(dir)
        }
    }

    @Test
    @DisplayName("★★ notRun 的口径与责任人**作为数据**给出（唯一来源 = engine 的 NotRunReason 字段）")
    fun notRunCarriesMeaningAndOwner() {
        val dir = Files.createTempDirectory("oecm-webapi-notrun-")
        try {
            val (runtime, _) = assembleWithWeb(dir)
            runtime.use {
                runtime.reportHub.put(report("OXC-1"))
                val token = tokenOf(runtime.config.web.authFile, "human")
                val body = get(runtime.webApi!!.port, WebApiRoutes.PATH_INSPECTION_REPORT, token).body()

                val reason = InspectionReport.NotRunReason.DISABLED_BY_CONFIG
                // ⚠️ 断言的是"API 给出的就是枚举里的那份文本"（同一个事实来源），
                //    而不是"API 里有一段看着像口径的话"——后者会在枚举改动后静默漂移。
                assertTrue(body.contains("\"meaning\":\"" + esc(reason.meaning) + "\""), "缺少 meaning：$body")
                assertTrue(body.contains("\"owner\":\"" + esc(reason.owner) + "\""), "缺少 owner：$body")
                assertTrue(reason.meaning.isNotBlank() && reason.owner.isNotBlank(), "四类的口径与责任人不得为空")
            }
        } finally {
            CheckFixtures.deleteTree(dir)
        }
    }

    @Test
    @DisplayName("★ 名称查不到时落成 JSON null（**不要**回退成用 id 拼一个名字）")
    fun unknownCheckIdYieldsNullName() {
        assertNull(WebApiRoutes.nameOfCheck("99"), "计划表里没有的 id ⇒ null")
        assertEquals(CheckPlan.PLANNED.single { it.id == "7" }.name, WebApiRoutes.nameOfCheck("7"))

        val stored = ReportHub.Stored(report().copy(reports = listOf(Report("99", emptyList()))), Instant.now())
        val json = WebApiRoutes.renderReportJson(stored)
        assertTrue(json.contains("\"name\":null"), "未知 checkId 的名称必须是 null：$json")
    }

    @Test
    @DisplayName("★ 按设备取报告：`?device=` 命中/未命中分别是 200 与 404（且提示已知设备）")
    fun reportByDevice(
        @TempDir dir: Path,
    ) {
        val (runtime, sessions) = assembleWithWeb(dir)
        runtime.use {
            runtime.reportHub.put(report("OXC-1"))
            val token = tokenOf(runtime.config.web.authFile, "human")
            val port = runtime.webApi!!.port

            val hit = get(port, "${WebApiRoutes.PATH_INSPECTION_REPORT}?device=OXC-1", token)
            assertEquals(200, hit.statusCode(), hit.body())
            assertTrue(hit.body().contains("OXC-1"))

            val miss = get(port, "${WebApiRoutes.PATH_INSPECTION_REPORT}?device=OXC-9", token)
            assertEquals(404, miss.statusCode())
            assertTrue(miss.body().contains("OXC-1"), "404 里要给出已知设备，运维才知道该查什么：${miss.body()}")
            assertEquals(0, sessions.get())
        }
    }

    // ========================================================================
    // 二·b、按设备取报告（契约名 `?id=`）
    //
    // ⚠️ 既有 `?device=`（上面的用例）**保留**：它是已发布面板/脚本在用的旧别名。
    //    本节钉的是新契约名 `?id=`，以及"不带 id 时行为不变"这条回归边界。
    // ========================================================================

    @Test
    @DisplayName("★ `?id=` 命中：200，body 里的设备就是请求的那台（不是碰巧最近一份）")
    fun reportByIdReturnsRequestedDeviceEvenIfAnotherIsNewer(
        @TempDir dir: Path,
    ) {
        val (runtime, sessions) = assembleWithWeb(dir)
        runtime.use {
            runtime.reportHub.put(report("OXC-A"))
            runtime.reportHub.put(report("OXC-B")) // B 是最近收到的一份
            val token = tokenOf(runtime.config.web.authFile, "human")
            val port = runtime.webApi!!.port

            val res = get(port, "${WebApiRoutes.PATH_INSPECTION_REPORT}?id=OXC-A", token)
            assertEquals(200, res.statusCode(), res.body())
            assertTrue(
                res.body().contains("\"device\":\"OXC-A\""),
                "body 里的设备必须是被请求的那台（不是最近一份）：${res.body()}",
            )
            assertFalse(
                res.body().contains("\"device\":\"OXC-B\""),
                "按设备取报告不得把最近一份塞进来：${res.body()}",
            )

            // ★ 旧别名仍然可用；两个都给时 `id` 优先（否则"迁移期"会变成随实现碰运气）。
            val both = get(port, "${WebApiRoutes.PATH_INSPECTION_REPORT}?id=OXC-A&device=OXC-B", token)
            assertEquals(200, both.statusCode(), both.body())
            assertTrue(both.body().contains("\"device\":\"OXC-A\""), "`id` 必须优先于旧别名：${both.body()}")

            assertEquals(0, sessions.get(), "按设备读报告同样不得建会话")
        }
    }

    @Test
    @DisplayName("★ `?id=` 设备没有报告 ⇒ 404 + **既有的** `no_report` code（不新造错误码）")
    fun reportByIdWithNoStoredReportIs404NoReport(
        @TempDir dir: Path,
    ) {
        val (runtime, sessions) = assembleWithWeb(dir)
        runtime.use {
            runtime.reportHub.put(report("OXC-1"))
            val token = tokenOf(runtime.config.web.authFile, "human")
            val port = runtime.webApi!!.port

            val miss = get(port, "${WebApiRoutes.PATH_INSPECTION_REPORT}?id=OXC-9", token)
            assertEquals(404, miss.statusCode(), miss.body())
            assertTrue(
                miss.body().contains("\"error\":\"no_report\""),
                "必须复用既有的 no_report code（不是新错误码）：${miss.body()}",
            )
            assertTrue(miss.body().contains("OXC-9"), "说清是哪台设备没有报告：${miss.body()}")
            assertTrue(miss.body().contains("OXC-1"), "列出已知设备，运维才知道该查什么：${miss.body()}")
            assertEquals(0, sessions.get())
        }
    }

    @Test
    @DisplayName("★ 不带 `?id=` ⇒ 仍是最近收到的那份（既有行为逐字不变，防静默回归）")
    fun reportWithoutIdStillServesLatestReport(
        @TempDir dir: Path,
    ) {
        val (runtime, sessions) = assembleWithWeb(dir)
        runtime.use {
            runtime.reportHub.put(report("OXC-A"))
            runtime.reportHub.put(report("OXC-B")) // 最近一份
            val token = tokenOf(runtime.config.web.authFile, "human")
            val port = runtime.webApi!!.port

            val bare = get(port, WebApiRoutes.PATH_INSPECTION_REPORT, token)
            assertEquals(200, bare.statusCode(), bare.body())
            assertTrue(bare.body().contains("\"device\":\"OXC-B\""), "不带 id 必须给最近收到的那份：${bare.body()}")

            // ★ 与既有渲染器**逐字**一致：不带 id 的那条路没有被"按设备"的过滤逻辑改写。
            assertEquals(
                WebApiRoutes.renderReportJson(runtime.reportHub.latest()!!),
                bare.body(),
                "不带 id 的响应必须仍由既有渲染路径产生（字段/顺序/形状都不变）",
            )
            // 既有期望的字段一个都不能少（与上面 publishedReportIsServedAsJson 同一组事实）。
            assertTrue(bare.body().contains("\"checkId\":\"3\""), bare.body())
            assertTrue(bare.body().contains("\"status\":\"FAIL\""), bare.body())
            assertTrue(bare.body().contains("\"reason\":\"DISABLED_BY_CONFIG\""), bare.body())
            assertTrue(bare.body().contains("\"fail\":1"), bare.body())

            // 同一台设备：带 id 与不带 id 的响应必须相同（证明两条路复用同一个渲染/数据形状）。
            val byId = get(port, "${WebApiRoutes.PATH_INSPECTION_REPORT}?id=OXC-B", token)
            assertEquals(bare.body(), byId.body(), "`?id=<最近那台>` 应与不带 id 的响应相同")
            assertEquals(0, sessions.get())
        }
    }

    @Test
    @DisplayName("★ `?id=` 也要求 inspection.read：缺能力 ⇒ 与既有路由**逐字相同**的 403")
    fun reportByIdRequiresTheSameCapability(
        @TempDir dir: Path,
    ) {
        writeNarrowedAuthFile(dir)
        val (runtime, sessions) = assembleWithWeb(dir)
        runtime.use {
            runtime.reportHub.put(report("OXC-1")) // 报告存在：证明 403 是能力闸，不是"没有报告"
            val port = runtime.webApi!!.port
            val narrow = "tok-readonly-0123456789"

            val bare = get(port, WebApiRoutes.PATH_INSPECTION_REPORT, narrow)
            val byId = get(port, "${WebApiRoutes.PATH_INSPECTION_REPORT}?id=OXC-1", narrow)

            assertEquals(403, bare.statusCode(), bare.body())
            assertEquals(403, byId.statusCode(), byId.body())
            assertEquals(
                bare.body(),
                byId.body(),
                "按设备取报告必须复用同一条能力拒绝（同一个 code/required/source，不是另一套 body）",
            )
            assertTrue(byId.body().contains("missing_capability"), byId.body())
            assertTrue(byId.body().contains("inspection.read"), "要点明缺哪个能力：${byId.body()}")
            assertEquals(0, sessions.get())

            // ★ 反向对照：普通 3 列令牌（取来源上限）照旧能按设备读，403 不是"新路径一律拒"。
            val normal = tokenOf(runtime.config.web.authFile, "human")
            val ok = get(port, "${WebApiRoutes.PATH_INSPECTION_REPORT}?id=OXC-1", normal)
            assertEquals(200, ok.statusCode(), ok.body())
        }
    }

    @Test
    @DisplayName("★★ 两台设备各自的报告：`?id=` 各取各的（这就是本次改动的目的）")
    fun twoDevicesGetTheirOwnReports(
        @TempDir dir: Path,
    ) {
        val (runtime, sessions) = assembleWithWeb(dir)
        runtime.use {
            val first = report("OXC-A")
            val second = report("OXC-B").copy(startedAt = Instant.parse("2024-06-02T00:00:00Z"))
            runtime.reportHub.put(first)
            runtime.reportHub.put(second)
            val token = tokenOf(runtime.config.web.authFile, "human")
            val port = runtime.webApi!!.port

            val a = get(port, "${WebApiRoutes.PATH_INSPECTION_REPORT}?id=OXC-A", token)
            val b = get(port, "${WebApiRoutes.PATH_INSPECTION_REPORT}?id=OXC-B", token)

            assertEquals(200, a.statusCode(), a.body())
            assertEquals(200, b.statusCode(), b.body())
            // 设备身份 + 该份报告自己的 startedAt：只断言状态码会把"两台都拿到同一份"放过去。
            assertTrue(a.body().contains("\"device\":\"OXC-A\""), a.body())
            assertTrue(a.body().contains("\"startedAt\":\"2024-06-01T00:00:00Z\""), a.body())
            assertFalse(a.body().contains("OXC-B"), "A 的响应不得混入 B 的内容：${a.body()}")
            assertTrue(b.body().contains("\"device\":\"OXC-B\""), b.body())
            assertTrue(b.body().contains("\"startedAt\":\"2024-06-02T00:00:00Z\""), b.body())
            assertFalse(b.body().contains("OXC-A"), "B 的响应不得混入 A 的内容：${b.body()}")
            assertTrue(a.body() != b.body(), "两台设备的报告必须不同（否则这条用例没有区分力）")
            assertEquals(0, sessions.get())
        }
    }

    @Test
    @DisplayName("★ 幂等：同一请求打两次结果一致（只读路由不得有副作用）")
    fun routeIsIdempotent(
        @TempDir dir: Path,
    ) {
        val (runtime, sessions) = assembleWithWeb(dir)
        runtime.use {
            runtime.reportHub.put(report())
            val token = tokenOf(runtime.config.web.authFile, "human")
            val port = runtime.webApi!!.port

            val first = get(port, WebApiRoutes.PATH_INSPECTION_REPORT, token)
            val second = get(port, WebApiRoutes.PATH_INSPECTION_REPORT, token)

            assertEquals(200, first.statusCode())
            assertEquals(
                first.body().replace("\"receivedAt\":\"[^\"]*\"".toRegex(), "\"receivedAt\":\"X\""),
                second.body().replace("\"receivedAt\":\"[^\"]*\"".toRegex(), "\"receivedAt\":\"X\""),
                "两次响应除接收时刻外必须一致（幂等）",
            )
            assertEquals(0, sessions.get())
        }
    }

    // ========================================================================
    // 三、失败响亮
    // ========================================================================

    @Test
    @DisplayName("★ 端口被占用 ⇒ assemble 抛（不换端口、不返回'看起来装好了'的 runtime）")
    fun portInUseFailsAssembly(
        @TempDir dir: Path,
    ) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { occupied ->
            val cfg =
                properties(
                    dir,
                    listOf(
                        "oecm.web.enabled=true",
                        "oecm.web.port=${occupied.localPort}",
                        "oecm.web.authFile=${dir.resolve("api-auth.tsv").asPropsValue()}",
                    ),
                )
            val config = AppConfigLoader.load(configPath = cfg, env = emptyMap())

            val thrown =
                assertThrows(WebServerStartupException::class.java) {
                    AppRuntime.assemble(config, AssemblyOverrides(startWatcher = false, env = emptyMap()))
                }
            assertTrue(thrown.message!!.contains("无法绑定"), thrown.message!!)
        }
    }

    @Test
    @DisplayName("★ 令牌文件：首次装配生成 0600 两条（人/Agent），且**只在文件里**（日志不回显）")
    fun tokenFileIsGeneratedWithStrictPermissions(
        @TempDir dir: Path,
    ) {
        val (runtime, _) = assembleWithWeb(dir)
        runtime.use {
            val authFile = runtime.config.web.authFile
            assertTrue(Files.exists(authFile), "首次装配必须生成令牌文件")
            assertEquals(
                "rw-------",
                java.nio.file.attribute.PosixFilePermissions
                    .toString(Files.getPosixFilePermissions(authFile)),
                "令牌文件必须是 0600",
            )
            val human = tokenOf(authFile, "human")
            val agent = tokenOf(authFile, "agent")
            assertTrue(human.length >= 16 && agent.length >= 16)
            assertFalse(human == agent, "人与 Agent 必须是**两条不同**的令牌（来源才可判定）")

            // 两条令牌都能用，且来源不同（来源由令牌在服务端判定）
            runtime.reportHub.put(report())
            val port = runtime.webApi!!.port
            assertEquals(200, get(port, WebApiRoutes.PATH_INSPECTION_REPORT, human).statusCode())
            assertEquals(200, get(port, WebApiRoutes.PATH_INSPECTION_REPORT, agent).statusCode())
            assertEquals(401, get(port, WebApiRoutes.PATH_INSPECTION_REPORT, "not-a-real-token-000000").statusCode())
        }
    }

    @Test
    @DisplayName("★ 配置校验：端口越界 / 布尔值含糊 ⇒ 配置期报错（不拖到绑定那一刻）")
    fun configValidation(
        @TempDir dir: Path,
    ) {
        val badPort = properties(dir, listOf("oecm.web.enabled=true", "oecm.web.port=70000"))
        val portError =
            assertThrows(ConfigException::class.java) {
                AppConfigLoader.load(configPath = badPort, env = emptyMap())
            }
        assertTrue(portError.message!!.contains("65535"), portError.message!!)

        val badBool = properties(dir, listOf("oecm.web.enabled=yes"))
        val boolError =
            assertThrows(ConfigException::class.java) {
                AppConfigLoader.load(configPath = badBool, env = emptyMap())
            }
        assertTrue(boolError.message!!.contains("true/false"), boolError.message!!)
    }

    // ========================================================================
    // 四、只读面的边界（本笔不放开写路径）
    // ========================================================================

    @Test
    @DisplayName("★★ 只读路径仍然拒绝一切写方法（POST/PUT/DELETE/PATCH 全部 405）")
    fun noWriteRoutesAreRegistered(
        @TempDir dir: Path,
    ) {
        // ⚠️⚠️ 这条验收**变过**（t64 触发路径落地），不是被删掉：
        //   原来那句结论是"装配出来的面里**不存在任何写路径**"——那在 t64 之前是对的，
        //   因为当时根本没有写路由（用户裁定"Agent 可写但每次需审批"，而审批链尚未落地）。
        //   ⚠️ 「非 GET 恰好是白名单里那些」这条【负命题】由 InspectionTriggerTest 用
        //   WebServer.registered() 只读接缝独立钉住（t66）；
        //   本用例只负责另一半：**只读路径**仍然拒绝一切写方法。两者分工，别在这里重复。
        //   （人的直接触发；它要求 `inspection.trigger` 能力 ⇒ agent 令牌必 403）。
        //   故这里改成"**只读路径**仍然拒绝写方法"，而"那条写路由存在且要求能力"
        //   由 `InspectionTriggerTest` 正向钉住（否则本用例会变成一句空洞的假话）。
        val (runtime, sessions) = assembleWithWeb(dir)
        runtime.use {
            val token = tokenOf(runtime.config.web.authFile, "human")
            val port = runtime.webApi!!.port
            val client = HttpClient.newHttpClient()

            for (method in listOf("POST", "PUT", "DELETE", "PATCH")) {
                val builder =
                    HttpRequest
                        .newBuilder(URI("http://127.0.0.1:$port${WebApiRoutes.PATH_INSPECTION_REPORT}"))
                        .header("Authorization", "Bearer $token")
                val req =
                    when (method) {
                        "POST" -> builder.POST(HttpRequest.BodyPublishers.ofString("{}")).build()
                        "PUT" -> builder.PUT(HttpRequest.BodyPublishers.ofString("{}")).build()
                        "DELETE" -> builder.DELETE().build()
                        else -> builder.method("PATCH", HttpRequest.BodyPublishers.ofString("{}")).build()
                    }
                val res = client.send(req, HttpResponse.BodyHandlers.ofString())
                assertEquals(405, res.statusCode(), "$method 不得被接受（本笔只有只读路由）")
            }
            assertEquals(0, sessions.get(), "只读路径上的任何写法都不得触碰设备会话")

            // ★ 正向证据：触发路由**确已注册**（人令牌不是 405）——
            //   证明上面的 405 不是「路由全都没注册」造成的，
            //   而 agent 令牌在它上面是 403（能力维度），两者一起才构成"只有这一条写路由"。
            val trigger =
                HttpRequest
                    .newBuilder(
                        URI("http://127.0.0.1:$port${InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS}"),
                    ).header("Authorization", "Bearer $token")
                    .POST(HttpRequest.BodyPublishers.ofString("""{"device":"whatever"}"""))
                    .build()
            val triggerRes = client.send(trigger, HttpResponse.BodyHandlers.ofString())
            assertTrue(
                triggerRes.statusCode() != 405,
                "触发路由必须已注册（405 = 路由不存在）：${triggerRes.statusCode()}",
            )
        }
    }

    // ========================================================================
    // 五、报告存放点自身的语义
    // ========================================================================

    @Test
    @DisplayName("ReportHub：按**收到时刻**定'最近一次'（不是报告的 startedAt）")
    fun hubLatestFollowsReceiptOrder() {
        val hub = ReportHub()
        val older = report("A").copy(startedAt = Instant.parse("2024-06-01T10:00:00Z"))
        val newer = report("B").copy(startedAt = Instant.parse("2024-06-01T09:00:00Z"))

        hub.put(older)
        hub.put(newer)

        assertEquals(
            "B",
            hub
                .latest()!!
                .report.device.opaqueId,
            "最近一次按收到顺序，与报告自己的时刻无关",
        )
        assertEquals(
            "A",
            hub
                .byDevice("A")!!
                .report.device.opaqueId,
        )
        assertEquals(2, hub.deviceCount())
        assertEquals(listOf("A", "B"), hub.deviceIds())
    }

    @Test
    @DisplayName("ReportHub：空时 latest 为 null（路由据此答 404，而不是 200+空报告）")
    fun hubIsEmptyInitially() {
        assertNull(ReportHub().latest())
        assertNull(ReportHub().byDevice("X"))
        assertEquals(0, ReportHub().deviceCount())
    }

    @Test
    @DisplayName("JSON 渲染：null 落成 JSON 的 null（不是空串），且转义正确")
    fun jsonRenderingEscapesAndKeepsNulls() {
        val stored =
            ReportHub.Stored(
                report().copy(
                    reports =
                        listOf(
                            Report("3", listOf(CheckResult("3", "PORT\"X\\1\n", CheckStatus.DATA_MISSING))),
                        ),
                ),
                Instant.parse("2024-06-01T00:00:01Z"),
            )
        val json = WebApiRoutes.renderReportJson(stored)

        assertTrue(json.contains("\"expected\":null"), "null 必须是 JSON null：$json")
        assertTrue(json.contains("PORT\\\"X\\\\1\\n"), "引号/反斜杠/换行必须被转义：$json")
    }
}
