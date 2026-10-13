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
        FileDeviceTable.open(devicesDir(dir)).create(id, host, port, fingerprint, createdBy)
        return devicesDir(dir)
    }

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
        CredentialStore.store(DeviceCredential(host = id, username = username, password = Secret.of(password.toCharArray())))
        return table
    }
}
