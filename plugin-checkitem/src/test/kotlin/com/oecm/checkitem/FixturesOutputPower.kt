/*
 * OECM — plugin-checkitem (test)
 * 检查项 4 / 6（输出光功率，方向相反的一对）的夹具
 *
 * ⚠️ 这两个检查项读**同一个叶**（optical-port/state/output-power），判据方向却相反：
 *    #4 业务口要 == -60.0（空闲无光），#6 的 ST1-4 要 != -60.0（光源必须有光）。
 *    故夹具刻意只提供"叶值"一种事实，把方向差异完全留给配置与判定——
 *    这样"两份报告同时全反"这类缺陷才会在断言里现形。
 */
package com.oecm.checkitem

import com.oecm.southbound.model.CheckResult
import com.oecm.southbound.model.Component
import com.oecm.southbound.model.ComponentType
import com.oecm.southbound.model.CrossLink
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.DeviceSnapshot
import com.oecm.southbound.model.MissingPathKey
import com.oecm.southbound.model.OpticalPort
import com.oecm.southbound.model.OpticalPower
import java.time.Instant

/** 一个端口在快照里关于 output-power 的形态（三种真实设备事实）。 */
internal sealed interface OutPortFx {
    val name: String

    /** 有 optical-port 容器且 output-power 返回了实测值（`-60.0` 也是**真实测量值**）。 */
    data class WithPower(
        override val name: String,
        val dbm: Double,
    ) : OutPortFx

    /** 有容器，但 output-power 叶为 null（本次没读到）。 */
    data class NoLeaf(
        override val name: String,
    ) : OutPortFx

    /** 连 optical-port 容器都没有（ST1-4 这类"存在但无光数据"的口）。 */
    data class NoContainer(
        override val name: String,
    ) : OutPortFx
}

internal object OutPowerFx {
    val PORT_NAME_PREFIX: String = "PORT-"

    /**
     * §3 的角色表（与检查项 3/10 用的同一份设备事实）。
     *
     * ⚠️ 这份表在**测试**里是对的：它是"配置长什么样"的示例，不是被测代码里的常量。
     */
    val ROLE_TABLE: List<Map<String, Any?>> =
        listOf(
            mapOf("role" to "BUSINESS", "name_regex" to "^PORT-1-1-(B?[0-9]{1,3})$"),
            mapOf("role" to "SR1", "ports" to listOf("PORT-1-1-SR1")),
            mapOf("role" to "SR2", "ports" to listOf("PORT-1-1-SR2")),
            mapOf("role" to "MONT", "ports" to listOf("PORT-1-1-MONT", "PORT-1-11-MONT")),
            mapOf("role" to "MONR", "ports" to listOf("PORT-1-1-MONR", "PORT-1-11-MONR")),
            mapOf("role" to "ST1", "ports" to listOf("PORT-1-11-ST1")),
            mapOf("role" to "ST2", "ports" to listOf("PORT-1-11-ST2")),
            mapOf("role" to "ST3", "ports" to listOf("PORT-1-11-ST3")),
            mapOf("role" to "ST4", "ports" to listOf("PORT-1-11-ST4")),
        )

    /** 只含业务口规则：用它时候选集恰好就是 §2 说的 272 个业务口。 */
    val BUSINESS_ROLE_TABLE: List<Map<String, Any?>> =
        listOf(
            mapOf("role" to "BUSINESS", "name_regex" to "^PORT-1-1-(B?[0-9]{1,3})$"),
        )

    fun lit(
        name: String,
        dbm: Double,
    ): OutPortFx = OutPortFx.WithPower(name, dbm)

    /** 空闲业务口的正常形态：真实测量值 -60.0 dBm（不是缺失）。 */
    fun dark(name: String): OutPortFx = OutPortFx.WithPower(name, -60.0)

    fun noLeaf(name: String): OutPortFx = OutPortFx.NoLeaf(name)

    fun noContainer(name: String): OutPortFx = OutPortFx.NoContainer(name)

    /** §2 的口数：256 个数字业务口 + 16 个 B 口 = 272，全部 -60.0。 */
    fun businessPorts(): List<OutPortFx> = (1..256).map { dark("PORT-1-1-$it") } + (1..16).map { dark("PORT-1-1-B$it") }

    /** 哨兵光源口 ST1-4：正常态"有光"（§2 检查项 6 的判据 != -60.0）。 */
    fun sourcePorts(): List<OutPortFx> =
        listOf(
            lit("PORT-1-11-ST1", 3.5),
            lit("PORT-1-11-ST2", 4.2),
            lit("PORT-1-11-ST3", 5.0),
            lit("PORT-1-11-ST4", 6.1),
        )

    fun missingOutput(name: String): MissingPathKey = MissingPathKey.of(name, PortPowerLeaf.OUTPUT.leafPath)

    fun snapshot(
        ports: List<OutPortFx>,
        missing: Set<MissingPathKey> = emptySet(),
        links: List<CrossLink> = emptyList(),
        extraComponents: List<Component> = emptyList(),
    ): DeviceSnapshot {
        val components =
            ports.map {
                Component(name = it.name, description = null, type = ComponentType.PORT, operStatus = null)
            } + extraComponents
        val optical =
            ports
                .mapNotNull { p ->
                    when (p) {
                        is OutPortFx.WithPower ->
                            p.name to
                                OpticalPort(
                                    ownerComponent = p.name,
                                    outputPower = OpticalPower(instant = p.dbm),
                                )

                        is OutPortFx.NoLeaf -> p.name to OpticalPort(ownerComponent = p.name, outputPower = null)

                        is OutPortFx.NoContainer -> null
                    }
                }.toMap()
        return DeviceSnapshot(
            deviceRef = DeviceRef("OXC-1"),
            takenAt = Instant.parse("2026-01-01T00:00:00Z"),
            components = components,
            opticalPorts = optical,
            crossLinks = links,
            alarms = emptyList(),
            missingPaths = missing,
        )
    }
}

/** 检查项 4 / 6 的配置构造（§14.3 的形状 + role_rules）。 */
internal object CfgOutPower {
    /** 检查项 4：业务口空闲无光判据（`== value_dbm`）。 */
    @Suppress("LongParameterList")
    fun check4(
        valueDbm: Double? = -60.0,
        kind: String = "equals_when_idle",
        scopeRoles: List<String>? = listOf("BUSINESS"),
        crossAware: Boolean? = true,
        roleRules: List<Map<String, Any?>>? = OutPowerFx.ROLE_TABLE,
        notApplicable: List<String>? = null,
        missingDataPolicy: String? = null,
        boardModel: String? = null,
        includeRule: Boolean = true,
    ): Map<String, Any?> =
        build(
            valueDbm,
            kind,
            scopeRoles,
            crossAware,
            roleRules,
            notApplicable,
            missingDataPolicy,
            boardModel,
            includeRule,
        )

    /** 检查项 6：ST1-4 必须有光判据（`!= value_dbm`）。 */
    @Suppress("LongParameterList")
    fun check6(
        valueDbm: Double? = -60.0,
        kind: String = "not_equals",
        scopeRoles: List<String>? = listOf("ST1", "ST2", "ST3", "ST4"),
        crossAware: Boolean? = null,
        roleRules: List<Map<String, Any?>>? = OutPowerFx.ROLE_TABLE,
        notApplicable: List<String>? = null,
        missingDataPolicy: String? = null,
        boardModel: String? = null,
        includeRule: Boolean = true,
    ): Map<String, Any?> =
        build(
            valueDbm,
            kind,
            scopeRoles,
            crossAware,
            roleRules,
            notApplicable,
            missingDataPolicy,
            boardModel,
            includeRule,
        )

    @Suppress("LongParameterList")
    private fun build(
        valueDbm: Double?,
        kind: String,
        scopeRoles: List<String>?,
        crossAware: Boolean?,
        roleRules: List<Map<String, Any?>>?,
        notApplicable: List<String>?,
        missingDataPolicy: String?,
        boardModel: String?,
        includeRule: Boolean,
    ): Map<String, Any?> {
        val out = linkedMapOf<String, Any?>()
        if (includeRule) {
            val rule = linkedMapOf<String, Any?>(CheckConfigKeys.KIND to kind)
            if (valueDbm != null) rule[CheckConfigKeys.VALUE_DBM] = valueDbm
            out[CheckConfigKeys.RULE] = rule
        }
        if (scopeRoles != null || boardModel != null) {
            val where = linkedMapOf<String, Any?>()
            if (boardModel != null) where["board_model"] = boardModel
            if (scopeRoles != null) where[CheckConfigKeys.PORT_ROLE] = scopeRoles
            out[CheckConfigKeys.WHERE] = where
        }
        if (crossAware != null) out[CheckConfigKeys.CROSS_AWARE] = crossAware
        if (roleRules != null) out[CheckConfigKeys.ROLE_RULES] = roleRules
        if (notApplicable != null) out[CheckConfigKeys.NOT_APPLICABLE_PORTS] = notApplicable
        if (missingDataPolicy != null) out[CheckConfigKeys.MISSING_DATA_POLICY] = missingDataPolicy
        return out
    }
}

internal fun runOutputPower(
    snapshot: DeviceSnapshot,
    config: Map<String, Any?>,
): List<CheckResult> = runItem(OutputPowerCheckItem(), snapshot, config)

internal fun runSourceOutputPower(
    snapshot: DeviceSnapshot,
    config: Map<String, Any?>,
): List<CheckResult> = runItem(SourceOutputPowerCheckItem(), snapshot, config)
