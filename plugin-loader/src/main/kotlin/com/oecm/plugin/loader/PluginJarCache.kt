/*
 * OECM — plugin-loader
 * 插件 jar 的**加载副本**缓存
 *
 * ⚠️⚠️ 【为什么需要这一层：这不是"测试环境差异"，是产品缺陷】
 *    原先 [PluginArtifacts.openClassLoader] 直接打开 `plugins/foo.jar`。Windows 上
 *    Java 的 `JarFile` 打开文件时**不带 FILE_SHARE_DELETE**，于是插件运行期间：
 *      - `Files.delete(jar)`   → AccessDeniedException（用例 goner）
 *      - `Files.copy(new, jar)` 覆盖 → 同样被拒（用例 swapped）
 *    也就是说 **Windows 上"运维丢一个新 jar 就完成升级"这条能力根本做不到**——
 *    OS 层面就拒绝。而 §0 把"运行时热插拔不重启"列为**唯一具有排除力的硬需求**
 *    （§6.0 的整个选型论证都建立在它上面），故这是产品缺陷，不是环境差异。
 *
 *    Linux 上 `unlink` 被打开的文件是成功的（inode 活到最后一个句柄关闭），
 *    所以这个缺陷在 Linux 上**永远不会暴露**——本地全绿也不代表它在 Windows 上能用。
 *
 * ⚠️ 修法（业界标准做法，Tomcat 的 `antiResourceLocking` 同理）：
 *    发现插件时先把原件**复制**到私有目录，`URLClassLoader` 开**副本**；
 *    `plugins/` 里的原件**从不被持有**，运维随时可删可换。
 *
 * ★ 额外收益（不只是为了 Windows）：**原子性**。原先类加载器读的是一个正被 watcher
 *   盯着的活文件，若有人在读取途中覆盖它，可能加载到半新半旧的内容，而症状是
 *   某个类找不到/字段错乱——极难归因。副本是**复制完成后**才打开，天然消除这个竞态。
 *
 * ⚠️ 副本名用**内容哈希**（`<id>-<sha256 前 16 位>.jar`）：
 *    换 jar 自然得到新名字，不会去重用一个可能仍被 Windows 锁住的旧名字；
 *    同时"同名即同内容"，重复安装同一内容时无需再次写盘（也就不去碰任何被锁的文件）。
 */
package com.oecm.plugin.loader

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * `plugins/` 下存放加载副本的私有子目录。
 *
 * ⚠️ 【为什么放在 plugins/ 里面】让"插件目录"仍然只有一个概念：运维复制整个
 *    `plugins/` 目录就等于连同缓存一起搬走，不需要知道哪里还有第二份状态。
 *
 * ⚠️ 【为什么不会触发 watcher】`WatchService` **不是递归的**：在子目录里创建文件
 *    不会给被监听的父目录投递事件。加上发现逻辑只扫顶层 `.jar` 常规文件，
 *    所以"复制副本"这个动作**不会**被自己的 watcher 看见——否则就是死循环。
 *    这两条都有用例钉住（CopyLoadTest）。
 */
internal class PluginJarCache(
    val dir: Path,
) {
    companion object {
        /** 私有目录名。以 '.' 开头，运维一眼能看出它不是插件。 */
        const val DIR_NAME: String = ".loaded-copies"

        /** 内容哈希取前多少个十六进制字符（64 bit，碰撞概率可忽略，命名也还短）。 */
        const val HASH_CHARS: Int = 16

        /** 在插件目录下算出私有副本目录。 */
        fun forPluginsDir(pluginsDir: Path): PluginJarCache = PluginJarCache(pluginsDir.resolve(DIR_NAME))

        /** id 里可能有路径分隔符等字符（id 来自插件清单），落到文件名前必须净化。 */
        internal fun sanitize(pluginId: String): String =
            pluginId
                .map { if (it.isLetterOrDigit() || it == '.' || it == '_' || it == '-') it else '_' }
                .joinToString("")
                .take(64)
                .ifEmpty { "plugin" }
    }

    /**
     * 把 [original] 复制为副本并返回副本路径。
     *
     * ⚠️ **幂等且不触碰可能被锁定的文件**：若同名副本已存在且内容哈希一致，直接复用
     *    （不做任何写操作）。这正是"重复安装同一内容"与"Windows 上重装"都能过的原因。
     */
    fun copyOf(
        original: Path,
        pluginId: String,
    ): Path {
        Files.createDirectories(dir)
        val hash = sha256Hex(original)
        val target = dir.resolve("${sanitize(pluginId)}-$hash.jar")

        if (Files.exists(target)) {
            // 内容寻址：同名即同内容。只有内容**不同**（哈希前缀碰撞或文件被篡改）
            // 才需要覆盖；那种情况极罕见，且此处覆盖是安全的——当前没有任何类加载器
            // 在用它（在用的那个一定是加载器自己按同名哈希生成的）。
            if (sha256Hex(target) == hash) return target
            Files.deleteIfExists(target)
        }

        // 先写临时名再原子改名：中途失败不会留下一个"看起来完整但内容不全"的副本，
        // 而类加载器一旦读到那种文件，报的是 ClassFormatError 之类的误导性错误。
        val tmp = Files.createTempFile(dir, "copy-", ".tmp")
        try {
            Files.copy(original, tmp, StandardCopyOption.REPLACE_EXISTING)
            moveInto(tmp, target)
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(tmp) }
            throw IOException("复制插件副本失败：$original → $target（${t.javaClass.simpleName}: ${t.message}）", t)
        }
        return target
    }

    private fun moveInto(
        tmp: Path,
        target: Path,
    ) {
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            // 部分文件系统（某些网络盘/容器卷）不支持原子改名——退化为普通改名，
            // 仍然"一次改名完成"，不会出现半份文件。
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /** 删除一个副本；不存在或删不掉都不抛（删不掉=Windows 上还有句柄没关，见 [PluginLoader] 的注释）。 */
    fun delete(copy: Path?): Boolean {
        if (copy == null) return true
        return runCatching { Files.deleteIfExists(copy) }.getOrDefault(false)
    }

    /** 当前目录下的副本文件（不含临时文件）。 */
    fun listCopies(): List<Path> {
        if (!Files.isDirectory(dir)) return emptyList()
        return Files.list(dir).use { s ->
            s.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".jar") }.toList()
        }
    }

    /**
     * 清扫孤儿副本：**没有任何在册记录引用**的副本，以及上次崩溃残留的 `.tmp`。
     *
     * ⚠️ 【为什么必须清扫】进程崩溃/被杀时会留下副本；它们既占空间，也会让
     *    "同名即同内容"的复用判断在磁盘上积累垃圾。孤儿判据必须是"在册记录集合"，
     *    而不是"文件是否比某个时间新"——后者会在运维重启期间误删正在用的副本。
     *
     * @param referenced 仍在册的副本路径集合（来自各 [PluginRecord.loadedJarPath]）
     * @return 被清掉的文件数（供日志/测试断言）
     */
    fun sweepOrphans(referenced: Set<Path>): Int {
        if (!Files.isDirectory(dir)) return 0
        val keep = referenced.filterNotNull().map { it.toAbsolutePath().normalize() }.toSet()
        var removed = 0
        Files.list(dir).use { s ->
            s.forEach { p ->
                val name = p.fileName.toString()
                val isTemp = name.endsWith(".tmp")
                val isOrphanCopy = name.endsWith(".jar") && p.toAbsolutePath().normalize() !in keep
                if (isTemp || isOrphanCopy) {
                    if (runCatching { Files.deleteIfExists(p) }.getOrDefault(false)) removed++
                }
            }
        }
        return removed
    }

    private fun sha256Hex(path: Path): String {
        val md = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }.take(HASH_CHARS)
    }
}
