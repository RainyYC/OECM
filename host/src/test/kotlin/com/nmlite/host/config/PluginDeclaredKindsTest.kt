/*
 * NMLite — host (test)
 * 插件声明的 `rule.kind`：宿主放行集 = §14.1 已知集 ∪ 声明集
 *
 * ============================================================================
 * 【为什么这一层要有自己的测试（而不是只在 validator 的单测里）】
 *
 * 声明必须**从在册的检查项走到 YAML 解析入口**（`parseFile`）才算真的生效——
 * 这正是 t25 那次栽跟头的形状：validator 修好了、声明也声明了，
 * 但**接线没做**，于是生产路径上配置照样被误拒/误放。
 * 故这里从 `declaredKindsOf(...)` 到 `parseFile(...)` 走完整条链。
 * ============================================================================
 */
package com.nmlite.host.config

import com.nmlite.plugin.CheckConfigView
import com.nmlite.plugin.CheckContext
import com.nmlite.plugin.CheckItem
import com.nmlite.plugin.CoreContext
import com.nmlite.plugin.PluginDescriptor
import com.nmlite.plugin.Report
import com.nmlite.southbound.model.DeviceSnapshot
import com.nmlite.southbound.model.DeviceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

class PluginDeclaredKindsTest {

    /** 只声明 kind 的假检查项（测试不需要它真的会跑）。 */
    private class FakeItem(
        override val id: String,
        override val ruleKinds: Set<String>,
    ) : CheckItem {
        override val interval: Duration = Duration.ofMinutes(5)
        override val descriptor: PluginDescriptor = PluginDescriptor("fake-$id", "1.0.0")
        override fun onLoad(ctx: CoreContext) = Unit
        override fun onStart() = Unit
        override fun onStop() = Unit
        override fun onUnload() = Unit
        override suspend fun run(ctx: CheckContext): Report = Report(id, emptyList())
    }

    /** 一份最小 YAML：一项，kind 由参数给。 */
    private fun yaml(kind: String, extra: String = ""): String = """
        version: 1
        checks:
          - id: "3"
            name: 输入光功率
            enabled: true
            subject: port
            metric: components.optical-port.state.input-power.instant
            rule: { kind: $kind, value_dbm: -60.0 }
            $extra
    """.trimIndent()

    @Test
    @DisplayName("declaredKindsOf：从检查项实例收集 checkId → kind 集（接线方直接用）")
    fun `declaredKindsOf collects per check`() {
        val map = ChecksConfigYaml.declaredKindsOf(
            listOf(
                FakeItem("3", setOf("power_by_fiber_presence", "not_equals")),
                FakeItem("11", setOf("present_in_topologies")),
            ),
        )
        assertEquals(setOf("power_by_fiber_presence", "not_equals"), map["3"])
        assertEquals(setOf("present_in_topologies"), map["11"])
    }

    @Test
    @DisplayName("★ 未声明时：插件自己的 kind 在 parseFile 阶段被**拒**（本意：挡住打错的 kind）")
    fun `undeclared kind is rejected at parse time`() {
        val parsed = ChecksConfigYaml.parse(yaml("power_by_fiber_presence"))
        assertFalse(parsed.ok, "未声明的 kind 不该通过：${parsed.errors}")
        assertTrue(parsed.errors.any { it.field.contains("kind") }, "${parsed.errors}")
        // ⚠️ 解析失败 ⇒ config 为 null：调用方拿不到"半份配置"去跑（不得带病启动）
        assertTrue(parsed.config == null, "校验失败时不得交出配置")
    }

    @Test
    @DisplayName("★ 声明后：同一份 YAML 通过（放行集 = §14.1 已知集 ∪ 声明集）")
    fun `declared kind passes parse`() {
        val declared = ChecksConfigYaml.declaredKindsOf(listOf(FakeItem("3", setOf("power_by_fiber_presence"))))
        val parsed = ChecksConfigYaml.parse(yaml("power_by_fiber_presence"), declaredPluginKinds = declared)
        assertTrue(parsed.ok, "声明过的 kind 应通过：${parsed.errors}")
        assertTrue(parsed.config != null)
    }

    @Test
    @DisplayName("★ §14.1 的已知 kind 不受声明影响（并集，不是替代）：不声明也照旧通过")
    fun `documented kinds still pass without declaration`() {
        val parsed = ChecksConfigYaml.parse(yaml("equals_when_idle"))
        assertTrue(parsed.ok, "§14.1 的 kind 不该依赖声明：${parsed.errors}")
    }

    @Test
    @DisplayName("★ 声明**不按名字全局开洞**：别的检查项声明了不等于是我声明了")
    fun `declaration is scoped to its check`() {
        val declared = ChecksConfigYaml.declaredKindsOf(listOf(FakeItem("11", setOf("power_by_fiber_presence"))))
        val parsed = ChecksConfigYaml.parse(yaml("power_by_fiber_presence"), declaredPluginKinds = declared)
        assertFalse(parsed.ok, "id=3 的配置不该被 id=11 的声明放行：${parsed.errors}")
    }

    @Test
    @DisplayName("★ 回归：检查项 2 早先实现的 `in_whitelist` 声明后可用（此前永远走不到）")
    fun `in_whitelist becomes reachable`() {
        val body = """
            version: 1
            checks:
              - id: "2"
                name: 板卡状态
                enabled: true
                subject: board
                metric: components.state.oper-status
                rule: { kind: in_whitelist }
        """.trimIndent()
        assertFalse(ChecksConfigYaml.parse(body).ok, "未声明时该被拒（这就是那个既有缺陷）")
        val declared = ChecksConfigYaml.declaredKindsOf(listOf(FakeItem("2", setOf("equals", "in_whitelist"))))
        assertTrue(ChecksConfigYaml.parse(body, declaredPluginKinds = declared).ok, "声明后必须可用")
    }
}
