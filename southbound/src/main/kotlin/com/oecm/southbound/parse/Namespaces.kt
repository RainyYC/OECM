/*
 * OECM — southbound / parse
 * 命名空间常量（§3 华为专有 4 模块 + OpenConfig 族 + NETCONF base）
 *
 * ⚠️ 为什么把 URI 全部集中在这里，而不是散落在解析代码里：
 *    本阶段的核心难点是【同名叶在不同 ns 下语义不同】。例如：
 *      - optical-port/state/link-state 与 4 个 atten 叶均来自 dc-oxc-interface
 *      - input-power / output-power 来自 transport-line-common
 *      - laser-bias-current 位于 platform/transceiver/state 下
 *    若把这些 URI 写在调用点，任何一处笔误都会退化成"按 local name 匹配"，
 *    而那正是契约明令禁止的做法。集中定义后，URI 只可能写错一次。
 */
package com.oecm.southbound.parse

/** NETCONF base 1.0 —— <data> / <rpc-reply> / <rpc-error> 都在此 ns 下。 */
internal const val NS_NETCONF_BASE = "urn:ietf:params:xml:ns:netconf:base:1.0"

/** openconfig-platform —— components / component / properties / state(组件级)。 */
internal const val NS_OC_PLATFORM = "http://openconfig.net/yang/platform"

/** openconfig-platform-types —— state/type 与 state/oper-status 的【取值前缀】。 */
internal const val NS_OC_PLATFORM_TYPES = "http://openconfig.net/yang/platform-types"

/** openconfig-transport-line-common —— optical-port 容器与 input/output-power。 */
internal const val NS_OC_LINE_COMMON = "http://openconfig.net/yang/transport-line-common"

/** openconfig-platform-transceiver —— transceiver / laser-bias-current。 */
internal const val NS_OC_TRANSCEIVER = "http://openconfig.net/yang/platform/transceiver"

/** openconfig-system —— system / alarms。 */
internal const val NS_OC_SYSTEM = "http://openconfig.net/yang/system"

// ============================================================================
// 华为专有 4 模型（§3）
// ============================================================================

/** huawei-dc-oxc-interface —— thresholds / sentry-config / link-state / atten 叶。 */
internal const val NS_HW_DC_OXC_INTERFACE = "urn:huawei:params:xml:ns:yang:dc-oxc-interface"

/** huawei-dc-oxc-cross —— links / link / 交叉 state 叶。 */
internal const val NS_HW_DC_OXC_CROSS = "urn:huawei:params:xml:ns:yang:oxc-cross"

/** huawei-dc-oxc-topology —— topologies/topology（OXC 端口 ↔ 远端 NE 映射，第 4 个数据源）。 */
internal const val NS_HW_DC_OXC_TOPOLOGY = "urn:huawei:params:xml:ns:yang:oxc-topology"

/** huawei-dc-oxc-types —— 仅定义 typedef，不出现在 wire 上。 */
internal const val NS_HW_DC_OXC_TYPES = "urn:huawei:params:xml:ns:yang:types"

// ============================================================================
// 模型值的命名空间前缀（取值形如 oc-platform-types:ACTIVE）
// ============================================================================

internal const val PREFIX_OC_PLATFORM_TYPES = "oc-platform-types"

// ============================================================================
// 断言用：确认上述常量与 §3 的 YANG namespace 语句一致
// ============================================================================
internal object NamespaceSelfCheck {
    /** 供单测引用的 (模块名 → namespace) 快照，防止常量被误改。 */
    val ALL: Map<String, String> =
        linkedMapOf(
            "ietf-netconf" to NS_NETCONF_BASE,
            "openconfig-platform" to NS_OC_PLATFORM,
            "openconfig-platform-types" to NS_OC_PLATFORM_TYPES,
            "openconfig-transport-line-common" to NS_OC_LINE_COMMON,
            "openconfig-platform-transceiver" to NS_OC_TRANSCEIVER,
            "openconfig-system" to NS_OC_SYSTEM,
            "huawei-dc-oxc-interface" to NS_HW_DC_OXC_INTERFACE,
            "huawei-dc-oxc-cross" to NS_HW_DC_OXC_CROSS,
            "huawei-dc-oxc-topology" to NS_HW_DC_OXC_TOPOLOGY,
            "huawei-dc-oxc-types" to NS_HW_DC_OXC_TYPES,
        )
}
