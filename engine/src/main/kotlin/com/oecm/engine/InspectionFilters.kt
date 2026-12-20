/*
 * OECM — engine
 * 巡检取数的四个 RPC 过滤（§2 的"数据根"映射 + 一处已知扩展）
 *
 * ============================================================================
 * 【为什么是四个，而不是一个或 284 个】
 *
 * §2 明确纠正过一个误导性的 scope 描述："components/component/… 下"并不覆盖全部：
 *   - 检查项 7（当前告警）在 **system** 根
 *   - 检查项 11（光口使用）在 **links** 根（huawei 私有，与 components 并列）
 *   - ★ **第 4 个根 topologies**（huawei oxc-topology）：§1.4 line 258 早已写明
 *     running 顶层有 4 根（含 topologies 126 条），§6 line 636 也要求"需要槽位时从
 *     topologies/映射表取"，但"三次 RPC"的口径把它漏了。
 *     补它的理由不是"把顶层都拉一遍"，而是**判据需要**：现场"已布纤但未开通"
 *     （带光 + 无交叉）用前三个根无法与"空闲口"区分 → 检查项 3 全量误报 126 条。
 * 故一次巡检 = **四次**不同子树的 RPC，由核心合并成一份 [DeviceSnapshot]。
 *
 * ⚠️⚠️ 【禁止逐口 RPC —— 这是硬约束，不是优化建议】
 *   §2 filter 策略 2 / §4.8 实测：284 口逐口过滤外推 **P95 640s（10.7 分钟）**，
 *   且会压满设备 RPC 队列并触发并发错误。
 *   本对象只提供这**四个**模板，且刻意不提供"按端口名过滤"的入口 ——
 *   没有那个入口，就没有人能把"一次全量"顺手拆成 N 次按口请求。
 *   （§1.4-2 实测设备不支持叶子值过滤，所以"只取某个口"在客户端侧也无从表达。）
 * ============================================================================
 */
package com.oecm.engine

import com.oecm.plugin.Rpc
import com.oecm.southbound.transport.netconf.NetconfRpcTemplates

/**
 * 巡检需要的三份数据（与 [com.oecm.southbound.model.DeviceSnapshot] 的字段一一对应）。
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

    /**
     * 3. 拓扑登记（huawei 私有 oxc-topology）—— OXC 端口 ↔ 远端 NE 的映射。
     *
     * ⚠️ 与 CROSS_LINKS 是**两个独立事实**：交叉 = 矩阵内导通；拓扑 = 已布纤的端口。
     *    现场 links=0 而 topologies=126（已布纤未开通）是**真实成立**的状态。
     *    把两者混为一谈正是 126 条误报的来源（详见 `TopologyEntry` 的 KDoc）。
     */
    TOPOLOGIES("topologies"),

    /** 4. 当前告警（openconfig system）。 */
    ALARMS("alarms"),
}

/**
 * §2 的三次全量取数模板。
 *
 * 三者都是**整棵子树**（不是按对象过滤），返回的报文交给
 * [com.oecm.southbound.parse.NetconfXmlParser] 解析。message-id 由传输层注入
 * （见 southbound 的 `NetconfSessionProtocol.rpc`），故这里不写 —— 写了反而会被替换掉。
 */
object InspectionFilters {
    /** openconfig platform（components / optical-ports / transceiver）。 */
    const val NS_OC_PLATFORM: String = "http://openconfig.net/yang/platform"

    /** openconfig system（alarms）。 */
    const val NS_OC_SYSTEM: String = "http://openconfig.net/yang/system"

    /** huawei 私有交叉模型（links）。 */
    const val NS_HW_DC_OXC_CROSS: String = "urn:huawei:params:xml:ns:yang:oxc-cross"

    /** huawei 私有拓扑模型（topologies / switch-port / oxc-port）。 */
    const val NS_HW_DC_OXC_TOPOLOGY: String = "urn:huawei:params:xml:ns:yang:oxc-topology"

    /**
     * RPC 标签（进日志与测试断言）。
     *
     * ⚠️ 这些标签是测试**唯一**能用来断言"到底发了几次、取了什么"的东西，
     *    改标签会让"三次 RPC"的证据失效（而那正是本模块最要紧的性能约束）。
     */
    const val LABEL_COMPONENTS: String = "get-components-full"
    const val LABEL_CROSS_LINKS: String = "get-cross-links"
    const val LABEL_TOPOLOGIES: String = "get-topologies"
    const val LABEL_ALARMS: String = "get-alarms"

    /** 1. 全量 components（**一次**取回全部 296 个组件 + 284 个光口）。 */
    fun components(): Rpc =
        Rpc(
            xml = NetconfRpcTemplates.get("""<components xmlns="$NS_OC_PLATFORM"/>"""),
            label = LABEL_COMPONENTS,
        )

    /**
     * 2. 交叉 links。
     *
     * ⚠️ 这是 [SnapshotStep.CROSS_LINKS]，取不到时的语义见
     *    [CrossLinksUnavailableException]：**不得降级成"无交叉"**。
     */
    fun crossLinks(): Rpc =
        Rpc(
            xml = NetconfRpcTemplates.get("""<links xmlns="$NS_HW_DC_OXC_CROSS"/>"""),
            label = LABEL_CROSS_LINKS,
        )

    /**
     * 3. 拓扑登记（整棵 topologies 子树）。
     *
     * ⚠️ 与 links 一样是**整棵子树**取数：不得按 oxc-port 逐个过滤
     *    （那就是 §4.8 禁止的逐口路径，284 口 P95 640s）。
     */
    fun topologies(): Rpc =
        Rpc(
            xml = NetconfRpcTemplates.get("""<topologies xmlns="$NS_HW_DC_OXC_TOPOLOGY"/>"""),
            label = LABEL_TOPOLOGIES,
        )

    /** 4. 当前告警（设备当前为空，返回 `<data/>` 是**正常态**，不是错误，§4.3）。 */
    fun alarms(): Rpc =
        Rpc(
            xml = NetconfRpcTemplates.get("""<system xmlns="$NS_OC_SYSTEM"><alarms/></system>"""),
            label = LABEL_ALARMS,
        )

    /** 按步骤取模板（让 [NetconfSnapshotLoader] 的循环保持单一形状）。 */
    fun of(step: SnapshotStep): Rpc =
        when (step) {
            SnapshotStep.COMPONENTS -> components()
            SnapshotStep.CROSS_LINKS -> crossLinks()
            SnapshotStep.TOPOLOGIES -> topologies()
            SnapshotStep.ALARMS -> alarms()
        }
}
