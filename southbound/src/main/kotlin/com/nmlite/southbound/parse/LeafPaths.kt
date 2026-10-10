/*
 * NMLite — southbound / parse
 * missingPaths 的 leafPath 常量表（A/B 解耦点的【唯一书写来源】）
 *
 * ⚠️ 为什么要有这个文件：
 *    missingPaths 的键格式是 A（解析器）与 B（fixtures/断言）逐字对齐的地方。
 *    若两边各自在代码里手写 "optical-port/state/input-power" 这样的字符串，
 *    任何一处拼写差异都会表现为"断言莫名其妙地红"，且看不出是拼串问题。
 *    把路径集中为常量后，双方引用同一份字面量，差异只剩"是否引用了它"。
 *
 * ⚠️ 粒度规则（已由 Lead 裁决，逐字遵守）：
 *    leafPath 一律到【叶名 / 容器名】，【不含 /instant】。
 *      ✓ "optical-port/state/input-power"
 *      ✗ "optical-port/state/input-power/instant"
 *    理由：input-power 是【容器】（instant/min/max/interval 是其子叶），
 *    缺失的粒度是"整个容器不存在"。设备也从未出现过
 *    "instant 缺失但 min/max 存在"的形态。
 */
package com.nmlite.southbound.parse

internal object LeafPaths {

    // ========================================================================
    // 组件级（components/component/...）—— 与检查项 1/2 相关，均为 §13.2 的"必"
    // ========================================================================

    /** state/type —— oc-platform-types:* 取值；驱动端口/板卡角色判断的数据依据。 */
    const val STATE_TYPE = "state/type"

    /** state/oper-status —— 检查项 2（== ACTIVE）。 */
    const val STATE_OPER_STATUS = "state/oper-status"

    /** state/description —— 检查项 1（板型码，如 P1OM256）。
     *  ⚠️ §13.2 标"板卡:必 / 端口:选"，但解析层【不】按类型区分：
     *    存在性判断与角色判断分离（Lead 裁决），端口类缺席同样如实记入，
     *    由检查层查 §14 配置决定是 SKIPPED_ROLE 还是 DATA_MISSING。 */
    const val STATE_DESCRIPTION = "state/description"

    /** state/temperature/instant —— 单位【摄氏度】。容器路径，不含 /instant 之外的子叶。 */
    const val STATE_TEMPERATURE = "state/temperature"

    // ========================================================================
    // 光口（component/optical-port/...）—— 检查项 3/4/6/9/10
    // ========================================================================

    /** optical-port 容器本身（板卡/机框没有它）。 */
    const val OPTICAL_PORT = "optical-port"

    /** 容器本身：光学状态快照。 */
    const val OPTICAL_PORT_STATE = "optical-port/state"

    /** 容器本身：光口配置（sentry-config 挂在这里）。 */
    const val OPTICAL_PORT_CONFIG = "optical-port/config"

    /** 检查项 3：输入光功率（dBm，不缩放）。 */
    const val INPUT_POWER = "optical-port/state/input-power"

    /** 检查项 4/6：输出光功率（dBm，不缩放）。 */
    const val OUTPUT_POWER = "optical-port/state/output-power"

    /** optical-port/state/link-state（华为扩展，dc-oxc-interface）。
     *  ⚠️ 不参与任何交叉 UP/DOWN 判定（§13.3 红线 2）。 */
    const val LINK_STATE = "optical-port/state/link-state"

    /** 4 个衰减叶（dc-oxc-interface，单位 0.1dBm → 已 ÷10）。 */
    const val INFIBER_ABSOLUTE_ATTEN = "optical-port/state/infiber-absolute-atten"
    const val INFIBER_RELATIVE_ATTEN = "optical-port/state/infiber-relative-atten"
    const val OUTFIBER_ABSOLUTE_ATTEN = "optical-port/state/outfiber-absolute-atten"
    const val OUTFIBER_RELATIVE_ATTEN = "optical-port/state/outfiber-relative-atten"

    /** 哨兵配置容器（list，key = dir，故每个口恒有 in/out 两条）。 */
    const val SENTRY_CONFIG = "optical-port/config/sentry-config"
    const val SENTRY_STATE = "optical-port/config/sentry-config/sentry-state"

    /** 检查项 10：灭灯属性（值保持 String，解析层不做 true/false 语义转换）。 */
    const val PROPERTY_RX_PORT_FAULT = "properties/property[rx-port-fault]/state/value"
    const val PROPERTY_TX_PORT_FAULT = "properties/property[tx-port-fault]/state/value"

    // ========================================================================
    // 阈值（component/config/thresholds，dc-oxc-interface）—— 单位 0.1dBm → dBm
    //
    // ⚠️ 位置易错：YANG 的 augment 挂在 component/config（不是 optical-port/config），
    //    但模型字段落在 OpticalPort 上。§4.1 样本印证：thresholds 是 component/config 的子元素。
    // ========================================================================
    const val THRESHOLDS = "config/thresholds"

    /** YANG 中这两个叶 mandatory true —— 出现在已存在的 thresholds 条目里却读不到，属真缺失。 */
    const val THRESHOLD_HIGH = "config/thresholds/high-threshold-val"
    const val THRESHOLD_LOW = "config/thresholds/low-threshold-val"

    // ========================================================================
    // 激光器偏置电流（transceiver/state，platform/transceiver 命名空间）
    //
    // ⚠️ 检查项 5 的数据源。见报告：§13.2 的 OpticalPort 没有承载该值的字段，
    //    解析层只能记录其缺失，无法存放其取值（契约缺口）。
    // ========================================================================
    const val LASER_BIAS_CURRENT = "transceiver/state/laser-bias-current"

    // ========================================================================
    // 交叉（huawei-dc-oxc-cross / links/link/...）
    //
    // ⚠️ 键的 componentName 取 list key = src-port（§3 定义 key "src-port"）。
    //    整条 link 缺席 = 无交叉（不是缺失）；link 存在时两个 state 叶恒在。
    // ========================================================================
    const val LINK_SRC_PORT = "links/link/src-port"
    const val LINK_DST_PORT = "links/link/dst-port"
    const val LINK_CROSS_MODE = "links/link/cross-mode"
    const val LINK_SRC_DST_STATE = "links/link/src-dst-state"
    const val LINK_DST_SRC_STATE = "links/link/dst-src-state"
    const val LINK_SRC_DST_ABS_ATTEN = "links/link/src-dst-absolute-atten"
    const val LINK_SRC_DST_REL_ATTEN = "links/link/src-dst-relative-atten"
    const val LINK_DST_SRC_ABS_ATTEN = "links/link/dst-src-absolute-atten"
    const val LINK_DST_SRC_REL_ATTEN = "links/link/dst-src-relative-atten"

    // ========================================================================
    // 拓扑（huawei-dc-oxc-topology 的 topologies/topology/...）
    // ⚠️ 键的 componentName 用 list key = oxc-port（与 links 用 src-port 同一惯例）。
    // ========================================================================

    /** list key：oxc-port（leafref 到组件名；**不透明字符串**，不 parse 槽位语义）。 */
    const val TOPOLOGY_OXC_PORT = "topologies/topology/oxc-port"

    /** switch-port 容器本身（远端信息）。现场形态是"存在但全零"，缺席也归"远端未填"。 */
    const val TOPOLOGY_SWITCH_PORT = "topologies/topology/switch-port"

    // --- 远端信息 7 叶（YANG grouping remote-info）---
    // ⚠️ 这里记的是"叶本次未返回"，与"叶存在但值为零"是两件事：
    //    两者都导致 remote == null，但只有前者会进 missingPaths，据此可分辨
    //    "设备没返这个叶"与"设备返了零值/空串"。
    const val TOPOLOGY_REMOTE_SN_ID = "topologies/topology/switch-port/sn-id"
    const val TOPOLOGY_REMOTE_NE_IP = "topologies/topology/switch-port/ne-ip"
    const val TOPOLOGY_REMOTE_POD_ID = "topologies/topology/switch-port/pod-id"
    const val TOPOLOGY_REMOTE_FRAME_ID = "topologies/topology/switch-port/frame-id"
    const val TOPOLOGY_REMOTE_SLOT_ID = "topologies/topology/switch-port/slot-id"
    const val TOPOLOGY_REMOTE_SUBCARD_ID = "topologies/topology/switch-port/subcard-id"
    const val TOPOLOGY_REMOTE_PORT_ID = "topologies/topology/switch-port/port-id"

    // ========================================================================
    // 告警（system/alarms/alarm/...）
    // ========================================================================

    /** 检查项 7 的数据源；模型字段非空，缺失即该条告警无法表达。 */
    const val ALARM_TYPE_ID = "system/alarms/alarm/state/type-id"
}
