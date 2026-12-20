/*
 * OECM — southbound (test)
 * 交换机只读 CLI 的静态安全边界：命令白名单与连接参数遮蔽
 */
package com.oecm.southbound.transport.cli

import com.oecm.southbound.transport.netconf.HostKeyPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class SwitchCliTransportTest {
    @Test
    @DisplayName("命令白名单只允许固定只读查询；screen-length 仅会话初始化、不对外；写入/拼接命令都拒绝")
    fun onlyReadOnlyDisplayCommandsAllowed() {
        assertTrue(SwitchCliCommands.isAllowed("display interface brief"))
        assertTrue(SwitchCliCommands.isAllowed("display interface"))
        assertTrue(SwitchCliCommands.isAllowed("display current-configuration | include flow-stat"))
        assertFalse(SwitchCliCommands.isAllowed(SwitchCliCommands.SCREEN_LENGTH_TEMPORARY))
        assertThrows(IllegalArgumentException::class.java) {
            SwitchCliCommands.requireAllowed(SwitchCliCommands.SCREEN_LENGTH_TEMPORARY)
        }
        val rejected =
            listOf(
                "system-view",
                "undo shutdown",
                "interface 400GE1/0/1",
                "shutdown",
                "save",
                "reboot",
                "reset counters interface",
                "display current-configuration",
                "display interface brief ; reboot",
                "display interface brief\nsystem-view",
                "display interface brief | include up",
                "display current-configuration",
                "display current-configuration | include flow-stat ; reboot",
                "display current-configuration | include flow-stat\nsystem-view",
                "display current-configuration | include flow-stat | include up",
                "screen-length 0 temporary",
                "screen-length 0",
                "",
                " display interface brief",
            )
        for (cmd in rejected) {
            assertFalse(SwitchCliCommands.isAllowed(cmd), "不应允许命令：$cmd")
            assertThrows(IllegalArgumentException::class.java) { SwitchCliCommands.requireAllowed(cmd) }
        }
        assertEquals(
            setOf(
                "display interface brief",
                "display interface",
                "display current-configuration | include flow-stat",
            ),
            SwitchCliCommands.ALLOWED,
        )
    }

    @Test
    @DisplayName("SshCliConfig.toString 不含口令；非法参数在构造期拒绝")
    fun configMasksPassword() {
        val cfg =
            SshCliConfig(
                host = "192.0.2.21",
                username = "readonly",
                password = "super-secret-password",
                hostKeyPolicy = HostKeyPolicy.Fingerprints(setOf("SHA256:abc")),
            )
        val text = cfg.toString()
        assertFalse(text.contains("super-secret-password"), text)
        assertTrue(text.contains("password=***"), text)
        assertEquals(22, cfg.port)
        assertThrows(IllegalArgumentException::class.java) {
            SshCliConfig(host = "", username = "u", password = "p")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SshCliConfig(host = "h", port = 70000, username = "u", password = "p")
        }
    }
}
