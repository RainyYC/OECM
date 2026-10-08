/*
 * NMLite — southbound-model
 * §15 DeviceSnapshot —— 一次全量 get 的解析结果
 */
package com.nmlite.southbound.model

import java.time.Instant

/**
 * 不透明设备引用。
 *
 * ⚠️ §6.2：会话与凭据仅由核心解析，插件在【类型层面】拿不到口令。
 *    本类型刻意不暴露任何 IP / 账号 / 凭据访问器。
 */
@JvmInline
value class DeviceRef(val opaqueId: String)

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
    fun isMissing(componentName: String, leafPath: String): Boolean =
        MissingPathKey.of(componentName, leafPath) in missingPaths

    fun component(name: String): Component? = components.firstOrNull { it.name == name }

    fun opticalPort(componentName: String): OpticalPort? = opticalPorts[componentName]

    /** 按 §1.2 角色表取板卡：description == 板型码。 */
    fun componentsByModel(modelCode: String): List<Component> =
        components.filter { it.description == modelCode }
}
