/*
 * OECM — app (test)
 * ★ 全仓辅助扫描：main 源里的**带记号字面量**必须由一条**有理由的白名单**解释
 *
 * ============================================================================
 * 【为什么它只能当"辅助"，以及为什么还是要有】
 *
 * 主守卫是**运行期断言**（各模块的 `DisplayTextContractTest`：断言"发出去之前的那个值"）。
 * 但有一种漏网形态它抓不到：**新增**了一段面向运维的文本，而没有任何用例跑到它
 * （t40 就是这样在 `host` 里漏掉 `fixPassword`… 那句 `**不要**写进配置文件` 的）。
 * 故这里补一张**静态网**：扫全仓 `src/main/kotlin` 的字符串字面量，凡是判据命中的，
 * 必须落进白名单。
 *
 * ⚠️ 白名单**不是让人变绿的工具**，故有三道闸：
 *  ① 每条条目必须写明**类别与理由**，且类别要经得起**重新推导**：
 *     `正则可疑内容`（含反斜杠转义/无中文）或 `判据自身的定义`（engine 的 DisplayText）。
 *     往白名单里塞一条"中文展示文本"的条目**会在这一关被拒**（光加条目没用）；
 *  ② **条目数**是钉死的常量：加一条就得改常量（reviewer 一定会看到）；
 *  ③ 条目必须**命中现实**（stale 条目会失败）：删掉源码里的正则后白名单会红——
 *     白名单不许"躺着"。
 *
 * ⚠️ 脱敏掩码 `***` **不进白名单**：它是**判据里的规则**（`DisplayText.MASK_PATTERN`），
 *    比白名单更强——白名单是逐条豁免，规则是普适。负向对照见本文件最后一个用例
 *    与 host 的 `DisplayTextContractTest`（掩码绝不能被判成记号：改掩码是安全事故）。
 *
 * ★★ 扫描的**范围**（t56 查实的缺陷，不要改回去）
 *   判"本仓库的源干净"只能看**本仓库 git 跟踪的文件**（`git ls-files`）——
 *   实现在 `TrackedSources`（那里有完整的三条理由：为什么不能 `Files.walk`、
 *   为什么不用"排除目录清单"、为什么 git 不可用时必须大声失败）。
 *   ⚠️ 曾经用的是 `Files.walk(repoRoot)`：**它不看 gitignore**，于是走进了
 *      `.worktrees/<别的分支>`（那是**另一个分支的副本**，不是本仓库的源）；
 *      后果是同一个提交 **CI 绿、本地红**，**结论取决于这台机器上恰好有哪些 worktree**。
 *   ⚠️ 本文件里的**两处**扫描都换了（main 源、判据副本的测试源）——同一个病在同一处复发过。
 *   ★ 范围本身也被一条常驻用例钉住（`scan ignores untracked copies inside the repo`）：
 *      它自己造一份"仓内未跟踪副本"，于是**在干净 checkout 的 CI 上也**能证明没退回 `Files.walk`。
 *
 * ⚠️ 任务预期白名单里应有"XML 字面量"一类。实测：本判据对 `<data/>` / `xmlns="…"` 这类
 *    字面量**不命中**（它们不含 `**`/反引号/成对星号），故**没有**这一类条目——
 *    这不是漏了它，而是"这一类在本判据下不存在假阳性"。命中的三处是**XML 属性的正则**。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.engine.DisplayText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator

class MarkerWhitelistScanTest {
    /** 一条被允许的字面量：**精确**到 路径 + 行号 + 字面量片段（没有通配，没有子串放行）。 */
    private data class Allowed(
        val path: String,
        val line: Int,
        val literalStart: String,
        val category: Category,
        val reason: String,
    ) {
        enum class Category { JUDGE_DEFINITION, REGEX_LITERAL }
    }

    /**
     * ★ 条目数**钉死**：加条目必须同时改这个常量（"白名单不是让人变绿的工具"）。
     */
    private val expectedWhitelistSize = 6

    private val whitelist: List<Allowed> =
        listOf(
            Allowed(
                "engine/src/main/kotlin/com/oecm/engine/DisplayText.kt",
                55,
                "\"\"\"\\*\\*\"\"\"",
                Allowed.Category.JUDGE_DEFINITION,
                "判据自身的定义：这个字面量就是 MARKER_PATTERN 的第一段（粗体分支），删了就没判据了",
            ),
            Allowed(
                "engine/src/main/kotlin/com/oecm/engine/DisplayText.kt",
                56,
                "\"\"\"|(?<![A-Za-z0-9_*])",
                Allowed.Category.JUDGE_DEFINITION,
                "判据自身的定义：成对强调分支（它必须能描述「什么样的星号算强调」，故自身含星号）",
            ),
            Allowed(
                "engine/src/main/kotlin/com/oecm/engine/DisplayText.kt",
                57,
                "\"\"\"|`\"\"\"",
                Allowed.Category.JUDGE_DEFINITION,
                "判据自身的定义：行内代码（反引号）分支——删了就没判据了",
            ),
            Allowed(
                "mock-device/src/main/kotlin/com/oecm/mockdevice/NetconfXml.kt",
                73,
                "\"^<\\\\?xml[^>]*",
                Allowed.Category.REGEX_LITERAL,
                "正则字面量（去掉 XML 声明前缀）：`[^>]*` 与 `\\s*` 两个量词被看成「成对强调」；" +
                    "它是解析器的输入，不是给人看的文本",
            ),
            Allowed(
                "session/src/main/kotlin/com/oecm/session/NetconfXml.kt",
                228,
                "\"\"\"<([A-Za-z][A-Za-z0-9\\-_.]*)\\s+",
                Allowed.Category.REGEX_LITERAL,
                "正则字面量（找 nc:operation=\"delete\" 的元素）：同上。⚠️ session 不在本笔写范围内，但这不是漏点、是判据的假阳性",
            ),
            Allowed(
                "southbound/src/main/kotlin/com/oecm/southbound/transport/netconf/NetconfMessages.kt",
                149,
                "\"\"\"message-id\\s*=",
                Allowed.Category.REGEX_LITERAL,
                "正则字面量（抽 message-id 属性）：同上",
            ),
        )

    // ========================================================================
    // 一、扫描
    // ========================================================================

    private data class Finding(
        val path: String,
        val line: Int,
        val literal: String,
    )

    @Test
    @DisplayName("★★ 全仓 main 源：带记号的字面量必须全被白名单解释（多一条少一条都红）")
    fun `main sources contain no unexplained markers`() {
        val root = repoRoot()
        val files = TrackedSources.trackedKtSources(root, "/src/main/kotlin/")
        assertTrue(files.size >= 100, "扫到的 main 源文件太少（${files.size}）——扫描逻辑失效会让本测试恒绿")
        // ★ 牙：白名单里的**每一条路径**都必须真实存在于跟踪清单里。
        //   否则（git 出错、或扫描源被换成"什么都扫不到"）本测试会**假绿**。
        val trackedMain = files.map { root.relativize(it).toString().replace('\\', '/') }.toSet()
        val missingFromTracked = whitelist.map { it.path }.filterNot { it in trackedMain }
        assertTrue(
            missingFromTracked.isEmpty(),
            "白名单里的路径在**本仓库跟踪的** main 源里找不到：$missingFromTracked （扫描源不可信 ⇒ 本测试可能在假绿）",
        )

        val findings = ArrayList<Finding>()
        var literals = 0
        files.forEach { f ->
            val rel = root.relativize(f).toString().replace('\\', '/')
            scanLiterals(Files.readString(f)).forEach { (line, literal) ->
                literals++
                if (DisplayText.violations(literal).isNotEmpty()) findings += Finding(rel, line, literal)
            }
        }
        assertTrue(literals >= 1000, "扫到的字面量太少（$literals）——扫描逻辑失效会让本测试恒绿")

        val matched = HashSet<Allowed>()
        val unexplained =
            findings.filter { f ->
                val hit =
                    whitelist.firstOrNull {
                        it.path == f.path &&
                            it.line == f.line &&
                            f.literal.trimStart().startsWith(it.literalStart)
                    }
                if (hit != null) matched += hit
                hit == null
            }
        assertTrue(
            unexplained.isEmpty(),
            "main 源里出现**未被白名单解释**的记号（要么清掉它，要么按类别+理由加条目并同步 expectedWhitelistSize）：\n" +
                unexplained.joinToString("\n") { "  ${it.path}:${it.line}  ${it.literal.trim().take(90)}" },
        )

        // ★ 白名单不许"躺着"：没命中现实的条目（源码改过了/条目写错了）必须被揪出来
        val stale = whitelist.filterNot { it in matched }
        assertTrue(
            stale.isEmpty(),
            "白名单里的条目没有命中任何现实（stale）：${stale.map { "${it.path}:${it.line}" }}",
        )
        assertEquals(expectedWhitelistSize, whitelist.size, "白名单条目数被钉死：加/删条目必须同步常量并说明理由")
    }

    /**
     * ★★★ **范围本身就是被测对象**（t56 的真因，不许改回去）。
     *
     * 大白话：仓里放一份**未跟踪**的 `src/main/kotlin` 下的 `.kt`（`.worktrees/<别的分支>`、
     * `build/`、变异产物…都是同一形态），它**不得**进入扫描范围。
     *
     * ⚠️ 为什么必须有一条常驻用例，而不是"人工验过一次就算"：
     *    这个缺陷的症状是 **CI 绿、本地红** —— 它**只在有 worktree 的机器上**发作。
     *    本条夹具自己造出"未跟踪副本"，于是**在任何机器上**（包括干净 checkout 的 CI）
     *    都能证明范围没退回 `Files.walk`。
     * ⚠️ 夹具放在 `.scratch/`（仓内、gitignore，见 `.gitignore` 的"成员临时目录"）：
     *    必须在**仓库根之内**，否则 `Files.walk(root)` 那种写法根本看不见它，本条就没了牙。
     */
    @Test
    @DisplayName("★★★ 扫描范围只认跟踪清单：仓内【未跟踪】的 src/main/kotlin 副本不得被扫进来（t56 真因）")
    fun `scan ignores untracked copies inside the repo`() {
        val root = repoRoot()
        val scratchRoot = root.resolve(".scratch")
        Files.createDirectories(scratchRoot)
        val scratch = Files.createTempDirectory(scratchRoot, "t56-untracked-")
        // ⚠️ 路径形态**逐字**照抄病灶：`<仓内某目录>/<模块>/src/main/kotlin/<包>/*.kt`
        val fake = scratch.resolve("app/src/main/kotlin/com/oecm/app/FakeCopyFromOtherBranch.kt")
        try {
            Files.createDirectories(fake.parent)
            Files.writeString(
                fake,
                "package com.oecm.app\n\n/** 模拟「别的分支的副本」：未跟踪，但确实在仓内。 */\n" +
                    "internal object FakeCopyFromOtherBranch {\n    const val TEXT = \"这条文本里有**强调记号**\"\n}\n",
            )
            // ① 前提自查：夹具真在文件系统上、且**真带记号** —— 否则下半段证明不了任何东西
            assertTrue(Files.isRegularFile(fake), "夹具没写成功：$fake")
            assertTrue(
                DisplayText.violations(Files.readString(fake)).isNotEmpty(),
                "夹具本身不带记号 ⇒ 本用例证明不了「免疫」：$fake",
            )

            // ② 正题：未跟踪的副本不得出现
            val seen = TrackedSources.trackedKtSources(root, "/src/main/kotlin/")
            val leaked = seen.filter { it.startsWith(scratch) }
            assertTrue(
                leaked.isEmpty(),
                "仓内**未跟踪**的副本被扫进来了：$leaked —— 扫描范围又退回文件系统遍历了（t56）",
            )

            // ③ 反向自证：清单本身没坏（否则「没扫到」只是因为清单是空的／路径写错了）
            assertTrue(
                seen.size >= 100 && seen.any { it.endsWith("engine/DisplayText.kt") },
                "跟踪清单可疑（${seen.size} 个 main 源，或缺 DisplayText.kt）：上面的「没扫到」不成立",
            )
        } finally {
            // ⚠️ 临时产物用完就删（否则会留在工作区里，也会污染别人的 git status 之外的目视检查）
            Files.walk(scratch).use { s ->
                s.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    /**
     * 条目是否**经得起重新推导**（类别 + 字面量形态）。
     *
     * ⚠️ 这条判据被**两处**使用：① 真实白名单的逐条检查；② 下面那条"中文展示文本塞不进来"的
     *    自证。**必须共用同一个函数**——否则把函数改成 `true` 时自证那条仍会绿
     *    （变异验证第一版就抓到了这个假"存活"：断言写了两份判据，等于只改了一份）。
     */
    private fun looksJustified(a: Allowed): Boolean =
        (a.category == Allowed.Category.JUDGE_DEFINITION && a.path.endsWith("engine/DisplayText.kt")) ||
            a.literalStart.contains("\\") ||
            a.literalStart.contains("[")

    @Test
    @DisplayName("★★ 白名单**不是**变绿工具：条目必须经得起类别重新推导（中文展示文本塞不进来）")
    fun `whitelist entries must look like regex or judge-definition`() {
        whitelist.forEach { a ->
            assertTrue(
                looksJustified(a),
                "条目 ${a.path}:${a.line} 既不是判据定义、也不像正则字面量 ⇒ 白名单不许这样扩（理由：${a.reason}）",
            )
            assertTrue(a.reason.length >= 20, "每条必须有**可核对的理由**：${a.path}:${a.line}")
        }
        // 反向自证：一段中文展示文本（真漏点）**不可能**通过类别推导。
        // ⚠️ 走**同一个** looksJustified（走两份判据就等于没守住，见该函数的注释）
        val leaked = Allowed("host/src/main/...", 1, "\"不要写进配置文件\"", Allowed.Category.REGEX_LITERAL, "试图蒙混")
        assertTrue(
            !looksJustified(leaked),
            "中文展示文本必须**通不过**类别推导（否则白名单就成了变绿工具）",
        )
    }

    // ========================================================================
    // 二、判据一致性：各模块的副本必须与 engine 的权威判据逐字相同
    // ========================================================================

    @Test
    @DisplayName("★★ 各模块 PlayText 副本的 MARKER_PATTERN 与 engine 的权威判据逐字相同（防分叉）")
    fun `checker copies match the canonical pattern`() {
        val root = repoRoot()
        val canonical = DisplayText.MARKER_PATTERN.pattern
        val copies = ArrayList<String>()
        // ⚠️ 同一个病：这里原来也是 Files.walk(root)（会把 .worktrees/<别的分支> 的测试源
        //    当成"本仓库的副本"去比对判据）⇒ 一并改用**跟踪清单**（t56）
        TrackedSources
            .trackedKtSources(root, "/src/test/")
            // ⚠️ 跳过本文件：它自己含搜索用的字面串（否则会拿"搜索代码"去比对判据）
            .filter { !it.toString().endsWith("MarkerWhitelistScanTest.kt") }
            .forEach { f ->
                val text = Files.readString(f)
                val at = text.indexOf("val MARKER_PATTERN: Regex =")
                if (at < 0) return@forEach
                copies += root.relativize(f).toString().replace('\\', '/')
                // 只取该定义里的**三引号字符串内容**并拼起来 = 判据原文
                val block = text.substring(at).substringBefore("RegexOption.MULTILINE")
                val body =
                    Regex("""\"\"\"([\s\S]*?)\"\"\"""")
                        .findAll(block)
                        .map { it.groupValues[1] }
                        .joinToString("")
                assertTrue(body.isNotEmpty(), "$f 里没能抽出判据原文（抽取逻辑失效会让本测试恒绿）")

                fun normalise(src: String): String =
                    src
                        .replace("\\t", "T")
                        .replace("\\n", "N")
                        .replace("\t", "T")
                        .replace("\n", "N")
                        .filterNot { it.isWhitespace() }
                assertEquals(
                    normalise(canonical),
                    normalise(body),
                    "$f 的判据副本与 engine 的权威判据不一致——两处会悄悄分叉，必须同步",
                )
            }
        assertTrue(copies.size >= 4, "应当找到至少 4 份副本（实际 $copies）——找不到就没有比对，测试会假绿")
    }

    // ========================================================================
    // 三、负向对照：脱敏掩码不该被判据命中（规则级，不进白名单）
    // ========================================================================

    @Test
    @DisplayName("★★ 负向对照：`***` 脱敏掩码**不被**判据命中（改掩码是安全事故，绝不能误报）")
    fun `redaction masks are not markers`() {
        listOf(
            "\"***\"",
            "\"NetconfConnectConfig(host=h, port=830, username=u, password=***, \"",
            "Redactor：口令已抹除 ⇒ ***",
        ).forEach { text ->
            assertTrue(DisplayText.violations(text).isEmpty(), "掩码被误报成记号：$text ⇒ ${DisplayText.violations(text)}")
        }
        // 正向对照：掩码旁边真有一个记号时必须被抓（否则"不误报"成了"永远绿"）
        assertTrue(
            DisplayText.violations("password=*** 但这里**有记号**").isNotEmpty(),
            "真记号必须被抓",
        )
    }

    // ========================================================================
    // 夹具：仓库根 + 极简 Kotlin 字面量扫描器（注释/KDoc 跳过）
    // ========================================================================

    private fun repoRoot(): Path {
        var p: Path? = Path.of("").toAbsolutePath()
        while (p != null) {
            if (Files.isRegularFile(p.resolve("settings.gradle.kts"))) return p
            p = p.parent
        }
        error("从 ${Path.of("").toAbsolutePath()} 上溯找不到仓库根（settings.gradle.kts）")
    }

    /** 返回 `(行号, 字面量原文)`：只取**真实字符串字面量**，注释与 KDoc 一律跳过。 */
    private fun scanLiterals(source: String): List<Pair<Int, String>> {
        val out = ArrayList<Pair<Int, String>>()
        var i = 0
        var line = 1
        val n = source.length
        while (i < n) {
            val c = source[i]
            when {
                c == '\n' -> {
                    line++
                    i++
                }
                source.startsWith("//", i) -> {
                    val j = source.indexOf('\n', i)
                    i = if (j < 0) n else j
                }
                source.startsWith("/*", i) -> {
                    val j = source.indexOf("*/", i + 2)
                    val end = if (j < 0) n else j + 2
                    line += source.substring(i, end).count { it == '\n' }
                    i = end
                }
                source.startsWith("\"\"\"", i) -> {
                    val j = source.indexOf("\"\"\"", i + 3)
                    val end = if (j < 0) n else j + 3
                    out += line to source.substring(i, end)
                    line += source.substring(i, end).count { it == '\n' }
                    i = end
                }
                c == '"' -> {
                    var j = i + 1
                    while (j < n) {
                        if (source[j] == '\\') {
                            j += 2
                            continue
                        }
                        if (source[j] == '"' || source[j] == '\n') break
                        j++
                    }
                    out += line to source.substring(i, minOf(j + 1, n))
                    i = minOf(j + 1, n)
                }
                else -> i++
            }
        }
        return out
    }
}
