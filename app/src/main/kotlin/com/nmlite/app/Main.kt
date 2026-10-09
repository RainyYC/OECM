/*
 * NMLite — app
 * 进程入口（`com.nmlite.app.MainKt`，见 build.gradle.kts 的 mainClass）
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
package com.nmlite.app

import com.nmlite.plugin.CheckItem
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
    ): Int = when (val inv = Cli.parse(args.toList(), env)) {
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

        val config = try {
            AppConfigLoader.load(configPath = inv.configPath, env = env)
        } catch (e: ConfigException) {
            err("配置错误：${e.message}")
            return EXIT_CONFIG_ERROR
        } catch (e: Exception) {
            err("配置读取失败：${e.message}")
            return EXIT_CONFIG_ERROR
        }

        return when (inv.command) {
            is Command.Help -> EXIT_OK // 上面已处理（when 需要穷尽）
            is Command.ConfigShow -> {
                out(renderConfig(config))
                EXIT_OK
            }
            is Command.PluginsList, is Command.Demo, is Command.Serve ->
                withRuntime(config, env, err) { runtime ->
                    when (val cmd = inv.command) {
                        is Command.PluginsList -> {
                            out(runtime.renderPlugins())
                            out("")
                            out(runtime.renderCapabilities())
                            EXIT_OK
                        }
                        is Command.Demo -> {
                            out(runtime.renderPlugins())
                            out("")
                            runBlocking { DemoCommand.run(config, checkItemsOf(runtime), out = out) }
                        }
                        is Command.Serve -> {
                            out(runtime.renderPlugins())
                            out("")
                            out("已装配并常驻：插件目录=${config.pluginsDir.toAbsolutePath()}；Ctrl-C 停止。")
                            // serve 的语义就是"等到退出信号"：Ctrl-C 由 JVM 的 shutdown hook 收尾。
                            awaitShutdown(cmd.waitMillis)
                            EXIT_OK
                        }
                        is Command.Help -> EXIT_OK
                        is Command.ConfigShow -> EXIT_OK
                    }
                }
        }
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
        val runtime = try {
            AppRuntime.assemble(config, AssemblyOverrides(env = env))
        } catch (e: Exception) {
            err("装配失败：${e::class.simpleName}: ${e.message}")
            return EXIT_FAILED
        }

        // Ctrl-C：JVM 触发 shutdown hook → 按 §6.3 时序关闭。
        // ⚠️ hook 里不能抛异常（JVM 会把它当成 hook 失败，且看不到我们的日志），故整体 runCatching。
        val hook = Thread({ runCatching { runtime.close() } }, "nmlite-shutdown-hook")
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
    private fun awaitShutdown(waitMillis: Long?): Unit = runBlocking {
        if (waitMillis == null) {
            // 永久等待：进程靠 Ctrl-C / SIGTERM 退出，由 shutdown hook 收尾。
            CountDownLatch(1).await()
        } else {
            CountDownLatch(1).await(waitMillis, TimeUnit.MILLISECONDS)
        }
    }

    /** 从 loader 的能力注册表里取出全部检查项插件（插件执行步骤的输入）。 */
    fun checkItemsOf(runtime: AppRuntime): List<CheckItem> =
        runtime.loader.registry.snapshot()
            .mapNotNull { it.provider as? CheckItem }
            .sortedBy { it.descriptor.id }

    /** `config show` 的渲染：**永不打印凭据**（§9.2；本配置里本来也不允许有）。 */
    fun renderConfig(config: AppConfig): String = buildString {
        appendLine("=== 生效配置（来源：${config.source}）===")
        appendLine("插件目录        : ${config.pluginsDir.toAbsolutePath()}")
        appendLine("审计出口        : ${config.auditPath?.toString() ?: "内存（重启即失；仅 demo/测试）"}")
        appendLine("跨设备并发上限  : ${config.maxConcurrent}（§9.6）")
        appendLine("每设备容量      : ${config.deviceCapacity}（§6.4；1 = 严格串行）")
        appendLine("纳管白名单      : 段=${config.admission.segments} 厂商=${config.admission.vendors.keys}")
        if (config.admission.isEmpty) {
            appendLine("                ⚠️ 空白名单 = 拒绝一切设备接入（fail-closed，§9.7）")
        }
        appendLine("插件配置键      : ${config.pluginRaw.keys.sorted()}")
        appendLine("会话配置        : ${config.sessionRaw.toSortedMap()}")
        config.sessionPendingVerification().forEach { appendLine("                ⚠️ 待设备侧确认：$it") }
        append("凭据            : 不进配置文件、不打印（§9.2；只经环境变量/凭据库注入）")
    }
}
