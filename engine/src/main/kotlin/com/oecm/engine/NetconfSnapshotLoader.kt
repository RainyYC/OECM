/*
 * OECM — engine
 * 真实快照实现：四次 RPC（§2 + topologies） → 解析 → 组装 [DeviceSnapshot]
 *
 * ============================================================================
 * 【本类要顶住的一件事：交叉数据取不到时**绝不能**假装"无交叉"】
 *
 * 交叉感知（§2 / §13.3）的全部判据依赖 `links`。若取不到就静默当成"无交叉"，
 * 那么所有交叉口都会被当成空闲口 → 数字光功率判据 → **ONE_WAY 业务全量误报**。
 * 这正是 §2 明确警告过的失败形态，而它的可怕之处在于**没有任何报错**：
 * 报告看起来完全正常，只是结论整体错了。
 *
 * 故本实现的立场是：**取不到就不产出快照**（抛 [CrossLinksUnavailableException]），
 * 而不是产出一份"看起来正常"的快照。上层的正确处置是"本次巡检无法产出结论"
 * ——那是**确定**的事实；而"无交叉"是一个**会被当作判据依据的断言**，
 * 我们没有证据时不能做这个断言。
 *
 * ⚠️ topologies 同样"取不到就拒绝产出"：它是"已布纤但未开通"的唯一证据。
 *    若把它降级成空表，检查层会得到"这个口没有任何拓扑登记"这个**看起来是事实**的输入，
 *    于是 #3 的 126 条误报会原样重现（只是换了个方向）。空表与"没取到"在判据上完全相反。
 *
 * ⚠️ 与之相对的一条边界（不要过度收紧）：**"links 容器不存在"≠"取不到"**。
 *    §2/§4.5 已实测闭合：整条 link 缺席 = 该口无交叉；南向解析器也明确把
 *    "links 容器不存在"当作"无交叉、返回空表"（见 `parseCrossLinks` 的注释）。
 *    真机当前 links=0，其响应可正常解析为空表 —— 若把"容器不存在"也判为不可用，
 *    每次巡检都会拒绝产出结论（那是把**正常态**当成故障）。
 *    故"取不到"严格限定为：**RPC 层失败**（异常 / rpc-error / 畸形报文），
 *    即"我们没能拿到这份数据"，而不是"拿到的数据里没有交叉"。
 * ============================================================================
 */
package com.oecm.engine

import com.oecm.plugin.Reply
import com.oecm.southbound.model.CrossLink
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.DeviceSnapshot
import com.oecm.southbound.model.MissingPaths
import com.oecm.southbound.parse.NetconfXmlParser
import com.oecm.southbound.parse.NetconfXmlParserImpl
import com.oecm.southbound.transport.NetconfTransport
import kotlinx.coroutines.CancellationException
import java.time.Clock
import java.time.Instant

/**
 * 快照取数失败（**拒绝产出快照**，而不是产出一份不完整但看起来正常的）。
 *
 * ⚠️ 三个步骤共用这一个基类，但 [SnapshotStep] 会写进异常：运维要能一眼看出
 *    "是 components 挂了还是 links 挂了"——两者的处置完全不同
 *    （前者通常是网络/权限问题；后者会直接影响判据的可信度）。
 */
open class SnapshotUnavailableException(
    /** 失败发生在哪一步取数。 */
    val step: SnapshotStep,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * **交叉数据不可用** —— 本模块最重要的一条语义。
 *
 * ⚠️ 单独一个类型而不是复用基类，是为了让上层能**精确**地拦它并给出正确的处置：
 *     "本次巡检无法产出结论，因为交叉感知缺数据"。
 *     若只抛一个通用的取数异常，上层很容易统一写成"重试一次"或"跳过这项"，
 *     而这两种处置在这里都是错的：跳过会让交叉口按空闲口判（全量误报）。
 */
class CrossLinksUnavailableException(
    message: String,
    cause: Throwable? = null,
) : SnapshotUnavailableException(SnapshotStep.CROSS_LINKS, message, cause)

/**
 * 一次「只看交叉数据」的结果（`links` 一个数据根）。
 *
 * ⚠️ [links] 是**空表**时它仍然是一个**事实**（"这台设备没有交叉"），前提是本次取数成功
 *    —— §4.5 已实测闭合：`links` 容器不存在 = 无交叉，不是"取不到"。
 *    取不到时本类型**不会**产生，而是抛 [CrossLinksUnavailableException]（见本文件的立场）。
 *
 * @param takenAt 读完的时刻（来自注入时钟，可断言）。
 * @param missingPaths `links` 子树里本次未返回的叶（解析层只判存在性；判据归检查项）。
 */
data class CrossLinksReading(
    val takenAt: Instant,
    val links: List<CrossLink>,
    val missingPaths: MissingPaths,
)

/** 能单独触发的**取数步**（`sentry` 是写、`conclude` 是判定，都不在这里）。 */
val DATA_STEPS: List<SnapshotStep> =
    listOf(
        SnapshotStep.COMPONENTS,
        SnapshotStep.CROSS_LINKS,
        SnapshotStep.TOPOLOGIES,
        SnapshotStep.ALARMS,
    )

/**
 * **一步取数的结果**（已解析，还没并进快照）。
 *
 * ⚠️ 每个变体都带**这一步自己的** `missingPaths`：分步累积时按步替换（重跑某步后
 *    这一步的旧缺失必须消失），而不是把四次的缺失一直做并集。
 */
sealed interface LoadedStep {
    val missingPaths: com.oecm.southbound.model.MissingPaths

    data class Components(
        val components: List<com.oecm.southbound.model.Component>,
        val opticalPorts: Map<String, com.oecm.southbound.model.OpticalPort>,
        override val missingPaths: com.oecm.southbound.model.MissingPaths,
    ) : LoadedStep

    data class CrossLinks(
        val links: List<com.oecm.southbound.model.CrossLink>,
        override val missingPaths: com.oecm.southbound.model.MissingPaths,
    ) : LoadedStep

    data class Topologies(
        val entries: List<com.oecm.southbound.model.TopologyEntry>,
        override val missingPaths: com.oecm.southbound.model.MissingPaths,
    ) : LoadedStep

    data class Alarms(
        val alarms: List<com.oecm.southbound.model.Alarm>,
        override val missingPaths: com.oecm.southbound.model.MissingPaths,
    ) : LoadedStep
}

/**
 * 从真实 NETCONF 传输取快照（§2 / §1.4）。
 *
 * 一次 [load] **只发三次** RPC（[SnapshotStep] 的三步），且都是整棵子树；
 * 解析在客户端侧完成（§2 filter 策略 2）。**没有任何按端口/host 的过滤**：
 * 那会退化成 P95 640s 的逐口路径（§4.8）。
 *
 * @param transportFor 按设备取传输。⚠️ 传输是**会话级**对象，故这里用工厂而不是
 *   单个实例：同一个 loader 可以服务多台设备（[SnapshotLoader.load] 的入参就是设备）。
 *   装配层负责"同一设备复用同一底层会话"（§9.6）——那是 session 模块的责任，
 *   引擎不碰会话生命周期（它连 session 模块都不依赖）。
 * @param parser 解析器（默认实现来自 southbound；测试可注入替身）。
 * @param clock 可注入时钟：快照时间戳必须可断言，不允许实现里硬编码 `Instant.now()`。
 */
class NetconfSnapshotLoader(
    private val transportFor: (DeviceRef) -> NetconfTransport,
    private val parser: NetconfXmlParser = NetconfXmlParserImpl(),
    /**
     * 取数原文回调（C 批次）：每次 RPC 成功解析前把**原始 XML** 交出去。
     *
     * ⚠️ 存在的理由：`device_data` 要存**可重建**的表示。类型化的模型无法原样落库，
     *    而原文 + 现有解析器可以 —— 既不侵入领域模型，也让"重启后重算结论"成立。
     */
    private val onStepReply: ((SnapshotStep, String) -> Unit)? = null,
    private val clock: Clock = Clock.systemUTC(),
) : StagedSnapshotLoader {
    /** 便捷构造：单设备场景（一个 loader 只服务一条已建立的传输）。 */
    constructor(
        transport: NetconfTransport,
        parser: NetconfXmlParser = NetconfXmlParserImpl(),
        clock: Clock = Clock.systemUTC(),
    ) : this({ transport }, parser, null, clock)

    override suspend fun load(device: DeviceRef): DeviceSnapshot = load(device, afterComponents = null)

    /**
     * 分段取数：① components ⇒ [afterComponents]（巡检在这里做写动作）⇒ ③④⑤。
     *
     * ⚠️ 顺序是**语义**：写哪些口只能由本轮 components 回答（见 [StagedSnapshotLoader]）。
     * ⚠️ 钩子拿到的偏快照刻意只填 components 部分：给它一份"看起来完整"的快照会让
     *    写动作有机会去读 links/alarms（那时还没取，读到的是空 ⇒ 会做出错误决定）。
     */
    override suspend fun load(
        device: DeviceRef,
        afterComponents: (suspend (DeviceSnapshot) -> Unit)?,
    ): DeviceSnapshot {
        val transport = transportFor(device)

        // ---- 四步「取数 + 解析」，逐步串行 ----
        // ⚠️ 每一步**取数与解析放在一起**（而不是"先发三次再统一解析"），有两个理由：
        //    1. 失败要尽早暴露：links 是判据可信度的前置条件，它一旦不可用就没必要
        //       再等后续那次全量 RPC（真机上一次 ~4.6s / 652KB）；
        //    2. 语义统一：无论失败发生在 RPC 层还是解析层，都被同一步的包装统一成
        //       "这一步取不到"，不会出现"RPC 失败会早停、解析失败却继续跑完"的不一致。
        // ⚠️ 走 loadStep（同一个 step(...) 出口）：分步巡检与整轮巡检因此共用
        //    "这一步失败怎么算"的唯一实现。
        val components = fetchStep(device, SnapshotStep.COMPONENTS, transport) as LoadedStep.Components
        // ⚠️ links 失败会抛 CrossLinksUnavailableException（见文件头）。
        // ★ ① 之后：把"本轮真的有哪些口带 sentry-config"交给调用方（巡检据此触发哨兵）
        if (afterComponents != null) {
            afterComponents(
                DeviceSnapshot(
                    deviceRef = device,
                    takenAt = Instant.now(clock),
                    components = components.components,
                    opticalPorts = components.opticalPorts,
                    crossLinks = emptyList(),
                    alarms = emptyList(),
                    missingPaths = components.missingPaths,
                ),
            )
        }

        val links = fetchStep(device, SnapshotStep.CROSS_LINKS, transport) as LoadedStep.CrossLinks
        // ⚠️ 第 4 个数据源（topologies）：交叉与拓扑是两个独立事实 ——
        //    现场 links=0 而 topologies=126（已布纤未开通）。缺了它，
        //    "空闲口"与"已布纤未开通"无法区分，检查项 3 会全量误报。
        val topologies = fetchStep(device, SnapshotStep.TOPOLOGIES, transport) as LoadedStep.Topologies
        val alarms = fetchStep(device, SnapshotStep.ALARMS, transport) as LoadedStep.Alarms

        // ---- 组装 ----
        // missingPaths 取四次解析的**并集**：四个数据根各自记录自己缺失的叶，
        // 合并后才是"这份快照里哪些叶没读到"的完整答案（检查项据此判 DATA_MISSING）。
        return DeviceSnapshot(
            deviceRef = device,
            takenAt = Instant.now(clock),
            components = components.components,
            opticalPorts = components.opticalPorts,
            crossLinks = links.links,
            topologies = topologies.entries,
            alarms = alarms.alarms,
            missingPaths =
                components.missingPaths + links.missingPaths +
                    topologies.missingPaths + alarms.missingPaths,
        )
    }

    /**
     * **只取一步**（分步巡检用；[load] 自己也走它 —— 保持单一实现）。
     *
     * @param step 只接受四个取数步（`components` / `links` / `topologies` / `alarms`）；
     *   `sentry` 是写动作、`conclude` 是判定，二者都不是"取数步"，传进来即**编程错误**（抛 IAE）。
     * @throws SnapshotUnavailableException 这一步取不到（links 步抛专用子类）
     *
     * ⚠️ 每一步**自成一次取数**：调用方可以攒着用（分步巡检），也可以像 [load] 那样连着调四次。
     *    这样"这一步失败怎么算"只有一份实现（[step]），不会出现两个入口各判一套。
     * ⚠️ 传输由 [transportFor] 提供：分步巡检每步单独建链（见 app 侧 `InspectionRunSteps` 的说明），
     *    这里不管连接生命周期。
     */
    suspend fun loadStep(
        device: DeviceRef,
        step: SnapshotStep,
    ): LoadedStep {
        require(step in DATA_STEPS) {
            "loadStep 只接受取数步（${DATA_STEPS.joinToString("/") { it.wire }}），" +
                "收到 '${step.wire}'。sentry 是写动作、conclude 是判定，都不在这里做。"
        }
        // ⚠️ 分步巡检每步单独建链（见 app 侧 `InspectionRunSteps` 的说明）；
        //    整轮 load() 不走这里，它自己建**一条**传输再复用（见下面的 fetchStep）。
        return fetchStep(device, step, transportFor(device))
    }

    /** 用**调用方给的**传输走完一步（`load()` 用它把一条会话跑成四步）。 */
    private suspend fun fetchStep(
        device: DeviceRef,
        step: SnapshotStep,
        transport: NetconfTransport,
    ): LoadedStep =
        when (step) {
            SnapshotStep.COMPONENTS -> {
                val parsed =
                    step(device, SnapshotStep.COMPONENTS, transport) { reply ->
                        parser.parseComponents(reply.xml)
                    }
                LoadedStep.Components(parsed.components, parsed.opticalPorts, parsed.missingPaths)
            }
            SnapshotStep.CROSS_LINKS -> {
                val parsed =
                    step(device, SnapshotStep.CROSS_LINKS, transport) { reply ->
                        parser.parseCrossLinks(reply.xml)
                    }
                LoadedStep.CrossLinks(parsed.value, parsed.missingPaths)
            }
            SnapshotStep.TOPOLOGIES -> {
                val parsed =
                    step(device, SnapshotStep.TOPOLOGIES, transport) { reply ->
                        parser.parseTopologies(reply.xml)
                    }
                LoadedStep.Topologies(parsed.value, parsed.missingPaths)
            }
            SnapshotStep.ALARMS -> {
                val parsed =
                    step(device, SnapshotStep.ALARMS, transport) { reply ->
                        parser.parseAlarms(reply.xml)
                    }
                LoadedStep.Alarms(parsed.value, parsed.missingPaths)
            }
        }

    /**
     * 只看一次交叉数据（**一个** RPC；不是 [load] 的四次）。
     *
     * ★ 为什么这个方法在引擎里，而不是让调用方（HTTP 只读面）自己发 RPC 再解析：
     *   交叉取数的语义 —— 用哪个 filter 模板、解析交给谁、**取不到时怎么算** ——
     *   是本模块最重要的一条约定（见文件头）。若调用方各拼一遍，就会多出**第二份**
     *   "这一步失败该怎么算"的实现，而两份必然在某次改动后分叉；分叉的症状是
     *   某个入口把一次取数失败报成"没有交叉"（`ONE_WAY` 全量误报，且不报错）。
     *   故这里复用同一个 [step]（同一份异常语义）、同一个
     *   [InspectionFilters.of]`(CROSS_LINKS)` 模板、同一个 [NetconfXmlParser.parseCrossLinks]。
     *
     * ⚠️ 只发**一次** RPC：只要 links 的调用方不应为它把 `components`
     *   （真机实测 ~652KB / ~4.6s）也拉一遍 —— 那是"取数条数固定"的另一面：
     *   条数要可预期，且**每一条都必须是为某个判据/数据源服务的**。
     *
     * @throws CrossLinksUnavailableException RPC 失败（异常 / rpc-error / 畸形报文）。
     *         **绝不**降级成空表 —— 空表是"无交叉"这个会被当作判据依据的断言。
     */
    suspend fun loadCrossLinks(device: DeviceRef): CrossLinksReading {
        val parsed =
            step(device, SnapshotStep.CROSS_LINKS, transportFor(device)) { reply ->
                parser.parseCrossLinks(reply.xml)
            }
        return CrossLinksReading(
            takenAt = Instant.now(clock),
            links = parsed.value,
            missingPaths = parsed.missingPaths,
        )
    }

    /**
     * 走完一步：发对应 RPC → 解析。任何失败都转成 [SnapshotUnavailableException]
     * （links 步转成专用子类 [CrossLinksUnavailableException]）。
     *
     * ⚠️ [CancellationException] **必须**先于 `Throwable` 捕获并原样抛出：
     *    协程取消不是"取数失败"。把它吞成领域异常会破坏结构化并发
     *    （整体的取消会看起来被"正常处理"，导致 shutdown 挂住）。
     *
     * ⚠️ 这里**不区分**"RPC 失败"与"解析失败"：两者都是"这一步取不到"。
     *    分开处理的诱惑是"解析失败 → 当空数据"，而那正是本文件要杜绝的降级。
     */
    private suspend fun <T> step(
        device: DeviceRef,
        step: SnapshotStep,
        transport: NetconfTransport,
        body: (Reply) -> T,
    ): T =
        try {
            val reply = transport.rpc(InspectionFilters.of(step))
            runCatching { onStepReply?.invoke(step, reply.xml) }
            body(reply)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Throwable) {
            throw unavailable(device, step, e)
        }

    /**
     * 构造取数失败的异常。
     *
     * ⚠️ 错误信息里必须写清**后果与处置**，而不只是"失败了"：
     *    这条异常会决定上层是否产出巡检结论，运维也需要据此判断能不能重试。
     */
    private fun unavailable(
        device: DeviceRef,
        step: SnapshotStep,
        cause: Throwable,
    ): SnapshotUnavailableException {
        val what =
            when (step) {
                SnapshotStep.COMPONENTS -> "组件数据（openconfig platform 的 <components/>）"
                SnapshotStep.CROSS_LINKS -> "交叉数据（huawei-dc-oxc-cross 的 <links/>）"
                SnapshotStep.TOPOLOGIES ->
                    "拓扑数据（huawei-dc-oxc-topology 的 <topologies/>，OXC 端口↔远端 NE 映射）"
                SnapshotStep.ALARMS -> "告警数据（openconfig system 的 <alarms/>）"
            }
        val origin = "${cause::class.simpleName}: ${cause.message ?: "（无消息）"}"

        return if (step == SnapshotStep.CROSS_LINKS) {
            CrossLinksUnavailableException(
                "设备 ${device.opaqueId} 本次取不到$what —— $origin。" +
                    "⚠️ 交叉感知的全部判据都依赖它：若把它降级成'无交叉'，" +
                    "所有交叉口都会被当成空闲口，数字光功率判据随即生效，" +
                    "ONE_WAY 业务会全量误报（§2 明确警告过的失败形态，且不会报错）。" +
                    "故本次拒绝产出快照，上层应把本轮巡检标记为'无法产出结论'。" +
                    "这是取数失败（可重试），不是'该设备没有交叉'（那是判据依据，没有证据不能断言）。",
                cause,
            )
        } else {
            SnapshotUnavailableException(
                step,
                "设备 ${device.opaqueId} 本次取不到$what（步骤 ${step.wire}，RPC 标签 " +
                    "${InspectionFilters.of(step).label}）—— $origin。" +
                    "缺少任何一份数据都无法组装出可信的快照（半个快照会让检查项在缺数据上做判断），" +
                    "故拒绝产出，而不是产出一份不完整但看起来正常的快照。",
                cause,
            )
        }
    }
}
