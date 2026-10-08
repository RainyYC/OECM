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

/**
 * 单次解析的产物：模型对象 + 本次未返回的叶路径。
 *
 * ⚠️ 解析层【只做存在性判断】，不判断「该不该缺」：
 *    叶不在响应里 → 字段 null，且**如实记入** [missingPaths]。
 *    解析层【不】区分「角色正常缺失」（如 MON 口无 output-power）
 *    与「异常缺失」——它没有端口角色知识，也不该有。
 *
 *    依据 §15 红线 5：端口角色的判定规则由【配置】给出，不得按名字前缀猜
 *    （命名规则泛化性未知，§11 B3）。故角色语义只存在于检查层。
 *
 *    判定责任分工：
 *      - 解析层：叶是否出现（存在性）
 *      - 检查层：查 §14 配置 → 该角色本就不该有此叶 = SKIPPED_ROLE
 *                             否则                  = DATA_MISSING（§13.4）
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
