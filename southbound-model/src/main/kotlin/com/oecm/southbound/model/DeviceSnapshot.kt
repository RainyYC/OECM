/*
 * OECM — southbound-model
 * §15 DeviceSnapshot —— 一次全量 get 的解析结果
 */
package com.oecm.southbound.model

import java.time.Instant

/**
 * 不透明设备引用。
 *
 * ⚠️ §6.2：会话与凭据仅由核心解析，插件在【类型层面】拿不到口令。
 *    本类型刻意不暴露任何 IP / 账号 / 凭据访问器。
 */
@JvmInline
value class DeviceRef(
    val opaqueId: String,
)

/**
 * 一次全量 get 的解析结果（§15）。
 *
 * ⚠️ 红线（§15）：
 *  1. CheckItem 【不得】自行发起 NETCONF 请求——一次全量 get 由核心完成并注入
 *     （§4.8 硬约束：284 口逐口 RPC 的 P95 外推达 10.7 分钟）。
 *  2. 不得在 run 内做跨设备的横向比较。
 *  3. 不得把 SKIPPED_* 静默吞掉。
 *  4. 判据阈值只能来自 CheckConfig。
 *  5. 端口角色判定规则由配置给出，不得按名字前缀猜（§11 B3）。
 */
data class DeviceSnapshot(
    val deviceRef: DeviceRef,
    val takenAt: Instant,
    val components: List<Component>,
    /** key = component name */
    val opticalPorts: Map<String, OpticalPort>,
    val crossLinks: List<CrossLink>,
    val alarms: List<Alarm>,
    /**
     * 拓扑登记（`huawei-dc-oxc-topology` 的 `topologies/topology`）：
     * **OXC 端口 ↔ 远端交换机端口**的映射，现场 126 条。
     *
     * ⚠️ 这是本模型对 §13.2 的一处【已知扩展】（已报 DOC-EXCHANGE）：
     *    §1.4 line 258 明确 `running` 顶层有 4 根（含 `topologies`），§6 line 636 也要求
     *    "需要槽位时从 topologies/映射表取"；但 §13.2 的 `DeviceSnapshot` 与
     *    §1.4 的"三次 RPC"（components / links / alarms）都把它漏了。
     *    补齐的理由是**判据需要它**：现场"已布纤但未开通"（带光 + 无交叉）用前三个
     *    数据源无法与"空闲口"区分 → 检查项 3 全量误报（126 条）。
     *    （`interfaces` 仍不解析：当前无判据需要，补数据源以判据需求为准。）
     *
     * ⚠️ 本字段**只提供事实**：拓扑里有没有这个口、远端信息是否已知。
     *    "空闲 / 已布纤 / 异常"一律是**检查项**的判断（§15 红线 4）。
     *
     * ⚠️ 缺省空表：拓扑取不到时**不会**静默变成空表 —— 取数层会拒绝产出快照
     *    （见 `engine` 的 SnapshotStep），因为"空表"与"没取到"在判据上完全相反。
     */
    val topologies: List<TopologyEntry> = emptyList(),
    /**
     * 本次未返回的叶路径 → 供 DATA_MISSING 判定。
     *
     * 键格式 = `"componentName|leafPath"`（§13.2 / §15）。
     *
     * ⚠️ 与 §13.2 原文 `Set<String>` 的一处【刻意收紧】：
     *    此处用 [MissingPathKey] 而非裸 String，使键格式无法被绕过——
     *    若允许裸 String，解析器与测试仍会各自手写拼串，解耦点形同虚设。
     *    MissingPathKey 的【唯一构造入口】是 MissingPathKey.of()。
     */
    val missingPaths: MissingPaths = emptySet(),
) {
    /** 便捷查询：某组件的某叶是否本次未返回。 */
    fun isMissing(
        componentName: String,
        leafPath: String,
    ): Boolean = MissingPathKey.of(componentName, leafPath) in missingPaths

    fun component(name: String): Component? = components.firstOrNull { it.name == name }

    fun opticalPort(componentName: String): OpticalPort? = opticalPorts[componentName]

    /** 该组件名对应的拓扑登记（若有）。⚠️ 只查事实，不判"该不该有"。 */
    fun topology(oxcPort: String): TopologyEntry? = topologies.firstOrNull { it.oxcPort == oxcPort }

    /**
     * 拓扑里登记、但快照的 `components` 里**查不到**的端口名（只如实报告）。
     *
     * ⚠️ 这不是"异常判定"，而是两个集合的**事实差集**：
     *    设备可能故意保留已下电板的拓扑登记，也可能只是本次少返了组件
     *    （那种情况会同时命中 `missingPaths`）。是否需要处置、算不算问题，
     *    由检查项按 §14 配置判定 —— 解析/模型层自行判异常会让
     *    "设备少返一个组件"升级成整份快照作废。
     */
    fun topologyPortsAbsentFromComponents(): List<String> =
        topologies.map { it.oxcPort }.filter { component(it) == null }

    /** 按 §1.2 角色表取板卡：description == 板型码。 */
    fun componentsByModel(modelCode: String): List<Component> = components.filter { it.description == modelCode }
}
