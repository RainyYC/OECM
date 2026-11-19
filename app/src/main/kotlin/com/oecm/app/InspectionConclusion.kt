/*
 * OECM — app
 * **结论 = 当前数据的实时视图**（没有"出结论"这一步）
 *
 * ============================================================================
 * 【为什么不是一步】
 *
 *   用户裁定：结论应当**跟随当前状态实时更新**。既然各类数据都已经是"每设备一份当前数据"，
 *   结论就只是它们的一个纯函数：
 *
 *       结论 = f(components, links, topologies, alarms) + 判据配置
 *
 *   把 f 做成"第 6 步"会带来三个自相矛盾的后果：
 *     ① 数据没变，结论却要再点一次才刷新；
 *     ② 数据变了，旧结论还留在界面上（于是需要"已过时"这种补丁概念）；
 *     ③ "结论"与"数据"之间多了一个**人为时刻**，谁先谁后全靠用户点对顺序。
 *
 *   ⇒ 现在 `GET /api/inspection/conclusion?device=` 每次读都重算，面板每次取数后自动刷新。
 *     唯一会拒绝的情形仍然是：**某类数据从没取过**（这时给的是"缺什么"，不是"假结论"）。
 *
 * ============================================================================
 * 【历史怎么办：只记"结论变了"】
 *
 *   `inspection_outcomes` 不再由用户点出来，而是**判定发生变化时**追加一条
 *   （verdict 或 PASS/FAIL 计数变了）。这样回答的是"这台设备的结论什么时候变过"，
 *   而不是"谁在什么时候点过一次按钮"。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.engine.CheckEngineImpl
import com.oecm.engine.CheckRun
import com.oecm.engine.NetconfSnapshotLoader
import com.oecm.host.config.ChecksConfigYaml
import com.oecm.plugin.SentryObservation
import com.oecm.southbound.model.CheckStatus
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.DeviceSnapshot
import com.oecm.engine.InspectionReport
import java.time.Clock
import java.time.Instant

internal object InspectionConclusion {

    /** 一次实时结论（或"为什么给不出"）。 */
    sealed interface Outcome {
        data class Ok(
            val report: InspectionReport,
            /** 各类数据**取自设备**的时刻：结论依据的就是它们。 */
            val basedOn: Map<String, Instant>,
            val pass: Int,
            val fail: Int,
            val dataMissing: Int,
            val notRun: Int,
            /** 还没采到的数据类别（有数据就出结论，缺的这几类在界面上标成灰） */
            val missing: List<String> = emptyList(),
        ) : Outcome {
            val verdict: String get() = if (fail == 0) "PASS" else "FAIL"
        }

        /** 某几类数据从没取过（唯一该拒绝的情形）。 */
        data class MissingData(val kinds: List<String>) : Outcome

        /** 判据配置缺失/不合法。 */
        data class BadConfig(val message: String) : Outcome

        /** 判定过程抛异常。 */
        data class Failed(val message: String) : Outcome
    }

    /**
     * 从**当前数据**算结论。
     *
     * ⚠️ 不读任何会话状态；不写 ReportHub（那是"整轮跑一次"的留档产物）。
     * ⚠️ 若判定与上一次记录的结论不同，追加一条 `inspection_outcomes`（见文件头）。
     */
    fun compute(
        config: AppConfig,
        runtime: AppRuntime,
        device: String,
        env: Map<String, String>,
        clock: Clock = Clock.systemUTC(),
        sentry: SentryObservation? = null,
    ): Outcome {
        val data = runtime.deviceData
        val kinds = listOf(
            DeviceDataStore.Kind.COMPONENTS,
            DeviceDataStore.Kind.LINKS,
            DeviceDataStore.Kind.TOPOLOGIES,
            DeviceDataStore.Kind.ALARMS,
        )
        // ★ 有**任意一类**数据就出结论：缺的那几类标灰（用户要"采集后能看到采了什么"）。
        //    一类都没有 ⇒ 才拒绝（这时确实无可显示）。
        val rebuilt = data.rebuildPartial(device) ?: return Outcome.MissingData(kinds)
        val snapshot: DeviceSnapshot = rebuilt.first
        val missing: List<String> = rebuilt.second

        val checksPath = config.checksConfigPath
            ?: return Outcome.BadConfig("没有配置判据文件（§14）：请给出 ${ConfigKeys.CHECKS_CONFIG}=<checks.yaml>")
        val runs: List<CheckRun> = buildRuns(runtime, checksPath)
            ?: return Outcome.BadConfig("判据配置不合法：$checksPath（详见服务端日志）")

        val report = try {
            kotlinx.coroutines.runBlocking {
                CheckEngineImpl(NetconfSnapshotLoader({ error("结论只是视图，不取数") }, clock = clock), clock)
                    .conclude(device = DeviceRef(device), snapshot = snapshot, checks = runs, sentry = sentry)
            }
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            return Outcome.Failed("判定执行失败：${e.javaClass.simpleName}: ${e.message}")
        }

        val pass = report.reports.sumOf { r -> r.results.count { it.status == CheckStatus.PASS } }
        val fail = report.reports.sumOf { r -> r.results.count { it.status == CheckStatus.FAIL } }
        val basedOn = kinds.mapNotNull { kind -> data.read(device, kind)?.let { kind to it.fetchedAt } }.toMap()

        recordIfChanged(runtime, device, pass, fail, report, basedOn, clock)
        return Outcome.Ok(
            report = report,
            basedOn = basedOn,
            pass = pass,
            fail = fail,
            dataMissing = report.notRun.size,
            notRun = report.notRun.size,
            missing = missing,
        )
    }

    /** 判定变化 ⇒ 追加一条结论记录（回答"结论什么时候变过"）。 */
    private fun recordIfChanged(
        runtime: AppRuntime,
        device: String,
        pass: Int,
        fail: Int,
        report: InspectionReport,
        basedOn: Map<String, Instant>,
        clock: Clock,
    ) {
        val verdict = if (fail == 0) "PASS" else "FAIL"
        val last = runCatching { runtime.outcomes.recent(device, 1).firstOrNull() }.getOrNull()
        if (last != null && last.verdict == verdict && last.pass == pass && last.fail == fail) return
        runCatching {
            runtime.outcomes.append(
                com.oecm.host.store.OutcomeRow(
                    deviceId = device,
                    generation = 1,
                    at = clock.millis(),
                    pass = pass,
                    fail = fail,
                    dataMissing = report.notRun.size,
                    notRun = report.notRun.size,
                    verdict = verdict,
                    rulesDigest = "sha256:" + Canonical.digest(basedOn.keys.sorted().joinToString(",")),
                    inputsDigest = basedOn.entries.sortedBy { it.key }
                        .joinToString(",") { "${it.key}@${it.value}" },
                    actor = "view",
                    reason = null,
                ),
            )
        }
    }

    /**
     * 建检查计划（与整轮巡检**同一份**）。
     *
     * ⚠️⚠️ 键必须是 **CheckItem.id（"4" 这样的检查项编号）**，不是 `descriptor.id`（插件 id）。
     *    键错一个字段的后果是**全部落空** ⇒ 11 项全被当成"没有插件提供" ⇒ 产出一份
     *    `checksWithResults=0 / notRun=11` 的**空报告**，而且不报错。
     *    与 `InspectionRunner` 那一处（`.associateBy { it.id }`）必须同口径。
     */
    private fun buildRuns(runtime: AppRuntime, checksPath: java.nio.file.Path): List<CheckRun>? {
        val available = AppMain.checkItemsOf(runtime).associateBy { it.id }
        val parsed = ChecksConfigYaml.parseFile(
            checksPath,
            declaredPluginKeys = ChecksConfigYaml.declaredKeysOf(available.values),
            declaredPluginKinds = ChecksConfigYaml.declaredKindsOf(available.values),
        )
        if (!parsed.ok) return null
        val document = parsed.document ?: return null
        val plan = CheckPlan.build(available = available, configFor = { document.viewFor(it) })
        return if (plan.ok) plan.runs else null
    }
}
