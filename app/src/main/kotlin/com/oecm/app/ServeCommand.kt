/*
 * OECM — app
 * `serve --check=<设备id>`：常驻进程**启动时跑一次**巡检，把报告留在内存里
 *
 * ============================================================================
 * 【为什么需要它 —— `t33` 发现的那个缺口会让 HTTP 面在生产上永远是 NO_REPORT】
 *
 * `ReportHub` 是**进程内内存**对象，而它的写入点原本只有 `check run`，
 * 后者打印完报告就**退出**；`serve` 又从来不起报告。
 * ⇒ 带 HTTP 面的常驻进程**永远拿不到报告**，运维面板上只剩 `NO_REPORT`。
 * （`t33` 当时是"把 check run 的 stdout 用一页管道停住"才留住那份真报告的 ——
 *  那是验收夹具，**不是运维手段**。）
 *
 * 故本笔给常驻那条命令加一个**可选的启动时跑一次**：给了 `--check` 就先跑、再常驻。
 *
 * ============================================================================
 * 【三条边界（都是刻意划的，改之前请读）】
 *
 * ① **不给 `--check` ⇒ 行为与从前完全一致**（不跑巡检、不碰设备、不占端口变化）。
 *    默认行为不得被这一笔改变 —— 那会让"我只是起个服务"变成"我顺手动了设备"。
 *
 * ② **"有 FAIL" ≠ "服务起不来"**：报告里有 FAIL 是**业务结论**，`serve` 必须继续常驻。
 *    （`check run` 那里 6 是**终态**：它跑完就该按结论退出。同一条退出码在两条命令里
 *     语义不同是刻意的 —— 常驻命令把"业务结论"当启动失败就等于**设备一有问题服务就挂**。）
 *
 * ③ **本笔不开 HTTP 触发巡检**：`t32` 刻意保证了"任何请求下会话工厂调用数恒为 0"
 *    （HTTP 面**不替你触发设备访问**）。常驻进程缺报告的问题要在这里解决，
 *    而不是把"谁都能让设备被巡检"重新放进来。
 *
 * ⚠️ **本笔也不是调度**：周期巡检（§15 的 `interval` + 既有 `JobScheduler`）是后续单独一笔。
 *    见 `app/src/README.md` 的"留待后续"。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.device.DeviceProfile
import com.oecm.host.security.DeviceCredential
import com.oecm.southbound.transport.NetconfTransport
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import java.time.Clock

/** `serve` 的启动阶段（跑 `--check` 那一次）。 */
internal object ServeCommand {
    /**
     * 若给了 `--check`，跑一次巡检并把报告留在 [AppRuntime.reportHub]。
     *
     * @return **非 null = `serve` 必须就此退出**（没能产出报告，退出码沿用 `check run` 的约定）；
     *         `null` = 可以进入常驻（无论报告里有没有 FAIL）。
     */
    fun startupCheckIfRequested(
        config: AppConfig,
        runtime: AppRuntime,
        cmd: Command.Serve,
        env: Map<String, String>,
        out: (String) -> Unit,
        err: (String) -> Unit,
        clock: Clock = Clock.systemUTC(),
        transportFactory: (DeviceProfile, DeviceCredential, HostKeyPolicy) -> NetconfTransport =
            { profile, credential, policy -> CheckRunCommand.buildTransport(profile, credential, policy) },
    ): Int? {
        val deviceId = cmd.checkDeviceId ?: return null

        out("")
        out(
            "启动巡检（--check=$deviceId）：先跑一次该设备的巡检，把报告放进内存供只读 HTTP 面取用；" +
                "⚠️ 本笔不做周期巡检（那是后续单独一笔），故常驻期间报告不会自动刷新。",
        )

        // ⚠️ 走的是与 `check run` **同一条**路径（准入判定/配置校验/计划/传输/引擎都在 [CheckRunCommand.inspect] 里）：
        //    自己再拼一遍会在某次改动后分叉，而分叉的症状是"某个入口绕过了准入判定"。
        val outcome =
            CheckRunCommand.inspect(
                config = config,
                runtime = runtime,
                deviceId = deviceId,
                useMockDevice = cmd.mockDevice,
                env = env,
                out = out,
                err = err,
                clock = clock,
                transportFactory = transportFactory,
            )

        return when (outcome) {
            is InspectionOutcome.Stalled -> {
                err("巡检卡死，已放弃等待：${outcome.message}")
                err("处置：确认设备侧哨兵检测是否仍在进行；必要时手动触发一次哨兵，或等设备落定后重跑。")
                CheckRunCommand.EXIT_STALLED
            }
            is InspectionOutcome.Unavailable -> {
                // ★ 起点②：**没能产出报告**要响亮地退出（沿用 check run 的退出码），
                //    不要"降级成没有报告的常驻"——那会让运维以为服务正常、面板却永远是 NO_REPORT。
                err("")
                err(
                    "启动巡检未能产出报告 ⇒ serve 不会带着空面板常驻（退出码 ${outcome.exitCode}，" +
                        "与 check run 同一约定）。处置：修掉上面的原因后重试；" +
                        "或先不带 --check 起服务（面板会明确显示还没有报告）。",
                )
                outcome.exitCode
            }

            is InspectionOutcome.Reported -> {
                // 与 `check run` 同一套渲染：运维在两条命令里看到同一份报告。
                out("")
                out(CheckReportRenderer.render(outcome.report, CheckPlan.PLANNED, outcome.profile, outcome.checksPath))
                out("")
                CriteriaView.render(outcome.report, outcome.runs).forEach { out(it) }

                val web = runtime.webApi
                if (web != null) {
                    out("")
                    out(
                        "本次报告已就绪：http://127.0.0.1:${web.port}${WebApiRoutes.PATH_INSPECTION_REPORT}" +
                            "（Bearer 令牌见 ${config.web.authFile}）",
                    )
                } else {
                    out("")
                    out(
                        "⚠️ 只读 HTTP 面未启用（${ConfigKeys.WEB_ENABLED}=false）：报告只留在内存里，" +
                            "本次巡检的结论只有上面这些输出。",
                    )
                }

                // ★ 起点②：有 FAIL **不退出**。把业务结论当成启动失败 = 设备一有问题服务就挂，
                //    而"服务该不该跑"与"设备是否正常"是两件事。
                if (outcome.report.hasFailure()) {
                    out("")
                    out(
                        "⚠️ 报告里有 FAIL 结论 —— serve 不因此退出（继续常驻，退出码 6 是 check run 的终态语义）。" +
                            "面板上会照样显示这些 FAIL；修完设备后需要重启本进程或等后续的周期巡检。",
                    )
                }
                null
            }
        }
    }
}
