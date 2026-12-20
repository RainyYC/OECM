/*
 * OECM — plugin-api (test)
 * `CheckItem.ruleKinds` 是 SPI 的**增量**扩展：默认空集，既有插件不受影响。
 *
 * ============================================================================
 * 【这一条声明为什么存在（与 [CheckItem.configKeys] 同形，只是另一份名字表）】
 *
 * 宿主的 §14.4-2 原先拿一份**写死的 §14.1 词汇表**做闭集校验。那意味着
 * "装一个带来新判据 kind 的插件要先改核心源码并重新发布核心"——
 * 而 §0 把"运行时插件热插拔（不重启）"列为唯一具有排除力的硬需求。
 * 改成「§14.1 已知集 ∪ 插件声明的集」之后，**默认值就是这条扩展的全部安全性**：
 *   未声明 ⇒ 只认 §14.1（行为与扩展前完全一致）。
 * 若哪天有人把默认值改成"抛异常"或"要求必须实现"，既有插件会在**运行时**
 * （而不是编译期）以最难查的方式失效——故这里逐条钉住。
 * ============================================================================
 */
package com.oecm.plugin

import com.oecm.southbound.model.DeviceSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Duration

class CheckItemRuleKindsTest {
    /** 完全按扩展前的写法实现的检查项：不覆写 `ruleKinds`。 */
    private class LegacyCheckItem : CheckItem {
        override val id: String = "1"
        override val interval: Duration = Duration.ofMinutes(5)
        override val descriptor: PluginDescriptor = PluginDescriptor("legacy", "1.0.0")

        override fun onLoad(ctx: CoreContext) = Unit

        override fun onStart() = Unit

        override fun onStop() = Unit

        override fun onUnload() = Unit

        override suspend fun run(ctx: CheckContext): Report = Report(id, emptyList())
    }

    private class DeclaringCheckItem : CheckItem by LegacyCheckItem() {
        override val id: String = "3"
        override val ruleKinds: Set<String> = setOf("power_by_fiber_presence", "not_equals")
    }

    @Test
    @DisplayName("★ 不覆写 ruleKinds 的既有实现 ⇒ 默认**空集**（扩展不破坏既有插件，也不抛异常）")
    fun `默认是空集`() {
        val item: CheckItem = LegacyCheckItem()
        assertEquals(emptySet<String>(), item.ruleKinds)
        // 空集是"未声明"的表达，不是"没有判据"的断言；宿主据此只认 §14.1 的已知集
        assertTrue(item.ruleKinds.isEmpty())
    }

    @Test
    @DisplayName("覆写后就是插件自己的声明（宿主按 checkId 取用，放行 §14.4-2）")
    fun `覆写生效`() {
        val item: CheckItem = DeclaringCheckItem()
        assertEquals(setOf("power_by_fiber_presence", "not_equals"), item.ruleKinds)
        assertEquals("3", item.id)
    }

    @Test
    @DisplayName("声明是只读属性（插件不能在运行期改口，否则宿主的校验会跟着变）")
    fun `声明不可变`() {
        val item = DeclaringCheckItem()
        val listed: Set<String> = item.ruleKinds
        assertEquals(listed, item.ruleKinds)
        // 运行一遍也不变（不是"跑完才知道用了什么 kind"的滞后信息）
        runBlocking { item.run(FakeCheckContext()) }
        assertEquals(listed, item.ruleKinds)
    }

    @Test
    @DisplayName("★ 声明只报**自己真的实现**的 kind（它不表达「§14.1 的那些我不认」）")
    fun `声明只报实现的 kind`() {
        // ⚠️ 本属性是正向白名单（"我实现这些"），**不是**否定式（"我只认这些"）：
        //    宿主把「§14.1 已知集 ∪ 各插件声明集」并起来放行，
        //    故声明不会让别的 kind 失效——这一点由 host 侧的对照用例钉住
        //    （"未知且未声明 ⇒ 报错" + "声明 ⇒ 放行"）。
        val item: CheckItem = DeclaringCheckItem()
        assertTrue("equals_when_idle" !in item.ruleKinds, "没实现它就不该声明它（否则宿主的校验会说谎）")
        assertEquals(2, item.ruleKinds.size)
    }

    private class FakeCheckContext : CheckContext {
        override val snapshot: DeviceSnapshot =
            DeviceSnapshot(
                deviceRef =
                    com.oecm.southbound.model
                        .DeviceRef("10.1.0.1"),
                takenAt = java.time.Instant.EPOCH,
                components = emptyList(),
                opticalPorts = emptyMap(),
                crossLinks = emptyList(),
                alarms = emptyList(),
            )
        override val config: CheckConfigView =
            object : CheckConfigView {
                override fun get(key: String): String? = null

                override fun getList(key: String): List<String> = emptyList()

                override fun raw(): Map<String, Any?> = emptyMap()
            }
        override val clock: java.time.Clock = java.time.Clock.systemUTC()
    }
}
