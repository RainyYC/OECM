/*
 * OECM — app
 * 最近一份快照的**内存缓存**（每设备一份）
 *
 * ============================================================================
 * 【它解决的问题：巡检前置的哨兵要"知道该打哪些口"，而设备没告诉我们】
 *
 *   真机 284 个 PORT 组件里 272 个带 `sentry-config`、12 个不带，但**名单没有全量确认**
 *   （`docs/哨兵与写路径-mock需求.md` §0.5/§12.2）。全量盲发 = 对 12 个没有该叶的口写配置，
 *   设备会回 `unknown-element`/`data-missing` 之类的错误。
 *
 *   ⇒ 唯一可靠的来源是**设备自己返回过的快照**：`opticalPorts[x].sentryConfig` 非空
 *     就是"这个口能收哨兵写"（那是设备刚才亲口说的，不是我们猜的）。
 *   ⇒ 故巡检跑成功后把那份快照留在内存里；下一次巡检的前置哨兵从这里取口清单。
 *
 * ============================================================================
 * 【为什么不做持久化，也不做"没有就现取一次"】
 *
 *   · 不持久化：快照是**设备当前状态**的事实，落盘后会被当成"设备现在还是这样"——
 *     而设备可能已经换板/换光口。重启后重新积累是诚实的行为。
 *   · 不"现取一次"：那等于在取快照**之前**先取一次快照（多一轮 4 次 RPC，§4.8 的预算）。
 *     没有历史快照时**跳过哨兵并记原因**（`no_snapshot`）才是诚实的：
 *     #9 读到的会是设备当前的状态（可能是上一轮巡检的旧值），报告如实反映。
 *
 * ⚠️ 线程安全：巡检在调度器的设备队列里跑，HTTP 只读；用不可变快照 + ConcurrentHashMap，
 *    不做粗粒度锁（读取方只需拿到"某一整份"，不需要与写入方互斥）。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.DeviceSnapshot
import java.util.concurrent.ConcurrentHashMap

/** 每设备最近一份成功取到的快照。见文件头。 */
class SnapshotCache {

    private val byDevice = ConcurrentHashMap<String, DeviceSnapshot>()

    /** 存一份（**成功**取到的才存：取数失败时引擎不会给出快照）。 */
    fun put(snapshot: DeviceSnapshot) {
        byDevice[snapshot.deviceRef.opaqueId] = snapshot
    }

    /** 某设备最近一份快照（没有则 null）。 */
    fun get(deviceId: String): DeviceSnapshot? = byDevice[deviceId]

    /** 存了几台设备（诊断用）。 */
    fun size(): Int = byDevice.size

    /** 清掉（关闭/测试用；幂等）。 */
    fun clear() = byDevice.clear()

    companion object {
        /**
         * 快照里**能收哨兵写**的口名（`sentryConfig` 非空），按名字排序。
         *
         * ⚠️ 排序是为了**输出稳定**（审计/日志里的顺序不随设备返回顺序漂移）；
         *    真机上口名恰好字典序 = 序号序，读日志的人不必对着两份列表比对。
         * ⚠️ 只看 `opticalPorts`：`components` 里没有 sentry 信息的组件（CHASSIS/OS/FAN…）
         *    本来就不在 `opticalPorts` 里。
         */
        fun sentryPorts(snapshot: DeviceSnapshot): List<String> =
            snapshot.opticalPorts.entries
                .filter { (_, port) -> port.sentryConfig.isNotEmpty() }
                .map { (name, _) -> name }
                .sorted()

        /** 设备 ref（测试/日志用）。 */
        fun refOf(snapshot: DeviceSnapshot): DeviceRef = snapshot.deviceRef
    }
}
