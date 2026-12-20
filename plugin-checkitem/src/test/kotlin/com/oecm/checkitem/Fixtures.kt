/*
 * OECM — plugin-checkitem (test)
 * 测试夹具：用 §13.2 的模型对象直接构造快照与配置
 *
 * ⚠️ 本文件刻意**不依赖任何实现模块**（southbound / plugin-loader / session / host）：
 *    检查项的输入是核心注入的 [DeviceSnapshot]，据此构造用例即可完整验收本插件。
 *    这也顺带证明了依赖约束（§6.2）没有被测试偷偷绕过——若某天有人为了让测试跑通
 *    引入了 southbound 实现，本文件的 import 列表会立刻变长，一眼可见。
 */
package com.oecm.checkitem

import com.oecm.plugin.AuditEvent
import com.oecm.plugin.AuditSink
import com.oecm.plugin.Capability
import com.oecm.plugin.CheckConfigView
import com.oecm.plugin.CheckContext
import com.oecm.plugin.CoreContext
import com.oecm.plugin.ManagedExecutor
import com.oecm.plugin.ManagedSession
import com.oecm.plugin.ManagedWatchService
import com.oecm.plugin.PluginConfig
import com.oecm.plugin.PluginDescriptor
import com.oecm.southbound.model.Component
import com.oecm.southbound.model.ComponentType
import com.oecm.southbound.model.CrossLink
import com.oecm.southbound.model.CrossMode
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.DeviceSnapshot
import com.oecm.southbound.model.LinkState
import com.oecm.southbound.model.MissingPathKey
import com.oecm.southbound.model.OpticalPort
import com.oecm.southbound.model.OpticalPower
import com.oecm.southbound.model.PortLinkState
import com.oecm.southbound.model.TopologyEntry
import java.time.Clock
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

// ============================================================================
// 假上下文（只实现本插件真正用到的那几个入口）
// ============================================================================

/** 配置视图：`raw()` 直接给出 §14.3 形状的嵌套 Map。 */
internal class MapCheckConfigView(
    private val node: Map<String, Any?>,
) : CheckConfigView {
    override fun get(key: String): String? = node[key]?.toString()

    override fun getList(key: String): List<String> = (node[key] as? List<*>)?.map { it.toString() } ?: emptyList()

    override fun raw(): Map<String, Any?> = node
}

/**
 * 检查上下文：快照 + 配置 + 时钟。
 *
 * ⚠️ 主构造接收**视图**而不是 Map：这样测试可以塞 [RecordingCheckConfigView]
 *    来断言"检查项读了哪些键"（见 ConfigKeyRecorder.kt）。
 *    Map 的便捷构造保留，既有用例一行不用改。
 */
internal class FakeCheckContext(
    override val snapshot: DeviceSnapshot,
    override val config: CheckConfigView,
    override val clock: Clock = Clock.systemUTC(),
    /** 本轮哨兵结局（#8 的判据输入；#9 用它区分"本轮触发后轮询"与"快照原值"）。 */
    override val sentry: com.oecm.plugin.SentryObservation? = null,
) : CheckContext {
    constructor(snapshot: DeviceSnapshot, config: Map<String, Any?>) : this(snapshot, MapCheckConfigView(config))
}

/**
 * 宿主上下文。
 *
 * ⚠️ 三个受管资源工厂与能力注册表**直接抛异常**——这是刻意的：
 *    本插件不得申请任何受管资源、不得查能力（§15 红线 1 的意图），
 *    于是"顺手申请一下"这种改动能立刻把测试打红，而不是等到插件卸载后
 *    才发现线程/监听器没回收。
 */
internal class FakeCoreContext(
    override val descriptor: PluginDescriptor = CheckItemSpec.DESCRIPTOR,
    private val pluginConfig: Map<String, String> = emptyMap(),
    val auditEvents: MutableList<AuditEvent> = CopyOnWriteArrayList(),
    val forbiddenCalls: MutableList<String> = CopyOnWriteArrayList(),
) : CoreContext {
    override val config: PluginConfig =
        object : PluginConfig {
            override fun get(key: String): String? = pluginConfig[key]

            override fun getOrDefault(
                key: String,
                default: String,
            ): String = pluginConfig[key] ?: default

            override fun keys(): Set<String> = pluginConfig.keys
        }

    override val audit: AuditSink =
        object : AuditSink {
            override fun append(event: AuditEvent) {
                auditEvents += event
            }
        }

    private fun forbidden(what: String): Nothing {
        forbiddenCalls += what
        throw AssertionError(
            "本插件不得申请受管资源/查询能力（§15 红线 1）：$what 被调用了。" +
                "检查项的输入全部来自核心注入的 snapshot。",
        )
    }

    override fun newExecutor(name: String): ManagedExecutor = forbidden("newExecutor($name)")

    override fun newWatchService(name: String): ManagedWatchService = forbidden("newWatchService($name)")

    override suspend fun acquireSession(
        dev: DeviceRef,
        purpose: String,
    ): ManagedSession = forbidden("acquireSession($purpose)")

    override fun <T : Any> capabilities(capability: Class<T>): T? = forbidden("capabilities")

    override fun requireCapability(name: String): Capability? = forbidden("requireCapability($name)")
}

// ============================================================================
// 快照构造
// ============================================================================

/** 夹具里的"某个端口在快照里长什么样"。三种形态对应三种真实设备事实。 */
internal sealed interface PortFx {
    val name: String

    /** 有 input 叶且返回了实测值（`-60.0` 也是**真实测量值**，不是缺失）。 */
    data class WithPower(
        override val name: String,
        val dbm: Double,
        /**
         * 该口**自身**的 link-state（§13.2 PortLinkState）。
         *
         * ⚠️ 它与交叉 state 是两套独立概念（§4.5 实测：交叉 LINK_UP 时本口
         *    link-state 仍可为 LINK_DOWN）。夹具里保留它，是为了让"判定只读 cross state"
         *    这条能真的被验证，而不是因为夹具表达不了而"顺带成立"。
         */
        val linkState: PortLinkState? = null,
    ) : PortFx

    /** 有 optical-port 容器，但 input-power 叶为 null（本次没读到）。 */
    data class NoLeaf(
        override val name: String,
    ) : PortFx

    /** 连 optical-port 容器都没有（ST1-4 这类"存在但无光数据"的口）。 */
    data class NoContainer(
        override val name: String,
    ) : PortFx
}

internal object Fx {
    val DEVICE: DeviceRef = DeviceRef("OXC-1")
    val TAKEN_AT: Instant = Instant.parse("2026-01-01T00:00:00Z")

    /** 有光的口。 */
    fun lit(
        name: String,
        dbm: Double,
    ): PortFx = PortFx.WithPower(name, dbm)

    /** 空闲业务口的正常形态：真实测量值 -60.0 dBm。 */
    fun dark(name: String): PortFx = PortFx.WithPower(name, -60.0)

    /** 叶为 null（缺失）。 */
    fun noLeaf(name: String): PortFx = PortFx.NoLeaf(name)

    /** 无 optical-port 容器。 */
    fun noContainer(name: String): PortFx = PortFx.NoContainer(name)

    /** 该口的 input-power 叶记入 missingPaths（解析器的缺失语义）。 */
    fun missingLeafOf(name: String): MissingPathKey = MissingPathKey.of(name, InputPowerJudge.LEAF_PATH)

    fun snapshot(
        ports: List<PortFx> = emptyList(),
        links: List<CrossLink> = emptyList(),
        /**
         * 布纤登记（第 4 个数据源 `topologies`）：**检查项 3 的判据依据**。
         *
         * ⚠️ 与 [links] 是**两个独立事实**：现场 `links`=0 而 `topologies`=126
         *    （"已布纤、未开通"），故夹具里两者可以自由组合。
         */
        fiber: List<String> = emptyList(),
        extraComponents: List<Component> = emptyList(),
        missing: Set<MissingPathKey> = emptySet(),
    ): DeviceSnapshot {
        val components =
            ports.map {
                Component(
                    name = it.name,
                    description = null,
                    type = ComponentType.PORT,
                    operStatus = null,
                )
            } + extraComponents
        val optical =
            ports
                .mapNotNull { p ->
                    when (p) {
                        is PortFx.WithPower ->
                            p.name to
                                OpticalPort(
                                    ownerComponent = p.name,
                                    inputPower = OpticalPower(instant = p.dbm),
                                    linkState = p.linkState,
                                )

                        is PortFx.NoLeaf ->
                            p.name to
                                OpticalPort(
                                    ownerComponent = p.name,
                                    inputPower = null,
                                )

                        is PortFx.NoContainer -> null
                    }
                }.toMap()
        return DeviceSnapshot(
            deviceRef = DEVICE,
            takenAt = TAKEN_AT,
            components = components,
            opticalPorts = optical,
            crossLinks = links,
            // 布纤登记：只给 oxc-port（远端未填是现场形态，本判据不读远端）
            topologies = fiber.map { TopologyEntry(oxcPort = it) },
            alarms = emptyList(),
            missingPaths = missing,
        )
    }

    // ---- 交叉 link 构造（§4.5 的样本形态）----

    fun twoWay(
        src: String,
        dst: String,
        srcDst: LinkState? = LinkState.LINK_UP,
        dstSrc: LinkState? = LinkState.LINK_UP,
    ): CrossLink =
        CrossLink(
            srcPort = src,
            dstPort = dst,
            crossMode = CrossMode.TWO_WAY,
            srcDstState = srcDst,
            dstSrcState = dstSrc,
        )

    fun oneWay(
        src: String,
        dst: String,
        srcDst: LinkState? = LinkState.LINK_UP,
        dstSrc: LinkState? = LinkState.LINK_DOWN,
    ): CrossLink =
        CrossLink(
            srcPort = src,
            dstPort = dst,
            crossMode = CrossMode.ONE_WAY,
            srcDstState = srcDst,
            dstSrcState = dstSrc,
        )

    // ---- 跑插件 ----

    /** 走完整生命周期（onLoad → onStart）再跑一次检查。 */
    fun runCheck(
        snapshot: DeviceSnapshot,
        config: Map<String, Any?>,
        ctx: FakeCoreContext = FakeCoreContext(),
    ): List<com.oecm.southbound.model.CheckResult> {
        val item = InputPowerCheckItem()
        item.onLoad(ctx)
        item.onStart()
        return kotlinx.coroutines
            .runBlocking {
                item.run(FakeCheckContext(snapshot, config)).results
            }.also { results ->
                // 展示文本契约（纯文本，不含 markdown 记号）：见 PlainText 的文件头
                PlainText.assertPlain(results, "检查项 3")
            }
    }

    fun bySubject(
        results: List<com.oecm.southbound.model.CheckResult>,
    ): Map<String, com.oecm.southbound.model.CheckResult> = results.associateBy { it.subject }
}

// ============================================================================
// 配置构造（§14.3 的形状 + 两个插件侧补充键）
// ============================================================================

internal object Cfg {
    /**
     * 设备角色事实表（§1.3）：**来自配置**，代码里没有任何一条前缀规则。
     *
     * ⚠️ 这份表是"配置长什么样"的示例，不是代码常量：它由 [check3] 注入到
     *    `role_rules` 里。测试要证明的正是"换掉这份表 → 判定结果随之改变"。
     */
    val DEVICE_ROLE_TABLE: List<Map<String, Any?>> =
        listOf(
            mapOf("role" to "BUSINESS", "name_regex" to "^PORT-1-1-(B?[0-9]{1,3})$"),
            mapOf("role" to "SR1", "ports" to listOf("PORT-1-1-SR1")),
            mapOf("role" to "SR2", "ports" to listOf("PORT-1-1-SR2")),
            mapOf("role" to "MONT", "ports" to listOf("PORT-1-1-MONT", "PORT-1-11-MONT")),
            mapOf("role" to "MONR", "ports" to listOf("PORT-1-1-MONR", "PORT-1-11-MONR")),
            mapOf("role" to "ST1", "ports" to listOf("PORT-1-11-ST1")),
            mapOf("role" to "ST2", "ports" to listOf("PORT-1-11-ST2")),
            mapOf("role" to "ST3", "ports" to listOf("PORT-1-11-ST3")),
            mapOf("role" to "ST4", "ports" to listOf("PORT-1-11-ST4")),
        )

    /** §2 点名的"设计上无 input 叶"的口（检查项 3 对它们不适用）。 */
    val NOT_APPLICABLE: List<String> = listOf("PORT-1-11-MONT", "PORT-1-11-MONR")

    /**
     * 检查项 3 的配置（§14.3 + role_rules + not_applicable_ports）。
     *
     * 每个参数都对应一条要被验证的性质，故都可单独改。
     */
    @Suppress("LongParameterList")
    fun check3(
        valueDbm: Double? = -60.0,
        kind: String = "power_by_fiber_presence",
        whereRoles: List<String>? = listOf("BUSINESS", "SR1", "SR2", "MONT", "MONR"),
        overrideValueDbm: Double? = -60.0,
        overrideRoles: List<String>? = listOf("SR1", "SR2", "MONT", "MONR"),
        crossAware: Boolean? = null,
        roleRules: List<Map<String, Any?>>? = DEVICE_ROLE_TABLE,
        notApplicable: List<String>? = NOT_APPLICABLE,
        missingDataPolicy: String? = null,
        includeDefaults: Boolean = false,
        defaultsPowerNoLight: Double? = -60.0,
        withOverrides: Boolean = true,
        whereKey: String = "port_role",
    ): Map<String, Any?> {
        val out = linkedMapOf<String, Any?>()

        val rule = linkedMapOf<String, Any?>("kind" to kind)
        if (valueDbm != null) rule["value_dbm"] = valueDbm
        out["rule"] = rule

        if (whereRoles != null) out["where"] = mapOf(whereKey to whereRoles)

        // ⚠️ 例外集（SR/MON 这类**常亮**口）**必须来自配置**（§15 红线 4/5）：
        //    这里用 role_overrides 换成 not_equals。withOverrides=false 时**不写**，
        //    于是那 4 个口按基础判据判（"期望无光"）——用于证伪"代码里悄悄豁免了它们"。
        if (withOverrides && overrideRoles != null) {
            val ovRule = linkedMapOf<String, Any?>("kind" to "not_equals")
            if (overrideValueDbm != null) ovRule["value_dbm"] = overrideValueDbm
            out["role_overrides"] =
                listOf(
                    mapOf("port_role" to overrideRoles, "rule" to ovRule),
                )
        }

        if (crossAware != null) out["cross_aware"] = crossAware
        if (roleRules != null) out["role_rules"] = roleRules
        if (notApplicable != null) out["not_applicable_ports"] = notApplicable

        val defaults = linkedMapOf<String, Any?>()
        if (defaultsPowerNoLight != null) defaults["power_no_light_dbm"] = defaultsPowerNoLight
        if (missingDataPolicy != null) defaults["missing_data_policy"] = missingDataPolicy
        if (missingDataPolicy != null) out["missing_data_policy"] = missingDataPolicy
        if (includeDefaults) out["defaults"] = defaults
        return out
    }
}
