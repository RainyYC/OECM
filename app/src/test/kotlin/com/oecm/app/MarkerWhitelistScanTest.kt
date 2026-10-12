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
 *   ⚠️ 曾经用的是 `Files.walk(repoRoot)`：**它不看 gitignore**，于是走进了
 *      `.worktrees/<别的分支>`（那是**另一个分支的副本**，不是本仓库的源）；
 *      后果是同一个提交 **CI 绿、本地红**，**结论取决于这台机器上恰好有哪些 worktree**，
 *      而"拿别的分支的代码判断本分支干净"在定义上就是错的。
 *   ⚠️ 更要命的是它是**假警报** —— 本仓有明文纪律：检查工具的假警报会训练人忽略警告。
 *   ⚠️ 也不用"排除目录清单"：那份清单**注定过时**（本仓已经有过 `dist/`、`.probe-run/`
 *      这类新目录），漏一个就复发，而且**漏了不会有任何提示**。
 *   ⚠️ git 不可用时**大声失败**（不静默退化回 `Files.walk`、也不 skip）：
 *      静默退化等于把这个缺陷悄悄放回来。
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
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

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

    private val whitelist: List<Allowed> = listOf(
        Allowed(
            "engine/src/main/kotlin/com/oecm/engine/DisplayText.kt", 55, "\"\"\"\\*\\*\"\"\"",
            Allowed.Category.JUDGE_DEFINITION,
            "判据自身的定义：这个字面量就是 MARKER_PATTERN 的第一段（粗体分支），删了就没判据了",
        ),
        Allowed(
            "engine/src/main/kotlin/com/oecm/engine/DisplayText.kt", 56, "\"\"\"|(?<![A-Za-z0-9_*])",
            Allowed.Category.JUDGE_DEFINITION,
            "判据自身的定义：成对强调分支（它必须能描述「什么样的星号算强调」，故自身含星号）",
        ),
        Allowed(
            "engine/src/main/kotlin/com/oecm/engine/DisplayText.kt", 57, "\"\"\"|`\"\"\"",
            Allowed.Category.JUDGE_DEFINITION,
            "判据自身的定义：行内代码（反引号）分支——删了就没判据了",
        ),
        Allowed(
            "mock-device/src/main/kotlin/com/oecm/mockdevice/NetconfXml.kt", 75, "\"^<\\\\?xml[^>]*",
            Allowed.Category.REGEX_LITERAL,
            "正则字面量（去掉 XML 声明前缀）：`[^>]*` 与 `\\s*` 两个量词被看成「成对强调」；" +
                "它是解析器的输入，不是给人看的文本",
        ),
        Allowed(
            "session/src/main/kotlin/com/oecm/session/NetconfXml.kt", 192, "\"\"\"<([A-Za-z][A-Za-z0-9\\-_.]*)\\s+",
            Allowed.Category.REGEX_LITERAL,
            "正则字面量（找 nc:operation=\"delete\" 的元素）：同上。⚠️ session 不在本笔写范围内，但这不是漏点、是判据的假阳性",
        ),
        Allowed(
            "southbound/src/main/kotlin/com/oecm/southbound/transport/netconf/NetconfMessages.kt", 140, "\"\"\"message-id\\s*=",
            Allowed.Category.REGEX_LITERAL,
            "正则字面量（抽 message-id 属性）：同上",
        ),
    )

    // ========================================================================
    // 一、扫描
    // ========================================================================

    private data class Finding(val path: String, val line: Int, val literal: String)

    @Test
    @DisplayName("★★ 全仓 main 源：带记号的字面量必须全被白名单解释（多一条少一条都红）")
    fun `main sources contain no unexplained markers`() {
        val root = repoRoot()
        val files = trackedSources(root, "/src/main/kotlin/")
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
        val unexplained = findings.filter { f ->
            val hit = whitelist.firstOrNull { it.path == f.path && it.line == f.line && f.literal.trimStart().startsWith(it.literalStart) }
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
     * 条目是否**经得起重新推导**（类别 + 字面量形态）。
     *
     * ⚠️ 这条判据被**两处**使用：① 真实白名单的逐条检查；② 下面那条"中文展示文本塞不进来"的
     *    自证。**必须共用同一个函数**——否则把函数改成 `true` 时自证那条仍会绿
     *    （变异验证第一版就抓到了这个假"存活"：断言写了两份判据，等于只改了一份）。
     */
    private fun looksJustified(a: Allowed): Boolean =
        (a.category == Allowed.Category.JUDGE_DEFINITION && a.path.endsWith("engine/DisplayText.kt")) ||
            a.literalStart.contains("\\") || a.literalStart.contains("[")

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
        trackedSources(root, "/src/test/")
            // ⚠️ 跳过本文件：它自己含搜索用的字面串（否则会拿"搜索代码"去比对判据）
            .filter { !it.toString().endsWith("MarkerWhitelistScanTest.kt") }
            .forEach { f ->
                    val text = Files.readString(f)
                    val at = text.indexOf("val MARKER_PATTERN: Regex = Regex(")
                    if (at < 0) return@forEach
                    copies += root.relativize(f).toString().replace('\\', '/')
                    // 只取该定义里的**三引号字符串内容**并拼起来 = 判据原文
                    val block = text.substring(at).substringBefore("RegexOption.MULTILINE")
                    val body = Regex("""\"\"\"([\s\S]*?)\"\"\"""").findAll(block)
                        .map { it.groupValues[1] }.joinToString("")
                    assertTrue(body.isNotEmpty(), "$f 里没能抽出判据原文（抽取逻辑失效会让本测试恒绿）")
                    fun normalise(src: String): String = src
                        .replace("\\t", "T").replace("\\n", "N")
                        .replace("\t", "T").replace("\n", "N")
                        .filterNot { it.isWhitespace() }
                assertEquals(
                    normalise(canonical), normalise(body),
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

    /**
     * **本仓库 git 跟踪的**文件（相对仓库根的 POSIX 路径，已排序）。
     *
     * ⚠️ 为什么不用 `Files.walk(root)`：见文件头的 ★★ 段（t56：它会把
     *    `.worktrees/<别的分支>` 一起扫进来 ⇒ CI 绿、本地红 ⇒ 假警报）。
     *
     * ⚠️ git 不可用 / 命令失败 / 超时 ⇒ **AssertionError（大声失败）**；
     *    静默退化回 `Files.walk` 会把已修的缺陷放回来，而"扫不到 ⇒ 恒绿"更糟。
     */
    private fun trackedFiles(root: Path): List<String> {
        val proc = try {
            ProcessBuilder("git", "-C", root.toString(), "ls-files", "-z")
                .redirectErrorStream(false)
                .start()
        } catch (e: IOException) {
            throw AssertionError(
                "本测试要用 git（`git ls-files` 列出**本仓库跟踪的**源）——在 $root 起不来 git：" +
                    "${e.message}。⚠️ 不要改回 Files.walk：那会把 .worktrees/<别的分支> 一起扫进来（t56）",
                e,
            )
        }
        // ⚠️ 先把两条流都读完再 waitFor：输出一多就会把管道堵死（父子互等）
        val out = proc.inputStream.readBytes().toString(Charsets.UTF_8)
        val err = proc.errorStream.readBytes().toString(Charsets.UTF_8)
        if (!proc.waitFor(120, TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            throw AssertionError("git ls-files 120s 内没结束（仓库根 $root）")
        }
        if (proc.exitValue() != 0) {
            throw AssertionError(
                "git ls-files 失败（exit=${proc.exitValue()}，仓库根 $root）：${err.trim().take(400)}",
            )
        }
        // ⚠️ -z：NUL 分隔，中文/空格/换行路径都不会被拆错
        return out.split('\u0000').filter { it.isNotEmpty() }.sorted()
    }

    /** 在**跟踪清单**里挑出路径含 [pathSegment] 的 `.kt` 文件。 */
    private fun trackedSources(root: Path, pathSegment: String): List<Path> {
        val tracked = trackedFiles(root)
        assertTrue(
            tracked.size >= 100,
            "git ls-files 只列出 ${tracked.size} 个文件 —— 跟踪清单不可信（本测试会因此假绿）",
        )
        return tracked.asSequence()
            .filter { it.endsWith(".kt") && it.contains(pathSegment) }
            .map { root.resolve(it) }
            .filter { Files.isRegularFile(it) }
            .toList()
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
                c == '\n' -> { line++; i++ }
                source.startsWith("//", i) -> { val j = source.indexOf('\n', i); i = if (j < 0) n else j }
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
                        if (source[j] == '\\') { j += 2; continue }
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
