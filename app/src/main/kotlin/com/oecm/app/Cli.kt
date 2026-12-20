/*
 * OECM — app
 * 最简命令入口（§6.1 / §5.2）
 *
 * ⚠️ 【本文件的定位：解析参数，不做业务】
 *    app 层只把"用户敲了什么"翻译成一个 [Command]，不判断任何设备域语义。
 *    命令越少越好：Web（P6）之前，运维需要一个"能起来、能看插件、能无设备自证"的入口。
 *
 * ⚠️ 【为什么命令解析要与 main 分开】
 *    可断言。`main` 里塞满 when 分支的结果是"每次改参数都得人工敲一遍"——
 *    而这正是最容易退化的一类代码（参数名写错、默认值悄悄变）。
 *    解析器是纯函数（args + env → [Invocation]），所以它可以被单测钉住。
 */
package com.oecm.app

import java.nio.file.Path

/** 启动层支持的命令。刻意保持最小集合（不做 Web、不做交互式 shell）。 */
sealed interface Command {
    /** `plugins list` —— 列出已发现/已装载插件与状态（含 BLOCKED/DISABLED 的原因与来源 jar）。 */
    data object PluginsList : Command

    /**
     * `plugins install <jar>` —— 装载一个插件 jar。
     *
     * ⚠️ 存在的理由（Windows 运维）：正在运行的插件 jar 会被占用（JarFile 不带
     *    FILE_SHARE_DELETE），"拷进目录"这条路在 Windows 上可能根本走不通；
     *    而且它没有回执。这条命令给出明确的结果与退出码。
     */
    data class PluginsInstall(
        val jar: Path,
    ) : Command

    /** `plugins unload <id>` —— 卸载（§6.3 时序在加载器内完成）。 */
    data class PluginsUnload(
        val id: String,
    ) : Command

    /**
     * `plugins reload <id> [<新 jar>]` —— 重载；不传新 jar 则由加载器重读原路径。
     *
     * 这是"Windows 上换插件版本"的正解：先卸（关 ClassLoader）再指向新 jar 装载，
     * 而不是在进程外去覆盖一个被占用的文件。
     */
    data class PluginsReload(
        val id: String,
        val jar: Path? = null,
    ) : Command

    /**
     * `check run <设备id>` —— 真机路径的巡检：档案 → 准入 → 三次全量取数 → 跑计划内的 11 项（§2 的 12 项去掉产品方不做的 #12）→ 报告。
     *
     * @param deviceId 设备档案里的 id（`devices.<id>.*`）
     * @param mockDevice 演示用：进程内起 mock 设备并把档案地址指过去。
     *        ⚠️ 仅开发/验收；它会同时把信任锚换成显式逃生口（mock 的主机密钥每次都变）。
     */
    data class CheckRun(
        val deviceId: String,
        val mockDevice: Boolean = false,
    ) : Command

    /** `demo` —— 无设备端到端：进程内起 mock 设备，用真实传输层跑到报告。 */
    data object Demo : Command

    /** `config show` —— 打印生效配置与"待设备侧确认"的项（不含凭据）。 */
    data object ConfigShow : Command

    /**
     * `serve` —— 装配后常驻（插件目录监听 + 等待退出信号）。
     *
     * @param waitMillis 仅供测试/演练：有限等待，到点即优雅关闭（null = 等到信号）。
     * @param checkDeviceId 给出时：**启动后先跑一次**该设备的巡检，把报告放进 `ReportHub`，再进入常驻。
     *        不给 ⇒ 行为与从前**完全一致**（不预判调度设计：周期巡检是后续单独一笔）。
     *        ⚠️ 为什么必须是"启动时跑一次"而不是"HTTP 触发"：`t32` 刻意保证了
     *        "任何请求下会话工厂调用数恒为 0"（HTTP 面**不替你触发设备访问**）——
     *        那个保证不能被本笔偷偷开个口子。而常驻进程若拿不到报告，面板就永远是 NO_REPORT。
     * @param mockDevice 演示/开发：与 `check run --mock` 同义（**必须**配合 [checkDeviceId] 才有意义）。
     */
    data class Serve(
        val waitMillis: Long? = null,
        val checkDeviceId: String? = null,
        val mockDevice: Boolean = false,
    ) : Command

    /**
     * `api <path>` —— 对**本机**只读 HTTP 面发一条 GET，打印 JSON。
     *
     * ⚠️ **没有** method/body 参数：本命令只会发 GET（见 `ApiQueryCommand` 的文件头）。
     *    读者是包内 DSH 里的模型（OSS 版没有 MCP，只能靠命令拿真实数据）。
     *
     * @param path 以 `/` 开头的本机路径（`/api/devices`）
     * @param json true = 原样打印服务端 JSON；false = 人读摘要
     */
    data class Api(
        val path: String,
        val json: Boolean = false,
    ) : Command

    /** `devices list` —— `api /api/devices` 的便捷别名（人读摘要；`--json` 原样）。 */
    data class DevicesList(
        val json: Boolean = false,
    ) : Command

    /** `help` —— 用法。 */
    data object Help : Command
}

/** 一次调用：要么一个命令（附带解析出的全局选项），要么用法/错误。 */
sealed interface Invocation {
    /** @param configPath `--config=<path>` 指定的配置文件；null = 用默认查找规则。 */
    data class Run(
        val command: Command,
        val configPath: Path?,
    ) : Invocation

    /** 主动请求用法（`help` / `--help`）：退出码 0。 */
    data class Usage(
        val text: String,
    ) : Invocation

    /** 参数非法：退出码 2，并把用法打出来（运维不该去翻文档才知道怎么敲）。 */
    data class Invalid(
        val message: String,
    ) : Invocation
}

/** 命令行解析（纯函数，可单测）。 */
object Cli {
    fun usage(): String =
        """
        OECM 启动层 —— 装配核心五项并启动（不含业务逻辑）

        用法：oecm [--config=<文件>] <命令>

        命令：
          serve [--wait-millis=N] [--check=<设备id> [--mock]]
                                    装配后常驻：监听 plugins/，等待退出信号（默认命令）
                                    --check=<id> = 启动后先跑一次该设备的巡检并把报告留在内存里
                                    （HTTP 面只读它；不跑就没有报告可读）
          plugins list              列出已发现/已装载插件（状态/原因/来源 jar）与能力注册表
          plugins install <jar>     装载一个插件 jar
          plugins unload <id>       卸载插件（onStop → 回收受管资源 → onUnload → 关 ClassLoader）
          plugins reload <id> [jar] 重载插件；不给 jar 则重读原路径
          check run <设备id> [--mock]  对一台纳管设备跑计划内的 11 项巡检并打印报告
                                    （--mock = 进程内 mock 设备，仅开发/验收）
          demo                      无设备端到端：进程内 mock 设备 + 真实传输层 → 报告
          config show               打印生效配置（凭据永不打印，§9.2）
          api <path> [--json]       只读：对 http://127.0.0.1:<oecm.web.port><path> 发一条 GET
                                    并打印结果（--json = 原样 JSON；缺省 = 人读摘要）
                                    ⚠️ 本命令只发 GET：不接受写方法/请求体参数（给模型用）
          devices list [--json]     设备清单（= api /api/devices）；--json 原样
          help                      本用法

        退出码：
          0  成功
          1  装配失败（启动期异常）
          2  参数或配置错（缺参数、jar 不存在/不是 .jar、插件 id 打错）
          3  demo 的依赖未落地（mock-device / 传输层仍是 TODO 体时的兜底）
          4  插件操作被拒：Blocked（有活着的依赖方，先去卸它）或 Rejected（坏 jar / id 冲突，需人工修）
              ⇒ 4 与 2 的区别是「该改系统状态」还是「该改命令行」
          5  设备被拒接入（档案/§9.7 白名单/信任锚/凭据）—— 不是设备有问题，是配置或授权问题
          6  巡检跑完了，但报告里有 FAIL 结论（业务问题）
          7  取不到快照 ⇒ 无法产出结论（如交叉数据不可用；与"全绿"和"有 FAIL"都不同）
             api / devices list 也用它：连不上本机后端（连接被拒/超时）
          ⚠️ api 读报告时，no_report（该设备本次启动以来还没跑过巡检）不是失败：
             退出码 0，JSON 原样保留 —— "没有报告"是一个有效答案。

        全局选项：
          --config=<文件>           配置文件路径（键值形式，见 app/src/README.md）
                                    也可以用环境变量 OECM_CONFIG 指定

        说明：凭据不进配置文件、不进命令行（§9.2），只经环境变量或凭据库注入。
        """.trimIndent()

    /**
     * @param env 环境变量视图（注入以便测试；生产传 `System.getenv()`）。
     */
    fun parse(
        args: List<String>,
        env: Map<String, String> = emptyMap(),
    ): Invocation {
        val rest = ArrayList<String>()
        var configPath: Path? = env["OECM_CONFIG"]?.takeIf { it.isNotBlank() }?.let { Path.of(it) }

        var i = 0
        while (i < args.size) {
            val a = args[i]
            when {
                a == "--config" -> {
                    val v =
                        args.getOrNull(i + 1)
                            ?: return Invocation.Invalid("--config 需要一个文件路径")
                    configPath = Path.of(v)
                    i += 2
                }
                a.startsWith("--config=") -> {
                    configPath = Path.of(a.substringAfter('='))
                    i++
                }
                a == "--help" || a == "-h" -> return Invocation.Usage(usage())
                else -> {
                    // ⚠️ 非全局选项一律原样留给命令解析器：
                    //    否则 `serve --wait-millis=150` 会被当成"未知的全局选项"拒掉，
                    //    而真正的原因是解析器抢了子命令的参数（这类 bug 只在带参数的
                    //    子命令上出现，最容易被漏测）。
                    rest += a
                    i++
                }
            }
        }

        val command =
            when (rest.firstOrNull()) {
                null -> Command.Serve()
                "help" -> Command.Help
                "serve" -> {
                    val extra = rest.drop(1)
                    val waitRaw = extra.firstOrNull { it.startsWith("--wait-millis=") }
                    val wait: Long? =
                        if (waitRaw == null) {
                            null
                        } else {
                            waitRaw.substringAfter('=').toLongOrNull()
                                ?: return Invocation.Invalid("--wait-millis 需要一个整数（原样收到：$waitRaw）")
                        }
                    if (wait != null && wait < 0) return Invocation.Invalid("--wait-millis 不得为负：$wait")
                    val checkRaw = extra.firstOrNull { it.startsWith("--check=") }
                    val checkDeviceId = checkRaw?.substringAfter('=')?.trim()?.takeIf { it.isNotEmpty() }
                    if (checkRaw != null && checkDeviceId == null) {
                        return Invocation.Invalid("--check 需要一个设备 id（档案里的 id）：原样收到 '$checkRaw'")
                    }
                    val mock = extra.any { it == "--mock" }
                    if (mock && checkDeviceId == null) {
                        return Invocation.Invalid(
                            "--mock 只在给了 --check 时才有意义（serve 本身不访问设备）。" +
                                "若要演示巡检路径，请用：serve --check=<设备id> --mock",
                        )
                    }
                    val unknown =
                        extra.firstOrNull {
                            !it.startsWith("--wait-millis=") && !it.startsWith("--check=") && it != "--mock"
                        }
                    if (unknown != null) return Invocation.Invalid("serve 不认识参数：$unknown")
                    Command.Serve(wait, checkDeviceId, mock)
                }
                "plugins" -> parsePlugins(rest.drop(1)) ?: return Invocation.Invalid(pluginsUsageError(rest.drop(1)))
                "check" -> parseCheck(rest.drop(1)) ?: return Invocation.Invalid(checkUsageError(rest.drop(1)))
                "demo" -> {
                    val extra = rest.drop(1)
                    if (extra.isNotEmpty()) return Invocation.Invalid("demo 不接受参数：$extra")
                    Command.Demo
                }
                "config" -> {
                    if (rest.drop(1).firstOrNull() != "show") {
                        return Invocation.Invalid("config 只支持子命令 show")
                    }
                    Command.ConfigShow
                }
                "api" -> parseApi(rest.drop(1)) ?: return Invocation.Invalid(apiUsageError(rest.drop(1)))
                "devices" -> parseDevices(rest.drop(1)) ?: return Invocation.Invalid(devicesUsageError(rest.drop(1)))
                // ⚠️ 把"看起来像全局选项"的东西写到子命令**前面**是最常见的写反
                //    （`oecm --json api /api/devices`）：提示要直接说清该写到哪，
                //    而不是甩一句"未知命令：--json"。
                else -> return Invocation.Invalid(
                    if (rest.first().startsWith("-")) {
                        "全局选项只有 --config=<文件> 与 --help（原样收到：${rest.first()}）。" +
                            "子命令自己的选项要写在子命令之后，例如：" +
                            "oecm api /api/devices --json、oecm --config=app.properties api /api/devices"
                    } else {
                        "未知命令：${rest.first()}"
                    },
                )
            }
        return Invocation.Run(command, configPath)
    }

    /** `plugins` 的子命令解析。返回 null 表示参数不合法（调用方给具体提示 + 用法）。 */
    private fun parsePlugins(args: List<String>): Command? =
        when (args.firstOrNull()) {
            "list" -> if (args.size == 1) Command.PluginsList else null
            "install" -> if (args.size == 2) Command.PluginsInstall(Path.of(args[1])) else null
            "unload" ->
                if (args.size == 2) {
                    args[1].takeIf { it.isNotBlank() }?.let { Command.PluginsUnload(it) }
                } else {
                    null
                }
            "reload" ->
                when (args.size) {
                    2 -> Command.PluginsReload(args[1])
                    3 -> Command.PluginsReload(args[1], Path.of(args[2]))
                    else -> null
                }
            else -> null
        }

    /**
     * `api <path> [--json]` 的解析。
     *
     * ⚠️ 这里**主动**把 `--method` / `--data` / `-X` 认出来并拒绝（而不是让它们
     *    落进"未知参数"）：模型会照着 curl 的习惯去试，提示必须直接说清"本命令只读"。
     */
    private fun parseApi(args: List<String>): Command? {
        val json = args.any { it == "--json" }
        val rest = args.filterNot { it == "--json" }
        if (rest.any { it.startsWith("--method") || it.startsWith("--data") || it == "-X" || it.startsWith("-X") }) {
            return null
        }
        val path = rest.firstOrNull() ?: return null
        if (rest.size != 1) return null
        if (ApiQueryCommand.validatePath(path) != null) return null
        return Command.Api(path, json)
    }

    /** `devices list [--json]`。 */
    private fun parseDevices(args: List<String>): Command? {
        if (args.firstOrNull() != "list") return null
        val rest = args.drop(1)
        val unknown = rest.firstOrNull { it != "--json" }
        if (unknown != null) return null
        return Command.DevicesList(json = rest.any { it == "--json" })
    }

    /** `api` 的具体提示（把"只读"这件事说在前面）。 */
    private fun apiUsageError(args: List<String>): String {
        val writeFlag =
            args.firstOrNull {
                it.startsWith("--method") || it.startsWith("--data") || it.startsWith("-X")
            }
        if (writeFlag != null) {
            return "api 是只读命令：不接受 $writeFlag（本命令只会发 GET）。" +
                "要改设备请走审批线（见 docs/API-接口文档.md 的写路径章节），不要用本命令。"
        }
        val path =
            args.firstOrNull { !it.startsWith("--") }
                ?: return "api 需要一个路径：oecm api /api/devices [--json]"
        ApiQueryCommand.validatePath(path)?.let { return "api 的路径不合法：$it" }
        return "api 只接受 <path> [--json]（原样收到：${args.joinToString(" ")}）"
    }

    private fun devicesUsageError(args: List<String>): String =
        when {
            args.isEmpty() -> "devices 需要子命令：devices list [--json]"
            args.first() != "list" -> "devices 只支持子命令 list（原样收到：${args.first()}）"
            else -> "devices list 只接受 --json（原样收到：${args.drop(1).joinToString(" ")}）"
        }

    /** `check` 的子命令解析。 */
    private fun parseCheck(args: List<String>): Command? {
        if (args.firstOrNull() != "run") return null
        val rest = args.drop(1)
        val mock = rest.any { it == "--mock" }
        val ids = rest.filterNot { it.startsWith("--") }
        // ⚠️ 只认 `--mock`：未知的 `--xxx` 会让 ids 变多而被下面的 size 判定拒掉，
        //    但那时的提示是"参数个数不对"——故这里显式给出更准的提示。
        val unknownFlag = rest.firstOrNull { it.startsWith("--") && it != "--mock" }
        if (unknownFlag != null) return null
        return if (ids.size == 1 && ids[0].isNotBlank()) Command.CheckRun(ids[0], mock) else null
    }

    /** 参数不合法时给出**具体**的提示，而不是笼统一句"用法错误"。 */
    private fun checkUsageError(args: List<String>): String =
        when {
            args.isEmpty() -> "check 需要子命令：check run <设备id> [--mock]"
            args.first() != "run" -> "check 只支持子命令 run（原样收到：${args.first()}）"
            else ->
                "check run 需要一个设备 id（档案里的 id），可选 --mock；" +
                    "原样收到：${args.drop(1)}"
        }

    private fun pluginsUsageError(args: List<String>): String =
        when (args.firstOrNull()) {
            null -> "plugins 需要子命令：list / install <jar> / unload <id> / reload <id> [<jar>]"
            "list" -> "plugins list 不接受多余参数：${args.drop(1)}"
            "install" -> "plugins install 需要一个 jar 路径（原样收到：${args.drop(1)}）"
            "unload" -> "plugins unload 需要一个插件 id（原样收到：${args.drop(1)}）"
            "reload" -> "plugins reload 需要一个插件 id，可选一个新 jar（原样收到：${args.drop(1)}）"
            else -> "未知的 plugins 子命令：${args.first()}（支持 list / install / unload / reload）"
        }
}
