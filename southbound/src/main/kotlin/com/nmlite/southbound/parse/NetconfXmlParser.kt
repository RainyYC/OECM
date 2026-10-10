/*
 * NMLite — southbound
 * 解析层契约（A/B 解耦点）
 *
 * ⚠️ 本文件是【团队解耦的编译期契约】：
 *    - A（解析器实现）产出这些类型
 *    - B（fixtures + 断言）只依赖这些类型与 missingPaths 键格式写断言
 *    双方都不需要看对方内部实现。契约一旦变更，两边同时编译失败——
 *    这是刻意的：让分歧在编译期暴露，而不是在联调时。
 *
 * 本契约已冻结，变更须走评审。
 */
package com.nmlite.southbound.parse

import com.nmlite.southbound.model.Alarm
import com.nmlite.southbound.model.Component
import com.nmlite.southbound.model.CrossLink
import com.nmlite.southbound.model.MissingPathKey
import com.nmlite.southbound.model.MissingPaths
import com.nmlite.southbound.model.OpticalPort
import com.nmlite.southbound.model.TopologyEntry

/**
 * 单次解析的产物：模型对象 + 本次未返回的叶路径。
 *
 * ⚠️ [missingPaths] 只有【一种】语义：**该叶本次未返回**。
 *    它【不】表达角色语义，也不区分「角色本无此叶」与「异常缺失」。
 *
 *    为什么第三态不属于解析层：若要求「字段 null 且不命中 missingPaths」表示
 *    「角色本就没有此叶」（如 MONT 口无 output-power），解析层就必须预知
 *    「这个口该有哪些叶」——其唯一依据是**端口名**，而 §15 红线 5 明令
 *    不得按名字前缀猜（命名规则泛化性未知，§11 B3）。
 *    故该状态【无法在解析层合法产出】。
 *
 *    判定责任分工：
 *      - 解析层：叶是否存在。不存在 → null 且如实记入 missingPaths。
 *      - 检查层：查 §14 配置。该角色本就不该有此叶 → SKIPPED_ROLE；
 *                              否则                  → DATA_MISSING（§13.4）。
 *        注意：检查层判断「角色本无此叶」的依据是**配置**，
 *        不是「该叶不在 missingPaths 里」。
 *
 *    举例（MONT 口只有 input-power、无 output-power 叶）：
 *      opticalPorts["PORT-1-1-MONT"].outputPower == null，且该键命中 missingPaths。
 *      检查层据 §14 得知 MONT 是纯接收口 → 报 SKIPPED_ROLE，而不是 DATA_MISSING。
 */
data class ParseOutcome<T>(
    val value: T,
    val missingPaths: MissingPaths = emptySet(),
)

/**
 * 解析器对外契约。
 *
 * 实现约束（不得违反）：
 *  1. 【单位归一化在解析层完成】。0.1dBm 类型叶子（thresholds 的 high/low-threshold-val、
 *     infiber/outfiber 的 absolute/relative-atten）在此层立即 ÷10，且必须走
 *     BigDecimal.movePointLeft(1) —— 134.0→13.4 无法用二进制浮点精确表示。
 *     出口一律 dBm；业务层不得出现第二种单位（§1.4-6）。
 *  2. 【幂等/无状态】。解析器不得持有设备状态，同一输入必得同一输出。
 *  3. 【不得抛异常处理"未识别值"】。未知枚举值/缺失叶应记入 missingPaths 或归
 *     兜底枚举，只有【结构性错误】（畸形 XML、rpc-error）才抛 [ParseException]。
 *     理由：设备的枚举全集未知（§11 B2/B3），把未知值当异常会让新固件直接击穿引擎。
 */
interface NetconfXmlParser {

    /**
     * 解析全量 <components/> 响应。
     *
     * ⚠️ 一次全量 get 同时产出 components 与 opticalPorts（§2 filter 策略 2：
     *    在同一份全量响应上评估全部检查项）。
     */
    fun parseComponents(xml: String): ComponentsParseResult

    /** 解析交叉 links 响应（huawei-dc-oxc-cross）。 */
    fun parseCrossLinks(xml: String): ParseOutcome<List<CrossLink>>

    /** 解析告警响应（system/alarms）。 */
    fun parseAlarms(xml: String): ParseOutcome<List<Alarm>>

    /**
     * 解析拓扑响应（huawei-dc-oxc-topology 的 `topologies/topology`）。
     *
     * ⚠️ 这是本契约的一处【追加】（原本只有 components / crossLinks / alarms）。
     *    理由：现场"已布纤但未开通"（带光 + 无交叉）用前三份数据**无法**与
     *    "空闲口"区分 —— 那正是检查项 3 全量误报（126 条）的根因。
     *    详见 `TopologyEntry` 的 KDoc。
     *    接口新增方法会让所有实现类同步编译失败 —— 这是刻意的（分歧在编译期暴露，
     *    而不是在联调时）。
     *
     * ⚠️ 必须按命名空间 `urn:huawei:params:xml:ns:yang:oxc-topology` 定位，
     *    不得按 local name 匹配：`topology` 这类名字在其它根下也可能出现，
     *    按名字匹配会误取到别的子树而不报错。
     *
     * ⚠️ `oxc-port` 是不透明字符串（leafref 到组件名），**不要** parse 出槽位语义；
     *    引用到快照里不存在的组件也**只如实记录**（不抛、不判）。
     */
    fun parseTopologies(xml: String): ParseOutcome<List<TopologyEntry>>
}

/**
 * 全量 components 解析结果。
 *
 * @param components 全部组件（含板卡与端口），不含 name 前缀过滤——
 *                   §1.4-2 实测设备不支持叶子值过滤，故必须拉全量后由【客户端】过滤。
 * @param opticalPorts key = component name。仅含确有 optical-port 容器的组件。
 */
data class ComponentsParseResult(
    val components: List<Component>,
    val opticalPorts: Map<String, OpticalPort>,
    val missingPaths: MissingPaths = emptySet(),
)

/**
 * 解析失败。
 *
 * ⚠️ 仅用于【结构性错误】：畸形 XML、含 rpc-error、响应不符合 §3 模型。
 *    未识别枚举值、缺失叶【不】走此异常（见 [NetconfXmlParser] 约束 3）。
 */
class ParseException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * 键格式的便捷构造（转发到模型的唯一入口，避免实现者手写拼串）。
 */
internal fun missingKey(componentName: String, leafPath: String): MissingPathKey =
    MissingPathKey.of(componentName, leafPath)
