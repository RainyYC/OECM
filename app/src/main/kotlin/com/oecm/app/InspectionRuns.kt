/*
 * OECM — app
 * **分步巡检**：把一轮巡检拆成 6 个可单独触发的步骤，数据在服务端累积，最后一步出结论
 *
 * ============================================================================
 * 【步骤词汇：沿用 [InspectionPhase]，不造第二套】
 *
 *   `components → sentry → links → topologies → alarms → conclude`
 *
 *   前 5 步的 wire 名就是 [InspectionPhase] 的 wire（`components`/`sentry`/`links`/
 *   `topologies`/`alarms`），第 6 步 `conclude`（跑检查项）是分步巡检新增的那一步。
 *   ⚠️ 与进度条共用同一套词：同一件事在进度、报告、日志里必须叫同一个名字。
 *
 * ============================================================================
 * 【前置约束：顺序是语义，不是约定】
 *
 *   · `sentry` 需要 `components` 完成：写哪些口**只能**由本轮 components 回答
 *     （拿旧快照决定今天动哪根光纤 = 拿旧照片决定今天动哪根光纤）。
 *   · `conclude` 需要 components + links + topologies + alarms **全部**完成；
 *     `sentry` 可选（没跑 ⇒ 检查项读快照值，结果 `source=snapshot`，与整轮巡检同义）。
 *
 *   不满足 ⇒ 409 `step_prerequisite_missing` + `missing:[…]`。
 *
 * ============================================================================
 * 【★ 重跑与"下游要不要清"：看**输入投影**，不看结论（产品裁决 2026-10-28）
 *
 *   每一步执行时，给它**每条下游边**记一份摘要（[StepRecord.inputDigests]）：
 *   那条下游"当初执行时实际用到的上游数据"，规范化后 SHA-256 取前 16 字节。
 *   重跑某步后，逐条下游边重新算投影并比对：
 *     · 相同 ⇒ 保留（进 `kept`）—— 输入没变，清掉只是让用户白跑一遍；
 *     · 不同 ⇒ 清掉完成态（进 `cleared`）—— 输入变了，结论再像也不能留。
 *
 *   ⚠️ **为什么不比结论**：功率从 -10 变到 -9 仍然合格，结论一样但输入变了；
 *      这时留着旧结论就是在拿旧数据冒充新账。反过来，输入没变却清掉，
 *      只是"看起来严谨"的浪费。
 *   ⚠️ **为什么不用 hashCode()**：Kotlin/JVM 的 Map/Set hashCode 对顺序敏感、跨版本不稳，
 *      用它做"数据变了没有"的判据会出现"同一份数据两次摘要不同"——那会让清理逻辑发疯。
 *      故：[Canonical] 显式排序 + null 显式 + 浮点用 toString，再 SHA-256。
 *
 * ============================================================================
 * 【生命周期：内存态，按设备只允许一个未结束会话】
 *
 *   · 键 = runId；`deviceToRun` 保证同设备只有一个未结束会话（否则两个会话各自
 *     攒一半数据，"这份快照到底是谁的"就说不清了）。
 *   · 空闲 **30 分钟**过期：**每次访问 store 时顺手清**（不起线程/定时器——
 *     一个只为清缓存而活的线程，在"进程随时可能被 kill"的现场是纯负担）。
 *   · 后端重启 ⇒ 会话全丢：GET/DELETE 一律 404 `run_not_found`。这是**刻意**的：
 *     半份数据跨重启没有意义（凑不齐的前置永远凑不齐），报告才是耐久产物。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.engine.CheckRun
import com.oecm.engine.SnapshotStep
import com.oecm.host.config.ChecksConfigYaml
import com.oecm.host.device.DeviceProfile
import com.oecm.host.security.DeviceCredential
import com.oecm.host.web.AuthenticatedCaller
import com.oecm.plugin.SentryObservation
import com.oecm.southbound.model.Alarm
import com.oecm.southbound.model.Component
import com.oecm.southbound.model.CrossLink
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.DeviceSnapshot
import com.oecm.southbound.model.MissingPathKey
import com.oecm.southbound.model.MissingPaths
import com.oecm.southbound.model.OpticalPort
import com.oecm.southbound.model.SentryDirection
import com.oecm.southbound.model.TopologyEntry
import com.oecm.southbound.transport.NetconfTransport
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** 分步巡检的 6 个步骤（前 5 步的 wire 名与 [InspectionPhase] 逐字一致）。 */
internal enum class RunStep(val wire: String, val phase: InspectionPhase?) {
    COMPONENTS("components", InspectionPhase.COMPONENTS),
    SENTRY("sentry", InspectionPhase.SENTRY),
    LINKS("links", InspectionPhase.CROSS_LINKS),
    TOPOLOGIES("topologies", InspectionPhase.TOPOLOGIES),
    ALARMS("alarms", InspectionPhase.ALARMS),

    /** 第 6 步：跑检查项 → 出报告（不取数）。 */
    CONCLUDE("conclude", null),
    ;

    /** 需要先完成哪些步骤（顺序即语义，见文件头）。 */
    val prerequisites: List<RunStep>
        get() = when (this) {
            COMPONENTS -> emptyList()
            SENTRY -> listOf(COMPONENTS)
            LINKS, TOPOLOGIES, ALARMS -> emptyList()
            CONCLUDE -> listOf(COMPONENTS, LINKS, TOPOLOGIES, ALARMS)
        }

    companion object {
        fun ofWire(raw: String): RunStep? = entries.firstOrNull { it.wire == raw.trim().lowercase() }
    }
}

/** 一步的结局。 */
internal enum class StepState(val wire: String) {
    DONE("done"),
    FAILED("failed"),

    /** 还没跑过（GET 里如实给"未执行"，不假装成功也不假装失败）。 */
    PENDING("pending"),
}

/** 一步的记录（成功/失败都记：失败要能说清是哪一步的什么错）。 */
internal data class StepRecord(
    val step: RunStep,
    val state: StepState,
    val durationMs: Long = 0,
    /** 失败码（机读；成功时为 null）。 */
    val code: String? = null,
    /** 失败消息（人话；成功时为 null）。 */
    val message: String? = null,
    /** summary 的**有序**键值（JSON 由路由层渲染，避免在这里拼字符串）。 */
    val summary: List<Pair<String, String>> = emptyList(),
    /**
     * 下游边 → 该下游"当初执行时实际用到的上游数据"的摘要。
     *
     * 键是**下游**步骤的 wire 名；值是 [Canonical] 算出的摘要。
     * ⚠️ 只记录**当时已经完成**的下游边（还没跑的步骤没有"旧摘要"要比）。
     */
    val inputDigests: Map<String, String> = emptyMap(),
)

/** 一个分步会话。 */
internal data class InspectionRun(
    val runId: String,
    val device: String,
    /** 累积中的快照片段（每步 copy 合并）。 */
    val snapshot: DeviceSnapshot,
    val steps: Map<RunStep, StepRecord>,
    /** 每个取数步**自己的**缺失路径（重跑某步时替换掉这一步的旧值，见 [replaceMissing]）。 */
    val stepMissing: Map<RunStep, MissingPaths> = emptyMap(),
    /** 本轮哨兵的观察值（sentry 步产出；没跑就是 null ⇒ conclude 标 snapshot）。 */
    val sentry: SentryObservation? = null,
    val createdAt: Instant,
    val lastTouchedAt: Instant,
    /** conclude 产出的报告 id（有报告才非空）。 */
    val reportId: String? = null,
) {
    fun stateOf(step: RunStep): StepState = steps[step]?.state ?: StepState.PENDING
    fun doneSteps(): List<RunStep> = RunStep.entries.filter { stateOf(it) == StepState.DONE }
    fun doneWires(): List<String> = doneSteps().map { it.wire }
}

/** 一步执行的结果（供路由渲染）。 */
internal sealed interface StepOutcome {
    data class Ok(val run: InspectionRun, val step: RunStep, val rerun: RerunEffect) : StepOutcome
    data class Failed(val run: InspectionRun, val step: RunStep, val code: String, val message: String) : StepOutcome
    data class PrerequisiteMissing(val missing: List<RunStep>) : StepOutcome

    /**
     * 这台设备**还没取过**这一步需要的数据（C 批次：唯一该拒绝的情形）。
     *
     * @param missing 缺哪几类（按 kind 名给，便于上层直接说人话）
     */
    data class MissingData(val missing: List<String>) : StepOutcome
    data object RunNotFound : StepOutcome
}

/**
 * 重跑的效果（要清哪些下游、保留哪些）。
 *
 * 见文件头：判据是**输入投影**，不是结论。
 */
internal data class RerunEffect(
    val changed: Boolean,
    val cleared: List<String>,
    val kept: List<String>,
)

/**
 * **确定性规范化 + 摘要**（文件头那条"不许用 hashCode"的落地）。
 *
 * 规范化的三条纪律：
 *   ① 集合一律**排序**后用分隔符连接；
 *   ② null 显式写成占位串（不能与"空字符串"混）；
 *   ③ 浮点用 `toString()`（同一台机器同一份数据结果稳定；跨版本也不受 hashCode 影响）。
 */
internal object Canonical {

    private const val SEP: Char = '\u0001'
    private const val NULL: String = "\u0000null"

    /** 摘要：SHA-256 前 16 字节 → 32 个十六进制字符。 */
    fun digest(text: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val all = md.digest(text.toByteArray(Charsets.UTF_8))
        return all.take(16).joinToString("") { "%02x".format(it) }
    }

    fun text(v: Any?): String = v?.toString() ?: NULL

    fun <T> sorted(items: Collection<T>, render: (T) -> String): String =
        items.map(render).sorted().joinToString(SEP.toString())

    /** 缺失路径（`组件名|叶路径` 的 value class）：排序后连接。 */
    fun missing(paths: MissingPaths): String = sorted(paths) { it.value }

    /** 组件（**含**功率/阈值/板型码等全部字段——conclude 的输入要全量）。 */
    fun component(c: Component): String = listOf(
        c.name, text(c.description), text(c.type), text(c.operStatus), text(c.adminState),
    ).joinToString("|")

    /** 光口（含功率/阈值/链路状态/哨兵配置）。 */
    fun opticalPort(p: OpticalPort): String = listOf(
        p.ownerComponent,
        text(p.inputPower?.instant), text(p.outputPower?.instant), text(p.linkState),
        sorted(p.thresholds) { "${it.thresholdType}=${text(it.highDbm)}=${text(it.lowDbm)}" },
        sorted(p.sentryConfig) { "${it.dir.name}=${it.sentryState.name}" },
    ).joinToString("|")

    fun crossLink(l: CrossLink): String = listOf(
        l.srcPort, l.dstPort, text(l.crossMode), text(l.srcDstState), text(l.dstSrcState),
    ).joinToString("|")

    fun topology(t: TopologyEntry): String = listOf(t.oxcPort, text(t.remote?.toString())).joinToString("|")

    fun alarm(a: Alarm): String = listOf(text(a.typeId), text(a.severity), text(a.resource)).joinToString("|")

    /**
     * **sentry 步的输入投影**：只需"要写哪些口 + 每口的哨兵配置"。
     *
     * ⚠️ 功率/阈值/其余组件的变化**不影响**哨兵要写什么 ⇒ 不进投影。
     *    这正是"重跑 components 但只改功率 ⇒ 不清 sentry"的依据。
     */
    fun sentryProjection(snapshot: DeviceSnapshot): String = sorted(snapshot.opticalPorts.entries) { (name, p) ->
        val cfg = p.sentryConfig.sortedBy { it.dir.name }
            .joinToString(",") { "${it.dir.name}=${it.sentryState.name}" }
        "$name|$cfg"
    }

    /**
     * **conclude 步的输入投影**：components 全量 + links + topologies + alarms + sentry 逐口终态。
     *
     * ⚠️ 全量（不只是"某几项关心的那几个字段"）：conclude 会跑 11 个检查项，
     *    它们的输入合起来就是这份快照的几乎每个字段。按"某一项其实不看功率"去裁剪，
     *    迟早会漏掉真正被看的那一项。
     */
    fun concludeProjection(snapshot: DeviceSnapshot, sentry: SentryObservation?): String = buildString {
        append("components=").append(sorted(snapshot.components) { component(it) })
        // 光口按名字排序（opticalPorts 是 Map：遍历顺序不稳定 ⇒ 必须显式排）
        append(SEP).append("ports=").append(sorted(snapshot.opticalPorts.entries) { "${it.key}|${opticalPort(it.value)}" })
        append(SEP).append("links=").append(sorted(snapshot.crossLinks) { crossLink(it) })
        append(SEP).append("topologies=").append(sorted(snapshot.topologies) { topology(it) })
        append(SEP).append("alarms=").append(sorted(snapshot.alarms) { alarm(it) })
        append(SEP).append("missing=").append(missing(snapshot.missingPaths))
        append(SEP).append("sentry=").append(
            if (sentry == null) {
                NULL
            } else {
                // 逐口终态排序后连接（Map 顺序同样不稳定）
                sentry.state + "|" + text(sentry.reason) + "|" +
                    sorted(sentry.statesByPort.entries) { "${it.key}=${it.value}" }
            },
        )
    }
}

/**
 * 分步会话的存储（**内存态**，见文件头的生命周期）。
 *
 * ⚠️ 每次公开操作先 [prune]：清理不需要线程/定时器，也不会在进程被 kill 时留下半截状态。
 */
internal class InspectionRunStore(
    private val clock: Clock = Clock.systemUTC(),
    /** 空闲多久算过期（默认 30 分钟）。 */
    val idleTimeout: Duration = Duration.ofMinutes(30),
) {
    private val lock = Any()
    private val byId = LinkedHashMap<String, InspectionRun>()
    private val deviceToRun = HashMap<String, String>()

    /** 建会话；同设备已有未结束会话 ⇒ null（调用方回 409 `run_in_progress`）。 */
    fun create(device: String, now: Instant = Instant.now(clock)): InspectionRun? = synchronized(lock) {
        pruneLocked(now)
        // ⚠️ 两条都要看：会话记录（常规）+ 设备占用（记录了被 force 丢弃但仍在执行的步骤）。
        if (deviceToRun.containsKey(device) || busyDevices.containsValue(device)) return null
        val runId = "run-" + java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        val run = InspectionRun(
            runId = runId,
            device = device,
            snapshot = DeviceSnapshot(
                deviceRef = DeviceRef(device),
                takenAt = now,
                components = emptyList(),
                opticalPorts = emptyMap(),
                crossLinks = emptyList(),
                alarms = emptyList(),
            ),
            steps = emptyMap(),
            createdAt = now,
            lastTouchedAt = now,
        )
        byId[runId] = run
        deviceToRun[device] = runId
        run
    }

    /**
     * 正在执行中的会话（**同会话同一时刻只允许一步**）。
     *
     * ⚠️⚠️ 为什么必须有它：执行一步是"读整个会话 → 长时间设备操作 → 整体覆盖写回"，
     *    两个 HTTP 请求并发跑同一会话时，后完成者会用**基于旧快照算出的**会话覆盖前者
     *    ⇒ 先完成那一步的记录消失、快照字段回退，严重时 `conclude` 永远缺前置。
     *    路由层没有、也给不出这种保证：HTTP 服务是线程池，调用方说什么都不算数。
     */
    private val inFlight = HashSet<String>()

    /**
     * runId → device：**正在执行的会话占着哪台设备**。
     *
     * ⚠️⚠️ 必须与"会话记录"分开记：`force=1` 放弃的是**记录**，不是**设备占用**。
     *    否则逐出之后同一台设备能立刻建新会话，而旧的那一步可能仍在设备上跑 ——
     *    正是 ① 要防的并发访问（2026-11-03 审计第二轮追问的就是这条）。
     *    占用只在 `end(runId)` 时释放（= 那一步真的返回了）。
     */
    private val busyDevices = HashMap<String, String>()

    /** 尝试占用会话；已被占用 ⇒ false（调用方回 409 `run_busy`）。 */
    fun tryBegin(runId: String): Boolean = synchronized(lock) {
        if (!inFlight.add(runId)) return false
        // 记下"这一步占着哪台设备"：即使记录被 force 丢弃，占用也要留到 end()。
        byId[runId]?.let { busyDevices[runId] = it.device }
        true
    }

    /**
     * 归还占用（**必须**在 finally 里调，否则该设备会永久 busy）。
     *
     * ⚠️ 这是"设备占用"唯一的释放点 —— 丢弃会话**不**释放它（见 [busyDevices]）。
     */
    fun end(runId: String) {
        synchronized(lock) {
            inFlight.remove(runId)
            busyDevices.remove(runId)
        }
    }

    /** 观测用：当前是否有会话在执行。 */
    fun isBusy(runId: String): Boolean = synchronized(lock) { inFlight.contains(runId) }

    fun get(runId: String, now: Instant = Instant.now(clock)): InspectionRun? = synchronized(lock) {
        pruneLocked(now)
        byId[runId]?.also { byId[runId] = it.copy(lastTouchedAt = now) }
    }

    /** 丢弃结果：**区分"不存在"与"正在执行"**，路由据此给 404 / 409。 */
    enum class DiscardOutcome { DISCARDED, NOT_FOUND, BUSY }

    /**
     * 丢弃一个会话。
     *
     * ⚠️⚠️ 执行中的会话**默认不许丢**（[force] = false）：丢了之后 `tryBegin` 的占用还在，
     *    但 `deviceToRun` 已释放 ⇒ 可以立刻为同一台设备**再建一个会话**，
     *    两个步骤就会并发访问同一台设备（正是 ① 要防的事），而旧步骤的结果也写不回。
     *    [force] = true 是运维的逃生口，语义是**明确放弃**：在飞的那一步结果作废，
     *    且它可能仍在设备上继续执行（我们不等它）。
     */
    fun discard(
        runId: String,
        now: Instant = Instant.now(clock),
        force: Boolean = false,
    ): DiscardOutcome = synchronized(lock) {
        pruneLocked(now)
        val busy = inFlight.contains(runId)
        if (busy && !force) return DiscardOutcome.BUSY
        val removed = byId.remove(runId) ?: return DiscardOutcome.NOT_FOUND
        deviceToRun.remove(removed.device)
        // ⚠️ 只删**记录**：占用（inFlight / busyDevices）留给 end(runId) ——
        //    force 的语义是"放弃这份会话记录"，**不是**"允许另一路马上动这台设备"。
        DiscardOutcome.DISCARDED
    }

    /**
     * 列出未结束的会话（运维/面板用）。
     *
     * ★ 为什么需要它：分步会话是**有状态**的，且同设备只允许一个（`create` 会 409）。
     *   没有列表能力时，一旦某个脚本中途放弃，这台设备在空闲超时（30 分钟）之前
     *   **谁也别想再建会话**，而错误只说"已经有一个"、不说"是哪个、多久了"。
     *   面板与运维都需要"看见它、赶走它"。
     *
     * @param device null = 全部
     */
    fun list(device: String? = null, now: Instant = Instant.now(clock)): List<InspectionRun> = synchronized(lock) {
        pruneLocked(now)
        byId.values.filter { device == null || it.device == device }.sortedBy { it.createdAt }
    }

    /** 按设备逐出的结果：`evicted` = 真被赶走的数目，`busy` = 因为正在执行而被拒的数目。 */
    data class DeviceEviction(val evicted: Int, val busy: Int)

    /**
     * 按设备逐出（运维手段）。
     *
     * ⚠️ 与 [discard] 同一口径：**执行中的会话默认不动**（[force] = false）。
     *    否则"赶走遗留会话"会顺带干掉正在跑的那一步，随后立刻能建新会话 ⇒ 并发访问设备。
     */
    fun discardDevice(
        device: String,
        now: Instant = Instant.now(clock),
        force: Boolean = false,
    ): DeviceEviction = synchronized(lock) {
        pruneLocked(now)
        val runId = deviceToRun[device] ?: return DeviceEviction(0, 0)
        val busy = inFlight.contains(runId)
        if (busy && !force) return DeviceEviction(0, 1)
        val removed = byId.remove(runId) ?: return DeviceEviction(0, 0)
        deviceToRun.remove(removed.device)
        // 同上：占用不随记录一起消失。
        DeviceEviction(1, 0)
    }

    /** 原子地改一个会话（执行一步之后落状态）；返回更新后的会话。 */
    fun update(runId: String, now: Instant = Instant.now(clock), change: (InspectionRun) -> InspectionRun): InspectionRun? =
        synchronized(lock) {
            pruneLocked(now)
            val cur = byId[runId] ?: return null
            val next = change(cur).copy(lastTouchedAt = now)
            byId[runId] = next
            next
        }

    /** 过期时刻（GET 里给面板看）。 */
    fun idleExpiresAt(run: InspectionRun): Instant = run.lastTouchedAt.plus(idleTimeout)

    /** 当前会话数（测试用）。 */
    fun size(now: Instant = Instant.now(clock)): Int = synchronized(lock) {
        pruneLocked(now)
        byId.size
    }

    /**
     * 清掉空闲超时的会话。
     *
     * ⚠️ 只在访问时清（见文件头）：这样"过期"这件事不需要后台线程，
     *    而且**永远不会**出现"清理线程把正在写的会话清掉"这种竞态。
     */
    private fun pruneLocked(now: Instant) {
        val dead = byId.values
            // ⚠️⚠️ **执行中的会话永不按空闲过期**：一步可能跑很久（哨兵 60s、设备慢则更久），
            //    而"空闲"是按 lastTouchedAt 算的 —— 正在跑的那段时间恰恰不更新它。
            //    删掉记录的后果很难查：步骤结束时 `update` 落空但仍回 200，
            //    之后 GET 变成 404、create 却因 `busyDevices` 仍占用而 409，
            //    而 `list` / 按设备逐出**都看不到**那个占用（记录没了）——设备被幽灵占用。
            .filter { it.runId !in inFlight }
            .filter { it.lastTouchedAt.plus(idleTimeout).isBefore(now) }
            .map { it.runId }
        dead.forEach { id ->
            byId.remove(id)?.let { deviceToRun.remove(it.device) }
        }
    }
}

/**
 * 一步一步地执行（把取数/写/判定接到既有实现上）。
 *
 * 【传输策略：**每步单独建链**】
 *   代价：每步一次 SSH 握手（现场回环/内网都是毫秒级，相对真机一次 components 4~6s 可忽略），
 *   换来：不存在"会话跨请求存活"的状态（进程被 kill、设备重启都不会留下悬挂会话），
 *   也没有"一条连接被两个 HTTP 线程同时用"的并发问题。
 *   ⚠️ 整轮巡检仍是"一条会话跑完 4 步"（`InspectionRunner` 不变）：那条路径的
 *      会话生命周期在**一个**同步调用里，不存在这种跨请求风险。
 */
internal class InspectionRunSteps(
    private val config: AppConfig,
    private val runtime: AppRuntime,
    private val env: Map<String, String>,
    private val clock: Clock,
    private val transportFactory: (DeviceProfile, DeviceCredential, HostKeyPolicy) -> NetconfTransport = { p, c, h ->
        CheckRunCommand.buildTransport(p, c, h)
    },
) {

    /**
     * **无会话**执行一步：直接作用在这台设备的**当前数据**上。
     *
     * 这是 C 批次的目标形态：
     *   · 前提 = 当前数据是否存在（不查任何 runId/会话）；
     *   · 唯一拒绝的情形 = 某类数据**从没取过**；
     *   · 执行结果写回 `device_data` + `data_changes`（`data()` 里已经这么做）。
     */
    suspend fun runStepOnCurrentData(
        device: String,
        step: RunStep,
        caller: AuthenticatedCaller?,
    ): StepOutcome {
        val have = runtime.deviceData.readAll(device).map { it.kind }.toSet()
        val needed: List<String> = when (step) {
            RunStep.COMPONENTS, RunStep.LINKS, RunStep.TOPOLOGIES, RunStep.ALARMS -> emptyList()
            RunStep.SENTRY -> listOf(DeviceDataStore.Kind.COMPONENTS)
            RunStep.CONCLUDE -> listOf(
                DeviceDataStore.Kind.COMPONENTS, DeviceDataStore.Kind.LINKS,
                DeviceDataStore.Kind.TOPOLOGIES, DeviceDataStore.Kind.ALARMS,
            )
        }
        val missing = needed.filterNot { it in have }
        if (missing.isNotEmpty()) return StepOutcome.MissingData(missing)

        // 合成一个"只为跑这一步"的 run：步骤状态取自当前数据，快照用它自己的（conclude 会用重建体）
        val steps = buildMap {
            if (DeviceDataStore.Kind.COMPONENTS in have) put(RunStep.COMPONENTS, StepRecord(RunStep.COMPONENTS, StepState.DONE))
            if (DeviceDataStore.Kind.LINKS in have) put(RunStep.LINKS, StepRecord(RunStep.LINKS, StepState.DONE))
            if (DeviceDataStore.Kind.TOPOLOGIES in have) put(RunStep.TOPOLOGIES, StepRecord(RunStep.TOPOLOGIES, StepState.DONE))
            if (DeviceDataStore.Kind.ALARMS in have) put(RunStep.ALARMS, StepRecord(RunStep.ALARMS, StepState.DONE))
            if (DeviceDataStore.Kind.SENTRY in have) put(RunStep.SENTRY, StepRecord(RunStep.SENTRY, StepState.DONE))
        }
        val synthetic = InspectionRun(
            runId = "current:" + device,
            device = device,
            snapshot = emptySnapshot(device),
            steps = steps,
            createdAt = clock.instant(),
            lastTouchedAt = clock.instant(),
        )
        return runStep(synthetic, step, caller)
    }

    private fun emptySnapshot(device: String): DeviceSnapshot = DeviceSnapshot(
        deviceRef = DeviceRef(device),
        takenAt = clock.instant(),
        components = emptyList(),
        opticalPorts = emptyMap(),
        crossLinks = emptyList(),
        alarms = emptyList(),
        topologies = emptyList(),
        missingPaths = emptySet(),
    )

    /** 执行一步（同步；调用方保证这不是并发触发的同一会话——store 里没有跨线程执行同一 run 的入口）。 */
    suspend fun runStep(run: InspectionRun, step: RunStep, caller: AuthenticatedCaller?): StepOutcome {
        // ---- ① 前置（当前有没有完成记录）----
        val missing = step.prerequisites.filter { run.stateOf(it) != StepState.DONE }
        if (missing.isNotEmpty()) return StepOutcome.PrerequisiteMissing(missing)

        // ---- ② 准入闸口（与整轮巡检同一份：档案 + 凭据 + 信任锚，不另判一套）----
        val pre = InspectionPreflight.check(config, run.device, env, runtime.deviceCatalog)
        val allowed = when (pre) {
            is PreflightResult.Ok -> pre.allowed
            is PreflightResult.UnknownDevice ->
                return StepOutcome.Failed(run, step, "unknown_device", "设备不在纳管名单里（或档案里没有这台设备）")
            is PreflightResult.NotTrusted ->
                return StepOutcome.Failed(run, step, "trust_not_confirmed", "设备的信任锚还没确认：先取指纹并人工核对")
        }

        val startedNanos = System.nanoTime()
        val outcome: StepOutcome = when (step) {
            RunStep.CONCLUDE -> conclude(run, step, startedNanos)
            RunStep.SENTRY -> sentry(run, step, allowed, caller, startedNanos)
            else -> data(run, step, allowed, startedNanos)
        }
        return outcome
    }


    // ------------------------------------------------------------------ 当前数据（C 批次）

    /** 把这一步取到的数据写成"设备当前数据"，并记一条变化记录（与写库同事务）。 */
    private fun persistCurrent(
        run: InspectionRun,
        step: RunStep,
        merged: DeviceSnapshot,
        rawXml: String?,
    ) {
        val entries: List<Pair<String, String>> = when (step) {
            RunStep.COMPONENTS -> buildList {
                merged.opticalPorts.forEach { (name, p) -> add("port:$name" to Canonical.opticalPort(p)) }
                merged.components.forEach { add("component:${it.name}" to Canonical.component(it)) }
            }
            RunStep.LINKS -> merged.crossLinks.map { Canonical.crossLink(it) to Canonical.crossLink(it) }
            RunStep.TOPOLOGIES -> merged.topologies.map { Canonical.topology(it) to Canonical.topology(it) }
            RunStep.ALARMS -> merged.alarms.map { Canonical.alarm(it) to Canonical.alarm(it) }
            RunStep.SENTRY -> emptyList()
            RunStep.CONCLUDE -> emptyList()
        }
        val kind = when (step) {
            RunStep.COMPONENTS -> DeviceDataStore.Kind.COMPONENTS
            RunStep.LINKS -> DeviceDataStore.Kind.LINKS
            RunStep.TOPOLOGIES -> DeviceDataStore.Kind.TOPOLOGIES
            RunStep.ALARMS -> DeviceDataStore.Kind.ALARMS
            RunStep.SENTRY -> DeviceDataStore.Kind.SENTRY
            RunStep.CONCLUDE -> return
        }
        // ⚠️ payload = **设备原文**（可重建）；entries 只用于 diff（文本投影，不可重建）
        val payload = (rawXml ?: entries.joinToString("\n") { "${it.first}\t${it.second}" }).toByteArray()
        runCatching {
            runtime.deviceData.refresh(
                device = run.device,
                kind = kind,
                payload = payload,
                entries = entries,
                step = step.wire,
                actor = "api",
                // ⚠️ 一次执行一个 attempt 值：同一 run 里重跑同一步不该被唯一索引拒掉
                attemptId = "${run.runId}:${step.wire}:${System.nanoTime()}",
            )
        }
    }

    // ------------------------------------------------------------------ 取数步

    private suspend fun data(
        run: InspectionRun,
        step: RunStep,
        allowed: com.oecm.host.device.ConnectDecision.Allowed,
        startedNanos: Long,
    ): StepOutcome {
        val snapshotStep = step.toSnapshotStep()
        val transport = transportFactory(allowed.profile, allowed.credential, allowed.hostKey)
        // ★ 原文：`device_data` 存**可重建**的表示（类型化模型没法原样落库，原文 + 解析器可以）
        val rawXml = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val loaded = try {
            kotlinx.coroutines.runBlocking {
                com.oecm.engine.NetconfSnapshotLoader(
                    { transport },
                    onStepReply = { _, xml -> rawXml.set(xml) },
                    clock = clock,
                ).loadStep(DeviceRef(run.device), snapshotStep)
            }
        } catch (e: com.oecm.engine.SnapshotUnavailableException) {
            // ⚠️ 一步取不到 ≠ 会话作废：记下来，其余步骤照跑（文件头：失败要被记住、可重试）。
            return StepOutcome.Failed(run.copy(steps = run.steps + (step to StepRecord(
                step = step, state = StepState.FAILED,
                durationMs = elapsedMs(startedNanos),
                code = "step_failed",
                // 2026-11：**原样**转出引擎的消息，不再套"这一步取不到：…（步骤 xxx）"。
                //   · 前缀"这一步取不到"是废话：失败的步骤本身就在 `step` 字段里，
                //     面板那一行也写着"✗ 失败"；
                //   · 后缀"（步骤 xxx）"与 `step` 字段、与面板的行标题**三处重复**；
                //   · 套壳还把消息推长到 400+ 字，把"连接被拒绝"这个唯一有用的信息埋掉。
                //   压缩成人话由**展示侧**负责（面板 `humanStepError`），后端只给事实。
                message = e.message ?: "取不到这一步的数据",
            ))), step, "step_failed", e.message ?: "取不到这一步的数据")
        } finally {
            runCatching { transport.close() }
        }

        val missingAfter = replaceMissing(run.stepMissing, step, loaded.missingPaths)
        val unionMissing = missingAfter.values.fold(emptySet<MissingPathKey>()) { acc, m -> acc + m }
        val (merged, summary) = when (loaded) {
            is com.oecm.engine.LoadedStep.Components -> {
                val merged = run.snapshot.copy(
                    components = loaded.components,
                    opticalPorts = loaded.opticalPorts,
                    missingPaths = unionMissing,
                )
                merged to listOf("ports" to loaded.opticalPorts.size.toString(), "components" to loaded.components.size.toString())
            }
            is com.oecm.engine.LoadedStep.CrossLinks -> run.snapshot.copy(
                crossLinks = loaded.links,
                missingPaths = unionMissing,
            ) to listOf("crossLinks" to loaded.links.size.toString())
            is com.oecm.engine.LoadedStep.Topologies -> run.snapshot.copy(
                topologies = loaded.entries,
                missingPaths = unionMissing,
            ) to listOf("entries" to loaded.entries.size.toString())
            is com.oecm.engine.LoadedStep.Alarms -> run.snapshot.copy(
                alarms = loaded.alarms,
                missingPaths = unionMissing,
            ) to listOf("active" to loaded.alarms.size.toString())
        }
        persistCurrent(run, step, merged, rawXml.get())
        return commit(run.copy(stepMissing = missingAfter), step, merged, summary, startedNanos)
    }

    // ------------------------------------------------------------------ sentry 步

    private suspend fun sentry(
        run: InspectionRun,
        step: RunStep,
        allowed: com.oecm.host.device.ConnectDecision.Allowed,
        caller: AuthenticatedCaller?,
        startedNanos: Long,
    ): StepOutcome {
        // ⚠️ 口清单只来自**本会话**已攒到的 components（前置已保证它完成过）。
        val ports = SentryPorts.capablePorts(run.snapshot)
        val lines = StringBuilder()
        val result = kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                InspectionSentry.run(
                    config = config,
                    runtime = runtime,
                    deviceId = run.device,
                    caller = caller,
                    allowed = allowed,
                    capablePorts = ports,
                    clock = clock,
                    transportFactory = transportFactory,
                    onLine = { lines.appendLine(it) },
                )
            }
        }
        val observation = InspectionSentry.observationOf(result)
        val summary = when (result) {
            is InspectionSentry.Result.Started -> listOf(
                "state" to SentryProgress.State.RAN.wire,
                "ports" to result.ports.toString(),
                "terminalState" to result.terminalState,
                "polls" to result.polls.toString(),
                "elapsedMs" to result.elapsedMs.toString(),
            )
            is InspectionSentry.Result.Skipped -> listOf(
                "state" to SentryProgress.State.SKIPPED.wire, "reason" to result.skip.wire,
            )
            is InspectionSentry.Result.Failed -> listOf(
                "state" to SentryProgress.State.FAILED.wire, "reason" to result.reason,
            )
        }
        val failed = result is InspectionSentry.Result.Failed
        return commit(
            run = run,
            step = step,
            merged = run.snapshot,
            summary = summary,
            startedNanos = startedNanos,
            sentry = observation,
            failure = if (failed) {
                "step_failed" to (lines.toString().trim().ifEmpty { "哨兵下发失败" })
            } else {
                null
            },
        )
    }

    // ------------------------------------------------------------------ conclude 步

    private suspend fun conclude(run: InspectionRun, step: RunStep, startedNanos: Long): StepOutcome {
        val checksPath = config.checksConfigPath
            ?: return StepOutcome.Failed(
                run, step, "bad_request",
                "没有配置判据文件（§14）：请给出 ${ConfigKeys.CHECKS_CONFIG}=<checks.yaml>",
            )
        val runs: List<CheckRun> = kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { buildRuns(checksPath) }
        } ?: return StepOutcome.Failed(run, step, "bad_request", "判据配置不合法：$checksPath（详见服务端日志）")

        // ★★ 视图语义：结论从**当前数据**算，而不是从这一轮会话里累积的快照算。
        //    唯一该拒绝的情形：这台设备还没取过某一类数据（用户定的规则）。
        val current: DeviceSnapshot = runtime.deviceData.rebuildSnapshot(run.device)
            ?: return StepOutcome.Failed(
                run, step, "missing_data",
                "这台设备还没取全四类数据（components/links/topologies/alarms）：先跑取数步，再出结论",
            )
        val report = try {
            kotlinx.coroutines.runBlocking {
                com.oecm.engine.CheckEngineImpl(
                    com.oecm.engine.NetconfSnapshotLoader({ error("conclude 不取数") }, clock = clock),
                    clock,
                ).conclude(
                    device = DeviceRef(run.device),
                    snapshot = current,
                    checks = runs,
                    sentry = run.sentry,
                )
            }
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            return StepOutcome.Failed(run, step, "step_failed", "判定执行失败：${e.javaClass.simpleName}: ${e.message}")
        }

        // 报告进 ReportHub（与整轮巡检**同一条通路**：GET /api/inspection-report?id=<device> 能取到）
        // ⚠️ ReportHub.Stored 没有 reportId 字段：用"设备@收到时刻"组成一个稳定可读的 id
        //    （报告本体在 ReportHub 里按设备存，这个 id 只用于分步会话回指那份报告）。
        val stored = runtime.reportHub.put(report, run.sentry?.let { observationToProgress(it) })
        val reportId = "${run.device}@${stored.receivedAt}"
        val fail = report.reports.sumOf { r -> r.results.count { it.status == com.oecm.southbound.model.CheckStatus.FAIL } }
        val summary = listOf(
            "reportId" to reportId,
            "checksWithResults" to report.reports.size.toString(),
            "results" to report.reports.sumOf { it.results.size }.toString(),
            "fail" to fail.toString(),
            "notRun" to report.notRun.size.toString(),
        )
        // ★ 结论快照：只存"判定 + 依据摘要"，明细仍由当前数据/变化记录提供。
        //   ⚠️ 与报告落库同一步骤内完成 —— 否则"有报告没结论"或反过来。
        runCatching {
            val inputsDigest = listOfNotNull(
                runtime.deviceData.read(run.device, DeviceDataStore.Kind.COMPONENTS)?.digest,
                runtime.deviceData.read(run.device, DeviceDataStore.Kind.LINKS)?.digest,
                runtime.deviceData.read(run.device, DeviceDataStore.Kind.TOPOLOGIES)?.digest,
                runtime.deviceData.read(run.device, DeviceDataStore.Kind.ALARMS)?.digest,
            ).joinToString(",").ifEmpty { "none" }
            runtime.outcomes.append(
                com.oecm.host.store.OutcomeRow(
                    deviceId = run.device,
                    generation = 1,
                    at = clock.millis(),
                    pass = report.reports.sumOf { r -> r.results.count { it.status == com.oecm.southbound.model.CheckStatus.PASS } },
                    fail = fail,
                    dataMissing = report.notRun.size,
                    notRun = report.notRun.size,
                    verdict = if (fail == 0) "PASS" else "FAIL",
                    rulesDigest = "sha256:" + Canonical.digest(checksPath.toString()),
                    inputsDigest = inputsDigest,
                    // 依据的时刻：让"这次结论基于哪一刻的数据"可查

                    actor = "api",
                    reason = null,
                ),
            )
        }
        val committed = commit(
            run = run,
            step = step,
            merged = run.snapshot,
            summary = summary,
            startedNanos = startedNanos,
            reportId = reportId,
        ) as StepOutcome.Ok
        return committed.copy(run = committed.run.copy(reportId = reportId))
    }

    /**
     * 建检查计划（与整轮巡检**同一份**：`ChecksConfigYaml` 解析 + `CheckPlan.build`）。
     *
     * ⚠️ 这里没有第二份判定：解析/校验/建计划都调既有的那几个函数，
     *    本方法只是把它们按"分步巡检"的调用形态串起来。
     */
    private fun buildRuns(checksPath: java.nio.file.Path): List<CheckRun>? {
        // ⚠️⚠️ 键必须是 **CheckItem.id（"4" 这样的检查项编号）**，不是 `descriptor.id`
        //    （那是**插件 id**：`plugin-checkitem-output-power`）。计划查的是检查项编号，
        //    键错一个字段的后果是**全部落空** ⇒ 11 项全被当成"没有插件提供" ⇒
        //    conclude 产出一份 checksWithResults=0 / notRun=11 的**空报告**，
        //    而且不报错（看起来像"这台设备什么都没跑"）。2026-10-28 在真后端上实测踩到：
        //    整轮巡检同一份配置 11 项 / 53 条，分步 conclude 却是 0 项。
        //    与 InspectionRunner 的那一处（`.associateBy { it.id }`）必须同口径。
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

    // ------------------------------------------------------------------ 合并/记账

    /**
     * 把一次执行的结果并入会话：写记录 + 重算下游投影摘要 + 清理受影响的下游。
     *
     * ⚠️ 这一步是整个方案的**要害**（见文件头的"重跑与清理"）：
     *    先算新投影，再与下游**当初的**摘要比，不同就清。
     */
    internal fun commit(
        run: InspectionRun,
        step: RunStep,
        merged: DeviceSnapshot,
        summary: List<Pair<String, String>>,
        startedNanos: Long,
        sentry: SentryObservation? = null,
        reportId: String? = null,
        failure: Pair<String, String>? = null,
    ): StepOutcome = RunLedger.commit(
        run = run,
        step = step,
        merged = merged,
        summary = summary,
        durationMs = elapsedMs(startedNanos),
        now = Instant.now(clock),
        sentry = sentry,
        reportId = reportId,
        failure = failure,
    )

    private fun elapsedMs(startedNanos: Long): Long = (System.nanoTime() - startedNanos) / 1_000_000

    /**
     * 把某一步的缺失路径**替换**成这一步的最新结果。
     *
     * ⚠️ 不是并集：重跑某步后，这一步上次的缺失必须消失（否则会永远挂着一条"读不到"）。
     *    做法：会话里按步保存，合并时取全部步的并集。
     */
    private fun replaceMissing(perStep: Map<RunStep, MissingPaths>, step: RunStep, fresh: MissingPaths): Map<RunStep, MissingPaths> =
        perStep + (step to fresh)
}

/**
 * 分步巡检的哨兵观察值 → 报告/进度用的那套结构化结果。
 *
 * ⚠️ 与整轮巡检的 [SentryProgress.of] 并行存在是**刻意的**：那条路吃的是
 *    [InspectionSentry.Result]（巡检自己触发的哨兵），这条路吃的是"观察值"。
 *    两处字段完全对齐（state/reason/ports/polls/elapsedMs），不会出现两套措辞。
 */
internal fun observationToProgress(o: SentryObservation): SentryProgress = SentryProgress(
    state = when (o.state) {
        SentryObservation.STATE_RAN -> SentryProgress.State.RAN
        SentryObservation.STATE_FAILED -> SentryProgress.State.FAILED
        else -> SentryProgress.State.SKIPPED
    },
    reason = o.reason,
    ports = o.ports,
    polls = o.polls,
    elapsedMs = o.elapsedMs,
    stalled = o.stalled,
)

/** 这一步对应的取数步（`sentry`/`conclude` 不是取数步）。 */
internal fun RunStep.toSnapshotStep(): SnapshotStep = when (this) {
    RunStep.COMPONENTS -> SnapshotStep.COMPONENTS
    RunStep.LINKS -> SnapshotStep.CROSS_LINKS
    RunStep.TOPOLOGIES -> SnapshotStep.TOPOLOGIES
    RunStep.ALARMS -> SnapshotStep.ALARMS
    RunStep.SENTRY, RunStep.CONCLUDE -> error("$wire 不是取数步（见 RunStep.toSnapshotStep 的调用点）")
}

/**
 * 分步会话的**记账**（纯函数：不取数、不连设备、不碰 runtime）。
 *
 * ⚠️ 单独成对象是为了让"重跑要不要清下游"这件事**可以被单测直接驱动**：
 *    把它塞在执行器里（需要传输层）会让这条最重要的规则只能靠"真跑一台设备"来验证。
 */
internal object RunLedger {

    fun commit(
        run: InspectionRun,
        step: RunStep,
        merged: DeviceSnapshot,
        summary: List<Pair<String, String>>,
        durationMs: Long,
        now: Instant,
        sentry: SentryObservation? = null,
        reportId: String? = null,
        failure: Pair<String, String>? = null,
    ): StepOutcome {
        val newSnapshot = merged.copy(takenAt = now)
        val newSentry = sentry ?: run.sentry
        // ⚠️ 先留一份**旧的**本步记录：下游投影摘要是记在**上游**（本步）的记录里的，
        //    下面写新记录之后就拿不到旧值了 —— 这正是"重跑后比不出来"的最容易写错的地方。
        val previousRecord = run.steps[step]
        var next = run.copy(
            snapshot = newSnapshot,
            sentry = newSentry,
            reportId = reportId ?: run.reportId,
        )
        next = next.copy(
            steps = next.steps + (step to StepRecord(
                step = step,
                state = if (failure == null) StepState.DONE else StepState.FAILED,
                durationMs = durationMs,
                code = failure?.first,
                message = failure?.second,
                summary = summary,
                // ★ 只记**本步自己**的输入投影（= 本步结果所依据的那份数据）。
                //    ⚠️ 原来记的是"各下游在当前快照下的投影"，而那一刻下游数据往往**还没采**
                //    （例如 components 跑完时 links 还是空）⇒ 等下游采到数据后，
                //    重跑上游会拿"空 vs 有"去比，把**并未受影响**的 conclude 清掉。
                //    证据与修法见本文件 commit() 里的比较逻辑。
                inputDigests = mapOf(DIGEST_SELF to Canonical.digest(projectionOf(step, newSnapshot, newSentry))),
            )),
        )

        // ---- 重跑：逐下游比投影（见文件头：看输入，不看结论）----
        val cleared = ArrayList<String>()
        val kept = ArrayList<String>()
        if (failure == null) {
            // ⚠️ conclude 重跑**不清任何步骤**（它没有下游）：cleared 恒空。
            val downstream = RunStep.entries.filter { step in it.prerequisites && next.stateOf(it) == StepState.DONE }
            downstream.forEach { down ->
                // ★ 基线取**这个下游自己**执行时记的摘要（它的结果就是基于那份数据算出来的），
                //   而不是"上游上次执行时替它记的"——后者可能是在下游数据还没采集时记的。
                val old = next.steps[down]?.inputDigests?.get(DIGEST_SELF)
                val fresh = Canonical.digest(projectionOf(down, newSnapshot, newSentry))
                // 没有基线（理论上不会：每个成功的步都会记）⇒ 保守清除，宁可让人重跑一次。
                if (old == null || old != fresh) {
                    next = next.copy(steps = next.steps - down)
                    cleared += down.wire
                } else {
                    kept += down.wire
                }
            }
        }
        val effect = RerunEffect(changed = cleared.isNotEmpty(), cleared = cleared, kept = kept)
        return if (failure == null) StepOutcome.Ok(next, step, effect) else StepOutcome.Failed(next, step, failure.first, failure.second)
    }

    /** 步记录里"本步输入投影"的键（只此一项；曾经是 `上游->下游` 的多键形态）。 */
    private const val DIGEST_SELF = "self"

    /** 某下游步骤的**输入投影**（只有这些数据变了才需要清它）。 */
    private fun projectionOf(down: RunStep, snapshot: DeviceSnapshot, sentry: SentryObservation?): String =
        when (down) {
            RunStep.SENTRY -> Canonical.sentryProjection(snapshot)
            RunStep.CONCLUDE -> Canonical.concludeProjection(snapshot, sentry)
            // 其余取数步没有"上游数据"意义上的输入（它们直接读设备）
            else -> ""
        }
}
