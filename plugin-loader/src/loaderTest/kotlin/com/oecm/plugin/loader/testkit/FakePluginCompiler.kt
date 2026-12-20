/*
 * OECM — plugin-loader
 * 加载器自检测试载体：假插件源码 + 运行期编译打包
 *
 * ⚠️⚠️ 【为什么在 src/loaderTest 而不是 src/test】
 *
 *  shared task-4（本人）的写范围是 `plugin-loader/src/main/` 下的源码，
 *  而 task-7（成员 fakeplugins）的写范围是 `plugin-loader/src/test/` 下的测试。
 *  两方**不得越界**，这是 Lead 明确划定并提醒过两次的边界。
 *
 *  但 task-4 的验收要求里有一条硬性的："断言要变异验证——改坏实现，确认对应断言
 *  真的会红"。而"改坏实现看断言是否红"必须由**能跑通加载器的测试**支撑，
 *  不能等 task-7 完成后再回头补——那时实现已冻结，"红不红"的证据链就断了。
 *
 *  故本测试树放在独立 source set `plugin-loader/src/loaderTest/` 下的测试树（见 build.gradle.kts）：
 *    - 与 fakeplugins 的 src/test 完全不相交，不违反写范围；
 *    - 在 task-7 落地后仍有价值：task-7 给的是"预置 jar 形态"的通用夹具，
 *      本目录给的是"就地编译、专测加载器不变量"的夹具，两者互补。
 *
 * ⚠️ 【为什么用 Java 写假插件，而不是 Kotlin】
 *    Kotlin 编译要拉起 kotlinc（in-process 编译一个文件通常数百毫秒起），
 *    而每个用例要造好几个 jar，累计代价会让测试慢到没人愿意跑。
 *    javac（JDK 自带）编译几十行是 100ms 量级。
 *    假插件只需**实现 plugin-api 的接口**，与用什么语言写无关——
 *    Kotlin 的 interface 在 JVM 上就是 Java interface。
 *    故取舍是：**用 Java 换测试速度**，语义覆盖不受影响。
 *    ⚠️ 代价要说清：Kotlin 的 `suspend` 函数在字节码里多一个 Continuation 参数，
 *       从 Java 实现会很难看。故假插件**不实现** DeviceDriver / CheckItem
 *       （它们的核心方法是 suspend），只实现 Plugin 的四个普通回调。
 *       那类夹具由 task-7 用 Kotlin 提供，分工互补。
 *
 * ⚠️⚠️ 【Java 模板为什么用字符串列表而不是 Kotlin 模板字符串】
 *    Java 源码里必然出现文档注释（斜杠加双星号）与大量花括号，而 Kotlin 的模板字符串（三引号）
 *    会按 Kotlin 的规则重新解析它们：本次实测把模板里的 Java 文档注释开头
 *    当成了 Kotlin 注释的开头，于是整个文件从那里被"注释掉"，
 *    报错却是文件末尾的 "Unclosed comment"——错误位置与真实原因完全无关。
 *    故模板由**字符串列表**拼成：每行是独立字面量，不参与注释与插值解析，
 *    替换一律用显式的 @@TOKEN@@ 占位符。
 */
package com.oecm.plugin.loader.testkit

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import javax.tools.ToolProvider

/**
 * 一个假插件的**源码描述**。
 *
 * ⚠️ 用一组显式布尔开关表达"故意写错"，而不是让用例拼 Java 源码字符串。
 *    拼字符串的夹具很容易写出**语法没错但语义没生效**的注入
 *    （如把语句插到了永远不会执行的分支里），于是测试恒绿而无人发现。
 *    显式开关生成的代码来自固定模板，出错面小得多。
 *
 * @param id 插件 id。
 * @param spiVersion 清单里声明的 SPI 版本；null = **不写清单**（走实例化回落路径）。
 * @param provides 声明提供的能力，`name@major.minor.patch` 形式。
 * @param requires 声明依赖的能力，`name@major.x` 形式。
 * @param failOnStart onStart 抛异常（验证"半启动后仍能完整回收"）。
 * @param failOnStop onStop 抛异常（验证"onStop 抛异常不得阻断核心回收"）。
 * @param brokenClass 故意引用不存在的类（制造**真实的** NoClassDefFoundError）。
 * @param silentNoService 故意不写 META-INF/services（制造"发现不到实现"的 jar）。
 * @param manifestIdOverride 清单里写另一个 id（制造"清单与实现不一致"）。
 * @param leakResources 是否在 onStart 申请受管资源（executor + 周期任务）。
 *        ⚠️ 默认 true，且**故意不自己关**——它扮演的正是 §6.3 要防的那种
 *        "不自觉的插件作者"。回收必须由核心强制完成，否则本测试树就测不到
 *        那条防线（测试自己关掉了资源，等于把被测行为抹掉了）。
 * @param auditJobId 插件在 onStart 的审计事件里**声明的作业名**（detail 的 `jobId` 键）。
 *        null = 不声明（生命周期事件的正常形态，§9.1 的 who 里就是"没有作业"）。
 *        ⚠️ 用 `String?` 而不是"布尔 + 固定值"：非法形态（含 `#`、超长、带空白）
 *        也要能造出来，否则加载器的作业名校验就没有证据。
 */
data class FakePluginSpec(
    val id: String,
    val spiVersion: String? = "1.0.0",
    val provides: List<String> = emptyList(),
    val requires: List<String> = emptyList(),
    val failOnStart: Boolean = false,
    val failOnStop: Boolean = false,
    val brokenClass: Boolean = false,
    val silentNoService: Boolean = false,
    val manifestIdOverride: String? = null,
    val leakResources: Boolean = true,
    val auditJobId: String? = null,
)

/** 编译失败时抛出，**带 javac 的原始诊断**（夹具问题的唯一线索，不能吞）。 */
class FakePluginCompilationFailed(
    diagnostics: String,
) : Exception(diagnostics)

/**
 * 假插件编译器。
 *
 * 无状态：每次 [build] 都从零编译到独立目录，故用例之间不会互相污染
 * （共享 classes 目录会让"上一个用例的类"混进下一个用例的 ClassLoader，
 * 而那会让"插件是否被独立加载"这类断言失去意义）。
 */
object FakePluginCompiler {
    /**
     * 编译并打包。
     *
     * @param workDir 本用例的临时根目录（用例结束即丢弃）。
     * @return 生成的 jar 路径。
     */
    fun build(
        workDir: Path,
        spec: FakePluginSpec,
    ): Path {
        val fqcn = fqcnOf(spec.id)
        val srcDir = workDir.resolve("src-${spec.id}")
        val classesDir = workDir.resolve("classes-${spec.id}")
        Files.createDirectories(srcDir)
        Files.createDirectories(classesDir)

        val sourceFile = srcDir.resolve(fqcn.substringAfterLast('.') + ".java")
        Files.write(sourceFile, renderSource(spec, fqcn).toByteArray(StandardCharsets.UTF_8))

        compile(sourceFile, classesDir)

        if (spec.brokenClass) dropMissingNestedClass(classesDir, fqcn)

        val jarPath = workDir.resolve(spec.id + ".jar")
        pack(classesDir, jarPath, spec, fqcn)
        return jarPath
    }

    /**
     * 剔除嵌套类 `Missing_<CLS>` 的 class 文件 —— 制造一个**真实的**坏 jar。
     *
     * ⚠️⚠️ 【为什么"引用一个不存在的类"不能靠 `NoSuchClass_@@CLS@@()` 实现】
     *   那样 javac 会在编译期报 `cannot find symbol`，夹具当场炸——
     *   **根本到不了运行期**，而本用例要验的恰恰是"运行期类加载失败 → DISABLED，
     *   不拖垮核心"这条路。编译期失败会让这条契约永远没有证据。
     *
     *   正确做法（也是真实坏 jar 的形态，如打包时漏了一个内部类）：
     *   模板里**声明**一个嵌套类并引用它，于是 javac 编得过；
     *   打包前把这个嵌套类的 .class 从产物里删掉，jar 里就缺少了自己引用的类。
     *   症状与"插件针对旧 SPI 编译、引用了已删除的类型"完全一致：
     *   类能加载、能实例化，执行到那一行才抛 `NoClassDefFoundError`。
     */
    private fun dropMissingNestedClass(
        classesDir: Path,
        fqcn: String,
    ) {
        val pkgDir = classesDir.resolve(fqcn.substringBeforeLast('.').replace('.', '/'))
        val file = pkgDir.resolve(nestedMissingClassName(fqcn) + ".class")
        check(Files.deleteIfExists(file)) {
            "夹具缺陷：坏 jar 用例要求剔除 $file，但编译产物里没有它——" +
                "模板里的嵌套类名与 nestedMissingClassName() 的推导必须一致。"
        }
    }

    /** 坏 jar 模板里那个嵌套类的名字（不含外层类前缀）。 */
    private fun nestedMissingClassName(fqcn: String): String =
        fqcn.substringAfterLast('.') + "$" + "Missing_" + fqcn.substringAfterLast('.')

    /** 插件类的全限定名。 */
    fun fqcnOf(id: String): String = "fakeplugin." + id.replace('-', '_').replace('.', '_')

    private fun compile(
        sourceFile: Path,
        classesDir: Path,
    ) {
        val compiler =
            ToolProvider.getSystemJavaCompiler()
                ?: error(
                    "没有可用的系统 Java 编译器（ToolProvider.getSystemJavaCompiler() 为 null）：" +
                        "本测试树需要 JDK 而非 JRE。",
                )
        val diagnostics = ByteArrayOutputStream()
        // ⚠️ JavaCompiler.getTask 的第二个参数是 Writer（诊断输出目标），不是 PrintStream。
        val err = PrintStream(diagnostics, true, "UTF-8")
        compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8).use { fm ->
            val ok =
                compiler
                    .getTask(
                        java.io.PrintWriter(err, true),
                        fm,
                        null,
                        // ⚠️ -proc:none：显式关掉注解处理。否则 javac 可能在类路径上发现
                        //    处理器并尝试运行，既慢又引入无关失败源。
                        listOf("-d", classesDir.toString(), "-encoding", "UTF-8", "-nowarn", "-proc:none"),
                        null,
                        fm.getJavaFileObjects(sourceFile),
                    ).call()
            if (!ok) {
                throw FakePluginCompilationFailed(
                    "假插件源码编译失败（" + sourceFile.fileName + "）：\n" + diagnostics,
                )
            }
        }
    }

    private fun pack(
        classesDir: Path,
        jarPath: Path,
        spec: FakePluginSpec,
        fqcn: String,
    ) {
        val manifest = Manifest().apply { mainAttributes.putValue("Manifest-Version", "1.0") }
        JarOutputStream(Files.newOutputStream(jarPath), manifest).use { out ->
            Files.walk(classesDir).use { stream ->
                stream.filter { Files.isRegularFile(it) }.forEach { file ->
                    val rel = classesDir.relativize(file).toString().replace('\\', '/')
                    out.putNextEntry(JarEntry(rel))
                    out.write(Files.readAllBytes(file))
                    out.closeEntry()
                }
            }
            // META-INF/services —— 热插拔发现的唯一依据（§6.3）
            if (!spec.silentNoService) {
                out.putNextEntry(JarEntry("META-INF/services/com.oecm.plugin.Plugin"))
                out.write((fqcn + "\n").toByteArray(StandardCharsets.UTF_8))
                out.closeEntry()
            }
            // 清单文件 —— 两段式探查的输入
            if (spec.spiVersion != null) {
                val props =
                    buildString {
                        append("id=").append(spec.manifestIdOverride ?: spec.id).append('\n')
                        append("spiVersion=").append(spec.spiVersion).append('\n')
                        if (spec.provides.isNotEmpty()) {
                            append("provides=").append(spec.provides.joinToString(", ")).append('\n')
                        }
                        if (spec.requires.isNotEmpty()) {
                            append("requires=").append(spec.requires.joinToString(", ")).append('\n')
                        }
                    }
                out.putNextEntry(JarEntry("META-INF/oecm-plugin.properties"))
                out.write(props.toByteArray(StandardCharsets.UTF_8))
                out.closeEntry()
            }
        }
    }

    private fun renderSource(
        spec: FakePluginSpec,
        fqcn: String,
    ): String {
        val pkg = fqcn.substringBeforeLast('.')
        val cls = fqcn.substringAfterLast('.')

        val providesLiteral = spec.provides.joinToString(", ") { "\"" + it + "\"" }
        val requiresLiteral = spec.requires.joinToString(", ") { "\"" + it + "\"" }
        val declaredSpi = spec.spiVersion ?: "1.0.0"

        val descriptorCode =
            renderTemplate(
                DESCRIPTOR_TEMPLATE,
                mapOf(
                    "@@PROVIDES@@" to providesLiteral,
                    "@@REQUIRES@@" to requiresLiteral,
                    "@@ID@@" to spec.id,
                    "@@DECLARED_SPI@@" to declaredSpi,
                ),
            )

        val brokenMember = if (spec.brokenClass) BROKEN_MEMBER_TEMPLATE else ""

        // ⚠️⚠️ 【顺序有意义，别把 throw 提到前面】
        //    failOnStart 的 throw 必须**最后**发。先前它被排在最前，于是
        //    "申请受管资源"那一块成了 `if (true) throw ...;` 之后的**死代码**——
        //    而 javac 21 **不报**这个 unreachable（实测：`if (true) throw X; int y=1;`
        //    能编过），所以夹具静默地什么都没申请。
        //    症状极隐蔽：`onStart 抛异常 → DISABLED，且已申请的资源被完整回收`
        //    用例断言 `totalManagedResources() == 0`——一个**从未申请过资源**的
        //    插件当然为 0，于是用例恒绿、却证明不了任何回收行为。
        //    变异验证（把 ManagedResourceTable.releaseAll 改成只摘表不回收）
        //    正是靠"这条用例没红"把它揪出来的。
        val startLines = ArrayList<String>()
        if (spec.leakResources) {
            startLines.add("if (ctx != null) {")
            startLines.add("    executor = ctx.newExecutor(\"worker\");")
            startLines.add("    periodic = executor.scheduleAtFixedRate(Duration.ZERO, Duration.ofMillis(30),")
            startLines.add("        new Runnable() { public void run() { ticks++; } });")
            // ⚠️ 审计的 detail 由夹具决定：声明了作业就带 `jobId`，没声明就是空 detail。
            //    这两种形态分别对应 §9.1 的"插件作业事件"与"插件生命周期事件"。
            val claim = spec.auditJobId
            if (claim == null) {
                startLines.add("    ctx.getAudit().append(new AuditEvent(\"fake.start\", \"ok\",")
                startLines.add("        java.util.Collections.<String, String>emptyMap()));")
            } else {
                startLines.add(
                    "    java.util.Map<String, String> auditDetail = new java.util.LinkedHashMap<String, String>();",
                )
                startLines.add("    auditDetail.put(\"jobId\", \"" + javaStringEscape(claim) + "\");")
                startLines.add("    ctx.getAudit().append(new AuditEvent(\"fake.start\", \"ok\", auditDetail));")
            }
            startLines.add("}")
        }
        if (spec.brokenClass) {
            startLines.add("broken();")
        }
        if (spec.failOnStart) {
            startLines.add("if (true) throw new IllegalStateException(\"夹具：onStart 故意失败（资源已申请）\");")
        }
        val startBody = startLines.joinToString("\n") { if (it.isEmpty()) it else "        " + it }

        val stopBody =
            if (spec.failOnStop) {
                "        if (true) throw new IllegalStateException(\"夹具：onStop 故意失败\");"
            } else {
                ""
            }

        return renderTemplate(
            JAVA_TEMPLATE,
            mapOf(
                "@@PKG@@" to pkg,
                "@@CLS@@" to cls,
                "@@BROKEN_MEMBER@@" to brokenMember,
                "@@START_BODY@@" to startBody,
                "@@STOP_BODY@@" to stopBody,
                "@@DESCRIPTOR_CODE@@" to descriptorCode,
            ),
        )
    }

    /**
     * 渲染模板：**反复**应用替换，直到不再有占位符，并在末尾断言这一点。
     *
     * ⚠️⚠️ 【为什么不能单趟替换：占位符会嵌套】
     *   `@@BROKEN_MEMBER@@` 的值里含 `@@CLS@@`（见 BROKEN_MEMBER_TEMPLATE）。
     *   单趟替换（先把 @@CLS@@ 换成类名、再插入含 @@CLS@@ 的片段）会漏掉嵌入的那个，
     *   于是生成 `new NoSuchClass_@@CLS@@()`——而症状是 javac 报「需要<标识符>」，
     *   与真正的原因（夹具没做替换）毫无关系。本用例就曾这样红过，且排查耗时。
     *
     *   反复替换 + 末尾断言把这类缺陷变成**夹具层的显式失败**：
     *   模板里新增一个占位符而忘了登记替换表时，报错直接指向"模板与替换表不同步"，
     *   而不是让错误在下游以别的形态出现。
     */
    private fun renderTemplate(
        template: String,
        values: Map<String, String>,
    ): String {
        var current = template
        var rounds = 0
        while (current.contains("@@") && rounds++ < MAX_RENDER_ROUNDS) {
            val next = values.entries.fold(current) { acc, (token, value) -> acc.replace(token, value) }
            if (next == current) break // 再跑也不会变（模板里有个未登记占位符）
            current = next
        }
        check(!current.contains("@@")) {
            "假插件模板渲染后仍残留占位符（夹具缺陷：模板与替换表不同步）：" +
                current.substringAfter("@@").take(40)
        }
        return current
    }

    /** 替换轮数上限（防"值里含占位符"造成的死循环；模板嵌套不会超过两层）。 */
    private val MAX_RENDER_ROUNDS = 8

    /**
     * 把任意字符串安全地嵌进 Java 字符串字面量。
     *
     * ⚠️ 必要性：本夹具要能造出**非法**的作业名（含 `#`、含空白、超长），
     *    这些值直接用双引号包起来会生成语法错误的 Java（夹具炸 → 报错指向
     *    "夹具源码编译失败"，与真正被测的东西无关）。转义后夹具永远编得过，
     *    非法值才会走到被测的校验逻辑里。
     */
    private fun javaStringEscape(s: String): String =
        buildString {
            for (c in s) {
                when {
                    c == '\\' -> append("\\\\")
                    c == '"' -> append("\\\"")
                    c == '\n' -> append("\\n")
                    c == '\r' -> append("\\r")
                    c == '\t' -> append("\\t")
                    c.code < 0x20 -> append(String.format("\\u%04x", c.code))
                    else -> append(c)
                }
            }
        }

    /**
     * 描述符构造代码模板。
     *
     * ⚠️ 能力用 `Capability.parseOrNull` / `CapabilityRequirement.parseOrNull` 构造，
     *    与生产路径读取配置的方式一致；解析失败直接**抛异常**（而不是当作空能力）。
     *    理由：夹具自己写错能力串就会立刻暴露，而不是变成"插件没有任何能力"
     *    的静默失败——后者会让"依赖拓扑"的测试在假前提上恒绿。
     */
    private val DESCRIPTOR_TEMPLATE: String =
        listOf(
            "List<Capability> p = new ArrayList<Capability>();",
            "            for (String s : new String[]{@@PROVIDES@@}) {",
            "                Capability c = Capability.Companion.parseOrNull(s);",
            "                if (c == null) throw new IllegalStateException(\"夹具错误：provides 无法解析 \" + s);",
            "                p.add(c);",
            "            }",
            "            List<CapabilityRequirement> r = new ArrayList<CapabilityRequirement>();",
            "            for (String s : new String[]{@@REQUIRES@@}) {",
            "                CapabilityRequirement q = CapabilityRequirement.Companion.parseOrNull(s);",
            "                if (q == null) throw new IllegalStateException(\"夹具错误：requires 无法解析 \" + s);",
            "                r.add(q);",
            "            }",
            "            descriptor = new PluginDescriptor(\"@@ID@@\", \"@@DECLARED_SPI@@\", p, r);",
        ).joinToString("\n")

    /**
     * 坏类成员模板。
     *
     * ⚠️ 它必须出现在**方法体**里：若写成字段类型，类校验阶段就会失败，
     *    连实例化都过不去，测的就不是"运行期类加载失败"这条路径了。
     *
     * ⚠️⚠️ 【这里的类必须**编译期存在、打包时被剔除**，不能写成"引用一个不存在的类"】
     *   写 `new NoSuchClass_X()` 会让 javac 报 `cannot find symbol`，
     *    夹具在编译期就失败——那条契约（§6.3 坏 jar 不拖垮核心）因此**永远没有证据**。
     *    故这里声明一个嵌套类并引用它，由 [dropMissingNestedClass] 在打包前剔除它的
     *    class 文件：jar 缺少自己引用的类，运行到该行才抛 NoClassDefFoundError。
     */
    private val BROKEN_MEMBER_TEMPLATE: String =
        listOf(
            "",
            "    /** 夹具：下面这个嵌套类的 class 会被从 jar 里剔除（见 FakePluginCompiler）。 */",
            "    private static final class Missing_@@CLS@@ { }",
            "    private static Object broken() {",
            "        return new Missing_@@CLS@@();",
            "    }",
        ).joinToString("\n")

    /**
     * 假插件的 Java 源码模板。
     *
     * 见文件头的说明：用字符串列表而不是 Kotlin 模板字符串，
     * 避免 Java 的花括号与文档注释被 Kotlin 的解析规则吃掉。
     */
    private val JAVA_TEMPLATE: String =
        listOf(
            "package @@PKG@@;",
            "",
            "import com.oecm.plugin.AuditEvent;",
            "import com.oecm.plugin.Capability;",
            "import com.oecm.plugin.CapabilityRequirement;",
            "import com.oecm.plugin.CoreContext;",
            "import com.oecm.plugin.ManagedExecutor;",
            "import com.oecm.plugin.ManagedTask;",
            "import com.oecm.plugin.Plugin;",
            "import com.oecm.plugin.PluginDescriptor;",
            "import java.time.Duration;",
            "import java.util.ArrayList;",
            "import java.util.Collections;",
            "import java.util.List;",
            "",
            "public class @@CLS@@ implements Plugin {",
            "",
            "    public static final List<String> CALLS =",
            "        Collections.synchronizedList(new ArrayList<String>());",
            "    public static volatile int ON_STOP_COUNT = 0;",
            "    public static volatile int ON_UNLOAD_COUNT = 0;",
            "    public static volatile int TICKS = 0;",
            "",
            "    private PluginDescriptor descriptor;",
            "    private CoreContext ctx;",
            "    private ManagedExecutor executor;",
            "    private ManagedTask periodic;",
            "    private int ticks = 0;",
            "@@BROKEN_MEMBER@@",
            "    @Override",
            "    public PluginDescriptor getDescriptor() {",
            "        if (descriptor == null) {",
            "@@DESCRIPTOR_CODE@@",
            "        }",
            "        return descriptor;",
            "    }",
            "",
            "    @Override",
            "    public void onLoad(CoreContext c) {",
            "        this.ctx = c;",
            "        CALLS.add(\"onLoad\");",
            "    }",
            "",
            "    @Override",
            "    public void onStart() {",
            "        CALLS.add(\"onStart\");",
            "@@START_BODY@@",
            "    }",
            "",
            "    @Override",
            "    public void onStop() {",
            "        CALLS.add(\"onStop\");",
            "        ON_STOP_COUNT++;",
            "@@STOP_BODY@@",
            "    }",
            "",
            "    @Override",
            "    public void onUnload() {",
            "        CALLS.add(\"onUnload\");",
            "        ON_UNLOAD_COUNT++;",
            "    }",
            "",
            "    public CoreContext context() { return ctx; }",
            "",
            "    /**",
            "     * 夹具：把核心给的受管执行器交出来。",
            "     *",
            "     * ⚠️ 存在的理由：插件被卸载/核心 shutdown 后，它的 ClassLoader 已关，",
            "     *    测试**不能再调本类自己的方法**（会去加载新的匿名内部类 → NoClassDefFoundError）。",
            "     *    但受管执行器的实现类在核心侧（plugin-api 接口 + plugin-loader 实现），",
            "     *    测试拿到这个句柄后可以直接对它断言\"提交被拒绝\"——那是核心强制回收的直接证据。",
            "     */",
            "    public ManagedExecutor executor() { return executor; }",
            "",
            "    public boolean submissionRejected() {",
            "        ManagedExecutor e = executor;",
            "        if (e == null) return true;",
            "        try {",
            "            e.submit(new Runnable() { public void run() { } });",
            "            return false;",
            "        } catch (RuntimeException ex) {",
            "            return true;",
            "        }",
            "    }",
            "",
            "    public static List<String> calls() {",
            "        return new ArrayList<String>(CALLS);",
            "    }",
            "}",
        ).joinToString("\n")
}
