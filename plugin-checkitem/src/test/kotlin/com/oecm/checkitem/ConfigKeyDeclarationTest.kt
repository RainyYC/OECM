package com.oecm.checkitem

import com.oecm.plugin.CheckConfigView
import com.oecm.plugin.CheckContext
import com.oecm.plugin.CheckItem
import com.oecm.plugin.PluginDescriptor
import com.oecm.plugin.Report
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration

/**
 * `CheckItem.configKeys` 契约：**声明了就必须真的读，读了就必须声明**。
 *
 * ============================================================================
 * 【为什么需要这组测试（而不是"写注释要求"）】
 *
 * 宿主的 §14 校验用 `configKeys` 把"插件键"与"笔误"分开，于是这份声明**决定了两件事**：
 *   - 漏报 ⇒ 宿主把**合法键**报成「不认识」（假警报；实测已在 `board_expectations`
 *     / `properties` 上发生），且一旦未知键被收紧成错误，**合法配置会在启动期被拒**；
 *   - 多报 ⇒ 该键的笔误被当合法键放过，而检查项根本没读它（静默失效）。
 *
 * 两者都只会被"实际跑一遍、看它到底读了什么"发现（[RecordingCheckConfigView]），
 * 故本组测试做三件事：
 *   1. 9 个检查项各自**声明了非空**的键集，且只声明宿主不解释的键（我们的约定）；
 *   2. ★ **记录视图**跑真实检查项，断言"读到的 ⊆ 声明的"（漏报当场红）；
 *   3. ★★ **验证守卫本身有效**：造一个故意漏报的检查项，断言守卫会拦住它
 *      ——「检查工具本身也需要被验证」（见 docs/P2-验收清单.md §9.2 的教训：
 *      一个永远为真的检查等于没有检查）。
 *
 * ⚠️ 其它 7 个检查项的"读到的 ⊆ 声明的"由**既有用例**守卫：
 *    `runItem(...)`（FixturesBoards.kt）在每次跑完检查项后用 [assertDeclaresEveryAccessedKey]
 *    断言一次，于是那 200+ 个用例同时都是这份契约的守卫，不需要为每个检查项再写一份配置。
 *    检查项 3（[InputPowerCheckItem]）不走 `runItem`，故在本文件里单独守。
 * ============================================================================
 */
class ConfigKeyDeclarationTest {
    private fun implementedItems(): List<CheckItem> =
        listOf(
            BoardConfigCheckItem(),
            BoardStatusCheckItem(),
            InputPowerCheckItem(),
            OutputPowerCheckItem(),
            LaserBiasCheckItem(),
            SourceOutputPowerCheckItem(),
            PortFaultLedCheckItem(),
            PortUsageCheckItem(),
            SentryStateCheckItem(),
        )

    @Test
    @DisplayName("★ 9 个检查项各自**声明了非空**的配置键（新增检查项忘了声明会在这里红）")
    fun `每个检查项都声明了键`() {
        val items = implementedItems()

        assertEquals(
            listOf("1", "2", "3", "4", "5", "6", "9", "10", "11"),
            items.map { it.id }.sortedBy { it.toInt() },
            "§2 的检查项编号（本插件实现 9 项）",
        )
        items.forEach { item ->
            assertTrue(
                item.configKeys.isNotEmpty(),
                "检查项 ${item.id} 没有声明任何 §14 键。宿主据此区分『插件键』与『笔误』，" +
                    "不声明等于把这件事交回宿主手工维护（而那正是本次要修的结构性缺陷）。",
            )
        }
    }

    @Test
    @DisplayName("约定：只声明**宿主不解释**的键（声明 rule/where 之类的宿主已知键是冗余的）")
    fun `只声明插件域键`() {
        implementedItems().forEach { item ->
            val redundant = item.configKeys intersect HOST_KNOWN_CHECK_KEYS
            assertEquals(
                emptySet<String>(),
                redundant,
                "检查项 ${item.id} 声明了宿主已解释的键：$redundant。" +
                    "它们由宿主自己校验，不需要插件声明；混进来会让『谁负责解释这个键』变得含糊。",
            )
        }
    }

    @Test
    @DisplayName("★ 检查项 3（不走 runItem 的那一项）：记录视图跑一遍，读到的 ⊆ 声明的")
    fun `检查项 3 不读未声明的键`() {
        val item = InputPowerCheckItem()
        item.onLoad(FakeCoreContext())
        item.onStart()
        val view = RecordingCheckConfigView(Cfg.check3())
        val snapshot = Fx.snapshot(ports = listOf(Fx.dark("PORT-1-1-1")))

        runBlocking { item.run(FakeCheckContext(snapshot, view)) }

        assertDeclaresEveryAccessedKey(item, view)
        // 顺带把"确实读了这些"钉住（否则断言可能因为"一个键都没读"而空转）
        assertTrue(
            view.accessed.containsAll(listOf("role_rules", "not_applicable_ports")),
            "检查项 3 必须真的从配置里取角色规则与不适用口（§15 红线 5）：${view.accessed}",
        )
    }

    @Test
    @DisplayName("★★ 守卫本身有效：故意漏报的检查项必须被拦住（否则这组测试等于没有）")
    fun `守卫能拦住漏报`() {
        val sloppy =
            object : CheckItem {
                override val id: String = "99"
                override val interval: Duration = Duration.ofMinutes(5)
                override val descriptor: PluginDescriptor = CheckItemSpec.DESCRIPTOR
                override val configKeys: Set<String> = setOf("properties") // ← 漏了 propertes 之外的键

                override fun onLoad(ctx: com.oecm.plugin.CoreContext) = Unit

                override fun onStart() = Unit

                override fun onStop() = Unit

                override fun onUnload() = Unit

                override suspend fun run(ctx: CheckContext): Report {
                    // 读了一个**没声明的**键（就是宿主会漏掉的那类笔误）
                    ctx.config.raw()["propertes"]
                    return Report(id, emptyList())
                }
            }

        val view = RecordingCheckConfigView(mapOf("propertes" to listOf("rx_port_fault")))
        val ctx =
            object : CheckContext {
                override val snapshot = Fx.snapshot()
                override val config: CheckConfigView = view
                override val clock = java.time.Clock.systemUTC()
            }
        // 用一个假的"跑一遍"把读取发生掉
        runBlocking { sloppy.run(ctx) }

        val e = assertThrows<IllegalStateException> { assertDeclaresEveryAccessedKey(sloppy, view) }
        assertTrue(e.message!!.contains("propertes"), "报错必须点名那个键：${e.message}")
        assertTrue(e.message!!.contains("漏报比多报糟"), "并说明为什么这很糟：${e.message}")
    }

    @Test
    @DisplayName("声明的键是**路径**，且每一段都是 snake_case（防风格漂移：§14.3 一律小写 + 下划线）")
    fun `键名风格一致`() {
        implementedItems().forEach { item ->
            item.configKeys.forEach { key ->
                key.split('.').forEach { segment ->
                    assertTrue(
                        Regex("^[a-z][a-z0-9_]*$").matches(segment),
                        "检查项 ${item.id} 的键路径 `$key` 的 `$segment` 段不符合 §14.3 的命名风格",
                    )
                }
            }
        }
    }

    @Test
    @DisplayName("★ 声明可以指向**内层**（检查项 11 的 rule.when_unused）：宿主已解释的对象内部也守得住")
    fun `内层键也要声明`() {
        val item = implementedItems().single { it.id == "11" }
        assertTrue(
            "rule.when_unused" in item.configKeys,
            "检查项 11 的必填键 `rule.when_unused` 在宿主已解释的 rule 对象内部，必须按**路径**声明：${item.configKeys}",
        )

        // 守卫必须能发现"读了内层键却没声明"——记录视图要能追到内层
        val view =
            RecordingCheckConfigView(
                mapOf("rule" to mapOf("kind" to "present_in_any_link", "when_unused" to "skip")),
            )
        view.raw()["rule"].let { it as Map<*, *> }.get("when_unused")
        assertTrue("rule.when_unused" in view.accessed, "记录视图必须追到内层路径：${view.accessed}")

        val sloppy =
            object : CheckItem by item {
                override val configKeys: Set<String> = item.configKeys - "rule.when_unused"
            }
        val e = assertThrows<IllegalStateException> { assertDeclaresEveryAccessedKey(sloppy, view) }
        assertTrue(e.message!!.contains("rule.when_unused"), "报错要给出**路径**：${e.message}")
    }
}
