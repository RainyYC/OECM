/*
 * OECM — app (test)
 * `check run` / `serve --check` 共用的测试世界
 *
 * ============================================================================
 * 【为什么抽出来，而不是各写一份】
 *
 * 这两条命令走的是**同一条**巡检路径（档案 → 准入 → 配置 → 计划 → 传输 → 引擎），
 * 差别只在"跑完之后怎么办"。若两个测试文件各建一份"世界"，那么：
 *   · 夹具一改动（例如新增一个必填配置键），只有一份会跟上；
 *   · 于是另一条路径的用例会以一种**看起来是它自己的问题**的方式失败，
 *     或者更糟——**继续绿着**，但测的已经不是产品的世界了。
 * 故"世界怎么搭"只写一份；两个测试文件各自只关心"跑完之后的行为"。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.security.CredentialStore
import com.oecm.host.security.DeviceCredential
import com.oecm.host.security.Secret
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import java.nio.file.Files
import java.nio.file.Path

internal object CheckFixtures {
    /** 临时目录（调用方负责删；[deleteTree] 是配套）。 */
    fun tempDir(prefix: String = "oecm-check-"): Path = Files.createTempDirectory(prefix)

    /** 递归删除（尽力而为：测试清理失败不该盖过断言失败）。 */
    fun deleteTree(dir: Path) {
        runCatching {
            Files.walk(dir).use { s ->
                s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
            }
        }
    }

    /**
     * §14 判据配置。
     *
     * ⚠️ 从 `app/src/main/resources/checks-sample.yaml` **复制**，而不是在测试里另写一份：
     *    手工验收（`gradlew :app:run --args="check run PORT1 --mock"`）用的就是那份，
     *    两处各写一份迟早会分叉——而"手工能跑、测试不能跑"是最浪费时间的形态。
     */
    fun writeChecksYaml(
        dir: Path,
        transform: (String) -> String = { it },
    ): Path {
        val f = dir.resolve("checks.yaml")
        val fromClasspath =
            requireNotNull(javaClass.getResource("/checks-sample.yaml")) {
                "缺少 app/src/main/resources/checks-sample.yaml（§14 示例配置）"
            }
        Files.write(f, transform(Files.readString(Path.of(fromClasspath.toURI()))).toByteArray())
        return f
    }

    /**
     * 配置 + **一台设备进设备表**（t80：设备只有一个来源），外加 [extra] 行。
     *
     * ★ 默认给这台设备**锚**但不给凭据 ⇒ "凭据取不到"这条拒绝路径天然成立；
     *   需要它能连通的用例自己调 [storeMockCredential]（默认键已改成设备 id `PORT1`）。
     *
     * @param extra 追加行（如只读 HTTP 面的 `oecm.web.*`）。⚠️ 值里的路径必须走
     *        `.asPropsValue()`：`Properties.load` 会把 `\` 当转义吃掉（有专门扫描测试盯这条）。
     */
    fun writeConfig(
        dir: Path,
        checksYaml: Path,
        extra: List<String> = emptyList(),
    ): Path {
        val cfg = dir.resolve("app.properties")
        // ⚠️ 用行列表拼装而不是一个多行字面量：`extra` 是可变的追加行，
        //    而多行字面量 + 追加最容易在图省事时把某个键漏进/漏出。
        val lines =
            listOf(
                "oecm.plugins.dir=" + dir.resolve("plugins").asPropsValue(),
                "oecm.checks.config=" + checksYaml.asPropsValue(),
            ) + extra
        DeviceFixtures.seed(dir, "PORT1", host = "127.0.0.1", port = 830, fingerprint = "SHA256:port1-anchor")
        Files.write(cfg, (lines.filter { it.isNotBlank() }.joinToString("\n") + "\n").toByteArray())
        return cfg
    }

    /** 真插件 jar（由 Gradle 通过系统属性下发；缺失即失败，不跳过）。 */
    fun checkItemJar(): Path {
        val raw = System.getProperty("oecm.checkitem.jar")
        assertNotNull(raw, "缺少 -Doecm.checkitem.jar（应由 app/build.gradle.kts 下发）")
        val p = Path.of(raw!!)
        assertTrue(Files.isRegularFile(p), "plugin-checkitem 的 jar 不存在：$p（请先 :plugin-checkitem:jar）")
        return p
    }

    /**
     * 九个检查项插件的 jar：主 jar（#3）+ 每项一个的额外 jar（#1/#2/#4/#5/#6/#9/#10/#11）。
     *
     * ⚠️ 缺任何一个都要**失败**而不是跳过：少一个插件会让那一项变成 NO_IMPLEMENTATION，
     *    于是"示例跑得全"这条证据静默消失，而报告仍然"绿着"。
     *    ⚠️ 对 #9 还有第二种失效：它的 jar 缺席 ⇒ 它对 §14 键的**声明**也不存在 ⇒
     *      配置里的 `role_rules` 被当成"靠兜底集识别"（假警报）。故这里的条目数不能放宽。
     */
    fun checkItemJars(): List<Path> {
        val dirRaw = System.getProperty("oecm.checkitem.pluginJarsDir")
        assertNotNull(dirRaw, "缺少 -Doecm.checkitem.pluginJarsDir（应由 app/build.gradle.kts 下发）")
        val dir = Path.of(dirRaw!!)
        val extra =
            if (Files.isDirectory(dir)) {
                Files.list(dir).use { s -> s.filter { it.fileName.toString().endsWith(".jar") }.sorted().toList() }
            } else {
                emptyList()
            }
        assertEquals(
            10,
            extra.size,
            // ⚠️ t22：+1 —— #7（当前告警）现在也有实现（plugin-checkitem-alarm）。
            "额外插件 jar 应为 10 个（#1/#2/#4/#5/#6/#7/#8/#9/#10/#11）：$extra" +
                "（请先跑 :plugin-checkitem:pluginJars；数目对不上说明「每项一个 jar」被打包改动破坏）",
        )
        return listOf(checkItemJar()) + extra
    }

    /** 把十一个插件 jar（主 jar + 十个单项）都放进插件目录（用各自的 jar 文件名，避免同名覆盖）。 */
    fun installAllPlugins(pluginsDir: Path): List<Path> {
        Files.createDirectories(pluginsDir)
        return checkItemJars().map { jar ->
            val target = pluginsDir.resolve(jar.fileName.toString())
            Files.copy(jar, target)
            target
        }
    }

    /** 放一份设备凭据进凭据库（mock 设备的账号口令）。 */
    fun storeMockCredential(storeKey: String = "PORT1") {
        CredentialStore.store(DeviceCredential(storeKey, "mockuser", Secret.of("mockpass".toCharArray())))
    }
}
