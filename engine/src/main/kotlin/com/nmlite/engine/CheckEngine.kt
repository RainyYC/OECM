/*
 * NMLite — engine
 * 检查引擎：取快照 → 逐个跑检查项 → 聚合成巡检报告
 *
 * ⚠️ 本文件的签名是**冻结的接缝**：app 侧要立刻按它装配，另外两条工作线
 *    （检查项插件、配置链）也要按它对齐。改动前先报告 Lead。
 */
package com.nmlite.engine

import com.nmlite.plugin.CheckConfigView
import com.nmlite.plugin.CheckItem
import com.nmlite.plugin.Report
import com.nmlite.southbound.model.DeviceRef
import com.nmlite.southbound.model.DeviceSnapshot
import java.time.Instant

/**
 * 快照来源。
 *
 * ⚠️ 引擎**只依赖这一个接口**，不直接依赖会话与传输的实现——
 *    于是引擎的测试可以喂假快照（不需要设备、不需要 SSH），
 *    而真实实现在本模块的 [NetconfSnapshotLoader]（它用传输层 + 解析器）。
 */
fun interface SnapshotLoader {
    suspend fun load(device: DeviceRef): DeviceSnapshot
}

/**
 * 一个待执行的检查项。
 *
 * @param checkId §2 的编号 "1".."12"（与 [CheckItem.id] 一致）
 * @param item 插件提供的检查项实例
 * @param config §14 中**本 check** 的配置节（阈值只能来自它，§15 红线 4）
 * @param enabled 是否启用。§2 的 #8/#9 是写路径、**默认 disabled**——
 *        引擎对它们是"保留配置入口但不执行"，不是"没实现"。
 */
data class CheckRun(
    val checkId: String,
    val item: CheckItem,
    val config: CheckConfigView,
    val enabled: Boolean = true,
)

/**
 * 巡检报告。
 *
 * @param reports 实际跑出结果的检查项（按 [CheckRun] 的入参顺序）
 * @param notRun **没有跑**的检查项及原因。
 *        ⚠️ 必须显式列出，不能静默省略：运维看到"报告里只有 8 项"时，
 *        需要知道另外 4 项是"没实现"、"配置关了"还是"跑了但失败了"——
 *        三者的处置完全不同。
 */
data class InspectionReport(
    val device: DeviceRef,
    val startedAt: Instant,
    val reports: List<Report>,
    val notRun: List<NotRun>,
) {
    data class NotRun(val checkId: String, val reason: NotRunReason, val detail: String? = null)

    /**
     * 未执行的原因分类。
     *
     * ⚠️ 刻意分成这几种而不是一个自由文本：它们的**处置不同**——
     *    DISABLED_BY_CONFIG 是运维自己的选择；NO_IMPLEMENTATION 是待补齐；
     *    FAILED 是缺陷；SKIPPED_BY_ITEM 是检查项自己判定的"本设备不适用"。
     */
    enum class NotRunReason {
        /** 配置里关掉了（§2 的 #8/#9 默认如此） */
        DISABLED_BY_CONFIG,

        /** 没有插件提供这一项 */
        NO_IMPLEMENTATION,

        /** 执行中抛异常（**隔离**：一项失败不得让整轮巡检中断，§6.3 的同类立场） */
        FAILED,

        /** 检查项自己判定"本设备不适用"（如 §2 的 ST1-4 无 input 叶） */
        SKIPPED_BY_ITEM,
    }
}

/**
 * 检查引擎。
 *
 * 契约：
 *  1. **一次快照、评估全部检查项**（§2 / §4.8）——**禁止逐口 RPC**：
 *     284 口逐口过滤外推 P95 640s，且会压满设备 RPC 队列。
 *  2. **失败隔离**：某个检查项抛异常只让它自己进 [InspectionReport.notRun]，
 *     不得中断整轮巡检，也不得让报告缺项而不说明。
 *  3. **不判定业务语义**：引擎只编排，不解释结果、不设阈值。
 */
interface CheckEngine {
    suspend fun inspect(device: DeviceRef, checks: List<CheckRun>): InspectionReport
}
