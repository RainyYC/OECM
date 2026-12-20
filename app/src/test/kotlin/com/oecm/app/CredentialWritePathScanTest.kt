/*
 * OECM — app (test)
 * ★★ 「凭证必须**当前可用**」这条不变量的静态网：**没有第三条落库路径**
 *
 * ============================================================================
 * 【这张网钉的是哪句话（用户的原话与追加裁定）】
 *   "创建设备时，需要用用户提供的凭证进行连接测试，测试成功可通才能继续。"
 *   追加裁定（用户）：**"不需要这种口子，只需要简单地要求凭证必须当前可用。"**
 *   ⇒ 于是这句话是一个**产品不变量**，不只是向导里的一个按钮状态：
 *     任何把口令写进凭据库的路径，前面都必须有一次"拿它去设备上认证"。
 *
 * 【为什么运行期用例不够，还要再来一张静态网】
 *   `DeviceCredentialGateTest` 覆盖了**今天存在的**三条路（写路由 / 测试路由 / 审批执行）。
 *   但它覆盖不了**明天新加的那一条**：有人在别处再写一次 `credentials.put(...)`
 *   （批量导入、从备份恢复、"运维应急"入口……），所有现存用例照样全绿，
 *   而用户那条不变量已经被悄悄破掉了 —— 这是本仓反复出现的形态：
 *   **"全部用例都绿"证明不了"没有绕过它的路"**。
 *
 * 【这张网怎么判】
 *   ① 扫 app 模块 main 源里**git 跟踪的** .kt 文件（见 [TrackedSources]），
 *      找出所有**写凭据**的调用点；
 *
 * ⚠️ 本文件头里**不许**再出现"斜杠紧跟星号"这种 glob 写法（例如把模块路径写成
 *    带通配符的样子）：Kotlin 的块注释是**可嵌套**的，注释里出现那一对字符就等于
 *    又开了一层 ⇒ 整个文件会被注释吃掉，症状是编译报 "Unclosed comment"。
 *    这条我连着踩了两次（第一次是写 glob，第二次是在这条提醒里又写了一遍），
 *    故这里只用文字描述、不再引用那对字符。
 *   ② 每个调用点都必须在同一函数里、**它之前**出现过一次"验证器"调用；
 *   ③ **命中数**与**文件清单**都钉死：多一处、少一处、换个文件都要有人看一眼
 *      （少一处尤其重要 —— 判据自己坏掉时，网会变成恒绿）。
 *
 * ⚠️ 本网**不查**判据本身对不对（那是 `CredentialValidationTest` 对着真设备的事），
 *    它只查"**有没有人绕过去**"。
 * ============================================================================
 */
package com.oecm.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Path

class CredentialWritePathScanTest {
    /** 写凭据的调用形状。 */
    private val writeCall = Regex("""\bcredentials\.put\s*\(""")

    /** "先验证"的调用形状（本仓只有这一个验证器接口，见 `CredentialValidation.kt`）。 */
    private val validateCall = Regex("""\b\w*[Vv]alidator\.validate\s*\(""")

    /** 验证调用必须出现在写调用**之前**的这个行距内（同一个函数体里）。 */
    private val windowLines = 40

    /** 从测试的工作目录上溯找仓库根（与 `MarkerWhitelistScanTest` 同一写法）。 */
    private fun repoRoot(): Path {
        var p: Path? = Path.of("").toAbsolutePath()
        while (p != null) {
            if (java.nio.file.Files
                    .isRegularFile(p.resolve("settings.gradle.kts"))
            ) {
                return p
            }
            p = p.parent
        }
        error("从 ${Path.of("").toAbsolutePath()} 上溯找不到仓库根（settings.gradle.kts）")
    }

    private fun mainSources(): List<Pair<String, String>> {
        val root = repoRoot()
        assertTrue(root.resolve("settings.gradle.kts").toFile().isFile, "找不到仓库根：$root")
        return TrackedSources
            .trackedFiles(root)
            .filter { it.startsWith("app/src/main/kotlin/") && it.endsWith(".kt") }
            .map {
                it to
                    java.nio.file.Files
                        .readString(root.resolve(it))
            }
    }

    /** 去掉注释与字符串字面量：只在注释里出现的调用不算调用（同 `MarkerWhitelistScanTest` 的纪律）。 */
    private fun stripCommentsAndStrings(src: String): String {
        val out = StringBuilder(src.length)
        var i = 0
        while (i < src.length) {
            val three = src.substring(i, minOf(i + 3, src.length))
            val two = src.substring(i, minOf(i + 2, src.length))
            when {
                three == "\"\"\"" -> {
                    val e = src.indexOf("\"\"\"", i + 3)
                    i = if (e == -1) src.length else e + 3
                }
                two == "//" -> {
                    val nl = src.indexOf('\n', i)
                    i = if (nl == -1) src.length else nl
                }
                two == "/*" -> {
                    val e = src.indexOf("*/", i + 2)
                    i = if (e == -1) src.length else e + 2
                }
                src[i] == '"' -> {
                    var j = i + 1
                    while (j < src.length) {
                        if (src[j] == '\\') {
                            j += 2
                            continue
                        }
                        if (src[j] == '"') {
                            j += 1
                            break
                        }
                        j += 1
                    }
                    i = j
                }
                else -> {
                    out.append(src[i])
                    i += 1
                }
            }
        }
        return out.toString()
    }

    private fun lineOf(
        src: String,
        index: Int,
    ): Int = src.take(index).count { it == '\n' } + 1

    @Test
    @DisplayName("★★★ 判据自检：写/验证两个正则都真的能命中（否则下面的网是恒绿的摆设）")
    fun `the scan patterns are not vacuous`() {
        val sample =
            """
            val validation = validator.validate(device, username, password)
            if (validation is ValidationResult.Failed) return failed()
            credentials.put(id, username, Secret.of(password.toCharArray()))
            """.trimIndent()
        assertEquals(1, writeCall.findAll(sample).count(), "写凭据的判据没命中样例")
        assertEquals(1, validateCall.findAll(sample).count(), "验证调用的判据没命中样例")
        // 负向对照：注释/字符串里的同样的字不算调用
        val comments =
            """
            // credentials.put(id, u, s) —— 注释里的不算
            val help = "credentials.put(x)"
            """.trimIndent()
        assertEquals(
            0,
            writeCall.findAll(stripCommentsAndStrings(comments)).count(),
            "剥注释/字面量之后仍命中 —— 那注释里写一句就能绕过本网",
        )
    }

    @Test
    @DisplayName("★★★ 每一处写凭据，前面都必须先验证过；写入口**恰好**只有已知那两处")
    fun `every credential write is preceded by a validation`() {
        val hits = mutableListOf<Triple<String, Int, Boolean>>() // 文件 / 行号 / 前面有没有验证
        for ((rel, raw) in mainSources()) {
            val src = stripCommentsAndStrings(raw)
            for (m in writeCall.findAll(src)) {
                // 「它之前」= 同一个文件里往前 windowLines 行（够包住所属函数的开头；
                // 本仓这两处都是"先算 validation、紧跟着 put"，行距很短）。
                val window =
                    src
                        .take(m.range.first)
                        .split('\n')
                        .takeLast(windowLines)
                        .joinToString("\n")
                hits += Triple(rel, lineOf(src, m.range.first), validateCall.containsMatchIn(window))
            }
        }

        // ① 命中数不能是 0（判据坏掉时这条会红，而不是让整张网恒绿）
        assertTrue(
            hits.size >= 2,
            "只找到 ${hits.size} 处写凭据的调用 —— 判据可能坏了（本仓今天已知有 2 处：" +
                "DeviceAdminRoutes 的凭据路由与 DeviceChangeRequests 的执行分支）",
        )
        // ② 不变量：每一处前面都要有一次验证
        val unverified = hits.filter { !it.third }
        assertEquals(
            emptyList<String>(),
            unverified.map { "${it.first}:${it.second}" },
            "出现了**没先验证**就写凭据的路径 —— 用户那条不变量是「凭证必须当前可用」，" +
                "任何新入口都必须在写之前调用 CredentialValidator.validate(...)。" +
                "若这是刻意为之（例如一个新的受控入口），请连同审计与界面文案一起评审后再改本网。",
        )
        // ③ 文件清单钉死：换到别的文件里写 = 有人看一眼
        assertEquals(
            listOf(
                "app/src/main/kotlin/com/oecm/app/DeviceAdminRoutes.kt",
                "app/src/main/kotlin/com/oecm/app/DeviceChangeRequests.kt",
            ),
            hits.map { it.first }.distinct().sorted(),
            "写凭据的**文件清单**变了：多一个文件 = 多了一条落库路径；少一个 = 判据没扫到",
        )
        assertEquals(2, hits.size, "写凭据的**调用点数**变了：今天恰好 2 处（两条路各一处）")
    }
}
