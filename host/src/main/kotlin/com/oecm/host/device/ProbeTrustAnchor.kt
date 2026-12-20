/*
 * OECM — host
 * **取指纹用的空信任库**（机制；t80 把它从 app 的信任流服务里挪出来）
 *
 * ============================================================================
 * 【为什么需要它，以及为什么它必须是一份"机制"】
 *
 *  设备**还没有锚**的时候要探一次指纹给人看（P2 的裁决），而 `HostKeyPolicy.Fingerprints(空集)`
 *  **按设计被拒**（"空白名单 = 谁都连不上"是 fail-closed 的正确默认）。
 *  于是用"一个**没有该主机条目**的 known_hosts"表达"没有可比的条目"：
 *  `trusted=false` + 指纹照样带回来 ⇒ 那正是要展示给人判断的输入。
 *
 *  ⚠️ 它涉及**文件**（建一个 0600 空文件）⇒ 按 t80 的架构约束，存储机制的知识
 *     **只允许出现在实现/机制类里**，所以它不在 app 的信任流服务里（那里只拿策略）。
 * ============================================================================
 */
package com.oecm.host.device

import com.oecm.host.security.Log
import com.oecm.host.security.Logs
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/** 取指纹用的空信任库（一次建好，之后只读）。 */
class ProbeTrustAnchor private constructor(
    private val path: Path,
) {
    companion object {
        /** 文件名（放在设备表目录里，与设备表同处 0700 目录）。 */
        const val FILE_NAME: String = "probe-known_hosts"

        /**
         * 建/打开它。
         *
         * ⚠️ **不往已知主机里写任何东西**（写入等于"悄悄信任"，那正是 TOFU 的形态，P9 明令禁止）。
         */
        fun open(
            dir: Path,
            log: Log = Logs.logger("device.probe"),
        ): ProbeTrustAnchor {
            val file = dir.resolve(FILE_NAME)
            if (!Files.exists(file)) {
                runCatching {
                    if (!Files.exists(dir)) Files.createDirectories(dir)
                    Files.createFile(
                        file,
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
                    )
                }.onFailure { log.warn("取指纹用的空信任库建不起来（会退化成「只报连不上」）：$it") }
            }
            return ProbeTrustAnchor(file)
        }
    }

    /** "没有可比的条目"这个策略：不写、不信任，但把对端出示的指纹带回来。 */
    fun policy(): HostKeyPolicy = HostKeyPolicy.KnownHosts(path)
}
