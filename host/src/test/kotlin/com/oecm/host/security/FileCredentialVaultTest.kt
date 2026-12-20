/*
 * OECM — host (test)
 * 文件凭据库（t74 切片②）：0600 / key=deviceId / 原子重写 / 删设备即删凭据 / 响亮失败
 *
 * 【为什么这几条要单独钉】
 *  · **key=deviceId** 是"孤儿凭据与连坐结构上不存在"的**唯一**依据（共享 key 就会有那个两难）；
 *  · **0600 + 响亮失败**：静默丢一条凭据与"从没配过"长得一模一样；
 *  · **写入同时进内存**：否则"刚写的要重启才生效"是个极难查的偶发。
 */
package com.oecm.host.security

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class FileCredentialVaultTest {
    @AfterEach
    fun tearDown() {
        CredentialStore.clear()
    }

    private fun open(dir: Path): FileCredentialVault =
        FileCredentialVault.open(dir.resolve(FileCredentialVault.DEFAULT_FILE))

    private fun secret(text: String) = Secret.of(text.toCharArray())

    @Test
    @DisplayName("★★ key = deviceId：按 id 取得到、且**删一条不影响另一条**（无孤儿、无连坐）")
    fun `key is deviceId and removal is isolated`(
        @TempDir dir: Path,
    ) {
        val file = open(dir)
        file.put("PORT9", "ops-ro", secret("pw-9"))
        file.put("PORT8", "ops-ro", secret("pw-8"))

        assertEquals(
            "pw-9",
            CredentialStore
                .get("PORT9")!!
                .password
                .revealForSessionUse()
                .concatToString(),
        )
        assertEquals(
            "pw-8",
            CredentialStore
                .get("PORT8")!!
                .password
                .revealForSessionUse()
                .concatToString(),
        )
        assertEquals(listOf("PORT8", "PORT9"), file.ids())

        assertTrue(file.remove("PORT9"), "删一台设备的凭据")
        assertNull(CredentialStore.get("PORT9"), "★ 内存里也必须跟着走（否则下一次扫描仍用旧口令）")
        assertEquals(
            "pw-8",
            CredentialStore
                .get("PORT8")!!
                .password
                .revealForSessionUse()
                .concatToString(),
            "★ 反向对照：删一条**不得**连坐另一条（key=deviceId 的意义）",
        )
        assertFalse(file.remove("PORT9"), "重复删 ⇒ false（不假装成功）")
    }

    @Test
    @DisplayName("★ 持久：重建实例（模拟重启）后仍在，且权限是 0600")
    fun `persists across reopen`(
        @TempDir dir: Path,
    ) {
        open(dir).put("PORT9", "ops-ro", secret("pw-9"))

        val f = dir.resolve(FileCredentialVault.DEFAULT_FILE)
        assertEquals(
            PosixFilePermissions.fromString("rw-------"),
            Files.getPosixFilePermissions(f),
            "凭据库必须是 0600",
        )

        CredentialStore.clear() // 模拟进程重启
        val reopened = open(dir)
        assertEquals(listOf("PORT9"), reopened.ids())
        assertEquals(
            "pw-9",
            CredentialStore
                .get("PORT9")!!
                .password
                .revealForSessionUse()
                .concatToString(),
            "重启后必须能取到",
        )
    }

    @Test
    @DisplayName("★ 覆盖（同一 id 再写）⇒ 只留一条，且内存里是新口令（反向对照：旧口令取不到）")
    fun `overwrite replaces in place`(
        @TempDir dir: Path,
    ) {
        val file = open(dir)
        file.put("PORT9", "ops-ro", secret("old-pw"))
        file.put("PORT9", "ops-rw", secret("new-pw"))

        assertEquals(listOf("PORT9"), file.ids(), "覆盖不得留下第二行")
        assertEquals(
            "new-pw",
            CredentialStore
                .get("PORT9")!!
                .password
                .revealForSessionUse()
                .concatToString(),
        )
        assertEquals("ops-rw", CredentialStore.get("PORT9")!!.username)
        val text = Files.readString(dir.resolve(FileCredentialVault.DEFAULT_FILE))
        assertFalse(text.contains("old-pw"), "旧口令不得残留在文件里")
        assertTrue(text.contains("new-pw"), "新口令必须在（本文件就是它的家）")
    }

    @Test
    @DisplayName("★ 字段里的制表符/换行 ⇒ 拒（否则能在 TSV 里伪装成新的一行）")
    fun `field injection is rejected`(
        @TempDir dir: Path,
    ) {
        val file = open(dir)
        assertThrows(IllegalArgumentException::class.java) { file.put("PORT9", "a\tb", secret("x")) }
        assertThrows(IllegalArgumentException::class.java) { file.put("PORT9", "a\nb", secret("x")) }
        assertThrows(IllegalArgumentException::class.java) { file.put("PORT9\tX", "u", secret("x")) }
        assertThrows(IllegalArgumentException::class.java) { file.put("", "u", secret("x")) }
        assertEquals(emptyList<String>(), file.ids(), "被拒的写入不得落盘")
    }

    @Test
    @DisplayName("★ 覆盖写（原子重写）之后权限**仍是 0600**，且没有留下临时文件")
    fun `rewrite keeps 0600 and leaves no temp file`(
        @TempDir dir: Path,
    ) {
        val target = dir.resolve("oecm-credentials.tsv")
        val file = FileCredentialVault.open(target)
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(target)))
        // 覆盖写两次（第一次后文件已存在 ⇒ 走的是"临时文件 + ATOMIC_MOVE"那条路）
        file.put("PORT9", "u1", secret("pw-1"))
        file.put("PORT9", "u2", secret("pw-2"))
        assertEquals(
            "rw-------",
            PosixFilePermissions.toString(Files.getPosixFilePermissions(target)),
            "覆盖写之后权限必须仍是 0600（原子重写要在**临时文件**上就带 0600）",
        )
        val leftovers = Files.list(dir).use { it.toList() }.filter { it.fileName.toString().contains(".tmp") }
        assertTrue(leftovers.isEmpty(), "重写不得留下临时文件：$leftovers")
    }

    @Test
    @DisplayName("★ 权限不是 0600 ⇒ 加载**失败**（响亮：不许「我以为是私有的」），且不回显行内容")
    fun `loose permission fails loud`(
        @TempDir dir: Path,
    ) {
        val f = dir.resolve(FileCredentialVault.DEFAULT_FILE)
        Files.createFile(f, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-r--r--")))
        Files.writeString(f, "PORT9\tops\tSuperSecret123\n")
        val e = assertThrows(IllegalStateException::class.java) { open(dir) }
        assertTrue(e.message!!.contains("0600"), "要说清权限要求：${e.message}")
        assertFalse(e.message!!.contains("SuperSecret123"), "★ 报错不得回显行内容（它含口令）")
    }

    @Test
    @DisplayName("★ 列数不对 ⇒ 加载**失败**（响亮：静默丢一条看起来与「从没配过」一样），且不回显")
    fun `malformed line fails loud`(
        @TempDir dir: Path,
    ) {
        val f = dir.resolve(FileCredentialVault.DEFAULT_FILE)
        Files.createFile(f, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        Files.writeString(f, "PORT9\tops\n")
        val e = assertThrows(IllegalStateException::class.java) { open(dir) }
        assertFalse(e.message!!.contains("ops"), "报错不回显行内容")
    }

    @Test
    @DisplayName("★ 注释/空行被容忍（人手维护过的文件不该因为多一个空行就打不开）")
    fun `comments and blanks are tolerated`(
        @TempDir dir: Path,
    ) {
        val f = dir.resolve(FileCredentialVault.DEFAULT_FILE)
        Files.createFile(f, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        Files.writeString(f, "# 注释\n\nPORT9\tops-ro\tpw-9\n\n")
        assertEquals(listOf("PORT9"), open(dir).ids())
    }

    @Test
    @DisplayName("★ 目录也不存在时能建起来（目录 0700、文件 0600）")
    fun `creates dir 0700 and file 0600`(
        @TempDir dir: Path,
    ) {
        val nested = dir.resolve("secrets")
        FileCredentialVault.open(nested.resolve(FileCredentialVault.DEFAULT_FILE))
        assertEquals(
            PosixFilePermissions.fromString("rwx------"),
            Files.getPosixFilePermissions(nested),
            "凭据库所在目录必须是 0700",
        )
        assertEquals(
            PosixFilePermissions.fromString("rw-------"),
            Files.getPosixFilePermissions(nested.resolve(FileCredentialVault.DEFAULT_FILE)),
        )
    }
}
