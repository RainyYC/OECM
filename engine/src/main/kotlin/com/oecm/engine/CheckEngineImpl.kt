/*
 * OECM — engine
 * 检查引擎实现：一次快照 → 逐个跑检查项 → 聚合报告（失败隔离 + notRun 四分类）
 *
 * ============================================================================
 * 【notRun 与 Report 的边界 —— 这是本文件最要紧的一处判断，先写清楚】
 *
 * `CheckItem.run` 返回 [Report]，而 `SKIPPED_*` 是 [CheckResult] 里的**结论类型**。
 * 两者不是一回事，混起来的后果是"报告少一项而无人知道"：
 *
 *   ✅ 跑过了：`run` 正常返回且**至少产出一条结果** → 进 [InspectionReport.reports]
 *      —— **哪怕每条结果的状态都是 `SKIPPED_ROLE` / `SKIPPED_IDLE_CROSS`**。
 *      那些是"我查了，这个口按判据不适用"，是**有信息量的结论**
 *      （§2 的 ST1-4 就是这么落地的）。把它当成"没跑"会让 ST1-4 从报告里消失。
 *
 *   ✅ 没跑：三种情况才进 [InspectionReport.notRun]
 *      ① `enabled = false`          → DISABLED_BY_CONFIG（运维自己的选择）
 *      ② 没有实现（占位检查项）      → NO_IMPLEMENTATION（待补齐）
 *      ③ `run` 抛异常               → FAILED（带异常类型与消息，否则运维无从下手）
 *      ④ `run` 返回了**空结果集**    → SKIPPED_BY_ITEM（检查项自己判定"本设备不适用"）
 *
 * ⚠️ ④ 需要解释：接缝里没有"检查项级跳过"的字段，`Report` 只有 `checkId + results`。
 *    故"本项对本设备不适用"在类型上**只能**用"空结果集"表达。这条映射是刻意的：
 *    只要产出了结果，就说明检查项对该设备**有话可说**，不能算没跑；
 *    而一条结果都没有时，报告里既不能凭空多一项、也不能就这么少一项——
 *    于是进 notRun 并写明原因（detail 会提示"若这不是预期，请检查该检查项的取数范围"）。
 *
 * 【为什么失败隔离是硬要求】
 *   立场与 §6.3「一个坏 jar 不拖垮核心」同类：一项插件的缺陷不得让整轮巡检作废。
 *   但隔离**不等于**静默：失败的那项必须在 notRun 里带 detail 出现（§9.1 的可追责口径）。
 * ============================================================================
 */
package com.oecm.engine

import com.oecm.plugin.CheckConfigView
import com.oecm.plugin.CheckContext
import com.oecm.plugin.CheckItem
import com.oecm.plugin.CoreContext
import com.oecm.plugin.PluginDescriptor
import com.oecm.plugin.Report
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.DeviceSnapshot
import kotlinx.coroutines.CancellationException
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * 引擎的默认实现。
 *
 * @param loader 快照来源。⚠️ 引擎**只依赖这个接口**，故测试可用假快照驱动，
 *   不需要设备、不需要 SSH（这正是 [SnapshotLoader] 存在的理由）。
 * @param clock 可注入时钟（报告起始时刻必须可断言）。
 */
class CheckEngineImpl(
    private val loader: SnapshotLoader,
    private val clock: Clock = Clock.systemUTC(),
) : CheckEngine {
    override suspend fun inspect(
        device: DeviceRef,
        checks: List<CheckRun>,
        afterComponents: (suspend (DeviceSnapshot) -> com.oecm.plugin.SentryObservation?)?,
    ): InspectionReport {
        val startedAt = Instant.now(clock)

        // ⚠️ 快照取不到时**不产出报告**：异常原样向上抛（含 NetconfSnapshotLoader 的
        //    CrossLinksUnavailableException）。理由：没有快照就没有任何结论可给，
        //    而一份"reports 为空、notRun 列满"的报告会让人以为"巡检跑了但全都没跑"。
        //    等价的错误做法是在这里 catch 然后产一份空报告 —— 那会把
        //    "交叉数据不可用"这个**需要立刻处置**的事实降级成一条普通条目。
        // ★ 分段取数：① components 之后先让调用方做它的事（巡检的**写动作**：触发哨兵），
        //   然后才取 ③④⑤。写哪些口只由**本轮**的 components 回答。
        //   ⚠️ 只有实现了 [StagedSnapshotLoader] 的 loader 才支持；其余 loader（测试假快照）
        //      在传了钩子时明确报错，而不是**悄悄跳过**写动作（那会产出一份"看起来正常"的
        //      报告，而实际上巡检里该做的那次写根本没做）。
        var sentry: com.oecm.plugin.SentryObservation? = null
        val snapshot =
            if (afterComponents == null) {
                loader.load(device)
            } else {
                val staged =
                    loader as? StagedSnapshotLoader
                        ?: throw IllegalStateException(
                            "本次巡检要求在取数中途执行动作（afterComponents），但快照来源 " +
                                "${loader::class.simpleName} 不支持分段取数（未实现 StagedSnapshotLoader）。" +
                                "处置：用 NetconfSnapshotLoader（生产路径），或不要传 afterComponents。",
                        )
                staged.load(device, afterComponents = { partial -> sentry = afterComponents.invoke(partial) })
            }

        return conclude(device = device, snapshot = snapshot, checks = checks, sentry = sentry, startedAt = startedAt)
    }

    /**
     * 给定快照跑判定（[CheckEngine.conclude] 的实现）。
     *
     * ⚠️ 这是**唯一**一份判定执行：`inspect()` 取完数后也走这里。
     *    分步巡检的 `conclude` 步与整轮巡检因此不会出现"同一项两种算法"。
     */
    override suspend fun conclude(
        device: DeviceRef,
        snapshot: DeviceSnapshot,
        checks: List<CheckRun>,
        sentry: com.oecm.plugin.SentryObservation?,
    ): InspectionReport =
        conclude(
            device = device,
            snapshot = snapshot,
            checks = checks,
            sentry = sentry,
            startedAt = Instant.now(clock),
        )

    private suspend fun conclude(
        device: DeviceRef,
        snapshot: DeviceSnapshot,
        checks: List<CheckRun>,
        sentry: com.oecm.plugin.SentryObservation?,
        startedAt: Instant,
    ): InspectionReport {
        val reports = ArrayList<Report>(checks.size)
        val notRun = ArrayList<InspectionReport.NotRun>()

        for (check in checks) {
            when {
                !check.enabled ->
                    notRun +=
                        InspectionReport.NotRun(
                            checkId = check.checkId,
                            reason = InspectionReport.NotRunReason.DISABLED_BY_CONFIG,
                            detail =
                                "配置里本项 enabled=false（§2 的 #8/#9 默认如此：写路径尚未启用）。" +
                                    "这与'没实现'不同：配置入口在，只是运维选择不开。",
                        )

                check.item is UnimplementedCheckItem ->
                    notRun +=
                        InspectionReport.NotRun(
                            checkId = check.checkId,
                            reason = InspectionReport.NotRunReason.NO_IMPLEMENTATION,
                            detail =
                                "没有任何插件提供检查项 ${check.checkId}（装配层用 unimplementedCheck(...) 登记的计划项）。" +
                                    "处置：补一个提供该能力的插件；在此之前本项无结论可给。",
                        )

                else -> {
                    val world = EngineCheckContext(snapshot, check.config, clock, sentry)
                    val report =
                        try {
                            check.item.run(world)
                        } catch (c: CancellationException) {
                            // ⚠️ 取消不是"这一项失败"：它必须向上传播。
                            //    吞掉会让整体取消看起来被正常处理（结构化并发被破坏，shutdown 可能挂住）。
                            throw c
                        } catch (e: CheckNotImplementedException) {
                            // "没有实现"不得被误报成"执行失败"：前者处置是补插件，后者是查缺陷。
                            notRun +=
                                InspectionReport.NotRun(
                                    checkId = check.checkId,
                                    reason = InspectionReport.NotRunReason.NO_IMPLEMENTATION,
                                    detail = "检查项自报未实现：${e.message}",
                                )
                            continue
                        } catch (e: Throwable) {
                            // ★ 失败隔离：一项失败只影响它自己，整轮巡检继续。
                            notRun +=
                                InspectionReport.NotRun(
                                    checkId = check.checkId,
                                    reason = InspectionReport.NotRunReason.FAILED,
                                    // ⚠️ detail 必须带异常类型 + 消息：只写"失败了"等于让运维从零开始查。
                                    detail = "检查项执行时抛出 ${e::class.qualifiedName}: ${e.message ?: "（无消息）"}",
                                )
                            continue
                        }

                    if (report.results.isEmpty()) {
                        // 见文件头 ④：运行了但一条结果都没有 → 检查项在表达"本设备不适用"。
                        notRun +=
                            InspectionReport.NotRun(
                                checkId = check.checkId,
                                reason = InspectionReport.NotRunReason.SKIPPED_BY_ITEM,
                                detail =
                                    "检查项已执行但本次产出 0 条结果 —— 按其取数范围判定'本设备不适用'" +
                                        "（§15 红线 3 意义上的显式跳过，不是失败）。" +
                                        "若这不是预期，通常是该检查项的 where/角色配置在本设备上零命中。",
                            )
                    } else {
                        reports += report
                    }
                }
            }
        }

        // ⚠️ 不变量：每个计划条目要么在 reports、要么在 notRun —— 逐条对应，不得静默缺项。
        //    这里不做"长度相等"的断言（重复 checkId 等情形没有意义），只在测试里钉住；
        //    实现上 by construction 成立：上面的每个分支都恰好写入一处。
        return InspectionReport(
            device = device,
            startedAt = startedAt,
            reports = reports,
            notRun = notRun,
        )
    }
}

/**
 * 引擎侧的检查上下文：把一次快照 + 本项配置 + 时钟交给检查项（§15）。
 *
 * ⚠️ 它**没有**任何发 RPC 的入口 —— 这是 §15 红线 1 在类型上的体现：
 *    检查项拿不到取数能力，取数只能由引擎（[NetconfSnapshotLoader]）做一次。
 */
private class EngineCheckContext(
    override val snapshot: DeviceSnapshot,
    override val config: CheckConfigView,
    override val clock: Clock,
    override val sentry: com.oecm.plugin.SentryObservation? = null,
) : CheckContext

/**
 * "本项没有实现"的占位检查项。
 *
 * ⚠️ 【为什么引擎要提供它】`CheckRun.item` 的类型是**非空的** `CheckItem`，
 *    所以"计划里有这一项、但没有插件提供它"必须由调用方用一个**占位对象**表达。
 *    没有这个占位对象，装配层只能有两个错做法：
 *      ① 干脆不把该项放进 `checks` → 它从报告里**整条消失**（notRun 也就无从记录，
 *         而 notRun 的存在意义正是"少了一项时能说清为什么"）；
 *      ② 塞一个会抛异常的假实现 → 被记成 FAILED，运维去查一个并不存在的缺陷。
 *    故这里给出一个名正言顺的占位（配合 [unimplementedCheck]）。
 *
 * ⚠️ 它**不参与**插件生命周期：不会被 loader 装载，故四个生命周期回调是空操作。
 *    [run] 会抛 [CheckNotImplementedException] —— 引擎在调用前就把它归入
 *    NO_IMPLEMENTATION，这一步是**防御性**的：万一有人绕过引擎直接调它，
 *    失败要指向"没有实现"，而不是产出一个空报告。
 */
class UnimplementedCheckItem(
    /** §2 的编号（与本条目的 `checkId` 一致）。 */
    override val id: String,
) : CheckItem {
    /**
     * 本项永不执行，故这个值没有实际作用。
     * 取一个很大的值而不是零，是为了让"它不会被调度"这件事在类型上也不必解释
     * （若真被调度，`run` 会立刻抛错，而不是安静地跑一遍空逻辑）。
     */
    override val interval: Duration = Duration.ofDays(3650)

    /**
     * 占位描述符：仅为满足 [CheckItem] 的接口（它继承 [com.oecm.plugin.Plugin]）。
     * ⚠️ 它**不是**一个真插件，永远不会被 plugin-loader 注册。
     */
    override val descriptor: PluginDescriptor =
        PluginDescriptor(
            id = DESCRIPTOR_ID,
            spiVersion = SPI_VERSION,
        )

    override fun onLoad(ctx: CoreContext) = Unit

    override fun onStart() = Unit

    override fun onStop() = Unit

    override fun onUnload() = Unit

    override suspend fun run(ctx: CheckContext): Report =
        throw CheckNotImplementedException(
            "检查项 $id 没有任何插件提供实现（占位项不执行）。" +
                "引擎会在调用 run 之前把它归入 notRun/NO_IMPLEMENTATION；" +
                "若你看到这条异常，说明调用绕过了引擎的判定。",
        )

    companion object {
        const val DESCRIPTOR_ID: String = "engine.unimplemented-check"

        /** 与 plugin-loader 的 `SpiVersion.CURRENT` 保持一致（占位项不参与版本校验）。 */
        const val SPI_VERSION: String = "1.0.0"
    }
}

/**
 * "这一项没有实现"的信号。
 *
 * ⚠️ 存在两个入口是刻意的：首选 [unimplementedCheck]（引擎不调用 run，最省），
 *    但装配层若已有自己的占位实现，让它抛本异常同样会被归入 NO_IMPLEMENTATION。
 *    这条映射的理由：把"没有实现"误报成"执行失败"会让运维去查一个不存在的缺陷，
 *    而两者的处置（补插件 vs 查缺陷）完全不同。
 */
class CheckNotImplementedException(
    message: String,
) : RuntimeException(message)

/**
 * 登记一个"计划里有、但没有插件提供"的检查项。
 *
 * 例：装配层按计划表建计划（§2 的 12 项去掉产品方不做的 #12），其中 #7 尚无插件 →
 * `unimplementedCheck("6", configOf6)`，于是报告里会明确出现
 * "检查项 6：NO_IMPLEMENTATION"，而不是少一项。
 */
fun unimplementedCheck(
    checkId: String,
    config: CheckConfigView,
    enabled: Boolean = true,
): CheckRun =
    CheckRun(
        checkId = checkId,
        item = UnimplementedCheckItem(checkId),
        config = config,
        enabled = enabled,
    )
