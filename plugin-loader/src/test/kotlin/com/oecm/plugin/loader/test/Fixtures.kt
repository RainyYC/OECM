/*
 * OECM — plugin-loader 测试载体：目录夹具与事件等待
 *
 * 供热插拔测试使用：生成临时 plugins 目录、放入/移除/替换 jar，
 * 以及【带超时地】等待 WatchService 事件。
 *
 * ────────────────────────────────────────────────────────────────────────────
 * 为什么"等待事件"这件事必须由本类统一提供，而不是每个测试自己写
 * ────────────────────────────────────────────────────────────────────────────
 * WatchService 是【异步且会丢事件】的：它只保证"变更之后你会收到至少一个通知"，
 * 不保证每个文件操作对应一个事件。而测试最容易写成的形态是：
 *
 *     watchService.take()            // ← 没有超时
 *     assertThat(loader.plugins()).hasSize(1)
 *
 * 一旦被测实现漏了通知（正是要测的 bug），`take()` 会永久阻塞——
 * 测试不是失败，而是【挂死】。在 CI 上表现为"整个构建超时"，
 * 排查成本远高于一次断言失败，而且这类挂死会掩盖真正的问题：
 * 你只知道"卡住了"，不知道"卡在等哪个事件"。
 *
 * 故本类只提供带超时的等待，且超时时给出的消息包含【期望什么、实际看到了什么】。
 * ────────────────────────────────────────────────────────────────────────────
 */
package com.oecm.plugin.loader.test

import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardWatchEventKinds
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.name

/**
 * 一个临时的 plugins 目录。
 *
 * 生命周期由调用方用 `use { }` 管理（实现 AutoCloseable）。测试结束后整个目录被删除，
 * 避免"上一次测试残留的 jar 让下一次测试意外通过"——那是最难查的一类假绿。
 */
class PluginsDir private constructor(
    /** 目录本身。 */
    val path: Path,
    /** 本夹具自己持有的 WatchService（用于 [awaitChange] 等辅助等待）。 */
    private val watch: WatchService,
) : AutoCloseable {
    /** 当前目录里的 jar 名（排序）。 */
    fun jars(): List<String> =
        Files.list(path).use { s ->
            s
                .filter { it.name.endsWith(".jar") }
                .map { it.name }
                .sorted()
                .toList()
        }

    /** 放入（或覆盖）一组 jar，返回目标路径。 */
    fun put(vararg sources: Path): List<Path> =
        sources.map { src ->
            Files.createDirectories(path)
            val dst = path.resolve(src.fileName.toString())
            Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING)
            dst
        }

    /**
     * 放入一个 jar，但用【自定义文件名】。
     *
     * ⚠️ 用途：模拟"同名 jar 的内容被换掉"。若只按原名覆盖，
     *    某些文件系统上 WatchService 可能只报一次 MODIFY，
     *    而"删旧 + 放新"是运维升级插件更常见的动作。
     *    两种都要能测，故提供本方法。
     */
    fun putAs(
        fileName: String,
        source: Path,
    ): Path {
        Files.createDirectories(path)
        val dst = path.resolve(fileName)
        Files.copy(source, dst, StandardCopyOption.REPLACE_EXISTING)
        return dst
    }

    /** 原子替换（先写临时名再改名）：模拟"内容换了但文件名不变"的升级。 */
    fun replace(
        fileName: String,
        source: Path,
    ): Path {
        val dst = path.resolve(fileName)
        val tmp = path.resolve("$fileName.tmp")
        Files.copy(source, tmp, StandardCopyOption.REPLACE_EXISTING)
        Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return dst
    }

    /** 删除某个 jar。返回是否真的删掉了（不存在时 false）。 */
    fun remove(fileName: String): Boolean = Files.deleteIfExists(path.resolve(fileName))

    /** 删除全部 jar（清空目录，保留目录本身）。 */
    fun clear() {
        jars().forEach { Files.deleteIfExists(path.resolve(it)) }
    }

    /**
     * 等待目录出现【至少一次】变更事件，带超时。
     *
     * @param timeout 超时上限。超时不是"忽略"，而是抛 AssertionError——
     *                被测实现漏通知时，测试必须【失败】而不是挂死。
     */
    fun awaitChange(timeout: Duration = DEFAULT_TIMEOUT): WatchKey {
        val key =
            watch.poll(timeout.toMillis(), TimeUnit.MILLISECONDS)
                ?: throw AssertionError(
                    buildString {
                        append("等待 plugins 目录变更事件超时（${timeout.toMillis()}ms）。\n")
                        append("目录：$path\n")
                        append("当前内容：${jars().joinToString().ifEmpty { "(空)" }}\n")
                        append("这是【失败】而不是跳过：若无事件可等，说明被测实现没有把变更通知出来，")
                        append("或测试自己漏掉了对同一 WatchService 的注册。\n")
                        append("⚠️ 注意 WatchService 的语义：它只保证「变更后至少一次通知」，")
                        append("不保证每次操作一个事件。等待【数量】应当用轮询目录内容（awaitJars），")
                        append("等待【事件】才用本方法。")
                    },
                )
        return key
    }

    /**
     * 轮询等待"目录里的 jar 集合"达到期望状态，带超时。
     *
     * ⚠️⚠️ 这是本类最重要的一个方法，理由必须说清：
     *
     *     WatchService 只承诺"变更后至少一次通知"，【不承诺事件与操作一一对应】。
     *     把 3 个 jar 一次性拷进目录，可能只收到 1 个事件；
     *     OVERFLOW 事件更会直接丢掉中间过程。
     *     故"等到目录里有 3 个 jar"这件事【不能】靠数事件达成——
     *     那正是"测试偶发失败"的经典来源：开发机上文件少、反应快，一次一个事件；
     *     CI 上负载高，三次合并成一个，断言就红了。
     *
     *     正确做法是：以【目录内容】为最终事实，事件只用来唤醒检查。
     *     本方法即为此而生，且失败消息带上了实际的 jar 列表。
     */
    fun awaitJars(
        expected: Collection<String>,
        timeout: Duration = DEFAULT_TIMEOUT,
        what: String = "目录内容",
    ): List<String> {
        val want = expected.sorted()
        val deadline = System.nanoTime() + timeout.toNanos()
        var last = jars()
        while (System.nanoTime() < deadline) {
            if (last == want) return last
            Thread.sleep(POLL_INTERVAL_MS)
            last = jars()
        }
        throw AssertionError(
            buildString {
                append("等待 $what 超时（${timeout.toMillis()}ms）。\n")
                append("目录：$path\n")
                append("期望 jar：$want\n")
                append("实际 jar：$last\n")
                if (want.size != last.size) {
                    append("差集：缺失=${want - last.toSet()}，多余=${last - want.toSet()}\n")
                }
            },
        )
    }

    /** 等待目录里的 jar 数量达到 n。 */
    fun awaitJarCount(
        n: Int,
        timeout: Duration = DEFAULT_TIMEOUT,
    ) {
        val deadline = System.nanoTime() + timeout.toNanos()
        var last = jars()
        while (System.nanoTime() < deadline) {
            if (last.size == n) return
            Thread.sleep(POLL_INTERVAL_MS)
            last = jars()
        }
        throw AssertionError("等待 jar 数量达到 $n 超时（${timeout.toMillis()}ms）：实际 $last（目录 $path）")
    }

    /**
     * 重复调用某个探测函数直到它返回 true，或超时。
     *
     * @param what 失败消息里描述"在等什么"。必填——否则失败消息会退化成
     *             "条件未满足"，而这条信息对排查毫无帮助。
     */
    fun awaitCondition(
        timeout: Duration = DEFAULT_TIMEOUT,
        what: String,
        probe: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (System.nanoTime() < deadline) {
            if (probe()) return
            Thread.sleep(POLL_INTERVAL_MS)
        }
        throw AssertionError("等待「$what」超时（${timeout.toMillis()}ms）。目录：$path")
    }

    override fun close() {
        runCatching { watch.close() }
        // 逆序删除整个临时目录。失败不抛：临时目录清理失败不应让测试变红，
        // 但它会被记进 stderr，便于发现"有测试没管好自己的目录"。
        runCatching {
            Files.walk(path).use { s -> s.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        }.onFailure { System.err.println("[PluginsDir] 清理失败 $path：$it") }
    }

    companion object {
        /** 默认超时。取值理由见 [DEFAULT_TIMEOUT] 的文档。 */
        val DEFAULT_TIMEOUT: Duration = Duration.ofSeconds(10)

        /** 轮询间隔。够短以免拖慢测试，够长以免空转烧 CPU。 */
        private const val POLL_INTERVAL_MS = 20L

        /**
         * 建一个空的临时 plugins 目录。
         *
         * ⚠️ 目录前缀刻意带测试无关的稳定名字（`oecm-plugins-`）：
         *    出问题时能在 /tmp 里一眼认出是谁留下的。
         */
        fun create(): PluginsDir {
            val dir = Files.createTempDirectory("oecm-plugins-")
            val watch = FileSystems.getDefault().newWatchService()
            // ⚠️ 三个事件都注册。只注册 ENTRY_CREATE 是常见写法，但会漏掉
            //    "删除旧 jar + 建立新 jar"中的删除侧，以及"内容原位替换"——
            //    而后者正是 reload 的常见形态（运维覆盖同名文件）。
            dir.register(
                watch,
                StandardWatchEventKinds.ENTRY_CREATE,
                StandardWatchEventKinds.ENTRY_DELETE,
                StandardWatchEventKinds.ENTRY_MODIFY,
            )
            return PluginsDir(dir, watch)
        }
    }
}

/**
 * 一个"已经看到过的事件"的记录器，供测试断言事件流。
 *
 * ⚠️ 与本文件顶部说明呼应：本类的用途是【诊断】，不是断言"事件恰好 N 个"。
 *    断言事件数量是测试不稳定性的常见来源，断言"最终目录内容"才稳定。
 */
class WatchEventLog(
    private val watch: WatchService,
) : AutoCloseable {
    private val counts = LinkedHashMap<String, AtomicInteger>()

    /** 排空当前已到达的事件（非阻塞）。 */
    fun drain(): List<String> {
        val seen = mutableListOf<String>()
        while (true) {
            val key: WatchKey = watch.poll() ?: break
            for (e in key.pollEvents()) {
                val kind = e.kind().name()
                val ctx = e.context()?.toString() ?: "?"
                counts.computeIfAbsent("$kind:$ctx") { AtomicInteger() }.incrementAndGet()
                seen += "$kind:$ctx"
            }
            key.reset()
        }
        return seen
    }

    /** 已知的事件计数快照，用于失败消息。 */
    fun summary(): String =
        if (counts.isEmpty()) {
            "(未观察到任何事件)"
        } else {
            counts.entries.joinToString("; ") { "${it.key} x${it.value.get()}" }
        }

    override fun close() {
        runCatching { watch.close() }
    }
}

/**
 * 杂项断言助手。
 *
 * 存在的理由：这些检查在热插拔测试里出现频率高，且失败消息的写法很容易写错——
 * 只写 `assertThat(x).isNotNull()` 在失败时只说"期望非 null"，不说"为什么该有值"。
 * 统一在这里，让失败消息带上被检查对象的上下文。
 */
object FakeAssertions {
    /**
     * 断言一个不可达分支真的执行了。
     *
     * ⚠️ 用途：测试"卸载必须返回 BLOCKED，不提供 force 绕过路径"这类否定式要求时，
     *    最容易写成"我没找到 force 方法"——那是检查了不存在的东西，
     *    任何拼写错误都会让它恒真。更好的写法是：断言某个正面的行为确实发生，
     *    用它来反证绕过后门没有被走到。
     */
    fun fail(reason: String): Nothing = throw AssertionError(reason)

    /** 把"期望 vs 实际"渲染成多行消息，便于加注释解释为什么期望如此。 */
    fun describe(
        expected: Any?,
        actual: Any?,
        why: String,
    ): String =
        buildString {
            append("期望：$expected\n")
            append("实际：$actual\n")
            append("理由：$why")
        }

    /**
     * 检查一个文件确实是 jar（magic number + 至少一个条目）。
     *
     * 用于"打包器真的产出了 jar"这条自检——只断言文件存在是不够的：
     * 一个 0 字节文件同样"存在"，而它会让所有下游测试以奇怪的方式失败。
     */
    fun assertIsJar(p: Path) {
        if (!Files.isRegularFile(p)) fail("不是普通文件：$p")
        val size = Files.size(p)
        if (size < 22) fail("文件太小（$size 字节），不可能是 jar：$p")
        val magic = Files.newInputStream(p).use { it.readNBytes(2) }
        if (magic.size < 2 || magic[0] != 'P'.code.toByte() || magic[1] != 'K'.code.toByte()) {
            fail("文件头不是 PK，不是 zip/jar：$p（header=${magic.joinToString(" ") { "%02x".format(it) }}）")
        }
        val entries =
            java.util.jar
                .JarFile(p.toFile())
                .use { it.size() }
        if (entries == 0) fail("jar 里没有任何条目：$p")
    }

    /**
     * 结构性检查：一个类的【全部静态/实例字段类型】里不出现能强引用 ClassLoader 的类型。
     *
     * ⚠️ 存在的理由：FakeRecorder 有全局静态状态，而"卸载后插件类可回收"这条测试
     *    依赖它不持有插件侧的引用。若有，那条测试会【永远失败】，
     *    而失败原因指向被测的加载器（错误的方向），排查成本极高。
     *
     * ⚠️ 为什么用"字段类型"而不是"运行时弱引用 + GC"：
     *    GC 时机不确定，断言"一定被回收"会偶发失败；断言"一定没被回收"更糟——
     *    它可能因为测试机器恰好没触发 GC 而通过，也可能因为别处的引用而失败。
     *    字段类型是【结构性事实】，可稳定判定，且不依赖运行时巧合。
     */
    fun assertNoClassLoaderHoldingFields(cls: Class<*>) {
        val forbidden =
            listOf(
                ClassLoader::class.java,
                Class::class.java,
                com.oecm.plugin.Plugin::class.java,
                java.lang.reflect.Method::class.java,
                java.lang.reflect.Field::class.java,
            )
        val offenders = mutableListOf<String>()
        for (f in cls.declaredFields) {
            if (java.lang.reflect.Modifier
                    .isStatic(f.modifiers) &&
                f.name.startsWith("\$")
            ) {
                continue
            }
            val t = f.type
            // 容器类型下探一层泛型：Map<String, Plugin> 同样是违规的。
            val generic = f.genericType.toString()
            val hit =
                forbidden.any { ft ->
                    t == ft || t.isAssignableFrom(ft) || ft.isAssignableFrom(t)
                }
            if (hit || forbidden.any { generic.contains(it.simpleName) }) {
                offenders += "${f.name}: ${f.type.name} (generic=$generic)"
            }
        }
        if (offenders.isNotEmpty()) {
            fail(
                buildString {
                    append("${cls.name} 的字段里出现了能强引用 ClassLoader / 插件对象的类型：\n")
                    offenders.forEach { append("  - $it\n") }
                    append("这会让插件卸载后其 URLClassLoader 永远不可回收，\n")
                    append("进而使「卸载后类可回收」的测试永远失败——且失败原因指向被测代码。\n")
                    append("观测通道只能存不可变数据（String / long）。")
                },
            )
        }
    }

    /**
     * 断言某个 jar 的 META-INF/services 声明【确实能被 ServiceLoader 读到】。
     *
     * ⚠️ 这是本载体最重要的一条自检：假插件"发现不了"会让 loader 的全部测试
     *    结论不可信（它会以"插件没被装载"的形式失败，看起来像加载器的 bug）。
     */
    fun serviceClassesIn(
        jar: Path,
        interfaceClass: Class<*>,
    ): List<String> =
        java.util.jar.JarFile(jar.toFile()).use { jf ->
            val entry =
                jf.getEntry("META-INF/services/${interfaceClass.name}")
                    ?: return@use emptyList()
            jf.getInputStream(entry).use { s ->
                s
                    .readBytes()
                    .toString(Charsets.UTF_8)
                    .lines()
                    .map { it.substringBefore('#').trim() }
                    .filter { it.isNotEmpty() }
            }
        }
}

/** 便利：把 duration 渲染成人类可读，用于失败消息。 */
internal fun Duration.human(): String = if (toMillis() < 1000) "${toMillis()}ms" else "${toSeconds()}s"

/** 便利：带上下文的 IOException 包装（避免调用方只看到 "Files.copy" 而不知来源）。 */
internal fun ioWrap(
    what: String,
    block: () -> Unit,
) {
    try {
        block()
    } catch (e: IOException) {
        throw IOException("$what 失败：${e.message}", e)
    }
}
