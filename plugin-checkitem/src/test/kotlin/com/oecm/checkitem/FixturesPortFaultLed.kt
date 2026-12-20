/*
 * OECM — plugin-checkitem (test)
 * 检查项 10（哨兵/MON 灭灯）的夹具：灭灯 property 的口与配置构造
 *
 * ⚠️ [PortLedFx.mgmt] 刻意构造"网管口"形态（有 patch-version、**没有** rx/tx-port-fault），
 *    用来钉住 §1.3 / §2 的范围事实：网管口不属本项范围，必须 SKIPPED_ROLE 而不是 FAIL。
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

// ============================================================================
// 灭灯夹具（§2 检查项 10）
// ============================================================================

internal object PortLedFx {
    fun port(
        name: String,
        rxFault: String? = null,
        txFault: String? = null,
        extraProperties: Map<String, String> = emptyMap(),
    ): Component {
        val props = linkedMapOf<String, String>()
        if (rxFault != null) props["rx-port-fault"] = rxFault
        if (txFault != null) props["tx-port-fault"] = txFault
        props.putAll(extraProperties)
        return Component(
            name = name,
            description = null,
            type = ComponentType.PORT,
            operStatus = null,
            properties = props,
        )
    }

    /** 业务口的正常形态：两个灭灯 property 都是 false。 */
    fun dark(name: String): Component = port(name, rxFault = "false", txFault = "false")

    /** 网管口：§1.3 —— 没有这两个 property（故不属本项范围）。 */
    fun mgmt(name: String): Component =
        Component(
            name = name,
            description = null,
            type = ComponentType.PORT,
            operStatus = null,
            properties = mapOf("patch-version" to "1.0"),
        )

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

    fun missingProperty(
        component: String,
        propertyName: String,
    ): MissingPathKey = MissingPathKey.of(component, LedReading.leafPathOf(propertyName))
}

/** 检查项 10 的配置构造（属性名与角色表都来自配置）。 */
internal object CfgLed {
    /** 检查项 10 的配置（属性名与角色表都来自配置）。 */
    fun check10(
        properties: List<String>? = listOf("rx-port-fault", "tx-port-fault"),
        kind: String = "all_false",
        scopeRoles: List<String>? = listOf("BUSINESS"),
        roleRules: List<Map<String, Any?>>? = Cfg.DEVICE_ROLE_TABLE,
        notApplicable: List<String>? = null,
        missingDataPolicy: String? = null,
        includeRule: Boolean = true,
    ): Map<String, Any?> {
        val out = linkedMapOf<String, Any?>()
        if (includeRule) out[CheckConfigKeys.RULE] = linkedMapOf(CheckConfigKeys.KIND to kind)
        if (scopeRoles != null) {
            out[CheckConfigKeys.WHERE] = mapOf(CheckConfigKeys.PORT_ROLE to scopeRoles)
        }
        if (properties != null) out[PortFaultLedKeys.PROPERTIES] = properties
        if (roleRules != null) out[CheckConfigKeys.ROLE_RULES] = roleRules
        if (notApplicable != null) out[CheckConfigKeys.NOT_APPLICABLE_PORTS] = notApplicable
        if (missingDataPolicy != null) out[CheckConfigKeys.MISSING_DATA_POLICY] = missingDataPolicy
        return out
    }

    /** §3 的设备角色表里"业务口"这一条（检查项 10 的范围）。 */
    val BUSINESS_ROLE_ONLY: List<Map<String, Any?>> =
        listOf(
            mapOf("role" to "BUSINESS", "name_regex" to "^PORT-1-1-(B?[0-9]{1,3})$"),
        )

    /**
     * §3 的完整角色表（9 条规则，含 SR1/SR2/MONT/MONR/ST1-4 这些**非业务口**）。
     *
     * 用途：检查项 10 的 where.port_role 只覆盖 BUSINESS，于是这些被点名的口
     * 必须落 SKIPPED_ROLE（不属本项范围），而不是 DATA_MISSING（该查没读到）。
     */
    val DEVICE_ROLE_TABLE_FOR_TEN: List<Map<String, Any?>> = Cfg.DEVICE_ROLE_TABLE
}

internal fun runFaultLed(
    snapshot: DeviceSnapshot,
    config: Map<String, Any?>,
): List<CheckResult> = runItem(PortFaultLedCheckItem(), snapshot, config)
