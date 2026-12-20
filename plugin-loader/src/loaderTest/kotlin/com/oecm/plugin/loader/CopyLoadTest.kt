/*
 * OECM — plugin-loader
 * ★ 加载副本（copy-load）的机理测试
 *
 * ⚠️⚠️ 【为什么这些用例断言的是"机理"而不是"占用"】
 *    要修的缺陷是：Windows 上 Java 的 `JarFile` 打开文件不带 FILE_SHARE_DELETE，
 *    于是插件运行期间删不掉/覆盖不了 `plugins/` 里的原件。**这在 Linux 上无法复现**——
 *    unlink 一个被打开的文件本来就成功。所以任何"测出文件被占用"的尝试都是空转。
 *
 *    能测、也必须测的是**机理**：类加载器打开的是**副本**，原件从不被持有。
 *    只要机理成立，Windows 上的锁定就无从发生（不再有句柄指向原件）；
 *    而机理在 Linux 上完完全全可以断言 —— 这也是本文件存在的意义。
 *
 * ⚠️ 与 goner/swapped 两个既有用例的关系：那两条在 Linux 上本来就过，
 *    在 Windows 上**修之前不过、修之后应当过**。那句话在本机无法验证，
 *    故写在这里而不是当成断言。
 */
package com.oecm.plugin.loader

import com.oecm.plugin.PluginState
import com.oecm.plugin.loader.testkit.FakePlugins
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

class CopyLoadTest : LoaderTestBase() {
    private val harnesses = ArrayList<Harness>()

    private fun harness(): Harness = newHarness().also { harnesses.add(it) }

    @AfterEach
    fun tearDown() {
        harnesses.forEach { runCatching { it.cleanup() } }
        harnesses.clear()
    }

    private fun copyDirOf(h: Harness): Path = h.loader.jarCacheDirForTest()

    private fun listCopies(h: Harness): List<String> {
        val dir = copyDirOf(h)
        if (!Files.isDirectory(dir)) return emptyList()
        return Files.list(dir).use { s -> s.map { it.fileName.toString() }.sorted().toList() }
    }

    // ========================================================================
    // 1. 机理：加载的是副本，不是原件
    // ========================================================================

    @Test
    fun `加载后类加载器打开的是副本而不是插件目录里的原件`() {
        val h = harness()
        val original = h.fakePlugin(simpleSpec(id = "copy-basic"))
        h.loader.discoverAndStart()

        val copy = h.loader.loadedCopyPathForTest("copy-basic")
        assertNotNull(copy, "装载后的插件必须有加载副本")
        assertNotEquals(
            original.toAbsolutePath(),
            copy!!.toAbsolutePath(),
            "★ 类加载器不得打开 plugins/ 里的原件——否则 Windows 上原件会被句柄钉住",
        )

        assertTrue(Files.isRegularFile(copy), "副本必须真的落盘：$copy")
        assertTrue(copy.startsWith(copyDirOf(h)), "副本必须放在私有目录里：$copy")
        assertEquals(
            original.toFile().readBytes().toList(),
            copy.toFile().readBytes().toList(),
            "副本内容必须与原件逐字节一致（否则加载的是别的东西）",
        )
        // ★★ 最关键的一条：**类加载器实际持有的 URL** 必须指向副本。
        //    只断言记录字段 loadedJarPath 是不够的——实现可以一边把它填成副本、
        //    一边仍旧去开原件（那种实现在 Linux 上全绿、Windows 上照样炸）。
        //    变异验证专门打这个洞：把 loadLocked 改回 rec.jarPath，本断言必红。
        val urls = h.loader.classLoaderUrlsForTest("copy-basic")
        assertEquals(
            listOf(copy.toUri().toURL().toString()),
            urls,
            "★ 类加载器的 URL 必须指向副本（这是「打开的是哪一份文件」的直接证据）",
        )
        assertTrue(
            urls.none { it.endsWith("/${original.fileName}") },
            "类加载器不得持有 plugins/ 里的原件 URL：$urls",
        )

        // 原件仍在（我们只是复制，没有搬走）
        assertTrue(Files.exists(original), "复制成功后原件必须还在原位")
    }

    @Test
    fun `副本名带内容哈希——换内容自然得到新名字`() {
        val h = harness()
        val jar = h.fakePlugin(simpleSpec(id = "copy-hash"))
        h.loader.discoverAndStart()
        val first =
            h.loader
                .loadedCopyPathForTest("copy-hash")!!
                .fileName
                .toString()

        assertTrue(first.startsWith("copy-hash-"), "副本名应以插件 id 开头便于排查：$first")
        assertTrue(first.endsWith(".jar"))
        val hashPart = first.removePrefix("copy-hash-").removeSuffix(".jar")
        assertEquals(PluginJarCache.HASH_CHARS, hashPart.length, "哈希段长度应固定：$first")
        assertTrue(hashPart.all { it in "0123456789abcdef" }, "哈希段应是十六进制：$first")

        // 换一个内容不同的 jar（同 id）→ 副本名必须变
        h.loader.unload("copy-hash")
        val newJar = h.fakePlugin(simpleSpec(id = "copy-hash").copy(provides = listOf("extra-cap@1.0.0")))
        h.loader.discoverAndStart()
        val second =
            h.loader
                .loadedCopyPathForTest("copy-hash")!!
                .fileName
                .toString()
        assertNotEquals(first, second, "内容变了副本名就该变；复用旧名字会撞上可能仍被锁住的旧文件")
        assertTrue(Files.exists(newJar))
    }

    // ========================================================================
    // 2. ★ 解耦：删/换原件不影响运行中的插件
    // ========================================================================

    @Test
    fun `★ 运行期间可以删除原件，且插件仍然从副本正常工作`() {
        val h = harness()
        val original = h.fakePlugin(simpleSpec(id = "decoupled"))
        h.loader.discoverAndStart()
        val snap = FakePlugins.snapshot(h.loader, "decoupled")!!

        // ① 加载后（**不关**类加载器、插件仍在跑）删原件
        Files.delete(original)
        assertFalse(Files.exists(original), "原件应已被删除")
        assertTrue(Files.exists(h.loader.loadedCopyPathForTest("decoupled")!!), "副本必须还在（插件还要用它）")

        // ② 插件仍然可用 —— 且这里刻意调用一个**尚未加载过**的方法：
        //    它的方法体里 new 了匿名 Runnable（PluginClass$2），属于插件类加载器，
        //    此刻只能从**副本**里加载。这比"调一个已经加载过的类"强得多。
        assertFalse(
            snap.callBoolean("submissionRejected"),
            "原件已删，插件仍应从副本加载类并正常工作",
        )
        assertEquals(PluginState.STARTED, h.loader.status("decoupled")?.state)
    }

    @Test
    fun `★ 运行期间原件被换成新内容，运行中的实例仍用旧副本（不再受覆盖影响）`() {
        val h = harness()
        val jar = h.fakePlugin(simpleSpec(id = "atomic"))
        h.loader.discoverAndStart()
        val copyBefore = h.loader.loadedCopyPathForTest("atomic")!!
        val bytesBefore = copyBefore.toFile().readBytes().toList()

        // 覆盖原件（模拟"运维直接往 plugins/ 里覆盖同名 jar"）。
        // 原先的实现会去读这个正被覆盖的活文件；副本方案下它与运行实例已无关系。
        val replacement = h.buildOnly(simpleSpec(id = "atomic").copy(provides = listOf("v2@1.0.0")))
        Files.copy(replacement, jar, java.nio.file.StandardCopyOption.REPLACE_EXISTING)

        assertEquals(
            bytesBefore,
            copyBefore.toFile().readBytes().toList(),
            "★ 副本内容必须不变：原件被覆盖不得影响正在运行的实例（原子性）",
        )
        assertEquals(PluginState.STARTED, h.loader.status("atomic")?.state)
        // 运行中的插件不受影响：仍能正常内省
        assertNotNull(FakePlugins.snapshot(h.loader, "atomic"))
    }

    // ========================================================================
    // 3. 卸载：先关 CL，再删副本
    // ========================================================================

    @Test
    fun `卸载后副本被删除，原件保持不动`() {
        val h = harness()
        val original = h.fakePlugin(simpleSpec(id = "cleanup"))
        h.loader.discoverAndStart()
        val copy = h.loader.loadedCopyPathForTest("cleanup")!!
        assertTrue(Files.exists(copy))

        h.loader.unload("cleanup")

        assertFalse(Files.exists(copy), "卸载后副本必须被删除（先关类加载器，再删）")
        assertNull(h.loader.loadedCopyPathForTest("cleanup"), "记录里的副本引用也要清掉，避免指向已删文件")
        assertTrue(Files.exists(original), "卸载**不得**删除运维的原件——那是他的文件")
    }

    @Test
    fun `onStart 失败被停用的插件，其副本也会被回收`() {
        val h = harness()
        h.fakePlugin(simpleSpec(id = "flaky-copy").copy(failOnStart = true))
        h.loader.discoverAndStart()

        assertEquals(PluginState.DISABLED, h.loader.status("flaky-copy")?.state)
        assertNull(
            h.loader.loadedCopyPathForTest("flaky-copy"),
            "停用路径也必须清掉副本（否则每次坏插件都在私有目录里留一份垃圾）",
        )
        assertTrue(listCopies(h).isEmpty(), "私有目录里不该有残留：${listCopies(h)}")
    }

    // ========================================================================
    // 4. 孤儿清扫
    // ========================================================================

    @Test
    fun `启动清扫孤儿副本：孤儿与崩溃残留的临时文件被清掉，在册插件的副本被保留`() {
        val h = harness()
        h.fakePlugin(simpleSpec(id = "kept"))
        h.loader.discoverAndStart()
        val keptCopy = h.loader.loadedCopyPathForTest("kept")!!
        val dir = copyDirOf(h)

        // 预置"上次进程崩溃留下"的东西：孤儿副本 + 半份临时文件
        val orphan = dir.resolve("ghost-deadbeefdeadbeef.jar")
        val tmp = dir.resolve("copy-crashed.tmp")
        Files.write(orphan, "not a real plugin".toByteArray())
        Files.write(tmp, "half written".toByteArray())

        // 再走一次发现（启动时就是第一次发现）
        h.loader.discoverAndStart()

        assertFalse(Files.exists(orphan), "没有任何在册记录引用的副本必须被清掉")
        assertFalse(Files.exists(tmp), "崩溃残留的临时文件必须被清掉")
        assertTrue(Files.exists(keptCopy), "★ 在册插件的副本必须被保留（它正在被类加载器使用）")
        assertEquals(
            listOf(keptCopy.fileName.toString()),
            listCopies(h),
            "清扫后目录里只应剩在册插件的副本：${listCopies(h)}",
        )
    }

    @Test
    fun `重复发现不会重复复制——同一内容复用同一份副本`() {
        val h = harness()
        h.fakePlugin(simpleSpec(id = "stable"))
        h.loader.discoverAndStart()
        val first = h.loader.loadedCopyPathForTest("stable")

        repeat(3) { h.loader.discoverAndStart() }

        assertEquals(first, h.loader.loadedCopyPathForTest("stable"), "重复发现必须幂等（复用同一副本）")
        assertEquals(1, listCopies(h).size, "私有目录里不应堆积多份副本：${listCopies(h)}")
    }

    // ========================================================================
    // 5. 私有目录不得被当成插件目录
    // ========================================================================

    @Test
    fun `私有副本目录不会被当成插件重复发现`() {
        val h = harness()
        h.fakePlugin(simpleSpec(id = "solo"))
        val firstRun = h.loader.discoverAndStart()

        assertEquals(listOf("solo"), firstRun)

        // 副本目录在 plugins/ 里，但它是一个**子目录**：非递归的 watcher 与只扫顶层
        // 的发现逻辑都不该看见它。再发现一次应当是幂等空操作，而不是多出一堆"插件"。
        // ⚠️ discoverAndStart() 返回的是"本次**新**启动的 id"，第二次自然是空——
        //    真正的判据是在册集合没变（不能拿返回值当"有没有发现"）。
        val secondRun = h.loader.discoverAndStart()
        assertEquals(emptyList<String>(), secondRun, "已在跑的插件不该被重复启动")
        assertEquals(
            listOf("solo"),
            h.loader.statuses().map { it.id },
            "私有目录不得变成插件来源（副本名里带哈希段，一旦被当成插件就会出现伪 id）",
        )
    }

    @Test
    fun `副本目录位于插件目录之内，但以点号开头且只放副本`() {
        val h = harness()
        h.fakePlugin(simpleSpec(id = "inside"))
        h.loader.discoverAndStart()

        val dir = copyDirOf(h)
        assertEquals(
            h.pluginsDir.resolve(PluginJarCache.DIR_NAME),
            dir,
            "副本目录应在 plugins/ 内（运维搬走 plugins/ 即带走全部状态）",
        )
        assertTrue(dir.fileName.toString().startsWith("."), "以点号开头，运维一眼能看出它不是插件")
        assertTrue(Files.isDirectory(dir))
    }

    // ========================================================================
    // 6. 重载走同一条副本路径
    // ========================================================================

    @Test
    fun `reload 换 jar 后旧副本被删、新副本按新内容生成`() {
        val h = harness()
        val jar = h.fakePlugin(simpleSpec(id = "reload-copy"))
        h.loader.discoverAndStart()
        val oldCopy = h.loader.loadedCopyPathForTest("reload-copy")!!

        // 换成内容不同的 jar 再 reload（reload 内部会先卸后装）
        val replacement = h.buildOnly(simpleSpec(id = "reload-copy").copy(provides = listOf("new-cap@1.0.0")))
        Files.copy(replacement, jar, java.nio.file.StandardCopyOption.REPLACE_EXISTING)

        val outcome = h.loader.reload("reload-copy", jar)
        assertTrue(outcome.succeeded, "重载应成功：${outcome.status}")

        val newCopy = h.loader.loadedCopyPathForTest("reload-copy")!!
        assertNotEquals(oldCopy, newCopy, "内容变了 → 新副本名")
        assertFalse(Files.exists(oldCopy), "旧副本必须被删掉（否则每次升级都在私有目录里留一份）")
        assertTrue(Files.exists(newCopy))
        assertEquals(1, listCopies(h).size, "目录里只应剩一份副本：${listCopies(h)}")
    }
}
