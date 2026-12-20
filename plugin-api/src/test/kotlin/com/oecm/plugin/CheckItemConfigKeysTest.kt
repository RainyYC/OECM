package com.oecm.plugin

import com.oecm.southbound.model.DeviceSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Duration

/**
 * `CheckItem.configKeys` 是 SPI 的**增量**扩展：默认空集，既有插件不受影响。
 *
 * ⚠️ 这条"默认值"本身就是契约的一部分：
 *    未声明 ⇒ 宿主退回自己的兜底集（过渡语义），行为与扩展前**完全一致**。
 *    若哪天有人把默认值改成"抛异常"或"要求必须实现"，既有插件会在
 *    **运行时**（而不是编译期）以最难查的方式失效——故这里钉住它。
 */
class CheckItemConfigKeysTest {
    /** 完全按扩展前的写法实现的检查项：不覆写 `configKeys`。 */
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
        override val configKeys: Set<String> = setOf("board_expectations", "expected_component_count")
    }

    @Test
    @DisplayName("★ 不覆写 configKeys 的既有实现 ⇒ 默认**空集**（扩展不破坏既有插件，也不抛异常）")
    fun `默认是空集`() {
        val item: CheckItem = LegacyCheckItem()
        assertEquals(emptySet<String>(), item.configKeys)
        // 空集是"未声明"的表达，不是"没有配置键"的断言；宿主据此退回兜底集
        assertTrue(item.configKeys.isEmpty())
    }

    @Test
    @DisplayName("覆写后就是插件自己的声明（宿主按 checkId 取用）")
    fun `覆写生效`() {
        val item: CheckItem = DeclaringCheckItem()
        assertEquals(setOf("board_expectations", "expected_component_count"), item.configKeys)
        assertEquals("1", item.id)
    }

    @Test
    @DisplayName("声明是只读属性（插件不能在运行期改口，否则宿主的校验会跟着变）")
    fun `声明不可变`() {
        val item = DeclaringCheckItem()
        val listed: Set<String> = item.configKeys
        assertEquals(listed, item.configKeys)
        // 运行一遍也不变（不是"跑完才知道读了什么"的滞后信息）
        runBlocking { item.run(FakeCheckContext()) }
        assertEquals(listed, item.configKeys)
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
