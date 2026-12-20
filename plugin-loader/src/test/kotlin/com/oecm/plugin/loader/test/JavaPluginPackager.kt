/*
 * OECM — 假插件打包器（plugin-loader 测试载体）
 *
 * 把 `src/test/resources/fake-plugins/<name>/` 下的 Java 源码编译并打成 jar，
 * 供成员 loader 的热插拔测试使用。
 *
 * ────────────────────────────────────────────────────────────────────────────
 * 为什么要有这个类，而不是让测试各自javac
 * ────────────────────────────────────────────────────────────────────────────
 * §6.3 的核心机制是 `URLClassLoader` + `ServiceLoader` + `META-INF/services`。
 * 把它 mock 掉就等于没测——真正会出问题的地方（类加载、服务发现、
 * ClassLoader 关闭后类能否回收）恰好全在被 mock 掉的部分。
 * 所以测试必须拿到【真的 jar】，而"真 jar 从哪来"这件事本身需要一个
 * 可复用、可自检的载体。这个类就是它。
 *
 * ────────────────────────────────────────────────────────────────────────────
 * 为什么用 JDK 自带的 JavaCompiler，而不是 Gradle 多工程 / kotlinc
 * ────────────────────────────────────────────────────────────────────────────
 * 1. **零新增依赖、零联网**：javax.tools 是 JDK 自带的，不需要动
 *    build.gradle.kts（该文件与成员 loader 的写范围相邻，能不动就不动）。
 * 2. **"编译失败"是正常返回值，不是构建错误**：坏插件（fake-broken-class）
 *    要求 javac 失败，而这恰恰是我们要断言的事实。在 Gradle 里表达
 *    "这个子工程必须编译失败"要绕一大圈（期望失败的构建不是正常输出）。
 * 3. **假插件用 Java 写是刻意的**：它们只需实现 plugin-api 的接口，
 *    那些接口的 JVM 签名对 Java 完全可见（已用 javap 逐个核对）。
 *    Kotlin 编译前端较重、测试期启动慢，且很可能引入新依赖，收益为零。
 *
 * ⚠️ 本类的输出是【幂等且可复现】的：固定时间戳、固定顺序，
 *    同一输入产出逐字节相同的 jar。否则基于内容哈希的断言会随机失败。
 */
package com.oecm.plugin.loader.test

import com.oecm.plugin.Plugin
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import javax.tools.Diagnostic
import javax.tools.DiagnosticCollector
import javax.tools.JavaFileObject
import javax.tools.ToolProvider

/**
 * 一个假插件的【预期坏法】。
 *
 * ⚠️ 把这个信息显式建模，而不是让每个测试写 `if (name == "fake-broken-class")`：
 *    散落的字符串判断会让"新增一个坏插件"变成在多处补 if，
 *    而漏掉一处不会报错——只会让那个插件被当好插件去加载，随后测试以
 *    "期望 DISABLED 实得 STARTED"失败，排查方向指向加载器（错误的方向）。
 */
enum class BrokenKind(
    /** 失败发生在加载器的哪个阶段——决定加载器该在哪一层加 try。 */
    val failureStage: FailureStage,
    /** 失败是否为 Error 家族（决定 `catch (Exception)` 会不会漏掉它）。 */
    val isErrorFamily: Boolean,
) {
    /**
     * 类完好、描述符非法。实例化【成功】，读描述符时抛 IllegalArgumentException。
     * 加载器此时已经知道 jar 的存在，但还不知道插件 id。
     */
    DESCRIPTOR(FailureStage.DESCRIPTOR_READ, false),

    /**
     * 引用的类完全不存在 → 编译失败 → jar 里没有实现类。
     * ServiceLoader 迭代时抛 ServiceConfigurationError（包装 ClassNotFoundException）。
     */
    CLASS(FailureStage.SERVICE_LOAD, true),

    /**
     * 编译期有桩、运行期无桩 → 实例化时 NoClassDefFoundError。
     * 加载器此时【连 jar 名都还没和插件对上】，是最难的容错场景。
     */
    LINKAGE(FailureStage.INSTANTIATE, true),

    /** 静态初始化器抛异常 → ExceptionInInitializerError。类能加载，只是初始化失败。 */
    STATIC_INIT(FailureStage.INSTANTIATE, true),
}

/** 失败阶段。加载器的容错必须覆盖全部四层，只覆盖一层会漏掉其余。 */
enum class FailureStage {
    /** ServiceLoader 迭代 `META-INF/services` 时。 */
    SERVICE_LOAD,

    /** 实例化实现类时。 */
    INSTANTIATE,

    /** 读取描述符时。 */
    DESCRIPTOR_READ,
}

/** 一个已打包的假插件。 */
data class BuiltPlugin(
    /** 插件目录名，如 `fake-provider`。 */
    val name: String,
    /** 产出的 jar。 */
    val jar: Path,
    /**
     * 刻意的坏法；好插件为 null。
     *
     * ⚠️ 语义是"我们【刻意】让它坏"，不是"打包失败了"。
     *    坏插件同样必须产出【结构合法的 jar】——加载器遇到的应当是
     *    "一个坏 jar"，而不是"一个缺失的文件"。这两者对加载器的要求完全不同。
     */
    val brokenKind: BrokenKind?,
    /** 实现类全名；由源码文本推导（不依赖编译成功）。 */
    val implClass: String,
    /** jar 内 META-INF/services 声明的实现类全名。 */
    val serviceClasses: List<String>,
    /** 本 jar 的构建标记（`@FAKE_BUILD_TAG@` 的替换值）。 */
    val buildTag: String,
    /** javac 的诊断文本。好插件为空；fake-broken-class 必有内容（那是"坏是真的"的证据）。 */
    val diagnostics: List<String>,
) {
    val isBroken: Boolean get() = brokenKind != null

    /** 本 jar 是否含实现类的字节码。 */
    val hasImplClass: Boolean get() = jarContainsClass(implClass)

    /** jar 内某类的入口路径。 */
    fun classEntryOf(className: String): String = className.replace('.', '/') + ".class"

    private fun jarContainsClass(className: String): Boolean =
        JarFile(jar.toFile()).use { it.getEntry(classEntryOf(className)) != null }

    override fun toString(): String {
        val suffix = brokenKind?.let { " [broken:${it.name.lowercase()}@${it.failureStage}]" } ?: ""
        return "$name$suffix -> $jar"
    }
}

/**
 * 打包结果的快照。
 *
 * 打包【每个测试类一次】而不是每个用例一次：javac 有可观的启动开销，
 * 十几个插件 × 每个用例一次会明显拖慢测试。jar 内容不可变，全程复用是安全的。
 */
class FakePluginCatalog internal constructor(
    /** 假插件源码根目录。 */
    val sourceRoot: Path,
    private val built: Map<String, BuiltPlugin>,
) {
    val names: List<String> get() = built.keys.sorted()

    val all: List<BuiltPlugin> get() = names.map { built.getValue(it) }

    /** 好插件（不含刻意坏的）。 */
    val healthy: List<BuiltPlugin> get() = all.filter { !it.isBroken }

    /** 刻意坏的插件。 */
    val broken: List<BuiltPlugin> get() = all.filter { it.isBroken }

    operator fun get(name: String): BuiltPlugin = built[name] ?: error("未知的假插件：$name。已知：${names.joinToString()}")

    /** 全部 jar 的路径，可直接铺进一个 plugins 目录。 */
    fun allJarPaths(): List<Path> = all.map { it.jar }

    /** 把若干插件铺进一个目录（不启动任何监听）。 */
    fun copyTo(
        target: Path,
        names: List<String> = this.names,
    ): List<Path> =
        names.map { n ->
            val src = this[n].jar
            val dst = target.resolve(src.fileName.toString())
            Files.createDirectories(target)
            Files.copy(src, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            dst
        }

    fun describe(): String = all.joinToString("\n") { "  $it" }
}

object JavaPluginPackager {
    /** javac 目标版本。不依赖任何 JDK 21 专有语法，便于将来换 JDK。 */
    private const val JAVA_RELEASE = "17"

    /** 默认构建标记。 */
    const val DEFAULT_BUILD_TAG = "v1"

    /** 构建标记占位符（与 FakePluginBase.java 里的常量一致）。 */
    private const val BUILD_TAG_MARKER = "@FAKE_BUILD_TAG@"

    private const val SERVICE_PATH = "META-INF/services/com.oecm.plugin.Plugin"

    private const val BASE_CLASS_REL =
        "com/oecm/plugin/fake/FakePluginBase.java"

    /**
     * 一次性打包全部假插件。
     *
     * @param buildTag 写进 `@FAKE_BUILD_TAG@` 的值；reload 场景用它区分新旧 jar。
     */
    fun buildAll(
        buildTag: String = DEFAULT_BUILD_TAG,
        outDir: Path = outputDir(),
    ): FakePluginCatalog {
        val base = locateSourceRoot()
        val out = outDir
        Files.createDirectories(out)

        // ⚠️ 桩类先编译，且【只】作用于编译期——它的 .class 绝不进任何 jar。
        //    这正是 fake-broken-linkage 能"编译成功、运行失败"的全部机制。
        val stubClasses = compileStubs(base, out)

        val names =
            Files.list(base).use { s ->
                s
                    .filter { Files.isDirectory(it) }
                    .map { it.fileName.toString() }
                    .filter { !it.startsWith("_") }
                    .sorted()
                    .toList()
            }
        require(names.isNotEmpty()) { "没有找到任何假插件目录：$base" }

        val built = LinkedHashMap<String, BuiltPlugin>()
        for (n in names) built[n] = buildOne(base, out, n, buildTag, stubClasses)
        return FakePluginCatalog(base, built)
    }

    /**
     * 产出某个好插件的【另一个版本】的 jar（reload 测试用）。
     *
     * ⚠️ 必须让构建标记不同，只改文件名是不够的：
     *    reload 测试要区分"加载了新 jar"与"旧 jar 被重新实例化了一遍"，
     *    而后者在观测上与前者【完全一样】——除非代码内容本身可辨识。
     *    构建标记让内容可辨识，于是"reload 后 buildTag 变了"成为可断言的事实。
     */
    fun variantOf(
        name: String,
        buildTag: String,
        outDir: Path = outputDir(),
    ): Path {
        val base = locateSourceRoot()
        val out = outDir
        val stubClasses = compileStubs(base, out)
        // ⚠️⚠️ 变体必须写到【自己的】工作目录，绝不能复用 out/<name>/。
        //    这里曾出过 bug（HANDOFF 4.1 根因 B）：variantOf 与 buildAll 抢同一个
        //    out/<name>/<name>.jar，于是 variantOf 把 catalog 里那个 jar 【原地覆盖】，
        //    两个 buildTag 读出来是同一个值——reload 断言区分不了新旧版本，
        //    失败信息还表现成"v2 vs v2"这种自相矛盾的形态。
        //    目录里带上 buildTag 才能做到"同一个插件的多个版本共存"，
        //    这也是变体可以反复产出的前提（buildOne 会先删空工作目录）。
        val p = buildOne(base, out, name, buildTag, stubClasses, variantWorkDir(buildTag, name))
        require(!p.isBroken) { "$name 是刻意坏的插件，不能作为 reload 的素材" }
        return p.jar
    }

    /**
     * 刻意造一个【把 services 指向不存在类】的 jar。
     *
     * ⚠️ 用途是自检里的【负向对照】：如果断言链路本身坏了
     *    （例如"坏 jar 装载失败"这条断言其实恒真），拿一个【好】jar 去跑
     *    也会"失败"，从而暴露断言无效。没有负向对照，
     *    "坏插件确实坏了"这句话就无从验证——只能说"它失败了"，
     *    而无法区分"因为它坏"与"因为断言写错了"。
     */
    fun misDeclaredVariant(
        name: String,
        outDir: Path = outputDir(),
    ): Path {
        // ⚠️ 这里曾经调用 `buildAll()` —— 本意只是"拿一个本来好的 jar 改坏声明"，
        //    代价却是**把全部假插件的固定路径产物原地重写一遍**。
        //    在 Windows 上那是致命的：先前用例用 URLClassLoader 打开过那些 jar
        //    （见 loadFromJar 的注释：它刻意不关 CL），打开着的文件不可删/不可覆盖，
        //    于是 writeJar 里的 deleteIfExists 直接被 OS 拒绝。
        //    现在只**按需构建这一个**插件，且写到调用方给的目录（测试传临时目录）。
        val base = locateSourceRoot()
        val stubClasses = compileStubs(base, outDir)
        val good = buildOne(base, outDir, name, DEFAULT_BUILD_TAG, stubClasses)
        require(!good.isBroken) { "$name 本身就是坏插件" }
        val out = outDir.resolve("_variants")
        Files.createDirectories(out)
        val target = out.resolve("$name-misdeclared.jar")
        val entries = readJar(good.jar)
        entries[SERVICE_PATH] = "com.oecm.plugin.fake.DoesNotExistPlugin\n".toByteArray()
        writeJar(target, entries)
        return target
    }

    /** 从目录名推断坏法。集中一处，避免字符串判断散落各处。 */
    fun brokenKindOf(name: String): BrokenKind? =
        when (name) {
            "fake-broken-descriptor" -> BrokenKind.DESCRIPTOR
            "fake-broken-class" -> BrokenKind.CLASS
            "fake-broken-linkage" -> BrokenKind.LINKAGE
            "fake-broken-init" -> BrokenKind.STATIC_INIT
            else -> null
        }

    // ── 内部 ─────────────────────────────────────────────────────────────────

    /**
     * 变体的工作目录（相对 [outputDir]）。
     *
     * 形如 `_variants/<sanitized-buildTag>/<name>`，于是：
     *   - 与 `buildAll` 的 `out/<name>/` 彻底分开，不会互相覆盖；
     *   - 同一插件的不同 buildTag 各自独立，可同时存在（reload 要同时拿到新旧两个 jar）；
     *   - buildTag 可能由调用方任意给（含路径分隔符等），故先转义成安全字符，
     *     避免一个手滑的 tag 把产物写到 `out/` 之外。
     */
    private fun variantWorkDir(
        buildTag: String,
        name: String,
    ): String {
        val safeTag = buildTag.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return "_variants/$safeTag/$name"
    }

    /**
     * @param outSubdir 产物工作目录（相对 `out`）。默认 `name`（即 `out/<name>/`）；
     *   `variantOf` 会传入 `_variants/...`，避免与 catalog 抢同一个路径。
     */
    private fun buildOne(
        base: Path,
        out: Path,
        name: String,
        buildTag: String,
        stubClasses: Path,
        outSubdir: String = name,
    ): BuiltPlugin {
        val srcDir = base.resolve(name)
        val kind = brokenKindOf(name)
        val work = out.resolve(outSubdir)
        work.toFile().deleteRecursively()
        val classesDir = work.resolve("classes")
        Files.createDirectories(classesDir)

        val pluginSources =
            Files.walk(srcDir).use { s ->
                s.filter { it.toString().endsWith(".java") }.sorted().toList()
            }
        require(pluginSources.isNotEmpty()) { "$name 目录下没有 .java 源文件：$srcDir" }

        val baseClassSource = base.resolve("_shared/java/$BASE_CLASS_REL")
        require(Files.isRegularFile(baseClassSource)) { "缺少共享基类：$baseClassSource" }

        // 实现类名从源码文本推导——【不依赖编译成功】。
        // 坏插件的 jar 里没有字节码，但仍必须声明它，否则加载器遇到的就不是
        // "一个坏 jar"而是"一个空 jar"，容错路径完全测不到。
        val primarySource = Files.readString(pluginSources.first())
        val implClass = classNameOf(primarySource, "$name/${srcDir.relativize(pluginSources.first())}")

        // 基类一起编译进 jar：FakePluginBase 刻意不走父加载器（见其类注释）。
        val basePatched = work.resolve("_base/FakePluginBase.java")
        Files.createDirectories(basePatched.parent)
        Files.writeString(basePatched, patchBuildTag(Files.readString(baseClassSource), buildTag))

        // ⚠️⚠️ 基类【必须单独编译】。理由是一条实测出来的 javac 行为：
        //    只要编译单元里有任何一个错误，javac【不写任何 .class 文件】——
        //    连那些本身没错的编译单元也不写。
        //    于是若把基类与 fake-broken-class 的实现类放在同一次编译里，
        //    基类的字节码也不会产出，jar 里就只剩一份 services 声明，
        //    加载器遇到的会是"一个完全没有类的 jar"而不是"一个有坏类的 jar"——
        //    那是两种不同的失败形态，测不到我们要测的那个。
        val baseClassesDir = work.resolve("_base-classes")
        Files.createDirectories(baseClassesDir)
        val (baseOk, baseDiag) = compile(listOf(basePatched), baseClassesDir, stubClasses)
        check(baseOk) {
            "共享基类 FakePluginBase.java 编译失败（它应当总是能编译）：\n" +
                baseDiag.joinToString("\n")
        }
        val baseClassBytes =
            Files.readAllBytes(
                baseClassesDir.resolve("com/oecm/plugin/fake/FakePluginBase.class"),
            )

        val sourcesToCompile = listOf(basePatched) + pluginSources
        val diagnostics = mutableListOf<String>()
        val compiled: Boolean

        if (kind == BrokenKind.CLASS) {
            // ⚠️ 刻意的失败：源码引用的类不存在，javac 必然报错。
            //    我们仍然要【断言编译确实失败】——那是"坏是真的"这条结论的证据链。
            //    若哪天有人"顺手修好"了它，这里会以明确的信息报出来，
            //    而不是让加载器那边的容错测试变成空转（测一个其实不坏的插件）。
            val (ok, diag) = compile(sourcesToCompile, classesDir, stubClasses)
            compiled = ok
            diagnostics += diag
            check(!compiled) {
                buildString {
                    append("⚠️ fake-broken-class 居然编译成功了。\n")
                    append("它引用的 com.oecm.plugin.fake.absent.NowhereToBeFound 本不该存在——")
                    append("若它被补上了，这个假插件就不再是坏插件，\n")
                    append("加载器的「坏 jar 不拖垮核心」测试会变成空转（测一个其实不坏的插件）。\n")
                    append("javac 诊断：\n")
                    append(diag.joinToString("\n").ifEmpty { "  (无诊断？javac 未按预期报错)" })
                }
            }
        } else {
            val (ok, diag) = compile(sourcesToCompile, classesDir, stubClasses)
            compiled = ok
            diagnostics += diag
            check(compiled) {
                "假插件 $name 编译失败（它不是刻意坏的插件）。javac 诊断：\n" +
                    diag.joinToString("\n")
            }
        }

        // ⚠️ 条目顺序不是无关紧要的：JAR 规范要求 MANIFEST.MF 是【第一个】条目，
        //    否则 JarFile.getManifest() 返回 null。这里先放清单，
        //    再放 services 声明，最后才放类文件。
        val entries = LinkedHashMap<String, ByteArray>()
        entries["META-INF/MANIFEST.MF"] =
            buildString {
                append("Manifest-Version: 1.0\n")
                append("Implementation-Title: $name\n")
                append("Implementation-Version: $buildTag\n")
                append("\n")
            }.toByteArray()

        if (compiled) {
            // 全部编译产物进 jar（含 FakePluginBase）。
            // ⚠️⚠️ 【必须 sorted()：这是"打包可复现"这条性质的前提，不是风格问题】
            //    `Files.walk` 的顺序是**文件系统给的**，不保证稳定——同一个 classesDir
            //    在一次运行里可能是 A→B，换个目录（或换个文件系统/平台）就可能是 B→A。
            //    条目写进 LinkedHashMap ⇒ 条目顺序 = jar 字节。于是"同一输入产出相同 jar"
            //    在**换目录之后**就不成立了：本仓实测过这个失效——
            //    两次打包分别是 `FakePluginBase.class` 在前与在后，总大小相同、字节不同。
            //    为什么这件事要紧：内容哈希被用来判断"插件 jar 是否变了"（加载副本、
            //    reload 判定），字节随目录漂移会让这些判断在别的机器上得出不同结论。
            //    ⚠️ 它此前之所以一直绿，是因为两次打包都写进**同一个目录**，
            //       枚举顺序恰好一致——断言其实只覆盖了"同目录两次"。
            Files.walk(classesDir).use { s ->
                s.filter { Files.isRegularFile(it) }.sorted().forEach { f ->
                    entries[classesDir.relativize(f).toString().replace(File.separatorChar, '/')] =
                        Files.readAllBytes(f)
                }
            }
        } else {
            // 编译失败：只放【单独编译好的】基类，不放实现类。
            // 这是对真实事故形态的模拟——jar 里【有可用的基类、有 services 声明】，
            // 但被声明的那个实现类不存在，于是 ServiceLoader 迭代时抛
            // ServiceConfigurationError，而加载器必须在那一层兜住它。
            // 用的是 baseClassesDir 里的字节码而不是 classesDir 里的：
            // 后者在这次失败的编译中根本没产出。
            entries["com/oecm/plugin/fake/FakePluginBase.class"] = baseClassBytes
        }

        // ⚠️ services 声明：好插件与坏插件【都照常声明】。
        //    坏插件缺的从来不是声明，而是可用的实现类——这正是要测的形态。
        entries[SERVICE_PATH] = (implClass + "\n").toByteArray()

        val jar = work.resolve("$name.jar")
        writeJar(jar, entries)

        return BuiltPlugin(
            name = name,
            jar = jar,
            brokenKind = kind,
            implClass = implClass,
            serviceClasses = listOf(implClass),
            buildTag = buildTag,
            diagnostics = diagnostics,
        )
    }

    /** 从源码文本提取 package + public class 拼成全限定名。 */
    private fun classNameOf(
        text: String,
        hint: String,
    ): String {
        val pkg =
            Regex("""(?m)^\s*package\s+([\w.]+)\s*;""").find(text)?.groupValues?.get(1)
                ?: error("$hint 里找不到 package 声明")
        val cls =
            Regex("""(?m)^public\s+(?:final\s+)?class\s+(\w+)""")
                .find(text)
                ?.groupValues
                ?.get(1)
                ?: error("$hint 里找不到 public class 声明")
        return "$pkg.$cls"
    }

    private fun patchBuildTag(
        text: String,
        tag: String,
    ): String {
        require(text.contains(BUILD_TAG_MARKER)) {
            "FakePluginBase.java 里找不到构建标记 $BUILD_TAG_MARKER"
        }
        // 只替换【字面量里】的那一处出现，避免动到注释中的说明文字。
        return text.replace("\"$BUILD_TAG_MARKER\"", "\"$tag\"")
    }

    /** 编译桩类：只用于编译期，其 .class 不进任何 jar。 */
    private fun compileStubs(
        base: Path,
        out: Path,
    ): Path {
        val stubSrcRoot = base.resolve("_shared/java-stub")
        val stubOut = out.resolve("_stubs")
        if (!Files.isDirectory(stubSrcRoot)) return stubOut
        Files.createDirectories(stubOut)
        val stubs =
            Files.walk(stubSrcRoot).use { s ->
                s.filter { it.toString().endsWith(".java") }.sorted().toList()
            }
        if (stubs.isNotEmpty()) {
            val (ok, diag) = compile(stubs, stubOut, null)
            check(ok) { "编译期桩编译失败：\n${diag.joinToString("\n")}" }
        }
        return stubOut
    }

    /**
     * 调用 JDK 自带的 javac。返回 (是否成功, 诊断文本)。
     *
     * ⚠️ 只有诊断里的 `error` 才算失败。这一条被实测验证过：
     *    传入一个"引用了不存在符号"的源文件时，javac 的 `call()` 返回值
     *    在某些情形下仍然是 true（诊断里才是真相），
     *    故判据以【诊断里的 error 条数】为准，不以返回值为准。
     */
    private fun compile(
        sources: List<Path>,
        classesDir: Path,
        stubClasses: Path?,
    ): Pair<Boolean, List<String>> {
        val compiler =
            ToolProvider.getSystemJavaCompiler()
                ?: error(
                    "拿不到 javax.tools.JavaCompiler——测试跑在 JRE 上而不是 JDK 上。" +
                        "本载体依赖 JDK 自带的编译器：见 gradle.properties 的 org.gradle.java.home。",
                )
        val diagnostics = DiagnosticCollector<JavaFileObject>()
        compiler.getStandardFileManager(diagnostics, null, Charsets.UTF_8).use { fm ->
            val units = fm.getJavaFileObjectsFromPaths(sources)
            val options =
                mutableListOf(
                    "-d",
                    classesDir.toString(),
                    "--release",
                    JAVA_RELEASE,
                    "-encoding",
                    "UTF-8",
                    // ⚠️ -proc:none：禁止注解处理器。
                    //    本机缓存里可能已有某些处理器，javac 会自动发现并执行它们，
                    //    让"编译一个假插件"带上不确定的副作用（甚至尝试联网）。
                    //    坏插件的"编译必然失败"结论也会因此变得不可靠。
                    "-proc:none",
                    "-nowarn",
                    "-classpath",
                    compileClasspath(stubClasses).joinToString(File.pathSeparator),
                )
            compiler.getTask(null, fm, diagnostics, options, null, units).call()
            val errors = diagnostics.diagnostics.filter { it.kind == Diagnostic.Kind.ERROR }
            return errors.isEmpty() to
                diagnostics.diagnostics.map { d ->
                    val kind =
                        when (d.kind) {
                            Diagnostic.Kind.ERROR -> "error"
                            Diagnostic.Kind.WARNING, Diagnostic.Kind.MANDATORY_WARNING -> "warning"
                            else -> d.kind.name.lowercase()
                        }
                    "$kind: ${d.getMessage(null)}"
                }
        }
    }

    /**
     * 编译假插件所需的 classpath。
     *
     * ⚠️ 为什么不直接读 `System.getProperty("java.class.path")`：
     *    Gradle 的 test worker 可能用 manifest-only jar 传 classpath
     *    （此时该属性只列出几个 jar，编译必然找不到 plugin-api），
     *    也可能用普通 URLClassLoader。前者会让本载体在 CI 上莫名失败。
     *    故以【运行时实际加载到这些类的那些位置】为准——它们必然是准确的。
     */
    private fun compileClasspath(stubClasses: Path?): List<String> {
        val entries = LinkedHashSet<String>()

        fun add(cls: Class<*>) {
            runCatching {
                val p =
                    cls.protectionDomain
                        ?.codeSource
                        ?.location
                        ?.let { Paths.get(it.toURI()) }
                        ?: return
                if (Files.exists(p)) entries += p.toString()
            }
        }

        // 契约根：拿到 Plugin 的位置，整个 plugin-api（同一输出目录/jar）就都有了。
        add(Plugin::class.java)
        add(com.oecm.plugin.PluginDescriptor::class.java)
        add(com.oecm.plugin.ManagedExecutor::class.java)
        add(com.oecm.plugin.AuditSink::class.java)
        // southbound-model：plugin-api 的签名里出现 DeviceRef / CrossLink，
        // javac 必须能解析它们，否则连"编译一个最小插件"都会失败。
        add(com.oecm.southbound.model.DeviceRef::class.java)
        add(com.oecm.southbound.model.CrossLink::class.java)
        // Kotlin 运行时：Kotlin 编出的接口字节码引用了 kotlin.jvm.internal.Intrinsics 等。
        add(Unit::class.java)
        // 观测通道（假插件要调它）。
        add(FakeRecorder::class.java)

        if (stubClasses != null && Files.isDirectory(stubClasses)) entries += stubClasses.toString()

        System
            .getProperty("java.class.path")
            ?.split(File.pathSeparator)
            ?.filter { it.isNotBlank() && Files.exists(Paths.get(it)) }
            ?.forEach { entries += it }

        (Thread.currentThread().contextClassLoader as? java.net.URLClassLoader)?.urLs?.forEach { u ->
            runCatching {
                if (u.protocol == "file") entries += Paths.get(u.toURI()).toString()
            }
        }

        check(entries.isNotEmpty()) { "编译假插件用的 classpath 为空" }
        return entries.toList()
    }

    private fun readJar(jar: Path): LinkedHashMap<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        JarFile(jar.toFile()).use { jf ->
            val it = jf.entries()
            while (it.hasMoreElements()) {
                val e = it.nextElement()
                if (e.isDirectory) continue
                out[e.name] = jf.getInputStream(e).use { s -> s.readBytes() }
            }
        }
        return out
    }

    private fun writeJar(
        target: Path,
        entries: Map<String, ByteArray>,
    ) {
        Files.createDirectories(target.parent)
        Files.deleteIfExists(target)
        JarOutputStream(Files.newOutputStream(target)).use { jos ->
            for ((name, bytes) in entries) {
                val e = JarEntry(name)
                // 时间戳固定为 0：让同一输入产出逐字节相同的 jar。
                // 否则每次跑出来的 jar 内容都不同，任何基于内容哈希的断言都会随机失败。
                e.time = 0L
                jos.putNextEntry(e)
                jos.write(bytes)
                jos.closeEntry()
            }
        }
    }

    /**
     * 定位假插件源码根目录。
     *
     * ⚠️ 以【测试类路径上的资源】为准，不做"向上找目录"。
     *    向上找会撞到仓库之外的同名目录，从而静默编译了错误的对象
     *    （这条教训来自 P1 的 ConfigComplianceTest，见 DOC-EXCHANGE R6 二）。
     */
    fun locateSourceRoot(): Path {
        val res =
            JavaPluginPackager::class.java.getResource("/fake-plugins")
                ?: error(
                    "测试类路径上找不到 /fake-plugins 资源。" +
                        "检查 plugin-loader/build.gradle.kts 是否把 src/test/fake-plugins " +
                        "并入了 test resources。",
                )
        check(res.protocol == "file") {
            "假插件源码必须来自文件系统（当前协议 ${res.protocol}）：" +
                "打包器要读 .java 源文本并交给 javac，打包进 jar 的资源做不到这一点。"
        }
        return Paths.get(res.toURI())
    }

    /**
     * 造一个"可写可删"的独立产物目录（系统临时目录下，**本进程不负责删除**）。
     *
     * ⚠️⚠️ 【为什么需要它，以及为什么[不能]用 JUnit 的 @TempDir】
     *    [loadFromJar] **刻意不关闭 URLClassLoader**（调用方还要读描述符、调方法，
     *    设计意图写在它的注释里）。在 Windows 上，只要 CL 还开着某个 jar，
     *    删除或覆盖那个 jar 就会被 OS 拒绝（`JarFile` 不带 `FILE_SHARE_DELETE`）。
     *    Linux 的 unlink 对已打开文件是允许的，所以这个约束在 Linux 上完全隐形。
     *
     *    于是"会被重写/删除的产物"必须与"已经被装载过的产物"分开：
     *      · 不能放回共享的 [outputDir]（`build/fake-plugins`）——那里既有**只读**的
     *        全类共用的 catalog jar，也有会被反复重建的变体；混在一起就是本 bug 的成因；
     *      · 也**不能**放 JUnit 的 @TempDir —— 那个扩展会在用例结束后递归删除，
     *        被打开的 jar 删不掉 ⇒ 失败发生在清理阶段（报错指向 @TempDir，不是被测代码），
     *        本仓在 Windows 上就是这么栽的 4 个用例。
     *    故这里的目录**只创建、不删除**：交给 OS 的临时目录回收机制。
     *    代价是临时目录里会留几个小 jar，换来的是"与文件句柄的释放时机彻底解耦"。
     */
    fun tempOutputDir(): Path = Files.createTempDirectory("oecm-fake-plugins-").also { Files.createDirectories(it) }

    /**
     * 产物目录：`plugin-loader/build/fake-plugins/`。
     *
     * 推导方式：源码根 = `<模块>/build/resources/test/fake-plugins`，
     * 上溯【三级】才是模块的 build 目录（fake-plugins → test → resources → build）。
     *
     * ⚠️ 上溯级数写错会得到一个"看起来能用"的错误目录（例如 `build/resources/fake-plugins`），
     *    然后在写第一个产物时才炸，报 NoSuchFileException——排查方向会指向 javac。
     *    故这里显式断言推导结果确实落在名为 build 的目录下。
     *
     * ⚠️ 产物刻意放在 build 下、【不】放回 resources：放回去会被 Gradle 的 resource
     *    处理当成输入，下一次跑测试时把上一次的 jar 也扫进源目录。
     */
    fun outputDir(): Path {
        val root = locateSourceRoot()
        // root = <module>/build/resources/test/fake-plugins
        val buildDir =
            root.parent?.parent?.parent
                ?: error("无法从源码根上溯到 build 目录：$root")
        check(buildDir.fileName?.toString() == "build") {
            "从源码根 $root 上溯得到的目录不是 build 而是 $buildDir。" +
                "这说明假插件资源的布局变了（例如被放进了自定义 resources.srcDir），" +
                "请同步修改本方法的级数。"
        }
        return buildDir.resolve("fake-plugins")
    }
}
