/*
 * OECM — app
 * 最近一次巡检报告的存放点（只读 HTTP 面的数据来源）
 *
 * ============================================================================
 * 【为什么是"内存里的最近一次"，而不是"路由里现跑一次"】
 *
 * 需求：DSH 插件要能取到**真实数据**（巡检报告）。两种做法：
 *
 *  ① 路由里现跑一次巡检（路由 → 引擎 → 设备）
 *  ② 报告由 `check run` 产出后放进这里，路由只读它  ← 本文件
 *
 * 选 ② 的理由是**后果不同**：
 *   · 做法 ① 等于"任何持有令牌的人都能让设备被巡检"。一次巡检是 4 次全量 RPC
 *     （§4.8：第 1 次 ~4.6s/652KB），而且**会占用设备的 RPC 队列** ——
 *     一个循环调用的脚本就能把设备拖慢。更糟的是它把"读数据"与"驱动现网动作"
 *     绑在了同一条权限上，而本笔刻意只开**只读**面。
 *   · 做法 ② 让"谁在什么时候巡检"仍然由**显式的 `check run`** 决定（谁发起、谁负责），
 *     HTTP 面只回答"最近一次的结果是什么"。这也让路由天然**幂等**。
 *
 * ⚠️ 因此：**报告为空时路由返回 404，而不是触发一次巡检**。这个"空"是
 *    "本次启动还没跑过巡检"，不是"设备没问题"——路由的响应里会写明这一点。
 *
 * ============================================================================
 * 【为什么不落盘】
 *
 * 报告是**观测快照**，不是台账（台账在审计里）。落盘的坏处很具体：
 *   · 重启后会被一份**用旧判据配置**跑出来的报告冒充"最近一次"，
 *     而运维可能刚改过 §14 的阈值 —— 那时报告里的 PASS/FAIL 已经没有意义；
 *   · 报告里含设备名与端口名，落盘就要多操心一份文件的权限与清理。
 * 故本笔只留内存：重启后先 `check run` 一次，HTTP 面才有的读。
 *   若将来确实需要历史报告，那应当是"落进审计/独立报表存储"的一笔设计，
 *   而不是把本类改成写文件。
 *
 * ⚠️ "最近一次"按**收到时刻**排序，而不是报告的 `startedAt`：
 *    两次巡检可以并发（不同设备/不同时长），较晚开始的那次可能**较早完成** ——
 *    若按 startedAt，会把一份更旧（但开始得更晚）的结果当成"最近一次"。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.engine.InspectionReport
import java.time.Clock
import java.time.Instant

/** 内存里的报告存放点。线程安全（HTTP 线程与巡检线程会同时碰它）。 */
class ReportHub(
    private val clock: Clock = Clock.systemUTC(),
) {
    /**
     * 一份已收到的报告 + 它**被收到的时刻**（不是报告自己的 startedAt，见文件头）。
     *
     * @param sentry 这一轮**前置哨兵**的结局（与这份报告同一轮；null = 没走到那一步）。
     *   ⚠️ 必须与报告**一起**存：只按设备 id 去进度库里查会拿错轮次——
     *      单飞窗口里"A 的报告还在、B 已经开始"是真实存在的（A 完成 → B begin 重置进度），
     *      那时报告是 A 的、查出来的哨兵却是 B 的（或 null）。同一轮就该存在同一个对象里。
     */
    data class Stored(
        val report: InspectionReport,
        val receivedAt: Instant,
        val sentry: SentryProgress? = null,
    )

    private val lock = Any()
    private val byDevice = LinkedHashMap<String, Stored>()
    private var latest: Stored? = null

    /** 存入一份报告（连同这一轮前置哨兵的结局）；返回存入的条目。 */
    fun put(
        report: InspectionReport,
        sentry: SentryProgress? = null,
    ): Stored {
        val stored = Stored(report, Instant.now(clock), sentry)
        synchronized(lock) {
            byDevice[report.device.opaqueId] = stored
            latest = stored
        }
        return stored
    }

    /** 最近**收到**的一份（没有任何报告时为 null）。 */
    fun latest(): Stored? = synchronized(lock) { latest }

    /** 某台设备最近一次的报告（不存在时为 null）。 */
    fun byDevice(deviceId: String): Stored? = synchronized(lock) { byDevice[deviceId] }

    /** 当前存了几台设备的报告（渲染用）。 */
    fun deviceCount(): Int = synchronized(lock) { byDevice.size }

    /** 已知设备 id（排序后，渲染用）。 */
    fun deviceIds(): List<String> = synchronized(lock) { byDevice.keys.sorted() }
}
