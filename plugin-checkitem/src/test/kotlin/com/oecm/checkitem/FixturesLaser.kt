/*
 * OECM — plugin-checkitem (test)
 * 检查项 5（TKP1OMC 激光器开关，laser-bias-current）的夹具与配置构造
 *
 * ⚠️ 关键设备事实（§1.4 实测）：`transceiver` 与 `optical-port` 是**兄弟节点**，
 *    故夹具把电流放在 [Component.laserBiasCurrentMa] 上，**不**放 OpticalPort ——
 *    与模型一致。"按 optical-port/state/… 去 OpticalPort 上找"的实现在这里读不到值。
 */
package com.oecm.checkitem

import com.oecm.southbound.model.CheckResult
import com.oecm.southbound.model.Component
import com.oecm.southbound.model.ComponentType
import com.oecm.southbound.model.CrossLink
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.DeviceSnapshot
import com.oecm.southbound.model.MissingPathKey
import java.time.Instant

internal object LaserFx {
    /** §3 的角色表（ST1-4 是本项的判据对象；业务口/MON 口用于钉"范围"）。 */
    val ROLE_TABLE: List<Map<String, Any?>> = OutPowerFx.ROLE_TABLE

    /** 只含 ST1-4 的规则：用它时候选集恰好是 §2 检查项 5 的 4 个口。 */
    val ST_ROLE_TABLE: List<Map<String, Any?>> =
        listOf(
            mapOf("role" to "ST1", "ports" to listOf("PORT-1-11-ST1")),
            mapOf("role" to "ST2", "ports" to listOf("PORT-1-11-ST2")),
            mapOf("role" to "ST3", "ports" to listOf("PORT-1-11-ST3")),
            mapOf("role" to "ST4", "ports" to listOf("PORT-1-11-ST4")),
        )

    /** §4.2 实测量级：ST1-4 的 laser-bias-current = 5.3 / 2.7 / 7.3 / 8.1 mA。 */
    val MEASURED_MA: List<Pair<String, Double>> =
        listOf(
            "PORT-1-11-ST1" to 5.3,
            "PORT-1-11-ST2" to 2.7,
            "PORT-1-11-ST3" to 7.3,
            "PORT-1-11-ST4" to 8.1,
        )

    /** 有 transceiver 容器的口（laserBiasCurrentMa 挂在 **Component** 上，§1.4）。 */
    fun laser(
        name: String,
        ma: Double?,
    ): Component =
        Component(
            name = name,
            description = null,
            type = ComponentType.PORT,
            operStatus = null,
            laserBiasCurrentMa = ma,
        )

    /** 正常的 4 个光源口（§4.2 的实测值）。 */
    fun sourcePorts(): List<Component> = MEASURED_MA.map { (name, ma) -> laser(name, ma) }

    /** 没有 transceiver 容器的业务口（用于钉"范围外"）。 */
    fun businessPort(name: String): Component =
        Component(name = name, description = null, type = ComponentType.PORT, operStatus = null)

    fun missingLaser(name: String): MissingPathKey = MissingPathKey.of(name, LaserBiasReader.LEAF_PATH)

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
}

/** 检查项 5 的配置构造（§14.3 的形状 + role_rules）。 */
internal object CfgLaser {
    @Suppress("LongParameterList")
    fun check5(
        kind: String = "greater_than_zero",
        scopeRoles: List<String>? = listOf("ST1", "ST2", "ST3", "ST4"),
        roleRules: List<Map<String, Any?>>? = LaserFx.ROLE_TABLE,
        notApplicable: List<String>? = null,
        missingDataPolicy: String? = null,
        boardModel: String? = null,
        strays: Map<String, Any?> = emptyMap(),
        includeRule: Boolean = true,
    ): Map<String, Any?> {
        val out = linkedMapOf<String, Any?>()
        if (includeRule) {
            val rule = linkedMapOf<String, Any?>(CheckConfigKeys.KIND to kind)
            rule.putAll(strays)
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
        if (missingDataPolicy != null) out[CheckConfigKeys.MISSING_DATA_POLICY] = missingDataPolicy
        return out
    }
}

internal fun runLaserBias(
    snapshot: DeviceSnapshot,
    config: Map<String, Any?>,
): List<CheckResult> = runItem(LaserBiasCheckItem(), snapshot, config)
