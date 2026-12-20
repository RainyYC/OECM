/*
 * OECM — engine
 * 检查引擎：取快照 → 逐个跑检查项 → 聚合成巡检报告
 *
 * ⚠️ 本文件的签名是**冻结的接缝**：app 侧要立刻按它装配，另外两条工作线
 *    （检查项插件、配置链）也要按它对齐。改动前先报告 Lead。
 */
package com.oecm.engine

import com.oecm.plugin.CheckConfigView
import com.oecm.plugin.CheckItem
import com.oecm.plugin.Report
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.DeviceSnapshot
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
 * **分段取数**：先取 components，做一件事（巡检的写动作），再取剩下三步并组装。
 *
 * ⚠️ 为什么引擎要认识"分段"这件事：巡检**不是只读**——它包含一次写（触发哨兵检测），
 *    而写哪些口只能由**本轮**的 components 回答（用上一轮的快照决定这一轮写什么，
 *    等于拿旧照片决定今天动哪根光纤）。故取数必须能被"拦一下"。
 * ⚠️ 不塞进 [SnapshotLoader]：那是 `fun interface`（SAM 构造被大量测试用着），
 *    加第二个方法会让所有 `SnapshotLoader { … }` 的写法失效；而"能分段的 loader"
 *    本来就只有真实实现一个。
 */
interface StagedSnapshotLoader : SnapshotLoader {
    /**
     * @param afterComponents ① 之后、③④⑤ 之前调用；参数是**只含 components 的偏快照**
     *   （`DeviceSnapshot` 的其余字段为空）。null = 不挂（行为与 [load] 完全一致）。
     */
    suspend fun load(
        device: DeviceRef,
        afterComponents: (suspend (DeviceSnapshot) -> Unit)?,
    ): DeviceSnapshot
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
    data class NotRun(
        val checkId: String,
        val reason: NotRunReason,
        val detail: String? = null,
    )

    /**
     * 未执行的原因分类。
     *
     * ⚠️ 刻意分成这几种而不是一个自由文本：它们的**处置不同**——
     *    DISABLED_BY_CONFIG 是运维自己的选择；NO_IMPLEMENTATION 是待补齐；
     *    FAILED 是缺陷；SKIPPED_BY_ITEM 是检查项自己判定的"本设备不适用"。
     */
    enum class NotRunReason(
        /**
         * **给使用者看的含义**（一句话说清"这意味着什么"）。
         *
         * ⚠️⚠️ 与 [owner] 一起构成这四类的**唯一事实来源**。
         *    在没有这两个字段之前，前端/插件只能**转述本枚举的 KDoc** ——
         *    而转述会漂移：文档改了、前端那句没改，面板上就开始撒谎。
         *    故把"含义 + 该谁处理"做成**数据**，由 API 直接给出。
         *
         * ⚠️ 本字段是**纯文本**：不得含 markdown 记号（`**`/反引号/链接…）。
         *    契约、理由与"要强调怎么办"见 [DisplayText]；守卫在各模块的
         *    `DisplayTextTest` / `DisplayTextContractTest`。
         */
        val meaning: String,
        /**
         * **该谁处理**（`运维` / `插件作者` / `核心`…）。
         *
         * ⚠️ 四类的处置责任不同，这正是"不能只给一个自由文本原因"的理由：
         *    DISABLED_BY_CONFIG 是运维自己的选择（改配置）；
         *    NO_IMPLEMENTATION 要补插件（插件作者/交付方）；
         *    FAILED 是缺陷（插件作者，且要看 detail）；
         *    SKIPPED_BY_ITEM 是检查项按配置判定的"本设备不适用"（运维核对配置）。
         *
         * ⚠️ 同样是**纯文本**（不得含 markdown 记号）——见 [DisplayText]。
         */
        val owner: String,
    ) {
        /** 配置里关掉了（§2 的 #8/#9 默认如此） */
        DISABLED_BY_CONFIG(
            meaning = "配置里把这一项关掉了，本次没有执行（§2 的 #8/#9 默认如此：写路径未启用）。",
            owner = "运维",
        ),

        /** 没有插件提供这一项 */
        NO_IMPLEMENTATION(
            meaning = "没有任何插件提供这一项，本次没有执行。",
            owner = "交付方（需补一个提供该能力的插件）",
        ),

        /** 执行中抛异常（**隔离**：一项失败不得让整轮巡检中断，§6.3 的同类立场） */
        FAILED(
            meaning = "这一项在执行中抛异常，本次没有结论（其他项不受影响，已按失败隔离继续跑完）。",
            owner = "插件作者（看 detail 里的异常类型与消息）",
        ),

        /** 检查项自己判定"本设备不适用"（如 §2 的 ST1-4 无 input 叶） */
        SKIPPED_BY_ITEM(
            meaning = "检查项跑完了但一条结果都没有 —— 它按配置判定「本设备不适用」。",
            owner = "运维（若不符合预期，核对本项的 where/角色配置）",
        ),

        /**
         * 这一类数据**还没采集** ⇒ 本项没有执行。
         *
         * ⚠️ 与"通过"必须分开：拿**空数据**去跑"黑名单里不能有 X"，结论必然是 PASS，
         *    而它实际上什么都没看见（实测踩到：只采了 ① 时"当前告警"显示绿色通过）。
         *    缺数据不是合格，也不是不合格 —— 它是"还没看"。
         */
        DATA_NOT_COLLECTED(
            meaning = "判断这一项所需的数据还没采集，本次没有执行（不是通过，也不是不合格）。",
            owner = "运维（去「分步巡检」把缺的那几步跑一遍）",
        ),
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
    /**
     * 跑一次巡检。
     *
     * @param afterComponents ① components 取到之后、③④⑤ 之前执行（巡检的**写动作**就挂这里）；
     *   返回本轮"触发后轮询"观察到的哨兵终态（null = 本轮没有触发成功）。
     *   ⚠️ 返回 null 时，检查项拿到的 `ctx.sentry` 也是 null ⇒ 它们只能读快照值，
     *      并在结果里把来源标成 `snapshot`（"可能是设备遗留值"）。
     */
    suspend fun inspect(
        device: DeviceRef,
        checks: List<CheckRun>,
        afterComponents: (suspend (DeviceSnapshot) -> com.oecm.plugin.SentryObservation?)? = null,
    ): InspectionReport

    /**
     * **只跑判定**：给定一份已经攒好的快照，跑检查项，出报告（**不取数**）。
     *
     * 存在的理由：分步巡检（t28）把"取数"拆成了可单独触发的 5 步，数据在服务端累积，
     * 最后由 `conclude` 一步出结论。那一步需要的正是"给定快照跑判定"——
     * ⚠️ 若没有这个入口，调用方只能照着 `inspect()` 里那段循环再写一份判定执行，
     *    而两份"某一项失败怎么算"必然在某次改动后分叉。
     *
     * @param sentry 本轮哨兵的观察值（null = 本轮没触发 ⇒ 检查项把来源标成 `snapshot`）
     * @throws UnsupportedOperationException 实现不支持时（缺省行为）：
     *   ⚠️ 刻意**不**给一个"看起来能用"的空实现——那会产出一份没有结论的报告。
     */
    suspend fun conclude(
        device: DeviceRef,
        snapshot: DeviceSnapshot,
        checks: List<CheckRun>,
        sentry: com.oecm.plugin.SentryObservation? = null,
    ): InspectionReport =
        throw UnsupportedOperationException(
            "该引擎实现（${this::class.simpleName}）不支持「给定快照跑判定」（conclude）。" +
                "生产实现是 CheckEngineImpl；测试替身请显式实现它，而不是指望缺省行为。",
        )
}
