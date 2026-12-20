/*
 * OECM — app（测试）
 * 防回归扫描：**路径不得裸拼进 properties 文本**
 *
 * ============================================================================
 * 【为什么要有这条"扫源码"的测试】
 *
 * 本月已经两次栽在同一件事上：`java.util.Properties.load` 把 `\` 当转义引导符，
 * Windows 路径 `C:\Users\rainy\audit.jsonl` 会被改写成别的值（`\U` 是未知转义 ⇒
 * 反斜杠被**静默丢掉**）⇒ 文件落到**错误的相对位置**。
 *
 * 第一次修了 3 处 + 加了产品侧防线；第二次又发现一处（app 的 audit 用例，
 * 它甚至**照常通过**——因为断言只看"审计链自洽"，读的是内存视图，从不看文件落在哪）。
 *
 * 教训是：**靠"下次记得扫一遍"是不够的**。这条测试把那句话变成可执行的东西：
 * 任何人再写裸路径，这里就红。
 *
 * ⚠️ 它扫的是**源码文本**，不是行为——所以它天然是"防回归网"，不是"功能测试"。
 *    漏报的可能（把它当成万能防线会误判）：变量间接拼装、跨行拼接、从别处读入的模板。
 *    故 [asPropsValue] 的 KDoc 与 docs/运行与运维.md 里的说明仍然是第一道防线，
 *    本测试是第二道。
 *
 * ⚠️ 【判据刻意保守，避免误伤】
 *    只对"**看起来是路径**的插值"报警：`${...}` 里出现 `resolve(` / `Path.of(` /
 *    `toAbsolutePath` / `toString()` / `asFile` 等，且整段没有 `.asPropsValue()`。
 *    数字、枚举、主机名之类的插值不会命中。
 */
package com.oecm.app

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.name

class PropertiesPathLintTest {
    /** 从当前目录上溯找到仓库根（含 settings.gradle.kts 的那一层）。 */
    private fun repoRoot(): Path {
        var p: Path? = Path.of("").toAbsolutePath()
        while (p != null) {
            if (Files.isRegularFile(p.resolve("settings.gradle.kts"))) return p
            p = p.parent
        }
        error("从 ${Path.of("").toAbsolutePath()} 上溯找不到仓库根（settings.gradle.kts）")
    }

    /**
     * 需要扫的源码根：所有模块的测试源集（`src/test` 与 `src/loaderTest`）。
     *
     * ⚠️ 用**显式循环**而不是嵌套的 `Files.walk{...}.use{...}`：
     *    后者会"在外层还没消费完时就把内层流关掉"，实测抛
     *    `IllegalStateException`（stream has already been operated upon or closed 的同类形态）。
     *    嵌套惰性流是这类扫描代码最常见的坑，故这里直接物化成 List。
     *
     * ⚠️⚠️ **范围**（t56 的教训，别把这里的 `maxDepth` 改大）：本函数从**仓库根**开始
     *    遍历 —— 它**当前**不会走进 `.worktrees/<别的分支>`，但那是**深度上的巧合**：
     *    `.worktrees/<branch>/<module>` 正好落在第 3 层、且不叫 `src`
     *    （副本自己的 `src` 在第 4 层，超出 maxDepth）。
     *    ⇒ 把 maxDepth 调大、或在模块下再加一层目录，本网就会开始扫**别的分支的测试源**，
     *      症状与 t56 一模一样：**本地红、CI 绿**（结论取决于这台机器上有哪些 worktree）。
     *    要改范围请按 `settings.gradle.kts` 的**模块表**来，不要按目录深度。
     *    （同源缺陷的完整记录：`docs/handoff/scannet.md`；扫描源的统一实现：`TrackedSources`。）
     */
    private fun testSourceRoots(root: Path): List<Path> {
        val out = ArrayList<Path>()
        val srcDirs = ArrayList<Path>()
        Files.walk(root, 3).use { s ->
            s.filter { Files.isDirectory(it) && it.name == "src" }.forEach { d -> srcDirs.add(d) }
        }
        srcDirs.forEach { src ->
            Files.newDirectoryStream(src).use { ds ->
                ds
                    .filter { Files.isDirectory(it) && (it.name == "test" || it.name == "loaderTest") }
                    .forEach { d -> out.add(d) }
            }
        }
        return out
    }

    @Test
    @DisplayName("★ 防回归：任何 properties 文本里的路径都必须过 asPropsValue（否则 Windows 上静默写错位置）")
    fun `路径不得裸拼进 properties 文本`() {
        val root = repoRoot()
        val roots = testSourceRoots(root)
        assertTrue(roots.size >= 3, "应当扫到至少 3 个测试源集（实际 $roots）——扫描逻辑失效会让本测试恒绿")

        // properties 键的识别：本仓的配置键都带这些前缀（见各模块的 ConfigKeys）
        val keyLike = Regex("""\b(oecm\.[a-z]|devices\.[A-Za-z]|admission\.|session\.|plugin\.[a-z])""")
        // "看起来是路径"的插值
        val pathish = Regex("""(resolve\(|Path\.of\(|toAbsolutePath|toString\(\)|asFile|getAbsolutePath)""")

        val offenders = ArrayList<String>()
        var scannedFiles = 0
        var scannedInterpolations = 0

        for (srcRoot in roots) {
            Files.walk(srcRoot).use { s ->
                s.filter { it.name.endsWith(".kt") }.forEach { f ->
                    scannedFiles++
                    Files.readAllLines(f).forEachIndexed { i, line ->
                        if (!keyLike.containsMatchIn(line)) return@forEachIndexed
                        if (line.trimStart().startsWith("*") || line.trimStart().startsWith("//")) {
                            return@forEachIndexed // 注释里的示例不算
                        }
                        val interpolations = Regex("""\$\{([^}]*)\}""").findAll(line).toList()
                        for (m in interpolations) {
                            scannedInterpolations++
                            val expr = m.groupValues[1]
                            if (!pathish.containsMatchIn(expr)) continue
                            if (expr.contains("asPropsValue")) continue
                            offenders += "${root.relativize(f)}:${i + 1}  \${$expr}"
                        }
                    }
                }
            }
        }

        assertTrue(scannedFiles >= 20, "只扫到 $scannedFiles 个 kt 文件——扫描范围不对，本测试会假装通过")
        assertTrue(
            offenders.isEmpty(),
            "以下地方把路径裸拼进了 properties 文本（`Properties.load` 会把 `\\` 当转义吃掉，" +
                "Windows 上文件会落到错误位置，而且**不会报错**）。请改用 `Path.asPropsValue()`" +
                "（见 app 测试的 PropsText.kt）：\n" + offenders.joinToString("\n"),
        )

        // 佐证本测试真的在扫东西：仓库里本来就该有不少合规的插值（它们都过了 asPropsValue）
        assertTrue(scannedInterpolations >= 10, "只看到 $scannedInterpolations 处插值——判据可能过窄")
    }

    @Test
    @DisplayName("★ 负向对照：扫描判据确实能抓到裸路径（否则上面那条是恒真的）")
    fun `判据本身有区分力`() {
        // 拿一条"一定会被抓到"的样本行，走同一套判据。
        // ⚠️ 没有这条对照，"offenders.isEmpty()"无法区分
        //    "没人写裸路径"与"我的正则写错了"——这正是本项目反复强调的负向对照。
        val keyLike = Regex("""\b(oecm\.[a-z]|devices\.[A-Za-z]|admission\.|session\.|plugin\.[a-z])""")
        val pathish = Regex("""(resolve\(|Path\.of\(|toAbsolutePath|toString\(\)|asFile|getAbsolutePath)""")

        fun offendersOf(line: String): List<String> =
            Regex("""\$\{([^}]*)\}""")
                .findAll(line)
                .map { it.groupValues[1] }
                .filter { keyLike.containsMatchIn(line) && pathish.containsMatchIn(it) && !it.contains("asPropsValue") }
                .toList()

        assertTrue(
            offendersOf("""appendLine("oecm.audit.path=${'$'}{tmp.resolve("audit.jsonl")}")""").size == 1,
            "裸路径样本没有被判据抓到——本测试失去意义",
        )
        assertTrue(
            offendersOf(
                """appendLine("oecm.audit.path=${'$'}{tmp.resolve("audit.jsonl").asPropsValue()}")""",
            ).isEmpty(),
            "合规写法被误报——判据过宽，会把对的代码判成错的",
        )
        assertTrue(
            offendersOf("""appendLine("oecm.scheduler.maxConcurrent=${'$'}{cfg.max}")""").isEmpty(),
            "非路径插值被误报——判据过宽",
        )
    }
}
