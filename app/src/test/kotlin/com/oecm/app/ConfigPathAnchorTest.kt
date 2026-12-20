/*
 * OECM — app (test)
 * ★★ 配置里"读的是哪个文件"不许取决于**站在哪个目录**（t76）
 *
 * ============================================================================
 * 【这条用例防的是一类缺陷：本地红 / CI 绿】
 *
 * 事故现场（t74 合并时，可复现）：`./gradlew build --rerun-tasks` ⇒ **91 条失败**，全是
 * `凭据库文件权限必须是 0600…：oecm-credentials.tsv —— 令牌文件权限过宽（rw-r--r--）`；
 * **删掉 `app/oecm-credentials.tsv` ⇒ 同一条命令 BUILD SUCCESSFUL**。
 *
 * 根因有两层，缺一不可：
 *   ① `AppConfig.credentialsFile` 的默认值曾是 `Path.of("oecm-credentials.tsv")` = **相对 cwd**，
 *      而测试的 cwd 是**模块目录** ⇒ 库落在 `app/` 里（套件不幂等、测试之间共享同一个库）；
 *   ② ★★ 那个产物**被 git 跟踪了** ⇒ **每次检出都会出现**，而 git 只还原"可执行位"、
 *      不还原 0600 ⇒ 检出后是 **0644**（umask 022）⇒ 0600 检查**拒绝启动**。
 *      CI 的 umask 是 077 时它恰好是 0600 ⇒ **本地红、CI 绿**：
 *      "同一个提交、两台机器两个结果"，而差异来自**检出产物的权限**，不是代码。
 *
 * 【t76 定死的语义（一句话判据）】
 *   **从任何目录启动，只要配置文件相同，就读同一个凭据库（和同一个设备表）。**
 *   · 相对路径（含默认值）一律以**配置文件所在目录**为锚；
 *   · **没有配置文件** ⇒ 相对路径/默认值**响亮失败**（`ConfigException` 说清怎么配），
 *     绝不退回 cwd —— 那会让"我读的是哪个库"取决于启动目录（§9.2 的语境里是安全问题）。
 * ============================================================================
 */
package com.oecm.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class ConfigPathAnchorTest {
    private fun repoRoot(): Path {
        var p: Path? = Path.of("").toAbsolutePath()
        while (p != null) {
            if (Files.isRegularFile(p.resolve("settings.gradle.kts"))) return p
            p = p.parent
        }
        error("从 ${Path.of("").toAbsolutePath()} 上溯找不到仓库根")
    }

    /** 在 [dir] 下写一份最小配置（只有一条无关紧要的键，避免动到默认值）。 */
    private fun writeConfig(dir: Path): Path {
        val cfg = dir.resolve(AppConfigLoader.DEFAULT_FILE)
        Files.writeString(cfg, "oecm.scheduler.maxConcurrent=2\n")
        return cfg
    }

    // ========================================================================
    // ★ 判据本体：配置文件相同 ⇒ 同一个库（与启动目录无关）
    // ========================================================================

    @Test
    @DisplayName("★★ 从不同目录启动，只要配置文件相同 ⇒ 读到**同一个**凭据库（t76 的一句话判据）")
    fun `配置文件相同就读同一个库`(
        @TempDir root: Path,
    ) {
        val cfgDir = Files.createDirectories(root.resolve("cfg"))
        val cfg = writeConfig(cfgDir)
        val cwdA = Files.createDirectories(root.resolve("cwdA"))
        val cwdB = Files.createDirectories(root.resolve("cwdB"))

        // "起点不同"：两边的 baseDir 不同（生产里就是"从不同目录启动"）。
        val a = AppConfigLoader.load(configPath = cfg, baseDir = cwdA)
        val b = AppConfigLoader.load(configPath = cfg, baseDir = cwdB)

        assertEquals(
            a.credentialsFile,
            b.credentialsFile,
            "配置文件相同 ⇒ 凭据库必须相同；否则『我读的是哪个库』就取决于我站在哪",
        )
        assertTrue(a.credentialsFile.isAbsolute, "解析结果必须是绝对路径：${a.credentialsFile}")
        assertEquals(
            cfgDir.toAbsolutePath().normalize().resolve(com.oecm.host.security.FileCredentialVault.DEFAULT_FILE),
            a.credentialsFile,
            "默认值以**配置文件所在目录**为锚",
        )
        assertNotEquals(
            Path.of(com.oecm.host.security.FileCredentialVault.DEFAULT_FILE),
            a.credentialsFile,
            "★ 反向对照：不得退回 cwd 相对（那正是本笔要治的形态）",
        )
        // 设备表同理（同一类，一起治）
        assertEquals(a.devicesDir, b.devicesDir, "设备表也必须与启动目录无关")
        assertEquals(
            cfgDir.toAbsolutePath().normalize().resolve(com.oecm.host.device.FileDeviceTable.DIR_DEFAULT),
            a.devicesDir,
        )
    }

    @Test
    @DisplayName("★ 显式写的**相对**路径也以配置文件目录为锚（不是 cwd）")
    fun `显式相对路径以配置目录为锚`(
        @TempDir root: Path,
    ) {
        val cfgDir = Files.createDirectories(root.resolve("cfg"))
        val cfg = cfgDir.resolve(AppConfigLoader.DEFAULT_FILE)
        Files.writeString(cfg, "oecm.credentials.file=secrets/creds.tsv\noecm.devices.dir=devs\n")

        val c = AppConfigLoader.load(configPath = cfg, baseDir = Files.createDirectories(root.resolve("elsewhere")))
        assertEquals(cfgDir.toAbsolutePath().normalize().resolve("secrets/creds.tsv"), c.credentialsFile)
        assertEquals(cfgDir.toAbsolutePath().normalize().resolve("devs"), c.devicesDir)
    }

    @Test
    @DisplayName("★ 没有配置文件 ⇒ 相对路径/默认值**响亮失败**，且说清怎么配（不许退回 cwd）")
    fun `没有配置文件时响亮失败`(
        @TempDir root: Path,
    ) {
        // 内联配置（test/propertiesText）**不给锚点** = 没有配置文件
        val e =
            assertThrows(ConfigException::class.java) {
                AppConfigLoader.load(propertiesText = "oecm.scheduler.maxConcurrent=2\n")
            }
        val msg = e.message ?: ""
        assertTrue(msg.contains("没有配置文件"), "要说清是「没有配置文件」⇒ 无法确定锚点：$msg")
        assertTrue(msg.contains("--config="), "要给出第一条修法（用 --config= 启动）：$msg")
        assertTrue(msg.contains("绝对路径"), "要给出第二条修法（显式写绝对路径）：$msg")
        assertTrue(
            msg.contains("cwd") || msg.contains("站在哪个目录"),
            "要说明为什么**不**退回 cwd（否则下一个人会顺手改成相对 cwd 把它改回去）：$msg",
        )
    }

    // ========================================================================
    // ★★ 测试不许在模块目录里留产物（这一条才是防"本地红 / CI 绿"的东西）
    // ========================================================================

    @Test
    @DisplayName("★★ 跑完不留产物：凭据库/设备表既**不被 git 跟踪**，也不会被默认值建到模块目录里")
    fun `测试不在模块目录里留产物`(
        @TempDir tmp: Path,
    ) {
        val root = repoRoot()

        // ① ★ 不许被跟踪 —— 这是那次 91 条失败的**放大器**：
        //    被跟踪 ⇒ 每次检出都出现，而 git 不还原 0600（检出即 0644）⇒ 0600 检查拒绝启动
        //    ⇒ 本地 umask 022 红、CI umask 077 绿。一旦有人再 `git add -A`，这条会红。
        val tracked = TrackedSources.trackedFiles(root)
        assertTrue(tracked.size > 500, "跟踪清单太小（${tracked.size}）⇒ 这条网会假绿（git 出毛病时要大声失败）")
        val strayTracked =
            tracked.filter {
                it.endsWith("/oecm-credentials.tsv") ||
                    it.contains("/oecm-credentials.tsv") ||
                    it.endsWith("/oecm-devices") ||
                    it.contains("/oecm-devices/")
            }
        assertTrue(
            strayTracked.isEmpty(),
            "★ 凭据库/设备表是**运行期产物**，不得进 git（t76 那次 91 条失败就是检出的 0644 副本造成的）：$strayTracked",
        )

        // ② 默认值不再指向 cwd：没有锚点时**连文件都建不出来**（响亮失败 ⇒ 不可能污染模块目录）
        assertThrows(ConfigException::class.java) { AppConfigLoader.load(propertiesText = "") }

        // ③ 给了锚点 ⇒ 库落在锚点下；**模块目录**里不得出现它
        val anchored = AppConfigLoader.load(propertiesText = "", baseDir = tmp)
        assertTrue(
            anchored.credentialsFile.startsWith(tmp.toAbsolutePath().normalize()),
            "凭据库必须落在锚点下：${anchored.credentialsFile}",
        )
        assertTrue(anchored.devicesDir.startsWith(tmp.toAbsolutePath().normalize()), "${anchored.devicesDir}")
        val moduleDirs = listOf("app", "host", "session", "engine", "southbound", "plugin-loader", "mock-device")
        moduleDirs.forEach { m ->
            assertFalse(
                Files.exists(root.resolve(m).resolve("oecm-credentials.tsv")),
                "模块目录 $m/ 里出现了凭据库产物（测试不许在模块目录留产物；t76）",
            )
        }
    }
}
