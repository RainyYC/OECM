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
 *     ⚠️ t19 起，本缓存**不再**是巡检的口清单来源（口清单只来自本轮 components）：
 *     它只服务"人在面板上手动触发哨兵"那条路由（那里没有本轮 components，只能看最近一份快照）。
 *     因此"没有快照"只影响手动触发（409），不再影响巡检。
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
        /** 设备 ref（测试/日志用）。 */
        fun refOf(snapshot: DeviceSnapshot): DeviceRef = snapshot.deviceRef
    }
}

/**
 * **"这台设备哪些口能收哨兵写"的唯一推导入口**。
 *
 * ============================================================================
 * 【为什么必须只有这一份】
 *
 *   同一个问题有两个调用方（t11 抽出来之前它们各写了一份）：
 *     · 巡检前置（[InspectionSentry]）：触发巡检时先把哨兵打一遍；
 *     · 按钮路由 `POST /api/devices/sentry/start`：`ports` 缺省时用它推导。
 *   两处各写一份的后果是**分叉**：一边按"有 sentryConfig 就算"，另一边某天加了
 *   "只看业务口"之类的判断，于是面板点出来打的口与巡检打的口不是同一批——
 *   而两边都自称"哨兵能力口"，日志里也看不出差别。
 *   ⇒ 规则只在 [capablePorts] 里写一次，[fromSnapshot] 是它的"带缓存查询"外壳。
 *   （t10 的教训已经写在 `SentryStart` 的文件头：同一个动作只留一份流程。）
 *
 * ============================================================================
 * 【为什么返回 `null` 与空表是两件事】
 *
 *   · `null` = **没有快照** ⇒ 我们不知道，处置是"先跑一次巡检"；
 *   · 空表  = 有快照，但这台设备**一个带 sentry-config 的口都没有**
 *            ⇒ 它可能就没有哨兵能力，处置是"看设备型号/配置"，与"去跑一次巡检"不同。
 *   调用方（HTTP 409 的两个码；巡检侧的 `no_sentry_ports`）都要分开说。
 * ============================================================================
 */
internal object SentryPorts {
    /**
     * 从"该设备最近一份快照"推导哨兵能力口。
     *
     * @return null = 没有历史快照（**不知道**，不是"没有口"）；否则为排好序的口名（可能为空）
     */
    fun fromSnapshot(
        cache: SnapshotCache,
        deviceId: String,
    ): List<String>? = cache.get(deviceId)?.let { capablePorts(it) }

    /**
     * 快照里**能收哨兵写**的口名（`sentryConfig` 非空），按名字排序。
     *
     * ⚠️ 只看 `opticalPorts`：`components` 里没有 sentry 信息的组件（CHASSIS/OS/FAN…）
     *    本来就不在 `opticalPorts` 里。
     * ⚠️ 排序是为了**输出稳定**（审计/日志里的顺序不随设备返回顺序漂移）；
     *    真机上口名恰好字典序 = 序号序，读日志的人不必对着两份列表比对。
     * ⚠️ 判断依据只有"设备自己返回过 sentryConfig"这一条 —— 不按名字前缀猜、
     *    不拿"业务口/光源口"之类的推测替代（§15 红线 3：不得按名字前缀猜角色）。
     */
    fun capablePorts(snapshot: DeviceSnapshot): List<String> =
        snapshot.opticalPorts.entries
            .filter { (_, port) -> port.sentryConfig.isNotEmpty() }
            .map { (name, _) -> name }
            .sorted()

    /** 该快照里**没有** sentry-config 的口（诊断用：解释"为什么这些口不在清单里"）。 */
    fun nonCapablePorts(snapshot: DeviceSnapshot): List<String> =
        snapshot.opticalPorts.entries
            .filter { (_, port) -> port.sentryConfig.isEmpty() }
            .map { (name, _) -> name }
            .sorted()
}
