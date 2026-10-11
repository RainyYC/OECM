/*
 * NMLite — host (test)
 * ★ 展示文本契约的**运行期断言**：host 里"运维会读到的那些话"
 *
 * ============================================================================
 * 【本文件守在哪些**发射点**上】（不是扫源码，是"发出去之前先自查"）
 *
 *  ① **接入拒绝说明**：`DeviceRegistry.decide(id)` 的 `detail` + `fixHint`。
 *     ★ 其中 `CREDENTIAL_UNAVAILABLE` 那条就是 t40 报回来的漏点：
 *       "把凭据注入进程（环境变量或凭据库），**不要**写进配置文件（§9.2）"——
 *       运维**配错凭据**时看到的第一段话。本文件把**全部 7 种拒绝原因**都跑一遍
 *       （并断言"跑到的原因集合 == 枚举全集"，防止新增一类拒绝时守卫悄悄漏掉它）。
 *  ② **令牌文件**（`ApiTokens.parse` 的拒绝消息、`TokenFilePermissions` 的告警与异常）——
 *     它们是"启动期就拦住运维"的那几句。
 *  ③ **审计**（`FileAuditLog.verifyIntegrity()` 的 `TamperReport.reason`）—
 *     篡改/崩溃检测后给运维的解释。
 *  ④ **判据配置**（`ChecksConfigValidator` 的 `ValidationError.message`、
 *     `ParsedChecksConfig.describe()` 的摘要）。
 *  ⑤ **调度约束**（`DeviceExecutionGate` 的 `require` 消息——容量 0 时的启动期拒绝）。
 *  ⑥ ★ **负向对照**：`Redactor` 的 `***` 脱敏掩码**不得**被判成记号
 *     （改掩码是安全事故；这正是"扫源码不能当守卫"的原因）。
 * ============================================================================
 */
package com.nmlite.host

import com.nmlite.host.audit.Actor
import com.nmlite.host.audit.AuditRecord
import com.nmlite.host.audit.AuditResult
import com.nmlite.host.audit.FileAuditLog
import com.nmlite.host.audit.Subject
import com.nmlite.host.config.CheckConfig
import com.nmlite.host.config.ChecksConfig
import com.nmlite.host.config.ChecksConfigValidator
import com.nmlite.host.config.RuleConfig
import com.nmlite.host.device.CredentialRef
import com.nmlite.host.device.DeviceProfile
import com.nmlite.host.device.DeviceRegistry
import com.nmlite.host.device.RefusalReason
import com.nmlite.host.device.ConnectDecision
import com.nmlite.host.schedule.DeviceExecutionGate
import com.nmlite.host.security.Redactor
import com.nmlite.host.web.ApiTokenFile
import com.nmlite.host.web.ApiTokenFileException
import com.nmlite.host.web.TokenFilePermissions
import com.nmlite.host.whitelist.DeviceWhitelist
import com.nmlite.southbound.transport.netconf.HostKeyPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.time.Instant

class DisplayTextContractTest {

    private val whitelist = DeviceWhitelist.of(
        allowedSegments = listOf("10.1.0.0/24"),
        vendors = mapOf("huawei" to listOf("TKP1OM256")),
    )

    private fun profile(
        id: String = "ocs-1",
        host: String = "10.1.0.7",
        vendor: String? = "huawei",
        model: String? = "TKP1OM256",
        hostKey: HostKeyPolicy? = HostKeyPolicy.Fingerprints(setOf("SHA256:abc")),
        credential: CredentialRef = CredentialRef.Env("ocs-1"),
    ) = DeviceProfile(
        id = id, host = host, vendor = vendor, model = model,
        credential = credential, hostKey = hostKey,
    )

    // ========================================================================
    // ① 接入拒绝说明（含 t40 报回来的 CREDENTIAL_UNAVAILABLE 那条）
    // ========================================================================

    @Test
    @DisplayName("★★ 全部 7 种拒绝原因的 detail 与 fixHint 都是纯文本（含凭据缺失那条）")
    fun `all refusal reasons are plain text`() {
        val seen = LinkedHashMap<RefusalReason, Pair<String, String>>()

        // 默认给"凭据可取"的环境：否则 CREDENTIAL_UNAVAILABLE 会先于厂商/型号那几步命中，
        // 后面三类拒绝就永远跑不到（守卫会假装覆盖了全集）——这正是"断言全集"要防的
        val hasCredential: (String) -> String? = { if (it.endsWith("_USERNAME")) "ops" else "secret" }

        fun decide(id: String, profiles: List<DeviceProfile>, env: (String) -> String? = hasCredential) {
            val decision = DeviceRegistry.of(profiles, whitelist).decide(id, env)
            assertTrue(decision is ConnectDecision.Refused, "$id 应当被拒：$decision")
            val r = decision as ConnectDecision.Refused
            seen[r.reason] = r.detail to r.fixHint
        }

        decide("nope", listOf(profile()))                                   // UNKNOWN_DEVICE
        decide("ocs-1", listOf(profile(host = "192.168.5.5")))              // IP_NOT_ALLOWED
        decide("ocs-1", listOf(profile(hostKey = null)))                    // HOST_KEY_UNCONFIGURED
        decide("ocs-1", listOf(profile(credential = CredentialRef.Env("missing"))), env = { null }) // CREDENTIAL_UNAVAILABLE
        decide("ocs-1", listOf(profile(vendor = null)))                     // VENDOR_NOT_ALLOWED（未知）
        decide("ocs-1", listOf(profile(model = null)))                      // MODEL_UNKNOWN
        decide("ocs-1", listOf(profile(model = "OTHER-MODEL")))             // MODEL_NOT_ALLOWED
        decide("ocs-1", listOf(profile(vendor = "ciena")))                  // VENDOR_NOT_ALLOWED（不在白名单）

        // ★ 跑到的原因集合必须等于枚举全集：新增一类拒绝时，上面的夹具必须补上
        assertEquals(
            RefusalReason.entries.toSet(), seen.keys,
            "每种拒绝原因都要被这套夹具覆盖（新增原因时守卫要一起长）：缺 ${RefusalReason.entries - seen.keys}",
        )
        seen.forEach { (reason, texts) ->
            PlainText.assertPlain("拒绝原因 $reason 的 detail", texts.first)
            PlainText.assertPlain("拒绝原因 $reason 的 fixHint", texts.second)
        }
    }

    @Test
    @DisplayName("★ 凭据缺失那条的原文要「可照做」（不含记号，且指向环境变量/凭据库）")
    fun `credential unavailable hint stays actionable`() {
        val decision = DeviceRegistry.of(listOf(profile(credential = CredentialRef.Env("missing"))), whitelist)
            .decide("ocs-1", { null })
        val refused = decision as ConnectDecision.Refused
        assertEquals(RefusalReason.CREDENTIAL_UNAVAILABLE, refused.reason)
        assertTrue(refused.fixHint.contains("不要写进配置文件"), refused.fixHint)
        assertTrue(refused.fixHint.contains("环境变量"), refused.fixHint)
        PlainText.assertPlain("凭据缺失的拒绝说明", refused.detail + refused.fixHint)
    }

    // ========================================================================
    // ② 令牌文件
    // ========================================================================

    @Test
    @DisplayName("★ 令牌文件的拒绝消息（格式错 / 令牌过短）都是纯文本")
    fun `token file messages are plain text`(@TempDir dir: Path) {
        val path = dir.resolve("api-auth.tsv")
        val badFormat = assertThrows(ApiTokenFileException::class.java) {
            ApiTokenFile.parse(path, "only-one-field\n")
        }.message!!
        val tooShort = assertThrows(ApiTokenFileException::class.java) {
            ApiTokenFile.parse(path, "short alice human\n")
        }.message!!
        PlainText.assertPlain("令牌文件格式错", badFormat)
        PlainText.assertPlain("令牌过短", tooShort)
        assertTrue(tooShort.contains("冒充"), tooShort)
    }

    @Test
    @DisplayName("★ 令牌文件权限过宽的拒绝 + 读不到权限位时的告警都是纯文本")
    fun `token permission messages are plain text`(@TempDir dir: Path) {
        val path = dir.resolve("api-auth.tsv")
        Files.write(path, "tokenvaluevaluevaluevalue alice human\n".toByteArray())
        val capturing = CapturingLog()
        val tooOpen = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.GROUP_READ)
        val e = assertThrows(ApiTokenFileException::class.java) {
            TokenFilePermissions.requireOwnerOnly(path, tooOpen, capturing.log)
        }
        PlainText.assertPlain("令牌文件权限过宽", e.message!!)

        // 读不到权限位（非 POSIX 平台）走的是**告警**那条路：日志出口收到的就是运维看到的
        val warnings = CapturingLog()
        TokenFilePermissions.readOrNull(dir.resolve("no-such-file.tsv"), warnings.log)
        assertTrue(warnings.warned.isNotEmpty(), "读不到权限位必须留下告警（否则运维以为检查过了）")
        warnings.warned.forEachIndexed { i, w -> PlainText.assertPlain("令牌权限告警 #${i + 1}", w) }
    }

    // ========================================================================
    // ③ 审计
    // ========================================================================

    @Test
    @DisplayName("★ 审计哈希链的两种异常说明（锚点落后 / 尾部截断）都是纯文本")
    fun `audit tamper reasons are plain text`(@TempDir dir: Path) {
        fun record(i: Int): AuditRecord = AuditRecord(
            at = Instant.parse("2024-06-01T00:00:0${i}Z"),
            actor = Actor(Subject.System("job-$i")),
            action = "a.$i",
            result = AuditResult.OK,
        )

        // ① 良性：锚点落后于文件（进程在更新锚点前崩溃）
        val benignPath = dir.resolve("benign.ndjson")
        val benign = FileAuditLog.open(benignPath)
        repeat(3) { benign.append(record(it)) }
        val threeLines = Files.readAllLines(benignPath)
        Files.write(
            benignPath,
            (threeLines + threeLines.last()).joinToString("\n").plus("\n").toByteArray(),
        )
        val lagging = benign.verifyIntegrity()
        assertTrue(!lagging.isIntact, "锚点落后于文件必须被报出来")
        PlainText.assertPlain("审计：锚点落后", lagging.reason)

        // ② 真篡改：删掉末尾一条（锚点指向不存在的 seq）
        val tamperedPath = dir.resolve("tampered.ndjson")
        val tampered = FileAuditLog.open(tamperedPath)
        repeat(3) { tampered.append(record(it)) }
        val lines = Files.readAllLines(tamperedPath)
        Files.write(tamperedPath, lines.dropLast(1).joinToString("\n").plus("\n").toByteArray())
        val report = tampered.verifyIntegrity()
        assertTrue(!report.isIntact, "尾部截断必须被报出来")
        assertTrue(report.reason.contains("锚点"), report.reason)
        PlainText.assertPlain("审计：尾部截断", report.reason)
    }

    // ========================================================================
    // ④ 判据配置
    // ========================================================================

    @Test
    @DisplayName("★ 判据配置的校验消息（kind 打错）是纯文本")
    fun `config validation messages are plain text`() {
        val config = ChecksConfig(
            checks = listOf(
                CheckConfig(id = "3", name = "输入光功率", rule = RuleConfig(kind = "equal_when_idle")),
                CheckConfig(id = "11", metric = "topologies", rule = RuleConfig(kind = "present_in_topologies")),
            ),
        )
        val errors = ChecksConfigValidator().validate(config, declaredKinds = mapOf("11" to setOf("present_in_topologies")))
        assertTrue(errors.isNotEmpty(), "打错的 kind 必须被拒")
        errors.forEach { PlainText.assertPlain("配置校验消息（${it.checkId}/${it.field}）", it.message) }
    }

    @Test
    @DisplayName("★ 判据配置的摘要（describe：拒绝/警告节）是纯文本")
    fun `config summary is plain text`() {
        val yaml = """
            version: 1
            checks:
              - id: "3"
                rule:
                  kind: equal_when_idle
                unknownKey: 1
        """.trimIndent()
        val parsed = com.nmlite.host.config.ChecksConfigYaml.parse(yaml)
        val summary = parsed.describe()
        assertTrue(summary.contains("拒绝"), "这份配置应当被拒：$summary")
        assertTrue(summary.contains("真正未知的键"), "未知键要单独成节：$summary")
        PlainText.assertPlain("判据配置摘要", summary)
    }

    // ========================================================================
    // ⑤ 调度约束
    // ========================================================================

    @Test
    @DisplayName("★ 每设备容量为 0 时的拒绝消息是纯文本（启动期就会拦住运维）")
    fun `scheduler capacity message is plain text`() {
        val e = assertThrows(IllegalArgumentException::class.java) { DeviceExecutionGate(capacity = 0) }
        assertTrue(e.message!!.contains("容量必须为正"), e.message!!)
        PlainText.assertPlain("调度容量约束", e.message!!)
    }

    // ========================================================================
    // ⑥ ★ 负向对照：脱敏掩码不是记号
    // ========================================================================

    @Test
    @DisplayName("★★ 负向对照：Redactor 的 `***` 掩码**不得**被判成记号（改它就是安全事故）")
    fun `redaction mask is not a marker`() {
        val masked = Redactor.redactEntry("password", "hunter2").second!!
        assertEquals(Redactor.MASK, masked, "口令类键必须直接给掩码（不是明文、也不是部分遮盖）")
        assertTrue(PlainText.violations(masked).isEmpty(), "脱敏输出被误报成含记号：$masked ⇒ ${PlainText.violations(masked)}")

        // 正向对照：同一段文本里**真的**塞一个记号时，判据必须报警（否则"不误报"就成了"永远绿"）
        assertTrue(PlainText.violations(masked + " 口令**不要**贴出来").isNotEmpty(), "真记号必须被抓")
        // 掩码本身（三个以上星号）也确实被显式排除
        assertTrue(PlainText.MASK_PATTERN.containsMatchIn("password=***"), "掩码模式要认出 `***`")
    }
}

/** 把日志出口收到的文本抓下来（host 的 `Log` 走可替换后端；这里抓的就是**运维会看到的那份**）。 */
internal class CapturingLog {
    val warned = ArrayList<String>()
    val log: com.nmlite.host.security.Log
        get() = com.nmlite.host.security.Logs.logger("test.capture").also { logger ->
            // 通过安装后端来抓取：后端收到的消息已经过 Redactor（与生产一致）
            com.nmlite.host.security.Logs.install(
                object : com.nmlite.host.security.LogBackend {
                    override fun write(
                        level: com.nmlite.host.security.Level,
                        loggerName: String,
                        message: String,
                        error: Throwable?,
                    ) {
                        if (level == com.nmlite.host.security.Level.WARN) warned += message
                    }
                },
            )
        }
}
