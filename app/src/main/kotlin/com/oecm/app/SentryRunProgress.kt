/*
 * OECM — app
 * 哨兵检测的**进度估算**（第二根进度条的数据源）
 *
 * ============================================================================
 * 【为什么需要它】
 *
 *   真机实测（2026-10-26，272 个哨兵能力口）：设备**串行**检测，~1.2s/口
 *   ⇒ 一轮要 **4~6 分钟**。而此前我们只报一个 `timedOut`：运维盯着一个不动的进度条
 *   5 分钟，看到的信息量与"什么都没有"一样。
 *
 *   真机**没有**作业进度 API（§4.9 未提供）⇒ 唯一可观测量是各口 `sentry-state` 的分布：
 *
 *       「已离开 TESTING 的口数 / 本次实际触发的口数」就是已完成比例的近似值。
 *
 *   ⚠️ 它是**近似**，不是设备上报的精确进度：设备不告诉我们它做到第几口了，
 *      我们只能从"哪些口已经不再是 TESTING"反推。故所有对外文案都必须写"**约**"。
 *
 * ============================================================================
 * 【★ 分母必须剔除"本轮不可能被测"的口】
 *
 *   两类口**永远不会**进 `TESTING`，若把它们计入分母，进度条一开始就虚高、且永远走不满：
 *
 *   · `OXC_EXIST`：织构占用（§4.7）。实测：这种口上写 `NORMAL` 都不生效，
 *     它是"本轮根本测不了"，不是"正在测"、也不是"已完成"。
 *   · `UNKNOWN`：读不到（解析层认不出的取值 / 该口本轮没回）。它同样**既不算完成也不算待完成**。
 *
 *   ⇒ 它们单列成 `notTestable`，**不进分母**。这样"已完成 12/40"读的是"可测的 40 个里做完了 12 个"，
 *     而不是"可测的 40 个 + 测不了的 8 个 = 48 里做完了 12 个"——后者的百分比是假的。
 *
 * ============================================================================
 * 【单调性】
 *
 *   `settled` 对同一轮检测**只增不减**：口一旦离开 `TESTING`，真机不会再让它回去。
 *   若观测到回退（读抖动 / 某口中途变 UNKNOWN 又回来），[SentryProgressEstimator.compute]
 *   用上一次的值**钳住**——进度条倒退比没有进度条更糟（人会说"它怎么又回到 30%"）。
 *   ⚠️ 钳制只作用在对外展示的 `settled` 上；轮询本身仍按**设备真实回复**判落定（见 SentryStart）。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.southbound.model.SentryState

/**
 * 一次哨兵检测的进度估算（**估算**，不是设备上报）。
 *
 * @property settled 已完成（状态已不是 `TESTING`）且**可测**的口数
 * @property total 分母 = 本次实际触发的口数 **减去** 不可测的口数
 * @property notTestable 本轮不可能被测的口数（`OXC_EXIST` / `UNKNOWN`），**不进分母**
 * @property etaMs 按实测速率估的剩余时间（毫秒）。**估算值**：设备不提供进度，只能外推
 */
data class SentryRunProgress(
    val settled: Int,
    val total: Int,
    val notTestable: Int,
    val etaMs: Long,
) {
    /** 还有几个可测口没落定。 */
    val remaining: Int get() = (total - settled).coerceAtLeast(0)

    /** 全部可测口都落定了（`total=0` = 没有任何可测口，也算"没有待完成的"）。 */
    val complete: Boolean get() = remaining == 0

    /**
     * 一句话（进度消息 / 触发消息共用的那半句）。
     *
     * ⚠️ 必须带"约"：ETA 是我们按 1.2s/口外推的**估算**，不是设备给的剩余时间。
     *    写成"还需 3 分 12 秒"就是在给一个我们并不拥有的精度。
     */
    fun sentence(): String =
        when {
            complete -> "已完成 $settled/$total"
            else -> "已完成 $settled/$total（约还需 ${humanDuration(etaMs)}）"
        }

    /** 只有可测口、且都没落定时的极端形态（进度条刚起步）。 */
    companion object {
        /**
         * ETA 的人话。
         *
         * ⚠️ ≥1 分钟就**只给分钟**（向上取整）：272 口是 5 分钟量级，"约还需 3 分 52 秒"
         *    这种写法会让人读成精确剩余时间——而我们只是外推。宁可说"约 4 分钟"。
         */
        fun humanDuration(ms: Long): String {
            val seconds = (ms + 999) / 1_000 // 向上取整：宁可说多等一会，也不要说"马上好"然后没影
            return when {
                seconds <= 1 -> "不到 1 分钟"
                seconds < 60 -> "$seconds 秒"
                seconds < 3_600 -> "${(seconds + 59) / 60} 分钟"
                else -> "${(seconds + 3_599) / 3_600} 小时以上"
            }
        }
    }
}

/** 进度估算规则（**纯函数**：只吃"逐口状态 + 已耗时"，不发 IO，便于单测）。 */
object SentryProgressEstimator {
    /**
     * 真机每口实测耗时（毫秒）——**退化分支**用的初值。
     *
     * 依据：2026-10-26 真机 272 口实测 4~6 分钟 ⇒ 平均 ~1.2s/口（900~1300ms 区间）。
     * ⚠️ 只在 `settled==0`（还没有任何一个口落定、拿不到实测速率）时用它；
     *    一旦有口落定，就改用**本轮的实测速率**（`elapsedMs / settled`）——那比常量更贴近当下。
     * ⚠️ 这个数改不得口说无凭：它来自真机实测，改动请同步注释里的依据。
     */
    const val PER_PORT_MS: Long = 1_200

    /**
     * 本轮**不可能被测**的状态（既不算已完成，也不算待完成）。
     *
     * · `OXC_EXIST`：织构占用（§4.7 实测：这种口上写 `NORMAL` 都不生效）
     * · `UNKNOWN`：读不到（本轮该口没回 / 取值认不出）
     *
     * ⚠️ `TESTING` **不在**这个集合里：它是"正在测"，属于分母里的待完成项。
     */
    val NOT_TESTABLE: Set<SentryState> = setOf(SentryState.OXC_EXIST, SentryState.UNKNOWN)

    /**
     * 算一次。
     *
     * @param statesByPort 本次**实际触发**的那些口 → 最后一次读到的状态（wire 名）
     * @param elapsedMs 从触发到现在已经过去多久（毫秒）
     * @param previous 上一次的估算（用来把 `settled` 钳成单调；首次传 null）
     */
    fun compute(
        statesByPort: Map<String, String>,
        elapsedMs: Long,
        previous: SentryRunProgress? = null,
    ): SentryRunProgress {
        val states =
            statesByPort.values.map { wire ->
                SentryState.entries.firstOrNull { it.name == wire } ?: SentryState.UNKNOWN
            }
        val notTestable = states.count { it in NOT_TESTABLE }
        val total = statesByPort.size - notTestable
        val settledRaw = states.count { it != SentryState.TESTING && it !in NOT_TESTABLE }

        // ★ 单调：口不会从"已落定"回到 TESTING；观测回退时保留较大的那个（进度条不许倒退）。
        val settled = maxOf(settledRaw, previous?.settled ?: 0)

        val remaining = (total - settled).coerceAtLeast(0)
        val etaMs =
            when {
                remaining == 0L.toInt() -> 0L
                // 还没有口落定 ⇒ 用真机实测的每口耗时给初值（无从外推）
                settled <= 0 -> remaining * PER_PORT_MS
                // 有口落定 ⇒ 用本轮实测速率：平均每落定一个口花了多久
                else -> remaining * (elapsedMs / settled).coerceAtLeast(1)
            }
        return SentryRunProgress(
            settled = settled,
            // 分母不得小于已完成（否则读成 "272/120" 那种荒谬形态）
            total = maxOf(total, settled),
            notTestable = notTestable,
            etaMs = etaMs,
        )
    }
}
