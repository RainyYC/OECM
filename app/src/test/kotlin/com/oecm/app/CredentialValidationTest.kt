/*
 * OECM — app (test)
 * ★★ 凭据验证的**真实**行为（对着一台真的假设备，不是注入一个假的验证器）
 *
 * ============================================================================
 * 【为什么必须对着真设备测，而不能只测路由】
 *   这个功能的全部价值是一句话："**这份凭据现在能在这台设备上用**"。
 *   而它有两种**静默**的失效形态，注入式测试**一个都抓不到**：
 *
 *    ① **没验就说验了**：验证器返回 [ValidationResult.Success]，但根本没连过设备。
 *    ② **验的不是这份凭据**：MINA 客户端的默认认证顺序是
 *       `[publickey, keyboard-interactive, password]`，且默认会读运行账号的
 *       `~/.ssh/id_*`。于是"口令打错了，但私钥被接受" ⇒ 认证成功 ⇒ 界面报通过。
 *       —— 这正是本项目最怕的那类错误：结论对不上事实，且没人看得出来。
 *
 *   ⇒ 本文件的两条纪律：
 *     · 走**真的** `RealCredentialValidator`（不是替身）；
 *     · 断言**设备侧**的观测（[com.oecm.mockdevice.MockDeviceHandle.publickeyAuthAttempts] /
 *       `passwordAuthAttempts` / 是否真的发过认证请求），而不是只看返回值。
 *       返回值是"客户端说的"，认证次数是"线缆上发生的"。
 *
 * 【与其它用例的边界】
 *   · `DeviceCredentialGateTest`：路由层"没验证通过就不许落库"（用替身验证器，快）。
 *   · 本文件：验证器本身对不对（真设备，慢一点）。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.device.DeviceRecord
import com.oecm.mockdevice.MockScenarios
import com.oecm.mockdevice.startMockDevice
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant

@Timeout(300)
class CredentialValidationTest {
    /**
     * 一台"会接受正确口令"的设备。
     *
     * ⚠️ 每个用例都用**真实**凭证（[MockDeviceHandle.username] / `password`）去调用 ——
     *    于是"验证器有没有真的认证"这件事，靠设备侧计数断言就够了，
     *    不需要引入睡觉/计时这类不稳定手段。
     */
    private fun deviceRecord(
        id: String,
        host: String,
        port: Int,
        fingerprint: String?,
    ): DeviceRecord =
        DeviceRecord(
            id = id,
            host = host,
            port = port,
            fingerprint = fingerprint,
            createdAt = Instant.parse("2024-06-01T00:00:00Z"),
            createdBy = "test",
        )

    /** 一个格式合法但**不是**对端那把钥匙的指纹（用来演"指纹不符"）。 */
    private val wrongFingerprint = "SHA256:" + "A".repeat(43)

    // ========================================================================
    // 一、没有锚 ⇒ 一个字节都不发
    // ========================================================================

    @Test
    @DisplayName("★★★ 没有信任锚 ⇒ NO_ANCHOR，且设备侧**一次认证都没收到**（口令根本没发出去）")
    fun `no anchor never sends anything`(
        @TempDir dir: Path,
    ) {
        val device =
            startMockDevice(
                MockScenarios.of("real-field").config(port = 0, hostKeyPath = dir.resolve("hk.ser")),
            )
        try {
            // ★ 前提：这一份凭据是**对的**（换了正确的锚就会通过）。
            //   ⇒ 若验证器"没锚也照连"，它会返回 Success，本用例就红 —— 这就是它的牙。
            val target = deviceRecord("MOCK1", device.host, device.port, fingerprint = null)

            val result = RealCredentialValidator.validate(target, device.username, device.password)

            assertEquals(
                ValidationResult.Failed(ValidationResult.Kind.NO_ANCHOR),
                result,
                "没有已确认的锚时必须拒绝验证（否则就是把口令递给「自称是它」的任何人）",
            )
            // ★★ 线缆级证据：不是"它说没连"，而是"设备根本没收到认证请求"。
            assertEquals(0, device.passwordAuthAttempts, "没锚却发出了口令认证请求 ⇒ 口令泄露给了一个未核对身份的对端")
            assertEquals(0, device.publickeyAuthAttempts, "没锚时不应发起任何认证")
        } finally {
            runCatching { device.close() }
        }
    }

    // ========================================================================
    // 二、指纹不符 ⇒ HOST_KEY（在交出凭据**之前**就停）
    // ========================================================================

    @Test
    @DisplayName("★★★ 锚与对端不符 ⇒ HOST_KEY，且**口令没有交出去**（KEX 阶段就停）")
    fun `host key mismatch stops before credentials`(
        @TempDir dir: Path,
    ) {
        val device =
            startMockDevice(
                MockScenarios.of("real-field").config(port = 0, hostKeyPath = dir.resolve("hk.ser")),
            )
        try {
            val target = deviceRecord("MOCK1", device.host, device.port, fingerprint = wrongFingerprint)

            val result = RealCredentialValidator.validate(target, device.username, device.password)

            assertEquals(
                ValidationResult.Failed(ValidationResult.Kind.HOST_KEY),
                result,
                "指纹不符必须归到 HOST_KEY（处置是停下核对），不能混进「连不上」",
            )
            assertEquals(
                0,
                device.passwordAuthAttempts,
                "身份未通过校验却已经把口令发出去了 —— 这正是 §9.2 那条防线要拦的事",
            )
        } finally {
            runCatching { device.close() }
        }
    }

    // ========================================================================
    // 三、★ 核心：验的必须是**用户填的这份**凭据
    // ========================================================================

    @Test
    @DisplayName("★★★ 锚正确 + 口令错 ⇒ AUTHENTICATION（不能因为本机私钥而被判成通过）")
    fun `wrong password is rejected as authentication`(
        @TempDir dir: Path,
    ) {
        val device =
            startMockDevice(
                MockScenarios.of("real-field").config(port = 0, hostKeyPath = dir.resolve("hk.ser")),
            )
        try {
            val target = deviceRecord("MOCK1", device.host, device.port, fingerprint = device.hostKeyFingerprint)

            val result = RealCredentialValidator.validate(target, device.username, device.password + "-wrong")

            assertEquals(
                ValidationResult.Failed(ValidationResult.Kind.AUTHENTICATION),
                result,
                "口令被拒必须自成一类：它要人去改输入，而「连不上」要人去查网络",
            )
            assertTrue(device.passwordAuthAttempts >= 1, "口令认证请求真的发出去过（否则上一条断言就没有意义）")
            // ★★ 这一条是"验的是这份凭据"的**唯一**线缆级证据：设备侧一次公钥请求都没收到。
            //    若哪天有人恢复成 MINA 的默认（读 ~/.ssh/id_*），在**有可用私钥**的机器上
            //    口令就会被绕过、本用例会红。
            // ⚠️ 诚实地说清这条断言的**牙口**：本机（`~/.ssh` 里只有 ed25519，而 MINA 没有
            //    EdDSA 提供者 ⇒ 那些钥匙被当"不支持的身份"丢掉）它**咬不动** ——
            //    把修复退回去也照样是 0。真正在任何机器上都咬得住的是
            //    `SshIdentityDisciplineTest.no ambient identities are installed`（比对象身份）；
            //    而这面计数器本身"会涨"由同一个文件里的仪器自检钉住。
            assertEquals(0, device.publickeyAuthAttempts, "OECM 只允许口令认证；发起公钥认证会让「测试通过」不再等于「这份凭据可用」")
        } finally {
            runCatching { device.close() }
        }
    }

    @Test
    @DisplayName("★★ 锚正确 + 口令正确 ⇒ Success（并仍然只走口令：公钥请求 0 次）")
    fun `correct credentials succeed`(
        @TempDir dir: Path,
    ) {
        val device =
            startMockDevice(
                MockScenarios.of("real-field").config(port = 0, hostKeyPath = dir.resolve("hk.ser")),
            )
        try {
            val target = deviceRecord("MOCK1", device.host, device.port, fingerprint = device.hostKeyFingerprint)

            val result = RealCredentialValidator.validate(target, device.username, device.password)

            assertEquals(ValidationResult.Success, result, "对端已核对 + 口令正确 ⇒ 必须通过")
            assertEquals(0, device.publickeyAuthAttempts, "通过的那一次也不许有公钥认证参与")
        } finally {
            runCatching { device.close() }
        }
    }

    // ========================================================================
    // 四、连不上 ⇒ CONNECTIVITY（第四类，与前三类的动作不同）
    // ========================================================================

    @Test
    @DisplayName("★ 有锚但连不上 ⇒ CONNECTIVITY（不是 AUTHENTICATION，也不是 HOST_KEY）")
    fun `unreachable is its own kind`() {
        // 占一个端口再立刻放掉 ⇒ 这个端口上**确定**没有监听者（比"赌 1 端口没人听"更稳）。
        val closed = java.net.ServerSocket(0).use { it.localPort }
        val target = deviceRecord("MOCK1", "127.0.0.1", closed, fingerprint = wrongFingerprint)

        val result = RealCredentialValidator.validate(target, "u", "p")

        assertEquals(
            ValidationResult.Failed(ValidationResult.Kind.CONNECTIVITY),
            result,
            "连不上不能报成口令错（那会让人去改一个没问题的口令，并反复重试）",
        )
    }
}
