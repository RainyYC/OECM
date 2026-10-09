/*
 * NMLite — app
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
package com.nmlite.app

import java.nio.file.Path

/** 启动层支持的命令。刻意保持最小集合（不做 Web、不做交互式 shell）。 */
sealed interface Command {

    /** `plugins list` —— 列出已发现/已装载插件与状态（含 BLOCKED/DISABLED 的原因）。 */
    data object PluginsList : Command

    /** `demo` —— 无设备端到端：进程内起 mock 设备，用真实传输层跑到报告。 */
    data object Demo : Command

    /** `config show` —— 打印生效配置与"待设备侧确认"的项（不含凭据）。 */
    data object ConfigShow : Command

    /**
     * `serve` —— 装配后常驻（插件目录监听 + 等待退出信号）。
     *
     * @param waitMillis 仅供测试/演练：有限等待，到点即优雅关闭（null = 等到信号）。
     */
    data class Serve(val waitMillis: Long? = null) : Command

    /** `help` —— 用法。 */
    data object Help : Command
}

/** 一次调用：要么一个命令（附带解析出的全局选项），要么用法/错误。 */
sealed interface Invocation {

    /** @param configPath `--config=<path>` 指定的配置文件；null = 用默认查找规则。 */
    data class Run(val command: Command, val configPath: Path?) : Invocation

    /** 主动请求用法（`help` / `--help`）：退出码 0。 */
    data class Usage(val text: String) : Invocation

    /** 参数非法：退出码 2，并把用法打出来（运维不该去翻文档才知道怎么敲）。 */
    data class Invalid(val message: String) : Invocation
}

/** 命令行解析（纯函数，可单测）。 */
object Cli {

    fun usage(): String =
        """
        NMLite 启动层 —— 装配核心五项并启动（不含业务逻辑）

        用法：nmlite [--config=<文件>] <命令>

        命令：
          serve [--wait-millis=N]   装配后常驻：监听 plugins/，等待退出信号（默认命令）
          plugins list              列出已发现/已装载插件及其状态与原因
          demo                      无设备端到端：进程内 mock 设备 + 真实传输层 → 报告
          config show               打印生效配置（凭据永不打印，§9.2）
          help                      本用法

        全局选项：
          --config=<文件>           配置文件路径（键值形式，见 app/src/README.md）
                                    也可以用环境变量 NMLITE_CONFIG 指定

        说明：凭据不进配置文件、不进命令行（§9.2），只经环境变量或凭据库注入。
        """.trimIndent()

    /**
     * @param env 环境变量视图（注入以便测试；生产传 `System.getenv()`）。
     */
    fun parse(args: List<String>, env: Map<String, String> = emptyMap()): Invocation {
        val rest = ArrayList<String>()
        var configPath: Path? = env["NMLITE_CONFIG"]?.takeIf { it.isNotBlank() }?.let { Path.of(it) }

        var i = 0
        while (i < args.size) {
            val a = args[i]
            when {
                a == "--config" -> {
                    val v = args.getOrNull(i + 1)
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

        val command = when (rest.firstOrNull()) {
            null -> Command.Serve()
            "help" -> Command.Help
            "serve" -> {
                val extra = rest.drop(1)
                val waitRaw = extra.firstOrNull { it.startsWith("--wait-millis=") }
                val wait: Long? = if (waitRaw == null) {
                    null
                } else {
                    waitRaw.substringAfter('=').toLongOrNull()
                        ?: return Invocation.Invalid("--wait-millis 需要一个整数（原样收到：$waitRaw）")
                }
                if (wait != null && wait < 0) return Invocation.Invalid("--wait-millis 不得为负：$wait")
                val unknown = extra.firstOrNull { !it.startsWith("--wait-millis=") }
                if (unknown != null) return Invocation.Invalid("serve 不认识参数：$unknown")
                Command.Serve(wait)
            }
            "plugins" -> {
                if (rest.drop(1).firstOrNull() != "list") {
                    return Invocation.Invalid("plugins 只支持子命令 list（原样收到：${rest.drop(1)}）")
                }
                if (rest.size > 2) return Invocation.Invalid("plugins list 不接受多余参数：${rest.drop(2)}")
                Command.PluginsList
            }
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
            else -> return Invocation.Invalid("未知命令：${rest.first()}")
        }
        return Invocation.Run(command, configPath)
    }
}
