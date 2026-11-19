/*
 * OECM — app
 * **把一次取数写进"设备当前数据"**（单步巡检与整轮巡检共用这一条通路）
 *
 * ============================================================================
 * 【为什么两条跑法都要写同一份数据】
 *
 *   用户裁定的模型是"每设备一份当前数据"，结论是这份数据的纯函数。
 *   如果只有"分步巡检"写当前数据、而"整轮巡检"只把报告塞进内存，那么：
 *     · 跑完一次整轮，结论视图会说"还没取过数据"（与刚跑完的事实矛盾）；
 *     · 两条跑法各有一套"最近一次数据"，界面显示的到底是谁的就说不清了。
 *   ⇒ 无论从哪条路取到数，都写进 `device_data`；结论永远只有一个来源。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.southbound.model.DeviceSnapshot

internal object CurrentDataWriter {

    /** 取数步 → 当前数据的 kind（`sentry` 不是取数步，但它的观察值也存一类）。 */
    fun kindOf(step: String): String = step

    /** 一类数据的 diff 条目（键 → 规范化文本）。 */
    fun entriesOf(kind: String, snapshot: DeviceSnapshot): List<Pair<String, String>> = when (kind) {
        DeviceDataStore.Kind.COMPONENTS -> buildList {
            snapshot.opticalPorts.forEach { (name, p) -> add("port:$name" to Canonical.opticalPort(p)) }
            snapshot.components.forEach { add("component:${it.name}" to Canonical.component(it)) }
        }
        DeviceDataStore.Kind.LINKS -> snapshot.crossLinks.map { Canonical.crossLink(it) to Canonical.crossLink(it) }
        DeviceDataStore.Kind.TOPOLOGIES ->
            snapshot.topologies.map { Canonical.topology(it) to Canonical.topology(it) }
        DeviceDataStore.Kind.ALARMS -> snapshot.alarms.map { Canonical.alarm(it) to Canonical.alarm(it) }
        else -> emptyList()
    }

    /**
     * 写入一类当前数据。
     *
     * @param actor 谁触发的（`api` / `cli` / `trigger`）
     * @param step 变化记录里的步骤名（与取数步的 wire 一致）
     * @param rawXml 设备原文（可重建）；null 时退回文本投影（只够 diff，**不可重建**）
     */
    fun write(
        deviceData: DeviceDataStore,
        device: String,
        kind: String,
        snapshot: DeviceSnapshot,
        rawXml: String?,
        actor: String,
        step: String = kind,
        partial: Boolean = false,
    ) {
        val entries = entriesOf(kind, snapshot)
        val payload = (rawXml ?: entries.joinToString("\n") { "${it.first}\t${it.second}" }).toByteArray()
        runCatching {
            deviceData.refresh(
                device = device,
                kind = kind,
                payload = payload,
                entries = entries,
                partial = partial,
                step = step,
                actor = actor,
                attemptId = "$device:$step:${System.nanoTime()}",
            )
        }
    }
}
