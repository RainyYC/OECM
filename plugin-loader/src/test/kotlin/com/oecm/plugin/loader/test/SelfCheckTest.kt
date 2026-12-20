/*
 * OECM — 假插件自检（不依赖 loader 的实现）
 *
 * ────────────────────────────────────────────────────────────────────────────
 * 这个测试类存在的唯一目的
 * ────────────────────────────────────────────────────────────────────────────
 * 「假插件其实坏了 / 发现不了」会让 loader 的全部测试结论不可信。
 * 那种失效的样子是：加载器测试红，失败消息说「插件没被装载」，
 * 于是排查方向指向加载器——但真正的原因是载体本身没有产出可加载的 jar。
 *
 * 故本类【完全不碰 plugin-loader 的任何实现】，只用 JDK 自带的
 * URLClassLoader + ServiceLoader 直接验证载体。它在 loader 尚未落地时也必须通过，
 * 这样后续任何红都能明确归因：本类绿而 loader 红 → 问题在 loader；
 * 本类红 → 问题在载体，别去查 loader。
 *
 * ────────────────────────────────────────────────────────────────────────────
 * 方法：刻意写错以确认断言链路真的会红（P1 验证过的做法，见 DOC-EXCHANGE R5）
 * ────────────────────────────────────────────────────────────────────────────
 * 「断言通过」不等于「断言有效」——恒真的断言会给出虚假的绿。
 * 故本类末尾有一组【负向对照】：拿好插件改坏声明，期望它发现失败。
 * 若对照组也变绿（坏的东西也能通过），说明断言链路本身失效。
 * ────────────────────────────────────────────────────────────────────────────
 *
 * ⚠️ 本文件里的中文引号一律用「」，不用 ASCII 双引号：
 *    后者嵌在 Kotlin 字符串字面量里会直接结束字符串（编译期语法错误）。
 */
package com.oecm.plugin.loader.test

import com.oecm.plugin.AuditEvent
import com.oecm.plugin.AuditSink
import com.oecm.plugin.Capability
import com.oecm.plugin.CoreContext
import com.oecm.plugin.CrossService
import com.oecm.plugin.ManagedExecutor
import com.oecm.plugin.ManagedSession
import com.oecm.plugin.ManagedWatchService
import com.oecm.plugin.Plugin
import com.oecm.plugin.PluginConfig
import com.oecm.plugin.PluginDescriptor
import com.oecm.southbound.model.DeviceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.ServiceConfigurationError
import java.util.ServiceLoader
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

/**
 * 从某个 jar 里发现 Plugin 实现的结果。
 *
 * ⚠️ 刻意同时收集「成功发现的实例」与「抛出的错误」，而不是只收集其一：
 *    坏插件的坏有时表现为【迭代中抛出】，有时表现为【迭代正常但描述符不可读】。
 *    只收集一种，会让另一类失败以「列表是空的」这种无信息形式出现。
 */
private class LoadOutcome(
    val plugins: List<Plugin>,
    val errors: List<Throwable>,
) {
    fun describe(): String =
        buildString {
            append("实例 ").append(plugins.size).append(" 个")
            if (plugins.isNotEmpty()) {
                append("（")
                append(plugins.joinToString { runCatching { it.descriptor.id }.getOrElse { "<描述符不可读>" } })
                append("）")
            }
            if (errors.isNotEmpty()) {
                append("；错误 ").append(errors.size).append(" 个：")
                append(errors.joinToString { "${it.javaClass.simpleName}(${it.message?.take(160)})" })
            }
        }
}

/**
 * 用 JDK 原生的 URLClassLoader + ServiceLoader 加载一个 jar。
 *
 * ⚠️ 这是本类的核心工具，它【刻意与 plugin-loader 的实现无关】：
 *    它复刻的是 §6.3 描述的机制本身（parent-first 的 URLClassLoader +
 *    ServiceLoader 从 jar 内 META-INF/services 发现），
 *    于是「载体是否可用」与「加载器是否写对」成为两个可独立回答的问题。
 *
 * ⚠️ parent 默认取 Plugin 的类加载器，即测试类路径——这正是 parent-first 的形态。
 *    若这里传 null，plugin-api 就解析不到，全部插件会一次性失败，
 *    那样测的是「parent=null 会怎样」，与本类要验证的事情无关。
 */
private fun loadFromJar(jar: Path): LoadOutcome {
    val loader = URLClassLoader(arrayOf(jar.toUri().toURL()), Plugin::class.java.classLoader)
    val plugins = mutableListOf<Plugin>()
    val errors = mutableListOf<Throwable>()
    // ⚠️ ServiceLoader 的错误是在【迭代时】抛的（ServiceConfigurationError），
    //    不是在 load() 或 iterator() 时。故 hasNext()/next() 都得包起来，
    //    且一个元素抛错不能导致放弃其余元素——真实加载器也必须是这个行为。
    val it = ServiceLoader.load(Plugin::class.java, loader).iterator()
    while (true) {
        val hasNext =
            try {
                it.hasNext()
            } catch (t: Throwable) {
                errors += t
                break // hasNext 抛错后迭代器状态不可再用
            }
        if (!hasNext) break
        try {
            plugins += it.next()
        } catch (t: Throwable) {
            errors += t
        }
    }
    // loader 不在此关闭：调用方还要读描述符、调方法。测试进程退出时回收。
    return LoadOutcome(plugins, errors)
}

/**
 * 自检测试。
 *
 * ⚠️ 用 PER_CLASS + @BeforeAll（非 static）：既保证打包只做一次，
 *    也让打包失败的报错集中在类级别，而不是每个用例各报一次编译失败。
 *
 * ⚠️ 用 @Order + MethodOrderer：FakeRecorder 有全局静态状态，
 *    观测相关的用例必须串行且可预测（JUnit 默认顺序不保证）。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class SelfCheckTest {
    /** 打包一次，全类复用。jar 内容不可变，复用是安全的。 */
    private val catalog: FakePluginCatalog = JavaPluginPackager.buildAll(outDir = JavaPluginPackager.outputDir())

    /**
     * **会被重写/删除**的产物一律落在这里（系统临时目录，本进程不删）。
     *
     * ⚠️⚠️ 【为什么不能沿用固定路径 `build/fake-plugins`】
     *    [loadFromJar] 刻意**不关闭** URLClassLoader（设计意图见它的注释：调用方还要用
     *    插件实例，关了就取不到类了）。Windows 上 `JarFile` 不带 `FILE_SHARE_DELETE`，
     *    打开着的 jar **不可删、不可覆盖**：
     *      · `misDeclaredVariant` 曾调用 `buildAll()` ⇒ 把全部固定路径产物原地重写 → 被拒
     *      · `packagingIsReproducible` 再跑一次 `buildAll()` ⇒ 同上
     *      · 变体构建再跑一次 `compileStubs`/`buildOne` ⇒ 覆盖同名 jar → 同上
     *    于是 4 个用例在 Windows 上集体失败，而 Linux 上 unlink 对已打开文件是允许的，
     *    所以外网 CI 全绿——**这正是"Windows 特有失败"一直没被发现的原因**。
     *
     *    ⚠️ 也**不能**用 JUnit 的 `@TempDir`：它会在用例结束后递归删除，被打开的 jar
     *       删不掉 ⇒ 失败发生在**清理阶段**（报错指向 @TempDir 而不是被测代码，形态很不直观）。
     *
     *    故策略是：**被装载过的产物永不删除/覆盖**，可变产物另起目录，只创建不删除，
     *    交给 OS 回收。这样测试的通过与否**不再依赖文件句柄的释放时机**。
     */
    private val mutableOut: Path = JavaPluginPackager.tempOutputDir()

    /**
     * ★ 落点断言：**会被重写/删除**的产物不得落在共享的固定目录里。
     *
     * ⚠️⚠️ 【为什么断言"落点"而不是只断言"内容/存在"】
     *    本类在 Windows 上失败的根因是"打开着的 jar 不可删/不可覆盖"，
     *    而 Linux 的 unlink 对已打开文件是允许的 ⇒ **本机复现不了那个失败**：
     *    把可变产物写回共享目录，Linux 上照样全绿（变异验证确认过）。
     *    但"产物落在哪个目录"是**平台无关**的事实，可以断言 ——
     *    与 app 侧 properties 路径那个假绿是同一类修法：
     *    **断言半径要从"内容对不对"扩展到"落点对不对"**，否则换个平台就假绿。
     *
     *    共享目录里的东西是"只读、全类共用、在任何一个 loader 打开它之前就构建完毕"的；
     *    可变产物一旦混进去，就重新引入"测试之间共享固定路径产物"这个根因。
     */
    private fun assertNotInSharedDir(
        p: Path,
        what: String,
    ): Path {
        val shared = JavaPluginPackager.outputDir().toAbsolutePath().normalize()
        val target = p.toAbsolutePath().normalize()
        assertFalse(
            target.startsWith(shared),
            "$what 落在了共享产物目录里：$target\n" +
                "共享目录（$shared）只放只读、全类共用的产物；" +
                "会被重写/删除的产物必须写进 mutableOut —— 否则 Windows 上会因" +
                "「打开着的 jar 不可覆盖」而失败（Linux 上复现不了，只能靠这条落点断言兜住）。",
        )
        return p
    }

    @Test
    @Order(1)
    @DisplayName("★ 自检：落点断言确实能把'共享目录里的产物'判红（否则它是恒真的）")
    fun placeAssertionHasDiscriminatingPower() {
        // 负向对照：拿一个**确实在共享目录里**的产物来试，必须被判红。
        // ⚠️ 没有这条对照，assertNotInSharedDir 无法区分"落点对了"与"我判据写错了"。
        val inShared = catalog.all.first().jar
        val failed =
            try {
                assertNotInSharedDir(inShared, "catalog 的 jar（本来就在共享目录里）")
                false
            } catch (e: AssertionError) {
                true
            }
        assertTrue(failed, "落点断言对共享目录里的产物没有判红——本类失去防线")
        assertNotInSharedDir(mutableOut.resolve("probe.jar"), "mutableOut 里的产物") // 反向：不得误报
    }

    @BeforeAll
    fun reportCatalog() {
        // 打印清单：测试失败时能一眼看到载体到底有哪些、坏在哪。
        println("[fake-plugins] 打包于 " + JavaPluginPackager.outputDir())
        println(catalog.describe())
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 一、打包：jar 的结构
    // ═══════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("目录与期望表一一对应（多了没人断言，少了加载器取不到）")
    fun catalogMatchesSpecs() {
        assertEquals(
            FakePluginSpecs.ALL.map { it.name }.sorted(),
            catalog.names,
            "假插件目录与 FakePluginSpecs 不一致",
        )
    }

    @Test
    @DisplayName("每个 jar 都是真的 jar（PK 头 + 至少一个条目 + 非空）")
    fun everyJarIsRealJar() {
        for (p in catalog.all) {
            FakeAssertions.assertIsJar(p.jar)
            assertTrue(Files.size(p.jar) > 0, p.name + " 的 jar 为空文件")
        }
    }

    @Test
    @DisplayName("每个 jar 都声明了 META-INF/services 且指向一个类全名")
    fun everyJarDeclaresService() {
        // ⚠️ 坏插件也必须声明。坏插件缺的从来不是声明，而是可用的实现类——
        //    正是这个形态才逼出「发现得了但装不上」的容错路径。
        //    若坏插件连声明都没有，加载器看到的就只是「一个不认识的 jar」，
        //    难度低得多，真正的失败点也就测不到了。
        for (p in catalog.all) {
            val declared = FakeAssertions.serviceClassesIn(p.jar, Plugin::class.java)
            assertTrue(
                declared.isNotEmpty(),
                p.name + " 的 jar 里没有 META-INF/services/com.oecm.plugin.Plugin。" +
                    "ServiceLoader 发现不了它，加载器测试会以「插件没被装载」失败——" +
                    "而那个失败与加载器的正确性无关。jar 内容：" + jarEntries(p.jar),
            )
            assertEquals(
                listOf(p.implClass),
                declared,
                p.name + " 的 services 声明与源码推导出的实现类不一致",
            )
        }
    }

    @Test
    @DisplayName("好插件的 jar 里确实有实现类的字节码")
    fun healthyJarsContainImplClass() {
        for (p in catalog.healthy) {
            assertTrue(
                p.hasImplClass,
                p.name + " 是活插件，但 jar 里没有 " + p.classEntryOf(p.implClass) +
                    "。jar 内容：" + jarEntries(p.jar),
            )
        }
    }

    @Test
    @DisplayName("每个 jar 都自带共享基类（不依赖父加载器提供它）")
    fun everyJarCarriesSharedBaseClass() {
        // ⚠️ FakePluginBase 刻意【不】放在测试类路径上，而是打进每个 jar。
        //    若它跑到父加载器上，「每插件独立 ClassLoader」就测不出来了：
        //    各插件会共享同一个基类 Class 对象，类卸载的观测随之失真。
        for (p in catalog.all) {
            assertTrue(
                jarEntries(p.jar).contains("com/oecm/plugin/fake/FakePluginBase.class"),
                p.name + " 的 jar 里没有 FakePluginBase.class，其插件类将加载失败",
            )
        }
    }

    @Test
    @DisplayName("jar 里不含 plugin-api / FakeRecorder / 编译期桩")
    fun jarsDoNotLeakHostClasses() {
        for (p in catalog.all) {
            val entries = jarEntries(p.jar)
            val apiLeak =
                entries.filter {
                    it.startsWith("com/oecm/plugin/") && !it.startsWith("com/oecm/plugin/fake/")
                }
            assertTrue(
                apiLeak.isEmpty(),
                p.name + " 的 jar 里混进了 plugin-api 的类：" + apiLeak +
                    "。它们必须由父加载器提供，否则插件与宿主会各持一份契约类型，类型判定失效。",
            )
            assertTrue(
                entries.none { it.contains("FakeRecorder") },
                p.name + " 的 jar 里混进了 FakeRecorder——" +
                    "那会让观测通道变成每个插件一份，测试侧读到的事件永远是空的（且不报错）",
            )
            assertTrue(
                entries.none { it.contains("AbsentHelper") },
                p.name + " 的 jar 里混进了编译期桩 AbsentHelper——" +
                    "那会让 fake-broken-linkage 变成好插件，容错测试随之空转",
            )
        }
    }

    @Test
    @DisplayName("打包可复现：同一输入产出逐字节相同的 jar")
    fun packagingIsReproducible() {
        // ⚠️ 这条守的是「基于内容判断 jar 是否变了」能不能成立。
        //    若 jar 里带时间戳，每次跑出来的字节都不同，
        //    reload/替换场景里「内容是否真的换了」的判断就会失真。
        // ⚠️ 重跑到 mutableOut：这里是"再打一次包"，绝不能再写回 catalog 那批固定路径的 jar
        //    （它们已被 loadFromJar 打开，Windows 上覆盖会被拒）。
        //    复现性照样被验证：比的是"同一输入两次产出"的字节，与落在哪个目录无关。
        val again = JavaPluginPackager.buildAll(outDir = mutableOut)
        for (p in catalog.all) {
            val a = Files.readAllBytes(p.jar)
            val b = Files.readAllBytes(again[p.name].jar)
            assertTrue(
                a.contentEquals(b),
                p.name + " 两次打包字节不同（" + a.size + " vs " + b.size + "）——" +
                    "打包器引入了不确定性（时间戳 / 遍历顺序 / 绝对路径）",
            )
        }
    }

    @Test
    @DisplayName("META-INF/MANIFEST.MF 是第一个条目（否则 getManifest 返回 null）")
    fun manifestIsFirstEntry() {
        for (p in catalog.all) {
            val first =
                JarFile(p.jar.toFile()).use { jf ->
                    jf
                        .entries()
                        .asSequence()
                        .firstOrNull()
                        ?.name
                }
            assertEquals("META-INF/MANIFEST.MF", first, p.name + " 的 jar 首个条目不是清单")
            assertNotNull(
                JarFile(p.jar.toFile()).use { it.manifest },
                p.name + " 读不到清单——JAR 规范要求 MANIFEST.MF 是第一个条目",
            )
        }
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 二、发现：好插件都能被原生 ServiceLoader 发现
    // ═══════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("每个好插件都能被发现，且恰好一个实例、无错误")
    fun healthyPluginsAreDiscoverable() {
        for (spec in FakePluginSpecs.healthy) {
            val outcome = loadFromJar(catalog[spec.name].jar)
            assertEquals(
                1,
                outcome.plugins.size,
                spec.name + " 期望被发现 1 个实现，实际 " + outcome.describe() +
                    "。这会让加载器的所有测试结论不可信。",
            )
            assertTrue(outcome.errors.isEmpty(), spec.name + " 发现过程有错误：" + outcome.describe())
        }
    }

    @Test
    @DisplayName("描述符的 id 与 spiVersion 与期望表一致")
    fun descriptorsMatchSpecs() {
        for (spec in FakePluginSpecs.healthy) {
            val d = loadFromJar(catalog[spec.name].jar).plugins.single().descriptor
            assertEquals(spec.id, d.id, spec.name + " 的描述符 id 不符")
            assertEquals(
                spec.spiVersion,
                d.spiVersion,
                spec.name + " 的 spiVersion 不符——加载器的兼容性判定基于它",
            )
        }
    }

    @Test
    @DisplayName("provides 与 requires 与期望表逐条一致")
    fun capabilitiesMatchSpecs() {
        for (spec in FakePluginSpecs.healthy) {
            val d = loadFromJar(catalog[spec.name].jar).plugins.single().descriptor
            assertEquals(
                spec.provides,
                d.provides,
                spec.name + " 的 provides 不符。期望表是唯一事实源——" +
                    "此处不符意味着载体被改过而期望表没跟上（或反之）",
            )
            assertEquals(spec.requires, d.requires, spec.name + " 的 requires 不符")
        }
    }

    @Test
    @DisplayName("fake-provider 提供的正是 CrossService 契约里的能力")
    fun providerProvidesContractCapability() {
        // ⚠️ 单独一条：这是「能力注册表测试」的地基。
        //    若这里的能力名/版本与 CrossService 常量不一致，
        //    注册表测试会以「找不到提供方」失败，方向指向注册表。
        val d = loadFromJar(catalog["fake-provider"].jar).plugins.single().descriptor
        assertEquals(1, d.provides.size)
        assertEquals(CrossService.CAPABILITY_NAME, d.provides.single().name)
        assertEquals(CrossService.CAPABILITY_VERSION, d.provides.single().version)
        assertTrue(
            CrossService.requirement.isSatisfiedBy(d.provides.single()),
            "CrossService.requirement 不满足其自身的 capability 常量，契约内部不一致",
        )
    }

    @Test
    @DisplayName("fake-consumer 的 requires 能被 fake-provider 满足（正路径素材成立）")
    fun consumerRequirementIsSatisfiable() {
        val provider = loadFromJar(catalog["fake-provider"].jar).plugins.single().descriptor
        val consumer = loadFromJar(catalog["fake-consumer"].jar).plugins.single().descriptor
        val req = consumer.requires.single()
        assertTrue(
            provider.provides.any { req.isSatisfiedBy(it) },
            "consumer 的 requires=" + req + " 无法被 provider 的 provides=" + provider.provides +
                " 满足——加载器的依赖满足测试会变成必然 BLOCKED，正路径测不到",
        )
    }

    @Test
    @DisplayName("fake-consumer-v2 的 requires 刻意不被满足（主版本不匹配素材成立）")
    fun consumerV2RequirementIsUnsatisfiable() {
        val provider = loadFromJar(catalog["fake-provider"].jar).plugins.single().descriptor
        val consumer = loadFromJar(catalog["fake-consumer-v2"].jar).plugins.single().descriptor
        val req = consumer.requires.single()
        assertEquals(2, req.major, "consumer-v2 的主版本必须是 2，否则它不是「不匹配」的载体")
        assertFalse(
            provider.provides.any { req.isSatisfiedBy(it) },
            "fake-consumer-v2 的 requires 竟然被满足了——" +
                "它就不再是「主版本不匹配 → BLOCKED」的载体，加载器那条测试随之空转",
        )
    }

    @Test
    @DisplayName("依赖链 A→B→C 首尾相接且无环")
    fun chainIsWiredCorrectly() {
        val a = loadFromJar(catalog["fake-chain-a"].jar).plugins.single().descriptor
        val b = loadFromJar(catalog["fake-chain-b"].jar).plugins.single().descriptor
        val c = loadFromJar(catalog["fake-chain-c"].jar).plugins.single().descriptor

        assertTrue(a.provides.isEmpty(), "chain-a 是链头，不该提供能力")
        val aReq = a.requires.single()
        assertTrue(
            b.provides.any { aReq.isSatisfiedBy(it) },
            "A 的 requires=" + aReq + " 没被 B 的 provides=" + b.provides + " 满足，链断了",
        )
        val bReq = b.requires.single()
        assertTrue(
            c.provides.any { bReq.isSatisfiedBy(it) },
            "B 的 requires=" + bReq + " 没被 C 的 provides=" + c.provides + " 满足，链断了",
        )
        assertTrue(c.requires.isEmpty(), "chain-c 是链尾，不该有依赖")
    }

    @Test
    @DisplayName("两个提供方提供同名同版本能力（歧义场景素材成立）")
    fun ambiguousProvidersAreIdentical() {
        val one = loadFromJar(catalog["fake-provider"].jar).plugins.single().descriptor
        val two = loadFromJar(catalog["fake-two-providers"].jar).plugins.single().descriptor
        assertEquals(
            one.provides.single(),
            two.provides.single(),
            "fake-two-providers 与 fake-provider 的 provides 必须完全相同（同名同版本），" +
                "否则「注册表拒绝歧义」缺少素材",
        )
        assertTrue(one.id != two.id, "两者的插件 id 必须不同，否则它们本就是同一个插件")
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 三、坏插件：坏必须是【真实】的
    // ═══════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("打包器推断的坏法与期望表一致（坏在哪只能有一处定义）")
    fun brokenKindsMatchSpecs() {
        assertEquals(
            FakePluginSpecs.broken.associate { it.name to it.broken },
            catalog.all.filter { it.isBroken }.associate { it.name to it.brokenKind },
            "打包器推断的坏法与期望表不一致",
        )
    }

    @Test
    @DisplayName("★ fake-broken-class：javac 确实报了错，且 jar 里没有实现类")
    fun brokenClassReallyFailsCompilation() {
        // ⚠️⚠️ 这是全类最重要的一条断言。
        //    它证明「坏」来自编译器的事实，而不是来自我给文件起了个叫 broken 的名字。
        //    若哪天有人顺手修好这个文件，这条会立刻红；
        //    否则加载器那边的容错测试会静默变成空转（测一个其实不坏的插件）。
        val p = catalog["fake-broken-class"]
        assertTrue(
            p.diagnostics.any { it.startsWith("error") },
            "编译 fake-broken-class 时 javac 没有报错。诊断：" + p.diagnostics,
        )
        assertTrue(
            p.diagnostics.any {
                it.contains("NowhereToBeFound") ||
                    it.contains("找不到符号") ||
                    it.contains("cannot find symbol")
            },
            "javac 报了错，但不是「找不到符号」——坏法变了，加载器测试的前提也随之改变。" +
                "诊断：" + p.diagnostics,
        )
        assertFalse(
            p.hasImplClass,
            "fake-broken-class 的 jar 里居然有实现类字节码，它已经不再坏了",
        )
        assertTrue(
            FakeAssertions.serviceClassesIn(p.jar, Plugin::class.java).isNotEmpty(),
            "fake-broken-class 连 services 声明都没有，加载器只会把它当成无关的 jar",
        )
    }

    @Test
    @DisplayName("fake-broken-class：ServiceLoader 迭代时确实失败（既不静默也不算成功）")
    fun brokenClassFailsAtDiscoveryTime() {
        val outcome = loadFromJar(catalog["fake-broken-class"].jar)
        assertTrue(
            outcome.plugins.isEmpty(),
            "fake-broken-class 竟然被实例化了：" + outcome.describe(),
        )
        assertTrue(
            outcome.errors.isNotEmpty(),
            "ServiceLoader 既没给出实例也没报错——这不该发生（声明在、类不在）",
        )
    }

    @Test
    @DisplayName("★ fake-broken-descriptor：实例化成功，读描述符时抛 IllegalArgumentException")
    fun brokenDescriptorFailsAtDescriptorRead() {
        // ⚠️ 这个区分很重要：它与 fake-broken-class 的失败【阶段】不同。
        //    描述符非法发生在「已经拿到插件对象之后」，加载器此时还有机会记录
        //    「这个 jar 里有个插件，但描述符不能用」。
        //    若两者混为一种失败，加载器给出的 reason 就分不出该修哪里。
        val outcome = loadFromJar(catalog["fake-broken-descriptor"].jar)
        assertEquals(
            1,
            outcome.plugins.size,
            "fake-broken-descriptor 应当能实例化（描述符是惰性构造的）：" + outcome.describe(),
        )
        val plugin = outcome.plugins.single()
        val thrown =
            assertThrows(Throwable::class.java) {
                plugin.descriptor // 刻意访问：期望抛
            }
        assertTrue(
            thrown is IllegalArgumentException,
            "期望 IllegalArgumentException（PluginDescriptor 的 init 校验），" +
                "实际 " + thrown.javaClass.name + ": " + thrown.message,
        )
        val msg = thrown.message ?: ""
        assertTrue(
            msg.contains("id") || msg.contains("不得为空"),
            "异常消息没有指向 id：" + msg,
        )
    }

    @Test
    @DisplayName("★ fake-broken-linkage：jar 里有字节码，但实例化抛 Error")
    fun brokenLinkageFailsAtInstantiation() {
        val p = catalog["fake-broken-linkage"]
        // 与 fake-broken-class 的差别：本插件的字节码【在 jar 里】，
        // 因为它靠「编译期有桩、运行期无桩」实现。
        assertTrue(
            p.hasImplClass,
            "fake-broken-linkage 的 jar 里应当有实现类字节码（编译期有桩）——" +
                "没有的话它退化成了 fake-broken-class，三种坏法就只剩两种",
        )
        val outcome = loadFromJar(p.jar)
        assertTrue(
            outcome.plugins.isEmpty(),
            "fake-broken-linkage 竟然实例化成功：" + outcome.describe(),
        )
        assertTrue(outcome.errors.isNotEmpty(), "既无实例也无错误，不该发生")
        val chain = outcome.errors.flatMap { e -> generateSequence(e) { it.cause }.toList() }
        assertTrue(
            chain.any { it is LinkageError } || outcome.errors.any { it is ServiceConfigurationError },
            "期望 LinkageError（NoClassDefFoundError）家族，实际 " + chain.map { it.javaClass.name },
        )
    }

    @Test
    @DisplayName("★ fake-broken-init：实例化抛 ExceptionInInitializerError")
    fun brokenInitFailsAtInstantiation() {
        val outcome = loadFromJar(catalog["fake-broken-init"].jar)
        assertTrue(
            outcome.plugins.isEmpty(),
            "fake-broken-init 竟然实例化成功：" + outcome.describe(),
        )
        assertTrue(outcome.errors.isNotEmpty(), "既无实例也无错误，不该发生")
        val chain = outcome.errors.flatMap { e -> generateSequence(e) { it.cause }.toList() }
        assertTrue(
            chain.any { it is ExceptionInInitializerError },
            "期望 ExceptionInInitializerError，实际 " + chain.map { it.javaClass.name },
        )
    }

    @Test
    @DisplayName("★ 三种坏法都真的是 Error（catch Exception 接不住）")
    fun errorFamilyBrokenKindsAreReallyErrors() {
        // ⚠️ 这条把「加载器必须 catch Throwable 或至少 Error」这个要求
        //    从散文变成了可执行的事实。若三种坏法都只是 RuntimeException，
        //    加载器写 catch (Exception) 也能通过——那时这条要求就无从验证，
        //    等真机上出现 NoClassDefFoundError 时才会以「整轮扫描中断」的形式爆出来。
        val errorFamily = FakePluginSpecs.broken.filter { it.broken!!.isErrorFamily }
        assertTrue(errorFamily.isNotEmpty(), "期望表里没有任何 Error 家族的坏法")
        for (spec in errorFamily) {
            val outcome = loadFromJar(catalog[spec.name].jar)
            val chain = outcome.errors.flatMap { e -> generateSequence(e) { it.cause }.toList() }
            assertTrue(
                chain.any { it is Error },
                spec.name + "（" + spec.broken + "）期望失败链里有 Error，实际 " +
                    chain.map { it.javaClass.name } +
                    "。若它是 Exception，加载器只 catch Exception 也能通过——容错要求变得无从验证。",
            )
        }
    }

    @Test
    @DisplayName("坏插件的存在不影响好插件被发现（载体层面的不拖垮预演）")
    fun brokenJarsDoNotAffectHealthyOnes() {
        for (spec in FakePluginSpecs.healthy) {
            val outcome = loadFromJar(catalog[spec.name].jar)
            assertEquals(
                1,
                outcome.plugins.size,
                "坏插件存在的情况下，" + spec.name + " 仍必须能被发现：" + outcome.describe(),
            )
        }
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 四、负向对照：证明上面的断言不是恒真的
    // ═══════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("对照一：无 services 声明的 jar → 发现 0 个且不报错")
    fun controlNoServiceDeclaration() {
        // 目的：证明「恰好 1 个实例」这条断言有【区分力】。
        // 这里的 0 说明加载路径确实在数，而不是无论输入都返回 1。
        // ⚠️ 造在 mutableOut 里，且**不删除**：loadFromJar 打开的 CL 会持有这个 jar，
        //    Windows 上删不掉（原先这里用 try/finally 删，结果 finally 抛异常，
        //    而且异常发生在"测试已经断言完"之后，形态上很像清理框架的问题）。
        val empty = mutableOut.resolve("no-service-declaration.jar")
        JarOutputStream(Files.newOutputStream(empty)).use { jos ->
            jos.putNextEntry(JarEntry("readme.txt"))
            jos.write("no service declaration here".toByteArray())
            jos.closeEntry()
        }
        val outcome = loadFromJar(empty)
        assertEquals(0, outcome.plugins.size, "没有 services 声明的 jar 不该被发现任何插件")
        assertTrue(outcome.errors.isEmpty(), "没有声明不该报错：" + outcome.describe())
    }

    @Test
    @DisplayName("★ 对照二：把好插件的 services 指向不存在的类 → 发现即失败")
    fun controlMisdeclaredService() {
        // 目的：证明「坏插件必须失败」这条断言有区分力——
        // 拿一个【本来是好】的 jar，只改声明，它就应当失败。
        // 若它仍然成功或静默返回空，说明失败检测本身有问题。
        val misdeclared =
            assertNotInSharedDir(
                JavaPluginPackager.misDeclaredVariant("fake-simple", mutableOut),
                "misDeclaredVariant 的产物",
            )
        val outcome = loadFromJar(misdeclared)
        assertTrue(
            outcome.plugins.isEmpty(),
            "声明指向不存在的类，却发现了实例：" + outcome.describe(),
        )
        assertTrue(
            outcome.errors.isNotEmpty(),
            "声明指向不存在的类，却既不报错也无实例——失败被吞掉了",
        )
    }

    @Test
    @DisplayName("★ 对照三：好 jar 与改坏的 jar 在同一条断言下给出相反结论")
    fun controlOppositeConclusions() {
        // 最直接的一条：同一个加载函数、同一套断言，
        // 好 jar → 1 个实例且无错；改坏的 jar → 0 个实例且有错。
        // 两边结论相反，说明断言真的在区分，而不是恒真或恒假。
        val good = loadFromJar(catalog["fake-simple"].jar)
        val bad =
            loadFromJar(
                assertNotInSharedDir(
                    JavaPluginPackager.misDeclaredVariant("fake-simple", mutableOut),
                    "misDeclaredVariant 的产物",
                ),
            )
        assertEquals(1, good.plugins.size, "好 jar 应当被发现：" + good.describe())
        assertEquals(0, bad.plugins.size, "改坏的 jar 不该被发现：" + bad.describe())
        assertTrue(good.errors.isEmpty(), "好 jar 不该有错误：" + good.describe())
        assertTrue(bad.errors.isNotEmpty(), "改坏的 jar 必须有错误：" + bad.describe())
    }

    @Test
    @DisplayName("对照四：描述符校验是真在生效的（空 id 会被拒）")
    fun controlDescriptorValidationIsLive() {
        // 目的：证明 fake-broken-descriptor 的「坏」来自契约校验而非名字。
        // 直接在测试侧构造一个空 id 的描述符：它必须抛。
        // 若这里不抛，说明 plugin-api 放宽了校验——
        // 那时该插件就不再是坏插件，加载器那条 DISABLED 断言会开始失败。
        assertThrows(IllegalArgumentException::class.java) {
            PluginDescriptor("", "1.0.0")
        }
        // 顺带确认一个好描述符不会抛（否则上面的断言可能因为「总是抛」而恒真）。
        assertNotNull(PluginDescriptor("ok", "1.0.0"))
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 五、观测通道
    // ═══════════════════════════════════════════════════════════════════════

    @Test
    @Order(1)
    @DisplayName("★ 跨 ClassLoader 的 FakeRecorder 静态状态只有一份")
    fun recorderIsSharedAcrossClassLoaders() {
        FakeRecorder.reset()
        val plugin = loadFromJar(catalog["fake-simple"].jar).plugins.single()

        assertTrue(
            invokeList(plugin, "fakeEvents").isEmpty(),
            "尚未调用生命周期方法，不该有事件",
        )

        // 从【父加载器】这一份写入，再从【插件侧】读回。
        // 若两边不是同一份静态状态，插件侧读不到——而且不会报错，
        // 只表现为事件列表为空（最难查的一类失效）。
        FakeRecorder.record("fake-simple", "sentinel-from-parent")
        val back = invokeList(plugin, "fakeEvents")
        assertTrue(
            back.contains("sentinel-from-parent"),
            "插件侧读不到父加载器写入的事件（读到 " + back + "），说明 FakeRecorder 被复制成了两份。" +
                "检查打包器是否把它打进了 jar。",
        )
    }

    @Test
    @Order(2)
    @DisplayName("插件自己的生命周期回调会写进同一份观测通道")
    fun pluginLifecycleWritesToSharedRecorder() {
        FakeRecorder.reset()
        val plugin = loadFromJar(catalog["fake-simple"].jar).plugins.single()
        plugin.onLoad(DummyCoreContext(plugin))
        plugin.onStart()
        plugin.onStop()
        plugin.onUnload()
        assertEquals(
            listOf("onLoad", "onStart", "onStop", "onUnload"),
            FakeRecorder.eventsOf("fake-simple"),
            "生命周期回调没有按契约写进观测通道，两个工具（本类与加载器测试）就都瞎了",
        )
    }

    @Test
    @Order(3)
    @DisplayName("★ FakeRecorder 不持有任何能强引用 ClassLoader / 插件对象的字段")
    fun recorderHoldsNoClassLoaderReferences() {
        // ⚠️ 这条守的是「卸载后类可回收」的测试有效性。
        //    FakeRecorder 有全局静态状态；若它持有 Plugin/Class/ClassLoader 引用，
        //    插件加载器就永远不可回收——于是那条测试会【永远失败】，
        //    而失败原因指向被测的加载器（错误的方向），排查成本极高。
        FakeAssertions.assertNoClassLoaderHoldingFields(FakeRecorder::class.java)
    }

    @Test
    @Order(4)
    @DisplayName("时间线能跨插件给出全局顺序（拓扑排序断言的唯一正确数据源）")
    fun timelineIsGlobal() {
        FakeRecorder.reset()
        FakeRecorder.record("p1", "onStart")
        FakeRecorder.record("p2", "onStart")
        FakeRecorder.record("p1", "onStop")
        assertEquals(
            listOf("p1" to "onStart", "p2" to "onStart", "p1" to "onStop"),
            FakeRecorder.timeline(),
            "全局时间线顺序不对。各插件各自的事件列表之间没有可比性（索引不可跨插件比较），" +
                "故拓扑排序的断言必须基于这条全局序列。",
        )
    }

    @Test
    @Order(5)
    @DisplayName("reset 清空全部状态（否则用例之间互相污染，失败方向取决于执行顺序）")
    fun resetClearsEverything() {
        FakeRecorder.reset()
        FakeRecorder.record("x", "onLoad")
        assertTrue(FakeRecorder.eventsOf("x").isNotEmpty())
        FakeRecorder.reset()
        assertTrue(
            FakeRecorder.knownTraceIds().isEmpty(),
            "reset 后仍有残留：" + FakeRecorder.knownTraceIds(),
        )
    }

    @Test
    @Order(6)
    @DisplayName("构建标记能区分不同的 jar 版本（reload 测试的基础）")
    fun buildTagDistinguishesVariants() {
        // 只改文件名不足以区分新旧 jar：字节码相同时观测到的行为完全一样。
        // 构建标记让代码内容可辨识，从而「reload 后换了新 jar」成为可断言的事实。
        val v2 =
            assertNotInSharedDir(
                JavaPluginPackager.variantOf("fake-simple", "v2-selftest", mutableOut),
                "variantOf 的产物",
            )
        assertTrue(Files.exists(v2))
        val tag1 = invokeString(loadFromJar(catalog["fake-simple"].jar).plugins.single(), "fakeBuildTag")
        val tag2 = invokeString(loadFromJar(v2).plugins.single(), "fakeBuildTag")
        assertTrue(
            tag1 != tag2,
            "两个版本的 jar 构建标记相同（" + tag1 + " vs " + tag2 + "）——" +
                "reload 测试将无法区分「加载了新 jar」与「旧 jar 被重新实例化」",
        )
    }

    @Test
    @Order(7)
    @DisplayName("★ variantOf 不覆盖 catalog 的 jar（根因 B 的回归防线）")
    fun variantOfDoesNotOverwriteCatalogJar() {
        // ⚠️ 与上一条不是同一件事，故必须分开断言：
        //    上一条只断言「两个 tag 不同」。若将来有人把 variantOf 改回写进 out/<name>/，
        //    上一条也会红——但它红在「读到的是同一个文件」这个间接现象上，归因要绕一圈。
        //    这里直接钉【文件身份】：catalog 的 jar 必须逐字节不变，
        //    且同一插件的多个 buildTag 变体必须能同时存在
        //    （reload 场景要求新旧两个 jar 同时在手，而不是"后一个覆盖前一个"）。
        val catalogJar = catalog["fake-simple"].jar
        val before = Files.readAllBytes(catalogJar)

        val v2 =
            assertNotInSharedDir(
                JavaPluginPackager.variantOf("fake-simple", "v2-overwrite-guard", mutableOut),
                "variantOf 的产物",
            )
        val v3 =
            assertNotInSharedDir(
                JavaPluginPackager.variantOf("fake-simple", "v3-overwrite-guard", mutableOut),
                "variantOf 的产物",
            )

        assertTrue(Files.exists(v2) && Files.exists(v3), "变体 jar 未产出：$v2 / $v3")
        assertTrue(
            before.contentEquals(Files.readAllBytes(catalogJar)),
            "variantOf 原地覆盖了 catalog 的 jar（$catalogJar）——" +
                "reload 断言会拿到被覆盖的 jar，以「新旧版本一样」的形态失败（HANDOFF 4.1 根因 B）",
        )
        assertTrue(v2 != catalogJar && v3 != catalogJar, "变体必须是独立文件，不能指向 catalog 的 jar")
        assertTrue(v2 != v3, "两个 buildTag 的变体必须是不同文件：$v2")
        assertFalse(
            Files.readAllBytes(v2).contentEquals(Files.readAllBytes(v3)),
            "两个变体的字节码相同——只改文件名不足以让 reload 区分新旧 jar",
        )

        // 变体 jar 里读回来的 tag 必须是它自己那一个（证明内容真的被重新编译，
        // 而不是同一个已编译产物被拷来拷去）。
        assertEquals(
            JavaPluginPackager.DEFAULT_BUILD_TAG,
            invokeString(loadFromJar(catalogJar).plugins.single(), "fakeBuildTag"),
            "catalog 的 jar 竟然不是默认构建标记——它被 variantOf 污染了",
        )
        assertEquals("v2-overwrite-guard", invokeString(loadFromJar(v2).plugins.single(), "fakeBuildTag"))
        assertEquals("v3-overwrite-guard", invokeString(loadFromJar(v3).plugins.single(), "fakeBuildTag"))
    }
}

// ═══════════════════════════════════════════════════════════════════════════
// 辅助
// ═══════════════════════════════════════════════════════════════════════════

/** 列出 jar 内的全部条目名（失败消息里用，一眼看出 jar 是不是空的）。 */
private fun jarEntries(jar: Path): List<String> =
    JarFile(jar.toFile()).use { jf ->
        jf
            .entries()
            .asSequence()
            .filter { !it.isDirectory }
            .map { it.name }
            .sorted()
            .toList()
    }

/** 反射调用返回 List<String> 的无参方法。 */
@Suppress("UNCHECKED_CAST")
private fun invokeList(
    target: Any,
    method: String,
): List<String> {
    val m = target.javaClass.getMethod(method)
    return (m.invoke(target) as List<Any?>).map { it.toString() }
}

/** 反射调用返回 String 的无参方法。 */
private fun invokeString(
    target: Any,
    method: String,
): String {
    val m = target.javaClass.getMethod(method)
    return m.invoke(target)?.toString() ?: "<null>"
}

/**
 * 一个最小 CoreContext 实现，仅供自检使用。
 *
 * ⚠️ 刻意极简：自检测试【不】验证受管资源，那是 loader 的测试范围。
 *    这里实现受管资源就变成「我在自检里重写了一遍 loader 的实现」——
 *    那样即使 loader 写错，自检也会绿，反而掩盖问题。
 *    故 newExecutor 直接抛：真跑到那一步说明自检的用法错了。
 */
private class DummyCoreContext(
    private val plugin: Plugin,
) : CoreContext {
    override val descriptor: PluginDescriptor get() = plugin.descriptor

    override val config: PluginConfig =
        object : PluginConfig {
            override fun get(key: String): String? = null

            override fun getOrDefault(
                key: String,
                default: String,
            ): String = default

            override fun keys(): Set<String> = emptySet()
        }

    override val audit: AuditSink =
        object : AuditSink {
            override fun append(event: AuditEvent) = Unit
        }

    override fun newExecutor(name: String): ManagedExecutor =
        error("自检不使用受管资源——验证受管资源回收是 loader 测试的范围，见 FAKE-PLUGINS.md")

    // ⚠️ 下面两个是【集成时补的】，不在本分支最初编写时存在：
    //    CoreContext 的 newWatchService / acquireSession 是在另一条提交线
    //    （plugin-api 补齐 §6.3 三类受管资源）上加的，而本分支分叉较早，
    //    当时 CoreContext 只有 newExecutor。合并后才暴露为编译错误。
    //    自检不需要这两类资源，故与 newExecutor 同样直接 error。
    override fun newWatchService(name: String): ManagedWatchService = error("自检不使用受管 WatchService——同 newExecutor")

    override suspend fun acquireSession(
        dev: DeviceRef,
        purpose: String,
    ): ManagedSession = error("自检不访问设备——会话的建立、复用与串行化由核心 session 模块负责")

    override fun <T : Any> capabilities(capability: Class<T>): T? = null

    override fun requireCapability(name: String): Capability? = null
}
