/*
 * OECM — app
 * 只读查询命令：`oecm api <path>` / `oecm devices list`
 *
 * ============================================================================
 * 【这个命令为什么存在】
 *
 *   交付包里的 DSH 是 OSS 版（无 MCP、不能注册原生工具），所以"让对话能查设备状态"
 *   唯一可行的路子是：给模型一个**只读**的命令，让它拿到真实 JSON，再由 skill 教它怎么读。
 *
 *   ⇒ 它的读者是**模型**（和写脚本的人），不是运维点按钮。
 *
 * ============================================================================
 * 【★★ 只读是硬约束，不是"默认值"】
 *
 *   本命令**没有** `--method` / `--data` / `-X` 这类参数，也**不会**接受它们（给了一律
 *   参数错误、退出码 2）。请求在这一层就被固定成 GET：
 *
 *     · 为什么要这么绝：模型会照着"灵活的工具"用法去试 `--method=POST`。若我们留着
 *       这个口子，某天它会在 `sentry/start` 上"试一下" —— 那是**给设备下发写操作**。
 *     · 纵深防御：即便它拿到的是 human 令牌（能力全开），本命令也写不了——
 *       因为**根本没有发写请求的代码路径**。
 *
 * ============================================================================
 * 【令牌怎么选：优先 agent，退 human 并警告】
 *
 *   令牌文件每行 `<令牌> <用户 id> <来源 human|agent> [能力…]`（见 `ApiTokens`）。
 *   · 有 `agent` 行 ⇒ 用它：机器身份，能力上限天然只有读 + 申请（写不了）。
 *   · 只有 `human` 行 ⇒ 用它，但**在 stderr 明确警告**：这条令牌能写设备，
 *     只是本命令不发写请求。把"我们借了人令牌"这件事说出来，别让它变成默认的悄悄话。
 *
 * ============================================================================
 * 【查询命令**不需要完整配置**：没有 `--config` 也能查】
 *
 *   `serve` / `check run` / `plugins` 都需要完整配置（插件库、凭据库、设备表……），
 *   而本命令只用到两个键：`oecm.web.port` 与 `oecm.web.authFile`。
 *   为了"临时查一下"和"对话里查一下"不必先找配置文件，这里有一套**查询默认值**：
 *
 *     · port     = 3921（本仓 `oecm.web.port` 的常用值；见 [DEFAULT_PORT]）
 *     · authFile = <cwd>/.dsh-home/oecm-api-auth.tsv，找不到再试 ~/.dsh-home/…
 *
 *   ⚠️ 这套默认值**只属于查询命令**（见 [resolveTarget] 的唯一出口）。
 *      仓库类命令的纪律一个字没动：没有配置文件时它们照样"响亮失败"，
 *      绝不退回 cwd 去决定插件库/凭据库在哪（那是安全问题，不只是卫生问题）。
 *   ⚠️ 实际用的 port / authFile **打到 stderr**（一行）：排查时第一眼要能看到
 *      "它到底连的是谁、读的是哪份令牌"，而 stdout 只放数据。
 *
 * ============================================================================
 * 【输出：`--json` 原样，非 `--json` 人读摘要】
 *
 *   `--json` 必须**一个字节都不改**：模型/脚本要按服务端真实形状解析；
 *   我们这边重排、裁剪、补字段，都会让"模型看到的东西"与"接口真实返回"分叉。
 * ============================================================================
 */
package com.oecm.app

import java.net.ConnectException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/** `oecm api` / `oecm devices list` 的实现（**只读**；见文件头）。 */
internal object ApiQueryCommand {
    /** 成功（含"没有报告"这种**有效答案**）。 */
    const val EXIT_OK: Int = 0

    /** 参数错（路径不是 `/...`、给了 `--method`/`--data`、令牌文件读不出）。 */
    const val EXIT_USAGE: Int = 2

    /** 连不上服务端（连接被拒 / 超时）——运维该去看后端是否在跑。 */
    const val EXIT_UNREACHABLE: Int = 7

    /** 单次请求超时：只读查询不该挂住（后端在本机，5s 足够）。 */
    private val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(10)

    /**
     * **查询默认端口**：没有配置文件时连这个口。
     *
     * 依据：本仓开发/现场都用 `oecm.web.port=3921`（见 `docs/API-接口文档.md` 与运维手册）。
     * ⚠️ 只在**没有** `--config`/`OECM_CONFIG` 时生效；配了就以配置里的为准。
     */
    const val DEFAULT_PORT: Int = 3921

    /** 查询默认令牌文件的**相对**部分（依次相对 cwd、用户主目录）。 */
    private val DEFAULT_AUTH_RELATIVE: Path = Path.of(".dsh-home", "oecm-api-auth.tsv")

    /**
     * 一次查询要连哪儿、读哪份令牌。
     *
     * @param origin 人话来源（"配置文件 / 查询默认值"），只进 stderr 那一行
     */
    internal data class QueryTarget(
        val port: Int,
        val authFile: Path,
        val origin: String,
    )

    /**
     * 解析查询目标（**唯一的默认值出口**）。
     *
     * 查找顺序（authFile）：
     *   ① 有配置 ⇒ 用配置里的 `oecm.web.authFile`（原样）；
     *   ② 没有配置 ⇒ `<cwd>/.dsh-home/oecm-api-auth.tsv`；
     *   ③ 它不存在 ⇒ `~/.dsh-home/oecm-api-auth.tsv`；
     *   ④ 两个都没有 ⇒ 仍返回 ②（让后面的"令牌文件不存在"报错指到一个**具体**路径）。
     */
    internal fun resolveTarget(
        config: AppConfig?,
        cwd: Path = Path.of("").toAbsolutePath(),
        home: Path = Path.of(System.getProperty("user.home", ".")),
        defaultPort: Int = DEFAULT_PORT,
    ): QueryTarget {
        if (config != null) {
            return QueryTarget(config.web.port, config.web.authFile, "配置文件")
        }
        val inCwd = cwd.resolve(DEFAULT_AUTH_RELATIVE)
        val inHome = home.resolve(DEFAULT_AUTH_RELATIVE)
        val authFile =
            when {
                Files.isRegularFile(inCwd) -> inCwd
                Files.isRegularFile(inHome) -> inHome
                else -> inCwd
            }
        return QueryTarget(defaultPort, authFile, "查询默认值")
    }

    /** 一条令牌（只保留定位与来源，令牌本体不进日志/输出）。 */
    internal data class TokenChoice(
        val token: String,
        val userId: String,
        val source: String,
    )

    // ========================================================================
    // 入口
    // ========================================================================

    /**
     * 打一条 GET 并输出。
     *
     * @param path 形如 `/api/devices`（必须以 `/` 开头；不接受完整 URL —— 那会把令牌带去别的主机）
     * @param json true = 原样打印服务端 JSON；false = 人读摘要（不认识的路由退化为原样打印）
     */
    fun run(
        path: String,
        config: AppConfig?,
        json: Boolean,
        out: (String) -> Unit,
        err: (String) -> Unit,
        /** 仅供测试注入：cwd / 主目录 / 默认端口。生产用缺省值。 */
        cwd: Path = Path.of("").toAbsolutePath(),
        home: Path = Path.of(System.getProperty("user.home", ".")),
        defaultPort: Int = DEFAULT_PORT,
    ): Int {
        validatePath(path)?.let { problem ->
            err("参数错误：$problem")
            err("用法：oecm api <path> [--json]   例：oecm api /api/devices --json")
            return EXIT_USAGE
        }
        val target = resolveTarget(config, cwd, home, defaultPort)
        // ⚠️ 这一行只进 stderr：排查时第一眼要能看到"连的是谁、读的哪份令牌"，但 stdout 只放数据。
        err("查询目标：http://127.0.0.1:${target.port}（令牌文件 ${target.authFile}；来源：${target.origin}）")
        val choice =
            try {
                chooseToken(target.authFile)
            } catch (e: IllegalStateException) {
                err("参数错误：${e.message}")
                return EXIT_USAGE
            }
        if (choice.source != "agent") {
            err(
                "⚠️ 令牌文件里没有 agent 行，本次用的是 human 令牌（${choice.userId}）：" +
                    "这条令牌能写设备，而本命令只会发 GET。建议在令牌文件里加一条 agent 令牌。",
            )
        }

        val url = "http://127.0.0.1:${target.port}$path"
        val request =
            HttpRequest
                .newBuilder(URI.create(url))
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer ${choice.token}")
                .header("Accept", "application/json")
                .GET()
                .build()

        val response =
            try {
                HttpClient
                    .newBuilder()
                    .connectTimeout(REQUEST_TIMEOUT)
                    .build()
                    .send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            } catch (e: ConnectException) {
                err("连不上 OECM（127.0.0.1:${target.port}）：后端没在跑，或 ${ConfigKeys.WEB_ENABLED}=false。")
                err("处置：① 先起服务（oecm serve …）；② 或用 --config=<文件>/OECM_CONFIG 指定要连哪份配置。")
                return EXIT_UNREACHABLE
            } catch (e: java.io.IOException) {
                err("请求失败（127.0.0.1:${target.port}）：${e.javaClass.simpleName}: ${e.message}")
                err("处置：确认后端在跑、端口对得上（${ConfigKeys.WEB_PORT}）。")
                return EXIT_UNREACHABLE
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                err("请求被中断")
                return EXIT_UNREACHABLE
            }

        val body = response.body()
        return when (val status = response.statusCode()) {
            200 -> {
                if (json) out(body) else out(humanSummary(path, body) ?: body)
                EXIT_OK
            }
            // ★ 404 里有一种是**有效答案**：`no_report` = 这台设备本次启动以来还没跑过巡检。
            //   把它当失败退出会让模型以为"命令坏了"，从而去编一个结论。
            404 -> {
                out(body) // 原样保留服务端 JSON（模型要能读到 error/message）
                if (body.contains(NO_REPORT)) {
                    out("（说明：该设备本次启动以来还没跑过巡检 —— 这是一个有效答案，不是错误。）")
                    EXIT_OK
                } else {
                    err("没找到：HTTP 404（$path）—— 多半是设备 id 打错，见 oecm devices list --json")
                    1
                }
            }
            401 -> {
                out(body)
                err("令牌无效或缺失（HTTP 401）：令牌文件 ${target.authFile.toAbsolutePath()} 里的值可能已过期。")
                1
            }
            403 -> {
                out(body)
                err("令牌没有这项能力（HTTP 403）：本命令只会读，看响应里的 required 字段。")
                1
            }
            else -> {
                out(body)
                err("HTTP $status（$path）")
                1
            }
        }
    }

    // ========================================================================
    // 参数 / 令牌 / 摘要
    // ========================================================================

    /**
     * 路径校验（**安全边界**，不是格式检查）。
     *
     * ⚠️ 必须挡掉两类：
     *   ① 完整 URL / 主机名 —— 否则令牌会被发到别的主机（`oecm api http://evil/api/x`）；
     *   ② 带空白/换行的路径 —— 请求行注入（后端虽是本机，但这条命令会被模型拼参数）。
     */
    internal fun validatePath(path: String): String? =
        when {
            path.isBlank() -> "缺少路径（例：/api/devices）"
            !path.startsWith("/") -> "路径必须以 / 开头（这是本机路径，不是完整 URL）：原样收到 '$path'"
            path.startsWith("//") -> "路径不得以 // 开头（会被读成另一台主机）：'$path'"
            path.any { it.isWhitespace() || it.isISOControl() } -> "路径不得含空白或控制字符：'$path'"
            else -> null
        }

    /**
     * 从令牌文件挑一条：**优先 agent**，没有才退 human。
     *
     * ⚠️ 顺序是有意的：agent 令牌的能力上限只有读 + 申请（`ApiCapability.ceilingOf`），
     *    天然写不了设备。退到 human 时调用方**必须**在 stderr 说一声（见 [run]）。
     */
    internal fun chooseToken(authFile: Path): TokenChoice {
        if (!Files.exists(authFile)) {
            throw IllegalStateException(
                "令牌文件不存在：${authFile.toAbsolutePath()}。" +
                    "（后端首次启动会生成它；若后端还没起过，先起一次 oecm serve。）",
            )
        }
        val lines =
            try {
                Files.readAllLines(authFile, StandardCharsets.UTF_8)
            } catch (e: Exception) {
                throw IllegalStateException("令牌文件读不出来：${authFile.toAbsolutePath()}（${e.message}）")
            }
        val entries =
            lines
                .asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .mapNotNull { line ->
                    val parts = line.split(Regex("\\s+"))
                    if (parts.size < 3) null else TokenChoice(parts[0], parts[1], parts[2])
                }.toList()
        if (entries.isEmpty()) {
            throw IllegalStateException("令牌文件里没有任何有效令牌：${authFile.toAbsolutePath()}")
        }
        return entries.firstOrNull { it.source == SOURCE_AGENT }
            ?: entries.first { it.source == SOURCE_HUMAN }
    }

    /** `sentry.state` 这类 wire 名与后端的词汇表对齐。 */
    private const val SOURCE_AGENT: String = "agent"
    private const val SOURCE_HUMAN: String = "human"
    private const val NO_REPORT: String = "\"no_report\""

    /**
     * 人读摘要（只对**已知**路由；其他路由返回 null = 调用方原样打印）。
     *
     * ⚠️ 这里**不解析** JSON（本仓不引 JSON 库，且摘要只用到几个确定字段）：
     *    用最朴素的字符串扫描，读不出来就退化为原样打印——宁可少说，不要瞎说。
     */
    internal fun humanSummary(
        path: String,
        body: String,
    ): String? {
        val clean = path.substringBefore('?')
        return when {
            clean == "/api/devices" -> devicesSummary(body)
            clean == "/api/inspection-report" -> reportSummary(body)
            else -> null
        }
    }

    /** 设备清单摘要：id / host:port / 信任 / 凭据。 */
    private fun devicesSummary(body: String): String =
        buildString {
            val ids = Regex("\"id\":\"([^\"]+)\"").findAll(body).map { it.groupValues[1] }.toList()
            appendLine("纳管设备 ${ids.size} 台（来源：/api/devices）")
            ids.forEachIndexed { i, id ->
                // 每台设备的对象里字段顺序固定（见 DeviceAdminRoutes 的渲染）：
                //   id, host, port, trust, fingerprint, credential, createdBy, createdAt
                val seg = body.substringAfter("\"id\":\"$id\"", "")
                val host =
                    Regex("\"host\":\"([^\"]*)\"")
                        .find(seg)
                        ?.groupValues
                        ?.get(1)
                        .orEmpty()
                val port =
                    Regex("\"port\":\"([^\"]*)\"")
                        .find(seg)
                        ?.groupValues
                        ?.get(1)
                        .orEmpty()
                val trust =
                    Regex("\"trust\":\"([^\"]*)\"")
                        .find(seg)
                        ?.groupValues
                        ?.get(1)
                        .orEmpty()
                val cred =
                    Regex("\"credential\":\"([^\"]*)\"")
                        .find(seg)
                        ?.groupValues
                        ?.get(1)
                        .orEmpty()
                appendLine("  ${i + 1}. $id  $host:$port  信任=$trust  凭据=$cred")
            }
            append("提示：要报告就 oecm api \"/api/inspection-report?id=<设备id>\" --json")
        }

    /** 报告摘要：counts + 未跑项（不做结论，结论在 JSON 里）。 */
    private fun reportSummary(body: String): String =
        buildString {
            val device =
                Regex("\"device\":\"([^\"]*)\"")
                    .find(body)
                    ?.groupValues
                    ?.get(1)
                    .orEmpty()
            appendLine("巡检报告：设备 $device")
            val counts =
                Regex("\"counts\":\\{([^}]*)\\}")
                    .find(body)
                    ?.groupValues
                    ?.get(1)
                    .orEmpty()
            if (counts.isNotBlank()) {
                appendLine(
                    "  counts：" + counts.split(',').joinToString(" ") { it.trim().replace("\"", "") },
                )
            }
            val sentry =
                Regex("\"sentry\":\\{([^}]*)\\}")
                    .find(body)
                    ?.groupValues
                    ?.get(1)
                    .orEmpty()
            if (sentry.isNotBlank()) {
                appendLine("  sentry：" + sentry.split(',').joinToString(" ") { it.trim().replace("\"", "") })
            } else if (body.contains("\"sentry\":null")) {
                appendLine("  sentry：本轮没有下发记录")
            }
            val notRun =
                Regex("\"notRun\":\\[([^\\]]*)\\]")
                    .find(body)
                    ?.groupValues
                    ?.get(1)
                    .orEmpty()
            if (notRun.isBlank()) {
                appendLine("  未跑项：无")
            } else {
                val ids = Regex("\"checkId\":\"([^\"]*)\"").findAll(notRun).map { it.groupValues[1] }.toList()
                appendLine("  未跑项：${ids.joinToString(", ")}")
            }
            append("提示：完整结论在 --json 的 reports[].results[] 里（见 docs/API-接口文档.md）")
        }
}
