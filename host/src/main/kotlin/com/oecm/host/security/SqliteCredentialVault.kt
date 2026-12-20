/*
 * OECM — host.security
 * **设备凭据进库**（替换 `FileCredentialVault`）
 *
 * 库里只存**密文**（`device_credentials.secret`），明文在进程内存里，
 * 由 [CredentialStore] 持有（§9.2）。启动时把全部凭据解密装载进内存。
 *
 * ⚠️ **fail-closed**：库里有凭据行、但拿不到密钥 ⇒ 打开失败（不是静默跳过那一台）。
 *    静默跳过的症状是"某台设备认证失败"，排查方向会完全错。
 */
package com.oecm.host.security

import com.oecm.host.store.CredentialRow
import com.oecm.host.store.SqliteStore

class SqliteCredentialVault private constructor(
    private val store: SqliteStore,
    private val cipher: CredentialCipher,
    private val log: Log = Logs.logger("credential.db"),
) : CredentialVault {
    companion object {
        /**
         * 打开并装载。
         *
         * @param keyring 为 null ⇒ 库里**没有**凭据时允许启动；一旦发现有行 ⇒ 响亮失败。
         */
        fun open(
            store: SqliteStore,
            keyring: CredentialKeyring?,
            log: Log = Logs.logger("credential.db"),
        ): SqliteCredentialVault {
            val rows = store.credentials.all()
            if (rows.isNotEmpty() && keyring == null) {
                throw IllegalStateException(
                    "库里有 ${rows.size} 条设备凭据，但没有可用的加密密钥：" +
                        "设置 ${CredentialKeyring.ENV_VAR}（base64 32 字节）或 " +
                        "~/.oecm/${CredentialKeyring.DEFAULT_FILE}（0600）。" +
                        "⚠️ 不会静默跳过 —— 跳过会让设备用空口令去连。",
                )
            }
            val cipher = if (keyring != null) CredentialCipher(keyring) else null
            val vault = SqliteCredentialVault(store, cipher ?: FAKE, log)
            vault.loadIntoStore()
            return vault
        }

        /**
         * **测试专用**：指定密钥打开（生产必须走 [open]，密钥来自环境变量/0600 文件）。
         *
         * ⚠️ 它存在是因为夹具需要一个**可复现**的密钥；不给它，测试只能去读真实密钥文件。
         */
        fun lockedForTest(
            store: SqliteStore,
            keyring: CredentialKeyring,
        ): SqliteCredentialVault = SqliteCredentialVault(store, CredentialCipher(keyring))

        // 没有密钥时的占位：任何 put/读取都会失败（而不是偷偷用明文）
        private val FAKE = CredentialCipher(CredentialKeyring(mapOf("none" to ByteArray(32)), "none"))
    }

    private val lock = Any()
    private val keyringAvailable: Boolean = true

    private fun loadIntoStore() {
        val rows = store.credentials.all()
        if (rows.isEmpty()) return
        rows.forEach { row ->
            val plain =
                try {
                    cipher.open(row.deviceId, SealedCredential(row.keyId, row.secret))
                } catch (e: Exception) {
                    throw IllegalStateException("凭据解密失败（设备 ${row.deviceId}，key=${row.keyId}）：${e.message}", e)
                }
            val text = plain.toString(Charsets.UTF_8)
            val user = text.substringBefore('\u0000')
            val pass = text.substringAfter('\u0000', "")
            val secret = Secret.of(pass)
            runCatching { Redactor.registerSecret(secret) }
            CredentialStore.store(DeviceCredential(host = row.deviceId, username = user, password = secret))
        }
        log.info("已从库装载 ${rows.size} 条设备凭据（密文，内存保存）")
    }

    override fun ids(): List<String> = store.credentials.ids().sorted()

    override fun has(id: String): Boolean = store.credentials.find(id) != null

    override fun put(
        id: String,
        username: String,
        secret: Secret,
    ) {
        require(id.isNotBlank()) { "凭据的 key（设备 id）不得为空" }
        require(username.isNotBlank()) { "凭据的用户名不得为空" }
        require(!username.contains('\u0000') && !username.contains('\n')) { "用户名含非法字符" }
        // ⚠️ `revealForSessionUse()` 返回 **CharArray**：直接字符串拼接会得到 `[C@1a2b3c`，
        //    而不是口令本身 —— 症状是"凭据存进去了、写库成功、连设备却认证失败"。
        //    必须显式 `concatToString()`（实测踩过；单测里 `roundTripRememberedCredential` 钉住它）。
        val password = secret.revealForSessionUse().concatToString()
        val plain = (username + "\u0000" + password).toByteArray(Charsets.UTF_8)
        val sealed = cipher.seal(id, plain)
        synchronized(lock) {
            store.credentials.upsert(CredentialRow(id, sealed.keyId, sealed.blob, System.currentTimeMillis()))
            runCatching { Redactor.registerSecret(secret) }
            CredentialStore.store(DeviceCredential(host = id, username = username, password = secret))
        }
        plain.fill(0)
    }

    override fun remove(id: String): Boolean =
        synchronized(lock) {
            // ⚠️ 无论库里有没有这一行，都要清**内存**：删设备时"内存里还留着口令"
            //    是最坏的一种残留（设备已经不在表里，凭据却还能被取到）。
            CredentialStore.forget(id)
            store.credentials.delete(id)
        }
}
