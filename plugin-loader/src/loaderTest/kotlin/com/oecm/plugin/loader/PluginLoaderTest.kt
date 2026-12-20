/*
 * OECM — plugin-loader
 * 加载器自检测试（§6.2 / §6.3 的契约条款）
 *
 * ⚠️ 本文件的断言都经过**变异验证**：每条断言对应的实现被刻意改坏过一次，
 *    确认它确实变红后才保留。没有通过变异验证的断言等于没有断言——
 *    这是 P1 期间验证有效的做法，也是本文件不写"看着像覆盖了"的断言的原因。
 *    各条断言在注释里标注了它钉死的是哪一种改坏方式（"变异 → 红"）。
 */
package com.oecm.plugin.loader

import com.oecm.plugin.AuditEvent
import com.oecm.plugin.Capability
import com.oecm.plugin.CapabilityRequirement
import com.oecm.plugin.PluginState
import com.oecm.plugin.loader.testkit.FakePluginSnapshot
import com.oecm.plugin.loader.testkit.FakePluginSpec
import com.oecm.plugin.loader.testkit.FakePlugins
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

class PluginLoaderTest : LoaderTestBase() {
    private val harnesses = ArrayList<Harness>()

    private fun harness(
        coreSpiVersion: String = SpiVersion.CURRENT,
        config: Map<String, String> = emptyMap(),
    ): Harness = newHarness(coreSpiVersion, config).also { harnesses.add(it) }

    @AfterEach
    fun tearDown() {
        harnesses.forEach { runCatching { it.cleanup() } }
        harnesses.clear()
    }

    // ========================================================================
    // 1. 装载 / 启动 / 重载
    // ========================================================================

    @Test
    fun `最简插件可被装载并启动，回调顺序为 onLoad 后 onStart`() {
        val h = harness()
        h.fakePlugin(simpleSpec())

        val started = h.loader.discoverAndStart()

        assertEquals(listOf("fake-simple"), started)
        assertEquals(PluginState.STARTED, h.loader.status("fake-simple")?.state)

        // ⚠️ 变异 → 红：把 onStart 改成在 onLoad 之前调用，本断言失败。
        //    这正是 plugin-api 的 Plugin 契约里"onLoad 只做准备、onStart 才开跑"的判据。
        val calls = FakePlugins.snapshot(h.loader, "fake-simple")!!.listField("CALLS")
        assertEquals(listOf("onLoad", "onStart"), calls)
    }

    @Test
    fun `插件经 ServiceLoader 被发现——即 META-INF services 声明真的生效`() {
        val h = harness()
        h.fakePlugin(simpleSpec())
        h.loader.discoverAndStart()

        // ⚠️ 变异 → 红：让 PluginArtifacts.instantiate 忽略 ServiceLoader 的返回值
        //    而直接反射 newInstance，或把 META-INF/services 写错路径 —— 本断言失败。
        //    单独断言这一条的理由：ServiceLoader 是热插拔机制的地基（§6.3），
        //    它失效的症状是"插件静默地不存在"，没有任何异常。
        val instance = h.loader.pluginInstanceForTest("fake-simple")
        assertNotNull(instance, "插件应已被实例化")
        assertEquals("fakeplugin.fake_simple", instance!!.javaClass.name)
    }

    @Test
    fun `卸载走完整时序 onStop 到 onUnload，且关闭 ClassLoader`() {
        val h = harness()
        h.fakePlugin(simpleSpec())
        h.loader.discoverAndStart()
        val snap = FakePlugins.snapshot(h.loader, "fake-simple")!!

        val outcome = h.loader.unload("fake-simple")

        assertTrue(outcome.succeeded, "卸载应成功：${outcome.status}")
        assertEquals(listOf("onLoad", "onStart", "onStop", "onUnload"), snap.listField("CALLS"))

        // ⚠️ 变异 → 红：把 unload 里的 closeClassLoaderUnlessBlocked 去掉（"反正 GC 会收"）。
        //    本断言直接读加载器状态，能看见 CL 仍开着。
        assertNull(h.loader.status("fake-simple"), "卸载后不应还在册")
        assertEquals(0, h.loader.totalManagedResources(), "卸载后不应残留受管资源")
    }

    @Test
    fun `重载成功：旧实例收到 onUnload，新实例重新走完生命周期`() {
        val h = harness()
        val jar = h.fakePlugin(simpleSpec())
        h.loader.discoverAndStart()
        val oldSnap = FakePlugins.snapshot(h.loader, "fake-simple")!!

        // ⚠️ 就地重载：同一个 jar 路径（内容未变，但路径相同即"替换 jar"的语义）。
        val outcome = h.loader.reload("fake-simple", jar)

        assertTrue(outcome.succeeded, "重载应成功：${outcome.status}")
        assertEquals(
            listOf("onLoad", "onStart", "onStop", "onUnload"),
            oldSnap.listField("CALLS"),
            "旧实例必须收到完整的卸载回调",
        )

        val newSnap = FakePlugins.snapshot(h.loader, "fake-simple")!!
        assertEquals(
            listOf("onLoad", "onStart"),
            newSnap.listField("CALLS"),
            "新实例应是全新的一份，其回调记录从零开始",
        )

        // ⚠️ 变异 → 红：让 reload 复用旧实例（"省一次实例化"）。本断言失败，
        //    因为旧实例的 CALLS 会继续增长。
        assertNotSameInstance(oldSnap, newSnap)
    }

    private fun assertNotSameInstance(
        a: FakePluginSnapshot,
        b: FakePluginSnapshot,
    ) {
        assertFalse(a.plugin() === b.plugin(), "重载必须产生新的插件实例")
    }

    @Test
    fun `重复安装同一个 jar 是幂等空操作（WatchService 会投递重复事件）`() {
        val h = harness()
        val jar = h.fakePlugin(simpleSpec())
        h.loader.discoverAndStart()
        val first = FakePlugins.snapshot(h.loader, "fake-simple")!!

        h.loader.install(jar) // 模拟第二个 CREATE/MODIFY 事件

        // ⚠️ 变异 → 红：去掉 installLocked 里"同路径已装载则返回"的分支，
        //    本断言失败——第二次 install 会造出新实例（并留下一个未关的 ClassLoader）。
        val second = FakePlugins.snapshot(h.loader, "fake-simple")!!
        assertTrue(first.plugin() === second.plugin(), "重复安装不得重新实例化")
        assertEquals(PluginState.STARTED, h.loader.status("fake-simple")?.state)
    }

    // ========================================================================
    // 2. 依赖拓扑与版本
    // ========================================================================

    @Test
    fun `依赖满足时按拓扑序启动——消费方在提供方之后`() {
        val h = harness()
        // ⚠️ 故意用会让"按文件名字典序"得到错误答案的 id：
        //    consumer 的字典序在 provider 之前。若实现没有真的做拓扑排序
        //    （而是按文件名扫到哪算哪），consumer 会先尝试启动并因缺能力 BLOCKED。
        h.fakePlugin(consumerSpec(id = "aaa-consumer"))
        h.fakePlugin(providerSpec(id = "zzz-provider"))

        val started = h.loader.discoverAndStart()

        assertEquals(
            listOf("zzz-provider", "aaa-consumer"),
            started,
            "必须按拓扑序启动，而不是字典序",
        )
        assertEquals(PluginState.STARTED, h.loader.status("aaa-consumer")?.state)
    }

    /**
     * ★ 规划器**自身**的排序判据（与上面那条分开，理由见注释）。
     *
     * ⚠️⚠️ 【为什么必须单独测规划器，而不是只看加载器的启动顺序】
     *   加载器的 reconcile 是**不动点循环**：每轮重算依赖、能启动就启动，
     *   直到某一轮毫无进展才停。于是它会**自行**把启动序列修正成拓扑序——
     *   哪怕规划器返回的顺序整个是反的（b/c 这轮起不来，下一轮提供方起来后
     *   它们照样按 a→b→c 的顺序进来）。
     *
     *   这不是猜测：变异验证实测过——把 `DependencyPlanner.plan` 的返回值改成
     *   `order.reversed()`，**全部 41 条用例仍然全绿**（纯等阶变异体）。
     *   即：加载器层的顺序断言钉住的是"不动点会自我修正"，
     *   而 §6.2 要求的"拓扑排序"这件事在**规划器层没有任何判据**。
     *   本用例补上这一层，并故意用反拓扑序、字典序都错的输入来喂它。
     */
    @Test
    fun `规划器自身给出的顺序是正拓扑序——与加载器的不动点循环无关`() {
        fun cap(raw: String): Capability = Capability.parseOrNull(raw)!!

        fun req(raw: String): CapabilityRequirement = CapabilityRequirement.parseOrNull(raw)!!

        // 故意按"反拓扑序"喂入（c 在前、a 在后），并要求输出与输入顺序无关。
        val nodes =
            listOf(
                PlanNode("chain-c", Path.of("c.jar"), emptyList(), listOf(req("cap-b@1.x"))),
                PlanNode("chain-b", Path.of("b.jar"), listOf(cap("cap-b@1.0.0")), listOf(req("cap-a@1.x"))),
                PlanNode("chain-a", Path.of("a.jar"), listOf(cap("cap-a@1.0.0")), emptyList()),
            )

        val plan = DependencyPlanner.plan(nodes)

        assertEquals(
            listOf("chain-a", "chain-b", "chain-c"),
            plan.idOrder,
            "规划器必须自己排出拓扑序（提供方一定在消费方之前）——" +
                "不能依赖加载器的不动点循环去纠正它",
        )
        assertEquals(
            emptyList<String>(),
            plan.blocked.map { it.id },
            "两条依赖都有提供方时不得产生阻塞：${plan.blocked}",
        )

        // 确定性：换个输入顺序，输出必须相同（否则生产上表现为"重启后顺序变了"）。
        val shuffled = listOf(nodes[1], nodes[2], nodes[0])
        assertEquals(
            plan.idOrder,
            DependencyPlanner.plan(shuffled).idOrder,
            "规划结果必须与输入顺序无关",
        )
    }

    @Test
    fun `消费方在提供方缺席时 BLOCKED 而不是启动失败，且原因说明缺哪个能力`() {
        val h = harness()
        h.fakePlugin(consumerSpec())

        h.loader.discoverAndStart()

        val status = h.loader.status("fake-consumer")!!
        assertEquals(PluginState.BLOCKED, status.state)
        val reason = status.reason ?: error("BLOCKED 必须带原因")
        // ⚠️ 变异 → 红：把原因写成固定的"依赖不满足"（不含能力名与版本）。
        //    那条断言会失败——而这条措辞正是运维唯一的抓手。
        assertTrue(reason.contains("cross-management"), "原因必须点名缺失的能力：$reason")
        assertTrue(reason.contains("1"), "原因必须点名需要的版本：$reason")
    }

    @Test
    fun `BLOCKED 可自愈——提供方后装入时消费方自动启动`() {
        val h = harness()
        h.fakePlugin(consumerSpec())
        assertEquals(listOf<String>(), h.loader.discoverAndStart())
        assertEquals(PluginState.BLOCKED, h.loader.status("fake-consumer")?.state)

        // ⚠️ 【夹具纪律：fakePlugin 只把 jar 写进目录，**不通知加载器**】
        //    "装入"必须显式调 install——WatchService 的真实路径也是
        //    handlePresent → install → reconcile（见 PluginsDirectoryWatcher）。
        //    漏掉这一步，被测的就成了"加载器会不会自己扫目录"，而不是"BLOCKED 能否自愈"。
        val providerJar = h.fakePlugin(providerSpec())
        h.loader.install(providerJar)

        // 后装入提供方 → reconcile 应把消费方推进到 STARTED
        val started = h.loader.reconcile()

        // ⚠️ 变异 → 红：把 plan 的 order 换成"按 id 字典序"（或让 consumer 的 requires
        //    一律判缺）。那时 consumer 排在 provider 之前被尝试启动、当场 BLOCKED，
        //    started 只剩 provider —— 本断言失败。
        assertEquals(
            listOf("fake-provider", "fake-consumer"),
            started,
            "被阻塞的消费方应在依赖具备后自愈（提供方在前：同一轮内的拓扑序）",
        )
        assertEquals(PluginState.STARTED, h.loader.status("fake-consumer")?.state)
        // 且原因被清掉（它已经不是 BLOCKED 了）
        assertNull(h.loader.status("fake-consumer")?.reason)

        // 再调和一次不得重复启动。
        // ⚠️ 变异 → 红：去掉 tryStartLocked 开头 state==STARTED 的短路（"反正幂等"）。
        //    那时已 STARTED 的插件会被再次启动：onLoad/onStart 被重复调用、
        //    能力被重复注册，本断言失败。
        assertEquals(listOf<String>(), h.loader.reconcile(), "STARTED 的插件不得被再次启动")
    }

    @Test
    fun `提供方先启动时，后装入的消费方也能启动——规划必须知道已启动的提供方`() {
        val h = harness()
        h.fakePlugin(providerSpec())
        assertEquals(listOf("fake-provider"), h.loader.discoverAndStart())

        // 消费方**后装入**：此时提供方已 STARTED，故它**不在候选集里**
        // （reconcile 的候选只有 DISCOVERED/BLOCKED）——"谁在提供这个能力"
        // 只存在于能力注册表里，不在候选节点里。
        val consumerJar = h.fakePlugin(consumerSpec())
        h.loader.install(consumerJar)

        val started = h.loader.reconcile()

        // ⚠️⚠️ 变异 → 红：让 reconcileLocked 只把候选集交给 DependencyPlanner.plan
        //    （即不传 startedProviders）。那时规划器按候选集算"无插件提供能力
        //    cross-management@1.x"，消费方被标 BLOCKED 并**永远起不来**——
        //    而它依赖的能力一直由一个正在跑的插件提供。
        //    这是"提供方先起、后投放的插件永远装不上"的真实故障，
        //    且原因文本还是误导性的"无插件提供能力"（见下一条用例对措辞的断言）。
        assertEquals(listOf("fake-consumer"), started, "已启动的提供方必须参与依赖规划")
        assertEquals(
            PluginState.STARTED,
            h.loader.status("fake-consumer")?.state,
            "提供方正在服务，消费方不得被判成 BLOCKED",
        )
        assertNull(h.loader.status("fake-consumer")?.reason)
    }

    @Test
    fun `requires 主版本不匹配 → BLOCKED，且原因给出双方版本`() {
        val h = harness()
        h.fakePlugin(providerSpec(capability = "cross-management@1.0.0"))
        h.fakePlugin(consumerSpec(requirement = "cross-management@2.x"))

        h.loader.discoverAndStart()

        val status = h.loader.status("fake-consumer")!!
        // ⚠️ 变异 → 红：让 CapabilityRequirement 的判定退化成"名字相同就算满足"
        //    （不用 isSatisfiedBy 的主版本语义）。此时消费方会 STARTED，本断言失败。
        //    §6.2：主版本变更意味着不兼容变更，消费方【必须】重新评审。
        assertEquals(PluginState.BLOCKED, status.state)
        val reason = status.reason ?: error("BLOCKED 必须带原因")
        // ⚠️⚠️ 「无人提供」与「有提供方但版本不满足」必须分开措辞：
        //    前者运维要去找/装插件，后者要升级或返工。
        assertTrue(reason.contains("1.0.0"), "原因必须给出提供方实际版本：$reason")
        assertTrue(reason.contains("2"), "原因必须给出需求的主版本：$reason")
        // ⚠️ 变异 → 红：让 DependencyPlanner 在这一支只写"无插件提供能力 X"
        //    （即不区分"无人提供"与"版本不满足"）。那时原因里没有提供方 id，
        //    运维会被引导去找一个**根本不缺**的插件——本断言失败。
        assertTrue(
            reason.contains("fake-provider"),
            "有提供方时原因必须点名是它、并给出它的版本，而不是含糊地说“无人提供”：$reason",
        )
    }

    @Test
    fun `提供方次版本升级仍满足需求——主版本兼容语义`() {
        val h = harness()
        h.fakePlugin(providerSpec(capability = "cross-management@1.7.3"))
        h.fakePlugin(consumerSpec(requirement = "cross-management@1.x"))

        val started = h.loader.discoverAndStart()

        // ⚠️ 变异 → 红：把兼容判定改成"版本字符串精确相等"。
        //    那样 1.7.3 不满足 1.x，消费方 BLOCKED —— 本断言失败。
        //    这条正是 §6.2 要保的性质：提供方出补丁版不该让消费方无法加载。
        assertEquals(listOf("fake-provider", "fake-consumer"), started)
    }

    @Test
    fun `能力查询在提供方缺席时返回 null 而不是抛异常（§6-2）`() {
        val h = harness()
        h.fakePlugin(simpleSpec())
        h.loader.discoverAndStart()

        // ⚠️ 变异 → 红：让 CapabilityRegistry.lookupByType 在无提供方时抛异常。
        //    §6.2 原文：不支持交叉的设备不注册该能力，调用方拿到"不可用"。
        val result = h.loader.registry.lookupByType(com.oecm.plugin.CrossService::class.java)
        assertNull(result, "无提供方时查询应返回 null，这是正常情况而非错误")
    }

    @Test
    fun `同名能力被两个插件提供时后者被拒，先来的照常服务`() {
        val h = harness()
        h.fakePlugin(providerSpec(id = "provider-a", capability = "cross-management@1.0.0"))
        h.fakePlugin(providerSpec(id = "provider-b", capability = "cross-management@1.0.0"))

        h.loader.discoverAndStart()

        // ⚠️ 变异 → 红：让 CapabilityRegistry.register 静默覆盖同名能力。
        //    那样 provider-b 会 STARTED，本断言失败。
        //    静默覆盖的后果是"我依赖的是哪个交叉管理"成为随时间漂移的事实。
        val a = h.loader.status("provider-a")!!
        val b = h.loader.status("provider-b")!!
        assertTrue(
            a.state == PluginState.STARTED || b.state == PluginState.STARTED,
            "至少一个提供方应正常工作",
        )
        val disabled = listOf(a, b).singleOrNull { it.state == PluginState.DISABLED }
        assertNotNull(disabled, "重复提供者之一必须被 DISABLED")
        assertTrue(disabled!!.reason!!.contains("cross-management"), "原因必须点名冲突的能力")
        assertEquals(
            1,
            h.loader.registry
                .snapshot()
                .count { it.capability.name == "cross-management" },
            "注册表里同名能力只能有一条登记",
        )
    }

    // ========================================================================
    // 3. 版本拒绝与坏 jar（DISABLED，不拖垮核心）
    // ========================================================================

    @Test
    fun `spiVersion 主版本不兼容则 DISABLED（而依赖不满足是 BLOCKED）`() {
        val h = harness(coreSpiVersion = "1.0.0")
        h.fakePlugin(simpleSpec().copy(spiVersion = "2.0.0"))

        h.loader.discoverAndStart()

        val status = h.loader.status("fake-simple")!!
        // ⚠️ 变异 → 红：把 spiVersion 不兼容也映射成 BLOCKED。
        //    本断言失败——而这条区分是 plugin-api 明写的：
        //    BLOCKED 是"等条件具备会自愈"，DISABLED 是"需人工干预"。
        //    混成一个会让运维一直等一个永远不会来的条件。
        assertEquals(PluginState.DISABLED, status.state)
        assertTrue(status.reason!!.contains("spiVersion"), "原因必须点明是 SPI 版本问题")
    }

    @Test
    fun `spiVersion 次版本不同仍兼容——核心次版本升级不该让插件过期`() {
        val h = harness(coreSpiVersion = "1.3.0")
        h.fakePlugin(simpleSpec().copy(spiVersion = "1.0.0"))

        val started = h.loader.discoverAndStart()

        // ⚠️ 变异 → 红：把兼容判定改成字符串精确比较。1.0.0 != 1.3.0 → 被 DISABLED。
        //    §6.2：插件只应依赖 plugin-api 这一小块稳定接口，次版本变更应向后兼容。
        assertEquals(listOf("fake-simple"), started)
    }

    @Test
    fun `坏 jar（类加载失败）DISABLED，同一目录的其它插件照常工作`() {
        val h = harness()
        h.fakePlugin(simpleSpec(id = "good-one"))
        h.fakePlugin(simpleSpec(id = "broken-one").copy(brokenClass = true))

        val started = h.loader.discoverAndStart()

        // ⚠️ 变异 → 红：去掉 PluginArtifacts 里对 LinkageError 的捕获。
        //    那样 NoClassDefFoundError 会冒泡出 discoverAndStart，测试直接爆炸，
        //    而不是"坏插件 DISABLED + 好插件照常工作"。
        //    §6.3：坏 jar 单独标记 DISABLED + 原因，不拖垮核心。
        assertTrue(started.contains("good-one"), "好插件必须照常启动，实际=$started")
        assertEquals(PluginState.STARTED, h.loader.status("good-one")?.state)

        val broken = h.loader.status("broken-one")!!
        assertEquals(PluginState.DISABLED, broken.state)
        assertNotNull(broken.reason)
        // ⚠️ 原因必须落在"类加载失败"这一类上，而不是"描述符/清单非法"——
        //    否则运维会去改一个没错的清单文件。
        //    （夹具侧的关键：坏 jar 必须是**编译得过、打包时缺类**的 jar，
        //      而不是引用一个编译期不存在的类——后者 javac 直接报 cannot find symbol，
        //      夹具在编译期就炸，这条契约永远没有证据。）
        assertTrue(
            broken.reason!!.contains("类加载"),
            "原因必须说明是类加载失败：${broken.reason}",
        )
    }

    @Test
    fun `描述符非法（清单缺 id）DISABLED，不影响其它插件`() {
        val h = harness()
        val badJar = h.buildOnly(FakePluginSpec(id = "bad-descriptor", spiVersion = "1.0.0"))
        // 手工改写清单，去掉 id 这一行 —— 制造"清单非法"。
        rewriteManifestProperty(badJar, h.root, removeKeys = setOf("id"))
        Files.copy(
            badJar,
            h.pluginsDir.resolve(badJar.fileName),
            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        )

        h.fakePlugin(simpleSpec(id = "good-one"))
        h.loader.discoverAndStart()

        assertEquals(PluginState.STARTED, h.loader.status("good-one")?.state)
        val bad = h.loader.status("bad-descriptor")!!
        assertEquals(PluginState.DISABLED, bad.state)
        assertTrue(bad.reason!!.contains("id"), "原因必须点明缺 id：${bad.reason}")
    }

    @Test
    fun `没有 META-INF services 声明的 jar 被发现失败并 DISABLED`() {
        val h = harness()
        h.fakePlugin(simpleSpec(id = "no-service").copy(silentNoService = true))

        h.loader.discoverAndStart()

        val status = h.loader.status("no-service")!!
        assertEquals(PluginState.DISABLED, status.state)
        assertTrue(
            status.reason!!.contains("services") || status.reason!!.contains("Plugin 实现"),
            "原因应说明发现了 0 个实现：${status.reason}",
        )
    }

    @Test
    fun `清单 id 与实现 id 不一致时拒绝加载`() {
        val h = harness()
        h.fakePlugin(simpleSpec(id = "honest").copy(manifestIdOverride = "liar"))

        h.loader.discoverAndStart()

        // 清单说自己是 liar，实例说自己是 honest → 拒绝。
        // ⚠️ 变异 → 红：去掉 loadLocked 里的 id 一致性校验。
        //    那样会以"liar"建索引、实际跑的是 honest，注册表与状态全对不上。
        val liar = h.loader.status("liar")
        assertNotNull(liar, "应以清单 id 记录失败状态")
        assertEquals(PluginState.DISABLED, liar!!.state)
        assertNull(h.loader.status("honest"), "不得以实例的 id 悄悄在册")
    }

    @Test
    fun `onStart 抛异常 → DISABLED，且已申请的资源被完整回收`() {
        val h = harness()
        h.fakePlugin(simpleSpec(id = "flaky").copy(failOnStart = true))

        h.loader.discoverAndStart()

        val status = h.loader.status("flaky")!!
        assertEquals(PluginState.DISABLED, status.state)

        // ⚠️ 变异 → 红：让 onStart 的 catch 分支只置状态而**不**做清理
        //    （即 setDisabledLocked 不传 stopAndClean=true）。
        //    那样本断言失败：一个启动失败的插件会留下执行器与周期任务——
        //    而 §6.3 说真正泄漏的正是线程，且症状要几天后才显现。
        assertEquals(
            0,
            h.loader.totalManagedResources(),
            "onStart 失败后不得残留任何受管资源",
        )

        // ⚠️⚠️ 变异验证补强：单看 totalManagedResources() == 0 **证明不了资源被回收**，
        //    只能证明登记表被清空。把 ManagedResourceTable.releaseAll 改成
        //    "只从 byPlugin 摘除、不调 closeQuietly"，上面那条断言**照常通过**——
        //    执行器与它的线程全都活着泄漏，测试却是绿的。
        //    （顺带：夹具原先把 failOnStart 的 throw 排在"申请资源"之前，那一整块是
        //     死代码，本用例连"申请过资源"都没做到。夹具顺序已修。）
        //
        //    这里**不能**再用 FakePlugins.snapshot 去要执行器句柄：onStart 失败后
        //    插件被停用，closeClassLoaderUnlessBlocked 把 instance 置空、ClassLoader 已关，
        //    插件侧不再有任何内省途径（§6.3 的设计事实）。
        //    可观测的只剩**核心侧事实**：受管执行器的线程名带插件 id
        //    （ManagedExecutorImpl 的线程工厂 → `oecm-plugin-<插件 id>-<name>`）。
        //    §6.3 说"真正泄漏的是线程"——那就直接数线程；线程没退出 = 回收没发生。
        FakePlugins.awaitTrue(3000, "onStart 失败后受管执行器的线程应已退出（回收没发生？）") {
            livePluginThreads("oecm-plugin-flaky").isEmpty()
        }
    }

    /** 当前存活、线程名以 [prefix] 开头的线程（受管执行器的命名见 [ManagedExecutorImpl]）。 */
    private fun livePluginThreads(prefix: String): List<String> =
        Thread
            .getAllStackTraces()
            .keys
            .filter { it.isAlive && it.name.startsWith(prefix) }
            .map { it.name }

    @Test
    fun `两个不同的 jar 声称同一个 id 时，后来的被拒且不顶掉先来的`() {
        val h = harness()
        h.fakePlugin(simpleSpec(id = "dup"))
        h.loader.discoverAndStart()
        val first = FakePlugins.snapshot(h.loader, "dup")!!

        // 另一个路径、同一个 id。
        val other = h.buildOnly(simpleSpec(id = "dup"))
        val target = h.pluginsDir.resolve("dup-copy.jar")
        Files.copy(other, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        val outcome = h.loader.install(target)

        // ⚠️ 变异 → 红：去掉 installLocked 里"不同 jar 同 id 则拒绝"的分支。
        //    那样后来的会顶替先来的（plugin-api 的 PluginDescriptor 注释明说
        //    "应当报错而不是让后者静默覆盖前者"）。
        assertFalse(outcome.succeeded, "不同 jar 抢同一 id 必须被拒（不得静默覆盖）：$outcome")
        assertTrue(outcome.status.reason!!.contains("dup"), "拒绝原因必须点名冲突的 id：${outcome.status.reason}")

        // ⚠️⚠️ 这一条是本用例真正的价值：**被拒的那个 jar 不得把在册记录顶掉**。
        //    曾经的写法是把新 jar 也写进 records[id]（DISABLED），于是**正在跑的**
        //    那个插件从在册表里消失：状态变成新 jar 的 DISABLED、instance 丢失，
        //    它既查不到也停不掉、卸不掉，ClassLoader 与线程再没有任何路径能回收。
        //    在测试里的症状就是下面那次 snapshot 直接 NPE（instance 为 null）。
        //    ⚠️ 变异 → 红：让 recordDisabled 无条件 `records[id] = rec`
        //    （即去掉 PluginLoader.recordDisabled 里的"同 id 不同路径"守卫）。
        assertEquals(
            PluginState.STARTED,
            h.loader.status("dup")?.state,
            "被拒的安装不得把在册的先来者改成 DISABLED",
        )

        val second = FakePlugins.snapshot(h.loader, "dup")!!
        assertTrue(first.plugin() === second.plugin(), "先来的插件不得被顶掉")
        assertTrue(
            h.loader.unload("dup").succeeded,
            "先来的插件必须仍可被卸载——在册引用没丢",
        )
    }

    // ========================================================================
    // 4. ★ 卸载不变量（本任务最要紧的一条）
    // ========================================================================

    @Test
    fun `卸载被依赖的插件 → BLOCKED，且列出阻塞它的依赖方`() {
        val h = harness()
        h.fakePlugin(providerSpec(id = "provider"))
        h.fakePlugin(consumerSpec(id = "consumer"))
        h.loader.discoverAndStart()
        assertEquals(PluginState.STARTED, h.loader.status("consumer")?.state)

        val outcome = h.loader.unload("provider")

        // ⚠️ 变异 → 红：让 unload 跳过 blockedDependentsLocked 校验。
        //    那样卸载成功，本断言失败——而消费方脚下的实现被静默抽走，
        //    它的下一次能力调用才会炸，且现场已无从归因。
        assertTrue(outcome is Blocked, "被依赖者必须先于其后继卸载，实际=$outcome")
        val blockedOutcome = outcome as Blocked
        assertEquals(1, blockedOutcome.dependents.size)
        assertEquals("consumer", blockedOutcome.dependents.single().pluginId)
        assertTrue(
            blockedOutcome.status.reason!!.contains("consumer"),
            "原因必须列出依赖方：${blockedOutcome.status.reason}",
        )
    }

    @Test
    fun `卸载被拒后插件状态保持 STARTED——被拒的是操作，不是插件进入了新状态`() {
        val h = harness()
        h.fakePlugin(providerSpec(id = "provider"))
        h.fakePlugin(consumerSpec(id = "consumer"))
        h.loader.discoverAndStart()

        h.loader.unload("provider")

        // ⚠️ 变异 → 红：把"卸载被拒"实现成"把目标状态置为 BLOCKED"。
        //    那样一个正在正常服务的提供方会因为一次被拒的卸载请求而被误标为
        //    "依赖不满足"，运维据此会去查一个根本不存在的依赖问题。
        assertEquals(PluginState.STARTED, h.loader.status("provider")?.state)
        assertNotNull(h.loader.registry.lookup("cross-management"), "能力不得因被拒的卸载而摘除")
    }

    @Test
    fun `依赖方先卸载后，被依赖者即可卸载——逆拓扑序`() {
        val h = harness()
        h.fakePlugin(providerSpec(id = "provider"))
        h.fakePlugin(consumerSpec(id = "consumer"))
        h.loader.discoverAndStart()

        assertTrue(h.loader.unload("consumer").succeeded, "先卸依赖方应成功")
        val outcome = h.loader.unload("provider")

        // ⚠️ 变异 → 红：让 blockedDependentsLocked 只看"是否声明过依赖"
        //    而不看依赖方是否还活着。那样 consumer 已卸载后 provider 仍卸不掉，
        //    本断言失败——而"卸不掉"没有任何合法途径能解开。
        assertTrue(outcome.succeeded, "依赖方已卸载后，提供方应可卸载：${outcome.status}")
    }

    @Test
    fun `从未启动的声明依赖方不阻塞卸载——否则会造成死锁`() {
        val h = harness()
        h.fakePlugin(providerSpec(id = "provider"))
        // consumer 声明依赖但永远起不来（它依赖的能力由 provider 提供，
        // 但这里让它依赖一个**没人提供**的另一个能力，于是它停在 BLOCKED）。
        h.fakePlugin(
            FakePluginSpec(
                id = "stuck-consumer",
                requires = listOf("cross-management@1.x", "nobody-provides-this@1.x"),
            ),
        )
        h.loader.discoverAndStart()
        assertEquals(PluginState.BLOCKED, h.loader.status("stuck-consumer")?.state)

        val outcome = h.loader.unload("provider")

        // ⚠️ 变异 → 红：把 blockedDependentsLocked 里的 isLiveBlocker 过滤去掉
        //    （即"只要有声明依赖就阻塞"）。那样 provider 卸不掉，而 stuck-consumer
        //    正 BLOCKED 着、也卸不掉自己 → **两者都卸不掉**，系统进入死锁，
        //    且没有任何合法操作能解开。
        assertTrue(outcome.succeeded, "未启动的声明依赖方不得阻塞卸载：${outcome.status}")
    }

    @Test
    fun `★ 谎报 provides 的插件：依赖会被判为满足，但"查询拿不到实现"必须看得见`() {
        // ⚠️ 这是"两个视图互相矛盾"的现场：
        //    requires 满足按**名字**判定 ⇒ 消费方照样 STARTED；
        //    capabilities(Class) 按**实例**判定 ⇒ 拿到 null ⇒ 消费方于是静默降级，
        //    它会以为"这台设备不支持交叉"，而真因是**提供方没实现那个接口**。
        //    fake 插件模板生成的类只实现 Plugin，故它天然就是这种"谎报"形态。
        val h = harness()
        h.fakePlugin(providerSpec(id = "liar")) // 声明 provides=cross-management@1.0.0，但没实现 CrossService
        h.fakePlugin(consumerSpec(id = "consumer"))

        h.loader.discoverAndStart()

        // ① 按名字的视图：依赖被判定满足（消费方正常启动）
        assertEquals(PluginState.STARTED, h.loader.status("consumer")?.state)
        // ② 按实例的视图：查不到实现
        assertNull(
            h.loader.registry.lookupByType(com.oecm.plugin.CrossService::class.java),
            "实例没实现 CrossService ⇒ 类型查询必须是 null（这是原本就有的行为）",
        )
        // ③ ★ 不得静默：加载器要能给出可运维的诊断
        val diag = h.loader.capabilityDiagnostics()
        assertNotNull(diag, "有声明却查不到实现时，加载器必须能给出诊断（否则消费方只能静默降级）")
        assertTrue(diag!!.contains("liar"), "要点名声明方：$diag")
        assertTrue(diag.contains("cross-management@1.0.0"), "要写出声明的能力：$diag")
        assertTrue(diag.contains("处置"), "要给出处置建议：$diag")
        // ⚠️ 文本契约（不得含 markdown 记号）由 src/test 的 CapabilityRegistryTest 钉住：
        //    那段文本就来自 registry.describeDiagnostics()，两个 source set 共享同一实现。
        // ④ 端到端打印一段真实诊断（供报告与运维样例引用）
        println("[t57 诊断样例]\n$diag")
    }

    @Test
    fun `三层依赖链必须按逆拓扑序卸载`() {
        val h = harness()
        // A 提供 cap-a，B 依赖 cap-a 并提供 cap-b，C 依赖 cap-b。
        h.fakePlugin(FakePluginSpec(id = "chain-a", provides = listOf("cap-a@1.0.0")))
        h.fakePlugin(FakePluginSpec(id = "chain-b", provides = listOf("cap-b@1.0.0"), requires = listOf("cap-a@1.x")))
        h.fakePlugin(FakePluginSpec(id = "chain-c", requires = listOf("cap-b@1.x")))

        val started = h.loader.discoverAndStart()
        assertEquals(listOf("chain-a", "chain-b", "chain-c"), started, "启动必须是正拓扑序")

        // 逆拓扑序：先 C，再 B，最后 A。
        assertTrue(h.loader.unload("chain-a") is Blocked, "A 被 B 依赖，不得先卸")
        assertTrue(h.loader.unload("chain-b") is Blocked, "B 被 C 依赖，不得先卸")
        assertTrue(h.loader.unload("chain-c").succeeded)
        assertTrue(h.loader.unload("chain-b").succeeded)
        assertTrue(h.loader.unload("chain-a").succeeded)
    }

    @Test
    fun `reload 走完全相同的依赖校验——升级不是绕过依赖的通道`() {
        val h = harness()
        val providerJar = h.fakePlugin(providerSpec(id = "provider"))
        h.fakePlugin(consumerSpec(id = "consumer"))
        h.loader.discoverAndStart()
        val providerSnap = FakePlugins.snapshot(h.loader, "provider")!!

        val outcome = h.loader.reload("provider", providerJar)

        // ⚠️ 变异 → 红：让 reload 跳过依赖校验（最自然的写法是
        //    "reload 只是替换 jar，卸载是它自己的事"）。
        //    那样重载成功，本断言失败——而 §6.2 明说 reload 走**完全相同**的校验：
        //    不因"只是升级"而放宽。若不校验，运维不需要任何特殊权限，
        //    反复 reload 就能把一条依赖链拆掉。
        assertTrue(outcome is Blocked, "重载被依赖的插件也必须 BLOCKED，实际=$outcome")

        // 且**什么都不能发生**：旧实例连 onStop 都不该被调用。
        assertEquals(
            listOf("onLoad", "onStart"),
            providerSnap.listField("CALLS"),
            "被拒的重载不得触碰旧插件",
        )
        assertEquals(PluginState.STARTED, h.loader.status("provider")?.state)
        assertNotNull(h.loader.registry.lookup("cross-management"), "能力不得被摘除")
    }

    @Test
    fun `依赖方停掉之后 reload 才被允许`() {
        val h = harness()
        val providerJar = h.fakePlugin(providerSpec(id = "provider"))
        h.fakePlugin(consumerSpec(id = "consumer"))
        h.loader.discoverAndStart()

        assertTrue(h.loader.reload("provider", providerJar) is Blocked, "有活依赖方时必须被拒")

        // 卸载依赖方 → 重载应放行。
        assertTrue(h.loader.unload("consumer").succeeded)
        val outcome = h.loader.reload("provider", providerJar)

        // ⚠️ 变异 → 红：让 reload 的校验只看"是否有 DISABLED 的依赖方"等错误条件。
        assertTrue(outcome.succeeded, "依赖方已卸载后重载应成功：${outcome.status}")
        assertEquals(PluginState.STARTED, h.loader.status("provider")?.state)
    }

    @Test
    fun `stop 与 unload 共用同一套校验——不存在"只停不校依赖"的旁路`() {
        val h = harness()
        h.fakePlugin(providerSpec(id = "provider"))
        h.fakePlugin(consumerSpec(id = "consumer"))
        h.loader.discoverAndStart()

        val outcome = h.loader.stop("provider")

        // ⚠️ 变异 → 红：只给 unload 加校验而放过 stop。
        //    stop 会让能力从注册表摘掉，消费方随即查到 null——
        //    它与 unload 一样会"抽走脚下的实现"，只是不删文件、看起来无害。
        assertTrue(outcome is Blocked, "stop 也必须过依赖校验，实际=$outcome")
        assertEquals(PluginState.STARTED, h.loader.status("provider")?.state)
        assertNotNull(h.loader.registry.lookup("cross-management"))
    }

    /**
     * ★ 关于"没有 force 路径"的结构断言。
     *
     * ⚠️⚠️ 这条断言的价值在于它**检查 API 形状**，而不是行为：
     *    §6.2 定稿"不提供 force 绕过路径"。行为测试只能证明"当前没有被绕过"，
     *    而结构断言能证明"**没有可绕过的入口**"——包括 `force: Boolean = false`
     *    这种"看起来无害"的默认参数（它的代价只是多敲几个字符，
     *    与显式传 true 在效果上完全一样）。
     *
     * ⚠️ 变异 → 红：给 unload/reload/stop 任意一个加上 `force: Boolean = false`
     *    参数，本断言立刻失败。
     */
    @Test
    fun `卸载与重载的公开 API 上不存在任何绕过依赖校验的参数`() {
        val loaderClass = PluginLoader::class.java
        val forbiddenNames = setOf("force", "forced", "ignoreDependencies", "skipDependencyCheck", "options")
        // ★ 真正的判据：卸载/重载只应该有"指认目标"的参数，类型仅限 String / Path。
        // 任何"放宽意图"的载体都必须**新加一个参数或改一个参数类型**才能传进来，
        // 故这条形状断言能覆盖所有绕过入口（含带默认值的那些）。
        val allowedTypes = setOf(String::class.java, java.nio.file.Path::class.java)

        loaderClass.methods
            .filter { it.name in setOf("unload", "reload", "stop") }
            .forEach { method ->
                // ---- 判据 A：参数个数不超过"只指认目标"所需 ----
                val maxArity = if (method.name == "reload") 2 else 1 // reload 多一个替换 jar
                assertTrue(
                    method.parameterCount <= maxArity,
                    "§6.2 定稿：不提供 force 绕过路径。${method.name} 有 " +
                        "${method.parameterCount} 个参数（上限 $maxArity）——" +
                        "多出来的那个就是绕过入口。实际签名：${method.toGenericString()}",
                )
                // ---- 判据 B：参数类型必须是 String / Path，且不得为 Boolean ----
                method.parameterTypes.forEach { t ->
                    assertTrue(
                        t in allowedTypes,
                        "${method.name} 出现了 ${t.name} 类型的参数——它不指认目标，" +
                            "唯一用途就是携带'放宽校验'的意图。",
                    )
                    assertFalse(
                        t == java.lang.Boolean.TYPE || t == java.lang.Boolean::class.java,
                        "${method.name} 的参数类型里出现了 Boolean —— 它唯一的用途就是开关校验。",
                    )
                }
                // ---- 判据 C：形参名黑名单 ----
                // ⚠️ 仅为纵深防御，**它本身抓不住任何东西**：Kotlin 编译默认不写
                //    MethodParameters 属性，故 parameter.name 恒为 "arg0"，黑名单永远不命中。
                //    这条空洞是变异验证发现的——把 unload 改成
                //    `unload(id: String, ignoreDependencies: String? = null)`（非 Boolean，
                //    绕过判据 B 的类型检查），本用例在补上判据 A 之前**照常绿**。
                //    真正的牙齿是判据 A/B；C 只在未来有人开了 -java-parameters 时才生效。
                method.parameters.filter { it.isNamePresent }.forEach { p ->
                    assertFalse(
                        p.name.lowercase() in forbiddenNames,
                        "§6.2 定稿：不提供 force 绕过路径，但 ${method.name} 上有参数 '${p.name}'。",
                    )
                }
            }
    }

    @Test
    fun `卸载不存在的插件返回 NotFound 而不是抛异常`() {
        val h = harness()
        val outcome = h.loader.unload("nope")
        assertTrue(outcome is NotFound)
        assertTrue((outcome as NotFound).reason.contains("nope"))
    }

    // ========================================================================
    // 5. 受管资源回收（§6.3 泄漏防线）
    // ========================================================================

    @Test
    fun `onStop 后核心强制回收 executor 与周期任务——插件自己没关也一样`() {
        val h = harness()
        h.fakePlugin(simpleSpec(id = "leaker"))
        h.loader.discoverAndStart()

        val snap = FakePlugins.snapshot(h.loader, "leaker")!!
        // 卸载前：资源已登记，且执行器可以接受提交。
        assertTrue(h.loader.managedResourceKinds("leaker").contains("executor"))
        assertFalse(snap.callBoolean("submissionRejected"), "卸载前执行器应可用")

        h.loader.unload("leaker")

        // ⚠️ 变异 → 红：把 ManagedResourceTable.releaseAll 里的回收循环去掉
        //    （或只回收叶子句柄、漏掉 executor）。
        //    假插件**故意不自己关**任何东西——它扮演的正是 §6.3 要防的那种
        //    "不自觉的插件作者"。这条断言证明回收是核心强制的，而不是靠插件自觉。
        assertEquals(0, h.loader.totalManagedResources(), "onStop 后不得残留登记")
        assertTrue(
            snap.callBoolean("submissionRejected"),
            "受管执行器必须已被核心关闭（插件无法自行 shutdown，只能由核心回收）",
        )
        assertEquals(1, snap.intField("ON_STOP_COUNT"))
    }

    @Test
    fun `onStop 抛异常的插件，核心仍然完成回收`() {
        val h = harness()
        h.fakePlugin(simpleSpec(id = "bad-stop").copy(failOnStop = true))
        h.loader.discoverAndStart()
        val snap = FakePlugins.snapshot(h.loader, "bad-stop")!!

        val outcome = h.loader.unload("bad-stop")

        // ⚠️ 变异 → 红：把 stopLocked 里 onStop 的 catch 改成"抛出/提前 return"，
        //    即让 onStop 的失败阻断后续回收。那样资源残留，本断言失败。
        //    这条正是"核心强制回收"与"靠插件自觉"的分水岭：
        //    回收不由插件回调的成功与否决定。
        assertTrue(outcome.succeeded, "onStop 抛异常不应挡住卸载：${outcome.status}")
        assertEquals(0, h.loader.totalManagedResources(), "即便 onStop 失败也必须回收干净")
        assertEquals(1, snap.intField("ON_STOP_COUNT"))
        assertEquals(
            listOf("onLoad", "onStart", "onStop", "onUnload"),
            snap.listField("CALLS"),
            "onStop 失败也必须继续走 onUnload",
        )
    }

    @Test
    fun `多个插件的资源按归属分别回收——卸载一个不影响另一个`() {
        val h = harness()
        h.fakePlugin(simpleSpec(id = "one"))
        h.fakePlugin(simpleSpec(id = "two"))
        h.loader.discoverAndStart()
        val snapTwo = FakePlugins.snapshot(h.loader, "two")!!

        h.loader.unload("one")

        // ⚠️ 变异 → 红：把 releaseAll 的按 pluginId 过滤去掉（"一次全关"）。
        //    那样 two 的执行器一起被关，本断言失败。
        assertFalse(snapTwo.callBoolean("submissionRejected"), "另一个插件的资源不得被牵连")
        assertEquals(PluginState.STARTED, h.loader.status("two")?.state)
        assertTrue(h.loader.managedResourceKinds("two").isNotEmpty())
    }

    @Test
    fun `shutdown 回收全部插件的全部资源`() {
        val h = harness()
        h.fakePlugin(simpleSpec(id = "one"))
        h.fakePlugin(simpleSpec(id = "two"))
        h.loader.discoverAndStart()
        val snapOne = FakePlugins.snapshot(h.loader, "one")!!

        // ⚠️⚠️ 【为什么探针换成"核心侧对象句柄"，而不是问插件自己】
        //    shutdown 关闭插件自己的 URLClassLoader，之后**不能再调插件类的方法**：
        //    `submissionRejected()` 的方法体里 new 的匿名 Runnable（PluginClass$2）
        //    属于插件的 ClassLoader，若此前从未被加载过，这次调用会现场去加载它 →
        //    NoClassDefFoundError（这正是本用例先前失败的原因）。
        //    而这里拿到的是**核心侧**的受管执行器（接口在 plugin-api、实现在 plugin-loader），
        //    它的类与插件 ClassLoader 的关闭无关，故"提交被拒绝"仍可观测。
        //    这顺带印证 §6.3 的一条设计事实：插件卸载后核心无法再内省它，
        //    "资源是否被回收"的断言只能落在核心侧。
        val executor = snapOne.managedExecutor()
        assertTrue(submitsSuccessfully(executor), "前提：shutdown 前执行器应可用")

        h.loader.shutdown()

        assertEquals(0, h.loader.totalManagedResources())
        assertFalse(submitsSuccessfully(executor), "受管执行器必须已被核心关闭（提交应被拒）")
        assertEquals(0, h.loader.registry.size(), "能力登记也必须清空")
        assertEquals(emptyList<String>(), h.loader.loadedIds(), "shutdown 后不得还有在册插件")

        // ⚠️ 变异 → 红：让 shutdown 只删 records / 清 registry 而**不**调
        //    resourceTable.releaseEverything()（"在册的都删了，资源自然也没了"）。
        //    那时 totalManagedResources() 非 0、执行器仍可提交 —— 本用例失败。
    }

    /** 该受管执行器此刻还能否成功提交任务（提交被拒 = 已被核心回收）。 */
    private fun submitsSuccessfully(executor: com.oecm.plugin.ManagedExecutor): Boolean =
        try {
            executor.submit(Runnable { })
            true
        } catch (_: RuntimeException) {
            false
        }

    // ========================================================================
    // 6. 配置命名空间与审计主体化（§6.3 / §9.1）
    // ========================================================================

    @Test
    fun `插件配置按独立命名空间隔离——A 读不到 B 的配置`() {
        val h =
            harness(
                config =
                    mapOf(
                        "plugin.alpha.token" to "A 的值",
                        "plugin.beta.token" to "B 的值",
                    ),
            )
        h.fakePlugin(simpleSpec(id = "alpha"))
        h.fakePlugin(simpleSpec(id = "beta"))
        h.loader.discoverAndStart()

        val alphaCtx =
            FakePlugins.snapshot(h.loader, "alpha")!!.let { snap ->
                // ⚠️ 从**插件那一份** CoreContext 读，而不是另造一个 PluginContext。
                //    后者测的是"我构造的隔离类"，而不是"加载器真的给了隔离类"——
                //    而真实失效模式恰恰是加载器忘了用 NamespacedPluginConfig。
                snap.context()
            }

        assertEquals("A 的值", alphaCtx.config.get("token"))
        assertNull(alphaCtx.config.get("plugin.beta.token"), "不得经短键读到别人的配置")
        assertEquals(setOf("token"), alphaCtx.config.keys(), "keys() 只应返回本命名空间的短键")
    }

    @Test
    fun `审计由核心补全主体——插件无法用自填字段顶掉它`() {
        // ⚠️ 这条直接测纯函数：它是"核心写的主体能否被插件覆盖"的唯一实现点，
        //    而这类错误**不会报错**（审计里出现两行主体字段，人眼很难发现）。
        val forged =
            AuditEvent(
                action = "cross.add",
                result = "ok",
                detail =
                    mapOf(
                        "subject.plugin" to "冒充的插件",
                        "subject.pluginId" to "另一个冒充",
                        "who" to "人",
                        "device" to "OXC-1",
                    ),
            )

        val result = subjectivizeAudit(forged, "real-plugin")

        // ⚠️ 变异 → 红：把 subjectivizeAudit 改成"保留插件自填字段、核心后写"，
        //    或只覆盖同名键而不剔除近似键。本断言失败。
        assertEquals("real-plugin", result.detail["subject.plugin"], "核心写的主体必须赢")
        assertNull(result.detail["subject.pluginId"], "近似键必须被剔除，否则审计读者会误读")
        assertNull(result.detail["who"], "近似键必须被剔除")
        assertEquals("OXC-1", result.detail["device"], "非主体字段应原样保留")
    }

    @Test
    fun `插件经 CoreContext 提交的审计带上了核心补全的主体`() {
        val h = harness()
        h.fakePlugin(simpleSpec(id = "auditor"))
        h.loader.discoverAndStart()

        val sink = h.services.audit as InMemoryAuditSink
        val fakeStart = sink.snapshot().singleOrNull { it.action == "fake.start" }

        // ⚠️ 变异 → 红：把 PluginContext.audit 从 ScopedAuditSink 换成 services.audit。
        //    那样这条审计没有主体字段，本断言失败——
        //    而 §9.1 的 who 必须有发起方身份，不能只有设备侧会话。
        assertNotNull(fakeStart, "插件提交的审计应落在核心的 sink 上")
        assertEquals("auditor", fakeStart!!.detail["subject.plugin"])
        assertFalse(fakeStart.detail.containsKey("who"))
    }

    // ========================================================================
    // 7. 目录监听（§6.3 WatchService）
    // ========================================================================

    @Test
    fun `WatchService 监听到新增 jar 后自动装载并启动`() {
        val h = harness()
        // 先在目录外编译好，再投放 —— 模拟运维拷入一个 jar。
        val jar = h.buildOnly(simpleSpec(id = "hot"))

        val watcher = PluginsDirectoryWatcher(h.loader, debounceMillis = 50)
        try {
            watcher.start()
            Files.copy(jar, h.pluginsDir.resolve(jar.fileName))

            FakePlugins.awaitTrue(8000, "热装入的插件应自动启动") {
                h.loader.status("hot")?.state == PluginState.STARTED
            }

            // ⚠️ 变异 → 红：不调用 watcher.start()（即去掉 WatchService 的接线），
            //    或让 handlePresent 只 install 不 reconcile。本断言超时失败。
            assertTrue(watcher.observedActions().any { it.kind == ActionKind.INSTALL })
        } finally {
            watcher.close()
        }
    }

    @Test
    fun `WatchService 监听到 jar 被删除后自动卸载`() {
        val h = harness()
        val jar = h.fakePlugin(simpleSpec(id = "goner"))
        h.loader.discoverAndStart()
        val snap = FakePlugins.snapshot(h.loader, "goner")!!

        val watcher = PluginsDirectoryWatcher(h.loader, debounceMillis = 50)
        try {
            watcher.start()
            Files.delete(jar)

            FakePlugins.awaitTrue(8000, "删除 jar 后应自动卸载") {
                h.loader.status("goner") == null
            }
            assertEquals(1, snap.intField("ON_STOP_COUNT"))
            assertEquals(0, h.loader.totalManagedResources())
        } finally {
            watcher.close()
        }
    }

    @Test
    fun `WatchService 监听到 jar 被替换后重载（而不是静默无操作）`() {
        val h = harness()
        val jar = h.fakePlugin(simpleSpec(id = "swapped"))
        h.loader.discoverAndStart()
        val oldSnap = FakePlugins.snapshot(h.loader, "swapped")!!

        val watcher = PluginsDirectoryWatcher(h.loader, debounceMillis = 50)
        try {
            watcher.start()
            // 覆盖同一个路径（就地升级）。
            val rebuilt = h.buildOnly(simpleSpec(id = "swapped"))
            Files.delete(jar)
            Files.copy(rebuilt, jar)

            FakePlugins.awaitTrue(8000, "覆盖 jar 后应产生新实例") {
                val snap = FakePlugins.snapshot(h.loader, "swapped")
                snap != null && snap.plugin() !== oldSnap.plugin()
            }
        } finally {
            watcher.close()
        }
    }
}
