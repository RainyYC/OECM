package com.oecm.host.security

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * §9.2 凭据与脱敏的测试。
 *
 * ## 本测试要证明的核心命题
 *
 * §9.2 的原话是"**日志脱敏在日志框架层实现**（不在调用点做，调用点漏一处即泄漏）"。
 * 要证明"在框架层做了"，光测 [Redactor.redact] 这个函数是不够的 ——
 * 那只证明"这个函数是对的"，不证明"**日志出口经过了它**"。
 *
 * 故本测试的主要手法是：**真的打一条日志，然后去读日志内容，断言其中没有明文**。
 * 这是唯一能证明收口点存在的证据。
 */
class SecurityTest {
    private lateinit var captured: CapturingLogBackend

    @BeforeEach
    fun setUp() {
        Redactor.resetForTest()
        captured = CapturingLogBackend(Level.DEBUG)
        Logs.install(captured)
    }

    @AfterEach
    fun tearDown() {
        Logs.reset()
        Redactor.resetForTest()
    }

    // ========================================================================
    // 一、脱敏在日志框架层生效（"读日志内容"式断言）
    // ========================================================================

    @Test
    @DisplayName("★ 明文密码打不进日志：真的打一条、真的去读，断言不含明文")
    fun `plaintext password never reaches the log output`() {
        val password = "S3cr3t-P@ssw0rd-hunter2"
        val secret = Secret.of(password)
        Redactor.registerSecret(secret)

        // 模拟各种"顺手"的写法 —— 这些才是真实泄漏的形态，
        // 而不是"有人故意把密码打进日志"。
        val log = Logs.logger("test")
        log.info("connecting to 10.1.0.1 with $password, retry=3")
        log.info("auth failed: password=$password")
        log.infoFields("session open", mapOf("host" to "10.1.0.1", "password" to password))

        val text = captured.joinedText()

        // ★ 核心断言：任何一条日志里都不得出现明文
        assertFalse(
            text.contains(password),
            "明文密码出现在日志里。§9.2 要求脱敏在日志框架层实现，" +
                "而这条断言就是'框架层真的生效了'的证据。实际日志内容：\n$text",
        )
        // 反向断言：确实打了日志（否则"没泄漏"是因为根本没输出，是假绿）
        assertTrue(captured.all().size >= 3, "日志条数不足，说明测试本身没跑通")
        // 且脱敏后仍保留可读结构（否则日志不可用，会诱使人关掉脱敏）
        assertTrue(text.contains("10.1.0.1"), "脱敏把无关信息也抹掉了，日志失去排查价值")
        assertTrue(text.contains("retry=3"))
    }

    @Test
    @DisplayName("★ 凭据的 toString / equals / hashCode 都不泄漏内容")
    fun `secret never leaks via toString`() {
        val password = "another-S3cret-value"
        val s = Secret.of(password)

        assertFalse(s.toString().contains(password), "Secret.toString 泄漏了明文")
        assertEquals("[REDACTED]", s.toString())
        // 展示形式不得含任何明文片段 —— 连前缀都不给：
        // 凭据头部往往有结构，且长度/前缀会缩小爆破空间
        assertFalse(s.toString().contains(password.take(3)))

        // 哈希也不能泄漏（若 hashCode 基于内容，会被用来爆破/比对）
        assertFalse(s.hashCode().toString().contains(password.hashCode().toString()))
    }

    @Test
    @DisplayName("★ Secret 用完即擦：zeroize 后取不出明文（缩短暴露窗口）")
    fun `zeroize erases the secret`() {
        val s = Secret.of("erase-me-please")
        val before = s.revealForSessionUse()
        assertEquals("erase-me-please", String(before))

        s.zeroize()
        val after = s.revealForSessionUse()
        assertTrue(after.all { it == '\u0000' }, "zeroize 未擦除内容")

        // 幂等：重复调用不得抛异常（"会话已建立后清理"是正常路径，
        // 抛异常会把正常清理变成崩溃点，反而诱使调用方不做清理）
        s.zeroize()
    }

    @Test
    @DisplayName("★ 异常消息里的凭据也被脱敏，且覆盖整个 cause 链")
    fun `exception messages across the cause chain are redacted`() {
        val password = "exception-leak-me"
        Redactor.registerSecret(Secret.of(password))

        // 这个形态是真实中最常见的：**底层库**抛的异常带上下文，
        // 被上层包装后打进日志。只脱敏链头那一环是无效的。
        val root = IllegalStateException("auth failed for password=$password")
        val middle = RuntimeException("connect failed", root)
        val top = SanitizedThrowable(middle)

        val output = java.io.StringWriter()
        top.printStackTrace(java.io.PrintWriter(output))
        val text = output.toString()

        assertFalse(
            text.contains(password),
            "cause 链上的明文被 printStackTrace 打了出来。\n" +
                "注意：包装一层本身不解决问题 —— Throwable.printStackTrace() 遍历整个\n" +
                "cause 链并对每一环调用它自己的 toString()，泄漏几乎总是发生在链尾。\n" +
                "实际输出：\n$text",
        )
        // 结构必须保留（否则脱敏后的堆栈没用，会被下一个人删掉）
        assertTrue(text.contains("Caused by:"), "脱敏把 cause 结构压平了，排查价值受损")
        assertTrue(text.contains("IllegalStateException"), "类型信息丢失")
    }

    // ========================================================================
    // 二、多层机制：按键名 / 按形态 / 按值
    // ========================================================================

    @Test
    @DisplayName("按键名抹除：password/passwd/token/secret 等变体一律抹掉值，但保留键名")
    fun `suspicious keys are masked by name`() {
        // ⚠️ 这一层的必要性：凭据可能**尚未登记**就被打印
        //    （比如刚从环境变量读出来、还没进 CredentialStore）
        for (key in listOf(
            "password",
            "passwd",
            "passphrase",
            "secret",
            "db.password",
            "DEVICE_PASSWORD",
            "apiKey",
            "api_key",
            "privateKey",
            "community",
            "credentialRef",
        )) {
            assertTrue(Redactor.isSuspiciousKey(key), "键名 $key 未被识别为可疑")
            val (k, v) = Redactor.redactEntry(key, "some-value")
            assertEquals(key, k, "键名应当保留（日志需要结构）")
            assertEquals(Redactor.MASK, v, "键 $key 的值未被抹除")
        }
        // 反向：正常键名不得被误抹（否则日志不可读 → 有人会关掉脱敏）
        for (key in listOf("host", "port", "device", "action", "result", "user")) {
            assertFalse(Redactor.isSuspiciousKey(key), "正常键名 $key 被误判为可疑")
        }
    }

    @Test
    @DisplayName("按形态抹除：Basic 认证头的 base64 载荷也抓得住（按值抹除抓不到它）")
    fun `basic auth header payload is masked`() {
        // base64 后的内容与原文毫无字符重叠 → 机制 1（按值抹除）必然漏。
        // 这就是"需要形态这一层"的具体理由。
        val b64 =
            java.util.Base64
                .getEncoder()
                .encodeToString("admin:hunter2".toByteArray())
        val text = "GET /api HTTP/1.1\nAuthorization: Basic $b64\n"

        val out = Redactor.redactKeyValueText(text)
        assertFalse(out.contains(b64), "Basic 认证头的 base64 载荷未被抹除")
        assertTrue(out.contains("Basic"), "保留了 scheme，便于排查")
    }

    @Test
    @DisplayName("按值抹除：凭据被当成普通字符串传进日志也能兜住")
    fun `registered secret values are masked wherever they appear`() {
        val password = "value-based-mask-target"
        Redactor.registerSecret(Secret.of(password))

        // 注意：这里没有 password= 这样的键名，纯值出现 ——
        // 按键名与按形态两层都抓不到，只有按值抹除能兜住
        val out = Redactor.redact("the value $password appeared standalone")
        assertFalse(out!!.contains(password))
    }

    @Test
    @DisplayName("过短的秘密不登记：否则会抹掉日志里大量无关字符，让日志不可用")
    fun `too-short secrets are not registered`() {
        // 若允许登记 "a"，日志里所有字母 a 都会被抹成 ***，
        // 日志直接不可读 —— 而不可读的日志会让人**关掉脱敏**，
        // 那是比不脱敏更坏的结果。
        val s = Secret.of("ab")
        Redactor.registerSecret(s)
        val out = Redactor.redactKeyValueText("a normal sentence with many a's")
        assertEquals("a normal sentence with many a's", out, "短秘密被登记并污染了日志")
    }

    @Test
    @DisplayName("unregisterAll 擦除已登记的秘密")
    fun `unregister erases registered secrets`() {
        val password = "will-be-unregistered"
        Redactor.registerSecret(Secret.of(password))
        assertFalse(Redactor.redact("x $password y")!!.contains(password))

        Redactor.unregisterAll()
        // 注销后不再抹除（这是预期行为：登记是"当前活着的凭据"的概念）
        assertTrue(Redactor.redact("x $password y")!!.contains(password))
    }

    // ========================================================================
    // 三、凭据存储：不落配置、内存中、可擦除
    // ========================================================================

    @Test
    @DisplayName("★ 凭据存储：登记即进脱敏器，且取用路径唯一")
    fun `credential store registers secrets for redaction`() {
        val password = "store-registers-this"
        val cred =
            CredentialStore.store(
                DeviceCredential("10.1.0.1", "nmsuser", Secret.of(password)),
            )

        assertEquals("10.1.0.1", cred.host)
        assertEquals("nmsuser", cred.username)

        // ★ 登记必须发生在 store **之前/同时** —— 否则存在一个窗口：
        //   密码已在内存但未登记，此刻任何日志都会漏。
        val log = Logs.logger("test")
        log.info("using credential $password")

        assertFalse(
            captured.joinedText().contains(password),
            "凭据进了存储但未进脱敏器 —— 存在'已入内存未登记'的泄漏窗口",
        )

        assertEquals(cred, CredentialStore.get("10.1.0.1"))
        CredentialStore.clear()
    }

    @Test
    @DisplayName("★ 凭据的 toString 不泄漏密码，但保留 host/user（排查需要）")
    fun `device credential toString is safe`() {
        val s = "cred-toString-secret"
        val cred = DeviceCredential("10.1.0.1", "nmsuser", Secret.of(s))
        val text = cred.toString()

        assertFalse(text.contains(s), "DeviceCredential.toString 泄漏了密码")
        assertTrue(text.contains("10.1.0.1"), "host 应当可见（非敏感且排查需要）")
        assertTrue(text.contains("nmsuser"))
    }

    @Test
    @DisplayName("凭据清空后内存中的密码被擦除")
    fun `clear zeroizes passwords`() {
        val secret = Secret.of("clear-zeroizes-me")
        CredentialStore.store(DeviceCredential("10.2.0.1", "u", secret))
        CredentialStore.clear()
        assertEquals(0, CredentialStore.size)
        assertTrue(secret.revealForSessionUse().all { it == '\u0000' }, "clear 未擦除密码内容")
    }

    @Test
    @DisplayName("无凭据是合法状态：返回 null 而不是抛异常")
    fun `missing credential returns null not exception`() {
        assertEquals(null, CredentialStore.get("10.9.9.9"))
        assertEquals(null, CredentialStore.fromEnvironment("10.9.9.9"))
    }

    @Test
    @DisplayName("凭据构造拒绝空 host / 空 username")
    fun `credential rejects blank fields`() {
        assertThrows(IllegalArgumentException::class.java) {
            DeviceCredential("", "u", Secret.of("p"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DeviceCredential("10.1.0.1", "", Secret.of("p"))
        }
    }

    // ========================================================================
    // 四、"这是不递刀，不是安全边界" —— 用测试把这个定位钉住
    // ========================================================================

    @Test
    @DisplayName("★ 诚实性断言：同进程代码**可以**拿到凭据内容（证明这不是安全边界）")
    fun `same-process code can still access the secret`() {
        // ⚠️ 这条测试的存在是刻意的，它断言的是**我们的局限**，不是我们的能力。
        //
        // §6.2 原文写"插件【结构上】不得持有连接与凭据"，该措辞把**设计约束**
        // 说成了**安全保证**。而后者在同进程模型下做不到。本测试把这个事实
        // 钉在代码里，防止将来有人在注释/文档里把它升级成"安全边界"。
        val password = "not-actually-protected"
        val secret = Secret.of(password)

        // revealForSessionUse() 是 public 的 —— 同进程任何代码都能调用
        assertEquals(password, String(secret.revealForSessionUse()))

        // 反射同样可以（连 private 都挡不住）——这里不做，因为没必要：
        // 上面那行已经证明了结论。SecurityManager 在 JDK 21 已不可用，
        // 连 JDK 都不再提供进程内沙箱原语。
        assertNotNull(secret)
    }
}
