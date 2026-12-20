/*
 * OECM — app
 * 进程入口（`com.oecm.app.MainKt`，见 build.gradle.kts 的 mainClass）
 *
 * ============================================================================
 * 【main 只做三件事：解析 → 装配 → 派发；其余全在可测的类里】
 *
 *   1. 把 args 解析成 [Command]（[Cli]，纯函数）
 *   2. 按命令决定要不要装配整个进程（`help` 不该起一个核心）
 *   3. 派发命令，并保证**任何退出路径都会关闭 runtime**（§6.3 的回收）
 *
 * ⚠️ 【优雅关闭】Ctrl-C 走 JVM 的 shutdown hook：它会在进程退出前调用
 *    [AppRuntime.close]，即 §6.3 的卸载时序（停插件 → 回收受管资源 → 关会话）。
 *    用 hook 而不是 try/finally 的理由：运维按 Ctrl-C 时 JVM 直接触发 hook，
 *    finally 不会执行；而"插件线程没停就退进程"会留下半开的设备会话。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.plugin.CheckItem
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val code = AppMain.run(args, System.getenv())
    if (code != 0) exitProcess(code)
}

/** 可测的入口：参数 + 环境 → 退出码。 */
object AppMain {
    const val EXIT_OK: Int = 0
    const val EXIT_CONFIG_ERROR: Int = 2
    const val EXIT_FAILED: Int = 1

    fun run(
        args: Array<String>,
        env: Map<String, String>,
        out: (String) -> Unit = ::println,
        err: (String) -> Unit = { System.err.println(it) },
    ): Int =
        when (val inv = Cli.parse(args.toList(), env)) {
            is Invocation.Usage -> {
                out(inv.text)
                EXIT_OK
            }
            is Invocation.Invalid -> {
                err("参数错误：${inv.message}")
                err("")
                err(Cli.usage())
                EXIT_CONFIG_ERROR
            }
            is Invocation.Run -> runCommand(inv, env, out, err)
        }

    private fun runCommand(
        inv: Invocation.Run,
        env: Map<String, String>,
        out: (String) -> Unit,
        err: (String) -> Unit,
    ): Int {
        if (inv.command is Command.Help) {
            out(Cli.usage())
            return EXIT_OK
        }

        // ★ 查询命令（api / devices list）**不需要完整配置**：它们只用 port + authFile。
        //   ⚠️ 其余命令（serve / check run / plugins …）照旧走完整配置加载——
        //      没有配置文件时它们仍然"响亮失败"，不退回 cwd 去决定插件库/凭据库在哪。
        if (inv.command is Command.Api || inv.command is Command.DevicesList) {
            val config =
                inv.configPath?.let { path ->
                    try {
                        AppConfigLoader.load(configPath = path, env = env)
                    } catch (e: ConfigException) {
                        err("配置错误：${e.message}")
                        return EXIT_CONFIG_ERROR
                    } catch (e: Exception) {
                        err("配置读取失败：${e.message}")
                        return EXIT_CONFIG_ERROR
                    }
                }
            val target = if (inv.command is Command.Api) inv.command.path else "/api/devices"
            val json = if (inv.command is Command.Api) inv.command.json else (inv.command as Command.DevicesList).json
            return ApiQueryCommand.run(target, config, json, out, err)
        }

        val config =
            try {
                AppConfigLoader.load(configPath = inv.configPath, env = env)
            } catch (e: ConfigException) {
                err("配置错误：${e.message}")
                return EXIT_CONFIG_ERROR
            } catch (e: Exception) {
                err("配置读取失败：${e.message}")
                return EXIT_CONFIG_ERROR
            }

        // ★ 日志级别尽早生效：配置读成功之后就装（启动期的日志也应当按配置的级别走）。
        //   ⚠️ DEBUG 时这里同时挂上**原始报文**钩子（见 RpcLogging 文件头）；
        //      非 DEBUG 时 sink 保持 null ⇒ 运行期零额外开销。
        RpcLogging.install(config)

        return when (inv.command) {
            is Command.Help -> EXIT_OK // 上面已处理（when 需要穷尽）
            // 查询命令在上面就返回了（它们不需要完整配置）；这里只是让 when 穷尽。
            is Command.Api, is Command.DevicesList -> EXIT_OK
            is Command.ConfigShow -> {
                out(renderConfig(config))
                EXIT_OK
            }
            is Command.PluginsList, is Command.PluginsInstall, is Command.PluginsUnload,
            is Command.PluginsReload, is Command.Demo, is Command.Serve, is Command.CheckRun,
            ->
                withRuntime(config, env, err) { runtime ->
                    when (val cmd = inv.command) {
                        is Command.PluginsList -> {
                            out(runtime.renderPlugins())
                            out("")
                            out(runtime.renderCapabilities())
                            EXIT_OK
                        }
                        // ⚠️ 三条运维命令：用既有的 install/unload/reload（不新造 API）。
                        //    输出与退出码由 PluginsOps 统一渲染/映射（见那里的注释：
                        //    被拒=4「改系统状态」，找不到=2「改命令行」）。
                        is Command.PluginsInstall -> report(PluginsOps.install(runtime.loader, cmd.jar), out, err)
                        is Command.PluginsUnload -> report(PluginsOps.unload(runtime.loader, cmd.id), out, err)
                        is Command.PluginsReload ->
                            report(PluginsOps.reload(runtime.loader, cmd.id, cmd.jar), out, err)
                        is Command.CheckRun ->
                            CheckRunCommand.run(
                                config = config,
                                runtime = runtime,
                                deviceId = cmd.deviceId,
                                useMockDevice = cmd.mockDevice,
                                env = env,
                                out = out,
                                err = err,
                            )
                        is Command.Demo -> {
                            out(runtime.renderPlugins())
                            out("")
                            try {
                                runBlocking { DemoCommand.run(config, runtime, out = out) }
                            } catch (e: NoClassDefFoundError) {
                                // ⚠️⚠️ 为什么这个 catch 必须在【这里】而不是 DemoCommand 里：
                                //
                                //   生产分发包【排除了 mock-device】（见 app/build.gradle.kts），
                                //   而 DemoCommand.run 的【默认参数值】引用了 ::startMockDevice。
                                //   调用时不传该参数 ⇒ Kotlin 合成的 run$default 要构造默认值 ⇒
                                //   加载引用 MockDeviceKt 的合成类 ⇒ 抛在这里。
                                //
                                //   **这一步发生在函数体执行之前**，所以 DemoCommand 自己的
                                //   try（它只捕 NotImplementedError）根本来不及捕获。
                                //
                                // ⚠️ 只兜"缺 mock 设备"这一种：其它 NoClassDefFoundError 原样抛出。
                                //    否则任何真正的类加载问题都会被伪装成"demo 不可用"——
                                //    那正是本项目反复避免的"失败不可归因"。
                                if (e.message?.contains("mockdevice") != true) throw e
                                out(
                                    "[demo] 本分发不含 mock 设备：生产包在构建期已排除 mock-device" +
                                        "（它是一个能模拟 NETCONF 设备并响应任意脚本的服务端，不适合随包发布）。" +
                                        "demo 是开发路径，请在源码树里运行 " +
                                        "./gradlew --offline :app:run --args=\"demo\"。",
                                )
                                DemoCommand.EXIT_DEPENDENCY_MISSING
                            }
                        }
                        is Command.Serve -> {
                            out(runtime.renderPlugins())
                            out("")
                            out("已装配并常驻：插件目录=${config.pluginsDir.toAbsolutePath()}；Ctrl-C 停止。")
                            // ⚠️ 只打印**地址与令牌文件路径**，不打印令牌本身（§9.2）。
                            val web = runtime.webApi
                            if (web != null) {
                                out(
                                    "只读 HTTP 面：http://127.0.0.1:${web.port}${WebApiRoutes.PATH_INSPECTION_REPORT}" +
                                        "（Bearer 令牌；文件 ${config.web.authFile.toAbsolutePath()}，" +
                                        "权限 0600，不在本日志里回显）",
                                )
                            } else {
                                out("只读 HTTP 面：未启用（${ConfigKeys.WEB_ENABLED}=true 可打开）")
                            }
                            // `serve --check=<设备id>`：启动时跑一次巡检（把报告留在内存供 HTTP 面取用）。
                            // ⚠️ 只有"没能产出报告"才退出（沿用 check run 的退出码）；
                            //    "报告里有 FAIL"是业务结论，必须继续常驻（见 ServeCommand 的说明）。
                            val stop = ServeCommand.startupCheckIfRequested(config, runtime, cmd, env, out, err)
                            if (stop != null) {
                                return@withRuntime stop
                            }
                            // serve 的语义就是"等到退出信号"：Ctrl-C 由 JVM 的 shutdown hook 收尾。
                            awaitShutdown(cmd.waitMillis)
                            EXIT_OK
                        }
                        is Command.Help -> EXIT_OK
                        is Command.ConfigShow -> EXIT_OK
                        is Command.Api, is Command.DevicesList -> EXIT_OK // 上面已处理
                        is Command.PluginsInstall, is Command.PluginsUnload, is Command.PluginsReload -> EXIT_OK
                        is Command.CheckRun -> EXIT_OK // 上面已处理（when 需要穷尽）
                    }
                }
        }
    }

    /**
     * 打印一次插件运维操作的结果：成功走 stdout，失败走 stderr（并返回对应退出码）。
     *
     * ⚠️ 失败走 stderr 而不是 stdout：运维脚本常用 `>/dev/null` 只留错误；
     *    把"操作被拒"打在 stdout 会让它被静默丢掉。
     */
    private fun report(
        result: PluginOpsReport,
        out: (String) -> Unit,
        err: (String) -> Unit,
    ): Int {
        if (result.ok) out(result.text) else err(result.text)
        return result.exitCode
    }

    /**
     * 装配 → 执行 [block] → **一定 close**。
     *
     * ⚠️ 顺序上先装配再进 block：装配失败时 [err] 报错并返回失败码，
     *    绝不让进程带着"半个核心"继续跑（那种状态比起来失败更难查）。
     */
    private inline fun withRuntime(
        config: AppConfig,
        env: Map<String, String>,
        err: (String) -> Unit,
        block: (AppRuntime) -> Int,
    ): Int {
        val runtime =
            try {
                AppRuntime.assemble(config, AssemblyOverrides(env = env))
            } catch (e: Exception) {
                err("装配失败：${e::class.simpleName}: ${e.message}")
                return EXIT_FAILED
            }

        // Ctrl-C：JVM 触发 shutdown hook → 按 §6.3 时序关闭。
        // ⚠️ hook 里不能抛异常（JVM 会把它当成 hook 失败，且看不到我们的日志），故整体 runCatching。
        val hook = Thread({ runCatching { runtime.close() } }, "oecm-shutdown-hook")
        Runtime.getRuntime().addShutdownHook(hook)

        return try {
            val code = block(runtime)
            // serve 是"常驻"语义：block 返回后仍要等退出信号。
            code
        } finally {
            runCatching { runtime.close() }
            // 移除 hook：正常路径已经关过了，避免"关闭两次"（close 幂等，但留个干净状态）。
            runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
        }
    }

    /** `serve`：装配后常驻（`waitMillis` 非空时有限等待，供演练/测试）。 */
    private fun awaitShutdown(waitMillis: Long?): Unit =
        runBlocking {
            if (waitMillis == null) {
                // 永久等待：进程靠 Ctrl-C / SIGTERM 退出，由 shutdown hook 收尾。
                CountDownLatch(1).await()
            } else {
                CountDownLatch(1).await(waitMillis, TimeUnit.MILLISECONDS)
            }
        }

    /** 从 loader 的能力注册表里取出全部检查项插件（插件执行步骤的输入）。 */
    fun checkItemsOf(runtime: AppRuntime): List<CheckItem> =
        runtime.loader.registry
            .snapshot()
            .mapNotNull { it.provider as? CheckItem }
            .sortedBy { it.descriptor.id }

    /** `config show` 的渲染：**永不打印凭据**（§9.2；本配置里本来也不允许有）。 */
    fun renderConfig(config: AppConfig): String =
        buildString {
            appendLine("=== 生效配置（来源：${config.source}）===")
            appendLine("插件目录        : ${config.pluginsDir.toAbsolutePath()}")
            appendLine("审计出口        : ${config.auditPath?.toString() ?: "内存（重启即失；仅 demo/测试）"}")
            appendLine("跨设备并发上限  : ${config.maxConcurrent}（§9.6）")
            appendLine("每设备容量      : ${config.deviceCapacity}（§6.4；1 = 严格串行）")
            // ★ 文案债（t74）：这里原来印的是"纳管白名单：段=… 厂商=…"（§9.7，已删除）。
            //   留着印一个已不生效的机制，比不印更坏 —— 运维会去找它。
            appendLine("准入面          : 设备表（在册 ${config.devices.size} 台）—— §9.7 白名单已删除，登记即准入")
            if (config.devices.isEmpty()) {
                appendLine("                ⚠️ 设备表为空 = 没有在册设备：任何目标都会被拒（fail-closed）")
            }
            appendLine("插件配置键      : ${config.pluginRaw.keys.sorted()}")
            appendLine("会话配置        : ${config.sessionRaw.toSortedMap()}")
            config.sessionPendingVerification().forEach { appendLine("                ⚠️ 待设备侧确认：$it") }
            append("凭据            : 不进配置文件、不打印（§9.2；只经环境变量/凭据库注入）")
        }
}
