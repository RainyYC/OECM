package com.oecm.host.security

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * 凭据加密的网：这些性质**必须是构造性的**，不能靠"我用了 AES"这句话。
 */
class CredentialCipherTest {
    private fun ring(
        id: String = "v1",
        seed: Byte = 7,
    ): CredentialKeyring = CredentialKeyring(mapOf(id to ByteArray(32) { seed }), id)

    @Test
    @DisplayName("★ 往返：加密再解密得到原文")
    fun roundTrip() {
        val c = CredentialCipher(ring())
        val plain = "user=ops-ro&pass=S3cret!".toByteArray()
        val sealed = c.seal("oxc-a", plain)
        assertTrue(c.open("oxc-a", sealed).contentEquals(plain))
    }

    @Test
    @DisplayName("★★ 每条密文不同（nonce 独立）：同一明文两次加密不得得到同一密文")
    fun nonceIsUnique() {
        val c = CredentialCipher(ring())
        val plain = "same".toByteArray()
        val a = c.seal("oxc-a", plain)
        val b = c.seal("oxc-a", plain)
        assertNotEquals(a.blob.toList(), b.blob.toList(), "nonce 复用会泄露明文异或值")
        assertTrue(c.open("oxc-a", a).contentEquals(plain))
        assertTrue(c.open("oxc-a", b).contentEquals(plain))
    }

    @Test
    @DisplayName("★★ AAD 绑设备：把 A 设备的密文搬到 B 设备行上必须解不开")
    fun aadBindsDevice() {
        val c = CredentialCipher(ring())
        val sealed = c.seal("oxc-a", "pw".toByteArray())
        assertThrows(Exception::class.java) {
            c.open("oxc-b", sealed)
        }
    }

    @Test
    @DisplayName("★★ 篡改一个 bit 必须失败（GCM 的认证标签），不得解出乱码当明文")
    fun tamperedCiphertextFails() {
        val c = CredentialCipher(ring())
        val sealed = c.seal("oxc-a", "pw".toByteArray())
        val broken = sealed.copy(blob = sealed.blob.copyOf().also { it[it.size - 2] = (it[it.size - 2] + 1).toByte() })
        assertThrows(Exception::class.java) { c.open("oxc-a", broken) }
    }

    @Test
    @DisplayName("★ 未知钥匙 id ⇒ 明确失败（轮换后旧钥必须保留，不能静默当成没凭据）")
    fun unknownKeyIdFails() {
        val c = CredentialCipher(ring())
        val sealed = c.seal("oxc-a", "pw".toByteArray())
        val other = CredentialCipher(ring(id = "v2", seed = 9))
        assertThrows(IllegalStateException::class.java) { other.open("oxc-a", sealed) }
    }
}

/**
 * 库版凭据：写入 → 重开 → 解出来的口令必须**逐字**等于原文。
 *
 * ⚠️ 这条专门钉一个真实踩过的 bug：`Secret.revealForSessionUse()` 返回 CharArray，
 *    字符串拼接会得到 `[C@1a2b3c`（看起来"存成功"，连设备却认证失败）。
 */
class SqliteCredentialVaultTest {
    @Test
    @DisplayName("★★ 重开库：用户名与口令逐字还原（不是 [C@hash）")
    fun roundTripRememberedCredential(
        @TempDir dir: Path,
    ) {
        val keyring = CredentialKeyring(mapOf("v1" to ByteArray(32) { 3 }), "v1")
        val store =
            com.oecm.host.store.SqliteStore
                .open(dir.resolve("oecm.db"))
        store.devices.insert(
            com.oecm.host.store
                .DeviceRow("DEV1", "127.0.0.1", 830, null, 1, 1L, "t"),
        )
        SqliteCredentialVault
            .lockedForTest(store, keyring)
            .put(
                "DEV1",
                "mockuser",
                com.oecm.host.security.Secret
                    .of("mockpass".toCharArray()),
            )

        // 重开一个 store（模拟进程重启）
        val reopened =
            com.oecm.host.store.SqliteStore
                .open(dir.resolve("oecm.db"))
        SqliteCredentialVault.lockedForTest(reopened, keyring)
        val got =
            com.oecm.host.security.CredentialStore
                .get("DEV1")
        org.junit.jupiter.api.Assertions
            .assertEquals("mockuser", got?.username)
        org.junit.jupiter.api.Assertions.assertEquals(
            "mockpass",
            got?.password?.revealForSessionUse()?.concatToString(),
            "口令被存成了 CharArray.toString()（[C@hash）—— 这会让设备认证失败",
        )
    }
}
