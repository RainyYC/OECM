/*
 * NMLite — plugin-checkitem (test)
 * 检查项 11（TKP1OMC 光口使用，数据源 = links）的夹具与配置构造
 *
 * ⚠️ 数据源不是 components 而是 links（独立数据根）。夹具因此提供：
 *   - 一批 PORT-* 组件（候选集的来源，§14.2：284 条）；
 *   - 若干 CrossLink（用既有 [Fx] 的构造器，保证与检查项 3/4 用的是同一套 §13.3 事实表）。
 */
package com.nmlite.checkitem

import com.nmlite.southbound.model.CheckResult
import com.nmlite.southbound.model.Component
import com.nmlite.southbound.model.ComponentType
import com.nmlite.southbound.model.CrossLink
import com.nmlite.southbound.model.DeviceRef
import com.nmlite.southbound.model.DeviceSnapshot
import com.nmlite.southbound.model.TopologyEntry
import java.time.Instant

internal object UsageFx {

    /** §3 的角色表（用于"可选按角色收窄"的用例）。 */
    val ROLE_TABLE: List<Map<String, Any?>> = OutPowerFx.ROLE_TABLE

    fun port(name: String): Component =
        Component(name = name, description = null, type = ComponentType.PORT, operStatus = null)

    /** §1.3 的 284 个 `PORT-*` 口的缩略形态（用真实命名规律生成，用于条数与范围断言）。 */
    fun allPorts(): List<Component> =
        (1..256).map { port("PORT-1-1-$it") } +
            (1..16).map { port("PORT-1-1-B$it") } +
            listOf(
                port("PORT-1-1-SR1"), port("PORT-1-1-SR2"),
                port("PORT-1-1-MONT"), port("PORT-1-1-MONR"),
                port("PORT-1-11-MONT"), port("PORT-1-11-MONR"),
                port("PORT-1-11-ST1"), port("PORT-1-11-ST2"),
                port("PORT-1-11-ST3"), port("PORT-1-11-ST4"),
                port("PORT-1-71-NM"), port("PORT-1-72-NM"),
            )

    /**
     * @param fiber 布纤登记（topologies 的 oxc-port）——**本项的判据依据**
     * @param links 交叉（links）——本项**不再**用它判"使用"，只作为一个观测维度
     */
    fun snapshot(
        components: List<Component>,
        links: List<CrossLink> = emptyList(),
        fiber: List<String> = emptyList(),
    ): DeviceSnapshot = DeviceSnapshot(
        deviceRef = DeviceRef("OXC-1"),
        takenAt = Instant.parse("2026-01-01T00:00:00Z"),
        components = components,
        opticalPorts = emptyMap(),
        crossLinks = links,
        topologies = fiber.map { TopologyEntry(oxcPort = it) },
        alarms = emptyList(),
        missingPaths = emptySet(),
    )
}

/**
 * 检查项 11 的配置构造（§14.3 的形状 + 插件侧补充键 when_unused）。
 *
 * ⚠️ `kind` 缺省是 **`present_in_topologies`**（不再是 `present_in_any_link`）：
 *    后者的判据是 links（在不在交叉里），而"已使用/已布纤"的正确语义是 topologies 成员
 *    （维护侧裁决）——以 links 判会让极性选择的爆炸半径失真 126 倍。
 *
 * ⚠️ `whenUnused` 缺省 = **不写这个键**（= 缺省口径：仅报告观测值）。
 *    写 `"fail"` 才是显式的严格模式；`"skip"` 是**已删除**的旧取值（有专门用例断言它被拒绝）。
 */
internal object CfgUsage {

    @Suppress("LongParameterList")
    fun check11(
        whenUnused: String? = null,   // null = 不写该键 = 缺省口径（只检查已在用的口）
        kind: String = "present_in_topologies",
        scopeRoles: List<String>? = null,
        roleRules: List<Map<String, Any?>>? = null,
        notApplicable: List<String>? = null,
        boardModel: String? = null,
        includeRule: Boolean = true,
    ): Map<String, Any?> {
        val out = linkedMapOf<String, Any?>()
        if (includeRule) {
            val rule = linkedMapOf<String, Any?>(CheckConfigKeys.KIND to kind)
            if (whenUnused != null) rule[PortUsageKeys.WHEN_UNUSED] = whenUnused
            out[CheckConfigKeys.RULE] = rule
        }
        if (scopeRoles != null || boardModel != null) {
            val where = linkedMapOf<String, Any?>()
            if (boardModel != null) where["board_model"] = boardModel
            if (scopeRoles != null) where[CheckConfigKeys.PORT_ROLE] = scopeRoles
            out[CheckConfigKeys.WHERE] = where
        }
        if (roleRules != null) out[CheckConfigKeys.ROLE_RULES] = roleRules
        if (notApplicable != null) out[CheckConfigKeys.NOT_APPLICABLE_PORTS] = notApplicable
        return out
    }
}

internal fun runPortUsage(snapshot: DeviceSnapshot, config: Map<String, Any?>): List<CheckResult> =
    // 展示文本契约的守卫由 runItem 统一挂（见 FixturesBoards.kt）
    runItem(PortUsageCheckItem(), snapshot, config)
