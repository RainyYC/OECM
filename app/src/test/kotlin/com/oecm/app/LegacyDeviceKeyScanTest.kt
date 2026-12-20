/*
 * OECM — app (test)
 * 守卫：**测试里不许再用"配置里的设备"这条已被删除的路径**（t82）
 *
 * ============================================================================
 * 【为什么需要这条网】
 *
 *   `t80` 删掉了"配置里的设备"（`devices.<id>.<字段>`），改为**设备表**唯一来源；
 *   遗留键会**响亮失败**（这是对的）。但那个失败只在**装配那一刻**发生 ⇒
 *   用旧写法造夹具的用例，会在"跑起来之后"才红，而且是**分散**红。
 *
 *   ★ 真实教训（t81×t80 的合并互作用）：两笔**各自都绿**，合并后 4 条红 ——
 *     根因就是测试夹具还在写 `devices.<id>.*`。
 *     这条网把"**已经删掉的配置路径还在被测试使用**"变成一次**廉价的静态检查**：
 *     不必等装配失败，扫一眼源码就知道。
 *
 * ============================================================================
 * 【形态：白名单 + 逐条理由，多一条少一条都红】
 *
 *   唯一的例外是 `DeviceSourceTest`：它**故意**用遗留键去断言"响亮失败"
 *   —— 那是 t80 机制的守卫，删了它等于把机制的保护拆掉。
 *   ⇒ 允许清单必须**恰好等于**扫出来的集合：多一处 = 有人又用了旧路径；
 *     少一处 = 那条守卫用例被删了（同样是变更）。
 * ============================================================================
 */
package com.oecm.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

class LegacyDeviceKeyScanTest {
    @Test
    @DisplayName("★★ 测试源里不许再用已删除的配置设备路径（白名单逐条给理由，多一条少一条都红）")
    fun `no test uses the deleted config-device keys`() {
        val root = repoRoot()
        // ★ 只扫**本仓库跟踪的**测试源：`Files.walk` 会走进 `.worktrees/<别的分支>`
        //   （t56 的教训：那样会让本网"本地红、CI 绿"）。
        val testSources =
            TrackedSources
                .trackedKtSources(root, "/src/test/")
                .map { root.relativize(it).toString().replace('\\', '/') }
        assertTrue(testSources.size >= 40, "扫到的测试源太少（${testSources.size}）—— 扫描本身可能失效")

        // 形态：**字符串字面量**里的 `devices.<id>.<字段>`（跳过注释行）
        val pattern = Regex(""""devices\.[A-Za-z]""")
        val offenders =
            testSources
                .flatMap { rel ->
                    Files.readAllLines(root.resolve(rel)).mapIndexedNotNull { i, line ->
                        val code = line.trim()
                        val isComment = code.startsWith("*") || code.startsWith("//") || code.startsWith("/*")
                        if (!isComment && pattern.containsMatchIn(line)) rel to (i + 1) else null
                    }
                }.toSet()

        // 允许清单：**每一处都要写明它是什么**。
        val allowed =
            mapOf(
                "app/src/test/kotlin/com/oecm/app/DeviceSourceTest.kt" to
                    "故意用遗留键断言「响亮失败」—— 它是 t80 那条机制的守卫，不是旧写法残留",
            )
        val foundFiles = offenders.map { it.first }.toSet()
        assertEquals(
            allowed.keys,
            foundFiles,
            "「配置里的设备」已被删除：测试里再用 `devices.<id>.<字段>` 会在**装配期**红。\n" +
                "· 新增的命中 ⇒ 请改用设备表：`oecm.devices.dir` + `DeviceFixtures.seed(...)`；\n" +
                "· 允许清单里的文件消失 ⇒ 那条「响亮失败」守卫被删了（同样是变更，请确认）。\n" +
                "实测=$offenders",
        )
        allowed.forEach { (file, why) ->
            assertTrue(why.length >= 12, "每条豁免都要写明它是什么：$file")
            assertTrue(Files.isRegularFile(root.resolve(file)), "豁免清单里的文件不存在：$file")
        }
    }

    private fun repoRoot(): Path {
        var p: Path = Path.of("").toAbsolutePath()
        while (!Files.exists(p.resolve(".git"))) {
            p = p.parent ?: error("找不到仓库根（.git）")
        }
        return p
    }
}
