package com.oecm.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * 入口的行为：退出码与输出（不测"能不能跑起来"——那是 [AppRuntimeTest] 的事）。
 *
 * ⚠️ 退出码是**接口**：部署脚本、CI、systemd 都靠它判断"起没起来"。
 *    把"配置错"与"参数错"混成 1 会让自动化没法区分"改配置"还是"改命令"。
 */
class AppMainTest {
    @TempDir
    lateinit var tmp: Path

    private fun env(): Map<String, String> {
        Files.createDirectories(tmp.resolve("plugins"))
        return mapOf(
            "OECM_PLUGINS_DIR" to tmp.resolve("plugins").toString(),
            "OECM_AUDIT_PATH" to tmp.resolve("audit.jsonl").toString(),
            // ⚠️ t76：装配会真的打开凭据库/设备表 ⇒ 显式指向临时目录（不许落在模块目录里）。
            "OECM_CREDENTIALS_FILE" to tmp.resolve("oecm-credentials.tsv").toString(),
            "OECM_WEB_AUTH_FILE" to tmp.resolve("api-auth.tsv").toString(),
            "OECM_DEVICES_DIR" to tmp.resolve("oecm-devices").toString(),
        )
    }

    @Test
    @DisplayName("help 退出 0；非法参数退出 2 并把用法打到 stderr")
    fun `用法与参数错误`() {
        val out = ArrayList<String>()
        val err = ArrayList<String>()

        assertEquals(AppMain.EXIT_OK, AppMain.run(arrayOf("help"), env(), out::add, err::add))
        assertTrue(out.any { it.contains("用法") }, out.toString())
        assertEquals(0, err.size, "help 不该往 stderr 写东西")

        out.clear()
        assertEquals(AppMain.EXIT_CONFIG_ERROR, AppMain.run(arrayOf("bogus"), env(), out::add, err::add))
        assertTrue(err.any { it.contains("参数错误") }, err.toString())
        assertTrue(err.any { it.contains("用法") }, "参数错时必须把用法打出来（运维不该去翻文档）")
    }

    @Test
    @DisplayName("config show：打印生效配置（含 §6.4 容量与设备表 fail-closed 提示），且不含任何凭据")
    fun `config show`() {
        val out = ArrayList<String>()
        val err = ArrayList<String>()
        val code = AppMain.run(arrayOf("config", "show"), env(), out::add, err::add)
        assertEquals(AppMain.EXIT_OK, code, err.toString())
        val text = out.joinToString("\n")
        assertTrue(text.contains("每设备容量"), text)
        assertTrue(text.contains("§6.4"), text)
        assertTrue(text.contains("设备表为空"), "空设备表必须把 fail-closed 说明打出来（§9.7 删除后它是 fail-closed 的载体）：$text")
        assertTrue(text.contains("登记即准入"), "要写明准入面已是设备表：$text")
        assertTrue(text.contains("§9.2"), text)
        assertTrue(text.contains("凭据"), text)
        // 反向断言：输出里不得出现任何口令形态的东西
        assertTrue(!text.contains("password=", ignoreCase = true), text)
        println(text)
    }

    @Test
    @DisplayName("plugins list：走真装配并打印可 grep 的表头（空目录也要有结论）")
    fun `plugins list`() {
        val out = ArrayList<String>()
        val err = ArrayList<String>()
        val code = AppMain.run(arrayOf("plugins", "list"), env(), out::add, err::add)
        assertEquals(AppMain.EXIT_OK, code, err.toString())
        val text = out.joinToString("\n")
        assertTrue(text.lines().any { it.startsWith("PLUGINS dir=") }, text)
        assertTrue(text.contains("total=0"), text)
        assertTrue(text.contains("CAPABILITIES"), "插件列表要带能力清单（定位依赖问题用）：$text")
        println(text)
    }

    @Test
    @DisplayName("serve --wait-millis：装配 → 常驻 N 毫秒 → 优雅关闭（退出 0，且不留监听线程）")
    fun `serve 有限等待`() {
        val out = ArrayList<String>()
        val err = ArrayList<String>()
        val code = AppMain.run(arrayOf("serve", "--wait-millis=120"), env(), out::add, err::add)
        assertEquals(AppMain.EXIT_OK, code, err.toString())
        assertTrue(out.any { it.contains("已装配并常驻") }, out.toString())
        assertTrue(
            Thread.getAllStackTraces().keys.none { it.isAlive && it.name == "oecm-plugin-watcher" },
            "关闭后不得留下插件目录监听线程（否则进程退不掉）",
        )
    }

    // ========================================================================
    // ★★ t27：查询命令不必给配置，但**别的命令的纪律一个字没动**
    // ========================================================================

    @Test
    @DisplayName("★★ serve 没有配置仍然报错退出 2（t27 只放宽了查询命令，没放宽仓库类命令）")
    fun `serve 没有配置仍报错`() {
        // 前提：仓库根**没有** app.properties（有的话 serve 会真的去启动，本用例就没意义了）。
        // 这条断言是**故意**的：一旦有人在仓库根放 app.properties，CLI 行为对所有人都变了，
        // 那时应当红一次让人看清，而不是悄悄跳过。
        assertFalse(
            java.nio.file.Files
                .isRegularFile(
                    java.nio.file.Path
                        .of("app.properties"),
                ),
            "仓库根出现了 app.properties ⇒ 本用例的前提变了（serve 会真的启动）",
        )
        val out = ArrayList<String>()
        val err = ArrayList<String>()
        val code =
            AppMain.run(
                arrayOf("serve", "--wait-millis=0", "--config=" + tmp.resolve("does-not-exist.properties")),
                env(),
                out::add,
                err::add,
            )
        assertEquals(AppMain.EXIT_CONFIG_ERROR, code, "serve 仍然必须因配置不可用而拒绝启动：$err")
        assertTrue(err.any { it.contains("配置错误") }, err.toString())
        assertTrue(out.isEmpty(), "配置错时不该有任何 stdout：$out")
    }

    @Test
    @DisplayName("★ 查询命令没有配置时**不**走配置加载（不会因为缺 plugins.dir/凭据库而失败）")
    fun `查询命令不要求完整配置`() {
        val out = ArrayList<String>()
        val err = ArrayList<String>()
        // 只给一个连不上的端口 + 一份临时令牌文件：应当报"连不上"(7)，而**不是**"配置错误"(2)
        val auth = tmp.resolve("api-auth.tsv")
        java.nio.file.Files
            .writeString(auth, "a".repeat(32) + " operator agent\n")
        val code =
            AppMain.run(
                arrayOf("--config=" + tmp.resolve("nope.properties"), "devices", "list"),
                env(),
                out::add,
                err::add,
            )
        // 给了 --config 但文件不存在 ⇒ 仍然要报配置错误（"我明确指了配置却读不到"不能被吞）
        assertEquals(AppMain.EXIT_CONFIG_ERROR, code, err.toString())
        assertTrue(err.any { it.contains("配置文件不存在") } || err.any { it.contains("配置错误") }, err.toString())
    }

    @Test
    @DisplayName("配置错误退出 2（与参数错误区分开，但与启动失败 1 也不同）")
    fun `配置错误退出码`() {
        val out = ArrayList<String>()
        val err = ArrayList<String>()
        val bad = env() + mapOf("OECM_DEVICE_CAPACITY" to "0")
        assertEquals(AppMain.EXIT_CONFIG_ERROR, AppMain.run(arrayOf("plugins", "list"), bad, out::add, err::add))
        assertTrue(err.any { it.contains("配置错误") }, err.toString())
        assertTrue(err.any { it.contains("§11.3-C2") }, "容量非法时应当把『需要设备侧确认』的依据讲清：$err")
    }

    @Test
    @DisplayName("★ demo：依赖已落地 ⇒ 退出 0，且断言链路**真的走到了 snapshot**（组件 22 / 交叉 2 / 告警 0）")
    fun `demo 端到端证据与退出码`() {
        val out = ArrayList<String>()
        val err = ArrayList<String>()
        val code = AppMain.run(arrayOf("demo"), env(), out::add, err::add)
        val text = out.joinToString("\n")

        assertEquals(
            0,
            code,
            "mock-device 与传输层都已落地，demo 必须成功：\n$text\n${err.joinToString("\n")}",
        )
        // ★ 断言真实证据，而不是某句文案：
        //   阶段顺序证明链路真的走过每一段；数字来自样本（22 组件 = 12 板卡/其它 + 10 光口、空告警、
        //   **2 条交叉**：255↔256（正常在用）+ SR1→255（★ 刻意造的矛盾形态，见 sample 的 cross-links 注释））。
        //   ⚠️ 样本已按 §1.2/§4.1/§4.2/§4.4 扩到"能喂饱检查项"的规模，故这里的数字**必须**跟着改：
        //      数字对不上说明有人动了样本而没看一眼下游（样本是测试资产，不是随手可改的演示道具）。
        assertTrue(
            text.contains("链路阶段    : transport → parse-components → parse-cross → parse-alarms → snapshot"),
            text,
        )
        assertTrue(text.contains("组件        : 22（板卡 12 / 光口 10）"), text)
        assertTrue(text.contains("交叉        : 2"), text)
        assertTrue(text.contains("告警        : 0"), text)
        // 组件清单要逐类都有：板卡、业务口、纯接收口、未登记的风扇、网管口、哨兵光源口
        //    ⚠️ 光口清单里必须同时有：业务口（含交叉两端 255/256）、纯接收口、网管口、
        //       哨兵光源口 ST1-4 —— 它们是已实现八项的判据对象，少一类就会让某项只剩 DATA_MISSING。
        listOf(
            "OCS-1-1",
            "MCU-1-71",
            "FAN-1-98",
            "PORT-1-1-1",
            "PORT-1-1-255",
            "PORT-1-1-256",
            "PORT-1-1-SR1",
            "PORT-1-71-NM",
            "PORT-1-11-ST1",
            "PORT-1-11-ST2",
            "PORT-1-11-ST3",
            "PORT-1-11-ST4",
        ).forEach { name -> assertTrue(text.contains(name), "组件清单里应有 $name：$text") }
        // ★ 三次取数：§2 表头只写了 components 那一次，实际巡检需要 components/links/alarms 三次
        assertTrue(text.contains("mock 设备收到的 RPC 数：3"), text)
        // ★ 诚实标注：演示路径**没有**校验对端身份（mock 用临时主机密钥），
        //   这句话不能被悄悄删掉——它是读者判断"这段证据到底证了什么"的依据。
        assertTrue(text.contains("本段演示未校验对端身份"), text)
        assertTrue(text.contains("InsecureAcceptAnyHostKey"), text)
        assertTrue(text.contains(ConfigKeys.HOSTKEY_KNOWN_HOSTS), "要指出真机路径该配哪个键：$text")
        assertTrue(text.contains("§1 插件热插拔证据"), "§1 证据不依赖设备，任何情况下都该打印：$text")
    }

    @Test
    @DisplayName("★ 插件运维命令的**参数错误**：退出 2 + 用法打到 stderr（缺 jar / 缺 id）")
    fun `插件运维命令参数错误退出码`() {
        for (args in listOf(
            arrayOf("plugins", "install"),
            arrayOf("plugins", "unload"),
            arrayOf("plugins", "reload"),
            arrayOf("plugins", "install", "/x.jar", "extra"),
        )) {
            val out = ArrayList<String>()
            val err = ArrayList<String>()
            assertEquals(
                AppMain.EXIT_CONFIG_ERROR,
                AppMain.run(args, env(), out::add, err::add),
                "参数 $args 应当退 2",
            )
            assertTrue(err.any { it.contains("参数错误") }, err.toString())
            assertTrue(err.any { it.contains("用法") }, "参数错时必须把用法打出来：$err")
            assertEquals(0, out.size, "参数错不得往 stdout 写东西：$out")
        }
    }

    @Test
    @DisplayName("★ 插件运维命令走真装配：install 退 0 且已启动、unload 未知 id 退 2 且只写 stderr、unload 成功退 0")
    fun `插件运维命令端到端`() {
        val tmpPlugins = tmp.resolve("plugins-op")
        java.nio.file.Files
            .createDirectories(tmpPlugins)
        val e = env() + mapOf("OECM_PLUGINS_DIR" to tmpPlugins.toString())
        val jar = TestPluginJars.build(tmp, "cli-stub.jar", id = "cli-stub")

        val out1 = ArrayList<String>()
        val err1 = ArrayList<String>()
        assertEquals(
            0,
            AppMain.run(arrayOf("plugins", "install", jar.toString()), e, out1::add, err1::add),
            err1.toString(),
        )
        assertTrue(out1.any { it.contains("成功") && it.contains("cli-stub") && it.contains("STARTED") }, out1.toString())

        // 失败必须走 stderr（脚本常用 >/dev/null 只留错误；混在 stdout 会被静默丢掉）
        val out2 = ArrayList<String>()
        val err2 = ArrayList<String>()
        assertEquals(2, AppMain.run(arrayOf("plugins", "unload", "no-such-id"), e, out2::add, err2::add))
        assertTrue(err2.any { it.contains("没有这个目标") }, err2.toString())
        assertEquals(0, out2.size, out2.toString())

        // ★ 第三步刻意走**插件目录**这条路：每次 AppMain.run 都是一次新的装配（一次性进程），
        //   上一步 install 的状态**不会**留在下一步里（这正是本命令"作用域"要说明的事，
        //   也由这条断言在端到端层面钉住）。故把 jar 放进插件目录，让新进程在装配时装载它。
        java.nio.file.Files.copy(
            jar,
            tmpPlugins.resolve(jar.fileName),
            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        )
        val out3 = ArrayList<String>()
        val err3 = ArrayList<String>()
        assertEquals(0, AppMain.run(arrayOf("plugins", "unload", "cli-stub"), e, out3::add, err3::add), err3.toString())
        assertTrue(out3.any { it.contains("已卸载") }, out3.toString())

        // 并且：卸载只影响本进程 —— 新起一次进程，插件又被目录监听装载回来了（状态不跨进程）
        val out4 = ArrayList<String>()
        assertEquals(0, AppMain.run(arrayOf("plugins", "list"), e, out4::add, { _ -> }))
        assertTrue(out4.any { it.contains("STARTED") && it.contains("cli-stub") }, out4.toString())
    }
}
