/*
 * OECM — plugin-loader (test)
 * 能力注册表的查询语义与**诊断**：两种"查不到"必须可区分
 *
 * ============================================================================
 * 【钉住什么】
 *  `capabilities(Class)` 查询返回 null 有**两种**来源，而它们处置完全不同：
 *    a) 没有任何插件登记过能力 —— 正常（§6.2：不支持交叉的设备不注册该能力）；
 *    b) 有插件登记了，但它的实例不是被查询的类型 —— **配置/实现错误**。
 *
 *  而"依赖是否满足"走的是**按名字**的视图 ⇒ 谎报 provides 的插件会让消费方
 *  "依赖判为满足、查询拿到 null"，于是消费方**静默降级**
 *  （以为"这台设备不支持交叉"，真因是"提供方没实现那个接口"）。
 *
 *  ⚠️ 修法是**让 (b) 可被看见**（记诊断），而**不是**改掉 (a) 的返回契约：
 *     §6.2 明确要求"无提供方 ⇒ null，调用方决定降级"，且有既有用例钉着。
 * ============================================================================
 */
package com.oecm.plugin.loader

import com.oecm.plugin.Capability
import com.oecm.plugin.Plugin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CapabilityRegistryTest {
    /** 测试用能力接口（注册表对类型是**泛化**的：不关心它是不是 plugin-api 里的接口）。 */
    private interface FakeCapability

    /** 真正实现了能力接口的提供方 ⇒ 类型查询能命中。 */
    private class HonestProvider : FakeCapability

    /** 只实现插件基接口的提供方 ⇒ 任何类型查询都命中不了（"谎报 provides"的形态）。 */
    private class LiarProvider : Plugin {
        override val descriptor = com.oecm.plugin.PluginDescriptor(id = "liar", spiVersion = "1.0.0")

        override fun onLoad(context: com.oecm.plugin.CoreContext) = Unit

        override fun onStart() = Unit

        override fun onStop() = Unit

        override fun onUnload() = Unit
    }

    private fun cap(
        name: String = "cross-management",
        version: String = "1.0.0",
    ) = Capability(name, version)

    // ========================================================================
    // 一、三条一组：无提供方 / 匹配 / 不匹配
    // ========================================================================

    @Test
    fun `正常路径一：无任何提供方 ⇒ 查询返回 null，且不产生诊断`() {
        val registry = CapabilityRegistry()

        assertNull(registry.lookupByType(FakeCapability::class.java), "无提供方 ⇒ null（§6.2 定稿语义）")
        // ⚠️ 反向对照的关键：一个提供方都没有时**不是缺陷**，不许记诊断——
        //    否则真信号会被"设备不支持该能力"的正常降级淹没。
        assertTrue(registry.queryMisses().isEmpty(), "§6.2 的正常路径不得被记成可疑")
        assertNull(registry.describeDiagnostics(), "没有可疑之处就不该有诊断文本")
        assertTrue(registry.declarationsThatCannotBeHonored().isEmpty())
    }

    @Test
    fun `正常路径二：有提供方且类型匹配 ⇒ 拿到实例，且无诊断`() {
        val registry = CapabilityRegistry()
        val provider = HonestProvider()
        registry.register(cap(), "honest", provider)

        val got = registry.lookupByType(FakeCapability::class.java)
        assertEquals(provider, got, "类型匹配时必须把同一个实例交出去")
        assertTrue(registry.queryMisses().isEmpty())
        assertNull(registry.describeDiagnostics())
        assertTrue(registry.declarationsThatCannotBeHonored().isEmpty(), "真的实现了接口 ⇒ 不得报")
    }

    @Test
    fun `★ 有登记但实例类型不匹配 ⇒ 返回 null 但不得静默：记下可运维的诊断`() {
        val registry = CapabilityRegistry()
        val liar = LiarProvider()
        registry.register(cap(), "liar", liar)

        // ① 返回值契约**不变**：查不到就是 null（消费方据此降级，§6.2）
        assertNull(registry.lookupByType(FakeCapability::class.java), "类型不匹配 ⇒ 仍然是 null")
        // ② 但"有人声明了却查不到"这件事必须留下痕迹
        val misses = registry.queryMisses()
        assertEquals(1, misses.size, "有登记却类型不匹配时必须记一条诊断：$misses")
        assertEquals(FakeCapability::class.java.name, misses.single().requestedType)
        assertEquals(listOf("liar"), misses.single().candidates.map { it.pluginId })
        // ③ 而且不必等到有人查询就能发现（注册期即可判定）
        assertEquals(
            listOf("liar"),
            registry.declarationsThatCannotBeHonored().map { it.pluginId },
            "实例没实现任何能力接口 ⇒ 这条声明不可能被兑现，注册期就该看得出来",
        )
    }

    // ========================================================================
    // 二、诊断文本：要能回答"谁/声明了什么/实际是什么/期望什么/怎么办"
    // ========================================================================

    @Test
    fun `★ 诊断文本要素齐全，且是面向运维的纯文本`() {
        val registry = CapabilityRegistry()
        registry.register(cap("cross-management", "1.2.0"), "liar-plugin", LiarProvider())
        registry.lookupByType(FakeCapability::class.java)

        val text = registry.describeDiagnostics()
        assertNotNull(text, "有谎报声明时必须给出诊断文本")
        // 谁登记了 / 声明了什么
        assertTrue(text!!.contains("liar-plugin"), "要点名插件：$text")
        assertTrue(text.contains("cross-management@1.2.0"), "要写出声明的能力：$text")
        // 实际是什么 / 期望什么
        assertTrue(text.contains("LiarProvider"), "要写出实际实例类型：$text")
        assertTrue(text.contains("没有任何能力接口") || text.contains("未实现任何能力接口"), text)
        assertTrue(text.contains(FakeCapability::class.java.name), "要写出被查询的期望类型：$text")
        // 后果与处置（否则运维不知道该做什么）
        assertTrue(text.contains("静默") || text.contains("降级"), "要点明后果：$text")
        assertTrue(text.contains("处置"), "要给出处置建议：$text")
        // 面向运维的文本契约：纯文本，不得含 markdown 记号（t40 的教训）
        PlainText.assertPlain("能力诊断文本", text)
    }

    // ========================================================================
    // 三、硬约束的反向对照：不许引入"类型名 → 注册项"的索引
    // ========================================================================

    @Test
    fun `★ 同一接口的两个提供方（不同能力名）仍然按实例判定并报歧义，不得静默挑一个`() {
        val registry = CapabilityRegistry()
        registry.register(cap("cap-a"), "plugin-a", HonestProvider())
        registry.register(cap("cap-b"), "plugin-b", HonestProvider())

        // ⚠️ 若按"类型名 → 注册项"建索引，后注册的会静默顶掉先注册的，
        //    这里就会返回一个**碰运气挑中的**提供方（类注释里论证过的失效模式）。
        val e =
            assertThrows(AmbiguousCapabilityQueryException::class.java) {
                registry.lookupByType(FakeCapability::class.java)
            }
        assertTrue(e.message!!.contains("cap-a") && e.message!!.contains("cap-b"), e.message!!)
    }
}
