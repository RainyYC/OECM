/*
 * NMLite — engine
 * 巡检取数的三个 RPC 过滤（§2 的"数据根"映射）
 *
 * ============================================================================
 * 【为什么是三个，而不是一个或 284 个】
 *
 * §2 明确纠正过一个误导性的 scope 描述："components/component/… 下"并不覆盖全部：
 *   - 检查项 7（当前告警）在 **system** 根
 *   - 检查项 11（光口使用）在 **links** 根（huawei 私有，与 components 并列）
 * 故一次巡检 = **三次**不同子树的 RPC，由核心合并成一份 [DeviceSnapshot]。
 *
 * ⚠️⚠️ 【禁止逐口 RPC —— 这是硬约束，不是优化建议】
 *   §2 filter 策略 2 / §4.8 实测：284 口逐口过滤外推 **P95 640s（10.7 分钟）**，
 *   且会压满设备 RPC 队列并触发并发错误。
 *   本对象只提供这**三个**模板，且刻意不提供"按端口名过滤"的入口 ——
 *   没有那个入口，就没有人能把"一次全量"顺手拆成 N 次按口请求。
 *   （§1.4-2 实测设备不支持叶子值过滤，所以"只取某个口"在客户端侧也无从表达。）
 * ============================================================================
 */
package com.nmlite.engine

import com.nmlite.plugin.Rpc
import com.nmlite.southbound.transport.netconf.NetconfRpcTemplates

/**
 * 巡检需要的三份数据（与 [com.nmlite.southbound.model.DeviceSnapshot] 的字段一一对应）。
 *
 * ⚠️ 枚举顺序 = RPC 发送顺序，也 = 失败时的报告顺序。首步 components 最大（实测 ~652KB/4.6s），
 *    它的成功与否决定后面还有没有必要发；links/alarms 小得多。
 */
enum class SnapshotStep(
    /** 日志与错误信息里用的短名（**不用**中文，避免排查时中英混排对不上）。 */
    val wire: String,
) {
    /** 1. 组件 / 光口 / 功率 / 阈值（openconfig platform）。 */
    COMPONENTS("components"),

    /** 2. 交叉链路（huawei 私有 oxc-cross）—— **交叉感知的唯一数据源**。 */
    CROSS_LINKS("links"),

    /** 3. 当前告警（openconfig system）。 */
    ALARMS("alarms"),
}

/**
 * §2 的三次全量取数模板。
 *
 * 三者都是**整棵子树**（不是按对象过滤），返回的报文交给
 * [com.nmlite.southbound.parse.NetconfXmlParser] 解析。message-id 由传输层注入
 * （见 southbound 的 `NetconfSessionProtocol.rpc`），故这里不写 —— 写了反而会被替换掉。
 */
object InspectionFilters {

    /** openconfig platform（components / optical-ports / transceiver）。 */
    const val NS_OC_PLATFORM: String = "http://openconfig.net/yang/platform"

    /** openconfig system（alarms）。 */
    const val NS_OC_SYSTEM: String = "http://openconfig.net/yang/system"

    /** huawei 私有交叉模型（links）。 */
    const val NS_HW_DC_OXC_CROSS: String = "urn:huawei:params:xml:ns:yang:oxc-cross"

    /**
     * RPC 标签（进日志与测试断言）。
     *
     * ⚠️ 这些标签是测试**唯一**能用来断言"到底发了几次、取了什么"的东西，
     *    改标签会让"三次 RPC"的证据失效（而那正是本模块最要紧的性能约束）。
     */
    const val LABEL_COMPONENTS: String = "get-components-full"
    const val LABEL_CROSS_LINKS: String = "get-cross-links"
    const val LABEL_ALARMS: String = "get-alarms"

    /** 1. 全量 components（**一次**取回全部 296 个组件 + 284 个光口）。 */
    fun components(): Rpc = Rpc(
        xml = NetconfRpcTemplates.get("""<components xmlns="$NS_OC_PLATFORM"/>"""),
        label = LABEL_COMPONENTS,
    )

    /**
     * 2. 交叉 links。
     *
     * ⚠️ 这是 [SnapshotStep.CROSS_LINKS]，取不到时的语义见
     *    [CrossLinksUnavailableException]：**不得降级成"无交叉"**。
     */
    fun crossLinks(): Rpc = Rpc(
        xml = NetconfRpcTemplates.get("""<links xmlns="$NS_HW_DC_OXC_CROSS"/>"""),
        label = LABEL_CROSS_LINKS,
    )

    /** 3. 当前告警（设备当前为空，返回 `<data/>` 是**正常态**，不是错误，§4.3）。 */
    fun alarms(): Rpc = Rpc(
        xml = NetconfRpcTemplates.get("""<system xmlns="$NS_OC_SYSTEM"><alarms/></system>"""),
        label = LABEL_ALARMS,
    )

    /** 按步骤取模板（让 [NetconfSnapshotLoader] 的循环保持单一形状）。 */
    fun of(step: SnapshotStep): Rpc = when (step) {
        SnapshotStep.COMPONENTS -> components()
        SnapshotStep.CROSS_LINKS -> crossLinks()
        SnapshotStep.ALARMS -> alarms()
    }
}
