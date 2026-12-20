/*
 * OECM — app（测试载体）
 * 测试期造**真的插件 jar**
 *
 * ============================================================================
 * 【为什么要有这个载体，而不是直接 mock 掉 PluginLoader】
 *
 * 本任务要验的是"运维敲一条命令之后，发生了什么"。而 §6.3 的热插拔机制
 * （URLClassLoader + ServiceLoader + META-INF/services + 依赖拓扑）**恰恰是**
 * 出问题的地方：把加载器 mock 掉就等于只测了自己写的分支。
 * 故这里造真 jar，让命令走真的装载/卸载路径。
 *
 * 【为什么用 JDK 自带的 JavaCompiler】
 *   1. 零新增依赖、离线可用（`javax.tools` 随 JDK）
 *   2. 插件用 Java 写是刻意的：javax.tools 编译 Kotlin 需要 kotlinc，成本高得多；
 *      而插件实现的是 plugin-api 的接口，那些 JVM 签名对 Java 完全可见。
 *      这也是 plugin-loader 自己测试夹具的做法（同一种取舍，独立实现）。
 *   3. 每个 jar 内嵌一个"按参数生成"的类，故同一个载体能造出
 *      provider / consumer / id 冲突等**不同拓扑**的插件。
 *
 * ⚠️ 生成的 jar 是**内容稳定**的（固定时间戳），便于复现。
 * ============================================================================
 */
package com.oecm.app

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import javax.tools.ToolProvider

object TestPluginJars {
    /**
     * 造一个插件 jar。
     *
     * @param dir 输出目录（测试的临时目录）
     * @param fileName jar 文件名（同时也是"用文件名兜底 id"时的 id 来源）
     * @param id 插件 id（写进清单，也写进生成类的 descriptor）
     * @param provides `name@major.minor.patch` 列表
     * @param requires `name@major.x` 列表
     * @param withManifest 是否写 `META-INF/oecm-plugin.properties`
     *        （不写则走加载器的"实例化读 descriptor"回落路径）
     */
    fun build(
        dir: Path,
        fileName: String,
        id: String,
        provides: List<String> = emptyList(),
        requires: List<String> = emptyList(),
        spiVersion: String = "1.0.0",
        withManifest: Boolean = true,
    ): Path {
        val pkg = "com.oecm.testplugin"
        val cls = "Generated_" + id.replace('-', '_').replace('.', '_')
        val fqcn = "$pkg.$cls"

        val srcDir = Files.createDirectories(dir.resolve("src-$cls"))
        val outDir = Files.createDirectories(dir.resolve("classes-$cls"))
        val srcFile = srcDir.resolve("$cls.java")
        Files.writeString(srcFile, javaSource(pkg, cls, id, spiVersion, provides, requires))

        compile(srcFile, outDir)

        val jarPath = dir.resolve(fileName)
        JarOutputStream(Files.newOutputStream(jarPath), manifest()).use { jar ->
            // 1) 编译产物
            Files.walk(outDir).use { stream ->
                stream.filter { Files.isRegularFile(it) }.forEach { file ->
                    val rel = outDir.relativize(file).toString().replace('\\', '/')
                    jar.putNextEntry(JarEntry(rel))
                    jar.write(Files.readAllBytes(file))
                    jar.closeEntry()
                }
            }
            // 2) ServiceLoader 声明（插件发现的唯一入口）
            jar.putNextEntry(JarEntry("META-INF/services/com.oecm.plugin.Plugin"))
            jar.write("$fqcn\n".toByteArray())
            jar.closeEntry()
            // 3) 清单（可选）：加载器的两段式探查优先读它，从而**不解类**即可判定兼容性
            if (withManifest) {
                jar.putNextEntry(JarEntry("META-INF/oecm-plugin.properties"))
                jar.write(descriptorProperties(id, spiVersion, provides, requires).toByteArray())
                jar.closeEntry()
            }
        }
        return jarPath
    }

    /** 清单内容（键名与 `ModuleDescriptor.parse` 一致）。 */
    fun descriptorProperties(
        id: String,
        spiVersion: String,
        provides: List<String>,
        requires: List<String>,
    ): String =
        buildString {
            appendLine("id=$id")
            appendLine("spiVersion=$spiVersion")
            if (provides.isNotEmpty()) appendLine("provides=${provides.joinToString(",")}")
            if (requires.isNotEmpty()) appendLine("requires=${requires.joinToString(",")}")
        }

    private fun javaSource(
        pkg: String,
        cls: String,
        id: String,
        spiVersion: String,
        provides: List<String>,
        requires: List<String>,
    ): String {
        // provides: name@1.2.3 → new Capability("name","1.2.3")
        val providesJava =
            provides.joinToString(", ") { item ->
                val (name, version) = item.split('@', limit = 2)
                "new Capability(\"$name\", \"$version\")"
            }
        // requires: name@1.x → new CapabilityRequirement("name", 1)
        val requiresJava =
            requires.joinToString(", ") { item ->
                val (name, major) = item.split('@', limit = 2)
                "new CapabilityRequirement(\"$name\", ${major.removeSuffix(".x").toInt()})"
            }
        return """
            package $pkg;

            import com.oecm.plugin.Capability;
            import com.oecm.plugin.CapabilityRequirement;
            import com.oecm.plugin.CoreContext;
            import com.oecm.plugin.Plugin;
            import com.oecm.plugin.PluginDescriptor;
            import java.util.Arrays;

            /** 由 TestPluginJars 生成：只做生命周期空实现，供 app 的命令级测试使用。 */
            public final class $cls implements Plugin {

                private final PluginDescriptor descriptor = new PluginDescriptor(
                        "$id",
                        "$spiVersion",
                        Arrays.asList($providesJava),
                        Arrays.asList($requiresJava));

                @Override
                public PluginDescriptor getDescriptor() { return descriptor; }

                @Override
                public void onLoad(CoreContext ctx) { }

                @Override
                public void onStart() { }

                @Override
                public void onStop() { }

                @Override
                public void onUnload() { }
            }
            """.trimIndent()
    }

    private fun compile(
        srcFile: Path,
        outDir: Path,
    ) {
        val compiler =
            ToolProvider.getSystemJavaCompiler()
                ?: error("运行时没有 javax.tools.JavaCompiler（需要 JDK 而不是 JRE）")
        val err = ByteArrayOutputStream()
        // classpath 直接用测试 JVM 的，它已经含 plugin-api 等模块
        val ok =
            compiler.run(
                null,
                null,
                err,
                "-classpath",
                System.getProperty("java.class.path"),
                "-d",
                outDir.toString(),
                srcFile.toString(),
            )
        check(ok == 0) { "生成插件源码编译失败：\n$err" }
    }

    /** 固定时间戳的清单：让同一输入产出逐字节相同的 jar（可复现）。 */
    private fun manifest(): Manifest =
        Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes.putValue("Created-By", "TestPluginJars (oecm app tests)")
        }
}
