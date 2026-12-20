package com.oecm.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * 命令解析。
 *
 * ⚠️ 为什么给"参数解析"单独写一组测试：它是**纯函数**，出错方式却是最坏的——
 *    参数名拼错、默认值悄悄变、未知命令被当成默认命令跑起来。
 *    这类错误不会抛异常，只会让运维"敲了命令但跑的不是那个东西"。
 */
class CliTest {
    @Test
    @DisplayName("无参数 = serve（默认命令）；显式 serve 可带有限等待")
    fun `默认命令与 serve`() {
        val d = assertInstanceOf(Invocation.Run::class.java, Cli.parse(emptyList()))
        assertEquals(Command.Serve(null), d.command)

        val s = assertInstanceOf(Invocation.Run::class.java, Cli.parse(listOf("serve")))
        assertEquals(Command.Serve(null), s.command)

        val w = assertInstanceOf(Invocation.Run::class.java, Cli.parse(listOf("serve", "--wait-millis=150")))
        assertEquals(Command.Serve(150L), w.command)
    }

    @Test
    @DisplayName("plugins / demo / config 子命令；help 走用法分支")
    fun `命令集合`() {
        assertEquals(
            Command.PluginsList,
            assertInstanceOf(Invocation.Run::class.java, Cli.parse(listOf("plugins", "list"))).command,
        )
        assertEquals(
            Command.Demo,
            assertInstanceOf(Invocation.Run::class.java, Cli.parse(listOf("demo"))).command,
        )
        assertEquals(
            Command.ConfigShow,
            assertInstanceOf(Invocation.Run::class.java, Cli.parse(listOf("config", "show"))).command,
        )
        assertEquals(
            Command.Help,
            assertInstanceOf(Invocation.Run::class.java, Cli.parse(listOf("help"))).command,
        )
        assertInstanceOf(Invocation.Usage::class.java, Cli.parse(listOf("--help")))
    }

    @Test
    @DisplayName("--config 两种写法都认；环境变量 OECM_CONFIG 是默认值")
    fun `配置文件路径来源`() {
        assertEquals(
            java.nio.file.Path
                .of("/etc/oecm.properties"),
            assertInstanceOf(Invocation.Run::class.java, Cli.parse(listOf("--config=/etc/oecm.properties"))).configPath,
        )
        assertEquals(
            java.nio.file.Path
                .of("/etc/a.properties"),
            assertInstanceOf(Invocation.Run::class.java, Cli.parse(listOf("--config", "/etc/a.properties"))).configPath,
        )
        // 环境变量提供默认值，命令行可覆盖它
        assertEquals(
            java.nio.file.Path
                .of("/env.properties"),
            assertInstanceOf(
                Invocation.Run::class.java,
                Cli.parse(listOf("plugins", "list"), mapOf("OECM_CONFIG" to "/env.properties")),
            ).configPath,
        )
        assertEquals(
            java.nio.file.Path
                .of("/cli.properties"),
            assertInstanceOf(
                Invocation.Run::class.java,
                Cli.parse(
                    listOf("--config=/cli.properties", "plugins", "list"),
                    mapOf("OECM_CONFIG" to "/env.properties"),
                ),
            ).configPath,
        )
    }

    @Test
    @DisplayName("★ 插件运维命令的解析：install/unload/reload（含 reload 的可选新 jar）")
    fun `插件运维命令解析`() {
        assertEquals(
            Command.PluginsInstall(
                java.nio.file.Path
                    .of("/tmp/a.jar"),
            ),
            assertInstanceOf(Invocation.Run::class.java, Cli.parse(listOf("plugins", "install", "/tmp/a.jar"))).command,
        )
        assertEquals(
            Command.PluginsUnload("plugin-x"),
            assertInstanceOf(Invocation.Run::class.java, Cli.parse(listOf("plugins", "unload", "plugin-x"))).command,
        )
        // reload 不给 jar = 重读原路径（这是 Windows 上"换版本"的正解路径之一）
        assertEquals(
            Command.PluginsReload("plugin-x"),
            assertInstanceOf(Invocation.Run::class.java, Cli.parse(listOf("plugins", "reload", "plugin-x"))).command,
        )
        assertEquals(
            Command.PluginsReload(
                "plugin-x",
                java.nio.file.Path
                    .of("/tmp/new.jar"),
            ),
            assertInstanceOf(
                Invocation.Run::class.java,
                Cli.parse(listOf("plugins", "reload", "plugin-x", "/tmp/new.jar")),
            ).command,
        )
    }

    @Test
    @DisplayName("★ 插件运维命令的**参数错误**：缺 jar / 缺 id / 多余参数 / 未知子命令 —— 一律拒绝（交给上层给用法与退出码 2）")
    fun `插件运维命令参数错误`() {
        val bad =
            listOf(
                listOf("plugins"),
                listOf("plugins", "install"),
                listOf("plugins", "install", "/tmp/a.jar", "extra"),
                listOf("plugins", "unload"),
                listOf("plugins", "unload", "  "),
                listOf("plugins", "unload", "id", "extra"),
                listOf("plugins", "reload"),
                listOf("plugins", "reload", "id", "a.jar", "extra"),
                listOf("plugins", "remove", "id"),
            )
        for (args in bad) {
            val inv = Cli.parse(args)
            assertInstanceOf(Invocation.Invalid::class.java, inv, "这些参数应当被拒：$args")
            val message = (inv as Invocation.Invalid).message
            // 提示要说清"缺什么"，而不是笼统一句用法错误
            assertTrue(
                message.contains("plugins") || message.contains("子命令"),
                "提示要具体到 plugins 的参数：$args -> $message",
            )
        }
        // 用法里必须写明退出码 4 的含义（否则运维不知道"被拒"和"参数错"的区别）
        val usage = Cli.usage()
        assertTrue(
            usage.contains("plugins install") && usage.contains("plugins unload") && usage.contains("plugins reload"),
            usage,
        )
        assertTrue(usage.contains("4  插件操作被拒"), usage)
    }

    @Test
    @DisplayName("非法写法一律拒绝（未知命令/未知选项/缺值/负数/多余参数），且不接受静默降级")
    fun `非法输入被拒绝`() {
        val bad =
            listOf(
                listOf("bogus"),
                listOf("--nope"),
                listOf("--config"),
                listOf("plugins"),
                listOf("plugins", "rm"),
                listOf("plugins", "list", "extra"),
                listOf("config"),
                listOf("demo", "extra"),
                listOf("serve", "--wait-millis"),
                listOf("serve", "--wait-millis=abc"),
                listOf("serve", "--wait-millis=-1"),
                listOf("serve", "--other=1"),
            )
        for (args in bad) {
            assertInstanceOf(Invocation.Invalid::class.java, Cli.parse(args), "这些参数应当被拒：$args")
        }
    }

    @Test
    @DisplayName("用法文本覆盖全部命令（否则运维只能去翻代码）")
    fun `用法文本完整`() {
        val text = Cli.usage()
        for (needle in listOf("serve", "plugins list", "demo", "config show", "help", "--config", "§9.2")) {
            assertTrue(text.contains(needle), "用法里缺少「$needle」：\n$text")
        }
    }
}
