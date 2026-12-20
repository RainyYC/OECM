/*
 * OECM — app (test)
 * **`oecm.session.hostKey.*` 到底管什么**（t84）
 *
 * ============================================================================
 * 【本文件要钉住的那条事实】
 *   这族键**只管插件会话（写通道）**，**不是设备的信任锚**：
 *   真机巡检（`check run` / `serve --check` / 触发 / 审批执行）走的是
 *   `InspectionRunner → DeviceRegistry.decide()` ⇒ **设备表里的指纹**。
 *
 *   旧名字 `oecm.device.hostKey.*` 让运维**以为**给设备配了锚，而设备根本不看它
 *   ⇒ 与 `devices.*`（t80）是**同一种病**：一个看起来在做事、其实不起作用的配置键。
 * ⇒ 改名 + 旧名**响亮失败**（不是静默忽略），并补**行为级**守卫（配了会话锚也不能放行没锚的设备）。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.device.ConnectDecision
import com.oecm.host.device.DeviceRegistry
import com.oecm.host.device.RefusalReason
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class SessionHostKeyScopeTest {
    private fun cfgWith(
        dir: Path,
        lines: List<String>,
    ): Path {
        val cfg = dir.resolve("app.properties")
        Files.writeString(cfg, lines.joinToString("\n") + "\n")
        return cfg
    }

    // ========================================================================
    // 一、旧名字 ⇒ 响亮失败（配置键 与 环境变量 两条路都要）
    // ========================================================================

    @Test
    @DisplayName("★ 旧配置键 `oecm.device.hostKey.*` ⇒ **启动失败**，且说清它到底管什么")
    fun `old config key fails loud`(
        @TempDir dir: Path,
    ) {
        val cfg =
            cfgWith(
                dir,
                listOf("oecm.device.hostKey.fingerprints=SHA256:AAAA"),
            )
        val e = assertThrows<ConfigException> { AppConfigLoader.load(configPath = cfg, env = emptyMap()) }
        assertTrue(e.message!!.contains("已改名"), "要说清这是**改名**：${e.message}")
        assertTrue(e.message!!.contains("不是设备的信任锚"), "要把误解正面说破：${e.message}")
        assertTrue(e.message!!.contains("设备表"), "要指出设备锚在哪：${e.message}")
        assertTrue(e.message!!.contains("oecm.session.hostKey.fingerprints"), "要给出新名字：${e.message}")
    }

    @Test
    @DisplayName("★ 旧环境变量 `OECM_HOSTKEY_*` ⇒ 同样**启动失败**（env 这条路不能静默生效/静默失效）")
    fun `old env name fails loud`(
        @TempDir dir: Path,
    ) {
        val cfg = cfgWith(dir, listOf("oecm.plugins.dir=${dir.resolve("plugins").asPropsValue()}"))
        val e =
            assertThrows<ConfigException> {
                AppConfigLoader.load(configPath = cfg, env = mapOf("OECM_HOSTKEY_KNOWN_HOSTS" to "/etc/known_hosts"))
            }
        assertTrue(e.message!!.contains("OECM_HOSTKEY_KNOWN_HOSTS"), e.message!!)
        assertTrue(e.message!!.contains("OECM_SESSION_HOSTKEY_KNOWN_HOSTS"), "要给出新名字：${e.message}")
    }

    @Test
    @DisplayName("★ 反向对照：新名字照常解析（改名不是把能力删了）")
    fun `new name still works`(
        @TempDir dir: Path,
    ) {
        val cfg = cfgWith(dir, listOf("oecm.session.hostKey.fingerprints=SHA256:AAAA"))
        val config = AppConfigLoader.load(configPath = cfg, env = emptyMap())
        assertTrue(config.hostKey.isConfigured, "新名字必须照常生效")
    }

    // ========================================================================
    // 二、★★ 行为级守卫：它**管不到设备**
    // ========================================================================

    @Test
    @DisplayName("★★★ 配了会话锚，**没锚的设备**照样被拒（证明这族键对设备无作用）")
    fun `session anchor cannot admit a device`(
        @TempDir dir: Path,
    ) {
        // 设备表里放一台**没有指纹**的设备（= 还没确认信任锚）
        DeviceFixtures.seed(dir, "PORT1", host = "10.1.2.3")
        val cfg =
            cfgWith(
                dir,
                listOf(
                    "oecm.devices.dir=${DeviceFixtures.devicesDir(dir).asPropsValue()}",
                    "oecm.credentials.file=${dir.resolve("oecm-credentials.tsv").asPropsValue()}",
                    // ★ 会话锚配得很"实"（甚至给了一个像样的指纹）
                    "oecm.session.hostKey.fingerprints=SHA256:port1-anchor",
                ),
            )
        val config = AppConfigLoader.load(configPath = cfg, env = emptyMap())
        val store =
            com.oecm.host.device
                .SqliteDeviceTable(
                    com.oecm.host.store.SqliteStore
                        .open(dir.resolve("oecm.db")),
                )
        val catalog = DeviceCatalog(store = store)

        // 设备那条路的判据：只看设备表里的指纹
        val decision = DeviceRegistry.of(catalog.profiles()).decide("PORT1") { null }
        assertEquals(
            RefusalReason.HOST_KEY_UNCONFIGURED,
            (decision as ConnectDecision.Refused).reason,
            "★ 会话锚再漂亮也不能当设备的锚：设备锚只认设备表里的指纹（t80/t84）",
        )
        // 而且触发路径给的是 409（P7），不是"放行"
        assertEquals(
            PreflightResult.NotTrusted("PORT1"),
            InspectionPreflight.check(config, "PORT1", emptyMap(), catalog),
            "在表里但没锚 ⇒ NotTrusted（上层回 409 trust_not_confirmed）",
        )
    }

    @Test
    @DisplayName("★ 反向对照：同样的会话锚 + 设备表里**有**指纹 ⇒ 判据放行（差别只在设备表）")
    fun `device anchor decides, not the session anchor`(
        @TempDir dir: Path,
    ) {
        // ⚠️ 锚之后还有"凭据取不到"那一关 ⇒ 反向对照必须把凭据也给上
        DeviceFixtures.seedWithCredential(dir, "PORT1", host = "10.1.2.3", fingerprint = "SHA256:port1-anchor")
        val cfg =
            cfgWith(
                dir,
                listOf(
                    "oecm.devices.dir=${DeviceFixtures.devicesDir(dir).asPropsValue()}",
                    "oecm.credentials.file=${dir.resolve("oecm-credentials.tsv").asPropsValue()}",
                    // 会话锚给一个**完全不同**的指纹 —— 它不该影响设备判据
                    "oecm.session.hostKey.fingerprints=SHA256:something-else",
                ),
            )
        val config = AppConfigLoader.load(configPath = cfg, env = emptyMap())
        val catalog =
            DeviceCatalog(
                store =
                    com.oecm.host.device.SqliteDeviceTable(
                        com.oecm.host.store.SqliteStore
                            .open(dir.resolve("oecm.db")),
                    ),
            )
        val decision = DeviceRegistry.of(catalog.profiles()).decide("PORT1") { "x" }
        assertTrue(
            decision is ConnectDecision.Allowed,
            "设备表里有锚就该放行（会话锚写的是别的指纹，不该掺和进来）：$decision",
        )
    }
}
