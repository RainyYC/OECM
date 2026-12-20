/*
 * OECM — plugin-loader
 * 测试公共基座：临时目录 + 假插件工厂 + 加载器装配
 *
 * ⚠️ 【为什么把"装配一份加载器"收成一个方法，而不是每个测试各写一遍】
 *   加载器有若干必须同时正确的装配细节（注入什么 CoreServices、
 *   核心 SPI 版本取什么、plugins 目录指向哪里）。若每个测试各写一遍，
 *   就会出现"某个测试用了错的装配，于是它的绿灯不证明任何事"——
 *   而那种测试恰恰是最危险的：它让缺失的覆盖看起来是有的。
 */
package com.oecm.plugin.loader

import com.oecm.plugin.loader.testkit.FakePluginCompiler
import com.oecm.plugin.loader.testkit.FakePluginSpec
import java.nio.file.Files
import java.nio.file.Path

/**
 * 加载器测试基座。
 *
 * 每个测试用 [newHarness] 起一个**全新的临时目录 + 全新的加载器**，
 * 故测试之间没有任何共享状态（共享状态会让测试顺序影响结果，
 * 而插件加载器的共享状态恰恰是最难复原的那类：静态注册表、线程、ClassLoader）。
 */
abstract class LoaderTestBase {
    /**
     * 一个用例的完整环境。
     *
     * @param root 临时根目录（放 jar 与编译产物）。用例结束时由 [cleanup] 删除。
     * @param pluginsDir 插件目录（受 WatchService 监听的那个）。
     * @param loader 被测加载器。
     * @param services 注入的核心服务（测试可读回审计）。
     */
    class Harness(
        val root: Path,
        val pluginsDir: Path,
        val loader: PluginLoader,
        val services: CoreServices,
    ) {
        /**
         * 在 [root] 下编译一个假插件，并**放进 pluginsDir**。
         *
         * ⚠️ 先编译到 root 再拷贝/直接生成到 pluginsDir：编译产物（src/classes）
         *    不能落在 pluginsDir 里，否则它们会被当成待装载的文件。
         *    本方法让 jar 直接生成在 pluginsDir 下，而编译中间产物在 root 下。
         */
        fun fakePlugin(spec: FakePluginSpec): Path {
            val jar = FakePluginCompiler.build(root, spec)
            val target = pluginsDir.resolve(jar.fileName)
            Files.createDirectories(pluginsDir)
            Files.copy(jar, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            return target
        }

        /** 只编译不放进目录（用于需要自己控制投放时机的用例）。 */
        fun buildOnly(spec: FakePluginSpec): Path = FakePluginCompiler.build(root, spec)

        fun cleanup() {
            loader.shutdown()
            // ⚠️ 递归删除由测试基类负责（Harness 是静态嵌套类，拿不到基类的成员函数）。
            //    这里只保证加载器被关掉——它持有线程与 ClassLoader，是最要紧的那部分。
            runCatching {
                Files.walk(root).use { stream ->
                    stream.sorted(Comparator.reverseOrder()).forEach {
                        runCatching { Files.deleteIfExists(it) }
                    }
                }
            }
        }
    }

    protected fun newHarness(
        coreSpiVersion: String = SpiVersion.CURRENT,
        config: Map<String, String> = emptyMap(),
        sessionProvider: SessionProvider = UnavailableSessionProvider,
    ): Harness {
        val root = Files.createTempDirectory("oecm-loader-test-")
        val pluginsDir = root.resolve("plugins")
        Files.createDirectories(pluginsDir)
        val services =
            CoreServices(
                audit = InMemoryAuditSink(),
                configSource = PluginConfigSource { config },
                sessionProvider = sessionProvider,
            )
        val loader = PluginLoader(pluginsDir, services, coreSpiVersion)
        return Harness(root, pluginsDir, loader, services)
    }

    /** 用例收尾：清临时目录。 */
    protected fun deleteRecursively(path: Path) {
        if (!Files.exists(path)) return
        Files.walk(path).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach {
                runCatching { Files.deleteIfExists(it) }
            }
        }
    }

    /**
     * 就地改写 jar 里的 `META-INF/oecm-plugin.properties`。
     *
     * ⚠️ 【为什么需要它，而不是把"非法清单"做成 FakePluginSpec 的一个开关】
     *    开关只能表达我们**预先想到**的那几种非法形态。而"描述符非法"是一整个类别
     *    （缺 id / 缺 spiVersion / 版本格式错 / 能力串无法解析 / 空文件……），
     *    用一个通用改写器才能逐个覆盖，且新增一种形态不需要改夹具编译器。
     *
     * ⚠️ 重写 jar 时必须**重建整个 zip**：zip 不支持原地替换条目内容。
     *    实现上先读到内存、删原文件、再写新文件。
     */
    protected fun rewriteManifestProperty(
        jar: Path,
        workDir: Path,
        removeKeys: Set<String> = emptySet(),
    ) {
        val entries = LinkedHashMap<String, ByteArray>()
        java.util.zip.ZipFile(jar.toFile()).use { zip ->
            zip.entries().asSequence().forEach { entry ->
                if (!entry.isDirectory) {
                    entries[entry.name] = zip.getInputStream(entry).use { it.readBytes() }
                }
            }
        }
        val manifestName = ModuleDescriptor.MANIFEST_ENTRY
        val original = entries[manifestName] ?: error("jar 里没有 $manifestName：$jar")
        val rewritten =
            original
                .toString(Charsets.UTF_8)
                .lineSequence()
                .filterNot { line -> removeKeys.any { line.startsWith("$it=") } }
                .joinToString("\n")
        entries[manifestName] = rewritten.toByteArray(Charsets.UTF_8)

        Files.delete(jar)
        java.util.jar.JarOutputStream(Files.newOutputStream(jar)).use { out ->
            entries.forEach { (name, bytes) ->
                out.putNextEntry(java.util.jar.JarEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
        }
    }

    // ---- 常用假插件定义（集中一处，避免各测试写着写着就不一致）----

    /** 无依赖、无能力的最小插件。 */
    protected fun simpleSpec(id: String = "fake-simple") = FakePluginSpec(id = id)

    /** 提供 cross-management@1.0.0。 */
    protected fun providerSpec(
        id: String = "fake-provider",
        capability: String = "cross-management@1.0.0",
    ) = FakePluginSpec(id = id, provides = listOf(capability))

    /** 依赖 cross-management@1.x。 */
    protected fun consumerSpec(
        id: String = "fake-consumer",
        requirement: String = "cross-management@1.x",
    ) = FakePluginSpec(id = id, requires = listOf(requirement))
}
