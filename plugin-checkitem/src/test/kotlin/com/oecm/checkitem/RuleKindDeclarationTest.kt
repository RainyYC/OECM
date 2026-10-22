package com.oecm.checkitem

import com.oecm.plugin.CheckConfigView
import com.oecm.plugin.CheckContext
import com.oecm.plugin.CheckItem
import com.oecm.plugin.CoreContext
import com.oecm.plugin.PluginDescriptor
import com.oecm.plugin.Report
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.DeviceSnapshot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

/**
 * `CheckItem.ruleKinds` 契约：**声明了就必须真的用，用了就必须声明**。
 *
 * ============================================================================
 * 【为什么需要这组测试】
 *
 * 宿主的 §14.4-2 把放行集改成「§14.1 已知集 ∪ 各插件声明的集」之后，这份声明
 * 直接决定"配置能不能启动"：
 *   - **漏报** ⇒ 插件自己的判据在启动期被拒（`rule.kind=... 不在 §14.1 词汇表内`）——
 *     插件装了却用不了，且失败点在**启动**、离"我声明漏了"很远；
 *   - **多报** ⇒ 宿主的校验**说谎**：那个 kind 的笔误会被放行，而插件根本判不了它。
 *
 * 故这里做三件事：
 *   1. 9 个检查项各自声明**非空**的 kind 集；
 *   2. 声明集**逐项等于**该项真正接受的 kind（有 profile 的按 profile 断言，
 *      其余按读取器实际要求的常量断言 —— 这些常量就是"它真的用哪个 kind"的单一来源）；
 *   3. ★ 插件**扩展**的 kind（不在 §14.1 里的）必须登记在 `Section14_1Kinds.EXTENSIONS`
 *      ——否则"扩展"是隐形的，DOC-EXCHANGE 也就无从谈起。
 * ============================================================================
 */
class RuleKindDeclarationTest {

    private fun implementedItems(): List<CheckItem> = listOf(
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
    @DisplayName("★ 9 个检查项各自**声明了非空**的 rule.kind（新增检查项忘了声明会在这里红）")
    fun `每个检查项都声明了 kind`() {
        val items = implementedItems()
        assertEquals(
            listOf("1", "2", "3", "4", "5", "6", "9", "10", "11"),
            items.map { it.id }.sortedBy { it.toInt() },
            "在册检查项的集合变了：请同步本用例与 CAPABILITY 表",
        )
        items.forEach { item ->
            assertTrue(item.ruleKinds.isNotEmpty(), "检查项 ${item.id} 没有声明任何 rule.kind（§14.4-2 会用不上它的判据）")
            item.ruleKinds.forEach { k ->
                assertTrue(k.isNotBlank(), "检查项 ${item.id} 声明了空 kind")
            }
        }
    }

    @Test
    @DisplayName("★ 声明集 == 该项真正接受的 kind（逐项对照，多报/漏报都要红）")
    fun `声明与实现一致`() {
        // 有 profile 的三项：profile 的 allowedKinds 就是授权（配置校验按它拒）
        assertEquals(
            OutputPowerSpec.PROFILE.allowedKinds.map { it.wire }.toSet(),
            OutputPowerCheckItem().ruleKinds,
            "检查项 4 的声明与它的 profile 不一致",
        )
        assertEquals(
            SourceOutputPowerSpec.PROFILE.allowedKinds.map { it.wire }.toSet(),
            SourceOutputPowerCheckItem().ruleKinds,
            "检查项 6 的声明与它的 profile 不一致",
        )
        assertEquals(
            CheckItemSpec.PROFILE.allowedKinds.map { it.wire }.toSet(),
            InputPowerCheckItem().ruleKinds,
            "检查项 3 的声明与它的 profile 不一致",
        )
        // 其余各项：读取器只认一个（或一组）常量 kind，常量是唯一来源
        assertEquals(setOf(BoardConfigReader.KIND), BoardConfigCheckItem().ruleKinds)
        assertEquals(
            setOf(BoardStatusKeys.KIND_EQUALS, BoardStatusKeys.KIND_IN_WHITELIST),
            BoardStatusCheckItem().ruleKinds,
        )
        assertEquals(setOf(LaserBiasKeys.KIND_GREATER_THAN_ZERO), LaserBiasCheckItem().ruleKinds)
        assertEquals(setOf(PortFaultLedKeys.KIND_ALL_FALSE), PortFaultLedCheckItem().ruleKinds)
        assertEquals(setOf(PortUsageKeys.KIND_PRESENT_IN_TOPOLOGIES), PortUsageCheckItem().ruleKinds)
        // #9：§2-9 的判据是 equals（单值 NORMAL）；容忍过渡态走 tolerate_sentry_states，不是别的 kind
        assertEquals(setOf(SentryStateKeys.KIND_EQUALS), SentryStateCheckItem().ruleKinds)
    }

    @Test
    @DisplayName("★★ 插件**扩展**的 kind 必须登记在 EXTENSIONS（否则'扩展'隐形、DOC-EXCHANGE 无从谈起）")
    fun `扩展 kind 有登记`() {
        val declaredByPlugins = implementedItems().flatMap { it.ruleKinds }.toSet()
        val extensions = declaredByPlugins - Section14_1Kinds.DOC_VOCABULARY.toSet()
        assertTrue(
            extensions.isNotEmpty(),
            "本插件现在应当有扩展 kind（#3 的分集合判据 / #11 的布纤登记 / #2 的白名单）",
        )
        assertEquals(
            Section14_1Kinds.EXTENSIONS.toSet(), extensions,
            "插件声明了未登记的扩展 kind（或 EXTENSIONS 里多了一条没人用）——" +
                "扩展必须写进 Section14_1Kinds.EXTENSIONS 并被 DOC-EXCHANGE 记录",
        )
    }

    @Test
    @DisplayName("★ 声明集里不得出现 §14.1 之外又没登记的 kind（宿主放行的每一项都要有据可查）")
    fun `声明集有据可查`() {
        val allowed = Section14_1Kinds.ALL.toSet()
        implementedItems().forEach { item ->
            item.ruleKinds.forEach { k ->
                assertTrue(k in allowed, "检查项 ${item.id} 声明了未登记在 Section14_1Kinds 的 kind=$k")
            }
        }
    }
}
