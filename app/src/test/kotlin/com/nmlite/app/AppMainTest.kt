package com.nmlite.app

import com.nmlite.mockdevice.MockDeviceConfig
import com.nmlite.mockdevice.startMockDevice
import org.junit.jupiter.api.Assertions.assertEquals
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
            "NMLITE_PLUGINS_DIR" to tmp.resolve("plugins").toString(),
            "NMLITE_AUDIT_PATH" to tmp.resolve("audit.jsonl").toString(),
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
    @DisplayName("config show：打印生效配置（含 §6.4 容量与白名单 fail-closed 提示），且不含任何凭据")
    fun `config show`() {
        val out = ArrayList<String>()
        val err = ArrayList<String>()
        val code = AppMain.run(arrayOf("config", "show"), env(), out::add, err::add)
        assertEquals(AppMain.EXIT_OK, code, err.toString())
        val text = out.joinToString("\n")
        assertTrue(text.contains("每设备容量"), text)
        assertTrue(text.contains("§6.4"), text)
        assertTrue(text.contains("拒绝一切设备接入"), "空白名单必须把 fail-closed 说明打出来：$text")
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
            Thread.getAllStackTraces().keys.none { it.isAlive && it.name == "nmlite-plugin-watcher" },
            "关闭后不得留下插件目录监听线程（否则进程退不掉）",
        )
    }

    @Test
    @DisplayName("配置错误退出 2（与参数错误区分开，但与启动失败 1 也不同）")
    fun `配置错误退出码`() {
        val out = ArrayList<String>()
        val err = ArrayList<String>()
        val bad = env() + mapOf("NMLITE_DEVICE_CAPACITY" to "0")
        assertEquals(AppMain.EXIT_CONFIG_ERROR, AppMain.run(arrayOf("plugins", "list"), bad, out::add, err::add))
        assertTrue(err.any { it.contains("配置错误") }, err.toString())
        assertTrue(err.any { it.contains("§11.3-C2") }, "容量非法时应当把『需要设备侧确认』的依据讲清：${err}")
    }

    @Test
    @DisplayName("demo：依赖未落地时返回专用退出码；已落地时返回 0（两种情况都有可读输出）")
    fun `demo 退出码`() {
        val out = ArrayList<String>()
        val err = ArrayList<String>()
        val code = AppMain.run(arrayOf("demo"), env(), out::add, err::add)
        val implemented = runCatching { startMockDevice(MockDeviceConfig()).also { it.close() } }.isSuccess
        if (implemented) {
            assertEquals(0, code, "依赖已落地，demo 应当成功：${out.joinToString("\n")}\n${err.joinToString("\n")}")
            assertTrue(out.any { it.contains("无设备端到端演示") }, out.toString())
        } else {
            assertEquals(DemoCommand.EXIT_DEPENDENCY_MISSING, code)
            assertTrue(out.any { it.contains("尚未落地") }, out.toString())
        }
    }
}
