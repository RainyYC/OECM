/*
 * OECM — host.security
 * **设备凭据的加密**（§9.2：口令不能明文落库）
 *
 * ============================================================================
 * 【为什么是"可逆加密"，而用户口令是"单向哈希"】
 *
 *   设备凭据是**要送出去的**：服务端必须拿明文去和 NETCONF 设备做 SSH 认证。
 *   所以它只能加密（可逆），不能哈希。
 *   而"用户登录口令"只用于验证，绝不能可逆 —— 那是另一条轨道（本次未做）。
 *   ⇒ 两者混用是**事故级错误**：用哈希就登录不了设备；用加密就能还原所有人。
 *
 * ============================================================================
 * 【算法：AES-256-GCM】
 *
 *   · CBC/CTR 无完整性 ⇒ 密文可被篡改、可做填充预言；GCM 自带认证标签，改一个 bit 就解不开。
 *   · **每条独立 nonce（96 bit 随机）**：GCM 下 nonce 复用等于泄露明文异或值。
 *   · **AAD 绑 `device_id|key_id|v1`**：防止把 A 设备的密文搬到 B 设备行上（换行攻击）——
 *     AAD 不匹配 ⇒ 解密失败。
 *   · 存 `nonce ‖ ciphertext ‖ tag`（tag 由 JCA 附在密文尾部）。
 *
 * 【密钥从哪来：库外】
 *
 *   · 环境变量 `OECM_CRED_KEY`（base64，32 字节）优先；否则 `~/.oecm/cred.key`（0600）。
 *   · **绝不写库、绝不进日志、绝不进异常消息**。
 *   · **fail-closed**：库里有凭据、但拿不到密钥 ⇒ 凭据相关操作 503，不静默降级成明文。
 *   · `key_id` 随每条记录存：轮换时老数据仍可解，新写入用新钥。
 * ============================================================================
 */
package com.oecm.host.security

import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 加密后的凭据：`key_id` 用于轮换，`blob` 是 `nonce ‖ ciphertext ‖ tag`。 */
data class SealedCredential(
    val keyId: String,
    val blob: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is SealedCredential && keyId == other.keyId && blob.contentEquals(other.blob)

    override fun hashCode(): Int = keyId.hashCode() * 31 + blob.contentHashCode()
}

/**
 * 密钥提供者：`key_id → 32 字节密钥`。
 *
 * @param activeKeyId 新写入用的钥匙 id（轮换期间旧钥留在 [keys] 里解旧数据）
 */
class CredentialKeyring(
    private val keys: Map<String, ByteArray>,
    val activeKeyId: String,
) {
    fun keyOf(keyId: String): ByteArray? = keys[keyId]

    companion object {
        const val ENV_VAR: String = "OECM_CRED_KEY"
        const val DEFAULT_FILE: String = "cred.key"
        const val KEY_ID: String = "v1"

        /**
         * 从环境变量或 0600 文件加载；都拿不到 ⇒ **返回 null**（由调用方决定 fail-closed 的形态）。
         *
         * ⚠️ 返回 null 而不是抛异常：启动期不该因为"还没有凭据"就失败 ——
         *    只有**真的要用凭据**时才必须失败（见 `CredentialCipher.requireKeyring`）。
         */
        fun loadOrNull(
            env: Map<String, String> = System.getenv(),
            home: Path = Path.of(System.getProperty("user.home")),
        ): CredentialKeyring? {
            env[ENV_VAR]?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                return CredentialKeyring(mapOf(KEY_ID to decode(raw, ENV_VAR)), KEY_ID)
            }
            val file = home.resolve(".oecm").resolve(DEFAULT_FILE)
            if (!Files.exists(file)) return null
            val raw = Files.readString(file).trim()
            if (raw.isEmpty()) return null
            return CredentialKeyring(mapOf(KEY_ID to decode(raw, file.toString())), KEY_ID)
        }

        private fun decode(
            raw: String,
            source: String,
        ): ByteArray {
            val bytes =
                try {
                    Base64.getDecoder().decode(raw)
                } catch (e: IllegalArgumentException) {
                    throw IllegalStateException("凭据密钥不是合法 base64（来源：$source）", e)
                }
            require(bytes.size == 32) {
                "凭据密钥必须是 32 字节（AES-256），实际 ${bytes.size} 字节（来源：$source）"
            }
            return bytes
        }

        /**
         * **加载或首次生成**：环境变量 > 已有密钥文件 > （都无）生成一把并写进 `path`（0600）。
         *
         * ⚠️ 自动生成是为了"第一次跑就是加密的"，不是图省事：
         *    要求运维先配好密钥，实际结果是"先明文跑起来，密钥以后再说"。
         * ⚠️ 密钥文件**必须备份**：丢了 ⇒ 库里的凭据全部解不开（设计如此，不是缺陷）。
         */
        fun loadOrProvision(
            keyFile: Path,
            env: Map<String, String> = System.getenv(),
        ): CredentialKeyring {
            env[ENV_VAR]?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                return CredentialKeyring(mapOf(KEY_ID to decode(raw, ENV_VAR)), KEY_ID)
            }
            if (Files.exists(keyFile)) {
                val raw = Files.readString(keyFile).trim()
                if (raw.isNotEmpty()) return CredentialKeyring(mapOf(KEY_ID to decode(raw, keyFile.toString())), KEY_ID)
            }
            val generated = generate()
            keyFile.toAbsolutePath().parent?.let { Files.createDirectories(it) }
            val perms =
                java.nio.file.attribute.PosixFilePermissions
                    .fromString("rw-------")
            Files.createFile(
                keyFile,
                java.nio.file.attribute.PosixFilePermissions
                    .asFileAttribute(perms),
            )
            Files.writeString(keyFile, generated)
            return CredentialKeyring(mapOf(KEY_ID to decode(generated, keyFile.toString())), KEY_ID)
        }

        /** 首次部署时生成一把（运维把它存进环境变量/0600 文件）。 */
        fun generate(): String {
            val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
            return Base64.getEncoder().encodeToString(key)
        }
    }
}

/** 凭据的加解密。 */
class CredentialCipher(
    private val keyring: CredentialKeyring,
) {
    private val random = SecureRandom()

    /** AAD：绑设备 + 钥匙 id + 版本，防止密文在行之间搬家。 */
    private fun aad(
        deviceId: String,
        keyId: String,
    ): ByteArray = "$deviceId|$keyId|v1".toByteArray(Charsets.UTF_8)

    fun seal(
        deviceId: String,
        plaintext: ByteArray,
    ): SealedCredential {
        val keyId = keyring.activeKeyId
        val key =
            keyring.keyOf(keyId)
                ?: throw IllegalStateException("没有 active 钥匙：$keyId")
        val nonce = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(aad(deviceId, keyId))
        val ct = cipher.doFinal(plaintext)
        return SealedCredential(keyId, nonce + ct)
    }

    /**
     * 解密。
     *
     * ⚠️ 失败**不返回 null**：解不开意味着"密文被改过 / 钥匙不对 / AAD 错位"，
     *    三者都必须**大声失败** —— 静默当成"没有凭据"会让设备用空口令去连，
     *    症状是认证失败，排查方向会完全错。
     */
    fun open(
        deviceId: String,
        sealed: SealedCredential,
    ): ByteArray {
        val key =
            keyring.keyOf(sealed.keyId)
                ?: throw IllegalStateException("凭据用了未知的钥匙 id：${sealed.keyId}（轮换后旧钥必须保留）")
        require(sealed.blob.size > NONCE_BYTES + TAG_BYTES / 8) { "密文长度不合理：${sealed.blob.size}" }
        val nonce = sealed.blob.copyOfRange(0, NONCE_BYTES)
        val ct = sealed.blob.copyOfRange(NONCE_BYTES, sealed.blob.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(aad(deviceId, sealed.keyId))
        return cipher.doFinal(ct)
    }

    private companion object {
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128
        const val TAG_BYTES = 16
    }
}
