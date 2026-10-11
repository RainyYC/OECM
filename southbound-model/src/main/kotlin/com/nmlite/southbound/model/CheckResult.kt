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
 * @param detail 给运维看的说明。⚠️ 纯文本：不得含 markdown 记号（`**`/反引号/链接）——
 *   要强调请用 status 与配置字段。契约见 engine 的 DisplayText（那里写了"为什么"与"要强调怎么办"）。
 *   ⚠️ 本模型**不依赖** engine（依赖方向是 engine → southbound-model），这句只是文档指向。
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
 *  - [OBSERVED]：**观测值**，不是结论——见该取值的 KDoc（§13.4 的新增取值）。
 */
enum class CheckStatus {
    PASS,
    FAIL,

    /**
     * **观测值**：本项对对象做了观测并**如实记下事实**，但**未据此判故障**。
     *
     * ⚠️ 为什么必须新增一个取值，而不是复用既有的三个候选——
     *    典型的场合是检查项 11「光口使用」：§2 原文只说
     *    "在任一 link 的 src 或 dst 中即视为已使用"，**没有**规定"未使用"该判什么。
     *    口径由用户裁决为"**默认仅报告观测值，不据此判故障**"（维护侧建议），
     *    而三个候选复用都不成立：
     *      · [PASS]      ⇒ 会被读成"这个口没问题"，而本项**根本没判**；
     *      · [FAIL]      ⇒ 正是要避免的（未使用不天然意味着故障，也不天然意味着不适用）；
     *      · [SKIPPED_*] ⇒ 语义是"**没评估**"，而这里**评估了**（观测到 USED / UNUSED）。
     *    故本取值是 §13.4 的**模型增补**（已作为规格偏离上报 DOC-EXCHANGE）。
     *
     * ⚠️ 报告的读法：`OBSERVED` **不是结论**——不得读成通过（不是 [PASS]），
     *    不得读成故障（不是 [FAIL]），也不得读成跳过（不是 [SKIPPED_ROLE]）。
     *    它出现在**已跑**的项里，与 `notRun` 无关（本项确实跑了）。
     *    判据结论只有 [PASS] / [FAIL]（见 [isVerdict]）。
     *
     * ⚠️ 渲染红线：观测值**不得**着色/符号成"绿灯"（会被读成通过），
     *    也不该用失败的红叉。前端与终端渲染请用中性标记 + "观测值"字样。
     */
    OBSERVED,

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
    ;

    /**
     * 是否为**判据结论**：[PASS] / [FAIL] 是；其余一律不是。
     *
     * ⚠️ 把它放在模型上而不是各渲染点各写一份：报告、退出码、前端徽标都需要同一个口径，
     *    分散实现必然分叉（"观测值算不算通过"这件事分叉的后果是**报告读起来的含义变了**）。
     */
    val isVerdict: Boolean get() = this == PASS || this == FAIL
}
