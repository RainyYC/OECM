/*
 * OECM — plugin-checkitem (test)
 * 检查项 9（哨兵检测状态）的夹具：sentry-config 的口与配置构造
 *
 * ============================================================================
 * 【为什么夹具要把 in/out **两条**与 missingPaths **都**能摆出来】
 *
 *   §3 的 YANG 原文：`sentry-config` 是 **list，key = `dir`**，`sentry-state` 与 key 叶**同级**，
 *   且 §1.3 说业务口**恒有 in/out 两条**。判据里最容易写错的三处都只能用夹具分别摆出来：
 *     · 只读了一条（out）就下结论；
 *     · 把"整块 sentry-config 缺席"与"某一方向的条目缺席"混成一种；
 *     · 把"没读到"当成 NORMAL 或当成故障。
 *   故 [SentryFx] 提供 in/out 的独立可空参数，以及"整块缺席 / 单方向缺席"两种 missingPaths 形态。
 * ============================================================================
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
import com.oecm.southbound.model.SentryConfig
import com.oecm.southbound.model.SentryDirection
import com.oecm.southbound.model.SentryState
import java.time.Instant

internal object SentryFx {
    /** 一个光口组件（本项只读它的 optical-port/config/sentry-config）。 */
    fun component(
        name: String,
        properties: Map<String, String> = emptyMap(),
    ): Component =
        Component(
            name = name,
            description = null,
            type = ComponentType.PORT,
            operStatus = null,
            properties = properties,
        )

    /**
     * 一个口的 optical-port 容器。
     *
     * @param inState null = 该方向的条目**不在快照里**（缺席，不是 NORMAL）
     * @param outState 同上
     */
    fun port(
        name: String,
        inState: SentryState? = SentryState.NORMAL,
        outState: SentryState? = SentryState.NORMAL,
    ): OpticalPort {
        val configs = ArrayList<SentryConfig>(2)
        inState?.let { configs += SentryConfig(SentryDirection.IN, it) }
        outState?.let { configs += SentryConfig(SentryDirection.OUT, it) }
        return OpticalPort(ownerComponent = name, sentryConfig = configs)
    }

    /** 全部正常的业务口（in/out 都是 NORMAL）。 */
    fun healthy(name: String): Pair<Component, OpticalPort> = component(name) to port(name)

    fun snapshot(
        ports: Map<String, OpticalPort>,
        components: List<Component> = ports.keys.map { component(it) },
        missing: Set<MissingPathKey> = emptySet(),
        links: List<CrossLink> = emptyList(),
    ): DeviceSnapshot =
        DeviceSnapshot(
            deviceRef = DeviceRef("OXC-1"),
            takenAt = Instant.parse("2026-01-01T00:00:00Z"),
            components = components,
            opticalPorts = ports,
            crossLinks = links,
            alarms = emptyList(),
            missingPaths = missing,
        )

    /** 解析层对"整块 sentry-config 缺席"记的键（与 `LeafPaths.SENTRY_CONFIG` 逐字一致）。 */
    fun missingWholeConfig(component: String): MissingPathKey =
        MissingPathKey.of(component, SentryStateKeys.LEAF_SENTRY_CONFIG)

    /** 解析层对"某条 sentry-state 读不到/取值不被模型收录"记的键（同 `LeafPaths.SENTRY_STATE`）。 */
    fun missingStateLeaf(component: String): MissingPathKey =
        MissingPathKey.of(component, SentryStateKeys.LEAF_SENTRY_STATE)
}

/** 检查项 9 的配置构造（判据与容忍集合都来自配置）。 */
internal object CfgSentry {
    /** §14.3 里"业务口"这一条角色规则（检查项 9 的范围）。 */
    val BUSINESS_ROLE_ONLY: List<Map<String, Any?>> =
        listOf(
            mapOf("role" to "BUSINESS", "name_regex" to "^PORT-1-1-(B?[0-9]{1,3})$"),
        )

    fun check9(
        kind: String? = "equals",
        value: String? = "NORMAL",
        /** 缺省只含业务口规则：多数用例只关心"业务口这一个口"的结论（范围相关的用例显式传全表）。 */
        scopeRoles: List<String>? = listOf("BUSINESS"),
        roleRules: List<Map<String, Any?>>? = BUSINESS_ROLE_ONLY,
        notApplicable: List<String>? = null,
        /** null = **不写**这个键（此时本项用 §4.7 的缺省容忍集）；空列表 = 显式不容忍。 */
        tolerate: List<String>? = null,
        missingDataPolicy: String? = null,
        includeRule: Boolean = true,
    ): Map<String, Any?> {
        val rule = linkedMapOf<String, Any?>()
        if (kind != null) rule[CheckConfigKeys.KIND] = kind
        if (value != null) rule[CheckConfigKeys.VALUE] = value

        val out = linkedMapOf<String, Any?>()
        if (includeRule) out[CheckConfigKeys.RULE] = rule
        if (scopeRoles != null) out[CheckConfigKeys.WHERE] = mapOf(CheckConfigKeys.PORT_ROLE to scopeRoles)
        if (roleRules != null) out[CheckConfigKeys.ROLE_RULES] = roleRules
        if (notApplicable != null) out[CheckConfigKeys.NOT_APPLICABLE_PORTS] = notApplicable
        if (tolerate != null) out[SentryStateKeys.TOLERATE] = tolerate
        if (missingDataPolicy != null) out[CheckConfigKeys.MISSING_DATA_POLICY] = missingDataPolicy
        return out
    }
}

internal fun runSentry(
    snapshot: DeviceSnapshot,
    config: Map<String, Any?>,
): List<CheckResult> = runItem(SentryStateCheckItem(), snapshot, config)
