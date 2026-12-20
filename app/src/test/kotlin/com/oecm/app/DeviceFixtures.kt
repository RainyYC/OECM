/*
 * OECM — app (test)
 * **设备夹具**（t80）：把设备放进**设备表** —— 那是唯一来源。
 *
 * ★ 为什么要有这个文件：t80 删掉了"配置里的设备"（`devices.<id>.*`，遗留即启动失败），
 *   于是所有"这台设备存在"的测试都必须走**加设备**那条路。
 *   直接调 `FileDeviceTable.create` 与走 HTTP 加设备的**结果一致**（同一条路、同一个表），
 *   区别只是不必先起一个 HTTP 面（那是别的用例在测的东西）。
 */
package com.oecm.app

import com.oecm.host.device.FileDeviceTable
import com.oecm.host.security.CredentialStore
import com.oecm.host.security.DeviceCredential
import com.oecm.host.security.Secret
import java.nio.file.Path

internal object DeviceFixtures {
    /** 设备表目录（与 `FileDeviceTable.DIR_DEFAULT` 同源，避免两处各写一个字面量）。 */
    fun devicesDir(dir: Path): Path = dir.resolve(FileDeviceTable.DIR_DEFAULT)

    /** 放一台设备进表。@return 设备表目录 */
    fun seed(
        dir: Path,
        id: String,
        host: String = "127.0.0.1",
        port: Int = 830,
        fingerprint: String? = null,
        createdBy: String = "test",
    ): Path {
        val store =
            com.oecm.host.store.SqliteStore
                .open(dir.resolve("oecm.db"))
        com.oecm.host.device
            .SqliteDeviceTable(store)
            .create(id, host, port, fingerprint, createdBy)
        return devicesDir(dir)
    }

    /**
     * 测试用凭据验证器：**一律通过**。
     *
     * ⚠️ 用它的那些用例，对象**不是**"验证"（是"口令不回显 / 审计只记长度 / 文件权限"）。
     *    若让它们走真实验证器，每个用例都会去连一个不存在的地址并各等 10s ——
     *    既拖慢，又把"这台机器上恰好网络可达"变成结论的一部分。
     *    "验证本身"由 `CredentialValidationTest`（真设备）与 `DeviceCredentialGateTest`（路由）负责。
     */
    fun alwaysValidCredentials(): CredentialValidator = CredentialValidator { _, _, _ -> ValidationResult.Success }

    /** 永不通过（可指定类别）：用来钉"没验证通过就不许落库"这条。 */
    fun rejectingCredentials(kind: ValidationResult.Kind): CredentialValidator =
        CredentialValidator { _, _, _ -> ValidationResult.Failed(kind) }

    /** 放一台设备并给它在**凭据库**里配一条（`CredentialRef.Store(id)` —— 动态设备的唯一引用形态）。 */
    fun seedWithCredential(
        dir: Path,
        id: String,
        host: String = "127.0.0.1",
        port: Int = 830,
        username: String = "u",
        password: String = "p",
        fingerprint: String? = null,
    ): Path {
        val table = seed(dir, id, host, port, fingerprint)
        CredentialStore.store(
            DeviceCredential(host = id, username = username, password = Secret.of(password.toCharArray())),
        )
        return table
    }
}
