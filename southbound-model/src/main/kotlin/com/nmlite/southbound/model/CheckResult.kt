/*
 * NMLite — southbound-model
 * §13.4 检查结果模型（供检查引擎与前端共用）
 */
package com.nmlite.southbound.model

/**
 * 检查项结果。
 *
 * @param checkId "1".."12"，与 §2 编号一致
 * @param subject 组件名 / 端口名
 * @param expected / actual 均以 dBm 表述（若涉功率）
 */
data class CheckResult(
    val checkId: String,
    val subject: String,
    val status: CheckStatus,
    val expected: String? = null,
    val actual: String? = null,
    val detail: String? = null,
)

/**
 * 检查状态（§13.4）。
 *
 * ⚠️ 语义红线：
 *  - [PENDING_CONVERGENCE]：交叉作业后 OXC_EXIST 过渡态（§4.7）。
 *    交叉作业完成后短时内必然出现，不算异常，否则任何交叉作业都会误报。
 *  - [SKIPPED_IDLE_CROSS] / [SKIPPED_ROLE]：因交叉感知或端口角色跳过
 *    → 【必须显式记录，不得静默丢弃】。"跳过"与"通过"是不同结论（§15 红线 3）。
 *  - [DATA_MISSING]：字段为 null → 【不得】算 PASS 或 FAIL（§13.1-2）。
 */
enum class CheckStatus {
    PASS,
    FAIL,

    /** 因交叉感知跳过：活跃交叉涉及的端口跳过"无光"判据（§2） */
    SKIPPED_IDLE_CROSS,

    /** 因端口角色跳过：如 SR/MON 口不适用"无光"判据（§14 role_overrides） */
    SKIPPED_ROLE,

    /** 交叉作业后哨兵态处于收敛过渡期（OXC_EXIST），非异常（§4.7） */
    PENDING_CONVERGENCE,

    /** 数据缺失：叶为 null，不得判定通过或失败（§13.1-2） */
    DATA_MISSING,

    /** 该检查项被配置为 disabled（如 §14 的 checks 8/9 默认关闭） */
    DISABLED,
}
