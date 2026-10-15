/*
 * OECM — southbound-model
 * §13.4 检查结果模型（供检查引擎与前端共用）
 */
package com.oecm.southbound.model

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
 *  - [SKIPPED_IDLE_CROSS] / [SKIPPED_ROLE] / [SKIPPED_UNUSED]：因交叉感知 / 端口角色 /
 *    **范围口径**跳过 → 【必须显式记录，不得静默丢弃】。"跳过"与"通过"是不同结论（§15 红线 3）。
 *  - [DATA_MISSING]：字段为 null → 【不得】算 PASS 或 FAIL（§13.1-2）。
 *  - [OBSERVED]：**观测值**，不是结论——见该取值的 KDoc（§13.4 的新增取值）。
 */
/**
 * ⚠️⚠️ **新增取值时，必须过一遍"枚举/聚合"消费方** —— 下面是 t55 逐处扫出来的清单
 *
 * 为什么写在这里（真实故障，不是假想）：t52 加了 `SKIPPED_UNUSED` 之后，面板的"跳过"合计
 * 仍然只算 `SKIPPED_ROLE + SKIPPED_IDLE_CROSS` ⇒ **只含范围跳过的项被说成「跳过 0 条」**。
 * "给枚举加一个值，静默打断了一个消费方"是**发生过**的事。
 *
 * 加值前逐个确认（消费者 / 形状 / 谁会红）：
 *   ① `app/…/CheckRun.kt`
 *      ⌾ 计数行（`groupingBy { it.status }`，**数据驱动** ⇒ 新值自动跟上，本网不该红；
 *        它红的时候说明有人把它改回手写列表了）
 *      ⌾ `explainStatus`（**穷尽 when**、无 `else` ⇒ 加值**编译失败**，最强的一档）
 *      → 网：`StatusConsumerNetTest` N1（计数**算术自洽** ⇒ 漏一类就和不上）
 *   ② `app/…/WebApiRoutes.kt`
 *      ⌾ fail 计数（具名常量比较）；状态名必须**原样**出现在 JSON 里（消费端按名字筛选）
 *      → 网：N4
 *   ③ `southbound-model/…/CheckResult.kt`（本文件）
 *      ⌾ `isVerdict`（按集合判断的辅助）
 *      → 网：`CheckStatusTest`（按 `entries` 断言 + **名字与顺序钉死** ⇒ 加值**必红**）
 *   ④ `tools/dsh-spike-plugin/src/client.js`（DSH 面板）
 *      ⌾ 手写的 `STATUS_STYLE` 映射　⌾ 手写的"跳过族"**合计**（t54 就栽在这里）
 *      → 网：N2（覆盖，未覆盖的要逐条登记理由）+ N3（合计必须算上**每一个** `SKIPPED_*`）
 *      ⚠️ 面板不在常见写范围内 ⇒ 发现缺口**报 Lead**，不要自己改
 *   ⑤ `plugin-checkitem` 目录 —— · **生产者**（按名赋值 / 策略映射），不受新增值影响
 *   ⑥ `engine/src/main` 目录 —— **不引用本枚举**（只搬运 `CheckResult`，新值自动流过）
 *      → 网：N5（引擎一旦开始消费，它会红，逼人登记）
 *   ⑦ 别处新增消费者 ⇒ 网 N6（模块/文件级钉死）会红
 *
 * 一句话：**加值 = 一次跨模块走查**。跑
 * `:app:test --tests '*StatusConsumerNetTest'` 与 `:southbound-model:test`，红了就按本清单
 * 逐个确认"新值该落哪个分支"。⚠️ 清单会过期：加值时应顺带更新它。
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
     *      · [SKIPPED_UNUSED] ⇒ 语义是"本项范围不覆盖它"，而这里它**在范围内**（观测了）；
     *      · [SKIPPED_ROLE] / [SKIPPED_UNUSED] ⇒ 语义是"**没评估**"，而这里**评估了**。
     *    故本取值是 §13.4 的**模型增补**（已作为规格偏离上报 DOC-EXCHANGE）。
     *
     * ⚠️ 报告的读法：`OBSERVED` **不是结论**——不得读成通过（不是 [PASS]），
     *    不得读成故障（不是 [FAIL]），也不得读成跳过（不是 [SKIPPED_ROLE] / [SKIPPED_UNUSED]）。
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

    /**
     * **范围跳过**：本项的【范围】不覆盖这个对象（由配置口径判定），故本项**不评估它**。
     *
     * ⚠️ 语义必须读准（维护侧 R15 的告诫 —— "未使用并不天然意味着 FAIL，**也不天然意味着不适用**"）：
     *    · 它**不是**"这个对象不适用"——"该不该被使用"是**规划问题**，本项判不了；
     *    · 它**不是**通过（[PASS]），也**不是**故障（[FAIL]）：本项没评估它 ⇒ 不得读成"没问题"；
     *    · 它与 [SKIPPED_ROLE] 的分工是**原因**不同：
     *      [SKIPPED_ROLE] = 按**角色**跳过（这个对象本项永远不管）；
     *      本取值 = 按**范围**跳过（本项只管范围内的对象，范围由**配置口径**给出）。
     *
     * 典型出处：检查项 11「光口使用」的**真·空口**（不在布纤登记 `topologies` 中）。
     * 用户裁决"只检查**已在用**的口"（R15）+ 用户裁决"只按本项自己的数据源判"（R22 之后的那笔）
     * 之后，它们逐条落本状态。
     * ⚠️ **曾经的例外已被用户裁决取消**：旧口径下"有交叉但无布纤登记"的口
     *    （`UNPATCHED_BUT_CROSSED`）属于"范围内、只记录"，**不许**被本状态收走。
     *    现在检查项 11 只读 `topologies`：没有登记就是"未使用" ⇒ **落本状态**。
     *    这是用户明确改的口径（理由：不关心"配置态与物理态不同步"），不是实现反了。
     *
     * ⚠️ 为什么新增而不是复用 [SKIPPED_ROLE]：状态码的用途是**聚合与筛选**——
     *    把空口（real-field 上 158 条）与真正因角色跳过的（8 条）混在一个 `SKIPPED_ROLE`
     *    里，筛选本身就失效了；而且"当代码不得不解释『我自己的状态名说错了』时，
     *    那个状态名就是错的"。
     *
     * ⚠️ 渲染：与 [SKIPPED_ROLE] 同族（中性 / **不得着绿**，也不得用失败的红叉），
     *    且必须**显示本名**——"跳过"是结论，不是通过（§15 红线 3）。
     *
     * ⚠️ 本取值是 §13.4 的**模型增补**（与 [OBSERVED] 同类），已报 `DOC-EXCHANGE.md` R23。
     * ⚠️ **枚举只追加**：本值追加在末尾，既有取值的名字与顺序一律不动
     *    （报告里直接印 `status.name`，重排会让已落盘/已渲染的报告错位）。
     */
    SKIPPED_UNUSED,
    ;

    /**
     * 是否为**判据结论**：[PASS] / [FAIL] 是；其余一律不是。
     *
     * ⚠️ 把它放在模型上而不是各渲染点各写一份：报告、退出码、前端徽标都需要同一个口径，
     *    分散实现必然分叉（"观测值算不算通过"这件事分叉的后果是**报告读起来的含义变了**）。
     */
    val isVerdict: Boolean get() = this == PASS || this == FAIL
}
