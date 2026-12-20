/*
 * OECM — southbound (test)
 * ★ 展示文本契约的**运行期断言**：主机密钥那几条"运维真正会读到的话"
 *
 * ============================================================================
 * 【为什么挑这几条】
 * 主机密钥校验失败时打出的那段文字（`NetconfHostKeyException` 的消息、拒绝原因、逃生口告警）
 * 是运维在**设备连不上**时读到的第一段话——它承载"怎么改"的指引，最长、最容易带记号。
 * 故这里用**真实校验器**（`HostKeyVerifiers.create`）跑出真实的拒绝与告警，逐条断言纯文本：
 *   · 密钥变更（可能是中间人）· 指纹不在白名单 · 信任库文件不存在 · TOFU 不一致 ·
 *     逃生口 `InsecureAcceptAnyHostKey` 的告警；
 *   · 以及由拒绝现场拼出的 `NetconfHostKeyException` 整段消息（含粘贴就绪的 known_hosts 行）。
 *
 * ⚠️ 这些文本里带**指纹**与**路径**（hash 里可能恰好出现 `*`？不会——base64 字母表没有 `*`），
 *    判据不会因此误报。
 * ============================================================================
 */
package com.oecm.southbound.transport.netconf

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.PublicKey

class DisplayTextContractTest {
    private fun newKey(): PublicKey =
        KeyPairGenerator
            .getInstance("RSA")
            .apply { initialize(2048) }
            .generateKeyPair()
            .public

    private fun verifier(
        policy: HostKeyPolicy,
        warn: MutableList<String> = ArrayList(),
    ): Pair<HostKeyVerifier, MutableList<String>> =
        HostKeyVerifiers.create(policy, HOST, PORT) { msg -> warn.add(msg) } to warn

    @Test
    @DisplayName("★★ 四种拒绝原因的文本都是纯文本（密钥变更 / 指纹不在白名单 / 信任库不存在 / TOFU 不一致）")
    fun `host key rejection reasons are plain text`(
        @TempDir dir: Path,
    ) {
        val presented = newKey()
        val other = newKey()
        val reasons = ArrayList<String>()

        // ① 密钥变更：known_hosts 里记的是另一把
        val changed = dir.resolve("changed-known_hosts")
        Files.write(changed, (HostKeyFingerprint.knownHostsLine(HOST, PORT, other) + "\n").toByteArray())
        val (v1, _) = verifier(HostKeyPolicy.KnownHosts(changed))
        assertFalse(v1.verifyServerKey(null, null, presented), "密钥变更必须拒绝")
        reasons += v1.rejection()!!.reason

        // ② 指纹不在白名单
        val (v2, _) = verifier(HostKeyPolicy.Fingerprints(setOf(HostKeyFingerprint.of(other))))
        assertFalse(v2.verifyServerKey(null, null, presented), "指纹不在白名单必须拒绝")
        reasons += v2.rejection()!!.reason

        // ③ 信任库文件不存在（新部署最常见的状态）
        val (v3, _) = verifier(HostKeyPolicy.KnownHosts(dir.resolve("never-created")))
        assertFalse(v3.verifyServerKey(null, null, presented), "信任库不存在必须拒绝")
        reasons += v3.rejection()!!.reason

        // ④ TOFU：先信任一把，再拿另一把来（不一致 = 可能换机/中间人）
        val tofu = dir.resolve("tofu-known_hosts")
        val (v4, _) = verifier(HostKeyPolicy.TrustOnFirstUse(tofu))
        assertTrue(v4.verifyServerKey(null, null, other), "TOFU 首次应信任并放行")
        val (v5, _) = verifier(HostKeyPolicy.TrustOnFirstUse(tofu))
        assertFalse(v5.verifyServerKey(null, null, presented), "TOFU 之后换密钥必须拒绝")
        reasons += v5.rejection()!!.reason

        assertTrue(reasons.size >= 4, "四种拒绝各有原因：$reasons")
        reasons.forEachIndexed { i, r -> PlainText.assertPlain("拒绝原因 #${i + 1}", r) }

        // ★ 由拒绝现场拼出的**整段**消息（运维真正看到的那段，含粘贴就绪的 known_hosts 行）
        val rejection = v1.rejection()!!
        val exception =
            NetconfHostKeyException(
                host = rejection.host,
                port = rejection.port,
                fingerprint = rejection.fingerprint,
                reason = rejection.reason,
                knownHostsLine = rejection.knownHostsLine,
                trustStore = rejection.trustStore,
                policyDescription = rejection.policyDescription,
            )
        val message = exception.message!!
        assertTrue(message.contains("主机密钥校验失败"), message)
        assertTrue(message.contains("处置"), message)
        PlainText.assertPlain("NetconfHostKeyException 消息", message)
    }

    @Test
    @DisplayName("★ 逃生口（InsecureAcceptAnyHostKey）的告警是纯文本 —— 它是「不校验对端」的唯一提示")
    fun `insecure escape hatch warning is plain text`() {
        val warnings = ArrayList<String>()
        val (v, _) = verifier(HostKeyPolicy.InsecureAcceptAnyHostKey, warnings)
        assertTrue(v.verifyServerKey(null, null, newKey()), "逃生口必须放行")
        assertTrue(warnings.isNotEmpty(), "逃生口必须打告警（否则运维不知道身份未校验）")
        warnings.forEachIndexed { i, w -> PlainText.assertPlain("逃生口告警 #${i + 1}", w) }
    }

    private companion object {
        const val HOST = "127.0.0.1"
        const val PORT = 830
    }
}
