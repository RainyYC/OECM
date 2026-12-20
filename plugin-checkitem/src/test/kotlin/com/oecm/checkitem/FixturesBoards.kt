/*
 * OECM — plugin-checkitem (test)
 * 检查项 1（单板配置/逻辑板）的夹具：按 §1.2 的板卡表直接构造快照与配置
 *
 * ⚠️ 与 [Fixtures]（检查项 3 的夹具）分开一个文件，是为了让下一位补光口级四项的成员
 *    各自新增文件即可，不必在同一份夹具里互相插入代码（同模块并行改会冲突）。
 *    检查项 2 / 10 的夹具同样各自一个文件（FixturesBoardStatus.kt / FixturesPortFaultLed.kt）。
 *
 * ⚠️ 本文件同样**不依赖任何实现模块**（southbound 实现 / plugin-loader / host）：
 *    检查项的输入是核心注入的 DeviceSnapshot，据此构造用例即可完整验收。
 */
package com.oecm.checkitem

import com.oecm.southbound.model.CheckResult
import com.oecm.southbound.model.Component
import com.oecm.southbound.model.ComponentType
import com.oecm.southbound.model.CrossLink
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.DeviceSnapshot
import com.oecm.southbound.model.MissingPathKey
import com.oecm.southbound.model.OperStatus
import java.time.Instant

// ============================================================================
// 板卡夹具（§1.2 的 6 板型 / 10 实例）
// ============================================================================

internal object BoardFx {
    /** §1.2 表的一行：组件名 / 期望板型码（state/description）/ 组件类型 / MML 型号。 */
    data class Row(
        val component: String,
        val description: String,
        val type: ComponentType,
        val model: String,
        val operStatus: OperStatus = OperStatus.ACTIVE,
    )

    /**
     * §1.2 的 10 个组件实例（6 个板型）。
     *
     * ⚠️ 这份表在**测试**里出现是对的：它是"配置里该怎么写"的示例，
     *    而不是被测代码里的常量。被测代码里没有任何板型码（BoardConfigCheckTest
     *    用"换掉这份表 → 结论随之改变"来证明这一点）。
     */
    val TABLE: List<Row> =
        listOf(
            Row("OCS-1-1", "P1OM256", ComponentType.OCS, "TKP1OM256"),
            Row("OCS-1-11", "P1OMC", ComponentType.OCS, "TKP1OMC"),
            Row("MCU-1-71", "P1CTU", ComponentType.CONTROLLER_CARD, "TKP1CTU"),
            Row("MCU-1-72", "P1CTU", ComponentType.CONTROLLER_CARD, "TKP1CTU"),
            Row("FAN-1-94", "P1FANR", ComponentType.FAN, "tkp1fanr"),
            Row("FAN-1-95", "P1FANR", ComponentType.FAN, "tkp1fanr"),
            Row("FAN-1-96", "P1FAN", ComponentType.FAN, "tkp1fan"),
            Row("FAN-1-97", "P1FAN", ComponentType.FAN, "tkp1fan"),
            Row("PSU-1-110", "P1PAH", ComponentType.POWER_SUPPLY, "tkp1pah"),
            Row("PSU-1-113", "P1PAH", ComponentType.POWER_SUPPLY, "tkp1pah"),
        )

    /** §14.3 给检查项 1/2 的 where.component_type。 */
    val SCOPE_TYPES: List<String> = listOf("OCS", "CONTROLLER_CARD", "FAN", "POWER_SUPPLY")

    fun component(
        name: String,
        description: String? = null,
        type: ComponentType? = ComponentType.OCS,
        operStatus: OperStatus? = OperStatus.ACTIVE,
        properties: Map<String, String> = emptyMap(),
    ): Component =
        Component(name = name, description = description, type = type, operStatus = operStatus, properties = properties)

    /** 设备上"一切正常"的形态：10 个实例的 description/oper-status 都对得上 §1.2。 */
    fun healthyComponents(): List<Component> =
        TABLE.map {
            Component(
                name = it.component,
                description = it.description,
                type = it.type,
                operStatus = it.operStatus,
            )
        }

    /** 把 [healthyComponents] 里某一块板改成别的样子（用于制造 FAIL / 缺失）。 */
    fun componentsWith(
        replace: Map<String, Component> = emptyMap(),
        extra: List<Component> = emptyList(),
    ): List<Component> = healthyComponents().filterNot { it.name in replace.keys } + replace.values + extra

    /** 配置侧的期望表（`board_expectations`）：组件名 / 板型码 / MML 型号。 */
    fun expectations(rows: List<Row> = TABLE): List<Map<String, Any?>> =
        rows.map {
            linkedMapOf(
                BoardConfigKeys.COMPONENT to it.component,
                BoardConfigKeys.DESCRIPTION to it.description,
                BoardConfigKeys.MODEL to it.model,
            )
        }

    fun snapshot(
        components: List<Component>,
        missing: Set<MissingPathKey> = emptySet(),
        links: List<CrossLink> = emptyList(),
    ): DeviceSnapshot =
        DeviceSnapshot(
            deviceRef = DeviceRef("OXC-1"),
            takenAt = Instant.parse("2026-01-01T00:00:00Z"),
            components = components,
            opticalPorts = emptyMap(),
            crossLinks = links,
            alarms = emptyList(),
            missingPaths = missing,
        )

    fun missingLeaf(
        component: String,
        leafPath: String,
    ): MissingPathKey = MissingPathKey.of(component, leafPath)

    val MISSING_DESCRIPTION_OF_OCS1: MissingPathKey =
        MissingPathKey.of("OCS-1-1", BoardConfigReader.LEAF_DESCRIPTION)

    val MISSING_OPER_STATUS_OF_OCS1: MissingPathKey =
        MissingPathKey.of("OCS-1-1", OPER_STATUS_LEAF_PATH)
}

// ============================================================================
// 配置构造（§14.3 的形状 + 各检查项的点名补充键）
// ============================================================================

internal object CfgBoards {
    /** 板卡类检查项共用的 where（§14.3 给检查项 1/2 的都是这四类）。 */
    fun boardWhere(types: List<String>? = BoardFx.SCOPE_TYPES): Map<String, Any?>? =
        types?.let { mapOf(CheckConfigKeys.WHERE to mapOf(BoardConfigKeys.COMPONENT_TYPE to it)) }

    /** 检查项 1 的配置。 */
    fun check1(
        expectations: List<Map<String, Any?>>? = BoardFx.expectations(),
        scopeTypes: List<String>? = BoardFx.SCOPE_TYPES,
        expectedCount: Int? = null,
        requireConfigName: Boolean? = null,
        rule: Map<String, Any?>? = linkedMapOf(CheckConfigKeys.KIND to "equals"),
        includeRule: Boolean = true,
        missingDataPolicy: String? = null,
    ): Map<String, Any?> {
        val out = linkedMapOf<String, Any?>()
        if (includeRule) out[CheckConfigKeys.RULE] = rule
        boardWhere(scopeTypes)?.forEach { (k, v) -> out[k] = v }
        if (expectations != null) out[BoardConfigKeys.EXPECTATIONS] = expectations
        if (expectedCount != null) out[BoardConfigKeys.EXPECTED_COUNT] = expectedCount
        if (requireConfigName != null) out[BoardConfigKeys.REQUIRE_CONFIG_NAME] = requireConfigName
        if (missingDataPolicy != null) out[CheckConfigKeys.MISSING_DATA_POLICY] = missingDataPolicy
        return out
    }
}

// ============================================================================
// 跑插件（走完整生命周期 → run）
// ============================================================================

internal fun runItem(
    item: BaseCheckItemPlugin,
    snapshot: DeviceSnapshot,
    config: Map<String, Any?>,
    ctx: FakeCoreContext = FakeCoreContext(),
    /** 本轮哨兵结局（#8 的判据输入；#9 也读它区分来源）。 */
    sentry: com.oecm.plugin.SentryObservation? = null,
): List<CheckResult> {
    item.onLoad(ctx)
    item.onStart()
    // ⚠️ 用**记录视图**跑：跑完断言"实际读到的键 ⊆ 声明的键"（见 ConfigKeyRecorder.kt）。
    //    每个既有用例都因此成为 configKeys 契约的守卫：漏声明会在这里立刻变红，
    //    而不是等到宿主把合法配置报成"不认识"或放过一个笔误。
    val view = RecordingCheckConfigView(config)
    return kotlinx.coroutines
        .runBlocking {
            try {
                item.run(FakeCheckContext(snapshot, view, sentry = sentry)).results
            } finally {
                assertDeclaresEveryAccessedKey(item, view)
            }
        }.also { results ->
            // ⚠️ 第二份契约守卫（与 configKeys 那条同址）：展示文本必须是**纯文本**。
            //    挂在这里 ⇒ 每个既有用例都成为它的守卫，不需要为每个检查项另写配置。
            PlainText.assertPlain(results, "检查项 ${item.id}（${'$'}{item.descriptor.id}）")
        }
}

internal fun runBoardConfig(
    snapshot: DeviceSnapshot,
    config: Map<String, Any?>,
): List<CheckResult> = runItem(BoardConfigCheckItem(), snapshot, config)
