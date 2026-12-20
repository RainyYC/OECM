/*
 * OECM — plugin-checkitem (test)
 * 热插拔接线：SPI 声明 / 清单 / 生命周期 / 依赖卫生（§6.2 / §6.3 / §15）
 *
 * ============================================================================
 * 【这组断言防的是"装了但没反应"】
 *
 * 插件化最容易出的错不是逻辑写错，而是**接线写错**，且它们的失败方式出奇地安静：
 *
 *   - `META-INF/services/...` 里类名写错 → ServiceLoader 发现不到任何实现，
 *     加载器报的是"这个 jar 里没有插件"，没有任何栈指向那个字符串。
 *   - `META-INF/oecm-plugin.properties` 与代码里的 descriptor 不一致 →
 *     加载器按清单规划、运行时按实例校验，症状是"装配计划与实际不符"。
 *   - 依赖了 plugin-api 之外的模块 → 插件在别人的类加载器里被重新加载一份 SPI 接口，
 *     ServiceLoader 静默发现不到任何实现（plugin-api 的 [Spi] 注释里记着这个坑）。
 *   - 生命周期顺序错误（onStop 在半启动态抛异常）→ 一次失败的启动留下无法回收的残留。
 *
 * 故本文件逐条把"接线"变成可断言的证据，而不是靠读代码相信。
 * ============================================================================
 */
package com.oecm.checkitem

import com.oecm.plugin.Capability
import com.oecm.plugin.CapabilityRequirement
import com.oecm.plugin.CheckContext
import com.oecm.plugin.ManagedSession
import com.oecm.plugin.Plugin
import com.oecm.plugin.Reply
import com.oecm.plugin.Rpc
import com.oecm.southbound.model.CheckStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.File
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Properties
import java.util.ServiceLoader
import java.util.concurrent.atomic.AtomicInteger

class PluginWiringTest {
    // ========================================================================
    // SPI 声明（写错 = 热插拔彻底失效，且没有报错）
    // ========================================================================

    @Test
    @DisplayName("★ §6.3 ServiceLoader 能在【运行时】发现本插件（这是'可热插拔'的定义）")
    fun serviceLoaderDiscoversThePlugin() {
        val discovered = ServiceLoader.load(Plugin::class.java).toList()

        assertTrue(
            discovered.any { it is InputPowerCheckItem },
            "ServiceLoader 未发现 ${InputPowerCheckItem::class.java.name}：" +
                "META-INF/services/com.oecm.plugin.Plugin 写错时，失败的形态正是'装了但没反应'。" +
                "实际发现：${discovered.map { it::class.java.name }}",
        )

        // 发现出来的实例必须就是描述符声明的那个插件（id/能力一致）
        val item = discovered.filterIsInstance<InputPowerCheckItem>().single()
        assertEquals(CheckItemSpec.DESCRIPTOR, item.descriptor)
        assertEquals(CheckItemSpec.CHECK_ID, item.id)
    }

    @Test
    @DisplayName("★ SPI 声明文件的内容就是实现类全限定名（逐字），且非空")
    fun serviceFileDeclaresExactlyOurClass() {
        val text = classpathText("META-INF/services/com.oecm.plugin.Plugin")
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }

        assertEquals(
            listOf(InputPowerCheckItem::class.java.name),
            lines,
            "SPI 声明必须是实现类的全限定名（每行一个，允许 # 注释）",
        )
        assertFalse(text.isBlank(), "SPI 声明文件不得为空")
    }

    // ========================================================================
    // 清单（加载器在【不解类】的前提下读它）
    // ========================================================================

    @Test
    @DisplayName("★ META-INF/oecm-plugin.properties 必须存在，且与代码里的描述符逐字一致")
    fun manifestAgreesWithCodeDescriptor() {
        val props = loadProperties("META-INF/oecm-plugin.properties")
        val d = CheckItemSpec.DESCRIPTOR

        assertEquals(d.id, props.getProperty("id"), "清单 id 与代码 descriptor.id 不一致")
        assertEquals(d.spiVersion, props.getProperty("spiVersion"), "清单 spiVersion 与代码不一致")

        val provides =
            props
                .getProperty("provides")
                .orEmpty()
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { Capability.parseOrNull(it) ?: error("provides 项无法解析：'$it'") }
        assertEquals(d.provides, provides, "清单 provides 与代码不一致：加载器会按清单规划，运行期按实例校验")

        val requires =
            props
                .getProperty("requires")
                .orEmpty()
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { CapabilityRequirement.parseOrNull(it) ?: error("requires 项无法解析：'$it'") }
        assertEquals(d.requires, requires, "清单 requires 与代码不一致")
        assertTrue(requires.isEmpty(), "本插件不依赖任何能力（§15 红线 1：输入来自注入的 snapshot）")
    }

    @Test
    @DisplayName("§6.2 描述符自洽：id / spiVersion / provides 合法，且不依赖任何能力")
    fun descriptorIsWellFormed() {
        val d = CheckItemSpec.DESCRIPTOR

        assertEquals("plugin-checkitem", d.id)
        assertEquals("1.0.0", d.spiVersion, "spiVersion 是【SPI 版本】而不是产品版本（§6.2）")
        assertEquals(listOf(CheckItemSpec.CAPABILITY), d.provides)
        assertEquals("check-item.input-power", CheckItemSpec.CAPABILITY.name)
        assertEquals(emptyList<CapabilityRequirement>(), d.requires)
    }

    // ========================================================================
    // 依赖卫生（§6.2：插件只应依赖稳定 SPI 这一小块）
    // ========================================================================

    @Test
    @DisplayName("★ §6.2 构建脚本里只有 plugin-api 这一个 project 依赖（不得依赖任何实现模块）")
    fun buildScriptDependsOnlyOnPluginApi() {
        val buildFile = File("build.gradle.kts")
        assertTrue(
            buildFile.isFile,
            "找不到 ${buildFile.absolutePath}：本断言依赖 Gradle 以【模块目录】为测试工作目录",
        )
        val text = buildFile.readText()
        val projectDeps =
            Regex("""project\("([^"]+)"\)""")
                .findAll(text)
                .map { it.groupValues[1] }
                .toSet()

        assertEquals(
            setOf(":plugin-api"),
            projectDeps,
            "插件只允许依赖 plugin-api（§6.2）。current=$projectDeps。" +
                "依赖实现模块（host/session/plugin-loader/southbound）会让插件在别人的类加载器里" +
                "被重新加载一份 SPI 接口，ServiceLoader 静默发现不到实现。",
        )
    }

    @Test
    @DisplayName("★ §15 红线 1 在【结构上】成立：插件与判定器没有任何'能发 RPC'的成员")
    fun pluginHasNoDeviceAccessSurface() {
        assertNoDeviceAccess(InputPowerCheckItem::class.java)
        assertNoDeviceAccess(InputPowerJudge::class.java)
        assertNoDeviceAccess(CheckConfig::class.java)

        // CheckContext 本身也不给发送能力（plugin-api 已钉住；此处再钉一次"本插件不绕过它"）
        val ctxMethods = CheckContext::class.java.declaredMethods.map { it.name.lowercase() }
        assertTrue(
            ctxMethods.none { it.contains("rpc") || it.contains("send") || it.contains("session") },
            "CheckContext 疑似提供了取数能力：$ctxMethods",
        )
    }

    // ========================================================================
    // 生命周期（§6.3）
    // ========================================================================

    @Test
    @DisplayName("★ onStop 必须能在【半启动】状态被调用（否则失败的启动会留下无法回收的残留）")
    fun onStopWorksInHalfStartedStates() {
        // (a) 完全未装载
        val fresh = InputPowerCheckItem()
        fresh.onStop()
        assertEquals(InputPowerCheckItem.Lifecycle.STOPPED, fresh.currentLifecycle)

        // (b) 只 onLoad、onStart 从未调用
        val loadedOnly = InputPowerCheckItem()
        val ctx = FakeCoreContext()
        loadedOnly.onLoad(ctx)
        loadedOnly.onStop()
        assertEquals(InputPowerCheckItem.Lifecycle.STOPPED, loadedOnly.currentLifecycle)
        assertTrue(
            ctx.auditEvents.any { it.action == CheckItemSpec.AUDIT_ACTION_STOP },
            "有上下文时必须留下停止审计（半启动也要可追踪）：${ctx.auditEvents}",
        )

        // (c) 正常启动后停止
        val normal = InputPowerCheckItem()
        val ctx2 = FakeCoreContext()
        normal.onLoad(ctx2)
        normal.onStart()
        normal.onStop()
        assertEquals(InputPowerCheckItem.Lifecycle.STOPPED, normal.currentLifecycle)

        // 重复 onStop 必须幂等（卸载请求重试是常态）
        normal.onStop()
        assertEquals(InputPowerCheckItem.Lifecycle.STOPPED, normal.currentLifecycle)
    }

    @Test
    @DisplayName("§6.3 onStart 早于 onLoad → 显式失败（不静默降级）")
    fun onStartBeforeOnLoadFails() {
        val ex = assertThrows(IllegalStateException::class.java) { InputPowerCheckItem().onStart() }
        assertTrue(ex.message!!.contains("onLoad"), ex.message!!)
    }

    @Test
    @DisplayName("★ 未 STARTED 不得执行检查：onStop 之后（或从未启动）跑 = 生命周期被绕过")
    fun runRequiresStartedState() {
        val snapshot = Fx.snapshot(ports = listOf(Fx.dark("PORT-1-1-1")))
        val ctx = FakeCheckContext(snapshot, Cfg.check3())

        val neverLoaded = InputPowerCheckItem()
        val e1 =
            assertThrows(IllegalStateException::class.java) {
                kotlinx.coroutines.runBlocking { neverLoaded.run(ctx) }
            }
        assertTrue(e1.message!!.contains("STARTED"), e1.message!!)

        val stopped = InputPowerCheckItem()
        stopped.onLoad(FakeCoreContext())
        stopped.onStart()
        stopped.onStop()
        val e2 =
            assertThrows(IllegalStateException::class.java) {
                kotlinx.coroutines.runBlocking { stopped.run(ctx) }
            }
        assertTrue(e2.message!!.contains("onStop") || e2.message!!.contains("STOPPED"), e2.message!!)
    }

    @Test
    @DisplayName("§6.3 onUnload 之后不得留下指向插件的引用（反射扫描字段，不是靠读代码相信）")
    fun onUnloadLeavesNoContextReference() {
        val item = InputPowerCheckItem()
        val ctx = FakeCoreContext()
        item.onLoad(ctx)
        item.onStart()
        item.onStop()
        item.onUnload()

        assertEquals(InputPowerCheckItem.Lifecycle.UNLOADED, item.currentLifecycle)

        val leftoverReferences =
            item::class.java.declaredFields.mapNotNull { f ->
                f.isAccessible = true
                val v = f.get(item)
                if (v is com.oecm.plugin.CoreContext) "${f.name}=${v::class.java.name}" else null
            }
        assertTrue(
            leftoverReferences.isEmpty(),
            "onUnload 后仍持有 CoreContext 引用 → ClassLoader 无法回收（§6.3）：$leftoverReferences",
        )
    }

    @Test
    @DisplayName("★ 全生命周期不申请任何受管资源、不查能力（FakeCoreContext 会当场抛错）")
    fun lifecycleRequestsNoManagedResources() {
        val ctx = FakeCoreContext()
        val item = InputPowerCheckItem()
        item.onLoad(ctx)
        item.onStart()
        kotlinx.coroutines.runBlocking {
            item.run(FakeCheckContext(Fx.snapshot(ports = listOf(Fx.dark("PORT-1-1-1"))), Cfg.check3()))
        }
        item.onStop()
        item.onUnload()

        assertTrue(
            ctx.forbiddenCalls.isEmpty(),
            "本插件不得申请受管资源或查询能力（§6.3 的泄漏防线 + §15 红线 1）：${ctx.forbiddenCalls}",
        )
        assertEquals(
            listOf(CheckItemSpec.AUDIT_ACTION_START, CheckItemSpec.AUDIT_ACTION_STOP),
            ctx.auditEvents.map { it.action },
            "启动/停止各落一条审计（§9.1：插件只描述做了什么，who 由核心补全）",
        )
    }

    @Test
    @DisplayName("§15 建议间隔 ≥5min；可经插件私有配置覆盖（onLoad 只做准备，不申请资源）")
    fun intervalComesFromPrivateConfigOrSpec() {
        val default = InputPowerCheckItem()
        assertEquals(CheckItemSpec.INTERVAL, default.interval)
        assertTrue(default.interval.toMinutes() >= 5, "§15：建议 ≥5min，受 §4.8 全量 get 约束")

        val ctx = FakeCoreContext(pluginConfig = mapOf(InputPowerCheckItem.PRIVATE_KEY_INTERVAL_SECONDS to "600"))
        val configured = InputPowerCheckItem()
        configured.onLoad(ctx)
        configured.onStart()
        assertEquals(600L, configured.interval.seconds)
        val startEvent = ctx.auditEvents.single { it.action == CheckItemSpec.AUDIT_ACTION_START }
        assertEquals("600", startEvent.detail["intervalSeconds"], "生效值必须可审计（§14.4-7 的口径）")
        assertEquals("true", startEvent.detail["intervalFromConfig"])
    }

    @Test
    @DisplayName("插件私有配置非法 → onLoad 即拒绝（带着坏配置跑起来只会表现为'调度奇怪'）")
    fun invalidPrivateIntervalIsRejectedAtOnLoad() {
        val ctx = FakeCoreContext(pluginConfig = mapOf(InputPowerCheckItem.PRIVATE_KEY_INTERVAL_SECONDS to "abc"))
        val ex = assertThrows(CheckConfigException::class.java) { InputPowerCheckItem().onLoad(ctx) }
        assertTrue(ex.message!!.contains("interval_seconds"), ex.message!!)

        val zero = FakeCoreContext(pluginConfig = mapOf(InputPowerCheckItem.PRIVATE_KEY_INTERVAL_SECONDS to "0"))
        assertThrows(CheckConfigException::class.java) { InputPowerCheckItem().onLoad(zero) }
    }

    @Test
    @DisplayName("§6.3 reload：同一实例可重新 onLoad，且配置随之刷新（不留上一次的残留）")
    fun reloadRefreshesPrivateConfig() {
        val item = InputPowerCheckItem()
        item.onLoad(FakeCoreContext(pluginConfig = mapOf(InputPowerCheckItem.PRIVATE_KEY_INTERVAL_SECONDS to "600")))
        assertEquals(600L, item.interval.seconds)

        item.onUnload()
        item.onLoad(FakeCoreContext())
        assertEquals(CheckItemSpec.INTERVAL, item.interval, "重新装载后回到缺省值，不得沿用上一次的配置")
    }

    @Test
    @DisplayName("插件实例相互独立（不能有隐藏的静态状态：多实例会互相污染）")
    fun instancesAreIndependent() {
        val counter = AtomicInteger(0)
        val a = InputPowerCheckItem()
        val b = InputPowerCheckItem()
        a.onLoad(FakeCoreContext(pluginConfig = mapOf(InputPowerCheckItem.PRIVATE_KEY_INTERVAL_SECONDS to "600")))
        b.onLoad(FakeCoreContext())
        counter.incrementAndGet()

        assertEquals(600L, a.interval.seconds)
        assertEquals(CheckItemSpec.INTERVAL, b.interval, "另一个实例不得被影响（无静态可变状态）")
        assertEquals(1, counter.get())
    }

    @Test
    @DisplayName("检查项 id 与 §2 表格一致（'3' = TKP1OM256 输入光功率）")
    fun checkIdMatchesSection2() {
        assertEquals("3", CheckItemSpec.CHECK_ID)
        assertEquals(CheckItemSpec.CHECK_ID, InputPowerCheckItem().id)
    }

    @Test
    @DisplayName("§13.4 结果状态只用文档定义的枚举值（本插件不得自造状态）")
    fun statusesAreFromTheFrozenEnum() {
        val snapshot =
            Fx.snapshot(
                ports = listOf(Fx.dark("PORT-1-1-1"), Fx.lit("PORT-1-1-2", -10.0)),
                links = listOf(Fx.twoWay("PORT-1-1-1", "PORT-1-1-2")),
            )
        val seen = Fx.runCheck(snapshot, Cfg.check3()).map { it.status }.toSet()
        val allowed = CheckStatus.entries.toSet()
        assertTrue(allowed.containsAll(seen), "出现了 §13.4 之外的状态：${seen - allowed}")
        assertNull(
            seen.firstOrNull { it == CheckStatus.DISABLED },
            "DISABLED 是配置层对 enabled=false 的表达，不由插件自行产出",
        )
    }

    // ========================================================================
    // 工具
    // ========================================================================

    private fun classpathText(resource: String): String {
        val stream = javaClass.classLoader.getResourceAsStream(resource)
        assertNotNull(stream, "类路径上找不到资源 $resource（构建产物里缺它，热插拔/兼容性判定都会失效）")
        return stream!!.use { it.readBytes().toString(StandardCharsets.UTF_8) }
    }

    private fun loadProperties(resource: String): Properties {
        val stream = javaClass.classLoader.getResourceAsStream(resource)
        assertNotNull(stream, "类路径上找不到资源 $resource")
        return stream!!.use {
            Properties().apply { load(InputStreamReader(it, StandardCharsets.UTF_8)) }
        }
    }

    /** 设备访问面（Rpc / Reply / 会话 / 驱动）——本插件的成员里一个都不该出现。 */
    private val deviceAccessTypes =
        setOf(
            Rpc::class.java.name,
            Reply::class.java.name,
            ManagedSession::class.java.name,
            "com.oecm.plugin.DeviceDriver",
        )

    private fun assertNoDeviceAccess(cls: Class<*>) {
        val offenders = mutableListOf<String>()
        for (f in cls.declaredFields) {
            if (f.type.name in deviceAccessTypes) offenders += "字段 ${f.name}: ${f.type.name}"
        }
        for (m in cls.declaredMethods) {
            if (m.returnType.name in deviceAccessTypes) offenders += "方法 ${m.name} 返回 ${m.returnType.name}"
            m.parameterTypes
                .filter { it.name in deviceAccessTypes }
                .forEach { offenders += "方法 ${m.name} 参数 ${it.name}" }
        }
        assertTrue(
            offenders.isEmpty(),
            "${cls.name} 出现设备访问面（§15 红线 1：检查项不得自行发起 NETCONF 请求）：$offenders",
        )
    }
}
