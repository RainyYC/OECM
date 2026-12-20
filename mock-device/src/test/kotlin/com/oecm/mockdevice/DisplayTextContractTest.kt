/*
 * OECM — mock-device (test)
 * ★ 展示文本契约的**运行期断言**：横幅 / `--help` / 场景说明 / 错误消息都是纯文本
 *
 * ============================================================================
 * 【为什么挂在"发射点"而不是"扫源码"】
 *
 * 扫源码会撞上**必须保留的假阳性**（脱敏掩码 `***`、正则字面量…），而断言"发出去的东西"
 * 是精确的。故这里断言的是**真正会被 println / 异常消息发出去**的那几个值：
 *   · `bannerLines(handle, scenario)`（启动横幅的每一行——与打印分开正是为了能断言它）；
 *   · `Main.USAGE`（`--help` 的正文）；
 *   · `MockScenarios` 的场景说明与 `provenance`（`--list-scenarios` 与横幅都会打印它）；
 *   · `HostKey.loadOrCreate` 那条"临时密钥"横幅走的是同一个 `bannerLines`（两种形态都测）。
 *
 * ⚠️ 这正是 t37 自己写下的那段横幅（`**错误凭据会被拒绝**`…）——**自己的账自己清**。
 * ============================================================================
 */
package com.oecm.mockdevice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class DisplayTextContractTest {
    private fun handle(
        @TempDir dir: Path,
        persistent: Boolean = true,
    ): Pair<MockDeviceHandle, MockScenario> {
        val scenario = MockScenarios.of("real-field")
        val device =
            startMockDevice(
                scenario.config(
                    port = 0,
                    username = "mockuser",
                    password = "mockpass",
                    hostKeyPath = if (persistent) dir.resolve("hostkey.ser") else null,
                ),
            )
        // 横幅用的是"已启动的设备"这个句柄；这里真起一次设备（端口 0），拿到真指纹与真路径
        return device to scenario
    }

    @Test
    @DisplayName("★★ 启动横幅（持久主机密钥形态）逐行都是纯文本")
    fun `banner with persistent host key is plain text`(
        @TempDir dir: Path,
    ) {
        val (device, scenario) = handle(dir)
        device.use {
            val lines = bannerLines(device, scenario)
            assertTrue(lines.size >= 12, "横幅应当有十几行：$lines")
            // 对照：关键信息真的在（空横幅也能"不含记号"）
            assertTrue(lines.any { it.startsWith("指纹      :") }, "$lines")
            assertTrue(lines.any { it.contains("重建不变".replace("重建", "重启")) }, "$lines")
            assertTrue(lines.any { it.contains("hostKey.fingerprints") }, "$lines")
            PlainText.assertPlainLines("启动横幅（持久密钥）", lines)
        }
    }

    @Test
    @DisplayName("★★ 启动横幅（临时密钥形态）逐行都是纯文本 —— 那种形态会额外多两行警示")
    fun `banner with ephemeral host key is plain text`(
        @TempDir dir: Path,
    ) {
        val (device, scenario) = handle(dir, persistent = false)
        device.use {
            val lines = bannerLines(device, scenario)
            assertTrue(lines.any { it.contains("主机密钥 : 临时") }, "$lines")
            assertTrue(lines.any { it.contains("只能用 AcceptAny") }, "$lines")
            PlainText.assertPlainLines("启动横幅（临时密钥）", lines)
        }
    }

    @Test
    @DisplayName("★ `--help` 正文（Main.USAGE）是纯文本")
    fun `usage is plain text`() {
        val usage = MainOptions.USAGE
        assertTrue(usage.contains("--scenario"), "用法应列出场景参数：$usage")
        assertTrue(usage.contains("--no-persistent-host-key"), "用法应列出信任锚开关：$usage")
        PlainText.assertPlain("MainOptions.USAGE（--help 正文）", usage)
    }

    @Test
    @DisplayName("★ 六个场景的说明与 provenance（横幅与 --list-scenarios 都会打印）都是纯文本")
    fun `scenario descriptions are plain text`() {
        // 逐字钉死场景表（新增/删除场景必须有意为之：这行是唯一会因此变红的地方之一）。
        assertEquals(
            listOf("healthy", "sample", "real-field", "sentry-converging", "alarms", "alarms-present"),
            MockScenarios.names,
        )
        MockScenarios.names.forEach { name ->
            val s = MockScenarios.of(name)
            PlainText.assertPlain("场景 $name 的 name", s.name)
            PlainText.assertPlain("场景 $name 的 headline", s.headline)
            PlainText.assertPlain("场景 $name 的 provenance", s.provenance)
            PlainText.assertPlain("场景清单 describe()", MockScenarios.describe())
        }
        // ★ real-field 的 provenance 里写着内网实测事实（t37 的账），抽一处对照
        assertTrue(
            MockScenarios.of("real-field").provenance.contains("topologies=126"),
            "real-field 的 provenance 应写明内网实测事实：${MockScenarios.of("real-field").provenance}",
        )
    }

    @Test
    @DisplayName("★ 启动失败与用法错误的**异常消息**也是纯文本（运维最先看到的那一行）")
    fun `failure messages are plain text`() {
        val badScenario = runCatching { MockScenarios.of("nope") }
        assertTrue(badScenario.isFailure, "未知场景应当被拒（由 MockScenarios.of 拒绝）")
        PlainText.assertPlain("未知场景的消息", badScenario.exceptionOrNull()!!.message ?: "")
        // 未知场景也必须能列出可选项（否则运维只能猜）
        assertTrue(
            (badScenario.exceptionOrNull()!!.message ?: "").contains("real-field"),
            "拒绝消息里应列出可选场景：${badScenario.exceptionOrNull()!!.message}",
        )

        val unknownArg = runCatching { MainOptions.parse(arrayOf("--nope")) }
        assertTrue(unknownArg.isFailure, "未知参数应当被拒")
        PlainText.assertPlain("未知参数的消息", unknownArg.exceptionOrNull()!!.message ?: "")
    }
}
