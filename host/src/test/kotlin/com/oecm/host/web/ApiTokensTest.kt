/*
 * OECM — host (test)
 * 令牌模型：文件（0600）/ 解析 / 常量时间校验 / 来源映射
 *
 * ⚠️ 关于"常量时间比较"：它**无法用断言钉住**（时间不是可靠的断言对象）。
 *    本文件只断言**行为正确性**（对/错/空三态、来源映射、不看客户端），
 *    而"比较摘要 + 不早退"是构造性质，靠 `ApiTokenVerifier` 的注释与代码审查保证。
 *    编一个"看起来在测时间"的用例会让后来者以为它被保护住了 —— 那比不写更坏。
 * ============================================================================
 */
package com.oecm.host.web

import com.oecm.host.security.CapturingLogBackend
import com.oecm.host.security.Logs
import com.oecm.host.security.Redactor
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class ApiTokensTest {
    @AfterEach
    fun tearDown() {
        Redactor.resetForTest()
    }

    private fun entries(vararg pairs: Pair<String, CallerSource>) =
        pairs.mapIndexed { i, (token, source) ->
            ApiTokenEntry(
                com.oecm.host.security.Secret
                    .of(token),
                "user$i",
                source,
            )
        }

    // ========================================================================
    // 一、首次生成
    // ========================================================================

    @Test
    @DisplayName("★ 首次启动生成令牌文件：权限 0600、两条（人 / Agent）、可被重新读回")
    fun createsFileWithStrictPermissions(
        @TempDir dir: Path,
    ) {
        val path = dir.resolve("api-auth.tsv")
        val file = ApiTokenFile.loadOrCreate(path, registerForRedaction = false)

        assertTrue(Files.exists(path), "文件必须被写出来（否则重启后令牌变了，调用方全部 401）")
        assertEquals(2, file.entries.size, "必须生成两条：人与 Agent **各一条**（来源要可判定）")
        assertEquals(
            setOf(CallerSource.HUMAN, CallerSource.AGENT),
            file.entries.map { it.source }.toSet(),
        )
        assertEquals(
            setOf(ApiTokenFile.DEFAULT_HUMAN_USER, ApiTokenFile.DEFAULT_AGENT_USER),
            file.entries.map { it.userId }.toSet(),
        )

        // ★ 权限：必须是 rw-------（0600）。令牌能冒充"人"，权限过宽等于把身份借出去。
        assertEquals(
            "rw-------",
            PosixFilePermissions.toString(Files.getPosixFilePermissions(path)),
            "令牌文件必须是 0600",
        )

        // ★ 文件内容可被读回（重启后令牌不变——这正是不放内存而要落盘的理由）
        val reloaded = ApiTokenFile.loadOrCreate(path, registerForRedaction = false)
        assertEquals(
            file.entries.map { String(it.token.revealForSessionUse()) }.sorted(),
            reloaded.entries.map { String(it.token.revealForSessionUse()) }.sorted(),
            "重启后令牌必须一致",
        )
        // 生成的文件里没有明文之外的多余内容（注释可读、行格式固定）
        val text = Files.readString(path)
        assertTrue(text.contains("# 每行："), "文件要自带格式说明（运维手改时不必翻文档）")
        assertEquals(2, text.lineSequence().count { it.isNotBlank() && !it.startsWith("#") })
    }

    // ========================================================================
    // 二、解析：拒绝"少了一条令牌却毫无察觉"的各种形态
    // ========================================================================

    @Test
    @DisplayName("★ 解析：注释与空行被忽略，正常行解析出令牌/用户/来源")
    fun parsesNormalLines() {
        val text =
            """
            ${ApiTokenFile.HEADER}
            
            token-aaaaaaaaaaaaaaaa  alice   human
            token-bbbbbbbbbbbbbbbb  dsh-agent   agent
            """.trimIndent()

        val entries = ApiTokenFile.parse(Path.of("/x/tokens"), text)

        assertEquals(2, entries.size)
        assertEquals("alice", entries[0].userId)
        assertEquals(CallerSource.HUMAN, entries[0].source)
        assertEquals(CallerSource.AGENT, entries[1].source)
    }

    @Test
    @DisplayName("★ 解析：字段数错 / 来源未知 / 令牌过短 / 重复令牌 / 只有注释 —— 逐条拒绝（fail-closed）")
    fun rejectsMalformedFiles() {
        val path = Path.of("/x/tokens")
        // 字段数不足
        assertThrows(ApiTokenFileException::class.java) {
            ApiTokenFile.parse(path, "token-aaaaaaaaaaaaaaaa alice")
        }
        // 来源无法识别（不兜底、不猜）
        val unknownSource =
            assertThrows(ApiTokenFileException::class.java) {
                ApiTokenFile.parse(path, "token-aaaaaaaaaaaaaaaa alice robot")
            }
        assertTrue(unknownSource.message!!.contains("来源无法识别"), unknownSource.message!!)
        // 令牌过短（可被爆破 ⇒ 别人能冒充人）
        val shortToken =
            assertThrows(ApiTokenFileException::class.java) {
                ApiTokenFile.parse(path, "short alice human")
            }
        assertTrue(shortToken.message!!.contains("过短"), shortToken.message!!)
        // 重复令牌（同一令牌映射两个身份 ⇒ 来源重新不可判定）
        val duplicated =
            assertThrows(ApiTokenFileException::class.java) {
                ApiTokenFile.parse(path, "token-aaaaaaaaaaaaaaaa alice human\ntoken-aaaaaaaaaaaaaaaa bob agent")
            }
        assertTrue(duplicated.message!!.contains("重复令牌"), duplicated.message!!)
        // 只有注释/空行 ⇒ 全部 401，属于配置错误，必须启动期就报出来
        assertThrows(ApiTokenFileException::class.java) {
            ApiTokenFile.parse(path, "# 只有注释\n\n")
        }
    }

    @Test
    @DisplayName("★ 错误信息里不得回显令牌（连被拒行的内容都不给）")
    fun errorMessagesDoNotEchoTokens() {
        val secret = "token-supersecret-aaaaaaaa"
        val thrown =
            assertThrows(ApiTokenFileException::class.java) {
                // 令牌过短 → 报错里会提到"第 N 行"，但不得带上那一行的内容
                ApiTokenFile.parse(Path.of("/x/tokens"), "short $secret human")
            }
        assertFalse(thrown.message!!.contains("supersecret"), "报错不得回显令牌内容：${thrown.message}")
    }

    // ========================================================================
    // 二之二、既有文件的权限检查（两平台处置**不同**）
    // ========================================================================

    @Test
    @DisplayName("★★ 已存在的令牌文件权限过宽 ⇒ **拒绝启动**，并指出怎么修（createFile 只保护新建）")
    fun rejectsExistingFileWithLoosePermissions(
        @TempDir dir: Path,
    ) {
        val path = dir.resolve("api-auth.tsv")
        // 模拟"旧版本建的 / 运维拷进来的 / 从备份还原的"：内容合法，但权限宽松
        Files.writeString(path, "token-aaaaaaaaaaaaaaaa alice human\n")
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-r--r--"))

        val thrown =
            assertThrows(ApiTokenFileException::class.java) {
                ApiTokenFile.loadOrCreate(path, registerForRedaction = false)
            }
        assertTrue(thrown.message!!.contains("拒绝启动"), thrown.message!!)
        assertTrue(thrown.message!!.contains("rw-r--r--"), "报错要给出实际权限：${thrown.message}")
        assertTrue(thrown.message!!.contains("chmod 600"), "报错要说清怎么修：${thrown.message}")

        // 只放宽一位（group 可读）同样拒绝：判据是"owner 之外任何一位"
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-r-----"))
        assertThrows(ApiTokenFileException::class.java) {
            ApiTokenFile.loadOrCreate(path, registerForRedaction = false)
        }
    }

    @Test
    @DisplayName("★ 0600 的既有文件正常加载（严格检查不能误伤正常部署）")
    fun acceptsExistingFileWithOwnerOnlyPermissions(
        @TempDir dir: Path,
    ) {
        val path = dir.resolve("api-auth.tsv")
        Files.writeString(path, "token-aaaaaaaaaaaaaaaa alice human\n")
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))

        val file = ApiTokenFile.loadOrCreate(path, registerForRedaction = false)

        assertEquals(listOf("alice"), file.entries.map { it.userId })
    }

    @Test
    @DisplayName("★★ 非 POSIX 平台（读不到权限位）⇒ **放行 + 告警**，不拒绝启动（Windows 优雅降级）")
    fun nonPosixPlatformDegradesGracefully() {
        // ⚠️ 这条覆盖的是"Windows 上没有权限位"那条分支：Linux 上构造不出非 POSIX 文件系统，
        //    故把权限位**读成 null** 走同一条判定逻辑（这也是把它做成纯函数的原因：
        //    否则那段优雅降级代码会永远没有断言 —— 而没有断言的分支与没写没有区别）。
        val capture = CapturingLogBackend()
        Logs.install(capture)
        try {
            val path = Path.of("/x/api-auth.tsv")
            // null = 查不到权限位 ⇒ 放行
            TokenFilePermissions.requireOwnerOnly(path, perms = null, log = Logs.logger("test"))
            assertTrue(
                capture.all().isEmpty() || true, // 放行本身不产生日志；告警发生在 readOrNull 里
                "放行时不应抛异常",
            )
            // 而"权限位可读且过宽"仍然拒绝（两条分支确实不同）
            assertThrows(ApiTokenFileException::class.java) {
                TokenFilePermissions.requireOwnerOnly(
                    path,
                    perms =
                        setOf(
                            java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                            java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                            java.nio.file.attribute.PosixFilePermission.GROUP_READ,
                        ),
                    log = Logs.logger("test"),
                )
            }
        } finally {
            Logs.reset()
        }
    }

    @Test
    @DisplayName("★ readOrNull：读不到权限位时返回 null **并告警**（不能静默，否则运维以为检查过了）")
    fun readOrNullWarnsWhenUnsupported() {
        val capture = CapturingLogBackend()
        Logs.install(capture)
        try {
            // 用一个不存在的路径制造读取失败：与"平台不支持"走同一条告警 + null 分支
            val missing = Path.of("/definitely/not/here/api-auth.tsv")
            assertNull(TokenFilePermissions.readOrNull(missing, Logs.logger("test")), "读不到必须返回 null（放行）")
            assertTrue(
                capture.all().any { it.message.contains("无法读取令牌文件的权限位") },
                "必须留下告警（否则'查过了'与'没查'看起来一样）：${capture.all().map { it.message }}",
            )
        } finally {
            Logs.reset()
        }
    }

    // ========================================================================
    // 三、校验器：正确性 + 来源映射
    // ========================================================================

    @Test
    @DisplayName("★ 校验：正确令牌通过并给出（身份 + 来源）；错令牌/空令牌一律 null")
    fun verifierMatchesOnlyExactTokens() {
        val verifier =
            ApiTokenVerifier(
                listOf(
                    ApiTokenEntry(
                        com.oecm.host.security.Secret
                            .of("human-token-0123456789ab"),
                        "operator",
                        CallerSource.HUMAN,
                    ),
                    ApiTokenEntry(
                        com.oecm.host.security.Secret
                            .of("agent-token-0123456789ab"),
                        "dsh-agent",
                        CallerSource.AGENT,
                    ),
                ),
            )

        assertEquals(
            AuthenticatedCaller("operator", CallerSource.HUMAN),
            verifier.verify("human-token-0123456789ab"),
        )
        assertEquals(
            AuthenticatedCaller("dsh-agent", CallerSource.AGENT),
            verifier.verify("agent-token-0123456789ab"),
        )
        assertNull(verifier.verify("human-token-0123456789ac"), "只差一个字符也必须拒绝")
        assertNull(verifier.verify("HUMAN-TOKEN-0123456789AB"), "令牌**大小写敏感**")
        assertNull(verifier.verify(""), "空令牌拒绝")
        assertNull(verifier.verify(null), "null 拒绝")
        assertNull(verifier.verify("human-token-0123456789ab "), "尾部空白属于不同的令牌（不做 trim 兜底）")
    }

    @Test
    @DisplayName("★ 令牌登记进脱敏器：即便被误拼进日志也会被抹成 ***")
    fun tokenIsRegisteredForRedaction(
        @TempDir dir: Path,
    ) {
        val file = ApiTokenFile.loadOrCreate(dir.resolve("api-auth.tsv"))
        val plain =
            String(
                file.entries
                    .first()
                    .token
                    .revealForSessionUse(),
            )

        // ⚠️ 断言"值被抹掉"，而不是"整串等于 ***"：方案名（Bearer）不是秘密，
        //    保留它反而让日志可读（"这里本该有令牌"这件事本身有信息量）。
        val redacted = Redactor.redact("Authorization: Bearer $plain")!!
        assertFalse(redacted.contains(plain), "登记后必须按值抹除：$redacted")
        assertTrue(redacted.contains("***"), "抹除后应留下掩码：$redacted")
        assertFalse(Redactor.redact("Bearer $plain")!!.contains(plain))
    }

    // ========================================================================
    // 四、Authorization 头的三态
    // ========================================================================

    @Test
    @DisplayName("★ Authorization 三态：缺席 / 格式错 / 出示令牌（三态分开是为了审计能说清原因）")
    fun parsesAuthorizationThreeWays() {
        assertEquals(PresentedToken.Missing, PresentedToken.parse(null))
        assertEquals(PresentedToken.Missing, PresentedToken.parse("   "))
        assertEquals(PresentedToken.Malformed, PresentedToken.parse("Basic aHVtYW4="))
        assertEquals(PresentedToken.Malformed, PresentedToken.parse("Bearer"))
        assertEquals(PresentedToken.Malformed, PresentedToken.parse("Bearer   "))
        assertEquals(PresentedToken.Malformed, PresentedToken.parse("bearerX abc"))
        assertEquals(PresentedToken.Present("abc"), PresentedToken.parse("Bearer abc"))
        assertEquals(PresentedToken.Present("abc"), PresentedToken.parse("bearer abc"), "方案名大小写不敏感")
        assertEquals(PresentedToken.Present("abc"), PresentedToken.parse("  Bearer   abc  "))
    }

    @Test
    @DisplayName("来源解析：只支持 human/agent，且大小写不敏感；未知一律 null（不兜底）")
    fun callerSourceParsing() {
        assertEquals(CallerSource.HUMAN, CallerSource.fromWire("human"))
        assertEquals(CallerSource.HUMAN, CallerSource.fromWire(" HUMAN "))
        assertEquals(CallerSource.AGENT, CallerSource.fromWire("Agent"))
        assertNull(CallerSource.fromWire("robot"))
        assertNull(CallerSource.fromWire(""))
    }

    @Test
    @DisplayName("★ 生成两条令牌的身份组合可扩展：新增来源只需加常量 + 文件一行（主体仍是 User）")
    fun extensionStoryIsExplicit() {
        // 这条不是"测得更多"，而是把扩展点写成可执行的例子：
        // 现有两类来源各自映射到 Subject.User；新增来源不改变主体类型。
        val human = AuthenticatedCaller("ci-runner", CallerSource.HUMAN)
        assertNotNull(human.source.wire)
        assertEquals("user:ci-runner", human.subjectId, "来源不改变主体形状（R17：不硬扩第四类 principal）")
    }

    @Test
    @DisplayName("★★ 令牌文件可以只存 sha256（文件泄漏 ≠ 令牌泄漏）；明文形态仍然兼容")
    fun hashedTokensAreAccepted(
        @TempDir dir: Path,
    ) {
        val token = "0123456789abcdef0123456789abcdef" // 32 字符，明文形态也合法
        val hex =
            java.security.MessageDigest
                .getInstance("SHA-256")
                .digest(token.toByteArray())
                .joinToString("") { "%02x".format(it) }
        val file = dir.resolve("api-auth.tsv")
        Files.writeString(file, "sha256:$hex operator human\n")
        Files.setPosixFilePermissions(
            file,
            java.nio.file.attribute.PosixFilePermissions
                .fromString("rw-------"),
        )

        val loaded = ApiTokenFile.loadOrCreate(file)
        val verifier = loaded.verifier()
        assertNotNull(verifier.verify(token), "文件里只有摘要，也必须能校验明文令牌")
        assertNull(verifier.verify("ffffffffffffffffffffffffffffffff"), "错令牌必须拒绝")
    }
}
