/*
 * OECM — mock-device / 主机密钥
 *
 * ============================================================================
 * 【为什么主机密钥必须持久化 —— 这是"等价于真机"的第一道坎】
 *
 * 真机的 SSH 主机密钥**长期不变**，运维把它写进 `known_hosts` 或指纹白名单，
 * 之后每次连接都拿它验对端身份。
 * 而 mock 原先是 `SimpleGeneratorHostKeyProvider()`（内存、每次启动重新生成）
 * ⇒ **每次重启指纹都变** ⇒ 客户端的信任锚无从配置：
 *   · 写指纹白名单 → 下次启动就失配（表现为"拒绝连接"，看起来像产品缺陷）；
 *   · 写 known_hosts → 同上，而且会不断催生新的"首次信任"条目。
 * 这正是 `check run --mock` 当初**只能**用 `InsecureAcceptAnyHostKey` 的根本原因
 * （见 app 的 CheckRun），于是那条路证明不了"档案 → 准入 → 信任锚 → 取数 → 报告"的
 * 完整链路——而那恰恰是用户在 UI 上要看的东西。
 *
 * 故独立程序**默认落盘**：同一台假设备在重启之间保持同一把密钥，
 * 并在启动时把指纹与可直接粘进 `known_hosts` 的一行打印出来。
 *
 * ⚠️ 密钥文件是**本机开发资产**，不是凭据：它是服务端自己的密钥材料，
 *    权限按文件系统默认（不特意 chmod）。但它**不该进版本库**——
 *    独立程序的默认路径在 `~/.oecm/mock-device/` 下（用户目录，天然在仓库外）。
 * ============================================================================
 */
package com.oecm.mockdevice

import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import java.nio.file.Files
import java.nio.file.Path
import java.security.PublicKey

/**
 * 主机密钥的"加载或生成" + 运维侧的两种呈现（指纹 / known_hosts 行）。
 *
 * ⚠️ 指纹算法刻意与客户端一致：MINA 的 [KeyUtils.getFingerPrint]（OpenSSH 风格 `SHA256:…`）。
 *    若这里换成十六进制 MD5（老 OpenSSH 风格），运维抄过去会**永远验不过**，
 *    而错误信息只会说"指纹不匹配"——本项目对这类"看起来像配置问题、其实是格式问题"
 *    的形态特别警惕，故用同一个函数，别自己拼。
 */
object HostKey {
    /** 独立程序的默认密钥文件（用户目录下，仓库外）。 */
    const val DEFAULT_FILE_NAME: String = "hostkey.ser"

    /** 默认路径：`~/.oecm/mock-device/hostkey.ser`。 */
    fun defaultPath(): Path =
        Path.of(
            System.getProperty("user.home") ?: ".",
            ".oecm",
            "mock-device",
            DEFAULT_FILE_NAME,
        )

    /** 已加载（或刚生成）的主机密钥：provider 给 SSHD 用，其余是给运维看的。 */
    data class Loaded(
        val provider: KeyPairProvider,
        val publicKey: PublicKey,
        /** 落盘路径；null = 只在内存里（测试/临时演示）。 */
        val path: Path?,
        /** 本次是**新建**的还是**复用**已有的（启动输出里要如实说）。 */
        val created: Boolean,
    ) {
        /** OpenSSH 风格指纹（`SHA256:…`）。 */
        val fingerprint: String get() = fingerprintOf(publicKey)

        /** 密钥类型（`ssh-rsa` / `ecdsa-sha2-nistp256` …）。 */
        val keyType: String get() = KeyUtils.getKeyType(publicKey)
    }

    /**
     * 加载或生成主机密钥。
     *
     * @param path null = 内存密钥（**每次不同**，仅测试/临时演示用；独立程序不用这条）。
     */
    fun loadOrCreate(path: Path?): Loaded {
        if (path == null) {
            val provider = SimpleGeneratorHostKeyProvider()
            val key = provider.loadKeys(null).first()
            return Loaded(provider, key.public, path = null, created = true)
        }

        val existed = Files.isRegularFile(path)
        path.parent?.let { Files.createDirectories(it) }
        val provider = SimpleGeneratorHostKeyProvider()
        provider.setPath(path)
        // loadKeys 在文件不存在时会**生成并落盘**（MINA 的语义），故这里一步搞定两件事。
        val key = provider.loadKeys(null).first() ?: error("主机密钥加载失败：$path")
        return Loaded(provider, key.public, path = path, created = !existed)
    }

    /** OpenSSH 风格指纹（`SHA256:…`）——与客户端 [KeyUtils.getFingerPrint] 同一实现。 */
    fun fingerprintOf(key: PublicKey): String = KeyUtils.getFingerPrint(key)

    /**
     * 生成**可直接粘进 `known_hosts`** 的一行。
     *
     * ⚠️ 端口非 22 时必须用 `[host]:port` 形式（OpenSSH 约定）。
     *    NETCONF 用的不是 22（这里默认 8300），写错的后果是"明明加了条目却还是被拒"——
     *    非常难查，故这行由程序生成而不是让人手抄。
     */
    fun knownHostsLine(
        host: String,
        port: Int,
        key: PublicKey,
    ): String {
        val hostPattern = if (port == 22) host else "[$host]:$port"
        return "$hostPattern ${PublicKeyEntry.toString(key)}"
    }
}
