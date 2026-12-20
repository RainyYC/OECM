/*
 * OECM — southbound / parse
 * 解析器实现：NETCONF XML → §13.2 冻结数据模型
 *
 * 契约约束（NetconfXmlParser 注释，不得违反）：
 *  1. 单位归一化在本层完成（0.1dBm → dBm，走 BigDecimal.movePointLeft(1)）
 *  2. 幂等/无状态：不持有设备状态，同输入必得同输出
 *  3. 未识别值不抛异常（记 missingPaths 或归兜底枚举）；只有结构性错误抛 ParseException
 *  4. 所有叶按命名空间匹配，不得只按 local name
 *
 * ⚠️ 本阶段最危险的失效模式（双向静默通过，见 MissingTracker 与 OpticalPort 注释）：
 *    把"叶不存在"补成 -60.0 → 检查项 3 全部通过（漏报）
 *    把"值 = -60.0"当成缺失 → 检查项 3 永远判不出异常（漏报）
 *    两种错法都不抛异常。下面的实现刻意让这两条路径在【代码结构上分离】：
 *      节点不存在 → 记 missing；节点存在 → 无论其值是多少都当成真实测量值。
 */
package com.oecm.southbound.parse

import com.oecm.southbound.model.AdminState
import com.oecm.southbound.model.Alarm
import com.oecm.southbound.model.Component
import com.oecm.southbound.model.ComponentType
import com.oecm.southbound.model.CrossLink
import com.oecm.southbound.model.CrossMode
import com.oecm.southbound.model.LinkState
import com.oecm.southbound.model.OperStatus
import com.oecm.southbound.model.OpticalPort
import com.oecm.southbound.model.OpticalPower
import com.oecm.southbound.model.PortLinkState
import com.oecm.southbound.model.RemoteSwitchPort
import com.oecm.southbound.model.SentryConfig
import com.oecm.southbound.model.SentryDirection
import com.oecm.southbound.model.SentryState
import com.oecm.southbound.model.Threshold
import com.oecm.southbound.model.TopologyEntry
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.SAXException
import java.io.IOException

/**
 * NETCONF XML 解析器的默认实现（无状态 → 可安全共享/复用）。
 *
 * 不持有任何可变字段：同一份输入必然得到同一份输出（契约约束 2）。
 */
class NetconfXmlParserImpl : NetconfXmlParser {
    // ========================================================================
    // 1. 全量 components 解析
    // ========================================================================

    override fun parseComponents(xml: String): ComponentsParseResult {
        val data = parseEnvelope(xml)
        val missing = MissingTracker()

        // <components xmlns="http://openconfig.net/yang/platform">
        // ⚠️ 只取 oc-platform 命名空间下的 components：running 里还有
        //    interfaces / system / topologies 等根，按 local name 匹配会误取。
        val componentsEl =
            data
                .childElements()
                .firstOrNull { it.matches(Q(NS_OC_PLATFORM, "components")) }

        // <components/> 整体缺席是结构性异常：设备对 subtree filter 的支持是实测过的，
        // 拉全量却拿不到 components 根，说明响应与 §3 模型不符 → 抛异常而非静默返回空表。
        // （静默返回空表会让 284 个端口"全部消失"，引擎会报成"设备无端口"这种误导性结论。）
        if (componentsEl == null) {
            throw ParseException(
                "响应中缺少 components 根（期望命名空间 $NS_OC_PLATFORM）；" +
                    "data 下实际子元素：" + data.childElements().joinToString { it.tagName },
            )
        }

        val components = ArrayList<Component>()
        val opticalPorts = LinkedHashMap<String, OpticalPort>()

        var nameless = 0
        for (compEl in componentsEl.children(Q(NS_OC_PLATFORM, "component"))) {
            // 组件名先取出来：缺失语义的记录都挂在组件名上
            val compName = readComponentName(compEl)
            // --- config/thresholds（dc-oxc-interface，0.1dBm → dBm）---
            // ⚠️ 在组件级无条件解析，与 optical-port 是否存在无关：
            //    thresholds 挂在 component/config 下（§3 augment 路径 + §4.1/§4.4 样本），
            //    板卡同样可以有阈值配置（OCS-1-1 没有，但这不是结构约束）。
            //    解析一次后同时供 Component 与 OpticalPort 使用，避免重复记缺失。
            val thresholds = parseThresholds(compEl, compName, missing)

            val comp = parseComponent(compEl, missing)
            if (comp.name.isEmpty()) {
                // 无 name 的 component 无法被任何检查项定位（name 是模型主键），
                // 也无法进 opticalPorts 映射。跳过并计数，不抛异常——
                // 一条畸形条目不该让 652KB 响应整体作废（契约约束 3）。
                nameless++
                continue
            }
            components += comp
            // 仅当确有 optical-port 容器时才进映射（§13.2 ComponentsParseResult 契约）
            parseOpticalPortIfPresent(compEl, comp, thresholds, missing)?.let { opticalPorts[comp.name] = it }
        }

        // 全部条目都没有 name = 响应结构与 §3 模型不符，属结构性错误 → 抛。
        // （部分缺失则容忍：好过整份响应作废。）
        if (nameless > 0 && components.isEmpty()) {
            throw ParseException("components 下共 $nameless 个 component 条目，但均无 name（模型主键缺失）")
        }

        return ComponentsParseResult(
            components = components,
            opticalPorts = opticalPorts,
            missingPaths = missing.toSet(),
        )
    }

    // ========================================================================
    // 2. 交叉 links 解析
    // ========================================================================

    override fun parseCrossLinks(xml: String): ParseOutcome<List<CrossLink>> {
        val data = parseEnvelope(xml)
        val missing = MissingTracker()

        // ⚠️ 存在性语义（§4.5 实测闭合，必须区分两种形态）：
        //    - links 容器【不存在】→ 无交叉，返回空表（不是缺失、更不是异常）
        //    - links 容器存在但为空 → 无交叉，返回空表
        //    二者均归"无交叉"。同理单条 link 缺席 ≠ 该 link 处于 DOWN。
        val linksEl =
            data
                .childElements()
                .firstOrNull { it.matches(Q(NS_HW_DC_OXC_CROSS, "links")) }
                ?: return ParseOutcome(emptyList(), missing.toSet())

        val links = ArrayList<CrossLink>()
        for (linkEl in linksEl.children(Q(NS_HW_DC_OXC_CROSS, "link"))) {
            links += parseCrossLink(linkEl, missing)
        }
        return ParseOutcome(links, missing.toSet())
    }

    // ========================================================================
    // 3. 拓扑解析（huawei-dc-oxc-topology）
    // ========================================================================

    /**
     * 解析 `topologies` 响应。
     *
     * ⚠️ 为什么必须按命名空间定位：`topology` / `switch-port` 这类名字在其它根下也可能
     *    出现（running 顶层有 4 根），按 local name 匹配会**误取而不报错**——
     *    那类错误在判据上表现为"拓扑看着有、其实取的是别的东西"。
     *
     * ⚠️ 存在性语义（与 links/alarms 同一口径）：
     *    - `topologies` 容器不存在 → 返回空表（**不是异常**）：本叶不可用由上层处置，
     *      解析层的职责只是如实反映"响应里没有它"；
     *    - 容器存在但没有条目 → 空表。
     *    两者都由取数层（engine）负责"取不到就拒绝产出快照"——
     *    解析层在这里抛异常会让"设备确实没有拓扑"变成整份响应作废，那是两回事。
     */
    override fun parseTopologies(xml: String): ParseOutcome<List<TopologyEntry>> {
        val data = parseEnvelope(xml)
        val missing = MissingTracker()

        val topologiesEl =
            data
                .childElements()
                .firstOrNull { it.matches(Q(NS_HW_DC_OXC_TOPOLOGY, "topologies")) }
                ?: return ParseOutcome(emptyList(), missing.toSet())

        val entries = ArrayList<TopologyEntry>()
        var keyless = 0
        for (topoEl in topologiesEl.children(Q(NS_HW_DC_OXC_TOPOLOGY, "topology"))) {
            // ⚠️ oxc-port 是 list key，也是 missing 记录的 componentName 来源，故先取。
            val oxcPort = topoEl.childText(Q(NS_HW_DC_OXC_TOPOLOGY, "oxc-port"))
            if (oxcPort.isNullOrBlank()) {
                // 没有 list key 的条目无法被任何检查项定位（既不能进快照，也无法记缺失：
                // MissingPathKey 拒绝空白组件名）。跳过并计数，不抛——
                // 一条畸形条目不该让整份响应作废（契约约束 3）。
                keyless++
                continue
            }

            val key = oxcPort.trim()
            val remote = parseSwitchPort(topoEl, key, missing)
            entries += TopologyEntry(oxcPort = key, remote = remote)
        }

        // 有条目但全部没有 list key = 响应结构与 §3 模型不符，属结构性错误 → 抛。
        // （部分缺失则容忍：好过整份响应作废。与 components 的无 name 条目同一口径。）
        if (keyless > 0 && entries.isEmpty()) {
            throw ParseException("topologies 下共 $keyless 个 topology 条目，但均无 oxc-port（list key 缺失）")
        }

        return ParseOutcome(entries, missing.toSet())
    }

    /**
     * 解析远端交换机端口（`switch-port` / grouping remote-info）。
     *
     * ⚠️⚠️ 本方法**不把零值当信息**：现场"远端未填"表现为**字段存在但值为零/空**
     *    （`ne-ip = 0:0:0:0:0:0:0:0`、`sn-id` 空、`pod/frame/slot/subcard/port` 全 0）。
     *    若照单收下，检查层会拿到一个"指向 0 号框 0 号槽 0 号口"的**看似真实**的远端对象，
     *    而"未填"与"真的连到 0 号口"在处置上完全相反。
     *    故这里把取值交给 [RemoteSwitchPort.of] 统一判定（文本→类型在解析层，零值/空 = 无信息在模型层）：
     *    全零/空 ⇒ `null`。
     *
     * ⚠️ 与 missingPaths 的分工：**叶缺席**才记 missing（含整个 switch-port 容器缺席），
     *    叶存在但值为零/空**不**记 —— 它不是"未返回"，而是设备明确返回了零值。
     *    两者都导致 `remote == null`，但据此可分辨，供检查层写更精确的 detail。
     */
    private fun parseSwitchPort(
        topoEl: Element,
        oxcPort: String,
        missing: MissingTracker,
    ): RemoteSwitchPort? {
        val switchEl = topoEl.child(Q(NS_HW_DC_OXC_TOPOLOGY, "switch-port"))
        if (switchEl == null) {
            recordSwitchPortAbsent(oxcPort, missing)
            return null
        }

        /**
         * 字符串叶。
         *
         * ⚠️ 用 [Element.has] 区分两种"拿不到值"，它们的诊断意义不同：
         *    · 节点**不存在**  → 记缺失（"该叶本次未返回"）；
         *    · 节点存在但**文本为空**（`<sn-id/>`）→ **不**记缺失：空串是 `type string` 的合法取值，
         *      而且现场真机就是这么写的（`sn-id` 空）。把它记成"未返回"会让
         *      "设备明确返回了空值"与"设备没返这个叶"混为一谈。
         *    两者在模型层都落成"该字段无信息"（[RemoteSwitchPort.of]），所以判据不受影响，
         *    但排查时能分清。
         */
        fun stringLeaf(
            name: String,
            path: String,
        ): String? {
            val q = Q(NS_HW_DC_OXC_TOPOLOGY, name)
            if (!switchEl.has(q)) {
                missing.record(oxcPort, path)
                return null
            }
            return switchEl.childText(q)
        }

        /**
         * 整数叶（uint16）。
         *
         * ⚠️ 节点不存在、或文本为空、或文本不是数字 —— **都**记缺失（契约约束 3 的口径：
         *    未识别值走 missingPaths，不抛异常）。理由与字符串叶不同：uint16 的**空值/非数字
         *    都不是合法取值**，我们没有类型去表达它，只能如实说"这个叶本次不可用"。
         * ⛔ 注意"值是 `0`"**不**记缺失 —— 0 是设备明确给出的值，只是按 YANG 的
         *    `default "0"` 语义表示"未指定"；那份判定归 [RemoteSwitchPort.of]。
         */
        fun uintLeaf(
            name: String,
            path: String,
        ): Int? {
            val q = Q(NS_HW_DC_OXC_TOPOLOGY, name)
            if (!switchEl.has(q)) {
                missing.record(oxcPort, path)
                return null
            }
            val v = switchEl.childText(q)?.toIntOrNull()
            if (v == null) missing.record(oxcPort, path)
            return v
        }

        return RemoteSwitchPort.of(
            snId = stringLeaf("sn-id", LeafPaths.TOPOLOGY_REMOTE_SN_ID),
            neIp = stringLeaf("ne-ip", LeafPaths.TOPOLOGY_REMOTE_NE_IP),
            podId = uintLeaf("pod-id", LeafPaths.TOPOLOGY_REMOTE_POD_ID),
            frameId = uintLeaf("frame-id", LeafPaths.TOPOLOGY_REMOTE_FRAME_ID),
            slotId = uintLeaf("slot-id", LeafPaths.TOPOLOGY_REMOTE_SLOT_ID),
            subcardId = uintLeaf("subcard-id", LeafPaths.TOPOLOGY_REMOTE_SUBCARD_ID),
            portId = uintLeaf("port-id", LeafPaths.TOPOLOGY_REMOTE_PORT_ID),
        )
    }

    /** 整个 switch-port 容器缺席：其下全部被建模的叶都记缺失。 */
    private fun recordSwitchPortAbsent(
        oxcPort: String,
        missing: MissingTracker,
    ) {
        missing.record(oxcPort, LeafPaths.TOPOLOGY_SWITCH_PORT)
        missing.record(oxcPort, LeafPaths.TOPOLOGY_REMOTE_SN_ID)
        missing.record(oxcPort, LeafPaths.TOPOLOGY_REMOTE_NE_IP)
        missing.record(oxcPort, LeafPaths.TOPOLOGY_REMOTE_POD_ID)
        missing.record(oxcPort, LeafPaths.TOPOLOGY_REMOTE_FRAME_ID)
        missing.record(oxcPort, LeafPaths.TOPOLOGY_REMOTE_SLOT_ID)
        missing.record(oxcPort, LeafPaths.TOPOLOGY_REMOTE_SUBCARD_ID)
        missing.record(oxcPort, LeafPaths.TOPOLOGY_REMOTE_PORT_ID)
    }

    // ========================================================================
    // 4. 告警解析
    // ========================================================================

    override fun parseAlarms(xml: String): ParseOutcome<List<Alarm>> {
        val data = parseEnvelope(xml)
        val missing = MissingTracker()

        // <system xmlns="http://openconfig.net/yang/system"><alarms>
        // ⚠️ 当前设备告警为空，返回 <data/>（§4.3）——这是正常态，不是错误。
        val alarmsEl =
            data
                .childElements()
                .firstOrNull { it.matches(Q(NS_OC_SYSTEM, "system")) }
                ?.child(Q(NS_OC_SYSTEM, "alarms"))
                ?: return ParseOutcome(emptyList(), missing.toSet())

        val alarms = ArrayList<Alarm>()
        for (alarmEl in alarmsEl.children(Q(NS_OC_SYSTEM, "alarm"))) {
            parseAlarm(alarmEl, missing)?.let { alarms += it }
        }
        return ParseOutcome(alarms, missing.toSet())
    }

    // ========================================================================
    // 组件级字段
    // ========================================================================

    private fun parseComponent(
        el: Element,
        missing: MissingTracker,
    ): Component {
        // name：list key，取 component/name（§13.2 必）。
        // ⚠️ 取不到 name 就无法构造 Component——但也不该抛异常让整份 652KB 响应作废。
        //    此处返回空串，由调用方循环跳过该条目并计数（见 readComponentName）。
        val name = readComponentName(el)

        val stateEl = el.child(Q(NS_OC_PLATFORM, "state"))
        val configEl = el.child(Q(NS_OC_PLATFORM, "config"))

        // --- state/type：驱动端口/板卡角色。未识别 → OTHER（§13.2 兜底），不抛异常 ---
        val rawType = stateEl?.childText(Q(NS_OC_PLATFORM, "type"))
        val type = resolveComponentType(rawType, name, missing)

        // --- state/oper-status：全集未知（§11 B2），未识别 → null 并记缺失 ---
        val rawOper = stateEl?.childText(Q(NS_OC_PLATFORM, "oper-status"))
        val operStatus = resolveOperStatus(rawOper, name, missing)

        // --- state/description：板卡必 / 端口选（§13.2）---
        // ⚠️ 统一口径（Lead 裁决，契约注释已更新）：解析层【只做存在性判断】，
        //    叶不在响应里就如实记缺失，【不】判断"该端口角色本就没有此叶"。
        //    上一版这里写过 `type != PORT` 的条件——那是解析层在按组件类型推断角色语义，
        //    与 §15 红线 5（角色判定由配置给出、不得在代码里猜）冲突，已删除。
        //    角色是否"本该有"由检查层查 §14 配置决定（SKIPPED_ROLE / DATA_MISSING）。
        val description = stateEl?.childText(Q(NS_OC_PLATFORM, "description"))
        if (description == null) {
            missing.record(name, LeafPaths.STATE_DESCRIPTION)
        }

        // --- state/temperature/instant（摄氏度，模型里唯一非 dBm 的度量）---
        // 按统一口径：温度容器缺席即记缺失（真机样本中端口普遍不返回温度，
        // 该缺失由检查层按角色决定处置，解析层不预判）。
        val temperatureEl = stateEl?.child(Q(NS_OC_PLATFORM, "temperature"))
        if (temperatureEl == null) missing.record(name, LeafPaths.STATE_TEMPERATURE)
        val temperatureC =
            temperatureEl
                ?.childText(Q(NS_OC_PLATFORM, "instant"))
                ?.let { UnitNormalizer.plainDouble(it) }

        // --- transceiver/state/laser-bias-current（platform/transceiver 命名空间）---
        // 检查项 5 的数据源。字段挂 Component 而非 OpticalPort：
        // 依据 §4.2 样本层级，transceiver 与 optical-port 是【兄弟节点】（同在 component 下）。
        val laserBiasCurrentMa = parseLaserBiasCurrentMa(el, name, missing)

        // --- config/thresholds 已在循环中按组件级解析并传入组件/光口，此处不再重复 ---

        return Component(
            name = name,
            description = description,
            type = type,
            operStatus = operStatus,
            adminState =
                resolveAdminState(
                    // state 优先，config 兜底（§4.4 样本两处都有；§4.1 只有 config 有 name）
                    stateEl?.childText(Q(NS_OC_PLATFORM, "admin-state"))
                        ?: configEl?.childText(Q(NS_OC_PLATFORM, "admin-state")),
                ),
            hardwareVersion = stateEl?.childText(Q(NS_OC_PLATFORM, "hardware-version")),
            softwareVersion = stateEl?.childText(Q(NS_OC_PLATFORM, "software-version")),
            serialNo = stateEl?.childText(Q(NS_OC_PLATFORM, "serial-no")),
            partNo = stateEl?.childText(Q(NS_OC_PLATFORM, "part-no")),
            mfgDate = stateEl?.childText(Q(NS_OC_PLATFORM, "mfg-date")),
            temperatureC = temperatureC,
            laserBiasCurrentMa = laserBiasCurrentMa,
            properties = parseProperties(el, name, missing),
        )
    }

    /**
     * properties/property[name]/state/value → Map<String, String>。
     *
     * ⚠️ value 刻意保持 String（§13.2 注释）：灭灯判定是 `== "false"`，
     *    解析层【不做】Boolean 语义转换——否则未识别取值会被静默变成 false，
     *    而那正是"灭灯判定漏报"的成因。
     *
     * ⚠️ 检查项 10 关心的两个属性（rx/tx-port-fault）按统一口径记缺失：
     *    它们是模型里【被显式建模】的叶路径（[LeafPaths.PROPERTY_RX_PORT_FAULT]
     *    等已在 §2-10 的取数路径中列明），故缺席即记缺失。
     *    至于"SR/MON 口本就没有这两个属性"，属角色语义 → 由检查层查 §14 配置判定，
     *    解析层不预设（§15 红线 5）。
     */
    private fun parseProperties(
        el: Element,
        compName: String,
        missing: MissingTracker,
    ): Map<String, String> {
        val propsEl = el.child(Q(NS_OC_PLATFORM, "properties"))
        val out = LinkedHashMap<String, String>()
        if (propsEl == null) {
            // 整块 properties 缺席：两个被建模的属性都记缺失
            missing.record(compName, LeafPaths.PROPERTY_RX_PORT_FAULT)
            missing.record(compName, LeafPaths.PROPERTY_TX_PORT_FAULT)
            return out
        }
        for (p in propsEl.children(Q(NS_OC_PLATFORM, "property"))) {
            // property 的 name 在 config/name 与 state/name 下都出现，直接取 component 层的 name 叶
            val pname =
                p.childText(Q(NS_OC_PLATFORM, "name"))
                    ?: p.child(Q(NS_OC_PLATFORM, "config"))?.childText(Q(NS_OC_PLATFORM, "name"))
                    ?: p.child(Q(NS_OC_PLATFORM, "state"))?.childText(Q(NS_OC_PLATFORM, "name"))
                    ?: continue // 无名 property 无法表达语义，跳过（不抛异常）
            // state/value 优先，config/value 兜底：§4.4 的 sentry-period 只有 config/value
            val value =
                p.child(Q(NS_OC_PLATFORM, "state"))?.childText(Q(NS_OC_PLATFORM, "value"))
                    ?: p.child(Q(NS_OC_PLATFORM, "config"))?.childText(Q(NS_OC_PLATFORM, "value"))
            if (value != null) {
                out[pname] = value
            } else {
                // property 存在但值读不到 → 按名称记入对应叶路径（仅两个已建模的属性有路径）
                when (pname) {
                    "rx-port-fault" -> missing.record(compName, LeafPaths.PROPERTY_RX_PORT_FAULT)
                    "tx-port-fault" -> missing.record(compName, LeafPaths.PROPERTY_TX_PORT_FAULT)
                    // 其它属性（sentry-period / patch-version 等）未建模为独立叶，不记
                }
            }
        }
        // 两个被建模的属性若整条 property 缺席，同样记缺失
        if (!out.containsKey("rx-port-fault")) missing.record(compName, LeafPaths.PROPERTY_RX_PORT_FAULT)
        if (!out.containsKey("tx-port-fault")) missing.record(compName, LeafPaths.PROPERTY_TX_PORT_FAULT)
        return out
    }

    private fun resolveComponentType(
        raw: String?,
        compName: String,
        missing: MissingTracker,
    ): ComponentType? {
        if (raw == null) {
            // 叶不存在：记缺失，且【不】伪造取值
            missing.record(compName, LeafPaths.STATE_TYPE)
            return null
        }
        return ComponentType.fromYang(raw) ?: ComponentType.OTHER
    }

    private fun resolveOperStatus(
        raw: String?,
        compName: String,
        missing: MissingTracker,
    ): OperStatus? {
        if (raw == null) {
            missing.record(compName, LeafPaths.STATE_OPER_STATUS)
            return null
        }
        val v = OperStatus.fromYang(raw)
        if (v == null) {
            // 未识别取值（§11 B2：全集未知）。不抛异常、也不假装成 UNKNOWN——
            // 模型有 UNKNOWN 项，但它表示"设备报的就是 UNKNOWN"，与"我们不认识"是两回事。
            // 故记缺失，让检查项走 DATA_MISSING 而不是把它当成一个正常状态比较。
            missing.record(compName, LeafPaths.STATE_OPER_STATUS)
        }
        return v
    }

    private fun resolveAdminState(raw: String?): AdminState? = if (raw == null) null else AdminState.fromYang(raw)

    // ========================================================================
    // 光口（optical-port）
    // ========================================================================

    /**
     * 解析 optical-port 容器。
     *
     * ⚠️ 无 optical-port 容器时的处理（统一口径：解析层只做存在性判断）：
     *    容器不在响应里 → 不产出 OpticalPort，但【如实记入】其下全部被建模的叶路径。
     *    上一版这里是直接 return null 而不记任何缺失，理由是"板卡没有光口属正常"——
     *    那正是解析层在做角色语义判断，与 §15 红线 5 冲突。
     *    现在由检查层查 §14 配置决定这些缺失算 SKIPPED_ROLE 还是 DATA_MISSING。
     *
     * @return 无 optical-port 容器时返回 null（不进 opticalPorts 映射，但已记缺失）。
     */
    private fun parseOpticalPortIfPresent(
        compEl: Element,
        comp: Component,
        compiledThresholds: List<Threshold>,
        missing: MissingTracker,
    ): OpticalPort? {
        val portEl = compEl.child(Q(NS_OC_LINE_COMMON, "optical-port"))
        if (portEl == null) {
            recordOpticalPortAbsent(comp.name, missing)
            return null
        }
        val name = comp.name

        val stateEl = portEl.child(Q(NS_OC_LINE_COMMON, "state"))
        val portConfigEl = portEl.child(Q(NS_OC_LINE_COMMON, "config"))

        // --- 光功率（dBm，【不缩放】）---
        // ⚠️ 节点不存在 → null + missing；节点存在且 instant=-60.0 → 真实测量值，原样保留。
        //    两条路径在此分叉，互不影响（本阶段最危险的失效模式，见文件头注释）。
        val inputPower = parsePower(stateEl, LeafPaths.INPUT_POWER, name, missing)
        val outputPower = parsePower(stateEl, LeafPaths.OUTPUT_POWER, name, missing)

        // --- link-state（华为扩展，dc-oxc-interface）---
        val linkState =
            parseEnumLeaf(
                stateEl = stateEl,
                leaf = "link-state",
                leafNs = NS_HW_DC_OXC_INTERFACE,
                path = LeafPaths.LINK_STATE,
                compName = name,
                missing = missing,
                convert = PortLinkState::fromYang,
            )

        // --- 4 个衰减叶（0.1dBm → dBm，走 BigDecimal.movePointLeft(1)）---
        val infAbs = parseTenthDbm(stateEl, "infiber-absolute-atten", LeafPaths.INFIBER_ABSOLUTE_ATTEN, name, missing)
        val infRel = parseTenthDbm(stateEl, "infiber-relative-atten", LeafPaths.INFIBER_RELATIVE_ATTEN, name, missing)
        val outAbs = parseTenthDbm(stateEl, "outfiber-absolute-atten", LeafPaths.OUTFIBER_ABSOLUTE_ATTEN, name, missing)
        val outRel = parseTenthDbm(stateEl, "outfiber-relative-atten", LeafPaths.OUTFIBER_RELATIVE_ATTEN, name, missing)

        // --- 阈值（0.1dBm → dBm）---
        // 已在 parseComponent 里按 component/config 解析（见那里的说明），此处直接复用，
        // 避免对同一份配置解析两次、也就不会重复记缺失。
        val thresholds = compiledThresholds

        // --- 哨兵配置（list，key = dir，恒 in/out 两条）---
        val sentryConfig = parseSentryConfigs(portConfigEl, name, missing)

        // --- transceiver/state/laser-bias-current 的解析在 parseComponent 里完成 ---
        // （该字段挂 Component：transceiver 与 optical-port 是兄弟节点，见 §4.2 样本）

        return OpticalPort(
            ownerComponent = name,
            inputPower = inputPower,
            outputPower = outputPower,
            linkState = linkState,
            thresholds = thresholds,
            sentryConfig = sentryConfig,
            infiberAbsoluteAttenDbm = infAbs,
            infiberRelativeAttenDbm = infRel,
            outfiberAbsoluteAttenDbm = outAbs,
            outfiberRelativeAttenDbm = outRel,
        )
    }

    /**
     * power 容器 → OpticalPower（dBm）。
     *
     * ⚠️ 缺失语义在此定型，务必对照 §13.1-2 阅读：
     *    - 容器不存在        → 返回 null 且记 missing（"本次未返回"）
     *    - 容器存在、instant 存在 → 构造 OpticalPower，【哪怕 instant == -60.0】
     *                          -60.0 是"无光"这一真实测量值，不是缺失
     *    - 容器存在、instant 缺失/非数值 → 返回 null 且记 missing（无法表达该容器）
     */
    private fun parsePower(
        stateEl: Element?,
        path: String,
        compName: String,
        missing: MissingTracker,
    ): OpticalPower? {
        val leafName = path.substringAfterLast('/')
        val powerEl = stateEl?.child(Q(NS_OC_LINE_COMMON, leafName))
        if (powerEl == null) {
            missing.record(compName, path)
            return null
        }
        val instant = UnitNormalizer.dbm(powerEl.childText(Q(NS_OC_LINE_COMMON, "instant")))
        if (instant == null) {
            // 容器在但读数不可用 —— 记缺失。不得退回 -60.0（那会让检查项 3 静默"通过"）。
            missing.record(compName, path)
            return null
        }
        return OpticalPower(
            instant = instant,
            min = UnitNormalizer.dbm(powerEl.childText(Q(NS_OC_LINE_COMMON, "min"))),
            max = UnitNormalizer.dbm(powerEl.childText(Q(NS_OC_LINE_COMMON, "max"))),
            intervalNanos = UnitNormalizer.nanos(powerEl.childText(Q(NS_OC_LINE_COMMON, "interval"))),
        )
    }

    /** 0.1dBm 类型叶（atten）：存在则 ÷10，不存在则记缺失。 */
    private fun parseTenthDbm(
        stateEl: Element?,
        leaf: String,
        path: String,
        compName: String,
        missing: MissingTracker,
    ): Double? {
        val raw = stateEl?.childText(Q(NS_HW_DC_OXC_INTERFACE, leaf))
        if (raw == null) {
            missing.record(compName, path)
            return null
        }
        val v = UnitNormalizer.tenthDbmToDbm(raw)
        if (v == null) missing.record(compName, path)
        return v
    }

    /**
     * 通用枚举叶解析：存在 → 转换；不存在或未识别 → null + 记缺失。
     *
     * ⚠️ 未识别取值记缺失而非抛异常（契约约束 3）：把未知值当异常会让新固件击穿引擎。
     */
    private fun <T> parseEnumLeaf(
        stateEl: Element?,
        leaf: String,
        leafNs: String,
        path: String,
        compName: String,
        missing: MissingTracker,
        convert: (String?) -> T?,
    ): T? {
        val raw = stateEl?.childText(Q(leafNs, leaf))
        if (raw == null) {
            missing.record(compName, path)
            return null
        }
        val v = convert(raw)
        if (v == null) missing.record(compName, path)
        return v
    }

    /**
     * 阈值列表（component/config/thresholds，单位 0.1dBm → dBm）。
     *
     * ⚠️ 位置陷阱：YANG 的 augment 挂在 component/config 下（§3），而模型字段在 OpticalPort 上。
     *    §4.1 样本印证：thresholds 是 component/config 的子元素，不是 optical-port/config 的。
     */
    private fun parseThresholds(
        compEl: Element,
        compName: String,
        missing: MissingTracker,
    ): List<Threshold> {
        val configEl = compEl.child(Q(NS_OC_PLATFORM, "config"))
        val list = configEl?.children(Q(NS_HW_DC_OXC_INTERFACE, "thresholds")).orEmpty()
        if (list.isEmpty()) {
            // 容器缺席/为空 → 记录容器路径（按统一口径，不判断"该角色是否该有阈值"）
            missing.record(compName, LeafPaths.THRESHOLDS)
            return emptyList()
        }

        val out = ArrayList<Threshold>(list.size)
        for (t in list) {
            val type = t.childText(Q(NS_HW_DC_OXC_INTERFACE, "threshold-type")) ?: ""
            val highRaw = t.childText(Q(NS_HW_DC_OXC_INTERFACE, "high-threshold-val"))
            val lowRaw = t.childText(Q(NS_HW_DC_OXC_INTERFACE, "low-threshold-val"))
            if (highRaw == null) missing.record(compName, LeafPaths.THRESHOLD_HIGH)
            if (lowRaw == null) missing.record(compName, LeafPaths.THRESHOLD_LOW)
            out +=
                Threshold(
                    thresholdType = type,
                    // 134.0(0.1dBm) → 13.4 dBm，必须走 BigDecimal.movePointLeft(1)
                    highDbm = UnitNormalizer.tenthDbmToDbm(highRaw),
                    lowDbm = UnitNormalizer.tenthDbmToDbm(lowRaw),
                )
        }
        return out
    }

    /**
     * 哨兵配置（list，key = dir）。
     *
     * ⚠️ §3 定义 `list sentry-config { key "dir"; }`，故每个口恒有 in/out 两条。
     *    未识别的 dir 或 sentry-state 记缺失，不抛异常（§13.2 注释明确要求）。
     *    SentryState 的已知取值（含 TESTING / FAILED / FAULT）按名映射；**未收录的字符串**
     *    由 `fromYang` 返回 null ⇒ 记缺失、不构造该条。这是刻意的——不得静默映射成 NORMAL，
     *    否则哨兵异常会被判为通过（t8 起 TESTING 是模型词汇表里的一等状态，
     *    因为真机 R2 实测它是可观察的瞬时态；见 `SentryState` 的注释）。
     */
    private fun parseSentryConfigs(
        portConfigEl: Element?,
        compName: String,
        missing: MissingTracker,
    ): List<SentryConfig> {
        // ⚠️ 统一口径：sentry-config 缺席即记缺失（每口恒应有 in/out 两条，§3 key=dir），
        //    不判断"该口角色是否该有哨兵配置"——那是检查层按 §14 配置的职责。
        if (portConfigEl == null) {
            missing.record(compName, LeafPaths.SENTRY_CONFIG)
            return emptyList()
        }
        val items = portConfigEl.children(Q(NS_HW_DC_OXC_INTERFACE, "sentry-config"))
        if (items.isEmpty()) {
            missing.record(compName, LeafPaths.SENTRY_CONFIG)
            return emptyList()
        }

        val out = ArrayList<SentryConfig>(items.size)
        for (s in items) {
            val dirRaw = s.childText(Q(NS_HW_DC_OXC_INTERFACE, "dir"))
            val stateRaw = s.childText(Q(NS_HW_DC_OXC_INTERFACE, "sentry-state"))
            val dir = SentryDirection.fromYang(dirRaw)
            val state = SentryState.fromYang(stateRaw)
            if (dir == null) {
                // 无 dir 的条目无法定位，跳过并记缺失（不抛异常）
                missing.record(compName, LeafPaths.SENTRY_CONFIG)
                continue
            }
            if (state == null) {
                missing.record(compName, LeafPaths.SENTRY_STATE)
                continue // 状态读不到 → 不构造该条，避免伪造 NORMAL
            }
            out += SentryConfig(dir = dir, sentryState = state)
        }
        return out
    }

    /**
     * 记录"整块 optical-port 容器缺席"时的全部叶缺失。
     *
     * ⚠️ 只记 [LeafPaths] 中已建模的叶，不记无关叶（模型的冻结范围就是这些）。
     *    这里不做任何"该角色是否应该有光口"的判断——那是检查层的职责（§14 配置）。
     */
    private fun recordOpticalPortAbsent(
        compName: String,
        missing: MissingTracker,
    ) {
        missing.record(compName, LeafPaths.OPTICAL_PORT)
        missing.record(compName, LeafPaths.INPUT_POWER)
        missing.record(compName, LeafPaths.OUTPUT_POWER)
        missing.record(compName, LeafPaths.LINK_STATE)
        missing.record(compName, LeafPaths.INFIBER_ABSOLUTE_ATTEN)
        missing.record(compName, LeafPaths.INFIBER_RELATIVE_ATTEN)
        missing.record(compName, LeafPaths.OUTFIBER_ABSOLUTE_ATTEN)
        missing.record(compName, LeafPaths.OUTFIBER_RELATIVE_ATTEN)
        missing.record(compName, LeafPaths.SENTRY_CONFIG)
        // ⚠️ 刻意【不】在这里记 config/thresholds：thresholds 挂在 component/config 下
        //    （§3 的 augment 路径 + §4.1 样本），与 optical-port 是两棵子树。
        //    §4.4 的板卡样本正说明二者可以并存：OCS-1-1 的 config 里没有 thresholds，
        //    而带阈值配置的板卡（如 OCS-1-2）有 thresholds 却同样没有 optical-port。
        //    早先版本在此误记 config/thresholds，会让"确有阈值配置的板卡"也被报缺失。
    }

    /**
     * transceiver/state/laser-bias-current/instant → mA（检查项 5：ST1-4 全部 > 0）。
     *
     * ⚠️⚠️ 单位陷阱（本函数存在的首要理由）：该叶单位是 **mA**，
     *    既不是 dBm，也不是 0.1dBm。**绝不能走 [UnitNormalizer.tenthDbmToDbm]**——
     *    若被顺手套用 ÷10，5.3 mA 会静默变成 0.53，而判据「> 0」在两种取值下【同解】，
     *    于是错误不会以任何形式暴露（不报错、不失败、结果相同）。
     *    故此处走 [UnitNormalizer.plainDouble]（无缩放直读），与温度同类。
     *
     * 归属：字段挂 Component（transceiver 与 optical-port 是兄弟节点，见 §4.2 样本）。
     *
     * 存在性：叶不在响应里就记 missingPaths（残缺语义见文件头与 [MissingTracker]）。
     *    注意这里【不】判断"该口角色本就没有此叶"——解析层产出的 missingPaths
     *    只有一种语义：该叶本次未返回。
     */
    private fun parseLaserBiasCurrentMa(
        compEl: Element,
        compName: String,
        missing: MissingTracker,
    ): Double? {
        val instant =
            compEl
                .child(Q(NS_OC_TRANSCEIVER, "transceiver"))
                ?.child(Q(NS_OC_TRANSCEIVER, "state"))
                ?.child(Q(NS_OC_TRANSCEIVER, "laser-bias-current"))
                ?.childText(Q(NS_OC_TRANSCEIVER, "instant"))
        if (instant == null) {
            missing.record(compName, LeafPaths.LASER_BIAS_CURRENT)
            return null
        }
        // 无缩放直读：mA 不属于任何 dBm 家族
        val v = UnitNormalizer.plainDouble(instant)
        if (v == null) missing.record(compName, LeafPaths.LASER_BIAS_CURRENT)
        return v
    }

    // ========================================================================
    // 交叉 link
    // ========================================================================

    private fun parseCrossLink(
        el: Element,
        missing: MissingTracker,
    ): CrossLink {
        // ⚠️ 键的 componentName 用 list key = src-port（§3）。src-port 读不到时无法定位该条，
        //    退化为空串——仍记录 state 叶的缺失，但键退化为 "|links/link/..."。
        //    这里刻意不抛异常：一条畸形 link 不应让整份 links 响应作废。
        val srcPort =
            el.childText(Q(NS_HW_DC_OXC_CROSS, "src-port"))
                ?: el.childText(Q(NS_OC_PLATFORM, "src-port"))
                ?: ""
        val dstPort =
            el.childText(Q(NS_HW_DC_OXC_CROSS, "dst-port"))
                ?: el.childText(Q(NS_OC_PLATFORM, "dst-port"))
                ?: ""

        val keyComp = srcPort.ifEmpty { dstPort }

        if (srcPort.isEmpty()) missing.record(keyComp.ifEmpty { UNKNOWN_COMPONENT }, LeafPaths.LINK_SRC_PORT)
        if (dstPort.isEmpty()) missing.record(keyComp.ifEmpty { UNKNOWN_COMPONENT }, LeafPaths.LINK_DST_PORT)

        // cross-mode：受 ≤1s 传播延迟影响，首读可能缺失 → 模型可空，记缺失但不伪造默认值（§4.5）
        val crossMode =
            parseCrossLeaf(el, "cross-mode", LeafPaths.LINK_CROSS_MODE, keyComp, missing, CrossMode::fromYang)

        // ⚠️⚠️ 两个 state 叶：link 存在时【恒在】（§4.5 实测）。
        //     absent ≠ LINK_DOWN —— 读不到必须返回 null 并记缺失，
        //     绝不解析成 LINK_DOWN（那会让 ONE_WAY 业务全量误报）。
        val srcDstState =
            parseCrossLeaf(el, "src-dst-state", LeafPaths.LINK_SRC_DST_STATE, keyComp, missing, LinkState::fromYang)
        val dstSrcState =
            parseCrossLeaf(el, "dst-src-state", LeafPaths.LINK_DST_SRC_STATE, keyComp, missing, LinkState::fromYang)

        return CrossLink(
            srcPort = srcPort,
            dstPort = dstPort,
            crossMode = crossMode,
            srcDstState = srcDstState,
            dstSrcState = dstSrcState,
            // 4 个衰减叶：0.1dBm → dBm
            srcDstAbsoluteAttenDbm =
                parseCrossAtten(
                    el,
                    "src-dst-absolute-atten",
                    LeafPaths.LINK_SRC_DST_ABS_ATTEN,
                    keyComp,
                    missing,
                ),
            srcDstRelativeAttenDbm =
                parseCrossAtten(
                    el,
                    "src-dst-relative-atten",
                    LeafPaths.LINK_SRC_DST_REL_ATTEN,
                    keyComp,
                    missing,
                ),
            dstSrcAbsoluteAttenDbm =
                parseCrossAtten(
                    el,
                    "dst-src-absolute-atten",
                    LeafPaths.LINK_DST_SRC_ABS_ATTEN,
                    keyComp,
                    missing,
                ),
            dstSrcRelativeAttenDbm =
                parseCrossAtten(
                    el,
                    "dst-src-relative-atten",
                    LeafPaths.LINK_DST_SRC_REL_ATTEN,
                    keyComp,
                    missing,
                ),
        )
    }

    /** 交叉 link 下的枚举叶。命名空间 = huawei-dc-oxc-cross（§3）。 */
    private fun <T> parseCrossLeaf(
        el: Element,
        leaf: String,
        path: String,
        compName: String,
        missing: MissingTracker,
        convert: (String?) -> T?,
    ): T? {
        val raw = el.childText(Q(NS_HW_DC_OXC_CROSS, leaf))
        if (raw == null) {
            missing.record(compName, path)
            return null
        }
        val v = convert(raw)
        if (v == null) missing.record(compName, path)
        return v
    }

    /** 交叉衰减叶：0.1dBm → dBm。 */
    private fun parseCrossAtten(
        el: Element,
        leaf: String,
        path: String,
        compName: String,
        missing: MissingTracker,
    ): Double? {
        val raw = el.childText(Q(NS_HW_DC_OXC_CROSS, leaf))
        if (raw == null) {
            missing.record(compName, path)
            return null
        }
        val v = UnitNormalizer.tenthDbmToDbm(raw)
        if (v == null) missing.record(compName, path)
        return v
    }

    // ========================================================================
    // 告警
    // ========================================================================

    /**
     * 单条告警。
     *
     * type-id 是模型的必填字段（检查项 7 靠它比对黑名单）。读不到时【无法构造】Alarm
     * ——返回 null 让调用方跳过该条，而不是伪造 type-id。同时记缺失，
     * 使上层能看出"设备报了告警但读不出类型"，而不是安静地少一条告警。
     */
    private fun parseAlarm(
        el: Element,
        missing: MissingTracker,
    ): Alarm? {
        val stateEl = el.child(Q(NS_OC_SYSTEM, "state"))
        val typeId = stateEl?.childText(Q(NS_OC_SYSTEM, "type-id"))
        if (typeId == null) {
            // 键的 componentName 位置放告警资源标识（读不到则用占位），
            // 使缺失记录仍可定位到具体是哪一条告警缺 type-id。
            val res =
                el.childText(Q(NS_OC_SYSTEM, "resource"))
                    ?: stateEl?.childText(Q(NS_OC_SYSTEM, "resource"))
                    ?: UNKNOWN_COMPONENT
            missing.record(res, LeafPaths.ALARM_TYPE_ID)
            return null
        }
        return Alarm(
            typeId = typeId,
            severity = stateEl.childText(Q(NS_OC_SYSTEM, "severity")),
            resource = stateEl.childText(Q(NS_OC_SYSTEM, "resource")),
            time = stateEl.childText(Q(NS_OC_SYSTEM, "time")),
        )
    }

    // ========================================================================
    // 信封（rpc-reply / data / rpc-error）
    // ========================================================================

    /**
     * 解析信封，返回 <data> 元素。
     *
     * ⚠️ 这里【是】允许抛 ParseException 的地方（契约约束 3 的例外）：
     *    - 畸形 XML：解析器直接失败，没有任何可用信息
     *    - 含 rpc-error：设备明确报告本次操作失败，返回"脏数据"比抛异常更危险
     *    - 无 <data> 根：响应结构不符合 §3 模型
     *
     * ⚠️ 注意 §1.4-4：成功的 <get> 回复【没有 <ok/>】（<ok/> 是 edit-config 的回复），
     *    无 rpc-error 即成功。故这里【不得】要求存在 <ok/>。
     */
    private fun parseEnvelope(xml: String): Element {
        val doc: Document =
            try {
                val builder = secureDocumentBuilderFactory().newDocumentBuilder()
                builder.parse(xml.byteInputStream(Charsets.UTF_8))
            } catch (e: SAXException) {
                throw ParseException("NETCONF 响应不是合法 XML：${e.message}", e)
            } catch (e: IOException) {
                throw ParseException("NETCONF 响应读取失败：${e.message}", e)
            }

        val root =
            doc.documentElement
                ?: throw ParseException("NETCONF 响应没有根元素")

        // --- rpc-error：设备侧失败，必须抛（§5 fixtures 清单要求）---
        // 递归查找：rpc-error 位于 rpc-reply 下，也可能出现在任何位置
        val rpcError =
            root.descendantFirst(Q(NS_NETCONF_BASE, "rpc-error"))
                ?: root.descendantFirstByTag("rpc-error")
        if (rpcError != null) {
            throw ParseException("NETCONF 响应含 rpc-error：${describeRpcError(rpcError)}")
        }

        // --- 定位 <data> ---
        // 形态 1：<rpc-reply><data>...</data></rpc-reply>
        // 形态 2：直接以 <data> 为根（§4 样本即此形态）
        if (root.matches(Q(NS_NETCONF_BASE, "data")) || root.localName == "data" || root.tagName == "data") {
            return root
        }
        root
            .childElements()
            .firstOrNull {
                it.matches(
                    Q(NS_NETCONF_BASE, "data"),
                ) ||
                    it.localName == "data"
            }?.let { return it }
        // 极少数实现用 <rpc-reply> 直接包内容（无 data 层）
        if (root.matches(Q(NS_NETCONF_BASE, "rpc-reply"))) return root

        throw ParseException("响应中缺少 data 根元素（根元素为 ${root.tagName}）")
    }

    private fun describeRpcError(el: Element): String {
        val msg = el.descendantFirstByTag("error-message")?.textOrNull()
        val tag = el.descendantFirstByTag("error-tag")?.textOrNull()
        val sev = el.descendantFirstByTag("error-severity")?.textOrNull()
        return listOfNotNull(
            tag?.let { "tag=$it" },
            sev?.let { "severity=$it" },
            msg?.let { "message=$it" },
        ).joinToString(", ").ifEmpty { el.textOrNull() ?: "(无详情)" }
    }

    companion object {
        /** 读不到组件名时缺失键的占位（避免用空串构造——MissingPathKey.of 会拒绝空白）。 */
        private const val UNKNOWN_COMPONENT = "?"
    }
}

// ============================================================================
// DOM 小工具（本文件私有用法）
// ============================================================================

/** 深度优先找首个匹配 [q] 的后代元素（不含自身）。 */
private fun Element.descendantFirst(q: Q): Element? {
    for (child in childElements()) {
        if (child.matches(q)) return child
        child.descendantFirst(q)?.let { return it }
    }
    return null
}

/** 深度优先按 tagName（忽略命名空间）找首个后代——仅用于 rpc-error 的诊断文字。 */
private fun Element.descendantFirstByTag(tag: String): Element? {
    for (child in childElements()) {
        if (child.localName == tag || child.tagName == tag) return child
        child.descendantFirstByTag(tag)?.let { return it }
    }
    return null
}

/**
 * 取 component 的 name（list key）。
 *
 * 单独抽出来是因为 name 是【缺失记录的主键】：thresholds 等组件级叶子需要在
 * 构造 Component 之前就拿到名字，而那个时机 parseComponent 的返回值还没有。
 * 取不到时返回空串，由调用方按"无名条目"跳过（不抛异常）。
 */
private fun readComponentName(compEl: Element): String =
    compEl.childText(Q(NS_OC_PLATFORM, "name"))
        ?: compEl.child(Q(NS_OC_PLATFORM, "state"))?.childText(Q(NS_OC_PLATFORM, "name"))
        ?: ""
