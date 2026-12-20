/*
 * OECM — mock-device (test)
 * 主机密钥：**持久化**、指纹、known_hosts 行
 *
 * ============================================================================
 * 【为什么这一组是本任务的核心】
 *
 * 独立程序要能被"当成真机接上去"，第一道坎不是协议而是**身份**：
 * 真机的主机密钥长期不变，客户端才可能把指纹写进信任锚。
 * mock 原先是内存密钥（每次启动都变）⇒ 客户端只能 `AcceptAny` ⇒ 那条路**证明不了**
 * "档案 → 准入 → 信任锚 → 取数 → 报告"的完整链路。
 * 故这里钉住四件事：
 *   ① 同一路径两次加载 ⇒ **同一把密钥、同一个指纹**（重启之间不变）；
 *   ② 指纹是 OpenSSH 风格 `SHA256:…`（与客户端同一实现，抄过去就能用）；
 *   ③ `known_hosts` 行在非 22 端口时是 `[host]:port` 形式（写错 = "加了条目还被拒"）；
 *   ④ 不给路径时确实是"每次不同"——这条**不是**缺陷，而是把默认值钉住：
 *      独立程序默认落盘，测试/一次性演示才用临时密钥。
 * ============================================================================
 */
package com.oecm.mockdevice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

class HostKeyTest {
    private fun tempKeyPath(): Path =
        Files.createTempDirectory("oecm-hostkey-").resolve("nested").resolve("hostkey.ser")

    @Test
    @DisplayName("★ 同一路径两次加载 ⇒ 同一把密钥（重启之间指纹不变，客户端才能配信任锚）")
    fun `persisted key survives reload`() {
        val path = tempKeyPath()

        val first = HostKey.loadOrCreate(path)
        assertTrue(first.created, "首次应当是**新建**（启动输出要如实说）")
        assertTrue(Files.isRegularFile(path), "密钥应落盘：$path")

        val second = HostKey.loadOrCreate(path)
        assertFalse(second.created, "第二次应当是**复用**：${second.path}")
        assertEquals(first.fingerprint, second.fingerprint, "重启后指纹必须不变（否则客户端只能 AcceptAny）")
        assertEquals(first.keyType, second.keyType)
    }

    @Test
    @DisplayName("★ 密钥文件的父目录不存在时也能落盘（默认路径在 ~/.oecm/mock-device/ 下）")
    fun `creates parent directories`() {
        val path = tempKeyPath()
        assertFalse(Files.exists(path.parent), "前置条件：父目录还不存在")
        HostKey.loadOrCreate(path)
        assertTrue(Files.isRegularFile(path))
    }

    @Test
    @DisplayName("★ 指纹是 OpenSSH 风格 SHA256:…（与客户端同一实现，抄过去就能用）")
    fun `fingerprint format`() {
        val loaded = HostKey.loadOrCreate(tempKeyPath())
        assertTrue(
            loaded.fingerprint.startsWith("SHA256:"),
            "指纹形态必须与 OpenSSH/客户端一致，实际=${loaded.fingerprint}",
        )
        // base64 体（去掉前缀与填充后）应当有内容
        assertTrue(
            loaded.fingerprint
                .removePrefix("SHA256:")
                .trimEnd('=')
                .length >= 40,
        )
    }

    @Test
    @DisplayName("★ known_hosts 行：非 22 端口用 [host]:port（写错 = 加了条目还被拒）")
    fun `known hosts line uses bracketed hostport`() {
        val key = HostKey.loadOrCreate(tempKeyPath()).publicKey
        val line = HostKey.knownHostsLine("127.0.0.1", 8300, key)

        assertTrue(line.startsWith("[127.0.0.1]:8300 "), "实际=$line")
        assertTrue(line.contains("ssh-") || line.contains("ecdsa-"), "行里要带密钥类型：$line")
        // 22 端口是 OpenSSH 的缺省，不加方括号（否则 known_hosts 匹配不上）
        assertTrue(HostKey.knownHostsLine("10.1.2.3", 22, key).startsWith("10.1.2.3 "))
    }

    @Test
    @DisplayName("不给路径 ⇒ 临时密钥：两次**不同**（独立程序默认不用它，见 MockDeviceConfig 说明）")
    fun `ephemeral keys differ`() {
        val a = HostKey.loadOrCreate(null)
        val b = HostKey.loadOrCreate(null)
        assertNull(a.path)
        assertNull(b.path)
        assertNotEquals(a.fingerprint, b.fingerprint, "临时密钥每次不同——这正是'无法配信任锚'的原因")
    }

    @Test
    @DisplayName("默认路径在用户目录下（仓库外，不该把密钥材料提交进版本库）")
    fun `default path is outside the repo`() {
        val p = HostKey.defaultPath()
        assertEquals(HostKey.DEFAULT_FILE_NAME, p.fileName.toString())
        assertTrue(p.toString().contains(".oecm"), "实际=$p")
        assertTrue(
            p.parent.toString().contains("mock-device"),
            "默认路径要能一眼看出属于哪个工具：$p",
        )
    }
}
