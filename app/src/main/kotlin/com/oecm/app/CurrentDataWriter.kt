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
    fun entriesOf(
        kind: String,
        snapshot: DeviceSnapshot,
    ): List<Pair<String, String>> =
        when (kind) {
            DeviceDataStore.Kind.COMPONENTS ->
                buildList {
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
     * 写入**哨兵的观察值**（`sentry` 不是取数步，但它的结局必须留下来）。
     *
     * ⚠️ 不留的后果有两个，都实测过：
     *   ① 状态接口永远显示「② 未运行」——跑过了也显示没跑；
     *   ② 结论视图拿不到"本轮跑过哨兵"，#8/#9 只能退回"设备遗留值"语义。
     * 故存成与取数步同样的一类当前数据（`sentry`），身份与时刻一并保留。
     */
    fun writeSentry(
        deviceData: DeviceDataStore,
        device: String,
        observation: com.oecm.plugin.SentryObservation,
        actor: String,
    ) {
        // ⚠️ 用**自解释的纯文本**，不引 JSON 库：这一层已经在用文本投影（entries），
        //    再引一个序列化依赖只为存六个字段不值得（app 模块里就没有 kotlinx.serialization）。
        val payload =
            buildString {
                append(
                    SENTRY_FIELDS.joinToString("|") {
                        when (it) {
                            "state" -> observation.state
                            "reason" -> observation.reason ?: ""
                            "ports" -> observation.ports.toString()
                            "polls" -> observation.polls.toString()
                            "elapsedMs" -> observation.elapsedMs.toString()
                            "stalled" -> observation.stalled.toString()
                            else -> ""
                        }
                    },
                )
                append('\n')
                observation.statesByPort.entries.sortedBy { it.key }.forEach { (port, state) ->
                    append(port).append('=').append(state).append('\n')
                }
            }
        // 变化记录的口径：每个口一行（"这个口这次是什么状态"），没有口时退一行总体状态
        val entries =
            if (observation.statesByPort.isEmpty()) {
                listOf("sentry" to "${observation.state}/${observation.reason ?: "-"}")
            } else {
                observation.statesByPort.entries
                    .sortedBy { it.key }
                    .map { it.key to it.value }
            }
        runCatching {
            deviceData.refresh(
                device = device,
                kind = DeviceDataStore.Kind.SENTRY,
                payload = payload.toByteArray(Charsets.UTF_8),
                entries = entries,
                step = DeviceDataStore.Kind.SENTRY,
                actor = actor,
                attemptId = "$device:sentry:${System.nanoTime()}",
            )
        }
    }

    /** [writeSentry] 的字段顺序（读侧与之逐字对应）。 */
    private val SENTRY_FIELDS = listOf("state", "reason", "ports", "polls", "elapsedMs", "stalled")

    /** 反序列化：与 [writeSentry] 成对存在，改格式必须同时改这两处。 */
    fun readSentry(text: String): com.oecm.plugin.SentryObservation? {
        val lines = text.split('\n').filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val head = lines[0].split('|')
        if (head.size != SENTRY_FIELDS.size) return null
        val map = SENTRY_FIELDS.zip(head).toMap()
        val states =
            lines
                .drop(1)
                .mapNotNull { line ->
                    val i = line.indexOf('=')
                    if (i <= 0) null else line.substring(0, i) to line.substring(i + 1)
                }.toMap()
        return com.oecm.plugin.SentryObservation(
            state = map["state"].orEmpty(),
            reason = map["reason"]?.takeIf { it.isNotEmpty() },
            ports = map["ports"]?.toIntOrNull() ?: 0,
            statesByPort = states,
            polls = map["polls"]?.toIntOrNull() ?: 0,
            elapsedMs = map["elapsedMs"]?.toLongOrNull() ?: 0L,
            stalled = map["stalled"] == "true",
        )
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
