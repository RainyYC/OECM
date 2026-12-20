/*
 * OECM — host (test)
 * 动态设备表（t74 切片①）：独占创建 / 持久 / 0600 / id 形状 / 凭据绝不进表
 *
 * 【为什么这几条要单独钉】
 *  · **独占创建**是"并发加同一台 ⇒ 恰一个成功"的**唯一**依据（没有它就得靠跨进程锁，
 *    而那种锁在崩溃/断电时会留下半写状态）⇒ 必须有用例，且**不靠 sleep**。
 *  · **id 是文件名**：不校验形状 = 一次任意路径写入（写者持有凭据库目录权限）。
 *  · **0600 与"凭据不进表"** 是 §9.2 在新落点上的两道口子。
 */
package com.oecm.host.device

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class FileDeviceTableTest {
    private fun open(dir: Path) = FileDeviceTable.open(dir.resolve("oecm-devices"))

    private fun add(
        store: FileDeviceTable,
        id: String,
        host: String = "10.1.2.9",
        fp: String? = null,
    ) = store.create(id, host, 830, fp, createdBy = "operator")

    // ========================================================================
    // 一、基本语义
    // ========================================================================

    @Test
    @DisplayName("★ 加设备 ⇒ 落盘（0600）且**重启后还在**（重新打开同一个目录就能看到）")
    fun `create persists and survives reopen`(
        @TempDir dir: Path,
    ) {
        val store = open(dir)
        val res = add(store, "PORT9", fp = "SHA256:abc")
        assertTrue(res is DeviceCreateResult.Created, "$res")

        // 重新打开（模拟进程重启）
        val reopened = open(dir)
        val loaded = reopened.get("PORT9")
        assertNotNull(loaded, "设备表必须持久：重启后还在")
        assertEquals("10.1.2.9", loaded!!.host)
        assertEquals("SHA256:abc", loaded.fingerprint)
        assertTrue(loaded.trustConfirmed, "有锚 ⇒ 信任已确认")
        assertEquals("operator", loaded.createdBy)

        // ★ 文件权限必须是 0600（"我以为是私有的"是这类文件最危险的错觉）
        val f = dir.resolve("oecm-devices").resolve("PORT9.properties")
        assertEquals(
            PosixFilePermissions.fromString("rw-------"),
            Files.getPosixFilePermissions(f),
            "设备表文件权限必须是 0600",
        )
    }

    @Test
    @DisplayName("★ 没有锚 ⇒ PENDING_TRUST（信任未确认）；setFingerprint 可确认、也可撤销")
    fun `fingerprint confirm and revoke`(
        @TempDir dir: Path,
    ) {
        val store = open(dir)
        add(store, "PORT9")
        assertFalse(store.get("PORT9")!!.trustConfirmed, "没有锚 ⇒ 未确认（PENDING_TRUST）")

        assertTrue(store.setFingerprint("PORT9", "SHA256:aaa"))
        assertEquals("SHA256:aaa", open(dir).get("PORT9")!!.fingerprint, "确认必须落盘")

        assertTrue(store.setFingerprint("PORT9", null))
        assertNull(open(dir).get("PORT9")!!.fingerprint, "撤销也要落盘（回到 PENDING_TRUST，不删设备）")

        assertFalse(store.setFingerprint("NOPE", "SHA256:x"), "不存在的设备 ⇒ false（不是静默成功）")
    }

    @Test
    @DisplayName("★ 删设备 ⇒ 文件没了、表里也没了；不存在 ⇒ false（不假装成功）")
    fun `delete removes the file`(
        @TempDir dir: Path,
    ) {
        val store = open(dir)
        add(store, "PORT9")
        assertTrue(store.delete("PORT9"))
        assertNull(store.get("PORT9"))
        assertFalse(Files.exists(dir.resolve("oecm-devices").resolve("PORT9.properties")))
        assertFalse(store.delete("PORT9"), "重复删 ⇒ false")
    }

    @Test
    @DisplayName("★ id 形状非法 ⇒ 拒绝，且**报错不回显可疑 id 的原文**")
    fun `illegal id is rejected`(
        @TempDir dir: Path,
    ) {
        val store = open(dir)
        for (bad in listOf("../escape", "a/b", "a b", "", "x".repeat(33), "设备")) {
            assertThrows(IllegalArgumentException::class.java, { add(store, bad) }, "id 应被拒：$bad")
        }
        val e = assertThrows(IllegalArgumentException::class.java) { add(store, "../escape") }
        assertFalse(e.message!!.contains("../escape"), "报错不得回显可疑 id 的原文：${e.message}")
        assertEquals(0, store.size(), "非法 id 一个都不许落盘")
    }

    // ========================================================================
    // 二、★ 独占创建（并发语义）
    // ========================================================================

    @Test
    @DisplayName("★★ 独占创建：文件已存在 ⇒ Exists（**确定性构造，不靠 sleep**）")
    fun `existing file means Exists`(
        @TempDir dir: Path,
    ) {
        val store = open(dir)
        assertTrue(add(store, "PORT9") is DeviceCreateResult.Created)
        val again = add(store, "PORT9", host = "10.9.9.9")
        assertTrue(again is DeviceCreateResult.Exists, "重复加必须是 Exists：$again")
        assertEquals(
            "10.1.2.9",
            (again as DeviceCreateResult.Exists).existing.host,
            "要回**现有那条**（创建者/时间/地址），而不是静默覆盖",
        )
        assertEquals("10.1.2.9", store.get("PORT9")!!.host, "后写的**不**能赢")
    }

    @Test
    @DisplayName("★★ 真并发：8 个线程同时加同一台 ⇒ 不变量是「恰好一个 Created」")
    fun `concurrent create has exactly one winner`(
        @TempDir dir: Path,
    ) {
        val store = open(dir)
        val latch = CountDownLatch(1)
        val created = AtomicInteger(0)
        val existed = AtomicInteger(0)
        val threads =
            (1..8).map { i ->
                Thread {
                    latch.await()
                    when (store.create("PORT9", "10.1.2.$i", 830, null, "op-$i")) {
                        is DeviceCreateResult.Created -> created.incrementAndGet()
                        is DeviceCreateResult.Exists -> existed.incrementAndGet()
                    }
                }.also { it.start() }
            }
        latch.countDown()
        threads.forEach { it.join(TimeUnit.SECONDS.toMillis(30)) }

        assertEquals(1, created.get(), "★ 恰好一个赢（O_EXCL 在替我们做 CAS）")
        assertEquals(7, existed.get(), "其余的必须拿到 Exists（而不是静默覆盖或静默丢弃）")
        assertEquals(1, open(dir).size(), "重启后也只有一条")
    }

    @Test
    @DisplayName("★ 别人建的设备（本进程未加载）⇒ 也能正确回 Exists 并读回那条")
    fun `foreign file is reported as Exists`(
        @TempDir dir: Path,
    ) {
        val other = open(dir)
        add(other, "PORT9", host = "10.7.7.7")
        // 另一个"进程"（另一个 store 实例）来加同一个 id
        val mine = open(dir)
        mine.delete("PORT9") // 让它以为自己没有（表里清了，文件也没了）
        add(other, "PORT9", host = "10.7.7.7")
        val res = add(mine, "PORT9", host = "10.8.8.8")
        assertTrue(res is DeviceCreateResult.Exists, "$res")
        assertEquals("10.7.7.7", (res as DeviceCreateResult.Exists).existing.host)
    }

    // ========================================================================
    // 三、§9.2：凭据绝不进设备表
    // ========================================================================

    @Test
    @DisplayName("★ 表文件里出现凭据形状的键 ⇒ **拒绝加载**（口令不许借设备表绕进 §9.2）")
    fun `credential shaped key is rejected`(
        @TempDir dir: Path,
    ) {
        val dir0 = dir.resolve("oecm-devices")
        Files.createDirectories(dir0)
        val f = dir0.resolve("BAD.properties")
        Files.createFile(f, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        Files.writeString(f, "id=BAD\nhost=10.0.0.1\npassword=SuperSecret123\n")
        val e = assertThrows(IllegalArgumentException::class.java) { FileDeviceTable.open(dir0) }
        assertFalse(e.message!!.contains("SuperSecret123"), "报错不得回显该值：${e.message}")
    }

    @Test
    @DisplayName("★ 表文件里出现未知键（白名单之外）⇒ 拒绝（表的形状是我们定的）")
    fun `unknown key is rejected`(
        @TempDir dir: Path,
    ) {
        val dir0 = dir.resolve("oecm-devices")
        Files.createDirectories(dir0)
        val f = dir0.resolve("ODD.properties")
        Files.createFile(f, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        Files.writeString(f, "id=ODD\nhost=10.0.0.1\nwhatever=x\n")
        assertThrows(IllegalArgumentException::class.java) { FileDeviceTable.open(dir0) }
    }

    @Test
    @DisplayName("★ 表文件权限不是 0600 ⇒ 加载**失败**（响亮：不许「我以为是私有的」）")
    fun `loose permission fails loud`(
        @TempDir dir: Path,
    ) {
        val dir0 = dir.resolve("oecm-devices")
        Files.createDirectories(dir0)
        val f = dir0.resolve("OPEN.properties")
        Files.createFile(f, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-r--r--")))
        Files.writeString(f, "id=OPEN\nhost=10.0.0.1\n")
        val e = assertThrows(IllegalStateException::class.java) { FileDeviceTable.open(dir0) }
        assertTrue(
            e.message!!.contains("OPEN.properties") || e.message!!.contains("权限"),
            "要说清是哪个文件/权限问题：${e.message}",
        )
    }

    @Test
    @DisplayName("★ 目录权限 0700（新建时直接建成，不是「先建后 chmod」）")
    fun `directory is 0700`(
        @TempDir dir: Path,
    ) {
        open(dir)
        val d = dir.resolve("oecm-devices")
        assertEquals(
            PosixFilePermissions.fromString("rwx------"),
            Files.getPosixFilePermissions(d),
            "设备表目录必须是 0700",
        )
    }

    @Test
    @DisplayName("★ 渲染出来的表项里**没有**凭据字段（结构性：列一遍键）")
    fun `rendered entry has no credential field`(
        @TempDir dir: Path,
    ) {
        val store = open(dir)
        add(store, "PORT9", fp = "SHA256:abc")
        val text = Files.readString(dir.resolve("oecm-devices").resolve("PORT9.properties"), StandardCharsets.UTF_8)
        val keys =
            text
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") && it.contains('=') }
                .map { it.substringBefore('=') }
                .toList()
        assertEquals(
            // ★ t80：厂商/型号已删 ⇒ 表项形状就是这些（键序 == 白名单，见 CredentialFieldLint）
            // ★ t80：厂商/型号删了；`source` 也删了（设备只有一个来源 ⇒ 它不携带信息）
            listOf("id", "host", "port", "fingerprint", "createdAt", "createdBy"),
            keys,
        )
    }
}
