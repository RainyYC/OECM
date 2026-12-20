/*
 * OECM — mock-device (test)
 * 命令行参数：这是**用户唯一直接接触的界面**，改错了没人会收到编译错误
 *
 * ============================================================================
 * 【为什么单独测参数解析】
 *
 * 独立程序的入口没有类型检查兜底：`--port` 被忽略、`--k=v` 与 `--k v` 只认一种、
 * 不认识的参数被静默忽略——这些都不会让任何代码变红，只会让用户"配了没反应"。
 * 而"配了没反应"正是本项目最防的失效形态。故这里把四件事钉住：
 *   ① 两种写法都认（`--port 8300` 与 `--port=8300`）；
 *   ② 不认识的参数**报错并给出用法**（不是静默忽略）；
 *   ③ 缺取值/非法取值要指出是哪个参数；
 *   ④ 缺省值就是文档里写的那些（端口 830、场景 healthy、凭据 mockuser/mockpass）。
 * ============================================================================
 */
package com.oecm.mockdevice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class MainOptionsTest {
    @Test
    @DisplayName("缺省值 = 文档里写的那些（端口 830、healthy、mockuser/mockpass、密钥落盘）")
    fun `defaults`() {
        val o = MainOptions.parse(emptyArray())
        assertEquals(MockScenarios.DEFAULT_PORT, o.port)
        assertEquals(830, o.port)
        assertEquals(MockScenarios.DEFAULT, o.scenario)
        assertEquals("mockuser", o.username)
        assertEquals("mockpass", o.password)
        assertFalse(o.noPersistentHostKey, "缺省必须**落盘**主机密钥（否则客户端配不出信任锚）")
        assertFalse(o.help)
        assertFalse(o.listScenarios)
    }

    @Test
    @DisplayName("两种写法都认：`--port 8300` 与 `--port=8300`")
    fun `both arg styles`() {
        assertEquals(8300, MainOptions.parse(arrayOf("--port", "8300")).port)
        assertEquals(8300, MainOptions.parse(arrayOf("--port=8300")).port)
        assertEquals(
            "real-field",
            MainOptions.parse(arrayOf("--scenario=real-field")).scenario,
        )
        assertEquals(
            "real-field",
            MainOptions.parse(arrayOf("--scenario", "real-field")).scenario,
        )
    }

    @Test
    @DisplayName("★ 不认识的参数 ⇒ 报错（静默忽略会让用户「配了没反应」）")
    fun `unknown option is an error`() {
        val ex = assertThrows(UsageException::class.java) { MainOptions.parse(arrayOf("--prot", "8300")) }
        assertTrue(ex.message!!.contains("--prot"), ex.message!!)
        val help = assertThrows(UsageException::class.java) { MainOptions.parse(arrayOf("--mock")) }
        assertTrue(help.message!!.contains("--mock"), "要说清是哪个参数不认：${help.message}")
    }

    @Test
    @DisplayName("缺取值 / 非法取值 ⇒ 指出是哪个参数（不是笼统地报个错）")
    fun `bad values name the option`() {
        assertTrue(
            assertThrows(UsageException::class.java) { MainOptions.parse(arrayOf("--port")) }
                .message!!
                .contains("--port"),
        )
        assertTrue(
            assertThrows(UsageException::class.java) { MainOptions.parse(arrayOf("--port", "8x00")) }
                .message!!
                .contains("--port"),
        )
    }

    @Test
    @DisplayName("主机密钥相关：路径可配、临时密钥要显式打开")
    fun `host key options`() {
        val o = MainOptions.parse(arrayOf("--host-key=/tmp/x.ser", "--no-persistent-host-key"))
        assertEquals("/tmp/x.ser", o.hostKeyPath.toString())
        assertTrue(o.noPersistentHostKey)
    }

    @Test
    @DisplayName("用法文本要给出关键配方（场景/密钥/指纹往哪写）")
    fun `usage mentions it is not the app path`() {
        val usage = MainOptions.USAGE
        assertTrue(usage.contains("--scenario"), usage)
        assertTrue(usage.contains("--host-key"), usage)
        assertTrue(usage.contains("hostKey.fingerprints"), "要告诉用户指纹往哪写：$usage")
    }
}
