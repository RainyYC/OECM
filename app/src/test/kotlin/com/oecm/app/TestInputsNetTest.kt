/*
 * OECM — app (test)
 * ★★ 钉住 `:app:test` 的**非 Kotlin 输入声明**（t59：这里曾经给出假绿）
 *
 * ============================================================================
 * 【要钉的那条性质】
 *
 * 本模块有三张扫描网读**非 Kotlin** 文件（面板 JS、以及 `TrackedSources` 走的
 * "跟踪清单里每一个文件"）。Gradle 若不知道它们是输入，就会发生：
 *
 *   只改 JS（不动任何 Kotlin）⇒ `./gradlew :app:test` ⇒ UP-TO-DATE / FROM-CACHE
 *   ⇒ **网没跑，却报 BUILD SUCCESSFUL**。
 *
 * 实测复现（修之前）：把面板 `STATUS_STYLE` 的 `SKIPPED_UNUSED` 键改名 —— 那正是 N2 要防的
 * "漏登记状态" —— 不带 `--rerun-tasks` 时 `：app:test` 是 UP-TO-DATE + BUILD SUCCESSFUL。
 * CI 上更隐蔽：构建缓存直接把上一次的 PASS 还回来（同一个提交、JS 变了、Kotlin 没变）。
 *
 * 【为什么用"读构建脚本"这种看起来糙的办法】
 *   这条性质是**构建配置**的性质，而 JUnit 用例拿不到 Gradle 的任务图——
 *   要在单测里断言它，只有两条路：
 *     ① 读构建脚本，断言"声明覆盖了网真正读的路径"（本文件）；
 *     ② 起一个嵌套 Gradle 去验 UP-TO-DATE/重跑（在测试里跑 Gradle 会把测试变成
 *        分钟级、且依赖构建环境，得不偿失）。
 *   ⇒ 选 ①，但把它做得**不能自欺**：
 *     · 声明里的每条路径必须**真的存在**（写错的路径不会报错，只会静默失效）；
 *     · 声明的路径必须与**网实际读的路径**逐字一致（来源是网自己的源码文本，
 *       网改了读哪个文件，本文件就跟着断言新路径 —— 不用人工维护第二份清单）；
 *     · 判据自己带**自检**：把声明从脚本文本里删掉，判据必须报出来（否则本文件恒绿）。
 * ============================================================================
 */
package com.oecm.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

class TestInputsNetTest {
    private fun repoRoot(): Path {
        var p: Path? = Path.of("").toAbsolutePath()
        while (p != null) {
            if (Files.isRegularFile(p.resolve("settings.gradle.kts"))) return p
            p = p.parent
        }
        error("从 ${Path.of("").toAbsolutePath()} 上溯找不到仓库根（settings.gradle.kts）")
    }

    private fun buildScript(): String = Files.readString(repoRoot().resolve("app/build.gradle.kts"))

    private fun netSource(): String =
        Files.readString(repoRoot().resolve("app/src/test/kotlin/com/oecm/app/StatusConsumerNetTest.kt"))

    /**
     * 只留**代码**：去掉整行注释。
     *
     * ⚠️ 踩过：本文件第一版把注释里那句"不用 `inputs.dir(\"tools\")`"也当成声明扫到了
     *    ⇒ 判据在自己的说明文字上变红。**解析构建脚本时，注释不是构建行为的一部分。**
     */
    private fun codeOnly(script: String): String =
        script.lines().filterNot { it.trimStart().startsWith("//") }.joinToString("\n")

    /** 构建脚本里所有 `inputs.file(...)` / `inputs.files(...)` 的**实参文本**（只看代码）。 */
    private fun declaredInputArgs(script: String): List<String> =
        Regex("""inputs\.(?:file|files)\(([^)]*)\)""")
            .findAll(codeOnly(script))
            .map { it.groupValues[1].trim() }
            .toList()

    /**
     * 脚本里 `val <名字> = …file("<路径字面量>")…` 的映射。
     *
     * 声明往往写成 `inputs.file(panelClientJs)`（引用变量），**不是**字面写路径 ——
     * 所以判据必须先解析出"这个变量指向哪条路径"，否则会得出"没声明"的错误结论。
     */
    private fun valToLiteral(script: String): Map<String, String> =
        Regex("""val\s+(\w+)\s*=[^\n]*?file\(\"([^\"]+)\"\)""")
            .findAll(codeOnly(script))
            .associate { it.groupValues[1] to it.groupValues[2] }

    /** 脚本里是否把"路径字面量 [literal]"声明成了输入（支持"声明引用变量"的写法）。 */
    private fun inputsContainPath(
        script: String,
        literal: String,
    ): Boolean {
        val vals = valToLiteral(script)
        return declaredInputArgs(script).any { arg ->
            arg.contains("\"$literal\"") || vals.any { (name, path) -> path == literal && arg.contains(name) }
        }
    }

    /**
     * 面板 JS 的路径：**从网自己的源码里取**（唯一事实来源）。
     *
     * ⚠️ 不在这里写死路径：网若改成读别处，本判据必须跟着改断言对象，
     *    否则"声明覆盖了网的读取集"会退化成"声明覆盖了我记得的那个路径"。
     */
    private fun panelJsPathReadByNet(netSource: String): String =
        Regex("""resolve\("([^"]*\.js)"\)""").find(netSource)?.groupValues?.get(1)
            ?: error("网里找不到 `resolve(\"….js\")` —— 面板源路径的取法变了，请同步本文件")

    // ========================================================================
    // 一、面板 JS（N2/N3 直读的那份）
    // ========================================================================

    @Test
    @DisplayName("★★ 网读的面板 JS 必须是 :app:test 的输入声明（且路径逐字一致、文件真的存在）")
    fun `panel js read by the net is declared as a test input`() {
        val script = buildScript()
        val net = netSource()
        val jsPath = panelJsPathReadByNet(net)

        // ① 文件真的存在：写错一个字符的声明**不会报错**，只会让这条输入永远"对不上"（静默失效）
        assertTrue(
            Files.isRegularFile(repoRoot().resolve(jsPath)),
            "网读的面板 JS 不存在：$jsPath（声明里的路径打错时不会报错，只会静默失效）",
        )
        // ② 声明覆盖它（逐字一致）
        assertTrue(
            inputsContainPath(script, jsPath),
            "app/build.gradle.kts 没有把 `$jsPath` 声明成输入 ⇒ 只改这份 JS 时 `:app:test` " +
                "会 UP-TO-DATE / FROM-CACHE，**网没跑却报绿**（t59）。声明见脚本里的 " +
                "`inputs.file(panelClientJs)`。",
        )
        // ③ 反向：网真的在**读内容**（不是只判断存在性）——否则"声明成输入"这条要求就失去理由
        assertTrue(
            Regex("""Files\.readString\(\s*js\s*\)""").containsMatchIn(net) || net.contains("readString(js)"),
            "网不再读 JS 内容了？那本判据的前提没了，请连同 t59 的说明一起重新审视",
        )
    }

    // ========================================================================
    // 二、跟踪清单（三张扫描网读的是"清单里每一个文件"）
    // ========================================================================

    @Test
    @DisplayName("★★ 跟踪清单也必须是输入（只声明 client.js 等于没修：改别的 JS/改 .kt 时网照样不跑）")
    fun `tracked sources are declared as a test input`() {
        val script = buildScript()

        assertTrue(
            declaredInputArgs(script).any { it.contains("trackedSources") },
            "app/build.gradle.kts 没有把跟踪清单声明成输入（`inputs.files(trackedSources)`）—— " +
                "`MarkerWhitelistScanTest` / `StatusConsumerNetTest`(N5/N6) / `PropertiesPathLintTest` " +
                "读的是**清单里每一个文件**，只声明 client.js 覆盖不到它们（t59 的 ③ 结论）。",
        )
        // 清单要来自 git（与测试里的 `TrackedSources` 同一个机制）：换成"目录遍历"会把
        // `.worktrees/<别的分支>`、构建产物一起卷进来 —— 那正是 t56 修掉的那类缺陷。
        assertTrue(
            Regex("""ls-files""").containsMatchIn(script),
            "跟踪清单必须用 `git ls-files` 取（与 TrackedSources 同机制）；" +
                "目录遍历会把别的 worktree 与构建产物卷进来（t56）。",
        )
    }

    // ========================================================================
    // 三、通过系统属性喂给测试的插件 jar（同族缺陷的第二处）
    // ========================================================================

    @Test
    @DisplayName("★ 两个通过系统属性喂给测试的插件 jar 路径也是输入（系统属性本身不是 Gradle 输入）")
    fun `plugin jars handed over via system properties are inputs too`() {
        val script = buildScript()
        val args = declaredInputArgs(script)

        assertTrue(
            args.any { it == "jar" || it.contains("checkItemMainJar") },
            "主插件 jar 没被声明成输入（`inputs.file(jar)`）—— 测试通过 `-Doecm.checkitem.jar` 读它，而系统属性不是 Gradle 输入。实际声明：$args",
        )
        assertTrue(
            args.any { it.contains("checkItemExtraJars") } || args.any { it.contains("extraJarsDir") },
            "额外插件 jar 目录没被声明成输入（`inputs.files(fileTree(...))`）",
        )
    }

    // ========================================================================
    // 四、不许把声明做"宽"（那是另一个方向的坏：无关改动每次都重跑）
    // ========================================================================

    @Test
    @DisplayName("★ 不许用目录级输入（`inputs.dir(\"tools\")` 会把 node_modules / 构建产物卷进来）")
    fun `no over-broad directory inputs for the scan sources`() {
        val script = buildScript()
        val dirArgs = Regex("""inputs\.dir\(([^)]*)\)""").findAll(codeOnly(script)).map { it.groupValues[1] }.toList()

        assertTrue(
            dirArgs.none { it.contains("\"tools\"") || it.contains("'tools'") },
            "不许把整个 `tools/` 声明成输入：目录级输入会把 node_modules、构建产物一起算进去 ⇒ " +
                "无关改动也重跑，增量能力被废掉（验收第三组正是防这个）。实际：$dirArgs",
        )
    }

    // ========================================================================
    // 五、判据自检（"网必须有牙"：不依赖去改构建脚本做变异）
    // ========================================================================

    @Test
    @DisplayName("★★ 判据自检：把声明从脚本文本里删掉，本判据必须报出来（否则本文件恒绿）")
    fun `the check itself has teeth`() {
        val script = buildScript()
        val jsPath = panelJsPathReadByNet(netSource())
        assertTrue(inputsContainPath(script, jsPath), "前提：删之前声明是在的")

        // 模拟变异：删掉那两行声明（正是工具做的那种变异）
        val mutated =
            script
                .replace("""    inputs.file(panelClientJs).withPropertyName("panelClientJs")""", "")
                .replace("""    inputs.files(trackedSources).withPropertyName("repoTrackedSources")""", "")
        assertFalse(
            mutated == script,
            "自检失败：没能在脚本文本里找到那两行声明 —— 判据的匹配方式已经与脚本脱节，" +
                "本文件正在**假绿**（请把这里改成按新写法匹配）",
        )
        assertFalse(inputsContainPath(mutated, jsPath), "自检失败：删掉声明后本判据仍认为它被声明了")
        assertEquals(
            emptyList<String>(),
            declaredInputArgs(mutated).filter { it.contains("trackedSources") },
            "自检失败：删掉声明后仍能解析出 trackedSources",
        )
    }
}
